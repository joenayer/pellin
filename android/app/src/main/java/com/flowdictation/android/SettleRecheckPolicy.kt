package com.flowdictation.android

import android.view.accessibility.AccessibilityEvent

/**
 * P0-WHATSAPP-SETTLE (Round 6): when may [TypingAccessibilityService]
 * schedule its one-shot "settle" re-check?
 *
 * The problem this answers: eligibility is evaluated only at event
 * instants. When a surface is presented — a chat opening is the
 * reported case — the window/focus event that triggers the evaluation
 * can fire a beat before the surface's editable has attached or
 * settled into its final state (open animations, async compose). That
 * evaluation finds no candidate and decides HIDE, and nothing ever
 * re-runs the search: in an idle surface almost no further
 * walk-allowed event fires, so the bubble stays away until the user
 * manufactures an event by tapping or typing — Joel's WhatsApp
 * complaint ("the bubble only appears once I start typing") on his
 * real phone, against a build whose gate passes every check on the
 * rig's already-settled screens.
 *
 * The fix mirrors the existing DEFER corroboration: a candidate found
 * by a re-check that was scheduled when the surface was presented
 * counts as *stable* (see [BubbleEligibilityPolicy.Input
 * .unfocusedCandidateStable]) — it demonstrably was not a transient
 * render, because it is still there hundreds of milliseconds later.
 *
 * Two stages bound the wait: a first re-check after
 * [FIRST_DELAY_MS], and — only when the first re-check itself still
 * found nothing — one last re-check after [SECOND_DELAY_MS], for slow
 * surfaces on slow devices. A re-check never schedules a first-stage
 * re-check, and nothing schedules past stage two, so a genuinely
 * field-less surface costs at most two extra evaluations per
 * presentation and then stays quiet.
 *
 * Pure (the event-type constants are inlined ints, the same pattern
 * [BubbleEligibilityPolicy] and [AccessibilityRefreshPolicy] use), so
 * the whole scheduling decision is JVM-testable; the service owns the
 * Handler and the package bookkeeping.
 */
object SettleRecheckPolicy {

    /** First settle re-check: comfortably past a surface-open animation. */
    const val FIRST_DELAY_MS = 600L

    /** Second (final) settle re-check, for slow attaches on slow devices. */
    const val SECOND_DELAY_MS = 1_500L

    /** The last stage a presentation burst may reach. */
    const val MAX_STAGE = 2

    /**
     * Event types that mean "a surface was just presented, or focus
     * just landed somewhere": the moments a raced evaluation is
     * plausible. A text change is deliberately absent — text changing
     * somewhere means a live field already exists, and if the search
     * still found nothing the surface is not one a settle re-check can
     * rescue. Content changes are absent for the same reason the tree
     * walk skips them (they fire continuously in busy surfaces).
     */
    fun isSettleTriggerEvent(eventType: Int?): Boolean = when (eventType) {
        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
        AccessibilityEvent.TYPE_WINDOWS_CHANGED,
        AccessibilityEvent.TYPE_VIEW_FOCUSED -> true
        else -> false
    }

    /**
     * Should a settle re-check be scheduled after this refresh?
     *
     * @param eventType the event that drove the refresh, or null for
     *   explicit refreshes and for the settle re-checks themselves
     *   (a null type can only schedule via [fromSettleRecheck]).
     * @param candidateFound this refresh found a focused field or an
     *   unfocused tree candidate — the surface has settled already,
     *   so no re-check is owed.
     * @param pendingStage the stage of the re-check already pending
     *   for this presentation burst, or 0 when none is pending. A
     *   pending re-check is never duplicated or postponed by later
     *   events: under an event storm the original deadline stands.
     * @param fromSettleRecheck this refresh IS a settle re-check
     *   (stage [settleStage]); only it may schedule the next stage.
     * @param settleStage the stage of this re-check when
     *   [fromSettleRecheck] is set.
     */
    fun shouldSchedule(
        eventType: Int?,
        candidateFound: Boolean,
        pendingStage: Int,
        fromSettleRecheck: Boolean = false,
        settleStage: Int = 0,
    ): Boolean {
        if (candidateFound) return false
        if (pendingStage > 0) return false
        if (fromSettleRecheck) return settleStage in 1 until MAX_STAGE
        return isSettleTriggerEvent(eventType)
    }

    /** Delay for the re-check that follows stage [stage] (0 = the presentation itself). */
    fun delayAfterStage(stage: Int): Long = when (stage) {
        0 -> FIRST_DELAY_MS
        1 -> SECOND_DELAY_MS
        else -> SECOND_DELAY_MS
    }

    /** The stage of the re-check scheduled after stage [stage]. */
    fun nextStage(stage: Int): Int = minOf(stage + 1, MAX_STAGE)
}
