package com.flowdictation.android

import android.content.Context
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.File
import java.security.MessageDigest

/**
 * Pinned downloads for the experimental meeting speaker labels
 * (segmentation + speaker embeddings), following the [SileroVadRepository]
 * pattern: official sherpa-onnx release files, SHA-256 pinned, verified on
 * every read, stored outside the APK. Total on disk ≈ 41.8 MB.
 *
 * - Segmentation: pyannote segmentation-3.0 int8 (MIT, CNRS), shipped by
 *   sherpa-onnx as a tarball; only model.int8.onnx is extracted, and the
 *   extracted file is hash-checked too.
 * - Embeddings: NeMo TitaNet-small (NVIDIA), a single .onnx (Apache-2.0:
 *   NVIDIA's NGC model card puts this model under the NeMo Toolkit
 *   licence, whose LICENSE text is Apache-2.0; see THIRD_PARTY_NOTICES.md).
 *
 * Nothing here is bundled or downloaded until the person turns the
 * experimental feature on and asks for speaker labels.
 */
class DiarizationModels(context: Context) {
    private val dir = File(context.filesDir, DIRECTORY)

    val segmentationFile: File get() = File(dir, SEGMENTATION_NAME)
    val embeddingFile: File get() = File(dir, EMBEDDING_NAME)
    val segmentationTarball: File get() = File(dir, SEGMENTATION_TARBALL_NAME)

    fun isSegmentationReady(): Boolean =
        segmentationFile.isFile && segmentationFile.length() == SEGMENTATION_SIZE &&
            sha256(segmentationFile) == SEGMENTATION_SHA256

    fun isEmbeddingReady(): Boolean =
        embeddingFile.isFile && embeddingFile.length() == EMBEDDING_SIZE &&
            sha256(embeddingFile) == EMBEDDING_SHA256

    fun isReady(): Boolean = isSegmentationReady() && isEmbeddingReady()

    /** Downloads and verifies whatever is missing. Blocking; call off-main. */
    fun downloadMissing(cancelled: () -> Boolean, progress: (String) -> Unit) {
        dir.mkdirs()
        val downloader = ModelImportDownload()
        if (!isEmbeddingReady()) {
            progress("Downloading speaker recognition model…")
            downloader.downloadPinned(
                EMBEDDING_URL, EMBEDDING_SHA256, embeddingFile,
                maxBytes = EMBEDDING_SIZE, expectedBytes = EMBEDDING_SIZE,
                cancelled = cancelled,
            ) { _, _ -> }
            check(isEmbeddingReady()) { "The speaker recognition model did not verify." }
        }
        if (!isSegmentationReady()) {
            progress("Downloading speaker segmentation model…")
            downloader.downloadPinned(
                SEGMENTATION_URL, SEGMENTATION_TARBALL_SHA256, segmentationTarball,
                maxBytes = SEGMENTATION_TARBALL_SIZE, expectedBytes = SEGMENTATION_TARBALL_SIZE,
                cancelled = cancelled,
            ) { _, _ -> }
            check(!cancelled()) { "Cancelled" }
            extractSegmentation()
            segmentationTarball.delete()
            check(isSegmentationReady()) { "The speaker segmentation model did not verify." }
        }
    }

    /** Pulls only model.int8.onnx out of the pinned tarball, beside it. */
    private fun extractSegmentation() {
        val wanted = "sherpa-onnx-pyannote-segmentation-3-0/model.int8.onnx"
        val staging = File(dir, SEGMENTATION_NAME + ".tmp")
        segmentationTarball.inputStream().buffered().use { raw ->
            TarArchiveInputStream(BZip2CompressorInputStream(raw)).use { tar ->
                var entry = tar.nextEntry
                var found = false
                while (entry != null) {
                    if (entry.name == wanted) {
                        staging.outputStream().buffered().use { out -> tar.copyTo(out) }
                        found = true
                        break
                    }
                    entry = tar.nextEntry
                }
                check(found) { "The segmentation archive did not contain the model." }
            }
        }
        if (segmentationFile.exists()) segmentationFile.delete()
        check(staging.renameTo(segmentationFile)) { "Could not save the segmentation model." }
    }

    companion object {
        private const val DIRECTORY = "diarization-models"

        const val SEGMENTATION_NAME = "pyannote-segmentation-3.0.int8.onnx"
        const val SEGMENTATION_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-segmentation-models/sherpa-onnx-pyannote-segmentation-3-0.tar.bz2"
        const val SEGMENTATION_TARBALL_NAME = "sherpa-onnx-pyannote-segmentation-3-0.tar.bz2"
        const val SEGMENTATION_TARBALL_SIZE = 6_958_444L
        const val SEGMENTATION_TARBALL_SHA256 = "24615ee884c897d9d2ba09bb4d30da6bb1b15e685065962db5b02e76e4996488"
        const val SEGMENTATION_SIZE = 1_540_506L
        const val SEGMENTATION_SHA256 = "d582f4b4c6b48205de7e0643c57df0df5615a3c176189be3fc461e9d18827b5d"

        /** Upstream licence labels, verified per model (THIRD_PARTY_NOTICES.md). */
        const val SEGMENTATION_LICENSE = "MIT"
        const val EMBEDDING_LICENSE = "Apache-2.0"

        const val EMBEDDING_NAME = "nemo_en_titanet_small.onnx"
        const val EMBEDDING_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/nemo_en_titanet_small.onnx"
        const val EMBEDDING_SIZE = 40_257_283L
        const val EMBEDDING_SHA256 = "ad4a1802485d8b34c722d2a9d04249662f2ece5d28a7a039063ca22f515a789e"

        private fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > 0) digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
