package com.flowdictation.android

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 13, wave 2 — mobile UI/UX lane, CONTINUATION receipts (the
 * recovery lane's own items, after reconstructing the predecessor's
 * MobileUiUxR13Wave2Test items). Same seams and standard: measured word
 * cuts with every fact preserved (keywords pinned), a named
 * inconsistency unified to the app's majority name, and a literal
 * replaced by the shared string for the same state. None of these
 * strings is pinned verbatim by an existing test (checked against
 * SettingsCopyBatchBTest / DictationFlowCopyBatchCTest).
 */
class MobileUiUxR13Wave2ContinuationTest {

    private fun resFile(path: String): File = sequenceOf(
        File("src/main/$path"),
        File("app/src/main/$path"),
        File("../app/src/main/$path"),
    ).firstOrNull(File::isFile) ?: error("$path not found from ${File(".").absolutePath}")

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

    // -- Word cuts (before -> after; every fact kept, pinned).

    @Test fun manualClipboardExplanationWordCut() {
        val text = strings.getValue("manual_clipboard_explanation")
        // Round 15 (G1): the broken sentence in this explanation was
        // repaired; the repair runs 49 words, not the old 47.
        assertEquals(49, words(text))
        for (fact in listOf("typing into another app fails", "copies your words to the clipboard",
            "does not copy", "wait in Pellin", "tap Copy", "clears after about a minute")) {
            assertTrue("manual_clipboard_explanation lost '$fact'", text.contains(fact))
        }
    }

    @Test fun vocabularyImportDoorsWordCut() {
        val text = strings.getValue("vocabulary_import_doors")
        assertEquals(37, words(text))
        for (fact in listOf("Import from Wispr Flow", "Wispr export helper", "JSON transfer file",
            "your computer", "plain text vocabulary file", "one word or phrase per line",
            "Export vocabulary writes")) {
            assertTrue("vocabulary_import_doors lost '$fact'", text.contains(fact))
        }
    }

    @Test fun autoStopNoticeMessageWordCut() {
        val text = strings.getValue("auto_stop_notice_message")
        assertEquals(22, words(text))
        // The format placeholder and every fact survive the cut.
        assertTrue(text.contains("%1\$d seconds of silence"))
        for (fact in listOf("When you pause", "finish your dictation", "Change the wait",
            "turn this off", "in Settings")) {
            assertTrue("auto_stop_notice_message lost '$fact'", text.contains(fact))
        }
    }

    // -- Same concept, one name: the customization page's own title and
    //    every other user-facing surface say "floating microphone";
    //    its floor note alone said "the bubble".

    @Test fun alphaFloorNoteSaysFloatingMicrophone() {
        val text = strings.getValue("bubble_customization_alpha_floor_note")
        assertEquals(
            "The floating microphone never fades past 35% visible, so you can always find it.",
            text,
        )
        assertFalse(text.contains("The bubble"))
        // Control: the page title is the shared name.
        assertEquals("Customize floating microphone", strings["bubble_customization_title"])
    }

    // -- Main disc: the one remaining disc state that still used a
    //    literal. The notification for the same state already reads
    //    R.string.notif_discarding (DictationService).

    @Test fun mainDiscDiscardingNameUsesSharedString() {
        assertEquals("Discarding…", strings["notif_discarding"])
        val main = source("MainActivity.kt")
        assertTrue(main.contains("talk.contentDescription = getString(R.string.notif_discarding)"))
        assertFalse(main.contains("talk.contentDescription = \"Discarding…\""))
        // Control: the service's same-state use of the shared string.
        assertTrue(source("DictationService.kt").contains("getString(R.string.notif_discarding)"))
    }
}
