package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppStylesListTest {
    private val own = "com.flowdictation.android.preview"
    private val installed = mapOf(
        "com.whatsapp" to "WhatsApp",
        "com.google.android.gm" to "Gmail",
        "org.thoughtcrime.securesms" to "Signal",
        "com.example.notes" to "Quiet Notes",
        "com.android.chrome" to "Chrome",
    )

    @Test fun recentAppsComeFirstThenInstalledKnownAppsAlphabetically() {
        val rows = AppStyles.listRows(listOf("com.android.chrome", "com.google.android.gm"), own, installed::get)
        assertEquals(listOf("com.android.chrome", "com.google.android.gm", "org.thoughtcrime.securesms", "com.whatsapp"), rows.map { it.first })
        assertEquals(listOf("Chrome", "Gmail", "Signal", "WhatsApp"), rows.map { it.second })
    }

    @Test fun unresolvedPackagesNeverAppearEvenWhenRecentOrKnown() {
        val rows = AppStyles.listRows(listOf("com.example.unknownapp", "com.whatsapp"), own, installed::get)
        assertEquals(listOf("com.whatsapp", "com.google.android.gm", "org.thoughtcrime.securesms"), rows.map { it.first })
        assertTrue(rows.none { it.first == "com.microsoft.teams" })
    }

    @Test fun ownPackageAndTestPackagesAreExcluded() {
        val labels = installed + mapOf(own to "Wren Preview", "$own.test" to "Wren Preview Test", "com.flowdictation.android" to "Wren")
        val rows = AppStyles.listRows(listOf(own, "$own.test", "com.flowdictation.android", "com.example.notes"), own, labels::get)
        assertEquals(listOf("com.example.notes", "com.google.android.gm", "org.thoughtcrime.securesms", "com.whatsapp"), rows.map { it.first })
    }

    @Test fun duplicatesAndBlankLabelsAreDropped() {
        val labels = installed + mapOf("com.blank" to "  ")
        val rows = AppStyles.listRows(listOf("com.whatsapp", "com.whatsapp", "com.blank"), own, labels::get)
        assertEquals(1, rows.count { it.first == "com.whatsapp" })
        assertTrue(rows.none { it.first == "com.blank" })
    }

    @Test fun listLabelNamesTheSiteStyleForBrowsersOnly() {
        // B3-10: the list has no page host, so a browser row must not
        // assert the no-host fallback (Gentle) as the rule — its real
        // style is decided by the site. Every other app keeps the
        // automaticStyle label the row has always shown.
        assertEquals("Site style or Gentle", AppStyles.listAutomaticLabel("com.android.chrome"))
        assertEquals("Site style or Gentle", AppStyles.listAutomaticLabel("org.mozilla.firefox"))
        assertEquals("Message", AppStyles.listAutomaticLabel("com.whatsapp"))
        assertEquals("Email", AppStyles.listAutomaticLabel("com.google.android.gm"))
        assertEquals("Gentle", AppStyles.listAutomaticLabel("com.example.unknown"))
        // The resolution itself is untouched: with no host a browser
        // still resolves to Gentle; only the list's wording changed.
        assertEquals(WritingStyle.GENTLE, AppStyles.automaticStyle("com.android.chrome"))
    }

    @Test fun nothingInstalledGivesAnEmptyList() {
        assertEquals(emptyList<Pair<String, String>>(), AppStyles.listRows(listOf("com.whatsapp"), own) { null })
    }
}
