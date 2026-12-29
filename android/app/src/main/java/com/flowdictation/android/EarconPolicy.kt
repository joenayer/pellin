package com.flowdictation.android

import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin

/**
 * Stream E (Round 15 mobile) — the dictation earcons as data, plus every
 * pure decision that governs them. BLUEPRINT §6 is the spec; this file is
 * its native form (the Hallmark rule: sound constants live in one pure
 * policy object each, unit-tested, exactly like M6MotionPolicy).
 *
 * The tones (E1): pure sine notes, fast attack / exponential decay.
 *  - Begin:         660 Hz -> 880 Hz, 45 ms each (90 ms total, <= 110 ms).
 *  - End-delivered: 880 Hz -> 660 Hz, the mirror of Begin.
 *  - End-held:      one 520 Hz note, 70 ms.
 * Peak gain is fixed at -24 dB relative to full scale (the media stream's
 * volume does the rest) — "slight by construction", never a slider (E6).
 *
 * Everything Android-shaped (AudioTrack, AudioManager, Vibrator) lives in
 * [EarconPlayer]; everything decidable lives here, behind fake-able value
 * types, so the gating, hook, outcome, haptic and ringer rules are all
 * JVM-tested without a device.
 */

/** The three earcons. There are exactly three moments (§6 utility rule). */
enum class Earcon {
    BEGIN,
    END_DELIVERED,
    END_HELD,
}

/** One sine note of an earcon: a frequency held for a duration. */
data class EarconNote(val frequencyHz: Int, val durationMs: Int)

object EarconPolicy {

    // -- Frequencies (Hz) ---------------------------------------------------

    const val BEGIN_FIRST_HZ = 660
    const val BEGIN_SECOND_HZ = 880
    const val END_DELIVERED_FIRST_HZ = 880
    const val END_DELIVERED_SECOND_HZ = 660
    const val END_HELD_HZ = 520

    // -- Durations (ms) -------------------------------------------------------

    /** Each note of the two-note earcons. */
    const val NOTE_MS = 45

    /** The single held note. */
    const val END_HELD_MS = 70

    /** Spec ceiling for the two-note earcons: total <= 110 ms. */
    const val MAX_TWO_NOTE_TOTAL_MS = 110

    // -- Envelope ---------------------------------------------------------------

    /** Fast attack: full amplitude is reached this far into each note. */
    const val ATTACK_MS = 5

    /**
     * Exponential-decay time constant after the attack. At one tau the
     * envelope is at e^-1 of peak; a 45 ms note ends near e^-1.6, a 70 ms
     * note near e^-2.6 — audible, finished, never a hard cut.
     */
    const val DECAY_TAU_MS = 25.0

    // -- Gain ---------------------------------------------------------------------

    /** Peak level, dB relative to full scale. Fixed; not user-adjustable. */
    const val PEAK_DB = -24.0

    /** Peak amplitude as a fraction of full scale: 10^(-24/20) ~= 0.0631. */
    val PEAK_AMPLITUDE: Double = 10.0.pow(PEAK_DB / 20.0)

    /** PCM sample rate the player renders and plays at. */
    const val SAMPLE_RATE_HZ = 44100

    // -- The tones as data --------------------------------------------------------

    fun notes(earcon: Earcon): List<EarconNote> = when (earcon) {
        Earcon.BEGIN -> listOf(
            EarconNote(BEGIN_FIRST_HZ, NOTE_MS),
            EarconNote(BEGIN_SECOND_HZ, NOTE_MS),
        )
        Earcon.END_DELIVERED -> listOf(
            EarconNote(END_DELIVERED_FIRST_HZ, NOTE_MS),
            EarconNote(END_DELIVERED_SECOND_HZ, NOTE_MS),
        )
        Earcon.END_HELD -> listOf(EarconNote(END_HELD_HZ, END_HELD_MS))
    }

    fun totalDurationMs(earcon: Earcon): Int = notes(earcon).sumOf { it.durationMs }

    fun sampleCount(earcon: Earcon): Int =
        totalDurationMs(earcon) * SAMPLE_RATE_HZ / 1000

    /**
     * Envelope at [tMs] into a note of [durationMs]: linear fast attack to
     * 1.0 over [ATTACK_MS], then exponential decay. Monotone non-increasing
     * after the attack — the property the E1 tests pin.
     */
    fun envelope(tMs: Double, durationMs: Int): Double {
        if (tMs <= 0.0) return 0.0
        if (tMs >= durationMs) return 0.0
        return if (tMs < ATTACK_MS) {
            tMs / ATTACK_MS
        } else {
            exp(-(tMs - ATTACK_MS) / DECAY_TAU_MS)
        }
    }

    /**
     * Renders one earcon to 16-bit PCM. Pure: the same samples the player
     * writes to the AudioTrack, so tests can pin peak level, zero crossings
     * and per-note frequency content without audio hardware.
     */
    fun renderPcm(earcon: Earcon): ShortArray {
        val out = ShortArray(sampleCount(earcon))
        var offset = 0
        for (note in notes(earcon)) {
            val count = note.durationMs * SAMPLE_RATE_HZ / 1000
            for (i in 0 until count) {
                val tMs = i * 1000.0 / SAMPLE_RATE_HZ
                val phase = 2.0 * Math.PI * note.frequencyHz * i / SAMPLE_RATE_HZ
                val value = sin(phase) * envelope(tMs, note.durationMs) * PEAK_AMPLITUDE
                out[offset + i] = (value * Short.MAX_VALUE).toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
            offset += count
        }
        return out
    }
}

// ---------------------------------------------------------------------------
// E2 + E8 — the playback gate: when a tone may sound at all.
// ---------------------------------------------------------------------------

/** AudioManager.mode, abstracted so the gate is fake-able in JVM tests. */
enum class AudioCallState {
    /** AudioManager.MODE_NORMAL (0) and every non-call mode. */
    NORMAL,

    /** AudioManager.MODE_IN_CALL (2). */
    IN_CALL,

    /** AudioManager.MODE_IN_COMMUNICATION (3). */
    IN_COMMUNICATION,

    ;

    companion object {
        /** Maps the raw AudioManager mode ints; unknown modes read as NORMAL. */
        fun fromAudioManagerMode(mode: Int): AudioCallState = when (mode) {
            2 -> IN_CALL
            3 -> IN_COMMUNICATION
            else -> NORMAL
        }
    }
}

/** AudioManager ringer mode, abstracted for the same reason. */
enum class RingerMode {
    /** AudioManager.RINGER_MODE_SILENT (0). */
    SILENT,

    /** AudioManager.RINGER_MODE_VIBRATE (1). */
    VIBRATE,

    /** AudioManager.RINGER_MODE_NORMAL (2). */
    NORMAL,

    ;

    companion object {
        fun fromAudioManagerRingerMode(mode: Int): RingerMode = when (mode) {
            0 -> SILENT
            1 -> VIBRATE
            else -> NORMAL
        }
    }
}

/** Which stage of a take a tone belongs to (the E2 capture-live rule). */
enum class EarconStage { BEGIN, END }

/** Why a tone was allowed or refused; refusal is always silent in product. */
enum class EarconGateReason {
    ALLOWED,
    SOUNDS_OFF,
    IN_CALL,
    CAPTURE_NOT_LIVE,
    RINGER_SILENT,
    RINGER_VIBRATE,
}

data class EarconGateDecision(val playTone: Boolean, val reason: EarconGateReason)

/**
 * The hard gates, in precedence order (E2, E8):
 *  1. The user's Dictation sounds toggle is off -> nothing.
 *  2. A call / communication mode is active -> nothing, ever; the
 *     play-on-silent override does NOT lift this gate.
 *  3. A BEGIN tone while capture is not live -> nothing (a tone never
 *     plays over a take's own recording start; END tones are exempt
 *     because capture has already stopped by definition).
 *  4. Ringer silent or vibrate -> nothing, unless "Play sounds even on
 *     silent" is on (default off). The override lifts both non-normal
 *     ringer modes: both are "the ringer is not set to ring".
 */
object EarconGatePolicy {

    fun decide(
        stage: EarconStage,
        soundsEnabled: Boolean,
        callState: AudioCallState,
        ringerMode: RingerMode,
        playSoundsOnSilent: Boolean,
        captureLive: Boolean,
    ): EarconGateDecision {
        if (!soundsEnabled) return EarconGateDecision(false, EarconGateReason.SOUNDS_OFF)
        if (callState != AudioCallState.NORMAL) {
            return EarconGateDecision(false, EarconGateReason.IN_CALL)
        }
        if (stage == EarconStage.BEGIN && !captureLive) {
            return EarconGateDecision(false, EarconGateReason.CAPTURE_NOT_LIVE)
        }
        if (!playSoundsOnSilent) {
            when (ringerMode) {
                RingerMode.SILENT -> return EarconGateDecision(false, EarconGateReason.RINGER_SILENT)
                RingerMode.VIBRATE -> return EarconGateDecision(false, EarconGateReason.RINGER_VIBRATE)
                RingerMode.NORMAL -> Unit
            }
        }
        return EarconGateDecision(true, EarconGateReason.ALLOWED)
    }
}

// ---------------------------------------------------------------------------
// E3 + E4 — which moment earns which tone (the honesty rules).
// ---------------------------------------------------------------------------

/**
 * A finished take's outcome, in the same evidence language as
 * [M6MotionPolicy.visualFor]: DELIVERED is claimed only on the verified
 * evidence; everything else a finished take can be is held, and a
 * discarded or failed take is silence.
 */
enum class TakeOutcome {
    /** Automatic insert verified — the DELIVERED check's own evidence bar. */
    VERIFIED_DELIVERED,

    /** Finished, words copied to the clipboard instead of inserted. */
    COPIED_NOT_INSERTED,

    /** Insert attempted, position/read-back unconfirmed (COPY-7 class). */
    INSERTED_UNCONFIRMED,

    /** Finished in Pellin itself (manual result); nothing was inserted. */
    FINISHED_NOT_INSERTED,

    /** The take was discarded. */
    DISCARDED,

    /** The take failed (no speech, load error, mic failure). */
    FAILED,
}

object DictationFeedbackPolicy {

    /**
     * E3: the begin feedback fires on exactly one transition — INTO
     * [DictState.RECORDING] from any other state. Not on tap (no
     * transition), not on PREPARING, and a failed start
     * (PREPARING -> IDLE) earns nothing.
     */
    fun isBeginMoment(previous: DictState, new: DictState): Boolean =
        new == DictState.RECORDING && previous != DictState.RECORDING

    /**
     * E4: outcome -> end tone. Mirrors the visualFor honesty tests:
     * the delivered tone requires [TakeOutcome.VERIFIED_DELIVERED];
     * the unconfirmed insert is held, never delivered, exactly as the
     * bubble draws no check for it; discards and failures are silent.
     */
    fun toneForOutcome(outcome: TakeOutcome): Earcon? = when (outcome) {
        TakeOutcome.VERIFIED_DELIVERED -> Earcon.END_DELIVERED
        TakeOutcome.COPIED_NOT_INSERTED,
        TakeOutcome.INSERTED_UNCONFIRMED,
        TakeOutcome.FINISHED_NOT_INSERTED -> Earcon.END_HELD
        TakeOutcome.DISCARDED, TakeOutcome.FAILED -> null
    }
}

// ---------------------------------------------------------------------------
// E7 — haptic pairing.
// ---------------------------------------------------------------------------

/** The moments that can earn a haptic. Held outcomes deliberately absent. */
enum class HapticMoment { BEGIN, VERIFIED_DELIVERY }

/**
 * Predefined vibration effects, in fallback order. The ints mirror
 * android.os.VibrationEffect: EFFECT_TICK = 0, EFFECT_CLICK = 1. On
 * hardware/API levels without predefined effects the player falls back
 * to a short one-shot of [FALLBACK_ONESHOT_MS] (see EarconPlayer).
 */
enum class HapticEffectKind(val predefinedId: Int) {
    TICK(0),
    CLICK(1),
}

object HapticPolicy {

    const val FALLBACK_ONESHOT_MS = 20L

    /**
     * The effect chain for a moment, best first. Empty when the moment
     * earns no haptic or the Vibration toggle is off. A held outcome is
     * not a [HapticMoment] at all — a buzz reads as an error, and the
     * held *tone* carries that moment (E7).
     */
    fun effectChain(moment: HapticMoment, vibrationEnabled: Boolean): List<HapticEffectKind> {
        if (!vibrationEnabled) return emptyList()
        return when (moment) {
            HapticMoment.BEGIN, HapticMoment.VERIFIED_DELIVERY ->
                listOf(HapticEffectKind.TICK, HapticEffectKind.CLICK)
        }
    }

    /** Haptic for an outcome: a tick at verified delivery, nothing else. */
    fun momentForOutcome(outcome: TakeOutcome): HapticMoment? = when (outcome) {
        TakeOutcome.VERIFIED_DELIVERED -> HapticMoment.VERIFIED_DELIVERY
        else -> null
    }
}

// ---------------------------------------------------------------------------
// The combined plan: one pure function per moment -> (tone?, haptic?).
// This is the seam EarconPlayer executes and the wiring calls; keeping it
// whole means tone and haptic can never drift apart (the §6 harmony rule).
// ---------------------------------------------------------------------------

/** The user's three Dictation-feedback choices, as one value. */
data class EarconSettings(
    val soundsEnabled: Boolean,
    val vibrationEnabled: Boolean,
    val playSoundsOnSilent: Boolean,
)

/** Live device state the gate reads, as one fake-able value. */
data class EarconDeviceState(
    val callState: AudioCallState,
    val ringerMode: RingerMode,
    val captureLive: Boolean,
)

/** What to actually do for one moment. Either field may be absent. */
data class FeedbackPlan(
    val tone: Earcon?,
    val haptic: HapticEffectKind?,
    val gateReason: EarconGateReason,
)

object DictationFeedbackPlanner {

    fun planBegin(
        previous: DictState,
        new: DictState,
        settings: EarconSettings,
        device: EarconDeviceState,
    ): FeedbackPlan {
        if (!DictationFeedbackPolicy.isBeginMoment(previous, new)) {
            return FeedbackPlan(null, null, EarconGateReason.ALLOWED)
        }
        val gate = EarconGatePolicy.decide(
            stage = EarconStage.BEGIN,
            soundsEnabled = settings.soundsEnabled,
            callState = device.callState,
            ringerMode = device.ringerMode,
            playSoundsOnSilent = settings.playSoundsOnSilent,
            captureLive = device.captureLive,
        )
        // The haptic is not gated by the ringer or the sounds toggle —
        // when the ringer silences the tone, the haptic carries the
        // moment (E8). It IS gated by a call: no buzz mid-call either,
        // and by its own toggle inside HapticPolicy.
        val haptic = if (device.callState == AudioCallState.NORMAL) {
            HapticPolicy.effectChain(HapticMoment.BEGIN, settings.vibrationEnabled).firstOrNull()
        } else {
            null
        }
        return FeedbackPlan(
            tone = if (gate.playTone) Earcon.BEGIN else null,
            haptic = haptic,
            gateReason = gate.reason,
        )
    }

    fun planOutcome(
        outcome: TakeOutcome,
        settings: EarconSettings,
        device: EarconDeviceState,
    ): FeedbackPlan {
        val wanted = DictationFeedbackPolicy.toneForOutcome(outcome)
            ?: return FeedbackPlan(null, null, EarconGateReason.ALLOWED)
        val gate = EarconGatePolicy.decide(
            stage = EarconStage.END,
            soundsEnabled = settings.soundsEnabled,
            callState = device.callState,
            ringerMode = device.ringerMode,
            playSoundsOnSilent = settings.playSoundsOnSilent,
            // Capture has stopped by the time an outcome exists; the
            // E2 capture-live rule binds BEGIN only.
            captureLive = true,
        )
        val hapticMoment = HapticPolicy.momentForOutcome(outcome)
        val haptic = if (hapticMoment != null && device.callState == AudioCallState.NORMAL) {
            HapticPolicy.effectChain(hapticMoment, settings.vibrationEnabled).firstOrNull()
        } else {
            null
        }
        return FeedbackPlan(
            tone = if (gate.playTone) wanted else null,
            haptic = haptic,
            gateReason = gate.reason,
        )
    }
}

// ---------------------------------------------------------------------------
// H1 (Round 15, Stream H hand-off applied at integration): the note
// recorder's moments, planned through the SAME gate and haptic rules as
// dictation, so the two recorders can never drift apart in what may
// sound. Eligibility (which moment earns a tone) is NoteFeedbackPolicy's;
// this planner only maps an earned tone to its execution plan.
// ---------------------------------------------------------------------------

internal object NoteFeedbackPlanner {

    fun plan(
        tone: NoteFeedbackPolicy.Tone,
        settings: EarconSettings,
        device: EarconDeviceState,
    ): FeedbackPlan = when (tone) {
        NoteFeedbackPolicy.Tone.BEGIN -> {
            val gate = EarconGatePolicy.decide(
                stage = EarconStage.BEGIN,
                soundsEnabled = settings.soundsEnabled,
                callState = device.callState,
                ringerMode = device.ringerMode,
                playSoundsOnSilent = settings.playSoundsOnSilent,
                captureLive = device.captureLive,
            )
            val haptic = if (device.callState == AudioCallState.NORMAL) {
                HapticPolicy.effectChain(HapticMoment.BEGIN, settings.vibrationEnabled).firstOrNull()
            } else {
                null
            }
            FeedbackPlan(
                tone = if (gate.playTone) Earcon.BEGIN else null,
                haptic = haptic,
                gateReason = gate.reason,
            )
        }
        NoteFeedbackPolicy.Tone.SAVED -> {
            // A verified note save is the note side's delivered moment:
            // the tone and the haptic are dictation's own delivered pair,
            // taken from the same policy functions so they cannot drift.
            val wanted = DictationFeedbackPolicy.toneForOutcome(TakeOutcome.VERIFIED_DELIVERED)
                ?: return FeedbackPlan(null, null, EarconGateReason.ALLOWED)
            val gate = EarconGatePolicy.decide(
                stage = EarconStage.END,
                soundsEnabled = settings.soundsEnabled,
                callState = device.callState,
                ringerMode = device.ringerMode,
                playSoundsOnSilent = settings.playSoundsOnSilent,
                captureLive = true,
            )
            val hapticMoment = HapticPolicy.momentForOutcome(TakeOutcome.VERIFIED_DELIVERED)
            val haptic = if (hapticMoment != null && device.callState == AudioCallState.NORMAL) {
                HapticPolicy.effectChain(hapticMoment, settings.vibrationEnabled).firstOrNull()
            } else {
                null
            }
            FeedbackPlan(
                tone = if (gate.playTone) wanted else null,
                haptic = haptic,
                gateReason = gate.reason,
            )
        }
    }
}
