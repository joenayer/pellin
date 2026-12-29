package com.flowdictation.android

import java.io.File
import java.io.RandomAccessFile

/** Facts parsed from a WAV file header. */
data class WavInfo(
    val sampleRate: Int,
    val channels: Int,
    val bitsPerSample: Int,
    val dataOffset: Long,
    val dataBytes: Long,
) {
    val totalSamples: Long get() = if (bitsPerSample == 16 && channels > 0) dataBytes / 2 / channels else 0
}

/**
 * Canonical 16 kHz mono PCM16 WAV I/O shared by the note recorder (streaming
 * write, header patched on close) and the transcription worker (chunked
 * read). Header build/parse and chunk planning are pure and unit-tested;
 * the two stream classes are thin java.io adapters over them.
 */
object WavFile {
    const val SAMPLE_RATE = 16000
    const val HEADER_BYTES = 44

    /** A complete 44-byte RIFF header for [dataBytes] of PCM16 mono data. */
    fun header(dataBytes: Long, sampleRate: Int = SAMPLE_RATE): ByteArray {
        val out = ByteArray(HEADER_BYTES)
        fun tag(offset: Int, value: String) {
            value.forEachIndexed { i, c -> out[offset + i] = c.code.toByte() }
        }
        fun u32(offset: Int, value: Long) {
            for (i in 0..3) out[offset + i] = (value shr (8 * i)).toByte()
        }
        fun u16(offset: Int, value: Int) {
            out[offset] = value.toByte()
            out[offset + 1] = (value shr 8).toByte()
        }
        tag(0, "RIFF")
        u32(4, 36 + dataBytes)
        tag(8, "WAVE")
        tag(12, "fmt ")
        u32(16, 16) // fmt chunk size
        u16(20, 1) // PCM
        u16(22, 1) // mono
        u32(24, sampleRate.toLong())
        u32(28, sampleRate * 2L) // byte rate: 16-bit mono
        u16(32, 2) // block align
        u16(34, 16) // bits per sample
        tag(36, "data")
        u32(40, dataBytes)
        return out
    }

    /** Parses a RIFF header (first chunk walk, tolerant of extra chunks). */
    fun parseHeader(bytes: ByteArray): WavInfo? {
        fun tag(offset: Int): String? =
            if (offset + 4 <= bytes.size) String(bytes, offset, 4, Charsets.US_ASCII) else null
        fun u32(offset: Int): Long? = if (offset + 4 <= bytes.size) {
            (bytes[offset].toLong() and 0xFF) or
                ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
                ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
                ((bytes[offset + 3].toLong() and 0xFF) shl 24)
        } else null
        fun u16(offset: Int): Int? = if (offset + 2 <= bytes.size) {
            (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
        } else null

        if (tag(0) != "RIFF" || tag(8) != "WAVE") return null
        var sampleRate = 0
        var channels = 0
        var bits = 0
        var offset = 12
        while (offset + 8 <= bytes.size) {
            val id = tag(offset) ?: return null
            val size = u32(offset + 4) ?: return null
            val body = offset + 8
            if (body + size > bytes.size && id != "data") return null
            when (id) {
                "fmt " -> {
                    if (size < 16) return null
                    if (u16(body) != 1) return null // PCM only
                    channels = u16(body + 2) ?: return null
                    sampleRate = (u32(body + 4) ?: return null).toInt()
                    bits = u16(body + 14) ?: return null
                }
                "data" -> {
                    if (sampleRate == 0) return null
                    return WavInfo(sampleRate, channels, bits, body.toLong(), size)
                }
            }
            offset = body + size.toInt() + (size.toInt() % 2)
        }
        return null
    }

    /**
     * Splits [totalSamples] into consecutive decode chunks of at most
     * [chunkSamples]; the worker decodes one range at a time so a multi-hour
     * note never loads into memory at once. Empty audio yields no ranges.
     */
    fun chunkRanges(totalSamples: Long, chunkSamples: Int): List<LongRange> {
        require(chunkSamples > 0) { "chunkSamples must be positive" }
        if (totalSamples <= 0) return emptyList()
        val ranges = ArrayList<LongRange>()
        var start = 0L
        while (start < totalSamples) {
            val end = minOf(start + chunkSamples, totalSamples)
            ranges.add(start until end)
            start = end
        }
        return ranges
    }

    /**
     * BUG-1: the data size a reader may trust for a file of [fileLength]
     * bytes whose data chunk starts at [dataOffset]. [WavStreamWriter]
     * writes a placeholder header with dataBytes = 0 and only patches the
     * true size on close, which never runs when the process is killed
     * mid-recording — so a header value of 0 with a longer file means "use
     * everything after the header", not "no audio". Any other header value
     * is clamped to what is actually on disk, so a torn final write cannot
     * make the reader run past the end of the file.
     */
    fun effectiveDataBytes(headerDataBytes: Long, fileLength: Long, dataOffset: Long): Long {
        val available = (fileLength - dataOffset).coerceAtLeast(0L)
        return if (headerDataBytes == 0L) available else minOf(headerDataBytes, available)
    }

    /**
     * BUG-1 (on-disk half): repairs, in place, the size fields of a WAV
     * whose writer never closed — the process was killed mid-recording, so
     * the header still claims the placeholder sizes [WavStreamWriter]
     * wrote at open while real audio sits behind it. [WavPcmReader]
     * already recovers such a file for transcription, but other readers
     * (the detail screen's MediaPlayer playback) trust the header, so the
     * file itself has to be fixed. This patches exactly the fields
     * [WavStreamWriter.close] patches — the RIFF chunk size and the data
     * chunk size — to the values implied by the true file length, using
     * the same effective-size rule as the reader. Returns true when the
     * header was changed; an already-correct header, a missing file, and
     * anything that does not parse as a WAV are a no-op (false), and no
     * failure of this pass throws.
     */
    fun repairHeader(file: File): Boolean {
        return try {
            if (!file.isFile) return false
            val fileLength = file.length()
            if (fileLength <= 0L) return false
            RandomAccessFile(file, "rw").use { raf ->
                val head = ByteArray(8192)
                val read = raf.read(head)
                if (read <= 0) return false
                val parsed = parseHeader(head.copyOf(read)) ?: return false
                val effective = effectiveDataBytes(parsed.dataBytes, fileLength, parsed.dataOffset)
                if (effective == parsed.dataBytes) return false
                fun u32le(value: Long): ByteArray =
                    ByteArray(4) { i -> (value shr (8 * i)).toByte() }
                // RIFF chunk size: everything after its own 8-byte prefix.
                raf.seek(4)
                raf.write(u32le(fileLength - 8))
                // Data chunk size: the 4 bytes just before the data starts.
                raf.seek(parsed.dataOffset - 4)
                raf.write(u32le(effective))
                true
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Duration in milliseconds for [dataBytes] of PCM16 mono data at
     * [SAMPLE_RATE]. The multiplication runs before the division so a
     * sub-second remainder survives (SEED-14: the recovered-note estimate
     * divided first and silently dropped up to a second).
     */
    fun durationMsForDataBytes(dataBytes: Long): Long =
        if (dataBytes > 0) dataBytes * 1000 / (SAMPLE_RATE * 2) else 0L

    /** PCM16 little-endian bytes → normalized floats, matching AudioCapture.stop. */
    fun pcm16ToFloat(bytes: ByteArray, byteCount: Int = bytes.size): FloatArray {
        val count = byteCount / 2
        return FloatArray(count) { i ->
            val lo = bytes[i * 2].toInt() and 0xFF
            val hi = bytes[i * 2 + 1].toInt()
            ((hi shl 8) or lo).toShort() / 32768.0f
        }
    }
}

/**
 * Streams PCM16 samples into a WAV file. The header is written as a
 * placeholder up front and patched with the true sizes on [close], so a
 * recording of any length never sits in memory.
 */
class WavStreamWriter(private val file: File) : AutoCloseable {
    private val raf = RandomAccessFile(file, "rw")
    private var dataBytes = 0L
    private var closed = false

    val samplesWritten: Long get() = dataBytes / 2

    init {
        raf.setLength(0)
        raf.write(WavFile.header(0))
    }

    @Synchronized
    fun writePcm(samples: ShortArray, count: Int = samples.size) {
        check(!closed) { "Writer already closed" }
        val n = minOf(count, samples.size)
        if (n <= 0) return
        val bytes = ByteArray(n * 2)
        for (i in 0 until n) {
            val v = samples[i].toInt()
            bytes[i * 2] = v.toByte()
            bytes[i * 2 + 1] = (v shr 8).toByte()
        }
        raf.write(bytes)
        dataBytes += bytes.size
    }

    override fun close() {
        if (closed) return
        closed = true
        raf.seek(0)
        raf.write(WavFile.header(dataBytes))
        raf.close()
    }
}

/**
 * Sequential chunked reader over a WAV file's PCM data, for the
 * transcription worker. Returns normalized float samples per chunk;
 * null at end of data.
 */
class WavPcmReader(file: File) : AutoCloseable {
    private val raf = RandomAccessFile(file, "r")
    val info: WavInfo
    private var remainingSamples: Long

    init {
        val head = ByteArray(8192)
        val read = raf.read(head)
        require(read > 0) { "Empty audio file" }
        val parsed = WavFile.parseHeader(head.copyOf(read)) ?: error("Not a PCM WAV file")
        // BUG-1: never trust the header's data size on its own — an
        // unpatched placeholder header (process killed before close)
        // claims 0 bytes for a file that holds a whole recording.
        val effective = WavFile.effectiveDataBytes(parsed.dataBytes, raf.length(), parsed.dataOffset)
        info = if (effective == parsed.dataBytes) parsed else parsed.copy(dataBytes = effective)
        require(info.sampleRate == WavFile.SAMPLE_RATE && info.channels == 1 && info.bitsPerSample == 16) {
            "Voice notes must be 16 kHz mono PCM16 WAV"
        }
        raf.seek(info.dataOffset)
        remainingSamples = info.totalSamples
    }

    val totalSamples: Long get() = info.totalSamples

    fun readChunk(maxSamples: Int): FloatArray? {
        if (remainingSamples <= 0) return null
        val want = minOf(maxSamples.toLong(), remainingSamples).toInt()
        val bytes = ByteArray(want * 2)
        var filled = 0
        while (filled < bytes.size) {
            val n = raf.read(bytes, filled, bytes.size - filled)
            if (n < 0) break
            filled += n
        }
        if (filled <= 0) return null
        remainingSamples -= filled / 2
        return WavFile.pcm16ToFloat(bytes, filled)
    }

    override fun close() {
        raf.close()
    }
}
