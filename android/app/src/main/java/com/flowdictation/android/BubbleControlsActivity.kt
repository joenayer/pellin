package com.flowdictation.android

import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.RadioButton
import android.widget.RadioGroup
import androidx.core.view.ViewCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial

/** Dedicated settings page for the floating microphone's transparency and touch-and-hold action. */
class BubbleControlsActivity : FlowActivity() {
    private lateinit var controls: BubbleControlsPrefs
    private lateinit var longPressButton: Button
    private lateinit var discardWarning: TextView
    private lateinit var appearancePreview: BubbleAppearancePreviewView
    private lateinit var previewStateButton: MaterialButton
    private var previewState = BubbleAppearanceState.LISTENING

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        controls = BubbleControlsPrefs(this)
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // WS3 (P-3): settings-family scroll pages end at 32 dp
            // bottom padding (was 24 dp; Settings/AppStyles/AppStyle
            // and BubbleExclusions already use 32 dp).
            setPadding(dp(20), 0, dp(20), dp(32))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(WrenColors.paper(this@BubbleControlsActivity))
            addView(content)
        }
        setContentView(scroll)
        applyInsets()

        addBandHeader(content, getString(R.string.floating_microphone_title)) { finish() }
        // WS12a (C-34): the intro line now lives behind a (i) beside the
        // band header (the BubbleExclusions title pattern), verbatim.
        // The literal has no strings.xml entry, so it stays a literal.
        (content.getChildAt(0) as? LinearLayout)?.addView(
            explanationButton(getString(R.string.floating_microphone_title),
                "Tap to start and finish. Drag to move."),
            LinearLayout.LayoutParams(dp(48), dp(48)))

        // "Auto fade" gains its explanation behind a ⓘ beside the
        // Transparency header (I-040); no visible line is added.
        val transparencyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        transparencyRow.addView(text(R.style.Wren_Group, "Transparency").apply {
            ViewCompat.setAccessibilityHeading(this, true)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        transparencyRow.addView(
            explanationButton("Transparency", getString(R.string.bubble_transparency_explanation)),
            LinearLayout.LayoutParams(dp(48), dp(48)))
        content.addView(transparencyRow)
        val choices = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        val choiceIds = listOf(R.id.bubble_appearance_solid, R.id.bubble_appearance_soft_tint,
            R.id.bubble_appearance_clear, R.id.bubble_appearance_auto_fade)
        BubbleAppearance.entries.forEachIndexed { index, appearance ->
            choices.addView(RadioButton(this).apply {
                id = choiceIds[index]
                text = appearance.label
                setTextAppearance(R.style.Wren_Row)
                minHeight = dp(48)
                isChecked = controls.appearance == appearance
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        choices.setOnCheckedChangeListener { _, checkedId ->
            val index = choiceIds.indexOf(checkedId)
            if (index >= 0) {
                controls.appearance = BubbleAppearance.entries[index]
                updateAppearancePreview()
                refreshBubble()
            }
        }
        content.addView(choices)
        appearancePreview = BubbleAppearancePreviewView(this).apply {
            id = R.id.bubble_appearance_preview
            // WS3 (P-6): resolve the sunk-paper tone through the scheme
            // (was the hard-coded light-mode hex 0xFFEAF2F7, wrong in
            // dark mode and in the seven non-Wren schemes).
            setBackgroundColor(WrenColors.paperSunk(this@BubbleControlsActivity))
        }
        content.addView(appearancePreview, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(128)))
        previewStateButton = (layoutInflater.inflate(R.layout.row_button, content, false) as MaterialButton).apply {
            id = R.id.bubble_preview_state
            setOnClickListener {
                MaterialAlertDialogBuilder(this@BubbleControlsActivity)
                    .setTitle("Preview")
                    .setSingleChoiceItems(BubbleAppearanceState.entries.map { it.label }.toTypedArray(), previewState.ordinal) { dialog, index ->
                        previewState = BubbleAppearanceState.entries[index]
                        updateAppearancePreview()
                        dialog.dismiss()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
        content.addView(previewStateButton)
        content.addView(TextView(this), LinearLayout.LayoutParams(1, dp(24)))

        // wD: the Size slider moved to BubbleCustomizationActivity —
        // the bubble's appearance (size, colour, transparency) has one
        // home now. The size pref itself is unchanged: BubbleControlsPrefs
        // still owns "bubble_size_dp" through BubbleSizePolicy, and this
        // page's other controls (transparency, touch and hold) stay here.

        // M2-10: the hold-to-talk explanation sits behind a ⓘ beside the
        // "Touch and hold" header (the Transparency pattern above). The
        // old permanent line described only the hold-to-talk action, as
        // if it were the setting, whatever action was selected.
        val touchHoldRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        touchHoldRow.addView(text(R.style.Wren_Group, "Touch and hold").apply {
            ViewCompat.setAccessibilityHeading(this, true)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        touchHoldRow.addView(
            explanationButton("Touch and hold",
                "Choose what touch and hold does. Hold to talk: touch to start, release to finish. " +
                    "While listening, hold to pause and tap to resume."),
            LinearLayout.LayoutParams(dp(48), dp(48)))
        content.addView(touchHoldRow)
        longPressButton = (layoutInflater.inflate(R.layout.row_button, content, false) as MaterialButton).apply {
            setOnClickListener {
                chooseAction("Touch and hold", BubbleGestureAction.values().toList(), controls.longPressAction) {
                    controls.longPressAction = it
                    updateActionLabel()
                }
            }
        }
        content.addView(longPressButton)
        // J10: the Discard warning lives under the action button and
        // shows only while Discard is the chosen hold action.
        discardWarning = text(R.style.Wren_Meta,
            "Careful: touch and hold while listening throws the take away. " +
                "The bubble offers Undo for a few seconds afterwards.").apply {
            setPadding(0, dp(8), 0, 0)
            visibility = View.GONE
        }
        content.addView(discardWarning)
        content.addView(TextView(this), LinearLayout.LayoutParams(1, dp(24)))

        // D-M1 (Round 15, Stream B §7): "Quiet when idle" — the
        // IdleCollapsePolicy setting row. Default ON at 20 s; the
        // policy + pins are Stream B's, this row is its switch.
        val quietRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        quietRow.addView(text(R.style.Wren_Group, getString(R.string.bubble_quiet_when_idle_title)).apply {
            ViewCompat.setAccessibilityHeading(this, true)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        quietRow.addView(SwitchMaterial(this).apply {
            isChecked = controls.quietWhenIdle
            contentDescription = getString(R.string.bubble_quiet_when_idle_title)
            setOnCheckedChangeListener { _, checked ->
                controls.quietWhenIdle = checked
                refreshBubble()
            }
        })
        content.addView(quietRow)
        content.addView(text(R.style.Wren_Meta, getString(R.string.bubble_quiet_when_idle_summary)).apply {
            setPadding(0, dp(4), 0, 0)
        })
        content.addView(TextView(this), LinearLayout.LayoutParams(1, dp(24)))
        // J7: no "Done" button — changes here apply as they are made;
        // Back is the way out, as on the sibling pages.
        updateActionLabel()
        updateAppearancePreview()
    }

    private fun text(style: Int, value: String) = TextView(this).apply {
        setTextAppearance(style)
        text = value
    }

    private fun chooseAction(
        title: String,
        actions: List<BubbleGestureAction>,
        selected: BubbleGestureAction,
        onChoose: (BubbleGestureAction) -> Unit,
    ) {
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setSingleChoiceItems(actions.map(::actionLabel).toTypedArray(), actions.indexOf(selected)) { dialog, index ->
                onChoose(actions[index])
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun actionLabel(action: BubbleGestureAction) = when (action) {
        BubbleGestureAction.HOLD_TO_TALK -> "Hold to talk / pause while listening"
        BubbleGestureAction.RESIZE -> "Resize while idle"
        BubbleGestureAction.PAUSE_RESUME -> "Pause or resume while listening"
        BubbleGestureAction.DISCARD -> "Discard recording while listening"
        BubbleGestureAction.OPEN_FLOW -> "Open ${Brand.NAME}"
        BubbleGestureAction.OPEN_SETTINGS -> "Open settings"
        BubbleGestureAction.NONE -> "Do nothing"
    }

    private fun updateActionLabel() {
        longPressButton.text = actionLabel(controls.longPressAction)
        if (::discardWarning.isInitialized) {
            discardWarning.visibility =
                if (controls.longPressAction == BubbleGestureAction.DISCARD) View.VISIBLE else View.GONE
        }
    }

    private fun updateAppearancePreview() {
        appearancePreview.setPreview(controls.appearance, previewState)
        previewStateButton.text = "Preview: ${previewState.label}"
    }

    private fun refreshBubble() {
        if (Prefs(this).bubbleEnabled) {
            runCatching { startService(DictationService.refreshAutoBubbleIntent(this)) }
        }
    }
}
