package com.flowdictation.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoStopNoticePolicyTest {
    @Test fun shownOnceTheHistoryNoticeIsAlreadyOutOfTheWay() {
        assertTrue(AutoStopNoticePolicy.shouldShow(shown = false, historyNoticeShown = true))
    }

    @Test fun waitsWhileTheHistoryNoticeIsStillOwed() {
        // The two notices never stack: when the history notice is due in
        // the same resume it goes first, and this one waits for a later
        // resume — by then the history flag reads shown.
        assertFalse(AutoStopNoticePolicy.shouldShow(shown = false, historyNoticeShown = false))
    }

    @Test fun neverShowsTwice() {
        assertFalse(AutoStopNoticePolicy.shouldShow(shown = true, historyNoticeShown = true))
        assertFalse(AutoStopNoticePolicy.shouldShow(shown = true, historyNoticeShown = false))
    }

    @Test fun choicesWriteTheAutoStopSwitch() {
        assertTrue(AutoStopNoticePolicy.autoStopEnabled(AutoStopNoticePolicy.Choice.STOP_FOR_ME))
        assertFalse(AutoStopNoticePolicy.autoStopEnabled(AutoStopNoticePolicy.Choice.TAP_TO_FINISH))
    }
}
