package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.log10

/**
 * E1: every EarconPolicy constant pinned to BLUEPRINT §6, plus the
 * envelope properties (fast attack, monotone decay, total durations).
 */
class EarconPolicyTest {

    @Test
    fun beginIs660Then880At45MsEach() {
        val notes = EarconPolicy.notes(Earcon.BEGIN)
        assertEquals(listOf(660, 880), notes.map { it.frequencyHz })
        assertEquals(listOf(45, 45), notes.map { it.durationMs })
        assertEquals(660, EarconPolicy.BEGIN_FIRST_HZ)
        assertEquals(880, EarconPolicy.BEGIN_SECOND_HZ)
        assertEquals(45, EarconPolicy.NOTE_MS)
    }

    @Test
    fun endDeliveredIsTheExactMirrorOfBegin() {
        val begin = EarconPolicy.notes(Earcon.BEGIN).map { it.frequencyHz }
        val delivered = EarconPolicy.notes(Earcon.END_DELIVERED).map { it.frequencyHz }
        assertEquals(begin.reversed(), delivered)
        assertEquals(listOf(880, 660), delivered)
        assertEquals(
            EarconPolicy.notes(Earcon.BEGIN).map { it.durationMs },
            EarconPolicy.notes(Earcon.END_DELIVERED).map { it.durationMs },
        )
    }

    @Test
    fun endHeldIsOne520HzNoteOf70Ms() {
        val notes = EarconPolicy.notes(Earcon.END_HELD)
        assertEquals(1, notes.size)
        assertEquals(520, notes[0].frequencyHz)
        assertEquals(70, notes[0].durationMs)
        assertEquals(520, EarconPolicy.END_HELD_HZ)
        assertEquals(70, EarconPolicy.END_HELD_MS)
    }

    @Test
    fun totalDurationsRespectTheSpecCeiling() {
        assertEquals(90, EarconPolicy.totalDurationMs(Earcon.BEGIN))
        assertEquals(90, EarconPolicy.totalDurationMs(Earcon.END_DELIVERED))
        assertEquals(70, EarconPolicy.totalDurationMs(Earcon.END_HELD))
        assertTrue(EarconPolicy.totalDurationMs(Earcon.BEGIN) <= EarconPolicy.MAX_TWO_NOTE_TOTAL_MS)
        assertTrue(EarconPolicy.totalDurationMs(Earcon.END_DELIVERED) <= EarconPolicy.MAX_TWO_NOTE_TOTAL_MS)
        assertEquals(110, EarconPolicy.MAX_TWO_NOTE_TOTAL_MS)
    }

    @Test
    fun peakGainIsMinus24Db() {
        assertEquals(-24.0, EarconPolicy.PEAK_DB, 0.0)
        // 10^(-24/20) = 0.0630957...
        assertEquals(0.0630957, EarconPolicy.PEAK_AMPLITUDE, 0.000001)
        val db = 20.0 * log10(EarconPolicy.PEAK_AMPLITUDE)
        assertEquals(-24.0, db, 0.001)
    }

    @Test
    fun envelopeStartsAtZeroAndAttacksFast() {
        assertEquals(0.0, EarconPolicy.envelope(0.0, 45), 0.0)
        assertEquals(0.5, EarconPolicy.envelope(EarconPolicy.ATTACK_MS / 2.0, 45), 1e-9)
        assertEquals(1.0, EarconPolicy.envelope(EarconPolicy.ATTACK_MS.toDouble(), 45), 1e-9)
        assertEquals(5, EarconPolicy.ATTACK_MS)
    }

    @Test
    fun envelopeDecaysMonotonicallyAfterTheAttack() {
        for (duration in listOf(EarconPolicy.NOTE_MS, EarconPolicy.END_HELD_MS)) {
            var previous = Double.MAX_VALUE
            var t = EarconPolicy.ATTACK_MS.toDouble()
            while (t < duration) {
                val value = EarconPolicy.envelope(t, duration)
                assertTrue("envelope rose at t=$t dur=$duration", value <= previous + 1e-12)
                assertTrue("envelope out of range at t=$t", value in 0.0..1.0)
                previous = value
                t += 1.0
            }
        }
    }

    @Test
    fun envelopeIsZeroAtAndAfterTheNoteEnd() {
        assertEquals(0.0, EarconPolicy.envelope(45.0, 45), 0.0)
        assertEquals(0.0, EarconPolicy.envelope(100.0, 45), 0.0)
    }

    @Test
    fun renderedPcmLengthMatchesDurationAndSampleRate() {
        for (earcon in Earcon.entries) {
            val pcm = EarconPolicy.renderPcm(earcon)
            assertEquals(EarconPolicy.sampleCount(earcon), pcm.size)
            assertEquals(
                EarconPolicy.totalDurationMs(earcon) * EarconPolicy.SAMPLE_RATE_HZ / 1000,
                pcm.size,
            )
        }
        assertEquals(44100, EarconPolicy.SAMPLE_RATE_HZ)
    }

    @Test
    fun renderedPcmPeakSitsAtTheMinus24DbCeiling() {
        for (earcon in Earcon.entries) {
            val pcm = EarconPolicy.renderPcm(earcon)
            val peak = pcm.maxOf { abs(it.toInt()) }
            val ceiling = (EarconPolicy.PEAK_AMPLITUDE * Short.MAX_VALUE).toInt()
            // The sine peaks near the envelope peak; it must never exceed
            // the -24 dB ceiling and must actually get close to it.
            assertTrue("peak $peak over ceiling $ceiling for $earcon", peak <= ceiling)
            assertTrue("peak $peak too quiet for $earcon", peak > ceiling * 0.8)
        }
    }

    @Test
    fun renderedNotesCarryTheirFrequencies() {
        // Zero-crossing count over one note ~= 2 * freq * duration.
        fun crossings(pcm: ShortArray, from: Int, until: Int): Int {
            var count = 0
            for (i in from + 1 until until) {
                if ((pcm[i - 1] < 0) != (pcm[i] < 0)) count++
            }
            return count
        }
        val begin = EarconPolicy.renderPcm(Earcon.BEGIN)
        val noteSamples = EarconPolicy.NOTE_MS * EarconPolicy.SAMPLE_RATE_HZ / 1000
        val first = crossings(begin, 0, noteSamples)
        val second = crossings(begin, noteSamples, begin.size)
        // 660 Hz * 45 ms = 29.7 cycles ~= 59 crossings; 880 Hz ~= 79.
        assertTrue("first note crossings $first", first in 54..64)
        assertTrue("second note crossings $second", second in 74..84)
        assertTrue(second > first)

        val held = EarconPolicy.renderPcm(Earcon.END_HELD)
        val heldCrossings = crossings(held, 0, held.size)
        // 520 Hz * 70 ms = 36.4 cycles ~= 73 crossings.
        assertTrue("held crossings $heldCrossings", heldCrossings in 68..78)
    }
}
