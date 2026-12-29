package com.flowdictation.android

/**
 * Decode geometry + language pinning for voice-note transcription
 * (Day 13 #1: the Whisper note tail-loss fix).
 *
 * The bug: [NoteTranscription] fed the decoder one 60-second chunk per
 * `transcribe()` call, but the shipped Whisper decoder returns only the
 * first ~30 s window of any one stream (proven on this build in
 * day12-multilingual/REPORT.md), so every Whisper note chunk silently
 * lost its second half. The invariant the fix enforces — the same one
 * the Round 16 mobile streaming SPEC sets for takes — is that a Whisper
 * decode stream never carries more than ~28 s; notes use 25 s.
 *
 * Scope, argued from the code:
 * - Only Whisper is sub-chunked. Parakeet's `transcribe()` already
 *   phrase-splits its input through the Silero VAD before decoding, so
 *   its decode units were never 60 s; Moonshine has no fixed-window
 *   limit. Both keep today's exact 60 s decode units, so their note
 *   behaviour cannot regress through this change.
 * - Chunks are hard cuts joined by the existing
 *   [NoteDocumentFormatter.joinChunks] normalization. Overlap +
 *   timestamp stitching is unreachable from this path: [Transcriber]
 *   discards token timestamps and returns only text + language.
 * - [LanguagePin] tracks the note's language: the first non-blank
 *   language the engine reports pins the note, and the pin never moves
 *   (per-chunk re-detection is how a Day-12 take acquired a Welsh-tagged
 *   hallucinated fragment). Today's [Transcriber] freezes the language
 *   into the recognizer config at load time and offers no per-call
 *   override, so a later chunk that reports a *different* language is
 *   surfaced as a mismatch for logging rather than silently trusted;
 *   enforcing the pin inside the engine is the Transcriber seam
 *   documented in day13-notetail/REPORT.md.
 */
internal object NoteChunking {

    /**
     * The most audio one Whisper decode stream may carry in a note:
     * 25 s — inside the SPEC's ≤25 s Whisper clamp and the ≤28 s
     * never-exceed invariant, with margin below the ~30 s window edge.
     */
    const val WHISPER_MAX_STREAM_SAMPLES = WavFile.SAMPLE_RATE * 25

    /** The decode-stream size cap for [kind]; only Whisper is capped. */
    fun maxStreamSamples(kind: ModelKind?): Int =
        if (kind == ModelKind.WHISPER) WHISPER_MAX_STREAM_SAMPLES
        else NoteTranscription.CHUNK_SAMPLES

    /**
     * Splits [audio] into consecutive slices of at most [maxSamples].
     * The slices tile the input exactly — concatenating them reproduces
     * [audio] sample for sample, so a split can neither lose nor
     * duplicate audio at a boundary. An input already within the cap is
     * returned as a single slice (the array itself, no copy).
     */
    fun split(audio: FloatArray, maxSamples: Int): List<FloatArray> {
        require(maxSamples > 0) { "maxSamples must be positive" }
        if (audio.size <= maxSamples) return listOf(audio)
        val out = ArrayList<FloatArray>((audio.size + maxSamples - 1) / maxSamples)
        var offset = 0
        while (offset < audio.size) {
            val end = minOf(offset + maxSamples, audio.size)
            out.add(audio.copyOfRange(offset, end))
            offset = end
        }
        return out
    }

    /**
     * The note's language pin: the first non-blank reported language
     * wins and never changes afterwards. A blank report (the engine
     * detected nothing) neither pins nor counts as a mismatch — pinning
     * defers to the first stream that reports a real language, per the
     * SPEC's language-handling rule.
     */
    class LanguagePin {
        var pinned: String? = null
            private set

        /**
         * Records one stream's reported language. Returns true when the
         * report *mismatches* an existing pin (non-blank, different) —
         * the Day-12 failure signature — so the caller can log it.
         */
        fun observe(reported: String?): Boolean {
            val lang = reported?.takeIf { it.isNotBlank() } ?: return false
            val current = pinned
            if (current == null) {
                pinned = lang
                return false
            }
            return lang != current
        }
    }
}

/**
 * Runs one note's chunked transcription: accepts the reader's chunks,
 * splits each to the decode cap, decodes every stream in order, and
 * collects the non-blank texts plus the language bookkeeping. The
 * decode itself is the caller's seam ([decode] returns the stream's
 * text and the language the engine reported for it), which is what
 * makes the geometry and pinning unit-testable without a recognizer.
 */
internal class NoteChunkTranscription(
    private val maxStreamSamples: Int,
    private val decode: (FloatArray) -> Decoded,
) {
    data class Decoded(val text: String, val reportedLanguage: String?)

    data class Result(
        /** Non-blank stream texts, in order — feed to joinChunks. */
        val parts: List<String>,
        /** The note's pinned language, or null if no stream reported one. */
        val pinnedLanguage: String?,
        /** 0-based decode-stream indices whose reported language differed from the pin. */
        val languageMismatches: List<Int>,
        /** Total decode streams issued. */
        val streamCount: Int,
        /** The largest stream (samples) handed to [decode]. */
        val maxStreamSeen: Int,
    )

    private val parts = ArrayList<String>()
    private val mismatches = ArrayList<Int>()
    private val pin = NoteChunking.LanguagePin()
    private var streamCount = 0
    private var maxStreamSeen = 0

    fun accept(readChunk: FloatArray) {
        for (stream in NoteChunking.split(readChunk, maxStreamSamples)) {
            val decoded = decode(stream)
            if (pin.observe(decoded.reportedLanguage)) mismatches.add(streamCount)
            streamCount++
            if (stream.size > maxStreamSeen) maxStreamSeen = stream.size
            if (decoded.text.isNotBlank()) parts.add(decoded.text)
        }
    }

    fun finish(): Result = Result(
        parts = parts.toList(),
        pinnedLanguage = pin.pinned,
        languageMismatches = mismatches.toList(),
        streamCount = streamCount,
        maxStreamSeen = maxStreamSeen,
    )
}
