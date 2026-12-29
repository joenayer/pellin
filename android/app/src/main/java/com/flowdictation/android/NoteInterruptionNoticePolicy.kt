package com.flowdictation.android

import android.content.Context

/**
 * Round 15 (H2) — the note side of "interrupted takes surface exactly
 * once", mirroring the dictation side's [InterruptedTakeNoticePolicy] /
 * [TakeInProgressMarker] discipline.
 *
 * The gap this closes: a note recording lives in [VoiceNoteStore] with
 * state RECORDING. If the process/service is killed mid-note, the next
 * library open sweeps RECORDING→PENDING in
 * [VoiceNotesActivity.recoverInterrupted] — and the sweep CONSUMES the
 * only evidence the note was interrupted. Before this policy the sweep
 * was silent: the note quietly reappeared as "Waiting to transcribe"
 * and the user was never told their recording had been cut off.
 *
 * The discipline, copied from the dictation side:
 *  - Capture BEFORE consumption: the sweep records the recovered ids
 *    into the ledger (a [RecoveredNoteLedger]) in the same pass that
 *    finds them still in RECORDING, before any transition runs.
 *  - Exactly once: showing the notice and clearing the ledger are ONE
 *    operation ([claimNotice] reads the ledger and clears it before
 *    the dialog opens), so the notice can never show twice — not on
 *    the next resume, not on the next launch, not if the process dies
 *    with the dialog on screen.
 *  - Empty sweep = no notice: nothing recovered, nothing owed.
 *  - Recoverable means the AUDIO survived: a recovered note whose
 *    audio has duration is recoverable even though it has no
 *    transcript yet (transcription is queued by the sweep); the notice's
 *    Open-note path leads to that note's detail page.
 *
 * The ledger is an injected store so the policy is JVM-tested without
 * SharedPreferences; the production store ([RecoveredNoteLedgerStore])
 * is a dedicated prefs file — the same pattern as
 * [TakeInProgressMarker]'s dedicated file — so NO new key in the shared
 * Prefs.kt is needed (see WIRING.md).
 */
object NoteInterruptionNoticePolicy {

    /** Dedicated preferences file holding only the recovered-note ledger. */
    const val PREFS_FILE = "recovered_notes"

    /** String-set key: the ids of notes recovered by a sweep, notice not yet shown. */
    const val KEY_RECOVERED_NOTE_IDS = "recovered_note_ids"

    /** The notice owed for one claimed ledger, with its Open-note path data. */
    data class Notice(
        /** Every recovered note id, in the order the sweep found them. */
        val noteIds: List<Long>,
    ) {
        /** The note the dialog's "Open note" action opens: the first recovered note. */
        val openNoteId: Long get() = noteIds.first()

        val title: String = "A recording was interrupted"

        val message: String =
            if (noteIds.size == 1) {
                "Pellin was closed while this note was recording. " +
                    "The audio was kept and its transcription was queued."
            } else {
                "Pellin was closed while ${noteIds.size} notes were recording. " +
                    "Their audio was kept and their transcriptions were queued."
            }

        /** The dialog's way back to the words. */
        val openActionLabel: String = "Open note"

        val dismissActionLabel: String = "Not now"
    }

    /**
     * True when a recovered note's words are recoverable: its audio
     * survived (duration > 0), even though no transcript exists yet —
     * the sweep queues the transcription that produces it.
     */
    fun isRecoverable(durationMs: Long): Boolean = durationMs > 0

    /**
     * The sweep found [recoveredIds] still in RECORDING: record them in
     * the ledger BEFORE the sweep transitions them (the transition is
     * what consumes the interruption evidence). Ids already in the
     * ledger from an unclaimed earlier sweep stay — a notice is owed
     * for the union, still exactly once.
     */
    fun captureRecovered(ledger: RecoveredNoteLedger, recoveredIds: Collection<Long>) {
        if (recoveredIds.isEmpty()) return
        ledger.save(ledger.load() + recoveredIds)
    }

    /** True when a notice is owed: the ledger holds at least one recovered id. */
    fun noticeOwed(ledger: RecoveredNoteLedger): Boolean = ledger.load().isNotEmpty()

    /**
     * Claim the owed notice: returns it and clears the ledger in the
     * same step, BEFORE the caller shows anything — the
     * recordNoticeShown discipline from the dictation side. A second
     * claim (next resume, next launch) returns null.
     */
    fun claimNotice(ledger: RecoveredNoteLedger): Notice? {
        val ids = ledger.load()
        if (ids.isEmpty()) return null
        ledger.clear()
        return Notice(ids.toList())
    }
}

/**
 * The recovered-note ledger store, injected into
 * [NoteInterruptionNoticePolicy] so tests run against an in-memory
 * fake and production runs against SharedPreferences.
 */
interface RecoveredNoteLedger {
    fun load(): Set<Long>
    fun save(ids: Set<Long>)
    fun clear()
}

/**
 * Production ledger: a dedicated SharedPreferences file (mirroring
 * [TakeInProgressMarker]). Writes use commit(), not apply(): the
 * ledger exists to survive the sudden process death it reports, and
 * the claim's clear must be on disk before the dialog opens or the
 * notice could show twice.
 */
class RecoveredNoteLedgerStore(context: Context) : RecoveredNoteLedger {
    private val prefs = context.getSharedPreferences(
        NoteInterruptionNoticePolicy.PREFS_FILE, Context.MODE_PRIVATE,
    )

    override fun load(): Set<Long> =
        prefs.getStringSet(NoteInterruptionNoticePolicy.KEY_RECOVERED_NOTE_IDS, emptySet())
            .orEmpty().mapNotNull { it.toLongOrNull() }.toSet()

    override fun save(ids: Set<Long>) {
        prefs.edit()
            .putStringSet(
                NoteInterruptionNoticePolicy.KEY_RECOVERED_NOTE_IDS,
                ids.map { it.toString() }.toSet(),
            )
            .commit()
    }

    override fun clear() {
        prefs.edit()
            .remove(NoteInterruptionNoticePolicy.KEY_RECOVERED_NOTE_IDS)
            .commit()
    }
}
