package com.flowdictation.android

import java.util.Locale

/**
 * I-086 (C18): dictation language selection and the opt-in "Auto" option.
 *
 * The picker offers a model's languages by display name (never raw codes).
 * "Auto" appears only when the active model supports more than one
 * language — the only case where the engine can detect anything. For an
 * English-only model the picker shows "English", Auto is not offered, and
 * resolution returns exactly the "en" the transcriber has always received.
 * Whisper Base (multilingual) is the first catalog entry where Auto and
 * the other languages resolve for real. A stored "Auto" left over from a
 * multilingual model falls back to the active model's single language —
 * it never errors and never sends a detection request the model cannot
 * honour.
 */
object LanguagePolicy {
    /** Stored value for the opt-in automatic language detection. */
    const val AUTO = "auto"

    /** The picker's label for a stored value: a display name, not a code. */
    fun displayName(code: String): String = when (code) {
        AUTO -> "Auto"
        else -> Locale.forLanguageTag(code).getDisplayLanguage(Locale.ENGLISH)
            .takeIf { it.isNotBlank() } ?: code
    }

    /** True when [spec] can run more than one language, so detection exists. */
    fun supportsAuto(spec: ModelSpec): Boolean = spec.languages.size > 1

    /** Values the picker offers for [spec], Auto first when it exists. */
    fun optionsFor(spec: ModelSpec): List<String> =
        if (supportsAuto(spec)) listOf(AUTO) + spec.languages else spec.languages

    /**
     * The effective selection for [spec]: the stored value when the model
     * supports it, otherwise the model's own (first) language.
     */
    fun resolve(stored: String, spec: ModelSpec): String = when {
        stored == AUTO && supportsAuto(spec) -> AUTO
        stored == AUTO -> spec.languages.first()
        stored in spec.languages -> stored
        else -> spec.languages.first()
    }

    /**
     * The language string handed to the Whisper engine config. sherpa-onnx
     * Whisper auto-detects when its language is empty, so a resolved Auto
     * becomes "" — the detection request itself. Any other model family
     * receives its languages through its own config (Parakeet and Moonshine
     * expose no language knob in sherpa-onnx; their catalog entries are
     * single-language, so resolution has already settled them).
     */
    fun whisperLanguage(stored: String, spec: ModelSpec): String {
        val resolved = resolve(stored, spec)
        return if (resolved == AUTO) "" else resolved
    }

    /**
     * The detected language worth recording on a history entry: only when
     * Auto actually ran (the stored value resolved to Auto for this model)
     * and the engine reported one. Explicit-language takes record nothing —
     * the language was the user's choice, not a detection.
     */
    fun detectedToRecord(stored: String, spec: ModelSpec, reported: String?): String? =
        if (resolve(stored, spec) == AUTO) reported?.takeIf { it.isNotBlank() } else null
}
