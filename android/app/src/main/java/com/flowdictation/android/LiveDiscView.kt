package com.flowdictation.android

import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import android.view.View

/** A square view hosting [LiveDiscDrawable]; decorative, its parent carries the label. */
internal class LiveDiscView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {
    val disc = LiveDiscDrawable(context)

    init {
        disc.callback = this
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    var mode: LiveDiscMode
        get() = disc.mode
        set(value) { disc.mode = value }

    /** D2 (Round 15): determinate first-load progress for the PREPARING visual; see LiveDiscDrawable. */
    var preparingProgress: Float?
        get() = disc.preparingProgress
        set(value) { disc.preparingProgress = value }

    fun setLevel(level01: Float) = disc.setLevel(level01)

    /** First-run ring draw-in; [onFinished] runs when the one-shot completes. */
    fun playDrawIn(onFinished: () -> Unit) {
        disc.onDrawInFinished = onFinished
        disc.playDrawIn()
    }

    // Without this, disc.invalidateSelf() never repaints the view: the bars would
    // freeze and a hold-pause (no layout change) would leave the live disc on show.
    override fun verifyDrawable(who: android.graphics.drawable.Drawable): Boolean =
        who === disc || super.verifyDrawable(who)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        disc.setBounds(paddingLeft, paddingTop, width - paddingRight, height - paddingBottom)
        disc.draw(canvas)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        disc.setVisible(visibility == VISIBLE, false)
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        disc.setVisible(visibility == VISIBLE && getVisibility() == VISIBLE, false)
    }

    override fun onDetachedFromWindow() {
        disc.setVisible(false, false)
        disc.release()
        super.onDetachedFromWindow()
    }

    override fun setVisibility(visibility: Int) {
        super.setVisibility(visibility)
        disc.setVisible(visibility == VISIBLE, false)
    }
}
