package com.flowdictation.android

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial

/**
 * Settings › Advanced (Round 5): Developer diagnostics and the
 * Experimental meeting-speaker labels. Nothing is recorded while the
 * diagnostics switch is off, and turning it off clears what was
 * recorded (see BubbleDiagnostics). The diagnostics document itself is
 * built by [SettingsDiagnostics], shared with Report a Bug.
 */
class SettingsAdvancedActivity : FlowActivity() {
    private lateinit var prefs: Prefs
    private var diagnosticsSwitch: SwitchMaterial? = null
    private var diagnosticsSummaryHeadline: TextView? = null
    private var diagnosticsSummaryDetail: TextView? = null
    private var diagnosticsTrace: TextView? = null
    private var diagnosticsClear: Button? = null
    private var diagnosticsExport: Button? = null
    private var updatingDiagnostics = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.settings_page_advanced)
        applyInsets()
        prefs = Prefs(this)
        findViewById<Button>(R.id.back).setOnClickListener { finish() }
        bindAdvancedSettings()
    }

    override fun onResume() {
        super.onResume()
        refreshDiagnostics()
    }

    /**
     * The Advanced groups are real layout on this page; this only binds
     * them.
     */
    private fun bindAdvancedSettings() {
        val switch = findViewById<SwitchMaterial>(R.id.dev_diagnostics_switch)
        switch.setOnCheckedChangeListener { _, checked ->
            if (!updatingDiagnostics) {
                if (DevDiagnosticsConsentPolicy.needsPrompt(checked, prefs.devDiagnosticsConsent)) {
                    // Consent comes first: the refresh restores the
                    // switch's off state, and it only turns on when the
                    // person taps "Turn on" in the dialog.
                    refreshDiagnostics()
                    showDevDiagnosticsConsent()
                } else {
                    applyDiagnosticsEnabled(checked)
                }
            }
        }
        diagnosticsSwitch = switch
        findViewById<Button>(R.id.dev_diagnostics_info).setOnClickListener {
            showExplanation(getString(R.string.dev_diagnostics),
                getString(R.string.dev_diagnostics_help))
        }
        diagnosticsSummaryHeadline = findViewById(R.id.dev_diagnostics_summary_headline)
        diagnosticsSummaryDetail = findViewById(R.id.dev_diagnostics_summary_detail)
        diagnosticsTrace = findViewById(R.id.dev_diagnostics_trace)
        diagnosticsClear = findViewById<Button>(R.id.dev_diagnostics_clear).apply {
            setOnClickListener {
                BubbleDiagnostics.clear()
                SegmentDiagnostics.clear()
                refreshDiagnostics()
            }
        }
        // The whole ring as plain text through the share sheet, so a trace
        // can leave the phone (to a developer, a notes app, ...) instead of
        // being read off this screen line by line.
        diagnosticsExport = findViewById<Button>(R.id.dev_diagnostics_export).apply {
            setOnClickListener {
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, getString(R.string.dev_diagnostics_export_subject))
                    putExtra(Intent.EXTRA_TEXT, SettingsDiagnostics.exportText(this@SettingsAdvancedActivity, prefs))
                }
                runCatching {
                    startActivity(Intent.createChooser(share, getString(R.string.dev_diagnostics_export)))
                }.onFailure { message(getString(R.string.dev_diagnostics_export_failed)) }
            }
        }

        // Meeting speaker labels are a user-facing voice-notes feature,
        // not developer tooling (I-029): the Experimental group, with the
        // same switch and Prefs key as before.
        findViewById<SwitchMaterial>(R.id.meeting_speakers_switch).apply {
            isChecked = prefs.meetingSpeakersEnabled
            setOnCheckedChangeListener { _, checked ->
                prefs.meetingSpeakersEnabled = checked
            }
        }
        findViewById<Button>(R.id.meeting_speakers_info).setOnClickListener {
            showExplanation(getString(R.string.meeting_speakers),
                getString(R.string.meeting_speakers_help))
        }

        refreshDiagnostics()
    }

    /** Syncs the diagnostics rows with the switch and the recorded traces. */
    private fun refreshDiagnostics() {
        val switch = diagnosticsSwitch ?: return
        if (!::prefs.isInitialized) return
        updatingDiagnostics = true
        switch.isChecked = prefs.devDiagnosticsEnabled
        updatingDiagnostics = false
        val on = prefs.devDiagnosticsEnabled
        // The plain-language verdict for the newest recorded check sits
        // above the raw trace: what the bubble did, and the one check
        // that decided it (see BubbleGateSummary). No verdict yet (no
        // traces) leaves the trace view's own guidance to speak.
        val verdict = if (on) {
            val traces = BubbleDiagnostics.snapshot()
            traces.lastOrNull()?.let { latest ->
                BubbleGateSummary.summarize(latest, appLabel(latest.packageName))
            }
        } else {
            null
        }
        diagnosticsSummaryHeadline?.apply {
            visibility = if (verdict != null) View.VISIBLE else View.GONE
            if (verdict != null) text = verdict.headline
        }
        diagnosticsSummaryDetail?.apply {
            visibility = if (verdict?.detail != null) View.VISIBLE else View.GONE
            if (verdict?.detail != null) text = verdict.detail
        }
        diagnosticsTrace?.apply {
            visibility = if (on) View.VISIBLE else View.GONE
            if (on) {
                text = BubbleDiagnostics.format(BubbleDiagnostics.snapshot())
                val segments = SegmentDiagnostics.snapshot()
                if (segments.isNotEmpty()) {
                    text = text.toString() + "\n\n" + SegmentDiagnostics.format(segments)
                }
            }
        }
        diagnosticsClear?.visibility = if (on) View.VISIBLE else View.GONE
        diagnosticsExport?.visibility = if (on) View.VISIBLE else View.GONE
        // The About page's timing lines follow the same switch (I-030);
        // About syncs their visibility itself when it resumes.
    }

    /** The foreground app's display label for a trace, when resolvable. */
    private fun appLabel(packageName: String?): String? {
        if (packageName.isNullOrBlank()) return null
        return runCatching {
            val info = packageManager.getApplicationInfo(packageName, 0)
            packageManager.getApplicationLabel(info).toString()
        }.getOrNull()
    }

    /** Applies a diagnostics switch change the consent gate has cleared. */
    private fun applyDiagnosticsEnabled(checked: Boolean) {
        prefs.devDiagnosticsEnabled = checked
        if (!checked) {
            BubbleDiagnostics.clear()
            SegmentDiagnostics.clear()
        }
        AutoInputBridge.refresh()
        refreshDiagnostics()
    }

    /**
     * The Developer Mode consent dialog: what turning diagnostics on
     * records, what it never records, and that nothing is sent on its
     * own — sharing stays a separate tap. Shown only on an active enable
     * tap with no consent on record (see [DevDiagnosticsConsentPolicy]).
     * "Turn on" records the consent and enables; Cancel or dismissal
     * leaves the switch off (the dismiss listener re-syncs its state).
     */
    private fun showDevDiagnosticsConsent() {
        MaterialAlertDialogBuilder(this).setTitle(R.string.dev_consent_title)
            .setMessage(R.string.dev_consent_message)
            .setNegativeButton("Cancel", null)
            .setPositiveButton(R.string.dev_consent_turn_on) { _, _ ->
                prefs.devDiagnosticsConsent = true
                applyDiagnosticsEnabled(true)
            }
            .setOnDismissListener { refreshDiagnostics() }
            .show()
    }
}
