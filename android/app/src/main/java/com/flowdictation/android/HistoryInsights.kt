package com.flowdictation.android

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/**
 * SEED-7: totals over the saved history, for the Insights page.
 *
 * Pure: a list of [HistoryEntry] in, a [Summary] out — no Android types,
 * so the numbers are JVM-tested (HistoryInsightsTest) and the page only
 * formats what this returns. Nothing here reads storage, and nothing
 * leaves the phone: the page counts the history already kept on it.
 *
 * Weeks start on Monday. The current week is always among the rows
 * when there is anything to show, with zeroes when nothing was
 * dictated in it yet — every other row is a week that holds entries,
 * so no week row is invented for a week with no dictations in it.
 */
object HistoryInsights {

    /** One week's totals; [weekStart] is that week's Monday. */
    data class Week(
        val weekStart: LocalDate,
        val dictations: Int,
        val words: Int,
        val durationMs: Long,
    )

    data class Summary(
        val dictations: Int,
        val words: Int,
        val durationMs: Long,
        /** The Monday of the week holding [nowMs] in the given zone. */
        val currentWeekStart: LocalDate,
        /** Newest week first; empty when the history is empty. */
        val weeks: List<Week>,
    )

    /**
     * Words in a dictation's final text. G13 (Round 15, Stream G):
     * this delegates to [WordCounter], the one counter every surface
     * uses — runs split on whitespace, a run counts only when it holds
     * a letter or a digit, and a whole-text bracketed non-speech
     * artifact ("[ Silence ]") counts 0, so History and the review
     * card can never disagree about the same text.
     */
    fun countWords(text: String): Int = WordCounter.count(text)

    /** The Monday of the week holding [date]. */
    fun weekStart(date: LocalDate): LocalDate =
        date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

    fun summarize(entries: List<HistoryEntry>, nowMs: Long, zoneId: ZoneId): Summary {
        val currentWeekStart = weekStart(
            Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate(),
        )
        if (entries.isEmpty()) {
            return Summary(0, 0, 0L, currentWeekStart, emptyList())
        }
        val byWeek = entries.groupBy { entry ->
            weekStart(Instant.ofEpochMilli(entry.timestampMs).atZone(zoneId).toLocalDate())
        }
        val weeks = byWeek.map { (start, weekEntries) -> weekOf(start, weekEntries) }
            .toMutableList()
        // This week is always a row even when it holds nothing yet, so
        // the page can honestly label a row "This week" (a future-dated
        // entry, from a clock change, still sorts ahead of it).
        if (weeks.none { it.weekStart == currentWeekStart }) {
            weeks.add(Week(currentWeekStart, 0, 0, 0L))
        }
        weeks.sortByDescending { it.weekStart }
        return Summary(
            dictations = entries.size,
            words = entries.sumOf { countWords(it.text) },
            // A stored duration is never negative in practice; clamp so
            // one bad value cannot pull the total below zero.
            durationMs = entries.sumOf { it.durationMs.coerceAtLeast(0L) },
            currentWeekStart = currentWeekStart,
            weeks = weeks,
        )
    }

    private fun weekOf(start: LocalDate, entries: List<HistoryEntry>) = Week(
        weekStart = start,
        dictations = entries.size,
        words = entries.sumOf { countWords(it.text) },
        durationMs = entries.sumOf { it.durationMs.coerceAtLeast(0L) },
    )

    /**
     * Speaking time as short words, not a stopwatch: "0 s", "5 s",
     * "1 min 5 s", "2 h 5 min". Seconds are dropped once there are
     * hours to show.
     */
    fun durationLabel(durationMs: Long): String {
        val totalSeconds = (durationMs / 1000).coerceAtLeast(0L)
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return when {
            hours > 0 -> "$hours h $minutes min"
            minutes > 0 && seconds > 0 -> "$minutes min $seconds s"
            minutes > 0 -> "$minutes min"
            else -> "$seconds s"
        }
    }
}
