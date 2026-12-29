package com.flowdictation.android

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View

/** A static, local preview. It never opens the microphone or sends a dictation command. */
internal class BubbleAppearancePreviewView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shell = BubbleAppearanceDrawable(context, BubbleAppearanceDrawable.Kind.SHELL)
    private val done = BubbleAppearanceDrawable(context, BubbleAppearanceDrawable.Kind.DONE)
    private val discard = BubbleAppearanceDrawable(context, BubbleAppearanceDrawable.Kind.DISCARD)
    private val working = BubbleAppearanceDrawable(context, BubbleAppearanceDrawable.Kind.WORKING_BACKING)
    private val disc = LiveDiscDrawable(context).apply { setVisible(false, false) }
    private val closeIcon = context.getDrawable(R.drawable.wi_close)!!.mutate()
    private val checkIcon = context.getDrawable(R.drawable.wi_check)!!.mutate()
    private var appearance = BubbleAppearance.SOFT_TINT
    private var state = BubbleAppearanceState.LISTENING

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES }

    fun setPreview(appearance: BubbleAppearance, state: BubbleAppearanceState) {
        this.appearance = appearance
        this.state = state
        contentDescription = "${appearance.label}, ${state.label}. Floating microphone preview"
        invalidate()
    }

    private fun dp(value: Int) = (value * density).toInt()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // Real scene text makes the selected fill's transparency immediately visible.
        paint.color = BubbleAppearanceDrawable.INK
        paint.textSize = 14f * density
        paint.typeface = Typeface.DEFAULT
        canvas.drawText("Your text stays here.", dp(16).toFloat(), dp(28).toFloat(), paint)
        canvas.drawText("A note for later.", dp(16).toFloat(), dp(51).toFloat(), paint)
        canvas.drawText("Keep writing.", dp(16).toFloat(), dp(96).toFloat(), paint)
        val save = canvas.save()
        val rowWidth = if (state == BubbleAppearanceState.IDLE) dp(56) else dp(200)
        canvas.translate((width - rowWidth) / 2f, (height - dp(56)) / 2f)
        val fills = BubbleAppearancePolicy.resolve(appearance, state)
        shell.fills = fills
        done.fills = fills
        discard.fills = fills
        working.fills = fills
        disc.floatingFills = fills
        disc.floatingShellBehind = state != BubbleAppearanceState.IDLE
        if (state != BubbleAppearanceState.IDLE) {
            shell.setBounds(0, 0, dp(200), dp(56))
            shell.draw(canvas)
        }
        if (state == BubbleAppearanceState.WORKING) {
            working.setBounds(dp(12), dp(9), dp(188), dp(47))
            working.draw(canvas)
            paint.color = BubbleAppearanceDrawable.INK
            paint.textSize = 14f * density
            val label = context.getString(R.string.bubble_transcribing_label)
            val start = (dp(200) - dp(30) - paint.measureText(label)) / 2f
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2f * density
            canvas.drawArc(RectF(start, dp(17).toFloat(), start + dp(22), dp(39).toFloat()), -90f, 260f, false, paint)
            paint.style = Paint.Style.FILL
            canvas.drawText(label, start + dp(30), dp(33).toFloat(), paint)
        } else {
            if (state != BubbleAppearanceState.IDLE) {
                discard.setBounds(dp(8), dp(4), dp(56), dp(52))
                discard.draw(canvas)
                closeIcon.setTint(BubbleAppearanceDrawable.INK)
                closeIcon.setBounds(dp(21), dp(17), dp(43), dp(39))
                closeIcon.draw(canvas)
                done.setBounds(dp(64), dp(4), dp(136), dp(52))
                done.draw(canvas)
                val foreground = if (fills.solidBackings) BubbleAppearanceDrawable.INK else Color.WHITE
                checkIcon.setTint(foreground)
                checkIcon.setBounds(dp(91), dp(10), dp(109), dp(28))
                checkIcon.draw(canvas)
                paint.color = foreground
                paint.textSize = 14f * density
                val label = context.getString(R.string.bubble_done)
                canvas.drawText(label, dp(100) - paint.measureText(label) / 2f, dp(43).toFloat(), paint)
            }
            disc.mode = when (state) {
                BubbleAppearanceState.LISTENING -> LiveDiscMode.LIVE
                BubbleAppearanceState.PAUSED -> LiveDiscMode.PAUSED
                else -> LiveDiscMode.IDLE
            }
            val left = if (state == BubbleAppearanceState.IDLE) 0 else dp(144)
            disc.setBounds(left, 0, left + dp(56), dp(56))
            disc.draw(canvas)
        }
        canvas.restoreToCount(save)
    }

    override fun onDetachedFromWindow() {
        disc.release()
        super.onDetachedFromWindow()
    }
}
