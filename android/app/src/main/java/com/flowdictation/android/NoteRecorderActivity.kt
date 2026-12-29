package com.flowdictation.android

import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton

/**
 * Full-screen long-note recording. The capture itself runs in
 * [NoteRecordingService]; this screen is a window onto it — it can be left
 * and re-entered without touching the recording, and it finishes itself
 * when the recording ends (Stop here, Stop in the notification, or an
 * error all converge on the session closing).
 *
 * What each phase shows (status word, hint, which indicator, whether
 * Stop is enabled) is [NoteRecorderPresentation]'s contract; this
 * screen owns the phase and renders it. The level indicator is fed
 * only from [NoteRecordingSession.level], the measured microphone
 * level — there is no other animation on this screen.
 */
class NoteRecorderActivity : FlowActivity() {
    private lateinit var timer: TextView
    private lateinit var status: TextView
    private lateinit var hint: TextView
    private lateinit var level: ProgressBar
    private lateinit var saving: View
    private lateinit var stopButton: MaterialButton
    private val main = Handler(Looper.getMainLooper())
    private var started = false
    // True once Stop has been tapped here: the service is finalizing
    // the note on its background thread (BUG-8) and the session closes
    // when that lands, which the listener below turns into finish().
    private var stopping = false
    // GAP-6: true once the listener has actually observed a live
    // recording. A requested start the listener has not seen yet is
    // still in flight (the foreground service starts asynchronously),
    // not an ended recording — see RecorderFinishPolicy.
    private var sawRecording = false
    private val ticker = object : Runnable {
        override fun run() {
            timer.text = NoteDocument.durationLabel(NoteRecordingSession.elapsedMs)
            level.progress = (NoteRecordingSession.level * 100).toInt().coerceIn(0, 100)
            if (NoteRecordingSession.isRecording) main.postDelayed(this, 100)
        }
    }
    private val sessionListener: () -> Unit = {
        // GAP-6: register() fires this synchronously, possibly before
        // the service's start lands — the finish decision therefore
        // goes through RecorderFinishPolicy, which treats a pending
        // start (requested, never seen, no error) as still starting.
        if (NoteRecordingSession.isRecording) sawRecording = true
        renderState()
        val error = NoteRecordingSession.lastError
        if (!isFinishing && RecorderFinishPolicy.shouldFinish(
                isRecording = NoteRecordingSession.isRecording,
                startRequested = started,
                sawRecording = sawRecording,
                hasError = error != null,
            )
        ) {
            error?.let { message(it) }
            finish()
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.activity_note_recorder)
        applyInsets()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // WS12a (C-49): the hint paragraph now lives behind this (i)
        // beside the title; the literal is verbatim (it has no
        // strings.xml entry).
        findViewById<Button>(R.id.recorder_info).setOnClickListener {
            showExplanation(getString(R.string.recording_note),
                "Talk for as long as you like. When you stop, the note is transcribed in the background and saved with its audio.")
        }
        timer = findViewById(R.id.recorder_timer)
        status = findViewById(R.id.recorder_status)
        hint = findViewById(R.id.recorder_hint)
        level = findViewById(R.id.recorder_level)
        saving = findViewById(R.id.recorder_saving)
        stopButton = findViewById(R.id.recorder_stop)
        // Leaving is not stopping: the recording lives in the service,
        // so Back here, the Leave button and the system Back gesture
        // all simply close this window onto it.
        findViewById<Button>(R.id.recorder_back).setOnClickListener { finish() }
        findViewById<Button>(R.id.recorder_leave).setOnClickListener { finish() }
        stopButton.setOnClickListener {
            if (stopping) return@setOnClickListener
            stopping = true
            renderState()
            NoteRecordingService.stop(this)
        }
        renderState()
        if (NoteRecordingSession.isRecording) {
            started = true
        } else if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            begin()
        } else {
            ActivityCompat.requestPermissions(
                this, arrayOf(android.Manifest.permission.RECORD_AUDIO), REQUEST_MIC,
            )
        }
    }

    override fun onResume() {
        super.onResume()
        NoteRecordingSession.register(sessionListener)
        main.post(ticker)
    }

    override fun onPause() {
        main.removeCallbacks(ticker)
        NoteRecordingSession.unregister(sessionListener)
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode != REQUEST_MIC) return
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            begin()
        } else {
            // E11: denial used to be a dead end (a message, then the
            // screen closed). Main's pattern escalates to the app
            // settings page; here the route is offered as the dialog's
            // action, so granting stays one tap away.
            com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                .setTitle("Microphone permission is needed")
                .setMessage("Pellin records notes only when you ask it to, and " +
                    "nothing leaves this phone. Turn the microphone on for " +
                    "Pellin in Settings to record this note.")
                .setNegativeButton("Not now") { _, _ -> finish() }
                .setPositiveButton("Open app settings") { _, _ ->
                    runCatching {
                        startActivity(android.content.Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.parse("package:" + packageName)))
                    }
                    finish()
                }
                .setOnCancelListener { finish() }
                .show()
        }
    }

    /** Renders the current phase; the mapping itself is NoteRecorderPresentation's. */
    private fun renderState() {
        if (!::status.isInitialized) return
        val presentation = NoteRecorderPresentation.forPhase(
            NoteRecorderPresentation.phase(
                isRecording = NoteRecordingSession.isRecording,
                startRequested = started,
                stopping = stopping,
            ),
        )
        status.text = presentation.status
        hint.text = presentation.hint
        stopButton.isEnabled = presentation.stopEnabled
        level.visibility = if (presentation.showLevel) View.VISIBLE else View.GONE
        saving.visibility = if (presentation.showSaving) View.VISIBLE else View.GONE
        timer.setCompoundDrawablesRelativeWithIntrinsicBounds(
            if (presentation.showLiveDot) R.drawable.dot_live else 0, 0, 0, 0,
        )
    }

    private fun begin() {
        started = true
        renderState()
        NoteRecordingService.start(this)
    }

    private companion object {
        const val REQUEST_MIC = 77
    }
}
