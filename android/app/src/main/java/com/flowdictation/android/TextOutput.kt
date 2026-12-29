package com.flowdictation.android

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import java.util.UUID

/**
 * Clipboard and system-share output for transcripts. Automatic typing uses
 * [copy] as a fallback when the selected field cannot confirm an insertion.
 *
 * Copies are marked sensitive (hidden from clipboard previews on API 33+)
 * and auto-cleared after 60 s so dictated text does not linger.
 */
object TextOutput {
    private val main = Handler(Looper.getMainLooper())

    /** Copies [text] to the clipboard. Returns false when there is nothing to copy. */
    fun copy(context: Context, text: String): Boolean {
        if (text.isEmpty()) return false
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return false
        val clip = ClipData.newPlainText(Brand.NAME, text)
        val copyId = UUID.randomUUID().toString()
        clip.description.extras = PersistableBundle().apply {
            putString(COPY_ID, copyId)
            if (Build.VERSION.SDK_INT >= 33) putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
        try { cm.setPrimaryClip(clip) } catch (_: Exception) { return false }
        main.postDelayed({
            try {
                // Only clear when our clip is still current: never wipe a
                // newer copy the user made afterwards.
                // Compare our copy identity, without reading clipboard text.
                // Identical words copied again still get a full 60 seconds.
                if (cm.primaryClipDescription?.extras?.getString(COPY_ID) == copyId) {
                    cm.setPrimaryClip(ClipData.newPlainText("", ""))
                }
            } catch (_: Exception) {
            }
        }, CLEAR_AFTER_MS)
        return true
    }

    /**
     * One clipboard-paste delivery (Batch D, I-083), created by [write]:
     * the user's prior clip is snapshotted before the transcript replaces
     * it, and [scheduleRestore] puts that prior clip back
     * [ClipboardRestorePolicy.RESTORE_DELAY_MS] after a verified paste —
     * but only while the clipboard still holds exactly the clip this
     * delivery wrote (the copy-id guard [copy] already uses for its
     * 60-second clear). A newer copy the user made in the meantime is
     * never erased. The snapshot is held opaquely as a [ClipData], so a
     * non-text prior clip (image, files) restores exactly as it was; a
     * null snapshot means the clipboard was empty, and restoring clears
     * the delivery clip away.
     *
     * Deliberate copies ([copy]) never create one of these: they keep the
     * 60-second sensitive clear and gain no restore.
     */
    class PasteDeliveryClip internal constructor(
        private val clipboard: ClipboardManager,
        private val priorClip: ClipData?,
        private val copyId: String,
    ) {
        /** Arms the one-shot restore. Call only after a verified paste. */
        fun scheduleRestore() {
            main.postDelayed({
                try {
                    if (ClipboardRestorePolicy.shouldRestore(
                            clipboard.primaryClipDescription?.extras?.getString(COPY_ID), copyId)) {
                        clipboard.setPrimaryClip(priorClip ?: ClipData.newPlainText("", ""))
                    }
                } catch (_: Exception) {
                }
            }, ClipboardRestorePolicy.RESTORE_DELAY_MS)
        }

        companion object {
            /** Snapshots the current clip, then writes [text] as the paste clip. */
            fun write(context: Context, text: String): PasteDeliveryClip? {
                if (text.isEmpty()) return null
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    ?: return null
                val prior = try { cm.primaryClip } catch (_: Exception) { null }
                val clip = ClipData.newPlainText(Brand.NAME, text)
                val copyId = UUID.randomUUID().toString()
                clip.description.extras = PersistableBundle().apply {
                    putString(COPY_ID, copyId)
                    if (Build.VERSION.SDK_INT >= 33) putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
                try { cm.setPrimaryClip(clip) } catch (_: Exception) { return null }
                // The 60 s sensitive clear still applies to the paste clip
                // itself: if the paste never verifies (so no restore is
                // armed) or the restore's guard refuses, the dictated text
                // does not linger either.
                main.postDelayed({
                    try {
                        if (cm.primaryClipDescription?.extras?.getString(COPY_ID) == copyId) {
                            cm.setPrimaryClip(ClipData.newPlainText("", ""))
                        }
                    } catch (_: Exception) {
                    }
                }, CLEAR_AFTER_MS)
                return PasteDeliveryClip(cm, prior, copyId)
            }
        }
    }

    /** Opens the system share sheet with [text]. Returns false when it cannot open. */
    fun share(context: Context, text: String): Boolean {
        if (text.isEmpty()) return false
        val intent = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, text)
        val chooser = Intent.createChooser(intent, null)
        if (context !is Activity) {
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(chooser)
            true
        } catch (_: Exception) {
            false
        }
    }

    private const val COPY_ID = "com.flowdictation.android.copy_id"
    private const val CLEAR_AFTER_MS = 60_000L
}

/**
 * When a paste delivery's prior clipboard may be put back (Batch D, I-083).
 * Pure: the decision is copy-identity only, mirroring the guard the
 * 60-second clear already uses — clipboard text is never read to decide.
 */
internal object ClipboardRestorePolicy {
    /** Restore lands ~0.5 s after a verified paste, as on desktop. */
    const val RESTORE_DELAY_MS = 500L

    /**
     * True only while the clipboard still holds exactly the clip the
     * delivery wrote ([deliveryCopyId]). A newer user copy, another app's
     * clip, or unreadable clipboard metadata (null) all refuse: restoring
     * on a guess could erase something the user copied after dictating.
     */
    fun shouldRestore(currentCopyId: String?, deliveryCopyId: String): Boolean =
        currentCopyId != null && currentCopyId == deliveryCopyId
}
