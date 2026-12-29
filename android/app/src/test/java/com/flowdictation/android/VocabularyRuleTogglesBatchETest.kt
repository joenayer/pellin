package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * I-087 (C21): each vocabulary replacement rule gains two toggles —
 * Preserve case and Strip trailing punctuation when matching. Both default
 * to today's behaviour, so an entry saved before this change matches
 * byte-for-byte as it did before, and each toggle changes only its own
 * rule's matching.
 */
class VocabularyRuleTogglesBatchETest {

    private fun rule(
        preserveCase: Boolean = true,
        stripPunctuation: Boolean = true,
    ) = VocabularyEntry(
        "Api", listOf("a p i"),
        preserveCase = preserveCase, stripTrailingPunctuation = stripPunctuation,
    )

    @Test
    fun defaultsReproduceTodaysMatching() {
        val entries = listOf(rule())
        // Case follows what was heard (today's heuristic).
        assertEquals("Api", VocabularyReplacement.apply("a p i", entries))
        assertEquals("API", VocabularyReplacement.apply("A P I", entries))
        assertEquals("Api", VocabularyReplacement.apply("A p i", entries))
        // Trailing punctuation does not block a match today.
        assertEquals("Api, thanks", VocabularyReplacement.apply("a p i, thanks", entries))
        assertEquals("Api.", VocabularyReplacement.apply("a p i.", entries))
    }

    @Test
    fun preserveCaseOffUsesTheStoredTermVerbatim() {
        val entries = listOf(rule(preserveCase = false))
        assertEquals("Api", VocabularyReplacement.apply("a p i", entries))
        assertEquals("Api", VocabularyReplacement.apply("A p i", entries))
        assertEquals("Api", VocabularyReplacement.apply("A P I", entries))
    }

    @Test
    fun stripPunctuationOffRequiresAWordBoundary() {
        val entries = listOf(rule(stripPunctuation = false))
        // Punctuation now blocks the match; a space or the end still match,
        // and case handling is untouched (the other toggle's job).
        assertEquals("a p i, thanks", VocabularyReplacement.apply("a p i, thanks", entries))
        assertEquals("a p i.", VocabularyReplacement.apply("a p i.", entries))
        assertEquals("Api thanks", VocabularyReplacement.apply("a p i thanks", entries))
        assertEquals("Api", VocabularyReplacement.apply("A p i", entries))
    }

    @Test
    fun togglesCombineIndependently() {
        val entries = listOf(rule(preserveCase = false, stripPunctuation = false))
        assertEquals("A p i, thanks", VocabularyReplacement.apply("A p i, thanks", entries))
        assertEquals("Api thanks", VocabularyReplacement.apply("A p i thanks", entries))
    }

    @Test
    fun oneRulesTogglesDoNotAffectAnotherRule() {
        val strict = VocabularyEntry("Zed", listOf("zed word"), preserveCase = false, stripTrailingPunctuation = false)
        val relaxed = rule()
        val entries = listOf(strict, relaxed)
        assertEquals("Api, Zed", VocabularyReplacement.apply("a p i, zed word", entries))
    }

    @Test
    fun preChangeEntriesLoadWithTodaysBehaviour() {
        // JSON written before the toggles existed carries neither field.
        val legacy = VocabularyJson.parse("""[{"term":"Api","aliases":["a p i"],"boost":1.5}]""").single()
        assertEquals(true, legacy.preserveCase)
        assertEquals(true, legacy.stripTrailingPunctuation)
        assertEquals("Api, thanks", VocabularyReplacement.apply("A p i, thanks", listOf(legacy)))
        // And the flags round-trip once written.
        val custom = rule(preserveCase = false, stripPunctuation = false)
        assertEquals(custom, VocabularyJson.parse(VocabularyJson.format(listOf(custom))).single())
        // The portable text format carries no flags: it still yields defaults.
        assertEquals(rule(), VocabularyText.parse(VocabularyText.format(listOf(rule()))).single())
    }
}
