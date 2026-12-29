package com.flowdictation.android

/**
 * Round 15 Stream B (D-M1): idle-collapse — the mobile form of Joel's
 * "island only appears when talking" rule (BLUEPRINT §5.3).
 *
 * After [COLLAPSE_AFTER_MS] of continuous Offered-rest presence with no
 * interaction, the disc settles to a quiet dock: [QUIET_SCALE] scale,
 * [QUIET_ALPHA] opacity, breathe off, anchor unchanged. Any touch, any
 * state change, or a new eligibility event restores full presence.
 * During Active (any non-IDLE dictation state) and Outcome (chip shown)
 * it never collapses.
 *
 * This object is the whole decision: BubbleManager (integration-owned)
 * owns the clock and the view application; it asks [shouldCollapse] with
 * the facts it holds and renders [scaleAt]/[alphaAt] while animating.
 * Only scale and opacity ever move (the M6 system rule).
 */
internal object IdleCollapsePolicy {

    /** Joel's default for this round: 20 s of continuous rest. */
    const val COLLAPSE_AFTER_MS = 20_000L

    /** Quiet-dock resting scale (~60% per BLUEPRINT §5.3). */
    const val QUIET_SCALE = 0.60f

    /** Quiet-dock resting opacity. */
    const val QUIET_ALPHA = 0.55f

    /** Settle-in duration (transform/opacity only). */
    const val COLLAPSE_DURATION_MS = 300L

    /** Restore duration on touch / state change / new eligibility. */
    const val RESTORE_DURATION_MS = 250L

    /** The setting's proposed Prefs key (landed by integration, WIRING.md). */
    const val PREF_KEY = "bubble_quiet_when_idle"

    /** Joel's D-M1 default for this round: ON. Trivially revertible. */
    const val DEFAULT_ENABLED = true

    /** What can restore full presence from the quiet dock. */
    enum class RestoreTrigger { TOUCH, STATE_CHANGE, NEW_ELIGIBILITY, SETTING_OFF }

    /**
     * The collapse decision. [offeredRest] is true only while the bubble
     * is shown at rest (IDLE, no session, no chip/offer on screen);
     * [continuousRestMs] is how long that rest has run uninterrupted —
     * any interaction, state change or outcome resets it to zero at the
     * call site.
     */
    fun shouldCollapse(
        enabled: Boolean,
        offeredRest: Boolean,
        continuousRestMs: Long,
        alreadyCollapsed: Boolean,
    ): Boolean =
        enabled && offeredRest && !alreadyCollapsed && continuousRestMs >= COLLAPSE_AFTER_MS

    /** Every restore trigger restores; there is no trigger that does not. */
    fun shouldRestore(trigger: RestoreTrigger, collapsed: Boolean): Boolean = collapsed

    /** Breathe runs only at full presence — the quiet dock is still. */
    fun breatheActive(collapsed: Boolean): Boolean = !collapsed

    /** Collapse animation progress 0..1 (clamped). */
    fun collapseProgress(elapsedMs: Long): Float =
        (elapsedMs.toFloat() / COLLAPSE_DURATION_MS).coerceIn(0f, 1f)

    /** Restore animation progress 0..1 (clamped). */
    fun restoreProgress(elapsedMs: Long): Float =
        (elapsedMs.toFloat() / RESTORE_DURATION_MS).coerceIn(0f, 1f)

    /** Scale at collapse [progress]: 1 -> [QUIET_SCALE]. */
    fun scaleAt(progress: Float): Float {
        val p = progress.coerceIn(0f, 1f)
        return 1f + (QUIET_SCALE - 1f) * p
    }

    /** Opacity at collapse [progress]: 1 -> [QUIET_ALPHA]. */
    fun alphaAt(progress: Float): Float {
        val p = progress.coerceIn(0f, 1f)
        return 1f + (QUIET_ALPHA - 1f) * p
    }

    /** Scale recovering from the quiet dock at restore [progress]. */
    fun restoreScaleAt(progress: Float): Float {
        val p = progress.coerceIn(0f, 1f)
        return QUIET_SCALE + (1f - QUIET_SCALE) * p
    }

    /** Opacity recovering from the quiet dock at restore [progress]. */
    fun restoreAlphaAt(progress: Float): Float {
        val p = progress.coerceIn(0f, 1f)
        return QUIET_ALPHA + (1f - QUIET_ALPHA) * p
    }

    /**
     * Reduced-motion equivalent: no settle animation — the dock is
     * reached (and left) in one step, so progress is binary.
     */
    fun progressWithReducedMotion(progress: Float, reducedMotion: Boolean): Float =
        if (reducedMotion) (if (progress > 0f) 1f else 0f) else progress.coerceIn(0f, 1f)
}
