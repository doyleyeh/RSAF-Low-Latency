/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Point
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.system.ErrnoException
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chiller3.rsaf.rclone.DEFAULT_SYNC_BATCH_BUDGET_MS
import com.chiller3.rsaf.rclone.DirectMediaThumbnailSource
import com.chiller3.rsaf.rclone.MAX_IMAGE_BYTES
import com.chiller3.rsaf.rclone.MAX_VIDEO_READ_BYTES
import com.chiller3.rsaf.rclone.MediaEntry
import com.chiller3.rsaf.rclone.MediaLibraryLockedException
import com.chiller3.rsaf.rclone.MediaPendingWriteException
import com.chiller3.rsaf.rclone.MediaThumbnailSource
import com.chiller3.rsaf.rclone.PendingDir
import com.chiller3.rsaf.rclone.RcloneRpc
import com.chiller3.rsaf.rclone.SyncBatchOutcome
import com.chiller3.rsaf.rclone.ThumbnailCache
import com.chiller3.rsaf.rclone.ThumbnailPrewarmCursor
import com.chiller3.rsaf.rclone.ThumbnailPrewarmJob
import com.chiller3.rsaf.rclone.ThumbnailPrewarmStatus
import com.chiller3.rsaf.rclone.ThumbnailPrewarmStore
import com.chiller3.rsaf.rclone.syncThumbnailLibraries
import com.chiller3.rsaf.rclone.syncThumbnailLibrary
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ThumbnailPrewarmTest {
    private val appContext: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun withTempDir(prefix: String, block: (File) -> Unit) {
        val dir = Files.createTempDirectory(appContext.cacheDir.toPath(), prefix).toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun dirEntry(doc: String): MediaEntry = MediaEntry(
        doc = doc,
        name = doc.substringAfter(':').substringAfterLast('/'),
        size = 0L,
        mode = OsConstants.S_IFDIR.toLong(),
        modTime = 100L,
    )

    private fun fileEntry(doc: String, size: Long = 1024L, modTime: Long = 200L): MediaEntry = MediaEntry(
        doc = doc,
        name = doc.substringAfter(':').substringAfterLast('/'),
        size = size,
        mode = OsConstants.S_IFREG.toLong(),
        modTime = modTime,
    )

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

    @Test
    fun skipsHiddenEntriesAndAudioWhileScanningBeyondDepthEight() = withTempDir("prewarm-tree-") { cacheDir ->
        val root = "drive:media"
        val tree = mutableMapOf<String, List<MediaEntry>>()

        // Depth 0 (root): hidden dir, hidden file, audio, image, video, and d1 dir.
        tree[root] = listOf(
            dirEntry("$root/.hidden"),
            fileEntry("$root/.dotfile.jpg"),
            fileEntry("$root/song.mp3"),
            fileEntry("$root/photo.jpg"),
            fileEntry("$root/clip.mp4"),
            dirEntry("$root/d1"),
        )
        tree["$root/.hidden"] = listOf(fileEntry("$root/.hidden/secret.jpg"))

        var current = "$root/d1"
        for (depth in 1..9) {
            val next = "$current/d${depth + 1}"
            tree[current] = listOf(
                fileEntry("$current/img_$depth.jpg"),
                dirEntry(next),
            )
            current = next
        }
        // Depth 10 directory must also be listed and processed now that there is no depth limit.
        val depth10Dir = current
        tree[depth10Dir] = listOf(fileEntry("$depth10Dir/img_10.jpg"))

        val listedDirs = mutableListOf<String>()
        val processedDocs = mutableListOf<String>()
        val source = object : MediaThumbnailSource {
            override fun listDirectory(dir: String): List<MediaEntry> {
                listedDirs += dir
                return tree[dir].orEmpty()
            }

            override fun generateThumbnail(
                entry: MediaEntry,
                mimeType: String,
                maxReadBytes: Long,
                check: () -> Unit,
                signal: CancellationSignal?,
            ): ByteArray {
                check()
                processedDocs += entry.doc
                return "thumb-${entry.name}".encodeToByteArray()
            }
        }

        ThumbnailCache(cacheDir, minimumFree = { 0L }).use { cache ->
            val outcome = syncThumbnailLibrary(
                cache = cache,
                root = root,
                source = source,
                resume = ThumbnailPrewarmCursor(),
                checkpoint = {},
                report = {},
                check = {},
                foregroundIdle = { true },
            )
            assertEquals(SyncBatchOutcome.COMPLETED, outcome)
            assertFalse("$root/.hidden" in listedDirs)
            assertTrue(depth10Dir in listedDirs)

            val expected = buildList {
                add("$root/clip.mp4")
                add("$root/photo.jpg")
                var path = "$root/d1"
                for (depth in 1..10) {
                    add("$path/img_$depth.jpg")
                    path = "$path/d${depth + 1}"
                }
            }

            assertEquals(expected, processedDocs)
            assertEquals(expected.size, cache.stats().count)
        }
    }

    @Test
    fun skipsOversizedImagesAndVideosExceedingReadCap() = withTempDir("prewarm-limits-") { cacheDir ->
        val root = "drive:media"
        val oversized = fileEntry("$root/a_oversized.jpg", size = 26L * 1024 * 1024)
        val bigVideo = fileEntry("$root/b_big_video.mp4", size = 100L * 1024 * 1024)
        val normalImage = fileEntry("$root/c_normal.jpg", size = 1L * 1024 * 1024)

        val opens = mutableListOf<Pair<String, Long>>()
        val source = object : MediaThumbnailSource {
            override fun listDirectory(dir: String): List<MediaEntry> =
                if (dir == root) listOf(oversized, bigVideo, normalImage) else emptyList()

            override fun generateThumbnail(
                entry: MediaEntry,
                mimeType: String,
                maxReadBytes: Long,
                check: () -> Unit,
                signal: CancellationSignal?,
            ): ByteArray {
                opens += entry.doc to maxReadBytes
                if (entry.doc == bigVideo.doc) {
                    assertEquals(MAX_VIDEO_READ_BYTES, maxReadBytes)
                    throw ErrnoException("RbDirectReader.readAt", OsConstants.EFBIG)
                }
                assertEquals(MAX_IMAGE_BYTES, maxReadBytes)
                return "normal-jpeg-thumb".encodeToByteArray()
            }
        }

        var lastStatus = ThumbnailPrewarmStatus()
        ThumbnailCache(cacheDir, minimumFree = { 0L }).use { cache ->
            val outcome = syncThumbnailLibrary(
                cache = cache,
                root = root,
                source = source,
                resume = ThumbnailPrewarmCursor(),
                checkpoint = {},
                report = { lastStatus = it },
                check = {},
                foregroundIdle = { true },
            )
            assertEquals(SyncBatchOutcome.COMPLETED, outcome)
            assertEquals(0, opens.count { it.first == oversized.doc })
            assertEquals(
                listOf(bigVideo.doc to MAX_VIDEO_READ_BYTES, normalImage.doc to MAX_IMAGE_BYTES),
                opens,
            )
            assertEquals(1, lastStatus.errors)
            assertFalse(lastStatus.cacheFull)
            assertTrue(cache.hasFresh(normalImage.doc, normalImage.size, normalImage.modTime, ThumbnailCache.BUCKET_LARGE))
            assertEquals(1, cache.stats().count)
        }
    }

    @Test
    fun stopsCleanlyWhenThumbnailCacheIsFullWithoutEvicting() = withTempDir("prewarm-full-") { cacheDir ->
        val root = "drive:media"
        val items = listOf("a.jpg", "b.jpg", "c.jpg").map { fileEntry("$root/$it", size = 1024L) }
        val payload = ByteArray(45) { 5 }

        val source = object : MediaThumbnailSource {
            override fun listDirectory(dir: String): List<MediaEntry> =
                if (dir == root) items else emptyList()

            override fun generateThumbnail(
                entry: MediaEntry,
                mimeType: String,
                maxReadBytes: Long,
                check: () -> Unit,
                signal: CancellationSignal?,
            ): ByteArray = payload.copyOf()
        }

        var lastStatus = ThumbnailPrewarmStatus()
        var cursor = ThumbnailPrewarmCursor(
            roots = listOf("other:media"),
            pendingDirs = listOf(PendingDir("other:media/sub")),
            processed = 1,
            total = 2,
            errors = 0,
        )
        ThumbnailCache(cacheDir, maxBytes = 100L, minimumFree = { 0L }).use { cache ->
            val outcome = syncThumbnailLibrary(
                cache = cache,
                root = root,
                source = source,
                resume = cursor,
                checkpoint = { cursor = it },
                report = { lastStatus = it },
                check = {},
                foregroundIdle = { true },
            )
            assertEquals(SyncBatchOutcome.COMPLETED, outcome)
            assertTrue(lastStatus.cacheFull)
            assertEquals(ThumbnailPrewarmCursor(), cursor)
            assertEquals(2, cache.stats().count)
            assertEquals(90L, cache.stats().bytes)
            assertTrue(cache.hasFresh(items[0].doc, items[0].size, items[0].modTime, ThumbnailCache.BUCKET_LARGE))
            assertTrue(cache.hasFresh(items[1].doc, items[1].size, items[1].modTime, ThumbnailCache.BUCKET_LARGE))
            assertFalse(cache.hasFresh(items[2].doc, items[2].size, items[2].modTime, ThumbnailCache.BUCKET_LARGE))
        }
    }

    @Test
    fun yieldsContinueAtSixMinuteBudgetAndResumesFromCursor() = withTempDir("prewarm-budget-") { cacheDir ->
        val root = "drive:media"
        val items = listOf("a.jpg", "b.jpg", "c.jpg").map { fileEntry("$root/$it", size = 2048L) }
        var now = 0L
        val generated = mutableListOf<String>()

        val source = object : MediaThumbnailSource {
            override fun listDirectory(dir: String): List<MediaEntry> =
                if (dir == root) items else emptyList()

            override fun generateThumbnail(
                entry: MediaEntry,
                mimeType: String,
                maxReadBytes: Long,
                check: () -> Unit,
                signal: CancellationSignal?,
            ): ByteArray {
                check()
                generated += entry.doc
                now += 200_000L
                return "thumb-${entry.name}".encodeToByteArray()
            }
        }

        ThumbnailCache(cacheDir, minimumFree = { 0L }).use { cache ->
            var cursor = ThumbnailPrewarmCursor()
            val first = syncThumbnailLibrary(
                cache = cache,
                root = root,
                source = source,
                resume = cursor,
                checkpoint = { cursor = it },
                report = {},
                check = {},
                batchBudgetMs = DEFAULT_SYNC_BATCH_BUDGET_MS,
                nowMillis = { now },
                foregroundIdle = { true },
            )
            assertEquals(SyncBatchOutcome.CONTINUE, first)
            assertEquals(2, cursor.processed)
            assertEquals(listOf(PendingDir(root, items[2].doc)), cursor.pendingDirs)
            assertEquals(listOf(items[0].doc, items[1].doc), generated)

            val second = syncThumbnailLibrary(
                cache = cache,
                root = root,
                source = source,
                resume = cursor,
                checkpoint = { cursor = it },
                report = {},
                check = {},
                batchBudgetMs = DEFAULT_SYNC_BATCH_BUDGET_MS,
                nowMillis = { now },
                foregroundIdle = { true },
            )
            assertEquals(SyncBatchOutcome.COMPLETED, second)
            assertEquals(ThumbnailPrewarmCursor(), cursor)
            assertEquals(items.map { it.doc }, generated)
            assertEquals(3, cache.stats().count)

            // Re-running with empty cursor must skip already-cached entries without re-downloading.
            val third = syncThumbnailLibrary(
                cache = cache,
                root = root,
                source = source,
                resume = ThumbnailPrewarmCursor(),
                checkpoint = {},
                report = {},
                check = {},
                batchBudgetMs = DEFAULT_SYNC_BATCH_BUDGET_MS,
                nowMillis = { now },
                foregroundIdle = { true },
            )
            assertEquals(SyncBatchOutcome.COMPLETED, third)
            assertEquals(3, generated.size)
        }
    }

    @Test
    fun directSourceGeneratesJpegThumbnailWithoutTouchingVfsCache() = withTempDir("prewarm-direct-") { tempDir ->
        val suffix = RandomUtils.generatePassword(16, RandomUtils.ASCII_ALPHANUMERIC)
        val remote = "testing.$suffix"
        val remoteDir = File(tempDir, "remote").apply { mkdirs() }
        val cacheDir = File(tempDir, "thumb-cache").apply { mkdirs() }

        val jpegFile = File(remoteDir, "sample.jpg")
        val bitmap = Bitmap.createBitmap(128, 96, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.rgb(32, 128, 224))
            FileOutputStream(jpegFile).use { out ->
                assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out))
            }
        } finally {
            bitmap.recycle()
        }

        try {
            configureAlias(remote, remoteDir.absolutePath)
            val rootDoc = listedRootId(remote)
            val expectedDoc = rootDoc + jpegFile.name

            val vfsRoot = File(appContext.filesDir, "rclone/vfs")
            val vfsMetaRoot = File(appContext.filesDir, "rclone/vfsMeta")
            fun matchingRemoteVfsDirs(root: File): List<File> =
                root.listFiles()?.filter {
                    it.name == remote || it.name == "!rsaf-alias-$remote" || it.name.contains(remote)
                }.orEmpty()
            fun assertNoRemoteVfsDirs(phase: String) {
                for (dir in listOf(vfsRoot, vfsMetaRoot)) {
                    for (candidate in listOf(remote, "!rsaf-alias-$remote")) {
                        assertFalse(
                            "$phase: unexpected VFS dir ${File(dir, candidate)}",
                            File(dir, candidate).exists(),
                        )
                    }
                    val matching = matchingRemoteVfsDirs(dir)
                    assertTrue("$phase: unexpected VFS dirs under $dir: $matching", matching.isEmpty())
                }
            }
            fun assertNoRemoteVfsFiles(phase: String) {
                for (dir in listOf(vfsRoot, vfsMetaRoot)) {
                    val candidates = (listOf(File(dir, remote), File(dir, "!rsaf-alias-$remote")) + matchingRemoteVfsDirs(dir))
                        .distinctBy { it.path }
                    val files = candidates.flatMap { candidate ->
                        if (candidate.exists()) candidate.walkTopDown().filter { it.isFile }.toList() else emptyList()
                    }
                    assertTrue("$phase: unexpected VFS cached files under $dir: $files", files.isEmpty())
                }
            }
            assertNoRemoteVfsDirs("Before pre-warm")

            val source = DirectMediaThumbnailSource(appContext, requireDriveReadFeatures = false)
            // Direct thumbnail generation via RbDocOpenDirectRead must not instantiate VFS or create VFS dirs.
            val directBytes = source.generateThumbnail(
                entry = MediaEntry(
                    doc = expectedDoc,
                    name = jpegFile.name,
                    size = jpegFile.length(),
                    mode = OsConstants.S_IFREG.toLong(),
                    modTime = jpegFile.lastModified(),
                ),
                mimeType = "image/jpeg",
                maxReadBytes = MAX_IMAGE_BYTES,
                check = {},
            )
            assertTrue(
                "Expected JPEG header from direct read",
                directBytes.size > 4 && directBytes[0] == 0xFF.toByte() && directBytes[1] == 0xD8.toByte(),
            )
            assertNoRemoteVfsDirs("After direct generateThumbnail")

            ThumbnailCache(cacheDir, minimumFree = { 0L }).use { cache ->
                val outcome = syncThumbnailLibrary(
                    cache = cache,
                    root = rootDoc,
                    source = source,
                    resume = ThumbnailPrewarmCursor(),
                    checkpoint = {},
                    report = {},
                    check = {},
                    foregroundIdle = { true },
                )
                assertEquals(SyncBatchOutcome.COMPLETED, outcome)
                assertEquals(1, cache.stats().count)

                val pfd = cache.open(expectedDoc, jpegFile.length(), jpegFile.lastModified(), ThumbnailCache.BUCKET_LARGE)
                assertNotNull("Expected cached thumbnail for $expectedDoc", pfd)
                val bytes = ParcelFileDescriptor.AutoCloseInputStream(requireNotNull(pfd)).use { it.readBytes() }
                assertTrue("Expected JPEG header", bytes.size > 4 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte())
                val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                assertNotNull("Cached bytes should decode as valid JPEG", decoded)
                try {
                    assertTrue(decoded.width > 0 && decoded.height > 0)
                } finally {
                    decoded.recycle()
                }
            }

            // listDirectory uses rbDocListDir (VFS dir cache), which may create empty namespace roots,
            // but direct pre-warm must never write any file payload or metadata into VFS cache.
            assertNoRemoteVfsFiles("After syncThumbnailLibrary")
        } finally {
            if (remote in RcloneRpc.remoteNames) {
                retryTimeout(10_000) { RcloneRpc.deleteRemote(remote) }
            }
        }
    }

    @Test
    fun continuationJobIdsAlternateAndCancelClearsBoth() {
        val scheduler = appContext.getSystemService(JobScheduler::class.java)
        try {
            ThumbnailPrewarmJob.cancel(appContext)
            assertFalse(ThumbnailPrewarmJob.pending(appContext))

            assertEquals(ThumbnailPrewarmJob.CONTINUATION_A, ThumbnailPrewarmJob.nextContinuationJobId(17294))
            assertEquals(ThumbnailPrewarmJob.CONTINUATION_A, ThumbnailPrewarmJob.nextContinuationJobId(17295))
            assertEquals(
                ThumbnailPrewarmJob.CONTINUATION_B,
                ThumbnailPrewarmJob.nextContinuationJobId(ThumbnailPrewarmJob.CONTINUATION_A),
            )
            assertEquals(
                ThumbnailPrewarmJob.CONTINUATION_A,
                ThumbnailPrewarmJob.nextContinuationJobId(ThumbnailPrewarmJob.CONTINUATION_B),
            )

            val firstId = ThumbnailPrewarmJob.enqueueContinuation(appContext, unmetered = false, currentJobId = 17294)
            assertEquals(ThumbnailPrewarmJob.CONTINUATION_A, firstId)
            assertNotNull(scheduler.getPendingJob(ThumbnailPrewarmJob.CONTINUATION_A))
            assertTrue(ThumbnailPrewarmJob.pending(appContext))

            val secondId = ThumbnailPrewarmJob.enqueueContinuation(appContext, unmetered = true, currentJobId = firstId)
            assertEquals(ThumbnailPrewarmJob.CONTINUATION_B, secondId)
            assertNotNull(scheduler.getPendingJob(ThumbnailPrewarmJob.CONTINUATION_B))
            assertTrue(ThumbnailPrewarmJob.pending(appContext))

            ThumbnailPrewarmJob.cancel(appContext)
            assertFalse(ThumbnailPrewarmJob.pending(appContext))
            assertEquals(null, scheduler.getPendingJob(ThumbnailPrewarmJob.CONTINUATION_A))
            assertEquals(null, scheduler.getPendingJob(ThumbnailPrewarmJob.CONTINUATION_B))
        } finally {
            ThumbnailPrewarmJob.cancel(appContext)
        }
    }

    @Test
    fun yieldsDuringDirectoryEnumerationAndResumesPendingDirsWithoutRelistingRoot() =
        withTempDir("prewarm-dir-resume-") { cacheDir ->
            val root = "drive:library"
            val sub1 = "$root/album1"
            val sub2 = "$root/album2"
            val sub3 = "$root/album3"
            val tree = mapOf(
                root to listOf(dirEntry(sub1), dirEntry(sub2), dirEntry(sub3)),
                sub1 to listOf(fileEntry("$sub1/1.jpg")),
                sub2 to listOf(fileEntry("$sub2/2.jpg")),
                sub3 to listOf(fileEntry("$sub3/3.jpg")),
            )

            var now = 0L
            val listed = mutableListOf<String>()
            val generated = mutableListOf<String>()
            val source = object : MediaThumbnailSource {
                override fun listDirectory(dir: String): List<MediaEntry> {
                    listed += dir
                    now += 200_000L
                    return tree[dir].orEmpty()
                }

                override fun generateThumbnail(
                    entry: MediaEntry,
                    mimeType: String,
                    maxReadBytes: Long,
                    check: () -> Unit,
                    signal: CancellationSignal?,
                ): ByteArray {
                    check()
                    generated += entry.doc
                    return "thumb-${entry.name}".encodeToByteArray()
                }
            }

            try {
                ThumbnailPrewarmStore.clearProgress(appContext)
                ThumbnailCache(cacheDir, minimumFree = { 0L }).use { cache ->
                    // Batch 1: root (200s) + album1 (200s) hits 360s budget before listing album2/album3.
                    val first = syncThumbnailLibrary(
                        cache = cache,
                        root = root,
                        source = source,
                        resume = ThumbnailPrewarmStore.readCursor(appContext),
                        checkpoint = { ThumbnailPrewarmStore.writeCursor(appContext, it) },
                        report = {},
                        check = {},
                        batchBudgetMs = DEFAULT_SYNC_BATCH_BUDGET_MS,
                        nowMillis = { now },
                        foregroundIdle = { true },
                    )
                    assertEquals(SyncBatchOutcome.CONTINUE, first)
                    assertEquals(listOf(root, sub1), listed)
                    assertTrue(generated.isEmpty())

                    val savedAfterFirst = ThumbnailPrewarmStore.readCursor(appContext)
                    assertEquals(listOf(root), savedAfterFirst.roots)
                    assertEquals(
                        listOf(PendingDir(sub1, "$sub1/1.jpg"), PendingDir(sub2), PendingDir(sub3)),
                        savedAfterFirst.pendingDirs,
                    )

                    // Batch 2: resumes directly at album1 (never re-lists root), generates 1.jpg,
                    // lists album2 (hits budget again before album3).
                    listed.clear()
                    val second = syncThumbnailLibrary(
                        cache = cache,
                        root = root,
                        source = source,
                        resume = savedAfterFirst,
                        checkpoint = { ThumbnailPrewarmStore.writeCursor(appContext, it) },
                        report = {},
                        check = {},
                        batchBudgetMs = DEFAULT_SYNC_BATCH_BUDGET_MS,
                        nowMillis = { now },
                        foregroundIdle = { true },
                    )
                    assertEquals(SyncBatchOutcome.CONTINUE, second)
                    assertFalse("Resume must not re-list root", root in listed)
                    assertEquals(listOf(sub1, sub2), listed)
                    assertEquals(listOf("$sub1/1.jpg"), generated)

                    // Batch 3: resumes album2, generates 2.jpg, lists album3 (200s + 200s >= 360s).
                    listed.clear()
                    val third = syncThumbnailLibrary(
                        cache = cache,
                        root = root,
                        source = source,
                        resume = ThumbnailPrewarmStore.readCursor(appContext),
                        checkpoint = { ThumbnailPrewarmStore.writeCursor(appContext, it) },
                        report = {},
                        check = {},
                        batchBudgetMs = DEFAULT_SYNC_BATCH_BUDGET_MS,
                        nowMillis = { now },
                        foregroundIdle = { true },
                    )
                    assertEquals(SyncBatchOutcome.CONTINUE, third)
                    assertFalse(root in listed)
                    assertFalse(sub1 in listed)
                    assertEquals(listOf(sub2, sub3), listed)
                    assertEquals(listOf("$sub1/1.jpg", "$sub2/2.jpg"), generated)

                    // Batch 4: finishes album3 without re-listing root, album1, or album2.
                    listed.clear()
                    val fourth = syncThumbnailLibrary(
                        cache = cache,
                        root = root,
                        source = source,
                        resume = ThumbnailPrewarmStore.readCursor(appContext),
                        checkpoint = { ThumbnailPrewarmStore.writeCursor(appContext, it) },
                        report = {},
                        check = {},
                        batchBudgetMs = DEFAULT_SYNC_BATCH_BUDGET_MS,
                        nowMillis = { now },
                        foregroundIdle = { true },
                    )
                    assertEquals(SyncBatchOutcome.COMPLETED, fourth)
                    assertEquals(listOf(sub3), listed)
                    assertEquals(listOf("$sub1/1.jpg", "$sub2/2.jpg", "$sub3/3.jpg"), generated)
                    assertTrue(ThumbnailPrewarmStore.readCursor(appContext).isEmpty)
                    assertEquals(3, cache.stats().count)
                }
            } finally {
                ThumbnailPrewarmStore.clearProgress(appContext)
            }
        }

    @Test
    fun concurrentForegroundFillDuringPrewarmNeverEvictsExistingThumbnails() =
        withTempDir("prewarm-race-") { cacheDir ->
            val root = "drive:media"
            val item = fileEntry("$root/bg.jpg", size = 1024L)

            ThumbnailCache(cacheDir, maxBytes = 100L, minimumFree = { 0L }).use { cache ->
                // Foreground already holds 40 bytes (cache still has 60 bytes free before pre-warm starts).
                val fg1 = ByteArray(40) { 1 }
                assertTrue(cache.put("drive:fg1.jpg", 10L, 100L, "image/webp", ThumbnailCache.BUCKET_SMALL, fg1))

                val source = object : MediaThumbnailSource {
                    override fun listDirectory(dir: String): List<MediaEntry> =
                        if (dir == root) listOf(item) else emptyList()

                    override fun generateThumbnail(
                        entry: MediaEntry,
                        mimeType: String,
                        maxReadBytes: Long,
                        check: () -> Unit,
                        signal: CancellationSignal?,
                    ): ByteArray {
                        // Simulate foreground browsing filling another 40 bytes while pre-warm decodes.
                        assertTrue(
                            cache.put(
                                "drive:fg2.jpg",
                                20L,
                                200L,
                                "image/webp",
                                ThumbnailCache.BUCKET_SMALL,
                                ByteArray(40) { 2 },
                            ),
                        )
                        return ByteArray(35) { 3 }
                    }
                }

                var lastStatus = ThumbnailPrewarmStatus()
                val outcome = syncThumbnailLibrary(
                    cache = cache,
                    root = root,
                    source = source,
                    resume = ThumbnailPrewarmCursor(),
                    checkpoint = {},
                    report = { lastStatus = it },
                    check = {},
                    foregroundIdle = { true },
                )

                assertEquals(SyncBatchOutcome.COMPLETED, outcome)
                assertTrue(lastStatus.cacheFull)
                assertEquals(0, lastStatus.errors)
                assertEquals(2, cache.stats().count)
                assertEquals(80L, cache.stats().bytes)
                assertTrue(cache.hasFresh("drive:fg1.jpg", 10L, 100L, ThumbnailCache.BUCKET_SMALL))
                assertTrue(cache.hasFresh("drive:fg2.jpg", 20L, 200L, ThumbnailCache.BUCKET_SMALL))
                assertFalse(cache.hasFresh(item.doc, item.size, item.modTime, ThumbnailCache.BUCKET_LARGE))
            }
        }

    @Test
    fun skipsVersionMismatchedDirectReadWithoutCachingStaleThumbnail() =
        withTempDir("prewarm-mismatch-") { tempDir ->
            val suffix = RandomUtils.generatePassword(16, RandomUtils.ASCII_ALPHANUMERIC)
            val remote = "testing.$suffix"
            val remoteDir = File(tempDir, "remote").apply { mkdirs() }
            val cacheDir = File(tempDir, "thumb-cache").apply { mkdirs() }

            val staleFile = File(remoteDir, "a_dirty.jpg")
            val cleanFile = File(remoteDir, "b_clean.jpg")
            for ((file, color) in listOf(staleFile to Color.RED, cleanFile to Color.BLUE)) {
                val bmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
                try {
                    bmp.eraseColor(color)
                    FileOutputStream(file).use { out ->
                        assertTrue(bmp.compress(Bitmap.CompressFormat.JPEG, 90, out))
                    }
                } finally {
                    bmp.recycle()
                }
            }

            try {
                configureAlias(remote, remoteDir.absolutePath)
                val rootDoc = listedRootId(remote)
                val realSource = DirectMediaThumbnailSource(appContext, requireDriveReadFeatures = false)

                // Simulate a VFS listing that reports a newer (size + 512) version than the
                // underlying direct backend object, while b_clean.jpg matches.
                val wrappedSource = object : MediaThumbnailSource {
                    override fun listDirectory(dir: String): List<MediaEntry> =
                        realSource.listDirectory(dir).map { entry ->
                            if (entry.name == staleFile.name) {
                                entry.copy(size = entry.size + 512L)
                            } else {
                                entry
                            }
                        }

                    override fun generateThumbnail(
                        entry: MediaEntry,
                        mimeType: String,
                        maxReadBytes: Long,
                        check: () -> Unit,
                        signal: CancellationSignal?,
                    ): ByteArray = realSource.generateThumbnail(entry, mimeType, maxReadBytes, check, signal)
                }

                // Direct call must reject the mismatched version with MediaPendingWriteException.
                var rejected = false
                try {
                    realSource.generateThumbnail(
                        entry = MediaEntry(
                            doc = rootDoc + staleFile.name,
                            name = staleFile.name,
                            size = staleFile.length() + 512L,
                            mode = OsConstants.S_IFREG.toLong(),
                            modTime = staleFile.lastModified(),
                        ),
                        mimeType = "image/jpeg",
                        maxReadBytes = MAX_IMAGE_BYTES,
                        check = {},
                    )
                } catch (_: MediaPendingWriteException) {
                    rejected = true
                }
                assertTrue("Expected MediaPendingWriteException for mismatched version", rejected)

                var lastStatus = ThumbnailPrewarmStatus()
                ThumbnailCache(cacheDir, minimumFree = { 0L }).use { cache ->
                    val outcome = syncThumbnailLibrary(
                        cache = cache,
                        root = rootDoc,
                        source = wrappedSource,
                        resume = ThumbnailPrewarmCursor(),
                        checkpoint = {},
                        report = { lastStatus = it },
                        check = {},
                        foregroundIdle = { true },
                    )
                    assertEquals(SyncBatchOutcome.COMPLETED, outcome)
                    assertEquals(0, lastStatus.errors)
                    assertEquals(1, cache.stats().count)
                    assertFalse(
                        cache.hasFresh(
                            rootDoc + staleFile.name,
                            staleFile.length() + 512L,
                            staleFile.lastModified(),
                            ThumbnailCache.BUCKET_LARGE,
                        ),
                    )
                    assertTrue(
                        cache.hasFresh(
                            rootDoc + cleanFile.name,
                            cleanFile.length(),
                            cleanFile.lastModified(),
                            ThumbnailCache.BUCKET_LARGE,
                        ),
                    )
                }
            } finally {
                if (remote in RcloneRpc.remoteNames) {
                    retryTimeout(10_000) { RcloneRpc.deleteRemote(remote) }
                }
            }
        }

    @Test
    fun smallThumbnailRequestReusesPrewarmedLargeThumbnailWithoutVfs() =
        withTempDir("prewarm-small-hit-") { tempDir ->
            val suffix = RandomUtils.generatePassword(16, RandomUtils.ASCII_ALPHANUMERIC)
            val remote = "testing.$suffix"
            val remoteDir = File(tempDir, "remote").apply { mkdirs() }
            val jpegFile = File(remoteDir, "gallery.jpg")
            val bitmap = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(Color.rgb(40, 180, 90))
                FileOutputStream(jpegFile).use { out ->
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out))
                }
            } finally {
                bitmap.recycle()
            }

            try {
                configureAlias(remote, remoteDir.absolutePath)
                val rootDoc = listedRootId(remote)
                val expectedDoc = rootDoc + jpegFile.name
                val cache = ThumbnailCache.get(appContext)
                val source = DirectMediaThumbnailSource(appContext, requireDriveReadFeatures = false)

                val outcome = syncThumbnailLibrary(
                    cache = cache,
                    root = rootDoc,
                    source = source,
                    resume = ThumbnailPrewarmCursor(),
                    checkpoint = {},
                    report = {},
                    check = {},
                    foregroundIdle = { true },
                )
                assertEquals(SyncBatchOutcome.COMPLETED, outcome)
                assertTrue(
                    cache.hasFresh(expectedDoc, jpegFile.length(), jpegFile.lastModified(), ThumbnailCache.BUCKET_LARGE),
                )
                assertFalse(
                    cache.hasFresh(expectedDoc, jpegFile.length(), jpegFile.lastModified(), ThumbnailCache.BUCKET_SMALL),
                )

                val docUri = DocumentsContract.buildDocumentUri(BuildConfig.DOCUMENTS_AUTHORITY, expectedDoc)
                val smallThumb = DocumentsContract.getDocumentThumbnail(
                    appContext.contentResolver,
                    docUri,
                    Point(128, 128),
                    null,
                )
                assertNotNull("Expected 128x128 request to reuse pre-warmed 512px thumbnail", smallThumb)
                try {
                    assertTrue(smallThumb!!.width > 0 && smallThumb.height > 0)
                } finally {
                    smallThumb?.recycle()
                }

                // Reusing BUCKET_LARGE must not regenerate a BUCKET_SMALL entry or touch VFS cache files.
                assertFalse(
                    cache.hasFresh(expectedDoc, jpegFile.length(), jpegFile.lastModified(), ThumbnailCache.BUCKET_SMALL),
                )
                val vfsRoot = File(appContext.filesDir, "rclone/vfs")
                val vfsMetaRoot = File(appContext.filesDir, "rclone/vfsMeta")
                for (dir in listOf(vfsRoot, vfsMetaRoot)) {
                    val files = dir.listFiles()
                        ?.filter { it.name.contains(remote) }
                        ?.flatMap { it.walkTopDown().filter { f -> f.isFile }.toList() }
                        .orEmpty()
                    assertTrue("Expected zero VFS cached files under $dir, found $files", files.isEmpty())
                }
            } finally {
                if (remote in RcloneRpc.remoteNames) {
                    retryTimeout(10_000) { RcloneRpc.deleteRemote(remote) }
                }
                ThumbnailCache.existing(appContext)?.clear()
            }
        }

    @Test
    fun multiRootPrewarmScansOnlySelectedFoldersSkipsUnselectedAndResumesAcrossRoots() =
        withTempDir("prewarm-multi-root-") { cacheDir ->
            val photos = "crypt:Photos"
            val videos = "crypt:Videos"
            val ehViewer = "crypt:EhViewer"
            val tree = mapOf(
                "crypt:" to listOf(dirEntry(photos), dirEntry(videos), dirEntry(ehViewer)),
                photos to listOf(fileEntry("$photos/p1.jpg"), fileEntry("$photos/p2.jpg")),
                videos to listOf(fileEntry("$videos/v1.mp4")),
                ehViewer to listOf(fileEntry("$ehViewer/manga_0001.jpg")),
            )

            var now = 0L
            val listed = mutableListOf<String>()
            val generated = mutableListOf<String>()
            val source = object : MediaThumbnailSource {
                override fun listDirectory(dir: String): List<MediaEntry> {
                    listed += dir
                    return tree[dir].orEmpty()
                }

                override fun generateThumbnail(
                    entry: MediaEntry,
                    mimeType: String,
                    maxReadBytes: Long,
                    check: () -> Unit,
                    signal: CancellationSignal?,
                ): ByteArray {
                    check()
                    generated += entry.doc
                    now += 200_000L
                    return "thumb-${entry.name}".encodeToByteArray()
                }
            }

            try {
                ThumbnailPrewarmStore.selectRoot(appContext, null)
                assertTrue(ThumbnailPrewarmStore.addRoot(appContext, photos))
                assertFalse(ThumbnailPrewarmStore.addRoot(appContext, photos))
                assertTrue(ThumbnailPrewarmStore.addRoot(appContext, videos))
                val selected = ThumbnailPrewarmStore.selectedRoots(appContext)
                assertEquals(listOf(photos, videos), selected)

                ThumbnailCache(cacheDir, minimumFree = { 0L }).use { cache ->
                    val first = syncThumbnailLibraries(
                        cache = cache,
                        roots = selected,
                        source = source,
                        resume = ThumbnailPrewarmStore.readCursor(appContext),
                        checkpoint = { ThumbnailPrewarmStore.writeCursor(appContext, it) },
                        report = {},
                        check = {},
                        batchBudgetMs = DEFAULT_SYNC_BATCH_BUDGET_MS,
                        nowMillis = { now },
                        foregroundIdle = { true },
                    )
                    assertEquals(SyncBatchOutcome.CONTINUE, first)
                    assertFalse("Unselected EhViewer folder must never be listed", ehViewer in listed)
                    assertEquals(listOf("$photos/p1.jpg", "$photos/p2.jpg"), generated)

                    listed.clear()
                    val second = syncThumbnailLibraries(
                        cache = cache,
                        roots = selected,
                        source = source,
                        resume = ThumbnailPrewarmStore.readCursor(appContext),
                        checkpoint = { ThumbnailPrewarmStore.writeCursor(appContext, it) },
                        report = {},
                        check = {},
                        batchBudgetMs = DEFAULT_SYNC_BATCH_BUDGET_MS,
                        nowMillis = { now },
                        foregroundIdle = { true },
                    )
                    assertEquals(SyncBatchOutcome.COMPLETED, second)
                    assertFalse("Finished Photos root must not be re-listed on resume", photos in listed)
                    assertFalse("Unselected EhViewer folder must never be listed", ehViewer in listed)
                    assertEquals(listOf(videos), listed)
                    assertEquals(listOf("$photos/p1.jpg", "$photos/p2.jpg", "$videos/v1.mp4"), generated)
                    assertEquals(3, cache.stats().count)
                }

                assertTrue(ThumbnailPrewarmStore.removeRoot(appContext, photos))
                assertEquals(listOf(videos), ThumbnailPrewarmStore.selectedRoots(appContext))
                assertTrue(ThumbnailPrewarmStore.removeRoot(appContext, videos))
                assertTrue(ThumbnailPrewarmStore.selectedRoots(appContext).isEmpty())
            } finally {
                ThumbnailPrewarmStore.selectRoot(appContext, null)
            }
        }

    @Test
    fun lockedRemoteDefersOnlyLockedFolderWhileScanningOtherReadableFolders() =
        withTempDir("prewarm-locked-mixed-") { cacheDir ->
            val privateRoot = "private:Vault"
            val publicRoot = "public:Album"
            val tree = mapOf(
                privateRoot to listOf(fileEntry("$privateRoot/secret.jpg")),
                publicRoot to listOf(fileEntry("$publicRoot/open.jpg")),
            )

            var privateLocked = true
            val listed = mutableListOf<String>()
            val generated = mutableListOf<String>()
            val source = object : MediaThumbnailSource {
                override fun listDirectory(dir: String): List<MediaEntry> {
                    listed += dir
                    if (dir.startsWith("private:") && privateLocked) {
                        throw MediaLibraryLockedException()
                    }
                    return tree[dir].orEmpty()
                }

                override fun generateThumbnail(
                    entry: MediaEntry,
                    mimeType: String,
                    maxReadBytes: Long,
                    check: () -> Unit,
                    signal: CancellationSignal?,
                ): ByteArray {
                    check()
                    generated += entry.doc
                    return "thumb-${entry.name}".encodeToByteArray()
                }
            }

            ThumbnailCache(cacheDir, minimumFree = { 0L }).use { cache ->
                var cursor = ThumbnailPrewarmCursor()
                var threwLocked = false
                try {
                    syncThumbnailLibraries(
                        cache = cache,
                        roots = listOf(privateRoot, publicRoot),
                        source = source,
                        resume = cursor,
                        checkpoint = { cursor = it },
                        report = {},
                        check = {},
                        foregroundIdle = { true },
                    )
                } catch (_: MediaLibraryLockedException) {
                    threwLocked = true
                }
                assertTrue("Expected MediaLibraryLockedException to defer locked folder", threwLocked)
                assertEquals(listOf("$publicRoot/open.jpg"), generated)
                assertTrue(cache.hasFresh("$publicRoot/open.jpg", 1024L, 200L, ThumbnailCache.BUCKET_LARGE))
                assertEquals(listOf(PendingDir(privateRoot)), cursor.pendingDirs)

                // Once unlocked, retry scans ONLY the deferred private folder without re-listing publicRoot.
                privateLocked = false
                listed.clear()
                val second = syncThumbnailLibraries(
                    cache = cache,
                    roots = listOf(privateRoot, publicRoot),
                    source = source,
                    resume = cursor,
                    checkpoint = { cursor = it },
                    report = {},
                    check = {},
                    foregroundIdle = { true },
                )
                assertEquals(SyncBatchOutcome.COMPLETED, second)
                assertEquals(listOf(privateRoot), listed)
                assertEquals(listOf("$publicRoot/open.jpg", "$privateRoot/secret.jpg"), generated)
                assertEquals(2, cache.stats().count)
                assertTrue(cursor.isEmpty)
            }
        }

    @Test
    fun overlappingParentAndChildRootsScanChildOnlyOnceWithoutDoubleCounting() =
        withTempDir("prewarm-overlap-") { cacheDir ->
            val parent = "drive:Photos"
            val child = "$parent/Day"
            val tree = mapOf(
                parent to listOf(dirEntry(child), fileEntry("$parent/root.jpg")),
                child to listOf(fileEntry("$child/day1.jpg")),
            )

            val listed = mutableListOf<String>()
            val generated = mutableListOf<String>()
            val source = object : MediaThumbnailSource {
                override fun listDirectory(dir: String): List<MediaEntry> {
                    listed += dir
                    return tree[dir].orEmpty()
                }

                override fun generateThumbnail(
                    entry: MediaEntry,
                    mimeType: String,
                    maxReadBytes: Long,
                    check: () -> Unit,
                    signal: CancellationSignal?,
                ): ByteArray {
                    check()
                    generated += entry.doc
                    return "thumb-${entry.name}".encodeToByteArray()
                }
            }

            var lastStatus = ThumbnailPrewarmStatus()
            ThumbnailCache(cacheDir, minimumFree = { 0L }).use { cache ->
                val outcome = syncThumbnailLibraries(
                    cache = cache,
                    roots = listOf(parent, child),
                    source = source,
                    resume = ThumbnailPrewarmCursor(),
                    checkpoint = {},
                    report = { lastStatus = it },
                    check = {},
                    foregroundIdle = { true },
                )
                assertEquals(SyncBatchOutcome.COMPLETED, outcome)
                assertEquals(1, listed.count { it == child })
                assertEquals(listOf("$parent/root.jpg", "$child/day1.jpg"), generated)
                assertEquals(2, lastStatus.processed)
                assertEquals(2, lastStatus.total)
                assertEquals(2, cache.stats().count)
            }
        }

    @Test
    fun lockedMidFolderThenBudgetYieldPreservesEachFolderCursorAndScansDepthNine() =
        withTempDir("prewarm-locked-depth9-") { cacheDir ->
            val privateRoot = "private:AlbumA"
            val publicRoot = "public:AlbumB"
            val tree = mutableMapOf<String, List<MediaEntry>>()

            // Private Album A: a1.jpg, a2.jpg, plus a 9-level deep nested image deep.jpg (3 images).
            tree[privateRoot] = listOf(
                fileEntry("$privateRoot/a1.jpg"),
                fileEntry("$privateRoot/a2.jpg"),
                dirEntry("$privateRoot/d1"),
            )
            var nested = "$privateRoot/d1"
            for (depth in 1..8) {
                val next = "$nested/d${depth + 1}"
                tree[nested] = listOf(dirEntry(next))
                nested = next
            }
            val depth9Image = "$nested/deep.jpg"
            tree[nested] = listOf(fileEntry(depth9Image))

            // Public Album B: b1.jpg, b2.jpg (2 images). Total = 5 unique images.
            tree[publicRoot] = listOf(
                fileEntry("$publicRoot/b1.jpg"),
                fileEntry("$publicRoot/b2.jpg"),
            )

            var privateLocked = false
            var now = 0L
            val generated = mutableListOf<String>()
            val source = object : MediaThumbnailSource {
                override fun listDirectory(dir: String): List<MediaEntry> {
                    if (dir.startsWith("private:") && privateLocked) {
                        throw MediaLibraryLockedException()
                    }
                    return tree[dir].orEmpty()
                }

                override fun generateThumbnail(
                    entry: MediaEntry,
                    mimeType: String,
                    maxReadBytes: Long,
                    check: () -> Unit,
                    signal: CancellationSignal?,
                ): ByteArray {
                    check()
                    if (entry.doc == "$privateRoot/a2.jpg" && privateLocked) {
                        throw MediaLibraryLockedException()
                    }
                    generated += entry.doc
                    // Lock private album immediately after finishing a1.jpg.
                    if (entry.doc == "$privateRoot/a1.jpg") {
                        privateLocked = true
                    }
                    // Exhaust batch budget right after public album's b1.jpg.
                    if (entry.doc == "$publicRoot/b1.jpg") {
                        now += DEFAULT_SYNC_BATCH_BUDGET_MS
                    }
                    return "thumb-${entry.name}".encodeToByteArray()
                }
            }

            try {
                ThumbnailPrewarmStore.clearProgress(appContext)
                var lastStatus = ThumbnailPrewarmStatus()
                ThumbnailCache(cacheDir, minimumFree = { 0L }).use { cache ->
                    // Batch 1: A processes a1.jpg -> locks on a2.jpg -> switches to B -> processes b1.jpg -> yields at budget.
                    val first = syncThumbnailLibraries(
                        cache = cache,
                        roots = listOf(privateRoot, publicRoot),
                        source = source,
                        resume = ThumbnailPrewarmStore.readCursor(appContext),
                        checkpoint = { ThumbnailPrewarmStore.writeCursor(appContext, it) },
                        report = { lastStatus = it },
                        check = {},
                        batchBudgetMs = DEFAULT_SYNC_BATCH_BUDGET_MS,
                        nowMillis = { now },
                        foregroundIdle = { true },
                    )
                    assertEquals(SyncBatchOutcome.CONTINUE, first)
                    assertEquals(listOf("$privateRoot/a1.jpg", "$publicRoot/b1.jpg"), generated)

                    val saved1 = ThumbnailPrewarmStore.readCursor(appContext)
                    assertTrue(PendingDir(publicRoot, "$publicRoot/b2.jpg") in saved1.pendingDirs)
                    assertTrue(PendingDir(privateRoot, "$privateRoot/a2.jpg") in saved1.pendingDirs)

                    // Batch 2 (still locked): B finishes b2.jpg; private dirs remain deferred with exact resume point.
                    var threwLocked = false
                    try {
                        syncThumbnailLibraries(
                            cache = cache,
                            roots = listOf(privateRoot, publicRoot),
                            source = source,
                            resume = saved1,
                            checkpoint = { ThumbnailPrewarmStore.writeCursor(appContext, it) },
                            report = { lastStatus = it },
                            check = {},
                            batchBudgetMs = DEFAULT_SYNC_BATCH_BUDGET_MS,
                            nowMillis = { now },
                            foregroundIdle = { true },
                        )
                    } catch (_: MediaLibraryLockedException) {
                        threwLocked = true
                    }
                    assertTrue(threwLocked)
                    assertEquals(listOf("$privateRoot/a1.jpg", "$publicRoot/b1.jpg", "$publicRoot/b2.jpg"), generated)

                    val saved2 = ThumbnailPrewarmStore.readCursor(appContext)
                    assertTrue(PendingDir(privateRoot, "$privateRoot/a2.jpg") in saved2.pendingDirs)

                    // Batch 3 (unlocked after simulated restart): A resumes at a2.jpg (never re-processing a1.jpg)
                    // and walks down to depth-9 deep.jpg.
                    privateLocked = false
                    val third = syncThumbnailLibraries(
                        cache = cache,
                        roots = listOf(privateRoot, publicRoot),
                        source = source,
                        resume = saved2,
                        checkpoint = { ThumbnailPrewarmStore.writeCursor(appContext, it) },
                        report = { lastStatus = it },
                        check = {},
                        batchBudgetMs = DEFAULT_SYNC_BATCH_BUDGET_MS,
                        nowMillis = { now },
                        foregroundIdle = { true },
                    )
                    assertEquals(SyncBatchOutcome.COMPLETED, third)
                    assertEquals(5, cache.stats().count)
                    assertEquals(5, lastStatus.processed)
                    assertEquals(5, lastStatus.total)
                    assertEquals(0, lastStatus.errors)
                    assertEquals(1, generated.count { it == "$privateRoot/a1.jpg" })
                    assertTrue(depth9Image in generated)
                    assertTrue(cache.hasFresh(depth9Image, 1024L, 200L, ThumbnailCache.BUCKET_LARGE))
                    assertTrue(ThumbnailPrewarmStore.readCursor(appContext).isEmpty)
                }
            } finally {
                ThumbnailPrewarmStore.clearProgress(appContext)
            }
        }

    @Test
    fun removingOneRootWhileActivePreservesAutomaticAndManualJobConstraints() {
        val scheduler = appContext.getSystemService(JobScheduler::class.java)
        try {
            ThumbnailPrewarmJob.cancel(appContext)
            ThumbnailPrewarmStore.selectRoot(appContext, null)
            assertTrue(ThumbnailPrewarmStore.addRoot(appContext, "drive:A"))
            assertTrue(ThumbnailPrewarmStore.addRoot(appContext, "drive:B"))

            // 1. When idle, removing A must NOT enqueue any manual or continuation job for B.
            ThumbnailPrewarmJob.removeRoot(appContext, "drive:A")
            assertEquals(listOf("drive:B"), ThumbnailPrewarmStore.selectedRoots(appContext))
            assertFalse(ThumbnailPrewarmJob.pending(appContext))

            // 2. When an AUTOMATIC (unmetered + battery-not-low) continuation is pending,
            // removing A must reschedule B with the SAME unmetered + battery-not-low constraints.
            assertTrue(ThumbnailPrewarmStore.addRoot(appContext, "drive:A"))
            ThumbnailPrewarmJob.enqueueContinuation(appContext, unmetered = true)
            assertTrue(ThumbnailPrewarmJob.pending(appContext))

            ThumbnailPrewarmJob.removeRoot(appContext, "drive:A")
            assertEquals(listOf("drive:B"), ThumbnailPrewarmStore.selectedRoots(appContext))
            assertEquals(null, scheduler.getPendingJob(17294))
            val autoJob = scheduler.getPendingJob(ThumbnailPrewarmJob.CONTINUATION_A)
                ?: scheduler.getPendingJob(ThumbnailPrewarmJob.CONTINUATION_B)
            assertNotNull("Expected unmetered continuation job for remaining root B", autoJob)
            assertEquals(JobInfo.NETWORK_TYPE_UNMETERED, autoJob!!.networkType)
            assertTrue("Expected automatic continuation to require battery not low", autoJob.isRequireBatteryNotLow)

            // 3. When a MANUAL (any-network) pre-warm is pending, removing A must keep manual constraints.
            ThumbnailPrewarmJob.cancel(appContext)
            assertTrue(ThumbnailPrewarmStore.addRoot(appContext, "drive:A"))
            ThumbnailPrewarmJob.enqueue(appContext)
            assertNotNull(scheduler.getPendingJob(17294))

            ThumbnailPrewarmJob.removeRoot(appContext, "drive:A")
            assertEquals(listOf("drive:B"), ThumbnailPrewarmStore.selectedRoots(appContext))
            val manualJob = scheduler.getPendingJob(17294)
            assertNotNull("Expected manual job for remaining root B", manualJob)
            assertEquals(JobInfo.NETWORK_TYPE_ANY, manualJob!!.networkType)
            assertFalse(manualJob.isRequireBatteryNotLow)

            // 4. Removing the last root cancels all scheduled jobs including periodic.
            ThumbnailPrewarmJob.removeRoot(appContext, "drive:B")
            assertTrue(ThumbnailPrewarmStore.selectedRoots(appContext).isEmpty())
            assertFalse(ThumbnailPrewarmJob.pending(appContext))
            assertEquals(null, scheduler.getPendingJob(17294))
            assertEquals(null, scheduler.getPendingJob(17295))
            assertEquals(null, scheduler.getPendingJob(ThumbnailPrewarmJob.CONTINUATION_A))
            assertEquals(null, scheduler.getPendingJob(ThumbnailPrewarmJob.CONTINUATION_B))
        } finally {
            ThumbnailPrewarmJob.cancel(appContext)
            ThumbnailPrewarmStore.selectRoot(appContext, null)
        }
    }
}
