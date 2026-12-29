package com.flowdictation.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VoiceNoteIndexTest {

    @Test fun roundTripPreservesEveryField() {
        val notes = listOf(
            VoiceNote(
                id = 42, createdMs = 1_700_000_000_000, durationMs = 3_723_000,
                title = "Ideas for the orchard", audioFileName = "note-42.wav",
                documentFileName = "note-42.txt", state = NoteTranscriptionState.READY,
                error = null, modelId = "parakeet", attempts = 2,
            ),
            VoiceNote(
                id = 7, createdMs = 99, durationMs = 0, title = "",
                audioFileName = "note-7.wav", documentFileName = null,
                state = NoteTranscriptionState.FAILED, error = "No model installed.",
                modelId = "", attempts = 1,
            ),
        )
        assertEquals(notes, VoiceNoteIndex.decode(VoiceNoteIndex.encode(notes)))
    }

    @Test fun emptyListRoundTrips() {
        assertEquals(emptyList<VoiceNote>(), VoiceNoteIndex.decode(VoiceNoteIndex.encode(emptyList())))
        assertEquals(emptyList<VoiceNote>(), VoiceNoteIndex.decode("[]"))
    }

    @Test fun missingFieldsFallBackToSafeDefaults() {
        val note = VoiceNoteIndex.decodeNote(JSONObject("""{"id":5,"audioFileName":"note-5.wav"}"""))
        assertEquals(5L, note.id)
        assertEquals("note-5.wav", note.audioFileName)
        assertEquals("", note.title)
        assertNull(note.documentFileName)
        assertNull(note.error)
        assertEquals(0, note.attempts)
        // No recorded state: surfaces as a retryable failure, never a crash.
        assertEquals(NoteTranscriptionState.FAILED, note.state)
    }

    @Test fun unknownStateDecodesAsFailedSoTheNoteStaysRetryable() {
        val note = VoiceNoteIndex.decodeNote(
            JSONObject("""{"id":6,"audioFileName":"note-6.wav","state":"FROM_THE_FUTURE"}"""),
        )
        assertEquals(NoteTranscriptionState.FAILED, note.state)
    }

    @Test fun blankDocumentNameAndErrorDecodeAsNull() {
        val note = VoiceNoteIndex.decodeNote(
            JSONObject("""{"id":8,"audioFileName":"note-8.wav","state":"READY","documentFileName":"","error":""}"""),
        )
        assertNull(note.documentFileName)
        assertNull(note.error)
    }
}
