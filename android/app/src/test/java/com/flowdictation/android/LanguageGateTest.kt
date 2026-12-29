package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SEED-2 (Round 4, root-authored pin for the W4 language gate): a take whose
 * resolved language is not English must not have the English-only pipeline
 * stages run over it — legacy cleanup (the PromptCleanup filler rules that
 * delete the German word "um"), spoken commands, and NumberFormatter are
 * skipped, while vocabulary, the field guards, and layout still run.
 * English takes, including every take whose settings never set a language,
 * behave exactly as before.
 */
class LanguageGateTest {

    private val prose = FieldClassification(FieldKind.PROSE, true)

    private fun destination(style: WritingStyle) =
        Destination("com.example.app", prose, style, "", "")

    @Test fun predicateReadsEnglishByPrimarySubtag() {
        assertTrue(languageIsEnglish("en"))
        assertTrue(languageIsEnglish("EN"))
        assertTrue(languageIsEnglish("en-US"))
        assertTrue(languageIsEnglish("en_GB"))
        // Blank means unset, and unset has always meant the English pipeline.
        assertTrue(languageIsEnglish(""))
        assertFalse(languageIsEnglish("de"))
        assertFalse(languageIsEnglish("fr"))
        // Auto reaches the gate unresolved and must fail safe (not English).
        assertFalse(languageIsEnglish(LanguagePolicy.AUTO))
    }

    @Test fun defaultSettingsAreEnglish() {
        assertTrue(PipelineSettings().isEnglish)
        assertFalse(PipelineSettings(language = "de").isEnglish)
    }

    @Test fun germanSentenceSurvivesTheLegacyCleanup() {
        val raw = "Wir treffen uns um drei Uhr"
        val german = PipelineSettings(formatting = false, commands = true, cleanup = true, language = "de")
        val result = FormattingPipeline.run(raw, emptyList(), german, null)
        // The cleanup switch is withheld for a non-English take, so the
        // German word "um" is still there, word for word.
        assertEquals(raw, result.text)

        // The paired English control reproduces the pinned hazard from
        // NonEnglishCleanupHazardTest: the filler rule deletes "um".
        val english = PipelineSettings(formatting = false, commands = true, cleanup = true, language = "en")
        val control = FormattingPipeline.run(raw, emptyList(), english, null)
        assertEquals("Wir treffen uns drei Uhr", control.text)
    }

    @Test fun spokenCommandsDoNotRunForANonEnglishTake() {
        val raw = "Hello there. New line. See you soon."
        val german = PipelineSettings(formatting = true, commands = true, cleanup = false, language = "de")
        val result = FormattingPipeline.run(raw, emptyList(), german, destination(WritingStyle.NOTES))
        // No command stage: "New line" stays words on one line.
        assertFalse(result.text.contains('\n'))
        assertTrue(result.text.contains("New line"))

        // The paired English control is the long-pinned behaviour.
        val english = PipelineSettings(formatting = true, commands = true, cleanup = false, language = "en")
        val control = FormattingPipeline.run(raw, emptyList(), english, destination(WritingStyle.NOTES))
        assertEquals("Hello there.\nSee you soon.", control.text)
    }
}
