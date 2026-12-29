package com.flowdictation.android

/**
 * Round 15 (H4) — voice-note playback state truth.
 *
 * Playback in [VoiceNoteDetailActivity] is a hand-rolled MediaPlayer;
 * the decisions about what the button says, what position a recreated
 * screen resumes from, and when the player is released used to live
 * inline in the Activity, unpinned — and this area has bitten before
 * (the BUG-1 header repair exists because playback disagreed with the
 * file). The decisions now live here, pure, and the Activity keeps
 * only the MediaPlayer calls.
 *
 * The control is a play/stop toggle (there is no pause: the note is
 * the unit, and stopping keeps the position for the next play). The
 * state's rules:
 *  - The button names the action the PLAYER's state makes true:
 *    playing → "Stop"; anything else → "Play". The label is a function
 *    of the state, never set independently of it.
 *  - Position survives rotation via saved state, clamped to the
 *    note's real duration: a saved position at or past the end is a
 *    finished note and restarts from 0, never a seek into silence.
 *  - Rotation restores POSITION, not playback: a recreated screen
 *    never starts sound on its own; the user taps Play and hears from
 *    the restored position.
 *  - Completion resets the position to 0 (the note is done; the next
 *    Play starts it over). Leaving the screen releases the player —
 *    always, in every state.
 */
object VoiceNotePlaybackPresentation {

    /** The button label for a player state: playing offers Stop, stopped offers Play. */
    fun buttonLabel(playing: Boolean): String = if (playing) "Stop" else "Play"

    /** True when the button should carry the stop icon for this state. */
    fun showsStopIcon(playing: Boolean): Boolean = playing

    /**
     * The position a recreated screen resumes from: the saved position
     * when it lands strictly inside the note, else 0. A duration of 0
     * (unknown) trusts the saved position as-is, floored at 0.
     */
    fun restoredPosition(savedPositionMs: Int, durationMs: Long): Int {
        if (savedPositionMs <= 0) return 0
        if (durationMs > 0 && savedPositionMs >= durationMs) return 0
        return savedPositionMs
    }

    /** Playback never auto-resumes after recreation; position alone is restored. */
    fun shouldAutoResume(wasPlaying: Boolean): Boolean = false

    /** The position after the note plays to completion: the start. */
    fun positionAfterCompletion(): Int = 0

    /** Leaving the screen (pause/destroy) releases the player in every state. */
    fun releaseOnLeave(playing: Boolean): Boolean = true
}
