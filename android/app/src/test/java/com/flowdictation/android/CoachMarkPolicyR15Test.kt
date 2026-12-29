package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D10 (Round 15, Stream D): the first-bubble coach mark's once-only
 * logic — shown at most once, at the first eligible appearance after
 * setup, and dismissed permanently by the first take or a close.
 */
class CoachMarkPolicyR15Test {

    @Test fun showsExactlyAtTheFirstEligibleAppearance() {
        val ready = CoachMarkPolicy.State(setupComplete = true)
        assertTrue(CoachMarkPolicy.shouldShow(ready))
        // Eligibility is spent by the showing itself.
        val shown = CoachMarkPolicy.onShown(ready)
        assertFalse(CoachMarkPolicy.shouldShow(shown))
    }

    @Test fun appearanceBeforeSetupCompletesDoesNotSpendTheShowing() {
        val early = CoachMarkPolicy.State(setupComplete = false)
        assertFalse(CoachMarkPolicy.shouldShow(early))
        // Setup completing later still earns the one showing.
        assertTrue(CoachMarkPolicy.shouldShow(early.copy(setupComplete = true)))
    }

    @Test fun firstTakeDismissesPermanently() {
        var state = CoachMarkPolicy.State(setupComplete = true)
        state = CoachMarkPolicy.onShown(state)
        state = CoachMarkPolicy.onFirstTakeCompleted(state)
        assertTrue(state.dismissed)
        assertFalse(CoachMarkPolicy.shouldShow(state))
        // A take completed before the mark ever showed spends it too:
        // explaining the bubble after its first successful use is noise.
        val spentEarly = CoachMarkPolicy.onFirstTakeCompleted(CoachMarkPolicy.State(setupComplete = true))
        assertFalse(CoachMarkPolicy.shouldShow(spentEarly))
    }

    @Test fun explicitCloseDismissesPermanently() {
        var state = CoachMarkPolicy.State(setupComplete = true)
        state = CoachMarkPolicy.onShown(state)
        state = CoachMarkPolicy.onDismissed(state, CoachMarkPolicy.Dismissal.EXPLICIT_CLOSE)
        assertFalse(CoachMarkPolicy.shouldShow(state))
        // Dismissal is terminal: no later transition revives it.
        val after = CoachMarkPolicy.onShown(state)
        assertFalse(CoachMarkPolicy.shouldShow(after))
    }

    @Test fun theMarkSaysTheOneThingItExistsToSay() {
        assertEquals("Tap to dictate — your words go in the box", CoachMarkPolicy.MESSAGE)
    }
}
