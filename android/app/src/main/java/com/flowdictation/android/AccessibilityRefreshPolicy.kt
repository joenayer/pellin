package com.flowdictation.android

import android.view.accessibility.AccessibilityEvent

/**
 * BUG-7: the coalescing decision for event-driven refreshes in
 * [TypingAccessibilityService].
 *
 * The service config sets `notificationTimeout="0"` and subscribes to
 * `typeWindowContentChanged`, so animated or scrolling apps can deliver
 * content-change events continuously. Running a full refresh for every
 * one of them — including, when no text field is focused, a bounded
 * window-tree walk — churns the service's main thread in apps that have
 * nothing to do with dictation.
 *
 * Pure (no Android state) so the decision is unit-testable on a fed
 * event stream. The event-type constants are compile-time ints and are
 * inlined, so loading this object in a JVM test is safe (the same
 * pattern [ProcessExitReasonNames] uses).
 *
 * What counts as a typing target and how delivery works are unchanged:
 * this policy only decides whether an *event-driven* refresh runs now,
 * and whether that refresh may use the custom-input fallback walk.
 * Explicit refreshes (service connect, the monitor loop, capture and
 * delivery) bypass this policy and always run in full.
 */
object AccessibilityRefreshPolicy {

    /** Event-driven refreshes closer together than this are coalesced. */
    const val COALESCE_WINDOW_MS: Long = 100L

    /**
     * Event types that can change the target: a focus move, a text or
     * selection change, or a window change. A refresh for one of these
     * always runs, however soon it follows the previous one — skipping
     * it could leave the service holding a stale target.
     */
    fun canChangeTarget(eventType: Int): Boolean = when (eventType) {
        AccessibilityEvent.TYPE_VIEW_FOCUSED,
        AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
        AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED,
        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
        AccessibilityEvent.TYPE_WINDOWS_CHANGED -> true
        else -> false
    }

    /**
     * Whether an event-driven refresh should run at [nowMs], given the
     * previous event-driven refresh ran at [lastRefreshMs] (a negative
     * value means none has run yet).
     *
     * - A target-changing event (see [canChangeTarget]) always runs.
     * - Any other event runs only once at least [COALESCE_WINDOW_MS]
     *   has passed since the previous run, so a steady stream of
     *   content changes still refreshes about ten times a second
     *   rather than never.
     */
    fun shouldRefresh(lastRefreshMs: Long, nowMs: Long, eventType: Int): Boolean = when {
        canChangeTarget(eventType) -> true
        lastRefreshMs < 0L -> true
        else -> nowMs - lastRefreshMs >= COALESCE_WINDOW_MS
    }

    /**
     * Whether a refresh driven by [eventType] may fall back to the
     * custom-input window-tree walk when no input focus is found.
     *
     * A window-content change carries no focus change (focus moves
     * arrive as their own focused / window events), so the walk is
     * skipped for that type: the focused-input lookup still runs, and
     * a later focus or window event re-runs the refresh with the
     * fallback allowed. Every other event type keeps the fallback.
     */
    fun allowsCustomInputFallback(eventType: Int): Boolean =
        eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
}
