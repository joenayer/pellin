package com.flowdictation.android

/**
 * The exclusions page's app list, prebuilt ONCE per installed-apps
 * snapshot so rendering never re-sorts, re-categorises or re-lowercases
 * ~879 apps (see the 2.3.14 picker-speed audit: the old page re-ran
 * [BubbleExclusions.rows] — sort with a per-comparison `lowercase()`,
 * plus [BubbleCategories.categoryOf] per row — on every keystroke,
 * toggle and refresh).
 *
 * Pure Kotlin, no Android imports: the ordering, the state overlay and
 * the search filter mirror [BubbleExclusions.rows] and [AppListFilter]
 * exactly, and the parity test pins that equivalence. Per snapshot this
 * precomputes, per app: its label, its category (the only
 * [BubbleCategories.categoryOf] call for the row), its recent flag and
 * its lowercased label/package search fields. Applying prefs state
 * afterwards is a single pass of set lookups.
 */
class BubbleExclusionsModel(
    recent: List<String>,
    installed: List<Pair<String, String>>,
    ownPackage: String,
) {
    /** The snapshot this model was built from, in its original order. */
    val installedApps: List<Pair<String, String>> = installed.toList()

    /** One app with everything a render needs, computed once. */
    private data class Base(
        val packageName: String,
        val label: String,
        val recent: Boolean,
        val category: BubbleCategories.Category?,
        val labelSearch: String,
        val packageSearch: String,
    )

    private val bases: List<Base>
    private val baseByPackage: Map<String, Base>

    init {
        val labels = installed.toMap()
        val seen = mutableSetOf<String>()
        val out = mutableListOf<Base>()
        fun base(pkg: String, label: String, recent: Boolean) = Base(
            packageName = pkg, label = label, recent = recent,
            category = BubbleCategories.categoryOf(pkg, label),
            labelSearch = label.lowercase(), packageSearch = pkg.lowercase(),
        )
        for (pkg in recent) {
            val label = labels[pkg] ?: continue
            if (pkg == ownPackage || !seen.add(pkg)) continue
            out += base(pkg, label, recent = true)
        }
        val rest = installed
            .filter { (pkg, _) -> pkg != ownPackage && pkg !in seen }
            .sortedWith { a, b -> String.CASE_INSENSITIVE_ORDER.compare(a.second, b.second) }
        for ((pkg, label) in rest) out += base(pkg, label, recent = false)
        bases = out
        baseByPackage = out.associateBy { it.packageName }
    }

    /**
     * Rows for the current prefs state, with [BubbleExclusions.rows]'
     * exact precedence: EXCLUDED beats ALLOWED beats NONE, and
     * category suppression shows only when the override is NONE and
     * the app's category is excluded. O(n) set lookups only.
     */
    fun entries(
        excluded: Set<String>,
        allowed: Set<String>,
        excludedCategories: Set<String>,
    ): List<BubbleExclusions.Row> = bases.map { base ->
        val override = when {
            base.packageName in excluded -> BubbleAppOverride.EXCLUDED
            base.packageName in allowed -> BubbleAppOverride.ALLOWED
            else -> BubbleAppOverride.NONE
        }
        BubbleExclusions.Row(
            packageName = base.packageName,
            label = base.label,
            excluded = base.packageName in excluded,
            recent = base.recent,
            override = override,
            category = base.category,
            suppressedByCategory = override == BubbleAppOverride.NONE &&
                base.category != null && base.category.id in excludedCategories,
        )
    }

    /**
     * [AppListFilter.filter] semantics — blank keeps everything, else a
     * case-insensitive contains on label or package — over the
     * precomputed lowercase fields, so a keystroke allocates no
     * per-row lowercase copies. Rows not from this model fall back to
     * the same lowercase check [AppListFilter] itself performs.
     */
    fun filter(entries: List<BubbleExclusions.Row>, query: String): List<BubbleExclusions.Row> {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return entries
        return entries.filter { row ->
            val base = baseByPackage[row.packageName]
            if (base != null && base.label == row.label) {
                needle in base.labelSearch || needle in base.packageSearch
            } else {
                row.label.lowercase().contains(needle) ||
                    row.packageName.lowercase().contains(needle)
            }
        }
    }
}
