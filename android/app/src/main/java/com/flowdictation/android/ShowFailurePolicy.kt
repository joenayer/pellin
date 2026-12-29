package com.flowdictation.android

/**
 * A12 (Round 15): what [DictationService.refreshBubble] may do when
 * `BubbleManager.show()` fails.
 *
 * The pre-fix code wrote `prefs.bubbleEnabled = false` on ANY show()
 * failure (DictationService.kt:196–216 in the 2.3.24 tree). show()
 * fails for two different causes — the overlay permission is gone, or
 * the window could not be added — and the old code even distinguished
 * them for its error *message*, yet flipped the user's preference off
 * for both. A transient window-add failure (a racing window manager, a
 * surface mid-teardown) therefore silently disabled the bubble until
 * the user happened to find the switch again.
 *
 * This policy is the fix, kept pure so the whole classification is
 * JVM-testable with failing show() fakes at the policy level:
 *
 * - Permission loss must be *proven*: `show()` checks
 *   `Settings.canDrawOverlays` before any window work and returns
 *   false without touching the window manager when it is gone, so a
 *   failed show() with `canDrawOverlays == false` afterwards is proven
 *   permission loss — the only case that may disable the preference,
 *   and it surfaces as a state (Prefs.bubbleDisabledReason), never a
 *   silent write.
 * - Every other failure is transient until the bounded retry budget
 *   says otherwise: retry with backoff, preference untouched. When
 *   the budget is exhausted the failure is surfaced as a plain
 *   transient error — still without touching the preference, so the
 *   next ordinary refresh starts a fresh bounded cycle.
 */
object ShowFailurePolicy {

    enum class FailureKind { PERMISSION_LOSS, TRANSIENT_WINDOW_ADD }

    enum class Action {
        /** Try show() again after [Verdict.retryDelayMs]; preference untouched. */
        RETRY,

        /** Proven permission loss: disable the preference AND surface why. */
        DISABLE_AND_SURFACE,

        /** Retry budget exhausted on a transient failure: surface it; preference untouched. */
        SURFACE_TRANSIENT,
    }

    data class Verdict(
        val kind: FailureKind,
        val action: Action,
        val retryDelayMs: Long = 0L,
        /** True only for [Action.DISABLE_AND_SURFACE]. */
        val disablePreference: Boolean = false,
        /** The Prefs.bubbleDisabledReason value to store, when disabling. */
        val disabledReason: String? = null,
    )

    /** Retries granted to one refresh cycle before a transient failure is surfaced. */
    const val MAX_RETRIES = 3

    /** Backoff per retry attempt (0-based): 250 ms, 750 ms, 2 s. */
    val RETRY_DELAYS_MS = longArrayOf(250L, 750L, 2_000L)

    /**
     * Classify a failed show(). The caller re-reads the overlay
     * permission immediately after the failure ([canDrawOverlays] is
     * `BubbleManager.canShow()`), which is exactly the check show()
     * itself made first — so false here proves permission loss, and
     * true proves the failure was downstream, in the window add.
     */
    fun classify(canDrawOverlays: Boolean): FailureKind =
        if (canDrawOverlays) FailureKind.TRANSIENT_WINDOW_ADD
        else FailureKind.PERMISSION_LOSS

    /**
     * Decide the response to one failed show().
     *
     * @param canDrawOverlays the permission check, re-read after the failure
     * @param consecutiveFailures how many show() failures this refresh
     *   cycle has already seen (0 for the first failure)
     */
    fun decide(canDrawOverlays: Boolean, consecutiveFailures: Int): Verdict =
        when (classify(canDrawOverlays)) {
            FailureKind.PERMISSION_LOSS -> Verdict(
                kind = FailureKind.PERMISSION_LOSS,
                action = Action.DISABLE_AND_SURFACE,
                disablePreference = true,
                disabledReason = Prefs.BUBBLE_DISABLED_REASON_OVERLAY_PERMISSION,
            )
            FailureKind.TRANSIENT_WINDOW_ADD ->
                if (consecutiveFailures < MAX_RETRIES) {
                    Verdict(
                        kind = FailureKind.TRANSIENT_WINDOW_ADD,
                        action = Action.RETRY,
                        retryDelayMs = RETRY_DELAYS_MS[
                            consecutiveFailures.coerceIn(0, RETRY_DELAYS_MS.lastIndex)
                        ],
                    )
                } else {
                    Verdict(
                        kind = FailureKind.TRANSIENT_WINDOW_ADD,
                        action = Action.SURFACE_TRANSIENT,
                    )
                }
        }

    /**
     * Drive a show() fake through [decide]: the testable seam for the
     * service wiring. [attemptShow] returns show()'s boolean;
     * [canDrawOverlays] re-reads the permission after each failure.
     * Returns the outcome of the whole bounded cycle.
     */
    fun runShowCycle(
        attemptShow: () -> Boolean,
        canDrawOverlays: () -> Boolean,
    ): CycleOutcome {
        var failures = 0
        val delays = mutableListOf<Long>()
        while (true) {
            if (attemptShow()) {
                return CycleOutcome(
                    shown = true, attempts = failures + 1,
                    delaysMs = delays, verdict = null,
                )
            }
            val verdict = decide(canDrawOverlays(), failures)
            when (verdict.action) {
                Action.RETRY -> {
                    delays += verdict.retryDelayMs
                    failures++
                }
                Action.DISABLE_AND_SURFACE, Action.SURFACE_TRANSIENT ->
                    return CycleOutcome(
                        shown = false, attempts = failures + 1,
                        delaysMs = delays, verdict = verdict,
                    )
            }
        }
    }

    /** Result of [runShowCycle]: whether the bubble ended up shown, and at what cost. */
    data class CycleOutcome(
        val shown: Boolean,
        /** Total show() attempts made (initial try + retries). */
        val attempts: Int,
        /** Backoff delays that would have been waited between attempts, in order. */
        val delaysMs: List<Long>,
        /** The terminal verdict when the cycle did not show; null when it did. */
        val verdict: Verdict?,
    ) {
        /** True when this cycle may write bubbleEnabled = false (proven permission loss only). */
        val mayDisablePreference: Boolean
            get() = verdict?.disablePreference == true
    }
}
