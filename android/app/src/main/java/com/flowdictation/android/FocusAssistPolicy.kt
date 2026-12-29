package com.flowdictation.android

/**
 * P0-WHATSAPP-FOCUS-ASSIST (2.3.21): may a bubble tap that found no
 * FOCUSED field try to focus the eligible unfocused candidate itself,
 * instead of sending the user to tap the field first?
 *
 * The scenario is Joel's screen recording (Oct 26): since 2.3.19 the
 * bubble appears on a freshly opened WhatsApp chat — the composer is
 * present, visible and editable, but holds no input focus until it is
 * tapped. Tapping the bubble then ran the strict capture gate, which
 * (correctly) refuses an unfocused field, and the only answer the user
 * got was the toast "Tap into a text field first, then dictate." —
 * tap the field, then tap the bubble again: one round-trip too many.
 *
 * This policy governs the removal of that round-trip. When strict
 * capture has failed and the failure is *only* the missing focus —
 * no focused target existed to judge, and an unfocused candidate is
 * present that passes every other check the bubble-eligibility path
 * applies — the service may perform ACTION_FOCUS on that candidate
 * once and then re-run the *unchanged strict* capture gate on a
 * bounded retry schedule ([RETRY_DELAYS_MS]). Dictation starts only
 * when the strict gate then passes on the genuinely focused field;
 * the assist never captures, snapshots or writes through the
 * unfocused candidate itself.
 *
 * Every hard safety rule is re-stated here as an input fact, so a
 * candidate that is a password field, data-sensitive, of an unsafe
 * input type, not effectively editable, disabled, invisible, one of
 * our own windows, or suppressed by the user's exclusions / categories
 * / number-field rule can never be focused by this path — the service
 * gathers the facts from the node through the same checks the gate
 * already uses ([TypingAccessibilityService] gateChecks /
 * eligibleExceptFocus and Prefs.bubbleGateDecision), never through a
 * parallel set of criteria.
 *
 * Pure, so the whole attempt / toast / start decision is unit-testable
 * on the JVM; the node actions live behind the service's seam.
 */
object FocusAssistPolicy {

    /** What the tap should do after strict capture has failed. */
    enum class Decision { ATTEMPT_FOCUS, SHOW_TOAST }

    /** What the tap resolves to once the assist has run its course. */
    enum class Resolution { START, SHOW_TOAST }

    /**
     * Delays before each strict-gate retry after the focus action, in
     * the SettleRecheckPolicy style: a first look almost immediately
     * (focus usually lands within a frame or two), then two slower
     * looks for slow surfaces on slow devices. Three attempts bound
     * the tap's worst case at ~900 ms plus the gate runs themselves;
     * after that the tap resolves to today's toast, unchanged.
     */
    val RETRY_DELAYS_MS = longArrayOf(100L, 300L, 500L)

    /**
     * @param autoInputEnabled the automatic-typing opt-in
     *   (Prefs.autoInputEnabled)
     * @param bubbleEnabled the bubble master switch (Prefs.bubbleEnabled)
     * @param focusedTargetPresent a focused input existed when strict
     *   capture failed — the failure was then about that field (a hard
     *   gate check, the replacement probe), not about missing focus,
     *   and focusing something else would hijack the user's context
     * @param candidatePresent an unfocused tree candidate exists (the
     *   walk only returns one that passed the eligibility gate with
     *   the focus check waived)
     * @param candidateOtherApp the candidate belongs to another app,
     *   never to Pellin itself
     * @param candidateEffectivelyEditable effectively editable per the
     *   gate's own definition
     * @param candidateEnabled the candidate is enabled
     * @param candidateVisible the candidate is visible to the user
     * @param candidatePassword the candidate is a password field
     * @param candidateSafeInputType the candidate's input type is one
     *   the strict gate accepts
     * @param candidateDataSensitive the candidate is marked
     *   accessibility-data-sensitive (API 34+)
     * @param candidateGatePassedExceptFocus the candidate passed the
     *   full eligibility gate with only the focus check waived
     *   (eligibleExceptFocus) at focus time — the walk's verdict,
     *   re-proven on the live node before any action is taken
     * @param excluded Prefs.bubbleGateDecision suppressed the
     *   candidate's package (app exclusion, turned-off category, or
     *   number field)
     */
    data class Input(
        val autoInputEnabled: Boolean = true,
        val bubbleEnabled: Boolean = true,
        val focusedTargetPresent: Boolean = false,
        val candidatePresent: Boolean = false,
        val candidateOtherApp: Boolean = false,
        val candidateEffectivelyEditable: Boolean = false,
        val candidateEnabled: Boolean = false,
        val candidateVisible: Boolean = false,
        val candidatePassword: Boolean = false,
        val candidateSafeInputType: Boolean = false,
        val candidateDataSensitive: Boolean = false,
        val candidateGatePassedExceptFocus: Boolean = false,
        val excluded: Boolean = false,
    )

    fun decide(input: Input): Decision = when {
        // Both product opt-ins gate the assist exactly as they gate
        // capture itself; capture should not have run without them,
        // and the assist never widens that.
        !input.autoInputEnabled || !input.bubbleEnabled -> Decision.SHOW_TOAST
        // Strict capture had a focused field to judge and refused it:
        // the failure is not "no focus", and focusing a different,
        // unfocused field would move the user's context out from
        // under the field they are actually in.
        input.focusedTargetPresent -> Decision.SHOW_TOAST
        // Nothing to focus: today's answer stands.
        !input.candidatePresent -> Decision.SHOW_TOAST
        // Settings exclusions / categories / number fields win over
        // the assist just as they win over the bubble offer itself.
        input.excluded -> Decision.SHOW_TOAST
        // The candidate must be another app's real, usable text field,
        // re-proven at focus time: our own windows, a password field,
        // a data-sensitive field, an unsafe input type, or a node the
        // gate would not pass (bar focus) is never focused.
        !input.candidateOtherApp -> Decision.SHOW_TOAST
        !input.candidateEffectivelyEditable -> Decision.SHOW_TOAST
        !input.candidateEnabled -> Decision.SHOW_TOAST
        !input.candidateVisible -> Decision.SHOW_TOAST
        input.candidatePassword -> Decision.SHOW_TOAST
        !input.candidateSafeInputType -> Decision.SHOW_TOAST
        input.candidateDataSensitive -> Decision.SHOW_TOAST
        !input.candidateGatePassedExceptFocus -> Decision.SHOW_TOAST
        else -> Decision.ATTEMPT_FOCUS
    }

    /**
     * The delay before retry [attempt] (0-based), or null when the
     * schedule is exhausted. Attempt 0 runs [RETRY_DELAYS_MS][0] after
     * the focus action.
     */
    fun retryDelayMs(attempt: Int): Long? = RETRY_DELAYS_MS.getOrNull(attempt)

    /** How many strict-gate retries the schedule allows in total. */
    val maxAttempts: Int get() = RETRY_DELAYS_MS.size

    /**
     * The tap's final resolution. START only when the focus action was
     * accepted *and* a retry of the unchanged strict gate captured a
     * target; every other outcome — action refused, field unfocusable,
     * gate still failing after the last retry — is today's toast.
     */
    fun resolve(focusActionAccepted: Boolean, capturedTarget: Boolean): Resolution =
        if (focusActionAccepted && capturedTarget) Resolution.START else Resolution.SHOW_TOAST
}
