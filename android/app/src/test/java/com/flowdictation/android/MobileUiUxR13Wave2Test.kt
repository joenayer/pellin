package com.flowdictation.android

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 13, wave 2 — mobile UI/UX lane receipts at the seams the JVM can
 * reach (the SettingsCopyBatchB / DictationFlowCopyBatchC pattern):
 * the string resources themselves, the layout XML, and the activity /
 * service sources for the code-built surfaces. Every item is an
 * accessibility defect removed, a measured word cut with every fact
 * preserved (keywords pinned), a named inconsistency unified to the
 * name the rest of the app already uses, or a status string that named
 * a control which does not exist.
 */
class MobileUiUxR13Wave2Test {

    private fun resFile(path: String): File = sequenceOf(
        File("src/main/$path"),
        File("app/src/main/$path"),
        File("../app/src/main/$path"),
    ).firstOrNull(File::isFile) ?: error("$path not found from ${File(".").absolutePath}")

    private fun layout(name: String): String = resFile("res/layout/$name").readText()

    private fun source(name: String): String =
        resFile("java/com/flowdictation/android/$name").readText()

    private val strings: Map<String, String> by lazy {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(resFile("res/values/strings.xml"))
        val nodes = doc.getElementsByTagName("string")
        val map = mutableMapOf<String, String>()
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            map[node.attributes.getNamedItem("name").nodeValue] =
                decodeEscapes(node.textContent)
        }
        map
    }

    private fun decodeEscapes(raw: String): String =
        Regex("""\\u([0-9a-fA-F]{4})""").replace(raw) {
            it.groupValues[1].toInt(16).toChar().toString()
        }.replace("\\n", "\n").replace("\\'", "'")

    private fun words(text: String): Int =
        text.replace("\n", " ").split(Regex("\\s+")).count { it.isNotEmpty() }

    // -- Controls: the shared names the unifications point AT must not move.

    @Test fun sharedNamesStayPinned() {
        assertEquals("Finish", strings["bubble_done"])
        assertEquals("Cancel preparation", strings["bubble_cancel_preparation"])
        assertEquals("Discard", strings["bubble_discard_action"])
        assertEquals("Pause", strings["bubble_pause_action"])
        assertEquals("Resume", strings["bubble_resume_action"])
        assertEquals("Start recording", strings["bubble_start"])
        assertEquals("Hold to talk", strings["hold_to_talk"])
        assertEquals("Transcribing…", strings["transcribing"])
        assertEquals("Turn off floating microphone", strings["disable_bubble"])
        assertEquals("Show original", strings["show_original"])
        assertEquals("Selected", strings["colour_scheme_selected"])
        assertEquals("Dictation language", strings["language_label"])
        assertEquals("Pause before stopping", strings["auto_stop_pause_label"])
        assertEquals("How long to keep history", strings["history_retention_label"])
    }

    // -- Stale control names: no "Insert" control exists anywhere in the app.

    @Test fun reviewMessageNamesNoInsertControl() {
        assertEquals("Review your words in Pellin.", ReviewBeforeInsertPolicy.REVIEW_MESSAGE)
        assertFalse(ReviewBeforeInsertPolicy.REVIEW_MESSAGE.contains("Insert"))
        // The message the pipeline actually delivers for a held take.
        val settings = PipelineSettings(
            formatting = true, commands = true, cleanup = false, reviewBeforeInsert = true,
        )
        val destination = Destination(
            "com.example.app",
            FieldClassification(FieldKind.PROSE, true),
            WritingStyle.NOTES, textBefore = "", textAfter = "",
        )
        val result = FormattingPipeline.run(
            "Hello there. See you soon.", emptyList(), settings, destination,
        )
        assertEquals(FormattingEngine.Disposition.REVIEW_ONLY, result.disposition)
        assertEquals("Review your words in Pellin.", result.message)
    }

    @Test fun reviewExplanationNamesNoInsertControl() {
        val text = strings.getValue("review_before_insert_explanation")
        assertFalse(text.contains("Insert"))
        assertEquals(
            "When this is on, automatic typing does not type your words into the other app. " +
                "Each dictation waits in Pellin for you to review it. This applies in every app.",
            text,
        )
        assertEquals(30, words(text))
    }

    // -- Word cuts (before -> after word counts; every fact kept, pinned).

    @Test fun languageAutoHelpWordCut() {
        val text = strings.getValue("language_auto_help")
        assertEquals(22, words(text))
        for (fact in listOf("Auto", "detect the language", "Whisper Base", "multilingual", "English-only", "English")) {
            assertTrue("language_auto_help lost '$fact'", text.contains(fact))
        }
    }

    @Test fun devConsentWordCut() {
        val text = strings.getValue("dev_consent_message")
        assertEquals(54, words(text))
        for (fact in listOf("which features were used", "which app you dictated into", "crashes or failures",
            "never records your dictation or audio", "Nothing is sent automatically",
            "Report a Bug", "Share diagnostics", "when the app closed and why")) {
            assertTrue("dev_consent_message lost '$fact'", text.contains(fact))
        }
    }

    @Test fun reportBugHelpWordCut() {
        val text = strings.getValue("report_bug_help")
        assertEquals(30, words(text))
        for (fact in listOf("email or sharing app", "addressed to the developer",
            "nothing is sent until you send it there", "App version and device", "below your words")) {
            assertTrue("report_bug_help lost '$fact'", text.contains(fact))
        }
    }

    @Test fun overlayRemovedWordCut() {
        val text = strings.getValue("bubble_off_overlay_permission_removed")
        assertEquals(20, words(text))
        for (fact in listOf("floating microphone is off", "overlay permission was removed",
            "Open Pellin", "turn it on again")) {
            assertTrue("bubble_off_overlay_permission_removed lost '$fact'", text.contains(fact))
        }
    }

    @Test fun autoStopExplanationWordCut() {
        val text = strings.getValue("auto_stop_explanation")
        assertEquals(57, words(text))
        for (fact in listOf("finishes by itself", "pause you choose", "tap Finish",
            "Shorter pauses are fine", "ends the whole dictation", "Phrase splitting is separate",
            "while you talk", "no speech yet does not stop by itself")) {
            assertTrue("auto_stop_explanation lost '$fact'", text.contains(fact))
        }
    }

    @Test fun historyNoticeWordCut() {
        val text = strings.getValue("history_notice_message")
        assertEquals(52, words(text))
        for (fact in listOf("the original transcript and the formatted text", "Nothing is sent anywhere",
            "Turn history off now", "any time in Settings", "stops new entries",
            "already saved stay until you delete them")) {
            assertTrue("history_notice_message lost '$fact'", text.contains(fact))
        }
    }

    @Test fun livePreviewExplanationWordCut() {
        val text = strings.getValue("live_preview_explanation")
        assertEquals(79, words(text))
        for (fact in listOf("under the floating microphone", "main screen", "preview only",
            "tap Finish", "never typed, saved or sent anywhere", "recommended Parakeet model",
            "while you talk", "they show no preview")) {
            assertTrue("live_preview_explanation lost '$fact'", text.contains(fact))
        }
    }

    @Test fun onlyMyVoiceNotAvailableWordCut() {
        val text = strings.getValue("only_my_voice_not_available")
        assertEquals(27, words(text))
        for (fact in listOf("voice checking is not available yet", "dictation works as usual",
            "Nothing is filtered", "voice check", "saved profile")) {
            assertTrue("only_my_voice_not_available lost '$fact'", text.contains(fact))
        }
    }

    @Test fun wisprInstructionsWordCut() {
        val text = strings.getValue("wispr_import_instructions")
        assertEquals(34, words(text))
        for (fact in listOf("Wispr export helper", "Windows computer", "transfer file",
            "this phone", "choose it here", "Words and corrections are added",
            "snippets are not imported")) {
            assertTrue("wispr_import_instructions lost '$fact'", text.contains(fact))
        }
    }

    @Test fun appLockPhraseCutOnBothLockScreens() {
        val intro = layout("activity_app_lock.xml")
        assertTrue(intro.contains("Bubble dictation is never locked."))
        assertFalse(intro.contains("Dictation from the bubble"))
        val gate = layout("activity_app_lock_gate.xml")
        assertTrue(gate.contains("Bubble dictation still works while the app is locked."))
        assertFalse(gate.contains("Dictation from the bubble"))
    }

    @Test fun voiceNotesEmptyWordCut() {
        val text = "No voice notes yet. Record one and its words are written up in the background."
        assertEquals(15, words(text))
        assertTrue(layout("activity_voice_notes.xml").contains(text))
        // The activity restates the layout's empty text to restore it
        // after the load-error text: the two copies stay one wording.
        assertTrue(source("VoiceNotesActivity.kt").contains(text))
    }

    // -- Same action / concept, one name.

    @Test fun mainOriginalButtonSaysShowOriginal() {
        val main = layout("activity_main.xml")
        // The button block for btn_original: visible text now equals its
        // own contentDescription and the dialog title (R.string.show_original).
        val block = main.substringAfter("@+id/btn_original").substringBefore("/>")
        assertTrue(block.contains("android:text=\"Show original\""))
        assertTrue(block.contains("android:contentDescription=\"@string/show_original\""))
    }

    @Test fun pinHintsAgreeOnDigits() {
        assertTrue(layout("activity_app_lock_gate.xml").contains("android:hint=\"4–8 digits\""))
        assertFalse(layout("activity_app_lock_gate.xml").contains("4–8 digit PIN"))
        assertTrue(source("AppLockActivity.kt").contains("hint = \"4–8 digits\""))
        assertTrue(source("AppLockActivity.kt").contains("\"A PIN is 4 to 8 digits.\""))
    }

    @Test fun bubbleCopyToastUsesTheMajorityCopyLine() {
        val bubble = source("BubbleManager.kt")
        assertTrue(bubble.contains(
            "\"Copied. Paste into your app within a minute \\u2014 the copy then clears.\""))
        assertFalse(bubble.contains("\"Copied. Paste within a minute"))
        // The five other copy sites keep the same long form (control).
        assertTrue(source("HistoryActivity.kt").contains(
            "\"Copied. Paste into your app within a minute \\u2014 the copy then clears.\""))
    }

    // -- Notification actions: the shared bubble action names, no literals.

    @Test fun notificationFinishSlotUsesSharedStrings() {
        val service = source("DictationService.kt")
        assertTrue(service.contains("getString(R.string.bubble_cancel_preparation)"))
        assertTrue(service.contains("getString(R.string.bubble_done)"))
    }

    @Test fun notificationDiscardUsesSharedString() {
        assertTrue(source("DictationService.kt").contains("getString(R.string.bubble_discard_action)"))
    }

    @Test fun notificationPauseResumeUsesSharedStrings() {
        val service = source("DictationService.kt")
        assertTrue(service.contains("getString(R.string.bubble_pause_action)"))
        assertTrue(service.contains("getString(R.string.bubble_resume_action)"))
    }

    @Test fun notificationIdleActionSaysTurnOffNotHide() {
        val service = source("DictationService.kt")
        // The action persists bubbleEnabled = false (handleSetBubble) —
        // the same state the Main switch and the disable_bubble string
        // call turning off, not hiding.
        assertTrue(service.contains("getString(R.string.disable_bubble)"))
        assertFalse(service.contains("\"Hide microphone\""))
    }

    // -- Main record disc: state names come from the shared strings.

    @Test fun mainDiscIdleNamesUseSharedStrings() {
        val main = source("MainActivity.kt")
        assertTrue(main.contains("getString(R.string.hold_to_talk)"))
        assertTrue(main.contains("getString(R.string.bubble_start)"))
    }

    @Test fun mainDiscPreparingNameUsesSharedString() {
        assertTrue(source("MainActivity.kt").contains("getString(R.string.bubble_cancel_preparation)"))
    }

    @Test fun mainDiscRecordingNameUsesSharedString() {
        assertTrue(source("MainActivity.kt").contains("getString(R.string.bubble_done)"))
    }

    @Test fun mainDiscTranscribingNameUsesSharedString() {
        assertTrue(source("MainActivity.kt").contains("getString(R.string.transcribing)"))
    }

    @Test fun mainPauseControlUsesSharedStrings() {
        val main = source("MainActivity.kt")
        assertTrue(main.contains("getString(R.string.bubble_pause_action)"))
        assertTrue(main.contains("getString(R.string.bubble_resume_action)"))
    }

    // -- Accessibility descriptions.

    @Test fun modelPageProgressHasTheSharedDescription() {
        val model = layout("activity_model_settings.xml")
        val block = model.substringAfter("@+id/model_import_progress").substringBefore("/>")
        assertTrue(block.contains(
            "android:contentDescription=\"Speech model download progress\""))
        // Control: Main's setup progress keeps the same name.
        assertTrue(layout("activity_main.xml").contains(
            "android:contentDescription=\"Speech model download progress\""))
    }

    @Test fun customizationSlidersSayFloatingMicrophone() {
        val page = source("BubbleCustomizationActivity.kt")
        assertTrue(page.contains("contentDescription = \"Floating microphone transparency\""))
        assertTrue(page.contains("contentDescription = \"Floating microphone size\""))
        assertFalse(page.contains("Floating bubble transparency"))
        assertFalse(page.contains("Floating button visible size"))
        // The page's own title is the shared name (control).
        assertEquals("Customize floating microphone", strings["bubble_customization_title"])
    }

    @Test fun customizationSwatchesAnnounceSelected() {
        val page = source("BubbleCustomizationActivity.kt")
        assertTrue(page.contains("R.string.colour_scheme_selected"))
        assertTrue(page.contains("\"Colour: \${swatch.name}, "))
    }

    @Test fun customizationPreviewDescriptionUsesPlainLabels() {
        val page = source("BubbleCustomizationActivity.kt")
        // J2/J3 fixed the visible labels to drop raw dp and hex codes;
        // the preview's description now uses the same two plain labels.
        assertTrue(page.contains(
            "BubbleCustomizationPolicy.sizeLabel(controls.bubbleSizeDp)"))
        assertTrue(page.contains(
            "BubbleCustomizationPolicy.colourNameLabel(controls.discColor)"))
        assertFalse(page.contains("\${controls.bubbleSizeDp} dp"))
    }

    @Test fun languagePickDescriptionNamesItsLabel() {
        val page = source("ModelSettingsActivity.kt")
        assertTrue(page.contains("contentDescription = \"\${getString(R.string.language_label)}: \$text\""))
    }

    @Test fun autoStopPauseDescriptionNamesItsLabel() {
        val page = source("SettingsDictationActivity.kt")
        assertTrue(page.contains(
            "contentDescription = \"\${getString(R.string.auto_stop_pause_label)}: \$text\""))
    }

    @Test fun historyRetentionDescriptionNamesItsLabel() {
        val page = source("SettingsPrivacyActivity.kt")
        assertTrue(page.contains(
            "contentDescription = \"\${getString(R.string.history_retention_label)}: \$text\""))
    }

    // -- RSI: list rows as one screen-reader stop (the Insights D9 pattern).

    @Test fun rsiVoiceNoteRowsAreOneScreenReaderStop() {
        assertTrue(source("VoiceNotesActivity.kt").contains("view.contentDescription ="))
    }

    @Test fun rsiHistoryRowsAreOneScreenReaderStop() {
        assertTrue(source("HistoryActivity.kt").contains("view.contentDescription ="))
    }
}
