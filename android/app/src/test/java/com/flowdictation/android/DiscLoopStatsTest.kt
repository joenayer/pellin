package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Pins the DiscLoopStats contract the diagnostics export reads (P0-1 §9.2):
 * two volatile Long counters with these exact names, both starting at 0,
 * accumulated by LiveDiscDrawable's frame runnable.
 */
class DiscLoopStatsTest {

    @Before
    fun reset() {
        DiscLoopStats.framesDrawn = 0L
        DiscLoopStats.loopActiveMs = 0L
    }

    @Test
    fun statsStartAtZero() {
        assertEquals(0L, DiscLoopStats.framesDrawn)
        assertEquals(0L, DiscLoopStats.loopActiveMs)
    }

    @Test
    fun statsAccumulatePlainLongWrites() {
        DiscLoopStats.framesDrawn += 1
        DiscLoopStats.loopActiveMs += 16L
        DiscLoopStats.framesDrawn += 1
        DiscLoopStats.loopActiveMs += 100L
        assertEquals(2L, DiscLoopStats.framesDrawn)
        assertEquals(116L, DiscLoopStats.loopActiveMs)
    }
}
