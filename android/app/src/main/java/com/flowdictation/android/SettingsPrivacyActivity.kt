package com.flowdictation.android

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial

/**
 * Settings › Privacy and data (Round 5): keeping dictations, keeping
 * their original text, deleting all history, the retention window, the
 * App lock door, and settings export/import. Same Prefs keys, same
 * transfer rules (SettingsTransfer keeps its exclusions), same wiring.
 */
class SettingsPrivacyActivity : FlowActivity() {
    private lateinit var prefs: Prefs

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.settings_page_privacy)
        applyInsets()
        prefs = Prefs(this)
        findViewById<Button>(R.id.back).setOnClickListener { finish() }
        findViewById<Button>(R.id.history_info).setOnClickListener {
            showExplanation("Keep my dictations", getString(R.string.history_help))
        }
        // G4 (Round 15, Stream G): this row's behaviour is not
        // self-evident from its label — it gains the page's ⓘ pattern.
        findViewById<Button>(R.id.history_keep_original_info).setOnClickListener {
            showExplanation(getString(R.string.history_keep_original), getString(R.string.history_keep_original_help))
        }
        findViewById<SwitchMaterial>(R.id.history_switch).apply {
            isChecked = prefs.historyEnabled
            setOnCheckedChangeListener { _, checked -> prefs.historyEnabled = checked }
        }
        // SEED-11: original-text retention, directly under the history
        // switch. Default on (Prefs) = today's behaviour; turning it
        // off affects new entries only — saved entries keep theirs.
        findViewById<SwitchMaterial>(R.id.history_keep_original_switch).apply {
            isChecked = prefs.historyKeepOriginalText
            setOnCheckedChangeListener { _, checked -> prefs.historyKeepOriginalText = checked }
        }
        findViewById<Button>(R.id.history_retention).setOnClickListener { chooseHistoryRetention() }
        refreshRetentionButton()
        findViewById<Button>(R.id.clear_history).setOnClickListener {
            // Destructive confirmations count what goes, and the safe choice is the filled button.
            // D3-04: a load that threw is not an empty history — clear()
            // deletes the file directly without loading it, so the delete
            // is the one recovery that works on an unreadable file, and
            // the count gate must not block it behind "already empty".
            val count = runCatching { HistoryStore(this).load().size }.getOrNull()
            if (count == null) {
                MaterialAlertDialogBuilder(this).setTitle("Delete history?")
                    .setMessage("Your saved dictations could not be read. They have not been deleted. Deleting the history file will clear it.")
                    .setNegativeButton("Keep it", null).setPositiveButton("Delete history") { _, _ ->
                        runCatching { HistoryStore(this).clear() }
                            .onSuccess { message("History deleted.") }
                            .onFailure { message("Could not delete history. Try again.") }
                    }.show().emphasize(android.content.DialogInterface.BUTTON_NEGATIVE)
                return@setOnClickListener
            }
            if (count == 0) { message("History is already empty."); return@setOnClickListener }
            val what = if (count == 1) "1 dictation" else "$count dictations"
            MaterialAlertDialogBuilder(this).setTitle("Delete $what?")
                .setMessage("Saved text will be deleted from this phone. Export from History first to keep a copy.")
                .setNegativeButton("Keep them", null).setPositiveButton("Delete $what") { _, _ ->
                    runCatching { HistoryStore(this).clear() }
                        .onSuccess { message("History deleted.") }
                        .onFailure { message("Could not delete history. Try again.") }
                }.show().emphasize(android.content.DialogInterface.BUTTON_NEGATIVE)
        }
        findViewById<Button>(R.id.app_lock).setOnClickListener {
            startActivity(Intent(this, AppLockActivity::class.java))
        }
        // S-3c + M2-17: settings transfer. Consent flags and measurements
        // are never in the file (SettingsTransfer).
        findViewById<Button>(R.id.export_settings).setOnClickListener {
            // No payload is built here (R3-05): it is encoded at result
            // time in onActivityResult, from freshly read settings, so
            // recreating this activity behind the picker cannot strand
            // an empty file.
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("application/json")
                    .putExtra(Intent.EXTRA_TITLE, "${Brand.NAME}-settings.json"), SETTINGS_EXPORT)
            } catch (_: Exception) { message("No file picker is available.") }
        }
        findViewById<Button>(R.id.import_settings).setOnClickListener {
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("application/json"), SETTINGS_IMPORT)
            } catch (_: Exception) { message("No file picker is available.") }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshRetentionButton()
        findViewById<TextView>(R.id.app_lock_value)?.text =
            if (prefs.appLockEnabled) "On" else "Off"
    }

    /** SC-D3: the retention button names the current window. */
    private fun refreshRetentionButton() {
        findViewById<Button>(R.id.history_retention)?.apply {
            text = HistoryRetention.fromDays(prefs.historyRetentionDays).label
            // Value-only button text, label in the line above: the
            // description joins them for TalkBack.
            contentDescription = "${getString(R.string.history_retention_label)}: $text"
        }
    }

    private fun chooseHistoryRetention() {
        val options = HistoryRetention.entries
        val current = options.indexOf(HistoryRetention.fromDays(prefs.historyRetentionDays))
        MaterialAlertDialogBuilder(this).setTitle(R.string.history_retention_label)
            .setSingleChoiceItems(options.map { it.label }.toTypedArray(), current) { dialog, index ->
                dialog.dismiss()
                val chosen = options[index]
                // Round 5 (sweep F15): a shorter window deletes in the
                // same tap it is chosen, so when it would delete
                // anything, the count is named and confirmed BEFORE the
                // window is set — the same honesty Delete-all already
                // practises. A window that deletes nothing (longer, or
                // nothing old enough) still applies in one tap.
                val doomed = HistoryRetentionPolicy.expired(
                    HistoryStore(this).load(), chosen, System.currentTimeMillis(),
                ).size
                if (doomed > 0) {
                    val noun = if (doomed == 1) "1 dictation" else "$doomed dictations"
                    MaterialAlertDialogBuilder(this)
                        .setTitle("Delete older dictations now?")
                        .setMessage(
                            "Keeping only the last ${chosen.label} deletes $noun right away. " +
                                "This cannot be undone.",
                        )
                        .setNegativeButton("Not now", null)
                        .setPositiveButton("Delete $doomed") { _, _ -> applyRetention(chosen) }
                        .show()
                } else {
                    applyRetention(chosen)
                }
            }
            .setNegativeButton(R.string.vocabulary_cancel, null)
            .show()
    }

    /** Set the window and apply it straight away, saying the count once. */
    private fun applyRetention(chosen: HistoryRetention) {
        prefs.historyRetentionDays = chosen.days
        refreshRetentionButton()
        val deleted = runCatching {
            HistoryRetentionSweep.sweep(
                HistoryStore(this), chosen, System.currentTimeMillis(),
            ) { HistoryAudioFiles.deleteFor(filesDir, it) }
        }.getOrDefault(0)
        if (deleted > 0) {
            message(
                if (deleted == 1) "Deleted 1 old dictation." else "Deleted $deleted old dictations.",
            )
        }
    }

    @Deprecated("Framework result compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        if (requestCode == SETTINGS_EXPORT) {
            Thread {
                val ok = runCatching {
                    // Encoded now, at result time, from the current
                    // settings (R3-05): the S-3a store-load pattern, so
                    // the file holds the settings as they are, never an
                    // empty body left over from a recreated activity.
                    val payload = SettingsTransfer.encode(
                        prefs.snapshot() + BubbleControlsPrefs(this).snapshot(),
                    )
                    check(payload.isNotBlank()) { "Nothing to export" }
                    contentResolver.openOutputStream(uri, "wt")?.use {
                        it.write(payload.toByteArray(Charsets.UTF_8))
                    } ?: error("Cannot open file")
                }.isSuccess
                runOnUiThread { message(if (ok) "Settings exported." else "Could not save the file. Try again.") }
            }.start()
            return
        }
        if (requestCode != SETTINGS_IMPORT) return
        Thread {
            val result = runCatching {
                val text = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use {
                    it.readTextLimited(2_000_000)
                } ?: error("Could not open file.")
                SettingsTransfer.decode(text)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { decoded ->
                    val applied = prefs.applySnapshot(decoded.values) +
                        BubbleControlsPrefs(this).applySnapshot(decoded.values)
                    // R3-06: values the setters replaced with their own
                    // defaults were decoded but not applied as written;
                    // they are reported as not usable here, not counted.
                    val notUsable = decoded.values.size - applied
                    message(
                        when {
                            applied == 0 && notUsable == 0 && decoded.ignored == 0 ->
                                "Settings imported. Nothing changed."
                            else -> buildString {
                                append("Settings imported. $applied applied.")
                                if (notUsable == 1) append(" 1 value was not usable here.")
                                else if (notUsable > 1) append(" $notUsable values were not usable here.")
                                if (decoded.ignored == 1) append(" 1 entry was ignored.")
                                else if (decoded.ignored > 1) append(" ${decoded.ignored} entries were ignored.")
                            }
                        },
                    )
                    // Every row on this page reads Prefs: redraw with the
                    // imported values rather than patching rows one by one.
                    recreate()
                }.onFailure { message("Could not import that file. Your settings were not changed.") }
            }
        }.start()
    }

    private fun java.io.Reader.readTextLimited(limit: Int): String {
        val buffer = CharArray(4096); val output = StringBuilder()
        while (true) {
            val count = read(buffer); if (count < 0) break
            require(output.length + count <= limit) { "Choose a file smaller than 2 MB." }
            output.append(buffer, 0, count)
        }
        return output.toString()
    }

    companion object {
        private const val SETTINGS_EXPORT = 96
        private const val SETTINGS_IMPORT = 97
    }
}
