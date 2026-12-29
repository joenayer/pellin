package com.flowdictation.android

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.io.File

/**
 * Background transcription for finished voice notes, via WorkManager.
 *
 * The job is battery-friendly by construction: a [Constraints] battery-not-
 * low requirement, unique work per note (re-recording or retrying replaces
 * rather than duplicates), and no network or charging requirement — a note
 * transcribes on-device whenever the phone has reasonable charge. The
 * worker reads the WAV in 60-second chunks through the existing
 * [Transcriber] so a multi-hour note never loads into memory at once —
 * and, for Whisper, splits each read chunk into ≤25-second decode
 * streams, because the shipped Whisper decoder returns only the first
 * ~30 s window of any one stream (see [NoteChunking]) — then
 * runs the joined transcript through the formatting pipeline
 * ([NoteDocumentFormatter]) and saves the document beside the audio.
 *
 * Failures are not retried automatically: the causes (no speech model
 * installed, unreadable audio) do not fix themselves. The note lands in
 * FAILED with the reason, and the library offers a manual retry.
 */
object NoteTranscription {

    private const val KEY_NOTE_ID = "note_id"
    private const val WORK_TAG = "note_transcription"
    const val CHUNK_SAMPLES = WavFile.SAMPLE_RATE * 60

    fun workName(noteId: Long): String = "note-transcription-$noteId"

    /**
     * BUG-10: writes [text] to a staging file beside [target] and renames
     * the staging file over the target. There is deliberately no delete of
     * the target first: staging and target live in the same directory, so
     * the rename replaces a file target atomically, and if the process
     * dies or the rename fails the previous document is still in place
     * under the name the store index holds. [rename] is a seam for tests.
     * Returns false when the rename did not happen.
     */
    internal fun replaceDocument(
        target: File,
        text: String,
        rename: (File, File) -> Boolean = { from, to -> from.renameTo(to) },
    ): Boolean {
        val staging = File(target.parentFile, target.name + ".tmp")
        staging.writeText(text, Charsets.UTF_8)
        return rename(staging, target)
    }

    fun enqueue(context: Context, noteId: Long) {
        val constraints = Constraints.Builder()
            .setRequiresBatteryNotLow(true)
            .build()
        val request = OneTimeWorkRequestBuilder<NoteTranscriptionWorker>()
            .setConstraints(constraints)
            .setInputData(workDataOf(KEY_NOTE_ID to noteId))
            .addTag(WORK_TAG)
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(workName(noteId), ExistingWorkPolicy.REPLACE, request)
    }

    fun cancel(context: Context, noteId: Long) {
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(workName(noteId))
    }

    class NoteTranscriptionWorker(
        appContext: Context,
        params: WorkerParameters,
    ) : CoroutineWorker(appContext, params) {

        override suspend fun doWork(): Result {
            val noteId = inputData.getLong(KEY_NOTE_ID, 0L)
            if (noteId == 0L) return Result.failure()
            val context = applicationContext
            val store = VoiceNoteStore(context)
            val prefs = Prefs(context)
            var note = store.get(noteId) ?: return Result.success() // deleted meanwhile

            // Normalize to PENDING from any recoverable state, then Start.
            when (note.state) {
                NoteTranscriptionState.PENDING -> Unit
                NoteTranscriptionState.TRANSCRIBING ->
                    note = store.transition(noteId, NoteTranscriptionMachine.Event.Recover) ?: return Result.success()
                NoteTranscriptionState.FAILED ->
                    note = store.transition(noteId, NoteTranscriptionMachine.Event.Retry) ?: return Result.success()
                else -> return Result.success() // RECORDING or READY: not ours to run
            }
            note = store.transition(noteId, NoteTranscriptionMachine.Event.Start) ?: return Result.success()

            val transcriber = Transcriber(context)
            try {
                val modelId = prefs.modelId
                if (!transcriber.ensureLoaded(modelId)) {
                    return fail(store, noteId, transcriber.lastError ?: "The speech model could not be loaded.")
                }
                val audio = store.audioFile(note)
                if (!audio.isFile || audio.length() <= WavFile.HEADER_BYTES) {
                    return fail(store, noteId, "The note's audio file is missing or empty.")
                }
                val raw = transcribeInChunks(transcriber, audio)
                val vocabulary = VocabularyStore(context).load()
                // No snippets are loaded here (R3-12): documents are
                // never snippet-expanded — see NoteDocumentFormatter.
                val document = NoteDocumentFormatter.format(raw, vocabulary, prefs.pipelineSettings)
                if (document.isBlank()) {
                    return fail(store, noteId, "No speech was recognized in this note.")
                }
                val documentName = NoteDocument.documentFileName(noteId)
                writeDocument(File(store.directory(), documentName), document)
                store.update(noteId) { current ->
                    current.copy(
                        documentFileName = documentName,
                        modelId = modelId,
                        title = if (current.title.isBlank()) NoteDocument.deriveTitle(document) else current.title,
                    )
                }
                store.transition(noteId, NoteTranscriptionMachine.Event.Succeed)
                Log.i(TAG, "Transcribed note $noteId with $modelId")
                return Result.success()
            } catch (e: Exception) {
                Log.w(TAG, "Transcription failed for note $noteId", e)
                return fail(store, noteId, NoteFailureText.transcriptionFailure(e))
            } finally {
                transcriber.release()
            }
        }

        private fun transcribeInChunks(transcriber: Transcriber, audio: File): String {
            // Day 13 #1: the decode-stream cap depends on the loaded
            // family — Whisper streams are capped at 25 s so no chunk
            // loses its second half to the ~30 s window; every other
            // family keeps the 60 s units it has always decoded with.
            val kind = ModelCatalog.spec(transcriber.currentModelId ?: "")?.kind
            val run = NoteChunkTranscription(NoteChunking.maxStreamSamples(kind)) { stream ->
                val text = transcriber.transcribe(stream, WavFile.SAMPLE_RATE)
                NoteChunkTranscription.Decoded(text, transcriber.lastDetectedLanguage)
            }
            WavPcmReader(audio).use { reader ->
                while (true) {
                    val chunk = reader.readChunk(CHUNK_SAMPLES) ?: break
                    if (chunk.isEmpty()) break
                    run.accept(chunk)
                }
            }
            val result = run.finish()
            if (result.languageMismatches.isNotEmpty()) {
                // A later chunk reported a different language than the
                // note's pin — the Day-12 failure signature. The pin
                // cannot be enforced inside today's Transcriber (the
                // language is frozen at load; see NoteChunking), so the
                // mismatch is logged, never silently trusted away.
                Log.w(
                    TAG,
                    "Note chunks reported languages differing from the pinned " +
                        "${result.pinnedLanguage} at streams ${result.languageMismatches}",
                )
            }
            return NoteDocumentFormatter.joinChunks(result.parts)
        }

        private fun writeDocument(target: File, text: String) {
            // BUG-10: rename-over via replaceDocument — no pre-delete, so a
            // failure here can never destroy the previous document.
            check(replaceDocument(target, text)) { "Could not save the document." }
        }

        private fun fail(store: VoiceNoteStore, noteId: Long, message: String): Result {
            store.transition(noteId, NoteTranscriptionMachine.Event.Fail, message.take(300))
            return Result.failure()
        }

        private companion object {
            const val TAG = "NoteTranscription"
        }
    }
}
