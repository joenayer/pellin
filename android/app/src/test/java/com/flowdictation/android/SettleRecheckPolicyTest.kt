package com.flowdictation.android

import android.view.accessibility.AccessibilityEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P0-WHATSAPP-SETTLE: the settle re-check scheduling rules. The
 * scenario these pin is Joel's WhatsApp complaint: a chat opens, the
 * one evaluation the window event triggers races the composer's
 * attach, finds nothing, and — before this policy — nothing ever
 * looked again until the user tapped or typed.
 */
class SettleRecheckPolicyTest {

    @Test fun windowStateChangeWithNoCandidateSchedules() {
        assertTrue(SettleRecheckPolicy.shouldSchedule(
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            candidateFound = false, pendingStage = 0,
        ))
    }

    @Test fun windowsChangedAndViewFocusedAlsoSchedule() {
        assertTrue(SettleRecheckPolicy.shouldSchedule(
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            candidateFound = false, pendingStage = 0,
        ))
        assertTrue(SettleRecheckPolicy.shouldSchedule(
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            candidateFound = false, pendingStage = 0,
        ))
    }

    @Test fun candidateFoundNeverSchedules() {
        assertFalse(SettleRecheckPolicy.shouldSchedule(
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            candidateFound = true, pendingStage = 0,
        ))
    }

    @Test fun contentAndTextEventsDoNotSchedule() {
        // A text change means a live field exists somewhere; a content
        // change fires continuously in busy surfaces. Neither is a
        // presentation instant this policy rescues.
        assertFalse(SettleRecheckPolicy.shouldSchedule(
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
            candidateFound = false, pendingStage = 0,
        ))
        assertFalse(SettleRecheckPolicy.shouldSchedule(
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            candidateFound = false, pendingStage = 0,
        ))
        assertFalse(SettleRecheckPolicy.shouldSchedule(
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED,
            candidateFound = false, pendingStage = 0,
        ))
        assertFalse(SettleRecheckPolicy.shouldSchedule(
            null, candidateFound = false, pendingStage = 0,
        ))
    }

    @Test fun pendingRecheckIsNeverDuplicatedOrPostponed() {
        // Under an event storm the original deadline stands: further
        // presentation events while one is pending schedule nothing.
        assertFalse(SettleRecheckPolicy.shouldSchedule(
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            candidateFound = false, pendingStage = 1,
        ))
        assertFalse(SettleRecheckPolicy.shouldSchedule(
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            candidateFound = false, pendingStage = 2,
        ))
    }

    @Test fun firstSettleRecheckMayScheduleTheSecondStage() {
        assertTrue(SettleRecheckPolicy.shouldSchedule(
            null, candidateFound = false, pendingStage = 0,
            fromSettleRecheck = true, settleStage = 1,
        ))
    }

    @Test fun secondSettleRecheckSchedulesNothingFurther() {
        // The burst is bounded: two extra evaluations per presentation,
        // then a field-less surface stays quiet.
        assertFalse(SettleRecheckPolicy.shouldSchedule(
            null, candidateFound = false, pendingStage = 0,
            fromSettleRecheck = true, settleStage = 2,
        ))
        assertFalse(SettleRecheckPolicy.shouldSchedule(
            null, candidateFound = false, pendingStage = 0,
            fromSettleRecheck = true, settleStage = 0,
        ))
    }

    @Test fun settleRecheckThatFindsACandidateSchedulesNothing() {
        assertFalse(SettleRecheckPolicy.shouldSchedule(
            null, candidateFound = true, pendingStage = 0,
            fromSettleRecheck = true, settleStage = 1,
        ))
    }

    @Test fun stageDelaysAndProgression() {
        assertEquals(SettleRecheckPolicy.FIRST_DELAY_MS,
            SettleRecheckPolicy.delayAfterStage(0))
        assertEquals(SettleRecheckPolicy.SECOND_DELAY_MS,
            SettleRecheckPolicy.delayAfterStage(1))
        assertEquals(1, SettleRecheckPolicy.nextStage(0))
        assertEquals(2, SettleRecheckPolicy.nextStage(1))
        assertEquals(2, SettleRecheckPolicy.nextStage(2))
        assertTrue(SettleRecheckPolicy.FIRST_DELAY_MS <
            SettleRecheckPolicy.SECOND_DELAY_MS)
    }
}
