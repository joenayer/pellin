package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Round 5 (P0): the mic-level trace behind the diagnostics export. */
class LevelTraceTest {

    @Before fun reset() = LevelTrace.clear()

    @Test fun emptyTraceSaysSo() {
        assertTrue(LevelTrace.summary().contains("no samples"))
    }

    @Test fun samplingThrottlesToOnePerWindow() {
        LevelTrace.record(0.5f, 1_000)
        LevelTrace.record(0.9f, 1_100) // inside the 250 ms window: not sampled
        LevelTrace.record(0.7f, 1_300) // outside: sampled
        val summary = LevelTrace.summary()
        assertTrue(summary, summary.contains("2 samples (of 3 level updates)"))
        assertTrue(summary, summary.contains("max 0.70"))
        assertTrue(summary, summary.contains("last 0.70"))
    }

    @Test fun ringKeepsOnlyTheNewestSamples() {
        var t = 0L
        repeat(LevelTrace.CAPACITY + 40) { i ->
            t += LevelTrace.SAMPLE_EVERY_MS
            LevelTrace.record(if (i < 40) 0.11f else 0.55f, t)
        }
        val summary = LevelTrace.summary()
        assertTrue(summary, summary.contains("${LevelTrace.CAPACITY} samples"))
        // The early 0.11 samples fell out of the ring: min is the later value.
        assertTrue(summary, summary.contains("min 0.55"))
    }

    @Test fun levelsAreClampedIntoRange() {
        LevelTrace.record(1.7f, 5_000)
        assertEquals(true, LevelTrace.summary().contains("last 1.00"))
    }
}
