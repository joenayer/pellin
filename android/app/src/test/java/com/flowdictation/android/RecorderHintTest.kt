package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class RecorderHintTest {
    @Test fun idleWithModelReadyNeverPointsAtTheSetupCard() {
        // F-01: after setup completes, the hint must describe recording,
        // not the setup-card jump the (now enabled) disc no longer does.
        val tapHint = RecorderHint.forState(DictState.IDLE, modelReady = true, holdToTalk = false)
        assertEquals("Tap to start. Tap again to finish.", tapHint)
        assertFalse(tapHint.contains("setup card"))
        val holdHint = RecorderHint.forState(DictState.IDLE, modelReady = true, holdToTalk = true)
        assertEquals("Press and hold. Release to finish.", holdHint)
        assertFalse(holdHint.contains("setup card"))
    }

    @Test fun idleWithoutModelStillPointsAtTheSetupCard() {
        assertEquals(
            "The speech model isn't ready yet. Tap the disc to jump to its setup card.",
            RecorderHint.forState(DictState.IDLE, modelReady = false, holdToTalk = false),
        )
        // The not-ready reason outranks the hold-to-talk wording.
        assertEquals(
            "The speech model isn't ready yet. Tap the disc to jump to its setup card.",
            RecorderHint.forState(DictState.IDLE, modelReady = false, holdToTalk = true),
        )
    }

    @Test fun recordingHintsAreUnchanged() {
        assertEquals(
            "Tap the record button to finish. Recordings stop at 5 minutes.",
            RecorderHint.forState(DictState.RECORDING, modelReady = true, holdToTalk = false),
        )
        assertEquals(
            "Release to finish. Recordings stop at 5 minutes.",
            RecorderHint.forState(DictState.RECORDING, modelReady = true, holdToTalk = true),
        )
    }

    @Test fun busyStatesFallBackToThePlainIdleWording() {
        // Non-idle, non-recording states keep today's fallthrough text.
        assertEquals(
            "Tap to start. Tap again to finish.",
            RecorderHint.forState(DictState.PREPARING, modelReady = true, holdToTalk = false),
        )
        assertEquals(
            "Press and hold. Release to finish.",
            RecorderHint.forState(DictState.TRANSCRIBING, modelReady = true, holdToTalk = true),
        )
    }
}
