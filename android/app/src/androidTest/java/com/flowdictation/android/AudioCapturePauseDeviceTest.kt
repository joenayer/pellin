package com.flowdictation.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioRecord
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real AudioRecord coverage; grant RECORD_AUDIO before running this isolated test. */
@RunWith(AndroidJUnit4::class)
class AudioCapturePauseDeviceTest {
    @Test
    fun immediateResumeRetiresStoppedRecorderAndPreservesTheTake() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val target = instrumentation.targetContext
        assertEquals(PackageManager.PERMISSION_GRANTED, target.checkSelfPermission(Manifest.permission.RECORD_AUDIO))
        assertEquals("Run with dictation idle", DictState.IDLE, DictationEvents.state)
        val activity = instrumentation.startActivitySync(
            Intent(target, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as MainActivity
        instrumentation.waitForIdleSync()
        val chunks = CopyOnWriteArrayList<ShortArray>()
        val errors = CopyOnWriteArrayList<String>()
        val gate = AtomicReference<ReadGate?>(ReadGate())
        val timedOut = AtomicBoolean(false)
        val capture = AudioCapture(
            boostQuietVoice = false,
            onError = { errors.add(it) },
            onSamples = { samples ->
                chunks.add(samples)
                gate.get()?.let { waiting ->
                    if (gate.compareAndSet(waiting, null)) {
                        waiting.entered.countDown()
                        if (!waiting.release.await(10, TimeUnit.SECONDS)) timedOut.set(true)
                    }
                }
            },
        )
        var waiting = gate.get()!!
        try {
            assertTrue("Microphone opens: ${capture.lastError}", capture.start())
            repeat(8) { cycle ->
                assertTrue("Capture reaches held frame $cycle", waiting.entered.await(5, TimeUnit.SECONDS))
                val oldRecorder = recorder(capture)
                assertNotNull("A real microphone recorder exists", oldRecorder)
                assertEquals(AudioRecord.RECORDSTATE_RECORDING, oldRecorder!!.recordingState)
                val beforePause = capture.capturedDurationMs
                capture.setPaused(true)
                assertTrue(capture.isPaused)
                assertEquals("Pause switches the microphone off before returning", AudioRecord.RECORDSTATE_STOPPED, oldRecorder.recordingState)
                SystemClock.sleep(100)
                assertEquals("Paused audio is not appended", beforePause, capture.capturedDurationMs)

                // The capture thread is still inside onSamples, so it cannot
                // observe paused=true. This forces the original race every time.
                capture.setPaused(false)
                assertFalse(capture.isPaused)
                waiting.release.countDown()
                waitUntil("Microphone reopens and appends after immediate Resume") {
                    errors.isNotEmpty() || capture.capturedDurationMs > beforePause
                }
                assertTrue("No stale recorder error: $errors", errors.isEmpty())
                assertTrue("The same take keeps recording", capture.isRunning)
                assertNotSame("Resume uses a fresh recorder", oldRecorder, recorder(capture))
                if (cycle < 7) {
                    waiting = ReadGate()
                    gate.set(waiting)
                }
            }
            val pcm = capture.stopPcm()
            assertFalse(capture.isRunning)
            assertTrue("All microphone transitions completed", !timedOut.get())
            assertTrue("No capture errors: $errors", errors.isEmpty())
            val accepted = ShortArray(chunks.sumOf { it.size })
            var offset = 0
            chunks.forEach { chunk ->
                chunk.copyInto(accepted, offset)
                offset += chunk.size
            }
            assertTrue("Audio was captured before and after pauses", accepted.isNotEmpty())
            assertArrayEquals("Pause and Resume preserve every accepted sample in order", accepted, pcm)
            assertEquals("Stop releases the recorder", null, recorder(capture))
        } finally {
            waiting.release.countDown()
            gate.getAndSet(null)?.release?.countDown()
            capture.stopPcm()
            instrumentation.runOnMainSync { activity.finish() }
            instrumentation.waitForIdleSync()
            waitUntil("The microphone test closes its foreground screen") {
                var destroyed = false
                instrumentation.runOnMainSync { destroyed = activity.isDestroyed }
                destroyed
            }
        }
    }

    private class ReadGate {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
    }

    private fun recorder(capture: AudioCapture): AudioRecord? {
        val lock = AudioCapture::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(capture)
        return synchronized(lock) {
            AudioCapture::class.java.getDeclaredField("recorder").apply { isAccessible = true }.get(capture) as AudioRecord?
        }
    }

    private fun waitUntil(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            SystemClock.sleep(10)
        }
        assertTrue(message, condition())
    }
}
