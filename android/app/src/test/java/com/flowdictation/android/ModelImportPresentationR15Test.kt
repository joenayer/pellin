package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D3 + D11 (Round 15, Stream D): the ONE state→label mapping for model
 * rows, and the download stall clock backed by a starving fake source.
 */
class ModelImportPresentationR15Test {

    private fun phase(status: String, running: Boolean) =
        ModelImportPresentation.phaseForStatus(status, running)

    // ---- D3: status string → phase ----

    @Test fun jobStatusStringsMapToTheirTruePhases() {
        assertEquals(
            ModelImportPresentation.Phase.DOWNLOADING,
            phase("Downloading NVIDIA Parakeet TDT 0.6B v2 int8 (recommended) · 42%", true),
        )
        assertEquals(
            ModelImportPresentation.Phase.UNPACKING,
            phase("Unpacking the model…", true),
        )
        assertEquals(
            ModelImportPresentation.Phase.UNPACKING,
            phase("Unpacking model · 12%", true),
        )
        assertEquals(
            ModelImportPresentation.Phase.CHECKING,
            phase("Checking model compatibility…", true),
        )
        assertEquals(
            ModelImportPresentation.Phase.READING,
            phase("Reading model archive · 55%", true),
        )
        assertEquals(
            ModelImportPresentation.Phase.READY,
            phase("Parakeet installed. Select it above to use it.", false),
        )
        assertEquals(
            ModelImportPresentation.Phase.READY,
            phase("Recommended speech setup is ready. Parakeet is selected for dictation.", false),
        )
        assertEquals(
            ModelImportPresentation.Phase.PAUSED,
            phase("Setup paused. Your download is kept and can resume when you return.", false),
        )
        assertEquals(
            ModelImportPresentation.Phase.FAILED,
            phase("Could not finish setup: boom. Completed files are kept — tap Download to try again.", false),
        )
        assertEquals(ModelImportPresentation.Phase.IDLE, phase("", false))
    }

    @Test fun f05RegressionUnpackingOutranksPartlyDownloaded() {
        // F-05: the row read "partly downloaded (resume keeps 119 MB of
        // 119 MB)" while the job was unpacking. With the job's phase for
        // THIS model known, the row must name the phase instead.
        val spec = ModelCatalog.recommended()
        val label = ModelImportPresentation.rowLabel(
            spec,
            installed = false,
            partialBytes = spec.archiveSizeBytes,
            activePhase = ModelImportPresentation.Phase.UNPACKING,
        )
        assertEquals("${spec.displayName} — Unpacking", label)
        assertFalse(label.contains("partly downloaded"))
    }

    @Test fun rowLabelsRenderEachPhase() {
        val spec = ModelCatalog.recommended()
        fun row(phase: ModelImportPresentation.Phase, pct: Int = -1, partial: Long = 0L) =
            ModelImportPresentation.rowLabel(spec, installed = false, partialBytes = partial, activePhase = phase, progressPercent = pct)
        assertEquals("${spec.displayName} — Downloading · 42%", row(ModelImportPresentation.Phase.DOWNLOADING, 42))
        assertEquals("${spec.displayName} — Downloading", row(ModelImportPresentation.Phase.DOWNLOADING))
        assertEquals("${spec.displayName} — Unpacking", row(ModelImportPresentation.Phase.UNPACKING))
        assertEquals("${spec.displayName} — Checking compatibility", row(ModelImportPresentation.Phase.CHECKING))
        assertEquals("${spec.displayName} — Reading the file · 55%", row(ModelImportPresentation.Phase.READING, 55))
    }

    @Test fun installedRowSaysReadyAndUntouchedRowsKeepTheCatalogLabel() {
        val spec = ModelCatalog.recommended()
        assertEquals(
            "${spec.displayName} — Ready",
            ModelImportPresentation.rowLabel(spec, installed = true, partialBytes = 0L),
        )
        // No active job: the exact catalog wording survives (incl. the
        // partly-downloaded resume promise when no job is running).
        assertEquals(
            ModelCatalog.pickerLabel(spec, installed = false, partialBytes = 1_500_000L),
            ModelImportPresentation.rowLabel(spec, installed = false, partialBytes = 1_500_000L),
        )
        assertEquals(
            ModelCatalog.pickerLabel(spec, installed = false, partialBytes = 0L),
            ModelImportPresentation.rowLabel(spec, installed = false, partialBytes = 0L),
        )
    }

    // ---- D11: stall honesty ----

    /** A fake byte source: delivers [schedule] chunks at their times, then starves. */
    private class FakeSource(private val schedule: List<Pair<Long, Long>>) {
        fun runUntil(tracker: DownloadStallTracker, untilMs: Long) {
            schedule.filter { it.first <= untilMs }.forEach { (atMs, totalBytes) ->
                tracker.onProgress(totalBytes, atMs)
            }
        }
    }

    @Test fun starvingSourceRendersStalledAtThirtySeconds() {
        val tracker = DownloadStallTracker()
        val source = FakeSource(listOf(0L to 0L, 5_000L to 40_000_000L, 10_000L to 80_000_000L))
        source.runUntil(tracker, 10_000L)
        assertFalse(tracker.isStalled(39_999L))
        assertTrue(tracker.isStalled(40_000L))
        val stalledPhase = ModelImportPresentation.effectivePhase(
            ModelImportPresentation.Phase.DOWNLOADING, tracker.isStalled(40_000L),
        )
        assertEquals(ModelImportPresentation.Phase.STALLED, stalledPhase)
        assertEquals("Download stalled", ModelImportPresentation.phaseLabel(stalledPhase))
    }

    @Test fun steadyBytesNeverStallAndRepeatedCountsDoNotFeedTheClock() {
        val tracker = DownloadStallTracker()
        // Same byte count re-reported (throttled progress posts) is not progress.
        tracker.onProgress(1_000L, 0L)
        tracker.onProgress(1_000L, 20_000L)
        assertTrue(tracker.isStalled(31_000L))
        // A real increase restarts the window.
        tracker.onProgress(2_000L, 31_000L)
        assertFalse(tracker.isStalled(60_999L))
        assertTrue(tracker.isStalled(61_000L))
        // After the job ends, no stall can be claimed.
        tracker.reset()
        assertFalse(tracker.isStalled(1_000_000L))
    }

    @Test fun stallOnlyAppliesToTransferPhases() {
        assertEquals(
            ModelImportPresentation.Phase.UNPACKING,
            ModelImportPresentation.effectivePhase(ModelImportPresentation.Phase.UNPACKING, stalled = true),
        )
        assertEquals(
            ModelImportPresentation.Phase.CHECKING,
            ModelImportPresentation.effectivePhase(ModelImportPresentation.Phase.CHECKING, stalled = true),
        )
        assertEquals(
            ModelImportPresentation.Phase.STALLED,
            ModelImportPresentation.effectivePhase(ModelImportPresentation.Phase.READING, stalled = true),
        )
    }

    @Test fun stalledRowNamesTheKeptBytesItWillResumeFrom() {
        val spec = ModelCatalog.recommended()
        val label = ModelImportPresentation.rowLabel(
            spec, installed = false, partialBytes = 119_000_000L,
            activePhase = ModelImportPresentation.Phase.STALLED,
        )
        assertTrue(label.contains("Download stalled"))
        assertTrue(label.contains("resume keeps 119 MB"))
        val emptyLabel = ModelImportPresentation.rowLabel(
            spec, installed = false, partialBytes = 0L,
            activePhase = ModelImportPresentation.Phase.STALLED,
        )
        assertTrue(emptyLabel.contains("Download stalled"))
        assertFalse(emptyLabel.contains("keeps 0 MB"))
    }
}
