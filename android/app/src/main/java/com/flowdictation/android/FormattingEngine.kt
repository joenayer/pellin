package com.flowdictation.android

import java.util.Locale

/** Deterministic, on-device Wren 2.3 formatter. This code has no Android or network dependency. */
object FormattingEngine {
    enum class Disposition { INSERT, REVIEW_ONLY, BLOCKED }

    data class Field(
        val kind: String = "prose",
        val safeMultiline: Boolean = false,
        val targetUnchanged: Boolean = true,
    )

    data class Settings(
        val formatting: Boolean = true,
        val commands: Boolean = true,
        val legacyCleanup: Boolean = false,
        /**
         * SEED-6: the cleanup preset's strength, consulted only when
         * [legacyCleanup] runs the cleanup stage. Defaults to
         * [CleanupStyle.STANDARD], so every direct caller (golden and
         * parity corpora included) keeps today's behaviour
         * byte-for-byte; [FormattingPipeline] threads the user's
         * preset through. [CleanupStyle.MORE_PARAGRAPHS] runs as
         * STANDARD here, as everywhere — see [CleanupStyle].
         */
        val cleanupStyle: CleanupStyle = CleanupStyle.STANDARD,
        val polish: Boolean = false,
        val grammar: Boolean = true,
        val spelling: Boolean = true,
        val flow: Boolean = false,
        val modelAvailable: Boolean = false,
        val wholeMessage: Boolean = false,
        val vocabulary: List<String> = emptyList(),
        /**
         * SEED-2: the take's resolved language, threaded from
         * PipelineSettings by FormattingPipeline. Defaults to English, so
         * every direct caller (golden/parity corpora included) keeps
         * today's behaviour byte-for-byte. For a non-English take the
         * English-only stages below are skipped; see [process].
         */
        val language: String = "en",
        /**
         * The number-word conversion strength, threaded from
         * PipelineSettings by FormattingPipeline. Defaults to
         * [NumberConversion.FULL] — the behaviour every direct caller
         * (golden and parity corpora included) has today, byte-for-
         * byte; the app's own default is RESTRICTED (see
         * PipelineSettings.numberConversion), so a real take only
         * converts the number spans its context anchors.
         */
        val numberConversion: NumberConversion = NumberConversion.FULL,
    )

    data class Vocabulary(val term: String, val aliases: List<String> = emptyList())

    data class Request(
        val raw: String,
        val context: String = "unknown",
        val field: Field = Field(),
        val settings: Settings = Settings(),
        val vocabulary: List<Vocabulary> = emptyList(),
        val protectedNames: List<String> = emptyList(),
        val polishCandidate: String? = null,
        val polishElapsedMs: Long? = null,
        val textBefore: String? = null,
        val textAfter: String? = null,
    )

    data class Result(val text: String, val disposition: Disposition, val changeSummary: String)
    private data class CommandResult(val text: String, val explicitFinalStop: Boolean)

    private val hardBlocked = setOf("password", "excluded")
    private val fullyLiteralFields = setOf("code", "terminal")
    private val vocabularyOnlyFields = setOf("search", "single_line")
    private val ordinaryMidSentenceStarters = setOf(
        "to", "and", "but", "the", "a", "an", "in", "on", "with", "because", "then", "for",
        "from", "of", "or", "as", "at", "by", "into", "is", "it", "this", "that", "we", "you",
    )
    private val meaningWords = setOf(
        "not", "never", "no", "cannot", "none", "nothing", "before", "after", "until", "unless",
        "except", "without", "only", "if", "nor", "neither",
    )
    private val wordToken = Regex("[A-Za-z]+(?:['\u2019][A-Za-z]+)?|\\d+(?:[.,:]\\d+)*")
    private const val commandNames = "new paragraph|new line|scratch that|delete last sentence|delete last word|delete last line|question mark|exclamation mark|full stop|period|semicolon|colon|ellipsis|comma"
    private val deleteCommandOrdinaryAfter = Regex("(?i)^(?:of|from|in)\\b")
    private val scratchThatOrdinaryAfter = Regex("(?i)^(?:idea|thought|proposal|plan|from|off)\\b")
    // R3-03: Unicode-aware token used solely by deleteLastWord, so an
    // accented final word is removed whole instead of orphaning its
    // non-ASCII letters. The shared wordToken above stays untouched.
    private val deleteWordToken = Regex("\\p{L}+(?:['\u2019]\\p{L}+)?|\\d+(?:[.,:]\\d+)*")
    private val protectionPlaceholder = Regex("\uE100\\d+\uE101")

    /** The engine's spoken-command set, exposed for the legacy-parity test (R2-BUG-05). */
    internal val commandNameSet: Set<String> = commandNames.split("|").toSet()
    private val commandPattern = Regex("(?i)(?<![\\p{L}\\p{N}_])($commandNames)(?![\\p{L}\\p{N}_])")
    private val listTrigger = Regex("(?i)\\b(?:bullet point|number one)\\b|^(?:Steps:|Checklist:|To do:)")
    private val correctionTrigger = Regex("(?i),\\s*(?:no|I mean),")
    private val addressTrigger = Regex("(?i)\\b(?:email|web) address\\b")
    private val spaceBeforePunctuation = Regex("[ \\t]+([,.;:?!])")
    private val missingSpaceAfterPunctuation = Regex("([,;:?!])(?=[A-Za-z])")
    private val missingSpaceAfterPeriod = Regex("(?<=[\\p{L}])\\.(?=[\\p{L}])")
    private val repeatedHorizontalSpace = Regex("[ \\t]+")
    private val spaceAroundNewline = Regex("[ \\t]*\\n[ \\t]*")
    private val excessiveNewlines = Regex("\\n{3,}")
    private val lineStartWord = Regex("^([ \\t]*(?:[-*\u2022]|\\d+[.)])[ \\t]+)?([A-Za-z]+)")
    private val whitespaceCollapse = Regex("\\s+")
    private val outputListMarker = Regex("(?m)^[ \\t]*(?:[-\u2022]|\\d+\\.)[ \\t]+")
    private val bulletOpenerPattern = Regex("(?is)(^|:|\\n)[ \\t]*bullet point\\s*[,;:]?\\s*(.+)$")
    private val bulletMarkerPattern = Regex("(?i)([,;.])\\s+(?:next bullet|next item|next point|new bullet)\\s*[,;:]?\\s+")
    private val numberedOpenerPattern = Regex("(?is)(^|:|\\n)[ \\t]*number one\\s*[,;:]?\\s*(.+)$")
    private val numberedMarkerPattern = Regex("(?i)([,;.])\\s+number (two|three|four|five|six|seven|eight|nine|ten)\\s*[,;:]?\\s+")
    private val enumerationPattern = Regex("(?is)^(Steps:|Checklist:|To do:)\\s+(.+)$")
    private val enumerationMarkerPattern = Regex("(?i)(?:^|;\\s*)(first|second|third|fourth|fifth)\\s+")
    private val whitespaceSplit = Regex("\\s+")
    private val casualLiteralPattern = Regex("\\d|https?://|www\\.|[\"\u201c\u201d]")
    private val pairedSingleQuotePattern = Regex("(?<![\\p{L}\\p{N}])(?:'[^'\\n]+'|\u2018[^\u2019\\n]+\u2019)(?![\\p{L}\\p{N}])")
    private val leadingBulletPattern = Regex("^[ \\t]*[-*\u2022][ \\t]+")
    private val addressCuePattern = Regex("(?i)(^|[.!?;:\\n]\\s*)(email address|web address)(\\s*:?\\s+)([A-Za-z0-9_-]+(?:\\s+(?:at|dot|dash|underscore|slash)\\s+[A-Za-z0-9_-]+)+)(\\.)?(?=$|\\s)")
    // R13: the local part may be joined by spoken dots as well as dash /
    // underscore ("john dot smith at gmail dot com" -> john.smith@gmail.com).
    private val validEmailWordsPattern = Regex("(?i)^[A-Za-z0-9_-]+(?:\\s+(?:dot|dash|underscore)\\s+[A-Za-z0-9_-]+)*\\s+at\\s+[A-Za-z0-9_-]+(?:\\s+dot\\s+[A-Za-z0-9_-]+)+$")
    private val validWebWordsPattern = Regex("(?i)^[A-Za-z0-9_-]+(?:\\s+dot\\s+[A-Za-z0-9_-]+)+(?:\\s+slash\\s+[A-Za-z0-9_-]+(?:\\s+(?:dash|underscore)\\s+[A-Za-z0-9_-]+)*)?$")
    private val spokenAtPattern = Regex("(?i)\\s+at\\s+")
    private val spokenDotPattern = Regex("(?i)\\s+dot\\s+")
    private val spokenDashPattern = Regex("(?i)\\s+dash\\s+")
    private val spokenUnderscorePattern = Regex("(?i)\\s+underscore\\s+")
    private val spokenSlashPattern = Regex("(?i)\\s+slash\\s+")
    private val emailGreetingPattern = Regex("(?i)^(Hi|Hello|Dear) ([A-Za-z]+(?:[- ][A-Za-z]+){0,2}),\\s*")
    private val emailClosingPattern = Regex("(?s)^(.+[.!?])\\s+(Thanks|Best|Regards), ([A-Za-z]+(?:[- ][A-Za-z]+){0,2})([.!]?)$")
    private val signoffLinePattern = Regex("(?i)^(Thanks|Best|Regards),$")
    private val abbreviationEndPattern = Regex("(?i)(?:Mr|Mrs|Ms|Dr|Prof|St|vs|etc|e\\.g|i\\.e)\\.$")
    private val initialsEndPattern = Regex("(?:[A-Za-z]\\.){2,}$")
    private val finalWordStopPattern = Regex("[A-Za-z]\\.$")
    private val multipleStopsPattern = Regex("[.!?].*[.!?]")
    private val sentenceEndPattern = Regex("[.!?](?=\\s|$)")
    private val lowercaseStartPattern = Regex("^([^\\p{L}]*)([a-z])")

    fun format(request: Request): Result = process(request)

    fun process(request: Request): Result {
        // C9 (Round 15): a take that is entirely a bracketed non-speech
        // caption artifact ("[ Silence ]", F-07) is empty at the
        // formatting layer — it flows through every guard below as an
        // empty take, so it is never delivered, saved or counted. The
        // filter is whole-take only (C10); real dictation is untouched.
        val raw = NonSpeechArtifacts.effectiveText(request.raw)
        val field = request.field
        if (field.kind in hardBlocked) return Result(raw, Disposition.BLOCKED, "")
        if (!field.targetUnchanged) return Result(raw, Disposition.REVIEW_ONLY, "The field changed. Your words are in Pellin to review.")
        if ((field.kind == "single_line" || !field.safeMultiline) && hasLineBreak(raw)) {
            return Result(raw, Disposition.REVIEW_ONLY, "This field needs one line. Review your words.")
        }
        if (field.kind in fullyLiteralFields || request.context == "leave_alone") {
            return Result(raw, Disposition.INSERT, "")
        }
        if (field.kind in vocabularyOnlyFields) {
            val replaced = applyVocabulary(raw, request.vocabulary)
            if ((field.kind == "single_line" || !field.safeMultiline) && hasLineBreak(replaced)) {
                return Result(replaced, Disposition.REVIEW_ONLY, "This field needs one line. Review your words.")
            }
            return Result(replaced, Disposition.INSERT, summary(raw, replaced))
        }

        // SEED-2: one gate for every English-only stage below, decided by
        // the same predicate the legacy pipeline branch uses
        // (languageIsEnglish, in FormattingPipeline.kt). Vocabulary
        // replacement above the gate, and the field guards above that,
        // run in every language.
        val englishOnly = languageIsEnglish(request.settings.language)
        val terms = request.settings.vocabulary + request.vocabulary.map { it.term } + request.protectedNames
        var text = applyVocabulary(raw, request.vocabulary)
        var explicitFinalStop = false
        if (request.settings.legacyCleanup && englishOnly) {
            val literals = FormattingProtection.protect(text, terms)
            val cleaned = literals.restore(PromptCleanup.clean(literals.text, emptyList(), capitalizeSentences = false, style = request.settings.cleanupStyle))
            if (meaningWordsPreserved(text, cleaned)) text = cleaned
        }
        if (request.settings.formatting) {
            // Lists and self-correction live inside this block by design,
            // so gating it skips all three English-only stages the audit
            // names with commands: the commands themselves, list layout
            // from spoken triggers, and the ", no, I mean," correction.
            if (request.settings.commands && englishOnly) {
                val commands = applyCommands(text, field.safeMultiline, terms)
                text = commands.text
                explicitFinalStop = commands.explicitFinalStop
                text = applyLists(text, request.context, field.safeMultiline, terms)
                if (request.context != "unknown") text = applySelfCorrection(text, terms)
            }
            // NumberFormatter is an English number parser; it has no
            // switch of its own, so the gate is this call site.
            if (englishOnly) text = NumberFormatter.format(text, terms, request.settings.numberConversion)
            // Deliberately not gated (SEED-2): the findings-r2 §A gate
            // list is cleanup / commands (+lists, self-correction) /
            // NumberFormatter. Spoken-address conversion, email layout,
            // and the spacing / capitalization / caret-join block below
            // are not on it — they stay on for every language, exactly
            // as the audit's "still run" set prescribes.
            if (request.context != "unknown") text = formatAddresses(text, terms)
            text = formatEmailLayout(text, request.context)

            val protected = FormattingProtection.protect(text, terms, protectNumbers = true)
            var arranged = spacing(protected.text)
            if (request.context != "unknown") arranged = capitalizeStarts(arranged, sentenceStartAtCaret(request.textBefore))
            // R13: the pronoun I is capital everywhere in English prose,
            // not only at a line start ("sarah and i went" -> "and I went").
            // Runs on the protected text, so literals, quoted spans and
            // vocabulary terms (all placeholders here) are never touched.
            arranged = capitalizePronounI(arranged)
            text = protected.restore(arranged)
            text = casualStop(text, request, explicitFinalStop)
            text = joinAtCaret(text, request.textBefore, request.textAfter)
        }

        val formatted = text
        var polished = false
        if (request.settings.polish && request.settings.modelAvailable && request.context != "unknown" &&
            (request.settings.grammar || request.settings.spelling || request.settings.flow) &&
            request.polishCandidate != null && (request.polishElapsedMs ?: Long.MAX_VALUE) < 4_000L &&
            acceptPolish(formatted, request.polishCandidate, request)
        ) {
            text = request.polishCandidate
            polished = true
        }

        if (!field.safeMultiline && hasLineBreak(text)) {
            return Result(text, Disposition.REVIEW_ONLY, "This field needs one line. Review your words.")
        }
        return Result(text, Disposition.INSERT, if (polished) "Polished words" else summary(raw, text))
    }

    /** Rejects moved, added, removed or duplicated meaning-bearing words. */
    fun meaningWordsPreserved(before: String, after: String): Boolean {
        data class Token(val word: String, val meaning: Boolean)
        fun tokens(text: String): List<Token> = semanticTokens(text).map { Token(it, isMeaningWord(it)) }
        val left = tokens(before)
        val right = tokens(after)
        val leftCounts = left.filterNot { it.meaning }.groupingBy { it.word }.eachCount()
        val rightCounts = right.filterNot { it.meaning }.groupingBy { it.word }.eachCount()
        val commonCounts = leftCounts.mapValues { (word, count) -> minOf(count, rightCounts[word] ?: 0) }

        fun signatures(value: List<Token>): List<Pair<String, Set<Pair<String, Int>>>> {
            val seen = mutableMapOf<String, Int>()
            val retained = linkedSetOf<Pair<String, Int>>()
            val result = mutableListOf<Pair<String, Set<Pair<String, Int>>>>()
            for (token in value) {
                if (token.meaning) {
                    result += token.word to retained.toSet()
                } else {
                    val occurrence = (seen[token.word] ?: 0) + 1
                    seen[token.word] = occurrence
                    if (occurrence <= (commonCounts[token.word] ?: 0)) retained += token.word to occurrence
                }
            }
            return result
        }
        return signatures(left) == signatures(right)
    }

    private fun semanticTokens(text: String): List<String> = wordToken.findAll(text).map {
        it.value.lowercase(Locale.ROOT).replace('\u2019', '\'')
    }.toList()

    private fun normalizeMeaning(word: String): String = word.lowercase(Locale.ROOT).replace('\u2019', '\'')
    private fun isMeaningWord(word: String): Boolean {
        val normalized = normalizeMeaning(word)
        return normalized in meaningWords || normalized.endsWith("n't")
    }

    private fun applyCommands(input: String, safeMultiline: Boolean, terms: Collection<String>): CommandResult {
        if (!commandPattern.containsMatchIn(input)) return CommandResult(input, false)
        val protected = FormattingProtection.protect(input, terms)
        val source = protected.text
        val out = StringBuilder()
        var cursor = 0
        var previousCommandEnd = -1
        var explicitFinalStop = false
        for (match in commandPattern.findAll(source)) {
            val name = match.value.lowercase(Locale.ROOT)
            if (!safeMultiline && name in setOf("new line", "new paragraph", "delete last line")) continue
            val before = source.substring(0, match.range.first).trimEnd(' ', '\t')
            val after = source.substring(match.range.last + 1).trimStart(' ', '\t')
            // D-077 ordinary use: "delete last word of the document" names a
            // thing, it does not edit the take (mirrors SpokenCommands).
            if (name.startsWith("delete last") && deleteCommandOrdinaryAfter.containsMatchIn(after)) continue
            // R3-02 ordinary use: "scratch that idea" names a thing, it
            // does not edit the take (mirrors SpokenCommands).
            if (name == "scratch that" && scratchThatOrdinaryAfter.containsMatchIn(after)) continue
            val left = before.lastOrNull()
            val followsCommand = previousCommandEnd >= 0 &&
                source.substring(previousCommandEnd, match.range.first).all { it == ' ' || it == '\t' }
            val leftBoundary = left != null && left in ".,;:?!\r\n\u2028\u2029"
            val rightBoundary = after.isEmpty() || after.first() in ".,;:?!\r\n\u2028\u2029" ||
                commandPattern.find(after)?.range?.first == 0
            // A delete command at the very end of the take fires without a
            // preceding punctuation boundary, exactly as the legacy
            // pipeline's trailing commands already do ("Wrong segment
            // scratch that" needs no full stop before it either).
            val deleteAtEnd = name.startsWith("delete last") && after.isEmpty()
            if (!leftBoundary && !followsCommand && !deleteAtEnd && (before.isNotEmpty() || !rightBoundary)) continue

            val start = when {
                followsCommand -> previousCommandEnd
                leftBoundary -> if (left!! in "\r\n\u2028\u2029") before.length else before.length - 1
                else -> before.length
            }
            var end = match.range.last + 1
            if (end < source.length && source[end] in ".,;:?!") end++
            out.append(source, cursor, maxOf(start, cursor))
            val preserveLeftStop = name in setOf("new line", "new paragraph") && leftBoundary &&
                !followsCommand && left != null && left in ".?!"
            if (preserveLeftStop) out.append(left)
            when (name) {
                "new line" -> out.append('\n')
                "new paragraph" -> out.append("\n\n")
                "scratch that" -> scratchPreviousClause(out)
                "delete last sentence" -> deleteLastSentence(out)
                "delete last word" -> deleteLastWord(out)
                "delete last line" -> deleteLastLine(out)
                "question mark" -> out.append('?')
                "exclamation mark" -> out.append('!')
                "period", "full stop" -> out.append('.')
                "comma" -> out.append(',')
                "colon" -> out.append(':')
                "semicolon" -> out.append(';')
                "ellipsis" -> out.append("...")
            }
            cursor = end
            previousCommandEnd = end
            if (name in setOf("period", "full stop")) explicitFinalStop = true
        }
        out.append(source.substring(cursor))
        val normalized = out.toString().replace(excessiveNewlines, "\n\n")
        return CommandResult(protected.restore(normalized), explicitFinalStop)
    }

    private fun scratchPreviousClause(out: StringBuilder) {
        val current = out.toString().trimEnd()
        val boundary = current.indexOfLast { it in ".!?\n" }
        // R3-01: never delete a clause holding a protected literal (a
        // code span, a URL, a quoted span) — the same refusal
        // deleteLastSentence and deleteLastLine already make.
        if (protectionPlaceholder.containsMatchIn(current.substring(boundary + 1))) return
        out.setLength(boundary + 1)
        trimHorizontal(out)
    }

    /**
     * D-077 "delete last sentence": the scratch-that boundary deletion,
     * with one extra refusal — a clause holding a protected literal (a
     * code span, a URL, a quoted span) is never deleted, mirroring the
     * legacy pipeline's protected-literal refusal.
     */
    private fun deleteLastSentence(out: StringBuilder) {
        val current = out.toString().trimEnd()
        val boundary = current.indexOfLast { it in ".!?\n" }
        if (protectionPlaceholder.containsMatchIn(current.substring(boundary + 1))) return
        scratchPreviousClause(out)
    }

    /** D-077 "delete last word": the final word token and the space before it. */
    private fun deleteLastWord(out: StringBuilder) {
        val text = out.toString()
        val placeholders = protectionPlaceholder.findAll(text).map { it.range }.toList()
        val token = deleteWordToken.findAll(text).lastOrNull { candidate ->
            placeholders.none { it.first <= candidate.range.last && candidate.range.first <= it.last }
        } ?: return
        var start = token.range.first
        while (start > 0 && (text[start - 1] == ' ' || text[start - 1] == '\t')) start--
        val rebuilt = text.substring(0, start) + text.substring(token.range.last + 1)
        out.setLength(0)
        out.append(rebuilt)
    }

    /** D-077 "delete last line": everything after the last line break, which stays. */
    private fun deleteLastLine(out: StringBuilder) {
        val current = out.toString()
        val boundary = current.lastIndexOf('\n')
        val segment = if (boundary >= 0) current.substring(boundary + 1) else current
        if (protectionPlaceholder.containsMatchIn(segment)) return
        out.setLength(boundary + 1)
    }

    private fun applyLists(input: String, context: String, safeMultiline: Boolean, terms: Collection<String>): String {
        if (!safeMultiline || context !in setOf("ai_prompt", "email", "chat", "notes") || !listTrigger.containsMatchIn(input)) return input
        val protected = FormattingProtection.protect(input, terms)
        var text = applyBulletList(protected.text, context)
        text = applyNumberedList(text)
        if (context in setOf("ai_prompt", "email", "notes")) text = applyEnumeration(text)
        return protected.restore(text)
    }

    private fun applyBulletList(input: String, context: String): String {
        val opener = bulletOpenerPattern.find(input) ?: return input
        val tail = opener.groupValues[2]
        val markers = bulletMarkerPattern.findAll(tail).toList()
        if (markers.isEmpty()) return input
        val items = mutableListOf<String>()
        var start = 0
        for (m in markers) {
            var item = tail.substring(start, m.range.first).trim().trimEnd(',', ';')
            if (m.groupValues[1] == "." && !item.endsWith('.')) item += "."
            items += item
            start = m.range.last + 1
        }
        items += tail.substring(start).trim().trimEnd(',', ';')
        if (items.size < 2 || items.any { it.isBlank() }) return input
        val markerText = if (context == "ai_prompt") "-" else "\u2022"
        val lead = opener.groupValues[1]
        val prefix = input.substring(0, opener.range.first) + when (lead) { ":" -> ":\n"; "\n" -> "\n"; else -> "" }
        return prefix + items.joinToString("\n") { "$markerText ${capitalizeFirst(it)}" }
    }

    private fun applyNumberedList(input: String): String {
        val opener = numberedOpenerPattern.find(input) ?: return input
        val tail = opener.groupValues[2]
        val markers = numberedMarkerPattern.findAll(tail).toList()
        if (markers.isEmpty()) return input
        val items = mutableListOf<String>()
        val numbers = mutableListOf(1)
        var start = 0
        for (m in markers) {
            var item = tail.substring(start, m.range.first).trim().trimEnd(',', ';')
            if (m.groupValues[1] == "." && !item.endsWith('.')) item += "."
            items += item
            numbers += (smallCardinal(m.groupValues[2]) ?: return input)
            start = m.range.last + 1
        }
        items += tail.substring(start).trim().trimEnd(',', ';')
        if (items.any { it.isBlank() } || numbers != (1..numbers.size).toList()) return input
        val lead = opener.groupValues[1]
        val prefix = input.substring(0, opener.range.first) + when (lead) { ":" -> ":\n"; "\n" -> "\n"; else -> "" }
        return prefix + items.mapIndexed { index, item -> "${index + 1}. ${capitalizeFirst(item)}" }.joinToString("\n")
    }

    private fun applyEnumeration(input: String): String {
        val match = enumerationPattern.matchEntire(input) ?: return input
        val body = match.groupValues[2]
        val markers = enumerationMarkerPattern.findAll(body).toList()
        if (markers.size !in 3..5 || markers.first().range.first != 0) return input
        if (markers.map { it.groupValues[1].lowercase(Locale.ROOT) } != listOf("first", "second", "third", "fourth", "fifth").take(markers.size)) return input
        val items = markers.indices.map { index ->
            val start = markers[index].range.last + 1
            val end = if (index + 1 < markers.size) markers[index + 1].range.first else body.length
            body.substring(start, end).trim().trimEnd(';')
        }
        val actions = setOf("buy", "call", "check", "compare", "draft", "open", "pack", "review", "send", "write")
        if (items.any { it.split(whitespaceSplit).let { words -> words.size < 2 || words.first().lowercase(Locale.ROOT) !in actions } }) return input
        return match.groupValues[1] + "\n" + items.mapIndexed { i, item -> "${i + 1}. ${capitalizeFirst(item)}" }.joinToString("\n")
    }

    private fun applySelfCorrection(input: String, terms: Collection<String>): String {
        if (!correctionTrigger.containsMatchIn(input)) return input
        val protected = FormattingProtection.protect(input, terms)
        val small = "(?:zero|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty(?:[- ](?:one|two|three|four|five|six|seven|eight|nine))?|thirty(?:[- ](?:one|two|three|four|five|six|seven|eight|nine))?|forty(?:[- ](?:one|two|three|four|five|six|seven|eight|nine))?|fifty(?:[- ](?:one|two|three|four|five|six|seven|eight|nine))?|\\d{1,2})"
        val meridiem = "(?:a\\.?m\\.?|p\\.?m\\.?)"
        val pattern = Regex("(?i)\\bat ($small)(?:\\s+($meridiem))?, (?:no|I mean), ($small)(?:\\s+($meridiem))?\\b")
        val matches = pattern.findAll(protected.text).toList()
        if (matches.size != 1) return input
        val match = matches.single()
        if (Regex("(?i),\\s*(?:no|I mean),").containsMatchIn(protected.text.substring(match.range.last + 1))) return input
        if (normalizeMeridiem(match.groupValues[2]) != normalizeMeridiem(match.groupValues[4])) return input
        val replacement = "at ${match.groupValues[3]}" + if (match.groupValues[4].isBlank()) "" else " ${match.groupValues[4]}"
        return protected.restore(protected.text.replaceRange(match.range, replacement))
    }

    private fun normalizeMeridiem(value: String): String = value.lowercase(Locale.ROOT).replace(".", "")

    private fun formatAddresses(input: String, terms: Collection<String>): String {
        if (!addressTrigger.containsMatchIn(input)) return input
        val protected = FormattingProtection.protect(input, terms)
        val converted = addressCuePattern.replace(protected.text) { m ->
            val payload = m.groupValues[4].trim()
            val email = m.groupValues[2].equals("email address", true)
            val valid = if (email) validEmailWordsPattern.matches(payload) else validWebWordsPattern.matches(payload)
            if (!valid) m.value else {
                val value = payload.replace(spokenAtPattern, "@").replace(spokenDotPattern, ".")
                    .replace(spokenDashPattern, "-").replace(spokenUnderscorePattern, "_")
                    .replace(spokenSlashPattern, "/")
                m.groupValues[1] + m.groupValues[2] + m.groupValues[3] + value + m.groupValues[5]
            }
        }
        return protected.restore(converted)
    }

    private fun formatEmailLayout(input: String, context: String): String {
        if (context != "email") return input
        var text = emailGreetingPattern.replace(input) {
            "${it.groupValues[1]} ${it.groupValues[2]},\n\n"
        }
        text = emailClosingPattern.replace(text) { m ->
            "${m.groupValues[1]}\n\n${m.groupValues[2]},\n${m.groupValues[3]}${m.groupValues[4]}"
        }
        return text
    }

    private fun spacing(input: String): String {
        var text = input.replace(spaceBeforePunctuation, "$1")
            .replace(missingSpaceAfterPunctuation, "$1 ")
            .replace(missingSpaceAfterPeriod, ". ")
        text = text.replace(repeatedHorizontalSpace, " ").replace(spaceAroundNewline, "\n").trim(' ', '\t')
        return text
    }

    // R13: a lowercase "i" not glued to a letter on its left and not
    // followed by a letter: the pronoun, its contractions (i'm, i've, i'll,
    // i'd — the apostrophe is not a letter, so one pattern covers them),
    // and a lone roman-numeral I, which is also capital. A following letter
    // (initialisms in the making, "in", "it") excludes the match.
    private val pronounIPattern = Regex("(?<![\\p{L}'])i(?![\\p{L}])")
    private fun capitalizePronounI(input: String): String = input.replace(pronounIPattern, "I")

    private fun capitalizeStarts(input: String, firstIsSentenceStart: Boolean): String {
        val lines = input.split('\n').toMutableList()
        for (index in lines.indices) {
            val match = lineStartWord.find(lines[index]) ?: continue
            val word = match.groupValues[2]
            val replacement = when {
                index > 0 && signoffLinePattern.matches(lines[index - 1]) -> word
                index > 0 || firstIsSentenceStart -> word.replaceFirstChar { it.uppercase(Locale.ROOT) }
                word.lowercase(Locale.ROOT) in ordinaryMidSentenceStarters -> word.lowercase(Locale.ROOT)
                else -> word
            }
            lines[index] = lines[index].replaceRange(match.groups[2]!!.range, replacement)
        }
        return lines.joinToString("\n")
    }

    private fun sentenceStartAtCaret(before: String?): Boolean {
        if (before == null || before.isEmpty()) return true
        val trimmed = before.trimEnd(' ', '\t')
        if (trimmed.isEmpty() || trimmed.endsWith("\n") || trimmed.endsWith("\r")) return true
        if (trimmed.endsWith("...") || abbreviationEndPattern.containsMatchIn(trimmed) || initialsEndPattern.containsMatchIn(trimmed)) return false
        return trimmed.last() in ".?!"
    }

    private fun joinAtCaret(input: String, before: String?, after: String?): String {
        var text = input
        if (!before.isNullOrEmpty() && !before.last().isWhitespace() && text.firstOrNull()?.isWhitespace() != true &&
            (before.last().isLetterOrDigit() || before.last() in ",.?!")) text = " $text"
        if (!after.isNullOrEmpty() && !after.first().isWhitespace() && text.lastOrNull()?.isLetterOrDigit() == true && after.first().isLetterOrDigit()) text += " "
        return text
    }

    private val singleInitialEndPattern = Regex("(?:^|[ \\t])[A-Za-z]\\.$")

    private fun casualStop(input: String, request: Request, explicitFinalStop: Boolean): String {
        if (request.context != "chat" || !request.settings.wholeMessage || explicitFinalStop ||
            !request.textBefore.isNullOrEmpty() || !request.textAfter.isNullOrEmpty()) return input
        if ('\n' in input || input.split(whitespaceSplit).size !in 1..8) return input
        if (!finalWordStopPattern.containsMatchIn(input) || multipleStopsPattern.containsMatchIn(input)) return input
        if (abbreviationEndPattern.containsMatchIn(input) || initialsEndPattern.containsMatchIn(input)) return input
        if (singleInitialEndPattern.containsMatchIn(input)) return input
        if (casualLiteralPattern.containsMatchIn(input) || pairedSingleQuotePattern.containsMatchIn(input) || leadingBulletPattern.containsMatchIn(input)) return input
        val terms = request.settings.vocabulary + request.vocabulary.map { it.term } + request.protectedNames
        if (terms.isNotEmpty() && !FormattingProtection.protect(input, terms).text.endsWith('.')) return input
        return input.dropLast(1)
    }

    private fun acceptPolish(base: String, candidate: String, request: Request): Boolean {
        if (candidate == base || !meaningWordsPreserved(base, candidate)) return false
        if (protectedSignature(base, request) != protectedSignature(candidate, request)) return false
        if (sentenceCount(base) != sentenceCount(candidate)) return false
        val edits = allowedEdits(base, candidate, request.protectedNames)
        return edits.isNotEmpty() && edits.all { kind -> when (kind) {
            "grammar" -> request.settings.grammar
            "spelling" -> request.settings.spelling
            "flow" -> request.settings.flow
            else -> false
        } }
    }

    private fun protectedSignature(text: String, request: Request): List<String> {
        val patterns = mutableListOf(
            Regex("(?<![\\p{L}\\p{N}_])[-+]?\\d+(?:[,:./-]\\d+)*(?![\\p{L}\\p{N}_])"),
        )
        patterns += (request.settings.vocabulary + request.protectedNames).filter { it.isNotBlank() }.map {
            val flexible = it.trim().split(Regex("\\s+")).joinToString("\\s+") { word -> Regex.escape(word) }
            Regex("(?<![\\p{L}\\p{N}_])$flexible(?![\\p{L}\\p{N}_])", RegexOption.IGNORE_CASE)
        }
        data class Found(val start: Int, val value: String)
        val literals = FormattingProtection.literalRanges(text).map { Found(it.first, text.substring(it)) }
        return (literals + patterns.flatMap { regex -> regex.findAll(text).map { Found(it.range.first, it.value) }.toList() })
            .distinctBy { it.start to it.value }.sortedBy { it.start }.map { it.value }
    }

    private fun sentenceCount(text: String): Int = sentenceEndPattern.findAll(text).count()

    private fun allowedEdits(base: String, candidate: String, names: List<String>): List<String> {
        val a = base.split(whitespaceSplit); val b = candidate.split(whitespaceSplit)
        if (a.size == b.size) {
            val edits = mutableListOf<String>()
            for (i in a.indices) {
                if (a[i] == b[i]) continue
                val source = a[i].trimEnd(',', '.', ';', ':', '!', '?')
                val target = b[i].trimEnd(',', '.', ';', ':', '!', '?')
                if (a[i].drop(source.length) != b[i].drop(target.length)) return emptyList()
                val subject = a.getOrNull(i - 1)?.trimEnd(',', '.', ';', ':', '!', '?')
                when {
                    source.equals("have", true) && target.equals("has", true) &&
                        (subject?.lowercase(Locale.ROOT) in setOf("she", "he", "it") || subjectIsProtectedName(a, i, names)) -> edits += "grammar"
                    source.equals("attachement", true) && target.equals("attachment", true) -> edits += "spelling"
                    else -> return emptyList()
                }
            }
            return edits
        }
        if (a.size == b.size + 1 && base.startsWith("I think ", true)) {
            val index = a.indices.firstOrNull { a[it].equals("that", true) && a.take(it) + a.drop(it + 1) == b }
            if (index != null && candidate == (a.take(index) + a.drop(index + 1)).joinToString(" ")) return listOf("flow")
        }
        return emptyList()
    }

    private fun subjectIsProtectedName(tokens: List<String>, verbIndex: Int, names: List<String>): Boolean = names.any { name ->
        val parts = name.split(whitespaceSplit).filter { it.isNotEmpty() }
        parts.isNotEmpty() && verbIndex >= parts.size && tokens.subList(verbIndex - parts.size, verbIndex).map {
            it.trimEnd(',', '.', ';', ':', '!', '?')
        } == parts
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

    private fun applyVocabulary(text: String, entries: List<Vocabulary>): String {
        // R13 (RSI): blank aliases are dropped — a zero-length alias matches
        // everywhere and advances the scan by zero, an infinite loop.
        val rules = entries.flatMap { entry -> entry.aliases.map { it to entry.term } }
            .filter { it.first.isNotBlank() }.sortedByDescending { it.first.length }
        if (rules.isEmpty()) return text
        val protected = FormattingProtection.protect(text)
        val source = protected.text
        val out = StringBuilder()
        var index = 0
        fun word(codePoint: Int): Boolean = Character.isLetterOrDigit(codePoint) || codePoint == '_'.code || when (Character.getType(codePoint)) {
            Character.NON_SPACING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt() -> true
            else -> false
        }
        while (index < source.length) {
            var matchedEnd = -1
            val rule = rules.firstOrNull { (alias, _) ->
                val end = aliasEnd(source, index, alias)
                if (end < 0) false else {
                    val boundary = (index == 0 || !word(source.codePointBefore(index))) &&
                        (end == source.length || !word(source.codePointAt(end)))
                    if (boundary) matchedEnd = end
                    boundary
                }
            }
            if (rule == null) { out.append(source[index]); index++; continue }
            val heard = source.substring(index, matchedEnd)
            val canonical = rule.second
            val mixed = canonical.any(Char::isUpperCase) && canonical.drop(1).any(Char::isUpperCase)
            val replacement = when {
                mixed -> canonical
                heard.any(Char::isLetter) && heard.filter(Char::isLetter).all(Char::isUpperCase) -> canonical.uppercase(Locale.ROOT)
                heard.firstOrNull()?.isUpperCase() == true -> canonical.replaceFirstChar { it.titlecase(Locale.ROOT) }
                else -> canonical
            }
            out.append(replacement)
            index = matchedEnd
        }
        return protected.restore(out.toString())
    }

    private fun capitalizeFirst(value: String): String {
        val match = lowercaseStartPattern.find(value) ?: return value
        return value.replaceRange(match.groups[2]!!.range, match.groupValues[2].uppercase(Locale.ROOT))
    }
    private fun smallCardinal(value: String): Int? = mapOf("one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10)[value.lowercase(Locale.ROOT)]
    private fun hasLineBreak(value: String): Boolean = value.any { it == '\r' || it == '\n' || it == '\u2028' || it == '\u2029' }
    private fun trimHorizontal(value: StringBuilder) {
        while (value.isNotEmpty() && (value.last() == ' ' || value.last() == '\t')) value.setLength(value.length - 1)
    }
    private fun summary(before: String, after: String): String = when {
        before == after -> ""
        before.count { it == '\n' } < after.count { it == '\n' } ->
            if (outputListMarker.containsMatchIn(after)) "List layout" else "Line breaks"
        before.replace(whitespaceCollapse, " ").trim() == after.replace(whitespaceCollapse, " ").trim() -> "Spacing"
        else -> "Text formatted"
    }
}

/** Reversible masking so literals and approved spellings stay byte-exact through each stage. */
internal class FormattingProtection private constructor(var text: String, private val values: MutableList<String>) {
    fun claim(value: String): String { values += value; return "\uE100${values.lastIndex}\uE101" }
    fun protect(regex: Regex) { text = regex.replace(text) { claim(it.value) } }
    fun restore(value: String = text): String {
        var restored = value
        repeat(values.size + 1) {
            val next = placeholderPattern.replace(restored) { values.getOrNull(it.groupValues[1].toInt()) ?: it.value }
            if (next == restored) return restored
            restored = next
        }
        return restored
    }

    companion object {
        private val placeholderPattern = Regex("\uE100(\\d+)\uE101")
        private val basePatterns = listOf(
            Regex("```[\\s\\S]*?(?:```|$)|`[^`\\r\\n]*(?:`|(?=\\r?\\n)|$)"),
            Regex("(?i)(?:[a-z][a-z0-9+.-]*://|www\\.|mailto:)[^\\s<>]+"),
            Regex("(?i)(?<![\\p{L}\\p{N}._%+-])[\\p{L}\\p{N}._%+-]+@[\\p{L}\\p{N}.-]+\\.[A-Za-z]{2,}"),
            Regex("(?i)\\b[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*\\.[A-Za-z]{2,}(?:/[^\\s]*)?"),
            Regex("(?i)\\b[A-Z]:\\\\[^\\s]+"),
        )
        private val stylingPattern = Regex("\\b(?:[A-Za-z]\\.){2,}|(?i:\\b(?:Mr|Mrs|Ms|Dr|Prof|St|vs|etc|e\\.g|i\\.e)\\.)|\\.\\.\\.")
        private val numericPattern = Regex("(?<![\\p{L}\\p{N}_])[-+]?\\d+(?:[,:./-]\\d+)*(?:\\s*(?:am|pm|%|\u00B0[CF]))?(?![\\p{L}\\p{N}_])", RegexOption.IGNORE_CASE)
        private fun isWordCharacter(value: Char): Boolean = value.isLetterOrDigit() || value == '_'
        private fun quoteRanges(text: String, literals: List<IntRange>): List<IntRange> {
            val ranges = mutableListOf<IntRange>()
            var index = 0
            while (index < text.length) {
                val literal = literals.firstOrNull { index in it }
                if (literal != null) {
                    index = literal.last + 1
                    continue
                }
                val opener = text[index]
                val doubleQuote = opener == '"' || opener == '\u201c' || opener == '\u201d'
                val singleQuote = (opener == '\'' || opener == '\u2018') &&
                    (index == 0 || !isWordCharacter(text[index - 1]))
                if (!doubleQuote && !singleQuote) {
                    index++
                    continue
                }
                var closing = index + 1
                while (closing < text.length) {
                    val candidate = text[closing]
                    val closes = when {
                        opener == '\u201c' -> candidate == '\u201d'
                        doubleQuote -> candidate == opener
                        opener == '\u2018' -> candidate == '\u2019' &&
                            (closing + 1 == text.length || !isWordCharacter(text[closing + 1]))
                        else -> candidate == '\'' &&
                            (closing + 1 == text.length || !isWordCharacter(text[closing + 1]))
                    }
                    if (closes) break
                    closing++
                }
                val end = if (closing < text.length) closing else text.lastIndex
                ranges += index..end
                index = end + 1
            }
            return ranges
        }
        private fun mergedRanges(ranges: List<IntRange>): List<IntRange> {
            val merged = mutableListOf<IntRange>()
            for (range in ranges.sortedBy { it.first }) {
                if (range.isEmpty()) continue
                val previous = merged.lastOrNull()
                if (previous != null && range.first <= previous.last) {
                    merged[merged.lastIndex] = previous.first..maxOf(previous.last, range.last)
                } else {
                    merged += range
                }
            }
            return merged
        }
        private fun protectBaseAndQuotes(result: FormattingProtection) {
            val original = result.text
            literalRanges(original).asReversed().forEach { range ->
                val value = result.text.substring(range)
                result.text = result.text.replaceRange(range, result.claim(value))
            }
        }
        private fun flexiblePhrasePattern(value: String): String = value.trim().split(Regex("\\s+"))
            .joinToString("\\s+") { Regex.escape(it) }
        private fun needsBaseProtection(text: String): Boolean {
            if (text.any { it == '`' || it == '"' || it == '\'' || it in "\u2018\u2019\u201c\u201d" } ||
                '@' in text || '\\' in text || '/' in text || text.contains("://") ||
                text.contains("www.", ignoreCase = true) || text.contains("mailto:", ignoreCase = true)
            ) return true
            return text.indices.any { index ->
                text[index] == '.' && index > 0 && index + 1 < text.length &&
                    text[index - 1].isLetterOrDigit() && text[index + 1].isLetterOrDigit()
            }
        }
        internal fun literalRanges(text: String): List<IntRange> {
            if (!needsBaseProtection(text)) return emptyList()
            val literals = basePatterns.flatMap { regex -> regex.findAll(text).map { it.range }.toList() }
            return mergedRanges(literals + quoteRanges(text, literals))
        }
        fun protect(
            text: String,
            terms: Collection<String> = emptyList(),
            protectNumbers: Boolean = false,
            protectStyling: Boolean = true,
        ): FormattingProtection {
            val result = FormattingProtection(text, mutableListOf())
            if (needsBaseProtection(text)) {
                protectBaseAndQuotes(result)
            }
            if (protectStyling) result.protect(stylingPattern)
            if (protectNumbers) result.protect(numericPattern)
            terms.filter { it.isNotBlank() }.distinct().sortedByDescending { it.length }.forEach { term ->
                result.protect(Regex("(?<![\\p{L}\\p{N}_\uE100\uE101])${flexiblePhrasePattern(term)}(?![\\p{L}\\p{N}_\uE100\uE101])", RegexOption.IGNORE_CASE))
            }
            return result
        }
    }
}
