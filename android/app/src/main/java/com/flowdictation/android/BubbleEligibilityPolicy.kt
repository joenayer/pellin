package com.flowdictation.android

import android.view.accessibility.AccessibilityEvent

/**
 * P0-WHATSAPP: the late-focus bubble-eligibility decision.
 *
 * The pre-fix gate had exactly one route to "eligible": a node that was
 * already input-focused (found by `findFocus(FOCUS_INPUT)`, or by the
 * custom-input tree walk whose gate also demanded `isFocused`). Apps
 * whose composer registers focus late — WhatsApp's chat screen is the
 * reported case: the message field is present, visible and editable in
 * the window tree when the chat opens, but takes input focus only once
 * the user taps it and starts typing — therefore got no bubble until
 * typing had already started, which is precisely when dictation is
 * wanted *instead* of typing.
 *
 * This policy adds a second, corroborated route: an editable node that
 * is merely *present* in the foreground app's tree can make the bubble
 * eligible when an independent signal says a typing surface has just
 * been presented — an input-method window is up, or a window / content
 * event for the foreground app just fired — or when the same unfocused
 * candidate is still there on a deferred re-check (it was not a
 * transient render). Without corroboration the answer is [Decision.DEFER]:
 * the service schedules exactly one re-check and shows nothing yet, so
 * a fleeting editable in a passing surface never flashes the bubble.
 *
 * Pure (no Android state beyond the inlined event-type constants, the
 * same pattern [AccessibilityRefreshPolicy] uses), so the whole
 * decision is unit-testable on the JVM. The service gathers the facts;
 * every hard safety rule stays where it has always lived:
 *
 * - [Input] facts about a *focused* candidate are only ever true when
 *   that candidate passed the service's full eligibility gate
 *   (`eligible()` in TypingAccessibilityService), focus included.
 * - Facts about a *tree* candidate are only ever true when that
 *   candidate passed the same gate with only the focus check waived
 *   (`eligibleExceptFocus()`): another app's node, effectively
 *   editable, enabled, visible, non-password, safe input type, not
 *   data-sensitive, and passing the eligibility variant of the
 *   text-action check. A password or otherwise blocked candidate is
 *   reported through [Input.candidateBlocked] instead, never through
 *   either editable flag, so this path can never promote one.
 * - Exclusions and category suppression are resolved by the caller
 *   (Prefs.bubbleGateDecision, unchanged) and arrive as
 *   [Input.excluded]; an excluded app wins over every route.
 */
object BubbleEligibilityPolicy {

    enum class Decision { SHOW, HIDE, DEFER }

    /**
     * @param bubbleEnabled the bubble master switch (Prefs.bubbleEnabled)
     * @param autoInputEnabled the automatic-typing opt-in (Prefs.autoInputEnabled)
     * @param eventType the AccessibilityEvent type that drove this
     *   refresh, or null for explicit refreshes (connect, monitor,
     *   capture, the deferred re-check)
     * @param isOwnPackage the candidate belongs to Pellin itself
     * @param excluded Prefs.bubbleGateDecision suppressed this package
     *   (app exclusion, turned-off category, or number field)
     * @param candidateBlocked a candidate exists but is hard-blocked:
     *   a password field, a data-sensitive field (API 34+), or an
     *   unsafe input type
     * @param hasEditableFocused a candidate passed the full gate,
     *   focus included (the pre-fix route)
     * @param hasEditableInTree a candidate passed the gate with only
     *   the focus check waived (the late-focus route)
     * @param imeWindowPresent an input-method window is present in the
     *   service's window list (the service's existing keyboardTop()
     *   signal: non-null top means the keyboard window exists)
     * @param unfocusedCandidateStable this evaluation is the deferred
     *   re-check for the same package whose unfocused candidate already
     *   produced a [Decision.DEFER], and the candidate is still there
     */
    data class Input(
        val bubbleEnabled: Boolean = true,
        val autoInputEnabled: Boolean = true,
        val eventType: Int? = null,
        val isOwnPackage: Boolean = false,
        val excluded: Boolean = false,
        val candidateBlocked: Boolean = false,
        val hasEditableFocused: Boolean = false,
        val hasEditableInTree: Boolean = false,
        val imeWindowPresent: Boolean = false,
        val unfocusedCandidateStable: Boolean = false,
    )

    /**
     * Event types that corroborate "a typing surface was just presented
     * in the foreground app": the window itself changed state or set,
     * the window's content changed (a chat rendering its composer is
     * one), focus landed on a view, or text changed somewhere. A
     * selection change alone does not corroborate — selections move in
     * read-only text too — and neither does an unrelated or absent
     * event; those go through the deferred re-check instead.
     */
    fun isCorroboratingEvent(eventType: Int?): Boolean = when (eventType) {
        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
        AccessibilityEvent.TYPE_WINDOWS_CHANGED,
        AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
        AccessibilityEvent.TYPE_VIEW_FOCUSED,
        AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> true
        else -> false
    }

    fun decide(input: Input): Decision = when {
        // Both product opt-ins gate everything, exactly as refresh()
        // has always required before inspecting any field.
        !input.bubbleEnabled || !input.autoInputEnabled -> Decision.HIDE
        // Our own windows never get the automatic bubble.
        input.isOwnPackage -> Decision.HIDE
        // Settings exclusions / categories / number fields win over
        // every route, including a perfectly focused field.
        input.excluded -> Decision.HIDE
        // A hard-blocked candidate (password, data-sensitive, unsafe
        // input type) never shows the bubble. The service reports a
        // blocked candidate only when it is the candidate it would
        // otherwise have used, so a blocked focused field still hides
        // even if some other view on screen is editable.
        input.candidateBlocked -> Decision.HIDE
        // The pre-fix route, unchanged: a focused, gate-passing field.
        input.hasEditableFocused -> Decision.SHOW
        // The late-focus route, corroborated.
        input.hasEditableInTree && input.imeWindowPresent -> Decision.SHOW
        input.hasEditableInTree && isCorroboratingEvent(input.eventType) ->
            Decision.SHOW
        input.hasEditableInTree && input.unfocusedCandidateStable ->
            Decision.SHOW
        // An uncorroborated unfocused candidate: say nothing yet. The
        // service re-checks once after DEFER_RECHECK_MS; a candidate
        // that is still there then arrives with
        // unfocusedCandidateStable set, and one that vanished arrives
        // with hasEditableInTree clear and hides below.
        input.hasEditableInTree -> Decision.DEFER
        // No candidate at all. An IME window on its own never shows
        // the bubble (keyboards sit over non-editable surfaces too).
        else -> Decision.HIDE
    }

    /**
     * The eligibility a [Decision] publishes to the bridge
     * (P0-FLICKER, 2.3.17). Two verdicts are not negative evidence and
     * must never tear down an established eligibility:
     *
     * - DEFER means "not enough evidence yet". Publishing false for
     *   it hid the bubble for the whole re-check interval, and
     *   repeated DEFERs (every walk-allowed selection change in a
     *   busy surface defers) blinked it at the re-check cadence.
     * - A HIDE from a refresh that never walked the tree
     *   ([treeRouteUnobserved]: a content-changed refresh, which by
     *   design skips the walk) and found no focused field says
     *   nothing about the unfocused tree route — the field it never
     *   looked for may still be on screen. In a scrolling list these
     *   refreshes fire ~10x a second, so each one hid a bubble the
     *   tree route had shown, until the next walk-allowed refresh
     *   showed it again: the flicker in Joel's Gmail recording.
     *
     * Both republish the bridge's current eligibility unchanged. A
     * HIDE from a refresh that DID observe (it walked, or it judged
     * a focused field) publishes false as before, so genuine leaves
     * still hide.
     */
    fun publishedEligible(
        decision: Decision,
        currentEligible: Boolean,
        treeRouteUnobserved: Boolean = false,
    ): Boolean = when (decision) {
        Decision.SHOW -> true
        Decision.DEFER -> currentEligible
        Decision.HIDE -> if (treeRouteUnobserved) currentEligible else false
    }
}
