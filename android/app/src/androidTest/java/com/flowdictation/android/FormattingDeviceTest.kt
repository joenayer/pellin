package com.flowdictation.android

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicReference

/**
 * Real dictation through the service with the debug WAV seam (files/debug-audio-source.wav),
 * into the external fixture app: a multi-line notes field receives the formatted list or
 * line break; a single-line field receives the exact words and never a newline.
 *
 * Needs the Parakeet model staged under files/flow-parakeet by the CI runner.
 */
@Suppress("DEPRECATION")
class FormattingDeviceTest {
    @get:Rule val testName = TestName()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private lateinit var automation: UiAutomation
    private val target get() = instrumentation.targetContext
    private val fixturePackage get() = instrumentation.context.packageName
    private val serviceComponent get() = ComponentName(target, TypingAccessibilityService::class.java).flattenToString()
    private var hadOverride: WritingStyle? = null

    @Before
    fun setUp() {
        automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
        assertEquals("Accessibility test permission changes require a disposable emulator", "1",
            shell("getprop ro.kernel.qemu").trim())
        ensureParakeetInstalled()
        val enabled = shell("settings get secure enabled_accessibility_services").trim()
        val otherServices = enabled.takeUnless { it == "null" }.orEmpty()
            .split(':').filter { it.isNotBlank() && it != serviceComponent }
        setEnabledServices(otherServices)
        waitFor("old accessibility connection disabled before rebinding") {
            !main { AutoInputBridge.connected } && !AutoInputBridge.isServiceEnabled(target)
        }
        SystemClock.sleep(250)
        setEnabledServices(otherServices + serviceComponent)
        shell("settings put secure accessibility_enabled 1")
        val prefs = Prefs(target)
        hadOverride = prefs.appStyleOverride(fixturePackage)
        main {
            prefs.apply {
                bubbleEnabled = true
                autoInputEnabled = true
                formattingEnabled = true
                spokenCommands = true
                cleanupPrompt = false
                // The fixture is an unknown app (Gentle). Notes is a person's legitimate choice.
                setAppStyleOverride(fixturePackage, WritingStyle.NOTES)
            }
            DictationEvents.emitState(DictState.IDLE)
        }
        waitFor("accessibility service connected") { main { AutoInputBridge.connected } }
        launchFixture()
        target.startForegroundService(DictationService.refreshAutoBubbleIntent(target))
    }

    @After
    fun tearDown() {
        File(target.filesDir, DEBUG_WAV_NAME).delete()
        main {
            AutoInputBridge.clearTarget()
            Prefs(target).apply {
                autoInputEnabled = false
                bubbleEnabled = false
                setAppStyleOverride(fixturePackage, hadOverride)
            }
            DictationEvents.emitState(DictState.IDLE)
        }
        target.stopService(Intent(target, DictationService::class.java))
        automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        waitFor("fixture leaves screen after Home cleanup") { node("Notes field") == null }
    }

    @Test
    fun spokenNewLineBreaksOnlyInTheMultiLineField() {
        stageClip("formatting/new-line.wav")
        val notes = dictateInto("Notes field")
        // Parakeet may or may not close "New line" with a period; the break fires either way.
        assertTrue("Recognized the spoken break: ${notes.raw}", notes.raw.startsWith("Hello there.") &&
            notes.raw.contains("new line", ignoreCase = true) && notes.raw.contains("See you soon"))
        assertEquals("Hello there.\nSee you soon.", notes.inserted)
        assertEquals("Original keeps the spoken words", notes.raw, DictationEvents.originalResult?.second)
        screenshot("01-new-line-in-notes-field")

        val single = dictateInto("Empty field")
        assertTrue("Same words again: ${single.raw}", single.raw.contains("new line", ignoreCase = true))
        assertEquals("A single-line field gets the exact words", single.raw, single.inserted)
        assertFalse("Never a newline in a single-line field", single.inserted.contains('\n'))
        assertEquals("The notes field is untouched by the second dictation", "Hello there.\nSee you soon.", node("Notes field")!!.text.toString())
        screenshot("02-new-line-literal-in-single-line-field")
    }

    @Test
    fun spokenBulletListFormatsOnlyInTheMultiLineField() {
        stageClip("formatting/bullets.wav")
        val notes = dictateInto("Notes field")
        val expected = FormattingEngine.format(FormattingEngine.Request(
            notes.raw, WritingStyle.NOTES.id, FormattingEngine.Field("prose", true, true),
        )).text
        assertTrue("Recognized a bullet list: ${notes.raw}", notes.raw.contains("bullet point", ignoreCase = true))
        assertEquals(expected, notes.inserted)
        assertTrue("Three bullets on their own lines: ${notes.inserted}",
            notes.inserted.startsWith("• ") && notes.inserted.split("\n").size == 3 &&
                notes.inserted.lines().all { it.startsWith("• ") })
        screenshot("03-bullets-in-notes-field")

        val single = dictateInto("Empty field")
        assertEquals("A single-line field gets the exact words", single.raw, single.inserted)
        assertFalse(single.inserted.contains('\n'))
        assertTrue(single.inserted.contains("next bullet", ignoreCase = true))
        screenshot("04-bullets-literal-in-single-line-field")
    }

    private data class Dictation(val raw: String, val inserted: String)

    /** Dictates the staged clip into [label] through the real service and insertion path. */
    private fun dictateInto(label: String): Dictation {
        focus(label)
        SystemClock.sleep(400)
        var token = main { AutoInputBridge.captureTarget() }
        if (token == null) {
            // The keyboard can still be settling; try once more before reporting the field state.
            SystemClock.sleep(1200)
            token = main { AutoInputBridge.captureTarget() }
        }
        if (token == null) {
            screenshot("capture-failed-$label")
            val field = node(label)
            val bounds = android.graphics.Rect().also { field?.getBoundsInScreen(it) }
            throw AssertionError("Capture $label failed: eligible=${main { AutoInputBridge.eligible }} " +
                "keyboardTop=${main { AutoInputBridge.keyboardTop }} focused=${field?.isFocused} visible=${field?.isVisibleToUser} " +
                "editable=${field?.isEnabled} bounds=$bounds hint=${field?.isShowingHintText} text=${field?.text} " +
                "sel=${field?.textSelectionStart}/${field?.textSelectionEnd} class=${field?.className} inputType=${field?.inputType} " +
                "actions=${field?.actionList?.map { it.id }} state=${DictationEvents.state}")
        }
        DictationEvents.originalResult = null
        val before = node(label)!!.text?.toString().orEmpty().takeUnless { node(label)!!.isShowingHintText }.orEmpty()
        main { target.startForegroundService(DictationService.startIntent(target, token)) }
        waitForState(DictState.RECORDING, 180_000)
        val clipMs = AudioCapture.parseDebugWav(File(target.filesDir, DEBUG_WAV_NAME).readBytes(), 16_000)!!.size * 1000L / 16_000L
        SystemClock.sleep(clipMs + 400)
        target.startService(DictationService.stopIntent(target))
        waitForState(DictState.IDLE, 180_000)
        waitFor("transcript produced") { DictationEvents.originalResult != null }
        val raw = DictationEvents.originalResult!!.second
        waitFor("text delivered to $label") {
            node(label)?.let { !it.isShowingHintText && it.text?.toString().orEmpty() != before } == true
        }
        val inserted = node(label)!!.text.toString().removePrefix(before).trimStart(' ')
        return Dictation(raw, inserted)
    }

    private fun stageClip(asset: String) {
        val file = File(target.filesDir, DEBUG_WAV_NAME)
        instrumentation.context.assets.open(asset).use { input ->
            FileOutputStream(file).use { output -> input.copyTo(output) }
        }
        assertNotNull("Staged clip must be PCM16 mono 16 kHz", AudioCapture.parseDebugWav(file.readBytes(), 16_000))
    }

    private fun ensureParakeetInstalled() {
        val prefs = Prefs(target)
        val spec = requireNotNull(ModelCatalog.spec(PARAKEET_ID))
        val repository = ModelImportRepository(target)
        if (!repository.isAvailable(spec)) {
            val staged = File(target.filesDir, "flow-parakeet")
            assertTrue("Stage the Parakeet fixture under $staged (CI runner stage_model)", staged.isDirectory)
            val files = requireNotNull(ModelImportFiles.resolve(spec, staged.list()?.toList().orEmpty()) { File(staged, it).path }) {
                "Parakeet files missing under $staged"
            }
            val destination = repository.directory(PARAKEET_ID).apply { mkdirs() }
            files.paths().forEach { path -> File(path).copyTo(File(destination, File(path).name), overwrite = true) }
            assertTrue("Parakeet installed for the app", repository.isAvailable(spec))
        }
        prefs.modelId = PARAKEET_ID
    }

    private fun launchFixture() {
        val result = shell("am start -W -n $fixturePackage/${AutoInputFixtureActivity::class.java.name} -f 0x10008000")
        assertTrue("Android must launch the external fixture: $result", result.contains("Status: ok") && !result.contains("Error:"))
        waitFor("fixture visible") { node("Notes field") != null }
    }

    /** A real touch, like the existing automatic-typing tests: it focuses the field and shows the IME. */
    private fun focus(label: String) {
        val field = node(label) ?: throw AssertionError("No fixture field $label")
        val bounds = android.graphics.Rect().also { field.getBoundsInScreen(it) }
        val now = SystemClock.uptimeMillis()
        listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP).forEach { action ->
            val event = android.view.MotionEvent.obtain(now, SystemClock.uptimeMillis(), action,
                bounds.centerX().toFloat(), bounds.centerY().toFloat(), 0)
            event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            try { assertTrue(automation.injectInputEvent(event, true)) } finally { event.recycle() }
        }
        waitFor("$label focused and eligible") { node(label)?.isFocused == true && main { AutoInputBridge.eligible } }
    }

    private fun node(label: String): AccessibilityNodeInfo? = allNodes().firstOrNull {
        it.contentDescription?.toString() == label && it.packageName?.toString() == fixturePackage
    }

    private fun allNodes(): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null) return
            result.add(node)
            for (index in 0 until node.childCount) walk(node.getChild(index))
        }
        automation.windows.forEach { walk(it.root) }
        return result
    }

    private fun waitForState(want: DictState, timeoutMs: Long) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (DictationEvents.state == want) return
            SystemClock.sleep(200)
        }
        throw AssertionError("Timed out waiting for $want, state=${DictationEvents.state}")
    }

    private fun screenshot(name: String) {
        val directory = File(target.getExternalFilesDir(null), "formatting-tests").apply { mkdirs() }
        val bitmap = automation.takeScreenshot() ?: return
        FileOutputStream(File(directory, "$name.png")).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private fun setEnabledServices(components: List<String>) {
        assertTrue(components.all { it.matches(Regex("[A-Za-z0-9_.$/:]+")) })
        val value = components.joinToString(":")
        if (value.isEmpty()) shell("settings delete secure enabled_accessibility_services")
        else shell("settings put secure enabled_accessibility_services $value")
        val expected = value.ifEmpty { "null" }
        waitFor("enabled-services readback ($expected)") {
            shell("settings get secure enabled_accessibility_services").trim() == expected
        }
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).bufferedReader().use { it.readText() }

    private fun <T> main(block: () -> T): T {
        val result = AtomicReference<T>()
        instrumentation.runOnMainSync { result.set(block()) }
        return result.get()
    }

    private fun waitFor(description: String, timeoutMs: Long = 15_000, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (predicate()) return
            SystemClock.sleep(100)
        }
        throw AssertionError("Timed out: $description")
    }

    private companion object {
        const val DEBUG_WAV_NAME = "debug-audio-source.wav"
        const val PARAKEET_ID = "nemo-parakeet-tdt-0.6b-v2-int8"
    }
}
