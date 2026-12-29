package com.flowdictation.android

import android.content.Context
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/**
 * On-device storage for the enrolled "Only my voice" profile (see
 * [VoiceVerifier]).
 *
 * Privacy rules, all enforced here:
 * - Only the embedding is stored — never enrollment audio. [save] takes a
 *   [VoiceProfile]; there is deliberately no API that writes raw samples.
 * - The file lives in [Context.getNoBackupFilesDir], which Android excludes
 *   from cloud backup and device transfer (the app also sets
 *   `allowBackup="false"` app-wide; this is defence in depth for a
 *   voiceprint).
 * - Nothing here uploads, exports or logs the embedding.
 * - [delete] is a plain file delete; Settings exposes it as "Delete voice
 *   profile" whenever a profile exists.
 *
 * File format (little versioned header, then big-endian floats via
 * [DataOutputStream]): magic "WVP1", verifier id (UTF), sample rate (int),
 * created-at millis (long), dimension (int), then the embedding floats.
 * A file that fails any check on load is treated as "no profile", which the
 * gate ([VoiceGate]) answers by transcribing — a corrupt profile can never
 * block dictation.
 */
class VoiceProfileStore(context: Context) {
    private val appContext: Context = context.applicationContext
    private val file: File
        get() = File(File(appContext.noBackupFilesDir, DIRECTORY), FILE_NAME)

    /** A stored profile, or null when none exists or it cannot be read. */
    fun load(): VoiceProfile? {
        val target = file
        if (!target.isFile) return null
        return runCatching {
            target.inputStream().buffered().use { raw ->
                val input = DataInputStream(raw)
                check(input.readInt() == MAGIC) { "Not a voice profile file" }
                val verifierId = input.readUTF()
                val sampleRate = input.readInt()
                val createdAtMs = input.readLong()
                val dimension = input.readInt()
                require(dimension in 1..MAX_DIMENSION) { "Implausible embedding size" }
                val embedding = FloatArray(dimension) { input.readFloat() }
                require(embedding.all { it.isFinite() }) { "Corrupt embedding" }
                VoiceProfile(embedding, verifierId, sampleRate, createdAtMs)
            }
        }.getOrNull()
    }

    fun hasProfile(): Boolean = file.isFile && load() != null

    /** Stores [profile], replacing any previous one. Returns false on I/O failure. */
    fun save(profile: VoiceProfile): Boolean {
        if (profile.embedding.isEmpty() || profile.embedding.size > MAX_DIMENSION) return false
        if (!profile.embedding.all { it.isFinite() }) return false
        return runCatching {
            val target = file
            target.parentFile?.mkdirs()
            // Write beside the target, then rename over it, so a crash mid-write
            // leaves either the old profile or none — never a torn file.
            val staging = File(target.parentFile, "$FILE_NAME.tmp")
            staging.outputStream().buffered().use { raw ->
                val output = DataOutputStream(raw)
                output.writeInt(MAGIC)
                output.writeUTF(profile.verifierId)
                output.writeInt(profile.sampleRate)
                output.writeLong(profile.createdAtMs)
                output.writeInt(profile.embedding.size)
                profile.embedding.forEach { output.writeFloat(it) }
                output.flush()
            }
            if (target.exists() && !target.delete()) return false
            staging.renameTo(target)
        }.getOrDefault(false)
    }

    /** Deletes the stored profile, if any. Returns true when none remains. */
    fun delete(): Boolean {
        val target = file
        return runCatching {
            if (target.exists()) target.delete() else true
            !target.exists()
        }.getOrDefault(false)
    }

    companion object {
        private const val DIRECTORY = "voice-profile"
        private const val FILE_NAME = "voice-profile.bin"

        /** "WVP1" — Wren voice profile, format version 1. */
        private const val MAGIC: Int = 0x57565031

        /** Speaker embeddings are a few hundred floats; 4096 is generous headroom. */
        private const val MAX_DIMENSION: Int = 4096
    }
}
