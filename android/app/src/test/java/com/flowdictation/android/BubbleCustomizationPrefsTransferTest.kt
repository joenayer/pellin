package com.flowdictation.android

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * wD (bubble customization page): the prefs seam and the settings
 * transfer for the disc colour and transparency — defaults that leave
 * an untouched install byte-identical, clamps, reset, and a full
 * export -> decode -> import round trip.
 */
class BubbleCustomizationPrefsTransferTest {

    /** Minimal in-memory SharedPreferences for JVM tests (house pattern). */
    private class FakeSharedPreferences : SharedPreferences {
        val values = mutableMapOf<String, Any?>()

        override fun getAll(): Map<String, *> = values
        override fun getString(key: String, defValue: String?): String? =
            values[key] as? String ?: defValue
        override fun getStringSet(key: String, defValues: Set<String>?): Set<String>? =
            @Suppress("UNCHECKED_CAST") (values[key] as? Set<String>) ?: defValues
        override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float =
            values[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean =
            values[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Editor()
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        inner class Editor : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private val removals = mutableSetOf<String>()
            private var clearAll = false

            override fun putString(key: String, value: String?) = apply { pending[key] = value }
            override fun putStringSet(key: String, value: Set<String>?) =
                apply { pending[key] = value }
            override fun putInt(key: String, value: Int) = apply { pending[key] = value }
            override fun putLong(key: String, value: Long) = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float) = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { pending[key] = value }
            override fun remove(key: String) = apply { removals += key }
            override fun clear() = apply { clearAll = true }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) values.clear()
                removals.forEach { values.remove(it) }
                pending.forEach { (key, value) ->
                    if (value == null) values.remove(key) else values[key] = value
                }
            }
        }
    }

    @Test
    fun freshInstallDefaultsMatchTheShippedBubble() {
        val controls = BubbleControlsPrefs(FakeSharedPreferences())
        assertEquals(BubbleCustomizationPolicy.DEFAULT_DISC_COLOR, controls.discColor)
        assertEquals(0xFF141619.toInt(), controls.discColor)
        assertEquals(100, controls.discAlphaPercent)
        assertEquals(1f, controls.discAlphaFactor, 0.0001f)
        assertEquals(BubbleSizePolicy.DEFAULT_DP, controls.bubbleSizeDp)
    }

    @Test
    fun settersClampTransparencyAndMakeTheColourOpaque() {
        val controls = BubbleControlsPrefs(FakeSharedPreferences())
        controls.discAlphaPercent = 10
        assertEquals(35, controls.discAlphaPercent)
        controls.discAlphaPercent = 250
        assertEquals(100, controls.discAlphaPercent)
        controls.discAlphaPercent = 62
        assertEquals(0.62f, controls.discAlphaFactor, 0.0001f)
        // A stored alpha byte is not part of the colour: it is dropped.
        controls.discColor = 0x00123456
        assertEquals(0xFF123456.toInt(), controls.discColor)
    }

    @Test
    fun resetRestoresSizeColourAndTransparencyOnly() {
        val controls = BubbleControlsPrefs(FakeSharedPreferences())
        controls.bubbleSizeDp = 96
        controls.discColor = 0xFFE0330C.toInt()
        controls.discAlphaPercent = 40
        controls.appearance = BubbleAppearance.CLEAR
        controls.longPressAction = BubbleGestureAction.DISCARD
        controls.resetAppearanceToDefaults()
        assertEquals(BubbleSizePolicy.DEFAULT_DP, controls.bubbleSizeDp)
        assertEquals(BubbleCustomizationPolicy.DEFAULT_DISC_COLOR, controls.discColor)
        assertEquals(100, controls.discAlphaPercent)
        // The controls page's own settings are not the reset's business.
        assertEquals(BubbleAppearance.CLEAR, controls.appearance)
        assertEquals(BubbleGestureAction.DISCARD, controls.longPressAction)
    }

    @Test
    fun snapshotRoundTripsThroughApplySnapshot() {
        val source = BubbleControlsPrefs(FakeSharedPreferences())
        source.bubbleSizeDp = 96
        source.discColor = 0xFFE0330C.toInt()
        source.discAlphaPercent = 62
        val snapshot = source.snapshot()
        assertEquals(0xFFE0330C.toInt(), snapshot["bubble_disc_color"])
        assertEquals(62, snapshot["bubble_disc_alpha_percent"])

        val target = BubbleControlsPrefs(FakeSharedPreferences())
        // Round 15 (D-M1): the snapshot gained bubble_quiet_when_idle —
        // six keys apply now, not the pre-round five.
        assertEquals(6, target.applySnapshot(snapshot))
        assertEquals(snapshot, target.snapshot())
    }

    @Test
    fun importedValuesThatNeededClampingAreNotCounted() {
        val controls = BubbleControlsPrefs(FakeSharedPreferences())
        assertEquals(0, controls.applySnapshot(mapOf("bubble_disc_alpha_percent" to 10)))
        assertEquals(35, controls.discAlphaPercent)
        assertEquals(0, controls.applySnapshot(mapOf("bubble_disc_alpha_percent" to 250)))
        assertEquals(100, controls.discAlphaPercent)
        assertEquals(1, controls.applySnapshot(mapOf("bubble_disc_alpha_percent" to 70)))
        assertEquals(70, controls.discAlphaPercent)
    }

    @Test
    fun colourAndTransparencyTravelThroughTheFullTransfer() {
        val source = BubbleControlsPrefs(FakeSharedPreferences())
        source.discColor = 0xFF0B6B8C.toInt()
        source.discAlphaPercent = 48

        val encoded = SettingsTransfer.encode(source.snapshot())
        val decoded = SettingsTransfer.decode(encoded)
        assertEquals(0, decoded.ignored)
        assertEquals(0xFF0B6B8C.toInt(), decoded.values["bubble_disc_color"])
        assertEquals(48, decoded.values["bubble_disc_alpha_percent"])

        val target = BubbleControlsPrefs(FakeSharedPreferences())
        target.applySnapshot(decoded.values)
        assertEquals(0xFF0B6B8C.toInt(), target.discColor)
        assertEquals(48, target.discAlphaPercent)
        assertFalse(SettingsTransfer.EXCLUDED_KEYS.contains("bubble_disc_color"))
        assertFalse(SettingsTransfer.EXCLUDED_KEYS.contains("bubble_disc_alpha_percent"))
    }
}
