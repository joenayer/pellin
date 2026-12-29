package com.flowdictation.android

/**
 * Search on the "Apps where the bubble stays off" page: which of the
 * rows [BubbleExclusions.rows] built a query keeps. Pure over the loaded
 * list, so filtering never rebuilds or re-keys a row — a row keeps its
 * package name and switch state under any query, which is what makes a
 * switch flipped while the list is filtered write to that row's own app
 * and never to a neighbour that happens to sit at the same position.
 */
object AppListFilter {
    /**
     * Rows whose label or package name contains [query], ignoring case
     * and surrounding whitespace. A blank query keeps every row, in
     * order — the unfiltered page.
     */
    fun filter(rows: List<BubbleExclusions.Row>, query: String): List<BubbleExclusions.Row> {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return rows
        return rows.filter { row ->
            row.label.lowercase().contains(needle) ||
                row.packageName.lowercase().contains(needle)
        }
    }
}
