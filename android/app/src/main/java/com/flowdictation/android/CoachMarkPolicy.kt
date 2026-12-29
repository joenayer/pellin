package com.flowdictation.android

/**
 * First-bubble coach mark (Round 15 Stream D: D10).
 *
 * The first time the bubble appears over a field, nothing explains it;
 * first-run hints were written for the in-app disc (F-01). The coach
 * mark is a one-time anchored hint at the bubble's first eligible
 * appearance after setup: [MESSAGE], dismissed permanently by the
 * first completed take or by an explicit close — whichever comes
 * first — and never shown again after either.
 *
 * This object is the pure once-only logic: it owns the eligibility
 * decision and the dismissal transitions over a minimal state record.
 * The persisted flag itself is a Prefs key landed by integration (see
 * WIRING.md); the rendering is BubbleManager's (also WIRING.md). The
 * state record here is the exact shape that flag pair encodes:
 * shown/dismissed booleans plus the take count at dismissal time is
 * unnecessary — once dismissed, the reason does not matter.
 */
internal object CoachMarkPolicy {

    /** The coach mark's one line (D10's exact wording). */
    const val MESSAGE: String = "Tap to dictate — your words go in the box"

    /** Why the mark went away; both routes are permanent. */
    enum class Dismissal { FIRST_TAKE, EXPLICIT_CLOSE }

    data class State(
        /** Setup has completed: the bubble's appearance can be "first eligible". */
        val setupComplete: Boolean,
        /** The mark has been shown (it may still be on screen). */
        val shown: Boolean = false,
        /** The mark has been dismissed, by either route. Terminal. */
        val dismissed: Boolean = false,
    )

    /**
     * Should the mark appear at this bubble appearance? Only at the
     * first eligible one: setup complete, never shown, never
     * dismissed. A bubble appearance before setup completes (overlay
     * granted early, setup card still pending) does not spend the one
     * showing.
     */
    fun shouldShow(state: State): Boolean =
        state.setupComplete && !state.shown && !state.dismissed

    /** Records the showing: the mark is on screen; later appearances do not re-show it. */
    fun onShown(state: State): State = state.copy(shown = true)

    /** Records a dismissal: permanent, whichever route took it. */
    fun onDismissed(state: State, dismissal: Dismissal): State =
        state.copy(dismissed = true)

    /** A take completes while the mark is up (or before it ever showed): it is spent either way. */
    fun onFirstTakeCompleted(state: State): State =
        if (state.dismissed) state else onDismissed(state, Dismissal.FIRST_TAKE)
}
