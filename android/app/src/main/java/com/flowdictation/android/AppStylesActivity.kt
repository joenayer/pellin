package com.flowdictation.android

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Settings > Formatting > App styles. Lists the apps dictated into (package names only) and the
 * apps the table already knows, each with its current style. Tapping a row opens [AppStyleActivity].
 */
class AppStylesActivity : FlowActivity() {
    private lateinit var prefs: Prefs
    private lateinit var rows: LinearLayout
    private lateinit var clearRecentsButton: MaterialButton

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        prefs = Prefs(this)
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), dp(32))
        }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(WrenColors.paper(this@AppStylesActivity))
            isFillViewport = true
            addView(content)
        })
        applyInsets()
        addBandHeader(content, getString(R.string.app_styles_title)) { finish() }
        // WS12a (C-44 + C-45): the page intro and the fallback note are
        // merged into one (i) beside the band header, both texts verbatim
        // and in their original order (page help first, fallback second).
        (content.getChildAt(0) as? LinearLayout)?.addView(
            explanationButton(getString(R.string.app_styles_title),
                getString(R.string.app_styles_intro) + "\n\n" +
                    getString(R.string.app_styles_gentle_note)),
            LinearLayout.LayoutParams(dp(48), dp(48)))
        rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(rows)
        // SEED-10: the clear action for the list this page manages,
        // below the rows in the outlined-button shape the Vocabulary
        // page uses for its actions. reload() shows it only while the
        // recent-apps list is non-empty.
        clearRecentsButton = MaterialButton(
            this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle,
        ).apply {
            text = getString(R.string.app_styles_clear_recents)
            visibility = View.GONE
            setOnClickListener { confirmClearRecents() }
        }
        content.addView(clearRecentsButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(16) })
    }

    /** SEED-10: the confirm names what stays — style choices are a separate store. */
    private fun confirmClearRecents() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.app_styles_clear_recents_title)
            .setMessage(R.string.app_styles_clear_recents_message)
            .setNegativeButton(R.string.app_styles_clear_recents_keep, null)
            .setPositiveButton(R.string.app_styles_clear_recents_action) { _, _ ->
                prefs.clearRecentTargets()
                reload()
            }
            .show().emphasize(android.content.DialogInterface.BUTTON_NEGATIVE)
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    /**
     * Apps dictated into, newest first, then the installed known apps by name. Only apps the
     * package manager can name are listed, so an uninstalled app with a saved override stays in
     * storage but not on the page.
     */
    private fun rowsToShow(): List<Pair<String, String>> =
        AppStyles.listRows(prefs.recentTargetPackages, packageName, ::appLabel)

    private fun reload() {
        rows.removeAllViews()
        // SEED-10: the clear action exists only while there is a list to clear.
        if (::clearRecentsButton.isInitialized) {
            clearRecentsButton.visibility =
                if (prefs.recentTargetPackages.isEmpty()) View.GONE else View.VISIBLE
        }
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val entries = rowsToShow()
        if (entries.isEmpty()) {
            rows.addView(TextView(this).apply {
                setTextAppearance(R.style.Wren_Body)
                text = getString(R.string.app_styles_empty)
            })
            return
        }
        entries.forEach { (packageName, name) ->
            val override = prefs.appStyleOverride(packageName)
            // B3-10: a browser with no override is labelled by
            // listAutomaticLabel ("Site style or Gentle"), never by the
            // no-host fallback alone. The accessibility description
            // below is built from this same status string, so TalkBack
            // matches the printed row.
            val automatic = AppStyles.listAutomaticLabel(packageName)
            val status = if (override == null) "${getString(R.string.app_style_automatic)} · $automatic" else override.label
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                // WS3 (P-10): the shared row rhythm — 12 dp vertical
                // padding, 56 dp minimum height, matching the
                // BubbleExclusions app rows (was 10 dp / 64 dp).
                minimumHeight = dp(56)
                isClickable = true
                isFocusable = true
                contentDescription = getString(R.string.app_style_row_description, name, status)
                setBackgroundResource(selectableBackground())
                setPadding(0, dp(12), 0, dp(12))
                setOnClickListener {
                    startActivity(Intent(this@AppStylesActivity, AppStyleActivity::class.java)
                        .putExtra(AppStyleActivity.EXTRA_PACKAGE, packageName)
                        .putExtra(AppStyleActivity.EXTRA_NAME, name))
                }
            }
            val labels = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }
            labels.addView(TextView(this).apply {
                setTextAppearance(R.style.Wren_Row)
                text = name
                // Long names wrap between words at large font sizes, never inside a word.
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_HIGH_QUALITY
                }
                hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
            })
            labels.addView(TextView(this).apply {
                setTextAppearance(R.style.Wren_Meta)
                text = status
                setPadding(0, dp(2), 0, 0)
            })
            row.addView(labels, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(ImageView(this).apply {
                setImageResource(R.drawable.wi_chevron)
                imageTintList = WrenColors.stateList(this@AppStylesActivity, R.attr.wrenInkMuted)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginStart = dp(12) })
            rows.addView(row)
            rows.addView(View(this).apply { setBackgroundColor(WrenColors.line(this@AppStylesActivity)) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)))
        }
        ViewCompat.setAccessibilityHeading(rows, false)
    }

    private fun selectableBackground(): Int {
        val value = android.util.TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true)
        return value.resourceId
    }

    /** The installed label, or null when the package is absent or not visible (manifest queries). */
    private fun appLabel(packageName: String): String? = try {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(packageName, 0)).toString()
    } catch (_: PackageManager.NameNotFoundException) {
        null
    } catch (_: RuntimeException) {
        null
    }
}
