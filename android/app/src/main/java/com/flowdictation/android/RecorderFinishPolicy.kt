package com.flowdictation.android

/**
 * When the note recorder screen should finish itself (GAP-6).
 *
 * The screen is a window onto [NoteRecordingService]: it finishes when
 * the recording it is showing ends — Stop here, Stop in the
 * notification, or an error all converge on the session closing.
 *
 * A pending start is not an ended recording. [NoteRecordingService.start]
 * is `startForegroundService`, so [NoteRecordingSession.isRecording] only
 * turns true later, when the service reaches
 * [NoteRecordingSession.began]; meanwhile
 * [NoteRecordingSession.register] invokes the listener immediately and
 * synchronously. Treating that first callback — start requested, no
 * recording seen yet, no error — as "recording ended" made the screen
 * finish itself on a cold launch whenever the service lost the race.
 *
 * Pure, so the decision is JVM-tested without a device
 * (RecorderFinishPolicyTest); [NoteRecorderActivity] owns the state —
 * notably `sawRecording`, which only it can know — and asks here.
 */
object RecorderFinishPolicy {

    /**
     * True when the recorder screen should finish:
     * - an error was posted (the service failed to start, or failed
     *   mid-recording: `ended(error)` with no live recording), or
     * - a recording was seen and is no longer live (it ended).
     *
     * False while a recording is live, while a requested start is still
     * in flight (not yet seen, no error), and when no start was ever
     * requested (e.g. the microphone permission prompt is up).
     */
    fun shouldFinish(
        isRecording: Boolean,
        startRequested: Boolean,
        sawRecording: Boolean,
        hasError: Boolean,
    ): Boolean {
        if (isRecording) return false
        if (!startRequested) return false
        return hasError || sawRecording
    }
}
