package com.flowdictation.android

/**
 * The fixed, plain sentences shown when a voice note's transcription or
 * its speaker labels fail (R2-BUG-04). Raw exception text never reaches a
 * stored note error or a status line: it goes to the log only, and the
 * person sees one of these sentences instead. Prepared, already-plain
 * failure reasons built inside the app do not pass through here.
 */
internal object NoteFailureText {

    const val TRANSCRIPTION_FAILED = "Transcription did not finish. The audio is kept."
    const val SPEAKER_LABELS_FAILED = "Speaker labels failed. Try again."

    fun transcriptionFailure(error: Throwable): String = TRANSCRIPTION_FAILED

    fun speakerLabelsFailure(error: Throwable): String = SPEAKER_LABELS_FAILED
}
