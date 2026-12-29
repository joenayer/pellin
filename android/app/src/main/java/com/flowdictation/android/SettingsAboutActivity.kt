package com.flowdictation.android

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.FileProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File

/**
 * Settings › About (Round 5): updates, the privacy policy, Report a
 * Bug, the version line, credits, and the model-load timing line
 * (visible only while Developer diagnostics are on, I-030). The bug
 * report's diagnostics document comes from [SettingsDiagnostics],
 * shared with the Advanced page's export.
 */
class SettingsAboutActivity : FlowActivity() {
    private lateinit var prefs: Prefs
    private lateinit var updater: AppUpdater

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.settings_page_about)
        applyInsets()
        prefs = Prefs(this)
        updater = AppUpdater(this)
        findViewById<Button>(R.id.back).setOnClickListener { finish() }
        findViewById<TextView>(R.id.parakeet_credit).apply {
            val credit = android.text.SpannableString(getString(R.string.parakeet_credit))
            credit.setSpan(android.text.style.URLSpan("https://creativecommons.org/licenses/by/4.0/"),
                0, credit.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text = credit
            movementMethod = android.text.method.LinkMovementMethod.getInstance()
        }
        findViewById<Button>(R.id.check_updates).setOnClickListener {
            checkUpdates()
        }
        findViewById<Button>(R.id.privacy_policy).setOnClickListener {
            try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Brand.PRIVACY_POLICY_URL))) }
            catch (_: Exception) { message("No browser is available to open the privacy policy.") }
        }
        findViewById<Button>(R.id.report_bug).setOnClickListener { showBugReportDialog() }
        @Suppress("DEPRECATION")
        val version = packageManager.getPackageInfo(packageName, 0).versionName
        findViewById<TextView>(R.id.app_version).text = "${Brand.NAME} $version · On-device dictation"
        refreshDebugLine()
    }

    override fun onResume() {
        super.onResume()
        refreshDebugLine()
        // The timing lines are developer instrumentation (I-030):
        // visible only while diagnostics are on.
        findViewById<TextView>(R.id.model_load_time)?.visibility =
            if (DiagnosticsVisibilityPolicy.timingLinesVisible(prefs.devDiagnosticsEnabled)) {
                View.VISIBLE
            } else View.GONE
    }

    private fun refreshDebugLine() {
        if (!::prefs.isInitialized) return
        val loadTime = if (prefs.lastModelLoadMs < 0)
            "Model load time: not measured" else
            "Last model load: ${prefs.lastModelLoadMs} ms · ${prefs.lastLoadedModel}"
        findViewById<TextView>(R.id.model_load_time).text = "$loadTime\n\n${prefs.lastDictationTiming}"
    }

    private fun checkUpdates() {
        val button = findViewById<Button>(R.id.check_updates)
        button.isEnabled = false
        button.text = "Checking for updates…"
        updater.checkForUpdates(this) { result ->
            if (isFinishing || isDestroyed) return@checkForUpdates
            button.isEnabled = true
            button.setText(R.string.check_updates)
            when (result) {
                is AppUpdater.CheckResult.Available -> MaterialAlertDialogBuilder(this)
                    .setTitle("${Brand.NAME} ${result.update.versionName} is available")
                    .setView(UpdateOfferDialog.contentView(this, result.update))
                    .setNegativeButton("Later", null)
                    .setPositiveButton("Download and install") { _, _ ->
                        button.isEnabled = false
                        updater.downloadAndInstall(this, result.update, onProgress = { done, total ->
                            if (!isDestroyed) button.text = if (total > 0) "Downloading ${done * 100 / total}%" else "Downloading update…"
                        }) { install ->
                            if (!isDestroyed) {
                                button.isEnabled = true
                                button.setText(R.string.check_updates)
                                // BUG-9: Ready is shown like a failure
                                // message but is not one — the update
                                // downloaded and verified, and the kept
                                // file offers the install on the next check.
                                if (install is AppUpdater.InstallResult.Failed) message(install.message)
                                if (install is AppUpdater.InstallResult.Ready) message(install.message)
                            }
                        }
                    }.show()
                AppUpdater.CheckResult.UpToDate -> message("${Brand.NAME} is up to date.")
                // COPY-14: the fallback opens the browser in the
                // updater; say so instead of leaving the tap unexplained.
                AppUpdater.CheckResult.BrowserFallback ->
                    message(getString(R.string.check_updates_browser_fallback))
                is AppUpdater.CheckResult.Failed -> message(result.message)
            }
        }
    }

    /**
     * Report a Bug: the person describes what went wrong, then the
     * report opens in their own mail app, addressed to the developer —
     * nothing is sent from inside Pellin, and the send itself is theirs
     * to confirm or abandon there. While developer diagnostics are on,
     * the diagnostics document rides along as a text file; while they
     * are off, nothing was recorded and the body says so.
     */
    private fun showBugReportDialog() {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val input = EditText(this).apply {
            hint = getString(R.string.report_bug_hint)
            gravity = Gravity.TOP
            minLines = 3
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(TextView(this@SettingsAboutActivity).apply {
                setTextAppearance(R.style.Wren_RowHelp)
                text = getString(R.string.report_bug_help)
            })
            addView(input, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) })
        }
        MaterialAlertDialogBuilder(this).setTitle(R.string.report_bug)
            .setView(container)
            .setNegativeButton("Cancel", null)
            .setPositiveButton(R.string.report_bug_send) { _, _ -> sendBugReport(input.text.toString()) }
            .show()
    }

    /** Builds the report and hands it to a mail app (or the share sheet). */
    private fun sendBugReport(userText: String) {
        val diagnosticsOn = prefs.devDiagnosticsEnabled
        val attachment = if (diagnosticsOn) {
            runCatching { writeDiagnosticsAttachment() }.getOrNull()
        } else null
        val body = BugReportContent.body(
            userText = userText,
            appVersionLine = bugReportVersionLine(),
            deviceLine = bugReportDeviceLine(),
            diagnostics = when {
                attachment != null -> BugReportContent.Diagnostics.ATTACHED
                diagnosticsOn -> BugReportContent.Diagnostics.UNAVAILABLE
                else -> BugReportContent.Diagnostics.OFF
            },
        )
        val email = Intent(Intent.ACTION_SEND).apply {
            type = "message/rfc822"
            putExtra(Intent.EXTRA_EMAIL, arrayOf(BugReportContent.RECIPIENT))
            putExtra(Intent.EXTRA_SUBJECT, BugReportContent.SUBJECT)
            putExtra(Intent.EXTRA_TEXT, body)
            if (attachment != null) {
                putExtra(Intent.EXTRA_STREAM, attachment)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        // A message/rfc822 intent resolves to mail apps only; with none
        // installed it throws, and the report goes by the share sheet
        // instead (the Share diagnostics pattern, diagnostics inline).
        val handedOff = runCatching { startActivity(email) }.isSuccess
        if (!handedOff) {
            // The share route attaches nothing: the diagnostics ride in
            // the text itself, so the body must say "included below",
            // not "attached" (and not "could not be attached").
            val shareBody = if (diagnosticsOn) {
                BugReportContent.body(
                    userText = userText,
                    appVersionLine = bugReportVersionLine(),
                    deviceLine = bugReportDeviceLine(),
                    diagnostics = BugReportContent.Diagnostics.INCLUDED_INLINE,
                )
            } else body
            shareBugReport(shareBody, diagnosticsOn)
        }
    }

    /** No mail app: the same report through the generic share sheet. */
    private fun shareBugReport(body: String, diagnosticsOn: Boolean) {
        val full = if (diagnosticsOn) body + "\n\n" + SettingsDiagnostics.exportText(this, prefs) else body
        if (!TextOutput.share(this, full)) message(getString(R.string.report_bug_failed))
    }

    /** The diagnostics document as a shareable file in the cache. */
    private fun writeDiagnosticsAttachment(): Uri {
        val dir = File(cacheDir, "bug-reports").apply { mkdirs() }
        val file = File(dir, BugReportContent.DIAGNOSTICS_FILE_NAME)
        file.writeText(SettingsDiagnostics.exportText(this, prefs))
        return FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
    }

    /** The report's app line: brand name plus the installed version. */
    @Suppress("DEPRECATION")
    private fun bugReportVersionLine(): String {
        val info = runCatching { packageManager.getPackageInfo(packageName, 0) }.getOrNull()
        val name = info?.versionName ?: "unknown"
        val code = info?.let {
            if (Build.VERSION.SDK_INT >= 28) it.longVersionCode else it.versionCode.toLong()
        } ?: -1
        return "${Brand.NAME} $name (version code $code)"
    }

    /** The report's device line: maker, model and Android version. */
    private fun bugReportDeviceLine(): String =
        "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
}
