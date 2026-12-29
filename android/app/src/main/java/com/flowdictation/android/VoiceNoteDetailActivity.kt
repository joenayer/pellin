package com.flowdictation.android

import android.content.Intent
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.core.content.FileProvider
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.DateFormat
import java.util.Date

/**
 * One voice note: read the document, play the recording, share either,
 * retry a failed transcription, or delete both files.
 */
class VoiceNoteDetailActivity : FlowActivity() {
    private lateinit var store: VoiceNoteStore
    private var noteId: Long = 0L
    private var note: VoiceNote? = null
    private var player: MediaPlayer? = null
    private var showingSpeakers = false
    private lateinit var playButton: MaterialButton
    private lateinit var speakersButton: Button
    private lateinit var speakersStatus: TextView
    private lateinit var speakersOffHint: TextView
    // H4: the position playback resumes from — kept fresh by
    // positionTicker while playing, saved across recreation, and
    // clamped to the note's duration by the playback presentation.
    private var resumePositionMs: Int = 0
    private var playbackCompleted: Boolean = false
    private val positionTicker = object : Runnable {
        override fun run() {
            val media = player ?: return
            resumePositionMs = runCatching { media.currentPosition }
                .getOrDefault(resumePositionMs)
            main.postDelayed(this, POSITION_TICK_MS)
        }
    }
    private val speakerJobListener: () -> Unit = {
        if (MeetingSpeakerJob.runningNoteId == noteId || !MeetingSpeakerJob.isRunning) reload()
    }
    private val main = Handler(Looper.getMainLooper())
    private val refresher = object : Runnable {
        override fun run() {
            val current = note
            reload()
            if (current != null && !NoteTranscriptionMachine.isSettled(current.state)) {
                main.postDelayed(this, REFRESH_MS)
            }
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.activity_voice_note_detail)
        applyInsets()
        store = VoiceNoteStore(this)
        noteId = intent.getLongExtra(EXTRA_NOTE_ID, 0L)
        // H4: rotation restores the playback POSITION (never autoplay —
        // VoiceNotePlaybackPresentation.shouldAutoResume is false).
        resumePositionMs = state?.getInt(KEY_RESUME_POSITION_MS, 0) ?: 0
        playButton = findViewById(R.id.detail_play)
        speakersButton = findViewById(R.id.detail_speakers)
        speakersStatus = findViewById(R.id.detail_speakers_status)
        speakersOffHint = findViewById(R.id.detail_speakers_off_hint)
        findViewById<Button>(R.id.back).setOnClickListener { finish() }
        playButton.setOnClickListener { togglePlayback() }
        speakersButton.setOnClickListener { onSpeakersClicked() }
        findViewById<Button>(R.id.detail_retry).setOnClickListener { retryTranscription() }
        findViewById<Button>(R.id.detail_share_document).setOnClickListener { shareDocument() }
        findViewById<Button>(R.id.detail_share_audio).setOnClickListener { shareAudio() }
        findViewById<Button>(R.id.detail_delete).setOnClickListener { confirmDelete() }
    }

    override fun onResume() {
        super.onResume()
        MeetingSpeakerJob.register(speakerJobListener)
        reload()
        main.postDelayed(refresher, REFRESH_MS)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_RESUME_POSITION_MS, resumePositionMs)
    }

    override fun onPause() {
        main.removeCallbacks(refresher)
        MeetingSpeakerJob.unregister(speakerJobListener)
        stopPlayback()
        super.onPause()
    }

    override fun onDestroy() {
        stopPlayback()
        super.onDestroy()
    }

    private fun reload() {
        val current = store.get(noteId)
        if (current == null) {
            finish()
            return
        }
        note = current
        // H4: a restored position past this note's end is a finished
        // note, not a seek target — clamp it when the note is known.
        resumePositionMs = VoiceNotePlaybackPresentation.restoredPosition(
            resumePositionMs, current.durationMs,
        )
        findViewById<TextView>(R.id.detail_title).text = NoteDocument.displayTitle(current)
        findViewById<TextView>(R.id.detail_meta).text =
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(current.createdMs)) +
                (if (current.durationMs > 0) " · " + NoteDocument.durationLabel(current.durationMs) else "")
        setDocumentText(documentText(current), landed = current.state == NoteTranscriptionState.READY)
        val retry = findViewById<Button>(R.id.detail_retry)
        retry.visibility = if (NoteTranscriptionMachine.canRetry(current.state)) View.VISIBLE else View.GONE
        retry.text = if (current.state == NoteTranscriptionState.READY) "Transcribe again" else "Retry transcription"
        playButton.isEnabled = store.audioFile(current).isFile

        // Experimental speaker labels (Developer setting): the button runs
        // the job, then toggles between the plain and labelled documents.
        val speakersFile = store.speakersDocumentFile(current)
        val hasSpeakers = speakersFile?.isFile == true
        if (showingSpeakers && !hasSpeakers) showingSpeakers = false
        val experimental = Prefs(this).meetingSpeakersEnabled
        // N-23: with the switch off the action above is hidden entirely,
        // so say where the feature lives instead of leaving no trace of
        // it. The switch is "Meeting speaker labels" in Settings, under
        // Advanced (Experimental group). Shown only while it is off;
        // when it is on, this line is gone and the action shows as before.
        speakersOffHint.visibility = if (experimental) View.GONE else View.VISIBLE
        speakersButton.visibility =
            if (experimental && current.state != NoteTranscriptionState.RECORDING) View.VISIBLE else View.GONE
        speakersButton.text = ReviewLabels.speakersToggleLabel(showingSpeakers, hasSpeakers)
            ?: getString(R.string.identify_speakers)
        // H6: the toggle's current state at a glance — the button names
        // its target, the state description names what is on screen.
        speakersButton.contentDescription =
            "${ReviewLabels.documentKindLabel(showingSpeakers)} is showing. " +
                speakersButton.text
        speakersButton.isEnabled = !MeetingSpeakerJob.isRunning
        val jobActive = MeetingSpeakerJob.isRunning && MeetingSpeakerJob.runningNoteId == current.id
        // A finished run's final sentence (success summary or failure
        // reason) belongs to the note it ran for, keyed by id so another
        // note's outcome never shows here.
        val jobFinished = !MeetingSpeakerJob.isRunning && MeetingSpeakerJob.status.isNotBlank() &&
            MeetingSpeakerJob.lastFinishedNoteId == current.id
        val showSpeakersStatus = experimental && (jobActive || jobFinished)
        speakersStatus.visibility = if (showSpeakersStatus) View.VISIBLE else View.GONE
        if (showSpeakersStatus) {
            // H3: the job's status through the meeting-progress
            // presentation, so a stalled job says so instead of the
            // last hopeful step sitting on screen forever.
            speakersStatus.text = MeetingProgressPresentation.displayText(
                MeetingSpeakerJob.status,
                MeetingSpeakerJob.isRunning,
                MeetingSpeakerJob.progressStalled(),
            )
        }
    }

    private fun onSpeakersClicked() {
        val current = note ?: return
        val speakersFile = store.speakersDocumentFile(current)
        if (speakersFile?.isFile == true) {
            showingSpeakers = !showingSpeakers
            reload()
        } else {
            MeetingSpeakerJob.run(this, current.id)
            reload()
        }
    }

    /**
     * I-081: when a transcription lands while the user is reading the
     * placeholder, the document crossfades (opacity only, 150ms total,
     * cubic-bezier(0.23, 1, 0.32, 1)) instead of swapping in one frame.
     * Reduced motion (animators off) and every other text change keep
     * today's instant swap.
     */
    private var documentWasReady = false
    private var documentGeneration = 0

    private fun setDocumentText(text: String, landed: Boolean) {
        val view = findViewById<TextView>(R.id.detail_document)
        val wasReady = documentWasReady
        documentWasReady = landed
        val generation = ++documentGeneration
        if (!landed || wasReady || view.text.toString() == text ||
            !android.animation.ValueAnimator.areAnimatorsEnabled()
        ) {
            view.animate().cancel()
            view.alpha = 1f
            view.text = text
            return
        }
        val curve = android.view.animation.PathInterpolator(0.23f, 1f, 0.32f, 1f)
        view.animate().cancel()
        view.animate().alpha(0f).setDuration(75).setInterpolator(curve)
            .withEndAction {
                // A newer setDocumentText supersedes this swap (its own
                // update already landed, or is fading on its own).
                if (generation != documentGeneration) return@withEndAction
                view.text = text
                view.animate().alpha(1f).setDuration(75).setInterpolator(curve).start()
            }
            .start()
    }

    private fun documentText(current: VoiceNote): String {
        if (showingSpeakers) {
            val speakers = store.speakersDocumentFile(current)
            if (speakers != null && speakers.isFile) return speakers.readText(Charsets.UTF_8)
        }
        val doc = store.documentFile(current)
        if (current.state == NoteTranscriptionState.READY && doc != null && doc.isFile) {
            return doc.readText(Charsets.UTF_8)
        }
        return when (current.state) {
            NoteTranscriptionState.RECORDING -> "This note is still recording."
            NoteTranscriptionState.PENDING -> "Waiting to transcribe. Transcription starts when the battery is not low. The document appears here when it is done."
            NoteTranscriptionState.TRANSCRIBING -> "Transcribing in the background. The document appears here when it is done."
            NoteTranscriptionState.FAILED ->
                "Transcription did not finish. The audio is kept. " +
                    "Tap “Retry transcription” below to try again." +
                    // The generic catch-all failure stores that same first
                    // sentence; showing it twice would read as a stutter.
                    (current.error?.takeUnless { it == NoteFailureText.TRANSCRIPTION_FAILED }
                        ?.let { "\n\n$it" } ?: "")
            NoteTranscriptionState.READY -> "The document file is missing."
        }
    }

    private fun togglePlayback() {
        val current = note ?: return
        if (player != null) {
            stopPlayback()
            return
        }
        val audio = store.audioFile(current)
        if (!audio.isFile) {
            message("The audio file is missing.")
            return
        }
        val media = MediaPlayer()
        try {
            media.setDataSource(audio.absolutePath)
            media.setOnCompletionListener {
                // H4: a completed note starts over next time.
                playbackCompleted = true
                stopPlayback()
            }
            media.setOnErrorListener { _, _, _ -> stopPlayback(); true }
            media.prepare()
            if (resumePositionMs > 0) media.seekTo(resumePositionMs)
            media.start()
            player = media
            // H4: the button is a function of the player state, from
            // the playback presentation — never set independently.
            playButton.text = VoiceNotePlaybackPresentation.buttonLabel(playing = true)
            playButton.setIconResource(R.drawable.wi_stop)
            main.post(positionTicker)
        } catch (e: Exception) {
            runCatching { media.release() }
            message("Could not play this note.")
        }
    }

    private fun stopPlayback() {
        val media = player ?: return
        player = null
        main.removeCallbacks(positionTicker)
        // H4: keep the position for the next Play (the ticker keeps it
        // fresh; snapshot once more before release) — unless the note
        // played to completion, which resets it to the start.
        resumePositionMs = if (playbackCompleted) {
            VoiceNotePlaybackPresentation.positionAfterCompletion()
        } else {
            runCatching { media.currentPosition }.getOrDefault(resumePositionMs)
        }
        playbackCompleted = false
        runCatching { if (media.isPlaying) media.stop() }
        runCatching { media.release() }
        if (!isFinishing) {
            playButton.text = VoiceNotePlaybackPresentation.buttonLabel(playing = false)
            playButton.setIconResource(R.drawable.wi_play)
        }
    }

    private fun retryTranscription() {
        val current = note ?: return
        // E5: re-transcribing a finished note replaces the document
        // the user may already have shared — that costs one confirm,
        // named as a replacement. Retrying a failed/waiting note keeps
        // its one-tap path.
        if (current.state == NoteTranscriptionState.READY) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Transcribe again?")
                .setMessage("The current document will be replaced by the new " +
                    "transcription. The recording itself is kept.")
                .setNegativeButton("Keep current document", null)
                .setPositiveButton("Transcribe again") { _, _ -> enqueueRetry(current) }
                .show()
            return
        }
        enqueueRetry(current)
    }

    private fun enqueueRetry(current: VoiceNote) {
        if (store.transition(current.id, NoteTranscriptionMachine.Event.Retry) == null) {
            message("This note cannot be transcribed again right now.")
            return
        }
        NoteTranscription.enqueue(this, current.id)
        message("Transcription queued.")
        reload()
        main.postDelayed(refresher, REFRESH_MS)
    }

    private fun shareDocument() {
        val current = note ?: return
        // Share whichever document is on screen: the speaker transcript when
        // it is being viewed, otherwise the plain document.
        if (showingSpeakers) {
            val speakers = store.speakersDocumentFile(current)
            if (speakers != null && speakers.isFile) {
                val text = NoteDocument.composeForExport(current, speakers.readText(Charsets.UTF_8))
                if (!TextOutput.share(this, text)) message(ExportConvention.SHARE_DOCUMENT_FAILURE)
                return
            }
        }
        val doc = store.documentFile(current)
        if (current.state != NoteTranscriptionState.READY || doc == null || !doc.isFile) {
            message("There is no document yet. Transcription must finish first.")
            return
        }
        val text = NoteDocument.composeForExport(current, doc.readText(Charsets.UTF_8))
        if (!TextOutput.share(this, text)) message(ExportConvention.SHARE_DOCUMENT_FAILURE)
    }

    private fun shareAudio() {
        val current = note ?: return
        val audio = store.audioFile(current)
        if (!audio.isFile) {
            message("The audio file is missing.")
            return
        }
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", audio)
            val intent = Intent(Intent.ACTION_SEND)
                .setType("audio/wav")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(intent, null))
        } catch (e: Exception) {
            message(ExportConvention.SHARE_AUDIO_FAILURE)
        }
    }

    private fun confirmDelete() {
        val current = note ?: return
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete this voice note?")
            .setMessage("The recording and its document will be deleted from this phone. Share or export them first to keep a copy.")
            .setNegativeButton("Keep", null)
            .setPositiveButton("Delete") { _, _ ->
                NoteTranscription.cancel(this, current.id)
                runCatching { store.delete(current.id) }
                    .onSuccess { finish() }
                    .onFailure { message("Could not delete this note. Try again.") }
            }
            .show().emphasize(android.content.DialogInterface.BUTTON_NEGATIVE)
    }

    companion object {
        const val EXTRA_NOTE_ID = "note_id"
        private const val REFRESH_MS = 2000L
        private const val POSITION_TICK_MS = 500L
        private const val KEY_RESUME_POSITION_MS = "resume_position_ms"
    }
}
