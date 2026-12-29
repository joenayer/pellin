package com.flowdictation.android

import java.text.DateFormat
import java.util.Date

/** Text operations independent of Android Views. */
object HistoryText {
    fun search(entries: List<HistoryEntry>, query: String): List<HistoryEntry> {
        val trimmed = query.trim()
        // M2-13: the words as dictated (originalText) match too — a phrase
        // the formatter changed is still the phrase the user remembers.
        // SEED-11 verified: an entry that stored no original (empty
        // originalText) is skipped for the original match explicitly;
        // it can still match on its final text.
        return if (trimmed.isEmpty()) entries else entries.filter {
            it.text.contains(trimmed, ignoreCase = true) ||
                (it.originalText.isNotEmpty() && it.originalText.contains(trimmed, ignoreCase = true))
        }
    }

    /**
     * One history row's meta line (M2-14): the date label, then the
     * duration when there is one, then "Not inserted" for a take that
     * automatic delivery could not insert — the flag the entry already
     * records, in the row's existing fact channel.
     */
    fun rowMeta(dateLabel: String, entry: HistoryEntry): String = buildString {
        append(dateLabel)
        val seconds = entry.durationMs / 1000
        if (seconds > 0) {
            append(" · " + if (seconds >= 60) "%d:%02d".format(seconds / 60, seconds % 60) else "${seconds} s")
        }
        if (entry.notInserted) {
            append(" · Not inserted")
            // C7 (Round 15): the reason rides along in plain words —
            // the same words the outcome chip showed.
            entry.notInsertedReason?.takeIf { it.isNotEmpty() }?.let { append(" — $it") }
        }
        if (entry.endedByAutoStop) append(" · Ended by auto-stop")
    }
    fun format(entries: List<HistoryEntry>): String = entries.joinToString("\n\n---\n\n") {
        DateFormat.getDateTimeInstance().format(Date(it.timestampMs)) + "\n\n" + it.text
    }
}
