package com.flowdictation.android

import java.util.Locale

/** Conservative speech formatting, applied before optional concise cleanup. */
object SpokenCommands {
    /**
     * The spoken commands this legacy pipeline honours. Kept equal to the
     * formatting engine's set (FormattingEngine.commandNameSet) — a parity
     * test asserts the two cannot drift apart again (R2-BUG-05).
     */
    internal val commandNames: Set<String> = linkedSetOf(
        "new paragraph", "new line", "scratch that", "delete last sentence",
        "delete last word", "delete last line", "question mark",
        "exclamation mark", "full stop", "period", "semicolon", "colon",
        "ellipsis", "comma",
    )

    private val commandPatternText = commandNames.joinToString("|")
    private val command = Regex("(?i)(?<![\\p{L}\\p{N}_])($commandPatternText)(?![\\p{L}\\p{N}_])")
    private val trailingCommand = Regex("(?i)^(?:$commandPatternText)\\b")
    private val wordToken = Regex("[A-Za-z]+(?:['\u2019][A-Za-z]+)?|\\d+(?:[.,:]\\d+)*")
    // R3-03: Unicode-aware token used solely by delete last word, so an
    // accented final word is removed whole (twin of the engine's).
    private val deleteWordToken = Regex("\\p{L}+(?:['\u2019]\\p{L}+)?|\\d+(?:[.,:]\\d+)*")

    fun apply(text: String, protectedTerms: Collection<String> = emptyList(), safeMultiline: Boolean = true): String {
        val protected = TextProtection.protect(text, protectedTerms)
        val source = protected.text
        val result = StringBuilder()
        var offset = 0
        for (match in command.findAll(source)) {
            result.append(source.substring(offset, match.range.first))
            val before = result.toString().trimEnd()
            val after = source.substring(match.range.last + 1).trimStart()
            val name = match.value.lowercase(Locale.ROOT)
            val ordinaryUse = when (name) {
                "period" -> Regex("(?i)^(?:of|drama|piece|costume|pain|cycle|is|was)\\b").containsMatchIn(after)
                "comma" -> Regex("(?i)^(?:separated|splice|is|was)\\b").containsMatchIn(after)
                "question mark" -> Regex("(?i)^(?:is|was|means)\\b").containsMatchIn(after)
                "full stop" -> Regex("(?i)^(?:of|is|was)\\b").containsMatchIn(after)
                "exclamation mark", "semicolon", "colon", "ellipsis" ->
                    Regex("(?i)^(?:is|was|means)\\b").containsMatchIn(after)
                "new line", "new paragraph" -> Regex("(?i)^(?:of|in|is|was)\\b").containsMatchIn(after)
                "scratch that" -> Regex("(?i)^(?:idea|thought|proposal|plan|from|off)\\b").containsMatchIn(after)
                // D-077: "delete last word of the document" names a thing.
                "delete last sentence", "delete last word", "delete last line" ->
                    Regex("(?i)^(?:of|from|in)\\b").containsMatchIn(after)
                else -> false
            }
            val atBoundary = !ordinaryUse && (before.isEmpty() || before.last() in ".!?,;:\n" ||
                after.isEmpty() || after.first() in ".!?,;:\n" || trailingCommand.containsMatchIn(after))
            // "Delete last line" is skipped in a single-line field, exactly
            // as the engine skips "new line" when the field is not
            // safeMultiline: the command stays literal instead.
            val fires = atBoundary && (safeMultiline || name != "delete last line")
            // Formatting phrases can occur in ordinary prose too. Require a
            // boundary for all commands, including "a new line of products".
            if (!fires) {
                result.append(match.value)
            } else {
                when (name) {
                    "new line", "new paragraph" -> {
                        trimHorizontal(result)
                        trimPause(result)
                        result.append(if (name == "new paragraph") "\n\n" else "\n")
                    }
                    "scratch that", "delete last sentence" -> {
                        trimHorizontal(result)
                        trimPause(result)
                        val current = result.toString()
                        val end = current.trimEnd().removeSuffix(".").removeSuffix("!").removeSuffix("?")
                        val boundary = end.indexOfLast { it in ".!?\n" }
                        // Never delete a literal code span or URL with a command.
                        if (!protected.containsLiteral(current.substring(boundary + 1))) {
                            result.setLength(boundary + 1)
                            while (result.isNotEmpty() && result.last().isWhitespace()) result.setLength(result.length - 1)
                        } else result.append(" ").append(match.value)
                    }
                    "delete last word" -> {
                        trimHorizontal(result)
                        trimPause(result)
                        val current = result.toString().trimEnd()
                        val token = deleteWordToken.findAll(current).lastOrNull()
                        when {
                            token == null -> Unit // Empty take: nothing to delete.
                            // Never delete a literal code span or URL.
                            protected.containsLiteral(current.substring(token.range)) ->
                                result.append(" ").append(match.value)
                            else -> {
                                var start = token.range.first
                                while (start > 0 && (current[start - 1] == ' ' || current[start - 1] == '\t')) start--
                                result.setLength(start)
                            }
                        }
                    }
                    "delete last line" -> {
                        val current = result.toString()
                        val boundary = current.lastIndexOf('\n')
                        val segment = if (boundary >= 0) current.substring(boundary + 1) else current
                        // Never delete a literal code span or URL with a command.
                        if (protected.containsLiteral(segment)) {
                            result.append(" ").append(match.value)
                        } else result.setLength(boundary + 1)
                    }
                    else -> {
                        trimHorizontal(result)
                        trimPause(result)
                        result.append(when (name) {
                            "period", "full stop" -> "."
                            "comma" -> ","
                            "question mark" -> "?"
                            "exclamation mark" -> "!"
                            "semicolon" -> ";"
                            "colon" -> ":"
                            "ellipsis" -> "..."
                            else -> "?"
                        })
                    }
                }
            }
            offset = match.range.last + 1
            // ASR often adds punctuation to a spoken command itself. That pause
            // is not an extra blank-line sentence or a new sentence to erase.
            if (fires && offset < source.length && source[offset] in ",.;:!?") offset++
        }
        result.append(source.substring(offset))
        val formatted = result.toString()
            .replace(Regex("[ \\t]*\\n[ \\t]*"), "\n")
            .trim(' ', '\t', '\r')
        return protected.restore(formatted)
    }

    private fun trimHorizontal(value: StringBuilder) {
        while (value.isNotEmpty() && (value.last() == ' ' || value.last() == '\t')) value.setLength(value.length - 1)
    }

    private fun trimPause(value: StringBuilder) {
        if (value.isNotEmpty() && value.last() in ",;:") value.setLength(value.length - 1)
    }
}
