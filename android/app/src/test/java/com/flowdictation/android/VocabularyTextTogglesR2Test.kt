package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * R2-BUG-03: the portable vocabulary text format dropped the I-087
 * per-rule toggles, so an export/import (the documented migration path)
 * silently reset them to on/on.
 */
class VocabularyTextTogglesR2Test {

    @Test fun roundTripPreservesBothTogglesOff() {
        val entries = listOf(
            VocabularyEntry("NorthStar", listOf("north star"), 2.0, preserveCase = false, stripTrailingPunctuation = false),
        )
        assertEquals(entries, VocabularyText.parse(VocabularyText.format(entries)))
    }

    @Test fun roundTripPreservesEachToggleIndependently() {
        val entries = listOf(
            VocabularyEntry("Acme", emptyList(), 1.5, preserveCase = false, stripTrailingPunctuation = true),
            VocabularyEntry("Beta", emptyList(), 1.5, preserveCase = true, stripTrailingPunctuation = false),
        )
        assertEquals(entries, VocabularyText.parse(VocabularyText.format(entries)))
    }

    @Test fun defaultFlagsFormatIsByteIdenticalToBefore() {
        assertEquals(
            "Acme |  | 1.5\n",
            VocabularyText.format(listOf(VocabularyEntry("Acme"))),
        )
        assertEquals(
            "NorthStar | north star | 2.0\n",
            VocabularyText.format(listOf(VocabularyEntry("NorthStar", listOf("north star"), 2.0))),
        )
    }

    @Test fun fileWithoutFourthFieldKeepsTodaysDefaults() {
        assertEquals(
            listOf(VocabularyEntry("Acme", listOf("ack me"), 2.0)),
            VocabularyText.parse("Acme | ack me | 2.0\n"),
        )
    }
}
