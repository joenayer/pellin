package com.flowdictation.android

import android.content.Context
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * End-to-end stop-to-text timing through the real DictationService using the
 * debug WAV seam (the same START/STOP intents the floating bubble sends).
 * Guarded: skips unless a bench WAV is staged and the Parakeet model is
 * installed as the selected model. Logs Prefs.lastDictationTiming per run.
 */
@RunWith(AndroidJUnit4::class)
class StopTailE2EDeviceTest {
    private val target: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val args get() = InstrumentationRegistry.getArguments()

    @Test
    fun stopToTextThroughService() {
        val clipName = args.getString(ARG_CLIP) ?: "b_long27.wav"
        val runs = (args.getString(ARG_RUNS)?.toIntOrNull() ?: 5).coerceIn(1, 10)
        val bench = File(target.filesDir, "flow-parakeet/bench/$clipName")
        assumeTrue("Bench WAV not staged: $bench", bench.isFile)
        val spec = ModelCatalog.spec(Prefs(target).modelId)
        assumeTrue("Parakeet must be the selected model", spec?.kind == ModelKind.PARAKEET)
        assumeTrue(
            "Selected Parakeet model must be installed",
            ModelImportRepository(target).isAvailable(spec!!),
        )
        val samples = AudioCapture.parseDebugWav(bench.readBytes(), 16_000)
        assertTrue("Bench WAV must parse", samples != null)
        val clipMs = samples!!.size * 1000L / 16_000L
        bench.copyTo(File(target.filesDir, DEBUG_WAV_NAME), overwrite = true)

        val prefs = Prefs(target)
        for (run in 1..runs) {
            val before = prefs.lastDictationTiming
            DictationEvents.originalResult = null
            target.startForegroundService(DictationService.startIntent(target))
            waitForState(DictState.RECORDING, timeoutMs = 120_000)
            // Stop right at clip end, like a user tapping Stop as they finish
            // speaking; a long trailing silence would let the VAD close (and
            // decode) the final phrase before Stop and hide the tail.
            Thread.sleep(clipMs + 150)
            target.startService(DictationService.stopIntent(target))
            val timing = waitForTiming(prefs, before, timeoutMs = 120_000)
            val text = DictationEvents.originalResult?.first.orEmpty()
            Log.i(TAG, "E2E run=$run clip=$clipName timing=${timing.replace("\n", " | ")}")
            Log.i(TAG, "E2E run=$run chars=${text.length} text=$text")
            waitForState(DictState.IDLE, timeoutMs = 30_000)
        }
    }

    private fun waitForState(want: DictState, timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (DictationEvents.state == want) return
            Thread.sleep(200)
        }
        assertTrue("Timed out waiting for $want, state=${DictationEvents.state}", false)
    }

    private fun waitForTiming(prefs: Prefs, before: String, timeoutMs: Long): String {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val now = prefs.lastDictationTiming
            // describe() always embeds the history line; equality with the
            // previous run is practically impossible (ms values differ).
            if (now != before && now.startsWith("Last Stop to text:")) return now
            Thread.sleep(250)
        }
        assertTrue("Timed out waiting for stop-to-text timing, state=${DictationEvents.state}", false)
        return ""
    }

    private companion object {
        const val ARG_CLIP = "e2eClip"
        const val ARG_RUNS = "e2eRuns"
        const val DEBUG_WAV_NAME = "debug-audio-source.wav"
        const val TAG = "FlowStopTailE2E"
    }
}
