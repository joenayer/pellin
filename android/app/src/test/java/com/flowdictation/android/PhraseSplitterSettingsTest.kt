package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhraseSplitterSettingsTest {
    private val win = OpenPhraseSplitter.WINDOW_SAMPLES

    @Test fun modeIdsRoundTripAndFallBackToOn() {
        assertEquals(PhraseSplitterMode.ON, PhraseSplitterMode.fromId("on"))
        assertEquals(PhraseSplitterMode.RELAXED, PhraseSplitterMode.fromId("relaxed"))
        assertEquals(PhraseSplitterMode.OFF, PhraseSplitterMode.fromId("off"))
        assertEquals(PhraseSplitterMode.ON, PhraseSplitterMode.fromId("junk"))
        assertEquals(PhraseSplitterMode.ON, PhraseSplitterMode.fromId(null))
    }

    @Test fun onModeKeepsTodaysLimits() {
        assertEquals(
            OpenPhraseSplitter.DEFAULT_SOFT_LIMIT_SAMPLES,
            PhraseSplitterSettings.softLimitSamples(PhraseSplitterMode.ON))
        assertEquals(
            OpenPhraseSplitter.DEFAULT_HARD_LIMIT_SAMPLES,
            PhraseSplitterSettings.hardLimitSamples(PhraseSplitterMode.ON))
    }

    @Test fun relaxedModeUsesTwentyAndThirtySeconds() {
        assertEquals(20 * 16_000, PhraseSplitterSettings.softLimitSamples(PhraseSplitterMode.RELAXED))
        assertEquals(30 * 16_000, PhraseSplitterSettings.hardLimitSamples(PhraseSplitterMode.RELAXED))
    }

    @Test fun offModeNeverSplits() {
        val splitter = PhraseSplitterSettings.create(PhraseSplitterMode.OFF)
        // Two minutes of loud, unbroken speech: far past every real limit.
        repeat(3_750) { splitter.onWindowFed(0.9f, win) }
        assertFalse(splitter.shouldSplitBefore(0.0f))
        assertFalse(splitter.shouldSplitBefore(0.9f))
    }

    @Test fun relaxedModeWaitsForItsOwnSoftLimit() {
        val splitter = PhraseSplitterSettings.create(PhraseSplitterMode.RELAXED)
        // 15 s of loud speech: past the ON limit (8 s), below relaxed (20 s).
        repeat(469) { splitter.onWindowFed(0.9f, win) }
        assertFalse(splitter.shouldSplitBefore(0.0f))
        // Past 20 s, a quiet window cuts.
        repeat(200) { splitter.onWindowFed(0.9f, win) }
        assertTrue(splitter.shouldSplitBefore(0.0f))
    }

    @Test fun relaxedModeHardLimitCutsRegardlessOfEnergy() {
        val splitter = PhraseSplitterSettings.create(PhraseSplitterMode.RELAXED)
        repeat(938) { splitter.onWindowFed(0.9f, win) }
        assertTrue(splitter.shouldSplitBefore(0.9f))
    }

    @Test fun onModeSplitsAtAQuietWindowAfterEightSeconds() {
        val splitter = PhraseSplitterSettings.create(PhraseSplitterMode.ON)
        repeat(250) { splitter.onWindowFed(0.9f, win) }
        assertTrue(splitter.shouldSplitBefore(0.0f))
    }
}
