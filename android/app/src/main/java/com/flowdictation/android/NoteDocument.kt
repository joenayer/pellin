package com.flowdictation.android

import java.text.DateFormat
import java.util.Date

/**
 * Pure helpers for a voice note's document: its file names, the title
 * derived from the transcribed words, the display title, the duration label
 * and the export text (header + body) used by Share / Save-as. The stored
 * document file itself holds only the formatted body, so re-transcribing a
 * note never duplicates a header into the text.
 */
object NoteDocument {

    fun audioFileName(id: Long): String = "note-$id.wav"

    fun documentFileName(id: Long): String = "note-$id.txt"

    fun speakersFileName(id: Long): String = "note-$id-speakers.txt"

    private const val MAX_TITLE_CHARS = 48
    private const val MAX_TITLE_WORDS = 7

    /** First words of the document, used as the note's title once transcribed. */
    fun deriveTitle(documentText: String): String {
        val firstLine = documentText.lineSequence()
            .map { it.trim().trimStart('-', '*', '•', ' ', '\t') }
            .firstOrNull { it.isNotBlank() }
            ?: return ""
        val words = firstLine.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty()) return ""
        val title = words.take(MAX_TITLE_WORDS).joinToString(" ")
            .trimEnd('.', ',', ';', ':', '!', '?')
        return if (title.length > MAX_TITLE_CHARS) {
            title.substring(0, MAX_TITLE_CHARS).trimEnd() + "…"
        } else title
    }

    /** The title to show: the stored title, else the recording date. */
    fun displayTitle(note: VoiceNote): String =
        note.title.ifBlank { "Voice note · " + DATE_FORMAT.format(Date(note.createdMs)) }

    /** m:ss for the library row and detail page (h:mm:ss past an hour). */
    fun durationLabel(durationMs: Long): String {
        val totalSeconds = (durationMs / 1000).coerceAtLeast(0)
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds)
        else "%d:%02d".format(minutes, seconds)
    }

    /** Share / export text: title and date header over the formatted body. */
    fun composeForExport(note: VoiceNote, documentText: String): String {
        val header = displayTitle(note) + "\n" +
            DATE_FORMAT.format(Date(note.createdMs)) + " · " + durationLabel(note.durationMs)
        val body = documentText.trim()
        return if (body.isEmpty()) header else header + "\n\n" + body
    }

    private val DATE_FORMAT: DateFormat
        get() = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
}
