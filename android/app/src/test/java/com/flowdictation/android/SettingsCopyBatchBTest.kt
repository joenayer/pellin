package com.flowdictation.android

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Batch B (Settings copy pass) receipts at the seams that exist on the JVM:
 * the string resources themselves (renames, and every explanation whose
 * body must equal its prior visible text verbatim), the pure model-label
 * and download-dialog builders in [ModelCatalog], and the diagnostics
 * timing-visibility decision.
 */
class SettingsCopyBatchBTest {

    private val strings: Map<String, String> by lazy {
        val file = sequenceOf(
            File("src/main/res/values/strings.xml"),
            File("app/src/main/res/values/strings.xml"),
            File("../app/src/main/res/values/strings.xml"),
        ).firstOrNull(File::isFile) ?: error("strings.xml not found from ${File(".").absolutePath}")
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val map = mutableMapOf<String, String>()
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            val name = node.attributes.getNamedItem("name").nodeValue
            map[name] = decodeEscapes(node.textContent)
        }
        map
    }

    /** Android string resources write some characters as \uXXXX escapes. */
    private fun decodeEscapes(raw: String): String =
        Regex("""\\u([0-9a-fA-F]{4})""").replace(raw) {
            it.groupValues[1].toInt(16).toChar().toString()
        }.replace("\\n", "\n").replace("\\'", "'")

    @Test fun renamedLabelsUseTheShorterForms() {
        assertEquals("Automatic typing", strings["automatic_typing_switch"])
        assertEquals("Suggest vocabulary words from my edits", strings["learn_edits"])
        assertEquals("Pause setup", strings["model_cancel"])
        assertEquals("The floating microphone will not appear in these apps.", strings["bubble_exclusions_help"])
        // I-026: the row help that repeated its own title is gone.
        assertNull(strings["bubble_exclusions_row_help"])
        // I-010: the two always-visible automatic-typing lines are gone
        // from the resources; their replacement is the explanation below.
        assertNull(strings["automatic_typing_help"])
        assertNull(strings["automatic_typing_disclosure"])
    }

    @Test fun verbatimExplanationsEqualTheirPriorVisibleText() {
        // I-014 (phrase splitting), I-016 (only my voice), I-017 (meeting
        // speakers), I-018 (bubble diagnostics), I-025 (exclusions
        // categories + number fields), I-019 (colour): the ⓘ bodies are
        // the exact texts that used to be printed in full.
        assertEquals(
            "Unbroken speech is cut into phrases at a quiet moment, so the wait after Stop stays short. " +
                "Relaxed or Off keeps phrases whole; the wait after Stop grows, and long phrases use more memory.",
            strings["phrase_splitter_help"])
        assertEquals(
            "When a voice profile is saved, dictation that clearly is not your voice is not transcribed. " +
                "Your voice profile stays on this phone and is never uploaded.",
            strings["only_my_voice_help"])
        assertEquals(
            "For a finished voice note, find who spoke when and write a speaker-labelled transcript, entirely on this phone. " +
                "The first use downloads about 42 MB of extra speech models. Notes up to 30 minutes. " +
                "Speakers are labelled Speaker 1, Speaker 2, and so on; naming people from enrolled voice profiles comes later.",
            strings["meeting_speakers_help"])
        assertEquals(
            // D3-08: extended with the per-phrase trace sentence — the
            // same switch also records those traces, and the old verbatim
            // expectation is updated to the new wording for that reason.
            "Records why the floating microphone did or did not appear: which app, and which check failed. " +
                "For each spoken phrase it also records length, loudness, word count, and whether the phrase was kept — never the words themselves. " +
                "Kept only on this phone, only while this is on. Turning it off clears the recorded checks and phrases. " +
                "Counts of how often checks ran are kept until the app is closed.",
            strings["dev_diagnostics_help"])
        assertEquals(
            "Whole kinds of apps the bubble stays out of. A per-app choice below always wins over a category.",
            strings["bubble_categories_help"])
        assertEquals(
            "Amounts, card numbers and PIN pads — fields you type numbers into, in any app.",
            strings["bubble_number_fields_help"])
        assertEquals("Listening looks the same in every scheme.", strings["colour_scheme_help"])
        // I-013 (hold to talk): verbatim too.
        assertEquals(
            "Release to finish. When off, tap to start and finish. The floating microphone has its own setting.",
            strings["hold_help"])
    }

    @Test fun newExplanationsMatchTheCandidateWording() {
        assertEquals(
            "Pellin types your dictation into the text field you tapped, using Android Accessibility. " +
                "Audio and text stay on this phone. Password fields are skipped. " +
                "If typing fails, your words stay in Pellin to copy.",
            strings["automatic_typing_explanation"])
        assertEquals(
            // SEED-6: the explanation now covers the Off / Light /
            // Standard presets, with before/after examples whose
            // outputs CleanupStylePresetsTest pins against the real
            // pipeline, so the wording below is the shipped text.
            "How much Pellin tidies your words after you speak.\n\n" +
                "Off: your words stay as you said them.\n" +
                "Light: removes “um”, “uh”, “erm” and sentence starters like “so basically”. Repeated words and restarts stay.\n" +
                "Standard: Light, and also repairs restarts you cut off, applies small corrections you mark with “no” or “I mean”, and tidies spacing. Repeated words stay as you said them.\n\n" +
                "Light example:\n" +
                "Before: “Um, I think, uh, we should go.”\n" +
                "After: “I think we should go.”\n\n" +
                "Standard example:\n" +
                "Before: “I was— I was going to call you.”\n" +
                "After: “I was going to call you.”\n\n" +
                "Check your text before using it.",
            strings["cleanup_explanation"])
        assertEquals(
            "Say “new line” or “new paragraph” for line breaks. Say “comma”, “period”, “full stop”, “question mark”, " +
                "“exclamation mark”, “semicolon”, “colon” or “ellipsis” for punctuation. " +
                // S-6 (D-077): the list grows from 11 to 14 names — the
                // three delete commands ship in this batch.
                "Say “scratch that” to remove the last sentence. " +
                "Say “delete last sentence”, “delete last word” or “delete last line” to remove part of what you just said.",
            strings["spoken_commands_explanation"])
        assertEquals(
            "Keeps up to 200 dictations on this phone. Turning it off stops new entries; entries already saved stay " +
                "until you delete them. Pellin is not included in Android backups.",
            strings["history_help"])
        assertEquals("Raises the volume of quiet speech before it is transcribed.",
            strings["boost_quiet_explanation"])
        assertEquals("Picks up speech at a lower volume. It may also pick up quiet background sounds.",
            strings["sensitive_vad_explanation"])
        assertEquals(
            "When you fix a dictated word, Pellin may offer to add it to your vocabulary. Nothing is added without your tap.",
            strings["learn_edits_explanation"])
        assertEquals(
            "Turn an app off here and the floating microphone will not appear in it. Dictation inside Pellin itself is unaffected.",
            strings["bubble_exclusions_explanation"])
        assertEquals("While listening, hold the floating microphone to pause. Tap to resume.",
            strings["bubble_pause_explanation"])
        assertEquals("Auto fade makes the microphone fainter until you speak.",
            strings["bubble_transparency_explanation"])
    }

    @Test fun firstRunCardStatesTheSpaceRequirement() {
        // I-039: numbers unchanged (483 MB / 1.8 GB); the requirement now
        // reads as a requirement.
        val body = strings["model_setup_body"] ?: error("model_setup_body missing")
        assertTrue(body.contains("About 483 MB to download. Keep about 1.8 GB free to install."))
    }

    @Test fun downloadSizeMbRoundsUpAndKeepsUnknownAtZero() {
        assertEquals(483L, ModelCatalog.downloadSizeMb(482_468_385))
        assertEquals(119L, ModelCatalog.downloadSizeMb(118_071_777))
        assertEquals(0L, ModelCatalog.downloadSizeMb(0))
    }

    @Test fun pickerLabelShowsDownloadSizeOnlyForUninstalledModels() {
        // I-035: uninstalled with a known archive size renders the size;
        // unknown size renders none; installed renders unchanged.
        val parakeet = ModelCatalog.spec(ModelCatalog.RECOMMENDED_MODEL_ID)!!
        assertEquals(
            "NVIDIA Parakeet TDT 0.6B v2 int8 (recommended) — 483 MB download (not installed)",
            ModelCatalog.pickerLabel(parakeet, installed = false))
        assertEquals(parakeet.displayName, ModelCatalog.pickerLabel(parakeet, installed = true))
        val moonshine = ModelCatalog.spec("moonshine-tiny-en-int8")!!
        assertEquals("Moonshine Tiny (not installed)",
            ModelCatalog.pickerLabel(moonshine, installed = false))
    }

    @Test fun moonshineNameCarriesNoParenthetical() {
        // I-036.
        assertEquals("Moonshine Tiny", ModelCatalog.spec("moonshine-tiny-en-int8")!!.displayName)
    }

    @Test fun downloadConfirmationOmitsTheSizeClauseWhenUnknown() {
        // I-034: never "Download: 0 MB." — the clause is omitted, and the
        // installed size uses the "on this phone" phrasing (I-037).
        val moonshine = ModelCatalog.spec("moonshine-tiny-en-int8")!!
        val message = ModelCatalog.downloadConfirmationMessage(moonshine)
        assertFalse(message.contains("Download:"))
        assertFalse(message.contains("Download: 0 MB"))
        assertTrue(message.contains("About 120 MB on this phone."))
        val parakeet = ModelCatalog.spec(ModelCatalog.RECOMMENDED_MODEL_ID)!!
        val parakeetMessage = ModelCatalog.downloadConfirmationMessage(parakeet)
        assertTrue(parakeetMessage.contains("About 661 MB on this phone. Download: 483 MB."))
    }

    @Test fun timingLinesFollowTheDiagnosticsGate() {
        // I-030: diagnostics off ⇒ timing lines GONE; on ⇒ VISIBLE.
        assertFalse(DiagnosticsVisibilityPolicy.timingLinesVisible(devDiagnosticsEnabled = false))
        assertTrue(DiagnosticsVisibilityPolicy.timingLinesVisible(devDiagnosticsEnabled = true))
    }
}
