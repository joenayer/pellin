package com.flowdictation.android

import android.content.Context
import android.content.SharedPreferences

/**
 * Floating-button sizing and gesture settings, kept separate from general app preferences.
 * 2.1.0 removed the double- and triple-tap actions; their old keys are ignored.
 */
internal class BubbleControlsPrefs internal constructor(private val store: SharedPreferences) {
    constructor(context: Context) : this(
        context.getSharedPreferences("flow_dictation", Context.MODE_PRIVATE),
    )

    var appearance: BubbleAppearance
        get() = BubbleAppearance.fromSaved(runCatching { store.getString(KEY_APPEARANCE, null) }.getOrNull())
        set(value) { store.edit().putString(KEY_APPEARANCE, value.name).apply() }

    var bubbleSizeDp: Int
        get() = BubbleSizePolicy.clamp(store.getInt(KEY_SIZE, BubbleSizePolicy.DEFAULT_DP))
        set(value) { store.edit().putInt(KEY_SIZE, BubbleSizePolicy.clamp(value)).apply() }

    /**
     * The disc colour chosen on the bubble customization page (wD), as
     * an opaque ARGB int. The default is the shipped floating disc
     * colour ([BubbleCustomizationPolicy.DEFAULT_DISC_COLOR]), so an
     * install that never opens the page renders exactly as before. Any
     * stored alpha is dropped: the disc is opaque paint, and its
     * transparency is the separate factor below.
     */
    var discColor: Int
        get() = store.getInt(KEY_DISC_COLOR, BubbleCustomizationPolicy.DEFAULT_DISC_COLOR) or
            OPAQUE_ALPHA
        set(value) { store.edit().putInt(KEY_DISC_COLOR, value or OPAQUE_ALPHA).apply() }

    /**
     * The disc transparency chosen on the bubble customization page
     * (wD), stored as a percent (35..100, see
     * [BubbleCustomizationPolicy.MIN_ALPHA_PERCENT]: the floor keeps
     * the bubble findable over any host app). Default 100 — the factor
     * is 1.0 and the shipped fills render unchanged.
     */
    var discAlphaPercent: Int
        get() = BubbleCustomizationPolicy.clampAlphaPercent(
            store.getInt(KEY_DISC_ALPHA_PERCENT, BubbleCustomizationPolicy.DEFAULT_ALPHA_PERCENT))
        set(value) {
            store.edit().putInt(KEY_DISC_ALPHA_PERCENT,
                BubbleCustomizationPolicy.clampAlphaPercent(value)).apply()
        }

    /** The [discAlphaPercent] as the 0.35..1.0 factor the disc draws with. */
    val discAlphaFactor: Float
        get() = BubbleCustomizationPolicy.alphaFactor(discAlphaPercent)

    /** The customization page's Reset: size, disc colour and transparency only. */
    fun resetAppearanceToDefaults() {
        bubbleSizeDp = BubbleSizePolicy.DEFAULT_DP
        discColor = BubbleCustomizationPolicy.DEFAULT_DISC_COLOR
        discAlphaPercent = BubbleCustomizationPolicy.DEFAULT_ALPHA_PERCENT
    }

    var longPressAction: BubbleGestureAction
        get() = action(KEY_LONG_PRESS, BubbleGestureAction.HOLD_TO_TALK)
        set(value) = saveAction(KEY_LONG_PRESS, value)

    /** D-M1 (Round 15, Stream B): "Quiet when idle" — the disc settles to a quiet dock after 20 s at rest. Default ON per the round's D-M1 default. */
    var quietWhenIdle: Boolean
        get() = store.getBoolean(KEY_QUIET_WHEN_IDLE, IdleCollapsePolicy.DEFAULT_ENABLED)
        set(value) { store.edit().putBoolean(KEY_QUIET_WHEN_IDLE, value).apply() }

    private fun action(key: String, default: BubbleGestureAction) =
        store.getString(key, default.name)?.let { runCatching { BubbleGestureAction.valueOf(it) }.getOrNull() } ?: default

    private fun saveAction(key: String, action: BubbleGestureAction) {
        store.edit().putString(key, action.name).apply()
    }

    /**
     * This class's transferable keys for the settings export (S-3c).
     * BUG-2: "bubble_size_dp" is carried here, not by Prefs — this class
     * is the single owner of the bubble size, so the exported value is
     * the live one (through [BubbleSizePolicy]: default 56, clamp
     * 32..160). The key name and Int shape are unchanged from 2.3.14,
     * so settings files cross-import in both directions.
     */
    fun snapshot(): Map<String, Any?> = linkedMapOf(
        "bubble_size_dp" to bubbleSizeDp,
        "bubble_appearance" to appearance.name,
        "bubble_long_press_action" to longPressAction.name,
        // wD: the customization page's two new appearance values. The
        // colour travels as its ARGB int (negative for most colours —
        // the INT transfer kind carries it unchanged, both directions).
        "bubble_disc_color" to discColor,
        "bubble_disc_alpha_percent" to discAlphaPercent,
        "bubble_quiet_when_idle" to quietWhenIdle,
    )

    /**
     * Applies decoded values through the validating setters only: an
     * unknown appearance falls back the way [BubbleAppearance.fromSaved]
     * already falls back, and an unknown gesture name is ignored. The
     * size goes through the [bubbleSizeDp] setter, so an imported value
     * is clamped by [BubbleSizePolicy] (BUG-2).
     * Returns how many values were applied as written (R3-06): a value
     * the setter replaced with a fallback is not counted.
     */
    fun applySnapshot(values: Map<String, Any?>): Int {
        var applied = 0
        (values["bubble_size_dp"] as? Number)?.let {
            bubbleSizeDp = it.toInt(); if (bubbleSizeDp == it.toInt()) applied++
        }
        (values["bubble_appearance"] as? String)?.let {
            appearance = BubbleAppearance.fromSaved(it)
            if (appearance.name == it) applied++
        }
        (values["bubble_long_press_action"] as? String)?.let { name ->
            runCatching { BubbleGestureAction.valueOf(name) }.getOrNull()?.let {
                longPressAction = it; applied++
            }
        }
        // wD: both go through the setters above, so an imported colour
        // is made opaque and an imported percent is clamped to the
        // findable range; neither counts when the setter changed it.
        (values["bubble_disc_color"] as? Number)?.let {
            discColor = it.toInt(); if (discColor == (it.toInt() or OPAQUE_ALPHA)) applied++
        }
        (values["bubble_disc_alpha_percent"] as? Number)?.let {
            discAlphaPercent = it.toInt(); if (discAlphaPercent == it.toInt()) applied++
        }
        (values["bubble_quiet_when_idle"] as? Boolean)?.let {
            quietWhenIdle = it; if (quietWhenIdle == it) applied++
        }
        return applied
    }

    companion object {
        const val KEY_SIZE = "bubble_size_dp"
        const val KEY_LONG_PRESS = "bubble_long_press_action"
        const val KEY_APPEARANCE = "bubble_appearance"
        const val KEY_DISC_COLOR = "bubble_disc_color"
        const val KEY_DISC_ALPHA_PERCENT = "bubble_disc_alpha_percent"
        const val KEY_QUIET_WHEN_IDLE = IdleCollapsePolicy.PREF_KEY // "bubble_quiet_when_idle"
        private const val OPAQUE_ALPHA = -0x1000000
    }
}
