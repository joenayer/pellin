package com.flowdictation.android

import java.io.ByteArrayInputStream
import java.io.File
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import java.security.Principal
import java.security.cert.Certificate
import java.util.ArrayDeque
import javax.net.ssl.HttpsURLConnection
import javax.security.auth.x500.X500Principal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M2-01: the GitHub-flavour update download resumes like the model
 * downloader. Harness mirrors ModelImportDownloadTest's fake connections.
 * Lives in the github-only test source set: the Play flavour has no
 * updater at all and must not gain one.
 */
class UpdateApkDownloadR2Test {
    private val bytes = "abcdef".toByteArray()
    private val digest get() = sha256(bytes)
    private val url = "https://github.com/joenayer/flow-releases/releases/download/android-v2.3.12/Flow.apk"
    private val trustAll: (String) -> Boolean = { true }

    @Test fun interruptedDownloadResumesWithExactByteRangeAndKeepsPartial() = inFolder { folder ->
        val target = File(folder, UpdateApkDownload.fileNameFor("2.3.12"))
        val first = FakeResponse(200, bytes.copyOfRange(0, 3), contentLength = bytes.size.toLong())
        val resumed = FakeResponse(206, bytes.copyOfRange(3, 6), mapOf("Content-Range" to "bytes 3-5/6"), 3)
        val calls = ArrayDeque(listOf(first, resumed))
        val downloader = UpdateApkDownload(openHttps = { requested -> calls.removeFirst().connection(requested) })

        try {
            downloader.download(url, trustAll, target)
            throw AssertionError("Short first response should be rejected as incomplete")
        } catch (failure: IllegalStateException) {
            assertTrue(failure.message.orEmpty().contains("incomplete"))
        }
        // The interruption kept the partial — that is the point of M2-01.
        assertEquals("abc", target.readText())

        assertEquals(digest, downloader.download(url, trustAll, target))
        assertEquals("bytes=3-", resumed.requestedRange)
        assertEquals("abcdef", target.readText())
        assertTrue(calls.isEmpty())
    }

    @Test fun serverThatIgnoresRangeRestartsFromByteZero() = inFolder { folder ->
        val target = File(folder, "flow-update-2.3.12.apk").apply { writeBytes("abc".toByteArray()) }
        val response = FakeResponse(200, bytes, contentLength = bytes.size.toLong())
        val downloader = UpdateApkDownload(openHttps = { response.connection(it) })

        assertEquals(digest, downloader.download(url, trustAll, target))
        assertEquals("bytes=3-", response.requestedRange)
        assertEquals("abcdef", target.readText())
    }

    @Test fun completeVerifiedFileReturnsWithoutOpeningNetwork() = inFolder { folder ->
        val target = File(folder, "flow-update-2.3.12.apk").apply { writeBytes(bytes) }
        var calls = 0
        val downloader = UpdateApkDownload(openHttps = {
            calls++
            throw AssertionError("A verified complete file should not need a request")
        })

        assertEquals(digest, downloader.download(url, trustAll, target, expectedSha256 = digest))
        assertEquals(0, calls)
    }

    @Test fun partialForAnotherVersionIsNeverResumed() = inFolder { folder ->
        // Version A's kept partial sits in the same updates directory.
        val other = File(folder, UpdateApkDownload.fileNameFor("2.3.11")).apply { writeBytes("abc".toByteArray()) }
        val target = File(folder, UpdateApkDownload.fileNameFor("2.3.12"))
        assertTrue(UpdateApkDownload.fileNameFor("2.3.11") != UpdateApkDownload.fileNameFor("2.3.12"))
        val response = FakeResponse(200, bytes, contentLength = bytes.size.toLong())
        val downloader = UpdateApkDownload(openHttps = { response.connection(it) })

        assertEquals(digest, downloader.download(url, trustAll, target))
        // B's download started from byte zero: no Range was sent for it,
        // and A's partial was left exactly as it was.
        assertNull(response.requestedRange)
        assertEquals("abcdef", target.readText())
        assertEquals("abc", other.readText())
    }

    @Test fun resumedBytesYieldTheWholeFileDigestForTheCallersTrustGate() = inFolder { folder ->
        // The caller (UpdateApkVerifier + the published SHA-256) is the
        // only trust gate and deletes on failure; that gate is meaningful
        // only if the returned digest covers the resumed prefix too. Here
        // the resumed file's bytes are wrong, so the returned digest must
        // NOT equal the published one.
        val target = File(folder, "flow-update-2.3.12.apk").apply { writeBytes("abc".toByteArray()) }
        val response = FakeResponse(206, "XYZ".toByteArray(), mapOf("Content-Range" to "bytes 3-5/6"), 3)
        val downloader = UpdateApkDownload(openHttps = { response.connection(it) })

        val returned = downloader.download(url, trustAll, target, expectedSha256 = digest)
        assertEquals(sha256("abcXYZ".toByteArray()), returned)
        assertFalse(returned == digest)
    }

    @Test fun invalidResumeResponseDeletesPartialAndErrors() = inFolder { folder ->
        val target = File(folder, "flow-update-2.3.12.apk").apply { writeBytes("abc".toByteArray()) }
        val response = FakeResponse(206, bytes, mapOf("Content-Range" to "bytes 0-5/6"), bytes.size.toLong())
        val downloader = UpdateApkDownload(openHttps = { response.connection(it) })

        try {
            downloader.download(url, trustAll, target)
            throw AssertionError("A resume response starting at the wrong byte must be rejected")
        } catch (failure: IllegalStateException) {
            assertTrue(failure.message.orEmpty().contains("invalid resume"))
        }
        assertFalse("An invalid resume must not keep untrusted bytes", target.exists())
    }

    @Test fun rangeNotSatisfiableDeletesPartialAndErrors() = inFolder { folder ->
        val target = File(folder, "flow-update-2.3.12.apk").apply { writeBytes("abc".toByteArray()) }
        val response = FakeResponse(416, ByteArray(0), contentLength = 0)
        val downloader = UpdateApkDownload(openHttps = { response.connection(it) })

        try {
            downloader.download(url, trustAll, target)
            throw AssertionError("HTTP 416 must be reported, not resumed")
        } catch (failure: IllegalStateException) {
            assertTrue(failure.message.orEmpty().contains("could not be resumed"))
        }
        assertFalse(target.exists())
    }

    @Test fun updateFileNameAcceptsTheNameTheDownloaderProduces() {
        // B3-01: the install screen's whitelist and the downloader's
        // version-keyed name share this one rule — the dotted version
        // name the downloader writes must be accepted.
        assertTrue(UpdateApkDownload.isUpdateFileName(UpdateApkDownload.fileNameFor("2.3.12")))
        assertTrue(UpdateApkDownload.isUpdateFileName("flow-update-3.apk"))
        assertTrue(UpdateApkDownload.isUpdateFileName("flow-update-2.4.apk"))
    }

    @Test fun updateFileNameRejectsTraversalOtherExtensionsAndUuidEraNames() {
        assertFalse(UpdateApkDownload.isUpdateFileName("flow-update-../../x.apk"))
        assertFalse(UpdateApkDownload.isUpdateFileName("flow-update-2.3.12.zip"))
        assertFalse(UpdateApkDownload.isUpdateFileName("flow-update-2.3.12.apk.bak"))
        // UUID-era names are no longer produced; rejecting them is correct.
        assertFalse(UpdateApkDownload.isUpdateFileName("flow-update-123e4567-e89b-12d3-a456-426614174000.apk"))
        assertFalse(UpdateApkDownload.isUpdateFileName("flow-update-.apk"))
        assertFalse(UpdateApkDownload.isUpdateFileName("flow-update-2..3.apk"))
        assertFalse(UpdateApkDownload.isUpdateFileName("flow-update-2.3..apk"))
        assertFalse(UpdateApkDownload.isUpdateFileName("other-2.3.12.apk"))
    }

    @Test fun untrustedAddressIsRejectedBeforeOpeningConnection() = inFolder { folder ->
        var calls = 0
        val downloader = UpdateApkDownload(openHttps = {
            calls++
            throw AssertionError("An untrusted address must be rejected before opening a connection")
        })
        try {
            downloader.download(url, { false }, File(folder, "flow-update-2.3.12.apk"))
            throw AssertionError("Untrusted address should fail")
        } catch (failure: IllegalStateException) {
            assertTrue(failure.message.orEmpty().contains("not trusted"))
        }
        assertEquals(0, calls)
    }

    private fun inFolder(block: (File) -> Unit) {
        val folder = Files.createTempDirectory("flow-update-test").toFile()
        try { block(folder) } finally { folder.deleteRecursively() }
    }

    private fun sha256(input: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(input)
        .joinToString("") { "%02x".format(it) }

    private class FakeResponse(
        private val code: Int,
        private val body: ByteArray,
        private val headers: Map<String, String> = emptyMap(),
        contentLength: Long = body.size.toLong(),
    ) {
        private val declaredLength = contentLength
        var requestedRange: String? = null
            private set
        var connections = 0
            private set

        fun connection(url: URL): HttpsURLConnection {
            connections++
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
                override fun setRequestProperty(key: String?, value: String?) {
                    super.setRequestProperty(key, value)
                    if (key.equals("Range", ignoreCase = true)) requestedRange = value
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
