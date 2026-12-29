package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BUG-15: the interrupted-take notice's show/don't-show truth table —
 * marker present × dictation state × already shown for this take.
 */
class InterruptedTakeNoticePolicyTest {
    @Test fun showsOnlyForAnInterruptedTakeAtIdleNotYetShown() {
        assertTrue(
            InterruptedTakeNoticePolicy.shouldShow(
                takeInProgress = true, state = DictState.IDLE, noticeShown = false,
            ),
        )
    }

    @Test fun neverShowsWhileATakeIsLive() {
        // A take in any non-idle state is still in progress, not lost:
        // reporting it as interrupted would be false.
        for (state in DictState.values().filter { it != DictState.IDLE }) {
            assertFalse(
                "state $state must not show",
                InterruptedTakeNoticePolicy.shouldShow(
                    takeInProgress = true, state = state, noticeShown = false,
                ),
            )
        }
    }

    @Test fun neverShowsWithoutAMarkedTake() {
        // Includes the normal sticky restart with no take in progress:
        // no marker, no notice.
        for (state in DictState.values()) {
            assertFalse(
                InterruptedTakeNoticePolicy.shouldShow(
                    takeInProgress = false, state = state, noticeShown = false,
                ),
            )
        }
    }

    @Test fun neverShowsTwiceForTheSameInterruption() {
        for (state in DictState.values()) {
            assertFalse(
                InterruptedTakeNoticePolicy.shouldShow(
                    takeInProgress = true, state = state, noticeShown = true,
                ),
            )
            assertFalse(
                InterruptedTakeNoticePolicy.shouldShow(
                    takeInProgress = false, state = state, noticeShown = true,
                ),
            )
        }
    }

    @Test fun truthTableHasExactlyOneShowingRow() {
        var showing = 0
        for (marker in listOf(false, true)) {
            for (state in DictState.values()) {
                for (shown in listOf(false, true)) {
                    if (InterruptedTakeNoticePolicy.shouldShow(marker, state, shown)) showing++
                }
            }
        }
        assertEquals(1, showing)
    }

    @Test fun prefsFileAndKeysAreStable() {
        // DictationService writes the marker and MainActivity reads it
        // through these constants; renaming either value would silently
        // break the notice.
        assertEquals("take_in_progress", InterruptedTakeNoticePolicy.PREFS_FILE)
        assertEquals("take_in_progress", InterruptedTakeNoticePolicy.KEY_TAKE_IN_PROGRESS)
        assertEquals("interrupted_take_notice_shown", InterruptedTakeNoticePolicy.KEY_NOTICE_SHOWN)
    }
}
