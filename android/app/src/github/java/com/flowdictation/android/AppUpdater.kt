package com.flowdictation.android

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.lang.ref.WeakReference
import java.net.URL
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection

/** Checks public GitHub releases and installs only a verified, newer Flow Preview APK. */
class AppUpdater(context: Context) {
    private val appContext = context.applicationContext

    data class UpdateInfo internal constructor(
        val tagName: String,
        val versionName: String,
        val assetUrl: String,
        internal val assetName: String,
        internal val expectedSha256: String? = null,
        /** The release's notes body, when the release carried one (2.3.20: What's New). */
        val releaseNotes: String? = null,
    )

    sealed class CheckResult {
        data class Available(val update: UpdateInfo) : CheckResult()
        data object UpToDate : CheckResult()
        /** The repository needs GitHub access; the releases page has been opened. */
        data object BrowserFallback : CheckResult()
        data class Failed(val message: String) : CheckResult()
    }

    sealed class InstallResult {
        data object Started : InstallResult()
        /**
         * BUG-9: the download finished and verified, but no install was
         * launched (the activity was unfocused and no notification could
         * be shown, or opening the install step failed). The verified
         * file is kept, so this is not a failure: reopening the app and
         * checking again offers the install without re-downloading.
         */
        data class Ready(val message: String) : InstallResult()
        data class Failed(val message: String) : InstallResult()
    }

    /** The callback always runs on the main thread. This method performs all network work in the background. */
    fun checkForUpdates(activity: Activity, callback: (CheckResult) -> Unit) {
        performCheck(WeakReference(activity), silent = false, callback)
    }

    /**
     * The automatic check's entry point (2.3.20): the same release
     * check, but with no activity and no browser fallback — a 401/404
     * reports Failed like any other HTTP error, and nothing opens.
     * The callback always runs on the main thread.
     */
    fun checkForUpdatesSilently(callback: (CheckResult) -> Unit) {
        performCheck(null, silent = true, callback)
    }

    private fun performCheck(
        activityRef: WeakReference<Activity>?,
        silent: Boolean,
        callback: (CheckResult) -> Unit,
    ) {
        io.execute {
            val result = try {
                checkReleases()
            } catch (e: HttpStatusException) {
                if (!silent && (e.statusCode == 401 || e.statusCode == 404)) CheckResult.BrowserFallback
                else CheckResult.Failed("Could not check for updates. Try again later.")
            } catch (_: Exception) {
                CheckResult.Failed("Could not check for updates. Check your connection and try again.")
            }
            main.post {
                if (result == CheckResult.BrowserFallback) openReleasesPage(activityRef?.get())
                callback(result)
            }
        }
    }

    /**
     * Fetches one release's notes body by tag (2.3.20 What's New
     * fallback: the running version's own release, when an update was
     * installed without the in-app flow caching its notes). The
     * callback runs on the main thread with the body, or null on any
     * failure — HTTP status, parse, or an untrusted tag shape. Same
     * releases API as the check; no new endpoint family.
     */
    fun fetchReleaseNotes(tagName: String, callback: (String?) -> Unit) {
        io.execute {
            val notes = try {
                if (!tagName.matches(RELEASE_TAG_FORMAT)) {
                    null
                } else {
                    val body = githubGet("$RELEASES_API_URL/tags/$tagName", MAX_JSON_BYTES)
                    JSONObject(body).optString("body").takeIf { it.isNotBlank() }
                }
            } catch (_: Exception) {
                null
            }
            main.post { callback(notes) }
        }
    }

    /**
     * Posts the "update available" notification (2.3.20): channel
     * "App updates", tapping it opens MainActivity, whose resume
     * offers the same update. Returns false — silently, no toast —
     * when the notification cannot be shown (permission not granted
     * on API 33+, notifications off, channel blocked), so a caller in
     * a service context can leave the announcement to the in-app
     * pop-up instead.
     */
    fun announceUpdateAvailable(update: UpdateInfo): Boolean {
        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return false
        if (Build.VERSION.SDK_INT >= 33 &&
            appContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        manager.createNotificationChannel(
            NotificationChannel(AVAILABLE_CHANNEL, "App updates", NotificationManager.IMPORTANCE_DEFAULT),
        )
        if (!manager.areNotificationsEnabled() ||
            manager.getNotificationChannel(AVAILABLE_CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE
        ) {
            return false
        }
        val openApp = Intent(appContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val immutable = if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        val pending = PendingIntent.getActivity(
            appContext,
            AVAILABLE_REQUEST,
            openApp,
            PendingIntent.FLAG_UPDATE_CURRENT or immutable,
        )
        val notification = Notification.Builder(appContext, AVAILABLE_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_wren)
            .setContentTitle("${Brand.NAME} ${update.versionName} is available")
            .setContentText("Tap to download and install the update.")
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        manager.notify(AVAILABLE_NOTIFICATION_ID, notification)
        return true
    }

    /** Call after the user chooses to install an available update. */
    fun downloadAndInstall(
        activity: Activity,
        update: UpdateInfo,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        callback: (InstallResult) -> Unit,
    ) {
        val activityRef = WeakReference(activity)
        io.execute {
            var lastProgressAt = 0L
            val result = try {
                val directory = File(appContext.filesDir, UPDATE_DIRECTORY).apply { mkdirs() }
                check(directory.isDirectory) { "Could not prepare update storage." }
                // M2-01: a stable, version-keyed name, so an interrupted
                // download is resumed by the next attempt instead of
                // restarting from byte zero. Other versions' files are
                // cleared here — a different version's partial is never
                // resumed — and an interruption below keeps this version's
                // partial. Only a file that fails verification is deleted.
                val apk = File(directory, UpdateApkDownload.fileNameFor(update.versionName))
                directory.listFiles()?.forEach { sibling ->
                    if (sibling != apk && sibling.name.startsWith("flow-update-") &&
                        sibling.name.endsWith(".apk")
                    ) {
                        sibling.delete()
                    }
                }
                try {
                    val digest = UpdateApkDownload().download(
                        update.assetUrl,
                        { address ->
                            AppUpdatePublicSource.isTrustedAssetUrl(address, update.tagName, update.assetName)
                        },
                        apk,
                        update.expectedSha256,
                    ) { done, total ->
                        val now = SystemClock.elapsedRealtime()
                        if (done == total || now - lastProgressAt >= PROGRESS_INTERVAL_MS) {
                            lastProgressAt = now
                            main.post { onProgress(done, total) }
                        }
                    }
                    try {
                        UpdateApkVerifier.verify(appContext, apk, update, digest)
                        check(update.expectedSha256 == null || digest.equals(update.expectedSha256, ignoreCase = true)) {
                            "The update file does not match GitHub's published SHA-256 digest."
                        }
                    } catch (e: Exception) {
                        // Verification is the only trust gate, and it is
                        // fail-closed: a file that fails it is deleted,
                        // exactly as before resumable downloads.
                        apk.delete()
                        throw e
                    }
                    // GAP-5: record the version about to be installed
                    // before the install session starts, so MainActivity
                    // can confirm the update after the install — the flag
                    // survives the process death a successful self-update
                    // causes. It is cleared on every failure path, on the
                    // BUG-9 ready paths (where no install was launched),
                    // and by MainActivity once the notice has shown.
                    UpdateInstallActivity.recordPendingUpdateVersion(appContext, update.versionName)
                    // 2.3.20: the same moment caches the release notes
                    // alongside the pending version, so the post-install
                    // notice can show What's New. (A check that found
                    // the update already cached them; this covers the
                    // manual About flow reaching install directly.)
                    update.releaseNotes?.takeIf { it.isNotBlank() }?.let { notes ->
                        UpdateExperienceState(appContext).cacheNotes(update.versionName, notes)
                    }
                    val launch = Intent(appContext, UpdateInstallActivity::class.java)
                        .putExtra(UpdateInstallActivity.EXTRA_APK_PATH, apk.name)
                        .putExtra(UpdateInstallActivity.EXTRA_SHA256, digest)
                        .putExtra(UpdateInstallActivity.EXTRA_VERSION_NAME, update.versionName)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    main.post {
                        try {
                            val liveActivity = activityRef.get()
                            if (liveActivity != null && !liveActivity.isFinishing && liveActivity.hasWindowFocus()) {
                                launch.removeFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                liveActivity.startActivity(launch)
                                callback(InstallResult.Started)
                            } else if (UpdateInstallActivity.notifyUpdateReady(appContext, launch)) {
                                callback(InstallResult.Started)
                            } else {
                                // BUG-9: no install was launched, but the
                                // download finished and verified — deleting
                                // it here threw away that work over a
                                // rotation or a brief switch away. Keep the
                                // verified, version-keyed file: the next
                                // check finds it and offers the install
                                // without re-downloading (UpdateApkDownload
                                // returns a file matching the published
                                // SHA-256 with no network call, and a kept
                                // partial resumes). Deletion stays reserved
                                // for verification failures, above. The
                                // GAP-5 flag is cleared: it means an install
                                // of this version was launched, and this
                                // path launched none. When the kept file is
                                // picked up later, that attempt records the
                                // flag again before its own launch.
                                UpdateInstallActivity.clearPendingUpdateVersion(appContext)
                                callback(InstallResult.Ready("The update is downloaded and ready. Reopen ${Brand.NAME} to install it."))
                            }
                        } catch (_: Exception) {
                            // BUG-9: opening the install step failed; the
                            // verified download did not. Keep the file and
                            // clear the GAP-5 flag, exactly as on the
                            // no-notification path above — a later check
                            // offers the install from the kept file.
                            UpdateInstallActivity.clearPendingUpdateVersion(appContext)
                            callback(InstallResult.Ready("Android could not open the install step. The update is downloaded and ready. Reopen ${Brand.NAME} to install it."))
                        }
                    }
                    return@execute
                } catch (e: Exception) {
                    // No delete here: a download interruption keeps the
                    // partial for resume (M2-01). Verification failures
                    // deleted the file in their own guard above. BUG-9:
                    // install-launch failures in the main-thread block no
                    // longer delete it either — the verified file is kept
                    // and reported as ready to install.
                    throw e
                }
            } catch (e: Exception) {
                InstallResult.Failed(e.message?.takeIf { it.isNotBlank() } ?: "The update could not be installed.")
            }
            main.post { callback(result) }
        }
    }

    private fun checkReleases(): CheckResult {
        val current = UpdateApkVerifier.installedVersion(appContext)
        val releases = mutableListOf<Release>()
        var hasMorePages = false
        for (page in 1..MAX_RELEASE_PAGES) {
            val body = githubGet(
                "$RELEASES_API_URL?per_page=$RELEASES_PER_PAGE&page=$page",
                MAX_JSON_BYTES,
            )
            val array = JSONArray(body)
            for (index in 0 until array.length()) parseRelease(array.optJSONObject(index))?.let(releases::add)
            if (array.length() < RELEASES_PER_PAGE) {
                hasMorePages = false
                break
            }
            hasMorePages = true
        }
        if (hasMorePages) return CheckResult.Failed("Could not check for updates. The release list is too long to check safely.")

        if (AppUpdateVersion.parse(current.versionName) == null) {
            return CheckResult.Failed("This ${Brand.NAME} version cannot be compared with the releases.")
        }
        val newer = AppUpdateVersion.newestAfter(
            current.versionName,
            releases.map { it.versionName to it },
        )
            ?: return CheckResult.UpToDate
        return newer.update?.let { CheckResult.Available(it) }
            ?: CheckResult.Failed("A newer GitHub release is listed, but its update file is not available yet.")
    }

    private fun parseRelease(json: JSONObject?): Release? {
        if (json == null) return null
        val tag = json.optString("tag_name")
        val versionText = tag.removePrefix("android-v")
        if (!tag.startsWith("android-v")) return null
        if (AppUpdateVersion.parse(versionText) == null) return null
        val assets = json.optJSONArray("assets") ?: return Release(versionText, null)
        val availableNames = buildSet {
            for (index in 0 until assets.length()) {
                assets.optJSONObject(index)?.optString("name")?.takeIf(String::isNotBlank)?.let(::add)
            }
        }
        val expectedName = AppUpdateAssetSelection.selectAssetName(
            versionText,
            Build.SUPPORTED_ABIS.toList(),
            availableNames,
        ) ?: return Release(versionText, null)
        for (index in 0 until assets.length()) {
            val asset = assets.optJSONObject(index) ?: continue
            if (asset.optString("name") != expectedName) continue
            val url = asset.optString("browser_download_url")
            if (!AppUpdatePublicSource.isTrustedAssetUrl(url, tag, expectedName)) return Release(versionText, null)
            val digest = if (asset.isNull("digest")) null else asset.optString("digest")
            val expectedSha256 = when {
                digest == null -> null
                digest.matches(Regex("sha256:[a-fA-F0-9]{64}")) -> digest.substringAfter(':')
                else -> return Release(versionText, null)
            }
            val notes = json.optString("body").takeIf { it.isNotBlank() }
            return Release(
                versionText,
                UpdateInfo(tag, versionText, url, expectedName, expectedSha256, notes),
            )
        }
        return Release(versionText, null)
    }

    private fun githubGet(address: String, maxBytes: Long): String {
        val parsed = URL(address)
        check(parsed.protocol == "https" && parsed.host == "api.github.com") { "Unsupported update address." }
        val connection = parsed.openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            connection.setRequestProperty("User-Agent", "Flow-Android-Updater")
            val code = connection.responseCode
            if (code != 200) throw HttpStatusException(code)
            val deadline = SystemClock.elapsedRealtime() + API_REQUEST_TIMEOUT_MS
            return connection.inputStream.use { readTextBounded(it, connection.contentLengthLong, maxBytes, deadline) }
        } finally {
            connection.disconnect()
        }
    }

    private fun readTextBounded(input: InputStream, expected: Long, limit: Long, deadline: Long): String {
        check(expected <= limit) { "The GitHub response is too large." }
        val bytes = input.readBytesBounded(limit, deadline)
        check(bytes.isNotEmpty() && (expected < 0 || bytes.size.toLong() == expected)) {
            "The GitHub response was incomplete."
        }
        return bytes.toString(Charsets.UTF_8)
    }

    private fun InputStream.readBytesBounded(limit: Long, deadline: Long): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var count = 0L
        while (true) {
            check(SystemClock.elapsedRealtime() <= deadline) { "GitHub took too long to respond." }
            val read = read(buffer)
            if (read < 0) break
            if (read == 0) continue
            count += read
            check(count <= limit) { "The GitHub response is too large." }
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    private fun openReleasesPage(activity: Activity?) {
        if (activity == null || activity.isFinishing) return
        runCatching {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(RELEASES_PAGE)))
        }
    }

    private data class Release(val versionName: String, val update: UpdateInfo?)
    private class HttpStatusException(val statusCode: Int) : Exception()

    companion object {
        const val RELEASES_PAGE = AppUpdatePublicSource.RELEASES_PAGE
        private const val OWNER = AppUpdatePublicSource.OWNER
        private const val REPO = AppUpdatePublicSource.REPO
        internal const val RELEASES_API_URL = AppUpdatePublicSource.RELEASES_API_URL
        private const val UPDATE_DIRECTORY = "updates"

        private const val RELEASES_PER_PAGE = 100
        private const val MAX_RELEASE_PAGES = 5
        private const val MAX_JSON_BYTES = 2L * 1024 * 1024
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 20_000
        private const val API_REQUEST_TIMEOUT_MS = 45_000L
        private const val PROGRESS_INTERVAL_MS = 400L
        private const val AVAILABLE_CHANNEL = "flow_update_available"
        private const val AVAILABLE_NOTIFICATION_ID = 8207
        private const val AVAILABLE_REQUEST = 8208
        private val RELEASE_TAG_FORMAT = Regex("android-v[0-9A-Za-z.+\\-]+")
        private val io = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "flow-update").apply { isDaemon = true } }
        private val main = Handler(Looper.getMainLooper())

    }
}
