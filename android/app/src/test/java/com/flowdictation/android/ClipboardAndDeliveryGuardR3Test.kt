package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 3 guard pins for the delivery audit
 * (improvements-r3/mobile/audit-formatter-delivery.md, Q3/Q4).
 *
 * Q3 / SC-R2-D1 was judged COMPLIANT: every timed clipboard restore/clear
 * on Android is generation-scoped by a per-copy UUID, so an earlier timer
 * cannot revert a later copy — the desktop defect keyed on clipboard
 * *text*, Android keys on copy *identity*. Q4 / SC-R2-D3 was judged
 * COMPLIANT: the truly unverified result (INSERTION_UNCONFIRMED) is never
 * reported as success, never copied, and never arms Undo or a clipboard
 * restore, while INSERTED_CURSOR_UNCONFIRMED (text verified, cursor not)
 * is correctly treated as delivered with a qualified message.
 *
 * What is pinned here is everything reachable at the pure JVM seams:
 * [ClipboardRestorePolicy] (the decision [TextOutput] delegates to),
 * [AutoInputDeliveryPolicy] (the delivery outcome), and [UndoInsertGuard]
 * (the Undo safety check). The Android-bound remainder is NOT pinned and
 * cannot run on the JVM: `TextOutput.copy()` /
 * `TextOutput.PasteDeliveryClip.write()` themselves (UUID minting,
 * ClipData extras, Handler timing, the 60-second clear runnable) need a
 * real ClipboardManager/Handler, and the audit's service-seam pin — that
 * `insertTranscript`'s INSERTION_UNCONFIRMED returns leave the service's
 * insertion record null, so Undo has nothing to act on — lives in
 * TypingAccessibilityService and is instrumentation territory.
 */
class ClipboardAndDeliveryGuardR3Test {
    private val text = "Synthetic transcript for Round 3 guard pins"

    // -- Q3 / SC-R2-D1: restore is scoped to the copy generation, not the text --

    @Test fun restoreDecisionIsCopyIdentityNeverClipboardText() {
        // The decision's inputs are copy ids only — clipboard text is never
        // an input — so identical words copied again (a new generation)
        // refuse an earlier delivery's restore, while the delivery's own
        // generation still restores.
        val deliveryGeneration = "delivery-copy-1"
        val laterDeliberateCopy = "user-copy-2"
        assertTrue(ClipboardRestorePolicy.shouldRestore(deliveryGeneration, deliveryGeneration))
        assertFalse("a later deliberate copy of even the same words must survive",
            ClipboardRestorePolicy.shouldRestore(laterDeliberateCopy, deliveryGeneration))
        assertTrue("the later copy's own generation is a different, valid identity",
            ClipboardRestorePolicy.shouldRestore(laterDeliberateCopy, laterDeliberateCopy))
        assertFalse("another app's clip must survive",
            ClipboardRestorePolicy.shouldRestore("other-app-copy", deliveryGeneration))
        assertFalse("unreadable clipboard metadata never restores on a guess",
            ClipboardRestorePolicy.shouldRestore(null, deliveryGeneration))
    }

    @Test fun armedRestoreRefusesAfterALaterCopyMintsANewGeneration() {
        // Simulated clipboard generation, mirroring TextOutput: a verified
        // paste arms a restore for its own copy id; a deliberate copy made
        // afterwards replaces the current id, and the armed restore's guard
        // decision then refuses — nothing is reverted over the user's copy.
        var currentCopyId: String? = "the-user-prior-copy"
        var armedForCopyId: String? = null
        val deliveryCopyId = "delivery-copy-1"

        val pasted = AutoInputDeliveryPolicy.deliverViaPaste(text,
            paste = { currentCopyId = deliveryCopyId; AutoInputResult.INSERTED },
            copy = { false },
            scheduleRestore = { armedForCopyId = deliveryCopyId })
        assertTrue(pasted.inserted)
        assertEquals(deliveryCopyId, armedForCopyId)
        assertTrue("had nothing intervened, the restore would fire",
            ClipboardRestorePolicy.shouldRestore(currentCopyId, deliveryCopyId))

        currentCopyId = "a-newer-deliberate-copy"
        assertFalse("the armed restore must refuse once a newer copy owns the clipboard",
            ClipboardRestorePolicy.shouldRestore(currentCopyId, deliveryCopyId))
    }

    @Test fun failedPasteArmsNoRestoreAndTheFallbackCopyOwnsTheClipboard() {
        var restoreArmed = 0
        var copiedText: String? = null
        val delivery = AutoInputDeliveryPolicy.deliverViaPaste(text,
            paste = { AutoInputResult.TARGET_CHANGED },
            copy = { value -> copiedText = value; true },
            scheduleRestore = { restoreArmed++ })
        assertEquals(0, restoreArmed)
        assertFalse(delivery.inserted)
        assertTrue(delivery.copied)
        assertEquals(text, copiedText)
    }

    // -- Q4 / SC-R2-D3: unverified delivery is never success, copy, or Undo ----

    @Test fun unconfirmedInsertionIsNeverSuccessAndNeverCopies() {
        var copyCalls = 0
        val delivery = AutoInputDeliveryPolicy.deliver(text,
            insert = { AutoInputResult.INSERTION_UNCONFIRMED },
            copy = { copyCalls++; true })
        assertFalse("an unverified insertion must not report success", delivery.inserted)
        assertFalse("an unverified insertion must not copy — the field may hold the words",
            delivery.copied)
        assertEquals(0, copyCalls)
        assertEquals(AutoInputResult.INSERTION_UNCONFIRMED.message, delivery.message)
        assertFalse(delivery.message == AutoInputDeliveryPolicy.COPIED_MESSAGE)
    }

    @Test fun unconfirmedPasteArmsNoRestoreAndNoCopy() {
        var restoreArmed = 0
        var copyCalls = 0
        val delivery = AutoInputDeliveryPolicy.deliverViaPaste(text,
            paste = { AutoInputResult.INSERTION_UNCONFIRMED },
            copy = { copyCalls++; true },
            scheduleRestore = { restoreArmed++ })
        assertFalse(delivery.inserted)
        assertFalse(delivery.copied)
        assertEquals(0, restoreArmed)
        assertEquals(0, copyCalls)
    }

    @Test fun cursorUnconfirmedIsTextVerifiedSoItCountsAsDeliveredWithItsQualifiedMessage() {
        // The naming trap the audit calls out: this result's *text* was
        // read back and verified; only the cursor is unconfirmed. It is
        // delivered (and Undo may legitimately arm at the service), with
        // its qualified message — it is not the unverified case above.
        var copyCalls = 0
        val delivery = AutoInputDeliveryPolicy.deliver(text,
            insert = { AutoInputResult.INSERTED_CURSOR_UNCONFIRMED },
            copy = { copyCalls++; true })
        assertTrue(delivery.inserted)
        assertFalse(delivery.copied)
        assertEquals(0, copyCalls)
        assertEquals(AutoInputResult.INSERTED_CURSOR_UNCONFIRMED.message, delivery.message)
        assertTrue(delivery.message.contains("Check the cursor position"))
    }

    @Test fun undoGuardRemovesOnlyWhenTheFieldStillHoldsExactlyTheVerifiedInsertion() {
        // Undo's safety net at the guard seam: removal is allowed only for
        // a record whose full post-insert text the field still holds
        // exactly. Anything unverified or since-changed keeps the words —
        // an unverified delivery, which creates no such record at the
        // service, can never satisfy this check.
        val record = InsertionRecord(
            packageName = "example.editor", windowId = 4,
            textBefore = "Hello ", insertedText = "spoken ", textAfter = "world",
            fullTextAfterInsert = "Hello spoken world",
            insertStart = 6, insertEnd = 13,
        )
        fun snapshot(fieldText: String) =
            InputSnapshot("example.editor", 4, fieldText, 13, 13, emptyEditable = true)

        assertEquals(UndoInsertDecision.REMOVE_EXACTLY,
            UndoInsertGuard.evaluate(record, snapshot("Hello spoken world"),
                sameFieldFocused = true, invalidatedByEvent = false))
        assertEquals(UndoInsertDecision.KEEP_AND_REVIEW,
            UndoInsertGuard.evaluate(record, snapshot("Hello spoken world!"),
                sameFieldFocused = true, invalidatedByEvent = false))
        assertEquals(UndoInsertDecision.KEEP_AND_REVIEW,
            UndoInsertGuard.evaluate(record, snapshot(""),
                sameFieldFocused = true, invalidatedByEvent = false))
        assertEquals(UndoInsertDecision.KEEP_AND_REVIEW,
            UndoInsertGuard.evaluate(record, snapshot("Hello spoken world"),
                sameFieldFocused = false, invalidatedByEvent = false))
    }
}
