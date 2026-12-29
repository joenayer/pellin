package com.flowdictation.android

/**
 * Round 15 Stream C — C8 + C13: per-take delivery diagnostics.
 *
 * Before this, when a take fell back, the only on-device discriminator
 * was "which toast did you see" — the clipboard diagnosis had to ask
 * Joel. The start gate had BubbleDiagnostics scalars; the delivery
 * route taken had nothing. Now every delivery records, for its take:
 *
 * - [DeliveryDiagnosticsRecord.startGrade] — the grade the target
 *   carried at insert time (STRICT proof present, or FLOOR only);
 *   a take that starts and delivers on the floor carries the fallback
 *   risk, and this makes the fallback *rate* per grade a number the
 *   programme can watch instead of a vibe (C8);
 * - [DeliveryDiagnosticsRecord.route] — STRICT / PASTE_AT_CURSOR /
 *   NONE (C13);
 * - [DeliveryDiagnosticsRecord.settleAttempts] — how many settle
 *   read-backs the paste verification used (C1's patience, measured);
 * - [DeliveryDiagnosticsRecord.verification] — how verification ended;
 * - [DeliveryDiagnosticsRecord.driftClass] — how the target drifted
 *   between prepare and insert (C3);
 * - [DeliveryDiagnosticsRecord.copyReason] — the C7 reason when the
 *   take was not inserted.
 *
 * The record is process-local and holds no field text — facts about
 * the delivery only, in the same spirit as the snapshots ("never
 * persisted or logged" applies to field contents, not to route
 * facts). [DeliveryDiagnosticsStore] is written by
 * TypingAccessibilityService's delivery regions and read by the
 * delivery seam (AutoInputDelivery) and the take's History save.
 */
enum class StartGrade { STRICT, FLOOR }

enum class VerificationOutcome {
    /** Read-back proved the insertion (cursor included or not — see the result). */
    VERIFIED,
    /** Paste patience ended with the field provably unchanged (C5 absence). */
    UNCONFIRMED_ABSENT,
    /** Paste patience ended without proof either way (C5 unknown). */
    UNCONFIRMED_UNKNOWN,
    /** The strict route's read-back did not confirm the insertion. */
    UNCONFIRMED,
    /** The chosen route's action was refused (SET_TEXT / PASTE / floor). */
    REFUSED,
    /** No insert was attempted (prepare failure, empty transcript, no target). */
    NOT_ATTEMPTED,
}

data class DeliveryDiagnosticsRecord(
    val startGrade: StartGrade,
    val route: DeliveryRoutePolicy.Route,
    val settleAttempts: Int,
    val verification: VerificationOutcome,
    val driftClass: DriftClass,
    val copyReason: CopiedReason?,
) {
    init {
        require(settleAttempts >= 0) { "settle attempts cannot be negative" }
    }

    /** A take carried fallback risk when it delivered on the floor grade (C8). */
    val fallbackRisk: Boolean get() = startGrade == StartGrade.FLOOR

    /** Stable one-line export: key=value pairs, no field text, ever. */
    fun export(): String = listOf(
        "grade=${startGrade.name.lowercase()}",
        "route=${route.name}",
        "settleAttempts=$settleAttempts",
        "verification=${verification.name}",
        "drift=${driftClass.name}",
        "reason=${copyReason?.name ?: "none"}",
        "fallbackRisk=$fallbackRisk",
    ).joinToString(" ")
}

/**
 * The process-local holder for the most recent take's record. The
 * delivery seam clears it before each insert so a record can never be
 * mistaken for a later take's.
 */
object DeliveryDiagnosticsStore {
    @Volatile
    var last: DeliveryDiagnosticsRecord? = null
        private set

    fun record(record: DeliveryDiagnosticsRecord) {
        last = record
    }

    fun clear() {
        last = null
    }
}
