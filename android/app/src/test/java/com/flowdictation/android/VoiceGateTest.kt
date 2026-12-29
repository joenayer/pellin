package com.flowdictation.android

import org.junit.Assert.*
import org.junit.Test

/**
 * The gate must fail open in every ambiguous case: the only take it may drop
 * is a long-enough one that a verifier confidently calls someone else. The
 * shipped placeholder ([PassThroughVoiceVerifier]) never produces that
 * verdict at all, so with it installed the setting is inert — the property
 * Settings promises the user.
 */
class VoiceGateTest {
    private fun profile(verifierId: String = PassThroughVoiceVerifier.id) = VoiceProfile(
        embedding = floatArrayOf(1f, 0f),
        verifierId = verifierId,
        sampleRate = 16000,
        createdAtMs = 1L,
    )

    private val longTake = FloatArray(VoiceGate.MIN_GATE_SAMPLES)
    private val different = VoiceVerdict.DIFFERENT_SPEAKER

    @Test fun settingOffAlwaysTranscribes() {
        assertTrue(VoiceGate.shouldTranscribeTake(false, profile(), PassThroughVoiceVerifier, longTake) { different })
        assertTrue(VoiceGate.shouldTranscribe(false, profile(), PassThroughVoiceVerifier) { different })
    }

    @Test fun noProfileAlwaysTranscribes() {
        assertTrue(VoiceGate.shouldTranscribeTake(true, null, PassThroughVoiceVerifier, longTake) { different })
        assertTrue(VoiceGate.shouldTranscribe(true, null, PassThroughVoiceVerifier) { different })
    }

    @Test fun profileFromAnotherVerifierAlwaysTranscribes() {
        val other = profile(verifierId = "some-other-model")
        assertTrue(VoiceGate.shouldTranscribeTake(true, other, PassThroughVoiceVerifier, longTake) { different })
        assertTrue(VoiceGate.shouldTranscribe(true, other, PassThroughVoiceVerifier) { different })
    }

    @Test fun verdictIsNotEvenRequestedWhenFailingOpen() {
        var judged = false
        assertTrue(VoiceGate.shouldTranscribe(false, profile(), PassThroughVoiceVerifier) {
            judged = true
            different
        })
        assertFalse(judged)
    }

    @Test fun shortTakesAreNeverGated() {
        var judged = false
        assertTrue(
            VoiceGate.shouldTranscribeTake(
                true, profile(), PassThroughVoiceVerifier, FloatArray(VoiceGate.MIN_GATE_SAMPLES - 1),
            ) { judged = true; different },
        )
        assertFalse("short takes must not even be judged", judged)
    }

    @Test fun onlyConfidentDifferentSpeakerIsDropped() {
        val profile = profile()
        assertFalse(VoiceGate.shouldTranscribeTake(true, profile, PassThroughVoiceVerifier, longTake) { different })
        assertTrue(
            VoiceGate.shouldTranscribeTake(true, profile, PassThroughVoiceVerifier, longTake) { VoiceVerdict.MATCH },
        )
        assertTrue(
            VoiceGate.shouldTranscribeTake(true, profile, PassThroughVoiceVerifier, longTake) { VoiceVerdict.UNCERTAIN },
        )
    }

    @Test fun placeholderIsMarkedNotReal() {
        assertFalse(PassThroughVoiceVerifier.isRealCheck)
    }

    @Test fun scoreBandIsLenient() {
        assertEquals(VoiceVerdict.MATCH, VoiceGate.verdictForScore(VoiceGate.MATCH_THRESHOLD))
        assertEquals(VoiceVerdict.MATCH, VoiceGate.verdictForScore(0.9f))
        assertEquals(VoiceVerdict.DIFFERENT_SPEAKER, VoiceGate.verdictForScore(VoiceGate.REJECT_THRESHOLD))
        assertEquals(VoiceVerdict.DIFFERENT_SPEAKER, VoiceGate.verdictForScore(0.1f))
        // The whole band between the thresholds is UNCERTAIN (transcribe).
        assertEquals(VoiceVerdict.UNCERTAIN, VoiceGate.verdictForScore(0.45f))
        assertEquals(VoiceVerdict.UNCERTAIN, VoiceGate.verdictForScore(Float.NaN))
    }

    @Test fun cosineSimilarityBasics() {
        assertEquals(1f, VoiceGate.cosineSimilarity(floatArrayOf(1f, 0f), floatArrayOf(1f, 0f)), 0.0001f)
        assertEquals(0f, VoiceGate.cosineSimilarity(floatArrayOf(1f, 0f), floatArrayOf(0f, 1f)), 0.0001f)
        assertEquals(-1f, VoiceGate.cosineSimilarity(floatArrayOf(1f, 0f), floatArrayOf(-1f, 0f)), 0.0001f)
        assertEquals(0f, VoiceGate.cosineSimilarity(floatArrayOf(), floatArrayOf()), 0.0001f)
        assertEquals(0f, VoiceGate.cosineSimilarity(floatArrayOf(0f, 0f), floatArrayOf(1f, 0f)), 0.0001f)
        assertEquals(0f, VoiceGate.cosineSimilarity(floatArrayOf(1f), floatArrayOf(1f, 0f)), 0.0001f)
    }
}
