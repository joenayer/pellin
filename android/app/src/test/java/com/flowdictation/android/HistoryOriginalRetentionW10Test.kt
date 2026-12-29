package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * SEED-11 (store half): a history entry saved while "Keep the original
 * words too" is off stores no original text. The save paths pass an
 * empty original in that case; the store's encoding makes the absence
 * real — the `originalText` key is omitted from the file, and an
 * absent key reads back as empty, never as a manufactured copy of the
 * final text. Entries saved earlier (key present) are untouched.
 */
class HistoryOriginalRetentionW10Test {

    /** Plain-file [HistoryFileIo] standing in for the AtomicFile production IO. */
    private class PlainFileIo(private val file: File) : HistoryFileIo {
        override fun readTextOrNull(): String? =
            if (file.exists()) file.readText() else null
        override fun writeText(text: String) {
            file.writeText(text)
        }
        override fun delete() {
            file.delete()
        }
    }

    private fun storeIn(dir: File): Pair<HistoryStore, File> {
        val file = File(dir, "history.json")
        return HistoryStore(PlainFileIo(file)) to file
    }

    private fun tempDir(): File = Files.createTempDirectory("history-original-test").toFile()

    @Test
    fun off_newEntryStoresNoOriginal() {
        val (store, file) = storeIn(tempDir())
        // What the save paths pass when the switch is off.
        val entry = store.add("final words", 100, "parakeet", originalText = "")

        assertEquals("", store.load().first { it.id == entry.id }.originalText)
        // The absence is on disk, not a stored copy of the final text.
        assertFalse(file.readText().contains("originalText"))
    }

    @Test
    fun on_newEntryKeepsOriginalAsBefore() {
        val (store, file) = storeIn(tempDir())
        val entry = store.add("final words", 100, "parakeet", originalText = "raw words")

        assertEquals("raw words", store.load().first { it.id == entry.id }.originalText)
        assertTrue(file.readText().contains("originalText"))
        assertTrue(file.readText().contains("raw words"))
    }

    @Test
    fun oldEntriesUnaffectedByNewNoOriginalEntries() {
        val (store, file) = storeIn(tempDir())
        // A file in the pre-SEED-11 shape: every entry carries its original.
        file.writeText(
            """[{"id": 7, "timestampMs": 1000, "text": "old final", "durationMs": 5, """ +
                """"modelId": "parakeet", "originalText": "old raw", "notInserted": false}]""",
        )
        val added = store.add("new final", 100, "parakeet", originalText = "")

        val loaded = store.load()
        assertEquals("old raw", loaded.first { it.id == 7L }.originalText)
        assertEquals("", loaded.first { it.id == added.id }.originalText)
        // The old entry's original is still in the file after the save.
        assertTrue(file.readText().contains("old raw"))
    }

    @Test
    fun absentOriginalKeyReadsAsNoOriginalNotFinalText() {
        val (store, file) = storeIn(tempDir())
        file.writeText(
            """[{"id": 9, "timestampMs": 1000, "text": "only final", "durationMs": 5, """ +
                """"modelId": "parakeet", "notInserted": false}]""",
        )
        assertEquals("", store.load().single().originalText)
    }

    @Test
    fun searchSkipsEntriesWithNoOriginalButStillMatchesFinalText() {
        val noOriginal = HistoryEntry(
            id = 1, timestampMs = 1, text = "polished words", durationMs = 1,
            modelId = "m", originalText = "",
        )
        val withOriginal = HistoryEntry(
            id = 2, timestampMs = 2, text = "other words", durationMs = 1,
            modelId = "m", originalText = "secret raw phrase",
        )
        val entries = listOf(noOriginal, withOriginal)

        // A phrase that exists only as another entry's original matches
        // that entry alone; the no-original entry never matches on a
        // manufactured original.
        assertEquals(listOf(withOriginal), HistoryText.search(entries, "secret raw"))
        // The no-original entry still matches on its final text.
        assertEquals(listOf(noOriginal), HistoryText.search(entries, "polished"))
    }
}
