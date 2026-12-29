package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * R13 regression: [DictionaryPromptPolicy.typedCandidate] documents
 * "the most-seen candidate wins; ties break alphabetically" — the
 * stable, alphabetical-FIRST choice [DictionaryPromptPolicy.recordTyped]
 * also prunes by. The old maxWithOrNull over (count, key) returned the
 * alphabetically LAST word on a tie.
 */
class DictionaryPromptPolicyR13Test {
    @Test fun typedCandidateBreaksTiesAlphabeticallyFirst() {
        val state = DictionaryPromptState(
            typedWordCounts = mapOf("zebra" to 5, "apple" to 5, "mango" to 5),
        )
        assertEquals("apple", DictionaryPromptPolicy.typedCandidate(state) { false })
    }

    @Test fun typedCandidateStillPrefersTheMostSeenOverAlphabeticalOrder() {
        val state = DictionaryPromptState(
            typedWordCounts = mapOf("apple" to 3, "zebra" to 9),
        )
        assertEquals("zebra", DictionaryPromptPolicy.typedCandidate(state) { false })
    }
}
