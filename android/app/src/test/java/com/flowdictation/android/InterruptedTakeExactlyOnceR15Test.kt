package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 15 (H2) — the note side of interrupted takes, exactly once.
 * The dictation side is already pinned by
 * [InterruptedTakeNoticePolicyTest] (truth table: exactly one showing
 * row; marker shown+cleared in one commit) — cited, not rewritten.
 * These tests pin the NOTE policy against an in-memory ledger:
 * sweep → notice once → relaunch never again.
 */
class InterruptedTakeExactlyOnceR15Test {

    private class FakeLedger : RecoveredNoteLedger {
        private var ids: Set<Long> = emptySet()
        override fun load(): Set<Long> = ids
        override fun save(ids: Set<Long>) { this.ids = ids }
        override fun clear() { ids = emptySet() }
    }

    @Test fun sweepThenNoticeExactlyOnceThenNeverAgain() {
        val ledger = FakeLedger()
        NoteInterruptionNoticePolicy.captureRecovered(ledger, listOf(7L))
        assertTrue(NoteInterruptionNoticePolicy.noticeOwed(ledger))

        val notice = NoteInterruptionNoticePolicy.claimNotice(ledger)
        assertNotNull(notice)
        assertEquals(listOf(7L), notice!!.noteIds)
        assertEquals(7L, notice.openNoteId)

        // Claiming cleared the ledger in the same step: next resume and
        // next launch (a fresh claim over the same store) owe nothing.
        assertFalse(NoteInterruptionNoticePolicy.noticeOwed(ledger))
        assertNull(NoteInterruptionNoticePolicy.claimNotice(ledger))
        assertNull(NoteInterruptionNoticePolicy.claimNotice(ledger))
    }

    @Test fun emptySweepOwesNoNotice() {
        val ledger = FakeLedger()
        NoteInterruptionNoticePolicy.captureRecovered(ledger, emptyList())
        assertFalse(NoteInterruptionNoticePolicy.noticeOwed(ledger))
        assertNull(NoteInterruptionNoticePolicy.claimNotice(ledger))
    }

    @Test fun captureBeforeSweepPreservesTheRecoveredSet() {
        // Two notes killed mid-recording: both ids land in the ledger,
        // the notice names both, and Open-note leads to the first.
        val ledger = FakeLedger()
        NoteInterruptionNoticePolicy.captureRecovered(ledger, listOf(3L, 9L))
        val notice = NoteInterruptionNoticePolicy.claimNotice(ledger)!!
        assertEquals(listOf(3L, 9L), notice.noteIds)
        assertEquals(3L, notice.openNoteId)
        assertTrue(notice.message.contains("2 notes"))
    }

    @Test fun unclaimedNoticeSurvivesToTheNextSweep() {
        // A second sweep before the first notice was claimed unions the
        // ids — still exactly one notice, for both interruptions.
        val ledger = FakeLedger()
        NoteInterruptionNoticePolicy.captureRecovered(ledger, listOf(1L))
        NoteInterruptionNoticePolicy.captureRecovered(ledger, listOf(2L))
        val notice = NoteInterruptionNoticePolicy.claimNotice(ledger)!!
        assertEquals(setOf(1L, 2L), notice.noteIds.toSet())
        assertNull(NoteInterruptionNoticePolicy.claimNotice(ledger))
    }

    @Test fun audioWithoutTranscriptIsStillRecoverable() {
        // The recovered note has audio but no document/transcript yet:
        // recoverable is a property of the audio, not the transcript.
        assertTrue(NoteInterruptionNoticePolicy.isRecoverable(durationMs = 1L))
        assertTrue(NoteInterruptionNoticePolicy.isRecoverable(durationMs = 60_000L))
        assertFalse(NoteInterruptionNoticePolicy.isRecoverable(durationMs = 0L))
    }

    @Test fun noticeCopyNamesTheInterruptionAndTheRecovery() {
        val single = NoteInterruptionNoticePolicy.Notice(listOf(5L))
        assertEquals("A recording was interrupted", single.title)
        assertTrue(single.message.contains("audio was kept"))
        assertEquals("Open note", single.openActionLabel)
        assertEquals(5L, single.openNoteId)
    }

    @Test fun ledgerKeysAreStable() {
        assertEquals("recovered_notes", NoteInterruptionNoticePolicy.PREFS_FILE)
        assertEquals("recovered_note_ids", NoteInterruptionNoticePolicy.KEY_RECOVERED_NOTE_IDS)
    }
}
