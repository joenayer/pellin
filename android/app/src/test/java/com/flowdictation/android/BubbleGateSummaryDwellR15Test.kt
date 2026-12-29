package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A7 (Round 15): the plain-language dwell verdict. When the A1 hide
 * telemetry shows a mature hide while a field was still focused/alive
 * in a chat-shaped app, the diagnostics headline must say so in plain
 * language, name the known chat-app case, and attach the A1 cause —
 * not bury it as a generic failed check.
 */
class BubbleGateSummaryDwellR15Test {

    private fun dwellHide(
        pkg: String? = "com.whatsapp",
        targetAlive: Boolean = true,
        walkRan: Boolean = true,
        refreshKind: BubbleDiagnostics.RefreshKind = BubbleDiagnostics.RefreshKind.EVENT,
        timeMs: Long = 0L,
    ) = BubbleHideRecord(
        timeMs = timeMs, packageName = pkg,
        decision = BubbleEligibilityPolicy.Decision.HIDE,
        refreshKind = refreshKind, walkRan = walkRan,
        latchState = BubbleHideRecord.LatchState.DISPLAYED,
        targetAlive = targetAlive,
    )

    @Test fun hideWhileFieldStillFocused_isTheDwellVerdict() {
        val v = BubbleGateSummary.dwellVerdict(dwellHide(), "WhatsApp")!!
        assertEquals(
            "Bubble went away while a field was still focused in WhatsApp",
            v.headline,
        )
        assertTrue(v.detail!!.contains("known chat-app case"))
        // The A1 cause chain is attached verbatim.
        assertTrue(v.detail!!.contains("decision=HIDE"))
        assertTrue(v.detail!!.contains("target=alive"))
    }

    @Test fun dwellVerdictWithoutALabelFallsBackToThePackage() {
        val v = BubbleGateSummary.dwellVerdict(dwellHide(), null)!!
        assertTrue(v.headline.contains("com.whatsapp"))
    }

    @Test fun hideWithTheTargetGone_isNotTheDwellCase() {
        // A genuine leave: the target was gone, so the hide was
        // correct — no dwell verdict.
        assertNull(BubbleGateSummary.dwellVerdict(dwellHide(targetAlive = false), "WhatsApp"))
    }

    @Test fun dwellVerdictFromTheRing_usesTheLatestHide() {
        BubbleDiagnostics.clearHideRecords()
        BubbleDiagnostics.recordHide(dwellHide(pkg = "com.a", targetAlive = false, timeMs = 1L))
        BubbleDiagnostics.recordHide(dwellHide(pkg = "com.whatsapp", timeMs = 2L))
        val v = BubbleGateSummary.dwellVerdict(
            BubbleDiagnostics.snapshotHideRecords(), "WhatsApp",
        )!!
        assertTrue(v.headline.contains("WhatsApp"))
        BubbleDiagnostics.clearHideRecords()
        assertNull(BubbleGateSummary.dwellVerdict(
            BubbleDiagnostics.snapshotHideRecords(), "WhatsApp",
        ))
    }

    @Test fun ordinarySummaryIsUnchangedByTheDwellPath() {
        // The trace-based verdict still works exactly as before when
        // no hide record is involved.
        val trace = BubbleGateTrace(
            0L, "com.whatsapp",
            listOf("focused input found" to true), eligible = true,
        )
        val v = BubbleGateSummary.summarize(trace, "WhatsApp")
        assertEquals("Bubble shown in WhatsApp", v.headline)
    }
}
