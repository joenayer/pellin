package com.flowdictation.android

/**
 * Round 15 (H7) — the one export/share convention.
 *
 * Note bulk export, History export and the share actions grew
 * separately, so file naming, share text and failure copy differed by
 * surface. The convention, defined once here:
 *
 *  - Container file name: `<Brand>-<surface>.<ext>`, lower-case and
 *    hyphenated — "Pellin-history.txt", "Pellin-voice-notes.zip".
 *    (Bulk-export ENTRY names keep NoteBulkExport's existing
 *    `<yyyy-MM-dd>-<title>.<ext>` pattern: it is already uniform
 *    across every entry the export writes.)
 *  - Share text: the surface's own composed export text
 *    ([NoteDocument.composeForExport] for notes — title/date header
 *    over the body), never a paraphrase of it, and no added subject
 *    or chooser title, so what is shared is exactly what is saved.
 *  - Empty copy: "There is/are no <thing> to export yet." — said
 *    before any file is written, and no file is written.
 *  - Failure copy: "Could not <verb> the <thing>. Try again." — one
 *    shape on every surface, so a failure reads the same wherever it
 *    happens.
 *
 * Applied here to the note surfaces (bulk export in
 * [VoiceNotesActivity], share actions in [VoiceNoteDetailActivity]).
 * History export adoption (Stream H's WIRING hand-off) landed at
 * Round 15 integration: HistoryActivity consumes the container name,
 * empty copy, export failure and SHARE_TEXT_FAILURE from here.
 */
object ExportConvention {

    enum class Surface { HISTORY_TEXT, VOICE_NOTES_ZIP }

    /** The container file name for an export surface, per the convention pattern. */
    fun containerFileName(brandName: String, surface: Surface): String = when (surface) {
        Surface.HISTORY_TEXT -> "$brandName-history.txt"
        Surface.VOICE_NOTES_ZIP -> "$brandName-voice-notes.zip"
    }

    /** Shown when an export is asked for with nothing to export; no file is written. */
    fun emptyMessage(surface: Surface): String = when (surface) {
        Surface.HISTORY_TEXT -> "There is no history to export yet."
        Surface.VOICE_NOTES_ZIP -> "There are no voice notes to export yet."
    }

    /** The failure line for a bulk/file export, in the convention's one shape. */
    fun exportFailureMessage(surface: Surface): String = when (surface) {
        Surface.HISTORY_TEXT -> "Could not save the file. Try again."
        Surface.VOICE_NOTES_ZIP -> "Could not export the voice notes. Try again."
    }

    /** The failure line for sharing a note's document, in the convention's one shape. */
    const val SHARE_DOCUMENT_FAILURE = "Could not share the document. Try again."

    /** The failure line for sharing a note's audio, in the convention's one shape. */
    const val SHARE_AUDIO_FAILURE = "Could not share the audio. Try again."

    /** The failure line for sharing text (History's share action), in the convention's one shape. */
    const val SHARE_TEXT_FAILURE = "Could not share the text. Try again."
}
