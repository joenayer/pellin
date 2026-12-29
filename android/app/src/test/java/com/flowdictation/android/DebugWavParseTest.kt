package com.flowdictation.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream

/** The debug audio seam must accept only 16 kHz mono PCM16 WAV and fail loudly otherwise. */
class DebugWavParseTest {

    private fun wav(
        samples: ShortArray,
        rate: Int = 16000,
        channels: Int = 1,
        bits: Int = 16,
        format: Int = 1,
    ): ByteArray {
        val dataSize = samples.size * 2
        val out = ByteArrayOutputStream()
        fun text(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
        fun u32(v: Int) {
            out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
            out.write((v shr 16) and 0xFF); out.write((v shr 24) and 0xFF)
        }
        fun u16(v: Int) {
            out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
        }
        text("RIFF"); u32(36 + dataSize); text("WAVE")
        text("fmt "); u32(16); u16(format); u16(channels); u32(rate)
        u32(rate * channels * bits / 8); u16(channels * bits / 8); u16(bits)
        text("data"); u32(dataSize)
        for (s in samples) u16(s.toInt() and 0xFFFF)
        return out.toByteArray()
    }

    @Test
    fun parsesPcm16SamplesIncludingNegatives() {
        val samples = shortArrayOf(0, 1, -1, 32767, -32768, 12345, -23456)
        assertArrayEquals(samples, AudioCapture.parseDebugWav(wav(samples))!!)
    }

    @Test
    fun rejectsWrongRateChannelsBitsFormatAndGarbage() {
        val one = shortArrayOf(7)
        assertNull(AudioCapture.parseDebugWav(wav(one, rate = 8000)))
        assertNull(AudioCapture.parseDebugWav(wav(one, channels = 2)))
        assertNull(AudioCapture.parseDebugWav(wav(one, bits = 8)))
        assertNull(AudioCapture.parseDebugWav(wav(one, format = 3)))
        assertNull(AudioCapture.parseDebugWav(byteArrayOf(1, 2, 3)))
        assertNull(AudioCapture.parseDebugWav(ByteArray(0)))
    }

    @Test
    fun skipsUnknownChunksBeforeData() {
        val base = wav(shortArrayOf(42))
        // Insert an odd-sized JUNK chunk between fmt and data (header is 44 bytes with data last).
        val dataAt = base.size - 10 // "data" tag + size + 1 sample (2 bytes)
        val junk = "JUNK".toByteArray(Charsets.US_ASCII) +
            byteArrayOf(3, 0, 0, 0, 9, 9, 9, 0) // 3 bytes + pad
        val withJunk = base.copyOfRange(0, dataAt) + junk + base.copyOfRange(dataAt, base.size)
        assertArrayEquals(shortArrayOf(42), AudioCapture.parseDebugWav(withJunk)!!)
    }
}
