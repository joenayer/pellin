package com.flowdictation.android

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** App settings persisted in SharedPreferences. */
class Prefs internal constructor(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
    )

    var modelId: String
        get() = prefs.getString(KEY_MODEL, ModelCatalog.DEFAULT_MODEL_ID)
            ?: ModelCatalog.DEFAULT_MODEL_ID
        set(value) {
            prefs.edit().putString(KEY_MODEL, value).apply()
        }

    /**
     * The app appearance: Light, Dark, or System. System is the default —
     * an install that has never made the choice follows the phone setting
     * (Day-5 #3). An explicitly stored value always wins; an unrecognised
     * stored value reads as System (never chosen in effect). The setter
     * still sanitises an invalid write to Light, as the settings-transfer
     * tests pin: garbage arriving in an import file must not silently
     * change the appearance contract.
     */
    var themeMode: String
        get() = prefs.getString(KEY_THEME_MODE, THEME_MODE_SYSTEM)
            ?.takeIf { it in THEME_MODES } ?: THEME_MODE_SYSTEM
        set(value) {
            prefs.edit().putString(KEY_THEME_MODE, value.takeIf { it in THEME_MODES } ?: THEME_MODE_LIGHT).apply()
        }

    /**
     * The colour scheme id (design/2.2/colour/COLOUR.md; WrenScheme lists them). Unknown or retired
     * values, such as the never-shipped "wallpaper", fall back to Wren.
     */
    var colourScheme: String
        get() = WrenScheme.resolve(prefs.getString(KEY_COLOUR_SCHEME, WrenScheme.DEFAULT))
        set(value) {
            prefs.edit().putString(KEY_COLOUR_SCHEME, WrenScheme.resolve(value)).apply()
        }

    var bubbleEnabled: Boolean
        get() = prefs.getBoolean(KEY_BUBBLE, false)
        set(value) {
            prefs.edit().putBoolean(KEY_BUBBLE, value).apply()
        }

    /**
     * A12 (Round 15): why the bubble was last disabled by the app
     * itself, or null when it was not. Written ONLY by the
     * show-failure path when overlay-permission loss is proven
     * ([ShowFailurePolicy] DISABLE_AND_SURFACE), and cleared when the
     * user turns the bubble on again or a show succeeds — display
     * logic never writes it (the Day-10 #2 rule). A transient
     * window-add failure never lands here: the preference stays on
     * and no reason is recorded. Not in snapshot()/applySnapshot():
     * it is a live state, not a transferable choice.
     */
    var bubbleDisabledReason: String?
        get() = prefs.getString(KEY_BUBBLE_DISABLED_REASON, null)
        set(value) {
            val editor = prefs.edit()
            if (value == null) editor.remove(KEY_BUBBLE_DISABLED_REASON)
            else editor.putString(KEY_BUBBLE_DISABLED_REASON, value)
            editor.apply()
        }

    /**
     * A15 (Round 15): the bubble's parked anchor per mode, as the
     * (centreX px, topY px) pair [BubbleAnchorPersistence] encodes.
     * Persisted so an upgrade or process death stops resetting the
     * user's parked bubble to the default dock. Restore re-clamps to
     * the current display (see BubbleAnchorPersistence.restore) —
     * the getter returns the stored pair verbatim. Not in
     * snapshot()/applySnapshot(): device geometry, not a choice.
     */
    var bubbleAnchorAutomatic: Pair<Int, Int>?
        get() = BubbleAnchorPersistence.decode(prefs.getString(KEY_BUBBLE_ANCHOR_AUTOMATIC, null))
        set(value) {
            val editor = prefs.edit()
            val encoded = BubbleAnchorPersistence.encode(value)
            if (encoded == null) editor.remove(KEY_BUBBLE_ANCHOR_AUTOMATIC)
            else editor.putString(KEY_BUBBLE_ANCHOR_AUTOMATIC, encoded)
            editor.apply()
        }

    /** The manual-mode parked anchor; see [bubbleAnchorAutomatic]. */
    var bubbleAnchorManual: Pair<Int, Int>?
        get() = BubbleAnchorPersistence.decode(prefs.getString(KEY_BUBBLE_ANCHOR_MANUAL, null))
        set(value) {
            val editor = prefs.edit()
            val encoded = BubbleAnchorPersistence.encode(value)
            if (encoded == null) editor.remove(KEY_BUBBLE_ANCHOR_MANUAL)
            else editor.putString(KEY_BUBBLE_ANCHOR_MANUAL, encoded)
            editor.apply()
        }

    /** Explicit consent for accessibility-based field detection and insertion. */
    var autoInputEnabled: Boolean
        get() = prefs.getBoolean("auto_input_enabled", false)
        set(value) { prefs.edit().putBoolean("auto_input_enabled", value).apply() }

    /**
     * SEED-8 — review before inserting: when true, automatic typing does
     * not type a finished take into the other app; every take waits on
     * the review surface for an explicit Insert tap, in every app (see
     * [ReviewBeforeInsertPolicy]). Off by default, and installs from
     * before the setting existed have no stored value, so nothing
     * changes unless the person turns it on.
     */
    var reviewBeforeInsert: Boolean
        get() = prefs.getBoolean("review_before_insert", false)
        set(value) { prefs.edit().putBoolean("review_before_insert", value).apply() }

    /**
     * SEED-9 — manual-only clipboard fallback: when true, a failed
     * automatic insert does not copy the words to the clipboard; they
     * wait in Pellin and are copied only when the person taps Copy,
     * with the same sensitive marking and 60-second clear a copy has
     * today (see [AutoInputDeliveryPolicy]). Off by default, so the
     * automatic I-082 fallback is unchanged unless the person turns
     * this on.
     */
    var manualOnlyClipboard: Boolean
        get() = prefs.getBoolean("manual_only_clipboard", false)
        set(value) { prefs.edit().putBoolean("manual_only_clipboard", value).apply() }

    /**
     * Acceptance of the prominent accessibility disclosure (Google Play requirement), recorded
     * only when the person taps Accept in that dialog. False until then, so installs from before
     * the disclosure existed are asked once, on their next active enable tap.
     */
    var accessibilityDisclosureAccepted: Boolean
        get() = prefs.getBoolean("accessibility_disclosure_accepted", false)
        set(value) { prefs.edit().putBoolean("accessibility_disclosure_accepted", value).apply() }

    var holdToTalk: Boolean
        get() = prefs.getBoolean("hold_to_talk", false)
        set(value) { prefs.edit().putBoolean("hold_to_talk", value).apply() }

    /**
     * Live preview (Round 4, wC) — "Show words as I speak": while on,
     * phrases the incremental path has already decoded are shown in
     * the bubble and in Main while the person is still talking
     * (display only; see LivePreview). OFF by default, deliberately:
     * mid-take phrases exist only on the Parakeet incremental path —
     * the Whisper and Moonshine models decode the whole take at stop,
     * and a restored discard never streams — so an install that picks
     * a non-Parakeet model would get a switch that silently does
     * nothing on most takes if this defaulted on. An install that has
     * never stored the key therefore behaves exactly as before.
     */
    var livePreviewEnabled: Boolean
        get() = prefs.getBoolean("live_preview_enabled", false)
        set(value) { prefs.edit().putBoolean("live_preview_enabled", value).apply() }

    var historyEnabled: Boolean
        get() = prefs.getBoolean("history_enabled", true)
        set(value) { prefs.edit().putBoolean("history_enabled", value).apply() }

    /**
     * SEED-11: whether a new history entry also keeps the original
     * (pre-format) words. On by default — today's behaviour, and the
     * value an install that has never seen the switch reads. When off,
     * the save paths pass no original text and the new entry stores
     * none; entries already saved keep theirs.
     */
    var historyKeepOriginalText: Boolean
        get() = prefs.getBoolean("history_keep_original_text", true)
        set(value) { prefs.edit().putBoolean("history_keep_original_text", value).apply() }

    /**
     * The stored dictation language selection (I-086): a language code, or
     * [LanguagePolicy.AUTO] for the opt-in auto-detection. Defaults to
     * [LANGUAGE] — the fixed value the app has always used — so an install
     * that never opens the language picker behaves exactly as before.
     * Whether Auto is offered, and what a stored value resolves to, is
     * [LanguagePolicy]'s job, per active model.
     */
    var dictationLanguage: String
        get() = prefs.getString("dictation_language", LANGUAGE) ?: LANGUAGE
        set(value) { prefs.edit().putString("dictation_language", value).apply() }

    /**
     * Per-model language memory (Round 16 SPEC §5): the selection
     * remembered for [modelId], read as a chain — the model's own key,
     * then the legacy global [dictationLanguage] (so the global seeds a
     * model the first time it is used; the chain is the migration, no
     * bulk rewrite), whose own default is [LANGUAGE]. Like
     * [dictationLanguage], this returns the raw stored selection;
     * resolution against the model's supported languages stays
     * [LanguagePolicy.resolve]'s job.
     */
    fun languageForModel(modelId: String): String =
        storedLanguageForModel(modelId) ?: dictationLanguage

    /**
     * Records the user's explicit selection for [modelId] and mirrors
     * it to the legacy global [dictationLanguage], so settings export
     * and any older reader keep seeing the current model's selection.
     * Only the language picker calls this — a detection result never
     * writes memory.
     */
    fun setLanguageForModel(modelId: String, value: String) {
        putLanguageForModel(modelId, value)
        dictationLanguage = value
    }

    /** Every model's remembered selection, for settings transfer. */
    fun languagesByModel(): Map<String, String> =
        prefs.all.keys.asSequence()
            .filter { it.startsWith(KEY_LANGUAGE_BY_MODEL_PREFIX) }
            .mapNotNull { key ->
                prefs.getString(key, null)?.let {
                    key.removePrefix(KEY_LANGUAGE_BY_MODEL_PREFIX) to it
                }
            }
            .toMap()

    private fun storedLanguageForModel(modelId: String): String? =
        prefs.getString(languageKey(modelId), null)

    private fun putLanguageForModel(modelId: String, value: String) {
        prefs.edit().putString(languageKey(modelId), value).apply()
    }

    private fun languageKey(modelId: String): String =
        KEY_LANGUAGE_BY_MODEL_PREFIX + modelId

    /**
     * History retention window in days (SC-D3): 0 = keep forever, the
     * default and the pre-existing behaviour. Any other stored value
     * outside the offered windows reads back as keep forever.
     */
    var historyRetentionDays: Int
        get() = HistoryRetention.fromDays(prefs.getInt("history_retention_days", 0)).days
        set(value) { prefs.edit().putInt("history_retention_days", HistoryRetention.fromDays(value).days).apply() }

    /**
     * True once the one-time history notice has been shown (see
     * [HistoryNoticePolicy]). False until then, so installs from before
     * the notice existed — which already have dictations saved under the
     * undisclosed default — are shown it once on a later launch.
     */
    var historyNoticeShown: Boolean
        get() = prefs.getBoolean("history_notice_shown", false)
        set(value) { prefs.edit().putBoolean("history_notice_shown", value).apply() }

    /**
     * Silence auto-stop: when true, a dictation take ends by itself once
     * the person has been quiet for [autoStopSilenceSeconds] (see
     * SilenceTracker). On by default — the first-run notice
     * ([AutoStopNoticePolicy]) is where the person first meets it, and
     * installs from before the setting existed get the same default.
     */
    var autoStopSilenceEnabled: Boolean
        get() = prefs.getBoolean("auto_stop_silence_enabled", true)
        set(value) { prefs.edit().putBoolean("auto_stop_silence_enabled", value).apply() }

    /**
     * The auto-stop pause, in seconds. Anything stored outside the
     * offered values reads back as the default, so the Settings row and
     * the tracker always agree on a real choice.
     */
    var autoStopSilenceSeconds: Int
        get() = prefs.getInt("auto_stop_silence_seconds", SilenceTracker.DEFAULT_SECONDS)
            .takeIf { it in SilenceTracker.OPTIONS_SECONDS } ?: SilenceTracker.DEFAULT_SECONDS
        set(value) {
            prefs.edit().putInt(
                "auto_stop_silence_seconds",
                value.takeIf { it in SilenceTracker.OPTIONS_SECONDS }
                    ?: SilenceTracker.DEFAULT_SECONDS,
            ).apply()
        }

    /**
     * True once the one-time auto-stop notice has been shown (see
     * [AutoStopNoticePolicy]). False until then, so installs from before
     * the notice existed are shown it once on a later launch.
     */
    var autoStopNoticeShown: Boolean
        get() = prefs.getBoolean("auto_stop_notice_shown", false)
        set(value) { prefs.edit().putBoolean("auto_stop_notice_shown", value).apply() }

    /**
     * True once the M6 glyph's first-run ring draw-in has played in Main.
     * Set before the animation runs so it can never repeat, even if the
     * first launch is interrupted mid-draw.
     */
    var m6DrawInSeen: Boolean
        get() = prefs.getBoolean("m6_draw_in_seen", false)
        set(value) { prefs.edit().putBoolean("m6_draw_in_seen", value).apply() }

    /**
     * D10 (Round 15, Stream D): the first-bubble coach mark ("Tap to
     * dictate — your words go in the box"). Shown at most once at the
     * first eligible bubble appearance after setup; dismissed
     * permanently by the first bubble take or an explicit close. The
     * once-only transitions are CoachMarkPolicy's; these two booleans
     * are its persisted shape.
     */
    var bubbleCoachMarkShown: Boolean
        get() = prefs.getBoolean("bubble_coach_mark_shown", false)
        set(value) { prefs.edit().putBoolean("bubble_coach_mark_shown", value).apply() }

    var bubbleCoachMarkDismissed: Boolean
        get() = prefs.getBoolean("bubble_coach_mark_dismissed", false)
        set(value) { prefs.edit().putBoolean("bubble_coach_mark_dismissed", value).apply() }

    // BUG-2: no bubbleSizeDp here. BubbleControlsPrefs is the single
    // owner of the "bubble_size_dp" key (BubbleSizePolicy: default 56,
    // clamp 32..160); this class's old property read the same key with
    // a different default (64) and clamp (56..160) and was never read
    // by production code — BubbleManager reads only the controls value.

    var idleUnloadMinutes: Int
        get() = prefs.getInt("idle_unload_minutes", 2).takeIf { it in IdleUnloadPolicy.MINUTES } ?: 2
        set(value) { prefs.edit().putInt("idle_unload_minutes", value.takeIf { it in IdleUnloadPolicy.MINUTES } ?: 2).apply() }

    /**
     * The optional app lock (Day-6 #5). Off by default. These three keys
     * are deliberately NOT in snapshot()/applySnapshot() and are listed
     * in SettingsTransfer.EXCLUDED_KEYS: a settings file must never turn
     * a lock on, change its timeout, or carry a PIN record to another
     * install.
     */
    var appLockEnabled: Boolean
        get() = prefs.getBoolean("app_lock_enabled", false)
        set(value) { prefs.edit().putBoolean("app_lock_enabled", value).apply() }

    /** Seconds in the background before the lock re-engages; clamped to the offered choices. */
    var appLockTimeoutSeconds: Int
        get() = AppLockPolicy.clampTimeout(prefs.getInt("app_lock_timeout_seconds", AppLockPolicy.DEFAULT_TIMEOUT_SECONDS))
        set(value) { prefs.edit().putInt("app_lock_timeout_seconds", AppLockPolicy.clampTimeout(value)).apply() }

    /** The salted PBKDF2 record from [AppLockPin.createRecord]; empty when no PIN is set. */
    var appLockPinRecord: String
        get() = prefs.getString("app_lock_pin_record", "").orEmpty()
        set(value) { prefs.edit().putString("app_lock_pin_record", value).apply() }

    var cleanupPrompt: Boolean
        get() = prefs.getBoolean("cleanup_prompt", false)
        set(value) { prefs.edit().putBoolean("cleanup_prompt", value).apply() }

    /**
     * SEED-6: the cleanup preset ("cleanup_style"), the stored form of
     * the Settings "Clean up my words" choice. Until the key exists,
     * the value is derived from the legacy [cleanupPrompt] boolean by
     * the migration mapping (on = STANDARD, off = OFF), so an existing
     * install reads as the preset its switch already meant and its
     * pipeline output does not change. Writing a preset also writes
     * the legacy boolean derived from it, so the boolean's remaining
     * readers (and a settings file read by an older build) always see
     * the truth.
     */
    var cleanupStyle: CleanupStyle
        get() = if (prefs.contains("cleanup_style")) {
            CleanupStyle.fromId(prefs.getString("cleanup_style", null))
        } else {
            CleanupStyle.fromLegacy(cleanupPrompt)
        }
        set(value) {
            prefs.edit()
                .putString("cleanup_style", value.id)
                .putBoolean("cleanup_prompt", value.cleanupEnabled)
                .apply()
        }

    /**
     * The number conversion strength ("number_conversion"): how much
     * of what the person says as number words Pellin rewrites as
     * digits. A new key with no legacy shadow: until it exists, the
     * value is the fidelity fix's default, [NumberConversion.RESTRICTED]
     * — an install that never opens the setting gets the restricted
     * behaviour the fix ships, not the old context-blind conversion.
     */
    var numberConversion: NumberConversion
        get() = if (prefs.contains("number_conversion")) {
            NumberConversion.fromId(prefs.getString("number_conversion", null))
        } else {
            NumberConversion.RESTRICTED
        }
        set(value) { prefs.edit().putString("number_conversion", value.id).apply() }

    var learnFromEdits: Boolean
        get() = prefs.getBoolean("learn_from_edits", true)
        set(value) { prefs.edit().putBoolean("learn_from_edits", value).apply() }

    var boostQuietVoice: Boolean
        get() = prefs.getBoolean("boost_quiet_voice", true)
        set(value) { prefs.edit().putBoolean("boost_quiet_voice", value).apply() }

    var sensitiveVad: Boolean
        // Fixed default (matching the fresh-install behaviour the coupled
        // default used to produce via boostQuietVoice): the two switches
        // are independent — toggling Boost must never flip, or freeze, this
        // value as a side effect.
        get() = prefs.getBoolean("sensitive_vad", true)
        set(value) { prefs.edit().putBoolean("sensitive_vad", value).apply() }

    /**
     * How [OpenPhraseSplitter] bounds an unbroken phrase (see
     * [PhraseSplitterMode]). Stored as the mode id; anything unknown reads
     * back as On, the behaviour every install has today, so the default is
     * no change.
     */
    var phraseSplitterMode: PhraseSplitterMode
        get() = PhraseSplitterMode.fromId(prefs.getString("phrase_splitter_mode", null))
        set(value) { prefs.edit().putString("phrase_splitter_mode", value.id).apply() }

    /**
     * "Only my voice" (voice separation): when true, dictation takes are gated
     * on the enrolled voice profile before transcription (see VoiceGate and
     * VoiceVerifier). Default false, and installs from before the setting
     * existed have no stored value, so nothing changes unless the person
     * explicitly turns it on. Even then the gate fails open — no profile, a
     * short take or an uncertain verdict all transcribe as usual.
     */
    var onlyMyVoice: Boolean
        get() = prefs.getBoolean("only_my_voice", false)
        set(value) { prefs.edit().putBoolean("only_my_voice", value).apply() }

    /**
     * True once a voice profile has been enrolled for [onlyMyVoice]. The
     * profile itself (a speaker embedding, never audio) lives in
     * VoiceProfileStore; this flag is only the cheap Settings-side record
     * that one exists, kept in step by enrollment and by Delete voice
     * profile. The gate itself re-reads the store, not this flag.
     */
    var voiceProfileEnrolled: Boolean
        get() = prefs.getBoolean("voice_profile_enrolled", false)
        set(value) { prefs.edit().putBoolean("voice_profile_enrolled", value).apply() }

    /**
     * Stream E (Round 15): "Dictation sounds" — the begin/end earcons
     * (see EarconPolicy). Default ON per round default D-M3 (Joel asked
     * for the feedback; the silent-mode rule in EarconGatePolicy and
     * this toggle keep it polite). Installs from before the setting
     * existed have no stored value and get the same default.
     */
    var dictationSoundsEnabled: Boolean
        get() = prefs.getBoolean("dictation_sounds_enabled", true)
        set(value) { prefs.edit().putBoolean("dictation_sounds_enabled", value).apply() }

    /**
     * Stream E: "Vibration" — the haptic tick paired with the begin and
     * verified-delivery moments (see HapticPolicy). Follows the D-M3
     * default choice: ON. Independent of [dictationSoundsEnabled] once
     * stored — silencing the tones never silences the tick unless the
     * user turns this off too.
     */
    var dictationVibrationEnabled: Boolean
        get() = prefs.getBoolean("dictation_vibration_enabled", true)
        set(value) { prefs.edit().putBoolean("dictation_vibration_enabled", value).apply() }

    /**
     * Stream E (E8): "Play sounds even on silent" — when true, earcons
     * play even when the ringer is silent or on vibrate. Default OFF:
     * a silent ringer silences the earcons and the haptic carries the
     * moment. Never lifts the in-call gate.
     */
    var dictationSoundsOnSilent: Boolean
        get() = prefs.getBoolean("dictation_sounds_on_silent", false)
        set(value) { prefs.edit().putBoolean("dictation_sounds_on_silent", value).apply() }

    var spokenCommands: Boolean
        get() = prefs.getBoolean("spoken_commands", true)
        set(value) { prefs.edit().putBoolean("spoken_commands", value).apply() }

    /**
     * Formatting (2.3): lists, spacing and layout for where you write. On by default for every
     * installation; 2.2 had no such switch, so there is no stored value to carry forward.
     * Spoken commands and cleanup keep their stored values (see FormattingMigration).
     */
    var formattingEnabled: Boolean
        get() = prefs.getBoolean(KEY_FORMATTING, true)
        set(value) { prefs.edit().putBoolean(KEY_FORMATTING, value).apply() }

    /** The pipeline switches as one value, with the 2.2 keys carried forward unchanged. */
    val pipelineSettings: PipelineSettings
        get() = FormattingMigration.settings(
            storedFormatting = if (prefs.contains(KEY_FORMATTING)) formattingEnabled else null,
            storedCommands = if (prefs.contains("spoken_commands")) spokenCommands else null,
            storedCleanup = if (prefs.contains("cleanup_prompt")) cleanupPrompt else null,
            // SEED-6: the stored preset governs once its key exists;
            // before that, FormattingMigration maps the boolean above.
            storedCleanupStyle = if (prefs.contains("cleanup_style")) cleanupStyle else null,
            // SEED-2: the resolved language, from the same resolution the
            // transcriber uses (Transcriber.ensureLoaded): the stored
            // dictation-language selection resolved against the active
            // model's catalog entry. This resolves for real now: with
            // Whisper Base (multilingual) active, Auto and the chosen
            // languages come through as themselves, and the pipeline's
            // English-only stages are gated on this resolved language
            // (skipped for non-English takes). English-only models still
            // resolve every stored value to "en", exactly as before; an
            // unknown model id falls back to the historical fixed
            // language, LANGUAGE.
            language = ModelCatalog.spec(modelId)?.let { LanguagePolicy.resolve(languageForModel(modelId), it) } ?: LANGUAGE,
            // SEED-8 / SEED-9: the two delivery options, read from their
            // own switches above; both default off, which is today's
            // behaviour for every install that never touches them.
            reviewBeforeInsert = reviewBeforeInsert,
            manualOnlyClipboard = manualOnlyClipboard,
            numberConversion = numberConversion,
        )

    /** Per-app style overrides, keyed by package name. Absent means Automatic. */
    fun appStyleOverride(packageName: String): WritingStyle? =
        WritingStyle.fromId(overrides().optString(packageName, "").takeIf { it.isNotEmpty() })

    fun setAppStyleOverride(packageName: String, style: WritingStyle?) {
        val current = overrides()
        if (style == null) current.remove(packageName) else current.put(packageName, style.id)
        prefs.edit().putString(KEY_APP_STYLES, current.toString()).apply()
    }

    fun appStyleOverrides(): Map<String, WritingStyle> {
        val current = overrides()
        return current.keys().asSequence().mapNotNull { key ->
            WritingStyle.fromId(current.optString(key))?.let { key to it }
        }.toMap()
    }

    private fun overrides(): JSONObject = runCatching {
        JSONObject(prefs.getString(KEY_APP_STYLES, null) ?: "{}")
    }.getOrDefault(JSONObject())

    /**
     * Packages dictated into, newest first, so the App styles page can list them. Only the
     * package name is kept: no field contents, hints, hosts or titles.
     */
    val recentTargetPackages: List<String>
        get() = runCatching {
            val array = JSONArray(prefs.getString(KEY_RECENT_TARGETS, null) ?: "[]")
            (0 until array.length()).map { array.getString(it) }.filter { it.isNotBlank() }
        }.getOrDefault(emptyList())

    fun noteTargetPackage(packageName: String) {
        if (packageName.isBlank()) return
        val updated = (listOf(packageName) + recentTargetPackages.filter { it != packageName }).take(MAX_RECENT_TARGETS)
        prefs.edit().putString(KEY_RECENT_TARGETS, JSONArray(updated).toString()).apply()
    }

    /**
     * SEED-10: empties the recent-apps list above. Per-app style
     * overrides are a separate store ([KEY_APP_STYLES]) and are not
     * touched here — the clear action's confirm dialog says so.
     */
    fun clearRecentTargets() {
        prefs.edit().remove(KEY_RECENT_TARGETS).apply()
    }

    /**
     * Apps where the floating bubble never appears, chosen in Settings
     * ("Apps where the bubble stays off") — for example trading or banking
     * apps. Package names only. Empty by default; see [BubbleExclusions].
     */
    var bubbleExcludedPackages: Set<String>
        get() = prefs.getStringSet(KEY_BUBBLE_EXCLUDED, emptySet()) ?: emptySet()
        set(value) { prefs.edit().putStringSet(KEY_BUBBLE_EXCLUDED, value).apply() }

    /** True when the bubble must stay out of [packageName]. */
    fun isBubbleExcluded(packageName: String?): Boolean =
        BubbleExclusions.isExcluded(packageName, bubbleExcludedPackages)

    /** Adds or removes one app from the bubble exclusion set. */
    fun setBubbleExcluded(packageName: String, excluded: Boolean) {
        bubbleExcludedPackages =
            if (excluded) bubbleExcludedPackages + packageName else bubbleExcludedPackages - packageName
        // Exclusion and "always on" are one override, never both at once.
        if (excluded) bubbleAllowedPackages = bubbleAllowedPackages - packageName
    }

    /**
     * Apps where the bubble always appears even when a category or the
     * number-field rule would suppress it — the user's per-app override
     * beating the category (see [BubbleCategoryPolicy]). Package names only.
     */
    var bubbleAllowedPackages: Set<String>
        get() = prefs.getStringSet(KEY_BUBBLE_ALLOWED, emptySet()) ?: emptySet()
        set(value) { prefs.edit().putStringSet(KEY_BUBBLE_ALLOWED, value).apply() }

    /** Adds or removes one app's "always on" override. */
    fun setBubbleAllowed(packageName: String, allowed: Boolean) {
        bubbleAllowedPackages =
            if (allowed) bubbleAllowedPackages + packageName else bubbleAllowedPackages - packageName
        if (allowed) bubbleExcludedPackages = bubbleExcludedPackages - packageName
    }

    /** The user's explicit say about one app: excluded, always on, or neither. */
    fun bubbleAppOverride(packageName: String?): BubbleAppOverride = when {
        packageName == null -> BubbleAppOverride.NONE
        packageName in bubbleExcludedPackages -> BubbleAppOverride.EXCLUDED
        packageName in bubbleAllowedPackages -> BubbleAppOverride.ALLOWED
        else -> BubbleAppOverride.NONE
    }

    /**
     * Bubble categories the user has switched off (Settings → "Apps where
     * the bubble stays off" → Categories). Ids from [BubbleCategories];
     * before the user touches anything, Finance & banking is off — the
     * category default, not a stored choice.
     */
    var bubbleExcludedCategoryIds: Set<String>
        get() = prefs.getStringSet(KEY_BUBBLE_EXCLUDED_CATEGORIES, null)
            ?: BubbleCategories.DEFAULT_EXCLUDED_IDS
        set(value) { prefs.edit().putStringSet(KEY_BUBBLE_EXCLUDED_CATEGORIES, value).apply() }

    fun setBubbleCategoryExcluded(categoryId: String, excluded: Boolean) {
        bubbleExcludedCategoryIds =
            if (excluded) bubbleExcludedCategoryIds + categoryId
            else bubbleExcludedCategoryIds - categoryId
    }

    /**
     * "Number fields": while on (the default), a numeric/PIN/card field
     * suppresses the bubble in any app — fields you type numbers into
     * rather than dictate (see [BubbleCategories]).
     */
    var bubbleNumberFieldsOff: Boolean
        get() = prefs.getBoolean("bubble_number_fields_off", true)
        set(value) { prefs.edit().putBoolean("bubble_number_fields_off", value).apply() }

    /**
     * The full category resolution for one focused field, from the stored
     * overrides and toggles. Hard safety blocks (password, data-sensitive)
     * are NOT decided here — the accessibility gate applies them on top.
     */
    fun bubbleGateDecision(
        packageName: String?,
        label: String?,
        numberField: Boolean,
    ): BubbleGateDecision = BubbleCategoryPolicy.decide(
        override = bubbleAppOverride(packageName),
        category = BubbleCategories.categoryOf(packageName, label),
        excludedCategoryIds = bubbleExcludedCategoryIds,
        numberField = numberField,
        numberFieldsOff = bubbleNumberFieldsOff,
    )

    /**
     * Developer diagnostics for the floating bubble: while on, the
     * accessibility service records why the bubble gate did or did not find
     * an eligible text field (see BubbleDiagnostics). Off by default; the
     * traces are in-memory only and are cleared when this is turned off.
     */
    var devDiagnosticsEnabled: Boolean
        get() = prefs.getBoolean("dev_diagnostics_enabled", false)
        set(value) { prefs.edit().putBoolean("dev_diagnostics_enabled", value).apply() }

    /**
     * Consent for developer diagnostics, recorded only when the person
     * taps "Turn on" in the consent dialog shown before the switch first
     * takes effect (see [DevDiagnosticsConsentPolicy]). False until then,
     * so installs from before the dialog existed are asked once, on their
     * next enable tap.
     */
    var devDiagnosticsConsent: Boolean
        get() = prefs.getBoolean("dev_diagnostics_consent", false)
        set(value) { prefs.edit().putBoolean("dev_diagnostics_consent", value).apply() }

    /**
     * Experimental meeting speaker labels (Developer section): when on, a
     * finished voice note can be diarized on-device into a speaker-labelled
     * transcript (see MeetingSpeakerJob). Off by default; nothing is
     * downloaded or run while it is off.
     */
    var meetingSpeakersEnabled: Boolean
        get() = prefs.getBoolean("meeting_speakers_enabled", false)
        set(value) { prefs.edit().putBoolean("meeting_speakers_enabled", value).apply() }

    /**
     * Words the bubble's dictionary prompt has already offered. Once a
     * word is in here it is never offered again (see
     * [DictionaryPromptPolicy]); the set only ever grows.
     */
    var dictionaryPromptOffered: Set<String>
        get() = prefs.getStringSet("dictionary_prompt_offered", emptySet()) ?: emptySet()
        set(value) { prefs.edit().putStringSet("dictionary_prompt_offered", value).apply() }

    /** Words whose dictionary offer was dismissed, word → when (epoch ms). */
    var dictionaryPromptDismissed: Map<String, Long>
        get() = runCatching {
            val json = JSONObject(prefs.getString("dictionary_prompt_dismissed", null) ?: "{}")
            json.keys().asSequence().associate { key -> key to json.optLong(key) }
        }.getOrDefault(emptyMap())
        set(value) {
            val json = JSONObject()
            value.forEach { (word, atMs) -> json.put(word, atMs) }
            prefs.edit().putString("dictionary_prompt_dismissed", json.toString()).apply()
        }

    /**
     * How often each word has been typed (not dictated) in the window
     * after a delivery — the repeated-word offer trigger's memory. Words
     * only, never sentences or field text.
     */
    var dictionaryPromptTypedCounts: Map<String, Int>
        get() = runCatching {
            val json = JSONObject(prefs.getString("dictionary_prompt_typed_counts", null) ?: "{}")
            json.keys().asSequence().associate { key -> key to json.optInt(key) }
        }.getOrDefault(emptyMap())
        set(value) {
            val json = JSONObject()
            value.forEach { (word, count) -> json.put(word, count) }
            prefs.edit().putString("dictionary_prompt_typed_counts", json.toString()).apply()
        }

    /** The dictionary prompt's anti-nag state as one value. */
    fun dictionaryPromptState(): DictionaryPromptState = DictionaryPromptState(
        offeredWords = dictionaryPromptOffered,
        dismissedAtMs = dictionaryPromptDismissed,
        typedWordCounts = dictionaryPromptTypedCounts,
    )

    fun saveDictionaryPromptState(state: DictionaryPromptState) {
        dictionaryPromptOffered = state.offeredWords
        dictionaryPromptDismissed = state.dismissedAtMs
        dictionaryPromptTypedCounts = state.typedWordCounts
    }

    var lastModelLoadMs: Long
        get() = prefs.getLong("last_model_load_ms", -1)
        set(value) { prefs.edit().putLong("last_model_load_ms", value).apply() }

    var lastLoadedModel: String
        get() = prefs.getString("last_loaded_model", "").orEmpty()
        set(value) { prefs.edit().putString("last_loaded_model", value).apply() }

    var lastDictationTiming: String
        get() = prefs.getString("last_dictation_timing", "Stop-to-text time: not measured yet").orEmpty()
        set(value) { prefs.edit().putString("last_dictation_timing", value).apply() }

    /**
     * Every transferable choice as one map (S-3c), read through the
     * getters, so the snapshot holds the validated values. The
     * BubbleControlsPrefs keys are not here — that class snapshots its
     * own keys, including "bubble_size_dp" (BUG-2: it is the single
     * owner of the bubble size); the caller merges the two maps.
     */
    fun snapshot(): Map<String, Any?> = linkedMapOf(
        "model_id" to modelId,
        "theme_mode" to themeMode,
        "colour_scheme" to colourScheme,
        "bubble_enabled" to bubbleEnabled,
        "auto_input_enabled" to autoInputEnabled,
        "review_before_insert" to reviewBeforeInsert,
        "manual_only_clipboard" to manualOnlyClipboard,
        "history_keep_original_text" to historyKeepOriginalText,
        "hold_to_talk" to holdToTalk,
        "live_preview_enabled" to livePreviewEnabled,
        "history_enabled" to historyEnabled,
        "dictation_language" to dictationLanguage,
        // Per-model language memory rides beside the global it mirrors;
        // older builds do not know the key and ignore it on import.
        "dictation_language_by_model" to languagesByModel(),
        "history_retention_days" to historyRetentionDays,
        "auto_stop_silence_enabled" to autoStopSilenceEnabled,
        "auto_stop_silence_seconds" to autoStopSilenceSeconds,
        "idle_unload_minutes" to idleUnloadMinutes,
        "cleanup_prompt" to cleanupPrompt,
        // SEED-6: the preset beside its derived boolean shadow, so a
        // file carries the full choice and an older build importing it
        // still reads the boolean it understands.
        "cleanup_style" to cleanupStyle.id,
        "number_conversion" to numberConversion.id,
        "learn_from_edits" to learnFromEdits,
        "boost_quiet_voice" to boostQuietVoice,
        "sensitive_vad" to sensitiveVad,
        "phrase_splitter_mode" to phraseSplitterMode.id,
        "only_my_voice" to onlyMyVoice,
        "dictation_sounds_enabled" to dictationSoundsEnabled,
        "dictation_vibration_enabled" to dictationVibrationEnabled,
        "dictation_sounds_on_silent" to dictationSoundsOnSilent,
        "spoken_commands" to spokenCommands,
        "formatting_enabled" to formattingEnabled,
        "bubble_number_fields_off" to bubbleNumberFieldsOff,
        "meeting_speakers_enabled" to meetingSpeakersEnabled,
        "bubble_excluded_packages" to bubbleExcludedPackages,
        "bubble_allowed_packages" to bubbleAllowedPackages,
        "bubble_excluded_categories" to bubbleExcludedCategoryIds,
        "app_style_overrides" to appStyleOverrides().mapValues { it.value.id },
    )

    /**
     * Applies a decoded snapshot through the existing setters only, so
     * every clamp and whitelist is inherited. Keys outside this class's
     * own set — including every [SettingsTransfer.EXCLUDED_KEYS] entry —
     * are ignored.
     *
     * The count is honest (R3-06): a value counts as applied only when
     * it was applied as written. When a setter replaces the file's
     * value with one of its own — a clamped size, a whitelisted mode —
     * the setter's value stands, exactly as before, but the value is
     * not counted; the caller reports those separately as not usable
     * here. The check is a read-back through the same getter the
     * snapshot uses, so it cannot drift from the setter's own rule.
     */
    fun applySnapshot(values: Map<String, Any?>): Int {
        var applied = 0
        values.forEach { (key, value) ->
            when (key) {
                "model_id" -> (value as? String)?.let { modelId = it; if (modelId == it) applied++ }
                "theme_mode" -> (value as? String)?.let { themeMode = it; if (themeMode == it) applied++ }
                "colour_scheme" -> (value as? String)?.let { colourScheme = it; if (colourScheme == it) applied++ }
                "bubble_enabled" -> (value as? Boolean)?.let { bubbleEnabled = it; if (bubbleEnabled == it) applied++ }
                "auto_input_enabled" -> (value as? Boolean)?.let { autoInputEnabled = it; if (autoInputEnabled == it) applied++ }
                "review_before_insert" -> (value as? Boolean)?.let { reviewBeforeInsert = it; if (reviewBeforeInsert == it) applied++ }
                "manual_only_clipboard" -> (value as? Boolean)?.let { manualOnlyClipboard = it; if (manualOnlyClipboard == it) applied++ }
                "history_keep_original_text" -> (value as? Boolean)?.let { historyKeepOriginalText = it; if (historyKeepOriginalText == it) applied++ }
                "hold_to_talk" -> (value as? Boolean)?.let { holdToTalk = it; if (holdToTalk == it) applied++ }
                "live_preview_enabled" -> (value as? Boolean)?.let { livePreviewEnabled = it; if (livePreviewEnabled == it) applied++ }
                "history_enabled" -> (value as? Boolean)?.let { historyEnabled = it; if (historyEnabled == it) applied++ }
                "dictation_language" -> (value as? String)?.let { dictationLanguage = it; if (dictationLanguage == it) applied++ }
                "dictation_language_by_model" -> (value as? Map<*, *>)?.let { map ->
                    // Per-model keys only, no mirror write: the file's
                    // own "dictation_language" entry owns the legacy
                    // global, so the outcome cannot depend on key order.
                    val entries = map.entries.mapNotNull { (id, language) ->
                        if (id is String && language is String) id to language else null
                    }
                    entries.forEach { (id, language) -> putLanguageForModel(id, language) }
                    if (entries.size == map.size &&
                        entries.all { (id, language) -> storedLanguageForModel(id) == language }
                    ) applied++
                }
                "history_retention_days" -> (value as? Number)?.let {
                    historyRetentionDays = it.toInt(); if (historyRetentionDays == it.toInt()) applied++
                }
                "auto_stop_silence_enabled" -> (value as? Boolean)?.let {
                    autoStopSilenceEnabled = it; if (autoStopSilenceEnabled == it) applied++
                }
                "auto_stop_silence_seconds" -> (value as? Number)?.let {
                    autoStopSilenceSeconds = it.toInt(); if (autoStopSilenceSeconds == it.toInt()) applied++
                }
                "idle_unload_minutes" -> (value as? Number)?.let {
                    idleUnloadMinutes = it.toInt(); if (idleUnloadMinutes == it.toInt()) applied++
                }
                // SEED-6: a file carrying the preset key is governed by
                // it (the "cleanup_style" case below); the boolean is
                // its derived shadow and counts as applied only when it
                // agrees with that preset. A boolean-only file (written
                // by an older build) applies through the preset setter,
                // which stores the mapped preset and the boolean both.
                "cleanup_prompt" -> (value as? Boolean)?.let {
                    if (values.containsKey("cleanup_style")) {
                        val style = CleanupStyle.fromId(values["cleanup_style"] as? String)
                        if (style.cleanupEnabled == it) applied++
                    } else {
                        cleanupStyle = CleanupStyle.fromLegacy(it)
                        if (cleanupPrompt == it) applied++
                    }
                }
                "cleanup_style" -> (value as? String)?.let {
                    cleanupStyle = CleanupStyle.fromId(it); if (cleanupStyle.id == it) applied++
                }
                "number_conversion" -> (value as? String)?.let {
                    numberConversion = NumberConversion.fromId(it); if (numberConversion.id == it) applied++
                }
                "learn_from_edits" -> (value as? Boolean)?.let { learnFromEdits = it; if (learnFromEdits == it) applied++ }
                "boost_quiet_voice" -> (value as? Boolean)?.let { boostQuietVoice = it; if (boostQuietVoice == it) applied++ }
                "sensitive_vad" -> (value as? Boolean)?.let { sensitiveVad = it; if (sensitiveVad == it) applied++ }
                "phrase_splitter_mode" -> (value as? String)?.let {
                    phraseSplitterMode = PhraseSplitterMode.fromId(it); if (phraseSplitterMode.id == it) applied++
                }
                "only_my_voice" -> (value as? Boolean)?.let { onlyMyVoice = it; if (onlyMyVoice == it) applied++ }
                "dictation_sounds_enabled" -> (value as? Boolean)?.let { dictationSoundsEnabled = it; if (dictationSoundsEnabled == it) applied++ }
                "dictation_vibration_enabled" -> (value as? Boolean)?.let { dictationVibrationEnabled = it; if (dictationVibrationEnabled == it) applied++ }
                "dictation_sounds_on_silent" -> (value as? Boolean)?.let { dictationSoundsOnSilent = it; if (dictationSoundsOnSilent == it) applied++ }
                "spoken_commands" -> (value as? Boolean)?.let { spokenCommands = it; if (spokenCommands == it) applied++ }
                "formatting_enabled" -> (value as? Boolean)?.let { formattingEnabled = it; if (formattingEnabled == it) applied++ }
                "bubble_number_fields_off" -> (value as? Boolean)?.let { bubbleNumberFieldsOff = it; if (bubbleNumberFieldsOff == it) applied++ }
                "meeting_speakers_enabled" -> (value as? Boolean)?.let { meetingSpeakersEnabled = it; if (meetingSpeakersEnabled == it) applied++ }
                "bubble_excluded_packages" -> (value as? Set<*>)?.let { set ->
                    val clean = set.filterIsInstance<String>().toSet()
                    bubbleExcludedPackages = clean; if (bubbleExcludedPackages == clean) applied++
                }
                "bubble_allowed_packages" -> (value as? Set<*>)?.let { set ->
                    val clean = set.filterIsInstance<String>().toSet()
                    bubbleAllowedPackages = clean; if (bubbleAllowedPackages == clean) applied++
                }
                "bubble_excluded_categories" -> (value as? Set<*>)?.let { set ->
                    val clean = set.filterIsInstance<String>().toSet()
                    bubbleExcludedCategoryIds = clean; if (bubbleExcludedCategoryIds == clean) applied++
                }
                "app_style_overrides" -> (value as? Map<*, *>)?.let { map ->
                    // Through the per-app setter: an unknown style id
                    // removes the override, like clearing it by hand —
                    // and is then not counted as applied as written.
                    var asWritten = true
                    map.entries.forEach { (pkg, styleId) ->
                        val style = WritingStyle.fromId(styleId as? String)
                        if (pkg is String) setAppStyleOverride(pkg, style) else asWritten = false
                        if (style == null) asWritten = false
                    }
                    if (asWritten) applied++
                }
                else -> Unit
            }
        }
        return applied
    }

    companion object {
        private const val PREFS_NAME = "flow_dictation"
        internal const val PREFS_NAME_PUBLIC = PREFS_NAME
        private const val KEY_MODEL = "model_id"
        private const val KEY_BUBBLE = "bubble_enabled"
        internal const val KEY_BUBBLE_PUBLIC = KEY_BUBBLE
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_COLOUR_SCHEME = "colour_scheme"
        private const val KEY_FORMATTING = "formatting_enabled"
        private const val KEY_APP_STYLES = "app_style_overrides"
        private const val KEY_LANGUAGE_BY_MODEL_PREFIX = "dictation_language."
        private const val KEY_RECENT_TARGETS = "recent_target_packages"
        private const val KEY_BUBBLE_EXCLUDED = "bubble_excluded_packages"
        private const val KEY_BUBBLE_ALLOWED = "bubble_allowed_packages"
        private const val KEY_BUBBLE_EXCLUDED_CATEGORIES = "bubble_excluded_categories"
        private const val KEY_BUBBLE_DISABLED_REASON = "bubble_disabled_reason"
        private const val KEY_BUBBLE_ANCHOR_AUTOMATIC = "bubble_anchor_automatic"
        private const val KEY_BUBBLE_ANCHOR_MANUAL = "bubble_anchor_manual"

        /** The only [bubbleDisabledReason] value: overlay permission loss, proven (A12). */
        const val BUBBLE_DISABLED_REASON_OVERLAY_PERMISSION = "overlay_permission_removed"
        private const val MAX_RECENT_TARGETS = 20

        const val THEME_MODE_LIGHT = "light"
        const val THEME_MODE_DARK = "dark"
        const val THEME_MODE_SYSTEM = "system"
        private val THEME_MODES = setOf(THEME_MODE_LIGHT, THEME_MODE_DARK, THEME_MODE_SYSTEM)

        /** The default dictation language, and the only one the current catalog's models support. */
        const val LANGUAGE = "en"
    }
}
