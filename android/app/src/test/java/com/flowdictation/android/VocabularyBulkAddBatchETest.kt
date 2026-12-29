package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * SC-D6 port: dictionary bulk-add. One entry per line, pasted or from a
 * file; LF and CRLF give identical results; duplicates — against existing
 * entries and within the list itself — are counted and reported, never
 * silently dropped or re-added.
 */
class VocabularyBulkAddBatchETest {

    private val existing = listOf(
        VocabularyEntry("NorthStar", listOf("north star")),
        VocabularyEntry("café"),
    )

    @Test
    fun lfCrlfAndCrGiveIdenticalResults() {
        val lf = "Quokka\nWombat\nQuokka\n"
        val crlf = "Quokka\r\nWombat\r\nQuokka\r\n"
        val cr = "Quokka\rWombat\rQuokka\r"
        val fromLf = VocabularyBulkAdd.plan(existing, lf)
        assertEquals(fromLf, VocabularyBulkAdd.plan(existing, crlf))
        assertEquals(fromLf, VocabularyBulkAdd.plan(existing, cr))
        assertEquals(listOf("Quokka", "Wombat"), fromLf.added.map { it.term })
    }

    @Test
    fun duplicatesWithinTheListAreCountedOnce() {
        val plan = VocabularyBulkAdd.plan(existing, "Quokka\nquokka\nQUOKKA\nWombat")
        assertEquals(listOf("Quokka", "Wombat"), plan.added.map { it.term })
        assertEquals(2, plan.duplicateCount)
    }

    @Test
    fun duplicatesAgainstExistingEntriesAreCountedNotReadded() {
        // Case-insensitive against terms and against an entry's spoken aliases.
        val plan = VocabularyBulkAdd.plan(existing, "northstar\nNORTH STAR\nCafé\nNewword")
        assertEquals(listOf("Newword"), plan.added.map { it.term })
        assertEquals(3, plan.duplicateCount)
    }

    @Test
    fun blankLinesAreIgnoredAndExistingEntriesArePreserved() {
        val plan = VocabularyBulkAdd.plan(existing, "\n  \nQuokka\n\n")
        assertEquals(listOf("Quokka"), plan.added.map { it.term })
        assertEquals(0, plan.duplicateCount)
        val merged = existing + plan.added
        assertEquals(listOf("NorthStar", "café", "Quokka"), merged.map { it.term })
    }

    @Test
    fun linesThatCannotBeTermsAreCountedSeparately() {
        // Commas and | are separators in the portable format, so a line
        // carrying one can never become a term; it is reported, not mangled.
        val plan = VocabularyBulkAdd.plan(existing, "Smith, John\nterm | alias\nGoodword")
        assertEquals(listOf("Goodword"), plan.added.map { it.term })
        assertEquals(2, plan.invalidCount)
        assertEquals(0, plan.duplicateCount)
    }

    @Test
    fun addedEntriesArePlainTermsWithDefaultBehaviour() {
        val plan = VocabularyBulkAdd.plan(emptyList(), "Quokka")
        val entry = plan.added.single()
        assertEquals(VocabularyEntry("Quokka"), entry)
    }
}
