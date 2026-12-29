package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P0-WHATSAPP-FOCUS-ASSIST (2.3.21): the focus-assist decision. The
 * scenario these pin is Joel's screen recording: the bubble shows on a
 * freshly opened WhatsApp chat (2.3.19), the composer is unfocused,
 * and a bubble tap answered "Tap into a text field first, then
 * dictate." — the user had to tap the field and then the bubble
 * again. The assist removes that round-trip, but only for the exact
 * case the recording proved; every other failure keeps today's toast.
 */
class FocusAssistPolicyTest {

    /** The recording's facts: an eligible, unfocused WhatsApp composer. */
    private fun eligibleUnfocusedCandidate() = FocusAssistPolicy.Input(
        focusedTargetPresent = false,
        candidatePresent = true,
        candidateOtherApp = true,
        candidateEffectivelyEditable = true,
        candidateEnabled = true,
        candidateVisible = true,
        candidatePassword = false,
        candidateSafeInputType = true,
        candidateDataSensitive = false,
        candidateGatePassedExceptFocus = true,
        excluded = false,
    )

    @Test fun eligibleUnfocusedCandidateAttemptsFocus() {
        assertEquals(
            FocusAssistPolicy.Decision.ATTEMPT_FOCUS,
            FocusAssistPolicy.decide(eligibleUnfocusedCandidate()),
        )
    }

    @Test fun focusedTargetPresentNeverAssists() {
        // Strict capture had a focused field and refused it (a hard
        // gate check, the replacement probe): that failure is not
        // about focus, and focusing another field would hijack the
        // field the user is actually in.
        assertEquals(
            FocusAssistPolicy.Decision.SHOW_TOAST,
            FocusAssistPolicy.decide(
                eligibleUnfocusedCandidate().copy(focusedTargetPresent = true),
            ),
        )
    }

    @Test fun noCandidateShowsTheToast() {
        assertEquals(
            FocusAssistPolicy.Decision.SHOW_TOAST,
            FocusAssistPolicy.decide(FocusAssistPolicy.Input()),
        )
        assertEquals(
            FocusAssistPolicy.Decision.SHOW_TOAST,
            FocusAssistPolicy.decide(
                eligibleUnfocusedCandidate().copy(candidatePresent = false),
            ),
        )
    }

    @Test fun optInsGateTheAssist() {
        assertEquals(
            FocusAssistPolicy.Decision.SHOW_TOAST,
            FocusAssistPolicy.decide(
                eligibleUnfocusedCandidate().copy(autoInputEnabled = false),
            ),
        )
        assertEquals(
            FocusAssistPolicy.Decision.SHOW_TOAST,
            FocusAssistPolicy.decide(
                eligibleUnfocusedCandidate().copy(bubbleEnabled = false),
            ),
        )
    }

    @Test fun excludedCandidateIsNeverFocused() {
        // App exclusions, turned-off categories and the number-field
        // rule all arrive as `excluded`; each wins over the assist
        // just as it wins over the bubble offer.
        assertEquals(
            FocusAssistPolicy.Decision.SHOW_TOAST,
            FocusAssistPolicy.decide(
                eligibleUnfocusedCandidate().copy(excluded = true),
            ),
        )
    }

    @Test fun ownAppCandidateIsNeverFocused() {
        assertEquals(
            FocusAssistPolicy.Decision.SHOW_TOAST,
            FocusAssistPolicy.decide(
                eligibleUnfocusedCandidate().copy(candidateOtherApp = false),
            ),
        )
    }

    @Test fun passwordCandidateIsNeverFocused() {
        assertEquals(
            FocusAssistPolicy.Decision.SHOW_TOAST,
            FocusAssistPolicy.decide(
                eligibleUnfocusedCandidate().copy(candidatePassword = true),
            ),
        )
    }

    @Test fun dataSensitiveCandidateIsNeverFocused() {
        assertEquals(
            FocusAssistPolicy.Decision.SHOW_TOAST,
            FocusAssistPolicy.decide(
                eligibleUnfocusedCandidate().copy(candidateDataSensitive = true),
            ),
        )
    }

    @Test fun unsafeInputTypeIsNeverFocused() {
        assertEquals(
            FocusAssistPolicy.Decision.SHOW_TOAST,
            FocusAssistPolicy.decide(
                eligibleUnfocusedCandidate().copy(candidateSafeInputType = false),
            ),
        )
    }

    @Test fun unusableCandidateIsNeverFocused() {
        assertEquals(
            FocusAssistPolicy.Decision.SHOW_TOAST,
            FocusAssistPolicy.decide(
                eligibleUnfocusedCandidate().copy(candidateEffectivelyEditable = false),
            ),
        )
        assertEquals(
            FocusAssistPolicy.Decision.SHOW_TOAST,
            FocusAssistPolicy.decide(
                eligibleUnfocusedCandidate().copy(candidateEnabled = false),
            ),
        )
        assertEquals(
            FocusAssistPolicy.Decision.SHOW_TOAST,
            FocusAssistPolicy.decide(
                eligibleUnfocusedCandidate().copy(candidateVisible = false),
            ),
        )
    }

    @Test fun candidateFailingTheGateExceptFocusIsNeverFocused() {
        // The walk's verdict is re-proven at focus time; a candidate
        // that no longer passes the eligibility gate bar focus (its
        // text-action support vanished, its selection state changed)
        // is not focused on the strength of a stale sighting.
        assertEquals(
            FocusAssistPolicy.Decision.SHOW_TOAST,
            FocusAssistPolicy.decide(
                eligibleUnfocusedCandidate().copy(candidateGatePassedExceptFocus = false),
            ),
        )
    }

    @Test fun retryScheduleIsBoundedAndSlowing() {
        assertEquals(100L, FocusAssistPolicy.retryDelayMs(0))
        assertEquals(300L, FocusAssistPolicy.retryDelayMs(1))
        assertEquals(500L, FocusAssistPolicy.retryDelayMs(2))
        assertNull(FocusAssistPolicy.retryDelayMs(3))
        assertNull(FocusAssistPolicy.retryDelayMs(4))
        assertEquals(3, FocusAssistPolicy.maxAttempts)
        val delays = FocusAssistPolicy.RETRY_DELAYS_MS
        for (i in 1 until delays.size) {
            assertTrue(delays[i - 1] < delays[i])
        }
    }

    @Test fun startOnlyWhenFocusWasAcceptedAndTheStrictGateCaptured() {
        assertEquals(
            FocusAssistPolicy.Resolution.START,
            FocusAssistPolicy.resolve(focusActionAccepted = true, capturedTarget = true),
        )
        // Focus landed but the strict gate still refused the field on
        // every retry: today's toast, not a weakened start.
        assertEquals(
            FocusAssistPolicy.Resolution.SHOW_TOAST,
            FocusAssistPolicy.resolve(focusActionAccepted = true, capturedTarget = false),
        )
        // The field refused the focus action itself: toast.
        assertEquals(
            FocusAssistPolicy.Resolution.SHOW_TOAST,
            FocusAssistPolicy.resolve(focusActionAccepted = false, capturedTarget = false),
        )
        assertEquals(
            FocusAssistPolicy.Resolution.SHOW_TOAST,
            FocusAssistPolicy.resolve(focusActionAccepted = false, capturedTarget = true),
        )
    }
}
