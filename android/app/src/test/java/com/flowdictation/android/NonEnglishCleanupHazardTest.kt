package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M2-03 (SC-D4): documents the known hazard as known-and-gated.
 *
 * The low-level English filler rule in [PromptCleanup] deletes the word
 * "um" wherever it looks like a filler — including in German, where "um"
 * is an ordinary word ("Wir treffen uns um drei Uhr" = "We meet at
 * three o'clock"). The first test pins that hazard against PromptCleanup
 * directly, on purpose: it is a demonstration, not a behaviour we want.
 *
 * The second test is the pipeline-level guard as shipped originally:
 * with the English-only part of the catalog, language resolution can
 * never produce a non-English take, so German text can never reach the
 * cleanup stage from dictation on those models. A multilingual model
 * has since landed (Whisper Base); the invariant test was rescoped the
 * same day, and this guard is scoped to the English-only specs to match
 * — non-English takes on the multilingual model are the third test's
 * territory (they skip cleanup entirely).
 *
 * SEED-2 update: the gate that reasoning called for now exists.
 * [PipelineSettings] carries the resolved language, and the third test
 * pins the pipeline-level half of it: a take whose language is "de"
 * never reaches the cleanup stage at all, whichever pipeline branch
 * runs, so the hazard above stays a property of the low-level function
 * only — not of any take the pipeline processes as non-English.
 */
class NonEnglishCleanupHazardTest {
    @Test fun germanUmIsRemovedByTheEnglishFillerRuleToday() {
        val cleaned = PromptCleanup.clean("Wir treffen uns um drei Uhr")
        // Known hazard, pinned as documentation: "um" is gone.
        assertFalse(cleaned.contains(" um "))
        assertEquals("Wir treffen uns drei Uhr", cleaned)
    }

    @Test fun englishOnlyConfigurationCanNeverResolveANonEnglishTake() {
        // No stored value, for any English-only shipped model, resolves
        // to anything but English — so non-English ASR output cannot
        // occur on those models and the hazard above is unreachable
        // from dictation there. Multilingual specs (Whisper Base) are
        // excluded on purpose: they resolve non-English for real, and
        // the gate test below is what keeps the hazard unreachable.
        val englishOnly = ModelCatalog.models.filter { it.languages.size == 1 }
        assertTrue(englishOnly.isNotEmpty())
        for (spec in englishOnly) {
            assertEquals("en", LanguagePolicy.resolve("de", spec))
            assertEquals("en", LanguagePolicy.resolve(LanguagePolicy.AUTO, spec))
            assertFalse(LanguagePolicy.supportsAuto(spec))
        }
    }

    @Test fun germanTakeWithGermanLanguageNeverReachesCleanupInEitherBranch() {
        // SEED-2: with the resolved language on the settings, a German
        // take skips cleanup entirely — "um drei Uhr" survives intact in
        // the engine branch (formatting on) and the legacy branch
        // (formatting off), even with cleanup switched on in both.
        val destination = Destination(
            "com.example.app",
            FieldClassification(FieldKind.PROSE, true),
            WritingStyle.NOTES, "", "",
        )
        for (formatting in listOf(true, false)) {
            val settings = PipelineSettings(
                formatting = formatting, commands = true, cleanup = true, language = "de",
            )
            val result = FormattingPipeline.run("Wir treffen uns um drei Uhr", emptyList(), settings, destination)
            assertEquals("Wir treffen uns um drei Uhr", result.text)
        }
    }
}
