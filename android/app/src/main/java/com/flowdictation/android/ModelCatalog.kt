package com.flowdictation.android

/** Which sherpa-onnx model family a catalog entry uses. */
enum class ModelKind {
    WHISPER,
    MOONSHINE,
    PARAKEET,
}

/**
 * One downloadable on-device model.
 *
 * @param id Directory name under assets/models/ and the persisted setting value.
 * @param displayName Shown in Settings.
 * @param kind sherpa-onnx config family to build.
 * @param downloadUrl Tarball URL (see README for versions/licenses).
 * @param approxSizeMb Approximate extracted footprint, for the Settings info line.
 * @param blurb One-line size/accuracy tradeoff note.
 * @param license Upstream licence label for the model weights, verified per
 *   model against its authoritative source (see THIRD_PARTY_NOTICES.md).
 *   Required, with no default: a new entry cannot silently inherit a label.
 */
data class ModelSpec(
    val id: String,
    val displayName: String,
    val kind: ModelKind,
    val downloadUrl: String,
    val approxSizeMb: Int,
    val blurb: String,
    /** SHA-256 of the official archive, verified before imported/downloaded models are used. */
    val archiveSha256: String? = null,
    val license: String,
    val archiveSizeBytes: Long = 0,
    val installationSpaceMb: Int = approxSizeMb,
    /**
     * Language codes this model can transcribe (I-086). Most entries are
     * English-only; a multilingual entry lists each of its languages,
     * which is what makes the opt-in "Auto" language option available
     * while it is the active model.
     */
    val languages: List<String> = listOf("en"),
)

/** v1 model catalog. Offline; English-only except the multilingual Whisper Base. */
object ModelCatalog {
    const val RECOMMENDED_MODEL_ID = "nemo-parakeet-tdt-0.6b-v2-int8"
    const val DEFAULT_MODEL_ID = RECOMMENDED_MODEL_ID

    private const val ASR_MODELS =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models"

    val models: List<ModelSpec> = listOf(
        ModelSpec(
            id = "nemo-parakeet-tdt-0.6b-v2-int8",
            displayName = "NVIDIA Parakeet TDT 0.6B v2 int8 (recommended)",
            kind = ModelKind.PARAKEET,
            downloadUrl = "$ASR_MODELS/sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8.tar.bz2",
            approxSizeMb = 661,
            blurb = "Recommended English model. Downloads separately; Silero detects pauses to divide speech into shorter sections. Requires more memory than Tiny models.",
            archiveSizeBytes = 482468385,
            installationSpaceMb = 1800,
            archiveSha256 = "157c157bc51155e03e37d2466522a3a737dd9c72bb25f36eb18912964161e1ad",
            license = "CC-BY-4.0",
        ),
        ModelSpec(
            id = "moonshine-tiny-en-int8",
            displayName = "Moonshine Tiny",
            kind = ModelKind.MOONSHINE,
            downloadUrl = "$ASR_MODELS/sherpa-onnx-moonshine-tiny-en-int8.tar.bz2",
            approxSizeMb = 120,
            blurb = "Compact legacy model. English-only. Matches the Linux fallback engine.",
            archiveSha256 = "d5fe6ec4334fef36255b2a4010412cad4c007e33103fec62fb5d17cad88086f2",
            license = "MIT",
        ),
        ModelSpec(
            id = "whisper-tiny.en",
            displayName = "Whisper Tiny.en",
            kind = ModelKind.WHISPER,
            downloadUrl = "$ASR_MODELS/sherpa-onnx-whisper-tiny.en.tar.bz2",
            approxSizeMb = 104,
            blurb = "Compact alternative model. Accuracy and processing time depend on your speech and phone.",
            archiveSizeBytes = 118071777,
            installationSpaceMb = 450,
            archiveSha256 = "2bd6cf965c8bb3e068ef9fa2191387ee63a9dfa2a4e37582a8109641c20005dd",
            // OpenAI's Hugging Face cards for the .en Whisper models declare
            // Apache-2.0, while the openai/whisper repo LICENSE is MIT. The
            // more restrictive label is recorded; see THIRD_PARTY_NOTICES.md.
            license = "Apache-2.0",
        ),
        ModelSpec(
            id = "whisper-base.en",
            displayName = "Whisper Base.en",
            kind = ModelKind.WHISPER,
            downloadUrl = "$ASR_MODELS/sherpa-onnx-whisper-base.en.tar.bz2",
            // Verified retained int8 files: 160,626,066 bytes.
            approxSizeMb = 161,
            blurb = "Larger alternative that may process more slowly. Accuracy depends on your speech and phone.",
            archiveSizeBytes = 208576005,
            installationSpaceMb = 750,
            archiveSha256 = "475bc7052ce299c007f6d5d5407ba8601f819a2867f6eecee510ed17df581542",
            // Apache-2.0 per OpenAI's Hugging Face card; see the Tiny.en note.
            license = "Apache-2.0",
        ),
        ModelSpec(
            id = "whisper-base",
            displayName = "Whisper Base (multilingual)",
            kind = ModelKind.WHISPER,
            downloadUrl = "$ASR_MODELS/sherpa-onnx-whisper-base.tar.bz2",
            // Verified retained int8 files: 160,609,290 bytes.
            approxSizeMb = 161,
            blurb = "Multilingual model: 100 languages, and it can detect the language for you (the Auto option). Slower than the English-only models, and accuracy varies by language. The English-only stages (cleanup, spoken commands, number formatting) are skipped for other languages.",
            archiveSizeBytes = 207557382,
            installationSpaceMb = 750,
            archiveSha256 = "911b2083efd7c0dca2ac3b358b75222660dc09fb716d64fbfc417ba6c99ff3de",
            // OpenAI's Hugging Face card for whisper-base declares
            // Apache-2.0, while the openai/whisper repo LICENSE is MIT. The
            // more restrictive label is recorded; see THIRD_PARTY_NOTICES.md.
            license = "Apache-2.0",
            // The Whisper language set, in OpenAI's tokenizer order
            // (openai/whisper whisper/tokenizer.py LANGUAGES, incl. "yue").
            languages = listOf(
                "en", "zh", "de", "es", "ru", "ko", "fr", "ja", "pt", "tr",
                "pl", "ca", "nl", "ar", "sv", "it", "id", "hi", "fi", "vi",
                "he", "uk", "el", "ms", "cs", "ro", "da", "hu", "ta", "no",
                "th", "ur", "hr", "bg", "lt", "la", "mi", "ml", "cy", "sk",
                "te", "fa", "lv", "bn", "sr", "az", "sl", "kn", "et", "mk",
                "br", "eu", "is", "hy", "ne", "mn", "bs", "kk", "sq", "sw",
                "gl", "mr", "pa", "si", "km", "sn", "yo", "so", "af", "oc",
                "ka", "be", "tg", "sd", "gu", "am", "yi", "lo", "uz", "fo",
                "ht", "ps", "tk", "nn", "mt", "sa", "lb", "my", "bo", "tl",
                "mg", "as", "tt", "haw", "ln", "ha", "ba", "jw", "su", "yue",
            ),
        ),
    )

    /**
     * The language phrase for the model info line and the download
     * confirmation: the language's display name for a single-language
     * model, the plain count for a multilingual one. Never a hard-coded
     * "English" — a multilingual entry would make that a lie in exactly
     * the two places a person reads before choosing a model.
     */
    fun languageLabel(spec: ModelSpec): String =
        if (spec.languages.size == 1) LanguagePolicy.displayName(spec.languages.single())
        else "${spec.languages.size} languages"

    /**
     * The download size shown to users, in whole decimal MB rounded up:
     * a known archive never reads as smaller than it is, and Parakeet's
     * 482,468,385-byte archive reads as the 483 MB the first-run card
     * already promises. Zero (unknown size) stays zero.
     */
    fun downloadSizeMb(archiveSizeBytes: Long): Long =
        if (archiveSizeBytes <= 0) 0 else (archiveSizeBytes + 999_999) / 1_000_000

    /**
     * The model picker's radio label (Batch B, I-035): an uninstalled
     * model carries its download size, so the deciding number is visible
     * before the tap; an unknown size (Moonshine) appends nothing, and
     * installed rows are the bare name as before.
     *
     * M2-02: an uninstalled model with a kept partial download
     * ([partialBytes] > 0) says so instead — the kept megabytes are
     * resumable state the user already owns, and hiding them made a
     * paused download indistinguishable from a never-started one. The
     * kept size uses the same round-up decimal MB as the download size.
     *
     * R3-17: the partial label also carries the total when the catalog
     * knows it ("keeps X MB of Y MB") — kept megabytes alone do not say
     * how far along the download is. An unknown total (Moonshine)
     * appends nothing, as elsewhere in this catalog.
     */
    fun pickerLabel(spec: ModelSpec, installed: Boolean, partialBytes: Long = 0): String = when {
        installed -> spec.displayName
        partialBytes > 0 ->
            if (spec.archiveSizeBytes > 0) {
                "${spec.displayName} — partly downloaded (resume keeps ${downloadSizeMb(partialBytes)} MB " +
                    "of ${downloadSizeMb(spec.archiveSizeBytes)} MB)"
            } else {
                "${spec.displayName} — partly downloaded (resume keeps ${downloadSizeMb(partialBytes)} MB)"
            }
        spec.archiveSizeBytes > 0 ->
            "${spec.displayName} — ${downloadSizeMb(spec.archiveSizeBytes)} MB download (not installed)"
        else -> "${spec.displayName} (not installed)"
    }

    /**
     * The download-confirmation dialog's message (Batch B, I-034/I-037):
     * the installed size is phrased "on this phone", matching the model
     * info line, and the download clause is omitted entirely when the
     * archive size is unknown — never "Download: 0 MB."
     */
    fun downloadConfirmationMessage(spec: ModelSpec): String = buildString {
        append(spec.blurb)
        append("\n\n" + languageLabel(spec) + " · " + spec.license + " license\nAbout " + spec.approxSizeMb + " MB on this phone.")
        if (spec.archiveSizeBytes > 0) {
            append(" Download: " + downloadSizeMb(spec.archiveSizeBytes) + " MB.")
        }
        append("\nKeep about " + spec.installationSpaceMb + " MB free while installing." +
            "\nThe download uses the internet; speech processing stays on your phone.")
    }

    fun spec(id: String): ModelSpec? = models.find { it.id == id }
    fun recommended(): ModelSpec = requireNotNull(spec(RECOMMENDED_MODEL_ID))

    /** Asset subdirectory for a model id, e.g. "models/moonshine-tiny-en-int8". */
    fun assetDir(id: String): String = "models/$id"
}
