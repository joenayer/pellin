package com.flowdictation.android

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

/** Fill and optional solid symbol backing. Outlines always keep their own opaque paint. */
internal class BubbleAppearanceDrawable(
    context: Context,
    private val kind: Kind,
) : Drawable() {
    enum class Kind { SHELL, DONE, DISCARD, WORKING_BACKING }
    private val density = context.resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    var fills = BubbleAppearancePolicy.resolve(BubbleAppearance.SOFT_TINT, BubbleAppearanceState.IDLE)
        set(value) { field = value; invalidateSelf() }

    override fun draw(canvas: Canvas) {
        rect.set(bounds)
        paint.style = Paint.Style.FILL
        when (kind) {
            Kind.SHELL -> {
                paint.color = Color.WHITE
                paint.alpha = BubbleAppearancePolicy.alpha(fills.shell)
                canvas.drawRoundRect(rect, rect.height() / 2f, rect.height() / 2f, paint)
                paint.color = INK
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = density
                rect.inset(density / 2f, density / 2f)
                canvas.drawRoundRect(rect, rect.height() / 2f, rect.height() / 2f, paint)
            }
            Kind.DONE -> {
                paint.color = DONE
                paint.alpha = BubbleAppearancePolicy.alpha(fills.done)
                canvas.drawRoundRect(rect, 12f * density, 12f * density, paint)
                if (fills.solidBackings) backing(canvas, 36f, 38f, 8f)
            }
            Kind.DISCARD -> if (fills.solidBackings) backing(canvas, 28f, 28f, 8f)
            Kind.WORKING_BACKING -> if (fills.solidBackings) {
                paint.color = Color.WHITE
                canvas.drawRoundRect(rect, 16f * density, 16f * density, paint)
            }
        }
    }

    private fun backing(canvas: Canvas, widthDp: Float, heightDp: Float, radiusDp: Float) {
        val cx = bounds.exactCenterX()
        val cy = bounds.exactCenterY()
        rect.set(cx - widthDp * density / 2f, cy - heightDp * density / 2f,
            cx + widthDp * density / 2f, cy + heightDp * density / 2f)
        paint.color = Color.WHITE
        canvas.drawRoundRect(rect, radiusDp * density, radiusDp * density, paint)
    }

    // These drawables are never faded as a whole: only the authored fills are translucent.
    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Suppress("DEPRECATION")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        const val INK = 0xFF141619.toInt()
        const val DONE = 0xFFBE2C0A.toInt()
    }
}
