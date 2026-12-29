package com.flowdictation.android

import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import com.google.android.material.radiobutton.MaterialRadioButton

/**
 * One app's writing style (design/2.3/formatting/shots/apps-light.png). Automatic shows the
 * resolved default; choosing a style saves at once and Automatic removes the override.
 */
class AppStyleActivity : FlowActivity() {
    private lateinit var prefs: Prefs
    private lateinit var packageName_: String
    private lateinit var appName: String
    private lateinit var example: TextView

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        prefs = Prefs(this)
        packageName_ = intent.getStringExtra(EXTRA_PACKAGE).orEmpty()
        val name = intent.getStringExtra(EXTRA_NAME) ?: AppStyles.fallbackName(packageName_)
        appName = name
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), dp(32))
        }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(WrenColors.paper(this@AppStyleActivity))
            isFillViewport = true
            addView(content)
        })
        applyInsets()
        addBandHeader(content, getString(R.string.app_style_title)) { finish() }

        content.addView(TextView(this).apply {
            setTextAppearance(R.style.Wren_Title)
            text = name
            ViewCompat.setAccessibilityHeading(this, true)
            setPadding(0, dp(12), 0, dp(12))
        })

        val automatic = AppStyles.automaticStyle(packageName_)
        val current = prefs.appStyleOverride(packageName_)
        val group = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        val choices = listOf<WritingStyle?>(null) + AppStyles.choicesFor(packageName_)
        choices.forEach { style ->
            val label = style?.label ?: getString(R.string.app_style_automatic)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val radio = MaterialRadioButton(this).apply {
                text = label
                // I4: the house radio minimum is 52 dp (Wren.Radio);
                // this hand-built list used to sit 4 dp under it.
                minHeight = dp(52)
                minimumHeight = dp(52)
                tag = style
                isChecked = style == current
                // I5: every row states its style in its description;
                // Automatic also names what it resolves to (its side
                // text is marked accessibility-no, so the radio must
                // carry it).
                contentDescription =
                    if (style == null) "$label, ${automatic.label}" else label
                setOnClickListener { choose(style) }
            }
            row.addView(radio, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            if (style == null) row.addView(TextView(this).apply {
                setTextAppearance(R.style.Wren_Meta)
                text = automatic.label
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
            group.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT))
            group.addView(View(this).apply { setBackgroundColor(WrenColors.line(this@AppStyleActivity)) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)))
        }
        content.addView(group)

        // The example sits on the sunk paper tone, as Mist does in the design.
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                // WS3 (P-9): content cards take the 20 dp hold radius
                // (was 12 dp, the press radius) and 20 dp uniform
                // padding, matching Main's wren_card (was 16/14/16/16).
                cornerRadius = dp(20).toFloat()
                setColor(WrenColors.paperSunk(this@AppStyleActivity))
            }
            setPadding(dp(20), dp(20), dp(20), dp(20))
        }
        val exampleHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        exampleHeader.addView(TextView(this).apply {
            setTextAppearance(R.style.Wren_Meta)
            text = getString(R.string.app_style_example)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        // WS12a (C-46 + C-47): the footnote and, for browsers only, the
        // browser note now live in one (i) beside the Example header,
        // verbatim; the browser note is included only for browsers,
        // exactly as the open line below the card was.
        val styleHelp = if (AppStyles.isBrowser(packageName_)) {
            getString(R.string.app_style_footnote) + "\n\n" +
                getString(R.string.app_style_browser_note, name)
        } else {
            getString(R.string.app_style_footnote)
        }
        exampleHeader.addView(
            explanationButton(getString(R.string.app_style_example), styleHelp),
            LinearLayout.LayoutParams(dp(48), dp(48)))
        card.addView(exampleHeader)
        example = TextView(this).apply {
            setTextAppearance(R.style.Wren_Words)
            setPadding(0, dp(6), 0, 0)
        }
        card.addView(example)
        content.addView(card, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(20) })
        showExample(current ?: automatic)
    }

    private fun choose(style: WritingStyle?) {
        prefs.setAppStyleOverride(packageName_, style)
        showExample(style ?: AppStyles.automaticStyle(packageName_))
        // I3: instant-save gets a receipt, so nobody re-taps or backs
        // out unsure whether the choice landed.
        message("Style saved for $appName")
    }

    private fun showExample(style: WritingStyle) {
        example.text = AppStyles.example(style)
    }

    companion object {
        const val EXTRA_PACKAGE = "package"
        const val EXTRA_NAME = "name"
    }
}
