package com.flowdictation.android

import android.content.Context

/**
 * Persisted state for the 2.3.20 update experience, kept in the
 * GAP-5 preferences file ([UpdatedNoticePolicy.PREFS_FILE]) alongside
 * the pending-update flag: the automatic check's throttle stamp, the
 * announce-once/snooze versions, the release-notes cache, the last
 * found update (so a later resume — or the notification's tap — can
 * offer it without a new network check), the What's New settled
 * version, and the own-release fetch marker.
 *
 * The notes cache holds ONE body, keyed by the version it belongs to;
 * readers must go through [notesFor] so a body is never shown for a
 * different version. Writers: the auto check when an update is found,
 * the github updater when an install is downloaded, and MainActivity
 * when the running version's own release notes are fetched.
 */
class UpdateExperienceState(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(
        UpdatedNoticePolicy.PREFS_FILE,
        Context.MODE_PRIVATE,
    )

    /** Wall-clock time of the last completed automatic check (0 = never). */
    var lastAutoCheckMs: Long
        get() = prefs.getLong(KEY_LAST_AUTO_CHECK_MS, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_AUTO_CHECK_MS, value).apply()

    /** The newest version already announced (pop-up and/or notification). */
    var announcedVersion: String?
        get() = prefs.getString(KEY_ANNOUNCED_VERSION, null)
        set(value) = putOrRemove(KEY_ANNOUNCED_VERSION, value)

    /** The version the user deferred with "Later"; never announced again. */
    var snoozedVersion: String?
        get() = prefs.getString(KEY_SNOOZED_VERSION, null)
        set(value) = putOrRemove(KEY_SNOOZED_VERSION, value)

    /** Whether the POST_NOTIFICATIONS ask for update announcements has been made. */
    var notifPermissionRequested: Boolean
        get() = prefs.getBoolean(KEY_NOTIF_PERMISSION_REQUESTED, false)
        set(value) = prefs.edit().putBoolean(KEY_NOTIF_PERMISSION_REQUESTED, value).apply()

    /**
     * The version the post-update notice is settled for. Recorded
     * silently the first time this build runs (a fresh install shows
     * nothing) and updated as part of showing the notice; a running
     * version different from it means an update landed another way.
     */
    var settledVersion: String?
        get() = prefs.getString(KEY_SETTLED_VERSION, null)
        set(value) = putOrRemove(KEY_SETTLED_VERSION, value)

    /** The version whose own release notes a fetch was already attempted for. */
    var ownFetchAttemptedVersion: String?
        get() = prefs.getString(KEY_OWN_FETCH_ATTEMPTED_VERSION, null)
        set(value) = putOrRemove(KEY_OWN_FETCH_ATTEMPTED_VERSION, value)

    /**
     * The version the post-update mic self-check (D4) has run for.
     * Recorded before the probe runs, so the check happens exactly
     * once per version even if the process dies mid-probe.
     */
    var selfCheckedVersion: String?
        get() = prefs.getString(KEY_SELF_CHECKED_VERSION, null)
        set(value) = putOrRemove(KEY_SELF_CHECKED_VERSION, value)

    /**
     * The version for which a background mic start was refused (D5's
     * BACKGROUND_START_REFUSED diagnosis, written by DictationService
     * via the WIRING.md hand-off). D4's self-check reads it to tell a
     * plain pass from a cure, and clears it when the check runs.
     */
    var backgroundStartRefusedVersion: String?
        get() = prefs.getString(KEY_BACKGROUND_START_REFUSED_VERSION, null)
        set(value) = putOrRemove(KEY_BACKGROUND_START_REFUSED_VERSION, value)

    /** Caches [body] as the release notes belonging to [version]. */
    fun cacheNotes(version: String, body: String) {
        prefs.edit()
            .putString(KEY_NOTES_VERSION, version)
            .putString(KEY_NOTES_BODY, body)
            .apply()
    }

    /** The cached notes, only when they belong to [version]. */
    fun notesFor(version: String): String? =
        if (prefs.getString(KEY_NOTES_VERSION, null) == version) {
            prefs.getString(KEY_NOTES_BODY, null)?.takeIf { it.isNotBlank() }
        } else {
            null
        }

    /** Drops the cached notes when they belong to [version]. */
    fun clearNotesFor(version: String) {
        if (prefs.getString(KEY_NOTES_VERSION, null) == version) {
            prefs.edit().remove(KEY_NOTES_VERSION).remove(KEY_NOTES_BODY).apply()
        }
    }

    /** Records a found update (and its notes) for a later offer. */
    fun cacheFoundUpdate(update: AppUpdater.UpdateInfo) {
        prefs.edit()
            .putString(KEY_FOUND_TAG, update.tagName)
            .putString(KEY_FOUND_VERSION, update.versionName)
            .putString(KEY_FOUND_ASSET_URL, update.assetUrl)
            .putString(KEY_FOUND_ASSET_NAME, update.assetName)
            .putString(KEY_FOUND_SHA256, update.expectedSha256)
            .apply()
        update.releaseNotes?.takeIf { it.isNotBlank() }?.let { cacheNotes(update.versionName, it) }
    }

    /** The last found update, rebuilt; null when none is recorded. */
    fun foundUpdate(): AppUpdater.UpdateInfo? {
        val tag = prefs.getString(KEY_FOUND_TAG, null) ?: return null
        val version = prefs.getString(KEY_FOUND_VERSION, null) ?: return null
        val url = prefs.getString(KEY_FOUND_ASSET_URL, null) ?: return null
        val name = prefs.getString(KEY_FOUND_ASSET_NAME, null) ?: return null
        return AppUpdater.UpdateInfo(
            tag,
            version,
            url,
            name,
            prefs.getString(KEY_FOUND_SHA256, null),
            notesFor(version),
        )
    }

    /** Forgets the recorded found update (it is installed or superseded). */
    fun clearFoundUpdate() {
        prefs.edit()
            .remove(KEY_FOUND_TAG)
            .remove(KEY_FOUND_VERSION)
            .remove(KEY_FOUND_ASSET_URL)
            .remove(KEY_FOUND_ASSET_NAME)
            .remove(KEY_FOUND_SHA256)
            .apply()
    }

    private fun putOrRemove(key: String, value: String?) {
        val edit = prefs.edit()
        if (value == null) edit.remove(key) else edit.putString(key, value)
        edit.apply()
    }

    private companion object {
        const val KEY_LAST_AUTO_CHECK_MS = "update_exp_last_auto_check_ms"
        const val KEY_ANNOUNCED_VERSION = "update_exp_announced_version"
        const val KEY_SNOOZED_VERSION = "update_exp_snoozed_version"
        const val KEY_NOTIF_PERMISSION_REQUESTED = "update_exp_notif_permission_requested"
        const val KEY_SETTLED_VERSION = "update_exp_settled_version"
        const val KEY_OWN_FETCH_ATTEMPTED_VERSION = "update_exp_own_fetch_attempted_version"
        const val KEY_SELF_CHECKED_VERSION = "update_exp_self_checked_version"
        const val KEY_BACKGROUND_START_REFUSED_VERSION = "update_exp_background_refused_version"
        const val KEY_NOTES_VERSION = "update_exp_notes_version"
        const val KEY_NOTES_BODY = "update_exp_notes_body"
        const val KEY_FOUND_TAG = "update_exp_found_tag"
        const val KEY_FOUND_VERSION = "update_exp_found_version"
        const val KEY_FOUND_ASSET_URL = "update_exp_found_asset_url"
        const val KEY_FOUND_ASSET_NAME = "update_exp_found_asset_name"
        const val KEY_FOUND_SHA256 = "update_exp_found_sha256"
    }
}
