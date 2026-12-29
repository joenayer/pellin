package com.flowdictation.android

/**
 * Who may dismiss the bubble's expanded review card — the card that holds
 * a just-delivered dictation with its Copy/Open actions (D3-05).
 *
 * A new take dismisses a stale card: it is replaced by the take now
 * starting. An error never does. A history-save failure, for example,
 * arrives after delivery and points the user at the very text the card is
 * holding ("Text is ready, but history could not be saved. Copy or export
 * it."); collapsing the card for it would remove the surface the error
 * tells the user to use. The card owns its own dismissal (its Close and
 * copy actions, or the next take).
 *
 * This is the testable seam for [BubbleManager.onError] and
 * [BubbleManager.onStateChanged], which are otherwise window-bound.
 */
internal object BubbleReviewCardPolicy {

    /** Whether an error may collapse a visible review card: never. */
    fun shouldCollapseForError(expandedVisible: Boolean): Boolean = false

    /** Whether a state change may collapse a visible review card. */
    fun shouldCollapseForState(state: DictState, expandedVisible: Boolean): Boolean =
        expandedVisible && (state == DictState.RECORDING || state == DictState.PREPARING)
}
