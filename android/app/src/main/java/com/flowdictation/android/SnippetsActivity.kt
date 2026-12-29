package com.flowdictation.android

import android.os.Bundle
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.button.MaterialButton

/**
 * Settings > Dictation > Snippets (WS12b, R-2A): the snippets list and
 * add/edit UI, lifted whole from VocabularyActivity, where the section sat
 * under the word list with no named door in Settings. Same dialogs, same
 * validation. A snippet phrase and a vocabulary spelling share one
 * namespace: a phrase cannot be both, checked on both sides when saving
 * (the word side checks in VocabularyActivity's editor, reading
 * SnippetStore the same way).
 */
class SnippetsActivity : FlowActivity() {
    private lateinit var snippetRows: LinearLayout
    /** H12: the list's size, matching the Vocabulary page's count line. */
    private lateinit var snippetCountLine: TextView
    private val store by lazy { VocabularyStore(this) }
    private val snippetStore by lazy { SnippetStore(this) }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // WS3 (P-2, root extension): 20 dp page padding, matching
            // VocabularyActivity and every other screen (was 16 dp).
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        addBandHeader(root, getString(R.string.snippets_title)) { finish() }
        // C-52 + C-53 merged into ONE ⓘ beside the band header (WS12b,
        // R-2A): the basic rule first, the precedence rule second, both
        // texts verbatim, joined by a blank line (the WS12a merge pattern).
        (root.getChildAt(0) as? LinearLayout)?.addView(
            explanationButton(
                getString(R.string.snippets_title),
                getString(R.string.snippets_help) + "\n\n" + getString(R.string.snippets_info),
            ),
            LinearLayout.LayoutParams(
                (48 * resources.displayMetrics.density).toInt(),
                (48 * resources.displayMetrics.density).toInt(),
            ),
        )
        fun button(title: String, action: () -> Unit) { root.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply { text = title; setOnClickListener { action() } }) }
        button(getString(R.string.snippets_add)) { editSnippet(null) }
        snippetCountLine = TextView(this).apply {
            setTextAppearance(R.style.Wren_Meta)
            visibility = android.view.View.GONE
        }
        root.addView(snippetCountLine)
        snippetRows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(snippetRows)
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        }); applyInsets(); reloadSnippets()
    }

    override fun onResume() { super.onResume(); if (::snippetRows.isInitialized) reloadSnippets() }

    private fun reloadSnippets() {
        if (!::snippetRows.isInitialized) return
        snippetRows.removeAllViews()
        runCatching { snippetStore.load() }.onSuccess { entries ->
            if (::snippetCountLine.isInitialized) {
                snippetCountLine.visibility =
                    if (entries.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
                if (entries.isNotEmpty()) {
                    snippetCountLine.text =
                        if (entries.size == 1) "1 snippet" else "${entries.size} snippets"
                }
            }
            // WS3 (P-1) parity with VocabularyActivity: the empty line
            // takes Wren.Meta, like the equivalent help/empty lines on
            // every other screen (was a bare TextView in BodyInk).
            if (entries.isEmpty()) snippetRows.addView(TextView(this).apply {
                setTextAppearance(R.style.Wren_Meta)
                text = getString(R.string.snippets_empty)
            })
            entries.forEach { entry -> snippetRows.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = entry.trigger + "\n" + entry.expansion
                // R3-13: an expansion can be 1,000 characters; cap the
                // row the way sibling long-text rows are capped
                // (BubbleExclusionsActivity's row labels): at most the
                // trigger line plus one expansion line, ellipsized at
                // the end. The full text is one tap away in the editor.
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                contentDescription = getString(R.string.snippets_edit_label, entry.trigger)
                setOnClickListener { editSnippet(entry) }
            }) }
        }.onFailure {
            // Same error-state rule as VocabularyActivity: the failure
            // stays in the list region with its recovery, instead of a
            // snackbar over a blank page that read as no snippets.
            snippetRows.addView(TextView(this).apply {
                setTextAppearance(R.style.Wren_Meta)
                text = getString(R.string.snippets_read_error) + " Restart Pellin and try again."
            })
        }
    }

    private fun editSnippet(entry: SnippetEntry?) {
        val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((24 * resources.displayMetrics.density).toInt(), 0, (24 * resources.displayMetrics.density).toInt(), 0) }
        val trigger = EditText(this).apply { hint = getString(R.string.snippets_when_i_say); setText(entry?.trigger.orEmpty()) }
        val expansion = EditText(this).apply {
            hint = getString(R.string.snippets_insert)
            setText(entry?.expansion.orEmpty())
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
        }
        fun labeled(field: EditText, label: Int) {
            field.id = android.view.View.generateViewId()
            // WS3 (P-1) parity with VocabularyActivity: dialog field
            // labels take Wren.Row, the row-label appearance (was a
            // bare TextView in BodyInk).
            form.addView(TextView(this).apply {
                setTextAppearance(R.style.Wren_Row)
                text = getString(label); labelFor = field.id
            })
            form.addView(field)
        }
        labeled(trigger, R.string.snippets_when_i_say); labeled(expansion, R.string.snippets_insert)
        val builder = MaterialAlertDialogBuilder(this).setTitle(if (entry == null) getString(R.string.snippets_add_title) else getString(R.string.snippets_edit_title))
            .setView(form).setNegativeButton(getString(R.string.vocabulary_cancel), null).setPositiveButton(getString(R.string.vocabulary_save), null)
        if (entry != null) builder.setNeutralButton(getString(R.string.vocabulary_delete)) { _, _ ->
            MaterialAlertDialogBuilder(this).setTitle(getString(R.string.snippets_delete_title, entry.trigger)).setMessage(getString(R.string.snippets_delete_message)).setNegativeButton(getString(R.string.vocabulary_keep), null)
                .setPositiveButton(getString(R.string.vocabulary_delete)) { _, _ -> runCatching { snippetStore.delete(entry.trigger) }.onSuccess { reloadSnippets() }.onFailure { message(getString(R.string.snippets_delete_error)) } } // COPY-8: delete failure, not the read error
                .show().emphasize(android.content.DialogInterface.BUTTON_NEGATIVE)
        }
        val dialog = builder.create()
        dialog.setOnShowListener { dialog.getButton(-1).setOnClickListener {
            // R3-14: each field is validated on its own first, and its
            // error is shown on that field — an expansion error no
            // longer lands on the trigger field, and a trigger error
            // no longer hides an expansion error behind it.
            val errors = SnippetText.fieldErrors(trigger.text.toString(), expansion.text.toString())
            trigger.error = errors.trigger
            expansion.error = errors.expansion
            if (errors.trigger != null || errors.expansion != null) return@setOnClickListener
            runCatching {
                val parsed = SnippetText.normalize(SnippetEntry(trigger.text.toString(), expansion.text.toString()))
                // One namespace with vocabulary: the trigger may not be
                // a word or a heard-as spelling either.
                val reserved = store.load().flatMap { listOf(it.term) + it.aliases }
                val others = snippetStore.load().filterNot { it.trigger.equals(entry?.trigger, true) }
                SnippetText.validate(others + parsed, reserved)
                snippetStore.upsert(parsed, entry?.trigger ?: parsed.trigger)
            }.onSuccess { dialog.dismiss(); reloadSnippets() }.onFailure { trigger.error = it.message ?: getString(R.string.vocabulary_save_error) }
        } }
        dialog.show()
    }
}
