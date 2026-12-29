package com.flowdictation.android

import android.content.Context
import java.io.File

/** Imported models stay in app-private storage; bundled assets always remain available. */
class ModelImportRepository(private val context: Context) {
    val root: File get() = File(context.filesDir, "speech-models")
    fun directory(id: String): File {
        require(ModelCatalog.spec(id) != null)
        return File(root, id)
    }
    fun isBundled(spec: ModelSpec): Boolean = runCatching {
        ModelImportFiles.resolve(spec, context.assets.list(ModelCatalog.assetDir(spec.id))?.toList().orEmpty()) { it } != null
    }.getOrDefault(false)
    fun isAvailable(spec: ModelSpec): Boolean = isBundled(spec) || runCatching {
        val directory = directory(spec.id)
        ModelImportFiles.resolve(spec, directory.list()?.toList().orEmpty()) { File(directory, it).path } != null
    }.getOrDefault(false)

    /** True when a downloaded copy of [spec] sits in app storage (bundled assets never count). */
    fun hasDownloaded(spec: ModelSpec): Boolean = directory(spec.id).isDirectory

    /** Ids of every catalog model with a downloaded copy present. */
    fun downloadedIds(): Set<String> =
        ModelCatalog.models.filter { hasDownloaded(it) }.map { it.id }.toSet()

    /** Bytes held by the downloaded copy of [spec]; 0 when there is none. */
    fun downloadedBytes(spec: ModelSpec): Long =
        directory(spec.id).walkTopDown().filter { it.isFile }.sumOf { it.length() }

    /**
     * Deletes the downloaded copy of [spec] and returns true when one was
     * removed. Bundled assets are untouched, so a bundled model stays
     * available afterwards.
     */
    fun deleteDownloaded(spec: ModelSpec): Boolean {
        val directory = directory(spec.id)
        if (!directory.isDirectory) return false
        return directory.deleteRecursively() && !directory.exists()
    }
}
