package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelDeletionPolicyTest {
    @Test fun onlyDownloadedCopiesAreOffered() {
        val deletable = ModelDeletionPolicy.deletable(
            ModelCatalog.models, setOf("whisper-tiny.en"), jobRunning = false)
        assertEquals(listOf("whisper-tiny.en"), deletable.map { it.id })
    }

    @Test fun nothingIsOfferedWhileAJobRuns() {
        assertTrue(ModelDeletionPolicy.deletable(
            ModelCatalog.models, setOf("whisper-tiny.en"), jobRunning = true).isEmpty())
    }

    @Test fun nothingIsOfferedWhenNothingIsDownloaded() {
        assertTrue(ModelDeletionPolicy.deletable(
            ModelCatalog.models, emptySet(), jobRunning = false).isEmpty())
    }

    @Test fun catalogOrderIsKept() {
        val all = ModelCatalog.models.map { it.id }.toSet()
        val deletable = ModelDeletionPolicy.deletable(ModelCatalog.models, all, jobRunning = false)
        assertEquals(ModelCatalog.models.map { it.id }, deletable.map { it.id })
    }
}
