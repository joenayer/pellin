package com.flowdictation.android

/**
 * Round 15 (H6) — the one labelling inventory for review surfaces.
 *
 * The post-take review card, History, the share sheet and the note
 * surfaces grew their action labels separately, and the names churned
 * across rounds ("Original" → "Show original"). This object is the
 * canonical inventory for the surfaces Stream H owns (note detail),
 * and the reference the hand-offs in WIRING.md point the other
 * surfaces' owners at. The inventory, verified against the tree:
 *
 *  - Review card (MainActivity + activity_main.xml, Stream D):
 *    Copy · Share · Save · Export · "Show original" (layout literal;
 *    its contentDescription already uses @string/show_original).
 *  - History (HistoryActivity, Stream G): "Open and edit" · "Copy
 *    text" · "Share text" · "Show original" (@string/show_original) ·
 *    Delete.
 *  - Note detail (this stream): the document toggle below.
 *
 * The parity rule: the same action carries the same name everywhere.
 * "Show original" already agrees (card literal = History resource =
 * [SHOW_ORIGINAL] here). Copy/Share differ in form — card "Copy" /
 * "Share" vs History "Copy text" / "Share text" — recorded as a
 * hand-off, not silently fixed from here: the card is Stream D's
 * file and History is Stream G's.
 *
 * Toggle-state rule: a toggle's CURRENT state is visible at a glance,
 * not only the action it would take. The note detail's document
 * toggle names its target on the button (as before) and now also
 * carries [documentKindLabel] as its state description, so the
 * current view is announced, not inferred.
 */
object ReviewLabels {

    /** The canonical review-action set: one name per action, everywhere. */
    const val COPY_TEXT = "Copy text"
    const val SHARE_TEXT = "Share text"
    const val SAVE = "Save"
    const val EXPORT = "Export"

    /** The original-words action, named identically on the card and in History. */
    const val SHOW_ORIGINAL = "Show original"

    /** The canonical action set, in review order. No second name for any action. */
    val CANONICAL_ACTIONS: List<String> = listOf(COPY_TEXT, SHARE_TEXT, SAVE, EXPORT, SHOW_ORIGINAL)

    /** The note surfaces' share actions (detail buttons use @string/share_document / @string/share_audio, same words). */
    const val SHARE_DOCUMENT = "Share document"
    const val SHARE_AUDIO = "Share audio"

    /** The note detail toggle: switch from the speaker transcript to the plain document. */
    const val VIEW_PLAIN_DOCUMENT = "View plain document"

    /** The note detail toggle: switch from the plain document to the speaker transcript. */
    const val VIEW_SPEAKER_TRANSCRIPT = "View speaker transcript"

    /**
     * The toggle's label from the view state: while the speaker
     * transcript is on screen the action is viewing the plain
     * document, and vice versa. Null when there is no speakers
     * document and the button is the run-the-job action instead (its
     * label is the @string/identify_speakers resource).
     */
    fun speakersToggleLabel(showingSpeakers: Boolean, hasSpeakers: Boolean): String? = when {
        showingSpeakers -> VIEW_PLAIN_DOCUMENT
        hasSpeakers -> VIEW_SPEAKER_TRANSCRIPT
        else -> null
    }

    /** The document kind currently on screen — the toggle's state at a glance. */
    fun documentKindLabel(showingSpeakers: Boolean): String =
        if (showingSpeakers) "Speaker transcript" else "Document"
}
