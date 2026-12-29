package com.flowdictation.android

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

/**
 * Downloads the update APK with the model downloader's resume discipline
 * (M2-01, mirroring ModelImportDownload.downloadPinned):
 *
 * - The caller supplies a stable, version-keyed [target]; a partial file
 *   left by an interrupted attempt is resumed with a `Range` request and
 *   a strictly validated `Content-Range`. A server that ignores Range
 *   (200) restarts the file cleanly from byte zero; an invalid resume
 *   response (or 416) deletes the partial and errors plainly.
 * - Interruption keeps the partial: the bytes on disk are the resume
 *   source for the next attempt.
 * - The returned SHA-256 digest covers the whole file, resumed prefix
 *   included. This class is not a trust gate: the caller verifies the
 *   file (UpdateApkVerifier + the release's published SHA-256) and
 *   deletes it when verification fails, exactly as before.
 * - A file that already matches the published SHA-256 returns with no
 *   network call at all.
 */
class UpdateApkDownload(
    private val openHttps: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection },
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    fun download(
        startUrl: String,
        isTrusted: (String) -> Boolean,
        target: File,
        expectedSha256: String? = null,
        progress: (Long, Long) -> Unit = { _, _ -> },
    ): String {
        target.parentFile?.mkdirs()
        if (target.length() > MAX_APK_BYTES) target.delete()
        if (expectedSha256 != null && target.isFile && target.length() in 1..MAX_APK_BYTES) {
            val existing = fileSha256(target)
            if (existing.equals(expectedSha256, ignoreCase = true)) return existing
        }
        val startedAt = nowMs()
        var address = URL(startUrl)
        repeat(MAX_REDIRECTS + 1) { hop ->
            check(isTrusted(address.toString())) { "The update download address is not trusted." }
            val connection = openHttps(address)
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = CONNECT_TIMEOUT_MS
                connection.readTimeout = READ_TIMEOUT_MS
                connection.setRequestProperty("Accept", "application/octet-stream")
                connection.setRequestProperty("User-Agent", "Flow-Android-Updater")
                val offset = target.length()
                if (offset > 0) connection.setRequestProperty("Range", "bytes=$offset-")
                when (val code = connection.responseCode) {
                    200 -> {
                        val length = connection.contentLengthLong
                        check(length == -1L || length in 1..MAX_APK_BYTES) {
                            "The update file is missing or too large."
                        }
                        return connection.inputStream.use { input ->
                            copyApk(input, target, append = false, total = length, startedAt, progress)
                        }
                    }
                    206 -> {
                        val parsed = connection.getHeaderField("Content-Range")
                            ?.let { Regex("^bytes (\\d+)-(\\d+)/(\\d+)$").matchEntire(it) }
                        val rangeStart = parsed?.groupValues?.get(1)?.toLongOrNull()
                        val rangeEnd = parsed?.groupValues?.get(2)?.toLongOrNull()
                        val rangeTotal = parsed?.groupValues?.get(3)?.toLongOrNull()
                        val validRange = rangeStart != null && rangeEnd != null && rangeTotal != null &&
                            rangeStart == offset && rangeEnd >= rangeStart &&
                            rangeEnd == rangeTotal - 1 && rangeTotal in 1..MAX_APK_BYTES
                        if (!validRange) {
                            target.delete()
                            error("The update server returned an invalid resume response. Try again.")
                        }
                        return connection.inputStream.use { input ->
                            copyApk(input, target, append = offset > 0, total = rangeTotal!!, startedAt, progress)
                        }
                    }
                    301, 302, 303, 307, 308 -> {
                        check(hop < MAX_REDIRECTS) { "Too many update download redirects." }
                        val location = connection.getHeaderField("Location")
                            ?: error("The update download link is incomplete.")
                        address = URL(address, location)
                    }
                    416 -> {
                        target.delete()
                        error("The saved partial download could not be resumed. Tap again to start a fresh download.")
                    }
                    else -> error("GitHub could not provide the update file (HTTP $code).")
                }
            } finally {
                connection.disconnect()
            }
        }
        error("Could not download the update file.")
    }

    /**
     * Streams [input] into [target], appending when [append] (the prior
     * bytes are re-fed into the digest first, so the returned SHA-256
     * covers the whole file). A short body fails as incomplete and the
     * partial stays on disk for the next attempt.
     */
    private fun copyApk(
        input: InputStream,
        target: File,
        append: Boolean,
        total: Long,
        startedAt: Long,
        progress: (Long, Long) -> Unit,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        var count = 0L
        if (append) {
            count = target.length()
            target.inputStream().use { old ->
                val prior = ByteArray(64 * 1024)
                while (true) {
                    val read = old.read(prior)
                    if (read < 0) break
                    if (read > 0) digest.update(prior, 0, read)
                }
            }
        }
        val bytes = ByteArray(64 * 1024)
        (if (append) FileOutputStream(target, true) else target.outputStream()).buffered().use { output ->
            while (true) {
                check(nowMs() - startedAt <= DOWNLOAD_TIMEOUT_MS) {
                    "The update download took too long. Try again on a stronger connection."
                }
                val read = input.read(bytes)
                if (read < 0) break
                if (read == 0) continue
                count += read
                check(count <= MAX_APK_BYTES) { "The update file is too large." }
                check(target.usableSpace > read + MIN_FREE_SPACE_BYTES) {
                    "There is not enough free space for the update."
                }
                output.write(bytes, 0, read)
                digest.update(bytes, 0, read)
                progress(count, total)
            }
        }
        check(total < 0 || count == total) { "The update download is incomplete. Try again." }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        /**
         * The stable per-version update file name (M2-01): keying the
         * file to the version is what makes a kept partial resumable
         * only for that version. Lives here, not on AppUpdater, so the
         * naming rule stays JVM-testable. Every name [fileNameFor]
         * produces satisfies [isUpdateFileName].
         */
        fun fileNameFor(versionName: String): String = "flow-update-$versionName.apk"

        /**
         * The one name rule for update files, shared by the producer
         * ([fileNameFor]) and the install screen's whitelist: a version
         * is digits and dots only — no separators, no empty components,
         * so no traversal segment can hide in an accepted name.
         */
        fun isUpdateFileName(name: String): Boolean = UPDATE_FILE_NAME.matches(name)

        private val UPDATE_FILE_NAME = Regex("flow-update-[0-9]+(?:\\.[0-9]+)*\\.apk")

        private const val MAX_APK_BYTES = 300L * 1024 * 1024
        private const val MIN_FREE_SPACE_BYTES = 32L * 1024 * 1024
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 20_000
        private const val DOWNLOAD_TIMEOUT_MS = 5 * 60 * 1000L
        private const val MAX_REDIRECTS = 5

        private fun fileSha256(file: File): String {
            val hash = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read > 0) hash.update(buffer, 0, read)
                }
            }
            return hash.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
