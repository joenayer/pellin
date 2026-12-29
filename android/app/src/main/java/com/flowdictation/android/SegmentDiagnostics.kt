package com.flowdictation.android

/** What the trailing-segment gate decided for one decoded segment. */
internal enum class SegmentDecision { KEPT, DROPPED_TRAILING_FILLER }

/**
 * One decoded VAD segment as the diagnostics ring keeps it: how long it
 * was, how loud, how many words it decoded to, and what the
 * trailing-segment gate did with it. Deliberately NO decoded text — like
 * [BubbleGateTrace], the ring never holds dictation content, so a future
 * phantom occurrence is self-documenting (a short, quiet, one-word,
 * dropped segment at a take's end) without the words themselves.
 *
 * Round 15 (F10): three optional per-take facts ride along, defaulted so
 * every pre-F10 constructor and consumer is unchanged — the segment's
 * index within its take, where the splitter/VAD cut it (its start offset
 * on the take's drained-speech timeline), and how long its decode took.
 * -1 means "not recorded" (a trace written by an older path).
 */
internal data class SegmentTrace(
    val timeMs: Long,
    val durationMs: Int,
    val rms: Float,
    val wordCount: Int,
    val decision: SegmentDecision,
    /** Index of this segment within its take (0-based); -1 when unknown. */
    val segmentIndex: Int = -1,
    /**
     * Splitter/VAD cut point: this segment's start offset in milliseconds
     * on the take's drained-speech timeline (the sum of the durations of
     * the segments drained before it — silence the VAD skipped is not
     * counted, so offsets are speech-timeline, not wall-clock). -1 when
     * unknown.
     */
    val startMsInTake: Int = -1,
    /** Wall-clock milliseconds this segment's decode took; -1 when unknown. */
    val decodeMs: Long = -1L,
)

/**
 * One whole take as the diagnostics store keeps it (Round 15, F10): how
 * many segments the splitter/VAD cut it into, where the cuts fell, how
 * much speech and decode time it carried, and whether the
 * trailing-segment gate dropped a segment. Counts and timings only —
 * never the words themselves, same posture as [SegmentTrace].
 */
internal data class TakeTrace(
    val timeMs: Long,
    val segmentCount: Int,
    val speechDurationMs: Int,
    /** Sum of the per-segment decode times, or -1 when none were recorded. */
    val totalDecodeMs: Long,
    /** Cut points after the first segment: each later segment's start offset. */
    val cutPointsMs: List<Int>,
    val droppedTrailingFiller: Boolean,
    val totalWords: Int,
)

/**
 * In-memory ring of recent [SegmentTrace]s, companion to [BubbleDiagnostics]
 * under the same posture: recording happens only while the developer
 * diagnostics switch is on (see Prefs.devDiagnosticsEnabled); entries are
 * never written to disk, never leave the device except inside the
 * user-shared diagnostics export, and are dropped when the process ends or
 * the switch is turned off.
 *
 * Round 15 (F10) adds a companion ring of [TakeTrace]s in the same store,
 * under the same gate and the same clear: per take, the segment count,
 * the splitter cut points and the total decode time — the facts that make
 * a pipeline quality regression visible on-device instead of only in a
 * bench lab.
 */
internal object SegmentDiagnostics {
    private const val MAX_ENTRIES = 60
    private const val MAX_TAKES = 20
    private val entries = ArrayDeque<SegmentTrace>()
    private val takes = ArrayDeque<TakeTrace>()

    @Synchronized
    fun record(trace: SegmentTrace) {
        entries.addLast(trace)
        while (entries.size > MAX_ENTRIES) entries.removeFirst()
    }

    @Synchronized
    fun recordTake(trace: TakeTrace) {
        takes.addLast(trace)
        while (takes.size > MAX_TAKES) takes.removeFirst()
    }

    @Synchronized
    fun snapshot(): List<SegmentTrace> = entries.toList()

    @Synchronized
    fun snapshotTakes(): List<TakeTrace> = takes.toList()

    @Synchronized
    fun clear() {
        entries.clear()
        takes.clear()
    }

    /**
     * Summarize one take's segment traces into its [TakeTrace]. Pure:
     * the caller (Transcriber's final assembly) builds the traces first,
     * so the summary can never disagree with the segments it describes.
     * Cut points are the recorded start offsets of segments after the
     * first; segments without a recorded offset contribute none.
     */
    fun takeTrace(timeMs: Long, traces: List<SegmentTrace>): TakeTrace {
        val knownDecode = traces.map { it.decodeMs }.filter { it >= 0L }
        return TakeTrace(
            timeMs = timeMs,
            segmentCount = traces.size,
            speechDurationMs = traces.sumOf { it.durationMs },
            totalDecodeMs = if (knownDecode.isEmpty()) -1L else knownDecode.sum(),
            cutPointsMs = traces.drop(1).map { it.startMsInTake }.filter { it >= 0 },
            droppedTrailingFiller = traces.any { it.decision == SegmentDecision.DROPPED_TRAILING_FILLER },
            totalWords = traces.sumOf { it.wordCount },
        )
    }

    /** The traces as a shareable section, appended to the diagnostics export. */
    fun exportText(traces: List<SegmentTrace>): String =
        "${Brand.NAME} segment diagnostics · ${traces.size} of up to $MAX_ENTRIES segments\n" +
            "(duration, level, word count and gate decision only — never the words themselves)\n\n" +
            format(traces)

    /** The segment section plus the per-take section (F10), when takes exist. */
    fun exportText(traces: List<SegmentTrace>, takes: List<TakeTrace>): String {
        val segments = exportText(traces)
        if (takes.isEmpty()) return segments
        return segments + "\n\n" +
            "${Brand.NAME} take diagnostics · ${takes.size} of up to $MAX_TAKES takes\n" +
            "(segment counts, splitter cut points and decode times only — never the words themselves)\n\n" +
            formatTakes(takes)
    }

    /** Plain-text rendering for the Settings trace view; newest last. */
    fun format(traces: List<SegmentTrace>): String {
        if (traces.isEmpty()) return "No segments recorded yet. Dictate something."
        val clock = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
        return traces.joinToString("\n") { trace ->
            buildString {
                append(clock.format(java.util.Date(trace.timeMs)))
                append(" · ").append(trace.durationMs).append(" ms")
                append(" · rms ").append(String.format(java.util.Locale.US, "%.4f", trace.rms))
                append(" · ").append(trace.wordCount).append(if (trace.wordCount == 1) " word" else " words")
                append(" · ").append(
                    when (trace.decision) {
                        SegmentDecision.KEPT -> "kept"
                        SegmentDecision.DROPPED_TRAILING_FILLER -> "DROPPED · trailing filler"
                    },
                )
                // F10 facts render only when recorded, so a pre-F10-shaped
                // trace reads exactly as it always did.
                if (trace.segmentIndex >= 0) append(" · seg ").append(trace.segmentIndex)
                if (trace.startMsInTake >= 0) append(" · @ ").append(trace.startMsInTake).append(" ms")
                if (trace.decodeMs >= 0L) append(" · decoded in ").append(trace.decodeMs).append(" ms")
            }
        }
    }

    /** Plain-text rendering of the per-take ring (F10); newest last. */
    fun formatTakes(traces: List<TakeTrace>): String {
        if (traces.isEmpty()) return "No takes recorded yet. Dictate something."
        val clock = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
        return traces.joinToString("\n") { take ->
            buildString {
                append(clock.format(java.util.Date(take.timeMs)))
                append(" · ").append(take.segmentCount)
                append(if (take.segmentCount == 1) " segment" else " segments")
                append(" · speech ").append(take.speechDurationMs).append(" ms")
                if (take.totalDecodeMs >= 0L) {
                    append(" · decoded in ").append(take.totalDecodeMs).append(" ms")
                }
                if (take.cutPointsMs.isNotEmpty()) {
                    append(" · cuts at ")
                    append(take.cutPointsMs.joinToString(", ") { "$it ms" })
                }
                append(" · ").append(take.totalWords)
                append(if (take.totalWords == 1) " word" else " words")
                append(" · ").append(
                    if (take.droppedTrailingFiller) "trailing filler dropped" else "all kept",
                )
            }
        }
    }
}
