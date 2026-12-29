package com.flowdictation.android

import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioGroup
import androidx.appcompat.app.AppCompatDelegate
import com.google.android.material.button.MaterialButton

/**
 * Settings › Appearance (Round 5): the colour scheme swatches and the
 * light/dark choice. Choosing a scheme recreates this page with the new
 * overlay, as the old single page did; the page is short, so no scroll
 * position needs keeping. Same Prefs keys, same wiring.
 */
class SettingsAppearanceActivity : FlowActivity() {
    private lateinit var prefs: Prefs

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.settings_page_appearance)
        applyInsets()
        prefs = Prefs(this)
        findViewById<Button>(R.id.back).setOnClickListener { finish() }
        findViewById<Button>(R.id.colour_info).setOnClickListener {
            showExplanation(getString(R.string.colour_scheme), getString(R.string.colour_scheme_help))
        }
        buildColourPicker()
        val themeGroup = findViewById<RadioGroup>(R.id.theme_mode_group)
        when (prefs.themeMode) {
            Prefs.THEME_MODE_DARK -> themeGroup.check(R.id.theme_dark)
            Prefs.THEME_MODE_SYSTEM -> themeGroup.check(R.id.theme_system)
            else -> themeGroup.check(R.id.theme_light)
        }
        themeGroup.setOnCheckedChangeListener { _, checkedId ->
            val mode = when (checkedId) {
                R.id.theme_dark -> Prefs.THEME_MODE_DARK
                R.id.theme_system -> Prefs.THEME_MODE_SYSTEM
                else -> Prefs.THEME_MODE_LIGHT
            }
            if (prefs.themeMode != mode) {
                prefs.themeMode = mode
                AppCompatDelegate.setDefaultNightMode(when (mode) {
                    Prefs.THEME_MODE_DARK -> AppCompatDelegate.MODE_NIGHT_YES
                    Prefs.THEME_MODE_SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                    else -> AppCompatDelegate.MODE_NIGHT_NO
                })
            }
        }
    }

    /**
     * The eight schemes as 4 x 2 swatches (2 x 4 at large font sizes;
     * design/2.2/colour/COLOUR.md section 7). Choosing one writes the
     * preference and recreates this screen with the new overlay; the
     * other screens re-apply it when they resume.
     */
    private fun buildColourPicker() {
        val grid = findViewById<LinearLayout>(R.id.colour_schemes)
        grid.removeAllViews()
        val current = prefs.colourScheme
        val density = resources.displayMetrics.density
        // Four across normally; two across at large font sizes so every name stays on one line.
        val columns = if (resources.configuration.fontScale > 1.3f) 2 else 4
        WrenScheme.ALL.chunked(columns).forEachIndexed { rowIndex, row ->
            val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; weightSum = columns.toFloat() }
            row.forEach { spec ->
                line.addView(SchemeSwatchView.cell(this, spec, spec.id == current) { chooseScheme(spec.id) },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            grid.addView(line, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply { if (rowIndex > 0) topMargin = (8 * density).toInt() })
        }
    }

    private fun chooseScheme(id: String) {
        if (prefs.colourScheme == id) return
        prefs.colourScheme = id
        WrenScheme.applyToApplication(this)
        refreshBubbleSettings()
        recreate()
    }

    private fun refreshBubbleSettings() {
        if (prefs.bubbleEnabled) runCatching { startService(DictationService.refreshAutoBubbleIntent(this)) }
    }
}
