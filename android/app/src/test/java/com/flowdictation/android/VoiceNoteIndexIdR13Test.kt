package com.flowdictation.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/**
 * R13 (wave 2, RSI): a voice-note index entry with no id decoded as
 * id 0, so damaged entries collided with each other on every id-keyed
 * store operation and file name. The codec now refuses a missing id —
 * the rule HistoryJson already applies to history entries (R3-08) —
 * and VoiceNoteStore surfaces the refusal without overwriting the
 * index. Optional-field tolerance (unknown states, absent document
 * names) is unchanged.
 */
class VoiceNoteIndexIdR13Test {

    @Test fun entryWithoutIdIsRefused() {
        try {
            VoiceNoteIndex.decodeNote(JSONObject("""{"audioFileName":"note-0.wav","state":"READY"}"""))
            fail("an entry with no id must be refused, not decoded as id 0")
        } catch (expected: IllegalArgumentException) {
            // refused
        }
    }

    @Test fun entryWithNonNumericIdIsRefused() {
        try {
            VoiceNoteIndex.decodeNote(JSONObject("""{"id":"abc","audioFileName":"note-0.wav"}"""))
            fail("an entry with a non-numeric id must be refused")
        } catch (expected: IllegalArgumentException) {
            // refused
        }
    }

    @Test fun decodeRefusesAListContainingAnIdLessEntry() {
        try {
            VoiceNoteIndex.decode("""[{"id":5,"audioFileName":"note-5.wav"},{"audioFileName":"x.wav"}]""")
            fail("a list containing an id-less entry must be refused whole")
        } catch (expected: Exception) {
            // refused (IllegalArgumentException or org.json's wrapper of it)
        }
    }

    @Test fun entriesWithIdsStillDecodeWithTheirTolerances() {
        val note = VoiceNoteIndex.decodeNote(
            JSONObject("""{"id":5,"audioFileName":"note-5.wav","state":"FROM_THE_FUTURE"}"""),
        )
        assertEquals(5L, note.id)
        assertEquals(NoteTranscriptionState.FAILED, note.state)
    }
}
