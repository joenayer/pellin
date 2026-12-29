package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

/**
 * G13 (Round 15, Stream G): the one word counter. Every surface that
 * reports a count — History totals, Insights, the review card — counts
 * through [WordCounter], so the surfaces agree by construction; the
 * F-07 artifact "[ Silence ]" counts 0, never 3.
 */
class WordCounterR15Test {

    @Test fun countsRunsWithALetterOrDigit() {
        assertEquals(2, WordCounter.count("Hello, world!"))
        assertEquals(3, WordCounter.count("one\ttwo\nthree"))
        assertEquals(4, WordCounter.count("42 is the answer."))
        assertEquals(1, WordCounter.count("don't"))
        assertEquals(0, WordCounter.count("... — !!!"))
        assertEquals(0, WordCounter.count(""))
        assertEquals(0, WordCounter.count("   "))
    }

    @Test fun silenceArtifactCountsZero() {
        assertEquals(0, WordCounter.count("[ Silence ]"))
        assertEquals(0, WordCounter.count("[silence]"))
        assertEquals(0, WordCounter.count("  [ Music ]  "))
        assertEquals(0, WordCounter.count("[BLANK AUDIO]"))
        assertTrue(WordCounter.isArtifact("[ Silence ]"))
    }

    @Test fun realBracketedDictationIsNeverEaten() {
        assertFalse(WordCounter.isArtifact("[see page 2] and then we left"))
        assertEquals(7, WordCounter.count("[see page 2] and then we left"))
        // A bracketed word outside the non-speech set is real text.
        assertFalse(WordCounter.isArtifact("[laughter] is what she wrote about"))
        // "[laughter]" alone is a caption artifact, not dictation.
        assertTrue(WordCounter.isArtifact("[laughter]"))
    }

    @Test fun historyInsightsCountsThroughTheOneCounter() {
        // The artifact entry that F-07 saved as "3 words" now adds 0 to
        // the Insights totals, at summary and week level alike.
        val zone = ZoneId.of("UTC")
        val now = java.time.LocalDate.parse("2026-10-21").atTime(12, 0).atZone(zone)
            .toInstant().toEpochMilli()
        val entries = listOf(
            HistoryEntry(1, now, "[ Silence ]", 1_000, "m"),
            HistoryEntry(2, now, "Real words here.", 1_000, "m"),
        )
        val summary = HistoryInsights.summarize(entries, now, zone)
        assertEquals(3, summary.words)
        assertEquals(3, summary.weeks.single().words)
        assertEquals(WordCounter.count("Real words here."), HistoryInsights.countWords("Real words here."))
        assertEquals(0, HistoryInsights.countWords("[ Silence ]"))
    }
}
