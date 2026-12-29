package com.flowdictation.android

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.animation.PathInterpolator
import kotlin.math.min

/** Visual states of a record disc. Only [LIVE] and [CANCEL_ARMED] use the live red. */
internal enum class LiveDiscMode { IDLE, LIVE, PAUSED, CANCEL_ARMED, THINKING, DELIVERED, PREPARING }

internal object LiveMotion {
    /** True when the person has turned animation off system-wide or in accessibility. */
    fun reduced(context: Context): Boolean {
        if (!ValueAnimator.areAnimatorsEnabled()) return true
        val scale = try {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        } catch (_: Exception) {
            1f
        }
        return scale == 0f
    }

    /** cubic-bezier(0.23, 1, 0.32, 1) — the spec's strong ease-out. */
    val EASE_OUT = PathInterpolator(0.23f, 1f, 0.32f, 1f)

    /** cubic-bezier(0.77, 0, 0.175, 1) — the spec's strong ease-in-out. */
    val EASE_IN_OUT = PathInterpolator(0.77f, 0f, 0.175f, 1f)
}

/**
 * The one live-disc drawing used by the floating bubble and the Home record disc.
 *
 * Every state draws the M6 glyph (logo-mic/final: head ring cx54 cy33 r15.5
 * sw5, grille lines y29 / y35.5 sw2.8, stem and base rects), code-drawn from
 * the SVG geometry and scaled to the disc; [M6MotionPolicy] holds the maths.
 *
 * - IDLE: the glyph breathes, 4.2 s ease-in-out, scale 1 <-> 1.02.
 * - LIVE: Joel's rule — no loop. The head scales with the REAL mic level
 *   (attack ~60 ms / release ~180 ms smoothing, scale = 1 + 0.085 x level)
 *   fed by [setLevel] from the capture pipeline, and sound arcs fly only
 *   while the level is at or above 0.07; on silence the glyph is perfectly
 *   still and arcless. The pre-existing level ring outside the core stays.
 * - THINKING: a dashed arc (r21, dash 34/98 glyph units) orbits the head at
 *   one turn per 1.8 s linear while the glyph opacity pulses 0.45 <-> 1.
 * - DELIVERED: the check M43,34 L51,42 L67,24 draws in over 600 ms
 *   ease-out, holds, fades over 200 ms; the head sits at 0.18 meanwhile.
 *   BubbleManager maps ONLY a verified insertion to this mode.
 * - PREPARING (B6): the head ring draws in to 0.75 of a turn while the
 *   glyph pulses 0.55 <-> 0.90 in opacity and 0.98 <-> 1.0 in scale over
 *   2.4 s ([M6MotionPolicy] preparing section) — the cold-model wait made
 *   visible, distinct from the breathe and from the THINKING orbit.
 * - PAUSED and CANCEL_ARMED keep their pause bars and cross.
 *
 * Reduced motion: no breathe, no orbit, no arc travel — crossfades and the
 * amplitude-driven head scale (fed straight from the level) remain.
 */
internal class LiveDiscDrawable(context: Context) : Drawable() {
    private val density = context.resources.displayMetrics.density
    private val reducedMotion = LiveMotion.reduced(context)
    private val liveColor = context.getColor(R.color.wren_live)
    private val idleColor = WrenColors.discIdle(context)
    private val ringColor = context.getColor(R.color.wren_float_ring)
    private val outlineColor = context.getColor(R.color.wren_float_outline)
    private val onLiveColor = context.getColor(R.color.wren_on_live)
    private val onIdleColor = WrenColors.onDiscIdle(context)

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val arcPath = Path()
    private val checkPath = Path()
    private val checkSegment = Path()
    private val rect = RectF()

    // Per-draw allocation hoists (P0-1 §1.2 Gap 2): one reused GlyphSpace
    // recomputed per draw, one reused PathMeasure re-pathed per draw, and
    // the thinking dash's intervals array (plus the effect itself whenever
    // unit and offset repeat — DashPathEffect is immutable and its offset
    // animates, so a changed offset still builds one, from the same array).
    private val glyphSpace = GlyphSpace()
    private val checkMeasure = PathMeasure()
    private val dashIntervals = FloatArray(2)
    private var dashEffect: DashPathEffect? = null
    private var dashEffectUnit = Float.NaN
    private var dashEffectOffset = Float.NaN

    // Opt-in for the Android overlay only. Home keeps its existing opaque appearance.
    var floatingFills: BubbleAppearanceFills? = null
        set(value) { field = value; invalidateSelf() }
    var floatingShellBehind: Boolean = false
        set(value) { field = value; invalidateSelf() }

    // wD (bubble customization page): the user's disc colour, its paired
    // glyph colour, and the transparency factor. All three default to the
    // shipped rendering — null colours mean "the colours below, as
    // always" and a factor of 1.0 — and they are read only on the
    // floating path, so the Home disc is unchanged. BubbleManager sets
    // them from BubbleControlsPrefs in applyAppearance.
    var floatingDiscColor: Int? = null
        set(value) { field = value; invalidateSelf() }
    var floatingGlyphColor: Int? = null
        set(value) { field = value; invalidateSelf() }
    var floatingAlphaFactor: Float = BubbleCustomizationPolicy.DEFAULT_ALPHA
        set(value) { field = BubbleCustomizationPolicy.clampAlpha(value); invalidateSelf() }

    /**
     * The paint alpha for this draw: the drawable alpha, faded by the
     * user's factor on the floating path only. With no floating fills
     * (Home) or the default factor this equals [alpha] exactly.
     */
    private val drawAlpha: Int
        get() = if (floatingFills != null)
            (alpha * floatingAlphaFactor).toInt().coerceIn(0, 255) else alpha

    private var modeStartedAtMs = SystemClock.uptimeMillis()

    /**
     * D2 (Round 15 integration): determinate progress for the PREPARING
     * visual, 0f..1f — set while a first model load reports real byte
     * progress (RecorderPresentation.loadProgressPercent). When non-null
     * the preparing ring's sweep IS this fraction of its max sweep
     * instead of the time-based draw-in; the opacity pulse still runs.
     * Null (every other case) keeps B6's time-based treatment.
     */
    var preparingProgress: Float? = null
        set(value) {
            field = value?.coerceIn(0f, 1f)
            invalidateSelf()
        }

    // BUG-13: the listening arcs' phase lives here, accumulated per frame
    // from the smoothed level — never derived from total elapsed time, so
    // a level change cannot rescale the past and teleport the arcs.
    // Declared before [mode], whose setter resets it.
    private val arcPhaseAccumulator = M6ArcPhaseAccumulator()

    var mode: LiveDiscMode = LiveDiscMode.IDLE
        set(value) {
            if (field == value) return
            field = value
            modeStartedAtMs = SystemClock.uptimeMillis()
            // BUG-13: a (re)entered listening state starts its arcs from
            // the pairs' rest offsets — the same per-state reset the
            // modeStartedAtMs clock above gets on every mode change.
            if (value == LiveDiscMode.LIVE || value == LiveDiscMode.CANCEL_ARMED) {
                arcPhaseAccumulator.reset()
            }
            if (value != LiveDiscMode.LIVE && value != LiveDiscMode.CANCEL_ARMED) {
                targetLevel = 0f
                smoothedLevel = 0f
            }
            updateLoop()
            invalidateSelf()
        }

    private var targetLevel = 0f
    private var smoothedLevel = 0f
    private var lastFrameMs = 0L

    // First-run draw-in (Main, once ever; the caller persists the flag).
    private var drawInStartedAtMs = 0L
    var onDrawInFinished: (() -> Unit)? = null

    /** Plays the one-time ring draw-in over the idle glyph. No-op under reduced motion. */
    fun playDrawIn() {
        if (reducedMotion) {
            onDrawInFinished?.invoke()
            return
        }
        drawInStartedAtMs = SystemClock.uptimeMillis()
        updateLoop()
        invalidateSelf()
    }

    private fun drawInElapsedMs(now: Long): Long =
        if (drawInStartedAtMs == 0L) -1L else now - drawInStartedAtMs

    private val main = Handler(Looper.getMainLooper())
    private val frame = object : Runnable {
        override fun run() {
            if (!isVisible || reducedMotion) return
            val now = SystemClock.uptimeMillis()
            val dtMs = (now - lastFrameMs).coerceIn(0L, 100L).toFloat()
            lastFrameMs = now
            // P0-1 §9.2 duty-cycle counters for the diagnostics export:
            // two plain writes, no allocation, on an executed frame only.
            DiscLoopStats.framesDrawn += 1
            DiscLoopStats.loopActiveMs += dtMs.toLong()
            if (mode == LiveDiscMode.LIVE || mode == LiveDiscMode.CANCEL_ARMED) {
                smoothedLevel = M6MotionPolicy.smooth(smoothedLevel, targetLevel, dtMs)
                // BUG-13: advance the arc phase by THIS frame's slice of
                // the level-driven rate only (dt is already coerced to
                // 0..100 ms above). Under reduced motion this runnable
                // never runs, so the phase stays at the rest offsets.
                arcPhaseAccumulator.advance(dtMs / 1000f, smoothedLevel)
            }
            val drawIn = drawInElapsedMs(now)
            if (drawIn >= M6MotionPolicy.DRAW_IN_DURATION_MS) {
                drawInStartedAtMs = 0L
                onDrawInFinished?.invoke()
            }
            invalidateSelf()
            if (needsLoop(now)) main.postDelayed(this, currentFrameIntervalMs(now))
        }
    }

    private fun drawInActive(now: Long): Boolean =
        drawInElapsedMs(now) in 0 until M6MotionPolicy.DRAW_IN_DURATION_MS

    /** Repost delay for the current mode: 16 ms live-class, slow in IDLE. */
    private fun currentFrameIntervalMs(now: Long): Long =
        M6MotionPolicy.frameIntervalMs(mode, drawInActive = drawInActive(now))

    private fun needsLoop(now: Long): Boolean {
        if (!isVisible || reducedMotion) return false
        if (drawInActive(now)) return true
        return when (mode) {
            LiveDiscMode.IDLE, LiveDiscMode.LIVE,
            LiveDiscMode.CANCEL_ARMED, LiveDiscMode.THINKING,
            LiveDiscMode.PREPARING -> true
            LiveDiscMode.DELIVERED ->
                now - modeStartedAtMs < M6MotionPolicy.CHECK_FADE_END_MS
            LiveDiscMode.PAUSED -> false
        }
    }

    fun setLevel(level01: Float) {
        if (mode != LiveDiscMode.LIVE && mode != LiveDiscMode.CANCEL_ARMED) return
        targetLevel = level01.coerceIn(0f, 1f)
        if (reducedMotion) invalidateSelf() else updateLoop()
    }

    /** Level the glyph currently shows; exposed for tests. */
    internal fun displayLevel(): Float = if (reducedMotion) targetLevel else smoothedLevel

    private fun updateLoop() {
        main.removeCallbacks(frame)
        val now = SystemClock.uptimeMillis()
        if (needsLoop(now)) {
            lastFrameMs = now
            main.postDelayed(frame, currentFrameIntervalMs(now))
        }
    }

    override fun setVisible(visible: Boolean, restart: Boolean): Boolean {
        val changed = super.setVisible(visible, restart)
        if (visible) updateLoop() else main.removeCallbacks(frame)
        return changed
    }

    private fun dp(value: Float) = value * density

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val outerR = min(b.width(), b.height()) / 2f
        val live = mode == LiveDiscMode.LIVE || mode == LiveDiscMode.CANCEL_ARMED
        val level = displayLevel()
        val now = SystemClock.uptimeMillis()

        // Outer ink outline and white ring keep the edge readable on any host app.
        val floating = floatingFills
        if (floating == null) {
            fill.color = outlineColor
            fill.alpha = drawAlpha
            canvas.drawCircle(cx, cy, outerR, fill)
            fill.color = ringColor
            fill.alpha = drawAlpha
            canvas.drawCircle(cx, cy, outerR - dp(1.5f), fill)
        } else {
            if (!floatingShellBehind) {
                fill.color = ringColor
                fill.alpha = BubbleCustomizationPolicy.fillAlpha255(floating.shell, floatingAlphaFactor)
                canvas.drawCircle(cx, cy, outerR, fill)
            }
            stroke.color = outlineColor
            stroke.alpha = drawAlpha
            stroke.strokeWidth = dp(1.5f)
            stroke.pathEffect = null
            canvas.drawCircle(cx, cy, outerR - dp(0.75f), stroke)
        }

        // The core keeps one fixed size in every state so the disc never jumps.
        val coreR = outerR - dp(CORE_INSET_DP)
        fill.color = if (live) liveColor else if (floating != null) (floatingDiscColor ?: outlineColor) else idleColor
        fill.alpha = if (floating != null) BubbleCustomizationPolicy.fillAlpha255(floating.core, floatingAlphaFactor) else drawAlpha
        canvas.drawCircle(cx, cy, coreR, fill)

        if (floating?.solidBackings == true) {
            fill.color = if (live) liveColor else (floatingDiscColor ?: outlineColor)
            fill.alpha = drawAlpha
            canvas.drawCircle(cx, cy, dp(14f), fill)
        }

        if (live) {
            // Opaque live ring outside the core, across a 3 dp gap, breathing with level.
            val ringWidth = dp(if (reducedMotion) 4f else 3f)
            val breathe = if (reducedMotion) 0f else level * dp(1.2f)
            val ringR = coreR + dp(3f) + ringWidth / 2f + breathe
            stroke.color = liveColor
            stroke.alpha = drawAlpha
            stroke.strokeWidth = ringWidth
            stroke.pathEffect = null
            canvas.drawCircle(cx, cy, ringR.coerceAtMost(outerR - ringWidth / 2f - dp(0.5f)), stroke)
        }

        val glyphColor = if (live) onLiveColor else if (floating != null) (floatingGlyphColor ?: onLiveColor) else onIdleColor
        when (mode) {
            LiveDiscMode.IDLE -> drawIdleM6(canvas, cx, cy, coreR, glyphColor, now)
            LiveDiscMode.LIVE -> drawListeningM6(canvas, cx, cy, coreR, glyphColor, level)
            LiveDiscMode.THINKING -> drawThinkingM6(canvas, cx, cy, coreR, glyphColor, now)
            LiveDiscMode.PREPARING -> drawPreparingM6(canvas, cx, cy, coreR, glyphColor, now)
            LiveDiscMode.DELIVERED -> drawDeliveredM6(canvas, cx, cy, coreR, glyphColor, now)
            LiveDiscMode.PAUSED -> {
                fill.color = glyphColor
                fill.alpha = drawAlpha
                drawPaused(canvas, cx, cy, coreR)
            }
            LiveDiscMode.CANCEL_ARMED -> {
                stroke.color = glyphColor
                stroke.alpha = drawAlpha
                stroke.pathEffect = null
                drawCross(canvas, cx, cy, coreR)
            }
        }
        fill.alpha = drawAlpha
        stroke.alpha = drawAlpha
    }

    // -- The M6 glyph, in its own units -------------------------------------
    // SVG space: the glyph occupies x 25..83, y 4..88 (84 units tall); the
    // origin below centres (54, 46) on the disc centre. Arcs may reach
    // x 4..104 while listening — still inside the disc at this fit.

    /**
     * Reused glyph geometry: [update] recomputes exactly the values the old
     * per-draw construction computed, so drawn output is unchanged.
     */
    private inner class GlyphSpace {
        private var cx = 0f
        private var cy = 0f
        var unit = 0f
            private set
        var headX = 0f
            private set
        var headY = 0f
            private set

        fun update(newCx: Float, newCy: Float, coreR: Float): GlyphSpace {
            cx = newCx
            cy = newCy
            unit = coreR * 2f * GLYPH_FIT / GLYPH_HEIGHT_UNITS
            headX = cx
            headY = cy + (HEAD_CY - CENTRE_Y) * unit
            return this
        }

        fun x(v: Float) = cx + (v - CENTRE_X) * unit
        fun y(v: Float) = cy + (v - CENTRE_Y) * unit
    }

    /** Head: ring + the two grille lines. Scaled about the head centre. */
    private fun drawHead(
        canvas: Canvas, g: GlyphSpace, color: Int, scale: Float, headAlpha: Float,
        ringSweep: Float? = null, ringAlpha: Float = headAlpha,
    ) {
        stroke.color = color
        stroke.strokeCap = Paint.Cap.ROUND
        stroke.pathEffect = null
        val save = canvas.save()
        canvas.scale(scale, scale, g.headX, g.headY)
        stroke.strokeWidth = HEAD_STROKE_UNITS * g.unit
        stroke.alpha = (drawAlpha * ringAlpha).toInt().coerceIn(0, 255)
        if (ringSweep == null) {
            canvas.drawCircle(g.headX, g.headY, HEAD_R_UNITS * g.unit, stroke)
        } else {
            rect.set(
                g.headX - HEAD_R_UNITS * g.unit, g.headY - HEAD_R_UNITS * g.unit,
                g.headX + HEAD_R_UNITS * g.unit, g.headY + HEAD_R_UNITS * g.unit,
            )
            canvas.drawArc(rect, -90f, 360f * ringSweep, false, stroke)
        }
        stroke.strokeWidth = GRILLE_STROKE_UNITS * g.unit
        stroke.alpha = (drawAlpha * headAlpha).toInt().coerceIn(0, 255)
        canvas.drawLine(g.x(42.8f), g.y(29f), g.x(65.2f), g.y(29f), stroke)
        canvas.drawLine(g.x(42.4f), g.y(35.5f), g.x(65.6f), g.y(35.5f), stroke)
        canvas.restoreToCount(save)
    }

    /** Stem + base, filled. */
    private fun drawStemBase(canvas: Canvas, g: GlyphSpace, color: Int, partAlpha: Float) {
        fill.color = color
        fill.alpha = (drawAlpha * partAlpha).toInt().coerceIn(0, 255)
        rect.set(g.x(51.7f), g.y(49f), g.x(56.3f), g.y(71f))
        val stemRx = 2.3f * g.unit
        canvas.drawRoundRect(rect, stemRx, stemRx, fill)
        rect.set(g.x(42.5f), g.y(72f), g.x(65.5f), g.y(76.8f))
        val baseRx = 2.4f * g.unit
        canvas.drawRoundRect(rect, baseRx, baseRx, fill)
    }

    private fun drawIdleM6(canvas: Canvas, cx: Float, cy: Float, coreR: Float, color: Int, now: Long) {
        val g = glyphSpace.update(cx, cy, coreR)
        val drawIn = drawInElapsedMs(now)
        if (drawIn in 0 until M6MotionPolicy.DRAW_IN_DURATION_MS) {
            // First run only: the ring draws itself, the rest rises in behind.
            val sweep = LiveMotion.EASE_IN_OUT.getInterpolation(
                M6MotionPolicy.drawInRingProgress(drawIn))
            val rest = M6MotionPolicy.drawInRestAlpha(drawIn)
            drawHead(canvas, g, color, 1f, rest, ringSweep = sweep, ringAlpha = 1f)
            drawStemBase(canvas, g, color, rest)
            return
        }
        val breathe = if (reducedMotion) 1f else M6MotionPolicy.breatheScale(now)
        val save = canvas.save()
        canvas.scale(breathe, breathe, cx, cy)
        drawHead(canvas, g, color, 1f, 1f)
        drawStemBase(canvas, g, color, 1f)
        canvas.restoreToCount(save)
    }

    private fun drawListeningM6(
        canvas: Canvas, cx: Float, cy: Float, coreR: Float, color: Int, level: Float,
    ) {
        val g = glyphSpace.update(cx, cy, coreR)
        // BUG-13: the phase is the one the frame loop accumulated from the
        // level (see arcPhaseAccumulator) — this draw reads it, it never
        // recomputes it from elapsed time. Reduced motion freezes arc
        // flight at each pair's rest offset (phase = k / 3, no travel):
        // the accumulator is never advanced then (the frame loop does not
        // run), and the rest offset is pinned here too, so arcs keep their
        // level-gated opacity only.
        if (M6MotionPolicy.arcsActive(level)) {
            stroke.color = color
            stroke.strokeCap = Paint.Cap.ROUND
            stroke.pathEffect = null
            for (pair in ARC_GEOMETRY.indices) {
                val phase = if (reducedMotion) {
                    M6MotionPolicy.arcPhaseFromAccumulated(0f, pair)
                } else {
                    arcPhaseAccumulator.phase(pair)
                }
                val opacity = M6MotionPolicy.arcOpacity(level, phase)
                if (opacity <= 0.01f) continue
                // __drive travels in px on a 200 px stage where the listening
                // glyph spans 88 units: spec px -> glyph units is 88 / 200.
                val travel = M6MotionPolicy.arcTravel(level, phase) *
                    (LISTENING_SPAN_UNITS / SPEC_STAGE_PX) * g.unit
                val scale = M6MotionPolicy.arcScale(phase)
                val (left, right, widthUnits) = ARC_GEOMETRY[pair]
                stroke.strokeWidth = widthUnits * g.unit
                stroke.alpha = (drawAlpha * opacity).toInt().coerceIn(0, 255)
                for (side in 0..1) {
                    val arc = if (side == 0) left else right
                    val save = canvas.save()
                    canvas.translate(if (side == 0) -travel else travel, 0f)
                    canvas.scale(scale, scale, g.headX, g.headY)
                    arcPath.reset()
                    arcPath.moveTo(g.x(arc[0]), g.y(arc[1]))
                    arcPath.quadTo(g.x(arc[2]), g.y(arc[3]), g.x(arc[4]), g.y(arc[5]))
                    canvas.drawPath(arcPath, stroke)
                    canvas.restoreToCount(save)
                }
            }
        }
        drawHead(canvas, g, color, M6MotionPolicy.headScale(level), 1f)
        drawStemBase(canvas, g, color, 1f)
    }

    /**
     * The thinking orbit's dash effect for [unit] at [offset]. Reused when
     * both repeat (e.g. duplicate draws, reduced motion's fixed offset);
     * DashPathEffect is immutable, so a new offset builds a new effect —
     * from the reused intervals array, whose values Skia copies at
     * construction. Either way the drawn dash is identical.
     */
    private fun thinkingDashEffect(unit: Float, offset: Float): DashPathEffect {
        val cached = dashEffect
        if (cached != null && dashEffectUnit == unit && dashEffectOffset == offset) return cached
        dashIntervals[0] = ORBIT_DASH_UNITS * unit
        dashIntervals[1] = ORBIT_GAP_UNITS * unit
        val created = DashPathEffect(dashIntervals, offset)
        dashEffect = created
        dashEffectUnit = unit
        dashEffectOffset = offset
        return created
    }

    private fun drawThinkingM6(canvas: Canvas, cx: Float, cy: Float, coreR: Float, color: Int, now: Long) {
        val g = glyphSpace.update(cx, cy, coreR)
        val elapsed = now - modeStartedAtMs
        val glyphAlpha = if (reducedMotion) 1f else M6MotionPolicy.thinkingAlpha(elapsed)
        // Dashed orbit around the head: r21, dash "34 98" glyph units; the
        // dash offset does the turning (1.8 s linear) — still under reduced motion.
        stroke.color = color
        stroke.strokeCap = Paint.Cap.ROUND
        stroke.strokeWidth = ORBIT_STROKE_UNITS * g.unit
        val circumference = ORBIT_CIRCUMFERENCE_UNITS * g.unit
        val offset = if (reducedMotion) 0f
            else -M6MotionPolicy.orbitDegrees(elapsed) / 360f * circumference
        stroke.pathEffect = thinkingDashEffect(g.unit, offset)
        stroke.alpha = (drawAlpha * ORBIT_ALPHA).toInt().coerceIn(0, 255)
        canvas.drawCircle(g.headX, g.headY, ORBIT_R_UNITS * g.unit, stroke)
        stroke.pathEffect = null
        drawHead(canvas, g, color, 1f, glyphAlpha)
        drawStemBase(canvas, g, color, glyphAlpha)
    }

    private fun drawPreparingM6(canvas: Canvas, cx: Float, cy: Float, coreR: Float, color: Int, now: Long) {
        val g = glyphSpace.update(cx, cy, coreR)
        if (reducedMotion) {
            // Static state at the reduced alpha; with determinate
            // progress (D2) the sweep shows the real fraction — that is
            // information, not motion.
            val reducedSweep = preparingProgress?.let {
                it * M6MotionPolicy.PREPARING_RING_MAX_SWEEP
            } ?: M6MotionPolicy.PREPARING_REDUCED_SWEEP
            drawHead(canvas, g, color, 1f, M6MotionPolicy.PREPARING_REDUCED_ALPHA,
                ringSweep = reducedSweep,
                ringAlpha = M6MotionPolicy.PREPARING_REDUCED_ALPHA)
            drawStemBase(canvas, g, color, M6MotionPolicy.PREPARING_REDUCED_ALPHA)
            return
        }
        val elapsed = now - modeStartedAtMs
        val alpha = M6MotionPolicy.preparingAlpha(elapsed)
        val sweep = preparingProgress?.let {
            it * M6MotionPolicy.PREPARING_RING_MAX_SWEEP
        } ?: (LiveMotion.EASE_IN_OUT.getInterpolation(
            M6MotionPolicy.preparingRingSweep(elapsed) / M6MotionPolicy.PREPARING_RING_MAX_SWEEP) *
            M6MotionPolicy.PREPARING_RING_MAX_SWEEP)
        val save = canvas.save()
        val scale = M6MotionPolicy.preparingScale(elapsed)
        canvas.scale(scale, scale, cx, cy)
        drawHead(canvas, g, color, 1f, alpha, ringSweep = sweep, ringAlpha = alpha)
        drawStemBase(canvas, g, color, alpha)
        canvas.restoreToCount(save)
    }

    private fun drawDeliveredM6(canvas: Canvas, cx: Float, cy: Float, coreR: Float, color: Int, now: Long) {
        val g = glyphSpace.update(cx, cy, coreR)
        // Reduced motion holds the mid state: check fully drawn, head at 0.18.
        val elapsed = if (reducedMotion) M6MotionPolicy.CHECK_DRAW_MS else now - modeStartedAtMs
        drawHead(canvas, g, color, 1f, M6MotionPolicy.deliveredHeadAlpha(elapsed))
        drawStemBase(canvas, g, color, 1f)
        val checkAlpha = M6MotionPolicy.checkAlpha(elapsed)
        if (checkAlpha <= 0f) return
        checkPath.reset()
        checkPath.moveTo(g.x(43f), g.y(34f))
        checkPath.lineTo(g.x(51f), g.y(42f))
        checkPath.lineTo(g.x(67f), g.y(24f))
        checkMeasure.setPath(checkPath, false)
        val progress = LiveMotion.EASE_OUT.getInterpolation(
            M6MotionPolicy.checkDrawProgress(elapsed))
        checkSegment.reset()
        checkMeasure.getSegment(0f, checkMeasure.length * progress, checkSegment, true)
        stroke.color = color
        stroke.strokeCap = Paint.Cap.ROUND
        stroke.strokeJoin = Paint.Join.ROUND
        stroke.pathEffect = null
        stroke.strokeWidth = CHECK_STROKE_UNITS * g.unit
        stroke.alpha = (drawAlpha * checkAlpha).toInt().coerceIn(0, 255)
        canvas.drawPath(checkSegment, stroke)
        stroke.strokeJoin = Paint.Join.MITER
    }

    private fun drawPaused(canvas: Canvas, cx: Float, cy: Float, coreR: Float) {
        val barW = coreR * 0.24f
        val barH = coreR * 0.92f
        val gap = coreR * 0.20f
        rect.set(cx - gap / 2f - barW, cy - barH / 2f, cx - gap / 2f, cy + barH / 2f)
        canvas.drawRoundRect(rect, barW * 0.3f, barW * 0.3f, fill)
        rect.set(cx + gap / 2f, cy - barH / 2f, cx + gap / 2f + barW, cy + barH / 2f)
        canvas.drawRoundRect(rect, barW * 0.3f, barW * 0.3f, fill)
    }

    private fun drawCross(canvas: Canvas, cx: Float, cy: Float, coreR: Float) {
        val half = coreR * 0.38f
        stroke.strokeWidth = coreR * 0.20f
        canvas.drawLine(cx - half, cy - half, cx + half, cy + half, stroke)
        canvas.drawLine(cx + half, cy - half, cx - half, cy + half, stroke)
    }

    override fun setAlpha(alpha: Int) {
        fill.alpha = alpha
        stroke.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fill.colorFilter = colorFilter
        stroke.colorFilter = colorFilter
    }

    @Suppress("DEPRECATION")
    override fun getOpacity(): Int = if (floatingFills != null) PixelFormat.TRANSLUCENT else PixelFormat.OPAQUE

    fun release() {
        main.removeCallbacks(frame)
    }

    companion object {
        private const val CORE_INSET_DP = 6f

        // M6 geometry, in SVG units (see GlyphSpace).
        private const val GLYPH_HEIGHT_UNITS = 84f
        private const val GLYPH_FIT = 0.80f
        private const val CENTRE_X = 54f
        private const val CENTRE_Y = 46f
        private const val HEAD_CY = 33f
        private const val HEAD_R_UNITS = 15.5f
        private const val HEAD_STROKE_UNITS = 5f
        private const val GRILLE_STROKE_UNITS = 2.8f
        private const val ORBIT_R_UNITS = 21f
        private const val ORBIT_STROKE_UNITS = 2.6f
        private const val ORBIT_DASH_UNITS = 34f
        private const val ORBIT_GAP_UNITS = 98f
        private const val ORBIT_CIRCUMFERENCE_UNITS = 132f
        private const val ORBIT_ALPHA = 0.85f
        private const val CHECK_STROKE_UNITS = 5f
        private const val LISTENING_SPAN_UNITS = 88f
        private const val SPEC_STAGE_PX = 200f

        /** Arc pairs: (left path, right path, stroke width) as x1,y1,cx,cy,x2,y2 triples. */
        private val ARC_GEOMETRY = arrayOf(
            Triple(
                floatArrayOf(31f, 22f, 22f, 33f, 31f, 44f),
                floatArrayOf(77f, 22f, 86f, 33f, 77f, 44f),
                3.2f,
            ),
            Triple(
                floatArrayOf(24f, 21f, 13.5f, 33f, 24f, 45f),
                floatArrayOf(84f, 21f, 94.5f, 33f, 84f, 45f),
                3.4f,
            ),
            Triple(
                floatArrayOf(18f, 19f, 4f, 33f, 18f, 47f),
                floatArrayOf(90f, 19f, 104f, 33f, 90f, 47f),
                3.0f,
            ),
        )
    }
}
