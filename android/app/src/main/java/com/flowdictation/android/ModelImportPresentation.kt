package com.flowdictation.android

/**
 * Phase-true model rows (Round 15 Stream D: D3) and download-stall
 * honesty (D11).
 *
 * F-05: while [ModelImportJob] logged and posted "Unpacking the
 * model…", the model row could still read "partly downloaded (resume
 * keeps 119 MB of 119 MB)" for minutes — a user could read that as a
 * stalled download and tap resume/delete. The job's status string was
 * one source of truth and the row label (kept-partial size) another.
 *
 * This object is now the ONE state→label mapping: the job's status is
 * classified into a [Phase] by [phaseForStatus], and every row label
 * comes from [rowLabel]. Display logic here never rewrites the job or
 * any stored preference.
 */
object ModelImportPresentation {

    enum class Phase {
        /** No job has anything to say about this model. */
        IDLE,
        DOWNLOADING,
        /** A user-picked archive is being copied in (not a download). */
        READING,
        UNPACKING,
        CHECKING,
        /** Installed and usable. */
        READY,
        /** Downloading, but no bytes have arrived for [DownloadStallTracker.STALL_AFTER_MS] (D11). */
        STALLED,
        /** The job ended paused (cancelled); kept bytes resume later. */
        PAUSED,
        /** The job ended in failure; kept bytes are still on disk. */
        FAILED,
    }

    /**
     * The one mapping from the strings [ModelImportJob] posts to a
     * phase. Prefixes are matched against the job's actual status
     * strings ("Downloading X · 42%", "Unpacking model · 12%",
     * "Checking model compatibility…", the terminal "... installed." /
     * setup-ready / paused / failure sentences). Unknown strings map to
     * [Phase.IDLE] when the job is not running and [Phase.DOWNLOADING]
     * while it is — never to a phase the status does not name.
     */
    fun phaseForStatus(status: String, running: Boolean): Phase = when {
        status.startsWith("Unpacking") -> Phase.UNPACKING
        status.startsWith("Checking model compatibility") -> Phase.CHECKING
        status.startsWith("Reading model archive") -> Phase.READING
        status.startsWith("Downloading") -> Phase.DOWNLOADING
        status.startsWith("Preparing recommended speech setup") -> Phase.DOWNLOADING
        status.startsWith("Cancelling") -> Phase.DOWNLOADING
        !running && (status.contains(" installed.") || status.contains("setup is ready")) ->
            Phase.READY
        !running && status.contains("paused") -> Phase.PAUSED
        !running && status.startsWith("Could not finish setup") -> Phase.FAILED
        !running && status.startsWith("Finish or discard the recording") -> Phase.IDLE
        running -> Phase.DOWNLOADING
        else -> Phase.IDLE
    }

    /** A downloading phase with no fresh bytes for the stall window reads STALLED (D11). */
    fun effectivePhase(phase: Phase, stalled: Boolean): Phase =
        if (stalled && (phase == Phase.DOWNLOADING || phase == Phase.READING)) {
            Phase.STALLED
        } else {
            phase
        }

    /** The short phase label used in rows and the status line. */
    fun phaseLabel(phase: Phase, progressPercent: Int = -1): String = when (phase) {
        Phase.DOWNLOADING ->
            if (progressPercent in 0..100) "Downloading · $progressPercent%" else "Downloading"
        Phase.READING ->
            if (progressPercent in 0..100) "Reading the file · $progressPercent%" else "Reading the file"
        Phase.UNPACKING -> "Unpacking"
        Phase.CHECKING -> "Checking compatibility"
        Phase.READY -> "Ready"
        Phase.STALLED -> "Download stalled"
        Phase.PAUSED -> "Paused — download kept"
        Phase.FAILED -> "Could not finish — download kept"
        Phase.IDLE -> ""
    }

    /**
     * The model row's full label. While the job is working on THIS
     * model ([activePhase] is that model's phase), the phase outranks
     * the kept-partial wording — that precedence is the F-05 fix. When
     * no job concerns this model, the label falls back to the catalog's
     * picker label (installed / partly downloaded / not installed),
     * with one change: an installed model says so ("— Ready", D3's
     * terminal phase).
     */
    fun rowLabel(
        spec: ModelSpec,
        installed: Boolean,
        partialBytes: Long,
        activePhase: Phase = Phase.IDLE,
        progressPercent: Int = -1,
    ): String = when {
        activePhase == Phase.STALLED ->
            if (partialBytes > 0) {
                "${spec.displayName} — Download stalled · resume keeps " +
                    "${ModelCatalog.downloadSizeMb(partialBytes)} MB"
            } else {
                "${spec.displayName} — Download stalled · tap Download to resume"
            }
        activePhase != Phase.IDLE && activePhase != Phase.READY ->
            "${spec.displayName} — ${phaseLabel(activePhase, progressPercent)}"
        installed -> "${spec.displayName} — Ready"
        else -> ModelCatalog.pickerLabel(spec, installed, partialBytes)
    }
}

/**
 * D11's stall clock: a download is stalled when bytes have been
 * arriving (the job started and reported progress at least once) and
 * then no NEW byte has arrived for [STALL_AFTER_MS]. Pure and
 * clock-injected so a starving fake source can pin it in tests.
 *
 * The resume it backs is the job's existing one: the partial file is
 * never deleted on a stall, and re-running the download resumes from
 * the kept bytes via the Range path in ModelImportDownload — the
 * stalled state's resume action is that same download call, so
 * "resume" here can never quietly restart from zero.
 */
class DownloadStallTracker {
    private var started = false
    private var lastBytes = -1L
    private var lastByteAtMs = 0L

    /** Records one progress report; only a byte INCREASE moves the clock. */
    @Synchronized
    fun onProgress(bytes: Long, nowMs: Long) {
        if (!started) {
            started = true
            lastBytes = bytes
            lastByteAtMs = nowMs
            return
        }
        if (bytes > lastBytes) {
            lastBytes = bytes
            lastByteAtMs = nowMs
        }
    }

    /** The job ended (installed, paused or failed): no stall can be claimed. */
    @Synchronized
    fun reset() {
        started = false
        lastBytes = -1L
        lastByteAtMs = 0L
    }

    @Synchronized
    fun isStalled(nowMs: Long): Boolean =
        started && nowMs - lastByteAtMs >= STALL_AFTER_MS

    companion object {
        /** No bytes for this long renders the stalled state (D11). */
        const val STALL_AFTER_MS: Long = 30_000L
    }
}
