package com.flowdictation.android

/**
 * The import decision for "Transcribe a file" (SEED-5): whether a file the
 * person picked on the Voice Notes screen may become a voice note, and —
 * when it may — the duration and title the new note starts with.
 *
 * WAV only for this round, and only the WAV shape the note transcription
 * worker can read: PCM16, mono, at [WavFile.SAMPLE_RATE] — the exact facts
 * [WavPcmReader] requires when it opens a note's audio. Anything else is
 * refused before a note exists, so the library is unchanged and the person
 * sees [REFUSAL_MESSAGE] instead of a note that could only fail later.
 *
 * Pure, so the decision is JVM-tested without a device
 * (NoteFileImportTest); [VoiceNotesActivity] owns the file copying and
 * asks here. There is no maximum note length to apply: the recorder and
 * the store set none ("a voice note runs as long as it runs" —
 * [NoteRecorder]), so imports take none either.
 */
object NoteFileImport {

    /** The one refusal sentence, shown word for word (SEED-5). */
    const val REFUSAL_MESSAGE = "That file could not be read as a recording. Choose a WAV file."

    sealed interface Decision {
        /** The file may become a note with this duration and title. */
        data class Accept(val durationMs: Long, val title: String) : Decision

        /** Not a readable recording: no note is created. */
        data object Refuse : Decision
    }

    /**
     * Decides from the file's first bytes (its header), its true length in
     * bytes, and the display name reported for the picked file, if any.
     *
     * A header that claims more audio data than the file holds is read the
     * way [WavPcmReader] reads it: the reader stops at the end of the real
     * bytes, so the duration counts the bytes that are actually there, not
     * the claimed count. A header with no audio data behind it — an empty
     * file, a header-only file — is refused: a finished recording with
     * zero length is failed by the recording path too, never transcribed.
     */
    fun decide(headerBytes: ByteArray, fileLength: Long, displayName: String?): Decision {
        if (fileLength <= 0) return Decision.Refuse
        val info = WavFile.parseHeader(headerBytes) ?: return Decision.Refuse
        if (info.sampleRate != WavFile.SAMPLE_RATE || info.channels != 1 || info.bitsPerSample != 16) {
            return Decision.Refuse
        }
        // R13: the byte count must be the reader's own rule
        // ([WavFile.effectiveDataBytes]), not a plain min(): a streamed
        // WAV whose writer never patched the header claims 0 data bytes
        // for a file full of audio, and the reader treats that claim as
        // "everything after the header" — refusing it here rejected
        // files the transcription worker would have read fine.
        val dataBytes = WavFile.effectiveDataBytes(info.dataBytes, fileLength, info.dataOffset)
        if (dataBytes <= 0) return Decision.Refuse
        val durationMs = WavFile.durationMsForDataBytes(dataBytes)
        if (durationMs <= 0) return Decision.Refuse
        return Decision.Accept(durationMs = durationMs, title = titleFor(displayName))
    }

    /**
     * The note's starting title: the picked file's display name without
     * its extension ("Team call.wav" → "Team call"). A missing or blank
     * name gives an empty title, so the library falls back to the existing
     * untitled-note naming (the recording date — [NoteDocument.displayTitle]).
     * A kept title is not overwritten by transcription: the worker only
     * derives a title for a note whose title is blank.
     */
    fun titleFor(displayName: String?): String {
        val name = displayName?.trim().orEmpty()
        if (name.isEmpty()) return ""
        val dot = name.lastIndexOf('.')
        // A dot at position 0 leaves no stem at all (see below).
        val stem = if (dot > 0) name.substring(0, dot).trim() else if (dot == 0) "" else name
        // R13 (wave 2): a name that is only an extension (".wav") — or
        // whose stem is only dots ("..wav") — has no name in it at all;
        // the old code returned the extension itself as the title, so
        // the note was titled ".wav" instead of falling back to the
        // recording-date naming an empty title selects.
        return if (stem.isEmpty() || stem.all { it == '.' }) "" else stem
    }
}
