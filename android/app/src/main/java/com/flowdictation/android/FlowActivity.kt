package com.flowdictation.android

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import androidx.appcompat.app.AlertDialog
import android.content.res.ColorStateList
import android.graphics.Color
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.snackbar.Snackbar

/** Native system bars, the colour scheme and document export shared by the app's screens. */
open class FlowActivity : AppCompatActivity() {
    private var pendingExport = ""
    /** The scheme this activity was themed with; a change elsewhere recreates it on resume. */
    private var appliedScheme = ""
    override fun onStart() {
        super.onStart()
        FlowUiVisibility.activityStarted()
    }
    override fun onStop() {
        FlowUiVisibility.activityStopped()
        super.onStop()
    }
    override fun onCreate(state: Bundle?) {
        val prefs = Prefs(this)
        AppCompatDelegate.setDefaultNightMode(when (prefs.themeMode) {
            Prefs.THEME_MODE_DARK -> AppCompatDelegate.MODE_NIGHT_YES
            Prefs.THEME_MODE_SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            else -> AppCompatDelegate.MODE_NIGHT_NO
        })
        // The saved scheme overlay goes on before the window reads its colours (design/2.2/colour/COLOUR.md).
        appliedScheme = prefs.colourScheme
        WrenScheme.apply(this, appliedScheme)
        super.onCreate(state)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val lightBars = resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK != android.content.res.Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = lightBars
            isAppearanceLightNavigationBars = lightBars
        }
        pendingExport = state?.getString("export_text") ?: ""
    }
    override fun onResume() {
        super.onResume()
        // The app lock gate (Day-6 #5) sits here because every app screen
        // is a FlowActivity — and nothing else is. The dictation bubble
        // and the accessibility typing path are services, not activities,
        // so dictation is never gated; only the app's screens are.
        maybeShowAppLockGate()
        // Another screen (Settings) changed the scheme: rebuild with the new overlay, no restart.
        if (appliedScheme.isNotEmpty() && Prefs(this).colourScheme != appliedScheme) recreate()
    }

    private fun maybeShowAppLockGate() {
        if (this is AppLockGateActivity) return
        if (AppLockGateActivity.gateShowing) return
        val prefs = Prefs(this)
        val now = System.currentTimeMillis()
        if (AppLockPolicy.shouldLock(
                enabled = prefs.appLockEnabled,
                unlockedThisProcess = AppLockState.unlockedThisProcess,
                backgroundedAtMs = AppLockState.backgroundedAtMs,
                nowMs = now,
                timeoutSeconds = prefs.appLockTimeoutSeconds,
            )
        ) {
            AppLockGateActivity.gateShowing = true
            startActivity(Intent(this, AppLockGateActivity::class.java))
        }
    }
    fun applyInsets() {
        val root = findViewById<View>(android.R.id.content)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            // Tablets and landscape: keep a readable column (at most MAX_CONTENT_DP wide), centred.
            val extraDp = ((resources.configuration.screenWidthDp - MAX_CONTENT_DP) / 2).coerceAtLeast(0)
            val extra = (extraDp * resources.displayMetrics.density).toInt()
            view.setPadding(bars.left + extra, bars.top, bars.right + extra, bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }
    /** Adds the shared Wren top bar (back + title) used by standalone Android pages. */
    fun addBandHeader(parent: LinearLayout, title: String, onBack: (() -> Unit)? = null) {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val band = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(if (onBack == null) dp(8) else 0, 0, dp(8), 0)
            minimumHeight = dp(64)
        }
        if (onBack != null) band.addView(MaterialButton(this, null, 0).apply {
            contentDescription = "Back"
            setIconResource(R.drawable.wi_back)
            iconTint = WrenColors.stateList(this@FlowActivity, R.attr.wrenInk)
            iconSize = dp(24)
            iconPadding = 0
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            setPadding(dp(12), dp(12), dp(12), dp(12))
            insetTop = 0
            insetBottom = 0
            minWidth = dp(48)
            minHeight = dp(48)
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            rippleColor = WrenColors.stateList(this@FlowActivity, R.attr.wrenLine)
            setOnClickListener { onBack() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        band.addView(TextView(this).apply {
            text = title
            setTextAppearance(R.style.Wren_Title)
            gravity = Gravity.CENTER_VERTICAL
            ViewCompat.setAccessibilityHeading(this, true)
            setPadding(dp(4), 0, 0, 0)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        // The back arrow's 48 dp target overhangs the page margin so its glyph lines up with the text.
        parent.addView(band, 0, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT).apply { if (onBack != null) marginStart = -dp(12) })
    }
    /**
     * The shared explanation (ⓘ) affordance (Batch B, I-009): a 48 dp
     * wi_info button placed at the end of a setting's label row. Tapping
     * it opens a dialog titled with the setting's name, whose body is the
     * explanation and whose only button is the existing "Got it" string.
     * Explanations live here, one tap away, instead of as always-visible
     * prose under the label. Every Batch B application uses this one
     * mechanism, this one icon and this one button word.
     */
    fun explanationButton(title: String, explanation: String): MaterialButton {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        return MaterialButton(this, null, 0).apply {
            contentDescription = "About $title"
            setIconResource(R.drawable.wi_info)
            iconTint = WrenColors.stateList(this@FlowActivity, R.attr.wrenInk)
            iconSize = dp(24)
            iconPadding = 0
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            setPadding(dp(12), dp(12), dp(12), dp(12))
            insetTop = 0
            insetBottom = 0
            minWidth = dp(48)
            minHeight = dp(48)
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            rippleColor = WrenColors.stateList(this@FlowActivity, R.attr.wrenLine)
            setOnClickListener { showExplanation(title, explanation) }
        }
    }

    /** The explanation dialog behind every ⓘ button: title, body, "Got it". */
    fun showExplanation(title: String, explanation: String) {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(explanation)
            .setPositiveButton(R.string.automatic_typing_got_it, null)
            .show()
    }

    fun message(text: String) {
        if (!isFinishing && !isDestroyed) {
            Snackbar.make(findViewById(android.R.id.content), text, Snackbar.LENGTH_LONG).show()
        }
    }
    @Suppress("DEPRECATION")
    fun exportText(text: String, name: String) {
        if (text.isBlank()) { message("There is no text to export yet."); return }
        pendingExport = text
        try {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("text/plain")
                .putExtra(Intent.EXTRA_TITLE, name), EXPORT)
        } catch (_: Exception) { message("No file picker is available. Use Share instead.") }
    }
    override fun onSaveInstanceState(out: Bundle) {
        out.putString("export_text", pendingExport)
        super.onSaveInstanceState(out)
    }
    @Deprecated("Framework result compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != EXPORT || resultCode != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        val snapshot = pendingExport
        pendingExport = ""
        Thread {
            val ok = runCatching {
                contentResolver.openOutputStream(uri, "wt")?.use {
                    it.write(snapshot.toByteArray(Charsets.UTF_8))
                } ?: error("Cannot open file")
            }.isSuccess
            runOnUiThread { message(if (ok) "Text exported." else "Could not save the file. Try Share instead.") }
        }.start()
    }
    companion object { private const val EXPORT = 90; private const val MAX_CONTENT_DP = 680 }
}

/** Makes one dialog button the filled primary button: the safe choice in a destructive confirmation. */
fun AlertDialog.emphasize(which: Int) {
    val button = getButton(which) ?: return
    button.backgroundTintList = WrenColors.stateList(context, R.attr.wrenAccent)
    button.setTextColor(WrenColors.onAccent(context))
}
