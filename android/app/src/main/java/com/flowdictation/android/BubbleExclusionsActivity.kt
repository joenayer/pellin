package com.flowdictation.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * The launchable-app list, cached for the process — both the raw
 * (package, label) snapshot and the [BubbleExclusionsModel] built from
 * it. Querying the package manager and loading every app's label is the
 * slow part of the exclusions page (hundreds of IPC round trips), so
 * the result is kept here and refreshed in the background on a visit
 * whose last successful query is stale (GAP-7a, see
 * [BubbleExclusionsRefreshPolicy]) instead of being re-queried
 * synchronously before the page can draw.
 */
private object InstalledAppsCache {
    @Volatile var apps: List<Pair<String, String>>? = null
    @Volatile var model: BubbleExclusionsModel? = null

    /**
     * GAP-7a: when the last successful package-manager query finished
     * (epoch milliseconds), or 0 when none has run this process or a
     * package change zeroed the stamp.
     */
    @Volatile var lastSuccessfulQueryMs: Long = 0L

    /** GAP-7a: a package change was seen since the last successful query. */
    @Volatile var packageChanged: Boolean = false
}

/**
 * Settings → "Apps where the bubble stays off". Above the app list, whole
 * categories can be switched off as a class (Finance & banking starts off)
 * and number fields can be kept bubble-free in any app; below, every
 * launchable app gets a switch and apps dictated into come first. A
 * per-app choice always beats the category (see [BubbleCategoryPolicy]):
 * a category-suppressed app grows an "Always show" override on its row.
 * Changes save at once and re-run the bubble decision, so leaving an app
 * and coming back reflects them.
 *
 * The list loads off the main thread (see [InstalledAppsCache]): the
 * page opens on the process model, the on-disk snapshot, or a loading
 * row, and a search field filters the loaded rows by name or package
 * (see [BubbleExclusionsModel.filter]).
 *
 * 2.3.14 speed rebuild: rows live in a RecyclerView over a model that
 * is prebuilt once per snapshot, so an interaction re-binds only the
 * rows DiffUtil reports as changed instead of rebuilding ~879 rows
 * (see the picker-speed audit). The search field is pinned above the
 * list so it no longer scrolls away while typing.
 */
class BubbleExclusionsActivity : FlowActivity() {
    private lateinit var prefs: Prefs
    private lateinit var searchInput: EditText
    private lateinit var adapter: PickerAdapter

    /** Runs the package-manager query; the main thread never blocks on it. */
    private val loader: ExecutorService = Executors.newSingleThreadExecutor()

    /** Loads app labels in parallel chunks during [queryInstalledApps]. */
    private val labelPool: ExecutorService = Executors.newFixedThreadPool(4)
    private val mainHandler = Handler(Looper.getMainLooper())

    /** The prebuilt model for the current snapshot, or null until one lands. */
    private var model: BubbleExclusionsModel? = null

    /** The recents [model] was built with, so a changed recents list rebuilds it. */
    private var modelRecent: List<String>? = null

    /** The current search text, kept across re-renders. */
    private var query: String = ""

    /** Invalidates a pending load result when the page goes away. */
    private var loadGeneration = 0

    /** BUG-12: a disk-snapshot read is already queued on [loader]. */
    private var snapshotLoadInFlight = false

    private var receiverRegistered = false

    /** Debounced search: a keystroke schedules one filter pass, not one per character. */
    private val searchDebounce = Runnable { submitCurrent() }

    /**
     * A package install / remove / replace can stale both caches: drop
     * the disk snapshot and the process cache. The next visit then
     * paints from a fresh query; a visit already on screen is corrected
     * by its own background refresh.
     */
    private val packageChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            InstalledAppsCache.apps = null
            InstalledAppsCache.model = null
            // GAP-7a: zero the freshness stamp (and flag the change)
            // so the next visit re-queries regardless of its age.
            InstalledAppsCache.lastSuccessfulQueryMs = 0L
            InstalledAppsCache.packageChanged = true
            runCatching { File(filesDir, SNAPSHOT_FILE).delete() }
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        prefs = Prefs(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(WrenColors.paper(this@BubbleExclusionsActivity))
        }
        setContentView(root)
        applyInsets()

        // Pinned chrome: band header, help line and the search field.
        // These never scroll away (the search field used to sit below
        // the categories inside the scrolling page).
        val chrome = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
        }
        root.addView(chrome)
        addBandHeader(chrome, getString(R.string.bubble_exclusions)) { finish() }
        // The page's explanation lives behind a ⓘ beside the page
        // title (I-024). WS12a (C-38): the shortened visible line that
        // repeated it (bubble_exclusions_help) is deleted; the (i)
        // carries the full sentence and the rows show the behaviour.
        (chrome.getChildAt(0) as? LinearLayout)?.addView(
            explanationButton(getString(R.string.bubble_exclusions),
                getString(R.string.bubble_exclusions_explanation)),
            LinearLayout.LayoutParams(dp(48), dp(48)))
        searchInput = EditText(this).apply {
            hint = getString(R.string.bubble_exclusions_search_hint)
            setSingleLine(true)
            setTextAppearance(R.style.Wren_Body)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString().orEmpty()
                    mainHandler.removeCallbacks(searchDebounce)
                    mainHandler.postDelayed(searchDebounce, SEARCH_DEBOUNCE_MS)
                }
            })
        }
        chrome.addView(searchInput, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(12) })

        adapter = PickerAdapter()
        val recycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@BubbleExclusionsActivity)
            adapter = this@BubbleExclusionsActivity.adapter
            setPadding(dp(20), 0, dp(20), dp(32))
            clipToPadding = false
        }
        root.addView(recycler, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        ContextCompat.registerReceiver(
            this, packageChangeReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true
    }

    override fun onDestroy() {
        loadGeneration++
        mainHandler.removeCallbacks(searchDebounce)
        if (receiverRegistered) {
            runCatching { unregisterReceiver(packageChangeReceiver) }
            receiverRegistered = false
        }
        loader.shutdown()
        labelPool.shutdown()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        refreshAppList()
    }

    // ------------------------------------------------------------------
    // List items
    // ------------------------------------------------------------------

    private sealed interface PickerItem {
        val key: String
    }

    private data object CategoriesHeaderItem : PickerItem {
        override val key = "categories-header"
    }

    private data class CategoryRowItem(
        val categoryId: String,
        val label: String,
        val checked: Boolean,
        /** G17: the category's plain-language consequence, shown under its label. */
        val consequence: String,
    ) : PickerItem {
        override val key = "category:$categoryId"
    }

    private data class NumberFieldsRowItem(val checked: Boolean) : PickerItem {
        override val key = "number-fields"
    }

    private data class MessageItem(
        val textRes: Int,
        val topPaddingDp: Int,
        /** K8: an optional format argument (the live search query). */
        val textArg: String? = null,
    ) : PickerItem {
        override val key = "message"
    }

    private data class SectionHeaderItem(
        override val key: String,
        val text: String,
        val topPaddingDp: Int,
    ) : PickerItem

    private data class AppRowItem(val row: BubbleExclusions.Row) : PickerItem {
        override val key = "app:${row.packageName}"
    }

    /**
     * The full item list for the current state: categories first, then
     * the number-fields row, then the loading / empty message or the
     * sectioned app rows. Prefs are re-read on every build, so a switch
     * flipped a moment ago is drawn as it now stands — the overlay over
     * the prebuilt model is the only per-build work.
     */
    private fun currentItems(): List<PickerItem> {
        val items = mutableListOf<PickerItem>()
        items += CategoriesHeaderItem
        for (category in BubbleCategories.ALL) {
            items += CategoryRowItem(
                categoryId = category.id, label = category.label,
                checked = category.id in prefs.bubbleExcludedCategoryIds,
                consequence = category.consequence)
        }
        items += NumberFieldsRowItem(checked = prefs.bubbleNumberFieldsOff)
        val current = model
        if (current == null) {
            items += MessageItem(R.string.bubble_exclusions_loading, topPaddingDp = 8)
            return items
        }
        val entries = current.filter(
            current.entries(
                excluded = prefs.bubbleExcludedPackages,
                allowed = prefs.bubbleAllowedPackages,
                excludedCategories = prefs.bubbleExcludedCategoryIds),
            query)
        if (entries.isEmpty()) {
            items += if (query.isBlank()) {
                MessageItem(R.string.bubble_exclusions_none, topPaddingDp = 0)
            } else {
                // K8: the no-match line echoes the query, so "nothing
                // found" is never mistaken for "still loading".
                MessageItem(
                    R.string.bubble_exclusions_no_match, topPaddingDp = 0, textArg = query)
            }
            return items
        }
        var recentHeaderShown = false
        var allHeaderShown = false
        for (entry in entries) {
            if (entry.recent && !recentHeaderShown) {
                recentHeaderShown = true
                items += SectionHeaderItem(
                    "section:recent", getString(R.string.bubble_exclusions_recent), topPaddingDp = 4)
            }
            if (!entry.recent && !allHeaderShown) {
                allHeaderShown = true
                items += SectionHeaderItem(
                    "section:all", getString(R.string.bubble_exclusions_all), topPaddingDp = 16)
            }
            items += AppRowItem(entry)
        }
        return items
    }

    private fun submitCurrent() {
        if (::adapter.isInitialized) adapter.submitList(currentItems())
    }

    // ------------------------------------------------------------------
    // Change handlers — same writes as before, then a diffed re-submit
    // ------------------------------------------------------------------

    private fun onCategoryToggled(categoryId: String, checked: Boolean) {
        prefs.setBubbleCategoryExcluded(categoryId, checked)
        AutoInputBridge.refresh()
        submitCurrent()
    }

    private fun onNumberFieldsToggled(checked: Boolean) {
        prefs.bubbleNumberFieldsOff = checked
        AutoInputBridge.refresh()
    }

    private fun onAppToggled(packageName: String, checked: Boolean) {
        prefs.setBubbleExcluded(packageName, checked)
        AutoInputBridge.refresh()
        // Toggling exclusion also clears the per-app allowed override
        // and can change category suppression, so the row's
        // caption/override must redraw — DiffUtil rebinds just it.
        submitCurrent()
    }

    private fun onOverrideClicked(row: BubbleExclusions.Row) {
        when {
            row.override == BubbleAppOverride.ALLOWED ->
                prefs.setBubbleAllowed(row.packageName, false)
            row.suppressedByCategory ->
                prefs.setBubbleAllowed(row.packageName, true)
            else -> return
        }
        AutoInputBridge.refresh()
        submitCurrent()
    }

    // ------------------------------------------------------------------
    // Loading / refresh
    // ------------------------------------------------------------------

    private fun adoptModel(built: BubbleExclusionsModel, recentUsed: List<String>) {
        model = built
        modelRecent = recentUsed
        InstalledAppsCache.model = built
        InstalledAppsCache.apps = built.installedApps
    }

    /**
     * Paints at once from the process model or the process cache,
     * then refreshes in the background; with neither, the disk
     * snapshot is read on the loader (BUG-12) and the loading row
     * shows until it lands — and the first ever open draws that row
     * until the query lands. A refresh whose (package → label) map
     * matches the current snapshot does not re-submit.
     *
     * GAP-7a: when a model was painted for this visit and the last
     * successful query this process is still fresh, the background
     * re-query is skipped entirely (see [BubbleExclusionsRefreshPolicy]).
     */
    private fun refreshAppList() {
        val recent = prefs.recentTargetPackages
        if (model == null) {
            val cachedModel = InstalledAppsCache.model
            val snapshot = when {
                cachedModel != null -> cachedModel.installedApps
                InstalledAppsCache.apps != null -> InstalledAppsCache.apps
                else -> null
            }
            if (snapshot != null) {
                adoptModel(BubbleExclusionsModel(recent, snapshot, packageName), recent)
            } else if (cachedModel == null && InstalledAppsCache.apps == null) {
                // BUG-12: only the disk snapshot remains, and reading
                // it (file read + JSON parse + SHA-256 fingerprint) is
                // disk work the main thread must not do. Paint the
                // loading row and read it on the loader instead; the
                // GAP-7a decision runs when it lands (see
                // loadDiskSnapshotThenRefresh), so a fresh stamp can
                // still skip the package-manager query entirely.
                submitCurrent()
                loadDiskSnapshotThenRefresh()
                return
            }
        } else if (modelRecent != recent) {
            // Recents changed since this model was built (the user
            // dictated into other apps in between): rebuild the order
            // from the same snapshot.
            adoptModel(BubbleExclusionsModel(recent, model!!.installedApps, packageName), recent)
        }
        submitCurrent()
        maybeQueryInstalledApps()
    }

    /**
     * BUG-12: reads the disk snapshot on [loader] and posts the result
     * back. Until it lands the page keeps the loading row [model] being
     * null already paints. A second `onResume` while the read is in
     * flight starts no second read; the in-flight one finishes the
     * visit when it lands.
     */
    private fun loadDiskSnapshotThenRefresh() {
        if (snapshotLoadInFlight) return
        snapshotLoadInFlight = true
        val generation = ++loadGeneration
        loader.execute {
            val snapshot = readDiskSnapshot()
            mainHandler.post {
                snapshotLoadInFlight = false
                if (isDestroyed || generation != loadGeneration) return@post
                if (snapshot != null && model == null) {
                    val recent = prefs.recentTargetPackages
                    adoptModel(BubbleExclusionsModel(recent, snapshot, packageName), recent)
                }
                submitCurrent()
                maybeQueryInstalledApps()
            }
        }
    }

    /** The GAP-7a-gated background package-manager refresh. */
    private fun maybeQueryInstalledApps() {
        // GAP-7a: `model != null` here means a model was painted for
        // this visit (pre-existing, or adopted from the process cache
        // / disk snapshot above). A fresh stamp then skips the loader
        // query; the early return deliberately leaves loadGeneration
        // untouched so a query already in flight can still land.
        if (!BubbleExclusionsRefreshPolicy.shouldRefresh(
                lastQueryMs = InstalledAppsCache.lastSuccessfulQueryMs,
                nowMs = System.currentTimeMillis(),
                hasModel = model != null,
                packageChanged = InstalledAppsCache.packageChanged)) {
            return
        }
        val generation = ++loadGeneration
        loader.execute {
            val result = runCatching { queryInstalledApps() }
            val apps = result.getOrDefault(emptyList())
            if (result.isSuccess) {
                // GAP-7a: stamp the successful query (and clear the
                // package-change flag) as it completes, on the loader
                // thread — the same success condition that writes the
                // disk snapshot, whether or not the page is still up
                // to receive the posted result.
                InstalledAppsCache.lastSuccessfulQueryMs = System.currentTimeMillis()
                InstalledAppsCache.packageChanged = false
                writeDiskSnapshot(apps)
            }
            mainHandler.post {
                if (isDestroyed || generation != loadGeneration) return@post
                val current = model
                val changed = current == null || apps.toMap() != current.installedApps.toMap()
                if (changed) {
                    val freshRecent = prefs.recentTargetPackages
                    adoptModel(BubbleExclusionsModel(freshRecent, apps, packageName), freshRecent)
                    submitCurrent()
                }
            }
        }
    }

    /**
     * Launchable apps as (packageName, label), de-duplicated, this app
     * aside. The slow call this page is built around: one package-manager
     * query plus a label load per app — hundreds of IPC round trips on a
     * full phone — so it only ever runs on [loader], never the main
     * thread. Label loads run in up to 4 contiguous chunks on
     * [labelPool], merged back in the original resolved order, so the
     * result is byte-identical to the old sequential load.
     */
    private fun queryInstalledApps(): List<Pair<String, String>> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching {
            packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        }.getOrDefault(emptyList())
        val unique = LinkedHashMap<String, ResolveInfo>()
        for (info in resolved) {
            val pkg = info.activityInfo.packageName
            if (pkg == packageName || unique.containsKey(pkg)) continue
            unique[pkg] = info
        }
        val infos = unique.values.toList()
        if (infos.isEmpty()) return emptyList()
        val chunkCount = minOf(4, infos.size)
        val chunkSize = (infos.size + chunkCount - 1) / chunkCount
        val futures = infos.chunked(chunkSize).map { chunk ->
            labelPool.submit(Callable {
                chunk.map { info ->
                    info.activityInfo.packageName to info.loadLabel(packageManager).toString()
                }
            })
        }
        return futures.flatMap { it.get() }
    }

    // ------------------------------------------------------------------
    // Disk snapshot of the (package, label) list
    // ------------------------------------------------------------------

    // GAP-1: the format / fingerprint / decode logic lives in the
    // pure [BubbleExclusionsSnapshot]; these are thin file wrappers.

    private fun writeDiskSnapshot(apps: List<Pair<String, String>>) {
        runCatching {
            File(filesDir, SNAPSHOT_FILE).writeText(BubbleExclusionsSnapshot.encode(apps))
        }
    }

    /**
     * The persisted snapshot, or null when absent or its fingerprint
     * does not check out. BUG-12: loader-thread only — this reads the
     * file, parses its JSON and checks the SHA-256 fingerprint, none
     * of which may run on the main thread; the only caller is
     * [loadDiskSnapshotThenRefresh] on [loader].
     */
    private fun readDiskSnapshot(): List<Pair<String, String>>? {
        val file = File(filesDir, SNAPSHOT_FILE)
        if (!file.isFile) return null
        return runCatching { BubbleExclusionsSnapshot.decode(file.readText()) }.getOrNull()
    }

    // ------------------------------------------------------------------
    // Shared row shapes (same construction as the pre-rebuild page)
    // ------------------------------------------------------------------

    /** The small text button a category-affected row carries. */
    private fun overrideButton(label: String, onClick: () -> Unit): MaterialButton =
        // K6: given the house quiet-button shape (Wren.Label type,
        // 48 dp minimum height, no all-caps) instead of unthemed
        // Material defaults. MDC 1.12 has no text-button defStyleAttr,
        // so the base follows FlowActivity's code-built buttons
        // (defStyleAttr 0) and the shape comes from the calls below.
        MaterialButton(this, null, 0)
            .apply {
                text = label
                isAllCaps = false
                setTextAppearance(R.style.Wren_Label)
                minHeight = dp(48)
                minimumHeight = dp(48)
                setOnClickListener { onClick() }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(4) }
            }

    private fun sectionHeader(text: String, topPadding: Int): TextView = TextView(this).apply {
        setTextAppearance(R.style.Wren_GroupHeader)
        this.text = text
        setPadding(0, topPadding, 0, dp(8))
        ViewCompat.setAccessibilityHeading(this, true)
    }

    /** A label + switch row container in this page's shape (categories, number fields). */
    private fun toggleRowContainer(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        // 12 dp vertical rhythm (WS3 P-10 row spacing; was 6 dp).
        setPadding(0, dp(12), 0, dp(12))
    }

    private fun toggleLabel(label: String): TextView = TextView(this).apply {
        setTextAppearance(R.style.Wren_Body)
        text = label
    }

    private fun recyclerRowParams() = RecyclerView.LayoutParams(
        RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT)

    // ------------------------------------------------------------------
    // Adapter
    // ------------------------------------------------------------------

    private inner class PickerAdapter :
        ListAdapter<PickerItem, RecyclerView.ViewHolder>(DIFF) {

        override fun getItemViewType(position: Int): Int = when (getItem(position)) {
            is CategoriesHeaderItem -> TYPE_CATEGORIES_HEADER
            is CategoryRowItem -> TYPE_CATEGORY_ROW
            is NumberFieldsRowItem -> TYPE_NUMBER_FIELDS_ROW
            is MessageItem -> TYPE_MESSAGE
            is SectionHeaderItem -> TYPE_SECTION_HEADER
            is AppRowItem -> TYPE_APP_ROW
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            when (viewType) {
                TYPE_CATEGORIES_HEADER -> CategoriesHeaderHolder()
                TYPE_CATEGORY_ROW -> ToggleHolder(withInfo = false)
                TYPE_NUMBER_FIELDS_ROW -> ToggleHolder(withInfo = true)
                TYPE_MESSAGE -> MessageHolder()
                TYPE_SECTION_HEADER -> SectionHeaderHolder()
                else -> AppRowHolder()
            }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val item = getItem(position)) {
                is CategoriesHeaderItem -> Unit // static: header text + ⓘ set at creation
                is CategoryRowItem -> (holder as ToggleHolder).bind(
                    label = item.label, checked = item.checked,
                    consequence = item.consequence,
                ) { checked -> onCategoryToggled(item.categoryId, checked) }
                is NumberFieldsRowItem -> (holder as ToggleHolder).bind(
                    label = null, checked = item.checked,
                    consequence = NUMBER_FIELDS_CONSEQUENCE,
                ) { checked -> onNumberFieldsToggled(checked) }
                is MessageItem -> (holder as MessageHolder).bind(item)
                is SectionHeaderItem -> (holder as SectionHeaderHolder).bind(item)
                is AppRowItem -> (holder as AppRowHolder).bind(item.row)
            }
        }

        /** Binding discipline: clear the listener BEFORE setting isChecked, then attach. */
        private fun bindSwitch(
            switch: SwitchMaterial,
            checked: Boolean,
            onChange: (Boolean) -> Unit,
        ) {
            switch.setOnCheckedChangeListener(null)
            switch.isChecked = checked
            switch.setOnCheckedChangeListener { _, value -> onChange(value) }
        }

        private inner class CategoriesHeaderHolder : RecyclerView.ViewHolder(
            LinearLayout(this@BubbleExclusionsActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    sectionHeader(getString(R.string.bubble_categories), dp(8)),
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                // Categories explanation moves behind a ⓘ beside the
                // header (I-025, verbatim); the switches stay visible.
                addView(
                    explanationButton(getString(R.string.bubble_categories),
                        getString(R.string.bubble_categories_help)),
                    LinearLayout.LayoutParams(dp(48), dp(48)))
            }) {
            init { itemView.layoutParams = recyclerRowParams() }
        }

        private inner class ToggleHolder(withInfo: Boolean) : RecyclerView.ViewHolder(
            toggleRowContainer()) {
            private val labelView: TextView
            private val captionView: TextView
            private val switchView: SwitchMaterial

            init {
                val row = itemView as LinearLayout
                row.layoutParams = recyclerRowParams()
                // The label text is set at creation for the number-fields
                // row and per item for category rows; see bind.
                labelView = toggleLabel("")
                // G17: the consequence line sits under the label, in the
                // meta style the app rows already use for their captions.
                captionView = TextView(this@BubbleExclusionsActivity).apply {
                    setTextAppearance(R.style.Wren_Meta)
                }
                val texts = LinearLayout(this@BubbleExclusionsActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(labelView)
                    addView(captionView)
                }
                row.addView(texts,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                switchView = SwitchMaterial(this@BubbleExclusionsActivity)
                row.addView(switchView)
                if (withInfo) {
                    labelView.text = getString(R.string.bubble_number_fields)
                    switchView.contentDescription = getString(R.string.bubble_number_fields)
                    // Number-fields explanation moves behind a ⓘ beside
                    // its row (I-025, verbatim); the switch stays visible.
                    row.addView(
                        explanationButton(getString(R.string.bubble_number_fields),
                            getString(R.string.bubble_number_fields_help)),
                        LinearLayout.LayoutParams(dp(48), dp(48)))
                }
            }

            /** [label] null keeps the creation-time label (the number-fields row). */
            fun bind(
                label: String?,
                checked: Boolean,
                consequence: String? = null,
                onChange: (Boolean) -> Unit,
            ) {
                if (label != null) {
                    labelView.text = label
                    switchView.contentDescription = label
                }
                // G17: the consequence is part of the row's spoken form
                // too, so a screen reader hears what the row does.
                if (consequence.isNullOrBlank()) {
                    captionView.visibility = View.GONE
                } else {
                    captionView.visibility = View.VISIBLE
                    captionView.text = consequence
                }
                bindSwitch(switchView, checked, onChange)
            }
        }

        private inner class MessageHolder : RecyclerView.ViewHolder(
            TextView(this@BubbleExclusionsActivity).apply {
                setTextAppearance(R.style.Wren_Meta)
                layoutParams = recyclerRowParams()
            }) {
            fun bind(item: MessageItem) {
                val view = itemView as TextView
                view.text = if (item.textArg != null) {
                    getString(item.textRes, item.textArg)
                } else {
                    getString(item.textRes)
                }
                view.setPadding(0, dp(item.topPaddingDp), 0, 0)
            }
        }

        private inner class SectionHeaderHolder : RecyclerView.ViewHolder(
            TextView(this@BubbleExclusionsActivity).apply {
                layoutParams = recyclerRowParams()
            }) {
            fun bind(item: SectionHeaderItem) {
                val view = itemView as TextView
                view.setTextAppearance(R.style.Wren_GroupHeader)
                view.text = item.text
                view.setPadding(0, dp(item.topPaddingDp), 0, dp(8))
                ViewCompat.setAccessibilityHeading(view, true)
            }
        }

        private inner class AppRowHolder : RecyclerView.ViewHolder(
            LinearLayout(this@BubbleExclusionsActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                // 12 dp vertical rhythm (WS3 row spacing; was 6 dp).
                setPadding(0, dp(12), 0, dp(12))
            }) {
            private val labelView: TextView
            private val packageView: TextView
            private val captionView: TextView
            private val overrideBtn: MaterialButton
            private val switchView: SwitchMaterial

            init {
                val row = itemView as LinearLayout
                row.layoutParams = recyclerRowParams()
                val texts = LinearLayout(this@BubbleExclusionsActivity).apply {
                    orientation = LinearLayout.VERTICAL
                }
                labelView = TextView(this@BubbleExclusionsActivity).apply {
                    setTextAppearance(R.style.Wren_Body)
                    // I-075: a long label wraps to at most 2 lines, so row
                    // height stays bounded and the switch stays centred.
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                texts.addView(labelView)
                packageView = TextView(this@BubbleExclusionsActivity).apply {
                    setTextAppearance(R.style.Wren_Meta)
                    // I-076: package names are unbreakable and differ at
                    // the end (com.whatsapp vs com.whatsapp.w4b): one
                    // line, middle-truncated, so the tail survives.
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                }
                texts.addView(packageView)
                captionView = TextView(this@BubbleExclusionsActivity).apply {
                    setTextAppearance(R.style.Wren_Meta)
                }
                texts.addView(captionView)
                overrideBtn = overrideButton("") { }
                texts.addView(overrideBtn)
                row.addView(texts,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                switchView = SwitchMaterial(this@BubbleExclusionsActivity)
                row.addView(switchView)
            }

            fun bind(entry: BubbleExclusions.Row) {
                labelView.text = entry.label
                packageView.text = entry.packageName
                // Why this app's bubble is off (or on) beyond its own
                // switch, and the one-tap override when a category is
                // doing the suppressing.
                when {
                    entry.override == BubbleAppOverride.ALLOWED -> {
                        captionView.visibility = View.VISIBLE
                        captionView.text = getString(R.string.bubble_row_always_on)
                        overrideBtn.visibility = View.VISIBLE
                        overrideBtn.text = getString(R.string.bubble_row_reset)
                        overrideBtn.setOnClickListener { onOverrideClicked(entry) }
                    }
                    entry.suppressedByCategory -> {
                        captionView.visibility = View.VISIBLE
                        captionView.text = getString(
                            R.string.bubble_row_off_by_category,
                            entry.category?.label ?: "")
                        overrideBtn.visibility = View.VISIBLE
                        overrideBtn.text = getString(R.string.bubble_row_always_show)
                        overrideBtn.setOnClickListener { onOverrideClicked(entry) }
                    }
                    else -> {
                        captionView.visibility = View.GONE
                        overrideBtn.visibility = View.GONE
                        overrideBtn.setOnClickListener(null)
                    }
                }
                // K2: the switch is described by the app name alone;
                // the page title used to be repeated before every one
                // of ~800 rows for screen-reader users.
                switchView.contentDescription = entry.label
                bindSwitch(switchView, entry.excluded) { checked ->
                    onAppToggled(entry.packageName, checked)
                }
            }
        }

    }

    companion object {
        /** G17: the number-fields row's plain-language consequence, shown under its label. */
        const val NUMBER_FIELDS_CONSEQUENCE =
            "While on, the bubble never appears in number fields in any app."

        private const val SNAPSHOT_FILE = "bubble_exclusions_apps_snapshot.json"
        private const val SEARCH_DEBOUNCE_MS = 120L

        private const val TYPE_CATEGORIES_HEADER = 0
        private const val TYPE_CATEGORY_ROW = 1
        private const val TYPE_NUMBER_FIELDS_ROW = 2
        private const val TYPE_MESSAGE = 3
        private const val TYPE_SECTION_HEADER = 4
        private const val TYPE_APP_ROW = 5

        private val DIFF = object : DiffUtil.ItemCallback<PickerItem>() {
            override fun areItemsTheSame(oldItem: PickerItem, newItem: PickerItem): Boolean =
                oldItem.key == newItem.key

            override fun areContentsTheSame(oldItem: PickerItem, newItem: PickerItem): Boolean =
                oldItem == newItem
        }
    }
}
