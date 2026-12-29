package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BUG-02 (W-BUG code audit): [EndSilenceTrim] eats a genuine quiet trailing
 * word.
 *
 * A window counts as speech only at >= 20% of the reference level (the energy
 * mean of the loudest quartile). A sentence-final word spoken softly — the
 * natural volume drop at the end of a sentence — can sit below that floor for
 * its whole duration. trimmedEnd then keeps only PAD_MS (150 ms) past the
 * last LOUD window, cutting the rest of the word before decode: the user
 * loses the end of the sentence (or the surviving 150 ms fragment decodes as
 * a different word) on the batch path.
 *
 * Layout below: 20 loud windows, a short pause, an 8-window (256 ms) quiet
 * final word at 12% of the loud level, then a silence tail. The end of the
 * quiet word must survive the trim. The first test fails on current code;
 * the second is a control that passes before and after any fix.
 */
class EndSilenceTrimQuietTrailingWordTest {
    private val win = OpenPhraseSplitter.WINDOW_SAMPLES // 512

    /** A take whose windows have the given constant amplitudes (RMS = |amp|). */
    private fun take(vararg amps: Float): FloatArray {
        val samples = FloatArray(amps.size * win)
        amps.forEachIndexed { window, amp ->
            for (i in 0 until win) samples[window * win + i] = amp
        }
        return samples
    }

    @Test
    fun quietTrailingWordBelowTheFloorSurvivesTheTrim() {
        val amps = FloatArray(40)
        for (i in 0 until 20) amps[i] = 0.5f // loud sentence body
        // windows 20-21: brief pause (silence)
        for (i in 22 until 30) amps[i] = 0.06f // soft final word, 12% of body level
        // windows 30-39: silence between the word and the stop tap
        val samples = take(*amps)

        val quietWordEnd = 30 * win
        assertTrue(
            "trimmedEnd ${EndSilenceTrim.trimmedEnd(samples)} cuts the quiet final word ending at $quietWordEnd",
            EndSilenceTrim.trimmedEnd(samples) >= quietWordEnd,
        )
    }

    @Test
    fun pureSilenceTailStillTrims() {
        // Control: with no quiet word at all, the tail still trims to the
        // last loud window plus the pad (the phantom fix keeps working).
        val samples = take(
            0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f,
            0f, 0f, 0f, 0f, 0f, 0f,
        )
        assertEquals(6 * win + EndSilenceTrim.padSamples(16_000), EndSilenceTrim.trimmedEnd(samples))
    }
}
