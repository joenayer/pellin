package com.flowdictation.android

/**
 * Which models the Delete control offers. Only a downloaded copy can be
 * deleted: bundled assets are part of the app and always remain. Nothing is
 * offered while a download or import job is running, so a directory is never
 * removed from under the job writing it.
 */
object ModelDeletionPolicy {
    fun deletable(models: List<ModelSpec>, downloadedIds: Set<String>, jobRunning: Boolean): List<ModelSpec> =
        if (jobRunning) emptyList() else models.filter { it.id in downloadedIds }
}
