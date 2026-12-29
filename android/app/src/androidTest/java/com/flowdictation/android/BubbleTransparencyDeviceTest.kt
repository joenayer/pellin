package com.flowdictation.android

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.RadioButton
import android.widget.ScrollView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream

/** Focused native checks for floating-microphone transparency and its settings. */
class BubbleTransparencyDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val target get() = instrumentation.targetContext
    private val prefs get() = target.getSharedPreferences("flow_dictation", Context.MODE_PRIVATE)

    @Test
    fun appearanceChoicesPersistAndRefreshTheRenderedBubbleWithoutDictation() {
        val key = BubbleControlsPrefs.KEY_APPEARANCE
        val hadAppearance = prefs.contains(key)
        val oldAppearance = prefs.all[key]
        val oldFontScale = shell("settings get system font_scale").trim()
        val oldOverlayOp = shell("cmd appops get ${target.packageName} SYSTEM_ALERT_WINDOW").trim()
        assertEquals("Test starts without dictation", DictState.IDLE, DictationEvents.state)

        val controls = BubbleControlsPrefs(target)
        var activity: BubbleControlsActivity? = null
        var manager: BubbleManager? = null
        try {
            prefs.edit().remove(key).commit()
            assertEquals(BubbleAppearance.SOFT_TINT, controls.appearance)
            activity = launchControls()
            assertSelected(requireNotNull(activity), R.id.bubble_appearance_soft_tint)

            prefs.edit().putString(key, "not_an_appearance").commit()
            assertEquals(BubbleAppearance.SOFT_TINT, controls.appearance)
            activity!!.finish()
            activity = launchControls()
            assertSelected(requireNotNull(activity), R.id.bubble_appearance_soft_tint)

            val choices = listOf(
                BubbleAppearance.SOLID to R.id.bubble_appearance_solid,
                BubbleAppearance.SOFT_TINT to R.id.bubble_appearance_soft_tint,
                BubbleAppearance.CLEAR to R.id.bubble_appearance_clear,
                BubbleAppearance.AUTO_FADE to R.id.bubble_appearance_auto_fade,
            )
            choices.forEach { (appearance, id) ->
                val choice = activity!!.findViewById<RadioButton>(id)
                instrumentation.runOnMainSync { choice.performClick() }
                waitUntil { controls.appearance == appearance }
                activity!!.finish()
                activity = launchControls()
                assertSelected(requireNotNull(activity), id)
            }

            val preview = activity!!.findViewById<BubbleAppearancePreviewView>(R.id.bubble_appearance_preview)
            val stateButton = activity!!.findViewById<View>(R.id.bubble_preview_state)
            assertNotNull("The local preview is present", preview)
            assertNotNull("The state picker is present", stateButton)
            instrumentation.runOnMainSync { stateButton.performClick() }
            instrumentation.waitForIdleSync()
            clickVisibleText("Paused")
            instrumentation.waitForIdleSync()
            assertTrue("Preview describes its selected appearance and state",
                preview.contentDescription.toString().contains("Auto fade, Paused"))
            assertEquals("Preview state never starts the microphone", DictState.IDLE, DictationEvents.state)

            shell("settings put system font_scale 1.0")
            controls.appearance = BubbleAppearance.SOFT_TINT
            activity!!.finish()
            activity = launchControls()
            assertTrue("Normal-size settings use normal text", activity!!.resources.configuration.fontScale < 1.2f)
            capture("settings-normal")

            shell("settings put system font_scale 2.0")
            activity!!.finish()
            activity = launchControls()
            assertTrue("Settings honor 200% text", activity!!.resources.configuration.fontScale >= 1.9f)
            val scroll = findScroll(activity!!.window.decorView)
            assertNotNull("Settings can scroll with enlarged text", scroll)
            choices.forEach { (_, id) ->
                val button = activity!!.findViewById<RadioButton>(id)
                scrollTo(scroll!!, button)
                val visible = android.graphics.Rect()
                assertTrue("${button.text} remains reachable at 200%", button.getGlobalVisibleRect(visible))
                assertTrue("${button.text} keeps a 48dp touch row", button.height >= dp(48))
            }
            capture("settings-200")

            shell("settings put system font_scale 1.0")
            activity!!.finish()
            activity = launchControls()
            shell("cmd appops set ${target.packageName} SYSTEM_ALERT_WINDOW allow")
            controls.appearance = BubbleAppearance.SOFT_TINT
            instrumentation.runOnMainSync {
                manager = BubbleManager(target)
                assertTrue("The test overlay can be shown", manager!!.show())
            }
            instrumentation.waitForIdleSync()
            val bubble = requireNotNull(manager)
            val disc = field<LiveDiscView>(bubble, "micButton")
            val softTintFrame = draw(disc)
            assertNotNull("Floating appearance reaches the actual disc drawable", disc.disc.floatingFills)
            assertTrue("The live disc fill is translucent while its view stays fully present",
                Color.alpha(pixel(softTintFrame, 0.32f, 0.5f)) in 1..254)
            assertEquals("The foreground glyph stays opaque", 255,
                Color.alpha(pixel(softTintFrame, 0.58f, 0.5f)))

            // Change through the real settings row while the manager is visible, then use the
            // same refresh entry point used for size changes to redraw the existing window.
            val clear = activity!!.findViewById<RadioButton>(R.id.bubble_appearance_clear)
            instrumentation.runOnMainSync { clear.performClick() }
            waitUntil { controls.appearance == BubbleAppearance.CLEAR }
            instrumentation.runOnMainSync { bubble.refreshSize() }
            instrumentation.waitForIdleSync()
            assertTrue("Appearance refresh leaves the overlay visible", bubble.isShowing)
            val clearFrame = draw(disc)
            assertNotEquals("Clear changes the rendered bubble fill", softTintFrame.getPixel(
                (softTintFrame.width * 0.32f).toInt(), (softTintFrame.height * 0.5f).toInt()),
                clearFrame.getPixel((clearFrame.width * 0.32f).toInt(), (clearFrame.height * 0.5f).toInt()))
            assertEquals("The mic glyph stays fully opaque after refresh", 255,
                Color.alpha(pixel(clearFrame, 0.58f, 0.5f)))

            controls.appearance = BubbleAppearance.SOFT_TINT
            instrumentation.runOnMainSync {
                bubble.refreshSize()
                activity!!.setContentView(android.widget.TextView(activity!!).apply {
                    text = ("A note for later. Keep the original colours.\n\n").repeat(30)
                    textSize = 22f
                    setPadding(dp(20), dp(24), dp(20), dp(24))
                    setTextColor(Color.rgb(28, 31, 35))
                    setBackgroundColor(Color.WHITE)
                })
            }
            DictationEvents.emitState(DictState.RECORDING)
            instrumentation.waitForIdleSync()
            assertEquals(LiveDiscMode.LIVE, disc.mode)
            capture("overlay-soft-tint")
            DictationEvents.emitPaused(true)
            instrumentation.waitForIdleSync()
            assertEquals("Pause updates the real disc glyph", LiveDiscMode.PAUSED, disc.mode)
            DictationEvents.emitState(DictState.TRANSCRIBING)
            instrumentation.waitForIdleSync()
            assertTrue("Working feedback keeps the overlay visible", bubble.isShowing)
            val workingLabel = field<View>(bubble, "workingLabel")
            assertEquals("Working text is not faded with its background", 1f, workingLabel.alpha, 0f)
            assertEquals("Synthetic states never invoke microphone capture", DictState.TRANSCRIBING, DictationEvents.state)
            capture("overlay-soft-tint-working")

            controls.appearance = BubbleAppearance.AUTO_FADE
            instrumentation.runOnMainSync { bubble.refreshSize() }
            DictationEvents.emitState(DictState.IDLE)
            instrumentation.waitForIdleSync()
            assertEquals("Auto fade returns to the idle disc", LiveDiscMode.IDLE, disc.mode)
            val idleAutoFade = draw(disc)
            DictationEvents.emitState(DictState.RECORDING)
            DictationEvents.emitPaused(true)
            instrumentation.waitForIdleSync()
            assertEquals("Auto fade shows the paused disc", LiveDiscMode.PAUSED, disc.mode)
            val pausedAutoFade = draw(disc)
            assertFalse("Auto fade visibly changes between idle and paused", samePixels(idleAutoFade, pausedAutoFade))
            capture("overlay-auto-fade-paused")
            assertEquals("No UI action starts microphone capture", DictState.RECORDING, DictationEvents.state)
        } finally {
            instrumentation.runOnMainSync { manager?.hide() }
            DictationEvents.emitState(DictState.IDLE)
            activity?.finish()
            instrumentation.waitForIdleSync()
            if (hadAppearance) restorePreference(key, oldAppearance)
            else prefs.edit().remove(key).commit()
            restoreSetting("settings get system font_scale", "settings put system font_scale", oldFontScale)
            restoreAppOp(oldOverlayOp)
        }
    }

    private fun launchControls() = instrumentation.startActivitySync(
        Intent(target, BubbleControlsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    ) as BubbleControlsActivity

    private fun assertSelected(activity: BubbleControlsActivity, id: Int) {
        instrumentation.waitForIdleSync()
        assertTrue("Saved appearance is selected after reopening", activity.findViewById<RadioButton>(id).isChecked)
    }

    private fun clickVisibleText(text: String) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (SystemClock.uptimeMillis() < deadline) {
            val root = instrumentation.uiAutomation.rootInActiveWindow
            val node = root?.let { findNode(it, text) }
            if (node != null) {
                var current: AccessibilityNodeInfo? = node
                while (current != null) {
                    if (current.isClickable && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
                    current = current.parent
                }
                node.recycle()
            }
            SystemClock.sleep(50)
        }
        assertTrue("Could not select $text in the native preview dialog", false)
    }

    private fun findNode(root: AccessibilityNodeInfo, text: String): AccessibilityNodeInfo? {
        if (root.text?.toString() == text && root.isVisibleToUser) return AccessibilityNodeInfo.obtain(root)
        for (i in 0 until root.childCount) root.getChild(i)?.let { child ->
            findNode(child, text)?.let { return it }
        }
        return null
    }

    private fun findScroll(root: View): ScrollView? {
        if (root is ScrollView) return root
        if (root is ViewGroup) for (i in 0 until root.childCount) findScroll(root.getChildAt(i))?.let { return it }
        return null
    }

    private fun scrollTo(scroll: ScrollView, view: View) {
        instrumentation.runOnMainSync {
            val rect = android.graphics.Rect(0, 0, view.width, view.height)
            scroll.offsetDescendantRectToMyCoords(view, rect)
            scroll.scrollTo(0, rect.top)
        }
        instrumentation.waitForIdleSync()
    }

    private fun draw(view: View): Bitmap {
        val bitmap = Bitmap.createBitmap(view.width.coerceAtLeast(1), view.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        instrumentation.runOnMainSync { view.draw(Canvas(bitmap)) }
        return bitmap
    }

    private fun pixel(bitmap: Bitmap, xFraction: Float, yFraction: Float) =
        bitmap.getPixel((bitmap.width * xFraction).toInt().coerceIn(0, bitmap.width - 1),
            (bitmap.height * yFraction).toInt().coerceIn(0, bitmap.height - 1))

    private fun samePixels(a: Bitmap, b: Bitmap): Boolean {
        if (a.width != b.width || a.height != b.height) return false
        val first = IntArray(a.width * a.height)
        val second = IntArray(b.width * b.height)
        a.getPixels(first, 0, a.width, 0, 0, a.width, a.height)
        b.getPixels(second, 0, b.width, 0, 0, b.width, b.height)
        return first.contentEquals(second)
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("transparencyScreens") != "true") return
        instrumentation.waitForIdleSync()
        val directory = File(requireNotNull(target.getExternalFilesDir(null)), "bubble-transparency")
        if (!directory.exists() && !directory.mkdirs()) throw AssertionError("Could not create screenshot folder")
        val image = instrumentation.uiAutomation.takeScreenshot() ?: throw AssertionError("Could not capture $name")
        FileOutputStream(File(directory, "$name.png")).use {
            if (!image.compress(Bitmap.CompressFormat.PNG, 100, it)) throw AssertionError("Could not save $name")
        }
        image.recycle()
    }

    private fun <T> field(instance: Any, name: String): T {
        @Suppress("UNCHECKED_CAST")
        return instance.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(instance) as T
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return
            SystemClock.sleep(50)
        }
        assertTrue("Timed out waiting for the appearance setting", condition())
    }

    private fun dp(value: Int) = (value * target.resources.displayMetrics.density).toInt()

    private fun restoreSetting(get: String, put: String, old: String) {
        if (old.isBlank() || old == "null") shell(get.replace(" get ", " delete ")) else shell("$put $old")
    }

    private fun restoreAppOp(old: String) {
        val mode = when {
            old.contains("allow", true) -> "allow"
            old.contains("ignore", true) -> "ignore"
            old.contains("deny", true) -> "deny"
            else -> "default"
        }
        shell("cmd appops set ${target.packageName} SYSTEM_ALERT_WINDOW $mode")
    }

    private fun restorePreference(key: String, value: Any?) {
        val editor = prefs.edit()
        when (value) {
            is String -> editor.putString(key, value)
            is Int -> editor.putInt(key, value)
            is Long -> editor.putLong(key, value)
            is Float -> editor.putFloat(key, value)
            is Boolean -> editor.putBoolean(key, value)
            is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toMutableSet())
            else -> editor.remove(key)
        }
        editor.commit()
    }

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        instrumentation.uiAutomation.executeShellCommand(command),
    ).bufferedReader().use { it.readText() }
}
