package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class EndSilenceTrimTest {
    private val win = OpenPhraseSplitter.WINDOW_SAMPLES // 512
    private val pad = EndSilenceTrim.padSamples(16_000) // 2400

    /** A take whose windows have the given constant amplitudes (RMS = |amp|). */
    private fun take(vararg amps: Float): FloatArray {
        val samples = FloatArray(amps.size * win)
        amps.forEachIndexed { window, amp ->
            for (i in 0 until win) samples[window * win + i] = amp
        }
        return samples
    }

    @Test fun padIs150msAt16k() {
        assertEquals(2_400, pad)
    }

    @Test fun silenceTailTrimsToLastSpeechPlusPad() {
        val samples = take(0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0f, 0f, 0f, 0f, 0f, 0f)
        assertEquals(6 * win + pad, EndSilenceTrim.trimmedEnd(samples))
        assertEquals(6 * win + pad, EndSilenceTrim.trim(samples).size)
    }

    @Test fun quietTailBelowTheFloorTrimsToo() {
        val samples = take(0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.05f, 0.05f, 0.05f, 0.05f, 0.05f, 0.05f)
        assertEquals(6 * win + pad, EndSilenceTrim.trimmedEnd(samples))
    }

    @Test fun audibleTailAboveTheFloorIsKept() {
        // A tail at 0.2 against 0.5 speech is audible content, not silence:
        // the floor (20% of the reference) leaves it untouched.
        val samples = take(0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.2f, 0.2f, 0.2f, 0.2f, 0.2f, 0.2f)
        assertEquals(samples.size, EndSilenceTrim.trimmedEnd(samples))
        assertSame(samples, EndSilenceTrim.trim(samples))
    }

    @Test fun allSpeechNeverTrims() {
        val samples = take(0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f)
        assertEquals(samples.size, EndSilenceTrim.trimmedEnd(samples))
    }

    @Test fun speechAfterSilenceIsNeverEaten() {
        // Only the tail AFTER the last speech window may go.
        val samples = take(0.5f, 0.5f, 0.5f, 0f, 0f, 0f, 0.5f, 0.5f, 0.5f)
        assertEquals(samples.size, EndSilenceTrim.trimmedEnd(samples))
    }

    @Test fun allSilenceKeepsThePadInsteadOfEmptyingTheTake() {
        val samples = take(0f, 0f, 0f, 0f, 0f, 0f)
        assertEquals(pad, EndSilenceTrim.trimmedEnd(samples))
    }

    @Test fun takeShorterThanThePadIsUntouched() {
        val samples = FloatArray(1_000) { 0.5f }
        assertEquals(samples.size, EndSilenceTrim.trimmedEnd(samples))
    }
}
