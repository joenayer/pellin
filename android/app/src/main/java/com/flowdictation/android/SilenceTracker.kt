package com.flowdictation.android

/**
 * The silence auto-stop clock for one dictation take: fed one verdict per
 * captured frame, it fires once when continuous non-speech has lasted the
 * whole window (see [Prefs.autoStopSilenceSeconds]).
 *
 * It arms only after the take's first speech frame. A take that starts
 * and hears nothing — the person is still getting ready — never ends
 * itself, however long the quiet lasts.
 *
 * Pausing needs the caller's help: while a take is paused the microphone
 * is closed and no frames are fed, so the tracker cannot fire then; but
 * the frame clock keeps running, so on resume the caller restarts the
 * run with [restartSilence] and the pause itself never counts as quiet.
 *
 * This ends the whole take. Phrase splitting (see [OpenPhraseSplitter])
 * is separate: it only cuts phrases inside a take. Pure and clock-fed, so
 * it is JVM-tested without a device. Methods are synchronized: frames
 * arrive on the capture thread, restarts on the main thread.
 */
class SilenceTracker(private val windowMs: Long) {

    init {
        require(windowMs > 0) { "Silence window must be positive." }
    }

    private var armed = false
    private var fired = false
    private var silenceStartMs: Long? = null

    /** Starts a fresh take: disarmed, unfired, no run in progress. */
    @Synchronized
    fun reset(nowMs: Long) {
        armed = false
        fired = false
        silenceStartMs = null
    }

    /**
     * Restarts the current silence run (a take resuming from pause)
     * without disarming or un-firing: the next non-speech frame starts a
     * new run from its own timestamp.
     */
    @Synchronized
    fun restartSilence(nowMs: Long) {
        silenceStartMs = null
    }

    /**
     * Feeds one frame. Returns true exactly once: on the first frame at
     * which the continuous non-speech run reaches [windowMs]. Speech
     * resets the run. After firing, every frame returns false until
     * [reset].
     */
    @Synchronized
    fun onFrame(isSpeech: Boolean, nowMs: Long): Boolean {
        if (fired) return false
        if (isSpeech) {
            armed = true
            silenceStartMs = null
            return false
        }
        if (!armed) return false
        val start = silenceStartMs
        if (start == null) {
            silenceStartMs = nowMs
            return false
        }
        if (nowMs - start >= windowMs) {
            fired = true
            return true
        }
        return false
    }

    companion object {
        /** The pause the Settings row offers by default, in seconds. */
        const val DEFAULT_SECONDS = 15

        /** The pauses the Settings row offers, in seconds. */
        val OPTIONS_SECONDS: List<Int> = listOf(5, 10, 15, 20, 30)
    }
}
