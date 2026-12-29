package com.flowdictation.android

/**
 * GAP-7a: the freshness guard for the exclusions picker's
 * package-manager re-query. Querying the package manager and loading
 * every app's label is the slow part of the page, so a visit that
 * already painted a model does not re-run it when the last successful
 * query this process is still fresh — the old code re-ran the full
 * sweep on every `onResume`, only to discover nothing had changed.
 *
 * Pure (no Android imports) so the decision is unit-testable;
 * [BubbleExclusionsActivity] owns the stamp it is fed from
 * (`InstalledAppsCache.lastSuccessfulQueryMs`).
 */
object BubbleExclusionsRefreshPolicy {

    /** How long a successful query stays fresh: 5 minutes. */
    const val SNAPSHOT_REFRESH_INTERVAL_MS: Long = 5 * 60 * 1000L

    /**
     * Whether [BubbleExclusionsActivity] should re-query the package
     * manager on this visit.
     *
     * - No model painted this visit → always refresh (the first-ever
     *   open queries exactly as before).
     * - A package change was seen → always refresh. The picker's
     *   `PACKAGE_*` receiver also zeroes [lastQueryMs], which this
     *   function independently treats as refresh (a zero stamp means
     *   no successful query since the change / this process started).
     * - Otherwise refresh only once the last successful query is at
     *   least [SNAPSHOT_REFRESH_INTERVAL_MS] old; younger is fresh
     *   and the loader query is skipped.
     */
    fun shouldRefresh(
        lastQueryMs: Long,
        nowMs: Long,
        hasModel: Boolean,
        packageChanged: Boolean,
    ): Boolean = when {
        !hasModel -> true
        packageChanged -> true
        lastQueryMs <= 0L -> true
        else -> nowMs - lastQueryMs >= SNAPSHOT_REFRESH_INTERVAL_MS
    }
}
