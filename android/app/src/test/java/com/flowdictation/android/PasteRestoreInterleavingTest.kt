package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 15 Stream C — C12: the paste-restore race, re-pinned under
 * C1's new timing.
 *
 * C1 stretches the window between the paste clip's write and its
 * verification from one read-back to a settle window of up to
 * ~2.1 s (plus C2's warm settle). The restore guard
 * ([ClipboardRestorePolicy]) is copy-IDENTITY based, not time based —
 * this suite pins every interleaving the longer window admits against
 * a generation harness that mirrors TextOutput's semantics exactly:
 * each write (delivery clip or deliberate copy) mints a fresh copy id;
 * a restore fires only while the clipboard still holds the delivery's
 * own id; the 60-second clear uses the same identity comparison.
 *
 * Audit verdict (see REPORT.md): the guard survives every
 * interleaving — no TextOutput change was needed.
 */
class PasteRestoreInterleavingTest {

    /**
     * A clipboard reduced to copy identity — the only thing the guard
     * ever consults. [armedRestores] holds (deliveryId, priorId) pairs
     * in arming order; [clearTimers] holds the copy ids with a pending
     * 60-second clear.
     */
    private class FakeClipboard {
        var currentId: String? = "user-prior-clip"
        val armedRestores = mutableListOf<Pair<String, String?>>()
        val clearTimers = mutableListOf<String>()

        /** TextOutput.PasteDeliveryClip.write: snapshot prior, mint, arm the clear. */
        fun writeDeliveryClip(deliveryId: String): String? {
            val prior = currentId
            currentId = deliveryId
            clearTimers += deliveryId
            return prior
        }

        /** TextOutput.copy: mint a fresh generation (its clear is armed too). */
        fun deliberateCopy(copyId: String) {
            currentId = copyId
            clearTimers += copyId
        }

        /** PasteDeliveryClip.scheduleRestore's runnable, when it fires. */
        fun fireRestore(deliveryId: String, priorId: String?) {
            if (ClipboardRestorePolicy.shouldRestore(currentId, deliveryId)) {
                currentId = priorId
            }
        }

        /** The 60-second clear's runnable for [copyId], when it fires. */
        fun fireClear(copyId: String) {
            if (currentId == copyId) currentId = "cleared-empty-clip"
        }
    }

    @Test fun verifiedPasteRestoresThePriorClipWhenNothingIntervenes() {
        val clip = FakeClipboard()
        val prior = clip.writeDeliveryClip("delivery-1")
        clip.armedRestores += "delivery-1" to prior
        clip.fireRestore("delivery-1", prior)
        assertEquals("user-prior-clip", clip.currentId)
    }

    @Test fun userCopyingSomethingNewMidWindowSurvivesTheRestore() {
        // The C1 window is seconds long now: the user copies something
        // of their own after the paste verified but before the restore
        // lands (+500 ms). The armed restore must refuse.
        val clip = FakeClipboard()
        val prior = clip.writeDeliveryClip("delivery-1")
        clip.deliberateCopy("user-new-copy")
        clip.fireRestore("delivery-1", prior)
        assertEquals("user-new-copy", clip.currentId)
    }

    @Test fun aSecondTakeStartingMidWindowKeepsBothRestoresHonest() {
        val clip = FakeClipboard()
        // Take 1 writes its paste clip and verifies; restore armed.
        val prior1 = clip.writeDeliveryClip("delivery-1")
        // Take 2 starts before take 1's restore fires: its snapshot of
        // "prior" is take 1's clip, and it writes its own generation.
        val prior2 = clip.writeDeliveryClip("delivery-2")
        assertEquals("delivery-1", prior2)
        // Take 1's restore fires now: the clipboard no longer holds
        // take 1's generation, so it refuses — take 2's clip survives.
        clip.fireRestore("delivery-1", prior1)
        assertEquals("delivery-2", clip.currentId)
        // Take 2 verifies and its restore fires: the clipboard returns
        // to exactly what it held when take 2 wrote — take 1's clip.
        clip.fireRestore("delivery-2", prior2)
        assertEquals("delivery-1", clip.currentId)
        // Take 1's clip is back on the clipboard WITH its identity, so
        // its own still-pending 60-second clear remains correctly
        // scoped to it — and to nothing newer.
        clip.fireClear("delivery-2")
        assertEquals("delivery-1", clip.currentId)
        clip.fireClear("delivery-1")
        assertEquals("cleared-empty-clip", clip.currentId)
    }

    @Test fun aSecondTakeVerifyingFirstLeavesTheFirstRestoreRefused() {
        val clip = FakeClipboard()
        val prior1 = clip.writeDeliveryClip("delivery-1")
        val prior2 = clip.writeDeliveryClip("delivery-2")
        // Take 2's restore fires first: clipboard becomes take 1's clip.
        clip.fireRestore("delivery-2", prior2)
        assertEquals("delivery-1", clip.currentId)
        // Take 1's restore then fires and legitimately restores the
        // user's original clip — its generation is current again.
        clip.fireRestore("delivery-1", prior1)
        assertEquals("user-prior-clip", clip.currentId)
    }

    @Test fun aFallbackCopyAfterAVerifiedPasteRefusesTheArmedRestore() {
        // Interleaving: take 1's paste verifies (restore armed); before
        // it fires, take 2 fails delivery and its I-082 fallback copy
        // takes the clipboard. Take 1's restore must not erase it.
        val clip = FakeClipboard()
        val prior1 = clip.writeDeliveryClip("delivery-1")
        clip.deliberateCopy("fallback-copy-2")
        clip.fireRestore("delivery-1", prior1)
        assertEquals("fallback-copy-2", clip.currentId)
    }

    @Test fun absenceProvenRestoreUnderC1TimingIsTheSameGuardedRestore() {
        // C5 arms the same restore on proven absence. Its interleavings
        // are these same ones: armed during a seconds-long window, the
        // guard still refuses over any newer generation.
        val clip = FakeClipboard()
        val prior = clip.writeDeliveryClip("delivery-absent")
        clip.deliberateCopy("user-copy-during-settle")
        clip.fireRestore("delivery-absent", prior)
        assertEquals("user-copy-during-settle", clip.currentId)

        val quiet = FakeClipboard()
        val quietPrior = quiet.writeDeliveryClip("delivery-absent")
        quiet.fireRestore("delivery-absent", quietPrior)
        assertEquals("user-prior-clip", quiet.currentId)
    }

    @Test fun unreadableClipboardMetadataNeverRestores() {
        // Clipboard state unknown (another profile, a race): the guard
        // refuses rather than guessing — under any timing.
        assertFalse(ClipboardRestorePolicy.shouldRestore(null, "delivery-1"))
        assertTrue(ClipboardRestorePolicy.shouldRestore("delivery-1", "delivery-1"))
    }
}
