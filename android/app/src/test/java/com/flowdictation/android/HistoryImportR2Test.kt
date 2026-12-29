package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * S-3a: history import. The re-import export is the store's own JSON;
 * importing merges with re-id on collision, sorts newest-first and
 * caps at 200 keeping the newest. A file that does not parse refuses
 * before the store is touched.
 */
class HistoryImportR2Test {

    private fun entry(id: Long, timestampMs: Long, text: String = "entry $id") =
        HistoryEntry(id = id, timestampMs = timestampMs, text = text, durationMs = 100, modelId = "parakeet")

    @Test fun roundTripThroughHistoryJsonKeepsEveryField() {
        val original = listOf(
            entry(3, 3_000, "third").copy(originalText = "third raw", notInserted = true, detectedLanguage = "en"),
            entry(2, 2_000, "second"),
            entry(1, 1_000, "first"),
        )
        val parsed = HistoryJson.parse(HistoryJson.format(original))
        val result = HistoryImport.merge(emptyList(), parsed, 200)
        assertEquals(original, result.entries)
        assertEquals(3, result.imported)
        assertEquals(0, result.skippedByCap)
    }

    @Test fun idCollisionsAreReidedInFileOrderAndNothingIsOverwritten() {
        val existing = listOf(entry(5, 5_000, "kept"))
        val incoming = listOf(entry(5, 6_000, "newer"), entry(5, 4_000, "older"), entry(9, 3_000, "free id"))
        val result = HistoryImport.merge(existing, incoming, 200)
        // File order: id 5 collides -> 6; next id 5 collides -> 7; id 9 is free.
        assertEquals(listOf(6L, 5L, 7L, 9L), result.entries.map { it.id })
        assertEquals(listOf("newer", "kept", "older", "free id"), result.entries.map { it.text })
        assertEquals(3, result.imported)
        assertEquals(0, result.skippedByCap)
    }

    @Test fun capKeepsTheNewestTwoHundredAndCountsTheRest() {
        val incoming = (1..250).map { entry(it.toLong(), it * 1_000L) }
        val result = HistoryImport.merge(emptyList(), incoming, 200)
        assertEquals(200, result.entries.size)
        assertEquals(250L, result.entries.first().id)
        assertEquals(51L, result.entries.last().id)
        assertEquals(200, result.imported)
        assertEquals(50, result.skippedByCap)
    }

    @Test fun capCountsOnlyIncomingEntriesItDropped() {
        val existing = (1..150).map { entry(it.toLong(), 1_000_000L + it) }
        val incoming = (151..250).map { entry(it.toLong(), it * 1_000L) }
        val result = HistoryImport.merge(existing, incoming, 200)
        assertEquals(200, result.entries.size)
        assertEquals(50, result.imported)
        assertEquals(50, result.skippedByCap)
        // Every existing entry survives: they are all newer than the imports.
        assertTrue(result.entries.containsAll(existing))
    }

    /** Plain-file [HistoryFileIo] standing in for the AtomicFile production IO. */
    private class PlainFileIo(private val file: File) : HistoryFileIo {
        override fun readTextOrNull(): String? = if (file.exists()) file.readText() else null
        override fun writeText(text: String) { file.writeText(text) }
        override fun delete() { file.delete() }
    }

    @Test fun corruptImportFileRefusesAndTheStoreBytesAreUnchanged() {
        val dir = Files.createTempDirectory("history-import-test").toFile()
        val file = File(dir, "history.json")
        val store = HistoryStore(PlainFileIo(file))
        store.add("already here", 100, "parakeet")
        val before = file.readText()

        // The activity parses first and refuses on any parse failure;
        // the store is only ever called with parsed entries.
        assertThrows(Exception::class.java) { HistoryJson.parse("this is not a history file {{{") }
        assertThrows(Exception::class.java) { HistoryJson.parse("""[{"id":1}, broken]""") }

        assertEquals(before, file.readText())
        assertEquals(listOf("already here"), store.load().map { it.text })
    }

    @Test fun storeImportMergesAndPersists() {
        val dir = Files.createTempDirectory("history-import-test").toFile()
        val file = File(dir, "history.json")
        val store = HistoryStore(PlainFileIo(file))
        val kept = store.add("already here", 100, "parakeet")
        val result = store.importEntries(listOf(entry(kept.id, kept.timestampMs + 1_000, "imported")))
        assertEquals(1, result.imported)
        assertEquals(listOf("imported", "already here"), store.load().map { it.text })
        assertTrue(store.load().first().id != kept.id)
    }
}
