package com.flowdictation.android

/**
 * Silence padding wrapped around audio before it is handed to the
 * recognizer (R4 P0 clipping fix).
 *
 * Every decode in the app used to be edge-to-edge: the first sample the
 * model heard was the first speech sample of a VAD segment (or of the
 * whole take, on the non-Parakeet path), and the last sample was the
 * instant the segment closed. Offline encoders — the default Parakeet
 * TDT transducer included — decode edge words with truncated context,
 * and the desktop lane measured exactly the reported symptom (head and
 * tail words reduced to fragments in the raw STT) and fixed it with
 * 200 ms of head / 300 ms of tail silence around the trimmed take
 * (round4/addendum/clip-REPORT.md, fix 3). Segmentation multiplies the
 * edges here: every sentence is its own segment, so every sentence head
 * and tail was an edge-to-edge decode.
 *
 * The padding is pure silence and the original samples sit verbatim in
 * the middle, so nothing the user said can be removed by it; the facts
 * the [TrailingSegmentGate] and [SegmentDiagnostics] judge are computed
 * on the unpadded segment in `Transcriber.drain`, never on this padded
 * copy. An empty input stays empty, so the existing "no audio" guards
 * keep their meaning.
 */
internal object DecodePadding {

    /** Silence before the audio, so the first word has leading context. */
    const val HEAD_MS = 200

    /** Silence after the audio, so the last word has trailing context. */
    const val TAIL_MS = 300

    fun headSamples(sampleRate: Int): Int = sampleRate * HEAD_MS / 1000

    fun tailSamples(sampleRate: Int): Int = sampleRate * TAIL_MS / 1000

    /** [samples] wrapped in silence; the same array when [samples] is empty. */
    fun pad(samples: FloatArray, sampleRate: Int = 16_000): FloatArray {
        if (samples.isEmpty()) return samples
        val head = headSamples(sampleRate)
        val tail = tailSamples(sampleRate)
        val out = FloatArray(head + samples.size + tail)
        samples.copyInto(out, destinationOffset = head)
        return out
    }
}
