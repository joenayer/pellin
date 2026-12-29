package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenPhraseSplitterTest {
    // 4 windows soft / 6 windows hard, 3-window lookback keeps cases readable.
    private fun splitter() = OpenPhraseSplitter(
        softLimitSamples = 4 * WIN,
        hardLimitSamples = 6 * WIN,
        lookbackWindows = 3,
    )

    private fun feed(splitter: OpenPhraseSplitter, vararg rmsValues: Float) {
        for (rms in rmsValues) splitter.onWindowFed(rms, WIN)
    }

    @Test
    fun neverSplitsBeforeTheSoftLimit() {
        val splitter = splitter()
        feed(splitter, 0.9f, 0.8f, 0.7f)
        assertFalse(splitter.shouldSplitBefore(0.0f))
        assertEquals(3 * WIN, splitter.openSamples)
    }

    @Test
    fun splitsAtTheQuietestTrailingWindowAfterTheSoftLimit() {
        val splitter = splitter()
        feed(splitter, 0.9f, 0.8f, 0.7f, 0.6f)
        assertFalse(splitter.shouldSplitBefore(0.65f))
        assertTrue(splitter.shouldSplitBefore(0.6f))
        assertTrue(splitter.shouldSplitBefore(0.1f))
    }

    @Test
    fun lookbackForgetsOldQuietWindows() {
        val splitter = splitter()
        // The 0.01 window falls out of the 3-window lookback.
        feed(splitter, 0.01f, 0.9f, 0.9f, 0.9f)
        assertTrue(splitter.shouldSplitBefore(0.5f))
    }

    @Test
    fun hardLimitSplitsEvenWithoutAQuietWindow() {
        val splitter = splitter()
        feed(splitter, 0.9f, 0.9f, 0.9f, 0.9f, 0.9f)
        assertFalse(splitter.shouldSplitBefore(0.95f))
        splitter.onWindowFed(0.9f, WIN)
        assertTrue(splitter.shouldSplitBefore(0.95f))
    }

    @Test
    fun closingAPhraseRestartsTheBoundAndResetClearsHistory() {
        val splitter = splitter()
        feed(splitter, 0.9f, 0.8f, 0.7f, 0.6f)
        assertTrue(splitter.shouldSplitBefore(0.1f))
        splitter.onPhraseClosed()
        assertEquals(0, splitter.openSamples)
        assertFalse(splitter.shouldSplitBefore(0.1f))
        feed(splitter, 0.9f, 0.9f, 0.9f, 0.9f, 0.9f, 0.9f)
        assertTrue(splitter.shouldSplitBefore(0.95f))
        splitter.reset()
        assertEquals(0, splitter.openSamples)
        assertFalse(splitter.shouldSplitBefore(0.95f))
    }

    @Test
    fun silenceBeforeSpeechDoesNotCountTowardTheBound() {
        val splitter = splitter()
        // Five quiet windows with no open phrase, then speech starts.
        repeat(5) { splitter.onWindowFed(0.01f, WIN, speechOpen = false) }
        assertEquals(0, splitter.openSamples)
        feed(splitter, 0.9f, 0.9f, 0.9f)
        assertEquals(3 * WIN, splitter.openSamples)
        assertFalse(splitter.shouldSplitBefore(0.95f))
        // A pause that closes the phrase restarts the count.
        splitter.onWindowFed(0.01f, WIN, speechOpen = false)
        assertEquals(0, splitter.openSamples)
    }

    @Test
    fun windowRmsMatchesHandComputedValues() {
        assertEquals(0f, OpenPhraseSplitter.windowRms(FloatArray(0)), 0f)
        assertEquals(0.5f, OpenPhraseSplitter.windowRms(floatArrayOf(0.5f, -0.5f)), 1e-6f)
        assertEquals(0f, OpenPhraseSplitter.windowRms(FloatArray(512)), 0f)
        // Padded final window: zeros past the real count must not dilute RMS.
        assertEquals(
            0.5f,
            OpenPhraseSplitter.windowRms(floatArrayOf(0.5f, -0.5f, 0f, 0f), 2),
            1e-6f,
        )
        assertEquals(0f, OpenPhraseSplitter.windowRms(floatArrayOf(1f), 0), 0f)
    }

    @Test
    fun recognizerThreadsAreHalfTheCoresClampedToTwoThroughFour() {
        assertEquals(2, recognizerThreadCount(0))
        assertEquals(2, recognizerThreadCount(1))
        assertEquals(2, recognizerThreadCount(2))
        assertEquals(2, recognizerThreadCount(4))
        assertEquals(3, recognizerThreadCount(6))
        assertEquals(4, recognizerThreadCount(8))
        assertEquals(4, recognizerThreadCount(12))
    }

    private companion object {
        const val WIN = OpenPhraseSplitter.WINDOW_SAMPLES
    }
}
