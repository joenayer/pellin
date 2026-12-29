package com.flowdictation.android

/**
 * P0-WHATSAPP-ROUTE (2.3.21): which route delivers a take into the
 * target field, decided at insert time.
 *
 * The ground truth (Joel's recording, corrected reading): in WhatsApp
 * the bubble shows and the composer is focused with the keyboard up,
 * but dictation cannot start until a character is typed — because
 * WhatsApp publishes its selection / SET_TEXT metadata only after the
 * first text change, and the strict [AutoInputPolicy.supportsTextActions]
 * proof was required both before recording started and again at
 * delivery. The 2.3.19 fix opened only the display (eligibility) gate.
 *
 * The routes:
 *
 * - [Route.STRICT]: the strict proof passes — the existing
 *   ACTION_SET_TEXT delivery, unchanged in every detail. It is chosen
 *   whenever its proof exists; the other routes are fallbacks for
 *   proof that cannot exist yet, never alternatives to it.
 * - [Route.PASTE_AT_CURSOR]: the strict proof is absent, but the
 *   focused target still passes every eligibility-grade check
 *   (effectively editable, enabled, visible, focused, not a password,
 *   safe input type, not data-sensitive, not excluded). The transcript
 *   is delivered the way Wispr-class apps deliver into such editors:
 *   pasted at the editor's own cursor (clipboard snapshot → write
 *   transcript clip → ACTION_PASTE → settle read-back verification →
 *   restore the snapshot). The editor's own cursor placement does the
 *   positioning the unpublished metadata could not describe.
 * - [Route.FOCUS_FIRST]: no focused target, but an eligible unfocused
 *   candidate exists — the start phase's answer (the focus assist
 *   focuses it and re-runs capture; delivery is then decided again
 *   with a focused target in hand). At insert time this route cannot
 *   be taken: a held target is required to deliver.
 * - [Route.NONE]: password, data-sensitive, excluded, ineligible, or
 *   no target at all — today's behaviour (start toast / delivery
 *   fallback), unchanged.
 *
 * Callers fold every hard block into the eligibility facts: a field
 * that fails any eligibility-grade check — password and
 * data-sensitive fields fail them inside the gate itself, exclusions
 * are resolved by the caller — arrives here as
 * eligibility-not-passed, so no input shape routes around them.
 *
 * Pure, so the whole decision is unit-testable on the JVM; the
 * service gathers the facts from the live node through the same
 * gateChecks the gate has always used.
 */
object DeliveryRoutePolicy {

    enum class Route { STRICT, PASTE_AT_CURSOR, FOCUS_FIRST, NONE }

    /**
     * @param focusedTargetPresent a target field holds input focus
     * @param strictProofPassed the strict supportsTextActions proof
     *   passes on the focused target (with every other hard check —
     *   the service's strict gate as a whole)
     * @param focusedEligibilityPassed the focused target passes the
     *   eligibility-grade checks (the gate with only the text-action
     *   proof taken at eligibility strictness)
     * @param unfocusedCandidatePresent an unfocused tree candidate
     *   exists (the walk only returns gate-passing candidates)
     * @param unfocusedCandidateEligibilityPassed that candidate
     *   passes the eligibility-grade checks bar focus
     */
    data class Input(
        val focusedTargetPresent: Boolean = false,
        val strictProofPassed: Boolean = false,
        val focusedEligibilityPassed: Boolean = false,
        val unfocusedCandidatePresent: Boolean = false,
        val unfocusedCandidateEligibilityPassed: Boolean = false,
    )

    fun decide(input: Input): Route = when {
        input.focusedTargetPresent && input.strictProofPassed -> Route.STRICT
        input.focusedTargetPresent && input.focusedEligibilityPassed ->
            Route.PASTE_AT_CURSOR
        input.focusedTargetPresent -> Route.NONE
        input.unfocusedCandidatePresent && input.unfocusedCandidateEligibilityPassed ->
            Route.FOCUS_FIRST
        else -> Route.NONE
    }
}

/**
 * P0-WHATSAPP-ROUTE: did the paste land? The settle read-back after
 * ACTION_PASTE must show the field's text grown by exactly the pasted
 * text — inserted at some split point (the editor's own cursor), or
 * replacing the range that was selected. Anything else (no change, a
 * partial change, the editor rewriting the text as it accepted it)
 * is unverified, and the caller treats the delivery as unconfirmed
 * rather than claiming a success it cannot see.
 *
 * Pure string logic, unit-tested on the JVM; the service supplies the
 * before/after field texts and the selection the capture recorded.
 */
object PasteVerification {

    /**
     * The offset in [before] at which [inserted] landed, proven by
     * [after], or null when [after] does not show exactly that growth.
     * The returned offset is the insertion point for a pure insertion,
     * or the start of the replaced range for a selection replacement.
     */
    fun insertionPoint(
        before: String,
        inserted: String,
        after: String,
        selectionStart: Int,
        selectionEnd: Int,
    ): Int? {
        if (inserted.isEmpty()) {
            return if (after == before) selectionStart.coerceIn(0, before.length) else null
        }
        // The selected range was replaced by the pasted text.
        val start = minOf(selectionStart, selectionEnd)
        val end = maxOf(selectionStart, selectionEnd)
        if (start >= 0 && end <= before.length && start < end &&
            after == before.substring(0, start) + inserted + before.substring(end)
        ) {
            return start
        }
        // A pure insertion grows the text by exactly the pasted length.
        if (after.length != before.length + inserted.length) return null
        // Candidate split points: the recorded cursor, the end of the
        // common prefix, and the split implied by the common suffix.
        // Any genuine insertion point satisfies at least one of them,
        // and each candidate is proven exactly before it is believed.
        val candidates = intArrayOf(
            selectionStart,
            commonPrefixLength(before, after),
            before.length - commonSuffixLength(before, after),
        )
        for (point in candidates) {
            if (point < 0 || point > before.length) continue
            if (after.substring(0, point) == before.substring(0, point) &&
                after.regionMatches(point, inserted, 0, inserted.length) &&
                after.substring(point + inserted.length) == before.substring(point)
            ) {
                return point
            }
        }
        return null
    }

    private fun commonPrefixLength(a: String, b: String): Int {
        val limit = minOf(a.length, b.length)
        var i = 0
        while (i < limit && a[i] == b[i]) i++
        return i
    }

    private fun commonSuffixLength(a: String, b: String): Int {
        val limit = minOf(a.length, b.length)
        var i = 0
        while (i < limit && a[a.length - 1 - i] == b[b.length - 1 - i]) i++
        return i
    }
}

/**
 * C2 (Round 15): warm the field before the paste route.
 *
 * The start gate forgives a cold field's unpublished actions, but the
 * paste route then demands an accepted ACTION_PASTE from that same
 * unpublished editor — where the editor withholds paste too, no route
 * remains, by construction (clipboard diagnosis §4). A user's own tap
 * on the field is what makes such editors publish their actions, so on
 * a floor-grade (PASTE_AT_CURSOR) target the service first performs
 * that warming interaction (focus/click on the target node) and lets
 * it settle, then re-decides the route from fresh facts: STRICT may
 * open; if not, the paste is attempted against the warmed editor.
 *
 * The strict route is never warmed — its proof already exists, and
 * warming could only disturb a field that is ready. NONE is never
 * warmed: a field that fails the eligibility floor is refused, not
 * coaxed. Pure: the service performs the node action and the settle;
 * this policy only says when warming is owed and the re-decision is
 * [DeliveryRoutePolicy.decide] on the fresh facts, unchanged.
 */
object FieldWarmingPolicy {

    /** Warming is owed exactly when the paste route was chosen. */
    fun shouldWarm(route: DeliveryRoutePolicy.Route): Boolean =
        route == DeliveryRoutePolicy.Route.PASTE_AT_CURSOR

    /** Settle after the warming tap, on the codebase's trusted first stage. */
    val SETTLE_MS: Long = SettleRecheckPolicy.FIRST_DELAY_MS
}

/**
 * C1 (Round 15): patient paste verification.
 *
 * The paste route used to accept exactly one `refresh()` read-back:
 * an editor that applies the paste asynchronously — at +150, +300,
 * +600 ms — failed as INSERTION_UNCONFIRMED even when the paste landed
 * moments later (clipboard diagnosis §1d/§4). The read-back is now a
 * bounded settle-and-recheck on the staged delays the codebase
 * already trusts ([SettleRecheckPolicy]): an immediate read, one
 * after the first stage delay, one after the second. UNCONFIRMED may
 * only be declared after the full patience window. Verification stays
 * read-only and exact — [PasteVerification.insertionPoint] is still
 * the only proof accepted; patience widens how often the honest proof
 * is observed, never what counts as proof.
 *
 * The outcome also separates the two ways patience can end without
 * proof, because C5 makes the clipboard state depend on it:
 *
 * - [Outcome.ABSENT_PROVEN]: the final successful read shows the
 *   field byte-identical to before the paste, and the selection was
 *   collapsed — the pasted words provably never landed (a non-empty
 *   selection could have been replaced by identical text, which is
 *   why that shape stays UNKNOWN).
 * - [Outcome.UNKNOWN]: anything else — the text changed but not by
 *   exact growth, reads failed, or the selection shape above. The
 *   words may be in the field; hands stay off.
 *
 * Pure orchestration over two seams ([readBack], [wait]) so tests can
 * drive async-editor fakes on virtual time; the service supplies the
 * live node refresh and a bounded main-thread wait.
 */
object PasteSettlePolicy {

    enum class Outcome { VERIFIED, ABSENT_PROVEN, UNKNOWN }

    data class Result(
        val outcome: Outcome,
        /** The proven insertion offset when [outcome] is VERIFIED. */
        val insertionPoint: Int?,
        /** How many read-backs were performed (1..[MAX_ATTEMPTS]). */
        val attemptsUsed: Int,
        /** The last successfully read field text, or null when no read succeeded. */
        val finalText: String?,
    )

    /** Immediate read + one read per settle stage. */
    val MAX_ATTEMPTS: Int = SettleRecheckPolicy.MAX_STAGE + 1

    /** The wait owed before read [attempt] (0-based); the first read is immediate. */
    fun delayBeforeAttempt(attempt: Int): Long = when {
        attempt <= 0 -> 0L
        else -> SettleRecheckPolicy.delayAfterStage(attempt - 1)
    }

    fun verify(
        before: String,
        inserted: String,
        selectionStart: Int,
        selectionEnd: Int,
        readBack: () -> String?,
        wait: (Long) -> Unit,
    ): Result {
        var attempts = 0
        var lastText: String? = null
        var lastReadSucceeded = false
        while (attempts < MAX_ATTEMPTS) {
            val delay = delayBeforeAttempt(attempts)
            if (delay > 0) wait(delay)
            attempts++
            val text = readBack()
            if (text == null) {
                lastReadSucceeded = false
                continue
            }
            lastReadSucceeded = true
            lastText = text
            val point = PasteVerification.insertionPoint(
                before, inserted, text, selectionStart, selectionEnd,
            )
            if (point != null) {
                return Result(Outcome.VERIFIED, point, attempts, text)
            }
        }
        val collapsed = selectionStart == selectionEnd
        return if (lastReadSucceeded && collapsed && lastText == before) {
            Result(Outcome.ABSENT_PROVEN, null, attempts, lastText)
        } else {
            Result(Outcome.UNKNOWN, null, attempts, lastText)
        }
    }

    /**
     * C5: the result an unconfirmed settle outcome maps to, or null
     * for VERIFIED (which has its own path). ABSENT_PROVEN keeps the
     * plain INSERTION_UNCONFIRMED — its message points at Pellin,
     * because the prior clip is being restored and the words are NOT
     * left on the clipboard. UNKNOWN maps to PASTE_UNCONFIRMED, whose
     * message says the words are on the clipboard.
     */
    fun unconfirmedResult(outcome: Outcome): AutoInputResult? = when (outcome) {
        Outcome.VERIFIED -> null
        Outcome.ABSENT_PROVEN -> AutoInputResult.INSERTION_UNCONFIRMED
        Outcome.UNKNOWN -> AutoInputResult.PASTE_UNCONFIRMED
    }

    /**
     * C5: whose clipboard the take leaves behind. A verified paste
     * restores the user's prior clip (I-083); so does a proven-absent
     * paste — the words demonstrably never landed, so the honest
     * clipboard state is the user's own clip back. An UNKNOWN paste
     * restores nothing: the paste clip (holding the words) stays.
     */
    fun shouldRestorePriorClip(outcome: Outcome): Boolean =
        outcome == Outcome.VERIFIED || outcome == Outcome.ABSENT_PROVEN
}
