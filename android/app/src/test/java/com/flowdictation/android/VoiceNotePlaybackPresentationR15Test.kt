package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 15 (H4) — voice-note playback state truth: the full transition
 * table of VoiceNotePlaybackPresentation (button from player state,
 * rotation restore, completion, error, release).
 */
class VoiceNotePlaybackPresentationR15Test {

    @Test fun buttonLabelIsAFunctionOfPlayerStateOnly() {
        assertEquals("Stop", VoiceNotePlaybackPresentation.buttonLabel(playing = true))
        assertEquals("Play", VoiceNotePlaybackPresentation.buttonLabel(playing = false))
        assertTrue(VoiceNotePlaybackPresentation.showsStopIcon(playing = true))
        assertFalse(VoiceNotePlaybackPresentation.showsStopIcon(playing = false))
    }

    @Test fun restoredPositionInsideTheNoteIsKept() {
        assertEquals(12_000, VoiceNotePlaybackPresentation.restoredPosition(12_000, 60_000L))
        assertEquals(59_999, VoiceNotePlaybackPresentation.restoredPosition(59_999, 60_000L))
    }

    @Test fun restoredPositionAtOrPastTheEndRestartsFromZero() {
        // A saved position at/past the end is a finished note, never a
        // seek into silence.
        assertEquals(0, VoiceNotePlaybackPresentation.restoredPosition(60_000, 60_000L))
        assertEquals(0, VoiceNotePlaybackPresentation.restoredPosition(90_000, 60_000L))
    }

    @Test fun restoredPositionEdgeCases() {
        assertEquals(0, VoiceNotePlaybackPresentation.restoredPosition(0, 60_000L))
        assertEquals(0, VoiceNotePlaybackPresentation.restoredPosition(-500, 60_000L))
        // Unknown duration (0) trusts the saved position, floored at 0.
        assertEquals(5_000, VoiceNotePlaybackPresentation.restoredPosition(5_000, 0L))
        assertEquals(0, VoiceNotePlaybackPresentation.restoredPosition(-1, 0L))
    }

    @Test fun rotationRestoresPositionNeverPlayback() {
        // Even if the note was playing when the screen was recreated,
        // playback does not auto-resume; the user taps Play.
        assertFalse(VoiceNotePlaybackPresentation.shouldAutoResume(wasPlaying = true))
        assertFalse(VoiceNotePlaybackPresentation.shouldAutoResume(wasPlaying = false))
    }

    @Test fun completionResetsToPlayFromZero() {
        assertEquals(0, VoiceNotePlaybackPresentation.positionAfterCompletion())
        // After completion the (released) player is not playing: Play.
        assertEquals("Play", VoiceNotePlaybackPresentation.buttonLabel(playing = false))
    }

    @Test fun leavingReleasesThePlayerInEveryState() {
        assertTrue(VoiceNotePlaybackPresentation.releaseOnLeave(playing = true))
        assertTrue(VoiceNotePlaybackPresentation.releaseOnLeave(playing = false))
    }

    @Test fun fullTransitionTable() {
        // stopped -(tap)-> playing -(tap/stop)-> stopped, position kept
        assertEquals("Play", VoiceNotePlaybackPresentation.buttonLabel(false))
        assertEquals("Stop", VoiceNotePlaybackPresentation.buttonLabel(true))
        assertEquals(30_000, VoiceNotePlaybackPresentation.restoredPosition(30_000, 90_000L))
        // playing -(error)-> stopped: same non-playing face, release owed
        assertEquals("Play", VoiceNotePlaybackPresentation.buttonLabel(false))
        assertTrue(VoiceNotePlaybackPresentation.releaseOnLeave(false))
        // playing -(completion)-> position 0 + Play
        assertEquals(0, VoiceNotePlaybackPresentation.positionAfterCompletion())
        assertEquals("Play", VoiceNotePlaybackPresentation.buttonLabel(false))
        // any state -(leave)-> release
        assertTrue(VoiceNotePlaybackPresentation.releaseOnLeave(true))
        assertTrue(VoiceNotePlaybackPresentation.releaseOnLeave(false))
    }
}
