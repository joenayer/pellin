package com.flowdictation.android

/**
 * G12 (Round 15, Stream G): the actions one History row offers, decided
 * in one pure place so the list and its tests cannot drift apart.
 *
 * A not-inserted take's copy action is named "Copy again": the take was
 * copied once when delivery fell back to the clipboard, and that copy
 * auto-clears after 60 seconds — this action is how the person gets the
 * words back without selecting the text by hand. Naming follows the
 * copy law: the action's name and the outcome's name agree.
 *
 * Delete stays last in every form (Round 5, sweep D4): a top-down scan
 * meets the harmless options before the destructive one. "Show
 * original" appears only when the entry stored an original (SEED-11).
 *
 * Interplay with Stream C: C adds the not-inserted *reason* text
 * (HistoryEntry.notInsertedReason + HistoryText rendering) at
 * integration. Nothing here depends on the reason string — the action
 * keys off the existing [HistoryEntry.notInserted] flag — so the two
 * changes compose in either order.
 */
object HistoryActions {

    enum class Id { OPEN_AND_EDIT, COPY, COPY_AGAIN, SHARE, SHOW_ORIGINAL, DELETE }

    data class Action(val id: Id, val label: String)

    const val COPY_AGAIN_LABEL = "Copy again"

    fun actionsFor(entry: HistoryEntry): List<Action> = buildList {
        add(Action(Id.OPEN_AND_EDIT, "Open and edit"))
        if (entry.notInserted) {
            add(Action(Id.COPY_AGAIN, COPY_AGAIN_LABEL))
        } else {
            add(Action(Id.COPY, "Copy text"))
        }
        add(Action(Id.SHARE, "Share text"))
        if (entry.originalText.isNotBlank()) {
            add(Action(Id.SHOW_ORIGINAL, "Show original"))
        }
        add(Action(Id.DELETE, "Delete"))
    }

    fun labelsFor(entry: HistoryEntry): Array<String> =
        actionsFor(entry).map { it.label }.toTypedArray()
}
