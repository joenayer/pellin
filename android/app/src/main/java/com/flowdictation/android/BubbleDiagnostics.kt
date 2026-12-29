package com.flowdictation.android

/**
 * One recorded evaluation of the floating-bubble gate: when, in which app,
 * and how each named check came out. The point is that the phone itself can
 * say why the bubble did or did not appear, instead of the gate being a
 * black box that can only be inspected from a development machine.
 */
internal data class BubbleGateTrace(
    val timeMs: Long,
    val packageName: String?,
    val checks: List<Pair<String, Boolean>>,
    val eligible: Boolean,
    /**
     * D7 (Round 6): free-text context the checks cannot carry — which
     * node was judged (view id + class) and what the tree walk did
     * ("walked 812 nodes", "walk skipped (content-changed refresh)",
     * "walk budget exhausted"). Check outcomes alone cannot tell a
     * WhatsApp composer miss from a field-less settings screen; the
     * note is what lets a phone export name the failing surface.
     * Still no field text, ever — view ids and class names only.
     */
    val note: String? = null,
)

/**
 * A1 (Round 15): one *mature hide* — a published eligibility verdict
 * that fell from shown to hidden — with its cause attached. Gate
 * evaluations ([BubbleGateTrace]) say what the gate decided; this
 * record says what actually took the bubble away: the [decision] that
 * published the hide, the [refreshKind] that produced it, whether the
 * tree [walkRan] or was skipped, the display [latchState] at the
 * time, and whether the target was still [targetAlive] — the field
 * that would convict the dwell-vanish (F-03) is exactly
 * `decision=HIDE · walkRan=true · targetAlive=true`.
 *
 * Cause-coded, never content-bearing: package names and enum names
 * only, like the gate traces. No field text, ever.
 */
internal data class BubbleHideRecord(
    val timeMs: Long,
    val packageName: String?,
    val decision: BubbleEligibilityPolicy.Decision,
    val refreshKind: BubbleDiagnostics.RefreshKind,
    val walkRan: Boolean,
    val latchState: LatchState,
    val targetAlive: Boolean,
) {
    /** The latch's state when the hide published. */
    enum class LatchState { DISPLAYED, PENDING_HIDE, NOT_DISPLAYED }

    /** The whole cause as one stable line, for exports and summaries. */
    fun causeCode(): String =
        "decision=${decision.name} · refresh=${refreshKind.name} · " +
            "walk=${if (walkRan) "ran" else "skipped"} · " +
            "latch=${latchState.name} · " +
            "target=${if (targetAlive) "alive" else "gone"}"
}

/**
 * In-memory ring of recent [BubbleGateTrace]s. Recording happens only while
 * the developer diagnostics switch is on (see Prefs.devDiagnosticsEnabled);
 * entries are never written to disk, never leave the device, and are dropped
 * when the process ends or the switch is turned off. Only package names and
 * check outcomes are kept — never field text.
 *
 * Collapse rule: a trace that is identical to the most recent entry in
 * everything but its timestamp — same package name, same checks, same
 * eligibility verdict — is not recorded again. Accessibility events can
 * repeat the same evaluation many times a second, and without this rule
 * that spam flushes every distinct evaluation out of the small ring.
 */
internal object BubbleDiagnostics {
    private const val MAX_ENTRIES = 30
    private val entries = ArrayDeque<BubbleGateTrace>()

    /**
     * Total [record] calls since process start, including the calls the
     * collapse rule dropped (P0-B, for the diagnostics export). Process
     * lifetime totals: [clear] empties the ring but does not reset them.
     */
    @Volatile
    var recordCalls: Long = 0
        private set

    /** [record] calls the collapse rule dropped since process start. */
    @Volatile
    var collapsedCalls: Long = 0
        private set

    @Synchronized
    fun record(trace: BubbleGateTrace) {
        recordCalls++
        val last = entries.lastOrNull()
        if (last != null && last.packageName == trace.packageName &&
            last.checks == trace.checks && last.eligible == trace.eligible
        ) {
            collapsedCalls++
            return
        }
        entries.addLast(trace)
        while (entries.size > MAX_ENTRIES) entries.removeFirst()
    }

    @Synchronized
    fun snapshot(): List<BubbleGateTrace> = entries.toList()

    @Synchronized
    fun clear() {
        entries.clear()
        hideEntries.clear()
    }

    // -- A1: mature-hide records -------------------------------------
    //
    // A second ring, parallel to the gate traces: gate traces are
    // evaluations (and collapse aggressively), while a hide is an
    // event — losing one to the trace ring's churn would lose the
    // F-03 evidence this item exists to keep. Same bounds and the
    // same collapse rule (identical in everything but the timestamp).

    /** Which kind of refresh produced an evaluation or a hide. */
    enum class RefreshKind { EVENT, EXPLICIT, DEFERRED_RECHECK, SETTLE_RECHECK }

    private val hideEntries = ArrayDeque<BubbleHideRecord>()

    /**
     * Classify a refresh from the provenance the service already
     * carries: a settle re-check arrives with a stage, the deferred
     * re-check with the stable package it was scheduled for, an
     * event-driven refresh with its event type, and everything else
     * (connect, monitor, capture) is explicit.
     */
    fun refreshKindFor(
        eventType: Int?,
        stableUnfocusedPackage: String?,
        settleStage: Int,
    ): RefreshKind = when {
        settleStage > 0 -> RefreshKind.SETTLE_RECHECK
        stableUnfocusedPackage != null -> RefreshKind.DEFERRED_RECHECK
        eventType != null -> RefreshKind.EVENT
        else -> RefreshKind.EXPLICIT
    }

    @Synchronized
    fun recordHide(record: BubbleHideRecord) {
        val last = hideEntries.lastOrNull()
        if (last != null && last.copy(timeMs = record.timeMs) == record) return
        hideEntries.addLast(record)
        while (hideEntries.size > MAX_ENTRIES) hideEntries.removeFirst()
    }

    @Synchronized
    fun snapshotHideRecords(): List<BubbleHideRecord> = hideEntries.toList()

    @Synchronized
    fun latestHideRecord(): BubbleHideRecord? = hideEntries.lastOrNull()

    @Synchronized
    fun clearHideRecords() {
        hideEntries.clear()
    }

    /** Plain-text rendering of the hide ring; newest last. */
    fun formatHideRecords(records: List<BubbleHideRecord>): String {
        if (records.isEmpty()) return "No bubble hides recorded yet."
        val clock = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
        return records.joinToString("\n") { record ->
            "${clock.format(java.util.Date(record.timeMs))} · " +
                "${record.packageName ?: "no focused input"} · HIDE · ${record.causeCode()}"
        }
    }

    /**
     * The traces as one shareable document (Developer → "Share
     * diagnostics"): a header saying what this is and how much of the ring
     * it holds, then exactly what the Settings view shows. Still package
     * names and check outcomes only — the ring never held field text.
     */
    fun exportText(traces: List<BubbleGateTrace>): String {
        val hides = snapshotHideRecords()
        val hideSection = if (hides.isEmpty()) "" else
            "\n\nMature hides (A1):\n" + formatHideRecords(hides)
        return "${Brand.NAME} bubble diagnostics · ${traces.size} of up to $MAX_ENTRIES evaluations\n\n" +
            format(traces) + hideSection
    }

    /** Plain-text rendering for the Settings trace view; newest last. */
    fun format(traces: List<BubbleGateTrace>): String {
        if (traces.isEmpty()) return "No checks recorded yet. Open an app with a text field and tap into it."
        val clock = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
        return traces.joinToString("\n\n") { trace ->
            buildString {
                append(clock.format(java.util.Date(trace.timeMs)))
                append(" · ").append(trace.packageName ?: "no focused input")
                append(" · ").append(if (trace.eligible) "BUBBLE ELIGIBLE" else "not eligible")
                trace.checks.forEach { (name, passed) ->
                    append("\n  ").append(if (passed) "pass" else "FAIL").append(" · ").append(name)
                }
                trace.note?.let { append("\n  note · ").append(it) }
            }
        }
    }
}
