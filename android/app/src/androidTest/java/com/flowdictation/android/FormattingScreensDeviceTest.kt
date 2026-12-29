package com.flowdictation.android

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream

/**
 * Real screenshots of the pages that carry formatting: Settings (the Formatting switch
 * folded into its Dictation group in WS12b, R-1 — the standalone Formatting page is
 * deleted), App styles and App style: light and dark, the Wren scheme and Mist, and
 * 200% font. Written to the app's external files under formatting-screens.
 */
class FormattingScreensDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val target get() = instrumentation.targetContext

    @Test
    fun captureFormattingPages() {
        val prefs = Prefs(target)
        val oldTheme = prefs.themeMode
        val oldScheme = prefs.colourScheme
        val oldFont = shell("settings get system font_scale").trim()
        val oldRecent = prefs.recentTargetPackages
        val open = mutableListOf<Activity>()
        try {
            // A realistic App styles list: a few installed launcher apps dictated into, in order.
            // Only apps the phone can name are listed, so seed with real packages from this device.
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val installed = target.packageManager.queryIntentActivities(launcher, 0)
                .map { it.activityInfo.packageName }.distinct()
                .filter { it != target.packageName && !it.endsWith(".test") }
                .take(3)
            assertTrue("The emulator exposes launcher apps to seed the list: $installed", installed.isNotEmpty())
            installed.reversed().forEach { prefs.noteTargetPackage(it) }
            val variants = listOf(
                Triple(Prefs.THEME_MODE_LIGHT, "wren", "1.0"),
                Triple(Prefs.THEME_MODE_DARK, "wren", "1.0"),
                Triple(Prefs.THEME_MODE_LIGHT, "mist", "1.0"),
                Triple(Prefs.THEME_MODE_DARK, "mist", "1.0"),
                Triple(Prefs.THEME_MODE_LIGHT, "wren", "2.0"),
            )
            for ((theme, scheme, font) in variants) {
                prefs.themeMode = theme
                prefs.colourScheme = scheme
                shell("settings put system font_scale $font")
                SystemClock.sleep(600)
                val suffix = "$theme-$scheme" + if (font == "2.0") "-200" else ""
                // WS12b (R-1) adaptation: FormattingSettingsActivity is
                // deleted; this used to launch it and screenshot the page.
                // It now launches Settings and pins the Formatting switch
                // in its Dictation group instead — the switch exists and
                // mirrors the same Prefs key the old page's switch wrote.
                val formatting = launch(Intent(target, SettingsActivity::class.java))
                open += formatting
                if (font == "2.0") assertTrue("200% font applied", formatting.resources.configuration.fontScale >= 1.9f)
                instrumentation.runOnMainSync {
                    val switch = formatting.findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(R.id.formatting_switch)
                    assertTrue("Settings carries the Formatting switch", switch != null)
                    assertEquals("The Formatting switch mirrors Prefs", prefs.formattingEnabled, switch.isChecked)
                }
                capture("formatting-$suffix")
                val styles = launch(Intent(target, AppStylesActivity::class.java))
                open += styles
                capture("app-styles-$suffix")
                val style = launch(Intent(target, AppStyleActivity::class.java)
                    .putExtra(AppStyleActivity.EXTRA_PACKAGE, "com.whatsapp")
                    .putExtra(AppStyleActivity.EXTRA_NAME, "WhatsApp"))
                open += style
                capture("app-style-$suffix")
                assertEquals(theme, Prefs(target).themeMode)
                open.forEach { it.finish() }
                open.clear()
                instrumentation.waitForIdleSync()
            }
        } finally {
            open.forEach { runCatching { it.finish() } }
            prefs.themeMode = oldTheme
            prefs.colourScheme = oldScheme
            shell("settings put system font_scale ${oldFont.takeIf { it.isNotBlank() && it != "null" } ?: "1.0"}")
            // Restore the recents list exactly.
            target.getSharedPreferences("flow_dictation", 0).edit().remove("recent_target_packages").commit()
            oldRecent.reversed().forEach { prefs.noteTargetPackage(it) }
        }
    }

    private fun launch(intent: Intent): Activity {
        val activity = instrumentation.startActivitySync(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        instrumentation.waitForIdleSync()
        SystemClock.sleep(400)
        return activity
    }

    private fun capture(name: String) {
        instrumentation.waitForIdleSync()
        SystemClock.sleep(250)
        val directory = File(target.getExternalFilesDir(null), "formatting-screens").apply { mkdirs() }
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: throw AssertionError("Could not capture $name")
        FileOutputStream(File(directory, "$name.png")).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }
}
