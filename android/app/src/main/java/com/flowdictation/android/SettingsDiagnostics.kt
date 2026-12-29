package com.flowdictation.android

import android.app.ActivityManager
import android.content.Context
import android.os.Build

/**
 * The shared diagnostics document (Round 5): bubble traces plus segment
 * traces plus the audit §9 instrumentation sections. Moved out of the old
 * single SettingsActivity so the two pages that need it — Advanced (the
 * export row) and About (the Report-a-Bug attachment) — build the same
 * document from the same code. Counts and states only; no dictated text
 * and no audio ever appears here. Each section guards itself, so
 * building the export never throws.
 */
internal object SettingsDiagnostics {

    fun exportText(context: Context, prefs: Prefs): String {
        val bubble = BubbleDiagnostics.exportText(BubbleDiagnostics.snapshot())
        val segments = SegmentDiagnostics.snapshot()
        // F10 (Round 15): the two-arg form appends the per-take section
        // when takes exist; byte-identical to the one-arg form when not.
        val takes = SegmentDiagnostics.snapshotTakes()
        val document = if (segments.isEmpty()) bubble
        else bubble + "\n\n" + SegmentDiagnostics.exportText(segments, takes)
        return document +
            "\n\n" + processExitHistoryText(context) +
            "\n\n" + discLoopStatsText() +
            "\n\n" + levelTraceText(context) +
            "\n\n" + storeHealthText(context) +
            "\n\n" + diagnosticsStateText(prefs)
    }

    /**
     * Why previous processes of this app ended (audit §9.1) — the section
     * that separates a real crash from a low-memory kill from no exit at
     * all. API 30+ only; before Android 11 the history does not exist.
     * Reasons are named (see [ProcessExitReasonNames]), a description is
     * one line truncated to 200 characters, and a trace is reported as
     * present or not — the trace itself is never dumped.
     */
    private fun processExitHistoryText(context: Context): String {
        val header = "${Brand.NAME} process exit history · up to 5 most recent exits"
        return runCatching {
            if (Build.VERSION.SDK_INT < 30) {
                header + "\nexit history unavailable before Android 11"
            } else {
                val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                val records = manager
                    ?.getHistoricalProcessExitReasons(context.packageName, 0, 5)
                    .orEmpty()
                if (records.isEmpty()) {
                    header + "\nNo process exits recorded."
                } else {
                    val clock = java.text.SimpleDateFormat(
                        "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US,
                    ).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
                    header + "\n" + records.joinToString("\n") { record ->
                        buildString {
                            append("timestamp: ").append(clock.format(java.util.Date(record.timestamp)))
                            append(" · reason: ").append(ProcessExitReasonNames.nameFor(record.reason))
                            val hasTrace = runCatching { record.traceInputStream != null }
                                .getOrDefault(false)
                            append(" · trace: ").append(if (hasTrace) "present" else "none")
                            val description = record.description
                                ?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
                            if (description.isNotEmpty()) {
                                append(" · description: ").append(description.take(200))
                            }
                        }
                    }
                }
            }
        }.getOrElse { header + "\nexit history unavailable" }
    }

    /** The M6 disc loop counters (audit §9.2), as P0-A's DiscLoopStats keeps them. */
    private fun discLoopStatsText(): String =
        "${Brand.NAME} M6 disc loop counters · since process start\n" +
            "framesDrawn: ${DiscLoopStats.framesDrawn} · loopActiveMs: ${DiscLoopStats.loopActiveMs}"

    /**
     * The mic-level path (Round 5, P0): whether the levels the capture
     * pipeline published actually moved, and whether this phone is in
     * reduced-motion (which stills the disc's loops by design). Together
     * with the disc loop counters above, this separates "no level ever
     * arrived" from "levels moved but the disc did not draw".
     */
    private fun levelTraceText(context: Context): String {
        val animatorScale = runCatching {
            android.provider.Settings.Global.getFloat(
                context.contentResolver,
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f,
            )
        }.getOrDefault(1f)
        return "${Brand.NAME} mic level path · since process start\n" +
            LevelTrace.summary() + "\n" +
            "reduced motion (animators off or duration scale 0): " +
            "${LiveMotion.reduced(context)} · animator duration scale: $animatorScale"
    }

    /**
     * Store health (audit §9.3): for each store, whether it loaded and
     * how many entries it holds — counts only — plus the one number that
     * settles whether a pre-existing vocabulary/snippet clash is on this
     * phone, computed from the two loaded lists without naming a phrase.
     */
    private fun storeHealthText(context: Context): String {
        val history = runCatching { HistoryStore(context).load() }
        val vocabulary = runCatching { VocabularyStore(context).load() }
        val snippets = runCatching { SnippetStore(context).load() }
        fun line(name: String, result: Result<List<*>>): String = result.fold(
            onSuccess = { "$name: load ok · ${it.size} ${if (it.size == 1) "entry" else "entries"}" },
            onFailure = { "$name: load failed" },
        )
        val vocabEntries = vocabulary.getOrNull()
        val snippetEntries = snippets.getOrNull()
        val clashLine = if (vocabEntries != null && snippetEntries != null) {
            val count = VocabularyText.countSnippetClashes(
                vocabEntries, snippetEntries.map { it.trigger },
            )
            "vocabulary/snippet clashes: $count"
        } else {
            "vocabulary/snippet clashes: unavailable (a store failed to load)"
        }
        return listOf(
            "${Brand.NAME} store health · counts only",
            line("history", history),
            line("vocabulary", vocabulary),
            line("snippets", snippets),
            clashLine,
        ).joinToString("\n")
    }

    /**
     * The diagnostics state itself (audit §9.4): whether the developer
     * diagnostics switch is on — its per-event trace cost is the standing
     * confounder for "the app is slow" — and how hard the bubble gate's
     * dedup rule has been working since process start.
     */
    private fun diagnosticsStateText(prefs: Prefs): String =
        "${Brand.NAME} diagnostics state · since process start\n" +
            "developer diagnostics: ${if (prefs.devDiagnosticsEnabled) "on" else "off"}\n" +
            "bubble gate evaluations: ${BubbleDiagnostics.recordCalls} record calls · " +
            "${BubbleDiagnostics.collapsedCalls} collapsed by dedup"
}
