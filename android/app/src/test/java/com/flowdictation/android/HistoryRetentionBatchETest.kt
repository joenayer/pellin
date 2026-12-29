package com.flowdictation.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * SC-D3 port: history retention window. Keep forever is the default and
 * deletes nothing, ever. A set window sweeps entries older than it —
 * including any retained audio file belonging to an entry — and the sweep
 * reports how many entries it deleted so the caller can say so once.
 */
class HistoryRetentionBatchETest {

    private class PlainFileIo(private val file: File) : HistoryFileIo {
        override fun readTextOrNull(): String? = if (file.exists()) file.readText() else null
        override fun writeText(text: String) { file.writeText(text) }
        override fun delete() { file.delete() }
    }

    private val now = 1_800_000_000_000L
    private val day = 86_400_000L

    private fun entry(id: Long, ageDays: Long) = HistoryEntry(
        id = id, timestampMs = now - ageDays * day, text = "entry $id",
        durationMs = 1, modelId = "m",
    )

    private fun storeWith(dir: File, entries: List<HistoryEntry>): HistoryStore {
        val store = HistoryStore(PlainFileIo(File(dir, "history.json")))
        File(dir, "history.json").writeText(HistoryJson.format(entries))
        return store
    }

    @Test
    fun retentionChoicesAreForeverAndTheThreeWindows() {
        assertEquals(HistoryRetention.FOREVER, HistoryRetention.fromDays(0))
        assertEquals(HistoryRetention.DAYS_7, HistoryRetention.fromDays(7))
        assertEquals(HistoryRetention.DAYS_30, HistoryRetention.fromDays(30))
        assertEquals(HistoryRetention.DAYS_90, HistoryRetention.fromDays(90))
        assertEquals(HistoryRetention.FOREVER, HistoryRetention.fromDays(45))
    }

    @Test
    fun foreverNeverDeletes() {
        val dir = Files.createTempDirectory("retention-test").toFile()
        val store = storeWith(dir, listOf(entry(1, 10_000), entry(2, 1)))
        val deletedAudio = mutableListOf<Long>()
        val count = HistoryRetentionSweep.sweep(store, HistoryRetention.FOREVER, now) { deletedAudio += it.id }
        assertEquals(0, count)
        assertEquals(2, store.load().size)
        assertTrue(deletedAudio.isEmpty())
    }

    @Test
    fun thirtyDayWindowDeletesOnlyOlderEntries() {
        val dir = Files.createTempDirectory("retention-test").toFile()
        // 31 days old: goes. Exactly 30 days: not older than the window, stays.
        // 29 days and brand new: stay.
        val store = storeWith(dir, listOf(entry(1, 31), entry(2, 30), entry(3, 29), entry(4, 0)))
        val count = HistoryRetentionSweep.sweep(store, HistoryRetention.DAYS_30, now) {}
        assertEquals(1, count)
        assertEquals(listOf(2L, 3L, 4L), store.load().map { it.id })
        // A second sweep has nothing left to do: the count is reported once.
        assertEquals(0, HistoryRetentionSweep.sweep(store, HistoryRetention.DAYS_30, now) {})
    }

    @Test
    fun sweepRemovesTheEntrysAudioFileWithIt() {
        val dir = Files.createTempDirectory("retention-test").toFile()
        val old = entry(7, 40)
        val fresh = entry(8, 2)
        val store = storeWith(dir, listOf(old, fresh))
        val oldAudio = HistoryAudioFiles.fileFor(dir, old).apply { writeText("wav") }
        val freshAudio = HistoryAudioFiles.fileFor(dir, fresh).apply { writeText("wav") }
        val count = HistoryRetentionSweep.sweep(store, HistoryRetention.DAYS_30, now) {
            HistoryAudioFiles.deleteFor(dir, it)
        }
        assertEquals(1, count)
        assertFalse(oldAudio.exists())
        assertTrue(freshAudio.exists())
        assertEquals(listOf(8L), store.load().map { it.id })
    }

    @Test
    fun pruneReportsTheActualRemovedCountNotTheRequestedCount() {
        // D3-03: prune's count is its before/after size difference, never
        // the size of the id set it was handed.
        val dir = Files.createTempDirectory("retention-test").toFile()
        val store = storeWith(dir, listOf(entry(1, 1), entry(2, 1)))
        assertEquals(1, store.prune(setOf(1L, 99L)))
        assertEquals(listOf(2L), store.load().map { it.id })
        assertEquals(0, store.prune(setOf(99L)))
        assertEquals(0, store.prune(emptySet()))
        assertEquals(1, store.prune(setOf(2L)))
        assertTrue(store.load().isEmpty())
    }

    @Test
    fun sweepReportsWhatPruneActuallyRemoved() {
        // D3-03: the sweep returns prune's actual count. The audio
        // callback runs between the sweep's expiry scan and its prune;
        // here it removes the doomed entry first, simulating a concurrent
        // sweep that beat this one to it — this sweep must then report 0,
        // not the 1 entry it had planned to remove.
        val dir = Files.createTempDirectory("retention-test").toFile()
        val store = storeWith(dir, listOf(entry(1, 31), entry(2, 1)))
        val count = HistoryRetentionSweep.sweep(store, HistoryRetention.DAYS_30, now) {
            store.prune(setOf(it.id))
        }
        assertEquals(0, count)
        assertEquals(listOf(2L), store.load().map { it.id })
    }

    @Test
    fun sevenAndNinetyDayWindowsUseTheirOwnCutoffs() {
        val entries = listOf(entry(1, 8), entry(2, 50), entry(3, 100))
        assertEquals(
            listOf(1L, 2L, 3L),
            HistoryRetentionPolicy.expired(entries, HistoryRetention.DAYS_7, now).map { it.id },
        )
        assertEquals(
            listOf(3L),
            HistoryRetentionPolicy.expired(entries, HistoryRetention.DAYS_90, now).map { it.id },
        )
        assertTrue(HistoryRetentionPolicy.expired(entries, HistoryRetention.FOREVER, now).isEmpty())
    }
}
