package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * BUG-11: VoiceNoteStore.delete removed the audio/document/speakers files
 * BEFORE rewriting the index, so an index save that threw left the index
 * listing a note whose files were gone. The store now saves the index
 * first and deletes the files only once that save has succeeded —
 * matching the other stores, whose mutations propagate a failed save
 * instead of proceeding past it.
 */
class VoiceNoteStoreDeleteTest {

    /** Plain-file [VoiceNoteFileIo] whose writes can be made to throw. */
    private class ToggleableFileIo(private val file: File) : VoiceNoteFileIo {
        var failWrites = false

        override fun readTextOrNull(): String? =
            if (file.exists()) file.readText() else null

        override fun writeText(text: String) {
            if (failWrites) throw IOException("simulated index write failure")
            file.parentFile?.mkdirs()
            file.writeText(text)
        }
    }

    private fun tempDir(): File = Files.createTempDirectory("voice-note-delete-test").toFile()

    /** A store holding one note with all three of its files on disk. */
    private fun storeWithNoteFiles(dir: File): Triple<VoiceNoteStore, ToggleableFileIo, VoiceNote> {
        val io = ToggleableFileIo(File(dir, "index.json"))
        val store = VoiceNoteStore(dir, io)
        val created = store.createRecording(nowMs = 1_000)
        val note = store.update(created.id) {
            it.copy(
                documentFileName = NoteDocument.documentFileName(it.id),
                speakersDocumentFileName = NoteDocument.speakersFileName(it.id),
            )
        }!!
        store.audioFile(note).writeBytes(byteArrayOf(1, 2, 3))
        store.documentFile(note)!!.writeText("the document")
        store.speakersDocumentFile(note)!!.writeText("the speakers document")
        return Triple(store, io, note)
    }

    @Test
    fun failedIndexSaveFailsTheDeleteAndLeavesEveryFileInPlace() {
        val dir = tempDir()
        val (store, io, note) = storeWithNoteFiles(dir)
        io.failWrites = true

        assertThrows(IOException::class.java) { store.delete(note.id) }

        // The delete reported failure, the index still lists the note, and
        // every file it names is still on disk.
        assertEquals(listOf(note.id), store.load().map { it.id })
        assertTrue(store.audioFile(note).isFile)
        assertTrue(store.documentFile(note)!!.isFile)
        assertTrue(store.speakersDocumentFile(note)!!.isFile)
        assertEquals("the document", store.documentFile(note)!!.readText())
    }

    @Test
    fun successfulDeleteRemovesTheIndexEntryAndAllFiles() {
        val dir = tempDir()
        val (store, _, note) = storeWithNoteFiles(dir)
        val audio = store.audioFile(note)
        val document = store.documentFile(note)!!
        val speakers = store.speakersDocumentFile(note)!!

        assertTrue(store.delete(note.id))

        assertTrue(store.load().isEmpty())
        assertFalse(audio.exists())
        assertFalse(document.exists())
        assertFalse(speakers.exists())
        // A second delete of the same note reports it as absent.
        assertFalse(store.delete(note.id))
    }
}
