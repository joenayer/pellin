package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * S-4 (D-065): voice-trigger snippets. The matcher is a clone of the
 * vocabulary matcher (boundaries, longest-first, protected spans, no
 * re-trigger) with verbatim expansions; snippets expand last in both
 * pipelines; an empty store leaves every pipeline byte-identical.
 */
class SnippetsR2Test {

    private val email = SnippetEntry("my email", "joel@example.com")
    private val sig = SnippetEntry("my signature", "Thanks for your email, I will reply tomorrow.\nJoel")

    // ---- Matcher ----

    @Test fun expandsAtWordBoundariesOnly() {
        assertEquals("Reach me at joel@example.com please", Snippets.apply("Reach me at my email please", listOf(email)))
        assertEquals("my emails are here", Snippets.apply("my emails are here", listOf(email)))
        assertEquals("amy email", Snippets.apply("amy email", listOf(email)))
    }

    @Test fun longestTriggerWins() {
        val entries = listOf(
            SnippetEntry("my email", "short"),
            SnippetEntry("my email address", "long form"),
        )
        assertEquals("Use long form here", Snippets.apply("Use my email address here", entries))
        assertEquals("Use short here", Snippets.apply("Use my email here", entries))
    }

    @Test fun expansionIsVerbatimAndNeverRetriggers() {
        val entries = listOf(sig, email)
        // The signature contains commas, a full stop and a line break —
        // all inserted exactly as stored.
        assertEquals(
            "Thanks for your email, I will reply tomorrow.\nJoel",
            Snippets.apply("my signature", entries),
        )
        // An expansion that contains another trigger is not re-expanded.
        val chained = listOf(SnippetEntry("sig please", "my signature"), sig)
        assertEquals("my signature", Snippets.apply("sig please", chained))
    }

    @Test fun expansionContainingACommandPhraseStaysLiteral() {
        val entries = listOf(SnippetEntry("wrap up", "new line and scratch that"))
        assertEquals("Please new line and scratch that now", Snippets.apply("Please wrap up now", entries))
    }

    @Test fun pipelineNeverExecutesAnExpansionAsACommand() {
        // The expansion IS the words "new line": because snippets run
        // after the command stage, the words land as words, not a break.
        val entries = listOf(SnippetEntry("closing", "new line"))
        listOf(
            PipelineSettings(formatting = true, commands = true, cleanup = false),
            PipelineSettings(formatting = false, commands = true, cleanup = false),
        ).forEach { settings ->
            val result = FormattingPipeline.run("Say closing", emptyList(), settings, notes, entries)
            assertEquals("Say new line", result.text)
        }
    }

    @Test fun codeAndUrlSpansStayUntouched() {
        assertEquals("Say `my email` aloud", Snippets.apply("Say `my email` aloud", listOf(email)))
        assertEquals("See https://example.com/my-email", Snippets.apply("See https://example.com/my-email", listOf(SnippetEntry("my email", "X"))))
    }

    @Test fun triggerMatchIsCaseInsensitiveButExpansionKeepsItsCase() {
        assertEquals("Joel@Example.com", Snippets.apply("MY EMAIL", listOf(SnippetEntry("my email", "Joel@Example.com"))))
    }

    // ---- Pipelines: snippets run last ----

    private val notes = Destination("com.example.app", FieldClassification(FieldKind.PROSE, true), WritingStyle.NOTES, "", "")

    @Test fun enginePipelineExpandsAfterFormatting() {
        val settings = PipelineSettings(formatting = true, commands = true, cleanup = false)
        val result = FormattingPipeline.run("Add my signature", emptyList(), settings, notes, listOf(sig))
        assertEquals("Add Thanks for your email, I will reply tomorrow.\nJoel", result.text)
    }

    @Test fun legacyPipelineExpandsAfterCommands() {
        val settings = PipelineSettings(formatting = false, commands = true, cleanup = false)
        val result = FormattingPipeline.run("Add my signature", emptyList(), settings, notes, listOf(sig))
        assertEquals("Add Thanks for your email, I will reply tomorrow.\nJoel", result.text)
    }

    @Test fun triggerSplitByACommandIsNotExpanded() {
        // "new line" executes as a command first; the halves of the
        // trigger never sit side by side for the matcher to see.
        val settings = PipelineSettings(formatting = true, commands = true, cleanup = false)
        val entries = listOf(SnippetEntry("home address", "1 Main Street"))
        val result = FormattingPipeline.run("My home new line address", emptyList(), settings, notes, entries)
        assertTrue("trigger must not expand across the break: ${result.text}", !result.text.contains("1 Main Street"))
    }

    @Test fun emptyStoreIsByteIdenticalInBothPipelines() {
        val inputs = listOf(
            "Hello there. New line. See you soon.",
            "um, north star and three kids",
            "Bullet point apples, next bullet pears.",
        )
        val vocabulary = listOf(VocabularyEntry("NorthStar", listOf("north star")))
        listOf(
            PipelineSettings(formatting = true, commands = true, cleanup = true),
            PipelineSettings(formatting = false, commands = true, cleanup = true),
        ).forEach { settings ->
            inputs.forEach { raw ->
                assertEquals(
                    FormattingPipeline.run(raw, vocabulary, settings, notes).text,
                    FormattingPipeline.run(raw, vocabulary, settings, notes, emptyList()).text,
                )
            }
        }
    }

    // ---- Validation ----

    @Test fun triggerRulesRejectSeparatorsControlsAndLongPhrases() {
        listOf("has, comma", "has | pipe", "", "x".repeat(61), "badcontrol").forEach {
            try {
                SnippetText.normalize(SnippetEntry(it, "ok"))
                fail("accepted trigger: $it")
            } catch (_: IllegalArgumentException) { }
        }
        assertEquals("my email", SnippetText.normalize(SnippetEntry("  my   email ", "ok")).trigger)
    }

    @Test fun expansionAllowsCommasStopsAndNewLinesButNotControls() {
        val ok = SnippetText.normalize(SnippetEntry("t", "One, two.\nThree"))
        assertEquals("One, two.\nThree", ok.expansion)
        listOf("", "x".repeat(1001), "badbell").forEach {
            try {
                SnippetText.normalize(SnippetEntry("t", it))
                fail("accepted expansion")
            } catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun fieldErrorsAreReportedPerField() {
        // R3-14: the dialog validates each field independently, so an
        // expansion error is an expansion error — it is never reported
        // as a trigger error, and neither field's error masks the
        // other's when both are wrong.
        val badExpansion = SnippetText.fieldErrors("my email", "")
        assertEquals(null, badExpansion.trigger)
        assertEquals("Use up to 1,000 characters of plain text.", badExpansion.expansion)
        val badTrigger = SnippetText.fieldErrors("has, comma", "Perfectly fine expansion.")
        assertEquals("Use a word or short phrase without commas or |.", badTrigger.trigger)
        assertEquals(null, badTrigger.expansion)
        val bothBad = SnippetText.fieldErrors("", "")
        assertTrue(bothBad.trigger != null && bothBad.expansion != null)
        val ok = SnippetText.fieldErrors("my email", "joel@example.com")
        assertEquals(null, ok.trigger)
        assertEquals(null, ok.expansion)
    }

    @Test fun duplicateTriggersAndVocabularyClashesAreRejected() {
        try {
            SnippetText.validate(listOf(SnippetEntry("my email", "a"), SnippetEntry("My Email", "b")))
            fail("accepted duplicate trigger")
        } catch (_: IllegalArgumentException) { }
        try {
            SnippetText.validate(listOf(SnippetEntry("north star", "a")), reservedSpellings = listOf("NorthStar", "north star"))
            fail("accepted a trigger that is a vocabulary alias")
        } catch (_: IllegalArgumentException) { }
    }

    // ---- Store ----

    /** Plain-file [SnippetFileIo] standing in for the AtomicFile production IO. */
    private class PlainFileIo(private val file: File) : SnippetFileIo {
        override fun readTextOrNull(): String? = if (file.exists()) file.readText() else null
        override fun writeText(text: String) { file.writeText(text) }
    }

    @Test fun storeRoundTripsAndCorruptFileFailsVisibly() {
        val dir = Files.createTempDirectory("snippet-store-test").toFile()
        val file = File(dir, "snippets.json")
        val store = SnippetStore(PlainFileIo(file))
        assertTrue(store.load().isEmpty())
        store.upsert(sig)
        store.upsert(email)
        assertEquals(listOf(sig, email), store.load())
        store.delete("my email")
        assertEquals(listOf(sig), store.load())

        val corrupt = "not json {{{"
        file.writeText(corrupt)
        assertThrows(IllegalStateException::class.java) { store.load() }
        assertThrows(IllegalStateException::class.java) { store.upsert(email) }
        // The damaged file was not overwritten by the refused upsert.
        assertEquals(corrupt, file.readText())
    }
}
