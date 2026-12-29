package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * S-6 (D-077): the three narrow voice edits — "delete last sentence",
 * "delete last word", "delete last line" — in BOTH pipelines, driven by
 * one shared table. Engine expectations come from
 * [FormattingEngine.format] with context "unknown" (no lists, no
 * capitalisation, no number formatting, so the outputs are comparable);
 * legacy expectations come from [SpokenCommands.apply]. The protected
 * literal case is the one deliberate divergence: the legacy pipeline
 * restores the spoken command words, the engine consumes the command
 * but deletes nothing (the same thing its "scratch that" does today).
 */
class VoiceEditsSharedR2Test {

    private fun engine(text: String, safeMultiline: Boolean = true): String =
        FormattingEngine.format(
            FormattingEngine.Request(
                raw = text,
                context = "unknown",
                field = FormattingEngine.Field("prose", safeMultiline, true),
                settings = FormattingEngine.Settings(formatting = true, commands = true),
            ),
        ).text

    private fun legacy(text: String, safeMultiline: Boolean = true): String =
        SpokenCommands.apply(text, safeMultiline = safeMultiline)

    /** input, expected (same for both pipelines unless a row overrides). */
    private val sharedCases = listOf(
        // At the start of a take: nothing to delete, the command is a no-op.
        "delete last word" to "",
        "delete last sentence" to "",
        "delete last line" to "",
        // Sentence deletion at the end of a take, with and without a
        // full stop before the command.
        "Keep this. Wrong words here delete last sentence" to "Keep this.",
        "Keep this. Wrong words here. delete last sentence" to "Keep this.",
        // Sentence deletion in the middle of a take.
        "Keep this. Wrong words here. Delete last sentence. Then go." to "Keep this. Then go.",
        // Word deletion at the end of a take.
        "Hello brave world delete last word" to "Hello brave",
        // Word deletion after punctuation, and after a pause comma.
        "Hello world. Delete last word. Go on." to "Hello Go on.",
        "Hello world, delete last word" to "Hello",
        // Chained word deletions.
        "Alpha bravo charlie. Delete last word. Delete last word." to "Alpha",
        // Line deletion at the end of a take and in the middle.
        "Alpha line\nBravo line delete last line" to "Alpha line\n",
        "Alpha line\nBravo line. Delete last line. Charlie line" to "Alpha line\nCharlie line",
        // Ordinary use stays literal: the command phrase naming a thing.
        "Delete last word of the document." to "Delete last word of the document.",
        "I will delete last line from the draft." to "I will delete last line from the draft.",
        "Please delete last sentence in the file." to "Please delete last sentence in the file.",
        // R3-02: "scratch that" followed by idea/plan names a thing and
        // stays literal in both pipelines, even after a full stop.
        "Keep this. Scratch that idea, let's go." to "Keep this. Scratch that idea, let's go.",
        "Scratch that plan from the list." to "Scratch that plan from the list.",
        // R3-02: a genuine "scratch that" at the end still deletes.
        "Keep this. Wrong. Scratch that" to "Keep this.",
        // R3-03: "delete last word" removes the whole accented word,
        // leaving no orphaned accent fragment behind.
        "Hello café delete last word" to "Hello",
        "Say naïve delete last word" to "Say",
    )

    @Test fun sharedTableMatchesInTheEngine() {
        sharedCases.forEach { (input, expected) ->
            assertEquals("engine: $input", expected, engine(input))
        }
    }

    @Test fun sharedTableMatchesInTheLegacyPipeline() {
        sharedCases.forEach { (input, expected) ->
            assertEquals("legacy: $input", expected, legacy(input))
        }
    }

    @Test fun protectedLiteralIsNeverDeletedByEitherPipeline() {
        val input = "Keep this. `code span` delete last sentence"
        // Legacy refuses and keeps the spoken words, like "scratch that".
        assertEquals(input, legacy(input))
        // Engine deletes nothing; the literal survives whole.
        assertEquals("Keep this. `code span`", engine(input))
    }

    @Test fun scratchThatNeverDeletesProtectedLiteralInEitherPipeline() {
        // R3-01: the engine's "scratch that" gets the same placeholder
        // guard its sibling delete commands already have.
        // The candidate's two fixtures: the literal survives in both
        // pipelines. Verified on the tree: in the engine these two
        // never reach scratchPreviousClause — the placeholder's closing
        // sentinel is not a boundary character, so the command does not
        // fire and the whole take (command words included) stays
        // literal, exactly as in the legacy pipeline. The candidate's
        // "command consumed" trace does not hold for these inputs.
        val codeSpan = "`keep()` scratch that"
        assertEquals(codeSpan, legacy(codeSpan))
        assertEquals(codeSpan, engine(codeSpan))
        val url = "See https://example.com scratch that"
        assertEquals(url, legacy(url))
        assertEquals(url, engine(url))
        // The firing case the guard actually protects: a trailing full
        // stop gives "scratch that" its boundary, the command IS
        // consumed, and without the guard the clause — literal and
        // all — would be cut back to "Keep this.". Legacy refuses and
        // returns the input unchanged.
        val firing = "Keep this. `code span`. Scratch that"
        assertEquals(firing, legacy(firing))
        assertEquals("Keep this. `code span`", engine(firing))
        // A clause holding both ordinary words and a literal survives
        // whole, matching the legacy refusal semantics.
        val mixed = "Keep this. Words and `code span`. Scratch that"
        assertEquals(mixed, legacy(mixed))
        assertEquals("Keep this. Words and `code span`", engine(mixed))
    }

    @Test fun deleteLastLineIsSkippedInSingleLineFields() {
        val input = "Alpha line\nBravo line delete last line"
        assertEquals(input, legacy(input, safeMultiline = false))
        assertEquals(input, engine(input, safeMultiline = false))
    }

    @Test fun deleteLastWordAfterPunctuationInSingleLineFieldStillWorks() {
        // Only "delete last line" is multiline-gated, like "new line".
        assertEquals("Hello", engine("Hello world delete last word", safeMultiline = false))
        assertEquals("Hello", legacy("Hello world delete last word", safeMultiline = false))
    }

    @Test fun bothPipelinesExposeTheSameFourteenCommands() {
        assertEquals(14, FormattingEngine.commandNameSet.size)
        assertEquals(FormattingEngine.commandNameSet, SpokenCommands.commandNames)
    }
}
