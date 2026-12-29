package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 15 Stream C — C6: copied outcomes get a chip, not just a
 * toast. The chip's decisions and exact wording live in
 * [CopiedOutcomeChipPolicy]; the BubbleManager rendering is the C6
 * hand-off in WIRING.md.
 */
class CopiedOutcomeChipPolicyTest {

    @Test fun chipAppliesOnlyToCopiedNotInsertedTakes() {
        assertTrue(CopiedOutcomeChipPolicy.chipApplies(copied = true, inserted = false))
        assertFalse(CopiedOutcomeChipPolicy.chipApplies(copied = false, inserted = false))
        assertFalse(CopiedOutcomeChipPolicy.chipApplies(copied = true, inserted = true))
        assertFalse(CopiedOutcomeChipPolicy.chipApplies(copied = false, inserted = true))
    }

    @Test fun unconfirmedTakesGetNoCopiedChip() {
        // The hands-off UNCONFIRMED outcome never copies at the policy
        // seam (copied = false), so it can never mint a "Copied" chip —
        // claiming the words were copied for it would be its own lie.
        val d = AutoInputDeliveryPolicy.deliver("words",
            insert = { AutoInputResult.INSERTION_UNCONFIRMED },
            copy = { true })
        assertFalse(CopiedOutcomeChipPolicy.chipApplies(d.copied, d.inserted))
    }

    @Test fun labelIsExactWithAndWithoutAReason() {
        assertEquals("Copied — not inserted", CopiedOutcomeChipPolicy.LABEL)
        assertEquals("Copied — not inserted", CopiedOutcomeChipPolicy.label(null))
        assertEquals(
            "Copied — not inserted · the field refused paste",
            CopiedOutcomeChipPolicy.label(CopiedReason.PASTE_REFUSED),
        )
        assertEquals(
            "Copied — not inserted · the field changed",
            CopiedOutcomeChipPolicy.label(CopiedReason.TARGET_CHANGED),
        )
        assertEquals(
            "Copied — not inserted · no field was focused",
            CopiedOutcomeChipPolicy.label(CopiedReason.NO_TARGET),
        )
    }

    @Test fun pasteWindowCountsDownAndClosesHonestly() {
        assertEquals(60, CopiedOutcomeChipPolicy.PASTE_WINDOW_SECONDS)
        assertEquals("Paste within a minute", CopiedOutcomeChipPolicy.pasteWindowText(60))
        assertEquals("Paste within a minute", CopiedOutcomeChipPolicy.pasteWindowText(90))
        assertEquals("Paste within 45 seconds", CopiedOutcomeChipPolicy.pasteWindowText(45))
        assertEquals("Paste within 2 seconds", CopiedOutcomeChipPolicy.pasteWindowText(2))
        assertEquals("Paste within 1 second", CopiedOutcomeChipPolicy.pasteWindowText(1))
        // At zero the copy has cleared: the chip must stop promising a
        // paste that no longer exists and point at History instead.
        assertEquals("Paste window closed — find it in History",
            CopiedOutcomeChipPolicy.pasteWindowText(0))
        assertTrue(CopiedOutcomeChipPolicy.pasteWindowLive(1))
        assertFalse(CopiedOutcomeChipPolicy.pasteWindowLive(0))
    }

    @Test fun copiedChipNeverClaimsAnInsertion() {
        // No Undo of an insertion that never happened, and never the
        // disc's DELIVERED check — the contract's line, on this chip too.
        assertFalse(CopiedOutcomeChipPolicy.showsUndo())
        assertFalse(CopiedOutcomeChipPolicy.isVerifiedInserted())
    }

    @Test fun tapOpensTheHistoryTake() {
        assertEquals(
            CopiedOutcomeChipPolicy.TapAction.OPEN_HISTORY_TAKE,
            CopiedOutcomeChipPolicy.tapAction(),
        )
    }
}
