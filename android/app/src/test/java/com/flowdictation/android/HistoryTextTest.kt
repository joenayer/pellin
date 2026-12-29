package com.flowdictation.android

import org.junit.Assert.*
import org.junit.Test

class HistoryTextTest {
    private val entries = listOf(
        HistoryEntry(1, 1000, "Send the NorthStar samples.", 2000, "tiny"),
        HistoryEntry(2, 2000, "Book the meeting\nBring notes.", 3000, "tiny"),
    )
    @Test fun searchIsCaseInsensitiveAndTrimsWhitespace() {
        assertEquals(listOf(entries[0]), HistoryText.search(entries, "  NorthStar "))
    }
    @Test fun emptyQueryReturnsAllAndMissingQueryReturnsNone() {
        assertEquals(entries, HistoryText.search(entries, " "))
        assertTrue(HistoryText.search(entries, "missing").isEmpty())
    }
    // M2-13: search also matches the words as dictated (originalText),
    // so a phrase the formatter changed is still findable.
    @Test fun searchMatchesOriginalTextWhenFormattedTextDiffers() {
        val entry = HistoryEntry(3, 3000, "Call the doctor.", 1000, "tiny",
            originalText = "Call the physician.")
        assertEquals(listOf(entry), HistoryText.search(listOf(entry), "physician"))
        assertEquals(listOf(entry), HistoryText.search(listOf(entry), "  PHYSICIAN "))
        assertEquals(listOf(entry), HistoryText.search(listOf(entry), "doctor"))
        assertTrue(HistoryText.search(listOf(entry), "missing").isEmpty())
    }
    // M2-14: the row meta gains a trailing "Not inserted" segment for a
    // take automatic delivery could not insert; order is fixed.
    @Test fun rowMetaAppendsNotInsertedAfterDuration() {
        val flagged = HistoryEntry(4, 4000, "Hi.", 65_000, "tiny", notInserted = true)
        assertEquals("DATE · 1:05 · Not inserted", HistoryText.rowMeta("DATE", flagged))
        assertEquals("DATE · 1:05", HistoryText.rowMeta("DATE", flagged.copy(notInserted = false)))
        assertEquals("DATE · Not inserted", HistoryText.rowMeta("DATE", flagged.copy(durationMs = 0)))
        assertEquals("DATE · 5 s", HistoryText.rowMeta("DATE",
            flagged.copy(notInserted = false, durationMs = 5_000)))
    }
    @Test fun exportPreservesFullTextAndLineBreaks() {
        val result = HistoryText.format(entries)
        assertTrue(result.contains(entries[0].text))
        assertTrue(result.contains(entries[1].text))
        assertTrue(result.indexOf(entries[0].text) < result.indexOf(entries[1].text))
        assertEquals("", HistoryText.format(emptyList()))
    }
    // OWN-1: the row meta gains a trailing "Ended by auto-stop" segment
    // for a take the silence auto-stop ended; order is fixed (after the
    // not-inserted flag, matching the row's fact channel).
    @Test fun rowMetaAppendsEndedByAutoStop() {
        val flagged = HistoryEntry(5, 5000, "Hi.", 65_000, "tiny", endedByAutoStop = true)
        assertEquals("DATE · 1:05 · Ended by auto-stop", HistoryText.rowMeta("DATE", flagged))
        assertEquals("DATE · 1:05", HistoryText.rowMeta("DATE", flagged.copy(endedByAutoStop = false)))
        val both = flagged.copy(notInserted = true)
        assertEquals("DATE · 1:05 · Not inserted · Ended by auto-stop", HistoryText.rowMeta("DATE", both))
    }
}
