package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecorderPresentationTest {
    @Test fun onlyActiveCaptureUsesLiveBandAndOffersPauseOrResume() {
        for (state in listOf(DictState.IDLE, DictState.PREPARING, DictState.TRANSCRIBING, DictState.DISCARDING)) {
            val presentation = RecorderPresentation.forState(state)
            assertFalse("$state keeps a neutral band", presentation.live)
            assertFalse("$state has no pause control", presentation.showPauseAction)
        }
        val listening = RecorderPresentation.forState(DictState.RECORDING)
        assertTrue(listening.live)
        assertTrue(listening.showPauseAction)
        assertEquals("Pause", listening.pauseAction)

        val paused = RecorderPresentation.forState(DictState.RECORDING, paused = true)
        assertFalse(paused.live)
        assertTrue(paused.showPauseAction)
        assertEquals("Resume", paused.pauseAction)
    }

    @Test fun stateWordsDoNotSuggestFakeProgress() {
        assertEquals("Ready to record", RecorderPresentation.forState(DictState.IDLE).status)
        assertEquals("Review your text", RecorderPresentation.forState(DictState.IDLE, hasTranscript = true).status)
        assertEquals(
            "Review your text",
            RecorderPresentation.forState(DictState.IDLE, modelReady = false, hasTranscript = true).status,
        )
        assertEquals("Preparing microphone\u2026", RecorderPresentation.forState(DictState.PREPARING).status)
        assertEquals("Listening", RecorderPresentation.forState(DictState.RECORDING).status)
        assertEquals("Paused", RecorderPresentation.forState(DictState.RECORDING, paused = true).status)
        assertEquals("Transcribing\u2026", RecorderPresentation.forState(DictState.TRANSCRIBING).status)
        assertEquals("Discarding\u2026", RecorderPresentation.forState(DictState.DISCARDING).status)
        assertEquals("No speech model installed", RecorderPresentation.forState(DictState.IDLE, modelReady = false).status)
    }
}
