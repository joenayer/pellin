package com.flowdictation.android

import android.view.accessibility.AccessibilityEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BUG-7: the coalescing policy for event-driven refreshes in
 * [TypingAccessibilityService] ([AccessibilityRefreshPolicy]), tested
 * the way the hunter specified: a fed event stream of
 * (timestamp, event type) pairs produces refresh / skip decisions,
 * where the stamp advances only when a refresh runs — exactly how the
 * service uses it.
 */
class AccessibilityRefreshPolicyTest {

    private val contentChanged = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
    private val focused = AccessibilityEvent.TYPE_VIEW_FOCUSED
    private val textChanged = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
    private val selectionChanged = AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED
    private val windowStateChanged = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
    private val windowsChanged = AccessibilityEvent.TYPE_WINDOWS_CHANGED

    /** Runs [stream] through the policy, returning one decision per event. */
    private fun decisions(stream: List<Pair<Long, Int>>): List<Boolean> {
        var lastRefreshMs = -1L
        return stream.map { (nowMs, eventType) ->
            val run = AccessibilityRefreshPolicy.shouldRefresh(lastRefreshMs, nowMs, eventType)
            if (run) lastRefreshMs = nowMs
            run
        }
    }

    @Test fun windowIsTheNamed100ms() {
        assertEquals(100L, AccessibilityRefreshPolicy.COALESCE_WINDOW_MS)
    }

    @Test fun firstEventAlwaysRefreshes() {
        assertTrue(AccessibilityRefreshPolicy.shouldRefresh(
            lastRefreshMs = -1L, nowMs = 5_000L, eventType = contentChanged))
        assertEquals(
            listOf(true),
            decisions(listOf(5_000L to contentChanged)),
        )
    }

    @Test fun contentChangeBurstIsCoalescedToTheWindow() {
        // A busy feed app firing content changes every few milliseconds:
        // the first runs, the rest inside 100 ms are skipped, and the
        // stream still refreshes again once the window has passed —
        // coalesced, not suppressed for good.
        assertEquals(
            listOf(true, false, false, false, true, false, true),
            decisions(listOf(
                0L to contentChanged,
                10L to contentChanged,
                50L to contentChanged,
                99L to contentChanged,
                100L to contentChanged,
                150L to contentChanged,
                201L to contentChanged,
            )),
        )
    }

    @Test fun targetChangingEventsBypassTheWindow() {
        // Every focus / text-change type that can change the target
        // runs immediately, even inside the window, and each run
        // restarts the window for the content changes that follow.
        for (type in listOf(
            focused, textChanged, selectionChanged, windowStateChanged, windowsChanged,
        )) {
            assertTrue(
                "event type $type must bypass the window",
                AccessibilityRefreshPolicy.canChangeTarget(type),
            )
            assertEquals(
                listOf(true, false, true, false),
                decisions(listOf(
                    0L to contentChanged,
                    40L to contentChanged,
                    60L to type,
                    90L to contentChanged,
                )),
            )
        }
    }

    @Test fun contentChangeIsNotTargetChanging() {
        assertFalse(AccessibilityRefreshPolicy.canChangeTarget(contentChanged))
        assertFalse(AccessibilityRefreshPolicy.shouldRefresh(
            lastRefreshMs = 1_000L, nowMs = 1_050L, eventType = contentChanged))
        assertTrue(AccessibilityRefreshPolicy.shouldRefresh(
            lastRefreshMs = 1_000L, nowMs = 1_100L, eventType = contentChanged))
    }

    @Test fun mixedStreamMatchesTheServiceBehaviour() {
        // Scroll churn, then a real focus move into a field, then the
        // typing that follows it, then churn again.
        assertEquals(
            listOf(true, false, true, true, false, true),
            decisions(listOf(
                0L to contentChanged,    // first churn event: runs
                30L to contentChanged,   // churn inside the window: skipped
                60L to focused,          // focus move: runs at once
                70L to textChanged,      // typing: runs at once
                120L to contentChanged, // 50 ms after the text run: skipped
                200L to contentChanged,  // window passed: runs
            )),
        )
    }

    @Test fun customInputFallbackSkippedOnlyForContentChanges() {
        // BUG-7 (b): a content-change event carries no focus change, so
        // its refresh must not pay the fallback tree walk. Every other
        // subscribed type keeps the fallback.
        assertFalse(AccessibilityRefreshPolicy.allowsCustomInputFallback(contentChanged))
        for (type in listOf(
            focused, textChanged, selectionChanged, windowStateChanged, windowsChanged,
        )) {
            assertTrue(
                "event type $type must keep the fallback",
                AccessibilityRefreshPolicy.allowsCustomInputFallback(type),
            )
        }
    }
}
