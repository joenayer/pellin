package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GAP-7a: the picker's freshness guard ([BubbleExclusionsRefreshPolicy])
 * — the four cases that decide whether a visit re-queries the
 * package manager or paints from the model it already has.
 */
class BubbleExclusionsRefreshPolicyTest {

    private val nowMs = 1_000_000_000L
    private val intervalMs = BubbleExclusionsRefreshPolicy.SNAPSHOT_REFRESH_INTERVAL_MS

    @Test fun noModel_alwaysRefreshes() {
        // First-ever open (and any visit that painted no model)
        // queries, however fresh the last successful query was.
        assertTrue(BubbleExclusionsRefreshPolicy.shouldRefresh(
            lastQueryMs = nowMs, nowMs = nowMs, hasModel = false, packageChanged = false))
        assertTrue(BubbleExclusionsRefreshPolicy.shouldRefresh(
            lastQueryMs = 0L, nowMs = nowMs, hasModel = false, packageChanged = false))
    }

    @Test fun freshQueryWithModel_skipsRefresh() {
        // The interval is the named 5 minutes.
        assertEquals(5 * 60 * 1000L, intervalMs)
        assertFalse(BubbleExclusionsRefreshPolicy.shouldRefresh(
            lastQueryMs = nowMs - 1_000L, nowMs = nowMs,
            hasModel = true, packageChanged = false))
        assertFalse(BubbleExclusionsRefreshPolicy.shouldRefresh(
            lastQueryMs = nowMs - (intervalMs - 1L), nowMs = nowMs,
            hasModel = true, packageChanged = false))
    }

    @Test fun staleQueryWithModel_refreshes() {
        assertTrue(BubbleExclusionsRefreshPolicy.shouldRefresh(
            lastQueryMs = nowMs - intervalMs, nowMs = nowMs,
            hasModel = true, packageChanged = false))
        assertTrue(BubbleExclusionsRefreshPolicy.shouldRefresh(
            lastQueryMs = nowMs - (intervalMs * 10L), nowMs = nowMs,
            hasModel = true, packageChanged = false))
        // A zeroed stamp (never queried this process, or zeroed by
        // the PACKAGE_* receiver) also refreshes.
        assertTrue(BubbleExclusionsRefreshPolicy.shouldRefresh(
            lastQueryMs = 0L, nowMs = nowMs, hasModel = true, packageChanged = false))
    }

    @Test fun packageChangedWithModel_refreshesEvenWhenFresh() {
        assertTrue(BubbleExclusionsRefreshPolicy.shouldRefresh(
            lastQueryMs = nowMs - 1_000L, nowMs = nowMs,
            hasModel = true, packageChanged = true))
    }
}
