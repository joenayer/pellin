package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P0-FLICKER (2.3.17): the bubble display latch. The sequences here
 * replay the verdict stream measured on the emulator rig against the
 * shipped 2.3.16 build — eligibility flipping every ~100–400 ms while
 * a list churns, which flipped the overlay window itself 31 times in
 * 22 s. Through the latch, that stream must produce zero hides; a
 * genuine, sustained leave must still hide.
 */
class BubbleDisplayLatchTest {

    private val show = BubbleDisplayLatch.Action.SHOW_NOW
    private val hide = BubbleDisplayLatch.Action.HIDE_NOW
    private val hold = BubbleDisplayLatch.Action.HOLD
    private val persist = BubbleDisplayLatch.HIDE_PERSIST_MS

    @Test fun showAppliesImmediately() {
        val latch = BubbleDisplayLatch()
        assertEquals(show, latch.onSignal(true, 1_000))
    }

    @Test fun hideWhileNeverShownIsANoOpAndArmsNothing() {
        val latch = BubbleDisplayLatch()
        assertEquals(hold, latch.onSignal(false, 1_000))
        assertNull(latch.pendingHideDueMs())
        // A long-hidden latch must not carry a half-spent clock into
        // the next show: the first hide after a show starts fresh.
        assertEquals(show, latch.onSignal(true, 60_000))
        assertEquals(hold, latch.onSignal(false, 60_100))
        assertEquals(60_100 + persist, latch.pendingHideDueMs())
    }

    @Test fun alternatingStormNeverHides() {
        val latch = BubbleDisplayLatch()
        assertEquals(show, latch.onSignal(true, 0))
        var t = 0L
        val actions = mutableListOf<BubbleDisplayLatch.Action>()
        // The rig-measured churn: verdicts alternating every ~100 ms
        // for a full minute of scrolling.
        repeat(600) {
            t += 100
            actions += latch.onSignal(it % 2 == 0, t)
        }
        assertTrue("storm produced a hide: $actions", hide !in actions)
    }

    @Test fun denseHideBurstsBetweenShowsNeverHide() {
        val latch = BubbleDisplayLatch()
        assertEquals(show, latch.onSignal(true, 0))
        // Walk-skipped content refreshes arrive in bursts (~5 Hz)
        // between the walk-allowed shows — no burst spans the full
        // persistence window, so the window must stay up throughout.
        var t = 0L
        repeat(20) {
            repeat(5) { t += 80; assertEquals(hold, latch.onSignal(false, t)) }
            t += 80
            assertEquals(show, latch.onSignal(true, t))
        }
    }

    @Test fun genuineLeaveHidesOnlyAfterTheSignalPersists() {
        val latch = BubbleDisplayLatch()
        assertEquals(show, latch.onSignal(true, 0))
        assertEquals(hold, latch.onSignal(false, 1_000))
        assertEquals(hold, latch.onSignal(false, 1_000 + persist - 1))
        assertEquals(hide, latch.onSignal(false, 1_000 + persist))
        assertNull(latch.pendingHideDueMs())
    }

    @Test fun aShowCancelsAPendingHideAndRestartsTheClock() {
        val latch = BubbleDisplayLatch()
        assertEquals(show, latch.onSignal(true, 0))
        assertEquals(hold, latch.onSignal(false, 1_000))
        assertEquals(show, latch.onSignal(true, 1_400))
        assertNull(latch.pendingHideDueMs())
        assertEquals(hold, latch.onSignal(false, 1_600))
        assertEquals(hold, latch.onSignal(false, 1_600 + persist - 1))
        assertEquals(hide, latch.onSignal(false, 1_600 + persist))
    }

    @Test fun hideSignalsAfterAHideAreNoOps() {
        val latch = BubbleDisplayLatch()
        assertEquals(show, latch.onSignal(true, 0))
        assertEquals(hold, latch.onSignal(false, 100))
        assertEquals(hide, latch.onSignal(false, 100 + persist))
        assertEquals(hold, latch.onSignal(false, 100 + persist + 5_000))
        assertNull(latch.pendingHideDueMs())
    }

    @Test fun resetReturnsToNeverShown() {
        val latch = BubbleDisplayLatch()
        assertEquals(show, latch.onSignal(true, 0))
        assertEquals(hold, latch.onSignal(false, 100))
        latch.reset()
        assertNull(latch.pendingHideDueMs())
        assertEquals(hold, latch.onSignal(false, 200))
        assertEquals(show, latch.onSignal(true, 300))
    }
}
