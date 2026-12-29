package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 15 (H3) — every status string MeetingSpeakerJob (and the
 * DiarizationModels download it drives) posts maps to its phase;
 * the stall boundary is exact; terminal states never stall.
 */
class MeetingProgressPresentationR15Test {

    private val p = MeetingProgressPresentation.Phase.values()
    // PREPARING, TRANSCRIBING, NAMING_SPEAKERS, DONE, FAILED, STALLED
    private val preparing = p[0]; private val transcribing = p[1]
    private val naming = p[2]; private val done = p[3]; private val failed = p[4]

    @Test fun everyRunningJobStatusMapsToItsPhase() {
        val cases = mapOf(
            "Preparing speaker labels\u2026" to preparing,
            "Downloading speaker recognition model\u2026" to preparing,
            "Downloading speaker segmentation model\u2026" to preparing,
            "Reading the recording\u2026" to preparing,
            "Finding who spoke when\u2026" to naming,
            "Transcribing turn 1 of 4\u2026" to transcribing,
            "Transcribing turn 4 of 4\u2026" to transcribing,
        )
        for ((status, phase) in cases) {
            assertEquals(status, phase, MeetingProgressPresentation.phaseForStatus(status, running = true))
        }
    }

    @Test fun terminalStatusesClassifyByOutcome() {
        assertEquals(
            done,
            MeetingProgressPresentation.phaseForStatus(
                "Speaker labels ready: 2 speakers, 5 turns.", running = false,
            ),
        )
        for (failure in listOf(
            "Finish the recording first.",
            "The note's audio file is missing.",
            "Speaker labels are limited to notes up to 30 minutes for now.",
            "Speaker labels cancelled.",
            "Speaker labels could not be made. Try again.",
            "",
        )) {
            assertEquals(failure, failed, MeetingProgressPresentation.phaseForStatus(failure, running = false))
        }
    }

    @Test fun phaseLabelsUseTheBlueprintVocabulary() {
        assertEquals("Preparing", MeetingProgressPresentation.phaseLabel(preparing))
        assertEquals("Transcribing", MeetingProgressPresentation.phaseLabel(transcribing))
        assertEquals("Naming speakers", MeetingProgressPresentation.phaseLabel(naming))
        assertEquals("Done", MeetingProgressPresentation.phaseLabel(done))
        assertEquals("Failed", MeetingProgressPresentation.phaseLabel(failed))
        assertEquals("Stalled", MeetingProgressPresentation.phaseLabel(p[5]))
    }

    @Test fun turnProgressParsesAndBounds() {
        assertEquals(2 to 5, MeetingProgressPresentation.turnProgress("Transcribing turn 2 of 5\u2026"))
        assertEquals(40, MeetingProgressPresentation.progressPercent("Transcribing turn 2 of 5\u2026"))
        assertEquals(100, MeetingProgressPresentation.progressPercent("Transcribing turn 5 of 5\u2026"))
        assertNull(MeetingProgressPresentation.turnProgress("Transcribing turn 6 of 5\u2026"))
        assertNull(MeetingProgressPresentation.turnProgress("Reading the recording\u2026"))
        assertEquals(-1, MeetingProgressPresentation.progressPercent("Reading the recording\u2026"))
    }

    @Test fun stallBoundaryIsExact() {
        val tracker = MeetingProgressTracker()
        tracker.onStatus("Reading the recording\u2026", running = true, nowMs = 1_000L)
        assertFalse(tracker.isStalled(1_000L + MeetingProgressPresentation.STALL_AFTER_MS - 1))
        assertTrue(tracker.isStalled(1_000L + MeetingProgressPresentation.STALL_AFTER_MS))
    }

    @Test fun repeatedIdenticalStatusIsNotProgress() {
        val tracker = MeetingProgressTracker()
        tracker.onStatus("Finding who spoke when\u2026", running = true, nowMs = 0L)
        // A listener re-render with the same string must not move the clock.
        tracker.onStatus("Finding who spoke when\u2026", running = true, nowMs = 60_000L)
        assertTrue(tracker.isStalled(120_000L))
        // A genuinely new status does.
        tracker.onStatus("Transcribing turn 1 of 3\u2026", running = true, nowMs = 120_000L)
        assertFalse(tracker.isStalled(120_000L))
    }

    @Test fun terminalStatesNeverStall() {
        // effectivePhase: DONE/FAILED/not-running can never read STALLED.
        assertEquals(done, MeetingProgressPresentation.effectivePhase(done, running = false, stalled = true))
        assertEquals(failed, MeetingProgressPresentation.effectivePhase(failed, running = false, stalled = true))
        assertEquals(done, MeetingProgressPresentation.effectivePhase(done, running = true, stalled = true))
        // A finished job's tracker resets: no stall can be claimed.
        val tracker = MeetingProgressTracker()
        tracker.onStatus("Reading the recording\u2026", running = true, nowMs = 0L)
        tracker.onStatus("Speaker labels ready: 1 speaker, 1 turns.", running = false, nowMs = 10L)
        assertFalse(tracker.isStalled(10L + MeetingProgressPresentation.STALL_AFTER_MS * 2))
    }

    @Test fun displayTextPassesThroughLiveAndTerminalVerbatim() {
        assertEquals(
            "Transcribing turn 2 of 5\u2026",
            MeetingProgressPresentation.displayText("Transcribing turn 2 of 5\u2026", running = true, stalled = false),
        )
        assertEquals(
            "Speaker labels ready: 2 speakers, 5 turns.",
            MeetingProgressPresentation.displayText(
                "Speaker labels ready: 2 speakers, 5 turns.", running = false, stalled = true,
            ),
        )
    }

    @Test fun displayTextStalledNamesTheStallAndTheLastStep() {
        val text = MeetingProgressPresentation.displayText(
            "Finding who spoke when\u2026", running = true, stalled = true,
        )
        assertTrue(text.startsWith("Stalled"))
        assertTrue(text.contains("no progress for 2 minutes"))
        assertTrue(text.contains("Finding who spoke when"))
    }
}
