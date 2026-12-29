package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class WavFileTest {

    @Test fun headerCarriesCanonicalPcmFacts() {
        val header = WavFile.header(dataBytes = 3200)
        assertEquals(WavFile.HEADER_BYTES, header.size)
        assertEquals("RIFF", String(header, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(header, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(header, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(header, 36, 4, Charsets.US_ASCII))
        // RIFF chunk size = 36 + data; data size at offset 40.
        fun u32(o: Int) = (header[o].toLong() and 0xFF) or ((header[o + 1].toLong() and 0xFF) shl 8) or
            ((header[o + 2].toLong() and 0xFF) shl 16) or ((header[o + 3].toLong() and 0xFF) shl 24)
        assertEquals(36L + 3200, u32(4))
        assertEquals(3200L, u32(40))
        assertEquals(16000L, u32(24))
    }

    @Test fun parseHeaderReadsBackWhatHeaderWrote() {
        val bytes = WavFile.header(dataBytes = 6400) + ByteArray(6400)
        val info = WavFile.parseHeader(bytes)!!
        assertEquals(16000, info.sampleRate)
        assertEquals(1, info.channels)
        assertEquals(16, info.bitsPerSample)
        assertEquals(44L, info.dataOffset)
        assertEquals(6400L, info.dataBytes)
        assertEquals(3200L, info.totalSamples)
    }

    @Test fun parseHeaderRejectsNonWav() {
        assertNull(WavFile.parseHeader(ByteArray(64)))
        assertNull(WavFile.parseHeader("not a wave file at all".toByteArray()))
    }

    @Test fun chunkRangesCoverExactlyWithRemainder() {
        val ranges = WavFile.chunkRanges(totalSamples = 250, chunkSamples = 100)
        assertEquals(listOf(0L until 100L, 100L until 200L, 200L until 250L), ranges)
        assertEquals(listOf(0L until 10L), WavFile.chunkRanges(10, 100))
        assertEquals(emptyList<LongRange>(), WavFile.chunkRanges(0, 100))
        // An exact multiple has no trailing empty chunk.
        assertEquals(3, WavFile.chunkRanges(300, 100).size)
    }

    @Test fun pcm16ConversionIsLittleEndianAndNormalized() {
        // 0x7FFF = 32767 (max), 0x8000 = -32768 (min), 0x0000 = 0.
        val bytes = byteArrayOf(0xFF.toByte(), 0x7F, 0x00, 0x80.toByte(), 0x00, 0x00)
        val floats = WavFile.pcm16ToFloat(bytes)
        assertEquals(3, floats.size)
        assertEquals(32767 / 32768.0f, floats[0], 0.0f)
        assertEquals(-1.0f, floats[1], 0.0f)
        assertEquals(0.0f, floats[2], 0.0f)
    }

    @Test fun writerThenReaderRoundTripsSamplesAcrossChunks() {
        val file = File.createTempFile("wav-round-trip", ".wav")
        try {
            val samples = ShortArray(1000) { (it * 37 % 2000 - 1000).toShort() }
            WavStreamWriter(file).use { writer ->
                writer.writePcm(samples.copyOfRange(0, 400))
                writer.writePcm(samples.copyOfRange(400, 1000))
                assertEquals(1000L, writer.samplesWritten)
            }
            assertEquals(44L + 2000L, file.length())
            WavPcmReader(file).use { reader ->
                assertEquals(1000L, reader.totalSamples)
                val first = reader.readChunk(300)!!
                val second = reader.readChunk(300)!!
                val third = reader.readChunk(300)!!
                val fourth = reader.readChunk(300)!!
                assertEquals(300, first.size)
                assertEquals(300, second.size)
                assertEquals(300, third.size)
                assertEquals(100, fourth.size)
                assertNull(reader.readChunk(300))
                val all = first + second + third + fourth
                samples.forEachIndexed { i, s ->
                    assertEquals("sample $i", s / 32768.0f, all[i], 0.0f)
                }
            }
        } finally {
            file.delete()
        }
    }

    @Test fun effectiveDataBytesRecoversUnpatchedAndClampsOverstatedHeaders() {
        // BUG-1: placeholder header (0) + a longer file = everything after
        // the header is audio.
        assertEquals(2000L, WavFile.effectiveDataBytes(0L, fileLength = 2044L, dataOffset = 44L))
        // A header that overstates what is on disk is clamped to the file.
        assertEquals(2000L, WavFile.effectiveDataBytes(9999L, fileLength = 2044L, dataOffset = 44L))
        // A truthful header is trusted exactly.
        assertEquals(1200L, WavFile.effectiveDataBytes(1200L, fileLength = 2044L, dataOffset = 44L))
        // Header-only files, closed or not, have no audio.
        assertEquals(0L, WavFile.effectiveDataBytes(0L, fileLength = 44L, dataOffset = 44L))
        assertEquals(0L, WavFile.effectiveDataBytes(0L, fileLength = 0L, dataOffset = 44L))
    }

    @Test fun unclosedWriterStillReadsBackItsSamples() {
        // BUG-1, the hunter's test: a process killed mid-recording never
        // runs close(), so the header keeps dataBytes = 0. The samples
        // written before the kill must still come back.
        val file = File.createTempFile("wav-unclosed", ".wav")
        val writer = WavStreamWriter(file)
        try {
            val samples = ShortArray(500) { (it * 53 % 3000 - 1500).toShort() }
            writer.writePcm(samples)
            assertEquals(500L, writer.samplesWritten)
            // Deliberately NOT closing the writer before reading.
            WavPcmReader(file).use { reader ->
                assertEquals(500L, reader.totalSamples)
                assertEquals(1000L, reader.info.dataBytes)
                val back = reader.readChunk(1000)!!
                assertEquals(500, back.size)
                samples.forEachIndexed { i, s ->
                    assertEquals("sample $i", s / 32768.0f, back[i], 0.0f)
                }
                assertNull(reader.readChunk(1000))
            }
        } finally {
            writer.close()
            file.delete()
        }
    }

    @Test fun closedWavReadsExactlyAsItsHeaderPromises() {
        // BUG-1 regression guard: the recovery logic must not change a
        // normally-closed WAV — header, sizes and samples stay identical.
        val file = File.createTempFile("wav-closed", ".wav")
        try {
            val samples = shortArrayOf(0, 1000, -1000, 32767, -32768)
            WavStreamWriter(file).use { it.writePcm(samples) }
            val bytes = file.readBytes()
            fun u32(o: Int) = (bytes[o].toLong() and 0xFF) or ((bytes[o + 1].toLong() and 0xFF) shl 8) or
                ((bytes[o + 2].toLong() and 0xFF) shl 16) or ((bytes[o + 3].toLong() and 0xFF) shl 24)
            assertEquals(10L, u32(40))
            WavPcmReader(file).use { reader ->
                assertEquals(10L, reader.info.dataBytes)
                assertEquals(5L, reader.totalSamples)
                val back = reader.readChunk(100)!!
                samples.forEachIndexed { i, s ->
                    assertEquals("sample $i", s / 32768.0f, back[i], 0.0f)
                }
            }
        } finally {
            file.delete()
        }
    }

    @Test fun repairHeaderFixesAnUnclosedWriterFileOnDisk() {
        // BUG-1 (on-disk half): the reader-side recovery is not enough —
        // the header itself must be repaired so a strict reader (the
        // detail screen's MediaPlayer) sees the real audio.
        val file = File.createTempFile("wav-repair", ".wav")
        val writer = WavStreamWriter(file)
        try {
            val samples = ShortArray(500) { (it * 31 % 2000 - 1000).toShort() }
            writer.writePcm(samples)
            // Deliberately NOT closing: the on-disk header still claims 0.
            val before = WavFile.parseHeader(file.readBytes())!!
            assertEquals(0L, before.dataBytes)

            assertTrue(WavFile.repairHeader(file))

            val bytes = file.readBytes()
            fun u32(o: Int) = (bytes[o].toLong() and 0xFF) or ((bytes[o + 1].toLong() and 0xFF) shl 8) or
                ((bytes[o + 2].toLong() and 0xFF) shl 16) or ((bytes[o + 3].toLong() and 0xFF) shl 24)
            // Both fields WavStreamWriter.close() patches: RIFF size and
            // the data chunk size, now at their true values.
            assertEquals(1000L, u32(40))
            assertEquals(36L + 1000, u32(4))
            // A strict header parse agrees, and the samples read back.
            val parsed = WavFile.parseHeader(bytes)!!
            assertEquals(1000L, parsed.dataBytes)
            assertEquals(500L, parsed.totalSamples)
            WavPcmReader(file).use { reader ->
                assertEquals(500L, reader.totalSamples)
                assertEquals(500, reader.readChunk(1000)!!.size)
            }
            // Repairing again is a no-op: the header is already correct.
            assertFalse(WavFile.repairHeader(file))
        } finally {
            writer.close()
            file.delete()
        }
    }

    @Test fun repairHeaderLeavesACorrectFileUntouched() {
        // BUG-1: an already-correct file must not be rewritten at all.
        val file = File.createTempFile("wav-repair-noop", ".wav")
        try {
            WavStreamWriter(file).use { it.writePcm(shortArrayOf(1, -2, 3, -4)) }
            val before = file.readBytes()
            assertFalse(WavFile.repairHeader(file))
            assertTrue(before.contentEquals(file.readBytes()))
        } finally {
            file.delete()
        }
    }

    @Test fun repairHeaderRefusesNonWavAndMissingFiles() {
        val notWav = File.createTempFile("wav-repair-notwav", ".wav")
        try {
            notWav.writeBytes(ByteArray(128))
            assertFalse(WavFile.repairHeader(notWav))
        } finally {
            notWav.delete()
        }
        assertFalse(WavFile.repairHeader(File(notWav.parent, "no-such-note.wav")))
    }

    @Test fun readerRejectsAWrongSampleRate() {
        val file = File.createTempFile("wav-wrong-rate", ".wav")
        try {
            file.writeBytes(WavFile.header(dataBytes = 4, sampleRate = 8000) + ByteArray(4))
            val failure = runCatching { WavPcmReader(file) }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException || failure is IllegalStateException)
        } finally {
            file.delete()
        }
    }

    @Test fun durationKeepsSubSecondRemainders() {
        // SEED-14: 4.6 s of PCM16 mono at 16 kHz is 147,200 data bytes.
        assertEquals(4600L, WavFile.durationMsForDataBytes(147_200L))
        assertEquals(500L, WavFile.durationMsForDataBytes(16_000L))
        assertEquals(1000L, WavFile.durationMsForDataBytes(32_000L))
        assertEquals(0L, WavFile.durationMsForDataBytes(0L))
        assertEquals(0L, WavFile.durationMsForDataBytes(-5L))
    }
}
