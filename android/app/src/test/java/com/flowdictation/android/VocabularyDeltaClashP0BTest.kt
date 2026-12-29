package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.fail
import org.junit.Test

/**
 * P0-B FIX 1: the vocabulary persist seam must validate only the delta of
 * a write, so a snippet clash that pre-dates the R3-09 rule (possible
 * because only 1 of 5 write paths enforced it before) cannot freeze all
 * vocabulary editing. The seam function under test is
 * [VocabularyText.requireNoNewSnippetClash]: `previous` is the currently
 * persisted list (the legacy clash is pre-seeded there) and `entries` is
 * the list the write would persist — exactly what `VocabularyStore.save`
 * passes after loading the persisted list itself.
 */
class VocabularyDeltaClashP0BTest {

    // The persisted list, with the legacy clash inside it: the term
    // "NorthStar" equals the snippet trigger "northstar" (any case).
    private val legacyClash = VocabularyEntry("NorthStar", listOf("north star"))
    private val unrelated = VocabularyEntry("Acme")
    private val persisted = listOf(legacyClash, unrelated)
    private val triggers = listOf("northstar", "my email")

    @Test fun resavingThePersistedListUnchangedPassesDespiteTheLegacyClash() {
        VocabularyText.requireNoNewSnippetClash(persisted, persisted, triggers)
    }

    @Test fun deletingAnUnrelatedWordSucceedsDespiteTheLegacyClash() {
        // (a) delete() persists the remaining list, which still contains
        // the clash; the deletion itself adds/changes nothing.
        VocabularyText.requireNoNewSnippetClash(persisted, listOf(legacyClash), triggers)
    }

    @Test fun deletingTheClashingWordItselfSucceeds() {
        VocabularyText.requireNoNewSnippetClash(persisted, listOf(unrelated), triggers)
    }

    @Test fun addingAnUnrelatedWordSucceedsDespiteTheLegacyClash() {
        // (b)
        VocabularyText.requireNoNewSnippetClash(
            persisted, persisted + VocabularyEntry("Zebra"), triggers,
        )
    }

    @Test fun changingAnUnrelatedWordSucceedsDespiteTheLegacyClash() {
        // A boost-only edit of an untouched-by-the-clash entry is a delta
        // entry, but a clean one: the write proceeds.
        VocabularyText.requireNoNewSnippetClash(
            persisted, listOf(legacyClash, unrelated.copy(boost = 2.0)), triggers,
        )
    }

    @Test fun addingAWordThatClashesWithASnippetTriggerStillFails() {
        // (c) Same exception type and message as the whole-list check.
        val error = assertThrows(IllegalArgumentException::class.java) {
            VocabularyText.requireNoNewSnippetClash(
                persisted, persisted + VocabularyEntry("Post", listOf("My Email")), triggers,
            )
        }
        assertEquals("The phrase 'My Email' is already used by a snippet.", error.message)
    }

    @Test fun editingTheClashingWordToACleanValueSucceeds() {
        // (d)
        VocabularyText.requireNoNewSnippetClash(
            persisted,
            listOf(VocabularyEntry("Polaris", listOf("north star")), unrelated),
            triggers,
        )
    }

    @Test fun editingTheClashingWordIntoAnotherClashStillFails() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            VocabularyText.requireNoNewSnippetClash(
                persisted,
                listOf(VocabularyEntry("NORTHSTAR"), unrelated),
                triggers,
            )
        }
        assertEquals("The phrase 'NORTHSTAR' is already used by a snippet.", error.message)
    }

    @Test fun cleanStoreBehavesExactlyAsTheWholeListCheckDid() {
        // (e) On a clean persisted list the delta is everything the write
        // adds or changes, so today's refusals still refuse and today's
        // passes still pass.
        val clean = listOf(unrelated)
        VocabularyText.requireNoNewSnippetClash(clean, clean + VocabularyEntry("Zebra"), triggers)
        try {
            VocabularyText.requireNoNewSnippetClash(
                clean, clean + VocabularyEntry("NorthStar"), triggers,
            )
            fail("a new clashing entry was accepted on a clean store")
        } catch (error: IllegalArgumentException) {
            assertEquals("The phrase 'NorthStar' is already used by a snippet.", error.message)
        }
        // Editing a clean entry into a clash is a new clash: refused.
        assertThrows(IllegalArgumentException::class.java) {
            VocabularyText.requireNoNewSnippetClash(
                clean, listOf(VocabularyEntry("My Email")), triggers,
            )
        }
        // No triggers: nothing can clash.
        VocabularyText.requireNoNewSnippetClash(clean, clean + VocabularyEntry("NorthStar"), emptyList())
    }

    // ---- FIX 2c helper: the counts-only clash tally for the export ----

    @Test fun clashCountTalliesEveryCollidingTermAndAliasCaseInsensitively() {
        // Term "NorthStar" hits "northstar"; alias "north star" hits
        // "North Star": two colliding spellings.
        assertEquals(
            2,
            VocabularyText.countSnippetClashes(
                listOf(legacyClash, unrelated), listOf("NORTHSTAR", "North Star"),
            ),
        )
        // Only the term collides here.
        assertEquals(1, VocabularyText.countSnippetClashes(persisted, triggers))
    }

    @Test fun clashCountIsZeroWhenNothingCollides() {
        assertEquals(0, VocabularyText.countSnippetClashes(listOf(unrelated), triggers))
        assertEquals(0, VocabularyText.countSnippetClashes(persisted, emptyList()))
        assertEquals(0, VocabularyText.countSnippetClashes(emptyList(), triggers))
    }
}
