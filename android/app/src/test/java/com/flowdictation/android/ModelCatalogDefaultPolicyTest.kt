package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D-M5 (Round 15): the engine-default pin. The Day-10 bench says
 * Parakeet v2 beats v3 on every live path, and the default was to be
 * v2 — re-verification of the 2.3.24 base found Android already
 * satisfied it on every path (see Stream F REPORT.md):
 *  - Prefs.modelId defaults to ModelCatalog.DEFAULT_MODEL_ID,
 *  - ModelImportJob.downloadRecommended downloads recommended(),
 *  - post-setup selection is ModelSetupPolicy.selectedAfterSetup(...,
 *    RECOMMENDED_MODEL_ID),
 *  - the picker renders the catalog in order with v2 first and its
 *    "(recommended)" label, pre-checking prefs.modelId,
 *  - and the Android catalog contains no Parakeet v3 entry at all.
 *
 * This test pins that state so any future drift — a changed constant,
 * a re-pointed setup selection, a v3 entry quietly taking the head of
 * the catalog — fails loudly instead of silently changing which engine
 * a fresh install dictates with.
 */
class ModelCatalogDefaultPolicyTest {

    private val v2 = "nemo-parakeet-tdt-0.6b-v2-int8"

    @Test fun defaultAndRecommendedAreTheV2Id() {
        assertEquals(v2, ModelCatalog.RECOMMENDED_MODEL_ID)
        assertEquals(v2, ModelCatalog.DEFAULT_MODEL_ID)
        assertEquals(ModelCatalog.RECOMMENDED_MODEL_ID, ModelCatalog.DEFAULT_MODEL_ID)
    }

    @Test fun recommendedResolvesToV2AndHeadsTheCatalog() {
        val recommended = ModelCatalog.recommended()
        assertEquals(v2, recommended.id)
        assertEquals(ModelKind.PARAKEET, recommended.kind)
        // Catalog order is picker order and the first-available fallback
        // order (MainActivity / ModelSettingsActivity): the head of the
        // catalog must be the recommended model.
        assertEquals(v2, ModelCatalog.models.first().id)
    }

    @Test fun v2CarriesTheOnlyRecommendedLabel() {
        assertTrue(ModelCatalog.recommended().displayName.contains("(recommended)"))
        val others = ModelCatalog.models.filter { it.id != v2 }
        assertTrue(others.none { it.displayName.contains("(recommended)") })
    }

    @Test fun noParakeetV3EntryExistsInTheCatalog() {
        assertTrue(ModelCatalog.models.none { it.id.contains("v3") })
        assertEquals(
            listOf(v2),
            ModelCatalog.models.filter { it.kind == ModelKind.PARAKEET }.map { it.id },
        )
        assertNull(ModelCatalog.spec("nemo-parakeet-tdt-0.6b-v3-int8"))
    }

    @Test fun postSetupSelectionFallsBackToTheRecommendedV2() {
        // The exact call ModelImportJob makes after setup completes: an
        // unavailable stored selection resolves to RECOMMENDED (v2)…
        assertEquals(
            v2,
            ModelSetupPolicy.selectedAfterSetup(
                "moonshine-tiny-en-int8",
                setOf(v2),
                ModelCatalog.RECOMMENDED_MODEL_ID,
            ),
        )
        // …while a user's available working model is kept, not overridden.
        assertEquals(
            "whisper-tiny.en",
            ModelSetupPolicy.selectedAfterSetup(
                "whisper-tiny.en",
                setOf("whisper-tiny.en", v2),
                ModelCatalog.RECOMMENDED_MODEL_ID,
            ),
        )
        assertFalse(ModelCatalog.models.isEmpty())
    }
}
