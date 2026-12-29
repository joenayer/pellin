package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A1 (Round 15): reason-coded hide telemetry. Before this, the
 * diagnostics ring recorded gate *evaluations* only, so a mature hide
 * — the F-03 dwell vanish — left no record of why it happened: which
 * decision, which refresh kind, whether the walk ran, the latch
 * state, or whether the target was still alive. These tests pin the
 * [BubbleHideRecord] schema and its ring behaviour.
 */
class BubbleHideTelemetryR15Test {

    private fun hideRecord(
        pkg: String? = "com.whatsapp",
        decision: BubbleEligibilityPolicy.Decision = BubbleEligibilityPolicy.Decision.HIDE,
        refreshKind: BubbleDiagnostics.RefreshKind = BubbleDiagnostics.RefreshKind.EVENT,
        walkRan: Boolean = true,
        latchState: BubbleHideRecord.LatchState = BubbleHideRecord.LatchState.DISPLAYED,
        targetAlive: Boolean = false,
        timeMs: Long = 0L,
    ) = BubbleHideRecord(
        timeMs = timeMs, packageName = pkg, decision = decision,
        refreshKind = refreshKind, walkRan = walkRan,
        latchState = latchState, targetAlive = targetAlive,
    )

    @Test fun recordCarriesEveryCauseField() {
        val r = hideRecord(targetAlive = true)
        assertEquals(BubbleEligibilityPolicy.Decision.HIDE, r.decision)
        assertEquals(BubbleDiagnostics.RefreshKind.EVENT, r.refreshKind)
        assertTrue(r.walkRan)
        assertEquals(BubbleHideRecord.LatchState.DISPLAYED, r.latchState)
        assertTrue(r.targetAlive)
        assertEquals("com.whatsapp", r.packageName)
    }

    @Test fun causeCodeNamesDecisionRefreshWalkLatchAndTarget() {
        val code = hideRecord(
            refreshKind = BubbleDiagnostics.RefreshKind.DEFERRED_RECHECK,
            walkRan = false,
            latchState = BubbleHideRecord.LatchState.PENDING_HIDE,
            targetAlive = true,
        ).causeCode()
        assertEquals(
            "decision=HIDE · refresh=DEFERRED_RECHECK · walk=skipped · " +
                "latch=PENDING_HIDE · target=alive",
            code,
        )
        assertTrue(hideRecord().causeCode().contains("walk=ran"))
        assertTrue(hideRecord().causeCode().contains("target=gone"))
    }

    @Test fun refreshKindFor_mapsEachRefreshSource() {
        // Event-driven refresh.
        assertEquals(
            BubbleDiagnostics.RefreshKind.EVENT,
            BubbleDiagnostics.refreshKindFor(
                eventType = 0x800, stableUnfocusedPackage = null, settleStage = 0,
            ),
        )
        // Deferred re-check: it arrives with a stable package and no event.
        assertEquals(
            BubbleDiagnostics.RefreshKind.DEFERRED_RECHECK,
            BubbleDiagnostics.refreshKindFor(
                eventType = null, stableUnfocusedPackage = "com.whatsapp", settleStage = 0,
            ),
        )
        // Settle re-check outranks the deferred label: it carries a stage.
        assertEquals(
            BubbleDiagnostics.RefreshKind.SETTLE_RECHECK,
            BubbleDiagnostics.refreshKindFor(
                eventType = null, stableUnfocusedPackage = "com.whatsapp", settleStage = 2,
            ),
        )
        // No event, no re-check provenance: an explicit refresh
        // (connect / monitor / capture).
        assertEquals(
            BubbleDiagnostics.RefreshKind.EXPLICIT,
            BubbleDiagnostics.refreshKindFor(
                eventType = null, stableUnfocusedPackage = null, settleStage = 0,
            ),
        )
    }

    @Test fun hideRingKeepsRecordsInOrder() {
        BubbleDiagnostics.clearHideRecords()
        BubbleDiagnostics.recordHide(hideRecord(pkg = "com.a", timeMs = 1L))
        BubbleDiagnostics.recordHide(hideRecord(pkg = "com.b", timeMs = 2L))
        val snapshot = BubbleDiagnostics.snapshotHideRecords()
        assertEquals(listOf("com.a", "com.b"), snapshot.map { it.packageName })
        BubbleDiagnostics.clearHideRecords()
    }

    @Test fun identicalHideRecordsCollapseLikeGateTraces() {
        BubbleDiagnostics.clearHideRecords()
        repeat(10) { i ->
            BubbleDiagnostics.recordHide(hideRecord(timeMs = i * 1_000L))
        }
        assertEquals(1, BubbleDiagnostics.snapshotHideRecords().size)
        // A different cause must NOT collapse into the previous record.
        BubbleDiagnostics.recordHide(hideRecord(walkRan = false, timeMs = 99_000L))
        assertEquals(2, BubbleDiagnostics.snapshotHideRecords().size)
        BubbleDiagnostics.clearHideRecords()
    }

    @Test fun hideRingIsBounded() {
        BubbleDiagnostics.clearHideRecords()
        repeat(35) { i ->
            BubbleDiagnostics.recordHide(hideRecord(pkg = "app$i", timeMs = i.toLong()))
        }
        val snapshot = BubbleDiagnostics.snapshotHideRecords()
        assertEquals(30, snapshot.size)
        assertEquals("app5", snapshot.first().packageName)
        assertEquals("app34", snapshot.last().packageName)
        BubbleDiagnostics.clearHideRecords()
    }

    @Test fun latestHideRecordIsTheNewest() {
        BubbleDiagnostics.clearHideRecords()
        assertEquals(null, BubbleDiagnostics.latestHideRecord())
        BubbleDiagnostics.recordHide(hideRecord(pkg = "com.a", timeMs = 1L))
        BubbleDiagnostics.recordHide(hideRecord(pkg = "com.b", timeMs = 2L))
        assertEquals("com.b", BubbleDiagnostics.latestHideRecord()!!.packageName)
        BubbleDiagnostics.clearHideRecords()
    }

    @Test fun formatHideRecordsRendersTheCauseChain() {
        val text = BubbleDiagnostics.formatHideRecords(listOf(
            hideRecord(targetAlive = true),
        ))
        assertTrue(text.contains("com.whatsapp"))
        assertTrue(text.contains("HIDE"))
        assertTrue(text.contains("target=alive"))
        assertTrue(
            BubbleDiagnostics.formatHideRecords(emptyList())
                .contains("No bubble hides recorded yet."),
        )
    }

    @Test fun dwellHideShape_isRecognisableFromTheRecordAlone() {
        // The F-03 shape the whole item exists to catch: the walk ran,
        // the target was still alive, and the bubble still hid.
        val r = hideRecord(walkRan = true, targetAlive = true)
        assertTrue(r.targetAlive)
        assertTrue(r.walkRan)
        assertFalse(r.causeCode().contains("target=gone"))
    }
}
