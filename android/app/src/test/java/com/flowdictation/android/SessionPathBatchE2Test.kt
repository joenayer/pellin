package com.flowdictation.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Batch E2 (Hunt D session-path fixes) receipts at the seams that exist
 * on the JVM.
 *
 * D3-05's seam is [BubbleReviewCardPolicy]: BubbleManager itself is
 * window-bound, so the collapse decisions its onError/onStateChanged
 * make are pinned here instead. The remaining items (D3-02's prepare
 * gates, D3-03's post-save sweep call, D3-04's dialog/summary branches,
 * D3-06's message split, D3-07's cap toast) live in a Service/Activity
 * and are verified by code inspection and the emulator pass; their
 * testable parts (the sweep/prune counts) are pinned in
 * [HistoryRetentionBatchETest].
 */
class SessionPathBatchE2Test {

    @Test
    fun errorNeverCollapsesAVisibleReviewCard() {
        // The regression: a history-save error arriving just after a
        // successful delivery collapsed the card holding the text.
        assertFalse(BubbleReviewCardPolicy.shouldCollapseForError(expandedVisible = true))
    }

    @Test
    fun errorWithNoReviewCardCollapsesNothing() {
        assertFalse(BubbleReviewCardPolicy.shouldCollapseForError(expandedVisible = false))
    }

    @Test
    fun newTakeStillCollapsesAStaleReviewCard() {
        // The protection onError's collapse was not providing: a stale
        // card is dismissed when the next take starts.
        assertTrue(BubbleReviewCardPolicy.shouldCollapseForState(DictState.RECORDING, expandedVisible = true))
        assertTrue(BubbleReviewCardPolicy.shouldCollapseForState(DictState.PREPARING, expandedVisible = true))
    }

    @Test
    fun otherStatesDoNotCollapseTheReviewCard() {
        assertFalse(BubbleReviewCardPolicy.shouldCollapseForState(DictState.IDLE, expandedVisible = true))
        assertFalse(BubbleReviewCardPolicy.shouldCollapseForState(DictState.TRANSCRIBING, expandedVisible = true))
        assertFalse(BubbleReviewCardPolicy.shouldCollapseForState(DictState.DISCARDING, expandedVisible = true))
    }

    @Test
    fun stateChangeWithNoReviewCardCollapsesNothing() {
        assertFalse(BubbleReviewCardPolicy.shouldCollapseForState(DictState.RECORDING, expandedVisible = false))
        assertFalse(BubbleReviewCardPolicy.shouldCollapseForState(DictState.PREPARING, expandedVisible = false))
    }
}
