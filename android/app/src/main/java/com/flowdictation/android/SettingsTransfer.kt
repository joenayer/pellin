package com.flowdictation.android

import org.json.JSONArray
import org.json.JSONObject

/**
 * Settings export / import codec (S-3c). Pure: it encodes and decodes
 * over a `Map<String, Any?>` seam, so it is testable without Android.
 * [Prefs.snapshot] / [Prefs.applySnapshot] and the matching
 * BubbleControlsPrefs pair move values between the map and the stores,
 * always through the existing validating setters.
 *
 * File shape: {"format":"pellin-settings","version":1,"values":{…}}.
 * Only the keys in [KEYS] are ever written. On decode, unknown keys and
 * wrong-typed values are ignored per key and counted — one bad value
 * never fails the file. The [EXCLUDED_KEYS] are refused by design even
 * when a file carries them: consent and one-time flags are per-install
 * decisions, anti-nag state is not a preference, and measurements are
 * not settings. Vocabulary is not included — it has its own transfer.
 */
object SettingsTransfer {

    enum class Kind { STRING, BOOLEAN, INT, STRING_SET, STRING_MAP }

    data class KeySpec(val key: String, val kind: Kind)

    const val FORMAT = "pellin-settings"
    const val VERSION = 1

    val KEYS: List<KeySpec> = listOf(
        KeySpec("model_id", Kind.STRING),
        KeySpec("theme_mode", Kind.STRING),
        KeySpec("colour_scheme", Kind.STRING),
        KeySpec("bubble_enabled", Kind.BOOLEAN),
        KeySpec("auto_input_enabled", Kind.BOOLEAN),
        // SEED-8 / SEED-9: the two delivery options are ordinary choices,
        // so they travel in a settings file like their neighbours.
        KeySpec("review_before_insert", Kind.BOOLEAN),
        KeySpec("manual_only_clipboard", Kind.BOOLEAN),
        // SEED-11 (Round 4, root completion of the W10 lane's flagged
        // follow-up): the original-text retention switch travels too.
        KeySpec("history_keep_original_text", Kind.BOOLEAN),
        KeySpec("hold_to_talk", Kind.BOOLEAN),
        KeySpec("history_enabled", Kind.BOOLEAN),
        KeySpec("dictation_language", Kind.STRING),
        // Per-model language memory (Round 16 SPEC §5): a string map
        // beside the global it mirrors; older builds do not know the
        // key and ignore it on decode, exactly as the spec requires.
        KeySpec("dictation_language_by_model", Kind.STRING_MAP),
        KeySpec("history_retention_days", Kind.INT),
        KeySpec("auto_stop_silence_enabled", Kind.BOOLEAN),
        KeySpec("auto_stop_silence_seconds", Kind.INT),
        KeySpec("live_preview_enabled", Kind.BOOLEAN),
        // BUG-2: served by BubbleControlsPrefs, the single owner of the
        // bubble size — not by Prefs. Key name and INT shape are exactly
        // as in 2.3.14, so only the serving store changed and settings
        // files cross-import in both directions.
        KeySpec("bubble_size_dp", Kind.INT),
        KeySpec("idle_unload_minutes", Kind.INT),
        KeySpec("cleanup_prompt", Kind.BOOLEAN),
        // SEED-6: the cleanup preset rides beside the boolean it
        // derives (kept above for older builds importing this file);
        // on decode the preset governs — see Prefs.applySnapshot.
        KeySpec("cleanup_style", Kind.STRING),
        KeySpec("number_conversion", Kind.STRING),
        KeySpec("learn_from_edits", Kind.BOOLEAN),
        KeySpec("boost_quiet_voice", Kind.BOOLEAN),
        KeySpec("sensitive_vad", Kind.BOOLEAN),
        KeySpec("phrase_splitter_mode", Kind.STRING),
        KeySpec("only_my_voice", Kind.BOOLEAN),
        // Round 15 (Stream E): the dictation feedback switches are
        // ordinary choices and travel like their neighbours — E added
        // them to Prefs.snapshot/applySnapshot; the registry entries
        // here complete the transfer (found by the integrated gate:
        // unregistered keys are dropped at encode).
        KeySpec("dictation_sounds_enabled", Kind.BOOLEAN),
        KeySpec("dictation_vibration_enabled", Kind.BOOLEAN),
        KeySpec("dictation_sounds_on_silent", Kind.BOOLEAN),
        KeySpec("spoken_commands", Kind.BOOLEAN),
        KeySpec("formatting_enabled", Kind.BOOLEAN),
        KeySpec("bubble_number_fields_off", Kind.BOOLEAN),
        KeySpec("meeting_speakers_enabled", Kind.BOOLEAN),
        KeySpec("bubble_excluded_packages", Kind.STRING_SET),
        KeySpec("bubble_allowed_packages", Kind.STRING_SET),
        KeySpec("bubble_excluded_categories", Kind.STRING_SET),
        KeySpec("app_style_overrides", Kind.STRING_MAP),
        // Owned by BubbleControlsPrefs (the same preferences file).
        KeySpec("bubble_appearance", Kind.STRING),
        KeySpec("bubble_long_press_action", Kind.STRING),
        // wD: the bubble customization page's disc colour (an opaque
        // ARGB int) and transparency percent, also BubbleControlsPrefs.
        KeySpec("bubble_disc_color", Kind.INT),
        KeySpec("bubble_disc_alpha_percent", Kind.INT),
        // Round 15 (D-M1): the quiet-when-idle switch, also
        // BubbleControlsPrefs — registered so it travels in a settings
        // file like the other controls keys.
        KeySpec("bubble_quiet_when_idle", Kind.BOOLEAN),
    )

    /** Never exported, and ignored on import even when present. */
    val EXCLUDED_KEYS: Set<String> = setOf(
        "accessibility_disclosure_accepted",
        // The switch itself is consent-gated per install, exactly like
        // the consent flag below: it is set only through the dialog in
        // Settings, never carried in a file (R3-19).
        "dev_diagnostics_enabled",
        "dev_diagnostics_consent",
        "history_notice_shown",
        "auto_stop_notice_shown",
        "dictionary_prompt_offered",
        "dictionary_prompt_dismissed",
        "dictionary_prompt_typed_counts",
        "last_model_load_ms",
        "last_loaded_model",
        "last_dictation_timing",
        // The app lock is per-install and per-person: a file must never
        // turn a lock on somewhere else, change when it re-engages, or
        // carry a PIN record across installs (Day-6 #5).
        "app_lock_enabled",
        "app_lock_timeout_seconds",
        "app_lock_pin_record",
        // Derived from the voice-profile file, not a choice.
        "voice_profile_enrolled",
        // A usage record, not a choice.
        "recent_target_packages",
    )

    data class Decoded(val values: Map<String, Any?>, val ignored: Int)

    fun encode(values: Map<String, Any?>): String {
        val inner = JSONObject()
        KEYS.forEach { spec ->
            val value = values[spec.key] ?: return@forEach
            when (spec.kind) {
                Kind.STRING -> (value as? String)?.let { inner.put(spec.key, it) }
                Kind.BOOLEAN -> (value as? Boolean)?.let { inner.put(spec.key, it) }
                Kind.INT -> (value as? Number)?.let { inner.put(spec.key, it.toInt()) }
                Kind.STRING_SET -> (value as? Set<*>)?.let { set ->
                    inner.put(spec.key, JSONArray(set.filterIsInstance<String>().sorted()))
                }
                Kind.STRING_MAP -> (value as? Map<*, *>)?.let { map ->
                    val obj = JSONObject()
                    map.entries.forEach { (k, v) ->
                        if (k is String && v is String) obj.put(k, v)
                    }
                    inner.put(spec.key, obj)
                }
            }
        }
        return JSONObject()
            .put("format", FORMAT)
            .put("version", VERSION)
            .put("values", inner)
            .toString()
    }

    /**
     * Parses a settings file. A file that is not a settings file at all
     * (bad JSON, wrong format marker, an unknown version, no values
     * object) throws — the caller refuses it whole and changes nothing.
     * Inside a valid file, bad keys are counted in [Decoded.ignored],
     * never fatal.
     */
    fun decode(text: String): Decoded {
        val root = JSONObject(text)
        require(root.optString("format") == FORMAT) { "Not a Pellin settings file." }
        // A file from a different version may give its keys meanings
        // this build does not know; refuse it whole, with the same
        // sentence as any other unreadable file, rather than applying
        // a future file's values to today's settings (R3-07).
        // R13 (wave 2): the version must be exactly VERSION, not merely
        // truncate to it — a bare toInt() accepted a fractional version
        // (1.5, 1.9) as version 1, applying a file this build does not
        // know to today's settings. The integrality rule is the same
        // one the INT value branch below already applies per key.
        require((root.opt("version") as? Number)?.let {
            if (it.toDouble() == it.toInt().toDouble()) it.toInt() else null
        } == VERSION) {
            "Not a Pellin settings file."
        }
        val valuesJson = root.optJSONObject("values")
            ?: throw IllegalArgumentException("Not a Pellin settings file.")
        val specs = KEYS.associateBy { it.key }
        val values = linkedMapOf<String, Any?>()
        var ignored = 0
        val keys = valuesJson.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val spec = specs[key]
            if (spec == null) {
                // Unknown, or excluded by design: either way, ignored.
                ignored++
                continue
            }
            val raw = valuesJson.get(key)
            val parsed: Any? = when (spec.kind) {
                Kind.STRING -> raw as? String
                Kind.BOOLEAN -> raw as? Boolean
                Kind.INT -> (raw as? Number)?.let {
                    if (it.toDouble() == it.toInt().toDouble()) it.toInt() else null
                }
                Kind.STRING_SET -> (raw as? JSONArray)?.let { array ->
                    val items = (0 until array.length()).map { array.opt(it) }
                    if (items.all { it is String }) items.map { it as String }.toSet() else null
                }
                Kind.STRING_MAP -> (raw as? JSONObject)?.let { obj ->
                    val map = linkedMapOf<String, String>()
                    var ok = true
                    val innerKeys = obj.keys()
                    while (innerKeys.hasNext()) {
                        val k = innerKeys.next()
                        val v = obj.opt(k)
                        if (v is String) map[k] = v else { ok = false; break }
                    }
                    if (ok) map else null
                }
            }
            if (parsed == null) ignored++ else values[key] = parsed
        }
        return Decoded(values, ignored)
    }
}
