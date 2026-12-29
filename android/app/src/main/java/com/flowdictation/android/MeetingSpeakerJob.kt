package com.flowdictation.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Experimental meeting speaker labels for a finished voice note
 * (Developer setting, off by default): downloads the diarization models if
 * needed, diarizes the note's audio, transcribes each speaker turn with
 * the existing recognizer, and saves a speaker-labelled document beside
 * the plain one. Process-owned like [ModelImportJob]; the note itself is
 * never modified except for gaining its speakers document.
 *
 * Honest limits of this increment (see roadmap/MEETING-RECORDER-DESIGN.md):
 * notes up to [MAX_DURATION_MS] only — diarization takes the whole file in
 * memory — and clusters are named from an enrolled voice profile only when
 * one exists that this extractor produced; today enrollment still ships
 * the placeholder verifier, so in practice everyone is "Speaker N" until
 * real enrollment lands.
 */
object MeetingSpeakerJob {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val listeners = mutableSetOf<() -> Unit>()
    private val cancellation = AtomicBoolean(false)

    // H3: progress clock for MeetingProgressPresentation's stalled
    // state — fed by every status the job posts, read by the detail
    // screen through progressStalled().
    private val progressTracker = MeetingProgressTracker()

    @Volatile var isRunning = false
        private set
    @Volatile var status = ""
        private set
    @Volatile var runningNoteId: Long = 0L
        private set

    /** The note whose run most recently finished (any outcome), so its
     * final status sentence can be shown on that note's page only. */
    @Volatile var lastFinishedNoteId: Long = 0L
        private set

    const val MAX_DURATION_MS = 30 * 60 * 1000L

    private const val TAG = "MeetingSpeakerJob"

    fun register(listener: () -> Unit) { listeners.add(listener); listener() }
    fun unregister(listener: () -> Unit) { listeners.remove(listener) }

    private fun update(message: String, running: Boolean) {
        status = message
        isRunning = running
        progressTracker.onStatus(message, running, System.currentTimeMillis())
        listeners.toList().forEach { it() }
    }

    /** H3: true when the running job has posted no new progress within the stall window. */
    fun progressStalled(nowMs: Long = System.currentTimeMillis()): Boolean =
        isRunning && progressTracker.isStalled(nowMs)

    fun cancel() {
        if (isRunning) cancellation.set(true)
    }

    fun run(context: Context, noteId: Long) {
        if (isRunning) return
        val app = context.applicationContext
        val store = VoiceNoteStore(app)
        val note = store.get(noteId) ?: return
        if (note.state == NoteTranscriptionState.RECORDING) {
            lastFinishedNoteId = noteId
            update("Finish the recording first.", false)
            return
        }
        val audio = store.audioFile(note)
        if (!audio.isFile) {
            lastFinishedNoteId = noteId
            update("The note's audio file is missing.", false)
            return
        }
        if (note.durationMs > MAX_DURATION_MS) {
            lastFinishedNoteId = noteId
            update("Speaker labels are limited to notes up to 30 minutes for now.", false)
            return
        }
        cancellation.set(false)
        runningNoteId = noteId
        update("Preparing speaker labels…", true)
        worker.execute {
            val outcome = runCatching { produce(app, store, note.id, audio) }
            main.post {
                runningNoteId = 0L
                lastFinishedNoteId = noteId
                outcome.fold(
                    { summary -> update(summary, false) },
                    { error ->
                        if (cancellation.get()) {
                            update("Speaker labels cancelled.", false)
                        } else {
                            Log.w(TAG, "Speaker labels failed for note $noteId", error)
                            update(NoteFailureText.speakerLabelsFailure(error), false)
                        }
                    },
                )
            }
        }
    }

    /** Returns the completion summary. Throws with a plain-words reason. */
    private fun produce(app: Context, store: VoiceNoteStore, noteId: Long, audio: File): String {
        val models = DiarizationModels(app)
        models.downloadMissing(cancellation::get) { message ->
            main.post { if (!cancellation.get()) update(message, true) }
        }
        check(!cancellation.get()) { "Cancelled" }

        main.post { update("Reading the recording…", true) }
        val samples = readAllSamples(audio)
        check(samples.isNotEmpty()) { "The recording is empty." }

        val diarizer = MeetingDiarizer(models)
        main.post { update("Finding who spoke when…", true) }
        val segments = diarizer.diarize(samples)
        check(!cancellation.get()) { "Cancelled" }
        val turns = MeetingTranscript.turns(segments)
        check(turns.isNotEmpty()) { "No speech turns were found." }

        // Name clusters from an enrolled profile when one exists that this
        // extractor produced (none can exist yet — enrollment is still the
        // placeholder — so this normally yields no names, by design).
        val names = runCatching {
            val profile = VoiceProfileStore(app).load()
            if (profile == null) {
                emptyMap()
            } else {
                val centroids = turns.map { it.speaker }.distinct().associateWith { speaker ->
                    diarizer.centroidEmbedding(samples, segments, speaker)
                }.filterValues { it != null }.mapValues { it.value!! }
                MeetingSpeakerNamer.nameSpeakers(
                    centroids, listOf("Me" to profile), MeetingDiarizer.VERIFIER_ID,
                )
            }
        }.getOrDefault(emptyMap())

        val prefs = Prefs(app)
        val transcriber = Transcriber(app)
        try {
            check(transcriber.ensureLoaded(prefs.modelId)) {
                transcriber.lastError ?: "The speech model could not be loaded."
            }
            val vocabulary = VocabularyStore(app).load()
            val turnSettings = prefs.pipelineSettings.copy(commands = false)
            val texts = turns.mapIndexed { index, turn ->
                check(!cancellation.get()) { "Cancelled" }
                main.post { update("Transcribing turn ${index + 1} of ${turns.size}…", true) }
                val slice = MeetingDiarizer.slice(samples, turn.startSec, turn.endSec, WavFile.SAMPLE_RATE)
                val raw = if (slice.isEmpty()) "" else runCatching {
                    transcriber.transcribe(slice, WavFile.SAMPLE_RATE)
                }.getOrDefault("")
                NoteDocumentFormatter.format(raw, vocabulary, turnSettings)
            }
            val document = MeetingTranscript.render(turns, texts, names)
            check(document.isNotBlank()) { "No speech was recognized in any turn." }
            val fileName = NoteDocument.speakersFileName(noteId)
            val target = File(store.directory(), fileName)
            // BUG-10: rename-over via NoteTranscription.replaceDocument —
            // no pre-delete, so a failure here can never destroy the
            // previous speakers document.
            check(NoteTranscription.replaceDocument(target, document)) {
                "Could not save the speaker transcript."
            }
            store.update(noteId) { it.copy(speakersDocumentFileName = fileName) }
            val kept = MeetingTranscript.keptTurns(turns, texts)
            val speakers = kept.map { it.first.speaker }.distinct().size
            return "Speaker labels ready: $speakers speaker${if (speakers == 1) "" else "s"}, ${kept.size} turns."
        } finally {
            transcriber.release()
        }
    }

    private fun readAllSamples(audio: File): FloatArray {
        val chunks = ArrayList<FloatArray>()
        var total = 0
        WavPcmReader(audio).use { reader ->
            while (true) {
                val chunk = reader.readChunk(NoteTranscription.CHUNK_SAMPLES) ?: break
                if (chunk.isEmpty()) break
                chunks.add(chunk)
                total += chunk.size
            }
        }
        val all = FloatArray(total)
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(all, offset)
            offset += chunk.size
        }
        return all
    }
}
