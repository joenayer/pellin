package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A12 (Round 15): the show-failure policy. The bug under test is the
 * 2.3.24 behaviour: `DictationService.refreshBubble()` wrote
 * `prefs.bubbleEnabled = false` on ANY `BubbleManager.show()` failure,
 * so a transient window-add failure silently switched the user's
 * bubble off. These tests drive failing show() fakes through the
 * policy's cycle seam — the same seam the service wiring consults per
 * failure.
 */
class ShowFailurePolicyR15Test {

    // -- Classification ---------------------------------------------------

    @Test fun permissionGone_classifiesAsPermissionLoss() {
        assertEquals(
            ShowFailurePolicy.FailureKind.PERMISSION_LOSS,
            ShowFailurePolicy.classify(canDrawOverlays = false),
        )
    }

    @Test fun permissionPresent_classifiesAsTransientWindowAdd() {
        assertEquals(
            ShowFailurePolicy.FailureKind.TRANSIENT_WINDOW_ADD,
            ShowFailurePolicy.classify(canDrawOverlays = true),
        )
    }

    // -- Per-failure verdicts ----------------------------------------------

    @Test fun permissionLoss_disablesAndSurfaces_immediatelyWithoutRetry() {
        val v = ShowFailurePolicy.decide(canDrawOverlays = false, consecutiveFailures = 0)
        assertEquals(ShowFailurePolicy.Action.DISABLE_AND_SURFACE, v.action)
        assertTrue(v.disablePreference)
        assertEquals(
            Prefs.BUBBLE_DISABLED_REASON_OVERLAY_PERMISSION, v.disabledReason,
        )
        assertEquals(0L, v.retryDelayMs)
    }

    @Test fun transientFailure_retriesWithBackoff_andNeverDisables() {
        val delays = (0 until ShowFailurePolicy.MAX_RETRIES).map { attempt ->
            val v = ShowFailurePolicy.decide(canDrawOverlays = true, consecutiveFailures = attempt)
            assertEquals(ShowFailurePolicy.Action.RETRY, v.action)
            assertFalse(v.disablePreference)
            assertEquals(null, v.disabledReason)
            v.retryDelayMs
        }
        assertEquals(listOf(250L, 750L, 2_000L), delays)
        // Backoff is strictly increasing: a racing window manager gets
        // progressively more room, never a hammer loop.
        assertTrue(delays.zipWithNext().all { (a, b) -> b > a })
    }

    @Test fun transientFailure_afterTheBudget_surfacesButStillNeverDisables() {
        val v = ShowFailurePolicy.decide(
            canDrawOverlays = true,
            consecutiveFailures = ShowFailurePolicy.MAX_RETRIES,
        )
        assertEquals(ShowFailurePolicy.Action.SURFACE_TRANSIENT, v.action)
        assertFalse(v.disablePreference)
        assertEquals(null, v.disabledReason)
    }

    // -- Whole cycles with failing show() fakes ------------------------------

    @Test fun transientFailureThenRecovery_prefUntouched() {
        var shows = 0
        val outcome = ShowFailurePolicy.runShowCycle(
            attemptShow = { ++shows >= 3 }, // fail, fail, succeed
            canDrawOverlays = { true },
        )
        assertTrue(outcome.shown)
        assertEquals(3, outcome.attempts)
        assertEquals(listOf(250L, 750L), outcome.delaysMs)
        assertFalse(outcome.mayDisablePreference)
        assertEquals(null, outcome.verdict)
    }

    @Test fun transientFailureForever_exhaustsBudget_prefUntouched() {
        val outcome = ShowFailurePolicy.runShowCycle(
            attemptShow = { false },
            canDrawOverlays = { true },
        )
        assertFalse(outcome.shown)
        // Initial try + MAX_RETRIES retries, then the policy stops.
        assertEquals(1 + ShowFailurePolicy.MAX_RETRIES, outcome.attempts)
        assertEquals(ShowFailurePolicy.RETRY_DELAYS_MS.toList(), outcome.delaysMs)
        assertEquals(
            ShowFailurePolicy.Action.SURFACE_TRANSIENT, outcome.verdict!!.action,
        )
        assertFalse(outcome.mayDisablePreference)
    }

    @Test fun permissionLoss_disablesAndSurfaces_onTheFirstFailure() {
        var shows = 0
        val outcome = ShowFailurePolicy.runShowCycle(
            attemptShow = { shows++; false },
            canDrawOverlays = { false },
        )
        assertFalse(outcome.shown)
        assertEquals(1, outcome.attempts)
        assertEquals(1, shows)
        assertTrue(outcome.delaysMs.isEmpty())
        assertTrue(outcome.mayDisablePreference)
        assertEquals(
            Prefs.BUBBLE_DISABLED_REASON_OVERLAY_PERMISSION,
            outcome.verdict!!.disabledReason,
        )
    }

    @Test fun permissionLostMidRetryCycle_disablesAtOnce() {
        // Window-add fails transiently once; by the retry the overlay
        // permission has been revoked — the cycle must switch to the
        // permission path immediately, not spend the transient budget.
        var permission = true
        var attempts = 0
        val outcome = ShowFailurePolicy.runShowCycle(
            attemptShow = { attempts++; if (attempts == 2) permission = false; false },
            canDrawOverlays = { permission },
        )
        assertEquals(2, outcome.attempts)
        assertEquals(listOf(250L), outcome.delaysMs)
        assertTrue(outcome.mayDisablePreference)
        assertEquals(
            ShowFailurePolicy.Action.DISABLE_AND_SURFACE, outcome.verdict!!.action,
        )
    }

    @Test fun immediateSuccess_costsOneAttemptAndNoVerdict() {
        val outcome = ShowFailurePolicy.runShowCycle(
            attemptShow = { true },
            canDrawOverlays = { true },
        )
        assertTrue(outcome.shown)
        assertEquals(1, outcome.attempts)
        assertTrue(outcome.delaysMs.isEmpty())
        assertFalse(outcome.mayDisablePreference)
    }
}
