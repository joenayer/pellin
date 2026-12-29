package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F10 (Round 15): per-take pipeline diagnostics. Before this round the
 * [SegmentDiagnostics] ring kept isolated per-segment facts — no segment
 * counts per take, no splitter cut points, no decode times — so a
 * pipeline regression was only visible in the bench lab. The ring now
 * also keeps one [TakeTrace] per take, and each [SegmentTrace] carries
 * its index within the take, its cut point, and its decode time.
 *
 * The "populated-ring sample" the ledger asks for is asserted here on
 * the JVM (no device this round; a live rig sample is owed to ship
 * verification): two recorded takes, checked field by field.
 */
class PipelineDiagnosticsR15Test {

    private fun trace(
        index: Int,
        startMs: Int,
        durationMs: Int,
        decodeMs: Long,
        words: Int = 5,
        decision: SegmentDecision = SegmentDecision.KEPT,
    ) = SegmentTrace(
        timeMs = 1_000L,
        durationMs = durationMs,
        rms = 0.05f,
        wordCount = words,
        decision = decision,
        segmentIndex = index,
        startMsInTake = startMs,
        decodeMs = decodeMs,
    )

    @Test fun legacyShapedTracesKeepUnknownDefaults() {
        // A trace built the pre-F10 way (the shape SegmentDiagnosticsTest
        // and older paths use) must read as "not recorded", never as 0.
        val legacy = SegmentTrace(
            timeMs = 0L, durationMs = 340, rms = 0.01f, wordCount = 1,
            decision = SegmentDecision.KEPT,
        )
        assertEquals(-1, legacy.segmentIndex)
        assertEquals(-1, legacy.startMsInTake)
        assertEquals(-1L, legacy.decodeMs)
        // …and it renders exactly as before: no F10 facts appended.
        val line = SegmentDiagnostics.format(listOf(legacy))
        assertFalse(line.contains("seg "))
        assertFalse(line.contains("decoded in"))
    }

    @Test fun formatShowsRecordedTakeFacts() {
        val line = SegmentDiagnostics.format(
            listOf(trace(index = 2, startMs = 16_000, durationMs = 4_000, decodeMs = 42L)),
        )
        assertTrue(line.contains("seg 2"))
        assertTrue(line.contains("@ 16000 ms"))
        assertTrue(line.contains("decoded in 42 ms"))
    }

    @Test fun takeTraceSummarizesItsSegments() {
        val traces = listOf(
            trace(index = 0, startMs = 0, durationMs = 8_000, decodeMs = 300L, words = 14),
            trace(index = 1, startMs = 8_000, durationMs = 7_600, decodeMs = 280L, words = 13),
            trace(
                index = 2, startMs = 15_600, durationMs = 280, decodeMs = 25L, words = 1,
                decision = SegmentDecision.DROPPED_TRAILING_FILLER,
            ),
        )
        val take = SegmentDiagnostics.takeTrace(timeMs = 1_000L, traces = traces)
        assertEquals(3, take.segmentCount)
        assertEquals(15_880, take.speechDurationMs)
        assertEquals(605L, take.totalDecodeMs)
        // Cut points are where segments after the first begin.
        assertEquals(listOf(8_000, 15_600), take.cutPointsMs)
        assertTrue(take.droppedTrailingFiller)
        assertEquals(28, take.totalWords)
    }

    @Test fun takeTraceWithoutDecodeTimesReportsUnknownNotZero() {
        val traces = listOf(
            SegmentTrace(
                timeMs = 0L, durationMs = 500, rms = 0.02f, wordCount = 2,
                decision = SegmentDecision.KEPT,
            ),
        )
        assertEquals(-1L, SegmentDiagnostics.takeTrace(0L, traces).totalDecodeMs)
    }

    @Test fun populatedRingSampleTwoTakes() {
        SegmentDiagnostics.clear()
        // Take 1: a long take the splitter cut three times, gate dropped
        // the force-flushed tail fragment.
        val take1 = listOf(
            trace(index = 0, startMs = 0, durationMs = 8_000, decodeMs = 310L, words = 15),
            trace(index = 1, startMs = 8_000, durationMs = 8_000, decodeMs = 295L, words = 14),
            trace(
                index = 2, startMs = 16_000, durationMs = 280, decodeMs = 20L, words = 1,
                decision = SegmentDecision.DROPPED_TRAILING_FILLER,
            ),
        )
        // Take 2: one short segment, decoded whole.
        val take2 = listOf(trace(index = 0, startMs = 0, durationMs = 1_900, decodeMs = 88L, words = 4))
        take1.forEach { SegmentDiagnostics.record(it) }
        SegmentDiagnostics.recordTake(SegmentDiagnostics.takeTrace(1_000L, take1))
        take2.forEach { SegmentDiagnostics.record(it) }
        SegmentDiagnostics.recordTake(SegmentDiagnostics.takeTrace(2_000L, take2))

        val segments = SegmentDiagnostics.snapshot()
        assertEquals(4, segments.size)
        assertEquals(listOf(0, 1, 2, 0), segments.map { it.segmentIndex })
        assertEquals(listOf(0, 8_000, 16_000, 0), segments.map { it.startMsInTake })

        val takes = SegmentDiagnostics.snapshotTakes()
        assertEquals(2, takes.size)
        assertEquals(3, takes[0].segmentCount)
        assertEquals(listOf(8_000, 16_000), takes[0].cutPointsMs)
        assertEquals(625L, takes[0].totalDecodeMs)
        assertTrue(takes[0].droppedTrailingFiller)
        assertEquals(1, takes[1].segmentCount)
        assertEquals(emptyList<Int>(), takes[1].cutPointsMs)
        assertFalse(takes[1].droppedTrailingFiller)

        val rendered = SegmentDiagnostics.formatTakes(takes)
        assertTrue(rendered.contains("3 segments"))
        assertTrue(rendered.contains("cuts at 8000 ms, 16000 ms"))
        assertTrue(rendered.contains("decoded in 625 ms"))
        assertTrue(rendered.contains("trailing filler dropped"))
        assertTrue(rendered.contains("1 segment"))
        assertTrue(rendered.contains("all kept"))
        SegmentDiagnostics.clear()
    }

    @Test fun takeRingIsCappedAtTwentyAndClearEmptiesIt() {
        SegmentDiagnostics.clear()
        repeat(25) { i ->
            SegmentDiagnostics.recordTake(
                SegmentDiagnostics.takeTrace(
                    timeMs = i.toLong(),
                    traces = listOf(trace(index = 0, startMs = 0, durationMs = i, decodeMs = 1L)),
                ),
            )
        }
        val takes = SegmentDiagnostics.snapshotTakes()
        assertEquals(20, takes.size)
        assertEquals(5, takes.first().speechDurationMs)
        assertEquals(24, takes.last().speechDurationMs)
        SegmentDiagnostics.clear()
        assertTrue(SegmentDiagnostics.snapshotTakes().isEmpty())
        assertTrue(SegmentDiagnostics.snapshot().isEmpty())
    }

    @Test fun exportTextWithTakesCarriesBothSections() {
        val traces = listOf(trace(index = 0, startMs = 0, durationMs = 900, decodeMs = 30L))
        val takes = listOf(SegmentDiagnostics.takeTrace(1_000L, traces))
        val withTakes = SegmentDiagnostics.exportText(traces, takes)
        assertTrue(withTakes.contains("segment diagnostics · 1 of up to 60 segments"))
        assertTrue(withTakes.contains("take diagnostics · 1 of up to 20 takes"))
        assertTrue(withTakes.contains("never the words themselves"))
        // The one-arg form (the existing SettingsDiagnostics consumer)
        // is byte-identical to before when no takes are passed.
        assertEquals(SegmentDiagnostics.exportText(traces), SegmentDiagnostics.exportText(traces, emptyList()))
    }

    @Test fun formatTakesOfNothingRecordedSaysSo() {
        assertTrue(SegmentDiagnostics.formatTakes(emptyList()).contains("No takes recorded yet"))
    }
}
