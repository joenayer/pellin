package com.flowdictation.android

/**
 * The formatting hand-off for a finished note transcription: the joined raw
 * transcript goes through the same [FormattingPipeline] a live dictation
 * uses, aimed at the app's own notes surface (destination = null: a safe
 * multi-line prose field in the NOTES style), so paragraphs and spoken list
 * commands land in the document exactly as they would in the editor — never
 * a raw recognizer dump. Pure: callers supply vocabulary and settings.
 *
 * Snippets are deliberately NOT applied here (R3-12): they are a
 * dictation convenience, and this document is the only copy of what
 * was said — the raw transcript is kept nowhere — so a spoken trigger
 * phrase must stay the words that were spoken, not silently become
 * its expansion. There is therefore no snippets parameter at all;
 * live dictation pipelines keep passing snippets to
 * [FormattingPipeline] exactly as before. Vocabulary replacement
 * still applies: it corrects what was heard, it does not substitute
 * different content for it.
 */
object NoteDocumentFormatter {

    fun format(
        rawTranscript: String,
        vocabulary: List<VocabularyEntry>,
        settings: PipelineSettings,
    ): String {
        val raw = rawTranscript.trim()
        if (raw.isEmpty()) return ""
        val result = FormattingPipeline.run(raw, vocabulary, settings, destination = null)
        return result.text.trim()
    }

    /** Joins per-chunk raw transcripts the way Transcriber joins segments. */
    fun joinChunks(chunkTexts: List<String>): String =
        chunkTexts.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
}
