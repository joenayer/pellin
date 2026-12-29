package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * R13 (wave 2): offering a take that is already retained — the one on
 * screen or the one waiting — corrupted the slots. A repeat offer of
 * the waiting take reported that same take as dropped, so the caller
 * deleted the audio of a take still being retained for Undo; a repeat
 * offer of the shown take also parked it as pending, so after it
 * expired it was promoted and offered a second time.
 */
class DiscardUndoDuplicateOfferR13Test {

    @Test fun reofferingTheWaitingTakeReportsNothingDropped() {
        val slots = DiscardUndoSlots()
        slots.offer(1L)
        slots.offer(2L)
        assertNull(slots.offer(2L))
        assertEquals(1L, slots.active)
        assertEquals(2L, slots.pending)
    }

    @Test fun reofferingTheShownTakeDoesNotParkItAsWaiting() {
        val slots = DiscardUndoSlots()
        slots.offer(5L)
        assertNull(slots.offer(5L))
        assertEquals(5L, slots.active)
        assertNull(slots.pending)
    }

    @Test fun anExpiredTakeIsNotOfferedAgainAfterARepeatOffer() {
        val slots = DiscardUndoSlots()
        slots.offer(5L)
        slots.offer(5L)
        slots.expireActive()
        assertNull(slots.promoteIfFree())
    }

    @Test fun distinctTakesStillFlowThroughBothSlots() {
        val slots = DiscardUndoSlots()
        assertNull(slots.offer(1L))
        assertNull(slots.offer(2L))
        assertEquals(2L, slots.offer(3L))
        assertEquals(1L, slots.active)
        assertEquals(3L, slots.pending)
    }
}
