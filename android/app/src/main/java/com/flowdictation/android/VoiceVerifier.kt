package com.flowdictation.android

import android.content.Context
import kotlin.math.sqrt

/**
 * "Only my voice" speaker check (voice separation workstream, conservative v1).
 *
 * A [VoiceVerifier] decides, for one dictation take, whether the speech in it
 * may be transcribed when the user has turned on **Only my voice**. The single
 * gating point is [DictationService.finishRecording], which asks
 * [VoiceGate.shouldTranscribe] before any recognizer runs; every recognizer
 * and both decode paths (incremental and whole-take fallback) sit behind that
 * one call, so a rejected take cannot come back through a retry.
 *
 * ## PLACEHOLDER — no real voice check ships in this version
 *
 * The only implementation in the tree is [PassThroughVoiceVerifier], which
 * accepts every take. That is deliberate, not an oversight: a real check needs
 * a speaker-embedding model, and none is in the tree. The pinned sherpa-onnx
 * 1.13.8 AAR (see scripts/fetch-deps.sh) does ship a speaker-embedding API
 * upstream, but (a) no embedding model file is bundled, catalogued or
 * downloadable through ModelCatalog today, (b) the AAR itself is not in this
 * source tree, so its exact Kotlin signatures cannot be verified here, and
 * (c) this change was written without a compiler or a device. Writing blind
 * JNI calls against an unverified API would risk a crash in the dictation
 * path — worse than an honestly inert feature. The full reasoning and the
 * drop-in plan are in docs: notes/voice-separation-design.md.
 *
 * Turning the setting on today therefore changes nothing about what gets
 * transcribed; Settings says so in plain words (see
 * `only_my_voice_not_available`). What this version does ship is everything
 * around the check — the setting, the profile store, the fail-open gate and
 * this interface — so the real verifier drops in behind
 * [VoiceVerificationFactory] without restructuring.
 *
 * ## Contract for the real verifier
 *
 * - Embeddings are computed from the original microphone audio, never from
 *   text, and never leave the device. Enrollment audio is erased once its
 *   embedding is stored (see [VoiceProfileStore]).
 * - [verify] runs on the service's background thread and may block on model
 *   inference, but must never throw: any failure is [VoiceVerdict.UNCERTAIN],
 *   and UNCERTAIN always transcribes (fail open). A voice filter that can
 *   silently eat the user's own dictation is worse than no filter.
 * - Keep false rejects rare before chasing false accepts: the threshold in
 *   [VoiceGate] is deliberately lenient and short takes are never rejected,
 *   because a 1-second "yes" carries too little voice information to judge.
 */
interface VoiceVerifier {
    /** Stable id recorded in diagnostics, e.g. "sherpa-embedding-v1". */
    val id: String

    /** True only when this implementation can actually judge voices. */
    val isRealCheck: Boolean

    /** The saved voice profile this verifier judges against, or null. */
    fun enrolledProfile(context: Context): VoiceProfile?

    /**
     * Judge one whole take of 16 kHz mono samples against [profile].
     * Returns [VoiceVerdict.MATCH] or [VoiceVerdict.DIFFERENT_SPEAKER] only
     * when confident; anything else is [VoiceVerdict.UNCERTAIN].
     */
    fun verify(context: Context, profile: VoiceProfile, samples: FloatArray, sampleRate: Int): VoiceVerdict

    /**
     * Build a profile from enrollment samples (16 kHz mono), or null when
     * this implementation cannot enroll. The caller stores the result with
     * [VoiceProfileStore] and discards the raw audio.
     */
    fun enroll(context: Context, samples: FloatArray, sampleRate: Int): VoiceProfile?
}

/** Outcome of one verification. Only [DIFFERENT_SPEAKER] can drop a take. */
enum class VoiceVerdict {
    /** Confidently the enrolled user. */
    MATCH,

    /** Confidently someone else. */
    DIFFERENT_SPEAKER,

    /** Cannot tell (too short, model missing, any failure). Always transcribes. */
    UNCERTAIN,
}

/**
 * One enrolled voice profile: a speaker embedding plus the metadata needed to
 * know whether a verifier may use it. The embedding is a voiceprint — treat it
 * like a password: on-device only, never logged, never exported (storage
 * rules live in [VoiceProfileStore]).
 */
data class VoiceProfile(
    /** Embedding dimensions; must match the producing model's output size. */
    val embedding: FloatArray,
    /** [VoiceVerifier.id] of the implementation that produced [embedding]. */
    val verifierId: String,
    /** Enrollment sample rate; profiles are only judged at the same rate. */
    val sampleRate: Int,
    /** When the profile was enrolled (epoch millis), for Settings display. */
    val createdAtMs: Long,
) {
    // FloatArray needs content equality for a data class to behave.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VoiceProfile) return false
        return verifierId == other.verifierId && sampleRate == other.sampleRate &&
            createdAtMs == other.createdAtMs && embedding.contentEquals(other.embedding)
    }

    override fun hashCode(): Int {
        var result = embedding.contentHashCode()
        result = 31 * result + verifierId.hashCode()
        result = 31 * result + sampleRate
        result = 31 * result + createdAtMs.hashCode()
        return result
    }
}

/**
 * PLACEHOLDER verifier — accepts everything, enrolls nothing.
 *
 * This is the only [VoiceVerifier] in this version (see the file header for
 * why). It exists so the gate, settings and profile plumbing are real and
 * exercised while the speaker-embedding model is not. It must never be
 * presented to the user as a working voice check: [isRealCheck] is false and
 * Settings shows the "not available yet" status whenever it is the active
 * verifier. Replace it behind [VoiceVerificationFactory], not by editing
 * call sites.
 */
object PassThroughVoiceVerifier : VoiceVerifier {
    override val id: String = "placeholder-pass-through"
    override val isRealCheck: Boolean = false

    override fun enrolledProfile(context: Context): VoiceProfile? =
        VoiceProfileStore(context).load()

    override fun verify(
        context: Context,
        profile: VoiceProfile,
        samples: FloatArray,
        sampleRate: Int,
    ): VoiceVerdict = VoiceVerdict.UNCERTAIN // UNCERTAIN = transcribe (fail open).

    override fun enroll(context: Context, samples: FloatArray, sampleRate: Int): VoiceProfile? = null
}

/** The one place that chooses the active [VoiceVerifier]. */
object VoiceVerificationFactory {
    /**
     * Returns the verifier the dictation pipeline gates on.
     *
     * TODO(voice-separation): return the sherpa-onnx speaker-embedding
     * verifier here once its model file is bundled/catalogued with a pinned
     * checksum and the pinned AAR's embedding API has been verified against a
     * build. Until then this returns the placeholder, on purpose.
     */
    fun create(): VoiceVerifier = PassThroughVoiceVerifier
}

/**
 * Pure gating decision for "Only my voice", kept free of Android and JNI so
 * it is unit-testable and identical for every recognizer.
 *
 * Fail-open rules, in order:
 * 1. Setting off → transcribe (the feature changes nothing by default).
 * 2. No enrolled profile → transcribe. Turning the setting on before
 *    enrolling must never block the user; Settings shows that a profile is
 *    still needed.
 * 3. Profile was made by a different verifier/model → transcribe (embeddings
 *    from different models are not comparable).
 * 4. Take shorter than [MIN_GATE_SAMPLES] → transcribe unverified. Short
 *    replies carry too little voice information; dropping them on a guess
 *    would lose the user's own words.
 * 5. Anything but a confident [VoiceVerdict.DIFFERENT_SPEAKER] → transcribe.
 *    MATCH and UNCERTAIN both pass; a false reject must stay the rare,
 *    deliberate outcome, never the default.
 */
object VoiceGate {
    /** Takes under ~2 s at 16 kHz are never gated. */
    const val MIN_GATE_SAMPLES: Int = 32_000

    /**
     * Lenient acceptance floor for cosine similarity, used by the future real
     * verifier when it maps a score to a verdict: at or above this the take
     * is the user ([VoiceVerdict.MATCH]); at or below [REJECT_THRESHOLD] it
     * may be [VoiceVerdict.DIFFERENT_SPEAKER]; the wide band between is
     * UNCERTAIN (transcribe). Starting values only — they must be
     * tuned on the target phone with the evidence plan in
     * docs/voice-filtering.md before the real check ships.
     */
    const val MATCH_THRESHOLD: Float = 0.55f
    const val REJECT_THRESHOLD: Float = 0.35f

    fun shouldTranscribe(
        enabled: Boolean,
        profile: VoiceProfile?,
        verifier: VoiceVerifier,
        verdict: () -> VoiceVerdict,
    ): Boolean {
        if (!enabled) return true
        val enrolled = profile ?: return true
        if (enrolled.verifierId != verifier.id) return true
        return verdict() != VoiceVerdict.DIFFERENT_SPEAKER
    }

    /** The rules above plus the short-take rule, for callers holding the samples. */
    fun shouldTranscribeTake(
        enabled: Boolean,
        profile: VoiceProfile?,
        verifier: VoiceVerifier,
        samples: FloatArray,
        judge: (VoiceProfile) -> VoiceVerdict,
    ): Boolean {
        if (!enabled) return true
        val enrolled = profile ?: return true
        if (enrolled.verifierId != verifier.id) return true
        if (samples.size < MIN_GATE_SAMPLES) return true
        return judge(enrolled) != VoiceVerdict.DIFFERENT_SPEAKER
    }

    /** Map a cosine similarity score to a verdict using the lenient band above. */
    fun verdictForScore(score: Float): VoiceVerdict = when {
        score.isNaN() -> VoiceVerdict.UNCERTAIN
        score >= MATCH_THRESHOLD -> VoiceVerdict.MATCH
        score <= REJECT_THRESHOLD -> VoiceVerdict.DIFFERENT_SPEAKER
        else -> VoiceVerdict.UNCERTAIN
    }

    /** Cosine similarity of two embeddings; 0 when either is empty or zero-length in norm. */
    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.isEmpty() || a.size != b.size) return 0f
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in a.indices) {
            dot += a[i].toDouble() * b[i].toDouble()
            normA += a[i].toDouble() * a[i].toDouble()
            normB += b[i].toDouble() * b[i].toDouble()
        }
        val denominator = sqrt(normA) * sqrt(normB)
        if (denominator == 0.0) return 0f
        return (dot / denominator).toFloat().coerceIn(-1f, 1f)
    }
}
