package com.flowdictation.android

import java.util.Locale

/**
 * Pipeline switches, read from Prefs. See [FormattingMigration] for how older installations map.
 *
 * SEED-2: [language] is the take's resolved language — the value
 * [LanguagePolicy.resolve] produces for the active model from the stored
 * dictation-language selection (wired in [Prefs.pipelineSettings]). It
 * defaults to English, so every call site and test that never sets it
 * keeps today's behaviour byte-for-byte. It is the resolved value, not
 * the raw stored selection: [LanguagePolicy.resolve] clamps a stored
 * code the active model does not support to that model's own language.
 * The one resolved value that is not a language is [LanguagePolicy.AUTO]
 * (stored Auto on a multilingual model); it reaches the gate unresolved
 * — no detected language is substituted — and is not English, so the
 * English-only stages fail safe for Auto takes (see [languageIsEnglish]).
 */
data class PipelineSettings(
    val formatting: Boolean = true,
    val commands: Boolean = true,
    val cleanup: Boolean = false,
    val language: String = "en",
    // SEED-8: the person's review-before-insert choice for automatic
    // typing (Prefs.reviewBeforeInsert). False — the default, and the
    // value every call site that never sets it gets — keeps today's
    // behaviour byte-for-byte: a clean take inserts. True routes a clean
    // take to the review surface instead (see [ReviewBeforeInsertPolicy],
    // applied at the delivery seam in [FormattingPipeline.run] and in
    // AutoInputDelivery.deliverFormatted).
    val reviewBeforeInsert: Boolean = false,
    // SEED-9: the person's manual-only clipboard fallback choice
    // (Prefs.manualOnlyClipboard). False — the default — keeps the
    // automatic clipboard fallback after a failed insert (I-082). True
    // means a failed insert never writes the clipboard; the words wait
    // in Pellin until the person taps Copy. The flag is carried here so
    // the one settings value the delivery seam already receives holds
    // both delivery options; it is consumed in AutoInputDelivery, not
    // by the formatting stages.
    val manualOnlyClipboard: Boolean = false,
    /**
     * SEED-6: the cleanup preset. Its default is derived from
     * [cleanup] by the legacy mapping (on = STANDARD, off = OFF), so
     * every existing caller — which sets only the boolean, or nothing
     * — reproduces today's behaviour byte-for-byte. Callers that know
     * about presets (Prefs, via [FormattingMigration]) pass the preset
     * explicitly and keep [cleanup] consistent with it; the pipeline
     * consults [effectiveCleanupStyle], never the raw pair.
     */
    val cleanupStyle: CleanupStyle = CleanupStyle.fromLegacy(cleanup),
    /**
     * The number-word conversion strength for a take. There is no
     * legacy value to migrate — the stored key is new with this
     * field — and the default is the fidelity fix's
     * [NumberConversion.RESTRICTED]: the context-blind conversion the
     * desktop formatter was convicted of ("not one long one" ->
     * "not 1 long 1") is what the fix turns off. [Prefs] passes the
     * person's stored choice through [FormattingMigration]; every
     * other caller gets RESTRICTED.
     */
    val numberConversion: NumberConversion = NumberConversion.RESTRICTED,
) {
    /** True when the English-only pipeline stages may run for this take (SEED-2). */
    val isEnglish: Boolean get() = languageIsEnglish(language)

    /**
     * SEED-6: the one preset the pipeline obeys. An explicitly set
     * preset wins; a settings value whose preset is still the derived
     * OFF but whose boolean was switched on (a `copy(cleanup = true)`
     * on a default instance) reads as STANDARD — the boolean's legacy
     * meaning — so no construction path can silently lose cleanup.
     */
    val effectiveCleanupStyle: CleanupStyle
        get() = when {
            cleanupStyle != CleanupStyle.OFF -> cleanupStyle
            cleanup -> CleanupStyle.STANDARD
            else -> CleanupStyle.OFF
        }
}

/**
 * SEED-2 language gate predicate, shared by [FormattingPipeline] and
 * [FormattingEngine] so the two can never disagree about a take.
 *
 * English is the primary subtag "en" ("en", "EN", "en-US", "en_GB" all
 * count), matching how [LanguagePolicy] hands resolved codes around.
 * A blank value reads as English: it means "unset", and unset has always
 * meant the English pipeline. Anything else — another language, or
 * "auto" left unresolved because no detected language was substituted —
 * is non-English, so the English-only stages fail safe (skipped) rather
 * than silently running English rules over text that may not be English.
 */
internal fun languageIsEnglish(language: String): Boolean {
    val primary = language.trim().lowercase(Locale.ROOT).substringBefore('-').substringBefore('_')
    return primary.isEmpty() || primary == "en"
}

/**
 * Where the words go. Null means the app's own editor, which is a safe multi-line notes surface.
 * Caret text is bounded, is never captured for a blocked field, and is used only to choose
 * joining spaces and the first letter's case.
 */
data class Destination(
    val packageName: String,
    val field: FieldClassification,
    val style: WritingStyle,
    val textBefore: String? = null,
    val textAfter: String? = null,
    val targetUnchanged: Boolean = true,
) {
    /**
     * A short chat message is one whole message only when the field was verifiably empty around
     * the caret. Unreadable caret text (null) never counts as empty.
     */
    val wholeMessage: Boolean get() = textBefore == "" && textAfter == ""
}

/** What the pipeline decided. [text] is the review text even when it is not inserted. */
data class FormattedTranscript(
    val text: String,
    val disposition: FormattingEngine.Disposition,
    val message: String,
) {
    val insert: Boolean get() = disposition == FormattingEngine.Disposition.INSERT
}

/**
 * SEED-8 — the review-before-insert decision, as one pure function at the
 * delivery seam. When the person has turned the option on, a take the
 * pipeline would insert becomes REVIEW_ONLY instead: the words land in
 * Pellin for the person to review there (there is no Insert control
 * anywhere in the app). Every other disposition is returned untouched —
 * BLOCKED stays blocked, a safety REVIEW_ONLY keeps its own message —
 * and the text never changes. When the option is off, the input is
 * returned exactly as it arrived, so delivery is byte-identical to
 * before the option existed. Applying it twice is harmless: a
 * REVIEW_ONLY result is not an INSERT, so the second pass is a no-op.
 */
internal object ReviewBeforeInsertPolicy {
    /** Said on the review surface when the option held a clean take back. */
    const val REVIEW_MESSAGE = "Review your words in Pellin."

    fun apply(
        formatted: FormattedTranscript,
        reviewBeforeInsert: Boolean,
    ): FormattedTranscript =
        if (reviewBeforeInsert && formatted.disposition == FormattingEngine.Disposition.INSERT) {
            formatted.copy(
                disposition = FormattingEngine.Disposition.REVIEW_ONLY,
                message = REVIEW_MESSAGE,
            )
        } else formatted
}

/**
 * How settings from a 2.2 installation carry into 2.3. Formatting is on unless the person turns
 * it off; nothing in 2.2 could have turned it off. The spoken-commands and cleanup choices keep
 * their stored values and their meaning: commands gate spoken structure inside the formatter,
 * cleanup becomes the formatter's guarded legacy cleanup. With Formatting off, the 2.2 pipeline
 * runs unchanged, so switching it off restores exactly the earlier behaviour.
 */
object FormattingMigration {
    fun settings(
        storedFormatting: Boolean?,
        storedCommands: Boolean?,
        storedCleanup: Boolean?,
        language: String = "en",
        // SEED-8 / SEED-9: the two delivery options ride along unchanged;
        // they are stored switches of their own (Prefs), default off, and
        // have no 2.2 meaning to migrate.
        reviewBeforeInsert: Boolean = false,
        manualOnlyClipboard: Boolean = false,
        storedCleanupStyle: CleanupStyle? = null,
        // The number conversion strength rides along unchanged; it is
        // a stored choice of its own (Prefs), default RESTRICTED, and
        // has no 2.2 meaning to migrate.
        numberConversion: NumberConversion = NumberConversion.RESTRICTED,
    ): PipelineSettings {
        // SEED-6: the preset key, once stored, governs. Before it
        // exists, the stored boolean maps by the legacy rule (on =
        // STANDARD, off = OFF) — so an existing install's pipeline
        // output is byte-identical until the person picks a preset.
        // The boolean carried alongside is derived from the preset,
        // which for the boolean-only path is exactly the old value:
        // fromLegacy(b).cleanupEnabled == b.
        val style = storedCleanupStyle ?: CleanupStyle.fromLegacy(storedCleanup ?: false)
        return PipelineSettings(
            formatting = storedFormatting ?: true,
            commands = storedCommands ?: true,
            cleanup = style.cleanupEnabled,
            // SEED-2: the resolved language rides along unchanged; it is
            // not a stored switch and has no 2.2 meaning to migrate.
            language = language,
            reviewBeforeInsert = reviewBeforeInsert,
            manualOnlyClipboard = manualOnlyClipboard,
            cleanupStyle = style,
            numberConversion = numberConversion,
        )
    }
}

/**
 * Orders the transcript work for one dictation. The caller keeps the raw transcript as Original.
 * Formatting on: the shared engine does vocabulary, guarded cleanup, commands and formatting.
 * Formatting off: the 2.2 pipeline, followed by the same field guards. Neither path puts a line
 * break into a single-line or unknown-capability field, and neither writes a blocked field.
 */
object FormattingPipeline {
    private val breaks = charArrayOf('\r', '\n', ' ', ' ')

    const val ONE_LINE_MESSAGE = "This field needs one line. Review your words."
    const val FIELD_CHANGED_MESSAGE = "The field changed. Your words are in Pellin to review."
    const val BLOCKED_MESSAGE = "This field is protected. Your words are in Pellin to review."

    fun run(
        raw: String,
        vocabulary: List<VocabularyEntry>,
        settings: PipelineSettings,
        destination: Destination?,
        snippets: List<SnippetEntry> = emptyList(),
    ): FormattedTranscript {
        val formatted = runPipeline(raw, vocabulary, settings, destination, snippets)
        // SEED-8: review-before-insert applies to automatic typing only,
        // which is the one path that runs the pipeline against a real
        // destination. A null destination is the app's own editor or a
        // voice-note document — not automatic typing — so its result is
        // returned exactly as the pipeline decided it. (The delivery
        // seam applies the same policy once more for the automatic take
        // whose destination could not be resolved; see
        // AutoInputDelivery.deliverFormatted.)
        return if (destination != null) {
            ReviewBeforeInsertPolicy.apply(formatted, settings.reviewBeforeInsert)
        } else formatted
    }

    private fun runPipeline(
        raw: String,
        vocabulary: List<VocabularyEntry>,
        settings: PipelineSettings,
        destination: Destination?,
        snippets: List<SnippetEntry> = emptyList(),
    ): FormattedTranscript {
        // SEED-2 (M2-03, SC-D4 follow-on): the language gate. Before it,
        // safety rested on an invariant — every catalog model's languages
        // were exactly ["en"] and LanguagePolicy.resolve always returned
        // "en" for the shipped catalog (ModelCatalogLanguageInvariantTest
        // still pins that for today's catalog, so behaviour today is
        // unchanged). PipelineSettings now carries the resolved language,
        // and for a non-English take the English-only stages are skipped:
        // the legacy cleanup (incl. the PromptCleanup filler rules — the
        // German-"um" hazard), spoken commands (with the lists and
        // self-correction nested inside that stage in the engine), and
        // NumberFormatter. Vocabulary replacement, the field guards
        // above and below, spacing, caret join/capitalization and snippet
        // expansion still run in every language: they are user-authored
        // rules, safety checks, or language-neutral layout. The engine
        // branch enforces the gate where its stages live (it receives
        // settings.language below); the legacy branch enforces it in
        // [legacy] by withholding the commands/cleanup switches.
        val field = destination?.field ?: FieldClassification(FieldKind.PROSE, true)
        val context = destination?.style?.id ?: WritingStyle.NOTES.id
        if (field.blocked) return FormattedTranscript(raw, FormattingEngine.Disposition.BLOCKED, BLOCKED_MESSAGE)
        if (destination != null && !destination.targetUnchanged) {
            return FormattedTranscript(raw, FormattingEngine.Disposition.REVIEW_ONLY, FIELD_CHANGED_MESSAGE)
        }
        if (!settings.formatting) return legacy(raw, vocabulary, settings, field, snippets)
        val request = FormattingEngine.Request(
            raw = raw,
            context = context,
            field = FormattingEngine.Field(field.kind.id, field.safeMultiline, true),
            settings = FormattingEngine.Settings(
                formatting = true,
                commands = settings.commands,
                // SEED-6: the boolean gate is the preset's on/off; the
                // preset itself rides along as the stage's strength.
                legacyCleanup = settings.effectiveCleanupStyle.cleanupEnabled,
                cleanupStyle = settings.effectiveCleanupStyle,
                wholeMessage = destination?.wholeMessage ?: false,
                numberConversion = settings.numberConversion,
                // SEED-2: the engine gates its English-only stages on this.
                language = settings.language,
            ),
            vocabulary = vocabulary.map { FormattingEngine.Vocabulary(it.term, it.aliases) },
            textBefore = destination?.textBefore,
            textAfter = destination?.textAfter,
        )
        val result = FormattingEngine.format(request)
        // S-4: snippets expand LAST, after the engine returns, so an
        // expansion is never executed as a command and a dictated
        // command is never swallowed into a trigger that spans it.
        val expanded = Snippets.apply(result.text, snippets)
        if (expanded != result.text && result.disposition == FormattingEngine.Disposition.INSERT &&
            !field.safeMultiline && expanded.indexOfAny(breaks) >= 0
        ) {
            // An expansion carrying a line break cannot be inserted into
            // a one-line field: same guard the legacy branch applies.
            return FormattedTranscript(expanded, FormattingEngine.Disposition.REVIEW_ONLY, ONE_LINE_MESSAGE)
        }
        return FormattedTranscript(expanded, result.disposition, result.changeSummary)
    }

    private fun legacy(
        raw: String,
        vocabulary: List<VocabularyEntry>,
        settings: PipelineSettings,
        field: FieldClassification,
        snippets: List<SnippetEntry> = emptyList(),
    ): FormattedTranscript {
        // SEED-2: for a non-English take the legacy pipeline's two
        // English-only stages are withheld — SpokenCommands (via the
        // commands switch) and PromptCleanup (via the cleanup preset,
        // SEED-6: withheld as OFF, filler rules included). What remains inside
        // TranscriptProcessing is vocabulary replacement, which runs in
        // every language, plus the field guards around this call.
        val english = settings.isEnglish
        // SEED-6: a non-English take withholds the whole cleanup stage
        // (SEED-2), which in preset terms is OFF; an English take runs
        // the chosen preset.
        val processed = TranscriptProcessing.process(
            raw, vocabulary, settings.commands && english,
            if (english) settings.effectiveCleanupStyle else CleanupStyle.OFF, field.safeMultiline,
        )
        // S-4: snippets expand LAST here too — after the whole legacy
        // pipeline has run, for the same reason as the engine branch.
        val text = Snippets.apply(processed, snippets)
        if (!field.safeMultiline && text.indexOfAny(breaks) >= 0) {
            return FormattedTranscript(text, FormattingEngine.Disposition.REVIEW_ONLY, ONE_LINE_MESSAGE)
        }
        return FormattedTranscript(text, FormattingEngine.Disposition.INSERT, "")
    }
}
