package com.flowdictation.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import androidx.core.widget.TextViewCompat
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial

/**
 * Settings › Automatic typing (Round 5): the "In other apps" controls
 * that used to sit mid-scroll on the single Settings page — the
 * automatic-typing switch with its disclosure flow, the delivery
 * options, the accessibility/overlay management rows, and the per-app
 * styles door. Main's "Manage automatic typing" button lands here
 * directly. Same Prefs keys, same wiring, same consent rules.
 */
class SettingsTypingActivity : FlowActivity() {
    private lateinit var prefs: Prefs
    private val inputListener: () -> Unit = { refreshAutomaticTyping() }
    private var updatingAutomaticTyping = false
    private var pendingAutomaticBubble = false

    override fun onResume() {
        super.onResume()
        AutoInputBridge.addListener(inputListener)
        AutoInputBridge.refresh()
        if (pendingAutomaticBubble && prefs.autoInputEnabled && Settings.canDrawOverlays(this)) {
            pendingAutomaticBubble = false
            enableAutomaticBubble()
        } else if (prefs.autoInputEnabled && prefs.bubbleEnabled && Settings.canDrawOverlays(this)) {
            syncBubble(true)
        }
        refreshAutomaticTyping()
    }

    override fun onPause() {
        AutoInputBridge.removeListener(inputListener)
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("pending_automatic_bubble", pendingAutomaticBubble)
        super.onSaveInstanceState(outState)
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.settings_page_typing)
        applyInsets()
        prefs = Prefs(this)
        wireExplanationButtons()
        pendingAutomaticBubble = state?.getBoolean("pending_automatic_bubble") ?: false
        findViewById<Button>(R.id.back).setOnClickListener { finish() }
        findViewById<SwitchMaterial>(R.id.automatic_typing_switch).setOnCheckedChangeListener { _, checked ->
            if (!updatingAutomaticTyping) {
                when {
                    // F-04: the stored choice is already on and what died
                    // is the service (e.g. a force-stop removed it from
                    // Android's enabled list). The tap means "make it
                    // work again": restore the displayed (live) state and
                    // run the same re-enable flow as the settings button.
                    // The preference is never rewritten here.
                    checked && prefs.autoInputEnabled && !AutoInputBridge.isServiceEnabled(this) -> {
                        refreshAutomaticTyping()
                        onAutomaticTypingSettingsTap()
                    }
                    checked && !prefs.accessibilityDisclosureAccepted -> {
                        // Prominent disclosure first: nothing is enabled unless the person accepts.
                        // refreshAutomaticTyping() re-reads autoInputEnabled (still false), which
                        // reverts the switch while the dialog is up and leaves it off after a decline.
                        refreshAutomaticTyping()
                        showAccessibilityDisclosure { setAutomaticTypingEnabled(true) }
                    }
                    else -> setAutomaticTypingEnabled(checked)
                }
            }
        }
        // SEED-8 / SEED-9: the two delivery options under Automatic
        // typing; each switch writes its pref directly, like its
        // neighbours on this page.
        findViewById<SwitchMaterial>(R.id.review_before_insert_switch).apply {
            isChecked = prefs.reviewBeforeInsert
            setOnCheckedChangeListener { _, checked -> prefs.reviewBeforeInsert = checked }
        }
        findViewById<SwitchMaterial>(R.id.manual_clipboard_switch).apply {
            isChecked = prefs.manualOnlyClipboard
            setOnCheckedChangeListener { _, checked -> prefs.manualOnlyClipboard = checked }
        }
        findViewById<Button>(R.id.automatic_typing_settings).setOnClickListener {
            onAutomaticTypingSettingsTap()
        }
        findViewById<Button>(R.id.automatic_typing_restricted_help).setOnClickListener {
            MaterialAlertDialogBuilder(this).setTitle(R.string.automatic_typing_restricted_help)
                .setMessage(getString(R.string.automatic_typing_restricted_message, getString(R.string.app_name)))
                .setNegativeButton(R.string.automatic_typing_got_it, null)
                .setPositiveButton(R.string.automatic_typing_app_settings) { _, _ ->
                    try {
                        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + packageName)))
                    } catch (_: Exception) { message(getString(R.string.automatic_typing_open_settings_failed, getString(R.string.app_name))) }
                }.show()
        }
        findViewById<Button>(R.id.app_permissions).setOnClickListener {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + packageName)))
        }
        findViewById<Button>(R.id.battery_reliability_button).setOnClickListener {
            if (!PellinBatteryHealth.launchBatteryExemption(this)) {
                message(getString(R.string.battery_reliability_open_failed, getString(R.string.app_name)))
            }
        }
        findViewById<Button>(R.id.app_styles).setOnClickListener {
            startActivity(Intent(this, AppStylesActivity::class.java))
        }
        refreshAutomaticTyping()
    }

    /** Wires this page's ⓘ buttons to the shared explanation dialog (I-009). */
    private fun wireExplanationButtons() {
        fun wire(id: Int, title: String, body: String) {
            findViewById<Button>(id).setOnClickListener { showExplanation(title, body) }
        }
        wire(R.id.automatic_typing_info, getString(R.string.automatic_typing_switch),
            getString(R.string.automatic_typing_explanation))
        // SEED-8 / SEED-9: the delivery options' ⓘ buttons carry their
        // explanation strings, in the same dialog as every other row.
        wire(R.id.review_before_insert_info, getString(R.string.review_before_insert_switch),
            getString(R.string.review_before_insert_explanation))
        wire(R.id.manual_clipboard_info, getString(R.string.manual_clipboard_switch),
            getString(R.string.manual_clipboard_explanation))
        wire(R.id.app_styles_info, getString(R.string.app_styles_title),
            getString(R.string.app_styles_help))
        wire(R.id.battery_reliability_info, getString(R.string.battery_reliability_title),
            getString(R.string.battery_reliability_help, getString(R.string.app_name)))
    }

    /** The settings button's flow, shared with the switch's dead-service tap (F-04). */
    private fun onAutomaticTypingSettingsTap() {
        when {
            prefs.autoInputEnabled && !Settings.canDrawOverlays(this) -> enableAutomaticBubble()
            // The service is already on in Android, so this button only manages it: no consent to give.
            AutoInputBridge.isServiceEnabled(this) -> openAccessibilitySettings()
            prefs.accessibilityDisclosureAccepted -> openAccessibilitySettings()
            // Switched on before the disclosure existed: ask before opening Android settings.
            else -> showAccessibilityDisclosure { openAccessibilitySettings() }
        }
    }

    private fun refreshAutomaticTyping() {
        if (!::prefs.isInitialized) return
        val enabled = AutoInputBridge.isServiceEnabled(this)
        val overlay = Settings.canDrawOverlays(this)
        // F-04: the displayed switch and the banners come from the pure
        // mapping over (stored preference, live service state) — the
        // switch can no longer read ON beside a dead service.
        val presentation = AutomaticTypingPresentation.present(
            AutomaticTypingPresentation.Input(
                prefEnabled = prefs.autoInputEnabled,
                serviceEnabled = enabled,
                overlayGranted = overlay,
                bubbleEnabled = prefs.bubbleEnabled,
                serviceConnected = AutoInputBridge.connected,
            )
        )
        updatingAutomaticTyping = true
        findViewById<SwitchMaterial>(R.id.automatic_typing_switch).isChecked = presentation.switchChecked
        updatingAutomaticTyping = false
        val statusText = when (presentation.status) {
            AutomaticTypingPresentation.Status.OFF -> R.string.automatic_typing_off
            AutomaticTypingPresentation.Status.OVERLAY_NEEDED -> R.string.automatic_typing_overlay_needed
            AutomaticTypingPresentation.Status.SERVICE_NEEDED -> R.string.automatic_typing_permission_needed
            AutomaticTypingPresentation.Status.PAUSED -> R.string.automatic_typing_paused
            AutomaticTypingPresentation.Status.CONNECTING -> R.string.automatic_typing_connecting
            AutomaticTypingPresentation.Status.READY -> R.string.automatic_typing_ready
        }
        // Some states name the app as Android lists it (the Preview build has its own label).
        findViewById<TextView>(R.id.automatic_typing_status).text = getString(statusText, getString(R.string.app_name))
        findViewById<TextView>(R.id.automatic_typing_reenable_banner).apply {
            visibility = if (presentation.showReenableBanner) android.view.View.VISIBLE else android.view.View.GONE
            if (presentation.showReenableBanner) {
                text = getString(R.string.automatic_typing_service_off_banner, getString(R.string.app_name))
            }
        }
        findViewById<Button>(R.id.automatic_typing_restricted_help).visibility =
            if (presentation.showRestrictedHelp) android.view.View.VISIBLE else android.view.View.GONE
        findViewById<Button>(R.id.automatic_typing_settings).apply {
            isEnabled = prefs.autoInputEnabled || enabled
            setText(when {
                prefs.autoInputEnabled && !overlay -> R.string.automatic_typing_allow_overlay
                enabled -> R.string.automatic_typing_manage
                else -> R.string.automatic_typing_enable
            })
        }
        refreshBatteryReliability(overlay)
    }

    private fun refreshBatteryReliability(overlayGranted: Boolean) {
        val ui = PellinReliabilityPresentation.describe(
            PellinReliabilitySnapshot(
                appName = getString(R.string.app_name),
                batteryExempt = PellinBatteryHealth.isIgnoringBatteryOptimizations(this),
                samsungOneUi = PellinBatteryHealth.isSamsungOneUi(),
                overlayGranted = overlayGranted,
                bubbleEnabled = prefs.bubbleEnabled,
                allowDirectBatteryRequest = PellinBatteryHealth.allowsDirectBatteryRequest(BuildConfig.FLAVOR),
            ),
        )
        val headlineRes = when (ui.headline) {
            PellinReliabilityUiState.Headline.BATTERY_OPTIMIZATION_WARNING ->
                R.string.battery_reliability_headline_warning
            PellinReliabilityUiState.Headline.UNRESTRICTED_ACTIVE ->
                R.string.battery_reliability_headline_unrestricted
        }
        val detailRes = when (ui.detail) {
            PellinReliabilityUiState.Detail.NEEDS_UNRESTRICTED_ACTIVE ->
                R.string.battery_reliability_detail_needs_unrestricted_active
            PellinReliabilityUiState.Detail.NEEDS_UNRESTRICTED_INACTIVE ->
                R.string.battery_reliability_detail_needs_unrestricted_inactive
            PellinReliabilityUiState.Detail.READY_AUTO_START ->
                R.string.battery_reliability_detail_ready_active
            PellinReliabilityUiState.Detail.READY_WHEN_FLOATING_MIC_ON ->
                R.string.battery_reliability_detail_ready_inactive
        }
        val actionRes = when (ui.action) {
            PellinReliabilityUiState.Action.ALLOW_UNRESTRICTED ->
                R.string.battery_reliability_action_allow
            PellinReliabilityUiState.Action.OPEN_SETTINGS ->
                R.string.battery_reliability_action_open
            PellinReliabilityUiState.Action.BATTERY_SETTINGS ->
                R.string.battery_reliability_action_manage
        }
        findViewById<TextView>(R.id.battery_reliability_status).apply {
            text = getString(headlineRes, ui.appName)
            TextViewCompat.setCompoundDrawablesRelativeWithIntrinsicBounds(
                this,
                if (ui.needsAttention) R.drawable.wi_info else R.drawable.wi_check,
                0,
                0,
                0,
            )
            val inkColor = MaterialColors.getColor(this, R.attr.wrenInk)
            TextViewCompat.setCompoundDrawableTintList(this, ColorStateList.valueOf(inkColor))
        }
        findViewById<TextView>(R.id.battery_reliability_detail).text = getString(detailRes, ui.appName)
        findViewById<TextView>(R.id.battery_reliability_samsung_checklist).apply {
            visibility = if (ui.showSamsungChecklist) android.view.View.VISIBLE else android.view.View.GONE
            if (ui.showSamsungChecklist) {
                text = getString(R.string.battery_reliability_samsung_checklist, ui.appName)
            }
        }
        findViewById<Button>(R.id.battery_reliability_button).setText(actionRes)
    }

    /** Applies an automatic-typing switch change: the in-app consent flag plus the bubble. */
    private fun setAutomaticTypingEnabled(checked: Boolean) {
        prefs.autoInputEnabled = checked
        if (checked) enableAutomaticBubble() else {
            pendingAutomaticBubble = false
            prefs.bubbleEnabled = false
            syncBubble(false)
        }
        AutoInputBridge.refresh()
        refreshAutomaticTyping()
    }

    /**
     * Google Play prominent disclosure for the accessibility service. Called only when the
     * person actively taps an enable control and has not accepted before; never called from
     * onResume or refreshAutomaticTyping(), so declining is not re-prompted on later visits —
     * it is shown again only on the next active enable tap. Accept records the consent in
     * Prefs and runs [onAccepted]; Decline, tapping outside or Back runs nothing: automatic
     * typing is not enabled and no system settings screen opens.
     */
    private fun showAccessibilityDisclosure(onAccepted: () -> Unit) {
        MaterialAlertDialogBuilder(this).setTitle(R.string.automatic_typing_disclosure_title)
            .setMessage(getString(R.string.automatic_typing_disclosure_message, getString(R.string.app_name)))
            .setNegativeButton(R.string.automatic_typing_disclosure_decline, null)
            .setPositiveButton(R.string.automatic_typing_disclosure_accept) { _, _ ->
                prefs.accessibilityDisclosureAccepted = true
                onAccepted()
            }.show()
    }

    private fun openAccessibilitySettings() {
        try { startActivity(AutoInputBridge.settingsIntent(this)) }
        catch (_: Exception) { message(getString(R.string.automatic_typing_open_settings_failed, getString(R.string.app_name))) }
    }

    private fun enableAutomaticBubble() {
        if (!Settings.canDrawOverlays(this)) {
            pendingAutomaticBubble = true
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + packageName)))
            } catch (_: Exception) { message("Open phone settings and allow ${Brand.NAME} to appear on top.") }
            return
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
        prefs.bubbleEnabled = true
        if (!syncBubble(true)) prefs.bubbleEnabled = false
        refreshAutomaticTyping()
    }

    private fun syncBubble(enabled: Boolean): Boolean = try {
        if (enabled) startForegroundService(DictationService.setBubbleIntent(this, true))
        else startService(DictationService.setBubbleIntent(this, false))
        true
    } catch (_: Exception) {
        message("Could not update the floating microphone. Reopen ${Brand.NAME} and try again.")
        false
    } finally {
        PellinQuickSettingsTileService.requestRefresh(this)
    }
}
