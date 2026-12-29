package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * E3 + E4 + E7 and the combined planner: the causal-moment rule, the
 * outcome honesty rule (mirroring M6MotionPolicy.visualFor's tests), the
 * haptic pairing, and what survives when the ringer silences the tone.
 */
class DictationFeedbackPolicyTest {

    // -- E3: begin only on the transition INTO RECORDING ----------------------

    @Test
    fun beginMomentIsExactlyTheTransitionIntoRecording() {
        assertTrue(DictationFeedbackPolicy.isBeginMoment(DictState.PREPARING, DictState.RECORDING))
        assertTrue(DictationFeedbackPolicy.isBeginMoment(DictState.IDLE, DictState.RECORDING))
        // Not on tap: a tap that only reaches PREPARING is not the moment.
        assertFalse(DictationFeedbackPolicy.isBeginMoment(DictState.IDLE, DictState.PREPARING))
        // Staying in RECORDING (re-published state) is not a new moment.
        assertFalse(DictationFeedbackPolicy.isBeginMoment(DictState.RECORDING, DictState.RECORDING))
        // Leaving RECORDING is the end of the take, not a begin.
        assertFalse(DictationFeedbackPolicy.isBeginMoment(DictState.RECORDING, DictState.TRANSCRIBING))
        assertFalse(DictationFeedbackPolicy.isBeginMoment(DictState.RECORDING, DictState.IDLE))
    }

    @Test
    fun failedStartEarnsNoBeginFeedback() {
        // Cold-model tap that fails: IDLE -> PREPARING -> IDLE, never RECORDING.
        assertFalse(DictationFeedbackPolicy.isBeginMoment(DictState.IDLE, DictState.PREPARING))
        assertFalse(DictationFeedbackPolicy.isBeginMoment(DictState.PREPARING, DictState.IDLE))
    }

    @Test
    fun coldModelSequenceFiresExactlyOnceAtRecordingEntry() {
        val sequence = listOf(
            DictState.IDLE, DictState.PREPARING, DictState.RECORDING,
            DictState.TRANSCRIBING, DictState.IDLE,
        )
        val moments = sequence.zipWithNext().count { (a, b) ->
            DictationFeedbackPolicy.isBeginMoment(a, b)
        }
        assertEquals(1, moments)
    }

    // -- E4: outcome -> tone, the visualFor honesty mirror -----------------------

    @Test
    fun verifiedDeliveryAloneEarnsTheDeliveredTone() {
        assertEquals(
            Earcon.END_DELIVERED,
            DictationFeedbackPolicy.toneForOutcome(TakeOutcome.VERIFIED_DELIVERED),
        )
    }

    @Test
    fun finishedButNotInsertedOutcomesEarnTheHeldTone() {
        for (outcome in listOf(
            TakeOutcome.COPIED_NOT_INSERTED,
            TakeOutcome.INSERTED_UNCONFIRMED,
            TakeOutcome.FINISHED_NOT_INSERTED,
        )) {
            assertEquals("$outcome", Earcon.END_HELD, DictationFeedbackPolicy.toneForOutcome(outcome))
        }
    }

    @Test
    fun unconfirmedInsertIsNeverDressedAsDelivered() {
        // The sonic twin of visualFor's rule: the check — and now the
        // delivered tone — exist only on verified evidence.
        assertTrue(
            DictationFeedbackPolicy.toneForOutcome(TakeOutcome.INSERTED_UNCONFIRMED) !=
                Earcon.END_DELIVERED,
        )
    }

    @Test
    fun discardsAndFailuresAreSilent() {
        assertNull(DictationFeedbackPolicy.toneForOutcome(TakeOutcome.DISCARDED))
        assertNull(DictationFeedbackPolicy.toneForOutcome(TakeOutcome.FAILED))
    }

    // -- E7: haptics ----------------------------------------------------------------

    @Test
    fun hapticChainIsTickThenClickWhenEnabled() {
        for (moment in HapticMoment.entries) {
            assertEquals(
                listOf(HapticEffectKind.TICK, HapticEffectKind.CLICK),
                HapticPolicy.effectChain(moment, vibrationEnabled = true),
            )
        }
        assertEquals(0, HapticEffectKind.TICK.predefinedId) // VibrationEffect.EFFECT_TICK
        assertEquals(1, HapticEffectKind.CLICK.predefinedId) // VibrationEffect.EFFECT_CLICK
    }

    @Test
    fun vibrationToggleOffEmptiesTheChain() {
        for (moment in HapticMoment.entries) {
            assertTrue(HapticPolicy.effectChain(moment, vibrationEnabled = false).isEmpty())
        }
    }

    @Test
    fun onlyVerifiedDeliveryEarnsAnOutcomeHaptic() {
        assertEquals(
            HapticMoment.VERIFIED_DELIVERY,
            HapticPolicy.momentForOutcome(TakeOutcome.VERIFIED_DELIVERED),
        )
        // No haptic for held outcomes: a buzz reads as an error (E7).
        for (outcome in TakeOutcome.entries - TakeOutcome.VERIFIED_DELIVERED) {
            assertNull("$outcome", HapticPolicy.momentForOutcome(outcome))
        }
    }

    // -- The combined planner ---------------------------------------------------------

    private val defaults = EarconSettings(
        soundsEnabled = true,
        vibrationEnabled = true,
        playSoundsOnSilent = false,
    )
    private val liveDevice = EarconDeviceState(
        callState = AudioCallState.NORMAL,
        ringerMode = RingerMode.NORMAL,
        captureLive = true,
    )

    @Test
    fun planBeginPairsToneAndTickAtRecordingEntry() {
        val plan = DictationFeedbackPlanner.planBegin(
            DictState.PREPARING, DictState.RECORDING, defaults, liveDevice,
        )
        assertEquals(Earcon.BEGIN, plan.tone)
        assertEquals(HapticEffectKind.TICK, plan.haptic)
    }

    @Test
    fun planBeginIsEmptyForNonBeginTransitions() {
        val plan = DictationFeedbackPlanner.planBegin(
            DictState.IDLE, DictState.PREPARING, defaults, liveDevice,
        )
        assertNull(plan.tone)
        assertNull(plan.haptic)
    }

    @Test
    fun planBeginWithoutLiveCaptureIsSilent() {
        val plan = DictationFeedbackPlanner.planBegin(
            DictState.PREPARING, DictState.RECORDING, defaults,
            liveDevice.copy(captureLive = false),
        )
        assertNull(plan.tone)
        assertEquals(EarconGateReason.CAPTURE_NOT_LIVE, plan.gateReason)
    }

    @Test
    fun silentRingerHandsTheBeginMomentToTheHaptic() {
        val plan = DictationFeedbackPlanner.planBegin(
            DictState.PREPARING, DictState.RECORDING, defaults,
            liveDevice.copy(ringerMode = RingerMode.SILENT),
        )
        assertNull(plan.tone)
        assertEquals(HapticEffectKind.TICK, plan.haptic)
        assertEquals(EarconGateReason.RINGER_SILENT, plan.gateReason)
    }

    @Test
    fun soundsOffStillAllowsTheHapticAndVibrationOffStillAllowsTheTone() {
        val noSounds = DictationFeedbackPlanner.planBegin(
            DictState.PREPARING, DictState.RECORDING,
            defaults.copy(soundsEnabled = false), liveDevice,
        )
        assertNull(noSounds.tone)
        assertEquals(HapticEffectKind.TICK, noSounds.haptic)

        val noVibration = DictationFeedbackPlanner.planBegin(
            DictState.PREPARING, DictState.RECORDING,
            defaults.copy(vibrationEnabled = false), liveDevice,
        )
        assertEquals(Earcon.BEGIN, noVibration.tone)
        assertNull(noVibration.haptic)
    }

    @Test
    fun inCallSuppressesBothToneAndHaptic() {
        val plan = DictationFeedbackPlanner.planBegin(
            DictState.PREPARING, DictState.RECORDING, defaults,
            liveDevice.copy(callState = AudioCallState.IN_COMMUNICATION),
        )
        assertNull(plan.tone)
        assertNull(plan.haptic)
    }

    @Test
    fun planOutcomePairsDeliveredToneWithTickOnlyWhenVerified() {
        val delivered = DictationFeedbackPlanner.planOutcome(
            TakeOutcome.VERIFIED_DELIVERED, defaults, liveDevice,
        )
        assertEquals(Earcon.END_DELIVERED, delivered.tone)
        assertEquals(HapticEffectKind.TICK, delivered.haptic)

        val held = DictationFeedbackPlanner.planOutcome(
            TakeOutcome.COPIED_NOT_INSERTED, defaults, liveDevice,
        )
        assertEquals(Earcon.END_HELD, held.tone)
        assertNull(held.haptic)

        val discarded = DictationFeedbackPlanner.planOutcome(
            TakeOutcome.DISCARDED, defaults, liveDevice,
        )
        assertNull(discarded.tone)
        assertNull(discarded.haptic)
    }
}
