package com.flowdictation.android

import java.io.ByteArrayInputStream
import java.io.File
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import java.security.Principal
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import javax.security.auth.x500.X500Principal
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WS0 (2.3.14 cleanup): the end-to-end updater guard that would have
 * caught the 2.3.12 self-locking updater.
 *
 * In 2.3.12 the downloader wrote `flow-update-<version>.apk` while
 * UpdateInstallActivity's whitelist was
 * `Regex("flow-update-[a-f0-9-]+\\.apk")`: the dots in every version
 * failed the hex class, updateFile() returned null, and every user got
 * "The update file is no longer available." — the updater could install
 * nothing, including its own fix. 2.3.13 fixed the rule by sharing one
 * name rule ([UpdateApkDownload.isUpdateFileName]) between the producer
 * ([UpdateApkDownload.fileNameFor]) and the install screen, and
 * UpdateApkDownloadR2Test pins pieces of it. This test composes the
 * whole real path in order — release parse/selection/trust, download to
 * the real file name, then the install screen's own acceptance checks —
 * so a future divergence between any two of those seams fails here even
 * if each piece still passes in isolation.
 *
 * AppUpdater itself is Android-bound (Context/Handler/JSONObject), so
 * step 1 composes the same pure seams its parseRelease() composes, in
 * the same order and with the same arguments: AppUpdateVersion.parse,
 * AppUpdateAssetSelection.selectAssetName, and
 * AppUpdatePublicSource.isTrustedAssetUrl. Lives in the github-only
 * test source set: the Play flavour has no updater at all.
 */
class UpdaterEndToEndTest {

    @Test fun releaseParseDownloadAndInstallScreenAcceptanceComposeEndToEnd() {
        val version = "2.3.14"
        val tag = "android-v$version"

        // 1. RELEASE PARSE — the pure seams AppUpdater.parseRelease uses.
        assertNotNull(AppUpdateVersion.parse(version))
        val availableNames = setOf(
            "Flow-Dictation-$version-arm64-v8a.apk",
            "Flow-Dictation-$version-universal.apk",
            "Flow-Dictation-$version-arm64-v8a.apk.sha256",
            "Flow-Dictation-$version-arm64-v8a.build.txt",
            "Flow-Dictation-$version-universal.apk.sha256",
            "Flow-Dictation-$version-universal.build.txt",
        )
        val assetName = AppUpdateAssetSelection.selectAssetName(
            version,
            listOf("arm64-v8a"),
            availableNames,
        )
        assertEquals("Flow-Dictation-$version-arm64-v8a.apk", assetName)
        val assetUrl =
            "https://github.com/joenayer/flow-releases/releases/download/$tag/$assetName"
        assertTrue(AppUpdatePublicSource.isTrustedAssetUrl(assetUrl, tag, assetName!!))

        inFolder { folder ->
            // AppUpdater downloads into File(filesDir, "updates"); the
            // install screen looks in that same directory.
            val updatesDir = File(folder, "updates")

            // 2. DOWNLOAD TO THE REAL FILENAME — the trust lambda is the
            // real allowlist composed exactly as AppUpdater composes it.
            val servedBytes = "fake-apk-bytes-for-the-2.3.14-end-to-end-test".toByteArray()
            val response = FakeResponse(200, servedBytes)
            val downloader = UpdateApkDownload(openHttps = { response.connection(it) })
            val target = File(updatesDir, UpdateApkDownload.fileNameFor(version))
            val digest = downloader.download(
                assetUrl,
                { address ->
                    AppUpdatePublicSource.isTrustedAssetUrl(address, tag, assetName)
                },
                target,
                expectedSha256 = sha256(servedBytes),
            )
            assertEquals(sha256(servedBytes), digest)
            assertEquals("flow-update-2.3.14.apk", target.name)
            assertArrayEquals(servedBytes, target.readBytes())

            // 3. INSTALL-SCREEN ACCEPTANCE — exactly the checks
            // UpdateInstallActivity.updateFile() performs on the name
            // carried in EXTRA_APK_PATH (AppUpdater puts apk.name there):
            // the shared name rule, the canonical parent being the
            // updates directory, and the file existing. The first of
            // these is the assertion that FAILS on the 2.3.12 name-rule
            // pair (hex-class whitelist vs dotted version file name).
            val name = target.name
            assertTrue(UpdateApkDownload.isUpdateFileName(name))
            val directory = updatesDir.canonicalFile
            val file = File(directory, name).canonicalFile
            assertEquals(directory, file.parentFile)
            assertTrue(file.isFile)
            assertEquals(target.canonicalFile, file)
        }
    }

    @Test fun fileNameForOutputsAlwaysSatisfyTheInstallScreenNameRule() {
        // Every name the producer can make must be a name the install
        // screen accepts — for one-, two- and three-component versions
        // and for multi-digit components.
        for (version in listOf("2.3.14", "2.4", "3.0.0", "10.20.30")) {
            val name = UpdateApkDownload.fileNameFor(version)
            assertEquals("flow-update-$version.apk", name)
            assertTrue(
                "fileNameFor($version) = $name must satisfy isUpdateFileName",
                UpdateApkDownload.isUpdateFileName(name),
            )
        }
    }

    @Test fun installScreenNameRuleRejectsNearMissNames() {
        assertFalse(UpdateApkDownload.isUpdateFileName("flow-update-2.3.14.apk "))
        assertFalse(UpdateApkDownload.isUpdateFileName("../flow-update-2.3.14.apk"))
        assertFalse(UpdateApkDownload.isUpdateFileName("flow-update-2.3.14-beta.apk"))
        assertFalse(UpdateApkDownload.isUpdateFileName("flow-update-.apk"))
        assertFalse(UpdateApkDownload.isUpdateFileName("flow-update-2..3.apk"))
        assertFalse(UpdateApkDownload.isUpdateFileName("other-2.3.14.apk"))
        assertFalse(UpdateApkDownload.isUpdateFileName("flow-update-2.3.14.zip"))
    }

    private fun inFolder(block: (File) -> Unit) {
        val folder = Files.createTempDirectory("flow-update-e2e-test").toFile()
        try { block(folder) } finally { folder.deleteRecursively() }
    }

    private fun sha256(input: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(input)
        .joinToString("") { "%02x".format(it) }

    /**
     * Minimal fake connection serving one fixed response; equivalent of
     * UpdateApkDownloadR2Test's private FakeResponse (not reusable from
     * here, so written out again for this file).
     */
    private class FakeResponse(
        private val code: Int,
        private val body: ByteArray,
        private val headers: Map<String, String> = emptyMap(),
        contentLength: Long = body.size.toLong(),
    ) {
        private val declaredLength = contentLength

        fun connection(url: URL): HttpsURLConnection {
            return object : HttpsURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy(): Boolean = false
                override fun getResponseCode(): Int = code
                override fun getInputStream() = ByteArrayInputStream(body)
                override fun getHeaderField(name: String?): String? = when {
                    name == null -> null
                    name.equals("Content-Length", ignoreCase = true) -> declaredLength.toString()
                    else -> headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
                }
                override fun getCipherSuite(): String = "TLS_FAKE_WITH_NULL_NULL"
                override fun getLocalCertificates(): Array<Certificate>? = null
                override fun getServerCertificates(): Array<Certificate> = emptyArray()
                override fun getPeerPrincipal(): Principal = X500Principal("CN=fake")
                override fun getLocalPrincipal(): Principal? = null
            }
        }
    }
}
