package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * SEED-7: the Insights aggregation. Pure over fixture history — the
 * page never invents a number this object did not count.
 *
 * All fixtures sit in UTC so the week boundaries below are the ones in
 * the test names: 2026-10-19 and 2026-10-26 are Mondays, 2026-10-25 is
 * the Sunday between them, and "now" is Wednesday 2026-10-21 unless a
 * test moves it.
 */
class HistoryInsightsTest {

    private val zone: ZoneId = ZoneId.of("UTC")

    private fun ms(date: String, time: LocalTime = LocalTime.NOON): Long =
        LocalDate.parse(date).atTime(time).atZone(zone).toInstant().toEpochMilli()

    private fun entry(id: Long, date: String, text: String, durationMs: Long, time: LocalTime = LocalTime.NOON) =
        HistoryEntry(id = id, timestampMs = ms(date, time), text = text, durationMs = durationMs, modelId = "m")

    @Test
    fun emptyHistoryGivesZeroTotalsAndNoWeeks() {
        val summary = HistoryInsights.summarize(emptyList(), ms("2026-10-21"), zone)
        assertEquals(0, summary.dictations)
        assertEquals(0, summary.words)
        assertEquals(0L, summary.durationMs)
        assertTrue(summary.weeks.isEmpty())
        assertEquals(LocalDate.parse("2026-10-19"), summary.currentWeekStart)
    }

    @Test
    fun singleEntryCountsItself() {
        val summary = HistoryInsights.summarize(
            listOf(entry(1, "2026-10-21", "Hello world.", 5_000)),
            ms("2026-10-21"), zone,
        )
        assertEquals(1, summary.dictations)
        assertEquals(2, summary.words)
        assertEquals(5_000L, summary.durationMs)
        assertEquals(1, summary.weeks.size)
        val week = summary.weeks.single()
        assertEquals(LocalDate.parse("2026-10-19"), week.weekStart)
        assertEquals(summary.currentWeekStart, week.weekStart)
        assertEquals(1, week.dictations)
        assertEquals(2, week.words)
        assertEquals(5_000L, week.durationMs)
    }

    @Test
    fun weekBucketingSplitsAtTheMondayBoundary() {
        // Sunday 23:59 closes the old week; Monday 00:00 opens the new
        // one. An entry from the week before sorts last, newest first.
        val entries = listOf(
            entry(1, "2026-10-25", "Sunday take.", 1_000, LocalTime.of(23, 59)),
            entry(2, "2026-10-26", "Monday take.", 2_000, LocalTime.MIDNIGHT),
            entry(3, "2026-10-14", "Earlier take.", 4_000),
        )
        val summary = HistoryInsights.summarize(entries, ms("2026-10-28"), zone)
        assertEquals(3, summary.dictations)
        assertEquals(6, summary.words)
        assertEquals(7_000L, summary.durationMs)
        assertEquals(
            listOf("2026-10-26", "2026-10-19", "2026-10-12"),
            summary.weeks.map { it.weekStart.toString() },
        )
        assertEquals(listOf(1, 1, 1), summary.weeks.map { it.dictations })
        assertEquals(listOf(2_000L, 1_000L, 4_000L), summary.weeks.map { it.durationMs })
        assertEquals(LocalDate.parse("2026-10-26"), summary.currentWeekStart)
    }

    @Test
    fun currentWeekRowIsPresentWithZeroesWhenNothingWasDictatedInIt() {
        val summary = HistoryInsights.summarize(
            listOf(entry(1, "2026-10-14", "Last week only.", 3_000)),
            ms("2026-10-21"), zone,
        )
        assertEquals(2, summary.weeks.size)
        val current = summary.weeks.first()
        assertEquals(LocalDate.parse("2026-10-19"), current.weekStart)
        assertEquals(0, current.dictations)
        assertEquals(0, current.words)
        assertEquals(0L, current.durationMs)
        assertEquals(LocalDate.parse("2026-10-12"), summary.weeks[1].weekStart)
        assertEquals(1, summary.weeks[1].dictations)
    }

    @Test
    fun zoneDecidesWhichWeekAnEntryNearMidnightFallsIn() {
        // Monday 00:30 in Auckland is still Sunday in UTC: the entry
        // belongs to the week the phone's own clock says it was made in.
        val auckland = ZoneId.of("Pacific/Auckland")
        val at = LocalDate.parse("2026-10-26").atTime(0, 30).atZone(auckland)
        val entry = HistoryEntry(1, at.toInstant().toEpochMilli(), "Early take.", 1_000, "m")
        val summary = HistoryInsights.summarize(listOf(entry), at.toInstant().toEpochMilli(), auckland)
        assertEquals(LocalDate.parse("2026-10-26"), summary.weeks.single().weekStart)
    }

    @Test
    fun wordCountingHandlesMultipleSpacesAndPunctuation() {
        assertEquals(2, HistoryInsights.countWords("  Hello,   world!  "))
        assertEquals(3, HistoryInsights.countWords("one\ttwo\nthree"))
        assertEquals(4, HistoryInsights.countWords("42 is the answer."))
        assertEquals(1, HistoryInsights.countWords("don't"))
        assertEquals(0, HistoryInsights.countWords("... \u2014 !!!"))
        assertEquals(0, HistoryInsights.countWords(""))
        assertEquals(0, HistoryInsights.countWords("   "))
    }

    @Test
    fun wordsAreCountedFromTheFinalTextNotTheOriginal() {
        val entry = HistoryEntry(
            id = 1, timestampMs = ms("2026-10-21"), text = "Final words here.",
            durationMs = 1_000, modelId = "m",
            originalText = "a much longer original with many more words in it",
        )
        val summary = HistoryInsights.summarize(listOf(entry), ms("2026-10-21"), zone)
        assertEquals(3, summary.words)
    }

    @Test
    fun zeroDurationEntriesCountButAddNoSpeakingTime() {
        val entries = listOf(
            entry(1, "2026-10-21", "No time recorded.", 0),
            entry(2, "2026-10-21", "Five seconds.", 5_000),
            entry(3, "2026-10-20", "Also no time.", 0),
        )
        val summary = HistoryInsights.summarize(entries, ms("2026-10-21"), zone)
        assertEquals(3, summary.dictations)
        assertEquals(5_000L, summary.durationMs)
        assertEquals(5_000L, summary.weeks.single().durationMs)
    }

    @Test
    fun negativeDurationCountsAsZero() {
        val summary = HistoryInsights.summarize(
            listOf(entry(1, "2026-10-21", "Bad duration.", -9_000)),
            ms("2026-10-21"), zone,
        )
        assertEquals(1, summary.dictations)
        assertEquals(0L, summary.durationMs)
    }

    @Test
    fun durationLabelUsesShortWords() {
        assertEquals("0 s", HistoryInsights.durationLabel(0))
        assertEquals("5 s", HistoryInsights.durationLabel(5_000))
        assertEquals("1 min", HistoryInsights.durationLabel(60_000))
        assertEquals("1 min 5 s", HistoryInsights.durationLabel(65_000))
        assertEquals("1 h 0 min", HistoryInsights.durationLabel(3_600_000))
        assertEquals("2 h 5 min", HistoryInsights.durationLabel(7_500_000))
        assertEquals("0 s", HistoryInsights.durationLabel(-1_000))
    }
}
