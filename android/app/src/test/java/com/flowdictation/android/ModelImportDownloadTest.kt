package com.flowdictation.android

import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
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
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelImportDownloadTest {
    private val bytes = "abcdef".toByteArray()
    private val digest get() = sha256(bytes)
    private val url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/test.onnx"

    @Test fun retriesInterruptedDownloadWithExactByteRangeAndKeepsArchive() = inFolder { folder ->
        val target = File(folder, "partial")
        val first = FakeResponse(200, bytes.copyOfRange(0, 3), contentLength = bytes.size.toLong())
        val resumed = FakeResponse(206, bytes.copyOfRange(3, 6), mapOf("Content-Range" to "bytes 3-5/6"), 3)
        val calls = ArrayDeque(listOf(first, resumed))
        val downloader = ModelImportDownload { requested ->
            assertEquals("github.com", requested.host)
            calls.removeFirst().connection(requested)
        }

        try {
            downloader.downloadPinned(url, digest, target, 100, bytes.size.toLong(), { false }) { _, _ -> }
            throw AssertionError("Short first response should be rejected")
        } catch (failure: IllegalStateException) {
            assertTrue(failure.message.orEmpty().contains("incomplete"))
        }
        assertEquals("abc", target.readText())

        assertEquals(digest, downloader.downloadPinned(url, digest, target, 100, bytes.size.toLong(), { false }) { _, _ -> })
        assertEquals("bytes=3-", resumed.requestedRange)
        assertEquals("abcdef", target.readText())
        assertTrue(calls.isEmpty())
    }

    @Test fun serverThatIgnoresRangeRestartsFromByteZero() = inFolder { folder ->
        val target = File(folder, "partial").apply { writeBytes("abc".toByteArray()) }
        val response = FakeResponse(200, bytes, contentLength = bytes.size.toLong())
        val downloader = ModelImportDownload { response.connection(it) }

        assertEquals(digest, downloader.downloadPinned(url, digest, target, 100, bytes.size.toLong(), { false }) { _, _ -> })
        assertEquals("bytes=3-", response.requestedRange)
        assertEquals("abcdef", target.readText())
    }

    @Test fun completeVerifiedCacheReturnsWithoutOpeningNetwork() = inFolder { folder ->
        val target = File(folder, "complete").apply { writeBytes(bytes) }
        var calls = 0
        val downloader = ModelImportDownload {
            calls++
            throw AssertionError("A verified complete cache should not need a request")
        }

        assertEquals(digest, downloader.downloadPinned(url, digest, target, 100, bytes.size.toLong(), { false }) { _, _ -> })
        assertEquals(0, calls)
    }

    @Test fun corruptCompleteCacheIsRedownloadedAndBadChecksumIsRejected() = inFolder { folder ->
        val target = File(folder, "complete").apply { writeBytes("xxxxxx".toByteArray()) }
        val response = FakeResponse(200, "xxxxxx".toByteArray(), contentLength = bytes.size.toLong())
        val downloader = ModelImportDownload { response.connection(it) }

        try {
            downloader.downloadPinned(url, digest, target, 100, bytes.size.toLong(), { false }) { _, _ -> }
            throw AssertionError("Wrong bytes must fail checksum validation")
        } catch (failure: IllegalStateException) {
            assertTrue(failure.message.orEmpty().contains("checksum"))
        }
        assertEquals(1, response.connections)
        assertFalse("Rejected cache must be removed", target.exists())
    }

    @Test fun slowDripDownloadFailsOnOverallDeadlineAndKeepsPartial() = inFolder { folder ->
        // BUG-16: a server delivering 1 byte per read and never sending
        // EOF stays inside every per-read timeout, so only the overall
        // deadline can end the transfer. The fake clock advances one
        // minute per call, so the 5-minute budget runs out after a few
        // reads instead of after 5 real minutes — without the deadline
        // this call would loop on the drip stream forever.
        val target = File(folder, "partial")
        val drip = DripResponse()
        var fakeNowMs = 0L
        val downloader = ModelImportDownload(
            nowMs = { fakeNowMs += 60_000L; fakeNowMs },
            openHttps = { drip.connection(it) },
        )

        try {
            downloader.downloadPinned(url, digest, target, 10_000, 1_000, { false }) { _, _ -> }
            throw AssertionError("A slow-drip download must fail on the overall deadline")
        } catch (failure: IllegalStateException) {
            assertTrue(failure.message.orEmpty().contains("took too long"))
            assertTrue(failure.message.orEmpty().contains("resume"))
        }
        // It stopped on the deadline, not after consuming the whole body.
        assertTrue("Drip reads should stop near the deadline, were ${drip.reads}", drip.reads in 1..20)
        // Failing is cheap: the partial stays on disk for the next resume.
        assertTrue(target.isFile)
        assertEquals(drip.reads.toLong(), target.length())
        assertTrue(target.length() >= 1 && target.length() < 1_000)
    }

    @Test fun productionAllowlistRejectsOtherHttpsHostsBeforeOpeningConnection() = inFolder { folder ->
        var calls = 0
        val downloader = ModelImportDownload {
            calls++
            throw AssertionError("Disallowed URL must be rejected before opening a connection")
        }
        try {
            downloader.downloadPinned("https://example.com/model", digest, File(folder, "partial"), 100,
                bytes.size.toLong(), { false }) { _, _ -> }
            throw AssertionError("Unapproved host should fail")
        } catch (failure: IllegalStateException) {
            assertTrue(failure.message.orEmpty().contains("Unsupported model download address"))
        }
        assertEquals(0, calls)
    }

    private fun inFolder(block: (File) -> Unit) {
        val folder = Files.createTempDirectory("flow-download-test").toFile()
        try { block(folder) } finally { folder.deleteRecursively() }
    }

    private fun sha256(input: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(input)
        .joinToString("") { "%02x".format(it) }

    /** BUG-16: a 200 response whose body is an endless 1-byte-per-read drip. */
    private class DripResponse {
        var reads = 0
            private set

        fun connection(url: URL): HttpsURLConnection {
            return object : HttpsURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy(): Boolean = false
                override fun getResponseCode(): Int = 200
                override fun getInputStream(): InputStream = DripStream { reads++ }
                override fun getHeaderField(name: String?): String? = when {
                    name == null -> null
                    name.equals("Content-Length", ignoreCase = true) -> "1000"
                    else -> null
                }
                override fun getCipherSuite(): String = "TLS_FAKE_WITH_NULL_NULL"
                override fun getLocalCertificates(): Array<Certificate>? = null
                override fun getServerCertificates(): Array<Certificate> = emptyArray()
                override fun getPeerPrincipal(): Principal = X500Principal("CN=fake")
                override fun getLocalPrincipal(): Principal? = null
            }
        }
    }

    /** One byte per read, never EOF — the BUG-16 slow drip. */
    private class DripStream(private val onRead: () -> Unit) : InputStream() {
        override fun read(): Int {
            onRead()
            return 97 // 'a'
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            onRead()
            b[off] = 97 // 'a'
            return 1
        }
    }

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
