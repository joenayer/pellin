package com.flowdictation.android

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import java.util.concurrent.Executors

/**
 * Stream E (Round 15 mobile) — the Android side of the earcons (E2, E6).
 *
 * Coexistence rules, by construction:
 *  - Media stream: playback uses USAGE_MEDIA attributes, so wired and
 *    Bluetooth routing follows the system exactly like any media app,
 *    and the fixed -24 dB peak (EarconPolicy) is relative to the media
 *    volume. No audio-focus request is ever made: a <= 110 ms tone at
 *    -24 dB does not duck, pause or steal focus from anything (E6).
 *  - Fire-and-forget: [play] renders nothing and blocks nothing — the
 *    PCM is pre-rendered once per earcon and the write happens on this
 *    class's single background thread. The state dispatch that calls it
 *    returns immediately; a tone can never delay a take (E6).
 *  - Failures are silent: every entry point is wrapped so a broken tone
 *    path (no AudioTrack, no vibrator, OEM quirk) can never break,
 *    delay or crash a take (E2).
 *
 * All decisions (which tone, whether it may sound, which haptic) are
 * made by the pure policies in EarconPolicy.kt; this class only reads
 * live device state through [stateProvider] and executes a plan.
 */
class EarconPlayer internal constructor(
    private val stateProvider: () -> EarconDeviceState,
    private val vibrate: (HapticEffectKind) -> Unit,
    private val toneSink: (Earcon) -> Unit,
) {

    constructor(context: Context) : this(
        stateProvider = androidStateProvider(context),
        vibrate = androidVibrate(context),
        toneSink = androidToneSink(),
    )

    /**
     * Begin feedback for a state transition (E3). Call from the same
     * dispatch that publishes the state; the planner decides whether
     * this transition is the causal moment (into RECORDING, capture
     * live) and the gate decides whether it may sound.
     */
    fun onStateTransition(previous: DictState, new: DictState, settings: EarconSettings) {
        runCatching {
            val device = stateProvider()
            execute(DictationFeedbackPlanner.planBegin(previous, new, settings, device))
        }
    }

    /** End feedback for a finished take's outcome (E4 + E7). */
    fun onOutcome(outcome: TakeOutcome, settings: EarconSettings) {
        runCatching {
            val device = stateProvider()
            execute(DictationFeedbackPlanner.planOutcome(outcome, settings, device))
        }
    }

    /**
     * H1 (Round 15, Stream H hand-off applied at integration): a note
     * recorder moment that NoteFeedbackPolicy has already judged
     * eligible, planned through the shared gate (NoteFeedbackPlanner).
     * The device state's captureLive is forced true: the note session's
     * own capture is the live one at these moments, and the shared
     * state provider only knows the dictation state.
     */
    internal fun onNoteTone(tone: NoteFeedbackPolicy.Tone, settings: EarconSettings) {
        runCatching {
            val device = stateProvider().copy(captureLive = true)
            execute(NoteFeedbackPlanner.plan(tone, settings, device))
        }
    }

    /**
     * Settings preview (E5): plays one tone in place, on demand. The
     * explicit tap is the consent, so the ringer/sounds gates do not
     * apply — but the in-call hard gate does: a preview never sounds
     * over a phone call either.
     */
    fun preview(earcon: Earcon) {
        runCatching {
            if (stateProvider().callState != AudioCallState.NORMAL) return
            toneSink(earcon)
        }
    }

    private fun execute(plan: FeedbackPlan) {
        plan.tone?.let { tone -> runCatching { toneSink(tone) } }
        plan.haptic?.let { effect -> runCatching { vibrate(effect) } }
    }

    companion object {
        /** Reads AudioManager live state; capture counts as live exactly in RECORDING. */
        fun androidStateProvider(context: Context): () -> EarconDeviceState = {
            val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            EarconDeviceState(
                callState = audio?.let { AudioCallState.fromAudioManagerMode(it.mode) }
                    ?: AudioCallState.NORMAL,
                ringerMode = audio?.let { RingerMode.fromAudioManagerRingerMode(it.ringerMode) }
                    ?: RingerMode.NORMAL,
                captureLive = DictationEvents.state == DictState.RECORDING,
            )
        }

        /** Predefined-effect vibration with graceful fallback (E7). */
        fun androidVibrate(context: Context): (HapticEffectKind) -> Unit = { effect ->
            runCatching {
                val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)
                        ?.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                }
                if (vibrator == null || !vibrator.hasVibrator()) return@runCatching
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    runCatching {
                        vibrator.vibrate(VibrationEffect.createPredefined(effect.predefinedId))
                    }.onFailure {
                        vibrator.vibrate(
                            VibrationEffect.createOneShot(
                                HapticPolicy.FALLBACK_ONESHOT_MS,
                                VibrationEffect.DEFAULT_AMPLITUDE,
                            ),
                        )
                    }
                } else {
                    vibrator.vibrate(
                        VibrationEffect.createOneShot(
                            HapticPolicy.FALLBACK_ONESHOT_MS,
                            VibrationEffect.DEFAULT_AMPLITUDE,
                        ),
                    )
                }
            }
        }

        /**
         * The tone sink: pre-rendered PCM on a MODE_STREAM AudioTrack,
         * written from a single daemon executor so callers never block.
         * One track per tone (tones are <= 110 ms and never overlap in
         * practice); the track is stopped and released after the write.
         */
        fun androidToneSink(): (Earcon) -> Unit {
            val executor = Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "earcon-player").apply { isDaemon = true }
            }
            val rendered: Map<Earcon, ShortArray> = Earcon.entries.associateWith {
                EarconPolicy.renderPcm(it)
            }
            return { earcon ->
                executor.execute {
                    runCatching {
                        val pcm = rendered.getValue(earcon)
                        val track = AudioTrack.Builder()
                            .setAudioAttributes(
                                AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                    .build(),
                            )
                            .setAudioFormat(
                                AudioFormat.Builder()
                                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                    .setSampleRate(EarconPolicy.SAMPLE_RATE_HZ)
                                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                    .build(),
                            )
                            .setBufferSizeInBytes(pcm.size * 2)
                            .setTransferMode(AudioTrack.MODE_STREAM)
                            .build()
                        try {
                            track.play()
                            track.write(pcm, 0, pcm.size)
                            // MODE_STREAM with a static-size write: give the
                            // DAC the tone's duration to drain, then release.
                            Thread.sleep(EarconPolicy.totalDurationMs(earcon).toLong() + 30L)
                        } finally {
                            runCatching { track.stop() }
                            track.release()
                        }
                    }
                }
            }
        }
    }
}
