package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BubbleDiagnosticsTest {
    private fun trace(pkg: String?, vararg checks: Pair<String, Boolean>) = BubbleGateTrace(
        timeMs = 0L, packageName = pkg, checks = checks.toList(),
        eligible = checks.all { it.second },
    )

    @Test fun ringKeepsOnlyTheNewestEntries() {
        BubbleDiagnostics.clear()
        repeat(35) { BubbleDiagnostics.record(trace("app$it", "focused" to true)) }
        val snapshot = BubbleDiagnostics.snapshot()
        assertEquals(30, snapshot.size)
        assertEquals("app5", snapshot.first().packageName)
        assertEquals("app34", snapshot.last().packageName)
        BubbleDiagnostics.clear()
    }

    @Test fun repeatedIdenticalTracesCollapseToOneEntry() {
        BubbleDiagnostics.clear()
        repeat(30) { index ->
            BubbleDiagnostics.record(BubbleGateTrace(
                timeMs = index * 1_000L, packageName = null,
                checks = listOf("focused input found" to false), eligible = false,
            ))
        }
        val snapshot = BubbleDiagnostics.snapshot()
        assertEquals(1, snapshot.size)
        assertEquals(null, snapshot.single().packageName)
        assertEquals(false, snapshot.single().eligible)
        BubbleDiagnostics.clear()
    }

    @Test fun alternatingTracesAreKeptInOrder() {
        BubbleDiagnostics.clear()
        val a = BubbleGateTrace(0L, "com.a", listOf("focused input found" to true), true)
        val b = BubbleGateTrace(1L, "com.b", listOf("focused input found" to true), true)
        BubbleDiagnostics.record(a)
        BubbleDiagnostics.record(b)
        BubbleDiagnostics.record(a.copy(timeMs = 2L))
        val snapshot = BubbleDiagnostics.snapshot()
        assertEquals(3, snapshot.size)
        assertEquals(listOf("com.a", "com.b", "com.a"), snapshot.map { it.packageName })
        BubbleDiagnostics.clear()
    }

    @Test fun differingCheckOrVerdictIsNotCollapsed() {
        BubbleDiagnostics.clear()
        BubbleDiagnostics.record(BubbleGateTrace(
            0L, "com.example", listOf("focused input found" to true), true))
        // One check differs; the verdict is held the same on purpose, to
        // isolate the check as the only difference.
        BubbleDiagnostics.record(BubbleGateTrace(
            1L, "com.example", listOf("focused input found" to false), true))
        // Only the verdict differs from the previous entry.
        BubbleDiagnostics.record(BubbleGateTrace(
            2L, "com.example", listOf("focused input found" to false), false))
        val snapshot = BubbleDiagnostics.snapshot()
        assertEquals(3, snapshot.size)
        assertEquals(true, snapshot[0].eligible)
        assertEquals(false, snapshot[1].checks.single().second)
        assertEquals(false, snapshot[2].eligible)
        BubbleDiagnostics.clear()
    }

    @Test fun clearEmptiesTheRing() {
        BubbleDiagnostics.record(trace("com.example", "focused" to true))
        BubbleDiagnostics.clear()
        assertTrue(BubbleDiagnostics.snapshot().isEmpty())
    }

    @Test fun formatNamesTheFailingCheckAndTheVerdict() {
        val text = BubbleDiagnostics.format(listOf(
            trace("com.whatsapp", "focused input found" to true, "supports text actions" to false),
            trace("com.example", "focused input found" to true),
            trace(null),
        ))
        assertTrue(text.contains("com.whatsapp"))
        assertTrue(text.contains("FAIL · supports text actions"))
        assertTrue(text.contains("not eligible"))
        assertTrue(text.contains("BUBBLE ELIGIBLE"))
        assertTrue(text.contains("no focused input"))
    }

    @Test fun formatOfNothingRecordedSaysSo() {
        assertTrue(BubbleDiagnostics.format(emptyList()).contains("No checks recorded yet. Open an app with a text field and tap into it."))
    }

    @Test fun exportTextCarriesAHeaderAndTheTraces() {
        val text = BubbleDiagnostics.exportText(listOf(
            trace("com.whatsapp", "focused input found" to true, "supports text actions" to false),
            trace("com.example", "focused input found" to true),
        ))
        assertTrue(text.contains("bubble diagnostics · 2 of up to 30 evaluations"))
        assertTrue(text.contains("com.whatsapp"))
        assertTrue(text.contains("FAIL · supports text actions"))
    }

    @Test fun exportTextOfAnEmptyRingSaysNothingRecorded() {
        val text = BubbleDiagnostics.exportText(emptyList())
        assertTrue(text.contains("bubble diagnostics · 0 of up to 30 evaluations"))
        assertTrue(text.contains("No checks recorded yet. Open an app with a text field and tap into it."))
    }
}
