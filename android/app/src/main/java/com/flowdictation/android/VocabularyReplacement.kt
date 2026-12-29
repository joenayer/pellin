package com.flowdictation.android

import java.util.Locale

/** One left-to-right pass over the original, so replacements never trigger other aliases. */
object VocabularyReplacement {
    private val protected = Regex("```[\\s\\S]*?(?:```|$)|`[^`\\r\\n]*(?:`|(?=\\r?\\n)|$)|(?:[a-z][a-z0-9+.-]*://|www\\.|mailto:)[^\\s<>]+", RegexOption.IGNORE_CASE)
    private fun word(codePoint: Int): Boolean = Character.isLetterOrDigit(codePoint) || codePoint == '_'.code || when (Character.getType(codePoint)) {
        Character.NON_SPACING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt() -> true
        else -> false
    }
    /**
     * R13: end index of [alias] matched at [start], or -1. A space inside
     * the alias matches any run of whitespace in the source (ASR does not
     * promise single spaces between the words of a multi-word alias);
     * every other alias character must match exactly, ignoring case.
     */
    private fun aliasEnd(source: String, start: Int, alias: String): Int {
        var s = start
        var a = 0
        while (a < alias.length) {
            if (alias[a].isWhitespace()) {
                if (s >= source.length || !source[s].isWhitespace()) return -1
                while (s < source.length && source[s].isWhitespace()) s++
                while (a < alias.length && alias[a].isWhitespace()) a++
                continue
            }
            if (s >= source.length || !source.regionMatches(s, alias, a, 1, ignoreCase = true)) return -1
            s++; a++
        }
        return s
    }

    fun apply(text: String, entries: List<VocabularyEntry>): String {
        // R13 (RSI): blank aliases are dropped — a zero-length alias matches
        // everywhere and advances the scan by zero, an infinite loop.
        val rules = entries.flatMap { entry -> entry.aliases.map { Triple(it, entry.term, entry) } }
            .filter { it.first.isNotBlank() }
            .sortedByDescending { it.first.length }
        if (rules.isEmpty()) return text
        val excluded = protected.findAll(text).map { it.range }.toList()
        val out = StringBuilder()
        var i = 0
        var rangeIndex = 0
        while (i < text.length) {
            while (rangeIndex < excluded.size && excluded[rangeIndex].last < i) rangeIndex++
            val range = excluded.getOrNull(rangeIndex)
            if (range != null && i in range) {
                out.append(text, i, range.last + 1); i = range.last + 1; continue
            }
            var matchedEnd = -1
            val rule = rules.firstOrNull { (alias, _, entry) ->
                val end = aliasEnd(text, i, alias)
                end >= 0 && (range == null || end <= range.first) &&
                    (i == 0 || !word(text.codePointBefore(i))) &&
                    (end == text.length || !word(text.codePointAt(end))) &&
                    // I-087: with Strip trailing punctuation off for this
                    // rule, attached punctuation blocks the match — only a
                    // space (or the end of the text) still lets it through.
                    (entry.stripTrailingPunctuation || end == text.length || text[end].isWhitespace())
                    .also { if (it) matchedEnd = end }
            }
            if (rule == null) { out.append(text[i++]); continue }
            val heard = text.substring(i, matchedEnd)
            val canonical = rule.second
            // Preserve intentionally mixed brand spellings; ordinary words follow ALL CAPS / Title case.
            // I-087: with Preserve case off for this rule, the stored term is used exactly as written.
            val mixed = canonical.any(Char::isUpperCase) && canonical.drop(1).any(Char::isUpperCase)
            val replacement = when {
                !rule.third.preserveCase -> canonical
                mixed -> canonical
                heard.any(Char::isLetter) && heard.filter(Char::isLetter).all(Char::isUpperCase) -> canonical.uppercase(Locale.ROOT)
                heard.firstOrNull()?.isUpperCase() == true -> canonical.replaceFirstChar { it.titlecase(Locale.ROOT) }
                else -> canonical
            }
            out.append(replacement); i = matchedEnd
        }
        return out.toString()
    }
}
