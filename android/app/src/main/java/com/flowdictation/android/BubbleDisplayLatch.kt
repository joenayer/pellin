package com.flowdictation.android

/**
 * Display hysteresis for the floating bubble (P0-FLICKER, 2.3.17).
 *
 * The accessibility eligibility verdict is recomputed from scratch on
 * every refresh, with no memory — and in a busy surface the verdicts
 * oscillate: a walk-skipped content-changed refresh decides "hide"
 * (it never looks for the unfocused field) ~100 ms after a walk-allowed
 * refresh decided "show" from the tree walk, and an uncorroborated
 * candidate defers, hides, and re-shows on the re-check cadence. Every
 * re-show replays [BubbleManager]'s arrival fade, so the disc visibly
 * breathed and blinked while scrolling a list (Joel's Gmail screen
 * recording, 25 Oct 2026; reproduced on the emulator rig: the overlay
 * window flipped present/absent 31 times in 22 s of simulated list
 * churn — about 85 flips a minute).
 *
 * This latch is the display-side half of the fix: a show signal applies
 * immediately, but a hide signal must persist [HIDE_PERSIST_MS] without
 * interruption before the window may disappear. Transient verdicts —
 * one event storm's worth — can no longer flicker the bubble, while a
 * genuine leave (open a screen with no field, close the app) still
 * hides it less than a second later.
 *
 * Only the *window* is latched. Eligibility for capture and delivery
 * keeps using the live bridge state and the strict focused gate,
 * untouched, so a latched-visible bubble over a surface whose field
 * vanished still cannot capture or deliver into anything.
 */
class BubbleDisplayLatch {

    enum class Action { SHOW_NOW, HIDE_NOW, HOLD }

    private var displayed = false
    private var pendingHideSinceMs: Long? = null

    /**
     * Feed one visibility signal. [nowMs] is a monotonic clock
     * (SystemClock.elapsedRealtime). Returns what the caller should do
     * to the window right now.
     */
    @Synchronized
    fun onSignal(show: Boolean, nowMs: Long): Action {
        if (show) {
            pendingHideSinceMs = null
            displayed = true
            return Action.SHOW_NOW
        }
        if (!displayed) {
            // Already hidden: a hide signal changes nothing and must
            // not arm the persistence clock (a later show followed by
            // one stray hide would inherit a stale, half-spent clock).
            pendingHideSinceMs = null
            return Action.HOLD
        }
        val since = pendingHideSinceMs ?: nowMs.also { pendingHideSinceMs = it }
        if (nowMs - since >= HIDE_PERSIST_MS) {
            pendingHideSinceMs = null
            displayed = false
            return Action.HIDE_NOW
        }
        return Action.HOLD
    }

    /**
     * Monotonic time at which a pending hide matures, or null when no
     * hide is pending. The caller schedules a re-check for this time so
     * a genuine leave hides even if no further signal ever arrives.
     */
    @Synchronized
    fun pendingHideDueMs(): Long? = pendingHideSinceMs?.plus(HIDE_PERSIST_MS)

    @Synchronized
    fun reset() {
        displayed = false
        pendingHideSinceMs = null
    }

    companion object {
        /**
         * How long a hide signal must persist before the bubble hides.
         * Long enough to swallow an event storm's interleave (the
         * measured verdict flips arrive every ~100–400 ms) and the
         * 400 ms deferred re-check blink; short enough that leaving a
         * typing surface still feels immediate.
         */
        const val HIDE_PERSIST_MS = 750L
    }
}
