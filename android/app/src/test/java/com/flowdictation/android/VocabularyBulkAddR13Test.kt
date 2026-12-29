package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * R13 regression: bulk-add duplicate detection keyed on the raw line,
 * but [VocabularyText.normalize] collapses whitespace runs — so two
 * lines that normalize to the same term ("my  word" / "my word"), or a
 * line that normalizes onto an existing term, were both counted as new.
 * The caller's save validates the whole list and threw, failing the
 * entire bulk add instead of counting the duplicate as [VocabularyBulkAdd]
 * promises.
 */
class VocabularyBulkAddR13Test {
    @Test fun whitespaceVariantsOfOneTermAreDuplicatesWithinTheList() {
        val plan = VocabularyBulkAdd.plan(emptyList(), "my  word\nmy word")
        assertEquals(listOf("my word"), plan.added.map { it.term })
        assertEquals(1, plan.duplicateCount)
        assertEquals(0, plan.invalidCount)
    }

    @Test fun whitespaceVariantOfAnExistingTermIsADuplicateNotAnAdd() {
        val existing = listOf(VocabularyEntry("my word"))
        val plan = VocabularyBulkAdd.plan(existing, "my  word\nOther")
        assertEquals(listOf("Other"), plan.added.map { it.term })
        assertEquals(1, plan.duplicateCount)
    }

    @Test fun tabVariantOfAnExistingAliasIsADuplicate() {
        val existing = listOf(VocabularyEntry("NorthStar", listOf("north star")))
        val plan = VocabularyBulkAdd.plan(existing, "north\tstar")
        assertEquals(0, plan.added.size)
        assertEquals(1, plan.duplicateCount)
    }
}
