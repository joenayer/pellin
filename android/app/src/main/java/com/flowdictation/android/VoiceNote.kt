package com.flowdictation.android

/**
 * Transcription lifecycle of a long voice note (see [NoteTranscriptionMachine]
 * for the allowed transitions). RECORDING is persisted so a process death
 * mid-recording leaves a recoverable note instead of an orphan audio file.
 */
enum class NoteTranscriptionState {
    RECORDING,
    PENDING,
    TRANSCRIBING,
    READY,
    FAILED,
}

/**
 * One long voice note: the recording plus, once background transcription has
 * run, a formatted document. The audio and document live as files in the
 * notes directory (see [VoiceNoteStore]); this record is only the metadata.
 *
 * [title] is empty until transcription derives one from the words (or the
 * person renames the note); the UI falls back to the recording date.
 * [documentFileName] is null until the note is READY. [error] holds the last
 * transcription failure in plain words, for the library row and detail page.
 */
data class VoiceNote(
    val id: Long,
    val createdMs: Long,
    val durationMs: Long,
    val title: String = "",
    val audioFileName: String,
    val documentFileName: String? = null,
    val state: NoteTranscriptionState = NoteTranscriptionState.PENDING,
    val error: String? = null,
    val modelId: String = "",
    val attempts: Int = 0,
    /** Experimental meeting speaker labels document, once produced. */
    val speakersDocumentFileName: String? = null,
)
