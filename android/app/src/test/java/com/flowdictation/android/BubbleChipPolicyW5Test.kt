package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W5 (SEED-4, COPY-5, COPY-7) receipts at the pure seam: BubbleChipPolicy
 * decides which outcome chip a take earns, what the new chips say,
 * whether Undo rides along, whether the M6 disc may draw its DELIVERED
 * check, and on which surfaces the disc stays visible. The Android-bound
 * rendering (BubbleManager) and the COPY-7 caller wiring are gated on
 * device / stated as residue in the batch report.
 */
class BubbleChipPolicyW5Test {

    // -- Chip selection (COPY-5, COPY-7) ------------------------------------

    @Test fun verifiedInsertGetsThePlainInsertedChip() {
        assertEquals(
            BubbleChipPolicy.Chip.INSERTED,
            BubbleChipPolicy.chipFor(
                insertedTextPresent = true, cursorUnconfirmed = false,
                discardUndoOffered = false, shortDiscard = false,
            ),
        )
    }

    @Test fun cursorUnconfirmedInsertGetsItsOwnChip() {
        // COPY-7: same verified insertion, unconfirmed cursor.
        assertEquals(
            BubbleChipPolicy.Chip.INSERTED_CURSOR_UNCONFIRMED,
            BubbleChipPolicy.chipFor(
                insertedTextPresent = true, cursorUnconfirmed = true,
                discardUndoOffered = false, shortDiscard = false,
            ),
        )
    }

    @Test fun cursorFlagWithoutAnInsertionIsNotAnInsertedChip() {
        // The cursor flag alone never mints an insertion chip.
        assertEquals(
            BubbleChipPolicy.Chip.DISCARDED_WITH_UNDO,
            BubbleChipPolicy.chipFor(
                insertedTextPresent = false, cursorUnconfirmed = true,
                discardUndoOffered = true, shortDiscard = false,
            ),
        )
        assertNull(
            BubbleChipPolicy.chipFor(
                insertedTextPresent = false, cursorUnconfirmed = true,
                discardUndoOffered = false, shortDiscard = false,
            ),
        )
    }

    @Test fun keptDiscardGetsTheUndoChipAndBeatsTheShortDiscardChip() {
        assertEquals(
            BubbleChipPolicy.Chip.DISCARDED_WITH_UNDO,
            BubbleChipPolicy.chipFor(
                insertedTextPresent = false, cursorUnconfirmed = false,
                discardUndoOffered = true, shortDiscard = true,
            ),
        )
    }

    @Test fun shortDiscardGetsTheNoUndoChip() {
        // COPY-5: a discard that kept nothing still confirms itself.
        assertEquals(
            BubbleChipPolicy.Chip.DISCARDED_WITHOUT_UNDO,
            BubbleChipPolicy.chipFor(
                insertedTextPresent = false, cursorUnconfirmed = false,
                discardUndoOffered = false, shortDiscard = true,
            ),
        )
    }

    @Test fun noFactsNoChip() {
        assertNull(
            BubbleChipPolicy.chipFor(
                insertedTextPresent = false, cursorUnconfirmed = false,
                discardUndoOffered = false, shortDiscard = false,
            ),
        )
    }

    @Test fun insertionBeatsDiscardOffers() {
        // The newest result wins the chip, as before this batch.
        assertEquals(
            BubbleChipPolicy.Chip.INSERTED,
            BubbleChipPolicy.chipFor(
                insertedTextPresent = true, cursorUnconfirmed = false,
                discardUndoOffered = true, shortDiscard = true,
            ),
        )
    }

    // -- Exact wording (COPY-5, COPY-7) --------------------------------------

    @Test fun chipWordingIsExact() {
        assertEquals(
            "Inserted. Check the cursor.",
            BubbleChipPolicy.INSERTED_CURSOR_UNCONFIRMED_LABEL,
        )
        assertEquals(
            "Discarded. Undo ends in a few seconds.",
            BubbleChipPolicy.DISCARDED_WITH_UNDO_LABEL,
        )
        assertEquals("Discarded.", BubbleChipPolicy.DISCARDED_WITHOUT_UNDO_LABEL)
    }

    // -- Undo offer (COPY-5) ---------------------------------------------------

    @Test fun undoRidesEveryChipExceptTheNothingKeptDiscard() {
        assertTrue(BubbleChipPolicy.showsUndo(BubbleChipPolicy.Chip.INSERTED))
        assertTrue(BubbleChipPolicy.showsUndo(BubbleChipPolicy.Chip.INSERTED_CURSOR_UNCONFIRMED))
        assertTrue(BubbleChipPolicy.showsUndo(BubbleChipPolicy.Chip.DISCARDED_WITH_UNDO))
        assertFalse(BubbleChipPolicy.showsUndo(BubbleChipPolicy.Chip.DISCARDED_WITHOUT_UNDO))
        assertFalse(BubbleChipPolicy.showsUndo(null))
    }

    // -- DELIVERED check gating (SEED-4, COPY-7) --------------------------------

    @Test fun deliveredCheckOnlyForAFullyVerifiedInsert() {
        // Joel's rule, plus COPY-7: cursor-unconfirmed is not verified.
        assertTrue(BubbleChipPolicy.isVerifiedInserted(BubbleChipPolicy.Chip.INSERTED))
        assertFalse(
            BubbleChipPolicy.isVerifiedInserted(
                BubbleChipPolicy.Chip.INSERTED_CURSOR_UNCONFIRMED,
            ),
        )
        assertFalse(BubbleChipPolicy.isVerifiedInserted(BubbleChipPolicy.Chip.DISCARDED_WITH_UNDO))
        assertFalse(
            BubbleChipPolicy.isVerifiedInserted(BubbleChipPolicy.Chip.DISCARDED_WITHOUT_UNDO),
        )
        assertFalse(BubbleChipPolicy.isVerifiedInserted(null))
    }

    // -- Disc visibility (SEED-4) ------------------------------------------------

    @Test fun discStaysVisibleInWorkingAndChip() {
        // The two surfaces SEED-4 un-hides, plus the ones already visible.
        assertTrue(BubbleChipPolicy.discVisible(BubbleChipPolicy.Surface.IDLE))
        assertTrue(BubbleChipPolicy.discVisible(BubbleChipPolicy.Surface.ROW))
        assertTrue(BubbleChipPolicy.discVisible(BubbleChipPolicy.Surface.WORKING))
        assertTrue(BubbleChipPolicy.discVisible(BubbleChipPolicy.Surface.CHIP))
        // The dictionary offer keeps hiding the disc, as today.
        assertFalse(BubbleChipPolicy.discVisible(BubbleChipPolicy.Surface.OFFER))
    }

    // -- Short-discard resolution (COPY-5) ----------------------------------------

    @Test fun shortDiscardChipNeedsALocalDiscardWithNothingOfferedAndNothingInserted() {
        assertTrue(
            BubbleChipPolicy.shortDiscardChipApplies(
                localDiscardPending = true,
                discardUndoOffered = false,
                insertedTextPresent = false,
            ),
        )
        // A kept discard offers Undo instead — no short chip.
        assertFalse(
            BubbleChipPolicy.shortDiscardChipApplies(
                localDiscardPending = true,
                discardUndoOffered = true,
                insertedTextPresent = false,
            ),
        )
        // No local discard (a cancel, a notification discard, an
        // unrelated IDLE) never mints the chip.
        assertFalse(
            BubbleChipPolicy.shortDiscardChipApplies(
                localDiscardPending = false,
                discardUndoOffered = false,
                insertedTextPresent = false,
            ),
        )
        // An insertion on screen wins over the discard confirmation.
        assertFalse(
            BubbleChipPolicy.shortDiscardChipApplies(
                localDiscardPending = true,
                discardUndoOffered = false,
                insertedTextPresent = true,
            ),
        )
    }
}
