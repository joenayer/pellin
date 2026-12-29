package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppListFilterTest {
    private val installed = listOf(
        "com.bank" to "Bank", "com.chat" to "Chat",
        "com.trade" to "TradeDesk", "com.zeta" to "zeta",
    )

    private fun rows(excluded: Set<String> = emptySet()) = BubbleExclusions.rows(
        recent = emptyList(), installed = installed, ownPackage = "com.own", excluded = excluded)

    @Test fun blankQueryKeepsEveryRowInOrder() {
        val all = rows()
        assertEquals(all, AppListFilter.filter(all, ""))
        assertEquals(all, AppListFilter.filter(all, "   "))
    }

    @Test fun labelMatchIgnoresCase() {
        val hits = AppListFilter.filter(rows(), "tRaDe")
        assertEquals(listOf("com.trade"), hits.map { it.packageName })
    }

    @Test fun packageNameMatchFindsAppsWhoseLabelDiffers() {
        val hits = AppListFilter.filter(rows(), "com.zet")
        assertEquals(listOf("com.zeta"), hits.map { it.packageName })
    }

    @Test fun queryMatchingNothingKeepsNothing() {
        assertTrue(AppListFilter.filter(rows(), "no such app").isEmpty())
    }

    @Test fun oneQueryCanMatchSeveralRows() {
        // "a" appears in Bank, Chat and TradeDesk (and in every package name).
        val hits = AppListFilter.filter(rows(), "ha")
        assertEquals(listOf("com.chat"), hits.map { it.packageName })
        val byPackage = AppListFilter.filter(rows(), "com.")
        assertEquals(4, byPackage.size)
    }

    @Test fun toggleWhileFilteredAppliesToTheRowsOwnPackage() {
        // The page's switch writes by package name, so filtering can
        // only change WHICH rows are visible, never where a write lands:
        // filter down to one row, flip its switch, and exactly that app —
        // not the app at that position in the full list — is excluded.
        val visible = AppListFilter.filter(rows(), "trade")
        assertEquals(listOf("com.trade"), visible.map { it.packageName })

        val excludedAfterToggle = setOf(visible.single().packageName)
        val rebuilt = rows(excluded = excludedAfterToggle)
        assertTrue(rebuilt.first { it.packageName == "com.trade" }.excluded)
        assertTrue(rebuilt.filter { it.packageName != "com.trade" }.none { it.excluded })
    }

    @Test fun filteringPreservesRowState() {
        val all = rows(excluded = setOf("com.bank"))
        val hits = AppListFilter.filter(all, "bank")
        assertEquals(1, hits.size)
        assertTrue(hits.single().excluded)
        assertEquals("Bank", hits.single().label)
    }
}
