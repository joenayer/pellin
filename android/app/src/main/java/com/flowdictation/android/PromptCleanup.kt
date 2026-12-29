package com.flowdictation.android

import java.util.Locale

/**
 * Small, on-device edits for a transcript when the user asks Flow to clean it up.
 *
 * Drops speech fillers and cut-off restarts, and tidies prose spacing.
 * Repeated words and phrases are the speaker's and stay. Pause-marked corrections are limited to short noun
 * fragments; ambiguous repairs remain literal. Single-word emphasis and
 * negation stay intact. Literal code, URLs and supplied vocabulary spellings
 * are protected. Sentence capitalization is explicit for existing callers.
 * These rules cannot recognize every programming language or infer grammar.
 * Everything runs locally without a network or language model.
 */
object PromptCleanup {
    private val lineLeadingFiller = Regex(
        "(?im)^[ \\t]*(?:um|uh|erm)\\b[,]?[ \\t]*",
    )
    private val inlineFiller = Regex(
        "(?i)[ \\t]*,?[ \\t]*(?<![\\p{L}\\p{N}_])(?:um|uh|erm)\\b[,]?[ \\t]*",
    )
    private val cutOffRepeat = Regex(
        "(?i)([\\p{L}][\\p{L}\\p{N}_']*(?:[ \\t]+[\\p{L}][\\p{L}\\p{N}_']*){0,2})" +
            "([ \\t]*(?:—|–|\\.\\.\\.)[ \\t]*)(\\1)\\b",
    )
    // Fidelity fix: there is deliberately no repeated-phrase or
    // repeated-word collapse here any more. This stage used to delete
    // one copy of an immediately repeated phrase ("that was that was"
    // -> "that was") and of doubled function words ("and and" ->
    // "and") — the same silent word deletion the desktop formatter
    // was convicted of. A repeat is the speaker's words: emphasis,
    // thinking aloud, dictating emphasis to a child. Only the cut-off
    // restart above (an interruption mark between the copies) still
    // collapses, because there the first copy is not a finished
    // utterance the speaker chose to repeat.
    private val obviousCode = Regex(
        "(?s)(```|`|\\{|\\}|=>|::|(?m)^\\s*(?:val|var|const|let|fun|class|import|package|return|throw|break|continue|yield)\\s+|" +
            "^\\s*[A-Za-z_$][\\w$]*\\s*=(?!=)|\\b[A-Za-z_$][\\w$]*\\([^\\n]*\\))",
    )

    /**
     * Returns a lightly tidied transcript, preserving its original text where possible.
     *
     * SEED-6: [style] chooses how much of the stage list below runs.
     * [CleanupStyle.STANDARD] (the default) is the full list — the
     * behaviour every caller has had. [CleanupStyle.LIGHT] runs only
     * the filler stages (line-leading fillers, sentence-start
     * discourse fillers, inline fillers) and then stops: it skips the
     * cut-off repeat collapse, the pause-marked correction
     * and the spacing tidy, so its output is Standard's work stopped
     * early on the same input. [CleanupStyle.MORE_PARAGRAPHS] runs as
     * STANDARD — no existing stage generates paragraph breaks (see
     * [CleanupStyle]). [CleanupStyle.OFF] is the caller's concern:
     * callers do not invoke clean() at all when cleanup is off, exactly
     * as they never invoked it behind the old boolean.
     */
    fun clean(
        text: String,
        protectedTerms: Collection<String> = emptyList(),
        capitalizeSentences: Boolean = false,
        style: CleanupStyle = CleanupStyle.STANDARD,
    ): String {
        if (text.isEmpty()) return text
        val protected = TextProtection.protect(text, protectedTerms)
        if (obviousCode.containsMatchIn(protected.text)) return text
        var cleaned = lineLeadingFiller.replace(protected.text, "")
        // Discourse fillers are removed only at the beginning of a sentence or
        // line. "Like" requires a comma so comparisons remain intact.
        val discourse = Regex("(?im)(^|[.!?][ \\t]+)[ \\t]*(?:(?:so[ \\t]+basically|you[ \\t]+know|i[ \\t]+mean)\\b[,]?[ \\t]*|like,[ \\t]*)")
        while (true) {
            val next = discourse.replace(cleaned) { it.groupValues[1] }
            if (next == cleaned) break
            cleaned = next
        }
        // The replacement consumes only horizontal spacing and the filler
        // token's optional comma; line breaks and sentence punctuation survive.
        cleaned = inlineFiller.replace(cleaned) { match ->
            val previous = cleaned.substring(0, match.range.first).trimEnd().lastOrNull()
            // A short "um" after a number can be a measurement, and a token
            // after a dot can be a member name. Keep both unchanged.
            val dotIsPartOfToken = previous == '.' && match.value.firstOrNull()?.isWhitespace() != true
            val nextPunctuation = cleaned.getOrNull(match.range.last + 1)
            val isolatedSentenceFiller = previous == '.' && nextPunctuation?.let { it in ".!?" } == true
            val fillerAtLineEnd = nextPunctuation == null || nextPunctuation == '\n' || nextPunctuation == '\r'
            if (previous?.isDigit() == true || dotIsPartOfToken || previous == '$') {
                match.value
            } else if (isolatedSentenceFiller) {
                match.value
            } else if (fillerAtLineEnd || nextPunctuation?.let { it in ".!?;:" } == true) {
                ""
            } else {
                " "
            }
        }
        // SEED-6: Light stops here. The three filler stages above are
        // the whole of Light; everything below this line is Standard
        // only. Sentence capitalization is not a cleanup-strength
        // stage — it is the caller's explicit contract (the legacy
        // pipeline asks for it, the engine does not) — so Light
        // honours it exactly as Standard does.
        if (style == CleanupStyle.LIGHT) {
            if (capitalizeSentences) cleaned = capitalizeSentences(cleaned)
            return protected.restore(cleaned)
        }
        cleaned = cutOffRepeat.replace(cleaned) { match -> match.groupValues[3] }
        // No repeated-phrase or repeated-word stage follows: repeats
        // are the speaker's words and survive verbatim (see the note
        // at the top of this file).

        // Require two explicit pause commas and a short entire sentence/line
        // fragment. This deliberately leaves ambiguous mid-sentence repairs alone.
        val correction = Regex("(?im)(^|[.!?][ \\t]+)([\\p{L}][\\p{L}\\p{N}_'-]*(?:[ \\t]+[\\p{L}][\\p{L}\\p{N}_'-]*){0,3}),[ \\t]*(?:no|i mean),[ \\t]+(?=[\\p{L}])")
        cleaned = correction.replace(cleaned) {
            val fragment = it.groupValues[2]
            val words = fragment.split(Regex("[ \\t]+"))
            val nounFragment = words.size == 1 || words.first().lowercase(Locale.ROOT) in setOf("a", "an", "the") ||
                words.all { word -> word.first().isUpperCase() }
            if (!nounFragment || Regex("(?i)\\b(?:no|not|never|don't|cannot|can't)\\b").containsMatchIn(fragment)) it.value
            else it.groupValues[1]
        }
        cleaned = cleaned.replace(Regex("[ \\t]+([,.;:!?])"), "$1")
            .replace(Regex("[ \\t]{2,}"), " ")
        // Preserve initialisms while fixing clearly missing prose spacing.
        // Decimal points and thousands separators have digits on both sides
        // and therefore never match these rules. Code/URLs are already masked.
        val abbreviations = mutableListOf<String>()
        cleaned = Regex("\\b(?:[A-Za-z]\\.){2,}|\\bPh\\.D\\.").replace(cleaned) {
            abbreviations.add(it.value)
            "\uE002${abbreviations.lastIndex}\uE003"
        }
        cleaned = cleaned
            .replace(Regex("([,;:!?])(?=[\\p{L}])"), "$1 ")
            .replace(Regex("(?<=[\\p{L}])([,;:!?])(?=[\\p{N}])"), "$1 ")
            .replace(Regex("(?<=[\\p{L}])\\.(?!(?:um|uh|erm)\\b)(?=[\\p{L}])", RegexOption.IGNORE_CASE), ". ")
        if (capitalizeSentences) {
            cleaned = capitalizeSentences(cleaned)
        }
        cleaned = Regex("\uE002(\\d+)\uE003").replace(cleaned) { abbreviations[it.groupValues[1].toInt()] }
        return protected.restore(cleaned)
    }

    /**
     * SEED-6: the sentence-capitalization step, shared by the Standard
     * path (its original position, after the spacing tidy) and the
     * Light early return, so both apply the caller's capitalization
     * contract with the same rule.
     */
    private fun capitalizeSentences(text: String): String =
        Regex("(^|[.!?][ \\t]+|\\n[ \\t]*)([\\p{Ll}])").replace(text) {
            it.groupValues[1] + it.groupValues[2].uppercase(Locale.ROOT)
        }
}
