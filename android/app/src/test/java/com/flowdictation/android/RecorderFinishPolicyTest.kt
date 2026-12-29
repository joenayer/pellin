package com.flowdictation.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecorderFinishPolicyTest {
    @Test fun coldStartPending_doesNotFinish() {
        // GAP-6, the race itself: the start was requested, but the
        // foreground service has not reached began() yet — the
        // registration callback observes no recording, and that must
        // not be read as "recording ended".
        assertFalse(
            RecorderFinishPolicy.shouldFinish(
                isRecording = false, startRequested = true, sawRecording = false, hasError = false,
            ),
        )
    }

    @Test fun recordingSeenThenEnded_finishes() {
        assertTrue(
            RecorderFinishPolicy.shouldFinish(
                isRecording = false, startRequested = true, sawRecording = true, hasError = false,
            ),
        )
    }

    @Test fun errorBeforeBegan_finishes() {
        // The service failed to start: ended(error) arrives with no
        // preceding began(), so no recording was ever seen.
        assertTrue(
            RecorderFinishPolicy.shouldFinish(
                isRecording = false, startRequested = true, sawRecording = false, hasError = true,
            ),
        )
    }

    @Test fun errorAfterRecordingBegan_finishes() {
        assertTrue(
            RecorderFinishPolicy.shouldFinish(
                isRecording = false, startRequested = true, sawRecording = true, hasError = true,
            ),
        )
    }

    @Test fun permissionPending_doesNotFinish() {
        // No start requested yet — the microphone permission prompt is
        // up — so there is nothing whose ending could finish the screen.
        assertFalse(
            RecorderFinishPolicy.shouldFinish(
                isRecording = false, startRequested = false, sawRecording = false, hasError = false,
            ),
        )
    }

    @Test fun reEntryMidRecording_doesNotFinish() {
        // Registering while a recording is already live (the screen was
        // left and re-entered) fires the listener immediately with
        // isRecording set; the screen stays.
        assertFalse(
            RecorderFinishPolicy.shouldFinish(
                isRecording = true, startRequested = true, sawRecording = true, hasError = false,
            ),
        )
        assertFalse(
            RecorderFinishPolicy.shouldFinish(
                isRecording = true, startRequested = true, sawRecording = false, hasError = false,
            ),
        )
    }
}
