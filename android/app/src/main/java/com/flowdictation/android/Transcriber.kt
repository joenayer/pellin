package com.flowdictation.android

import android.content.Context
import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import android.os.SystemClock

/**
 * Offline speech-to-text via sherpa-onnx [OfflineRecognizer].
 *
 * Models live in APK assets under `models/<model-id>/` (see ModelCatalog and
 * scripts/fetch-deps.sh). Loading is lazy: the recognizer for the selected
 * model is created on first use, so the app (history, settings) works even
 * when model files are missing — transcription just reports a clear error.
 */
class Transcriber(appContext: Context) {
    private val assets: AssetManager = appContext.assets
    private val importedModels = ModelImportRepository(appContext)
    private val sileroVad = SileroVadRepository(appContext)
    private val prefs = Prefs(appContext)

    /**
     * Live preview seam (Round 4, wC): invoked with each phrase as it is
     * decoded *during* a take, in drain order. Set by DictationService.
     * Only the incremental feed path ([acceptUtteranceAudio]) passes a
     * segment sink into [drain] — the batch [transcribe] path and the
     * final reconciliation inside [finishUtterance] pass none, so words
     * decoded at stop can never surface as a "live" preview. The sink
     * is display-only: nothing it receives is read back into any result.
     */
    @Volatile
    var onLiveSegmentDecoded: ((String) -> Unit)? = null

    private var recognizer: OfflineRecognizer? = null
    private var loadedModelId: String? = null
    private var vad: Vad? = null
    private var loadedSensitiveVad: Boolean? = null
    private var utterance: IncrementalVadSession? = null

    /**
     * The current take's decoded segments, in drain order, aligned 1:1 with
     * the texts [drain] appends. Reset wherever a take starts; read once at
     * final assembly by [assembleTakeText] for the trailing-segment gate
     * and the segment diagnostics.
     */
    private val takeSegments = ArrayList<SegmentSignal>()

    /**
     * Round 15 (F10): wall-clock decode time of each segment in
     * [takeSegments], aligned 1:1 with it (same reset points, appended in
     * the same drain step). Read once at final assembly by
     * [assembleTakeText] to stamp the per-take diagnostics; never read
     * anywhere else, so with the developer switch off nothing changes.
     */
    private val takeDecodeMs = ArrayList<Long>()

    var lastError: String? = null
        private set

    /**
     * The language the engine reported for the most recent decode (I-086),
     * or null when it reported none. Only meaningful when the opt-in Auto
     * language ran — [LanguagePolicy.detectedToRecord] decides whether a
     * take records it; English-only engines report nothing useful here.
     */
    @Volatile
    var lastDetectedLanguage: String? = null
        private set

    private var loadedLanguage: String? = null

    val isLoaded: Boolean
        get() = recognizer != null

    val currentModelId: String?
        get() = loadedModelId

    /**
     * Ensures the recognizer for [modelId] is loaded. Returns false (with
     * [lastError] set) when model files are missing or native init fails.
     */
    @Synchronized
    fun ensureLoaded(modelId: String): Boolean {
        cancelUtterance()
        val spec = ModelCatalog.spec(modelId)
        // I-086: the resolved language is part of the loaded configuration —
        // changing it reloads the recognizer; the default resolution is the
        // "en" the recognizer has always been built with.
        val language = spec?.let { LanguagePolicy.resolve(prefs.languageForModel(it.id), it) }
        if (recognizer != null && loadedModelId == modelId && loadedSensitiveVad == prefs.sensitiveVad &&
            loadedLanguage == language
        ) return true
        release()
        lastError = null
        if (spec == null) {
            lastError = "The speech model could not load. Try again, or choose another model in Settings."
            return false
        }
        val files = try {
            resolveFiles(spec)
        } catch (e: Exception) {
            lastError = "The speech model could not load. Try again, or choose another model in Settings."
            return false
        }
        if (files == null) {
            lastError = "This speech model is not installed. Open Settings to download a model."
            return false
        }
        return try {
            val started = SystemClock.elapsedRealtime()
            val external = importedModels.directory(spec.id).isDirectory
            recognizer = OfflineRecognizer(
                assetManager = if (external) null else assets,
                config = configuration(spec, files, LanguagePolicy.whisperLanguage(prefs.languageForModel(spec.id), spec)),
            )
            if (spec.kind == ModelKind.PARAKEET) {
                val vadModel = sileroVad.resolve()
                // maxSpeechDuration stays at 20 s as a native safety net only:
                // past it sherpa-onnx merely gets stricter (threshold 0.9,
                // 0.1 s silence), which loud unbroken speech may never trip.
                // The real open-phrase bound is OpenPhraseSplitter, with the
                // limits the user picked in Settings (PhraseSplitterMode;
                // 8–10 s unless relaxed or off), applied identically in
                // batch and incremental feeding below.
                vad = Vad(assetManager = if (vadModel.fromAssets) assets else null, config = VadModelConfig(
                    sileroVadModelConfig = SileroVadModelConfig(model = vadModel.path,
                        threshold = if (prefs.sensitiveVad) 0.35f else 0.5f,
                        minSilenceDuration = 0.5f, minSpeechDuration = 0.25f, maxSpeechDuration = 20f),
                    numThreads = 1,
                ))
            }
            loadedModelId = modelId
            loadedLanguage = language
            loadedSensitiveVad = prefs.sensitiveVad
            prefs.lastModelLoadMs = SystemClock.elapsedRealtime() - started
            prefs.lastLoadedModel = spec.displayName
            true
        } catch (e: Throwable) {
            // Throwable, not Exception: a JNI UnsatisfiedLinkError must also
            // report cleanly instead of crashing with the service stuck busy.
            lastError = "The speech model could not load. Try again, or choose another model in Settings."
            release()
            false
        }
    }

    /**
     * Transcribes 16 kHz mono samples. Throws IllegalStateException when no
     * model is loaded; throws on empty audio.
     */
    @Synchronized
    fun transcribe(samples: FloatArray, sampleRate: Int = 16000): String {
        cancelUtterance()
        takeSegments.clear()
        takeDecodeMs.clear()
        val rec = recognizer
            ?: throw IllegalStateException(lastError ?: "Recognizer not loaded")
        require(samples.isNotEmpty()) { "No audio captured" }
        // Cut the below-floor tail (post-sentence breath/room/tap noise)
        // before any decode, so it can never be rendered as a trailing word.
        val audio = EndSilenceTrim.trim(samples, sampleRate)
        val detector = vad ?: return decodeWholeTake(rec, audio, sampleRate)
        require(sampleRate == 16000) { "Parakeet pause detection requires 16 kHz audio" }
        detector.reset()
        val text = ArrayList<String>()
        val splitter = PhraseSplitterSettings.create(prefs.phraseSplitterMode)
        try {
            var offset = 0
            while (offset < audio.size) {
                // Silero requires 512-sample windows. Pad only the final partial window.
                val window = FloatArray(512)
                val count = minOf(window.size, audio.size - offset)
                audio.copyInto(window, endIndex = offset + count, startIndex = offset)
                feedWindow(rec, detector, text, splitter, window, count)
                offset += count
            }
            detector.flush()
            drain(rec, detector, text, sampleRate, splitter)
            return assembleTakeText(text)
        } finally { detector.reset() }
    }

    /** Start feeding complete microphone chunks into Parakeet's existing Silero VAD. */
    @Synchronized
    fun beginUtterance(): Boolean {
        cancelUtterance()
        takeSegments.clear()
        takeDecodeMs.clear()
        val detector = vad ?: return false
        if (recognizer == null) return false
        return try {
            detector.reset()
            utterance = IncrementalVadSession(
                PhraseSplitterSettings.create(prefs.phraseSplitterMode),
            )
            true
        } catch (_: Throwable) {
            runCatching { detector.reset() }
            utterance = null
            false
        }
    }

    /** Accept any chunk length; only complete 512-sample windows reach Silero. */
    @Synchronized
    fun acceptUtteranceAudio(samples: FloatArray) {
        val session = utterance ?: return
        if (samples.isEmpty() || session.requiresBatchFallback) return
        val rec = recognizer ?: run {
            session.fail(IllegalStateException("Recognizer released during dictation"))
            return
        }
        val detector = vad ?: run {
            session.fail(IllegalStateException("VAD released during dictation"))
            return
        }
        try {
            session.audio.append(samples) { window ->
                // wC: the one live-preview feed in the recognizer. The
                // sink is the service's current callback, read per window
                // so a take boundary cannot leak one take's phrases into
                // another take's preview.
                feedWindow(
                    rec, detector, session.text, session.splitter, window, window.size,
                    onSegment = { decoded -> onLiveSegmentDecoded?.invoke(decoded) },
                )
            }
        } catch (failure: Throwable) {
            // Stop can safely restart with the full captured audio if JNI fails
            // while processing an early window.
            session.fail(failure)
        }
    }

    /**
     * Finish incremental VAD and decode. The final capture is authoritative:
     * append only audio not already accepted, or restart from the full sample
     * array if the streamed count is inconsistent or any native step failed.
     */
    @Synchronized
    fun finishUtterance(fullSamples: FloatArray): String {
        val session = utterance ?: return transcribe(fullSamples)
        utterance = null
        val detector = vad
        try {
            require(fullSamples.isNotEmpty()) { "No audio captured" }
            val rec = recognizer ?: throw IllegalStateException(lastError ?: "Recognizer not loaded")
            if (detector == null) return transcribe(fullSamples)
            if (session.requiresBatchFallback) return transcribe(fullSamples)
            // The live path feeds windows as they arrive and never
            // re-examines the whole take, so EndSilenceTrim (batch-only)
            // would never remove a below-floor tail here. When the trim
            // boundary falls inside the already-streamed prefix, the tail
            // was already decoded: fall back to the batch path, which
            // trims. A take with no below-floor tail keeps its incremental
            // result untouched.
            if (incrementalTrimForcesBatch(
                    EndSilenceTrim.trimmedEnd(fullSamples),
                    session.audio.sampleCount,
                )
            ) {
                return transcribe(fullSamples)
            }
            if (!session.audio.reconcile(fullSamples) { window ->
                    feedWindow(rec, detector, session.text, session.splitter, window, window.size)
                }) {
                return transcribe(fullSamples)
            }
            session.audio.finishWindow()?.let { window ->
                val realCount = fullSamples.size % IncrementalVadAudioBuffer.WINDOW_SIZE
                feedWindow(rec, detector, session.text, session.splitter, window, realCount)
            }
            detector.flush()
            drain(rec, detector, session.text, SAMPLE_RATE, session.splitter)
            return assembleTakeText(session.text)
        } catch (_: Throwable) {
            // A failed incremental pass must not lose words or partial audio.
            return transcribe(fullSamples)
        } finally {
            runCatching { detector?.reset() }
            session.clear()
        }
    }

    /** Drop all partial words and samples, then leave the detector ready again. */
    @Synchronized
    fun cancelUtterance() {
        val session = utterance
        utterance = null
        session?.clear()
        takeSegments.clear()
        takeDecodeMs.clear()
        runCatching { vad?.reset() }
    }

    /**
     * Feed one 512-sample window, first closing an over-long open phrase at a
     * low-energy frame when [splitter] asks. Batch and incremental paths share
     * this exact sequence so both segment (and transcribe) identically.
     */
    private fun feedWindow(
        rec: OfflineRecognizer,
        detector: Vad,
        text: MutableList<String>,
        splitter: OpenPhraseSplitter,
        window: FloatArray,
        realCount: Int,
        // wC: non-null only on the live incremental feed (see
        // [onLiveSegmentDecoded]); every other caller keeps the default.
        onSegment: ((String) -> Unit)? = null,
    ) {
        val rms = OpenPhraseSplitter.windowRms(window, realCount)
        if (splitter.shouldSplitBefore(rms)) {
            detector.flush()
            drain(rec, detector, text, SAMPLE_RATE, splitter, onSegment)
            // Flush is a no-op when no speech is open; restart the bound either way.
            splitter.onPhraseClosed()
        }
        detector.acceptWaveform(window)
        splitter.onWindowFed(rms, realCount, detector.isSpeechDetected())
        drain(rec, detector, text, SAMPLE_RATE, splitter, onSegment)
    }

    private fun drain(
        rec: OfflineRecognizer,
        detector: Vad,
        text: MutableList<String>,
        sampleRate: Int,
        splitter: OpenPhraseSplitter? = null,
        // wC: receives each phrase exactly as it is appended to [text],
        // so preview order is drain order by construction.
        onSegment: ((String) -> Unit)? = null,
    ) {
        var emitted = false
        while (!detector.empty()) {
            val segment = detector.front()
            try {
                if (segment.samples.isNotEmpty()) {
                    // F10: time every segment decode; the value is only
                    // consumed by the dev-gated diagnostics at assembly.
                    val decodeStarted = SystemClock.elapsedRealtime()
                    val decoded = decode(rec, segment.samples, sampleRate)
                    takeDecodeMs.add(SystemClock.elapsedRealtime() - decodeStarted)
                    text.add(decoded)
                    onSegment?.invoke(decoded)
                    takeSegments.add(
                        SegmentSignal(
                            durationSamples = segment.samples.size,
                            rms = OpenPhraseSplitter.windowRms(segment.samples),
                            text = decoded,
                            peak = segment.samples.maxOfOrNull { kotlin.math.abs(it) } ?: 0f,
                        ),
                    )
                    emitted = true
                }
            } finally { detector.pop() }
        }
        if (emitted) splitter?.onPhraseClosed()
    }

    /**
     * Final assembly of one take: apply the [TrailingSegmentGate] to the
     * drained segments (dropping a phantom trailing filler, if that is what
     * the last segment provably is), record the per-segment diagnostics
     * under the developer switch, and join what survives. [text] is aligned
     * 1:1 with [takeSegments].
     */
    private fun assembleTakeText(text: List<String>): String {
        val drop = TrailingSegmentGate.dropIndex(takeSegments)
        if (prefs.devDiagnosticsEnabled) {
            val now = System.currentTimeMillis()
            // F10: stamp each trace with its index in the take, its cut
            // point (start offset on the drained-speech timeline — the
            // durations of the segments drained before it), and its
            // decode time, then record ONE take summary derived from
            // those same traces into the take ring.
            var startMs = 0
            val traces = takeSegments.mapIndexed { index, segment ->
                val durationMs = segment.durationSamples * 1000 / SAMPLE_RATE
                val trace = SegmentTrace(
                    timeMs = now,
                    durationMs = durationMs,
                    rms = segment.rms,
                    wordCount = segment.text.split(Regex("\\s+")).count { it.isNotBlank() },
                    decision = if (index == drop) {
                        SegmentDecision.DROPPED_TRAILING_FILLER
                    } else {
                        SegmentDecision.KEPT
                    },
                    segmentIndex = index,
                    startMsInTake = startMs,
                    decodeMs = takeDecodeMs.getOrElse(index) { -1L },
                )
                startMs += durationMs
                trace
            }
            traces.forEach { SegmentDiagnostics.record(it) }
            if (traces.isNotEmpty()) {
                SegmentDiagnostics.recordTake(SegmentDiagnostics.takeTrace(now, traces))
            }
        }
        val kept = if (drop == null) text else text.filterIndexed { index, _ -> index != drop }
        return joinSegments(kept)
    }

    /**
     * The non-VAD path (non-Parakeet models): the whole take decodes in
     * one [decode] call, so there are no drained segments to assemble.
     * F10 still records a one-segment take under the same dev gate, so
     * per-take diagnostics exist for every engine; with the switch off
     * this is exactly the old direct decode.
     */
    private fun decodeWholeTake(rec: OfflineRecognizer, samples: FloatArray, sampleRate: Int): String {
        val decodeStarted = SystemClock.elapsedRealtime()
        val text = decode(rec, samples, sampleRate)
        val decodeMs = SystemClock.elapsedRealtime() - decodeStarted
        if (prefs.devDiagnosticsEnabled) {
            val now = System.currentTimeMillis()
            val trace = SegmentTrace(
                timeMs = now,
                durationMs = samples.size * 1000 / sampleRate,
                rms = OpenPhraseSplitter.windowRms(samples),
                wordCount = text.split(Regex("\\s+")).count { it.isNotBlank() },
                decision = SegmentDecision.KEPT,
                segmentIndex = 0,
                startMsInTake = 0,
                decodeMs = decodeMs,
            )
            SegmentDiagnostics.record(trace)
            SegmentDiagnostics.recordTake(SegmentDiagnostics.takeTrace(now, listOf(trace)))
        }
        return text
    }

    private fun joinSegments(text: List<String>): String =
        text.filter { it.isNotBlank() }.joinToString(" ").trim()

    private fun decode(rec: OfflineRecognizer, samples: FloatArray, sampleRate: Int): String {
        val stream = rec.createStream()
        try {
            // R4 P0: never decode edge-to-edge — the first and last words
            // of a segment (or take) need silence context around them or
            // the model clips them (see DecodePadding).
            stream.acceptWaveform(DecodePadding.pad(samples, sampleRate), sampleRate)
            rec.decode(stream)
            val result = rec.getResult(stream)
            lastDetectedLanguage = result.lang.takeIf { it.isNotBlank() }
            return result.text.trim()
        } finally {
            stream.release()
        }
    }

    @Synchronized
    fun release() {
        cancelUtterance()
        try { vad?.release() } catch (_: Exception) {}
        vad = null
        try {
            recognizer?.release()
        } catch (ignored: Exception) {
        }
        recognizer = null
        loadedModelId = null
        loadedLanguage = null
        loadedSensitiveVad = null
    }

    private fun resolveFiles(spec: ModelSpec): ModelImportFiles? {
        val imported = importedModels.directory(spec.id)
        if (imported.isDirectory) {
            return ModelImportFiles.resolve(spec, imported.list()?.toList().orEmpty()) {
                java.io.File(imported, it).absolutePath
            }
        }
        val dir = ModelCatalog.assetDir(spec.id)
        return ModelImportFiles.resolve(spec, assets.list(dir)?.toList().orEmpty()) { "$dir/$it" }
    }

    companion object {
        private const val SAMPLE_RATE = 16000


        /** Opens and releases a staged model before it becomes selectable. */
        fun validateImport(spec: ModelSpec, directory: java.io.File) {
            val files = ModelImportFiles.resolve(spec, directory.list()?.toList().orEmpty()) {
                java.io.File(directory, it).absolutePath
            } ?: error("The archive is missing required speech-model files.")
            OfflineRecognizer(config = configuration(spec, files)).release()
        }

        private fun configuration(spec: ModelSpec, files: ModelImportFiles, whisperLanguage: String = Prefs.LANGUAGE): OfflineRecognizerConfig {
            val threads = recognizerThreadCount(Runtime.getRuntime().availableProcessors())
            val model = OfflineModelConfig(numThreads = threads, tokens = files.tokens)
            when (spec.kind) {
                ModelKind.PARAKEET -> {
                    model.transducer = OfflineTransducerModelConfig(
                        encoder = files.encoder, decoder = files.decoder, joiner = files.joiner,
                    )
                    model.modelType = "nemo_transducer"
                }
                ModelKind.WHISPER -> model.whisper = OfflineWhisperModelConfig(
                    encoder = files.encoder, decoder = files.decoder,
                    // I-086: resolved by LanguagePolicy from the stored
                    // selection; "" is sherpa-onnx Whisper's auto-detect
                    // request, reachable only for a multilingual model.
                    language = whisperLanguage, task = "transcribe",
                )
                ModelKind.MOONSHINE -> model.moonshine = OfflineMoonshineModelConfig(
                    preprocessor = files.preprocessor, encoder = files.encoder,
                    uncachedDecoder = files.uncachedDecoder, cachedDecoder = files.cachedDecoder,
                )
            }
            // 1.4 deliberately uses post-ASR vocabulary replacement for every engine.
            // The 1.13.8 Kotlin API exposes hotwordsFile/Score and modelingUnit/bpeVocab,
            // and upstream NeMo TDT has a beam-search context graph. However our installed
            // Parakeet inputs contain tokens.txt, not a verified BPE encoder vocabulary,
            // and Android biasing accuracy/stability has not been validated. Do not switch
            // decoders or feed unencoded words into native code. Vocabulary changes are
            // read after recognition, so they need no model reload and respect idle unload.
            return OfflineRecognizerConfig(modelConfig = model)
        }
    }
}

/**
 * Whether finishing an incremental take must fall back to the batch path
 * for [EndSilenceTrim] to apply: the trim cuts at [trimmedEnd], so when
 * that boundary falls inside the [streamedSamples] already fed to the VAD
 * (and possibly already decoded), only a batch decode of the full take —
 * which trims before decoding — can honour it. Pure decision, JVM-tested.
 */
internal fun incrementalTrimForcesBatch(trimmedEnd: Int, streamedSamples: Int): Boolean =
    trimmedEnd < streamedSamples
