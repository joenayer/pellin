package com.flowdictation.android

/**
 * Round 15 Stream C — C6: copied outcomes get a chip, not just a toast.
 *
 * A clipboard-copied outcome's only in-the-moment signal used to be a
 * LENGTH_LONG toast fired into the *other app's* screen while the
 * user's eyes were on the field where nothing appeared; miss it and
 * the only durable trace was History's "· Not inserted" suffix
 * (clipboard diagnosis §2.1). The copied outcome now earns a bubble
 * outcome chip in the BubbleChipPolicy family:
 *
 * - the label "Copied — not inserted" — never dressed as success: a
 *   copied chip is not an insertion, offers no Undo of an insertion,
 *   and never earns the disc's DELIVERED check;
 * - the short C7 reason in plain words ("the field refused paste",
 *   "the field changed", "no field was focused");
 * - the 60-second paste window, shown counting down — the words are
 *   on the clipboard and the copy clears at 60 s (TextOutput);
 * - a tap opens the History take, where the words outlive the window.
 *
 * Pure, like BubbleChipPolicy: BubbleManager feeds it the facts and
 * renders the answer (the manager wiring is the C6 hand-off in this
 * stream's WIRING.md); every wording decision lives here so the JVM
 * tests pin it.
 */
object CopiedOutcomeChipPolicy {

    /** The chip's headline. Exact wording is pinned by tests. */
    const val LABEL = "Copied — not inserted"

    /** TextOutput clears the fallback copy after 60 s if still current. */
    const val PASTE_WINDOW_SECONDS = 60

    /** What tapping the copied chip does: open the take in History. */
    enum class TapAction { OPEN_HISTORY_TAKE }

    /**
     * The chip for a finished take, or null when the take earns a
     * different surface: an inserted take gets the inserted chips, a
     * hands-off unconfirmed take gets NO chip here (its words may be
     * in the field — claiming "copied" for it would be its own lie),
     * and a take that was not copied has nothing to point at.
     */
    fun chipApplies(copied: Boolean, inserted: Boolean): Boolean = copied && !inserted

    /** Headline + the C7 reason, e.g. "Copied — not inserted · the field refused paste". */
    fun label(reason: CopiedReason?): String =
        if (reason == null) LABEL
        else "$LABEL · ${CopiedReasonWords.text(reason)}"

    /**
     * The paste window as shown on the chip: the whole minute at
     * first, then the seconds left. At zero the window has closed —
     * the chip should stop promising a paste that no longer exists.
     */
    fun pasteWindowText(secondsLeft: Int): String = when {
        secondsLeft >= PASTE_WINDOW_SECONDS -> "Paste within a minute"
        secondsLeft > 1 -> "Paste within $secondsLeft seconds"
        secondsLeft == 1 -> "Paste within 1 second"
        else -> "Paste window closed — find it in History"
    }

    /** The window is live only while the copy can still be pasted. */
    fun pasteWindowLive(secondsLeft: Int): Boolean = secondsLeft > 0

    /** A copied chip is not an insertion: no Undo, no DELIVERED check. */
    fun showsUndo(): Boolean = false
    fun isVerifiedInserted(): Boolean = false

    fun tapAction(): TapAction = TapAction.OPEN_HISTORY_TAKE
}
