package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * BUG-06: one corrupt history entry silently wiped the entire history on
 * the next dictation — load() conflated "no file" with "file unreadable"
 * (both read as empty), and add/update/delete saved the derived (empty)
 * contents back over the file. The store now follows the VocabularyStore
 * rule: missing file = empty; unreadable file = visible failure, and every
 * mutation refuses to save over it.
 */
class HistoryStoreCorruptFileTest {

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

    private fun tempDir(): File = Files.createTempDirectory("history-store-test").toFile()

    @Test
    fun missingFileBehavesAsEmptyAndAcceptsAdds() {
        val (store, file) = storeIn(tempDir())
        assertTrue(store.load().isEmpty())

        val entry = store.add("hello", 1_000, "parakeet")
        assertEquals("hello", entry.text)
        assertTrue(file.exists())
        assertEquals(listOf("hello"), store.load().map { it.text })
    }

    @Test
    fun corruptFileRefusesEveryMutationAndKeepsItsBytes() {
        val (store, file) = storeIn(tempDir())
        val corrupt = "this is not json {{{"
        file.writeText(corrupt)

        assertThrows(IllegalStateException::class.java) { store.load() }
        assertThrows(IllegalStateException::class.java) { store.add("new", 1, "parakeet") }
        assertThrows(IllegalStateException::class.java) { store.update(1L, "edited") }
        assertThrows(IllegalStateException::class.java) { store.delete(1L) }

        // The proof: the damaged file was NOT overwritten by any of them.
        assertEquals(corrupt, file.readText())
    }

    @Test
    fun oneBadEntryPoisonsTheFileNotTheWholeHistory() {
        val (store, file) = storeIn(tempDir())
        // Valid array shape, one malformed entry: parse fails as a whole.
        file.writeText("""[{"id":1,"text":"ok"}, broken]""")
        assertThrows(IllegalStateException::class.java) { store.add("new", 1, "parakeet") }
        assertTrue(file.readText().contains("broken"))
    }

    @Test
    fun healthyFileRoundTripsExactlyAsBefore() {
        val (store, _) = storeIn(tempDir())
        val first = store.add("first", 100, "parakeet", originalText = "first raw")
        val second = store.add("second", 200, "parakeet")
        assertEquals(listOf(second.id, first.id), store.load().map { it.id })

        assertTrue(store.update(first.id, "first edited"))
        val afterUpdate = store.load()
        assertEquals("first edited", afterUpdate.first { it.id == first.id }.text)
        // update preserves the raw original, as before.
        assertEquals("first raw", afterUpdate.first { it.id == first.id }.originalText)

        store.delete(second.id)
        assertEquals(listOf(first.id), store.load().map { it.id })
    }

    @Test
    fun endedByAutoStopRoundTripsAndDefaultsFalseForOlderFiles() {
        val (store, file) = storeIn(tempDir())
        val auto = store.add("auto", 100, "parakeet", endedByAutoStop = true)
        val manual = store.add("manual", 100, "parakeet")
        val loaded = store.load()
        assertTrue(loaded.first { it.id == auto.id }.endedByAutoStop)
        assertFalse(loaded.first { it.id == manual.id }.endedByAutoStop)
        // A file written before Round 4 has no endedByAutoStop key at all:
        // its entries must load as user-ended, not fail or flip.
        file.writeText(
            """[{"id": 7, "timestampMs": 1000, "text": "old", "durationMs": 5, """ +
                """"modelId": "parakeet", "originalText": "old", "notInserted": false}]""",
        )
        val legacy = store.load()
        assertEquals(1, legacy.size)
        assertFalse(legacy[0].endedByAutoStop)
    }
}
