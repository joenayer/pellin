package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BubbleExclusionsTest {
    private val installed = listOf(
        "com.bank" to "Bank", "com.chat" to "Chat", "com.trade" to "TradeDesk", "com.zeta" to "zeta")

    @Test fun excludedLookupHandlesNullAndMembership() {
        assertFalse(BubbleExclusions.isExcluded(null, setOf("com.bank")))
        assertTrue(BubbleExclusions.isExcluded("com.bank", setOf("com.bank")))
        assertFalse(BubbleExclusions.isExcluded("com.chat", setOf("com.bank")))
    }

    @Test fun recentAppsComeFirstInTheirOrder() {
        val rows = BubbleExclusions.rows(
            recent = listOf("com.trade", "com.chat"), installed = installed,
            ownPackage = "com.flowdictation.android.preview", excluded = emptySet())
        assertEquals(listOf("com.trade", "com.chat", "com.bank", "com.zeta"), rows.map { it.packageName })
        assertTrue(rows[0].recent && rows[1].recent)
        assertFalse(rows[2].recent)
    }

    @Test fun uninstalledRecentAppsAndOwnPackageAreSkipped() {
        val rows = BubbleExclusions.rows(
            recent = listOf("com.gone", "com.flowdictation.android.preview", "com.chat"),
            installed = installed + ("com.flowdictation.android.preview" to "Pellin"),
            ownPackage = "com.flowdictation.android.preview", excluded = emptySet())
        assertEquals("com.chat", rows.first().packageName)
        assertTrue(rows.none { it.packageName == "com.flowdictation.android.preview" })
        assertTrue(rows.none { it.packageName == "com.gone" })
    }

    @Test fun restIsSortedByLabelAndExclusionStateIsCarried() {
        val rows = BubbleExclusions.rows(
            recent = emptyList(), installed = installed,
            ownPackage = "com.own", excluded = setOf("com.zeta", "com.bank"))
        assertEquals(listOf("com.bank", "com.chat", "com.trade", "com.zeta"), rows.map { it.packageName })
        assertTrue(rows.first { it.packageName == "com.bank" }.excluded)
        assertTrue(rows.first { it.packageName == "com.zeta" }.excluded)
        assertFalse(rows.first { it.packageName == "com.chat" }.excluded)
    }

    @Test fun duplicatesBetweenRecentAndInstalledAppearOnce() {
        val rows = BubbleExclusions.rows(
            recent = listOf("com.chat", "com.chat"), installed = installed,
            ownPackage = "com.own", excluded = emptySet())
        assertEquals(1, rows.count { it.packageName == "com.chat" })
    }

    @Test fun rowsCarryCategorySuppression() {
        val rows = BubbleExclusions.rows(
            recent = emptyList(),
            installed = listOf("com.venmo" to "Venmo", "com.chat" to "Chat"),
            ownPackage = "com.own", excluded = emptySet(),
            allowed = emptySet(), excludedCategories = setOf(BubbleCategories.FINANCE_ID))
        val venmo = rows.first { it.packageName == "com.venmo" }
        assertEquals(BubbleCategories.FINANCE, venmo.category)
        assertEquals(BubbleAppOverride.NONE, venmo.override)
        assertTrue(venmo.suppressedByCategory)
        val chat = rows.first { it.packageName == "com.chat" }
        assertFalse(chat.suppressedByCategory)
    }

    @Test fun allowedOverrideClearsCategorySuppressionOnTheRow() {
        val rows = BubbleExclusions.rows(
            recent = emptyList(),
            installed = listOf("com.venmo" to "Venmo"),
            ownPackage = "com.own", excluded = emptySet(),
            allowed = setOf("com.venmo"), excludedCategories = setOf(BubbleCategories.FINANCE_ID))
        val venmo = rows.single()
        assertEquals(BubbleAppOverride.ALLOWED, venmo.override)
        assertFalse(venmo.suppressedByCategory)
    }

    @Test fun excludedRowReportsTheExcludedOverride() {
        val rows = BubbleExclusions.rows(
            recent = emptyList(),
            installed = listOf("com.venmo" to "Venmo"),
            ownPackage = "com.own", excluded = setOf("com.venmo"),
            allowed = emptySet(), excludedCategories = setOf(BubbleCategories.FINANCE_ID))
        val venmo = rows.single()
        assertEquals(BubbleAppOverride.EXCLUDED, venmo.override)
        assertTrue(venmo.excluded)
        assertFalse(venmo.suppressedByCategory)
    }
}
