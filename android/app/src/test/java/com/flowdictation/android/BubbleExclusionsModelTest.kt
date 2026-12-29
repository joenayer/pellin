package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Parity for [BubbleExclusionsModel]: the prebuilt model the exclusions
 * page renders from must produce exactly the rows [BubbleExclusions.rows]
 * produces for the same snapshot and the same prefs state, and its filter
 * must keep exactly the rows [AppListFilter.filter] keeps. If these ever
 * diverge, the rebuilt page would show a different list than the old one.
 */
class BubbleExclusionsModelTest {

    private val own = "com.flowdictation.android.preview"

    private data class Fixture(
        val name: String,
        val recent: List<String>,
        val installed: List<Pair<String, String>>,
    )

    private val fixtures = listOf(
        Fixture(
            "basic",
            recent = listOf("com.trade", "com.chat"),
            installed = listOf(
                "com.bank" to "Bank", "com.chat" to "Chat",
                "com.trade" to "TradeDesk", "com.zeta" to "zeta"),
        ),
        Fixture(
            "recents with uninstalled, own package and repeats",
            recent = listOf("com.gone", own, "com.chat", "com.chat", "com.gone"),
            installed = listOf(
                "com.bank" to "Bank", "com.chat" to "Chat",
                own to "Pellin", "com.zeta" to "zeta"),
        ),
        Fixture(
            "duplicate labels differing only by case",
            recent = emptyList(),
            installed = listOf(
                "com.one" to "Chat", "com.two" to "chat",
                "com.three" to "CHAT", "com.four" to "Alpha"),
        ),
        Fixture(
            "category apps, curated and keyword fallback",
            recent = listOf("com.venmo"),
            installed = listOf(
                "com.venmo" to "Venmo",
                "com.example.bankapp" to "My Bank",
                "com.chat" to "Chat",
                "com.onepassword.android" to "1Password"),
        ),
        Fixture("empty", recent = emptyList(), installed = emptyList()),
        Fixture(
            "recents only, nothing else installed",
            recent = listOf("com.chat"),
            installed = listOf("com.chat" to "Chat"),
        ),
        Fixture(
            "unsorted mixed-case labels",
            recent = emptyList(),
            installed = listOf(
                "com.z" to "zebra", "com.a" to "Apple",
                "com.m" to "mango", "com.b" to "Banana"),
        ),
    )

    private val states: List<Triple<Set<String>, Set<String>, Set<String>>> = listOf(
        Triple(emptySet(), emptySet(), emptySet()),
        Triple(setOf("com.bank", "com.chat"), emptySet(), emptySet()),
        Triple(emptySet(), setOf("com.venmo", "com.chat"), setOf(BubbleCategories.FINANCE_ID)),
        Triple(setOf("com.venmo"), setOf("com.venmo"), setOf(BubbleCategories.FINANCE_ID)),
        Triple(
            setOf("com.example.bankapp"),
            setOf("com.onepassword.android"),
            setOf(BubbleCategories.FINANCE_ID, BubbleCategories.SECURITY_ID)),
        Triple(emptySet(), emptySet(), setOf(BubbleCategories.SECURITY_ID)),
    )

    @Test fun entriesMatchBubbleExclusionsRowsExactlyForAllFixturesAndStates() {
        for (fixture in fixtures) {
            val model = BubbleExclusionsModel(fixture.recent, fixture.installed, own)
            for ((excluded, allowed, categories) in states) {
                val expected = BubbleExclusions.rows(
                    recent = fixture.recent, installed = fixture.installed, ownPackage = own,
                    excluded = excluded, allowed = allowed, excludedCategories = categories)
                val actual = model.entries(excluded, allowed, categories)
                assertEquals(
                    "fixture=${fixture.name} excluded=$excluded allowed=$allowed cats=$categories",
                    expected, actual)
            }
        }
    }

    @Test fun overlayPrecedenceExcludedBeatsAllowedBeatsCategory() {
        val model = BubbleExclusionsModel(
            recent = emptyList(),
            installed = listOf("com.venmo" to "Venmo"),
            ownPackage = own)
        val both = model.entries(
            excluded = setOf("com.venmo"), allowed = setOf("com.venmo"),
            excludedCategories = setOf(BubbleCategories.FINANCE_ID)).single()
        assertEquals(BubbleAppOverride.EXCLUDED, both.override)
        assertTrue(both.excluded)
        assertFalse(both.suppressedByCategory)

        val allowedOnly = model.entries(
            excluded = emptySet(), allowed = setOf("com.venmo"),
            excludedCategories = setOf(BubbleCategories.FINANCE_ID)).single()
        assertEquals(BubbleAppOverride.ALLOWED, allowedOnly.override)
        assertFalse(allowedOnly.excluded)
        assertFalse(allowedOnly.suppressedByCategory)

        val categoryOnly = model.entries(
            excluded = emptySet(), allowed = emptySet(),
            excludedCategories = setOf(BubbleCategories.FINANCE_ID)).single()
        assertEquals(BubbleAppOverride.NONE, categoryOnly.override)
        assertFalse(categoryOnly.excluded)
        assertTrue(categoryOnly.suppressedByCategory)
        assertEquals(BubbleCategories.FINANCE, categoryOnly.category)
    }

    @Test fun orderingRecentsFirstThenCaseInsensitiveByLabel() {
        val model = BubbleExclusionsModel(
            recent = listOf("com.z"),
            installed = listOf(
                "com.z" to "zebra", "com.a" to "Apple",
                "com.m" to "mango", "com.b" to "Banana"),
            ownPackage = own)
        val rows = model.entries(emptySet(), emptySet(), emptySet())
        assertEquals(listOf("com.z", "com.a", "com.b", "com.m"), rows.map { it.packageName })
        assertTrue(rows.first().recent)
        assertTrue(rows.drop(1).none { it.recent })
    }

    @Test fun filterMatchesAppListFilterForAllFixturesAndQueries() {
        val queries = listOf(
            "", "   ", "BANK", "bank", "com.", "com.zet", "no such app",
            " trade ", "tRaDe", "ha", "a", "k com", "my bank", "CHAT")
        for (fixture in fixtures) {
            val model = BubbleExclusionsModel(fixture.recent, fixture.installed, own)
            val entries = model.entries(emptySet(), emptySet(), emptySet())
            for (query in queries) {
                assertEquals(
                    "fixture=${fixture.name} query='$query'",
                    AppListFilter.filter(entries, query),
                    model.filter(entries, query))
            }
        }
    }

    @Test fun filterBlankQueryReturnsEntriesUnchanged() {
        val model = BubbleExclusionsModel(
            recent = emptyList(),
            installed = listOf("com.bank" to "Bank", "com.chat" to "Chat"),
            ownPackage = own)
        val entries = model.entries(emptySet(), emptySet(), emptySet())
        assertEquals(entries, model.filter(entries, ""))
        assertEquals(entries, model.filter(entries, "   "))
    }

    @Test fun modelExposesTheSnapshotItWasBuiltFrom() {
        val installed = listOf("com.bank" to "Bank", "com.chat" to "Chat")
        val model = BubbleExclusionsModel(listOf("com.chat"), installed, own)
        assertEquals(installed, model.installedApps)
    }
}
