package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Round 15 Stream C — C8 + C13: the per-take delivery diagnostics
 * record. Schema pins: every record carries the start grade, the
 * route taken, the settle attempts used, the verification outcome and
 * the drift class; the export is a stable, text-free one-liner.
 */
class DeliveryDiagnosticsTest {

    @Test fun aFloorPasteFallbackRecordExportsEveryField() {
        val record = DeliveryDiagnosticsRecord(
            startGrade = StartGrade.FLOOR,
            route = DeliveryRoutePolicy.Route.PASTE_AT_CURSOR,
            settleAttempts = 3,
            verification = VerificationOutcome.UNCONFIRMED_UNKNOWN,
            driftClass = DriftClass.SELECTION_PUBLICATION,
            copyReason = CopiedReason.UNCONFIRMED,
        )
        assertTrue(record.fallbackRisk)
        assertEquals(
            "grade=floor route=PASTE_AT_CURSOR settleAttempts=3 " +
                "verification=UNCONFIRMED_UNKNOWN drift=SELECTION_PUBLICATION " +
                "reason=UNCONFIRMED fallbackRisk=true",
            record.export(),
        )
    }

    @Test fun aStrictVerifiedRecordCarriesNoRiskAndNoReason() {
        val record = DeliveryDiagnosticsRecord(
            startGrade = StartGrade.STRICT,
            route = DeliveryRoutePolicy.Route.STRICT,
            settleAttempts = 0,
            verification = VerificationOutcome.VERIFIED,
            driftClass = DriftClass.NONE,
            copyReason = null,
        )
        assertFalse(record.fallbackRisk)
        assertEquals(
            "grade=strict route=STRICT settleAttempts=0 verification=VERIFIED " +
                "drift=NONE reason=none fallbackRisk=false",
            record.export(),
        )
    }

    @Test fun fallbackRiskIsExactlyTheFloorGrade() {
        // C8: the fallback rate per field kind is watchable because
        // risk is a function of the grade the take delivered on.
        assertTrue(DeliveryDiagnosticsRecord(
            StartGrade.FLOOR, DeliveryRoutePolicy.Route.NONE, 0,
            VerificationOutcome.REFUSED, DriftClass.NONE, CopiedReason.ROUTE_NONE,
        ).fallbackRisk)
        assertFalse(DeliveryDiagnosticsRecord(
            StartGrade.STRICT, DeliveryRoutePolicy.Route.NONE, 0,
            VerificationOutcome.REFUSED, DriftClass.NONE, CopiedReason.ROUTE_NONE,
        ).fallbackRisk)
    }

    @Test fun negativeSettleAttemptsAreRejected() {
        try {
            DeliveryDiagnosticsRecord(
                StartGrade.FLOOR, DeliveryRoutePolicy.Route.PASTE_AT_CURSOR, -1,
                VerificationOutcome.VERIFIED, DriftClass.NONE, null,
            )
            fail("a negative settle count is not a record")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test fun theStoreHoldsOnlyTheLatestTakeAndClears() {
        DeliveryDiagnosticsStore.clear()
        assertNull(DeliveryDiagnosticsStore.last)
        val first = DeliveryDiagnosticsRecord(
            StartGrade.FLOOR, DeliveryRoutePolicy.Route.NONE, 0,
            VerificationOutcome.NOT_ATTEMPTED, DriftClass.NONE, CopiedReason.NO_TARGET,
        )
        val second = DeliveryDiagnosticsRecord(
            StartGrade.STRICT, DeliveryRoutePolicy.Route.STRICT, 0,
            VerificationOutcome.VERIFIED, DriftClass.NONE, null,
        )
        DeliveryDiagnosticsStore.record(first)
        assertEquals(first, DeliveryDiagnosticsStore.last)
        DeliveryDiagnosticsStore.record(second)
        assertEquals(second, DeliveryDiagnosticsStore.last)
        DeliveryDiagnosticsStore.clear()
        assertNull(DeliveryDiagnosticsStore.last)
    }
}
