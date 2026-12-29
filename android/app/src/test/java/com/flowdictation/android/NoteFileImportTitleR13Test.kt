package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * R13 (wave 2): a picked file whose name is only an extension
 * (".wav") got that extension as the imported note's title, instead of
 * the empty title that selects the library's recording-date naming.
 */
class NoteFileImportTitleR13Test {

    @Test fun extensionOnlyNameHasNoTitle() {
        assertEquals("", NoteFileImport.titleFor(".wav"))
    }

    @Test fun dotsOnlyStemHasNoTitle() {
        assertEquals("", NoteFileImport.titleFor("..wav"))
    }

    @Test fun ordinaryNamesKeepTheirStem() {
        assertEquals("Team call", NoteFileImport.titleFor("Team call.wav"))
        assertEquals("notes", NoteFileImport.titleFor("notes"))
        assertEquals("archive.tar", NoteFileImport.titleFor("archive.tar.wav"))
        assertEquals("", NoteFileImport.titleFor(null))
        assertEquals("", NoteFileImport.titleFor("   "))
    }
}
