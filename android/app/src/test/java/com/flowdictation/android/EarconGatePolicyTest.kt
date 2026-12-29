package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * E2 + E8: the playback gate. Fake audio state in, decision out —
 * including the full ringer-mode matrix (silent / vibrate / normal x
 * override on / off) and the hard gates that outrank the override.
 */
class EarconGatePolicyTest {

    private fun decide(
        stage: EarconStage = EarconStage.BEGIN,
        soundsEnabled: Boolean = true,
        callState: AudioCallState = AudioCallState.NORMAL,
        ringerMode: RingerMode = RingerMode.NORMAL,
        playSoundsOnSilent: Boolean = false,
        captureLive: Boolean = true,
    ) = EarconGatePolicy.decide(stage, soundsEnabled, callState, ringerMode, playSoundsOnSilent, captureLive)

    // -- The happy path -------------------------------------------------------

    @Test
    fun normalConditionsAllowTheTone() {
        val d = decide()
        assertTrue(d.playTone)
        assertEquals(EarconGateReason.ALLOWED, d.reason)
    }

    // -- E2 hard gate: never during a call -------------------------------------

    @Test
    fun inCallBlocksEveryTone() {
        for (call in listOf(AudioCallState.IN_CALL, AudioCallState.IN_COMMUNICATION)) {
            for (stage in EarconStage.entries) {
                val d = decide(stage = stage, callState = call, captureLive = true)
                assertFalse("$call $stage", d.playTone)
                assertEquals(EarconGateReason.IN_CALL, d.reason)
            }
        }
    }

    @Test
    fun playOnSilentOverrideNeverLiftsTheCallGate() {
        val d = decide(
            callState = AudioCallState.IN_CALL,
            ringerMode = RingerMode.SILENT,
            playSoundsOnSilent = true,
        )
        assertFalse(d.playTone)
        assertEquals(EarconGateReason.IN_CALL, d.reason)
    }

    // -- E2 hard gate: begin only after capture is live --------------------------

    @Test
    fun beginToneRequiresLiveCapture() {
        val d = decide(stage = EarconStage.BEGIN, captureLive = false)
        assertFalse(d.playTone)
        assertEquals(EarconGateReason.CAPTURE_NOT_LIVE, d.reason)
    }

    @Test
    fun endTonesAreExemptFromTheCaptureLiveRule() {
        // At an outcome, capture has already stopped by definition.
        val d = decide(stage = EarconStage.END, captureLive = false)
        assertTrue(d.playTone)
    }

    // -- The sounds toggle ---------------------------------------------------------

    @Test
    fun soundsToggleOffBlocksEverythingAndOutranksTheCallGate() {
        val d = decide(soundsEnabled = false, callState = AudioCallState.IN_CALL)
        assertFalse(d.playTone)
        assertEquals(EarconGateReason.SOUNDS_OFF, d.reason)
    }

    // -- E8: the ringer matrix --------------------------------------------------------

    @Test
    fun ringerMatrixWithoutOverride() {
        // normal rings; silent and vibrate stay silent.
        assertTrue(decide(ringerMode = RingerMode.NORMAL, playSoundsOnSilent = false).playTone)
        val silent = decide(ringerMode = RingerMode.SILENT, playSoundsOnSilent = false)
        assertFalse(silent.playTone)
        assertEquals(EarconGateReason.RINGER_SILENT, silent.reason)
        val vibrate = decide(ringerMode = RingerMode.VIBRATE, playSoundsOnSilent = false)
        assertFalse(vibrate.playTone)
        assertEquals(EarconGateReason.RINGER_VIBRATE, vibrate.reason)
    }

    @Test
    fun ringerMatrixWithOverrideOn() {
        // The override (default off in product) lifts both non-normal modes.
        assertTrue(decide(ringerMode = RingerMode.NORMAL, playSoundsOnSilent = true).playTone)
        assertTrue(decide(ringerMode = RingerMode.SILENT, playSoundsOnSilent = true).playTone)
        assertTrue(decide(ringerMode = RingerMode.VIBRATE, playSoundsOnSilent = true).playTone)
    }

    // -- Raw Android ints map onto the fake-able enums ----------------------------------

    @Test
    fun audioManagerModeIntsMapToCallStates() {
        assertEquals(AudioCallState.NORMAL, AudioCallState.fromAudioManagerMode(0)) // MODE_NORMAL
        assertEquals(AudioCallState.NORMAL, AudioCallState.fromAudioManagerMode(1)) // MODE_RINGTONE
        assertEquals(AudioCallState.IN_CALL, AudioCallState.fromAudioManagerMode(2)) // MODE_IN_CALL
        assertEquals(AudioCallState.IN_COMMUNICATION, AudioCallState.fromAudioManagerMode(3))
        assertEquals(AudioCallState.NORMAL, AudioCallState.fromAudioManagerMode(99))
    }

    @Test
    fun audioManagerRingerIntsMapToRingerModes() {
        assertEquals(RingerMode.SILENT, RingerMode.fromAudioManagerRingerMode(0))
        assertEquals(RingerMode.VIBRATE, RingerMode.fromAudioManagerRingerMode(1))
        assertEquals(RingerMode.NORMAL, RingerMode.fromAudioManagerRingerMode(2))
        assertEquals(RingerMode.NORMAL, RingerMode.fromAudioManagerRingerMode(99))
    }
}
