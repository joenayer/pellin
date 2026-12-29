package com.flowdictation.android

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G17 (Round 15, Stream G): every bubble category row carries its
 * consequence in plain language — what being on does, in one line,
 * naming the bubble and the apps it stays out of.
 */
class BubbleCategoryConsequenceR15Test {

    @Test fun everyCategoryHasAPlainConsequence() {
        for (category in BubbleCategories.ALL) {
            assertTrue("${category.id} has no consequence", category.consequence.isNotBlank())
            assertTrue(
                "${category.id} consequence must name the effect",
                category.consequence.contains("bubble never appears"),
            )
        }
    }

    @Test fun consequencesNameTheirApps() {
        assertTrue(BubbleCategories.FINANCE.consequence.contains("finance and banking"))
        assertTrue(BubbleCategories.SECURITY.consequence.contains("password managers"))
    }

    @Test fun numberFieldsConsequenceIsPlainToo() {
        assertTrue(
            BubbleExclusionsActivity.NUMBER_FIELDS_CONSEQUENCE.contains("number fields"),
        )
    }
}
