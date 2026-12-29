package com.flowdictation.android

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.DateFormat
import java.util.Date

class HistoryActivity : FlowActivity() {
    private lateinit var store: HistoryStore
    private lateinit var query: EditText
    private lateinit var list: ListView
    /** D8: the at-cap footer under the rows; added before the adapter. */
    private lateinit var capFooter: TextView
    private val adapter = Entries()
    private var all: List<HistoryEntry> = emptyList()
    /** True when the last load() threw: the history file could not be read (M2-09). */
    private var loadFailed = false
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.activity_history)
        applyInsets()
        store = HistoryStore(this)
        query = findViewById(R.id.search_history)
        list = findViewById(R.id.list_history)
        capFooter = TextView(this).apply {
            setTextAppearance(R.style.Wren_Meta)
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(0, pad, 0, pad)
            text = "Keeping the newest ${HistoryStore.MAX_ENTRIES} \u2014 older dictations " +
                "are removed as new ones arrive."
            visibility = View.GONE
        }
        list.addFooterView(capFooter)
        list.adapter = adapter
        list.emptyView = findViewById(R.id.empty_history)
        findViewById<Button>(R.id.back).setOnClickListener { finish() }
        // WS12a (C-48): the gesture help now lives behind this (i) beside
        // the band header; its text is history_meta, verbatim.
        findViewById<Button>(R.id.history_info).setOnClickListener {
            showExplanation(getString(R.string.history), getString(R.string.history_meta))
        }
        query.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun afterTextChanged(s: Editable?) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { filter() }
        })
        list.setOnItemClickListener { _, _, position, _ -> openEntry(adapter.items[position]) }
        // Touch and hold a row to copy it (design/2.0.1/DESIGN.md §9).
        list.setOnItemLongClickListener { _, _, position, _ ->
            // COPY-2: a failed copy says so, like the bubble's copy path;
            // silence would read as success.
            if (TextOutput.copy(this, adapter.items[position].text)) message("Copied. Paste into your app within a minute \u2014 the copy then clears.")
            else message("Could not copy the text. Try again.")
            true
        }
        findViewById<Button>(R.id.export_history).setOnClickListener {
            exportText(HistoryText.format(all), ExportConvention.containerFileName(Brand.NAME, ExportConvention.Surface.HISTORY_TEXT))
        }
        // D2: the title row carries an icon-only twin of the same
        // export, so the header fits at large font scales.
        findViewById<Button>(R.id.export_history_icon).setOnClickListener {
            exportText(HistoryText.format(all), ExportConvention.containerFileName(Brand.NAME, ExportConvention.Surface.HISTORY_TEXT))
        }
        // S-3a: the reading-copy export above cannot be loaded back. This
        // second export writes the store's own JSON, which Import reads.
        // R3-15: the labels carry that distinction, so the pair cannot be
        // confused — "Export all as text" is the reading copy, and this
        // button is "Export file for import". Neither export is removed
        // and neither button's behaviour changed; only the words did.
        findViewById<Button>(R.id.export_history_file).setOnClickListener {
            if (all.isEmpty()) { message(ExportConvention.emptyMessage(ExportConvention.Surface.HISTORY_TEXT)); return@setOnClickListener }
            // No payload is built here (R3-05): it is built at result
            // time in onActivityResult, from a fresh store load, so
            // recreating this activity behind the picker cannot strand
            // an empty file.
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("application/json")
                    .putExtra(Intent.EXTRA_TITLE, "${Brand.NAME}-history.json"), EXPORT_FILE)
            } catch (_: Exception) { message("No file picker is available.") }
        }
        // SEED-7: Insights counts the history on this phone; its own
        // page says so when history is off or there is nothing yet.
        findViewById<Button>(R.id.insights_history).setOnClickListener {
            startActivity(Intent(this, InsightsActivity::class.java))
        }
        findViewById<Button>(R.id.import_history).setOnClickListener {
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("application/json"), IMPORT_FILE)
            } catch (_: Exception) { message("No file picker is available.") }
        }
    }
    override fun onResume() { super.onResume(); reload() }
    /** A damaged history file fails visibly in the store; the page shows empty rather than crashing. */
    private fun loadSafely(): List<HistoryEntry> {
        val result = runCatching { store.load() }
        // M2-09: remember the failure — an unreadable history is not an
        // empty one, and the empty view must say so (see filter()).
        loadFailed = result.isFailure
        return result.getOrDefault(emptyList())
    }
    private fun reload() {
        all = loadSafely()
        findViewById<Button>(R.id.export_history).isEnabled = all.isNotEmpty()
        findViewById<Button>(R.id.export_history_icon).isEnabled = all.isNotEmpty()
        findViewById<Button>(R.id.export_history_file).isEnabled = all.isNotEmpty()
        filter()
    }

    @Deprecated("Framework result compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        if (requestCode == EXPORT_FILE) {
            Thread {
                // Built now, at result time, from a fresh store load
                // (R3-05, the S-3a pattern): the file holds the history
                // as it is now. If there is genuinely nothing to export
                // the stream is never opened, so no empty file is
                // written — and a good earlier export is not clobbered.
                val fresh = runCatching { store.load() }.getOrNull()
                if (fresh.isNullOrEmpty()) {
                    runOnUiThread {
                        message(
                            if (fresh == null) ExportConvention.exportFailureMessage(ExportConvention.Surface.HISTORY_TEXT)
                            else "There is no history to export yet.",
                        )
                    }
                } else {
                    val ok = runCatching {
                        contentResolver.openOutputStream(uri, "wt")?.use {
                            it.write(HistoryJson.format(fresh).toByteArray(Charsets.UTF_8))
                        } ?: error("Cannot open file")
                    }.isSuccess
                    runOnUiThread { message(if (ok) "History file exported." else ExportConvention.exportFailureMessage(ExportConvention.Surface.HISTORY_TEXT)) }
                }
            }.start()
            return
        }
        if (requestCode != IMPORT_FILE) return
        Thread {
            // Parse first, merge second: any parse failure refuses the
            // import and the stored history is never touched.
            val result = runCatching {
                val text = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use {
                    it.readTextLimited(2_000_000)
                } ?: error("Could not open file.")
                store.importEntries(HistoryJson.parse(text))
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { merged ->
                    reload()
                    message(buildString {
                        append(
                            when (merged.imported) {
                                0 -> "No dictations imported."
                                1 -> "Imported 1 dictation."
                                else -> "Imported ${merged.imported} dictations."
                            },
                        )
                        if (merged.skippedByCap == 1) append(" 1 did not fit in the 200-entry limit and was skipped.")
                        else if (merged.skippedByCap > 1) append(" ${merged.skippedByCap} did not fit in the 200-entry limit and were skipped.")
                    })
                }.onFailure { message("Could not import that file. Your history was not changed.") }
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
    private fun filter() {
        val search = query.text.toString().trim()
        adapter.items = HistoryText.search(all, search)
        // D7: the result count rides under the search field, so a
        // no-match result says how much was searched ("0 of 200")
        // instead of leaving a typo indistinguishable from an empty
        // archive. Hidden when there is nothing to count.
        findViewById<TextView>(R.id.history_count).apply {
            visibility = if (all.isEmpty() || loadFailed) View.GONE else View.VISIBLE
            if (all.isNotEmpty() && !loadFailed) {
                text = if (search.isBlank()) {
                    if (all.size == 1) "1 dictation" else "${all.size} dictations"
                } else {
                    "${adapter.items.size} of ${all.size}"
                }
            }
        }
        // D8: the 200-entry cap is stated where it bites, not only
        // inside an import result.
        if (::capFooter.isInitialized) {
            capFooter.visibility =
                if (all.size >= HistoryStore.MAX_ENTRIES) View.VISIBLE else View.GONE
        }
        findViewById<TextView>(R.id.empty_history).text = when {
            // M2-09: the store refused to read the file; nothing was
            // deleted, and Export stays disabled (all is empty here).
            loadFailed -> "Your saved dictations could not be read. They have not been deleted. " +
                "Restart Pellin and try again — if this keeps happening, use Report a Bug in Settings."
            search.isNotBlank() && all.isNotEmpty() -> "No matches. Try another word."
            else -> "No saved dictations yet. Record something to get started."
        }
        adapter.notifyDataSetChanged()
    }
    private fun openEntry(entry: HistoryEntry) {
        // G12 (Round 15, Stream G): the action list comes from
        // [HistoryActions], the one pure place that decides it — a
        // not-inserted entry's copy action is "Copy again" (its first
        // copy auto-cleared after 60 seconds), "Show original" appears
        // only when the entry stored an original (SEED-11), and Delete
        // stays last in every form (Round 5, sweep D4). Dispatch is by
        // action id, never by index, so the forms cannot drift.
        val actions = HistoryActions.actionsFor(entry)
        MaterialAlertDialogBuilder(this).setTitle("Saved dictation")
            .setItems(HistoryActions.labelsFor(entry)) { _, which ->
                when (actions[which].id) {
                    HistoryActions.Id.OPEN_AND_EDIT -> editEntry(entry)
                    // COPY-2: same failure line as every other copy site.
                    HistoryActions.Id.COPY, HistoryActions.Id.COPY_AGAIN -> {
                        if (TextOutput.copy(this, entry.text)) message("Copied. Paste into your app within a minute \u2014 the copy then clears.")
                        else message("Could not copy the text. Try again.")
                    }
                    HistoryActions.Id.SHARE ->
                        if (!TextOutput.share(this, entry.text)) message(ExportConvention.SHARE_TEXT_FAILURE)
                    HistoryActions.Id.SHOW_ORIGINAL ->
                        MaterialAlertDialogBuilder(this).setTitle(R.string.show_original)
                            .setMessage(entry.originalText).setPositiveButton("Close", null).show()
                    HistoryActions.Id.DELETE -> confirmDelete(entry)
                }
            }.show()
    }

    private fun confirmDelete(entry: HistoryEntry) {
        MaterialAlertDialogBuilder(this).setTitle("Delete this dictation?")
            .setMessage("Saved text will be deleted from this phone. Copy or export it first to keep a copy.")
            .setNegativeButton("Keep", null).setPositiveButton("Delete") { _, _ ->
                runCatching { store.delete(entry.id) }.onSuccess { reload(); message("Dictation deleted.") }
                    .onFailure { message("Could not delete this dictation. Try again.") }
            }.show().emphasize(android.content.DialogInterface.BUTTON_NEGATIVE)
    }
    private fun editEntry(entry: HistoryEntry) {
        val input = EditText(this).apply {
            setText(entry.text)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            minLines = 4
            maxLines = 10
            val padding = (20 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
        }
        val dialog = MaterialAlertDialogBuilder(this).setTitle("Edit dictation").setView(input)
            .setNegativeButton("Cancel", null).setNeutralButton("Copy", null).setPositiveButton("Save", null).create()
        dialog.setOnShowListener {
            // COPY-1: the success line shows only when the copy actually
            // happened — copy() returns false for empty text or a failed
            // clipboard write, and its result was discarded here.
            dialog.getButton(-3).setOnClickListener {
                if (TextOutput.copy(this, input.text.toString())) message("Copied. Paste into your app within a minute \u2014 the copy then clears.")
                else message("Could not copy the text. Try again.")
            }
            dialog.getButton(-1).setOnClickListener {
                if (input.text.isBlank()) { input.error = "Enter some text, or delete the entry."; return@setOnClickListener }
                runCatching { check(store.update(entry.id, input.text.toString())) }.onSuccess {
                    dialog.dismiss(); reload(); message("Edits saved.")
                    VocabularyLearning.offer(this, entry.text, input.text.toString())
                }.onFailure { input.error = "Could not save. Copy your text first." }
            }
        }
        dialog.show()
    }
    companion object {
        private const val EXPORT_FILE = 93
        private const val IMPORT_FILE = 94
    }

    private inner class Entries : BaseAdapter() {
        var items: List<HistoryEntry> = emptyList()
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = items[position].id
        override fun getView(position: Int, reused: View?, parent: ViewGroup): View {
            val view = reused ?: layoutInflater.inflate(R.layout.item_history, parent, false)
            val entry = items[position]
            view.findViewById<TextView>(R.id.row_text).text = entry.text
            view.findViewById<TextView>(R.id.row_meta).text = HistoryText.rowMeta(
                DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(entry.timestampMs)),
                entry,
            )
            // RSI (R13 wave 2): the Insights week rows carry their whole
            // row as one screen-reader stop (D9); these rows were left
            // as separate text and meta stops.
            view.contentDescription =
                "${entry.text}, ${view.findViewById<TextView>(R.id.row_meta).text}"
            return view
        }
    }
}
