package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteDocumentFormatterTest {
    private val on = PipelineSettings(formatting = true, commands = true, cleanup = false)

    @Test fun spokenStructureBecomesADocumentNotARawDump() {
        // Same input/output pair the pipeline guarantees for the app's own
        // editor (destination = null): the note hand-off must match it.
        val document = NoteDocumentFormatter.format(
            "Hello there. New line. Bullet point apples, next bullet pears.",
            emptyList(), on,
        )
        assertEquals("Hello there.\n• Apples\n• Pears.", document)
    }

    @Test fun commandsOffKeepsTheWordsLiteral() {
        val document = NoteDocumentFormatter.format(
            "Hello there. New line. See you soon.",
            emptyList(), on.copy(commands = false),
        )
        assertEquals("Hello there. New line. See you soon.", document)
    }

    @Test fun formattingOffFallsBackToTheLegacyPipeline() {
        val document = NoteDocumentFormatter.format(
            "hello there. new paragraph second thought",
            emptyList(), on.copy(formatting = false),
        )
        // Legacy path: spoken commands still apply at sentence boundaries
        // when enabled, and the legacy pipeline does not re-case the words.
        assertEquals("hello there.\n\nsecond thought", document)
    }

    @Test fun vocabularyAppliesInsideNotes() {
        val vocabulary = listOf(VocabularyEntry("NorthStar", listOf("north star")))
        val document = NoteDocumentFormatter.format("Send it to north star.", vocabulary, on)
        assertEquals("Send it to NorthStar.", document)
    }

    @Test fun snippetTriggersStayLiteralInDocumentsWhileVocabularyStillApplies() {
        // R3-12: "my email" is a snippet trigger whose expansion would
        // replace the spoken words in a live dictation (pinned below).
        // A note document is the only copy of what was said — the raw
        // transcript is kept nowhere — so the document path must keep
        // the trigger words literal, while vocabulary replacement (a
        // correction of what was heard) still applies.
        val vocabulary = listOf(VocabularyEntry("NorthStar", listOf("north star")))
        val raw = "Send it to north star. My email is on file."
        val document = NoteDocumentFormatter.format(raw, vocabulary, on)
        assertEquals("Send it to NorthStar. My email is on file.", document)
        assertFalse(document.contains("joel@example.com"))
        // The legacy (formatting-off) document path is snippet-free too.
        val legacyDocument = NoteDocumentFormatter.format(raw, vocabulary, on.copy(formatting = false))
        assertTrue(legacyDocument.contains("NorthStar"))
        assertTrue(legacyDocument.contains("My email"))
        assertFalse(legacyDocument.contains("joel@example.com"))
        // Contrast pin: the dictation pipeline, given the same words
        // and the snippet, still expands it exactly as before.
        val snippet = SnippetEntry("my email", "joel@example.com")
        val dictated = FormattingPipeline.run(raw, vocabulary, on, null, listOf(snippet))
        assertEquals("Send it to NorthStar. joel@example.com is on file.", dictated.text)
    }

    @Test fun blankTranscriptFormatsToEmpty() {
        assertEquals("", NoteDocumentFormatter.format("", emptyList(), on))
        assertEquals("", NoteDocumentFormatter.format("   ", emptyList(), on))
    }

    @Test fun joinChunksSkipsBlankPartsAndSingleSpaces() {
        assertEquals(
            "First part. Second part.",
            NoteDocumentFormatter.joinChunks(listOf(" First part. ", "", "  ", "Second part.")),
        )
        assertEquals("", NoteDocumentFormatter.joinChunks(listOf("", " ")))
        assertEquals("", NoteDocumentFormatter.joinChunks(emptyList()))
    }
}
