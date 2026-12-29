package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * M2-02: a partly-downloaded model is visible in the picker, so a paused
 * download is findable. Installed and never-started labels are unchanged.
 * R3-17: the partial label also carries the model's total size when the
 * catalog knows it; an unknown total (Moonshine) appends nothing.
 */
class PickerLabelPartialR2Test {
    private val parakeet = ModelCatalog.spec(ModelCatalog.RECOMMENDED_MODEL_ID)!!
    private val moonshine = ModelCatalog.spec("moonshine-tiny-en-int8")!!

    @Test fun noPartialKeepsTodaysLabels() {
        assertEquals(
            "NVIDIA Parakeet TDT 0.6B v2 int8 (recommended) — 483 MB download (not installed)",
            ModelCatalog.pickerLabel(parakeet, installed = false, partialBytes = 0),
        )
        assertEquals("Moonshine Tiny (not installed)",
            ModelCatalog.pickerLabel(moonshine, installed = false, partialBytes = 0))
    }

    @Test fun partialShowsResumeKeepsWithRoundedUpMegabytes() {
        // 1.5 MB on disk reads as 2 MB: the catalog's round-up rule.
        // Moonshine's total is unknown, so no total is appended.
        assertEquals(
            "Moonshine Tiny — partly downloaded (resume keeps 2 MB)",
            ModelCatalog.pickerLabel(moonshine, installed = false, partialBytes = 1_500_000),
        )
        // A single kept byte still rounds up to 1 MB, never 0 — and a
        // known total (Parakeet: 483 MB) rides along (R3-17).
        assertEquals(
            "NVIDIA Parakeet TDT 0.6B v2 int8 (recommended) — partly downloaded (resume keeps 1 MB of 483 MB)",
            ModelCatalog.pickerLabel(parakeet, installed = false, partialBytes = 1),
        )
        assertEquals(
            "Moonshine Tiny — partly downloaded (resume keeps 483 MB)",
            ModelCatalog.pickerLabel(moonshine, installed = false, partialBytes = 482_468_385),
        )
    }

    @Test fun partialWithKnownTotalShowsKeptOfTotal() {
        // R3-17: kept-of-total for another known-size model too
        // (Whisper Tiny.en: 118,071,777 bytes → 119 MB total).
        val whisperTiny = ModelCatalog.spec("whisper-tiny.en")!!
        assertEquals(
            "Whisper Tiny.en — partly downloaded (resume keeps 2 MB of 119 MB)",
            ModelCatalog.pickerLabel(whisperTiny, installed = false, partialBytes = 1_500_000),
        )
        assertEquals(
            "NVIDIA Parakeet TDT 0.6B v2 int8 (recommended) — partly downloaded (resume keeps 200 MB of 483 MB)",
            ModelCatalog.pickerLabel(parakeet, installed = false, partialBytes = 200_000_000),
        )
    }

    @Test fun installedRowIgnoresAnyPartial() {
        assertEquals(parakeet.displayName,
            ModelCatalog.pickerLabel(parakeet, installed = true, partialBytes = 12_345_678))
    }
}
