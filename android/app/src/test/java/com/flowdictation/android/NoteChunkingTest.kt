package com.flowdictation.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Day 13 #1 pins: Whisper note decode geometry (no stream over the
 * ~30 s window), the note language pin, and the chunk-join contract.
 * All decodes are synthetic — geometry and language behaviour are
 * properties of the chunking layer, not of any recognizer.
 */
class NoteChunkingTest {

    private val sr = WavFile.SAMPLE_RATE

    /** A decoder that records every stream it is handed. */
    private class Recorder(
        private val behaviour: (index: Int, stream: FloatArray) -> NoteChunkTranscription.Decoded,
    ) {
        val streams = ArrayList<FloatArray>()
        val decode: (FloatArray) -> NoteChunkTranscription.Decoded = { stream ->
            val index = streams.size
            streams.add(stream)
            behaviour(index, stream)
        }
    }

    private fun silent(seconds: Int) = FloatArray(seconds * sr)

    // ---- geometry -----------------------------------------------------

    @Test fun whisperCapIsTwentyFiveSeconds() {
        assertEquals(25 * sr, NoteChunking.WHISPER_MAX_STREAM_SAMPLES)
        assertEquals(25 * sr, NoteChunking.maxStreamSamples(ModelKind.WHISPER))
    }

    @Test fun otherFamiliesKeepTodaysSixtySecondUnits() {
        assertEquals(NoteTranscription.CHUNK_SAMPLES, NoteChunking.maxStreamSamples(ModelKind.PARAKEET))
        assertEquals(NoteTranscription.CHUNK_SAMPLES, NoteChunking.maxStreamSamples(ModelKind.MOONSHINE))
        assertEquals(NoteTranscription.CHUNK_SAMPLES, NoteChunking.maxStreamSamples(null))
        assertEquals(60 * sr, NoteTranscription.CHUNK_SAMPLES)
    }

    @Test fun noWhisperStreamExceedsTheCapAcrossAMultiChunkNote() {
        val rec = Recorder { _, _ -> NoteChunkTranscription.Decoded("", null) }
        val run = NoteChunkTranscription(NoteChunking.maxStreamSamples(ModelKind.WHISPER), rec.decode)
        // A 180 s note as the worker reads it: three 60 s read chunks.
        repeat(3) { run.accept(silent(60)) }
        val result = run.finish()
        // 60 s at a 25 s cap = 25 + 25 + 10 -> 3 streams per read chunk.
        assertEquals(9, result.streamCount)
        assertEquals(9, rec.streams.size)
        assertTrue(rec.streams.all { it.size <= 25 * sr })
        assertEquals(25 * sr, result.maxStreamSeen)
    }

    @Test fun nonWhisperNoteDecodesInTheSameUnitsAsToday() {
        val rec = Recorder { _, _ -> NoteChunkTranscription.Decoded("", null) }
        val run = NoteChunkTranscription(NoteChunking.maxStreamSamples(ModelKind.PARAKEET), rec.decode)
        run.accept(silent(60))
        run.accept(silent(60))
        run.accept(silent(30))
        val result = run.finish()
        assertEquals(3, result.streamCount)
        assertEquals(listOf(60 * sr, 60 * sr, 30 * sr), rec.streams.map { it.size })
    }

    @Test fun splitTilesTheInputExactlyNoLossNoDuplication() {
        // Index-encoded samples: any lost or duplicated sample at a
        // boundary breaks the equality.
        val audio = FloatArray(61 * sr) { it.toFloat() }
        val slices = NoteChunking.split(audio, 25 * sr)
        assertEquals(listOf(25 * sr, 25 * sr, 11 * sr), slices.map { it.size })
        val joined = FloatArray(audio.size)
        var offset = 0
        for (slice in slices) {
            slice.copyInto(joined, offset)
            offset += slice.size
        }
        assertArrayEquals(audio, joined, 0f)
    }

    @Test fun splitWithinTheCapIsASingleSlice() {
        val audio = silent(10)
        val slices = NoteChunking.split(audio, 25 * sr)
        assertEquals(1, slices.size)
        assertEquals(10 * sr, slices[0].size)
    }

    // ---- language pin ---------------------------------------------------

    @Test fun languagePinsAfterTheFirstChunkAndNeverMoves() {
        val reports = listOf("es", "es", "cy", "")
        val rec = Recorder { index, _ ->
            NoteChunkTranscription.Decoded("chunk $index", reports[index])
        }
        // Small cap so four streams come from one small read chunk.
        val run = NoteChunkTranscription(100, rec.decode)
        run.accept(FloatArray(400))
        val result = run.finish()
        assertEquals(4, result.streamCount)
        assertEquals("es", result.pinnedLanguage)
        // Only the Welsh report mismatches; the blank report is ignored.
        assertEquals(listOf(2), result.languageMismatches)
    }

    @Test fun pinningDefersPastABlankFirstReport() {
        val reports = listOf(null, "", "es", "cy")
        val rec = Recorder { index, _ ->
            NoteChunkTranscription.Decoded("chunk $index", reports[index])
        }
        val run = NoteChunkTranscription(100, rec.decode)
        run.accept(FloatArray(400))
        val result = run.finish()
        assertEquals("es", result.pinnedLanguage)
        assertEquals(listOf(3), result.languageMismatches)
    }

    @Test fun noReportAtAllLeavesTheNoteUnpinned() {
        val rec = Recorder { _, _ -> NoteChunkTranscription.Decoded("text", null) }
        val run = NoteChunkTranscription(100, rec.decode)
        run.accept(FloatArray(250))
        val result = run.finish()
        assertEquals(null, result.pinnedLanguage)
        assertTrue(result.languageMismatches.isEmpty())
    }

    // ---- stitching ------------------------------------------------------

    @Test fun stitchedOutputUsesTheExistingJoinNormalization() {
        val texts = listOf("  Hello there. ", "", "   ", "General Kenobi.  ")
        val rec = Recorder { index, _ -> NoteChunkTranscription.Decoded(texts[index], null) }
        val run = NoteChunkTranscription(100, rec.decode)
        run.accept(FloatArray(400))
        val joined = NoteDocumentFormatter.joinChunks(run.finish().parts)
        assertEquals("Hello there. General Kenobi.", joined)
    }

    @Test fun aRepeatedPhraseAcrossAChunkBoundaryIsPreservedVerbatim() {
        // Hard chunks feed no overlap, so the join must neither invent
        // nor delete text: a sentence genuinely repeated across the
        // boundary (the speaker repeated themselves) survives whole.
        // Dedupe here would silently eat real words; the sample-tiling
        // test above is what proves no *audio* is ever duplicated.
        val texts = listOf("Hello world.", "Hello world.")
        val rec = Recorder { index, _ -> NoteChunkTranscription.Decoded(texts[index], null) }
        val run = NoteChunkTranscription(100, rec.decode)
        run.accept(FloatArray(200))
        val joined = NoteDocumentFormatter.joinChunks(run.finish().parts)
        assertEquals("Hello world. Hello world.", joined)
    }

    @Test fun everyWordOfEveryChunkSurvivesTheJoinInOrder() {
        val rec = Recorder { index, _ -> NoteChunkTranscription.Decoded("word$index", null) }
        val run = NoteChunkTranscription(100, rec.decode)
        run.accept(FloatArray(1000))
        val joined = NoteDocumentFormatter.joinChunks(run.finish().parts)
        assertEquals((0 until 10).joinToString(" ") { "word$it" }, joined)
    }
}
