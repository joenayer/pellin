package com.flowdictation.android

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.view.View
import android.widget.TextView
import androidx.core.view.ViewCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import kotlin.math.roundToInt

/**
 * The bubble customization page (Round 4, wD): one home for the floating
 * bubble's appearance — size (moved here from BubbleControlsActivity),
 * disc colour with brand swatches and a custom picker, and transparency.
 *
 * Every change writes through [BubbleControlsPrefs] at once, updates the
 * live preview, and re-enters the running bubble through the same
 * refresh intent BubbleControlsActivity uses, so the real floating
 * bubble follows while the page is open. The preview is not a drawing of
 * the bubble: it is a [LiveDiscView] holding the bubble's own
 * [LiveDiscDrawable], configured exactly as BubbleManager configures it
 * (appearance fills, disc colour, paired glyph colour, alpha factor).
 */
class BubbleCustomizationActivity : FlowActivity() {
    private lateinit var controls: BubbleControlsPrefs
    private lateinit var previewDisc: LiveDiscView
    private lateinit var previewModeButton: MaterialButton
    private lateinit var sizeLabel: TextView
    private lateinit var alphaLabel: TextView
    private lateinit var colourLabel: TextView
    private val swatchViews = mutableListOf<View>()
    private var previewMode = LiveDiscMode.IDLE

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        controls = BubbleControlsPrefs(this)
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), dp(32))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(WrenColors.paper(this@BubbleCustomizationActivity))
            addView(content)
        }
        setContentView(scroll)
        applyInsets()

        addBandHeader(content, getString(R.string.bubble_customization_title)) { finish() }

        // -- Live preview ------------------------------------------------
        content.addView(text(R.style.Wren_Group, "Preview").apply {
            ViewCompat.setAccessibilityHeading(this, true)
        })
        val previewBox = FrameLayout(this).apply {
            setBackgroundColor(WrenColors.paperSunk(this@BubbleCustomizationActivity))
        }
        previewDisc = LiveDiscView(this).apply { id = R.id.bubble_disc_preview }
        previewBox.addView(previewDisc, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER))
        content.addView(previewBox, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(176)))
        previewModeButton = (layoutInflater.inflate(R.layout.row_button, content, false)
            as MaterialButton).apply {
            id = R.id.bubble_preview_mode
            setOnClickListener {
                MaterialAlertDialogBuilder(this@BubbleCustomizationActivity)
                    .setTitle("Preview")
                    .setSingleChoiceItems(PREVIEW_MODES.map { it.second }.toTypedArray(),
                        PREVIEW_MODES.indexOfFirst { it.first == previewMode }) { dialog, index ->
                        previewMode = PREVIEW_MODES[index].first
                        updatePreview()
                        dialog.dismiss()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
        content.addView(previewModeButton)
        content.addView(TextView(this), LinearLayout.LayoutParams(1, dp(24)))

        // -- Transparency --------------------------------------------------
        content.addView(text(R.style.Wren_Group, "Transparency").apply {
            ViewCompat.setAccessibilityHeading(this, true)
        })
        alphaLabel = text(R.style.Wren_Num, "").apply { setPadding(0, dp(4), 0, 0) }
        content.addView(alphaLabel)
        content.addView(Slider(this).apply {
            id = R.id.bubble_disc_alpha_slider
            valueFrom = BubbleCustomizationPolicy.MIN_ALPHA_PERCENT.toFloat()
            valueTo = BubbleCustomizationPolicy.MAX_ALPHA_PERCENT.toFloat()
            stepSize = 1f
            value = controls.discAlphaPercent.toFloat()
            contentDescription = "Floating microphone transparency"
            addOnChangeListener { _, value, fromUser ->
                if (fromUser) {
                    controls.discAlphaPercent = value.toInt()
                    updateAlphaLabel()
                    updatePreview()
                    refreshBubble()
                }
            }
        })
        content.addView(text(R.style.Wren_Meta,
            getString(R.string.bubble_customization_alpha_floor_note)).apply {
            setPadding(0, 0, 0, dp(24))
        })

        // -- Size (moved from BubbleControlsActivity) ----------------------
        content.addView(text(R.style.Wren_Group, "Size").apply {
            ViewCompat.setAccessibilityHeading(this, true)
        })
        sizeLabel = text(R.style.Wren_Num, "").apply { setPadding(0, dp(4), 0, 0) }
        content.addView(sizeLabel)
        content.addView(Slider(this).apply {
            id = R.id.bubble_size_slider
            valueFrom = BubbleSizePolicy.MIN_DP.toFloat()
            valueTo = BubbleSizePolicy.MAX_DP.toFloat()
            stepSize = 1f
            value = controls.bubbleSizeDp.toFloat()
            contentDescription = "Floating microphone size"
            addOnChangeListener { _, value, fromUser ->
                if (fromUser) {
                    controls.bubbleSizeDp = value.toInt()
                    updateSizeLabel()
                    updatePreview()
                    refreshBubble()
                }
            }
        })
        content.addView(text(R.style.Wren_Meta,
            "Small buttons keep a larger touch area.").apply {
            setPadding(0, 0, 0, dp(24))
        })

        // -- Colour ----------------------------------------------------------
        content.addView(text(R.style.Wren_Group, "Colour").apply {
            ViewCompat.setAccessibilityHeading(this, true)
        })
        colourLabel = text(R.style.Wren_Num, "").apply { setPadding(0, dp(4), 0, 0) }
        content.addView(colourLabel)
        val swatches = GridLayout(this).apply {
            id = R.id.bubble_swatch_grid
            columnCount = 5
            setPadding(0, dp(8), 0, 0)
        }
        BubbleCustomizationPolicy.SWATCHES.forEach { swatch ->
            val cell = View(this).apply {
                background = swatchDrawable(swatch.color, selected = false)
                contentDescription = "Colour: ${swatch.name}"
                isClickable = true
                isFocusable = true
                setOnClickListener { applyDiscColor(swatch.color) }
            }
            swatchViews.add(cell)
            swatches.addView(cell, GridLayout.LayoutParams().apply {
                width = dp(48); height = dp(48)
                setMargins(dp(4), dp(4), dp(4), dp(4))
            })
        }
        content.addView(swatches)
        val customButton = (layoutInflater.inflate(R.layout.row_button, content, false)
            as MaterialButton).apply {
            id = R.id.bubble_custom_colour
            text = getString(R.string.bubble_customization_custom_colour)
            setOnClickListener { showCustomColourPicker() }
        }
        content.addView(customButton)
        content.addView(TextView(this), LinearLayout.LayoutParams(1, dp(24)))

        // -- Reset + Done ------------------------------------------------------
        val resetButton = (layoutInflater.inflate(R.layout.row_button, content, false)
            as MaterialButton).apply {
            id = R.id.bubble_reset_defaults
            text = getString(R.string.bubble_customization_reset)
            setOnClickListener { confirmResetAppearance() }
        }
        content.addView(resetButton)
        // J7: no "Done" button — every change on this page applies the
        // moment it is made, and a Done that only finishes teaches
        // people to hunt for one on pages that never had it. Back (and
        // system Back) is the way out, as on the sibling pages.

        updateSizeLabel()
        updateAlphaLabel()
        updateColourLabel()
        updateSwatchSelection()
        updatePreview()
    }

    /**
     * J6: Reset used to fire on the tap, wiping size, colour and
     * transparency with no undo. It now names the three current values
     * it is about to replace, in the same words the page labels them.
     */
    private fun confirmResetAppearance() {
        val current = "Size: ${BubbleCustomizationPolicy.sizeLabel(controls.bubbleSizeDp)}\n" +
            "Colour: ${BubbleCustomizationPolicy.colourNameLabel(controls.discColor)}\n" +
            "Transparency: ${controls.discAlphaPercent}% visible"
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.bubble_customization_reset))
            .setMessage("$current\n\nReset all three to the defaults?")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Reset") { _, _ ->
                controls.resetAppearanceToDefaults()
                recreate()
            }
            .show()
    }

    private fun text(style: Int, value: String) = TextView(this).apply {
        setTextAppearance(style)
        text = value
    }

    private fun swatchDrawable(color: Int, selected: Boolean): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
            val density = resources.displayMetrics.density
            if (selected) setStroke((2 * density).toInt(), WrenColors.focus(this@BubbleCustomizationActivity))
            else setStroke((1 * density).toInt(), WrenColors.lineStrong(this@BubbleCustomizationActivity))
        }

    private fun applyDiscColor(color: Int) {
        controls.discColor = color
        updateColourLabel()
        updateSwatchSelection()
        updatePreview()
        refreshBubble()
    }

    private fun updateSwatchSelection() {
        BubbleCustomizationPolicy.SWATCHES.forEachIndexed { index, swatch ->
            val selected = swatch.color == controls.discColor
            swatchViews[index].background = swatchDrawable(swatch.color, selected)
            swatchViews[index].isSelected = selected
            // The stroke alone told sighted users which colour is current;
            // the description now says so too (the scheme picker's
            // "Selected" word), so TalkBack users hear the same fact.
            swatchViews[index].contentDescription =
                if (selected) {
                    "Colour: ${swatch.name}, ${getString(R.string.colour_scheme_selected)}"
                } else {
                    "Colour: ${swatch.name}"
                }
        }
    }

    private fun updateSizeLabel() {
        // J2: a share of the default, not a developer unit.
        sizeLabel.text = BubbleCustomizationPolicy.sizeLabel(controls.bubbleSizeDp)
    }

    private fun updateAlphaLabel() {
        alphaLabel.text = "${controls.discAlphaPercent}% visible"
    }

    private fun updateColourLabel() {
        // J3: the swatch's name (or "Custom colour"), not a hex code.
        colourLabel.text = BubbleCustomizationPolicy.colourNameLabel(controls.discColor)
    }

    private fun updatePreview() {
        val appearanceState = when (previewMode) {
            LiveDiscMode.LIVE, LiveDiscMode.CANCEL_ARMED -> BubbleAppearanceState.LISTENING
            LiveDiscMode.PAUSED -> BubbleAppearanceState.PAUSED
            LiveDiscMode.THINKING, LiveDiscMode.PREPARING -> BubbleAppearanceState.WORKING
            LiveDiscMode.IDLE, LiveDiscMode.DELIVERED -> BubbleAppearanceState.IDLE
        }
        val disc = previewDisc.disc
        disc.floatingFills = BubbleAppearancePolicy.resolve(controls.appearance, appearanceState)
        disc.floatingShellBehind = false
        disc.floatingDiscColor = controls.discColor
        disc.floatingGlyphColor = BubbleCustomizationPolicy.glyphColorFor(controls.discColor)
        disc.floatingAlphaFactor = controls.discAlphaFactor
        disc.mode = previewMode
        val px = (controls.bubbleSizeDp * resources.displayMetrics.density).toInt()
        previewDisc.layoutParams = previewDisc.layoutParams.apply { width = px; height = px }
        previewModeButton.text = "Preview: ${PREVIEW_MODES.first { it.first == previewMode }.second}"
        previewDisc.contentDescription =
            "Floating microphone preview, ${BubbleCustomizationPolicy.sizeLabel(controls.bubbleSizeDp)}, " +
                BubbleCustomizationPolicy.colourNameLabel(controls.discColor)
    }

    /** The custom colour picker: hue / saturation / brightness sliders over the pure HSV maths. */
    private fun showCustomColourPicker() {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val hsv = FloatArray(3)
        Color.colorToHSV(controls.discColor, hsv)
        // Rounded to the sliders' 1-unit steps: a Material Slider
        // rejects a starting value that is not on a step.
        var hue = hsv[0].roundToInt().toFloat()
        var saturation = (hsv[1] * 100).roundToInt() / 100f
        var brightness = (hsv[2] * 100).roundToInt() / 100f
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val swatch = View(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(controls.discColor)
            }
        }
        body.addView(swatch, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)))
        val hex = text(R.style.Wren_Num, BubbleCustomizationPolicy.hexLabel(controls.discColor))
            .apply { setPadding(0, dp(8), 0, dp(8)) }
        body.addView(hex)
        fun refreshSwatch() {
            val color = BubbleCustomizationPolicy.hsvToArgb(hue, saturation, brightness)
            (swatch.background as GradientDrawable).setColor(color)
            hex.text = BubbleCustomizationPolicy.hexLabel(color)
        }
        fun pickerSlider(label: String, from: Float, to: Float, start: Float, onChange: (Float) -> Unit) {
            body.addView(text(R.style.Wren_Meta, label))
            body.addView(Slider(this).apply {
                valueFrom = from
                valueTo = to
                stepSize = 1f
                value = start
                contentDescription = label
                addOnChangeListener { _, value, fromUser ->
                    if (fromUser) { onChange(value); refreshSwatch() }
                }
            })
        }
        pickerSlider("Hue", 0f, 360f, hue) { hue = it }
        pickerSlider("Saturation", 0f, 100f, saturation * 100f) { saturation = it / 100f }
        pickerSlider("Brightness", 0f, 100f, brightness * 100f) { brightness = it / 100f }
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.bubble_customization_custom_colour))
            .setView(body)
            .setPositiveButton("Use this colour") { _, _ ->
                applyDiscColor(BubbleCustomizationPolicy.hsvToArgb(hue, saturation, brightness))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun refreshBubble() {
        if (Prefs(this).bubbleEnabled) {
            runCatching { startService(DictationService.refreshAutoBubbleIntent(this)) }
        }
    }

    companion object {
        private val PREVIEW_MODES = listOf(
            LiveDiscMode.IDLE to "Idle",
            LiveDiscMode.LIVE to "Listening",
            LiveDiscMode.PAUSED to "Paused",
            LiveDiscMode.THINKING to "Thinking",
            LiveDiscMode.DELIVERED to "Delivered",
        )
    }
}
