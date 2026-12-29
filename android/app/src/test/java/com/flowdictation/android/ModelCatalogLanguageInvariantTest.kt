package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M2-03 (SC-D4): the cleanup pipeline's safety rests on an invariant —
 * every English-only catalog model resolves dictation language to "en",
 * so the English-only stages (cleanup, spoken commands, number
 * formatting) only ever see English text from those models.
 *
 * Originally this test asserted the whole catalog was English-only, and
 * its docstring said it was EXPECTED TO BE EDITED the day a multilingual
 * model lands. That day came with Whisper Base (multilingual): the
 * invariant is now scoped to the English-only specs, and a second,
 * positive invariant pins what a multilingual spec must look like —
 * more than one language, English among them — because LanguagePolicy
 * (Auto detection, per-language gating of the English-only stages in
 * FormattingPipeline.run) now resolves for real against those entries.
 */
class ModelCatalogLanguageInvariantTest {
    @Test fun everyEnglishOnlyCatalogEntryIsEnglishOnly() {
        assertTrue(ModelCatalog.models.isNotEmpty())
        val englishOnly = ModelCatalog.models.filter { it.languages.size == 1 }
        assertTrue(englishOnly.isNotEmpty())
        englishOnly.forEach { spec ->
            assertEquals(
                "Single-language catalog entry ${spec.id} must stay English-only",
                listOf("en"), spec.languages,
            )
        }
    }

    @Test fun everyMultilingualCatalogEntryIncludesEnglish() {
        val multilingual = ModelCatalog.models.filter { it.languages.size > 1 }
        assertTrue(
            "The catalog now ships a multilingual model (Whisper Base); this invariant guards it",
            multilingual.isNotEmpty(),
        )
        multilingual.forEach { spec ->
            assertTrue(
                "Multilingual catalog entry ${spec.id} must include English",
                spec.languages.contains("en"),
            )
        }
    }

    @Test fun resolveReturnsEnglishForEveryStoredValueAndEveryEnglishOnlySpec() {
        val storedValues = listOf("en", "auto", "de", "fr", "es", "EN", "en-US", "", "auto ")
        for (spec in ModelCatalog.models.filter { it.languages.size == 1 }) {
            for (stored in storedValues) {
                assertEquals(
                    "resolve('$stored', ${spec.id}) must stay English while the spec is English-only",
                    "en", LanguagePolicy.resolve(stored, spec),
                )
                assertEquals("en", LanguagePolicy.whisperLanguage(stored, spec))
            }
        }
    }
}
