package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R13 (wave 2): Settings search ranked substring-only matches as name
 * matches, so a short query's letters hiding inside a longer word
 * ("pin" inside "typing") outranked the setting that lists the word
 * itself. Whole-word matches now rank first; substring matches still
 * match, so nothing that was findable is lost.
 */
class SettingsSearchRankingR13Test {

    @Test fun pinSurfacesAppLockFirst() {
        val results = SettingsIndex.search("pin")
        assertEquals(AppLockActivity::class.java, results.first().page)
        assertEquals("App lock", results.first().name)
    }

    @Test fun pinStillFindsTheTypingPage() {
        // The substring matches are demoted, not removed.
        assertTrue(SettingsIndex.search("pin").any { it.page == SettingsTypingActivity::class.java })
    }

    @Test fun retentionStillSurfacesHistoryRetentionFirst() {
        assertEquals("History retention", SettingsIndex.search("retention").first().name)
    }

    @Test fun partialWordPrefixStillMatches() {
        // "colo" is not a whole word anywhere; it must keep finding Colour.
        assertTrue(SettingsIndex.search("colo").any { it.page == SettingsAppearanceActivity::class.java })
    }
}
