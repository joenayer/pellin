package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R13 regression: a streamed WAV whose header still carries the
 * placeholder data size 0 (the writer never patched it — the shape a
 * recorder killed mid-take leaves, and the shape [WavPcmReader]
 * explicitly recovers via [WavFile.effectiveDataBytes]) was refused by
 * the import decision, which clamped with a plain min() and so counted
 * the claimed 0 instead of the bytes actually present.
 */
class NoteFileImportR13Test {
    @Test fun placeholderZeroSizeHeaderWithRealAudioIsAccepted() {
        val header = WavFile.header(0)
        val fileLength = WavFile.HEADER_BYTES + 32_000L // 1 s of 16 kHz PCM16
        val decision = NoteFileImport.decide(header, fileLength, "Streamed.wav")
        assertTrue(decision is NoteFileImport.Decision.Accept)
        assertEquals(1000L, (decision as NoteFileImport.Decision.Accept).durationMs)
        assertEquals("Streamed", decision.title)
    }

    @Test fun placeholderZeroSizeHeaderWithNoAudioIsStillRefused() {
        val header = WavFile.header(0)
        val decision = NoteFileImport.decide(header, WavFile.HEADER_BYTES.toLong(), "Empty.wav")
        assertEquals(NoteFileImport.Decision.Refuse, decision)
    }
}
