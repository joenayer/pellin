package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * P0-WHATSAPP-ROUTE (2.3.21): the delivery route decision and the
 * paste read-back verification. The scenario these pin is the
 * corrected reading of Joel's WhatsApp recording: the composer is
 * focused with the keyboard up, but the editor publishes its
 * selection / SET_TEXT metadata only after the first text change, so
 * the strict proof cannot exist before the first keystroke — and
 * requiring it is what kept dictation from starting at all.
 */
class DeliveryRoutePolicyTest {

    @Test fun strictProofChoosesTheStrictRoute() {
        // Regression pin: whenever the strict proof exists, delivery
        // is the pre-2.3.21 SET_TEXT path — the paste route is a
        // fallback for absent proof, never an alternative to it.
        assertEquals(
            DeliveryRoutePolicy.Route.STRICT,
            DeliveryRoutePolicy.decide(DeliveryRoutePolicy.Input(
                focusedTargetPresent = true,
                strictProofPassed = true,
                focusedEligibilityPassed = true,
            )),
        )
        assertEquals(
            DeliveryRoutePolicy.Route.STRICT,
            DeliveryRoutePolicy.decide(DeliveryRoutePolicy.Input(
                focusedTargetPresent = true,
                strictProofPassed = true,
                focusedEligibilityPassed = false,
            )),
        )
    }

    @Test fun strictAbsentButFocusedEligibleChoosesPaste() {
        // Joel's WhatsApp composer before the first keystroke:
        // focused, eligible in every check, strict proof unpublished.
        assertEquals(
            DeliveryRoutePolicy.Route.PASTE_AT_CURSOR,
            DeliveryRoutePolicy.decide(DeliveryRoutePolicy.Input(
                focusedTargetPresent = true,
                strictProofPassed = false,
                focusedEligibilityPassed = true,
            )),
        )
    }

    @Test fun strictAbsentAndUnfocusedChoosesFocusFirst() {
        // No focused target, but a gate-passing unfocused candidate:
        // the start phase focuses it (the phase-1 assist) and the
        // route is decided again with a focused target in hand.
        assertEquals(
            DeliveryRoutePolicy.Route.FOCUS_FIRST,
            DeliveryRoutePolicy.decide(DeliveryRoutePolicy.Input(
                focusedTargetPresent = false,
                unfocusedCandidatePresent = true,
                unfocusedCandidateEligibilityPassed = true,
            )),
        )
    }

    @Test fun unfocusedWithoutCandidateHasNoRoute() {
        assertEquals(
            DeliveryRoutePolicy.Route.NONE,
            DeliveryRoutePolicy.decide(DeliveryRoutePolicy.Input()),
        )
        assertEquals(
            DeliveryRoutePolicy.Route.NONE,
            DeliveryRoutePolicy.decide(DeliveryRoutePolicy.Input(
                focusedTargetPresent = false,
                unfocusedCandidatePresent = true,
                unfocusedCandidateEligibilityPassed = false,
            )),
        )
    }

    @Test fun ineligibleFocusedTargetHasNoRoute() {
        // Password, data-sensitive and excluded fields all arrive as
        // eligibility-not-passed (the gate fails the first two itself;
        // the caller folds exclusions into the same fact): no route
        // exists and today's behaviour stands.
        assertEquals(
            DeliveryRoutePolicy.Route.NONE,
            DeliveryRoutePolicy.decide(DeliveryRoutePolicy.Input(
                focusedTargetPresent = true,
                strictProofPassed = false,
                focusedEligibilityPassed = false,
            )),
        )
    }

    // -- PasteVerification -------------------------------------------------

    @Test fun pasteIntoEmptyFieldVerifiesAtZero() {
        assertEquals(0, PasteVerification.insertionPoint("", "hello", "hello", 0, 0))
    }

    @Test fun pasteAtEndVerifies() {
        assertEquals(
            5, PasteVerification.insertionPoint("hello", " world", "hello world", 5, 5),
        )
    }

    @Test fun pasteInMiddleVerifiesAtCursor() {
        assertEquals(
            2, PasteVerification.insertionPoint("helo", "l", "hello", 2, 2),
        )
    }

    @Test fun pasteReplacingSelectionVerifiesAtSelectionStart() {
        assertEquals(
            6, PasteVerification.insertionPoint(
                "hello world", "there", "hello there", 6, 11,
            ),
        )
    }

    @Test fun pasteAtUnpublishedSelectionEndVerifies() {
        // The WhatsApp draft case: the capture recorded the
        // unpublished selection as the end of the text, and the paste
        // landed exactly there.
        assertEquals(
            5, PasteVerification.insertionPoint("draft", " more", "draft more", 5, 5),
        )
    }

    @Test fun unchangedFieldDoesNotVerify() {
        assertNull(PasteVerification.insertionPoint("hello", " world", "hello", 5, 5))
    }

    @Test fun wrongGrowthDoesNotVerify() {
        // Grew, but not by the pasted text (the editor rewrote it, or
        // the paste landed somewhere unrecognisable): unconfirmed,
        // never claimed.
        assertNull(PasteVerification.insertionPoint("hello", " world", "hello wurld", 5, 5))
        assertNull(PasteVerification.insertionPoint("hello", " world", "hello world!", 5, 5))
        assertNull(PasteVerification.insertionPoint("hello", " world", "say hello world", 5, 5))
    }

    @Test fun shrunkFieldDoesNotVerify() {
        assertNull(PasteVerification.insertionPoint("hello world", "!", "hello", 5, 5))
    }
}
