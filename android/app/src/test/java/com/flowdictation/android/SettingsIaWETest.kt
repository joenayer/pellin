package com.flowdictation.android

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Settings IA receipts at the seams the JVM can reach.
 *
 * Round 4, W-E pinned: the model block is a page, not a section of the
 * Settings root; the Floating microphone row opens the bubble's own
 * customization page; no root control was dropped.
 *
 * Round 5 (the flagship rebuild) supersedes the root's shape: the
 * mega-scroll is gone, home is doors only (plus search), and every
 * control lives on its subject page. The Round-4 promises that still
 * hold are kept verbatim; the dropped-control promise is re-pinned
 * across the union of the home and page layouts, and the new shape
 * gets its own pins.
 */
class SettingsIaWETest {

    private fun resFile(path: String): File = sequenceOf(
        File("src/main/$path"),
        File("app/src/main/$path"),
        File("../app/src/main/$path"),
    ).firstOrNull(File::isFile) ?: error("$path not found from ${File(".").absolutePath}")

    private fun mainFile(path: String): File = sequenceOf(
        File("src/main/$path"),
        File("app/src/main/$path"),
        File("../app/src/main/$path"),
    ).firstOrNull(File::isFile) ?: error("$path not found from ${File(".").absolutePath}")

    private val settingsLayout: String by lazy {
        resFile("res/layout/activity_settings.xml").readText()
    }
    private val pageLayouts: Map<String, String> by lazy {
        listOf("typing", "dictation", "sound", "appearance", "privacy", "about", "advanced")
            .associateWith { resFile("res/layout/settings_page_$it.xml").readText() }
    }
    private val allSettingsLayouts: String by lazy {
        settingsLayout + pageLayouts.values.joinToString("\n")
    }
    private val modelLayout: String by lazy {
        resFile("res/layout/activity_model_settings.xml").readText()
    }
    private val manifest: String by lazy { resFile("AndroidManifest.xml").readText() }
    private val settingsSource: String by lazy {
        mainFile("java/com/flowdictation/android/SettingsActivity.kt").readText()
    }
    private val modelSource: String by lazy {
        mainFile("java/com/flowdictation/android/ModelSettingsActivity.kt").readText()
    }

    private val movedModelIds = listOf(
        "rg_models", "tv_model_info", "model_info", "language_pick",
        "model_download", "import_model", "model_import_status",
        "model_cancel", "model_delete",
    )

    @Test fun modelBlockIsGoneFromTheSettingsRoot() {
        for (id in movedModelIds) {
            assertFalse("Settings root must not carry @$id any more", settingsLayout.contains("@+id/$id"))
        }
        // The one door that replaces the block, and its value caption.
        assertTrue(settingsLayout.contains("@+id/model_settings"))
        assertTrue(settingsLayout.contains("@+id/model_current_value"))
    }

    @Test fun modelBlockLivesWholeOnTheModelPage() {
        for (id in movedModelIds) {
            assertTrue("Model page must carry @$id", modelLayout.contains("@+id/$id"))
        }
        assertTrue("Model page needs its back door", modelLayout.contains("@+id/back"))
    }

    @Test fun modelPageIsDeclaredAndSettingsOpensIt() {
        assertTrue(manifest.contains(".ModelSettingsActivity"))
        assertTrue(settingsSource.contains("ModelSettingsActivity::class.java"))
        assertTrue(settingsSource.contains("R.id.model_settings"))
        // The caption names the model in use, read from the catalog by id.
        assertTrue(settingsSource.contains("R.id.model_current_value"))
        assertTrue(settingsSource.contains("ModelCatalog.spec(prefs.modelId)"))
    }

    @Test fun modelCodeMovedNotDuplicated() {
        // The picker and the download / import / delete flows exist only
        // on the model page now; Settings keeps none of them.
        for (needle in listOf("R.id.rg_models", "fun refreshModels", "fun chooseDownload",
            "fun chooseDeleteModel", "fun chooseImport", "R.id.language_pick")) {
            assertFalse("SettingsActivity must not keep $needle", settingsSource.contains(needle))
            assertTrue("ModelSettingsActivity must carry $needle", modelSource.contains(needle))
        }
        // The import request code moved with the flow.
        assertFalse(settingsSource.contains("IMPORT_MODEL"))
        assertTrue(modelSource.contains("IMPORT_MODEL = 91"))
    }

    @Test fun floatingMicrophoneRowOpensTheCustomizationPage() {
        assertTrue(settingsLayout.contains("@+id/bubble_controls"))
        // Opened by class name (the bubble lane builds the class in
        // parallel) and declared so the name resolves when it lands.
        assertTrue(settingsSource.contains("\"com.flowdictation.android.BubbleCustomizationActivity\""))
        assertTrue(manifest.contains(".BubbleCustomizationActivity"))
        // The row's caption names the current appearance.
        assertTrue(settingsLayout.contains("@+id/bubble_appearance_value"))
        assertTrue(settingsSource.contains("R.id.bubble_appearance_value"))
    }

    @Test fun remainingBubbleControlsKeepTheirOwnRow() {
        assertTrue(settingsLayout.contains("@+id/bubble_behaviour"))
        assertTrue(settingsLayout.contains("@+id/bubble_behaviour_value"))
        assertTrue(settingsSource.contains("R.id.bubble_behaviour"))
        // Exactly one Settings route to BubbleControlsActivity remains:
        // the size / touch-and-hold row. The old duplicate door (the
        // "Floating microphone" row opening the same page) is gone.
        assertEquals(1, settingsSource.split("BubbleControlsActivity::class.java").size - 1)
        // Exclusions stay their own row to their own page.
        assertTrue(settingsLayout.contains("@+id/bubble_exclusions"))
        assertTrue(settingsSource.contains("BubbleExclusionsActivity::class.java"))
    }

    @Test fun noControlWasDroppedInTheRebuild() {
        // Round 5 re-pin of the Round-4 promise: every control the old
        // root carried still exists — on the page that owns its subject.
        val kept = listOf(
            "settings_scroll", "back", "automatic_typing_switch", "automatic_typing_status",
            "automatic_typing_settings", "review_before_insert_switch", "manual_clipboard_switch",
            "idle_unload", "formatting_switch", "app_styles", "cleanup_style_group",
            "spoken_commands_switch", "phrase_splitter_group", "auto_stop_switch", "auto_stop_pause",
            "vocabulary", "snippets", "learn_edits_switch", "hold_switch", "boost_quiet_switch",
            "sensitive_vad_switch", "only_my_voice_switch", "only_my_voice_status",
            "delete_voice_profile", "colour_schemes", "theme_mode_group", "history_switch",
            "history_keep_original_switch", "clear_history", "history_retention", "app_permissions",
            "check_updates", "privacy_policy", "report_bug", "app_version", "parakeet_credit",
            "model_load_time", "export_settings", "import_settings", "dev_diagnostics_switch",
            "dev_diagnostics_trace", "dev_diagnostics_clear", "dev_diagnostics_export",
            "meeting_speakers_switch",
        )
        for (id in kept) {
            assertTrue("The rebuild dropped @$id", allSettingsLayouts.contains("@+id/$id"))
        }
    }

    @Test fun homeIsDoorsAndSearchOnly() {
        // No control lives on the home page any more: the doors and the
        // search field are all it carries.
        for (door in listOf("door_dictation", "door_typing", "door_sound", "door_appearance",
            "door_privacy", "door_about", "door_advanced", "settings_search")) {
            assertTrue("Home dropped its @$door", settingsLayout.contains("@+id/$door"))
        }
        for (control in listOf("formatting_switch", "automatic_typing_switch", "history_switch",
            "colour_schemes", "dev_diagnostics_switch", "clear_history")) {
            assertFalse("Home must not carry the control @$control",
                settingsLayout.contains("@+id/$control"))
        }
    }

    @Test fun everySettingsPageIsDeclared() {
        for (page in listOf(".SettingsDictationActivity", ".SettingsTypingActivity",
            ".SettingsSoundActivity", ".SettingsAppearanceActivity", ".SettingsPrivacyActivity",
            ".SettingsAboutActivity", ".SettingsAdvancedActivity",
            ".AppLockActivity", ".AppLockGateActivity")) {
            assertTrue("$page missing from the manifest", manifest.contains(page))
        }
    }

    @Test fun pagesCarryTheirOwnControls() {
        // One spot id per page proves the subject landed where its door says.
        assertTrue(pageLayouts.getValue("dictation").contains("@+id/cleanup_style_group"))
        assertTrue(pageLayouts.getValue("typing").contains("@+id/automatic_typing_switch"))
        assertTrue(pageLayouts.getValue("typing").contains("@+id/app_styles"))
        assertTrue(pageLayouts.getValue("sound").contains("@+id/only_my_voice_switch"))
        assertTrue(pageLayouts.getValue("appearance").contains("@+id/colour_schemes"))
        assertTrue(pageLayouts.getValue("privacy").contains("@+id/app_lock"))
        assertTrue(pageLayouts.getValue("privacy").contains("@+id/export_settings"))
        assertTrue(pageLayouts.getValue("about").contains("@+id/report_bug"))
        assertTrue(pageLayouts.getValue("advanced").contains("@+id/dev_diagnostics_switch"))
    }

    @Test fun orphansGotHomes() {
        // Phone permissions live with Automatic typing now, the page
        // whose subject they serve.
        assertTrue(pageLayouts.getValue("typing").contains("@+id/app_permissions"))
        // Export / import sit under the Backup heading on Privacy and data.
        val privacy = pageLayouts.getValue("privacy")
        val backupHeader = privacy.indexOf("@string/backup_group")
        val export = privacy.indexOf("@+id/export_settings")
        assertTrue("Backup header should precede export_settings", backupHeader in 0 until export)
    }

    @Test fun mainOpensTheTypingPageDirectly() {
        val main = mainFile("java/com/flowdictation/android/MainActivity.kt").readText()
        assertTrue(main.contains("SettingsTypingActivity::class.java"))
        assertFalse("the scroll-to hack must stay dead",
            main.contains("EXTRA_SCROLL_TO_AUTOMATIC_TYPING"))
    }

    @Test fun newStringsSayWhatTheRowsOpen() {
        val strings = resFile("res/values/strings.xml").readText()
        assertTrue(strings.contains(
            "<string name=\"bubble_size_hold_title\">Microphone size and touch and hold</string>"))
        assertTrue(strings.contains("<string name=\"backup_group\">Backup</string>"))
        // The model row keeps the specific existing label, not a generic one.
        assertTrue(strings.contains("<string name=\"model_label\">Speech model</string>"))
    }
}
