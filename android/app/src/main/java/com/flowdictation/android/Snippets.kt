package com.flowdictation.android

/**
 * Snippet expansion (S-4): one left-to-right pass over the original,
 * cloned from [VocabularyReplacement]'s matcher — longest trigger
 * first, word boundaries, code and URL spans protected, and inserted
 * expansions never re-trigger another snippet.
 *
 * Two deliberate differences from vocabulary replacement: the expansion
 * is inserted verbatim (no case following — verbatim is the feature),
 * and each expansion is claimed through [FormattingProtection] while
 * the pass runs, so the text an expansion adds is opaque to every
 * later stage. Snippets run last in both pipelines, so nothing ever
 * reinterprets an expansion: one that contains the words "new line"
 * stays words, never a command.
 */
object Snippets {

    private val protectedSpans =
        Regex("```[\\s\\S]*?(?:```|$)|`[^`\\r\\n]*(?:`|(?=\\r?\\n)|$)|(?:[a-z][a-z0-9+.-]*://|www\\.|mailto:)[^\\s<>]+", RegexOption.IGNORE_CASE)

    private fun word(codePoint: Int): Boolean =
        Character.isLetterOrDigit(codePoint) || codePoint == '_'.code || when (Character.getType(codePoint)) {
            Character.NON_SPACING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt(),
            Character.ENCLOSING_MARK.toInt() -> true
            else -> false
        }

    fun apply(text: String, entries: List<SnippetEntry>): String {
        if (entries.isEmpty()) return text
        val rules = entries.sortedByDescending { it.trigger.length }
        // Mask code, URLs, quoted spans and the like first: a trigger
        // inside one of them is literal text, not speech to expand.
        val protection = FormattingProtection.protect(text)
        val source = protection.text
        val excluded = protectedSpans.findAll(source).map { it.range }.toList()
        val out = StringBuilder()
        var i = 0
        var rangeIndex = 0
        while (i < source.length) {
            while (rangeIndex < excluded.size && excluded[rangeIndex].last < i) rangeIndex++
            val range = excluded.getOrNull(rangeIndex)
            if (range != null && i in range) {
                out.append(source, i, range.last + 1)
                i = range.last + 1
                continue
            }
            val rule = rules.firstOrNull { entry ->
                val end = i + entry.trigger.length
                end <= source.length && (range == null || end <= range.first) &&
                    source.regionMatches(i, entry.trigger, 0, entry.trigger.length, ignoreCase = true) &&
                    (i == 0 || !word(source.codePointBefore(i))) &&
                    (end == source.length || !word(source.codePointAt(end)))
            }
            if (rule == null) {
                out.append(source[i++])
                continue
            }
            // Claimed, not appended raw: the expansion passes through
            // the rest of the pass (and any later stage) as one opaque
            // literal, restored verbatim at the end.
            out.append(protection.claim(rule.expansion))
            i += rule.trigger.length
        }
        return protection.restore(out.toString())
    }
}
