package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * BUG-8: NoteRecorder.stop() used to join the capture thread for up to
 * 3 s without stopping the AudioRecord, then close the WAV under the
 * still-live thread. The stop ordering now lives in [NoteCaptureSession],
 * tested here with a fake device whose read() blocks until stop() is
 * called — the exact stall the old code hit.
 */
class NoteRecorderStopTest {

    /** A capture device whose read blocks until [stop] is called. */
    private class BlockingDevice : NoteCaptureDevice {
        @Volatile var stopped = false
        val readEntered = CountDownLatch(1)
        val stopCalls = AtomicInteger(0)
        val releaseCalls = AtomicInteger(0)

        override fun startRecording() {}

        override fun read(buffer: ShortArray): Int {
            readEntered.countDown()
            while (!stopped) Thread.sleep(5)
            return 0
        }

        override fun stop() {
            stopCalls.incrementAndGet()
            stopped = true
        }

        override fun release() {
            releaseCalls.incrementAndGet()
        }
    }

    @Test fun stopUnblocksABlockedReadAndClosesTheWriterOnceAfterTheThreadExits() {
        val device = BlockingDevice()
        val closeCount = AtomicInteger(0)
        var closedAfterThreadExit = false
        lateinit var session: NoteCaptureSession
        session = NoteCaptureSession(
            device = device,
            writePcm = { _, _ -> },
            closeWriter = {
                closeCount.incrementAndGet()
                closedAfterThreadExit = session.threadExited
            },
        )
        session.start()
        assertTrue(
            "capture thread never entered its blocking read",
            device.readEntered.await(2, TimeUnit.SECONDS),
        )

        val startedAt = System.nanoTime()
        session.stop()
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000

        // Prompt: nowhere near the old 3 s join timeout.
        assertTrue("stop() took ${elapsedMs}ms", elapsedMs < 2_000)
        assertTrue("the device was never stopped", device.stopCalls.get() >= 1)
        assertFalse(session.isThreadAlive)
        assertTrue(session.threadExited)
        // The writer closed exactly once, and only after the thread exited.
        assertEquals(1, closeCount.get())
        assertTrue(closedAfterThreadExit)

        // A second stop (service stop racing onDestroy) closes nothing again.
        session.stop()
        assertEquals(1, closeCount.get())
    }

    @Test fun samplesWrittenBeforeTheBlockAreWrittenBeforeTheWriterCloses() {
        val events = mutableListOf<String>()
        val device = object : NoteCaptureDevice {
            @Volatile var stopped = false
            var reads = 0
            override fun startRecording() {}
            override fun read(buffer: ShortArray): Int {
                if (reads++ == 0) {
                    buffer[0] = 100
                    buffer[1] = -100
                    return 2
                }
                while (!stopped) Thread.sleep(5)
                return 0
            }
            override fun stop() { stopped = true }
            override fun release() {}
        }
        val session = NoteCaptureSession(
            device = device,
            writePcm = { _, count -> synchronized(events) { events += "write:$count" } },
            closeWriter = { synchronized(events) { events += "close" } },
        )
        session.start()
        // Wait until the one real chunk has been written, then stop.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            if (synchronized(events) { events.isNotEmpty() }) break
            Thread.sleep(5)
        }
        session.stop()
        assertEquals(listOf("write:2", "close"), synchronized(events) { events.toList() })
    }
}
