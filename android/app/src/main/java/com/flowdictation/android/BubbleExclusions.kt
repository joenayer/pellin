package com.flowdictation.android

/**
 * Apps the user has chosen to keep the floating bubble out of (Settings →
 * "Apps where the bubble stays off"). Joel's ask, Oct 20, 2026: trading and
 * financial apps should never get the bubble, even though their text fields
 * are perfectly valid dictation targets everywhere else.
 *
 * The set itself lives in [Prefs.bubbleExcludedPackages]; this object is
 * the pure half: deciding, and building the Settings list (recent targets
 * first, then every launchable app by name) the way AppStyles builds its
 * rows, so the behaviour is unit-testable without a package manager.
 */
object BubbleExclusions {
    /**
     * One Settings row: an app, its display name, its per-app override
     * (the switch is the excluded state), and — so the page can explain
     * itself — the category it falls in and whether that category is what
     * keeps the bubble away. [suppressedByCategory] is true only when the
     * category, not a per-app choice, is doing the suppressing; that is
     * the state the row's "Always show" override exists for.
     */
    data class Row(
        val packageName: String,
        val label: String,
        val excluded: Boolean,
        val recent: Boolean,
        val override: BubbleAppOverride = BubbleAppOverride.NONE,
        val category: BubbleCategories.Category? = null,
        val suppressedByCategory: Boolean = false,
    )

    /** True when [packageName] is in the user's exclusion set. */
    fun isExcluded(packageName: String?, excluded: Set<String>): Boolean =
        packageName != null && packageName in excluded

    /**
     * Rows for the Settings page: recent dictation targets first (newest
     * first, installed ones only), then the remaining launchable apps
     * sorted by label. [installed] is every launchable app as
     * (packageName, label); this app itself is never listed.
     */
    fun rows(
        recent: List<String>,
        installed: List<Pair<String, String>>,
        ownPackage: String,
        excluded: Set<String>,
        allowed: Set<String> = emptySet(),
        excludedCategories: Set<String> = emptySet(),
    ): List<Row> {
        fun rowFor(pkg: String, label: String, recent: Boolean): Row {
            val override = when {
                pkg in excluded -> BubbleAppOverride.EXCLUDED
                pkg in allowed -> BubbleAppOverride.ALLOWED
                else -> BubbleAppOverride.NONE
            }
            val category = BubbleCategories.categoryOf(pkg, label)
            return Row(
                packageName = pkg, label = label, excluded = pkg in excluded, recent = recent,
                override = override, category = category,
                suppressedByCategory = override == BubbleAppOverride.NONE &&
                    category != null && category.id in excludedCategories,
            )
        }
        val labels = installed.toMap()
        val seen = mutableSetOf<String>()
        val out = mutableListOf<Row>()
        for (pkg in recent) {
            val label = labels[pkg] ?: continue
            if (pkg == ownPackage || !seen.add(pkg)) continue
            out += rowFor(pkg, label, recent = true)
        }
        val rest = installed
            .filter { (pkg, _) -> pkg != ownPackage && pkg !in seen }
            .sortedBy { (_, label) -> label.lowercase() }
        for ((pkg, label) in rest) out += rowFor(pkg, label, recent = false)
        return out
    }
}
