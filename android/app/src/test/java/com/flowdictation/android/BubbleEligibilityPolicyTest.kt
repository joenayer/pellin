package com.flowdictation.android

import android.view.accessibility.AccessibilityEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P0-WHATSAPP: the late-focus bubble-eligibility policy
 * ([BubbleEligibilityPolicy]).
 *
 * The scenario under test is Joel's phone: a WhatsApp chat opens, the
 * composer is in the window tree but has not taken input focus, and
 * the bubble must appear *before* any typing — while every behaviour
 * the existing gates pin (password fields hidden, exclusions winning,
 * non-editable surfaces hidden, both opt-ins required) still holds.
 *
 * Facts fed to the policy are the service's: hasEditableFocused means
 * the candidate passed the full gate with focus; hasEditableInTree
 * means it passed the same gate with only the focus check waived.
 */
class BubbleEligibilityPolicyTest {

    private val windowStateChanged = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
    private val windowsChanged = AccessibilityEvent.TYPE_WINDOWS_CHANGED
    private val contentChanged = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
    private val viewFocused = AccessibilityEvent.TYPE_VIEW_FOCUSED
    private val textChanged = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
    private val selectionChanged = AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED

    private fun decide(input: BubbleEligibilityPolicy.Input) =
        BubbleEligibilityPolicy.decide(input)

    private val show = BubbleEligibilityPolicy.Decision.SHOW
    private val hide = BubbleEligibilityPolicy.Decision.HIDE
    private val defer = BubbleEligibilityPolicy.Decision.DEFER

    // -- The reported bug ---------------------------------------------------

    @Test fun whatsappChatOpen_windowStateEventWithUnfocusedComposer_shows() {
        // Chat opens: window-state event for the chat, composer present
        // in the tree, nothing focused yet, no keyboard up.
        assertEquals(show, decide(BubbleEligibilityPolicy.Input(
            eventType = windowStateChanged,
            hasEditableInTree = true,
        )))
    }

    @Test fun whatsappChatOpen_contentChangeWithUnfocusedComposer_shows() {
        // The chat renders (message list + composer) as content changes
        // under the already-foreground window.
        assertEquals(show, decide(BubbleEligibilityPolicy.Input(
            eventType = contentChanged,
            hasEditableInTree = true,
        )))
    }

    @Test fun whatsappChatOpen_keyboardAlreadyUp_showsWithoutEvent() {
        // Switching chats with the keyboard left open: an explicit
        // refresh (no driving event) still shows on the IME signal.
        assertEquals(show, decide(BubbleEligibilityPolicy.Input(
            eventType = null,
            hasEditableInTree = true,
            imeWindowPresent = true,
        )))
    }

    @Test fun unfocusedComposerNoSignal_defersThenStableRecheckShows() {
        // First sighting with no corroboration at all: say nothing yet.
        assertEquals(defer, decide(BubbleEligibilityPolicy.Input(
            eventType = null,
            hasEditableInTree = true,
        )))
        // The service's deferred re-check finds the same package's
        // candidate still there: it was a real composer, not a
        // transient render.
        assertEquals(show, decide(BubbleEligibilityPolicy.Input(
            eventType = null,
            hasEditableInTree = true,
            unfocusedCandidateStable = true,
        )))
    }

    @Test fun unfocusedComposerGoneAtRecheck_hides() {
        assertEquals(hide, decide(BubbleEligibilityPolicy.Input(
            eventType = null,
            hasEditableInTree = false,
            unfocusedCandidateStable = true,
        )))
    }

    @Test fun selectionChangeAloneDoesNotCorroborate() {
        // Selections move in read-only text too; a selection event over
        // an unfocused candidate defers to the stability re-check.
        assertEquals(defer, decide(BubbleEligibilityPolicy.Input(
            eventType = selectionChanged,
            hasEditableInTree = true,
        )))
        assertFalse(BubbleEligibilityPolicy.isCorroboratingEvent(selectionChanged))
    }

    @Test fun corroboratingEventSetIsExactlyTheNamedFive() {
        for (type in listOf(
            windowStateChanged, windowsChanged, contentChanged, viewFocused, textChanged,
        )) {
            assertTrue(
                "event type $type must corroborate",
                BubbleEligibilityPolicy.isCorroboratingEvent(type),
            )
        }
        assertFalse(BubbleEligibilityPolicy.isCorroboratingEvent(selectionChanged))
        assertFalse(BubbleEligibilityPolicy.isCorroboratingEvent(null))
        assertFalse(BubbleEligibilityPolicy.isCorroboratingEvent(
            AccessibilityEvent.TYPE_VIEW_CLICKED))
    }

    // -- Pre-fix behaviour, preserved ----------------------------------------

    @Test fun focusedFieldShowsAsBefore() {
        assertEquals(show, decide(BubbleEligibilityPolicy.Input(
            eventType = null,
            hasEditableFocused = true,
        )))
        assertEquals(show, decide(BubbleEligibilityPolicy.Input(
            eventType = selectionChanged,
            hasEditableFocused = true,
        )))
    }

    @Test fun noCandidateHides_evenWithKeyboardUp() {
        // A keyboard over a non-editable surface (or no surface at all)
        // never shows the bubble on its own.
        assertEquals(hide, decide(BubbleEligibilityPolicy.Input(
            eventType = windowStateChanged,
        )))
        assertEquals(hide, decide(BubbleEligibilityPolicy.Input(
            eventType = contentChanged,
            imeWindowPresent = true,
        )))
    }

    @Test fun passwordOrBlockedCandidateHidesOnEveryRoute() {
        // Blocked focused field, keyboard up.
        assertEquals(hide, decide(BubbleEligibilityPolicy.Input(
            eventType = viewFocused,
            candidateBlocked = true,
            imeWindowPresent = true,
        )))
        // Blocked candidate reported instead of a tree editable.
        assertEquals(hide, decide(BubbleEligibilityPolicy.Input(
            eventType = windowStateChanged,
            candidateBlocked = true,
        )))
    }

    @Test fun excludedAppWinsOverFocusedAndTreeRoutes() {
        assertEquals(hide, decide(BubbleEligibilityPolicy.Input(
            eventType = viewFocused,
            excluded = true,
            hasEditableFocused = true,
        )))
        assertEquals(hide, decide(BubbleEligibilityPolicy.Input(
            eventType = windowStateChanged,
            excluded = true,
            hasEditableInTree = true,
            imeWindowPresent = true,
            unfocusedCandidateStable = true,
        )))
    }

    @Test fun ownPackageNeverShows() {
        assertEquals(hide, decide(BubbleEligibilityPolicy.Input(
            eventType = viewFocused,
            isOwnPackage = true,
            hasEditableFocused = true,
        )))
    }

    @Test fun masterSwitchesGateEverything() {
        val full = BubbleEligibilityPolicy.Input(
            eventType = windowStateChanged,
            hasEditableFocused = true,
            hasEditableInTree = true,
            imeWindowPresent = true,
        )
        assertEquals(show, decide(full))
        assertEquals(hide, decide(full.copy(bubbleEnabled = false)))
        assertEquals(hide, decide(full.copy(autoInputEnabled = false)))
    }

    // P0-FLICKER (2.3.17): what a decision publishes. DEFER must never
    // tear down an established eligibility — before the fix it
    // published false, hiding the bubble for the whole re-check
    // interval on every uncorroborated walk-allowed event.
    @Test fun deferPublishesCurrentEligibilityUnchanged() {
        assertTrue(BubbleEligibilityPolicy.publishedEligible(
            BubbleEligibilityPolicy.Decision.DEFER, currentEligible = true))
        assertFalse(BubbleEligibilityPolicy.publishedEligible(
            BubbleEligibilityPolicy.Decision.DEFER, currentEligible = false))
    }

    @Test fun showAndHidePublishTheirVerdicts() {
        assertTrue(BubbleEligibilityPolicy.publishedEligible(
            BubbleEligibilityPolicy.Decision.SHOW, currentEligible = false))
        assertFalse(BubbleEligibilityPolicy.publishedEligible(
            BubbleEligibilityPolicy.Decision.HIDE, currentEligible = true))
    }

    // P0-FLICKER (2.3.17): a HIDE decided by a refresh that never
    // walked the tree (content-changed refreshes skip the walk) is
    // not evidence about the unfocused route — in a scrolling list
    // those refreshes fired ~10x a second and each one tore down the
    // eligibility the tree route had established.
    @Test fun hideFromAnUnobservedTreeRoutePublishesCurrentEligibility() {
        assertTrue(BubbleEligibilityPolicy.publishedEligible(
            BubbleEligibilityPolicy.Decision.HIDE, currentEligible = true,
            treeRouteUnobserved = true))
        assertFalse(BubbleEligibilityPolicy.publishedEligible(
            BubbleEligibilityPolicy.Decision.HIDE, currentEligible = false,
            treeRouteUnobserved = true))
    }

    @Test fun showWinsEvenWhenTheTreeRouteWasUnobserved() {
        assertTrue(BubbleEligibilityPolicy.publishedEligible(
            BubbleEligibilityPolicy.Decision.SHOW, currentEligible = false,
            treeRouteUnobserved = true))
    }
}
