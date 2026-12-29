package com.flowdictation.android

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Batch D — I-084 at the [AudioCapture] seam, driven through the existing
 * debug-WAV source (boost off, so samples pass through byte-exact):
 *  (a) the warm ring's pre-roll is prepended exactly once, in order, with
 *      no duplication at the warm/start boundary;
 *  (b) a seeded (restored) take never warms and is byte-identical to the
 *      Batch A behaviour — seed only, no pre-roll leaks in;
 *  (c) a take started without a warm produces byte-identical input to
 *      today, and warm state never survives a stop.
 */
class MicPreWarmBatchDTest {

    private fun wavFile(samples: ShortArray): File {
        val dataSize = samples.size * 2
        val out = ByteArrayOutputStream()
        fun text(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
        fun u32(v: Int) {
            out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
            out.write((v shr 16) and 0xFF); out.write((v shr 24) and 0xFF)
        }
        fun u16(v: Int) { out.write(v and 0xFF); out.write((v shr 8) and 0xFF) }
        text("RIFF"); u32(36 + dataSize); text("WAVE")
        text("fmt "); u32(16); u16(1); u16(1); u32(16000)
        u32(16000 * 2); u16(2); u16(16)
        text("data"); u32(dataSize)
        for (s in samples) u16(s.toInt() and 0xFFFF)
        val file = File.createTempFile("prewarm-batchd", ".wav")
        file.writeBytes(out.toByteArray())
        file.deleteOnExit()
        return file
    }

    /** Distinct, gain-safe sample pattern so order and duplication are visible. */
    private fun pattern(size: Int, offset: Int = 0): ShortArray =
        ShortArray(size) { ((offset + it) % 20000 - 10000).toShort() }

    private fun awaitTrue(timeoutMs: Long = 5000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(10)
        }
        fail("condition not met within ${timeoutMs}ms")
    }

    @Test fun warmPreRollIsPrependedExactlyOnceInOrder() {
        val capture = AudioCapture(
            boostQuietVoice = false,
            debugAudioFile = wavFile(pattern(16000)), // 1 s debug source
        )
        assertTrue(capture.warmUp())
        assertTrue(capture.isWarming)
        // Let the warm ring fill well past the old 300 ms capacity
        // (R4 P0: the ring is 1 s now, and speech that begins during the
        // model load must survive whole — see PreRollBuffer.CAPACITY_MS).
        awaitTrue { capture.preRollDurationMs >= 600L }
        capture.beginTake()
        assertFalse(capture.isWarming)
        assertTrue(
            "pre-roll must exceed the old 300 ms cap, was ${capture.preRollDurationMs} ms",
            capture.preRollDurationMs > 300L,
        )
        // Feed a little take audio, then stop and inspect the retained take.
        Thread.sleep(120)
        val pcm = capture.stopPcm()
        assertTrue("take must start with the pre-roll", pcm.size > 9600)
        // The retained take is one contiguous run of the source pattern:
        // pre-roll (the warm samples since the source started) followed
        // seamlessly by the take's own samples — a duplicated or
        // reordered boundary would break the pattern's +1 continuity.
        fun nextAfter(v: Short): Short = if (v >= 9999) (-10000).toShort() else (v + 1).toShort()
        for (i in 1 until pcm.size) {
            assertEquals("sample $i breaks the contiguous pattern", nextAfter(pcm[i - 1]), pcm[i])
        }
        assertTrue(
            "pre-roll samples must exceed the old 4800 cap, was ${capture.preRollSamples}",
            capture.preRollSamples > 4800,
        )
    }

    @Test fun seededTakeNeverWarmsAndStaysByteIdentical() {
        val seed = pattern(3200, offset = 5000)
        val capture = AudioCapture(
            boostQuietVoice = false,
            debugAudioFile = wavFile(pattern(16000)),
            seedPcm = seed,
            startPaused = true,
        )
        assertFalse("a seeded/restored take must refuse to warm", capture.warmUp())
        assertFalse(capture.isWarming)
        assertTrue(capture.start())
        capture.setPaused(false)
        Thread.sleep(100)
        val pcm = capture.stopPcm()
        // Batch A contract: the seed leads, in order, and no pre-roll or
        // warm audio leaks ahead of it.
        assertTrue(pcm.size >= seed.size)
        assertArrayEquals(seed, pcm.copyOfRange(0, seed.size))
        assertEquals(0, capture.preRollSamples)
    }

    @Test fun unwarmedTakeIsByteIdenticalToToday() {
        val source = pattern(3200)
        val capture = AudioCapture(
            boostQuietVoice = false,
            debugAudioFile = wavFile(source),
        )
        assertTrue(capture.start())
        // 200 ms of source at real-time pacing, plus drain margin.
        awaitTrue(5000) { capture.capturedDurationMs >= 200L }
        val pcm = capture.stopPcm()
        assertEquals(0, capture.preRollSamples)
        assertTrue(pcm.size >= 3200)
        assertArrayEquals(source, pcm.copyOfRange(0, source.size))
    }

    @Test fun stoppingAWarmWithoutATakeLeavesNothingBehind() {
        val capture = AudioCapture(
            boostQuietVoice = false,
            debugAudioFile = wavFile(pattern(16000)),
        )
        assertTrue(capture.warmUp())
        awaitTrue { capture.preRollDurationMs >= 100L }
        val pcm = capture.stopPcm()
        assertFalse(capture.isWarming)
        assertEquals("warm audio is never a take", 0, pcm.size)
        assertEquals(0, capture.preRollSamples)
    }
}
