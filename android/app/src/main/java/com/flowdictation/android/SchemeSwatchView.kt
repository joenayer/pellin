package com.flowdictation.android

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.widget.TextViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat

/**
 * One colour-scheme swatch in Settings: the scheme's paper and accent as two halves, at least
 * 44 dp tall. The selected swatch shows the focus ring and an accent check mark, so selection is
 * never colour alone. The colours come from the scheme's own theme overlay, so the swatch cannot
 * drift from what the scheme paints.
 */
class SchemeSwatchView(context: Context, private val spec: WrenScheme.Spec) : View(context) {
    private val own = ContextThemeWrapper(context, spec.overlay)
    private val paper = WrenColors.paper(own)
    private val accent = WrenColors.accent(own)
    private val edge = WrenColors.lineStrong(context)
    private val focus = WrenColors.focus(context)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val check = ContextCompat.getDrawable(context, R.drawable.wi_check)!!.mutate()
    private val clip = Path()
    private val box = RectF()
    private val outer = RectF()
    private val density = resources.displayMetrics.density
    /** Whether this is the saved scheme (View.isSelected is left to the framework). */
    var chosen = false
        set(value) { field = value; invalidate() }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        minimumHeight = dp(44)
        minimumWidth = dp(44)
    }

    private fun dp(value: Float) = (value * density).toInt()
    private fun dp(value: Int) = (value * density).toInt()

    override fun onDraw(canvas: Canvas) {
        val ring = dp(2f).toFloat()
        val inset = ring + dp(2f)
        box.set(inset, inset, width - inset, height - inset)
        val radius = dp(12).toFloat()
        clip.reset()
        clip.addRoundRect(box, radius, radius, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clip)
        fill.color = paper
        canvas.drawRect(box.left, box.top, box.centerX(), box.bottom, fill)
        fill.color = accent
        canvas.drawRect(box.centerX(), box.top, box.right, box.bottom, fill)
        canvas.restore()
        stroke.color = edge
        stroke.strokeWidth = dp(1f).toFloat()
        canvas.drawRoundRect(box, radius, radius, stroke)
        if (chosen) {
            stroke.color = focus
            stroke.strokeWidth = ring
            outer.set(box)
            outer.inset(-ring - dp(1f), -ring - dp(1f))
            canvas.drawRoundRect(outer, radius + ring, radius + dp(1f), stroke)
            val size = dp(20)
            val cx = (box.left + box.centerX()) / 2
            val cy = box.centerY()
            check.setBounds((cx - size / 2).toInt(), (cy - size / 2).toInt(), (cx + size / 2).toInt(), (cy + size / 2).toInt())
            check.setTint(accent)
            check.draw(canvas)
        }
    }

    companion object {
        /**
         * A radio-style cell for the picker grid: the swatch with the scheme name under it. TalkBack
         * reads it as a radio button with its name and whether it is selected.
         */
        fun cell(context: Context, spec: WrenScheme.Spec, selected: Boolean, onChoose: () -> Unit): View {
            val density = context.resources.displayMetrics.density
            fun dp(value: Int) = (value * density).toInt()
            val swatch = SchemeSwatchView(context, spec).apply { chosen = selected }
            val name = TextView(context).apply {
                text = spec.name
                setTextAppearance(R.style.Wren_Meta)
                gravity = Gravity.CENTER_HORIZONTAL
                maxLines = 1
                TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this, 11, 14, 1, TypedValue.COMPLEX_UNIT_SP)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            return LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                isClickable = true
                isFocusable = true
                setPadding(dp(2), dp(4), dp(2), dp(4))
                tag = spec.id
                contentDescription = spec.name
                background = ContextCompat.getDrawable(context, R.drawable.wren_swatch_cell)
                addView(swatch, LinearLayout.LayoutParams(dp(60), dp(48)))
                addView(name, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
                setOnClickListener { onChoose() }
                ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
                    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.className = RadioButton::class.java.name
                        info.isCheckable = true
                        info.isChecked = selected
                        if (selected) info.stateDescription = context.getString(R.string.colour_scheme_selected)
                    }
                })
            }
        }
    }
}
