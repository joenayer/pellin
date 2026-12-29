package com.flowdictation.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground service that owns a long voice-note recording. A note can run
 * far past the dictation cap and past the recorder screen's lifetime, so —
 * like dictation — capture lives in a microphone-type foreground service,
 * never in the activity. Stopping finalizes the note in [VoiceNoteStore]
 * and hands transcription to WorkManager ([NoteTranscription]); the service
 * itself never transcribes.
 */
class NoteRecordingService : Service() {

    private lateinit var notifications: NotificationManager
    private lateinit var store: VoiceNoteStore
    private var recorder: NoteRecorder? = null
    private var noteId: Long = 0L
    // BUG-8: finishRecording's stop work (recorder stop + store writes)
    // runs on this executor, never on the main thread it is reached
    // from (onStartCommand / onDestroy) — the same single-thread bg
    // pattern DictationService uses for its finish path.
    private val bg: ExecutorService = Executors.newSingleThreadExecutor()
    private val finishing = AtomicBoolean(false)

    // H1 (Round 15): note feedback plays through Stream E's player,
    // gated exactly as dictation's is; eligibility is NoteFeedbackPolicy's.
    private val earconPlayer by lazy { EarconPlayer(applicationContext) }

    private fun earconSettings(): EarconSettings {
        val prefs = Prefs(applicationContext)
        return EarconSettings(
            soundsEnabled = prefs.dictationSoundsEnabled,
            vibrationEnabled = prefs.dictationVibrationEnabled,
            playSoundsOnSilent = prefs.dictationSoundsOnSilent,
        )
    }
    @Volatile private var destroyed = false
    private val main = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            if (NoteRecordingSession.isRecording) {
                updateNotification()
                main.postDelayed(this, TICK_MS)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        notifications = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        store = VoiceNoteStore(applicationContext)
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Voice notes", NotificationManager.IMPORTANCE_LOW),
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart()
            ACTION_STOP -> handleStop()
            else -> {
                // Restarted by the system with no action: if no recording is
                // live there is nothing to restore — stop rather than hold a
                // microphone-type service open. A note left in RECORDING
                // state is recovered by the library sweep.
                if (!NoteRecordingSession.isRecording) stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        destroyed = true
        main.removeCallbacks(ticker)
        // If Android kills the service mid-recording, the WAV still has
        // to be closed so the audio on disk stays playable; the store
        // entry remains RECORDING and the library sweep recovers it to
        // PENDING for transcription. BUG-8: that stop work goes to the
        // background executor like every other finish — onDestroy is on
        // the main thread and must not sit in the recorder's join.
        if (NoteRecordingSession.isRecording) {
            val rec = recorder
            bg.execute {
                runCatching { rec?.stop() }
                NoteRecordingSession.ended()
                bg.shutdown()
            }
        } else {
            bg.shutdown()
        }
        recorder = null
        super.onDestroy()
    }

    private fun handleStart() {
        if (NoteRecordingSession.isRecording) return
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            NoteRecordingSession.ended("Microphone permission is not granted.")
            stopSelf()
            return
        }
        val note = store.createRecording()
        noteId = note.id
        val rec = NoteRecorder(
            onLevel = { NoteRecordingSession.heard(it) },
            onError = { message ->
                // Capture died on its own: finalize what exists, if anything.
                main.post { if (NoteRecordingSession.isRecording) finishRecording(message) }
            },
        )
        recorder = rec
        foreground("Recording voice note…")
        if (!rec.start(store.audioFile(note))) {
            NoteRecordingSession.ended(rec.lastError ?: "Could not start the microphone. Try again.")
            store.delete(note.id)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        NoteRecordingSession.began(note.id)
        // H1: capture is live — the one transition that earns the begin
        // tone (a failed start above earned nothing and never reaches here).
        NoteFeedbackPolicy.toneForTransition(null, NoteRecorderPresentation.Phase.RECORDING)
            ?.let { earconPlayer.onNoteTone(it, earconSettings()) }
        main.post(ticker)
    }

    private fun handleStop() {
        if (!NoteRecordingSession.isRecording) {
            stopSelf()
            return
        }
        finishRecording(null)
    }

    /**
     * BUG-8: entry point, callable from the main thread — it only
     * captures the live recorder/id, stops the ticker, and hands the
     * actual stop work to [bg]. The [finishing] guard makes the stop
     * one-shot, so a Stop command, a capture error and onDestroy racing
     * each other cannot finish the same note twice.
     */
    private fun finishRecording(error: String?) {
        // After onDestroy the destroy path owns the stop; a late error
        // callback must not submit work to an executor being shut down.
        if (destroyed) return
        if (!finishing.compareAndSet(false, true)) return
        main.removeCallbacks(ticker)
        val rec = recorder
        recorder = null
        val id = noteId
        bg.execute { finishRecordingOnBackground(rec, id, error) }
    }

    /** The old finishRecording body, now running on [bg], never on main. */
    private fun finishRecordingOnBackground(rec: NoteRecorder?, id: Long, error: String?) {
        val durationMs = rec?.stop() ?: 0L
        NoteRecordingSession.ended(error)
        val note = store.get(id)
        if (note != null) {
            store.update(id) { it.copy(durationMs = durationMs) }
            store.transition(id, NoteTranscriptionMachine.Event.FinishRecording)
            // H1: the delivered tone only on a verified save — the note
            // is finalized in the store, real audio was captured, and no
            // error rode along. Every other finish is silence.
            NoteFeedbackPolicy.toneForFinish(saved = durationMs > 0, error = error)
                ?.let { earconPlayer.onNoteTone(it, earconSettings()) }
            if (durationMs > 0) {
                NoteTranscription.enqueue(applicationContext, id)
            } else {
                // Nothing was captured; an empty transcription would only
                // fail confusingly later. Mark it failed with the reason.
                store.transition(id, NoteTranscriptionMachine.Event.Start)
                store.transition(
                    id, NoteTranscriptionMachine.Event.Fail,
                    error ?: "No audio was captured.",
                )
            }
        }
        // stopForeground/stopSelf are safe from a background thread; if
        // onDestroy already ran, they are no-ops rather than errors.
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching { stopSelf() }
        if (destroyed) bg.shutdown()
    }

    private fun foreground(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun updateNotification() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val elapsed = NoteDocument.durationLabel(NoteRecordingSession.elapsedMs)
        notifications.notify(NOTIF_ID, buildNotification("Recording voice note · $elapsed"))
    }

    private fun buildNotification(text: String): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, NoteRecorderActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, NoteRecordingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.wi_microphone)
            .setContentTitle(Brand.NAME)
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .addAction(R.drawable.wi_stop, "Stop", stop)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "voice_notes"
        private const val NOTIF_ID = 421
        private const val TICK_MS = 1000L
        const val ACTION_START = "com.flowdictation.android.notes.START"
        const val ACTION_STOP = "com.flowdictation.android.notes.STOP"

        fun start(context: Context) {
            val intent = Intent(context, NoteRecordingService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, NoteRecordingService::class.java).setAction(ACTION_STOP))
        }
    }
}
