package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DiscardUndoSlotsTest {
    @Test fun firstDiscardIsOfferedAtOnce() {
        val slots = DiscardUndoSlots()
        assertNull(slots.offer(1L))
        assertEquals(1L, slots.active)
        assertNull(slots.pending)
    }

    @Test fun offeredTakeIsNeverOverwrittenAndTheNewestWaits() {
        val slots = DiscardUndoSlots()
        slots.offer(1L)
        assertNull("Second discard waits behind the chip", slots.offer(2L))
        assertEquals(1L, slots.active)
        assertEquals(2L, slots.pending)
        assertEquals("A third discard replaces only the waiting take", 2L, slots.offer(3L))
        assertEquals(1L, slots.active)
        assertEquals(3L, slots.pending)
    }

    @Test fun expiryDeletesOnlyTheOfferedTakeThenPromotesTheWaitingOne() {
        val slots = DiscardUndoSlots()
        slots.offer(1L)
        slots.offer(2L)
        assertEquals(1L, slots.expireActive())
        assertNull(slots.active)
        assertEquals(2L, slots.pending)
        assertEquals(2L, slots.promoteIfFree())
        assertEquals(2L, slots.active)
        assertNull(slots.pending)
        assertNull("Nothing more to promote", slots.promoteIfFree())
    }

    @Test fun restoreConsumesTheOfferAndLeavesTheWaitingTakeForLater() {
        val slots = DiscardUndoSlots()
        slots.offer(1L)
        slots.offer(2L)
        assertEquals(1L, slots.takeActiveForRestore())
        assertNull(slots.active)
        assertEquals("The waiting take is offered after the restored take clears",
            2L, slots.promoteIfFree())
    }

    @Test fun promotionNeverDisplacesAnActiveOffer() {
        val slots = DiscardUndoSlots()
        slots.offer(1L)
        slots.offer(2L)
        assertNull(slots.promoteIfFree())
        assertEquals(1L, slots.active)
        assertEquals(listOf(1L, 2L), slots.clearAll())
        assertNull(slots.active)
        assertNull(slots.pending)
        assertNull(slots.expireActive())
        assertNull(slots.takeActiveForRestore())
    }
}
