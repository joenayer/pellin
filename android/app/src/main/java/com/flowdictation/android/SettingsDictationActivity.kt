package com.flowdictation.android

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial

/**
 * Settings › Dictation (Round 5): the dictation controls that used to sit
 * mid-scroll on the single Settings page — the speech model door, memory,
 * formatting and cleanup, spoken commands, phrase splitting, silence
 * auto-stop, live preview, and learning from edits. Same Prefs keys, same
 * wiring; each row keeps its explanation button.
 */
class SettingsDictationActivity : FlowActivity() {
    private lateinit var prefs: Prefs

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.settings_page_dictation)
        applyInsets()
        prefs = Prefs(this)
        wireExplanationButtons()
        findViewById<Button>(R.id.back).setOnClickListener { finish() }
        // No Speech model door on this page: the model has exactly one
        // door, on the Settings home (the duplicate-doors rule — the
        // same ruling that killed the second BubbleControls route).
        // WS12b (R-1): the Formatting switch, folded in from the deleted
        // Formatting page — the same Prefs key and the same direct write
        // that page's switch performed.
        findViewById<SwitchMaterial>(R.id.formatting_switch).apply {
            isChecked = prefs.formattingEnabled
            setOnCheckedChangeListener { _, checked -> prefs.formattingEnabled = checked }
        }
        findViewById<SwitchMaterial>(R.id.learn_edits_switch).apply {
            isChecked = prefs.learnFromEdits
            setOnCheckedChangeListener { _, checked -> prefs.learnFromEdits = checked }
        }
        // SEED-6: the cleanup preset radio group. The stored preset
        // (derived from the old boolean until the preset key exists —
        // see Prefs.cleanupStyle) checks its radio, and a tap writes the
        // preset, which also keeps the legacy boolean in step.
        // MORE_PARAGRAPHS has no radio: it is not offered (see
        // CleanupStyle); if a stored value ever reads as it, Standard is
        // checked — the behaviour it runs as.
        val cleanupGroup = findViewById<RadioGroup>(R.id.cleanup_style_group)
        when (prefs.cleanupStyle) {
            CleanupStyle.OFF -> cleanupGroup.check(R.id.cleanup_off)
            CleanupStyle.LIGHT -> cleanupGroup.check(R.id.cleanup_light)
            else -> cleanupGroup.check(R.id.cleanup_standard)
        }
        cleanupGroup.setOnCheckedChangeListener { _, checkedId ->
            prefs.cleanupStyle = when (checkedId) {
                R.id.cleanup_off -> CleanupStyle.OFF
                R.id.cleanup_light -> CleanupStyle.LIGHT
                else -> CleanupStyle.STANDARD
            }
        }
        // The number conversion radio group: the stored strength
        // (Prefs.numberConversion; Restricted until the person picks
        // otherwise) checks its radio, and a tap writes it. Off is a
        // stored value like any other, not an absence.
        val numberGroup = findViewById<RadioGroup>(R.id.number_conversion_group)
        when (prefs.numberConversion) {
            NumberConversion.FULL -> numberGroup.check(R.id.number_conversion_full)
            NumberConversion.OFF -> numberGroup.check(R.id.number_conversion_off)
            else -> numberGroup.check(R.id.number_conversion_restricted)
        }
        numberGroup.setOnCheckedChangeListener { _, checkedId ->
            prefs.numberConversion = when (checkedId) {
                R.id.number_conversion_full -> NumberConversion.FULL
                R.id.number_conversion_off -> NumberConversion.OFF
                else -> NumberConversion.RESTRICTED
            }
        }
        findViewById<SwitchMaterial>(R.id.spoken_commands_switch).apply {
            isChecked = prefs.spokenCommands
            setOnCheckedChangeListener { _, checked -> prefs.spokenCommands = checked }
        }
        val splitterGroup = findViewById<RadioGroup>(R.id.phrase_splitter_group)
        when (prefs.phraseSplitterMode) {
            PhraseSplitterMode.RELAXED -> splitterGroup.check(R.id.phrase_splitter_relaxed)
            PhraseSplitterMode.OFF -> splitterGroup.check(R.id.phrase_splitter_off)
            else -> splitterGroup.check(R.id.phrase_splitter_on)
        }
        splitterGroup.setOnCheckedChangeListener { _, checkedId ->
            prefs.phraseSplitterMode = when (checkedId) {
                R.id.phrase_splitter_relaxed -> PhraseSplitterMode.RELAXED
                R.id.phrase_splitter_off -> PhraseSplitterMode.OFF
                else -> PhraseSplitterMode.ON
            }
        }
        // Silence auto-stop (P0-3): the switch writes the pref directly,
        // like its neighbours; the pause row stays tappable while the
        // switch is off, as the page's other current-value rows stay live
        // regardless of sibling switches.
        findViewById<SwitchMaterial>(R.id.auto_stop_switch).apply {
            isChecked = prefs.autoStopSilenceEnabled
            setOnCheckedChangeListener { _, checked -> prefs.autoStopSilenceEnabled = checked }
        }
        findViewById<Button>(R.id.auto_stop_pause).setOnClickListener { chooseAutoStopPause() }
        refreshAutoStopPauseButton()
        // Live preview (Round 4, wC): the switch writes its pref
        // directly, like its neighbours on this page.
        findViewById<SwitchMaterial>(R.id.live_preview_switch).apply {
            isChecked = prefs.livePreviewEnabled
            setOnCheckedChangeListener { _, checked -> prefs.livePreviewEnabled = checked }
        }
        findViewById<Button>(R.id.idle_unload).apply {
            text = "Free memory after ${prefs.idleUnloadMinutes} min idle"
            setOnClickListener {
                MaterialAlertDialogBuilder(this@SettingsDictationActivity).setTitle("Free memory after")
                    .setSingleChoiceItems(IdleUnloadPolicy.MINUTES.map { "$it min idle" }.toTypedArray(),
                        IdleUnloadPolicy.MINUTES.indexOf(prefs.idleUnloadMinutes)) { dialog, index ->
                        prefs.idleUnloadMinutes = IdleUnloadPolicy.MINUTES[index]
                        text = "Free memory after ${prefs.idleUnloadMinutes} min idle"
                        refreshBubbleSettings()
                        dialog.dismiss()
                    }.setNegativeButton("Cancel", null).show()
            }
        }
        // M2-08: the row's trade-off (the model unloads; the next
        // dictation waits for it to load again) sits behind a ⓘ beside
        // the row. The label and the dialog above are unchanged.
        findViewById<LinearLayout>(R.id.idle_unload_row).addView(
            explanationButton(
                "Free memory after",
                "After this long with no dictation, Pellin unloads the speech model to free memory. " +
                    "The next dictation then takes longer to start while the model loads again.",
            ),
            LinearLayout.LayoutParams(
                (48 * resources.displayMetrics.density).toInt(),
                (48 * resources.displayMetrics.density).toInt(),
            ),
        )
    }

    /** Wires this page's ⓘ buttons to the shared explanation dialog (I-009). */
    private fun wireExplanationButtons() {
        fun wire(id: Int, title: String, body: String) {
            findViewById<Button>(id).setOnClickListener { showExplanation(title, body) }
        }
        wire(R.id.formatting_info, getString(R.string.formatting_title),
            getString(R.string.formatting_help))
        wire(R.id.cleanup_info, getString(R.string.cleanup_title), getString(R.string.cleanup_explanation))
        wire(R.id.number_conversion_info, getString(R.string.number_conversion_title),
            getString(R.string.number_conversion_explanation))
        wire(R.id.spoken_commands_info, getString(R.string.spoken_commands),
            getString(R.string.spoken_commands_explanation))
        wire(R.id.phrase_splitter_info, getString(R.string.phrase_splitter),
            getString(R.string.phrase_splitter_help))
        wire(R.id.auto_stop_info, getString(R.string.auto_stop_title),
            getString(R.string.auto_stop_explanation))
        wire(R.id.live_preview_info, getString(R.string.live_preview_switch),
            getString(R.string.live_preview_explanation))
        wire(R.id.learn_edits_info, getString(R.string.learn_edits),
            getString(R.string.learn_edits_explanation))
    }

    /** The auto-stop pause button names the current wait. */
    private fun refreshAutoStopPauseButton() {
        findViewById<Button>(R.id.auto_stop_pause)?.apply {
            text = getString(R.string.auto_stop_seconds_value, prefs.autoStopSilenceSeconds)
            // Value-only button text, label in the line above: the
            // description joins them for TalkBack.
            contentDescription = "${getString(R.string.auto_stop_pause_label)}: $text"
        }
    }

    private fun chooseAutoStopPause() {
        val options = SilenceTracker.OPTIONS_SECONDS
        val current = options.indexOf(prefs.autoStopSilenceSeconds).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this).setTitle(R.string.auto_stop_pause_label)
            .setSingleChoiceItems(
                options.map { getString(R.string.auto_stop_seconds_value, it) }.toTypedArray(),
                current,
            ) { dialog, index ->
                prefs.autoStopSilenceSeconds = options[index]
                refreshAutoStopPauseButton()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.vocabulary_cancel, null)
            .show()
    }

    private fun refreshBubbleSettings() {
        if (prefs.bubbleEnabled) runCatching { startService(DictationService.refreshAutoBubbleIntent(this)) }
    }
}
