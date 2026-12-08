/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf

import android.app.job.JobScheduler
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chiller3.rsaf.rclone.CoverCursor
import com.chiller3.rsaf.rclone.CoverLibrary
import com.chiller3.rsaf.rclone.CoverSource
import com.chiller3.rsaf.rclone.CoverStat
import com.chiller3.rsaf.rclone.CoverSyncJob
import com.chiller3.rsaf.rclone.DEFAULT_SYNC_BATCH_BUDGET_MS
import com.chiller3.rsaf.rclone.OfflineCovers
import com.chiller3.rsaf.rclone.SyncBatchOutcome
import com.chiller3.rsaf.rclone.syncCoverLibrary
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CoverScanTest {
    private fun directory(id: String) =
        CoverStat(id, id.substringAfter(':').substringAfterLast('/'), 0, OsConstants.S_IFDIR.toLong(), 1)

    @Test fun storesObservedRootAndPreservesSnapshotsWhenLibraryIsUnavailableOrHasChangedIdentity() {
        val temp = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "root-" + System.nanoTime())
        val root = "drive:Shelf"
        val observed = directory(root).copy(name = "Shelf", size = 4096, modTime = 123456789L)
        val album = directory("$root/Album")
        val coverStat = CoverStat("${album.doc}/.thumb", ".thumb", 1, OsConstants.S_IFREG.toLong(), 2)
        var listing: () -> CoverLibrary = { CoverLibrary(observed, listOf(album)) }
        val source = object : CoverSource {
            override fun listLibrary(root: String) = listing()
            override fun cover(album: CoverStat) = coverStat
            override fun read(cover: CoverStat, check: () -> Unit) = byteArrayOf(1)
        }
        try {
            OfflineCovers(temp) { 0L }.use { store ->
                store.select(root)
                fun scan() = syncCoverLibrary(store, root, source, CoverCursor(), {}, {}, {})
                assertEquals(SyncBatchOutcome.COMPLETED, scan())
                assertEquals(observed, store.stat(root))
                assertEquals(coverStat, store.stat(coverStat.doc))

                listing = { throw IOException("Selected library unavailable") }
                assertThrows(IOException::class.java) { scan() }
                for (unusable in listOf(observed.copy(doc = "drive:Other"),
                        observed.copy(mode = OsConstants.S_IFREG.toLong()))) {
                    listing = { CoverLibrary(unusable, emptyList()) }
                    assertEquals(SyncBatchOutcome.RETRY_LATER, scan())
                }
                assertEquals(observed, store.stat(root))
                assertEquals(coverStat, store.stat(coverStat.doc))

                val updated = observed.copy(modTime = observed.modTime + 1)
                listing = { CoverLibrary(updated, emptyList()) }
                assertEquals(SyncBatchOutcome.COMPLETED, scan())
                assertEquals(updated, store.stat(root))
                assertNull(store.stat(coverStat.doc))
            }
        } finally { temp.deleteRecursively() }
    }

    @Test fun freeSpaceReservePausesBeforeFetchingAndResumesAtTheSameAlbum() {
        val temp = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "reserve-" + System.nanoTime())
        val root = "drive:books"
        val albums = listOf("a", "b", "c").map { CoverStat("$root/$it", it, 0, OsConstants.S_IFDIR.toLong(), 1) }
        var reserve = 0L
        val reads = mutableListOf<String>()
        val source = object : CoverSource {
            override fun listLibrary(root: String) = CoverLibrary(directory(root), albums)
            override fun cover(album: CoverStat) =
                CoverStat("${album.doc}/.thumb", ".thumb", 1, OsConstants.S_IFREG.toLong(), 1)
            override fun read(cover: CoverStat, check: () -> Unit): ByteArray {
                reads += cover.doc
                return byteArrayOf(1)
            }
        }
        try {
            OfflineCovers(temp) { reserve }.use { store ->
                store.select(root)
                var cursor = CoverCursor()
                assertEquals(
                    SyncBatchOutcome.RETRY_LATER,
                    syncCoverLibrary(store, root, source, cursor, { cursor = it }, {
                        if (it.processed == 1) reserve = Long.MAX_VALUE
                    }, {}),
                )
                assertEquals(1, cursor.next)
                assertEquals(listOf("$root/a/.thumb"), reads)
                reserve = 0
                assertEquals(
                    SyncBatchOutcome.COMPLETED,
                    syncCoverLibrary(store, root, source, cursor, {}, {}, {}),
                )
                assertEquals(albums.map { "${it.doc}/.thumb" }, reads)
                assertEquals(3, store.count)
            }
        } finally { temp.deleteRecursively() }
    }

    @Test fun stoppedScanResumesUnlessTheLibraryListingHasChanged() {
        val temp = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "cursor-" + System.nanoTime())
        val root = "drive:books"
        var names = listOf("b", "c")
        val visited = mutableListOf<String>()
        val source = object : CoverSource {
            override fun listLibrary(root: String) =
                CoverLibrary(directory(root), names.map { directory("$root/$it") })
            override fun cover(album: CoverStat): CoverStat? {
                visited += album.name
                return null
            }
            override fun read(cover: CoverStat, check: () -> Unit) = error("No cover exists")
        }
        try {
            OfflineCovers(temp) { 0L }.use { store ->
                store.select(root)
                var cursor = CoverCursor()
                assertThrows(CancellationException::class.java) {
                    syncCoverLibrary(store, root, source, cursor, { cursor = it }, {}, {
                        if (cursor.next == 1) throw CancellationException()
                    })
                }
                assertEquals(listOf("b"), visited)
                assertEquals(1, cursor.next)
                visited.clear()
                assertEquals(
                    SyncBatchOutcome.COMPLETED,
                    syncCoverLibrary(store, root, source, cursor, {}, {}, {}),
                )
                assertEquals(listOf("c"), visited)
                names = listOf("a", "b", "c")
                visited.clear()
                assertEquals(
                    SyncBatchOutcome.COMPLETED,
                    syncCoverLibrary(store, root, source, cursor, {}, {}, {}),
                )
                assertEquals(names, visited)
            }
        } finally { temp.deleteRecursively() }
    }

    @Test fun scansOnlyCoversAndPreservesGoodCopiesAfterPartialFailures() {
        val temp = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "scan-" + System.nanoTime())
        val root = "drive:library"
        val albums = listOf("a", "b").map { CoverStat("$root/$it", it, 0, OsConstants.S_IFDIR.toLong(), 1) }
        var failing = false
        var missing = false
        val reads = mutableListOf<String>()
        val source = object : CoverSource {
            override fun listLibrary(root: String) = CoverLibrary(directory(root), albums)
            override fun cover(album: CoverStat): CoverStat? {
                if (failing && album == albums[0]) throw IOException("temporarily unavailable")
                if (missing && album == albums[1]) return null
                return CoverStat("${album.doc}/.thumb", ".thumb", 1, OsConstants.S_IFREG.toLong(), 1)
            }
            override fun read(cover: CoverStat, check: () -> Unit): ByteArray {
                check()
                reads += cover.doc
                return byteArrayOf(42)
            }
        }
        try {
            OfflineCovers(temp) { 0L }.use { store ->
                store.select(root)
                fun run() = syncCoverLibrary(store, root, source, CoverCursor(), {}, {}, {})
                assertEquals(SyncBatchOutcome.COMPLETED, run())
                assertEquals(albums.map { "${it.doc}/.thumb" }, reads)
                assertEquals(SyncBatchOutcome.COMPLETED, run())
                assertEquals(2, reads.size)
                failing = true
                missing = true
                assertEquals(SyncBatchOutcome.RETRY_LATER, run())
                assertNotNull(store.stat("${albums[0].doc}/.thumb"))
                assertNull(store.stat("${albums[1].doc}/.thumb"))
            }
        } finally { temp.deleteRecursively() }
    }

    @Test fun yieldsContinueAtBatchBudgetAndResumesWithoutRestarting() {
        val temp = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "budget-" + System.nanoTime())
        val root = "drive:books"
        val albums = listOf("a", "b", "c").map { CoverStat("$root/$it", it, 0, OsConstants.S_IFDIR.toLong(), 1) }
        var now = 0L
        val reads = mutableListOf<String>()
        val source = object : CoverSource {
            override fun listLibrary(root: String) = CoverLibrary(directory(root), albums)
            override fun cover(album: CoverStat) =
                CoverStat("${album.doc}/.thumb", ".thumb", 1, OsConstants.S_IFREG.toLong(), 1)
            override fun read(cover: CoverStat, check: () -> Unit): ByteArray {
                check()
                reads += cover.doc
                now += 200_000L
                return byteArrayOf(7)
            }
        }
        try {
            OfflineCovers(temp) { 0L }.use { store ->
                store.select(root)
                var cursor = CoverCursor()
                val first = syncCoverLibrary(
                    store = store,
                    root = root,
                    source = source,
                    resume = cursor,
                    checkpoint = { cursor = it },
                    report = {},
                    check = {},
                    batchBudgetMs = DEFAULT_SYNC_BATCH_BUDGET_MS,
                    nowMillis = { now },
                )
                assertEquals(SyncBatchOutcome.CONTINUE, first)
                assertEquals(2, cursor.next)
                assertEquals(listOf("$root/a/.thumb", "$root/b/.thumb"), reads)

                val second = syncCoverLibrary(
                    store = store,
                    root = root,
                    source = source,
                    resume = cursor,
                    checkpoint = { cursor = it },
                    report = {},
                    check = {},
                    batchBudgetMs = DEFAULT_SYNC_BATCH_BUDGET_MS,
                    nowMillis = { now },
                )
                assertEquals(SyncBatchOutcome.COMPLETED, second)
                assertEquals(CoverCursor(), cursor)
                assertEquals(albums.map { "${it.doc}/.thumb" }, reads)
                assertEquals(3, store.count)
            }
        } finally { temp.deleteRecursively() }
    }

    @Test fun continuationJobIdsAlternateAndCancelClearsBoth() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val scheduler = context.getSystemService(JobScheduler::class.java)
        try {
            CoverSyncJob.cancel(context)
            assertFalse(CoverSyncJob.pending(context))

            assertEquals(CoverSyncJob.CONTINUATION_A, CoverSyncJob.nextContinuationJobId(17292))
            assertEquals(CoverSyncJob.CONTINUATION_A, CoverSyncJob.nextContinuationJobId(17293))
            assertEquals(CoverSyncJob.CONTINUATION_B, CoverSyncJob.nextContinuationJobId(CoverSyncJob.CONTINUATION_A))
            assertEquals(CoverSyncJob.CONTINUATION_A, CoverSyncJob.nextContinuationJobId(CoverSyncJob.CONTINUATION_B))

            val firstId = CoverSyncJob.enqueueContinuation(context, unmetered = false, currentJobId = 17292)
            assertEquals(CoverSyncJob.CONTINUATION_A, firstId)
            assertNotNull(scheduler.getPendingJob(CoverSyncJob.CONTINUATION_A))
            assertTrue(CoverSyncJob.pending(context))

            val secondId = CoverSyncJob.enqueueContinuation(context, unmetered = true, currentJobId = firstId)
            assertEquals(CoverSyncJob.CONTINUATION_B, secondId)
            assertNotNull(scheduler.getPendingJob(CoverSyncJob.CONTINUATION_B))
            assertTrue(CoverSyncJob.pending(context))

            CoverSyncJob.cancel(context)
            assertFalse(CoverSyncJob.pending(context))
            assertNull(scheduler.getPendingJob(CoverSyncJob.CONTINUATION_A))
            assertNull(scheduler.getPendingJob(CoverSyncJob.CONTINUATION_B))
        } finally {
            CoverSyncJob.cancel(context)
        }
    }
}
