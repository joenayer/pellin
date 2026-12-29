package com.flowdictation.android

/** Actions that can be assigned to the floating bubble's touch-and-hold gesture. */
internal enum class BubbleGestureAction {
    HOLD_TO_TALK,
    RESIZE,
    PAUSE_RESUME,
    DISCARD,
    OPEN_FLOW,
    OPEN_SETTINGS,
    NONE,
}

/**
 * Side-effect-free decisions for bubble touch handling (design/2.0.1/DESIGN.md §8).
 *
 * Wren has no double or triple tap: waiting to see whether a second tap follows cost 300 ms
 * on every start. A tap acts at once. With hold-to-talk, the microphone opens on touch-down
 * so the first word is never lost, and the gesture is decided at release:
 * released within [HOLD_DECIDE_MS] it was a tap (keep listening); still pressed, it was
 * push-to-talk (release finishes, even if the finger drifted); moved before the hold decision, it was a drag (the audio is thrown away).
 */
internal object BubbleGesturePolicy {
    enum class Decision { NONE, START, STOP, CANCEL, DISCARD, RESIZE, PAUSE_RESUME, OPEN_FLOW, OPEN_SETTINGS, PAUSE, RESUME, KEEP_LISTENING }

    // -- Gesture constants: the one table (B12, Round 15) ---------------------
    // Every bubble gesture timing lives here — value · purpose · evidence.
    // BubbleManager keeps NO gesture timing of its own after the B12 wiring
    // hand-off (WIRING.md); its former private HOLD_MS was this same 400.
    //
    // | Constant                  | Value  | Purpose                                                        | Evidence |
    // |---------------------------|--------|----------------------------------------------------------------|----------|
    // | HOLD_MS                   | 400 ms | Delay before a configured long-press action fires (holdRunnable: RESIZE / PAUSE_RESUME / DISCARD / OPEN_* / hold-to-talk's non-touch-down path) | BubbleManager.HOLD_MS, shipped value, moved unchanged |
    // | HOLD_DECIDE_MS            | 300 ms | A press that opened the mic on touch-down is push-to-talk at/after this; shorter was a tap (KEEP_LISTENING) | Shipped; pinned in BubbleGesturePolicyTest |
    // | LIVE_REVEAL_MS            | 120 ms | Live colour waits this long after a touch-down start, so a quick drag never flashes a live mic | Shipped; pinned (< HOLD_DECIDE_MS) |
    // | LIVE_HOLD_PAUSE_MS        | 400 ms | Holding the already-live disc this long pauses; the pause survives release | Shipped; pinned. Same NUMBER as HOLD_MS, different gesture — do not merge |
    // | ACTIVE_TAP_SUPPRESSION_MS | 500 ms | After a stop/cancel/finish tap, the rest of that tap burst is ignored | Shipped; pinned in BubbleTapSequence tests |
    // | TOUCH_SLOP_DP             | 8 dp   | Nominal distance a press may wander before it becomes a drag. DOCUMENTATION ONLY: the runtime value stays ViewConfiguration.scaledTouchSlop at the call site (device-scaled) | Android platform default slop |
    // | VELOCITY_WINDOW_MS        | 100 ms | Release velocity is measured over the last moves inside this window (B2) | Apple fluid-interfaces practice; Round 15 |
    //
    /** Delay before a configured long-press action fires. */
    const val HOLD_MS = 400L

    /** A press still held at this point is push-to-talk; a shorter press was a tap. */
    const val HOLD_DECIDE_MS = 300L

    /** The live colour waits this long after touch-down, so a drag never shows a live mic. */
    const val LIVE_REVEAL_MS = 120L

    /** After a tap stops or cancels, the rest of that tap burst is ignored. */
    const val ACTIVE_TAP_SUPPRESSION_MS = 500L

    /** Holding an already-live disc this long pauses (H3); the pause survives release. */
    const val LIVE_HOLD_PAUSE_MS = 400L

    /** Nominal touch slop in dp (see the table: runtime uses the device value). */
    const val TOUCH_SLOP_DP = 8f

    /**
     * Whether touch-down should open the microphone before the gesture is known. [canStart]
     * is false without the microphone permission or (typing mode) a focused text field: then a
     * drag must stay silent, and only a real tap explains why recording cannot begin.
     */
    fun opensMicOnTouchDown(
        state: DictState,
        longPressAction: BubbleGestureAction,
        resizeMode: Boolean,
        suppressed: Boolean,
        canStart: Boolean = true,
    ): Boolean = state == DictState.IDLE && longPressAction == BubbleGestureAction.HOLD_TO_TALK &&
        !resizeMode && !suppressed && canStart

    /**
     * Release (or drag) of a press that opened the microphone on touch-down. A held press
     * owns its stop even if the finger drifted; only a drag before the hold decision cancels.
     */
    fun onEarlyRelease(heldMs: Long, dragged: Boolean): Decision = when {
        heldMs >= HOLD_DECIDE_MS -> Decision.STOP
        dragged -> Decision.CANCEL
        else -> Decision.KEEP_LISTENING
    }

    fun onHold(recordingAtDown: Boolean, idleAtDown: Boolean, dragged: Boolean): Decision =
        when {
            dragged -> Decision.NONE
            recordingAtDown -> Decision.PAUSE
            idleAtDown -> Decision.START
            else -> Decision.NONE
        }

    /** A configured long hold toggles pause state; unlike hold-to-talk it survives release. */
    fun onPauseResumeToggle(currentlyPaused: Boolean): Decision =
        if (currentlyPaused) Decision.RESUME else Decision.PAUSE

    fun onHoldRelease(pauseFired: Boolean, holdFired: Boolean, dragged: Boolean): Decision =
        when {
            // A live-disc hold pause is persistent: letting go never resumes by itself.
            pauseFired -> Decision.NONE
            holdFired -> Decision.STOP
            dragged -> Decision.NONE
            else -> Decision.NONE
        }

    fun onCancel(holdFired: Boolean, pauseFired: Boolean = false): Decision =
        if (pauseFired) Decision.NONE else if (holdFired) Decision.CANCEL else Decision.NONE

    /**
     * Whether a 400 ms hold starting on the live disc should pause. Only a press that
     * began while already listening hands-free can pause: a press that opened the
     * microphone on touch-down is push-to-talk and must never be reinterpreted, and a
     * press on the paused disc is a resume tap or a move. The configured touch-and-hold
     * setting keeps its own behaviour unless it is hold-to-talk or pause/resume.
     */
    fun shouldPauseOnLiveHold(
        longPressAction: BubbleGestureAction,
        stateAtDown: DictState,
        pausedAtDown: Boolean,
        earlyStartPress: Boolean,
        dragged: Boolean,
    ): Boolean =
        !dragged && !earlyStartPress && !pausedAtDown &&
            stateAtDown == DictState.RECORDING &&
            (longPressAction == BubbleGestureAction.HOLD_TO_TALK ||
                longPressAction == BubbleGestureAction.PAUSE_RESUME)

    /**
     * Release of a press on the disc while a take is active. A short tap on the live
     * disc finishes (the same as Done); a tap on the paused disc resumes; a hold that
     * already paused and any drag (a move that keeps the take) do nothing more.
     */
    fun onLiveDiscRelease(pauseFired: Boolean, dragged: Boolean, pausedAtDown: Boolean): Decision =
        when {
            pauseFired -> Decision.NONE
            dragged -> Decision.NONE
            pausedAtDown -> Decision.RESUME
            else -> Decision.STOP
        }

    fun ownsPinch(resizeMode: Boolean, pointerCount: Int): Boolean =
        resizeMode && pointerCount >= 2

    fun exitsResizeModeOnRelease(resizeMode: Boolean, dragged: Boolean, pinched: Boolean, longPressed: Boolean): Boolean =
        resizeMode && !dragged && !pinched && !longPressed

    /**
     * B11: the pressed treatment (M6MotionPolicy.pressedScale) applies on
     * ACTION_DOWN for every tap-mode press outside resize mode. It is a
     * visual only — every Decision still comes from the release paths.
     */
    fun pressedAppliesOnTouchDown(resizeMode: Boolean): Boolean = !resizeMode

    // -- Release velocity (B2, Round 15) --------------------------------------
    // Measured from the moves inside the last [VELOCITY_WINDOW_MS] before
    // release (BubbleVelocityTracker below); the gesture layer exposes it
    // as this pure value for the projection in B3.

    /** Release velocity in px/s per axis. */
    data class Velocity(val xPxPerSec: Float, val yPxPerSec: Float)

    /** How far back release velocity is measured. */
    const val VELOCITY_WINDOW_MS = 100L

    // -- Momentum projection + edge settle (B3, Round 15) ----------------------
    // Apple's projection: the resting point is where the drag would coast
    // to under a per-millisecond decay of [PROJECTION_DECAY_PER_MS]:
    //   offset = vPerMs * d / (1 - d)      (v in px/s -> /1000 first)
    // The nearest edge is chosen from the PROJECTED point, never from the
    // release point, and a critically damped spring (damping 1.0, response
    // ~0.35 s) carries the window there — transform/translation only until
    // the final layout commit at the call site.

    const val PROJECTION_DECAY_PER_MS = 0.998

    /** Coast distance in px for a release at [velocityPxPerSec]. */
    fun projectionOffsetPx(velocityPxPerSec: Float): Float =
        (velocityPxPerSec / 1000f) *
            (PROJECTION_DECAY_PER_MS / (1.0 - PROJECTION_DECAY_PER_MS)).toFloat()

    /** Where one axis comes to rest if released at [velocityPxPerSec]. */
    fun projectedPosition(currentPx: Float, velocityPxPerSec: Float): Float =
        currentPx + projectionOffsetPx(velocityPxPerSec)

    enum class Edge { LEFT, RIGHT }

    /** The screen edge nearest the projected centre. */
    fun nearestEdge(projectedCenterX: Float, screenWidthPx: Int): Edge =
        if (projectedCenterX < screenWidthPx / 2f) Edge.LEFT else Edge.RIGHT

    /** Centre-x of the disc resting at [edge], inset from the screen edge. */
    fun edgeAnchorCenterX(edge: Edge, screenWidthPx: Int, discWidthPx: Float, edgeInsetPx: Float): Float =
        when (edge) {
            Edge.LEFT -> edgeInsetPx + discWidthPx / 2f
            Edge.RIGHT -> screenWidthPx - edgeInsetPx - discWidthPx / 2f
        }

    const val SPRING_DAMPING_RATIO = 1.0
    const val SPRING_RESPONSE_S = 0.35

    /** Spring stiffness k = (2π / response)² for the settle spring. */
    fun springStiffness(): Double {
        val w = 2.0 * Math.PI / SPRING_RESPONSE_S
        return w * w
    }

    /** Damping coefficient c = 2 · dampingRatio · √k (1.0 = critically damped). */
    fun springDampingCoeff(): Double =
        2.0 * SPRING_DAMPING_RATIO * kotlin.math.sqrt(springStiffness())

    /** One spring integration state: position px, velocity px/s. */
    data class SpringState(val x: Float, val v: Float)

    /** One semi-implicit Euler step of the settle spring toward [target]. */
    fun springStep(state: SpringState, target: Float, dtSec: Float): SpringState {
        val a = -springStiffness() * (state.x - target) - springDampingCoeff() * state.v
        val v = state.v + a.toFloat() * dtSec
        return SpringState(x = state.x + v * dtSec, v = v)
    }

    /** Settled when within half a px and slower than 10 px/s. */
    fun springSettled(state: SpringState, target: Float): Boolean =
        kotlin.math.abs(state.x - target) < 0.5f && kotlin.math.abs(state.v) < 10f

    // -- Rubber-band at the bounds (B4, Round 15) -------------------------------
    // Dragging past a bound used to stop dead at coerceIn. The rubber band
    // (the iOS form, coefficient 0.55) lets the bubble follow the finger
    // with progressive resistance:
    //   offset = dimension * (1 - 1 / (excess * c / dimension + 1))
    // offset(0) = 0, the offset grows monotonically, each further px adds
    // less than the last, and the offset never reaches one full dimension
    // however far the drag goes. On release the B3 spring settles the
    // bubble back inside the bounds.

    const val RUBBER_BAND_COEFFICIENT = 0.55

    /** Resisted distance past a bound for a raw [excessPx] beyond it. */
    fun rubberBandOffset(excessPx: Float, dimensionPx: Float): Float {
        if (excessPx <= 0f || dimensionPx <= 0f) return 0f
        val e = excessPx.toDouble()
        val d = dimensionPx.toDouble()
        return (d * (1.0 - 1.0 / (e * RUBBER_BAND_COEFFICIENT / d + 1.0))).toFloat()
    }

    /**
     * [rawPx] rubber-banded into [minPx]..[maxPx]: inside the bounds the
     * value passes through unchanged; outside it is resisted per
     * [rubberBandOffset] with [dimensionPx] the travel dimension (the
     * screen extent on that axis).
     */
    fun rubberBanded(rawPx: Float, minPx: Float, maxPx: Float, dimensionPx: Float): Float = when {
        rawPx < minPx -> minPx - rubberBandOffset(minPx - rawPx, dimensionPx)
        rawPx > maxPx -> maxPx + rubberBandOffset(rawPx - maxPx, dimensionPx)
        else -> rawPx
    }
}

/**
 * B2: accumulates a drag's recent moves and reports the release velocity.
 *
 * Pure and clock-free: the caller feeds (timeMs, xPx, yPx) on each move
 * and asks for [velocity] at release. Only samples inside the last
 * [BubbleGesturePolicy.VELOCITY_WINDOW_MS] count, and the velocity is the
 * first-to-last slope across that window — the standard last-moves
 * estimate, stable against single-frame jitter.
 */
internal class BubbleVelocityTracker(
    private val windowMs: Long = BubbleGesturePolicy.VELOCITY_WINDOW_MS,
) {
    private data class Sample(val timeMs: Long, val xPx: Float, val yPx: Float)

    private val samples = mutableListOf<Sample>()

    fun add(timeMs: Long, xPx: Float, yPx: Float) {
        samples.add(Sample(timeMs, xPx, yPx))
        val cutoff = timeMs - windowMs
        samples.removeAll { it.timeMs < cutoff }
    }

    fun clear() {
        samples.clear()
    }

    /** Velocity over the window ending at [nowMs]; zero without two samples. */
    fun velocity(nowMs: Long): BubbleGesturePolicy.Velocity {
        val window = samples.filter { it.timeMs >= nowMs - windowMs }
        if (window.size < 2) return BubbleGesturePolicy.Velocity(0f, 0f)
        val first = window.first()
        val last = window.last()
        val dtMs = last.timeMs - first.timeMs
        if (dtMs <= 0L) return BubbleGesturePolicy.Velocity(0f, 0f)
        val scale = 1000f / dtMs
        return BubbleGesturePolicy.Velocity(
            xPxPerSec = (last.xPx - first.xPx) * scale,
            yPxPerSec = (last.yPx - first.yPx) * scale,
        )
    }
}

/**
 * Turns taps into commands with no multi-tap wait. An idle tap starts at once. Active taps
 * stop or cancel at once, then later taps in that same burst are ignored so a nervous
 * double tap cannot start a second recording.
 */
internal class BubbleTapSequence(
    private val suppressionMs: Long = BubbleGesturePolicy.ACTIVE_TAP_SUPPRESSION_MS,
) {
    private var suppressUntilMs = 0L

    fun isSuppressed(nowMs: Long): Boolean = nowMs < suppressUntilMs

    /** Done and Discard suppress a restart for the same interval as a stopping tap. */
    fun noteFinishOrDiscard(nowMs: Long) {
        suppressUntilMs = nowMs + suppressionMs
    }

    fun onTap(nowMs: Long, state: DictState, paused: Boolean = false): BubbleGesturePolicy.Decision {
        if (isSuppressed(nowMs)) return BubbleGesturePolicy.Decision.NONE
        return when (state) {
            // Tapping the paused disc resumes; it must not suppress the finishing tap.
            DictState.RECORDING -> if (paused) {
                BubbleGesturePolicy.Decision.RESUME
            } else {
                suppressUntilMs = nowMs + suppressionMs
                BubbleGesturePolicy.Decision.STOP
            }
            DictState.PREPARING -> {
                suppressUntilMs = nowMs + suppressionMs
                BubbleGesturePolicy.Decision.CANCEL
            }
            DictState.TRANSCRIBING, DictState.DISCARDING -> BubbleGesturePolicy.Decision.NONE
            DictState.IDLE -> BubbleGesturePolicy.Decision.START
        }
    }
}
