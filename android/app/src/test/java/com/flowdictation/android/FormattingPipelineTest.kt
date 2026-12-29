package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FormattingPipelineTest {
    private val on = PipelineSettings(formatting = true, commands = true, cleanup = false)
    private val prose = FieldClassification(FieldKind.PROSE, true)
    private val singleLine = FieldClassification(FieldKind.SINGLE_LINE, false)

    private fun destination(
        style: WritingStyle,
        field: FieldClassification = prose,
        before: String? = "",
        after: String? = "",
    ) = Destination("com.example.app", field, style, before, after)

    @Test fun multiLineNotesFieldGetsListsAndBreaks() {
        val result = FormattingPipeline.run("Bullet point apples, next bullet pears.", emptyList(), on, destination(WritingStyle.NOTES))
        assertEquals("• Apples\n• Pears.", result.text)
        assertTrue(result.insert)
        val lines = FormattingPipeline.run("Hello there. New line. See you soon.", emptyList(), on, destination(WritingStyle.NOTES))
        assertEquals("Hello there.\nSee you soon.", lines.text)
    }

    @Test fun singleLineFieldKeepsSpokenBreaksLiteralAndNeverInsertsANewline() {
        val raw = "Hello there. New line. See you soon."
        val result = FormattingPipeline.run(raw, emptyList(), on, destination(WritingStyle.NOTES, singleLine))
        assertEquals(raw, result.text)
        assertTrue(result.insert)
        assertFalse(result.text.contains('\n'))
    }

    @Test fun rawLineBreaksIntoASingleLineFieldAreReviewOnly() {
        val result = FormattingPipeline.run("First.\nSecond.", emptyList(), on, destination(WritingStyle.NOTES, singleLine))
        assertEquals(FormattingEngine.Disposition.REVIEW_ONLY, result.disposition)
        assertEquals(FormattingPipeline.ONE_LINE_MESSAGE, result.message)
        assertEquals("First.\nSecond.", result.text)
    }

    @Test fun blockedFieldsNeverInsertEvenWithFormattingOff() {
        listOf(on, on.copy(formatting = false)).forEach { settings ->
            val result = FormattingPipeline.run("secret words", emptyList(), settings,
                destination(WritingStyle.LEAVE, FieldClassification(FieldKind.PASSWORD, false)))
            assertEquals(FormattingEngine.Disposition.BLOCKED, result.disposition)
            assertEquals("secret words", result.text)
            assertFalse(result.insert)
        }
    }

    @Test fun changedTargetIsReviewOnlyWithTheSpecifiedMessage() {
        val result = FormattingPipeline.run("Hello.", emptyList(), on, destination(WritingStyle.MESSAGE).copy(targetUnchanged = false))
        assertEquals(FormattingEngine.Disposition.REVIEW_ONLY, result.disposition)
        assertEquals(FormattingPipeline.FIELD_CHANGED_MESSAGE, result.message)
    }

    @Test fun shortChatMessageDropsItsFinalStopOnlyWhenTheFieldWasEmpty() {
        assertEquals("See you soon", FormattingPipeline.run("See you soon.", emptyList(), on, destination(WritingStyle.MESSAGE)).text)
        assertEquals("See you soon.", FormattingPipeline.run("See you soon.", emptyList(), on,
            destination(WritingStyle.MESSAGE, before = "Already typed. ", after = "")).text)
        assertEquals("See you soon.", FormattingPipeline.run("See you soon.", emptyList(), on, destination(WritingStyle.NOTES)).text)
    }

    @Test fun numbersBecomeDigitsEverywhereExceptLeaveAsSpoken() {
        // Fidelity fix (spec change): the pipeline default is now
        // RESTRICTED number conversion — the money converts (its
        // context anchors it), the bare count "three kids" stays the
        // speaker's words. FULL restores the old line exactly; see
        // NumberConversionParityTest.
        assertEquals("I have three kids. It costs $20.", FormattingPipeline.run("I have three kids. It costs twenty dollars.", emptyList(), on, destination(WritingStyle.GENTLE)).text)
        assertEquals("I have three kids. It costs twenty dollars.", FormattingPipeline.run("I have three kids. It costs twenty dollars.", emptyList(), on, destination(WritingStyle.LEAVE)).text)
    }

    @Test fun ownEditorIsNotesWithSafeBreaks() {
        val result = FormattingPipeline.run("Hello there. New line. Bullet point apples, next bullet pears.", emptyList(), on, null)
        assertEquals("Hello there.\n• Apples\n• Pears.", result.text)
        assertTrue(result.insert)
    }

    @Test fun vocabularyAliasesApplyBeforeFormatting() {
        val vocabulary = listOf(VocabularyEntry("NorthStar", listOf("north star")))
        assertEquals("Send it to NorthStar.", FormattingPipeline.run("Send it to north star.", vocabulary, on, destination(WritingStyle.NOTES)).text)
    }

    @Test fun formattingOffRunsTheOlderPipelineExactly() {
        val vocabulary = listOf(VocabularyEntry("NorthStar", listOf("north star")))
        val raw = "um, north star. new line three kids"
        val legacy = PipelineSettings(formatting = false, commands = true, cleanup = true)
        val expected = TranscriptProcessing.process(raw, vocabulary, commands = true, cleanup = true)
        val result = FormattingPipeline.run(raw, vocabulary, legacy, destination(WritingStyle.NOTES))
        assertEquals(expected, result.text)
        assertTrue("legacy output still contains the spoken break", result.text.contains('\n'))
        assertTrue("legacy output keeps number words", result.text.contains("three kids", ignoreCase = true))
        assertTrue(result.insert)
        val off = PipelineSettings(formatting = false, commands = false, cleanup = false)
        assertEquals(TranscriptProcessing.process(raw, vocabulary, commands = false, cleanup = false),
            FormattingPipeline.run(raw, vocabulary, off, destination(WritingStyle.MESSAGE)).text)
    }

    @Test fun formattingOffStillGuardsSingleLineFields() {
        val legacy = PipelineSettings(formatting = false, commands = true, cleanup = false)
        val result = FormattingPipeline.run("Hello. New line. World.", emptyList(), legacy, destination(WritingStyle.NOTES, singleLine))
        assertEquals(FormattingEngine.Disposition.REVIEW_ONLY, result.disposition)
        assertEquals(FormattingPipeline.ONE_LINE_MESSAGE, result.message)
        assertFalse(result.insert)
    }

    @Test fun migrationKeepsStoredChoicesAndDefaultsFormattingOn() {
        assertEquals(PipelineSettings(true, true, false), FormattingMigration.settings(null, null, null))
        assertEquals(PipelineSettings(true, false, true), FormattingMigration.settings(null, false, true))
        assertEquals(PipelineSettings(false, true, true), FormattingMigration.settings(false, null, true))
        assertEquals(PipelineSettings(true, true, false), FormattingMigration.settings(true, true, false))
    }

    @Test fun commandsOffKeepsSpokenStructureLiteralUnderFormatting() {
        val settings = on.copy(commands = false)
        val result = FormattingPipeline.run("Hello there. New line. See you at three.", emptyList(), settings, destination(WritingStyle.NOTES))
        // Fidelity fix (spec change): "at three" converted only via
        // the context-free general stage; under the restricted
        // default it stays words. The spoken structure stays literal,
        // which is this test's subject.
        assertEquals("Hello there. New line. See you at three.", result.text)
    }
}
