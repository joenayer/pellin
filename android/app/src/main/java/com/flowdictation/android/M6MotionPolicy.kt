package com.flowdictation.android

import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow

/**
 * Pure motion maths for the M6 dictation glyph (logo-mic/m6-motion-system.html
 * spec v2, with the listening state driven by the real mic level per
 * m6-motion-v4.html's `window.__drive`, which supersedes the CSS loop).
 *
 * Curves (shared tokens, also used via PathInterpolator at the draw sites):
 * ease-out cubic-bezier(0.23, 1, 0.32, 1); ease-in-out
 * cubic-bezier(0.77, 0, 0.175, 1); drawer cubic-bezier(0.32, 0.72, 0, 1).
 * Only scale and opacity ever move.
 *
 * This object holds no Android state so every constant the spec pins can be
 * unit-tested: the attack/release smoothing, the head-scale formula, the
 * 0.07 arc gate, the arc rate/opacity flight, and the state-to-visual map.
 */
internal object M6MotionPolicy {

    // -- Listening: level smoothing (Joel's rule: the glyph rides the real
    // mic level; attack ~60 ms, release ~180 ms — the same constants the
    // live disc already used for its bars). --------------------------------

    const val ATTACK_MS = 60f
    const val RELEASE_MS = 180f

    /** Time constant for one smoothing step: fast rise, slower fall. */
    fun smoothingTauMs(current: Float, target: Float): Float =
        if (target > current) ATTACK_MS else RELEASE_MS

    /** One exponential smoothing step toward [target] over [dtMs]. */
    fun smooth(current: Float, target: Float, dtMs: Float): Float {
        val k = 1f - exp(-dtMs / smoothingTauMs(current, target))
        return current + (target - current) * k
    }

    // -- Listening: head scale and sound arcs -------------------------------

    /** Head scale gain at full level: scale = 1 + 0.085 x level. */
    const val HEAD_SCALE_GAIN = 0.085f

    fun headScale(level01: Float): Float =
        1f + HEAD_SCALE_GAIN * level01.coerceIn(0f, 1f)

    /** Below this level there are NO arcs at all: silence is a still glyph. */
    const val ARC_GATE_LEVEL = 0.07f

    /** The level span over which arc emission fades in above the gate. */
    const val ARC_GATE_SPAN = 0.22f

    fun arcsActive(level01: Float): Boolean =
        level01.coerceIn(0f, 1f) >= ARC_GATE_LEVEL

    /** Emission gate from __drive: clamp((level - 0.07) / 0.22, 0, 1). */
    fun arcGate(level01: Float): Float =
        ((level01.coerceIn(0f, 1f) - ARC_GATE_LEVEL) / ARC_GATE_SPAN).coerceIn(0f, 1f)

    /** Arc flight rate from __drive: 0.45 + 0.55 x level. */
    fun arcRate(level01: Float): Float =
        0.45f + 0.55f * level01.coerceIn(0f, 1f)

    /** Seconds one arc flight lasts at rate 1 (the __drive t / 1.15 term). */
    const val ARC_FLIGHT_SECONDS = 1.15f

    /** Number of arc pairs that fly (inner, outer, outermost). */
    const val ARC_PAIRS = 3

    /**
     * One frame's arc-phase advance, in flights (BUG-13).
     *
     * The phase is the INTEGRAL of the level-driven rate over time — this
     * increment is all a frame may add. The pre-BUG-13 formula instead
     * multiplied the TOTAL elapsed time by the CURRENT rate, so every
     * level change retroactively rescaled all past time and every arc
     * teleported; accumulating this increment per frame makes a level
     * change only speed the arcs up or slow them down from here on.
     * A non-positive step adds nothing: there is no other clock and no
     * canned loop behind the phase.
     */
    fun arcPhaseAdvance(dtSeconds: Float, level01: Float): Float {
        if (dtSeconds <= 0f) return 0f
        return dtSeconds / ARC_FLIGHT_SECONDS * arcRate(level01)
    }

    /**
     * Flight progress 0..1 of arc pair [pairIndex] from the phase the
     * drawable has accumulated so far (see [M6ArcPhaseAccumulator]).
     * Pairs are staggered by a third of a flight, exactly as __drive
     * offsets k / 3.
     */
    fun arcPhaseFromAccumulated(accumulatedPhase: Float, pairIndex: Int): Float {
        val raw = accumulatedPhase + pairIndex.toFloat() / ARC_PAIRS
        val frac = raw % 1f
        return if (frac < 0f) frac + 1f else frac
    }

    /** Opacity over one flight: gate x (1 - p)^1.4 x (0.3 + 0.7 x level). */
    fun arcOpacity(level01: Float, phase: Float): Float {
        val p = phase.coerceIn(0f, 1f)
        return arcGate(level01) * (1f - p).pow(1.4f) *
            (0.3f + 0.7f * level01.coerceIn(0f, 1f))
    }

    /** Outward travel over one flight, in spec px (the __drive stage is 200 px wide). */
    fun arcTravel(level01: Float, phase: Float): Float =
        phase.coerceIn(0f, 1f) * (3f + 9f * level01.coerceIn(0f, 1f))

    /** Arc scale over one flight: 0.88 + 0.18 x p. */
    fun arcScale(phase: Float): Float = 0.88f + 0.18f * phase.coerceIn(0f, 1f)

    // -- Idle: breathe --------------------------------------------------------

    const val BREATHE_PERIOD_MS = 4200L
    const val BREATHE_MAX_SCALE = 1.02f

    /** 4.2 s ease-in-out breathe between 1 and 1.02 (a cosine ease). */
    fun breatheScale(elapsedMs: Long): Float {
        val t = (elapsedMs % BREATHE_PERIOD_MS).toFloat() / BREATHE_PERIOD_MS
        return 1f + (BREATHE_MAX_SCALE - 1f) * 0.5f * (1f - cos(2f * Math.PI.toFloat() * t))
    }

    // -- Thinking: orbit + pulse ----------------------------------------------

    const val THINK_PERIOD_MS = 1800L
    const val THINK_MIN_ALPHA = 0.45f

    /** Constant-speed orbit angle: one turn per 1.8 s, linear. */
    fun orbitDegrees(elapsedMs: Long): Float =
        (elapsedMs % THINK_PERIOD_MS).toFloat() / THINK_PERIOD_MS * 360f

    /** Glyph opacity pulse 0.45 <-> 1 over the same 1.8 s. */
    fun thinkingAlpha(elapsedMs: Long): Float {
        val t = (elapsedMs % THINK_PERIOD_MS).toFloat() / THINK_PERIOD_MS
        val mid = (1f + THINK_MIN_ALPHA) / 2f
        val amp = (1f - THINK_MIN_ALPHA) / 2f
        return mid - amp * cos(2f * Math.PI.toFloat() * t)
    }

    // -- Delivered: the check ---------------------------------------------------
    // One-shot, never a loop: the check draws in over 600 ms (ease-out is
    // applied by the draw site), holds, then fades over 200 ms while the
    // head — faded to 0.18 while the check is up — returns.

    const val CHECK_DRAW_MS = 600L
    const val CHECK_HOLD_END_MS = 1200L
    const val CHECK_FADE_END_MS = 1400L
    const val DELIVERED_HEAD_ALPHA = 0.18f

    /** Raw draw progress 0..1 over [CHECK_DRAW_MS]. */
    fun checkDrawProgress(elapsedMs: Long): Float =
        (elapsedMs.toFloat() / CHECK_DRAW_MS).coerceIn(0f, 1f)

    fun checkAlpha(elapsedMs: Long): Float = when {
        elapsedMs < CHECK_HOLD_END_MS -> 1f
        elapsedMs >= CHECK_FADE_END_MS -> 0f
        else -> 1f - (elapsedMs - CHECK_HOLD_END_MS).toFloat() /
            (CHECK_FADE_END_MS - CHECK_HOLD_END_MS)
    }

    /** Head alpha: -> 0.18 across the draw, held, then back to 1 on the fade. */
    fun deliveredHeadAlpha(elapsedMs: Long): Float = when {
        elapsedMs < CHECK_DRAW_MS -> {
            val p = checkDrawProgress(elapsedMs)
            1f + (DELIVERED_HEAD_ALPHA - 1f) * p
        }
        elapsedMs < CHECK_HOLD_END_MS -> DELIVERED_HEAD_ALPHA
        elapsedMs >= CHECK_FADE_END_MS -> 1f
        else -> {
            val p = (elapsedMs - CHECK_HOLD_END_MS).toFloat() /
                (CHECK_FADE_END_MS - CHECK_HOLD_END_MS)
            DELIVERED_HEAD_ALPHA + (1f - DELIVERED_HEAD_ALPHA) * p
        }
    }

    fun deliveredFinished(elapsedMs: Long): Boolean = elapsedMs >= CHECK_FADE_END_MS

    // -- Arrival: the bubble's spring -------------------------------------------
    // From scale 0.9, one soft overshoot to at most 1.045, ~450 ms — the
    // spec's pop curve, entrance segment only. Never from scale 0.

    const val ARRIVAL_DURATION_MS = 450L
    const val ARRIVAL_FROM_SCALE = 0.9f
    const val ARRIVAL_OVERSHOOT = 1.045f

    private val ARRIVAL_KEYS = arrayOf(
        0f to ARRIVAL_FROM_SCALE,
        0.44f to ARRIVAL_OVERSHOOT,
        0.72f to 0.985f,
        1f to 1f,
    )

    /** Piecewise arrival scale for progress 0..1 (mirrors the animator keyframes). */
    fun arrivalScale(progress: Float): Float {
        val p = progress.coerceIn(0f, 1f)
        for (i in 1 until ARRIVAL_KEYS.size) {
            val (t1, v1) = ARRIVAL_KEYS[i]
            if (p <= t1) {
                val (t0, v0) = ARRIVAL_KEYS[i - 1]
                return v0 + (v1 - v0) * ((p - t0) / (t1 - t0))
            }
        }
        return 1f
    }

    // -- First-run draw-in -----------------------------------------------------

    /** The head ring draws itself once: its circumference is ~98 glyph units. */
    const val DRAW_IN_RING_UNITS = 98f
    const val DRAW_IN_DURATION_MS = 1400L

    /** Ring draw progress 0..1; the rest of the glyph rises in behind it. */
    fun drawInRingProgress(elapsedMs: Long): Float =
        (elapsedMs.toFloat() / DRAW_IN_DURATION_MS).coerceIn(0f, 1f)

    fun drawInRestAlpha(elapsedMs: Long): Float {
        val t = elapsedMs.toFloat() / DRAW_IN_DURATION_MS
        return ((t - 0.3f) / 0.18f).coerceIn(0f, 1f)
    }

    // -- Preparing: the cold-model visual (B6, Round 15) -------------------------
    // PREPARING used to map to IDLE, so a cold-model tap looked like nothing
    // happened. The preparing visual is deliberately restrained and distinct
    // from both neighbours: the head ring draws itself in to
    // [PREPARING_RING_MAX_SWEEP] of a turn (a segment, never the full
    // first-run circle) while the whole glyph pulses in opacity between
    // [PREPARING_MIN_ALPHA] and [PREPARING_MAX_ALPHA] and breathes DOWN in
    // scale (0.98 <-> 1.0 — the idle breathe only ever grows past 1). There
    // is no orbit: the dashed orbit belongs to THINKING alone. Only scale
    // and opacity move. Period 2.4 s sits between thinking's 1.8 s and the
    // breathe's 4.2 s. Reduced motion: the static mid-state below.

    const val PREPARING_PERIOD_MS = 2400L
    const val PREPARING_MIN_ALPHA = 0.55f
    const val PREPARING_MAX_ALPHA = 0.90f
    const val PREPARING_MIN_SCALE = 0.98f
    const val PREPARING_RING_MAX_SWEEP = 0.75f
    const val PREPARING_REDUCED_ALPHA = 0.75f
    const val PREPARING_REDUCED_SWEEP = 0.5f

    /** Opacity pulse 0.55 <-> 0.90 over 2.4 s (a cosine ease, like thinking's). */
    fun preparingAlpha(elapsedMs: Long): Float {
        val t = (elapsedMs % PREPARING_PERIOD_MS).toFloat() / PREPARING_PERIOD_MS
        val mid = (PREPARING_MAX_ALPHA + PREPARING_MIN_ALPHA) / 2f
        val amp = (PREPARING_MAX_ALPHA - PREPARING_MIN_ALPHA) / 2f
        return mid - amp * cos(2f * Math.PI.toFloat() * t)
    }

    /** Scale 0.98 <-> 1.0 over the same 2.4 s — never above 1 (cf. breathe). */
    fun preparingScale(elapsedMs: Long): Float {
        val t = (elapsedMs % PREPARING_PERIOD_MS).toFloat() / PREPARING_PERIOD_MS
        val mid = (1f + PREPARING_MIN_SCALE) / 2f
        val amp = (1f - PREPARING_MIN_SCALE) / 2f
        return mid - amp * cos(2f * Math.PI.toFloat() * t)
    }

    /** Ring draw-in segment: grows 0 -> 0.75 of a turn per period, then restarts. */
    fun preparingRingSweep(elapsedMs: Long): Float {
        val t = (elapsedMs % PREPARING_PERIOD_MS).toFloat() / PREPARING_PERIOD_MS
        return t * PREPARING_RING_MAX_SWEEP
    }

    // -- Exit: leave along the path you entered (B1, Round 15) -------------------
    // Arrival is a 450 ms spring from 0.9; hide() used to removeView instantly.
    // The mirrored exit runs ~180 ms from the PRESENTATION value (whatever
    // scale/alpha the view shows when hide is called — mid-arrival included),
    // scaling toward 0.92 while alpha fades out. A re-show cancels it and the
    // arrival restarts from the then-current value (BubbleManager wiring is
    // the integration hand-off in WIRING.md). Reduced motion: crossfade only
    // — scale frozen at the presentation value, shorter duration.

    const val EXIT_DURATION_MS = 180L
    const val EXIT_TO_SCALE = 0.92f
    const val REDUCED_EXIT_DURATION_MS = 120L

    /** Exit progress 0..1 over [EXIT_DURATION_MS]. */
    fun exitProgress(elapsedMs: Long): Float =
        (elapsedMs.toFloat() / EXIT_DURATION_MS).coerceIn(0f, 1f)

    /** Scale at exit [progress], interpolating from the presentation value. */
    fun exitScale(progress: Float, fromScale: Float): Float {
        val p = progress.coerceIn(0f, 1f)
        return fromScale + (EXIT_TO_SCALE - fromScale) * p
    }

    /** Alpha at exit [progress], fading from the presentation value to 0. */
    fun exitAlpha(progress: Float, fromAlpha: Float): Float =
        fromAlpha * (1f - progress.coerceIn(0f, 1f))

    /** Reduced-motion exit: no scale travel at all, alpha carries the exit. */
    fun exitScaleReduced(fromScale: Float): Float = fromScale

    // -- Pressed: tap-mode feedback on touch-down (B11, Round 15) ------------------
    // The disc shows its pressed treatment the instant the finger lands
    // (scale 0.97, 100 ms ease-out); the tap's DECISION still happens on
    // release through the existing gesture policy — pressing never commits.
    // Reduced motion: scale frozen, the alpha dip carries the press.

    const val PRESSED_SCALE = 0.97f
    const val PRESSED_IN_MS = 100L
    const val PRESSED_REDUCED_ALPHA = 0.85f

    /** Pressed scale [elapsedMs] into the press: 1 -> 0.97, cubic ease-out. */
    fun pressedScale(elapsedMs: Long): Float {
        val p = (elapsedMs.toFloat() / PRESSED_IN_MS).coerceIn(0f, 1f)
        val eased = 1f - (1f - p) * (1f - p) * (1f - p)
        return 1f + (PRESSED_SCALE - 1f) * eased
    }

    /** Reduced-motion pressed treatment: scale never moves. */
    fun pressedScaleReduced(): Float = 1f

    // -- Frame loop cadence ------------------------------------------------------
    // The disc's frame runnable reposts at this interval. LIVE-class modes
    // (and the one-shot draw-in) need the full 16 ms rate: the listening
    // glyph rides the mic level and the orbit/check animate frame by frame.
    // IDLE only breathes — a 4.2 s cosine sampled from elapsed time — so it
    // is sampled at a slow cadence instead: 150 ms sampling of that cosine
    // is visually identical, and the overlay no longer wakes the main
    // thread ~60x/s all day (P0-1 §1.1). The breathe's shape and period do
    // not change; only its sampling rate does. PAUSED never loops at all
    // (the drawable gates it in needsLoop); its interval here is the fast
    // rate, unused.

    /** Fast cadence: live / thinking / delivered / draw-in frames. */
    const val FRAME_MS = 16L

    /** Slow cadence for the idle breathe only. */
    const val IDLE_FRAME_MS = 150L

    /** Pure interval choice for one frame repost. */
    fun frameIntervalMs(mode: LiveDiscMode, drawInActive: Boolean): Long =
        if (drawInActive) FRAME_MS
        else when (mode) {
            LiveDiscMode.IDLE -> IDLE_FRAME_MS
            LiveDiscMode.LIVE, LiveDiscMode.CANCEL_ARMED,
            LiveDiscMode.THINKING, LiveDiscMode.DELIVERED,
            LiveDiscMode.PREPARING, LiveDiscMode.PAUSED -> FRAME_MS
        }

    // -- State -> visual ---------------------------------------------------------

    /**
     * The one state-to-visual map for the disc. [verifiedInserted] is true
     * only for the delivery the app has verified (the auto-insert chip);
     * an unverified send never maps to [LiveDiscMode.DELIVERED], so the
     * check can never claim a delivery that did not happen.
     */
    fun visualFor(state: DictState, paused: Boolean, verifiedInserted: Boolean): LiveDiscMode =
        when (state) {
            DictState.RECORDING -> if (paused) LiveDiscMode.PAUSED else LiveDiscMode.LIVE
            DictState.TRANSCRIBING -> LiveDiscMode.THINKING
            DictState.IDLE -> if (verifiedInserted) LiveDiscMode.DELIVERED else LiveDiscMode.IDLE
            // B6: PREPARING has its own visual now; DISCARDING (mic cleanup,
            // no user wait to explain) keeps the idle face.
            DictState.PREPARING -> LiveDiscMode.PREPARING
            DictState.DISCARDING -> LiveDiscMode.IDLE
        }
}

/**
 * The accumulated listening-arc phase for one disc (BUG-13).
 *
 * Owned by LiveDiscDrawable — one instance per drawable — and advanced
 * once per frame with that frame's dt and the current (smoothed) mic
 * level: phase += dt / [M6MotionPolicy.ARC_FLIGHT_SECONDS] x
 * [M6MotionPolicy.arcRate]. That is the whole motion: no wall clock is
 * read in here, so the phase cannot move except by the level-driven
 * rate the caller feeds in, and a level step changes only future
 * advances, never the phase already accumulated.
 *
 * The stored value is the shared flight phase in 0..1, wrapped on each
 * advance so a long take cannot lose float precision; each pair's
 * third-of-a-flight offset is added at read time in [phase]. Pure and
 * clock-free, so the continuity properties are JVM-tested.
 */
internal class M6ArcPhaseAccumulator {

    private var accumulatedPhase = 0f

    /** Back to the pairs' rest offsets; called when listening is (re)entered. */
    fun reset() {
        accumulatedPhase = 0f
    }

    /** Adds one frame's level-driven advance (see [M6MotionPolicy.arcPhaseAdvance]). */
    fun advance(dtSeconds: Float, level01: Float) {
        val next = accumulatedPhase + M6MotionPolicy.arcPhaseAdvance(dtSeconds, level01)
        val frac = next % 1f
        accumulatedPhase = if (frac < 0f) frac + 1f else frac
    }

    /** Flight progress 0..1 of arc pair [pairIndex], offset included. */
    fun phase(pairIndex: Int): Float =
        M6MotionPolicy.arcPhaseFromAccumulated(accumulatedPhase, pairIndex)
}
