package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 15 (H1) — note recorder parity with the dictation standard:
 * state names/copy from the shared vocabulary, and NoteFeedbackPolicy's
 * eligibility truth table mirroring DictationFeedbackPolicy semantics
 * (begin only on the INTO-RECORDING transition; delivered only on a
 * verified finish; failure/discard silent).
 */
class NoteRecorderParityR15Test {

    private val phases = NoteRecorderPresentation.Phase.values().toList()

    @Test fun stateNamesUseTheSharedRecorderVocabulary() {
        assertEquals("Preparing", NoteRecorderPresentation.forPhase(NoteRecorderPresentation.Phase.PERMISSION).stateName)
        assertEquals("Preparing", NoteRecorderPresentation.forPhase(NoteRecorderPresentation.Phase.STARTING).stateName)
        assertEquals("Recording", NoteRecorderPresentation.forPhase(NoteRecorderPresentation.Phase.RECORDING).stateName)
        assertEquals("Finishing", NoteRecorderPresentation.forPhase(NoteRecorderPresentation.Phase.STOPPING).stateName)
    }

    @Test fun preparingCopyMatchesDictationVerbatim() {
        val dictation = RecorderPresentation.forState(DictState.PREPARING)
        val note = NoteRecorderPresentation.forPhase(NoteRecorderPresentation.Phase.STARTING)
        assertEquals("Preparing microphone\u2026", dictation.status)
        assertEquals(dictation.status, note.status)
    }

    @Test fun recordingAndFinishingCopyNamesTheAct() {
        // "Recording", not dictation's "Listening"; "Saving note…", not
        // "Transcribing…" (a note is saved first, transcribed later).
        assertEquals("Recording", NoteRecorderPresentation.forPhase(NoteRecorderPresentation.Phase.RECORDING).status)
        assertEquals("Saving note\u2026", NoteRecorderPresentation.forPhase(NoteRecorderPresentation.Phase.STOPPING).status)
    }

    @Test fun stateByModelStateMatrix() {
        // phase(isRecording, startRequested, stopping) over all 8 rows.
        val p = NoteRecorderPresentation.Phase.values()
        assertEquals(p[3], NoteRecorderPresentation.phase(true, true, true)) // STOPPING wins
        assertEquals(p[3], NoteRecorderPresentation.phase(false, false, true))
        assertEquals(p[2], NoteRecorderPresentation.phase(true, true, false)) // RECORDING
        assertEquals(p[2], NoteRecorderPresentation.phase(true, false, false))
        assertEquals(p[1], NoteRecorderPresentation.phase(false, true, false)) // STARTING
        assertEquals(p[0], NoteRecorderPresentation.phase(false, false, false)) // PERMISSION
    }

    @Test fun beginEligibilityOnlyInRecordingPhase() {
        for (phase in phases) {
            assertEquals(
                "begin eligibility for $phase",
                phase == NoteRecorderPresentation.Phase.RECORDING,
                NoteRecorderPresentation.forPhase(phase).beginFeedbackEligible,
            )
        }
    }

    @Test fun beginToneOnlyOnIntoRecordingTransition() {
        for (prev in phases + null) {
            for (next in phases) {
                val expected = next == NoteRecorderPresentation.Phase.RECORDING &&
                    prev != NoteRecorderPresentation.Phase.RECORDING
                assertEquals("begin $prev -> $next", expected, NoteFeedbackPolicy.isBeginMoment(prev, next))
                assertEquals(
                    "tone $prev -> $next",
                    if (expected) NoteFeedbackPolicy.Tone.BEGIN else null,
                    NoteFeedbackPolicy.toneForTransition(prev, next),
                )
            }
        }
    }

    @Test fun beginToneNeverDoubleFires() {
        // Staying in RECORDING across re-renders is not a new transition.
        assertFalse(
            NoteFeedbackPolicy.isBeginMoment(
                NoteRecorderPresentation.Phase.RECORDING, NoteRecorderPresentation.Phase.RECORDING,
            ),
        )
        assertNull(
            NoteFeedbackPolicy.toneForTransition(
                NoteRecorderPresentation.Phase.RECORDING, NoteRecorderPresentation.Phase.RECORDING,
            ),
        )
    }

    @Test fun failedStartEarnsNoTone() {
        // STARTING back to PERMISSION (start refused/failed): silence.
        assertNull(
            NoteFeedbackPolicy.toneForTransition(
                NoteRecorderPresentation.Phase.STARTING, NoteRecorderPresentation.Phase.PERMISSION,
            ),
        )
    }

    @Test fun savedToneOnlyOnVerifiedSave() {
        assertTrue(NoteFeedbackPolicy.savedToneEligible(saved = true, error = null))
        assertEquals(
            NoteFeedbackPolicy.Tone.SAVED,
            NoteFeedbackPolicy.toneForFinish(saved = true, error = null),
        )
        // Not saved, or an error rode along (incl. a transcribing-stage
        // failure reported with the finish): silence.
        assertNull(NoteFeedbackPolicy.toneForFinish(saved = false, error = null))
        assertNull(NoteFeedbackPolicy.toneForFinish(saved = true, error = "Transcription did not finish."))
        assertNull(NoteFeedbackPolicy.toneForFinish(saved = false, error = "Transcription did not finish."))
    }
}
