package com.flowdictation.android

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Evidence bench for stop-tail latency: (1) final-phrase decode cost vs
 * recognizer thread count, (2) Silero VAD segmentation variants — segment
 * boundaries, last-phrase decode time, and joined text vs a whole-clip
 * reference decode. Guarded: skips unless bench WAVs are staged, so the
 * normal device suites are unaffected. Never asserts accuracy; it logs
 * numbers and writes texts for host-side WER/diff.
 */
@RunWith(AndroidJUnit4::class)
class PhraseLatencyBenchDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val target: Context get() = instrumentation.targetContext
    private val args get() = InstrumentationRegistry.getArguments()

    private fun benchDir(): File {
        val fromArg = args.getString(ARG_BENCH_DIR)?.let(::File)
        val fallback = File(target.getExternalFilesDir(null) ?: target.filesDir, "flow-parakeet/bench")
        val dir = fromArg ?: fallback
        assumeTrue("Bench WAVs not staged under $dir", File(dir, "a_official.wav").isFile)
        return dir
    }

    private fun modelFiles(): ModelImportFiles {
        val spec = requireNotNull(ModelCatalog.spec(ModelCatalog.RECOMMENDED_MODEL_ID))
        val root = args.getString(ARG_MODEL_DIR)?.let(::File)
            ?: File(target.getExternalFilesDir(null) ?: target.filesDir, "flow-parakeet")
        val candidates = listOf(root, File(root, MODEL_ARCHIVE_DIR))
        val dir = candidates.firstOrNull { d ->
            ModelImportFiles.resolve(spec, d.list()?.toList().orEmpty()) { File(d, it).path } != null
        } ?: throw AssertionError("Parakeet model files not staged under $root")
        return requireNotNull(ModelImportFiles.resolve(spec, dir.list()?.toList().orEmpty()) {
            File(dir, it).path
        })
    }

    private fun recognizer(files: ModelImportFiles, threads: Int): OfflineRecognizer {
        val model = OfflineModelConfig(numThreads = threads, tokens = files.tokens)
        model.transducer = OfflineTransducerModelConfig(
            encoder = files.encoder, decoder = files.decoder, joiner = files.joiner,
        )
        model.modelType = "nemo_transducer"
        return OfflineRecognizer(config = OfflineRecognizerConfig(modelConfig = model))
    }

    private fun decode(rec: OfflineRecognizer, samples: FloatArray): Pair<String, Long> {
        val start = SystemClock.elapsedRealtimeNanos()
        val stream = rec.createStream()
        try {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            rec.decode(stream)
            val text = rec.getResult(stream).text.trim()
            return text to (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000L
        } finally {
            stream.release()
        }
    }

    @Test
    fun threadCountDecodeBench() {
        val dir = benchDir()
        val files = modelFiles()
        val clips = listOf("a_official.wav", "phrase8.wav", "phrase10.wav", "phrase20.wav")
            .map { it to readWav(File(dir, it)) }
        val cores = Runtime.getRuntime().availableProcessors()
        Log.i(TAG, "BENCH threads availableProcessors=$cores")
        for (threads in listOf(1, 2, 4)) {
            val rec = recognizer(files, threads)
            try {
                decode(rec, clips.first().second) // warmup
                for ((name, samples) in clips) {
                    val times = (1..3).map { decode(rec, samples).second }.sorted()
                    val audioMs = samples.size * 1000L / SAMPLE_RATE
                    val median = times[1]
                    Log.i(
                        TAG,
                        "BENCH threads=$threads clip=$name audioMs=$audioMs decodeMs=$median " +
                            "runs=${times.joinToString(",")} rtf=${"%.3f".format(median.toDouble() / audioMs)}",
                    )
                }
            } finally {
                rec.release()
            }
        }
    }

    private data class Variant(
        val name: String,
        val minSilence: Float,
        val maxSpeech: Float,
        val splitSoftSec: Int? = null,
        val splitHardSec: Int = 0,
    )

    private fun vad(variant: Variant): Vad {
        val vadModel = SileroVadRepository(target).resolve()
        return Vad(
            assetManager = if (vadModel.fromAssets) target.assets else null,
            config = VadModelConfig(
                sileroVadModelConfig = SileroVadModelConfig(
                    model = vadModel.path, threshold = 0.5f,
                    minSilenceDuration = variant.minSilence,
                    minSpeechDuration = 0.25f,
                    maxSpeechDuration = variant.maxSpeech,
                ),
                numThreads = 1,
            ),
        )
    }

    /** Batch-style VAD segmentation + per-segment decode, mirroring Transcriber.transcribe. */
    private fun runVariant(
        rec: OfflineRecognizer,
        variant: Variant,
        samples: FloatArray,
    ): Triple<String, List<Int>, Long> {
        val detector = vad(variant)
        val splitter = variant.splitSoftSec?.let { soft ->
            OpenPhraseSplitter(
                softLimitSamples = soft * SAMPLE_RATE,
                hardLimitSamples = variant.splitHardSec * SAMPLE_RATE,
            )
        }
        try {
            val texts = ArrayList<String>()
            val segmentStarts = ArrayList<Int>()
            var lastDecodeMs = 0L
            var lastSamples = 0
            fun drain(): Int {
                var emitted = 0
                while (!detector.empty()) {
                    val segment = detector.front()
                    try {
                        if (segment.samples.isNotEmpty()) {
                            segmentStarts.add(segment.start)
                            val (text, ms) = decode(rec, segment.samples)
                            texts.add(text)
                            lastDecodeMs = ms
                            lastSamples = segment.samples.size
                            emitted++
                        }
                    } finally {
                        detector.pop()
                    }
                }
                if (emitted > 0) splitter?.onPhraseClosed()
                return emitted
            }
            var offset = 0
            while (offset < samples.size) {
                val window = FloatArray(512)
                val count = minOf(window.size, samples.size - offset)
                samples.copyInto(window, endIndex = offset + count, startIndex = offset)
                if (splitter != null) {
                    val rms = OpenPhraseSplitter.windowRms(window, count)
                    if (splitter.shouldSplitBefore(rms)) {
                        detector.flush()
                        drain()
                        splitter.onPhraseClosed()
                    }
                    detector.acceptWaveform(window)
                    splitter.onWindowFed(rms, count)
                } else {
                    detector.acceptWaveform(window)
                }
                drain()
                offset += count
            }
            detector.flush()
            drain()
            val joined = texts.filter { it.isNotBlank() }.joinToString(" ").trim()
            val starts = segmentStarts + Int.MAX_VALUE
            val durationsMs = (0 until segmentStarts.size).map { i ->
                val end = if (i + 1 < segmentStarts.size) segmentStarts[i + 1] else samples.size
                ((end - starts[i]) * 1000L / SAMPLE_RATE).toInt()
            }
            Log.i(
                TAG,
                "BENCH variant-segments=${variant.name} count=${segmentStarts.size} " +
                    "durationsMs=${durationsMs.joinToString(",")} lastSegAudioMs=${lastSamples * 1000L / SAMPLE_RATE}",
            )
            return Triple(joined, durationsMs, lastDecodeMs)
        } finally {
            detector.release()
        }
    }

    @Test
    fun vadVariantBench() {
        val dir = benchDir()
        val files = modelFiles()
        val outDir = File(target.getExternalFilesDir(null) ?: target.filesDir, "bench-results")
        outDir.mkdirs()
        val variants = listOf(
            Variant("cur_s050_m20", 0.5f, 20f),
            Variant("s030_m20", 0.3f, 20f),
            Variant("s050_m10", 0.5f, 10f),
            Variant("s030_m10", 0.3f, 10f),
            Variant("s050_m08", 0.5f, 8f),
            Variant("s030_m08", 0.3f, 8f),
            Variant("flush8_10", 0.5f, 20f, splitSoftSec = 8, splitHardSec = 10),
            Variant("flush10_12", 0.5f, 20f, splitSoftSec = 10, splitHardSec = 12),
            Variant("flush8_10_s030", 0.3f, 20f, splitSoftSec = 8, splitHardSec = 10),
        )
        val rec = recognizer(files, 2)
        try {
            for (clipName in listOf("a_official.wav", "b_long27.wav", "c_multiphrase.wav", "d_tight.wav")) {
                val samples = readWav(File(dir, clipName))
                val stem = clipName.removeSuffix(".wav")
                val (refText, refMs) = decode(rec, samples)
                File(outDir, "$stem.ref.txt").writeText(refText)
                Log.i(TAG, "BENCH clip=$stem refWholeDecodeMs=$refMs audioMs=${samples.size * 1000L / SAMPLE_RATE}")
                for (variant in variants) {
                    val start = SystemClock.elapsedRealtimeNanos()
                    val (text, durations, lastMs) = runVariant(rec, variant, samples)
                    val totalMs = (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000L
                    File(outDir, "$stem.${variant.name}.txt").writeText(text)
                    Log.i(
                        TAG,
                        "BENCH clip=$stem variant=${variant.name} segments=${durations.size} " +
                            "maxSegMs=${durations.maxOrNull() ?: 0} lastDecodeMs=$lastMs totalMs=$totalMs " +
                            "chars=${text.length}",
                    )
                }
            }
        } finally {
            rec.release()
        }
        assertTrue("bench results written", outDir.list()?.isNotEmpty() == true)
    }

    private fun readWav(file: File): FloatArray {
        assertTrue("Bench WAV missing: $file", file.isFile)
        val shorts = AudioCapture.parseDebugWav(file.readBytes(), SAMPLE_RATE)
        assertTrue("Bench WAV must be PCM16 mono 16kHz: $file", shorts != null)
        return FloatArray(shorts!!.size) { shorts[it] / 32768f }
    }

    private companion object {
        const val ARG_MODEL_DIR = "parakeetModelDir"
        const val ARG_BENCH_DIR = "benchDir"
        const val MODEL_ARCHIVE_DIR = "sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8"
        const val SAMPLE_RATE = 16_000
        const val TAG = "FlowPhraseBench"
    }
}
