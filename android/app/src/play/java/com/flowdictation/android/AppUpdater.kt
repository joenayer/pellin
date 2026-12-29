package com.flowdictation.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import java.lang.ref.WeakReference

/**
 * Play Store flavor: updates are delivered by Google Play, so there is no
 * in-app updater. This stub keeps the exact public API of the GitHub
 * flavor's AppUpdater so SettingsActivity compiles and behaves the same in
 * both flavors: "Check for updates" opens this app's Play Store listing
 * (the Play counterpart of the GitHub flavor's releases-page fallback) and
 * reports BrowserFallback. No update machinery, no install permission, and
 * no install components exist in this flavor.
 */
class AppUpdater(context: Context) {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    data class UpdateInfo internal constructor(
        val tagName: String,
        val versionName: String,
        val assetUrl: String,
        internal val assetName: String,
        internal val expectedSha256: String? = null,
        /** Kept for API parity with the GitHub flavour; always null here. */
        val releaseNotes: String? = null,
    )

    sealed class CheckResult {
        data class Available(val update: UpdateInfo) : CheckResult()
        data object UpToDate : CheckResult()
        /** The Play Store listing has been opened; updates live there. */
        data object BrowserFallback : CheckResult()
        data class Failed(val message: String) : CheckResult()
    }

    sealed class InstallResult {
        data object Started : InstallResult()
        /** BUG-9: kept for API parity with the GitHub flavour; never returned here. */
        data class Ready(val message: String) : InstallResult()
        data class Failed(val message: String) : InstallResult()
    }

    /** The callback always runs on the main thread. */
    fun checkForUpdates(activity: Activity, callback: (CheckResult) -> Unit) {
        val activityRef = WeakReference(activity)
        val result = try {
            openPlayStoreListing(activityRef.get())
            CheckResult.BrowserFallback
        } catch (_: Exception) {
            CheckResult.Failed("Updates for this version are delivered by Google Play.")
        }
        main.post { callback(result) }
    }

    /**
     * The automatic check's entry point, kept for API parity: Play
     * handles updates, so the silent check opens nothing and reports
     * UpToDate — the shared auto-check machinery stays inert.
     */
    fun checkForUpdatesSilently(callback: (CheckResult) -> Unit) {
        main.post { callback(CheckResult.UpToDate) }
    }

    /** API parity: no in-app machinery exists to fetch release notes with. */
    fun fetchReleaseNotes(tagName: String, callback: (String?) -> Unit) {
        main.post { callback(null) }
    }

    /** API parity: no update notification is ever posted in this flavor. */
    fun announceUpdateAvailable(update: UpdateInfo): Boolean = false

    /** Unreachable in this flavor: checkForUpdates never reports Available. */
    fun downloadAndInstall(
        activity: Activity,
        update: UpdateInfo,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        callback: (InstallResult) -> Unit,
    ) {
        main.post {
            callback(InstallResult.Failed("Updates for this version are delivered by Google Play."))
        }
    }

    private fun openPlayStoreListing(activity: Activity?) {
        val host: Context = activity ?: appContext
        val packageId = appContext.packageName
        fun intent(uri: String): Intent {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri))
            if (host !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return intent
        }
        val opened = runCatching { host.startActivity(intent("market://details?id=$packageId")) }.isSuccess ||
            runCatching {
                host.startActivity(intent("https://play.google.com/store/apps/details?id=$packageId"))
            }.isSuccess
        check(opened) { "Could not open the Play Store listing." }
    }
}
