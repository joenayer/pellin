package com.flowdictation.android

import android.view.accessibility.AccessibilityEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A13 (Round 15): the presence matrix — ONE suite pinning
 * (field kind × event sequence → visibility) across the whole chain
 * the phone actually runs:
 *
 *   BubbleEligibilityPolicy.decide
 *     → BubbleEligibilityPolicy.publishedEligible (hysteresis)
 *       → AutoBubblePolicy.shouldShow (automatic mode)
 *         → BubbleDisplayLatch (window hysteresis)
 *
 * Field kinds are expressed in the facts the accessibility service
 * reports to the policy, exactly as TypingAccessibilityService builds
 * them:
 * - password / data-sensitive / unsafe input type arrive as
 *   `candidateBlocked` (the service never reports them as editable);
 * - an excluded app, a turned-off category and a number field all
 *   arrive as `excluded` (Prefs.bubbleGateDecision → suppressed);
 * - Pellin's own surface arrives as `isOwnPackage`.
 *
 * EXCLUSION (facts-first, Round 15): the chat-composer 60-second
 * dwell-vanish sequence is NOT in this matrix. That mechanism is
 * unproven — live testing observed a vanish over ~20–30 s of dwell
 * (F-03) but no mechanism has been convicted, and A1 telemetry + the
 * A2 dwell harness exist to convict one before any sequence here
 * claims to pin it. Chat-shaped rows below pin only the composer's
 * *arrival* sequences, which are proven.
 */
class PresenceMatrixR15Test {

    private val windowState = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
    private val contentChanged = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
    private val viewFocused = AccessibilityEvent.TYPE_VIEW_FOCUSED

    /**
     * Feed a sequence of policy inputs through the full chain and
     * return the window visibility after each step settles. Each step
     * is fed twice — at its own time and again 800 ms later — so a
     * sustained hide matures through the latch while a step's own
     * verdict is what decides the outcome; steps advance 1 s apart.
     */
    private fun visibilityAfterEach(steps: List<BubbleEligibilityPolicy.Input>): List<Boolean> {
        var eligible = false
        val latch = BubbleDisplayLatch()
        var windowVisible = false
        var t = 0L
        val out = mutableListOf<Boolean>()
        for (step in steps) {
            val decision = BubbleEligibilityPolicy.decide(step)
            // The tree route is unobserved only for walk-skipped
            // refreshes; the sequences here use walk-allowed inputs,
            // so publishedEligible gets its default.
            eligible = BubbleEligibilityPolicy.publishedEligible(decision, eligible)
            val signal = AutoBubblePolicy.shouldShow(
                enabled = true, automatic = true, eligible = eligible, active = false,
            )
            repeat(2) { offset ->
                val action = latch.onSignal(signal, t + offset * 800L)
                if (action == BubbleDisplayLatch.Action.SHOW_NOW) windowVisible = true
                if (action == BubbleDisplayLatch.Action.HIDE_NOW) windowVisible = false
            }
            out += windowVisible
            t += 1_000L
        }
        return out
    }

    private fun visibleAfter(vararg steps: BubbleEligibilityPolicy.Input): Boolean =
        visibilityAfterEach(steps.toList()).last()

    // -- Standard field ------------------------------------------------------

    @Test fun standardField_focusShows_andGenuineLeaveHides() {
        val focused = BubbleEligibilityPolicy.Input(
            eventType = viewFocused, hasEditableFocused = true,
        )
        val noField = BubbleEligibilityPolicy.Input(eventType = windowState)
        assertEquals(listOf(true, false), visibilityAfterEach(listOf(focused, noField)))
    }

    @Test fun standardField_keyboardUpAloneNeverShows() {
        assertFalse(visibleAfter(BubbleEligibilityPolicy.Input(
            eventType = windowState, imeWindowPresent = true,
        )))
    }

    // -- Hard-blocked fields ---------------------------------------------------

    @Test fun passwordField_neverShows_onAnyRoute() {
        // Focused password, keyboard up, corroborating event: blocked wins.
        assertFalse(visibleAfter(BubbleEligibilityPolicy.Input(
            eventType = viewFocused, candidateBlocked = true, imeWindowPresent = true,
        )))
        // A blocked field arriving while a good field showed hides the bubble.
        val good = BubbleEligibilityPolicy.Input(
            eventType = viewFocused, hasEditableFocused = true,
        )
        val blocked = BubbleEligibilityPolicy.Input(
            eventType = viewFocused, candidateBlocked = true,
        )
        assertEquals(listOf(true, false), visibilityAfterEach(listOf(good, blocked)))
    }

    @Test fun dataSensitiveField_neverShows() {
        // The service reports an API 34+ data-sensitive candidate
        // through the same candidateBlocked fact as a password field.
        assertFalse(visibleAfter(BubbleEligibilityPolicy.Input(
            eventType = windowState, candidateBlocked = true,
            hasEditableInTree = false, imeWindowPresent = true,
        )))
    }

    // -- Suppressed surfaces ---------------------------------------------------

    @Test fun excludedApp_neverShows_evenWithAFocusedField() {
        assertFalse(visibleAfter(BubbleEligibilityPolicy.Input(
            eventType = viewFocused, excluded = true, hasEditableFocused = true,
        )))
        assertFalse(visibleAfter(BubbleEligibilityPolicy.Input(
            eventType = windowState, excluded = true,
            hasEditableInTree = true, imeWindowPresent = true,
            unfocusedCandidateStable = true,
        )))
    }

    @Test fun numberField_suppressedAsExcluded() {
        // Prefs.bubbleGateDecision suppresses a number field while
        // "Number fields" is off; the service passes that as excluded.
        assertFalse(visibleAfter(BubbleEligibilityPolicy.Input(
            eventType = viewFocused, excluded = true, hasEditableFocused = true,
        )))
    }

    @Test fun ownAppSurface_neverShows() {
        assertFalse(visibleAfter(BubbleEligibilityPolicy.Input(
            eventType = viewFocused, isOwnPackage = true, hasEditableFocused = true,
        )))
    }

    // -- Chat-shaped composer: arrival only (dwell-vanish excluded, see header) --

    @Test fun chatComposer_unfocusedComposerWithCorroboration_showsOnArrival() {
        assertTrue(visibleAfter(BubbleEligibilityPolicy.Input(
            eventType = windowState, hasEditableInTree = true,
        )))
        assertTrue(visibleAfter(BubbleEligibilityPolicy.Input(
            eventType = contentChanged, hasEditableInTree = true,
        )))
        assertTrue(visibleAfter(BubbleEligibilityPolicy.Input(
            eventType = null, hasEditableInTree = true, imeWindowPresent = true,
        )))
    }

    @Test fun chatComposer_uncorroboratedComposer_waitsForTheStableRecheck() {
        val firstSighting = BubbleEligibilityPolicy.Input(
            eventType = null, hasEditableInTree = true,
        )
        val stableRecheck = BubbleEligibilityPolicy.Input(
            eventType = null, hasEditableInTree = true,
            unfocusedCandidateStable = true,
        )
        // DEFER shows nothing yet; the stable re-check shows.
        assertEquals(listOf(false, true), visibilityAfterEach(listOf(firstSighting, stableRecheck)))
    }

    @Test fun chatComposer_candidateGoneAtRecheck_staysHidden() {
        val firstSighting = BubbleEligibilityPolicy.Input(
            eventType = null, hasEditableInTree = true,
        )
        val goneAtRecheck = BubbleEligibilityPolicy.Input(
            eventType = null, hasEditableInTree = false,
            unfocusedCandidateStable = true,
        )
        assertEquals(listOf(false, false), visibilityAfterEach(listOf(firstSighting, goneAtRecheck)))
    }

    // -- Cross-cutting rows ------------------------------------------------------

    @Test fun masterSwitchesOff_hideOnEveryFieldKind() {
        val focused = BubbleEligibilityPolicy.Input(
            eventType = viewFocused, hasEditableFocused = true,
        )
        assertFalse(visibleAfter(focused.copy(bubbleEnabled = false)))
        assertFalse(visibleAfter(focused.copy(autoInputEnabled = false)))
        // And the display policy agrees even if eligibility somehow said yes.
        assertFalse(AutoBubblePolicy.shouldShow(
            enabled = false, automatic = true, eligible = true, active = true,
        ))
    }

    @Test fun activeSession_keepsTheBubbleWhenEligibilityDrops() {
        // AutoBubblePolicy's active row: a take in flight keeps its
        // controls reachable even over a surface that stops being
        // eligible (keyboard or focus loss mid-take).
        assertTrue(AutoBubblePolicy.shouldShow(
            enabled = true, automatic = true, eligible = false, active = true,
        ))
    }

    @Test fun manualMode_bubbleDoesNotNeedEligibility() {
        assertTrue(AutoBubblePolicy.shouldShow(
            enabled = true, automatic = false, eligible = false, active = false,
        ))
    }

    @Test fun transientHideStorm_doesNotFlickerAStandardField() {
        // One walk-allowed SHOW, then alternating verdicts at the
        // latch level: the display latch (not eligibility) is what
        // keeps a busy surface from blinking — pinned here so the
        // matrix covers the latch's row too.
        val latch = BubbleDisplayLatch()
        assertEquals(BubbleDisplayLatch.Action.SHOW_NOW, latch.onSignal(true, 0))
        var t = 0L
        repeat(60) {
            t += 100
            val action = latch.onSignal(it % 2 == 0, t)
            assertFalse(action == BubbleDisplayLatch.Action.HIDE_NOW)
        }
    }
}
