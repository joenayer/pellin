package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * R2-BUG-04 (= M2-06): voice-note and speaker-label failures stored/showed
 * raw exception text. The user-facing text is now a fixed plain sentence;
 * the exception itself goes to the log only.
 */
class NoteFailureTextR2Test {

    @Test fun transcriptionFailureIsTheFixedPlainSentence() {
        val raw = RuntimeException("sherpa-onnx: create recognizer failed (code 17)")
        val shown = NoteFailureText.transcriptionFailure(raw)
        assertEquals("Transcription did not finish. The audio is kept.", shown)
        assertFalse(shown.contains("sherpa-onnx"))
        assertFalse(shown.contains("code 17"))
    }

    @Test fun speakerLabelsFailureIsTheFixedPlainSentence() {
        val raw = IllegalStateException("/data/app/lib/arm64/libonnxruntime.so: dlopen failed")
        val shown = NoteFailureText.speakerLabelsFailure(raw)
        assertEquals("Speaker labels failed. Try again.", shown)
        assertFalse(shown.contains("dlopen"))
    }

    @Test fun failureTextDoesNotDependOnTheException() {
        assertEquals(
            NoteFailureText.transcriptionFailure(RuntimeException("one")),
            NoteFailureText.transcriptionFailure(IllegalStateException("two")),
        )
        assertEquals(
            NoteFailureText.speakerLabelsFailure(RuntimeException("one")),
            NoteFailureText.speakerLabelsFailure(IllegalStateException("two")),
        )
    }
}
