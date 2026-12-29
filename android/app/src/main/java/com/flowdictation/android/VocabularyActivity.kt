package com.flowdictation.android

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial

class VocabularyActivity : FlowActivity() {
    private lateinit var rows: LinearLayout
    /** H12: the list's size, so an import's effect is visible at a glance. */
    private lateinit var countLine: TextView
    private val store by lazy { VocabularyStore(this) }
    private val snippetStore by lazy { SnippetStore(this) }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // WS3 (P-2): 20 dp page padding, like every other screen
            // (was 16 dp, the only page off the gutter).
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        addBandHeader(root, getString(R.string.vocabulary_title)) { finish() }
        // C-51 behind a ⓘ beside the title (WS12b, R-2A): the band-header
        // pattern the other code-built pages use; the text is verbatim.
        (root.getChildAt(0) as? LinearLayout)?.addView(
            explanationButton(getString(R.string.vocabulary_title), getString(R.string.vocabulary_help)),
            LinearLayout.LayoutParams(
                (48 * resources.displayMetrics.density).toInt(),
                (48 * resources.displayMetrics.density).toInt(),
            ),
        )
        fun button(title: String, action: () -> Unit) { root.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply { text = title; setOnClickListener { action() } }) }
        button(getString(R.string.vocabulary_add_phrase)) { edit(null) }
        button(getString(R.string.vocabulary_bulk_add)) { bulkAdd() }
        countLine = TextView(this).apply {
            setTextAppearance(R.style.Wren_Meta)
            visibility = android.view.View.GONE
        }
        root.addView(countLine)
        rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(rows)
        // M2-16: the transfer actions move below the list content (the
        // words) under an "Import and export" group label. Nothing is
        // removed, renamed, or re-wired — only the order. (WS12b, R-2A:
        // snippets are their own page now — SnippetsActivity.)
        root.addView(TextView(this).apply {
            text = getString(R.string.vocabulary_import_export)
            setTextAppearance(R.style.Wren_GroupHeader)
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = (24 * resources.displayMetrics.density).toInt() })
        // GAP-7b: one caption under the group header naming which door
        // takes which file, worded from the formats the two importers
        // actually accept: the Wispr door parses the JSON transfer file
        // from the desktop export helper (WisprDictionaryPortableImport),
        // and the file door parses the plain-text line format
        // VocabularyText.parse reads — the format Export writes.
        root.addView(TextView(this).apply {
            text = getString(R.string.vocabulary_import_doors)
            setTextAppearance(R.style.Wren_Meta)
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = (8 * resources.displayMetrics.density).toInt() })
        button(getString(R.string.wispr_import_button)) { startActivity(Intent(this, WisprDictionaryImportActivity::class.java)) }
        button(getString(R.string.vocabulary_import)) { importFile() }
        button(getString(R.string.vocabulary_export)) { runCatching { exportText(VocabularyText.format(store.load()), "${Brand.NAME}-vocabulary.txt") }.onFailure { message(getString(R.string.vocabulary_read_error)) } }
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        }); applyInsets(); reload()
    }

    override fun onResume() { super.onResume(); if (::rows.isInitialized) reload() }
    private fun reload() {
        rows.removeAllViews()
        runCatching { store.load() }.onSuccess { entries ->
            if (::countLine.isInitialized) {
                countLine.visibility = if (entries.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
                if (entries.isNotEmpty()) {
                    countLine.text = if (entries.size == 1) "1 word" else "${entries.size} words"
                }
            }
            // WS3 (P-1): the empty line takes Wren.Meta, like the
            // equivalent help/empty lines on every other screen (was a
            // bare TextView in the theme-default BodyInk).
            if (entries.isEmpty()) rows.addView(TextView(this).apply {
                setTextAppearance(R.style.Wren_Meta)
                text = getString(R.string.vocabulary_empty)
            })
            entries.forEach { entry -> rows.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = entry.term + if (entry.aliases.isEmpty()) "" else "\n" + getString(R.string.vocabulary_heard_as, entry.aliases.joinToString(", "))
                contentDescription = getString(R.string.vocabulary_edit_label, entry.term)
                setOnClickListener { edit(entry) }
            }) }
        }.onFailure {
            // The error state lives in the list region, like the empty
            // state above: a snackbar alone left a blank page that read
            // as an empty vocabulary. The copy names the problem and
            // the recovery (the read-error string plus the restart).
            rows.addView(TextView(this).apply {
                setTextAppearance(R.style.Wren_Meta)
                text = getString(R.string.vocabulary_read_error) + " Restart Pellin and try again."
            })
        }
    }
    private fun edit(entry: VocabularyEntry?) {
        val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((24 * resources.displayMetrics.density).toInt(), 0, (24 * resources.displayMetrics.density).toInt(), 0) }
        val term = EditText(this).apply { hint = getString(R.string.vocabulary_term); setText(entry?.term.orEmpty()) }
        val aliases = EditText(this).apply { hint = getString(R.string.vocabulary_aliases); setText(entry?.aliases?.joinToString(", ").orEmpty()) }
        fun labeled(field: EditText, label: Int) {
            field.id = android.view.View.generateViewId()
            // WS3 (P-1): dialog field labels take Wren.Row, the row-label
            // appearance (was a bare TextView in BodyInk).
            form.addView(TextView(this).apply {
                setTextAppearance(R.style.Wren_Row)
                text = getString(label); labelFor = field.id
            })
            form.addView(field)
        }
        labeled(term, R.string.vocabulary_term); labeled(aliases, R.string.vocabulary_aliases)
        // I-087: this rule's own matching toggles. A new rule starts at
        // today's behaviour; an edited rule keeps the values it was saved
        // with. Neither toggle touches any other rule.
        val preserveCase = SwitchMaterial(this).apply {
            text = getString(R.string.vocabulary_preserve_case)
            isChecked = entry?.preserveCase ?: true
        }
        val stripPunctuation = SwitchMaterial(this).apply {
            text = getString(R.string.vocabulary_strip_punctuation)
            isChecked = entry?.stripTrailingPunctuation ?: true
        }
        form.addView(preserveCase); form.addView(stripPunctuation)
        val builder = MaterialAlertDialogBuilder(this).setTitle(if (entry == null) getString(R.string.vocabulary_add_title) else getString(R.string.vocabulary_edit_title))
            .setView(form).setNegativeButton(getString(R.string.vocabulary_cancel), null).setPositiveButton(getString(R.string.vocabulary_save), null)
        if (entry != null) builder.setNeutralButton(getString(R.string.vocabulary_delete)) { _, _ ->
            MaterialAlertDialogBuilder(this).setTitle(getString(R.string.vocabulary_delete_title, entry.term)).setMessage(getString(R.string.vocabulary_delete_message)).setNegativeButton(getString(R.string.vocabulary_keep), null)
                .setPositiveButton(getString(R.string.vocabulary_delete)) { _, _ -> runCatching { store.delete(entry.term) }.onSuccess { reload() }.onFailure { message(getString(R.string.vocabulary_delete_error)) } }
                .show().emphasize(android.content.DialogInterface.BUTTON_NEGATIVE)
        }
        val dialog = builder.create()
        dialog.setOnShowListener { dialog.getButton(-1).setOnClickListener {
            runCatching {
                // I-070: no Boost field in the form. An edited entry keeps
                // its stored boost; a new entry gets the store default.
                val parsed = VocabularyText.parse("${term.text} | ${aliases.text}").single()
                    .copy(boost = entry?.boost ?: 1.5,
                        preserveCase = preserveCase.isChecked,
                        stripTrailingPunctuation = stripPunctuation.isChecked)
                // One namespace with snippets (S-4): a word or spelling
                // may not also be a snippet trigger.
                val snippetTriggers = runCatching { snippetStore.load().map { it.trigger } }.getOrDefault(emptyList())
                (listOf(parsed.term) + parsed.aliases).forEach { spelling ->
                    require(snippetTriggers.none { it.equals(spelling, true) }) {
                        "The phrase '$spelling' is already used by a snippet."
                    }
                }
                store.upsert(parsed, entry?.term ?: parsed.term)
            }.onSuccess { dialog.dismiss(); reload() }.onFailure { term.error = it.message ?: getString(R.string.vocabulary_save_error) }
        } }
        dialog.show()
    }
    /**
     * SC-D6: bulk-add — paste a list, one word or phrase per line, or read
     * the same list from a text file. Duplicates (already in the vocabulary,
     * or repeated in the list) are counted in the result message, never
     * silently dropped; the single-add flow above is unchanged.
     */
    private fun bulkAdd() {
        val input = EditText(this).apply {
            hint = getString(R.string.vocabulary_bulk_hint)
            minLines = 5
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((24 * resources.displayMetrics.density).toInt(), 0, (24 * resources.displayMetrics.density).toInt(), 0) }
        form.addView(input)
        MaterialAlertDialogBuilder(this).setTitle(getString(R.string.vocabulary_bulk_title))
            .setView(form)
            .setNegativeButton(getString(R.string.vocabulary_cancel), null)
            .setNeutralButton(getString(R.string.vocabulary_bulk_from_file)) { _, _ -> importBulkFile() }
            .setPositiveButton(getString(R.string.vocabulary_add)) { _, _ -> applyBulk(input.text.toString()) }
            .show()
    }

    private fun applyBulk(text: String) {
        runCatching {
            val current = store.load()
            val plan = VocabularyBulkAdd.plan(current, text)
            if (plan.added.isNotEmpty()) store.save(current + plan.added)
            plan
        }.onSuccess { plan ->
            reload()
            message(buildString {
                append(
                    when (plan.added.size) {
                        0 -> "No new words added."
                        1 -> "Added 1 word."
                        else -> "Added ${plan.added.size} words."
                    },
                )
                if (plan.duplicateCount == 1) append(" 1 was already in your vocabulary.")
                else if (plan.duplicateCount > 1) append(" ${plan.duplicateCount} were already in your vocabulary.")
                if (plan.invalidCount == 1) append(" 1 line could not be used — use a word or short phrase without commas.")
                else if (plan.invalidCount > 1) append(" ${plan.invalidCount} lines could not be used — use words or short phrases without commas.")
            })
        }.onFailure { message(it.message ?: getString(R.string.vocabulary_import_error)) }
    }

    @Suppress("DEPRECATION")
    private fun importBulkFile() {
        try { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("text/plain"), BULK_IMPORT) }
        catch (_: Exception) { message(getString(R.string.vocabulary_picker_error)) }
    }

    @Suppress("DEPRECATION")
    private fun importFile() {
        try { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("text/plain"), IMPORT) }
        catch (_: Exception) { message(getString(R.string.vocabulary_picker_error)) }
    }
    @Deprecated("Framework result compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == BULK_IMPORT) {
            if (resultCode != Activity.RESULT_OK) return
            val uri = data?.data ?: return
            Thread {
                val result = runCatching { contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use {
                    it.readTextLimited(2_000_000)
                } ?: error(getString(R.string.vocabulary_open_error)) }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    result.onSuccess { applyBulk(it) }
                        .onFailure { message(it.message ?: getString(R.string.vocabulary_import_error)) }
                }
            }.start()
            return
        }
        if (requestCode != IMPORT || resultCode != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        Thread {
            val result = runCatching { contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use {
                val text = it.readTextLimited(2_000_000)
                VocabularyText.parse(text)
            } ?: error(getString(R.string.vocabulary_open_error)) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { incoming ->
                MaterialAlertDialogBuilder(this).setTitle(
                    if (ImportCountText.entriesForm(incoming.size) == ImportCountText.Form.ONE_WORD) {
                        getString(R.string.vocabulary_import_title_one)
                    } else {
                        getString(R.string.vocabulary_import_title, incoming.size)
                    },
                )
                    .setMessage(getString(R.string.vocabulary_import_help))
                    .setNegativeButton(getString(R.string.vocabulary_cancel), null).setPositiveButton(getString(R.string.vocabulary_import_confirm)) { _, _ ->
                        runCatching {
                            val terms = incoming.map { it.term.lowercase(java.util.Locale.ROOT) }.toSet()
                            store.save(store.load().filterNot { it.term.lowercase(java.util.Locale.ROOT) in terms } + incoming)
                        }.onSuccess { reload(); message(getString(R.string.vocabulary_imported)) }.onFailure { message(it.message ?: getString(R.string.vocabulary_import_error)) }
                    }.show()
            }.onFailure { message(it.message ?: getString(R.string.vocabulary_import_error)) } }
        }.start()
    }
    private fun java.io.Reader.readTextLimited(limit: Int): String {
        val buffer = CharArray(4096); val output = StringBuilder()
        while (true) { val count = read(buffer); if (count < 0) break; require(output.length + count <= limit) { getString(R.string.vocabulary_size_error) }; output.append(buffer, 0, count) }
        return output.toString()
    }
    companion object { private const val IMPORT = 91; private const val BULK_IMPORT = 92 }
}
