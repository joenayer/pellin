package com.flowdictation.android

import org.json.JSONArray
import org.json.JSONObject

/**
 * JSON codec for the voice-note metadata index. Pure (org.json only) so the
 * round-trip is unit-testable; [VoiceNoteStore] owns the file itself.
 * Unknown states decode as FAILED with the raw value kept out — a corrupt or
 * future state must surface as a retryable note, never crash the library.
 */
object VoiceNoteIndex {

    fun encode(notes: List<VoiceNote>): String {
        val arr = JSONArray()
        notes.forEach { arr.put(encodeNote(it)) }
        return arr.toString()
    }

    fun decode(text: String): List<VoiceNote> {
        val arr = JSONArray(text)
        return List(arr.length()) { i -> decodeNote(arr.getJSONObject(i)) }
    }

    fun encodeNote(note: VoiceNote): JSONObject = JSONObject()
        .put("id", note.id)
        .put("createdMs", note.createdMs)
        .put("durationMs", note.durationMs)
        .put("title", note.title)
        .put("audioFileName", note.audioFileName)
        .put("documentFileName", note.documentFileName ?: JSONObject.NULL)
        .put("state", note.state.name)
        .put("error", note.error ?: JSONObject.NULL)
        .put("modelId", note.modelId)
        .put("attempts", note.attempts)
        .put("speakersDocumentFileName", note.speakersDocumentFileName ?: JSONObject.NULL)

    fun decodeNote(o: JSONObject): VoiceNote = VoiceNote(
        // R13 (wave 2, RSI): the id is not an optional field — every
        // entry the store writes carries one, and an entry without one
        // was not written by the store. The old default manufactured
        // id 0, so two such entries collided on every id-keyed store
        // operation and on the note-<id> file names. Refuse it, the
        // same rule HistoryJson applies to history entries (R3-08);
        // VoiceNoteStore.load wraps the refusal as "index unreadable"
        // and nothing is overwritten.
        id = (o.opt("id") as? Number)?.toLong()
            ?: throw IllegalArgumentException("A voice note entry is missing its id."),
        createdMs = o.optLong("createdMs", 0L),
        durationMs = o.optLong("durationMs", 0L),
        title = o.optString("title", ""),
        audioFileName = o.optString("audioFileName", ""),
        documentFileName = if (o.isNull("documentFileName")) null else o.optString("documentFileName", "").ifBlank { null },
        state = runCatching { NoteTranscriptionState.valueOf(o.optString("state", "")) }
            .getOrDefault(NoteTranscriptionState.FAILED),
        error = if (o.isNull("error")) null else o.optString("error", "").ifBlank { null },
        modelId = o.optString("modelId", ""),
        attempts = o.optInt("attempts", 0),
        speakersDocumentFileName = if (o.isNull("speakersDocumentFileName")) null
            else o.optString("speakersDocumentFileName", "").ifBlank { null },
    )
}
