package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Licence labels are verified per model against the authoritative upstream
 * source (see THIRD_PARTY_NOTICES.md). ModelSpec.license has no default, so
 * a catalog entry cannot compile without one; these tests pin the verified
 * values so a label cannot drift silently.
 */
class ModelCatalogLicenseTest {

    @Test fun everyCatalogModelCarriesAnExplicitLicense() {
        assertTrue(ModelCatalog.models.isNotEmpty())
        for (spec in ModelCatalog.models) {
            assertTrue("blank license for ${spec.id}", spec.license.isNotBlank())
        }
    }

    @Test fun catalogLicensesMatchTheVerifiedUpstreamTerms() {
        val byId = ModelCatalog.models.associate { it.id to it.license }
        assertEquals(
            mapOf(
                // NVIDIA NeMo model card (Hugging Face): CC-BY-4.0.
                "nemo-parakeet-tdt-0.6b-v2-int8" to "CC-BY-4.0",
                // Moonshine LICENSE: English-language models are MIT.
                "moonshine-tiny-en-int8" to "MIT",
                // OpenAI's HF cards for the .en models declare Apache-2.0
                // (the whisper repo LICENSE is MIT; the more restrictive
                // label is recorded — see THIRD_PARTY_NOTICES.md).
                "whisper-tiny.en" to "Apache-2.0",
                "whisper-base.en" to "Apache-2.0",
                // OpenAI's HF card for whisper-base (multilingual) likewise
                // declares Apache-2.0; same note as the .en models.
                "whisper-base" to "Apache-2.0",
            ),
            byId,
        )
    }

    @Test fun diarizationModelLicensesMatchTheVerifiedUpstreamTerms() {
        // pyannote/segmentation-3.0 model card: MIT.
        assertEquals("MIT", DiarizationModels.SEGMENTATION_LICENSE)
        // NVIDIA NGC model card: NeMo Toolkit licence (Apache-2.0).
        assertEquals("Apache-2.0", DiarizationModels.EMBEDDING_LICENSE)
    }
}
