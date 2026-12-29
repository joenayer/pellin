package com.flowdictation.android

/** Pure, ordered output pipeline. The caller keeps the original separately. */
object TranscriptProcessing {
    fun process(raw: String, vocabulary: List<VocabularyEntry>, commands: Boolean, cleanup: Boolean, safeMultiline: Boolean = true): String =
        // SEED-6: the boolean form is the preset form with the legacy
        // mapping (on = STANDARD, off = OFF) — one implementation, so
        // the two signatures can never drift.
        process(raw, vocabulary, commands, CleanupStyle.fromLegacy(cleanup), safeMultiline)

    /** SEED-6: the cleanup preset form. OFF skips [PromptCleanup] entirely, as cleanup=false always did. */
    fun process(raw: String, vocabulary: List<VocabularyEntry>, commands: Boolean, style: CleanupStyle, safeMultiline: Boolean = true): String {
        // C9 (Round 15): an artifact-only take ("[ Silence ]", F-07) is
        // empty here too — the legacy branch is the formatting layer for
        // formatting-off takes, and the rule must not depend on the
        // switch. Whole-take only (C10); see [NonSpeechArtifacts].
        val source = NonSpeechArtifacts.effectiveText(raw)
        if (source.isEmpty()) return ""
        val terms = vocabulary.map { it.term }
        val replaced = VocabularyReplacement.apply(source, vocabulary)
        val formatted = if (commands) SpokenCommands.apply(replaced, terms, safeMultiline) else replaced
        return if (style.cleanupEnabled) PromptCleanup.clean(formatted, terms, capitalizeSentences = true, style = style) else formatted
    }
}
