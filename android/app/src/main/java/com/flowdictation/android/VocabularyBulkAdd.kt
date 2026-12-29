package com.flowdictation.android

import java.util.Locale

/**
 * SC-D6: bulk-add for the vocabulary — one entry per line, pasted or read
 * from a text file. Line endings are irrelevant (LF, CRLF and CR split
 * identically), matching against existing entries is case-insensitive
 * (terms and spoken aliases alike), and duplicates — against the existing
 * vocabulary or within the list itself — are counted in the result so the
 * caller can report them instead of dropping them silently.
 */
object VocabularyBulkAdd {
    data class Plan(
        val added: List<VocabularyEntry>,
        val duplicateCount: Int,
        val invalidCount: Int,
    )

    private val lineBreaks = Regex("\r\n|\r|\n")

    fun plan(existing: List<VocabularyEntry>, text: String): Plan {
        val taken = existing.flatMap { listOf(it.term) + it.aliases }
            .map { it.lowercase(Locale.ROOT) }
            .toMutableSet()
        val added = mutableListOf<VocabularyEntry>()
        var duplicates = 0
        var invalid = 0
        for (raw in text.split(lineBreaks)) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            val entry = runCatching { VocabularyText.normalize(VocabularyEntry(line)) }.getOrNull()
            if (entry == null) {
                invalid++
                continue
            }
            // R13: duplicates are judged on the NORMALIZED term, not the
            // raw line. Normalizing collapses runs of whitespace, so
            // "my  word" and "my word" are the same term — the raw-line
            // key let both through as new, and the caller's whole-list
            // save then threw "spelling already used", failing the
            // entire bulk add over a duplicate the plan exists to count.
            val key = entry.term.lowercase(Locale.ROOT)
            if (key in taken) {
                duplicates++
                continue
            }
            taken += key
            added += entry
        }
        return Plan(added, duplicates, invalid)
    }
}
