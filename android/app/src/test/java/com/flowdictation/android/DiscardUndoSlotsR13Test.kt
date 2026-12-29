package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * R13 regression: [DiscardUndoSlots.offer] when the offered take has
 * expired but the waiting take was never promoted (the service promotes
 * only while idle). The old both-slots-empty check dropped the waiting
 * take's audio despite a free slot and parked the new take where no
 * chip or expiry would ever reach it.
 */
class DiscardUndoSlotsR13Test {
    @Test fun discardAfterUnpromotedExpiryIsOfferedAndKeepsTheWaitingTake() {
        val slots = DiscardUndoSlots()
        slots.offer(1L)
        slots.offer(2L)
        assertEquals(1L, slots.expireActive())
        // No promotion happened (service busy): active free, 2 still waiting.
        assertNull(slots.active)
        assertEquals(2L, slots.pending)

        val dropped = slots.offer(3L)
        assertNull("No take is dropped while a slot is free", dropped)
        assertEquals("The new discard is offered at once", 3L, slots.active)
        assertEquals("The waiting take keeps waiting", 2L, slots.pending)
    }

    @Test fun fullSlotsAfterUnpromotedExpiryStillDropOnlyTheWaitingTake() {
        val slots = DiscardUndoSlots()
        slots.offer(1L)
        slots.offer(2L)
        slots.expireActive()
        slots.offer(3L)
        assertEquals(2L, slots.offer(4L))
        assertEquals(3L, slots.active)
        assertEquals(4L, slots.pending)
    }
}
