package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DictionaryPromptPolicyTest {
    private val now = 1_000_000_000L

    @Test fun freshWordCanBeOffered() {
        assertTrue(DictionaryPromptPolicy.canOffer("Pellin", DictionaryPromptState(), now))
    }

    @Test fun offeredWordIsNeverOfferedAgain() {
        val state = DictionaryPromptPolicy.markOffered(DictionaryPromptState(), "Pellin")
        assertFalse(DictionaryPromptPolicy.canOffer("Pellin", state, now))
        // Casing does not reset the memory.
        assertFalse(DictionaryPromptPolicy.canOffer("pellin", state, now))
    }

    @Test fun dismissedWordStaysUnofferedEvenAfterCooldown() {
        val state = DictionaryPromptPolicy.markDismissed(DictionaryPromptState(), "Pellin", now)
        val muchLater = now + 30L * DictionaryPromptPolicy.DISMISS_COOLDOWN_MS
        assertFalse(DictionaryPromptPolicy.canOffer("Pellin", state, muchLater))
    }

    @Test fun dismissalStartsAGlobalCooldown() {
        val state = DictionaryPromptPolicy.markDismissed(DictionaryPromptState(), "Pellin", now)
        assertFalse(DictionaryPromptPolicy.canOffer(
            "Otherword", state, now + DictionaryPromptPolicy.DISMISS_COOLDOWN_MS - 1))
        assertTrue(DictionaryPromptPolicy.canOffer(
            "Otherword", state, now + DictionaryPromptPolicy.DISMISS_COOLDOWN_MS))
    }

    @Test fun tinyWordsAreNeverOffered() {
        assertFalse(DictionaryPromptPolicy.canOffer("ab", DictionaryPromptState(), now))
        assertFalse(DictionaryPromptPolicy.canOffer("  x ", DictionaryPromptState(), now))
    }

    @Test fun typedDeltaCountsOnlyNewWords() {
        val delta = DictionaryPromptPolicy.typedWordDelta(
            "Meet me at the office",
            "Meet me at the office with Pellin and Pellin again",
        )
        assertEquals(mapOf("pellin" to 2, "with" to 1, "and" to 1, "again" to 1), delta)
    }

    @Test fun typedDeltaIgnoresRemovalsAndRepeatsOfDeliveredWords() {
        assertTrue(DictionaryPromptPolicy.typedWordDelta("same text here", "same text here").isEmpty())
        assertTrue(DictionaryPromptPolicy.typedWordDelta("longer text here now", "longer text").isEmpty())
        // A word the dictation itself delivered is in both snapshots.
        assertTrue(DictionaryPromptPolicy.typedWordDelta("call Pellin", "call Pellin").isEmpty())
    }

    @Test fun recordTypedAccumulatesAcrossEdits() {
        var state = DictionaryPromptState()
        state = DictionaryPromptPolicy.recordTyped(state, mapOf("pellin" to 2))
        state = DictionaryPromptPolicy.recordTyped(state, mapOf("pellin" to 1, "other" to 1))
        assertEquals(3, state.typedWordCounts["pellin"])
        assertEquals(1, state.typedWordCounts["other"])
    }

    @Test fun recordTypedPrunesToTheMostSeenWords() {
        val many = (1..250).associate { "word$it" to it }
        val state = DictionaryPromptPolicy.recordTyped(DictionaryPromptState(), many)
        assertEquals(DictionaryPromptPolicy.MAX_TRACKED_WORDS, state.typedWordCounts.size)
        assertEquals(250, state.typedWordCounts["word250"])
        assertNull(state.typedWordCounts["word1"])
    }

    @Test fun typedCandidateNeedsTheThresholdAndAnUnknownWord() {
        val state = DictionaryPromptState(typedWordCounts = mapOf(
            "familiar" to 9, "pellin" to 3, "rare" to 2))
        assertEquals("pellin", DictionaryPromptPolicy.typedCandidate(state) { it == "familiar" })
        assertNull(DictionaryPromptPolicy.typedCandidate(
            DictionaryPromptState(typedWordCounts = mapOf("rare" to 2))) { false })
    }

    @Test fun typedCandidatePrefersTheMostSeen() {
        val state = DictionaryPromptState(typedWordCounts = mapOf("beta" to 4, "alpha" to 6))
        assertEquals("alpha", DictionaryPromptPolicy.typedCandidate(state) { false })
    }

    @Test fun correctionCandidateSkipsWhatTheDictionaryAlreadyKnows() {
        val suggestion = VocabularySuggestion(term = "Pellin", heard = "pelham")
        assertEquals(suggestion, DictionaryPromptPolicy.correctionCandidate(listOf(suggestion), emptyList()))
        val known = listOf(VocabularyEntry("Pellin", aliases = listOf("pelham")))
        assertNull(DictionaryPromptPolicy.correctionCandidate(listOf(suggestion), known))
        // The term alone is not enough: a new heard form is still worth offering.
        val termOnly = listOf(VocabularyEntry("Pellin"))
        assertEquals(suggestion, DictionaryPromptPolicy.correctionCandidate(listOf(suggestion), termOnly))
    }
}
