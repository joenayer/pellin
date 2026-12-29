package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * R2-BUG-01: a corrupt voice-note index silently wiped the whole notes
 * library on the next recording — loadLocked() conflated "no index" with
 * "index unreadable" (both read as empty), and createRecording() saved the
 * derived (near-empty) contents back over the file. Mirrors the
 * HistoryStore rule (BUG-06): missing = empty; unreadable = visible
 * failure, and every mutation refuses to save over it.
 */
class VoiceNoteStoreCorruptFileR2Test {

    /** Plain-file [VoiceNoteFileIo] standing in for the AtomicFile production IO. */
    private class PlainFileIo(private val file: File) : VoiceNoteFileIo {
        override fun readTextOrNull(): String? =
            if (file.exists()) file.readText() else null

        override fun writeText(text: String) {
            file.writeText(text)
        }
    }

    private fun storeIn(dir: File): Pair<VoiceNoteStore, File> {
        val index = File(dir, "index.json")
        return VoiceNoteStore(dir, PlainFileIo(index)) to index
    }

    private fun tempDir(): File = Files.createTempDirectory("voice-note-store-test").toFile()

    @Test
    fun missingIndexBehavesAsEmptyAndAcceptsRecordings() {
        val dir = tempDir()
        val (store, file) = storeIn(dir)
        assertTrue(store.load().isEmpty())

        val note = store.createRecording(nowMs = 1_000)
        assertEquals(1_000L, note.id)
        assertTrue(file.exists())
        assertEquals(listOf(1_000L), store.load().map { it.id })
    }

    @Test
    fun corruptIndexThrowsAndCreateRecordingRefusesToOverwrite() {
        val dir = tempDir()
        val (store, file) = storeIn(dir)
        val corrupt = "this is not json {{{"
        file.writeText(corrupt)

        assertThrows(IllegalStateException::class.java) { store.load() }
        assertThrows(IllegalStateException::class.java) { store.createRecording(nowMs = 2_000) }

        // The proof: the damaged index was NOT overwritten.
        assertEquals(corrupt, file.readText())
    }

    @Test
    fun healthyIndexRoundTripsExactlyAsBefore() {
        val dir = tempDir()
        val (store, _) = storeIn(dir)
        val first = store.createRecording(nowMs = 1_000)
        val second = store.createRecording(nowMs = 2_000)
        assertEquals(listOf(second.id, first.id), store.load().map { it.id })

        val updated = store.update(first.id) { it.copy(durationMs = 5_000) }
        assertEquals(5_000L, updated?.durationMs)
        assertEquals(5_000L, store.get(first.id)?.durationMs)

        assertTrue(store.delete(second.id))
        assertEquals(listOf(first.id), store.load().map { it.id })
    }
}
