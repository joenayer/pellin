package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Round 5: the Settings search index — coverage and matching. */
class SettingsIndexTest {

    @Test fun everyPageIsReachableFromSearch() {
        val pages = SettingsIndex.entries.map { it.page }.toSet()
        listOf(
            ModelSettingsActivity::class.java,
            SettingsDictationActivity::class.java,
            SettingsTypingActivity::class.java,
            AppStylesActivity::class.java,
            BubbleCustomizationActivity::class.java,
            BubbleControlsActivity::class.java,
            BubbleExclusionsActivity::class.java,
            VocabularyActivity::class.java,
            SnippetsActivity::class.java,
            SettingsSoundActivity::class.java,
            SettingsAppearanceActivity::class.java,
            SettingsPrivacyActivity::class.java,
            AppLockActivity::class.java,
            SettingsAboutActivity::class.java,
            SettingsAdvancedActivity::class.java,
        ).forEach { page -> assertTrue("$page missing from the index", page in pages) }
    }

    @Test fun blankQueryMatchesNothing() {
        assertTrue(SettingsIndex.search("").isEmpty())
        assertTrue(SettingsIndex.search("   ").isEmpty())
    }

    @Test fun searchFindsSettingsByNameAndKeyword() {
        assertEquals(
            listOf(SettingsPrivacyActivity::class.java),
            SettingsIndex.search("retention").map { it.page },
        )
        assertTrue(SettingsIndex.search("pin").any { it.page == AppLockActivity::class.java })
        assertTrue(SettingsIndex.search("colour").any { it.page == SettingsAppearanceActivity::class.java })
        assertTrue(SettingsIndex.search("language").any { it.page == ModelSettingsActivity::class.java })
    }

    @Test fun theRowKeptForAPageIsTheBestNamedMatch() {
        // "Keep original text" only lists "retention" as an alias; the
        // row for the Privacy page must be the setting actually named
        // for the word typed.
        assertEquals(
            "History retention",
            SettingsIndex.search("retention").first().name,
        )
    }

    @Test fun multiWordQueriesNeedEveryWord() {
        assertTrue(SettingsIndex.search("delete history").isNotEmpty())
        assertTrue(SettingsIndex.search("delete banana").isEmpty())
    }

    @Test fun everyEntryHasANameAndKeywords() {
        SettingsIndex.entries.forEach { entry ->
            assertTrue(entry.name.isNotBlank())
            assertTrue(entry.keywords.isNotBlank())
        }
    }
}
