package com.flowdictation.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryNoticePolicyTest {
    @Test fun freshInstallWithoutHistoryIsShownTheNotice() {
        assertTrue(HistoryNoticePolicy.shouldShow(shown = false, hasSavedHistory = false))
    }

    @Test fun upgradeWithSavedHistoryIsStillShownTheNoticeOnce() {
        // Installs from before the notice existed already have entries
        // saved under the undisclosed default; the entries are the reason
        // the disclosure is owed, not a reason to skip it.
        assertTrue(HistoryNoticePolicy.shouldShow(shown = false, hasSavedHistory = true))
    }

    @Test fun neverShowsTwiceWhateverTheInstallCarries() {
        assertFalse(HistoryNoticePolicy.shouldShow(shown = true, hasSavedHistory = false))
        assertFalse(HistoryNoticePolicy.shouldShow(shown = true, hasSavedHistory = true))
    }

    @Test fun choicesWriteTheHistorySwitch() {
        assertTrue(HistoryNoticePolicy.historyEnabled(HistoryNoticePolicy.Choice.KEEP_ON))
        assertFalse(HistoryNoticePolicy.historyEnabled(HistoryNoticePolicy.Choice.TURN_OFF))
    }
}
