package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** B9: pins the one chip dwell policy that replaces the per-call-site timers. */
class ChipDwellPolicyTest {

    @Test fun undoChipsDwellAtLeastTheAccessibilityRecommendation() {
        for (kind in listOf(
            ChipDwellPolicy.Kind.INSERTED,
            ChipDwellPolicy.Kind.INSERTED_CURSOR_UNCONFIRMED,
            ChipDwellPolicy.Kind.DISCARDED_WITH_UNDO,
            ChipDwellPolicy.Kind.DISCARDED_WITHOUT_UNDO,
        )) {
            assertEquals(5_000L, ChipDwellPolicy.baseDwellMs(kind, 0L))
            assertEquals(5_000L, ChipDwellPolicy.baseDwellMs(kind, 3_000L))
            assertEquals(9_000L, ChipDwellPolicy.baseDwellMs(kind, 9_000L))
            assertEquals(ChipDwellPolicy.baseDwellMs(kind, 9_000L), ChipDwellPolicy.minDwellMs(kind, 9_000L))
        }
    }

    @Test fun offerKeepsItsThirtySecondWindowUnlessAccessibilityAsksForMore() {
        assertEquals(30_000L, ChipDwellPolicy.baseDwellMs(ChipDwellPolicy.Kind.DICTIONARY_OFFER, 5_000L))
        assertEquals(45_000L, ChipDwellPolicy.baseDwellMs(ChipDwellPolicy.Kind.DICTIONARY_OFFER, 45_000L))
    }

    @Test fun expiryIsOnePathWaitExtendExpire() {
        val exp = ChipDwellPolicy.expiresAtMs(ChipDwellPolicy.Kind.INSERTED, 1_000L, 5_000L)
        assertEquals(6_000L, exp)
        assertEquals(ChipDwellPolicy.ExpiryDecision.WAIT,
            ChipDwellPolicy.expiryDecision(5_999L, exp, beingRead = false, extensionsUsed = 0))
        assertEquals(ChipDwellPolicy.ExpiryDecision.WAIT,
            ChipDwellPolicy.expiryDecision(5_999L, exp, beingRead = true, extensionsUsed = 0))
        assertEquals(ChipDwellPolicy.ExpiryDecision.EXPIRE,
            ChipDwellPolicy.expiryDecision(6_000L, exp, beingRead = false, extensionsUsed = 0))
        assertEquals(ChipDwellPolicy.ExpiryDecision.EXTEND,
            ChipDwellPolicy.expiryDecision(6_000L, exp, beingRead = true, extensionsUsed = 0))
        // Extensions are capped: a chip cannot be read forever.
        assertEquals(ChipDwellPolicy.ExpiryDecision.EXPIRE,
            ChipDwellPolicy.expiryDecision(6_000L, exp, beingRead = true,
                extensionsUsed = ChipDwellPolicy.MAX_READER_EXTENSIONS))
    }

    @Test fun readerExtensionAddsTwoSecondsAndMaxDwellIsCapped() {
        assertEquals(2_000L, ChipDwellPolicy.READER_EXTEND_MS)
        assertEquals(8_000L, ChipDwellPolicy.extendedExpiry(6_000L))
        assertEquals(5_000L + ChipDwellPolicy.MAX_READER_EXTENSIONS * 2_000L,
            ChipDwellPolicy.maxDwellMs(ChipDwellPolicy.Kind.INSERTED, 5_000L))
        assertEquals(0L, ChipDwellPolicy.checkDelayMs(7_000L, 6_000L))
        assertEquals(1_500L, ChipDwellPolicy.checkDelayMs(4_500L, 6_000L))
    }

    @Test fun everyKindDismissesOnTapAndSwipe() {
        for (kind in ChipDwellPolicy.Kind.values()) {
            assertTrue(ChipDwellPolicy.dismissesOnTap(kind))
            assertTrue(ChipDwellPolicy.dismissesOnSwipe(kind))
        }
        assertTrue(ChipDwellPolicy.hasExternalWindow(ChipDwellPolicy.Kind.DISCARDED_WITH_UNDO))
        assertTrue(ChipDwellPolicy.hasExternalWindow(ChipDwellPolicy.Kind.DICTIONARY_OFFER))
        assertFalse(ChipDwellPolicy.hasExternalWindow(ChipDwellPolicy.Kind.INSERTED))
    }
}
