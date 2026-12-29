package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * A15 (Round 15): the bubble's parked position persists. Today
 * `BubbleManager.savedAnchors` is in-memory only, and an upgrade
 * reset the user's parked bubble to the default dock. These tests pin
 * the pure helper behind the Prefs keys: serialize/restore round-trip
 * and re-clamp to the display the bubble is restored on.
 */
class BubbleAnchorPersistenceR15Test {

    // -- Round-trip ---------------------------------------------------------

    @Test fun roundTripPreservesTheAnchor() {
        val anchor = 812 to 340
        val stored = BubbleAnchorPersistence.encode(anchor)
        assertEquals("812,340", stored)
        assertEquals(anchor, BubbleAnchorPersistence.decode(stored))
    }

    @Test fun roundTripAtTheOrigin() {
        val anchor = 0 to 0
        assertEquals(anchor, BubbleAnchorPersistence.decode(
            BubbleAnchorPersistence.encode(anchor)))
    }

    @Test fun nothingParkedRoundTripsAsNothing() {
        assertNull(BubbleAnchorPersistence.encode(null))
        assertNull(BubbleAnchorPersistence.decode(null))
        assertNull(BubbleAnchorPersistence.decode(""))
        assertNull(BubbleAnchorPersistence.decode("   "))
    }

    @Test fun malformedStoredValuesReadAsNoAnchor() {
        for (bad in listOf("abc", "12", "1,2,3", "1.5,2", ",5", "5,", "-1,5", "5,-1")) {
            assertNull("stored '$bad' must read as no anchor",
                BubbleAnchorPersistence.decode(bad))
        }
    }

    // -- Re-clamp to the current display --------------------------------------

    @Test fun anchorInsideTheDisplayIsRestoredUnchanged() {
        // 1080x2400 display, 56dp-ish disc at ~168px on a 3x display.
        assertEquals(
            812 to 340,
            BubbleAnchorPersistence.restore("812,340", 1080, 2400, 168),
        )
    }

    @Test fun anchorFromAWiderDisplayClampsIntoANarrowerOne() {
        // Parked near the right edge of a 1440-wide display, restored
        // on a 1080-wide one: the centre keeps at least half the disc
        // on screen (1080 - 84 = 996).
        assertEquals(
            996 to 340,
            BubbleAnchorPersistence.restore("1400,340", 1080, 2400, 168),
        )
    }

    @Test fun anchorBelowTheDisplayClampsUpIntoView() {
        // 2400-tall display → rotated/folded to 1080 tall: the top Y
        // keeps the whole disc on screen (1080 - 168 = 912).
        assertEquals(
            500 to 912,
            BubbleAnchorPersistence.restore("500,2200", 1080, 1080, 168),
        )
    }

    @Test fun anchorClampsAtTheLeftAndTopToo() {
        // Centre X may not go left of half the disc (84 of 168);
        // top Y may not go above 0.
        assertEquals(
            84 to 0,
            BubbleAnchorPersistence.restore("0,0", 1080, 2400, 168),
        )
    }

    @Test fun unknownDisplayLeavesTheAnchorAlone() {
        // Metrics unavailable (0) must not move the user's bubble on a guess.
        assertEquals(
            1400 to 2200,
            BubbleAnchorPersistence.restore("1400,2200", 0, 0, 168),
        )
        assertEquals(
            1400 to 2200,
            BubbleAnchorPersistence.restore("1400,2200", -1, 2400, 168),
        )
    }

    @Test fun pairOverloadRestoresWithoutReserializing() {
        assertEquals(
            996 to 340,
            BubbleAnchorPersistence.restore(1400 to 340, 1080, 2400, 168),
        )
        val none: Pair<Int, Int>? = null
        assertNull(BubbleAnchorPersistence.restore(none, 1080, 2400, 168))
    }

    @Test fun tinyDisplayClampsToTheOriginSide() {
        // A display narrower than the disc: clamp to the smallest
        // legal position rather than a negative coordinate.
        val clamped = BubbleAnchorPersistence.clamp(500 to 500, 100, 100, 168)
        assertEquals(84, clamped.first)
        assertEquals(0, clamped.second)
    }
}
