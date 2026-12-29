package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SegmentDiagnosticsTest {
    private fun trace(
        durationMs: Int = 340,
        rms: Float = 0.0123f,
        wordCount: Int = 1,
        decision: SegmentDecision = SegmentDecision.KEPT,
    ) = SegmentTrace(timeMs = 0L, durationMs = durationMs, rms = rms, wordCount = wordCount, decision = decision)

    @Test fun ringKeepsOnlyTheNewestEntries() {
        SegmentDiagnostics.clear()
        repeat(65) { SegmentDiagnostics.record(trace(durationMs = it)) }
        val snapshot = SegmentDiagnostics.snapshot()
        assertEquals(60, snapshot.size)
        assertEquals(5, snapshot.first().durationMs)
        assertEquals(64, snapshot.last().durationMs)
        SegmentDiagnostics.clear()
    }

    @Test fun clearEmptiesTheRing() {
        SegmentDiagnostics.record(trace())
        SegmentDiagnostics.clear()
        assertTrue(SegmentDiagnostics.snapshot().isEmpty())
    }

    @Test fun formatShowsFactsAndDecisionButNeverText() {
        val text = SegmentDiagnostics.format(listOf(
            trace(durationMs = 340, wordCount = 1, decision = SegmentDecision.DROPPED_TRAILING_FILLER),
            trace(durationMs = 3_000, rms = 0.1f, wordCount = 7, decision = SegmentDecision.KEPT),
        ))
        assertTrue(text.contains("340 ms"))
        assertTrue(text.contains("1 word"))
        assertTrue(text.contains("DROPPED · trailing filler"))
        assertTrue(text.contains("7 words"))
        assertTrue(text.contains("kept"))
        // The trace type has no text field by construction; nothing word-shaped leaks.
        assertFalse(text.contains("okay"))
        assertFalse(text.contains("meeting"))
    }

    @Test fun formatOfNothingRecordedSaysSo() {
        assertTrue(SegmentDiagnostics.format(emptyList()).contains("No segments recorded yet"))
    }

    @Test fun exportTextCarriesAHeaderAndThePrivacyNote() {
        val text = SegmentDiagnostics.exportText(listOf(trace(), trace()))
        assertTrue(text.contains("segment diagnostics · 2 of up to 60 segments"))
        assertTrue(text.contains("never the words themselves"))
    }
}
