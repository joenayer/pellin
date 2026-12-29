package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * P0-B FIX 2d: BubbleDiagnostics counts record() calls and the calls the
 * dedup rule collapsed, since process start, so the diagnostics export
 * can show both. The counters are process-lifetime totals: clear()
 * empties the ring but does not reset them. These tests therefore assert
 * deltas from whatever the counters already hold in this process.
 */
class BubbleDiagnosticsCountersP0BTest {

    private fun trace(timeMs: Long, pkg: String) = BubbleGateTrace(
        timeMs = timeMs, packageName = pkg,
        checks = listOf("focused input found" to true), eligible = true,
    )

    @Test fun recordCountsEveryCallAndEveryCollapse() {
        BubbleDiagnostics.clear()
        val callsBefore = BubbleDiagnostics.recordCalls
        val collapsedBefore = BubbleDiagnostics.collapsedCalls

        BubbleDiagnostics.record(trace(0L, "com.p0b.one"))
        BubbleDiagnostics.record(trace(1L, "com.p0b.one")) // identical but time: collapsed
        BubbleDiagnostics.record(trace(2L, "com.p0b.one")) // collapsed again
        BubbleDiagnostics.record(trace(3L, "com.p0b.two")) // distinct: recorded

        assertEquals(callsBefore + 4, BubbleDiagnostics.recordCalls)
        assertEquals(collapsedBefore + 2, BubbleDiagnostics.collapsedCalls)
        BubbleDiagnostics.clear()
    }

    @Test fun clearDoesNotResetTheProcessStartCounters() {
        BubbleDiagnostics.clear()
        val callsBefore = BubbleDiagnostics.recordCalls
        val collapsedBefore = BubbleDiagnostics.collapsedCalls
        BubbleDiagnostics.record(trace(0L, "com.p0b.three"))
        BubbleDiagnostics.clear()
        assertEquals(callsBefore + 1, BubbleDiagnostics.recordCalls)
        assertEquals(collapsedBefore, BubbleDiagnostics.collapsedCalls)
    }
}
