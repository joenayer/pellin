package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * BUG-10: NoteTranscription.writeDocument and MeetingSpeakerJob's speakers
 * write both deleted the target before renaming the staging file over it,
 * so a kill or a failed rename in the gap destroyed a previously good
 * document that the store index still names. Both now go through
 * [NoteTranscription.replaceDocument], which renames over the target with
 * no pre-delete.
 */
class DocumentReplaceTest {

    private fun tempDir(): File = Files.createTempDirectory("document-replace-test").toFile()

    @Test
    fun replaceOverExistingDocumentSwapsTheContent() {
        val dir = tempDir()
        val target = File(dir, "note-1.txt")
        target.writeText("previous document")
        assertTrue(NoteTranscription.replaceDocument(target, "new document"))
        assertEquals("new document", target.readText())
        // The staging file was renamed into place, not left behind.
        assertFalse(File(dir, "note-1.txt.tmp").exists())
    }

    @Test
    fun replaceCreatesTheDocumentWhenNoneExistsYet() {
        val dir = tempDir()
        val target = File(dir, "note-2.txt")
        assertTrue(NoteTranscription.replaceDocument(target, "first document"))
        assertEquals("first document", target.readText())
    }

    @Test
    fun failedRenameLeavesTheOriginalDocumentIntact() {
        val dir = tempDir()
        val target = File(dir, "note-3.txt")
        target.writeText("previous document")
        // The filesystem seam: the rename itself fails.
        val replaced = NoteTranscription.replaceDocument(target, "new document") { _, _ -> false }
        assertFalse(replaced)
        // The proof: the document the index names is still readable, whole.
        assertEquals("previous document", target.readText())
    }
}
