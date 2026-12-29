package com.flowdictation.android

/**
 * Round 15 (H3) — meeting-progress honesty, in the same pattern as
 * Stream D's ModelImportPresentation (D3/D11): [MeetingSpeakerJob]
 * posts free-form status strings, and this object is the ONE
 * string→phase mapping over them, so the progress face names its
 * phase the same way everywhere and a job that stops reporting
 * progress says so instead of sitting on a hopeful sentence forever.
 *
 * The phases (BLUEPRINT H3): Preparing · Transcribing · Naming
 * speakers · Done — plus FAILED for a terminal non-success and
 * STALLED when no progress lands within [STALL_AFTER_MS]. The job's
 * real order is prepare → read → name speakers (diarize) → transcribe
 * turns; the phase names describe the step the job is ON, never a
 * promised sequence.
 *
 * Stall window: the job's longest single steps are diarizing a whole
 * file and transcribing one speaker turn; both report in well under
 * two minutes on the notes the job accepts (≤30 min). Two minutes
 * without a new status is therefore reported as stalled — as a fact
 * about progress ("no progress for 2 minutes"), not a claim the job
 * is dead.
 */
object MeetingProgressPresentation {

    enum class Phase {
        PREPARING,
        TRANSCRIBING,
        NAMING_SPEAKERS,
        DONE,
        FAILED,
        STALLED,
    }

    /** No new progress for this long renders the stalled state. */
    const val STALL_AFTER_MS: Long = 120_000L

    private val TURN_PROGRESS = Regex("""Transcribing turn (\d+) of (\d+)""")

    /**
     * The one mapping from the strings [MeetingSpeakerJob] posts to a
     * phase. Running statuses classify by the step they name; a
     * non-running status is DONE only for the job's own success
     * summary, FAILED for every other terminal sentence (failures,
     * cancellations, refusals) — the sentence itself is what the user
     * reads ([displayText] passes terminal statuses through verbatim),
     * the phase only names the shape of the ending.
     */
    fun phaseForStatus(status: String, running: Boolean): Phase {
        if (!running) {
            return if (status.startsWith("Speaker labels ready")) Phase.DONE else Phase.FAILED
        }
        return when {
            status.startsWith("Finding who spoke when") -> Phase.NAMING_SPEAKERS
            status.startsWith("Transcribing turn") -> Phase.TRANSCRIBING
            // "Preparing speaker labels…", the model downloads, and
            // "Reading the recording…" are all before either named step.
            else -> Phase.PREPARING
        }
    }

    /** A working phase with no fresh progress for the stall window reads STALLED. */
    fun effectivePhase(phase: Phase, running: Boolean, stalled: Boolean): Phase =
        if (running && stalled && phase != Phase.DONE && phase != Phase.FAILED) {
            Phase.STALLED
        } else {
            phase
        }

    /** The short phase label, in the blueprint's phase vocabulary. */
    fun phaseLabel(phase: Phase): String = when (phase) {
        Phase.PREPARING -> "Preparing"
        Phase.TRANSCRIBING -> "Transcribing"
        Phase.NAMING_SPEAKERS -> "Naming speakers"
        Phase.DONE -> "Done"
        Phase.FAILED -> "Failed"
        Phase.STALLED -> "Stalled"
    }

    /** (current, total) parsed from a "Transcribing turn X of N…" status, else null. */
    fun turnProgress(status: String): Pair<Int, Int>? {
        val match = TURN_PROGRESS.find(status) ?: return null
        val current = match.groupValues[1].toIntOrNull() ?: return null
        val total = match.groupValues[2].toIntOrNull() ?: return null
        return if (total > 0 && current in 1..total) current to total else null
    }

    /** Completion percentage for a turn status, 0–100, else -1. */
    fun progressPercent(status: String): Int {
        val (current, total) = turnProgress(status) ?: return -1
        return current * 100 / total
    }

    /**
     * The line the progress face shows. While the job runs and
     * progress is landing, the job's own status already names the
     * step and its count, so it passes through. When stalled, the
     * stall leads and the job's last step is named as history, not as
     * a current claim. Terminal statuses pass through verbatim — the
     * success summary and the failure sentences are the job's own
     * words and are never rewritten here.
     */
    fun displayText(status: String, running: Boolean, stalled: Boolean): String {
        if (!running || status.isBlank()) return status
        val phase = effectivePhase(phaseForStatus(status, running = true), running = true, stalled = stalled)
        if (phase != Phase.STALLED) return status
        val lastStep = status.trimEnd('\u2026', '.', ' ')
        return "Stalled \u2014 no progress for 2 minutes. Last step: $lastStep."
    }
}

/**
 * H3's stall clock, the MeetingProgress twin of Stream D's
 * DownloadStallTracker: progress is a NEW status string from the job
 * (a repeated identical status is the listener re-rendering, not
 * progress). Pure and clock-injected so tests can pin it.
 */
class MeetingProgressTracker {
    private var started = false
    private var lastStatus: String? = null
    private var lastProgressAtMs = 0L

    /** Records one status report; only a CHANGED status moves the clock. */
    @Synchronized
    fun onStatus(status: String, running: Boolean, nowMs: Long) {
        if (!running) {
            reset()
            return
        }
        if (!started || status != lastStatus) {
            started = true
            lastStatus = status
            lastProgressAtMs = nowMs
        }
    }

    /** The job ended or a new run began: no stall can be claimed. */
    @Synchronized
    fun reset() {
        started = false
        lastStatus = null
        lastProgressAtMs = 0L
    }

    @Synchronized
    fun isStalled(nowMs: Long): Boolean =
        started && nowMs - lastProgressAtMs >= MeetingProgressPresentation.STALL_AFTER_MS
}
