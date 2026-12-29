package com.flowdictation.android

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G3 (Round 15, Stream G): settings search completeness. Every leaf
 * setting is reachable by the plain-language name its row displays,
 * and the obvious synonyms land on the right page too ("beep" →
 * Dictation sounds on the Sound page).
 */
class SettingsIndexCoverageR15Test {

    private fun assertReachable(query: String, page: Class<*>) {
        val pages = SettingsIndex.search(query).map { it.page }
        assertTrue("'$query' should reach $page, got $pages", page in pages)
    }

    @Test fun everyLeafIsReachableByItsDisplayName() {
        // Dictation page rows, by the words on the rows.
        assertReachable("Free memory after", SettingsDictationActivity::class.java)
        assertReachable("Stop automatically when I pause", SettingsDictationActivity::class.java)
        assertReachable("Show words as I speak", SettingsDictationActivity::class.java)
        // Typing page rows.
        assertReachable("Copy to clipboard only when I tap Copy", SettingsTypingActivity::class.java)
        assertReachable("Review before inserting", SettingsTypingActivity::class.java)
        assertReachable("Floating microphone", SettingsTypingActivity::class.java)
        // Privacy page rows.
        assertReachable("Keep the original words too", SettingsPrivacyActivity::class.java)
        assertReachable("How long to keep history", SettingsPrivacyActivity::class.java)
        // Exclusions page rows.
        assertReachable("Number fields", BubbleExclusionsActivity::class.java)
        assertReachable("Bubble categories", BubbleExclusionsActivity::class.java)
        // Bubble controls rows.
        assertReachable("Transparency", BubbleControlsActivity::class.java)
        assertReachable("Touch and hold", BubbleControlsActivity::class.java)
        // Sound page rows (Stream E's feedback rows, named here only).
        assertReachable("Dictation sounds", SettingsSoundActivity::class.java)
        assertReachable("Vibration", SettingsSoundActivity::class.java)
    }

    @Test fun synonymsReachTheRightPage() {
        assertReachable("beep", SettingsSoundActivity::class.java)
        assertReachable("haptics", SettingsSoundActivity::class.java)
        assertReachable("password managers", BubbleExclusionsActivity::class.java)
        assertReachable("finance", BubbleExclusionsActivity::class.java)
        assertReachable("overlay", SettingsTypingActivity::class.java)
    }

    @Test fun theDisplayNameRowIsTheRowKeptForItsPage() {
        // One row per page survives a search; for the display name of
        // the auto-stop row, the surviving Dictation row is that row.
        val first = SettingsIndex.search("Stop automatically when I pause").first()
        assertTrue(first.page == SettingsDictationActivity::class.java)
    }
}
