package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteRecorderPresentationTest {

    @Test fun phase_stoppingWinsOverRecording() {
        // Stop was tapped while the session still reads as recording:
        // the screen is saving, not recording, until the session closes.
        assertEquals(
            NoteRecorderPresentation.Phase.STOPPING,
            NoteRecorderPresentation.phase(isRecording = true, startRequested = true, stopping = true),
        )
    }

    @Test fun phase_recordingWhenLive() {
        assertEquals(
            NoteRecorderPresentation.Phase.RECORDING,
            NoteRecorderPresentation.phase(isRecording = true, startRequested = true, stopping = false),
        )
        // Re-entry onto a live recording: no start was requested by
        // this instance, but the live session is what the screen shows.
        assertEquals(
            NoteRecorderPresentation.Phase.RECORDING,
            NoteRecorderPresentation.phase(isRecording = true, startRequested = false, stopping = false),
        )
    }

    @Test fun phase_startingWhileStartInFlight() {
        // GAP-6's window: requested, not yet seen, no error — starting.
        assertEquals(
            NoteRecorderPresentation.Phase.STARTING,
            NoteRecorderPresentation.phase(isRecording = false, startRequested = true, stopping = false),
        )
    }

    @Test fun phase_permissionBeforeAnyStart() {
        assertEquals(
            NoteRecorderPresentation.Phase.PERMISSION,
            NoteRecorderPresentation.phase(isRecording = false, startRequested = false, stopping = false),
        )
    }

    @Test fun recording_onePrimaryActionAndLiveLevel() {
        val p = NoteRecorderPresentation.forPhase(NoteRecorderPresentation.Phase.RECORDING)
        assertEquals("Recording", p.status)
        assertTrue(p.stopEnabled)
        assertTrue(p.showLevel)
        assertFalse(p.showSaving)
        assertTrue(p.showLiveDot)
    }

    @Test fun starting_stopDisabledUntilCaptureIsLive() {
        // A stop with nothing recording yet must not be tappable: the
        // service's stop path would read it as an idle stop.
        for (phase in listOf(NoteRecorderPresentation.Phase.PERMISSION, NoteRecorderPresentation.Phase.STARTING)) {
            val p = NoteRecorderPresentation.forPhase(phase)
            assertFalse(p.stopEnabled)
            assertFalse(p.showLevel)
            assertFalse(p.showSaving)
            assertFalse(p.showLiveDot)
        }
    }

    @Test fun stopping_showsSavingAndLocksStop() {
        val p = NoteRecorderPresentation.forPhase(NoteRecorderPresentation.Phase.STOPPING)
        assertEquals("Saving note\u2026", p.status)
        assertFalse(p.stopEnabled)
        assertTrue(p.showSaving)
        assertFalse(p.showLevel)
        assertFalse(p.showLiveDot)
    }
}
