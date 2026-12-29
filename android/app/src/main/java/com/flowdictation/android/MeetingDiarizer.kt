package com.flowdictation.android

import com.k2fsa.sherpa.onnx.FastClusteringConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig

/**
 * Thin wrapper over sherpa-onnx's offline speaker diarization
 * (pyannote segmentation + TitaNet embeddings + fast clustering) and its
 * speaker-embedding extractor, both fed by [DiarizationModels]. Used only
 * by the experimental meeting speaker labels; see
 * roadmap/MEETING-RECORDER-DESIGN.md.
 *
 * The extractor's [VERIFIER_ID] is what a future enrollment must stamp on
 * [VoiceProfile]s for [MeetingSpeakerNamer] to compare them against
 * cluster centroids — embeddings from any other model are not comparable.
 */
class MeetingDiarizer(private val models: DiarizationModels) {

    /** Who spoke when, as pure segments. Blocking; call off-main. */
    fun diarize(samples: FloatArray, sampleRate: Int = WavFile.SAMPLE_RATE): List<DiarizedSegment> {
        val diarization = OfflineSpeakerDiarization(
            null,
            OfflineSpeakerDiarizationConfig(
                segmentation = OfflineSpeakerSegmentationModelConfig(
                    pyannote = OfflineSpeakerSegmentationPyannoteModelConfig(
                        model = models.segmentationFile.absolutePath,
                    ),
                    numThreads = NUM_THREADS,
                ),
                embedding = SpeakerEmbeddingExtractorConfig(
                    model = models.embeddingFile.absolutePath,
                    numThreads = NUM_THREADS,
                ),
                clustering = FastClusteringConfig(numClusters = -1, threshold = CLUSTER_THRESHOLD),
                minDurationOn = 0.3f,
                minDurationOff = 0.5f,
            ),
        )
        try {
            return diarization.process(samples).map {
                DiarizedSegment(it.start, it.end, it.speaker)
            }
        } finally {
            diarization.release()
        }
    }

    /**
     * Mean embedding of one cluster, from its longest segments (up to
     * [CENTROID_MAX_SEC] of audio). Null when no segment is long enough to
     * embed or the extractor cannot judge the audio.
     */
    fun centroidEmbedding(
        samples: FloatArray,
        segments: List<DiarizedSegment>,
        speaker: Int,
        sampleRate: Int = WavFile.SAMPLE_RATE,
    ): FloatArray? {
        val mine = segments
            .filter { it.speaker == speaker && it.endSec - it.startSec >= MIN_EMBED_SEGMENT_SEC }
            .sortedByDescending { it.endSec - it.startSec }
        if (mine.isEmpty()) return null
        val extractor = SpeakerEmbeddingExtractor(
            null,
            SpeakerEmbeddingExtractorConfig(
                model = models.embeddingFile.absolutePath,
                numThreads = NUM_THREADS,
            ),
        )
        try {
            var sum: FloatArray? = null
            var usedSec = 0f
            for (segment in mine) {
                if (usedSec >= CENTROID_MAX_SEC) break
                val slice = slice(samples, segment.startSec, segment.endSec, sampleRate)
                if (slice.isEmpty()) continue
                val embedding = embed(extractor, slice, sampleRate) ?: continue
                val acc = sum ?: FloatArray(embedding.size)
                if (acc.size != embedding.size) continue
                for (i in acc.indices) acc[i] += embedding[i]
                sum = acc
                usedSec += segment.endSec - segment.startSec
            }
            return sum
        } finally {
            extractor.release()
        }
    }

    private fun embed(extractor: SpeakerEmbeddingExtractor, samples: FloatArray, sampleRate: Int): FloatArray? {
        val stream = extractor.createStream()
        try {
            stream.acceptWaveform(samples, sampleRate)
            stream.inputFinished()
            if (!extractor.isReady(stream)) return null
            return extractor.compute(stream).takeIf { it.isNotEmpty() }
        } finally {
            stream.release()
        }
    }

    companion object {
        /** Stamped on voice profiles enrolled with this extractor (future enrollment). */
        const val VERIFIER_ID = "sherpa-titanet-small-v1"

        /** Auto-clustering similarity threshold (sherpa's fast-clustering default). */
        const val CLUSTER_THRESHOLD = 0.5f

        private const val NUM_THREADS = 2
        private const val MIN_EMBED_SEGMENT_SEC = 1.0f
        private const val CENTROID_MAX_SEC = 30f

        /** Sample slice for [startSec, endSec), clamped to the array. */
        fun slice(samples: FloatArray, startSec: Float, endSec: Float, sampleRate: Int): FloatArray {
            val start = (startSec * sampleRate).toInt().coerceIn(0, samples.size)
            val end = (endSec * sampleRate).toInt().coerceIn(start, samples.size)
            return samples.copyOfRange(start, end)
        }
    }
}
