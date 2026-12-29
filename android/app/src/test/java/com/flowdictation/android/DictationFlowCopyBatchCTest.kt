package com.flowdictation.android

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Batch C (dictation-flow copy/UX pass) receipts at the seams that exist
 * on the JVM: the string resources themselves, the pure presentation /
 * pipeline message constants, and the import-count branch decision.
 * Device-only items (I-044's tap, I-055's target size, the I-080/I-081
 * fades) are verified by code inspection and recorded in the batch report.
 */
class DictationFlowCopyBatchCTest {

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

    @Test fun oneActionNameThroughTheWholeFlow() {
        // I-052: the bubble's finish button joins Main, the notification
        // and the desktop island on "Finish".
        assertEquals("Finish", strings["bubble_done"])
        // I-053: one name for cancelling preparation.
        assertEquals("Cancel preparation", strings["bubble_cancel_preparation"])
        // I-056: the offer uses the store's name, "vocabulary".
        assertEquals("Add ‘%1\$s’ to vocabulary?", strings["dictionary_offer_label"])
    }

    @Test fun sameStateSameSentenceAcrossSurfaces() {
        // I-046: Main's off summary is the Settings status sentence.
        assertEquals("Automatic typing is off.", strings["automatic_typing_main_off"])
        assertEquals(strings["automatic_typing_off"], strings["automatic_typing_main_off"])
        // I-047: the bubble-off state reads identically on Main and in Settings.
        assertEquals("Turn on the floating microphone to dictate.", strings["automatic_typing_main_paused"])
        assertEquals(strings["automatic_typing_main_paused"], strings["automatic_typing_paused"])
    }

    @Test fun deliveryKeptTextUsesOneSentenceShape() {
        // I-059: "saved" was false with history off; "in Pellin to review" is always true.
        assertEquals(
            "The field changed. Your words are in Pellin to review.",
            FormattingPipeline.FIELD_CHANGED_MESSAGE,
        )
        assertEquals(
            "This field is protected. Your words are in Pellin to review.",
            FormattingPipeline.BLOCKED_MESSAGE,
        )
        // I-060: the undo-insert failure toast joins the same family.
        assertEquals(
            "The field changed. Your text is in Pellin to review.",
            strings["bubble_undo_insert_unsafe"],
        )
    }

    @Test fun noModelStatusStatesAFact() {
        // I-042: the status line is not a button label.
        assertEquals(
            "No speech model installed",
            RecorderPresentation.forState(DictState.IDLE, modelReady = false).status,
        )
    }

    @Test fun consentAndImportWordingIsAccurate() {
        // I-074: the stored pair is original vs formatted, not "after your edits".
        assertTrue(strings.getValue("history_notice_message").contains("the original transcript and the formatted text"))
        assertFalse(strings.getValue("history_notice_message").contains("after your edits"))
        // I-072: whose snippets, and what happens to them.
        assertTrue(strings.getValue("wispr_import_instructions").contains("Your Wispr snippets are not imported."))
        // I-071: the generic import names its source.
        assertEquals("Import from a file", strings["vocabulary_import"])
        // I-070: the Boost confession is gone from the vocabulary help.
        assertFalse(strings.getValue("vocabulary_help").contains("Boost"))
        // I-063: the footnote names the style it describes.
        assertEquals(
            "Apps and fields without a style get Gentle: light spacing changes only.",
            strings["app_styles_gentle_note"],
        )
        // I-068: the one flagged words-adding disclosure, verbatim.
        assertEquals("Tap a dictation for actions. Touch and hold to copy it.", strings["history_meta"])
    }

    @Test fun removedStringsStayRemoved() {
        // I-062: the one-word subtitle that repeated the page header.
        assertNull(strings["app_style_for_app"])
        // I-058: the review-card toast no longer uses the bare "copied" string.
        assertNull(strings["copied"])
        // I-070: the dead Boost field's label went with the field.
        assertNull(strings["vocabulary_boost"])
    }

    @Test fun importCountFormsBranchAtExactlyOne() {
        // I-078: (words, corrections) -> resource form.
        assertEquals(ImportCountText.Form.ONE_EACH, ImportCountText.form(1, 1))
        assertEquals(ImportCountText.Form.ONE_WORD, ImportCountText.form(1, 2))
        assertEquals(ImportCountText.Form.ONE_WORD, ImportCountText.form(1, 0))
        assertEquals(ImportCountText.Form.ONE_CORRECTION, ImportCountText.form(2, 1))
        assertEquals(ImportCountText.Form.ONE_CORRECTION, ImportCountText.form(0, 1))
        assertEquals(ImportCountText.Form.PLURAL, ImportCountText.form(2, 2))
        assertEquals(ImportCountText.Form.PLURAL, ImportCountText.form(0, 0))
        assertEquals(ImportCountText.Form.ONE_WORD, ImportCountText.entriesForm(1))
        assertEquals(ImportCountText.Form.PLURAL, ImportCountText.entriesForm(2))
        assertEquals(ImportCountText.Form.PLURAL, ImportCountText.entriesForm(0))
        // The singular resources read correctly at 1 and the plurals are untouched.
        assertEquals("Import 1 entry?", strings["vocabulary_import_title_one"])
        assertEquals("Import %1\$d entries?", strings["vocabulary_import_title"])
        assertEquals("Add 1 word and %1\$d corrections", strings["wispr_import_confirm_one_word"])
        assertEquals("Add %1\$d words and 1 correction", strings["wispr_import_confirm_one_correction"])
        assertEquals("Add 1 word and 1 correction", strings["wispr_import_confirm_one_each"])
        assertEquals("Add %1\$d words and %2\$d corrections", strings["wispr_import_confirm"])
    }
}
