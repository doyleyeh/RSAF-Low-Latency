/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chiller3.rsaf.rclone.PerformanceController
import com.chiller3.rsaf.rclone.RcloneRpc
import com.chiller3.rsaf.rclone.ThumbnailCache
import com.chiller3.rsaf.rclone.ThumbnailPrewarmJob
import com.chiller3.rsaf.rclone.ThumbnailPrewarmStore
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.time.Duration
import java.time.Instant

@RunWith(AndroidJUnit4::class)
class ThumbnailCacheTest {
    private val appContext: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun withDirectory(test: (File) -> Unit) {
        val parent = appContext.noBackupFilesDir
        val dir = Files.createTempDirectory(parent.toPath(), "test-thumbs-").toFile()
        try {
            test(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun readBytes(fd: ParcelFileDescriptor?): ByteArray =
        ParcelFileDescriptor.AutoCloseInputStream(requireNotNull(fd)).use { it.readBytes() }

    private fun Cursor.asSequence() = generateSequence(seed = takeIf { it.moveToFirst() }) {
        takeIf { it.moveToNext() }
    }

    private fun <R> retryTimeout(timeoutMs: Long, intervalMs: Long = 100, block: () -> R): R {
        val start = Instant.now()
        while (true) {
            try {
                return block()
            } catch (e: Throwable) {
                if (Duration.between(start, Instant.now()).toMillis() >= timeoutMs) {
                    throw IllegalStateException("Condition did not become true after $timeoutMs ms", e)
                }
                Thread.sleep(intervalMs)
            }
        }
    }

    private fun configureAlias(name: String, target: String) {
        val iq = RcloneRpc.InteractiveConfiguration(name)
        while (true) {
            val (_, option) = iq.question ?: break
            when (option.name) {
                "type" -> iq.submit("alias")
                "remote" -> iq.submit(target)
                "config_fs_advanced" -> iq.submit("false")
                else -> throw IllegalStateException("Unexpected question: ${option.name}")
            }
        }
        assertTrue(name in RcloneRpc.remoteNames)
    }

    private fun listedRootId(name: String): String {
        val roots = DocumentsContract.buildRootsUri(BuildConfig.DOCUMENTS_AUTHORITY)
        val columns = arrayOf(
            DocumentsContract.Root.COLUMN_ROOT_ID,
            DocumentsContract.Root.COLUMN_DOCUMENT_ID,
        )
        appContext.contentResolver.query(roots, columns, null, null, null)!!.use { cursor ->
            for (row in cursor.asSequence()) {
                if (row.getString(0) == name) return row.getString(1)
            }
        }
        throw IllegalStateException("Missing test root: $name")
    }

    private fun docTreeUri(parent: String, child: String): Uri =
        DocumentsContract.buildDocumentUriUsingTree(
            DocumentsContract.buildTreeDocumentUri(BuildConfig.DOCUMENTS_AUTHORITY, parent),
            child,
        )

    @Test
    fun bucketForClampsTo256And512() {
        assertEquals(ThumbnailCache.BUCKET_SMALL, ThumbnailCache.bucketFor(128, 128))
        assertEquals(ThumbnailCache.BUCKET_SMALL, ThumbnailCache.bucketFor(256, 200))
        assertEquals(ThumbnailCache.BUCKET_LARGE, ThumbnailCache.bucketFor(257, 100))
        assertEquals(ThumbnailCache.BUCKET_LARGE, ThumbnailCache.bucketFor(1024, 1024))
    }

    @Test
    fun storesServesAndRevalidatesBySizeAndModTime() = withDirectory { dir ->
        val doc = "drive:photos/sample.jpg"
        val payload = "thumbnail-webp-bytes".encodeToByteArray()
        ThumbnailCache(dir, minimumFree = { 0L }).use { cache ->
            assertFalse(cache.hasFresh(doc, 1024L, 5000L, ThumbnailCache.BUCKET_SMALL))
            assertTrue(cache.put(doc, 1024L, 5000L, "image/webp", ThumbnailCache.BUCKET_SMALL, payload))
            assertTrue(cache.hasFresh(doc, 1024L, 5000L, ThumbnailCache.BUCKET_SMALL))
            assertArrayEquals(payload, readBytes(cache.open(doc, 1024L, 5000L, ThumbnailCache.BUCKET_SMALL)))

            // Mismatched size, modTime, or bucket must miss.
            assertFalse(cache.hasFresh(doc, 1025L, 5000L, ThumbnailCache.BUCKET_SMALL))
            assertFalse(cache.hasFresh(doc, 1024L, 5001L, ThumbnailCache.BUCKET_SMALL))
            assertNull(cache.open(doc, 1025L, 5000L, ThumbnailCache.BUCKET_SMALL))
            assertNull(cache.open(doc, 1024L, 5001L, ThumbnailCache.BUCKET_SMALL))
            assertNull(cache.open(doc, 1024L, 5000L, ThumbnailCache.BUCKET_LARGE))
        }

        // Reopen on the same directory and verify persistence.
        ThumbnailCache(dir, minimumFree = { 0L }).use { cache ->
            assertTrue(cache.hasFresh(doc, 1024L, 5000L, ThumbnailCache.BUCKET_SMALL))
            assertArrayEquals(payload, readBytes(cache.open(doc, 1024L, 5000L, ThumbnailCache.BUCKET_SMALL)))
            val stats = cache.stats()
            assertEquals(1, stats.count)
            assertEquals(payload.size.toLong(), stats.bytes)
        }
    }

    @Test
    fun evictsLeastRecentlyUsedEntriesToStayWithinMaxBytes() = withDirectory { dir ->
        var now = 0L
        val e1 = ByteArray(30) { 1 }
        val e2 = ByteArray(30) { 2 }
        val e3 = ByteArray(30) { 3 }
        val e4 = ByteArray(30) { 4 }

        ThumbnailCache(dir, maxBytes = 100L, minimumFree = { 0L }, nowMillis = { now }).use { cache ->
            now = 1L
            assertTrue(cache.put("drive:1.jpg", 10L, 100L, "image/webp", ThumbnailCache.BUCKET_SMALL, e1))
            now = 2L
            assertTrue(cache.put("drive:2.jpg", 10L, 100L, "image/webp", ThumbnailCache.BUCKET_SMALL, e2))
            now = 3L
            assertTrue(cache.put("drive:3.jpg", 10L, 100L, "image/webp", ThumbnailCache.BUCKET_SMALL, e3))

            // Touch entry 1 so entry 2 becomes the least recently used.
            now = 4L
            assertArrayEquals(e1, readBytes(cache.open("drive:1.jpg", 10L, 100L, ThumbnailCache.BUCKET_SMALL)))

            // Storing entry 4 (30 bytes) exceeds 100 bytes (90 + 30 = 120), evicting entry 2 first.
            now = 5L
            assertTrue(cache.put("drive:4.jpg", 10L, 100L, "image/webp", ThumbnailCache.BUCKET_SMALL, e4))

            assertNull(cache.open("drive:2.jpg", 10L, 100L, ThumbnailCache.BUCKET_SMALL))
            assertFalse(cache.hasFresh("drive:2.jpg", 10L, 100L, ThumbnailCache.BUCKET_SMALL))
            assertArrayEquals(e1, readBytes(cache.open("drive:1.jpg", 10L, 100L, ThumbnailCache.BUCKET_SMALL)))
            assertArrayEquals(e3, readBytes(cache.open("drive:3.jpg", 10L, 100L, ThumbnailCache.BUCKET_SMALL)))
            assertArrayEquals(e4, readBytes(cache.open("drive:4.jpg", 10L, 100L, ThumbnailCache.BUCKET_SMALL)))

            val stats = cache.stats()
            assertEquals(3, stats.count)
            assertEquals(90L, stats.bytes)
            assertTrue(stats.bytes <= 100L)
            assertEquals(3, File(dir, "images").listFiles()!!.size)
        }
    }

    @Test
    fun putIfRoomNeverEvictsExistingEntriesWhenFull() = withDirectory { dir ->
        val e1 = ByteArray(40) { 1 }
        val e2 = ByteArray(40) { 2 }
        val e3 = ByteArray(30) { 3 }
        val e2Updated = ByteArray(50) { 4 }

        ThumbnailCache(dir, maxBytes = 100L, minimumFree = { 0L }).use { cache ->
            assertEquals(
                ThumbnailCache.PutResult.STORED,
                cache.putIfRoom("drive:1.jpg", 10L, 100L, "image/jpeg", ThumbnailCache.BUCKET_LARGE, e1),
            )
            assertEquals(
                ThumbnailCache.PutResult.STORED,
                cache.putIfRoom("drive:2.jpg", 10L, 100L, "image/jpeg", ThumbnailCache.BUCKET_LARGE, e2),
            )

            // 80 + 30 > 100: must return CACHE_FULL without evicting drive:1.jpg or leaving orphan files.
            assertEquals(
                ThumbnailCache.PutResult.CACHE_FULL,
                cache.putIfRoom("drive:3.jpg", 10L, 100L, "image/jpeg", ThumbnailCache.BUCKET_LARGE, e3),
            )
            assertEquals(2, cache.stats().count)
            assertEquals(80L, cache.stats().bytes)
            assertTrue(cache.hasFresh("drive:1.jpg", 10L, 100L, ThumbnailCache.BUCKET_LARGE))
            assertTrue(cache.hasFresh("drive:2.jpg", 10L, 100L, ThumbnailCache.BUCKET_LARGE))
            assertFalse(cache.hasFresh("drive:3.jpg", 10L, 100L, ThumbnailCache.BUCKET_LARGE))
            assertEquals(2, File(dir, "images").listFiles()!!.size)

            // Replacing an existing entry that fits (80 - 40 + 50 = 90 <= 100) still succeeds.
            assertEquals(
                ThumbnailCache.PutResult.STORED,
                cache.putIfRoom("drive:2.jpg", 11L, 101L, "image/jpeg", ThumbnailCache.BUCKET_LARGE, e2Updated),
            )
            assertEquals(2, cache.stats().count)
            assertEquals(90L, cache.stats().bytes)
            assertTrue(cache.hasFresh("drive:1.jpg", 10L, 100L, ThumbnailCache.BUCKET_LARGE))
            assertTrue(cache.hasFresh("drive:2.jpg", 11L, 101L, ThumbnailCache.BUCKET_LARGE))
            assertEquals(2, File(dir, "images").listFiles()!!.size)
        }
    }

    @Test
    fun loweringMaxBytesTrimsOldestEntriesImmediatelyAndValidatesConfigRange() = withDirectory { dir ->
        var now = 0L
        val e1 = ByteArray(30) { 1 }
        val e2 = ByteArray(30) { 2 }
        val e3 = ByteArray(30) { 3 }

        ThumbnailCache(dir, maxBytes = 100L, minimumFree = { 0L }, nowMillis = { now }).use { cache ->
            now = 1L
            assertTrue(cache.put("drive:1.jpg", 10L, 100L, "image/jpeg", ThumbnailCache.BUCKET_LARGE, e1))
            now = 2L
            assertTrue(cache.put("drive:2.jpg", 10L, 100L, "image/jpeg", ThumbnailCache.BUCKET_LARGE, e2))
            now = 3L
            assertTrue(cache.put("drive:3.jpg", 10L, 100L, "image/jpeg", ThumbnailCache.BUCKET_LARGE, e3))
            // Touch drive:1.jpg so drive:2.jpg is the oldest LRU entry.
            now = 4L
            assertArrayEquals(e1, readBytes(cache.open("drive:1.jpg", 10L, 100L, ThumbnailCache.BUCKET_LARGE)))

            val genBefore = cache.currentGeneration()
            cache.setMaxBytes(65L)
            assertTrue(cache.currentGeneration() > genBefore)
            assertEquals(65L, cache.stats().maxBytes)
            assertEquals(60L, cache.stats().bytes)
            assertEquals(2, cache.stats().count)
            assertFalse(cache.hasFresh("drive:2.jpg", 10L, 100L, ThumbnailCache.BUCKET_LARGE))
            assertTrue(cache.hasFresh("drive:1.jpg", 10L, 100L, ThumbnailCache.BUCKET_LARGE))
            assertTrue(cache.hasFresh("drive:3.jpg", 10L, 100L, ThumbnailCache.BUCKET_LARGE))
            assertEquals(2, File(dir, "images").listFiles()!!.size)
        }

        // Reopening an existing cache with an even lower maxBytes (simulating crash after saving
        // lower preference before setMaxBytes ran) must trim over-budget entries on init.
        ThumbnailCache(dir, maxBytes = 35L, minimumFree = { 0L }, nowMillis = { now }).use { reopened ->
            assertEquals(35L, reopened.stats().maxBytes)
            assertEquals(30L, reopened.stats().bytes)
            assertEquals(1, reopened.stats().count)
            assertFalse(reopened.hasFresh("drive:3.jpg", 10L, 100L, ThumbnailCache.BUCKET_LARGE))
            assertTrue(reopened.hasFresh("drive:1.jpg", 10L, 100L, ThumbnailCache.BUCKET_LARGE))
            assertEquals(1, File(dir, "images").listFiles()!!.size)
        }

        val previousMiB = ThumbnailCache.configuredMaxMiB(appContext)
        try {
            ThumbnailCache.setConfiguredMaxMiB(appContext, 512)
            assertEquals(512, ThumbnailCache.configuredMaxMiB(appContext))
            assertEquals(512L * 1024L * 1024L, ThumbnailCache.configuredMaxBytes(appContext))
            assertThrows(IllegalArgumentException::class.java) {
                ThumbnailCache.setConfiguredMaxMiB(appContext, ThumbnailCache.MIN_MAX_MIB - 1)
            }
            assertThrows(IllegalArgumentException::class.java) {
                ThumbnailCache.setConfiguredMaxMiB(appContext, ThumbnailCache.MAX_MAX_MIB + 1)
            }
        } finally {
            ThumbnailCache.setConfiguredMaxMiB(appContext, previousMiB)
        }
    }

    @Test
    fun freeSpaceReserveSkipsPersistenceWithoutCrashing() = withDirectory { dir ->
        var reserve = Long.MAX_VALUE
        ThumbnailCache(dir, maxBytes = 100L, minimumFree = { reserve }).use { cache ->
            assertTrue(cache.isFullForPrewarm())
            assertFalse(
                cache.put(
                    "drive:a.jpg",
                    50L,
                    100L,
                    "image/webp",
                    ThumbnailCache.BUCKET_SMALL,
                    ByteArray(20) { 7 },
                ),
            )
            assertEquals(0, cache.stats().count)
            assertTrue(File(dir, "images").listFiles()!!.isEmpty())

            // Empty or oversized payloads are also cleanly rejected without leaving orphan files.
            reserve = 0L
            assertFalse(cache.isFullForPrewarm())
            assertFalse(cache.put("drive:empty.jpg", 0L, 100L, "image/webp", ThumbnailCache.BUCKET_SMALL, ByteArray(0)))
            assertFalse(cache.put("drive:huge.jpg", 200L, 100L, "image/webp", ThumbnailCache.BUCKET_SMALL, ByteArray(101)))
            assertEquals(0, cache.stats().count)
            assertTrue(File(dir, "images").listFiles()!!.isEmpty())
        }
    }

    @Test
    fun prefixInvalidationRespectsPathBoundaries() = withDirectory { dir ->
        val bytes = "thumb".encodeToByteArray()
        val docs = listOf(
            "drive:books/One/a.jpg",
            "drive:books/OneTwo/b.jpg",
            "drive:books:/c.jpg",
            "drive:books:other/d.jpg",
            "other:books/e.jpg",
        )
        ThumbnailCache(dir, minimumFree = { 0L }).use { cache ->
            for (doc in docs) {
                assertTrue(cache.put(doc, 10L, 100L, "image/webp", ThumbnailCache.BUCKET_SMALL, bytes))
            }

            cache.invalidate("drive:books/One")
            assertFalse(cache.hasFresh("drive:books/One/a.jpg", 10L, 100L, ThumbnailCache.BUCKET_SMALL))
            assertTrue(cache.hasFresh("drive:books/OneTwo/b.jpg", 10L, 100L, ThumbnailCache.BUCKET_SMALL))
            assertTrue(cache.hasFresh("drive:books:/c.jpg", 10L, 100L, ThumbnailCache.BUCKET_SMALL))
            assertTrue(cache.hasFresh("drive:books:other/d.jpg", 10L, 100L, ThumbnailCache.BUCKET_SMALL))

            cache.invalidate("drive:books:")
            assertFalse(cache.hasFresh("drive:books:/c.jpg", 10L, 100L, ThumbnailCache.BUCKET_SMALL))
            assertTrue(cache.hasFresh("drive:books:other/d.jpg", 10L, 100L, ThumbnailCache.BUCKET_SMALL))
            assertTrue(cache.hasFresh("drive:books/OneTwo/b.jpg", 10L, 100L, ThumbnailCache.BUCKET_SMALL))

            cache.purgeRemotePrefix("drive")
            assertFalse(cache.hasFresh("drive:books/OneTwo/b.jpg", 10L, 100L, ThumbnailCache.BUCKET_SMALL))
            assertFalse(cache.hasFresh("drive:books:other/d.jpg", 10L, 100L, ThumbnailCache.BUCKET_SMALL))
            assertTrue(cache.hasFresh("other:books/e.jpg", 10L, 100L, ThumbnailCache.BUCKET_SMALL))
            assertEquals(1, cache.stats().count)
            assertEquals(1, File(dir, "images").listFiles()!!.size)
        }
    }

    @Test
    fun staleGenerationPutIsRejectedWithoutOrphanFiles() = withDirectory { dir ->
        val payload = "thumb-bytes".encodeToByteArray()
        ThumbnailCache(dir, minimumFree = { 0L }).use { cache ->
            val gen0 = cache.currentGeneration()
            assertTrue(
                cache.put(
                    "drive:a.jpg",
                    10L,
                    100L,
                    "image/jpeg",
                    ThumbnailCache.BUCKET_LARGE,
                    payload,
                    expectedGeneration = gen0,
                ),
            )
            assertEquals(1, cache.stats().count)
            assertEquals(1, File(dir, "images").listFiles()!!.size)

            // invalidate() advances generation; stale expectedGeneration must be rejected without orphans.
            cache.invalidate("drive:a.jpg")
            assertTrue(cache.currentGeneration() > gen0)
            assertFalse(
                cache.put(
                    "drive:a.jpg",
                    10L,
                    100L,
                    "image/jpeg",
                    ThumbnailCache.BUCKET_LARGE,
                    payload,
                    expectedGeneration = gen0,
                ),
            )
            assertEquals(0, cache.stats().count)
            assertTrue(File(dir, "images").listFiles()!!.isEmpty())

            // purgeRemotePrefix() advances generation; stale expectedGeneration must be rejected without orphans.
            val gen1 = cache.currentGeneration()
            cache.purgeRemotePrefix("drive")
            assertTrue(cache.currentGeneration() > gen1)
            assertFalse(
                cache.put(
                    "drive:b.jpg",
                    20L,
                    200L,
                    "image/jpeg",
                    ThumbnailCache.BUCKET_LARGE,
                    payload,
                    expectedGeneration = gen1,
                ),
            )
            assertEquals(0, cache.stats().count)
            assertTrue(File(dir, "images").listFiles()!!.isEmpty())

            // clear() advances generation; stale expectedGeneration must be rejected without orphans.
            val gen2 = cache.currentGeneration()
            cache.clear()
            assertTrue(cache.currentGeneration() > gen2)
            assertFalse(
                cache.put(
                    "drive:c.jpg",
                    30L,
                    300L,
                    "image/jpeg",
                    ThumbnailCache.BUCKET_LARGE,
                    payload,
                    expectedGeneration = gen2,
                ),
            )
            assertEquals(0, cache.stats().count)
            assertTrue(File(dir, "images").listFiles()!!.isEmpty())

            // Matching current generation succeeds normally.
            val gen3 = cache.currentGeneration()
            assertTrue(
                cache.put(
                    "drive:c.jpg",
                    30L,
                    300L,
                    "image/jpeg",
                    ThumbnailCache.BUCKET_LARGE,
                    payload,
                    expectedGeneration = gen3,
                ),
            )
            assertEquals(1, cache.stats().count)
            assertEquals(1, File(dir, "images").listFiles()!!.size)
        }
    }

    @Test
    fun orphanPayloadFilesAreCleanedOnInit() = withDirectory { dir ->
        val doc = "drive:live.jpg"
        val payload = "live-payload".encodeToByteArray()
        ThumbnailCache(dir, minimumFree = { 0L }).use { cache ->
            assertTrue(cache.put(doc, 12L, 345L, "image/webp", ThumbnailCache.BUCKET_SMALL, payload))
        }

        val orphan = File(dir, "images/orphan-payload").apply { writeText("abandoned") }
        assertTrue(orphan.isFile)

        ThumbnailCache(dir, minimumFree = { 0L }).use { cache ->
            assertFalse(orphan.exists())
            assertArrayEquals(payload, readBytes(cache.open(doc, 12L, 345L, ThumbnailCache.BUCKET_SMALL)))
            assertEquals(1, File(dir, "images").listFiles()!!.size)
        }
    }

    @Test
    fun remoteDocumentsBlocksAliasTargetingThumbnailCacheDirectory() {
        val suffix = RandomUtils.generatePassword(16, RandomUtils.ASCII_ALPHANUMERIC)
        val remote = "testing.$suffix"
        val alias = "$remote-thumbs"
        val wrapper = "$remote-wrapper"
        val rootDir = File(appContext.cacheDir, remote).apply { mkdirs() }
        val ordinary = File(rootDir, "marker").apply { writeText("ordinary") }
        val resolver = appContext.contentResolver

        try {
            configureAlias(remote, rootDir.absolutePath)
            configureAlias(alias, ThumbnailCache.privateDirectory(appContext).path)
            configureAlias(wrapper, "$alias:")

            val registry = JSONObject(File(appContext.noBackupFilesDir, "document-roots.json").readText())
            val rootsUri = DocumentsContract.buildRootsUri(BuildConfig.DOCUMENTS_AUTHORITY)
            val columns = arrayOf(DocumentsContract.Root.COLUMN_ROOT_ID)
            val published = resolver.query(rootsUri, columns, null, null, null)!!.use { cursor ->
                cursor.asSequence().map { it.getString(0) }.toSet()
            }
            assertTrue(remote in published)
            for (name in listOf(alias, wrapper)) {
                assertFalse(name in published)
                val oldRoot = registry.getJSONArray(name).getString(0) + ":"
                val guess = docTreeUri(oldRoot, oldRoot + "index.db")
                assertThrows(SecurityException::class.java) {
                    resolver.openFileDescriptor(guess, "r")?.close()
                }
            }
            val rootDoc = listedRootId(remote)
            val ordinaryUri = DocumentsContract.buildDocumentUri(
                BuildConfig.DOCUMENTS_AUTHORITY,
                rootDoc + ordinary.name,
            )
            assertEquals(
                "ordinary",
                resolver.openInputStream(ordinaryUri)!!.bufferedReader().use { it.readText() },
            )
        } finally {
            if (wrapper in RcloneRpc.remoteNames) retryTimeout(10_000) { RcloneRpc.deleteRemote(wrapper) }
            if (alias in RcloneRpc.remoteNames) retryTimeout(10_000) { RcloneRpc.deleteRemote(alias) }
            if (remote in RcloneRpc.remoteNames) retryTimeout(10_000) { RcloneRpc.deleteRemote(remote) }
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun retiringRemoteAndClearSafePurgeAppThumbnailCache() {
        val suffix = RandomUtils.generatePassword(16, RandomUtils.ASCII_ALPHANUMERIC)
        val retiredRemote = "testing.$suffix-retired"
        val keptRemote = "testing.$suffix-kept"
        val retiredDir = File(appContext.cacheDir, retiredRemote).apply { mkdirs() }
        val keptDir = File(appContext.cacheDir, keptRemote).apply { mkdirs() }
        val bytes = "cached-thumb".encodeToByteArray()

        try {
            configureAlias(retiredRemote, retiredDir.absolutePath)
            configureAlias(keptRemote, keptDir.absolutePath)
            val retiredRoot = listedRootId(retiredRemote)
            val keptRoot = listedRootId(keptRemote)
            val retiredDoc = retiredRoot + "a.jpg"
            val keptDoc = keptRoot + "b.jpg"

            ThumbnailPrewarmStore.selectRoot(appContext, null)
            assertTrue(ThumbnailPrewarmStore.addRoot(appContext, retiredRoot))
            assertTrue(ThumbnailPrewarmStore.addRoot(appContext, keptRoot))
            ThumbnailPrewarmJob.enqueueContinuation(appContext, unmetered = false)
            assertEquals(listOf(retiredRoot, keptRoot), ThumbnailPrewarmStore.selectedRoots(appContext))
            assertTrue(ThumbnailPrewarmJob.pending(appContext))

            val cache = ThumbnailCache.get(appContext)
            assertTrue(cache.put(retiredDoc, 12L, 100L, "image/webp", ThumbnailCache.BUCKET_SMALL, bytes))
            assertTrue(cache.put(keptDoc, 12L, 100L, "image/webp", ThumbnailCache.BUCKET_SMALL, bytes))

            retryTimeout(10_000) { RcloneRpc.deleteRemote(retiredRemote) }
            assertFalse(cache.hasFresh(retiredDoc, 12L, 100L, ThumbnailCache.BUCKET_SMALL))
            assertTrue(cache.hasFresh(keptDoc, 12L, 100L, ThumbnailCache.BUCKET_SMALL))
            assertNotNull(ThumbnailCache.existing(appContext))
            assertEquals(listOf(keptRoot), ThumbnailPrewarmStore.selectedRoots(appContext))

            // Retiring the remaining remote clears the last pre-warm root and cancels pending jobs.
            retryTimeout(10_000) { RcloneRpc.deleteRemote(keptRemote) }
            assertTrue(ThumbnailPrewarmStore.selectedRoots(appContext).isEmpty())
            assertFalse(ThumbnailPrewarmJob.pending(appContext))
            assertFalse(cache.hasFresh(keptDoc, 12L, 100L, ThumbnailCache.BUCKET_SMALL))

            assertTrue(cache.put("other:c.jpg", 12L, 100L, "image/webp", ThumbnailCache.BUCKET_SMALL, bytes))
            PerformanceController.action("clearSafe")
            assertFalse(cache.hasFresh("other:c.jpg", 12L, 100L, ThumbnailCache.BUCKET_SMALL))
            assertEquals(0, cache.stats().count)
        } finally {
            ThumbnailPrewarmStore.selectRoot(appContext, null)
            ThumbnailPrewarmJob.cancel(appContext)
            if (retiredRemote in RcloneRpc.remoteNames) retryTimeout(10_000) { RcloneRpc.deleteRemote(retiredRemote) }
            if (keptRemote in RcloneRpc.remoteNames) retryTimeout(10_000) { RcloneRpc.deleteRemote(keptRemote) }
            retiredDir.deleteRecursively()
            keptDir.deleteRecursively()
            ThumbnailCache.existing(appContext)?.clear()
        }
    }
}
