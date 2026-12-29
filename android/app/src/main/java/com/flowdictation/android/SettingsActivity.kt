package com.flowdictation.android

import android.app.ApplicationExitInfo
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton

/**
 * Names for the [ApplicationExitInfo] reason ints in the diagnostics
 * export (P0-B), factored as a pure int-to-name mapping so it can be
 * unit-tested without a device. The branches use the platform constants,
 * which are compile-time ints and inlined, so loading this object is
 * safe before API 30; only the caller that reads exit records is
 * version-gated.
 */
internal object ProcessExitReasonNames {
    fun nameFor(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_UNKNOWN -> "UNKNOWN"
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        ApplicationExitInfo.REASON_FREEZER -> "FREEZER"
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "PACKAGE_STATE_CHANGE"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "PACKAGE_UPDATED"
        else -> "UNKNOWN ($reason)"
    }
}

/**
 * Settings home (Round 5 — the flagship rebuild). The old single
 * mega-scroll (1,249 lines of wiring, ~40 controls deep) is gone. Home
 * is a short grouped list of named doors in the iOS Settings shape:
 * every door names its page and carries a caption with the current
 * value, so most questions are answered without opening anything. A
 * search field at the top finds any setting by name or keyword and
 * opens its page (see [SettingsIndex]). Each page holds one subject:
 * Dictation, Automatic typing, Sound and touch, Appearance, Privacy
 * and data, About, Advanced — plus the pages that already stood alone
 * (Speech model, Floating microphone, Vocabulary, Snippets, App
 * styles). No control lives here; doors only.
 */
class SettingsActivity : FlowActivity() {
    private lateinit var prefs: Prefs

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.activity_settings)
        applyInsets()
        prefs = Prefs(this)
        findViewById<Button>(R.id.back).setOnClickListener { finish() }
        // Doors. Every row opens the page it names — no forwarding, no
        // scroll-to hacks (the I-045 extra died with the mega-scroll;
        // Main's automatic-typing button now opens that page itself).
        findViewById<Button>(R.id.model_settings).setOnClickListener {
            startActivity(Intent(this, ModelSettingsActivity::class.java))
        }
        findViewById<Button>(R.id.door_dictation).setOnClickListener {
            startActivity(Intent(this, SettingsDictationActivity::class.java))
        }
        findViewById<Button>(R.id.bubble_controls).setOnClickListener { openBubbleCustomization() }
        findViewById<Button>(R.id.bubble_behaviour).setOnClickListener {
            startActivity(Intent(this, BubbleControlsActivity::class.java))
        }
        findViewById<Button>(R.id.bubble_exclusions).setOnClickListener {
            startActivity(Intent(this, BubbleExclusionsActivity::class.java))
        }
        findViewById<Button>(R.id.door_typing).setOnClickListener {
            startActivity(Intent(this, SettingsTypingActivity::class.java))
        }
        findViewById<Button>(R.id.vocabulary).setOnClickListener {
            startActivity(Intent(this, VocabularyActivity::class.java))
        }
        findViewById<Button>(R.id.snippets).setOnClickListener {
            startActivity(Intent(this, SnippetsActivity::class.java))
        }
        findViewById<Button>(R.id.door_sound).setOnClickListener {
            startActivity(Intent(this, SettingsSoundActivity::class.java))
        }
        findViewById<Button>(R.id.door_appearance).setOnClickListener {
            startActivity(Intent(this, SettingsAppearanceActivity::class.java))
        }
        findViewById<Button>(R.id.door_privacy).setOnClickListener {
            startActivity(Intent(this, SettingsPrivacyActivity::class.java))
        }
        findViewById<Button>(R.id.door_about).setOnClickListener {
            startActivity(Intent(this, SettingsAboutActivity::class.java))
        }
        findViewById<Button>(R.id.door_advanced).setOnClickListener {
            startActivity(Intent(this, SettingsAdvancedActivity::class.java))
        }
        wireSearch()
        refreshHomeCaptions()
    }

    override fun onResume() {
        super.onResume()
        refreshHomeCaptions()
    }

    /** Live search over [SettingsIndex]: results replace the door list while typing. */
    private fun wireSearch() {
        val input = findViewById<EditText>(R.id.settings_search)
        val results = findViewById<LinearLayout>(R.id.search_results)
        val doors = findViewById<LinearLayout>(R.id.settings_doors)
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val query = s?.toString().orEmpty()
                results.removeAllViews()
                if (query.isBlank()) {
                    results.visibility = View.GONE
                    doors.visibility = View.VISIBLE
                    return
                }
                doors.visibility = View.GONE
                results.visibility = View.VISIBLE
                val matches = SettingsIndex.search(query)
                if (matches.isEmpty()) {
                    results.addView(TextView(this@SettingsActivity).apply {
                        setTextAppearance(R.style.Wren_RowHelp)
                        text = "No setting matches \u201C$query\u201D."
                        setPadding(0, (16 * resources.displayMetrics.density).toInt(), 0, 0)
                    })
                    return
                }
                matches.forEach { entry ->
                    val row = layoutInflater.inflate(
                        R.layout.settings_search_result, results, false,
                    ) as MaterialButton
                    row.text = entry.name
                    row.setOnClickListener {
                        startActivity(Intent(this@SettingsActivity, entry.page))
                    }
                    results.addView(row)
                }
            }
        })
    }

    /**
     * The value captions under the doors (the iOS Settings pattern, W-E):
     * each reads the store that owns the value, refreshed on resume so
     * returning from a page shows the change just made there.
     */
    private fun refreshHomeCaptions() {
        if (!::prefs.isInitialized) return
        findViewById<TextView>(R.id.model_current_value)?.text =
            ModelCatalog.spec(prefs.modelId)?.displayName ?: getString(R.string.no_models_bundled)
        val controls = BubbleControlsPrefs(this)
        // Each caption names a value the page it sits under actually
        // controls: size is set on the customization page, the fill
        // preset on the size-and-hold page. (The pre-Round-5 captions
        // had the two swapped, naming the other page's value.)
        findViewById<TextView>(R.id.bubble_appearance_value)?.text =
            BubbleCustomizationPolicy.sizeLabel(controls.bubbleSizeDp)
        findViewById<TextView>(R.id.bubble_behaviour_value)?.text = controls.appearance.label
        findViewById<TextView>(R.id.value_dictation)?.text = when {
            !prefs.formattingEnabled -> "Formatting off"
            else -> "Formatting on · Cleanup: " + when (prefs.cleanupStyle) {
                CleanupStyle.OFF -> "Off"
                CleanupStyle.LIGHT -> "Light"
                else -> "Standard"
            }
        }
        findViewById<TextView>(R.id.value_typing)?.text =
            if (prefs.autoInputEnabled) "On" else "Off"
        findViewById<TextView>(R.id.value_sound)?.text =
            if (prefs.onlyMyVoice) "Only my voice on" else "Only my voice off"
        val schemeName = WrenScheme.ALL.firstOrNull { it.id == prefs.colourScheme }?.name
            ?: prefs.colourScheme
        val themeName = when (prefs.themeMode) {
            Prefs.THEME_MODE_DARK -> "Dark"
            Prefs.THEME_MODE_SYSTEM -> "System"
            else -> "Light"
        }
        findViewById<TextView>(R.id.value_appearance)?.text = "$schemeName · $themeName"
        findViewById<TextView>(R.id.value_privacy)?.text =
            (if (prefs.historyEnabled) "History on" else "History off") +
                " · App lock " + (if (prefs.appLockEnabled) "on" else "off")
        @Suppress("DEPRECATION")
        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }
            .getOrNull() ?: ""
        findViewById<TextView>(R.id.value_about)?.text = "${Brand.NAME} $version"
        findViewById<TextView>(R.id.value_advanced)?.text =
            if (prefs.devDiagnosticsEnabled) "Bubble diagnostics on" else "Bubble diagnostics off"
    }

    /**
     * W-E: opens the floating microphone's own customization page. The class
     * is named, not referenced, because the bubble lane builds it in
     * parallel; the manifest declares it. Until then the tap says so plainly
     * instead of crashing or silently opening a different page.
     */
    private fun openBubbleCustomization() {
        try {
            startActivity(Intent().setComponent(
                ComponentName(packageName, "com.flowdictation.android.BubbleCustomizationActivity")))
        } catch (_: Exception) {
            message("Could not open the floating microphone settings. Try again.")
        }
    }

    companion object {
        /**
         * Intent extra (I-045), kept for compatibility: Main used to pass
         * it to land on the automatic-typing heading of the old scroll.
         * The mega-scroll is gone and Main opens the Automatic typing
         * page directly, so nothing reads this any more.
         */
        const val EXTRA_SCROLL_TO_AUTOMATIC_TYPING = "scroll_to_automatic_typing"
    }
}
