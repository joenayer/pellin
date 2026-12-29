package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the shipped Whisper Base (multilingual) catalog entry against the
 * values verified from the official sherpa-onnx archive
 * (sherpa-onnx-whisper-base.tar.bz2) when the model landed, so the entry
 * cannot drift — size, hash, licence, or language set — without a test
 * saying so. Also pins which archive members an import of that archive
 * selects: the int8 encoder/decoder and the tokens file, never the fp32
 * weights that share the tarball.
 */
class ModelCatalogWhisperBaseTest {

    private val base: ModelSpec = ModelCatalog.spec("whisper-base")!!

    @Test fun whisperBaseEntryMatchesTheVerifiedArchive() {
        assertEquals("whisper-base", base.id)
        assertEquals("Whisper Base (multilingual)", base.displayName)
        assertEquals(ModelKind.WHISPER, base.kind)
        assertEquals(161, base.approxSizeMb)
        assertEquals(207_557_382L, base.archiveSizeBytes)
        assertEquals(750, base.installationSpaceMb)
        assertEquals(
            "911b2083efd7c0dca2ac3b358b75222660dc09fb716d64fbfc417ba6c99ff3de",
            base.archiveSha256,
        )
        assertEquals("Apache-2.0", base.license)
    }

    @Test fun whisperBaseDeclaresTheFullWhisperLanguageSet() {
        // OpenAI whisper tokenizer order: English first, Cantonese last.
        assertEquals(100, base.languages.size)
        assertEquals("en", base.languages.first())
        assertEquals("yue", base.languages.last())
        assertTrue(base.languages.containsAll(listOf("de", "es", "ja")))
        assertEquals("100 languages", ModelCatalog.languageLabel(base))
    }

    @Test fun whisperBaseImportSelectsInt8EncoderDecoderAndTokens() {
        // The archive's real member list: int8 and fp32 weights side by
        // side, the tokens file, and the bundled test wavs.
        val members = listOf(
            "base-encoder.int8.onnx",
            "base-decoder.int8.onnx",
            "base-encoder.onnx",
            "base-decoder.onnx",
            "base-tokens.txt",
            "test_wavs/0.wav",
            "test_wavs/1.wav",
            "test_wavs/8k.wav",
        )
        val files = ModelImportFiles.resolve(base, members) { it }
        assertNotNull(files)
        files!!
        assertEquals("base-encoder.int8.onnx", files.encoder)
        assertEquals("base-decoder.int8.onnx", files.decoder)
        assertEquals("base-tokens.txt", files.tokens)
        assertEquals(
            listOf("base-encoder.int8.onnx", "base-decoder.int8.onnx", "base-tokens.txt"),
            files.paths(),
        )
    }
}
