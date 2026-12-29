package com.flowdictation.android

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.RadioGroup
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.radiobutton.MaterialRadioButton
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Speech model page (Round 4, W-E — Settings IA rebuild).
 *
 * Model selection used to be a fat section inside Settings' root scroll:
 * the picker radio group, the per-model info line, the dictation
 * language (whose choices depend on the selected model), and the
 * download / import / cancel / delete actions all lived between the
 * Dictation header and the unrelated rows below it. Joel's complaint
 * was "settings within settings": a section that is really a page.
 * This activity is that page, reached from Settings' single "Speech
 * model" row, whose caption names the model in use.
 *
 * Every control here is the control that used to sit in Settings, with
 * the same view id, the same Prefs keys and the same wording; the code
 * below is the SettingsActivity model code moved, not rewritten. The
 * page's data regions cover the four states: content (the picker),
 * empty (the info line reads [R.string.no_models_bundled] when no
 * model is available), loading (the import status line is a polite
 * live region and Pause setup appears while a job runs) and error
 * (job status text plus the shared message() snackbar).
 */
class ModelSettingsActivity : FlowActivity() {
    private lateinit var prefs: Prefs
    private lateinit var repository: ModelImportRepository
    private var displayedModels: String? = null
    private val importListener: () -> Unit = { refreshModels() }
    // Downloaded models the Delete control can currently offer (see refreshModels).
    private var deletableModels: List<ModelSpec> = emptyList()
    // BUG-6: model size walks and deletes run on this executor, never on
    // the main thread (a downloaded model is hundreds of MB / thousands
    // of files). The pattern follows BubbleExclusionsActivity's loader.
    private val modelWork: ExecutorService = Executors.newSingleThreadExecutor()
    // BUG-6: true while modelWork is busy for the delete flow (a size
    // walk or the delete itself); the Delete control stays disabled
    // while it is set (see refreshModels).
    private var modelWorkRunning = false

    override fun onStart() { super.onStart(); ModelImportJob.register(importListener) }
    override fun onStop() { ModelImportJob.unregister(importListener); super.onStop() }
    override fun onDestroy() { modelWork.shutdown(); super.onDestroy() }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.activity_model_settings)
        applyInsets()
        prefs = Prefs(this)
        repository = ModelImportRepository(applicationContext)
        findViewById<Button>(R.id.back).setOnClickListener { finish() }
        findViewById<Button>(R.id.model_info).setOnClickListener {
            showExplanation(getString(R.string.model_label), getString(R.string.model_import_help))
        }
        findViewById<Button>(R.id.language_pick).setOnClickListener { chooseLanguage() }
        findViewById<Button>(R.id.model_download).setOnClickListener { chooseDownload() }
        findViewById<Button>(R.id.import_model).setOnClickListener { chooseImport() }
        findViewById<Button>(R.id.model_cancel).setOnClickListener { ModelImportJob.cancel() }
        findViewById<Button>(R.id.model_delete).setOnClickListener { chooseDeleteModel() }
        refreshModels()
    }

    /** Delete a downloaded model: pick from the deletable copies, then confirm with the size. */
    private fun chooseDeleteModel() {
        if (!readyForModelWork()) return
        val deletable = deletableModels
        if (deletable.isEmpty()) { message("No downloaded models to delete."); return }
        // BUG-6: the size labels walk each downloaded tree, so they are
        // computed on modelWork; the Delete control stays disabled
        // while the walk runs and the picker is shown on the main thread.
        modelWorkRunning = true
        findViewById<Button>(R.id.model_delete).isEnabled = false
        modelWork.execute {
            val labels = deletable.map {
                "${it.displayName} — ${repository.downloadedBytes(it) / 1_000_000} MB"
            }
            runOnUiThread {
                modelWorkRunning = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                findViewById<Button>(R.id.model_delete).isEnabled = true
                MaterialAlertDialogBuilder(this).setTitle(R.string.model_delete)
                    .setItems(labels.toTypedArray()) { _, index -> confirmDeleteModel(deletable[index]) }
                    .setNegativeButton("Cancel", null).show()
            }
        }
    }

    /** Same confirm pattern as Delete all history: what goes is named, the safe choice is filled. */
    private fun confirmDeleteModel(spec: ModelSpec) {
        // BUG-6: the size in the message walks the downloaded tree, so
        // the details are built on modelWork and the dialog is shown
        // back on the main thread; wording is unchanged.
        modelWorkRunning = true
        findViewById<Button>(R.id.model_delete).isEnabled = false
        modelWork.execute {
            val details = buildString {
                append("Frees about ${repository.downloadedBytes(spec) / 1_000_000} MB on this phone.")
                if (repository.isBundled(spec)) {
                    append("\n\nThe copy built into the app stays, so this model remains available.")
                }
                if (prefs.modelId == spec.id && !repository.isBundled(spec)) {
                    // G7: name the model that takes over — the same
                    // first-available-in-catalog-order choice the page
                    // itself makes when the current model goes away
                    // (see refreshModels) — instead of "another model".
                    val fallback = ModelCatalog.models.firstOrNull { other ->
                        other.id != spec.id && repository.isAvailable(other)
                    }
                    if (fallback != null) {
                        append("\n\nThis is the model in use. ${fallback.displayName} " +
                            "will be used instead.")
                    } else {
                        append("\n\nThis is the model in use, and no other model is " +
                            "installed \u2014 dictation will pause until you download one.")
                    }
                }
            }
            runOnUiThread {
                modelWorkRunning = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                findViewById<Button>(R.id.model_delete).isEnabled = true
                MaterialAlertDialogBuilder(this).setTitle("Delete ${spec.displayName}?")
                    .setMessage(details)
                    .setNegativeButton("Keep it", null)
                    .setPositiveButton("Delete model") { _, _ -> deleteDownloadedModel(spec) }
                    .show().emphasize(android.content.DialogInterface.BUTTON_NEGATIVE)
            }
        }
    }

    /**
     * BUG-6: the delete itself. [ModelImportRepository.deleteDownloaded]
     * recursively deletes the whole downloaded tree, so it runs on
     * [modelWork] with the Delete control disabled; the result message
     * and [refreshModels] are posted back to the main thread.
     */
    private fun deleteDownloadedModel(spec: ModelSpec) {
        modelWorkRunning = true
        findViewById<Button>(R.id.model_delete).isEnabled = false
        modelWork.execute {
            val deleted = repository.deleteDownloaded(spec)
            runOnUiThread {
                modelWorkRunning = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (deleted) message("Model deleted.")
                else message("Could not delete the model. Try again.")
                refreshModels()
            }
        }
    }

    /**
     * I-086: the language button names the current selection by its display
     * name for the active model. "Auto" is offered only when that model can
     * detect a language; every current model is English-only, so the choice
     * is "English" and the help line under the dialog says why.
     */
    private fun refreshLanguageButton() {
        val spec = ModelCatalog.spec(prefs.modelId) ?: ModelCatalog.models.first()
        findViewById<Button>(R.id.language_pick)?.apply {
            text = LanguagePolicy.displayName(LanguagePolicy.resolve(prefs.languageForModel(spec.id), spec))
            // The button's text is the value alone; its label is a
            // separate line above. The description joins them, so
            // TalkBack names what the value belongs to.
            contentDescription = "${getString(R.string.language_label)}: $text"
        }
        // G6: the reason Auto is (or is not) among the choices lives
        // under the row itself, not only inside the chooser dialog.
        findViewById<TextView>(R.id.language_note)?.text =
            if (LanguagePolicy.optionsFor(spec).contains(LanguagePolicy.AUTO)) {
                "This model can detect the language, so Auto is available."
            } else {
                "${spec.displayName} is English-only, so dictation is in English."
            }
    }

    private fun chooseLanguage() {
        val spec = ModelCatalog.spec(prefs.modelId) ?: ModelCatalog.models.first()
        val options = LanguagePolicy.optionsFor(spec)
        val current = options.indexOf(LanguagePolicy.resolve(prefs.languageForModel(spec.id), spec)).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this).setTitle(R.string.language_label)
            .setSingleChoiceItems(options.map { LanguagePolicy.displayName(it) }.toTypedArray(), current) { dialog, index ->
                prefs.setLanguageForModel(spec.id, options[index])
                refreshLanguageButton()
                dialog.dismiss()
            }
            .setMessage(R.string.language_auto_help)
            .setNegativeButton(R.string.vocabulary_cancel, null)
            .show()
    }

    private fun refreshModels() {
        refreshLanguageButton()
        val group = findViewById<RadioGroup>(R.id.rg_models)
        val info = findViewById<TextView>(R.id.tv_model_info)
        val available = ModelCatalog.models.associate { it.id to repository.isAvailable(it) }
        // M2-02: kept partial downloads are part of what the picker shows,
        // so their sizes join the redraw stamp.
        val partials = ModelCatalog.models.associate { it.id to ModelImportJob.partialBytes(repository, it) }
        // D3/D11: the job's phase (and its stall verdict) is part of the
        // redraw stamp — a phase change alone must rebuild the rows, or
        // the active row keeps its pre-phase label while the job moves on.
        val stamp = available.toString() + partials.toString() + ModelImportJob.isRunning +
            ModelImportJob.phase + ModelImportJob.activeModelId + prefs.modelId
        if (displayedModels != stamp) {
            displayedModels = stamp
            group.setOnCheckedChangeListener(null)
            group.removeAllViews()
            ModelCatalog.models.forEach { spec ->
                group.addView(MaterialRadioButton(this).apply {
                    // D3: while the job works on THIS model, its row
                    // renders the job's actual phase (the F-05 fix);
                    // every other row uses the standing label mapping.
                    text = ModelImportPresentation.rowLabel(
                        spec,
                        installed = available[spec.id] == true,
                        partialBytes = partials[spec.id] ?: 0L,
                        activePhase = if (ModelImportJob.isRunning && spec.id == ModelImportJob.activeModelId) {
                            ModelImportJob.phase
                        } else {
                            ModelImportPresentation.Phase.IDLE
                        },
                        progressPercent = ModelImportJob.progressPercent,
                    )
                    tag = spec.id
                    id = View.generateViewId()
                    isEnabled = available[spec.id] == true && !ModelImportJob.isRunning
                    minHeight = (56 * resources.displayMetrics.density).toInt()
                })
            }
            fun showModel(modelId: String) {
                ModelCatalog.spec(modelId)?.let {
                    info.text = it.blurb + "\n" + ModelCatalog.languageLabel(it) + " · " + it.license + " license · about " + it.approxSizeMb + " MB on this phone."
                }
            }
            val current = prefs.modelId.takeIf { available[it] == true }
                ?: available.entries.firstOrNull { it.value }?.key
            if (current != null) {
                prefs.modelId = current
                (0 until group.childCount).map { group.getChildAt(it) as MaterialRadioButton }
                    .firstOrNull { it.tag == current }?.isChecked = true
                showModel(current)
            } else info.text = getString(R.string.no_models_bundled)
            group.setOnCheckedChangeListener { _, checkedId ->
                val button = group.findViewById<MaterialRadioButton>(checkedId) ?: return@setOnCheckedChangeListener
                if (button.isEnabled) { prefs.modelId = button.tag as String; showModel(prefs.modelId) }
            }
        }
        findViewById<Button>(R.id.model_download).isEnabled = !ModelImportJob.isRunning
        findViewById<Button>(R.id.import_model).isEnabled = !ModelImportJob.isRunning
        findViewById<Button>(R.id.model_cancel).visibility = if (ModelImportJob.isRunning) View.VISIBLE else View.GONE
        deletableModels = ModelDeletionPolicy.deletable(
            ModelCatalog.models, repository.downloadedIds(), ModelImportJob.isRunning)
        findViewById<Button>(R.id.model_delete).visibility =
            if (deletableModels.isEmpty()) View.GONE else View.VISIBLE
        // BUG-6: a refresh landing while a size walk or delete runs on
        // modelWork must not re-enable the Delete control early.
        findViewById<Button>(R.id.model_delete).isEnabled = !modelWorkRunning
        val status = findViewById<TextView>(R.id.model_import_status)
        // D11: while the download is stalled the status line says so
        // too — the raw job status would keep reading "Downloading · n%"
        // over a connection that has delivered nothing for 30 s.
        val statusText = if (ModelImportJob.isRunning && ModelImportJob.downloadStalled) {
            "Download stalled — no data for 30 seconds. The downloaded part is kept; " +
                "the download resumes from it when the connection returns or you tap Download again."
        } else {
            ModelImportJob.status
        }
        if (status.text.toString() != statusText) status.text = statusText
        // G5: a running job gets a bar, not only a sentence — the same
        // determinate treatment the main screen gives the download.
        findViewById<com.google.android.material.progressindicator.LinearProgressIndicator>(
            R.id.model_import_progress)?.apply {
            visibility = if (ModelImportJob.isRunning) View.VISIBLE else View.GONE
            if (ModelImportJob.isRunning) {
                val percent = ModelImportJob.progressPercent
                if (percent >= 0) {
                    isIndeterminate = false
                    setProgressCompat(percent, true)
                } else {
                    isIndeterminate = true
                }
            }
        }
    }

    private fun chooseDownload() {
        if (!readyForModelWork()) return
        val missing = ModelCatalog.models.filter { !repository.isAvailable(it) }
        if (missing.isEmpty()) { message("All supported models are already installed."); return }
        MaterialAlertDialogBuilder(this).setTitle("Download a speech model")
            .setItems(missing.map { it.displayName }.toTypedArray()) { _, index ->
                val spec = missing[index]
                MaterialAlertDialogBuilder(this).setTitle(spec.displayName)
                    .setMessage(ModelCatalog.downloadConfirmationMessage(spec))
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Download") { _, _ -> ModelImportJob.download(this, spec) }.show()
            }.setNegativeButton("Cancel", null).show()
    }

    private fun readyForModelWork(): Boolean {
        if (DictationEvents.state != DictState.IDLE) {
            message("Finish or discard the recording before adding a model.")
            return false
        }
        return !ModelImportJob.isRunning
    }

    @Suppress("DEPRECATION")
    private fun chooseImport() {
        if (!readyForModelWork()) return
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), IMPORT_MODEL)
        } catch (_: Exception) { message("No file picker is available on this phone.") }
    }

    @Deprecated("Framework result compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == IMPORT_MODEL && resultCode == Activity.RESULT_OK) {
            data?.data?.let { ModelImportJob.start(this, it) }
        }
    }

    companion object {
        private const val IMPORT_MODEL = 91
    }
}
