package com.flowdictation.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R4 P0 clipping: [DecodePadding] pins — every decode used to be
 * edge-to-edge (first sample = first speech sample, last sample = the
 * instant the segment closed), which starves the recognizer of context
 * for the first and last words. The padded waveform must carry the
 * original samples verbatim, wrapped in pure silence.
 */
class DecodePaddingTest {

    @Test fun padLengthsAre200And300MillisAt16k() {
        assertEquals(3_200, DecodePadding.headSamples(16_000))
        assertEquals(4_800, DecodePadding.tailSamples(16_000))
    }

    @Test fun originalSamplesSitVerbatimInTheMiddle() {
        val samples = FloatArray(1_000) { (it - 500) / 500f }
        val padded = DecodePadding.pad(samples)
        assertEquals(3_200 + samples.size + 4_800, padded.size)
        assertArrayEquals(samples, padded.copyOfRange(3_200, 3_200 + samples.size), 0f)
    }

    @Test fun headAndTailArePureSilence() {
        val samples = FloatArray(512) { 0.5f }
        val padded = DecodePadding.pad(samples)
        assertTrue(padded.copyOfRange(0, 3_200).all { it == 0f })
        assertTrue(padded.copyOfRange(3_200 + samples.size, padded.size).all { it == 0f })
    }

    @Test fun aFinalWordInsideTheOldEdgeToEdgeWindowIsFullyInsideThePaddedOne() {
        // A segment whose last word occupies its final 100 ms: edge-to-edge
        // decode ended the waveform mid-context at the word's last sample;
        // the padded waveform keeps the whole word plus 300 ms after it.
        val word = FloatArray(1_600) { 0.4f }
        val segment = FloatArray(8_000) { 0.3f } + word
        val padded = DecodePadding.pad(segment)
        val wordStart = 3_200 + 8_000
        assertArrayEquals(word, padded.copyOfRange(wordStart, wordStart + word.size), 0f)
        assertEquals(4_800, padded.size - (wordStart + word.size))
    }

    @Test fun emptyInputStaysEmptySoNoAudioGuardsKeepTheirMeaning() {
        val empty = FloatArray(0)
        assertSame(empty, DecodePadding.pad(empty))
    }

    @Test fun padScalesWithSampleRate() {
        val samples = FloatArray(100) { 0.25f }
        val padded = DecodePadding.pad(samples, sampleRate = 8_000)
        assertEquals(1_600 + samples.size + 2_400, padded.size)
        assertArrayEquals(samples, padded.copyOfRange(1_600, 1_600 + samples.size), 0f)
    }
}
