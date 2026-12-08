/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Point
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chiller3.rsaf.rclone.ImagePrefetch
import com.chiller3.rsaf.rclone.RcloneRpc
import com.chiller3.rsaf.rclone.ThumbnailCache
import com.chiller3.rsaf.rclone.ThumbnailPipeline
import com.chiller3.rsaf.rclone.Thumbnailer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class ThumbnailPipelineTest {
    private val appContext: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun Cursor.asSequence() = generateSequence(seed = takeIf { it.moveToFirst() }) {
        takeIf { it.moveToNext() }
    }

    private fun <R> retryTimeout(timeoutMs: Long, intervalMs: Long = 50, block: () -> R): R {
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

    private fun querySizeAndModTime(uri: Uri): Pair<Long, Long> {
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        appContext.contentResolver.query(uri, columns, null, null, null)!!.use { cursor ->
            assertTrue(cursor.moveToFirst())
            return cursor.getLong(0) to cursor.getLong(1)
        }
    }

    private fun readThumbnailMeta(publicDocId: String, bucket: Int): Pair<Long, String>? {
        val dbFile = File(ThumbnailCache.privateDirectory(appContext), "index.db")
        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery(
                "SELECT atime, payload FROM thumbnails WHERE doc=? AND bucket=?",
                arrayOf(publicDocId, bucket.toString()),
            ).use { cursor ->
                if (!cursor.moveToFirst()) return null
                return cursor.getLong(0) to cursor.getString(1)
            }
        }
    }

    private fun readBytes(fd: ParcelFileDescriptor?): ByteArray =
        ParcelFileDescriptor.AutoCloseInputStream(requireNotNull(fd)).use { it.readBytes() }

    private fun createPngBytes(width: Int, height: Int, color: Int, stripeColor: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(color)
            val paint = Paint().apply { this.color = stripeColor }
            canvas.drawRect(0f, 0f, (width / 2).toFloat(), height.toFloat(), paint)
            return ByteArrayOutputStream().use { out ->
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                out.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun videoThumbnailTimesFallBackFromEarlyToMidToZero() {
        assertEquals(
            listOf(5_000_000L, 60_000_000L, 0L),
            Thumbnailer.videoThumbnailTimesUs(120_000L),
        )
        assertEquals(
            listOf(2_000_000L, 10_000_000L, 0L),
            Thumbnailer.videoThumbnailTimesUs(20_000L),
        )
        assertEquals(
            listOf(0L),
            Thumbnailer.videoThumbnailTimesUs(0L),
        )
        assertEquals(
            listOf(0L),
            Thumbnailer.videoThumbnailTimesUs(-5_000L),
        )
    }

    @Test
    fun deduplicatesAndCancelsOnlyWhenAllWaitersCancel() {
        val pipeline = ThumbnailPipeline(concurrency = 2, foregroundIdle = { true })
        try {
            val key1 = ThumbnailPipeline.Key("drive:a.jpg", 100L, 1000L, ThumbnailCache.BUCKET_SMALL)
            val expected = "jpeg-payload".encodeToByteArray()
            val calls = AtomicInteger(0)
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val sharedSignalRef = AtomicReference<CancellationSignal>()

            val gen: (CancellationSignal) -> ByteArray = { sharedSignal ->
                calls.incrementAndGet()
                sharedSignalRef.set(sharedSignal)
                started.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
                sharedSignal.throwIfCanceled()
                expected
            }

            val sig1 = CancellationSignal()
            val sig2 = CancellationSignal()
            val err1 = AtomicReference<Throwable?>()
            val res2 = AtomicReference<ByteArray?>()
            val err2 = AtomicReference<Throwable?>()
            val done1 = CountDownLatch(1)
            val done2 = CountDownLatch(1)

            val t1 = Thread {
                try {
                    pipeline.submit(key1, sig1, gen)
                } catch (t: Throwable) {
                    err1.set(t)
                } finally {
                    done1.countDown()
                }
            }
            val t2 = Thread {
                try {
                    res2.set(pipeline.submit(key1, sig2, gen))
                } catch (t: Throwable) {
                    err2.set(t)
                } finally {
                    done2.countDown()
                }
            }

            t1.start()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            t2.start()
            retryTimeout(5_000, intervalMs = 10) {
                assertTrue(t2.state == Thread.State.WAITING || t2.state == Thread.State.TIMED_WAITING)
            }
            assertEquals(1, calls.get())

            // Canceling only waiter 1 must fail waiter 1 without canceling the shared work.
            sig1.cancel()
            assertTrue(done1.await(5, TimeUnit.SECONDS))
            assertTrue(err1.get() is OperationCanceledException)
            assertFalse(requireNotNull(sharedSignalRef.get()).isCanceled)

            // Releasing the latch completes waiter 2 with the generated bytes.
            release.countDown()
            assertTrue(done2.await(5, TimeUnit.SECONDS))
            assertNull(err2.get())
            assertArrayEquals(expected, res2.get())
            assertEquals(1, calls.get())

            // Now verify that canceling ALL waiters cancels the shared signal.
            val key2 = ThumbnailPipeline.Key("drive:b.jpg", 200L, 2000L, ThumbnailCache.BUCKET_SMALL)
            val calls2 = AtomicInteger(0)
            val started2 = CountDownLatch(1)
            val release2 = CountDownLatch(1)
            val sharedSignalRef2 = AtomicReference<CancellationSignal>()

            val gen2: (CancellationSignal) -> ByteArray = { sharedSignal ->
                calls2.incrementAndGet()
                sharedSignalRef2.set(sharedSignal)
                started2.countDown()
                release2.await(5, TimeUnit.SECONDS)
                sharedSignal.throwIfCanceled()
                expected
            }

            val sig3 = CancellationSignal()
            val sig4 = CancellationSignal()
            val err3 = AtomicReference<Throwable?>()
            val err4 = AtomicReference<Throwable?>()
            val done3 = CountDownLatch(1)
            val done4 = CountDownLatch(1)

            val t3 = Thread {
                try {
                    pipeline.submit(key2, sig3, gen2)
                } catch (t: Throwable) {
                    err3.set(t)
                } finally {
                    done3.countDown()
                }
            }
            val t4 = Thread {
                try {
                    pipeline.submit(key2, sig4, gen2)
                } catch (t: Throwable) {
                    err4.set(t)
                } finally {
                    done4.countDown()
                }
            }

            try {
                t3.start()
                assertTrue(started2.await(5, TimeUnit.SECONDS))
                t4.start()
                retryTimeout(5_000, intervalMs = 10) {
                    assertTrue(t4.state == Thread.State.WAITING || t4.state == Thread.State.TIMED_WAITING)
                }
                assertEquals(1, calls2.get())

                sig3.cancel()
                assertTrue(done3.await(5, TimeUnit.SECONDS))
                assertTrue(err3.get() is OperationCanceledException)
                assertFalse(requireNotNull(sharedSignalRef2.get()).isCanceled)

                sig4.cancel()
                assertTrue(done4.await(5, TimeUnit.SECONDS))
                assertTrue(err4.get() is OperationCanceledException)
                assertTrue(requireNotNull(sharedSignalRef2.get()).isCanceled)
                assertEquals(1, calls2.get())
            } finally {
                release2.countDown()
            }
        } finally {
            pipeline.shutdown()
        }
    }

    @Test
    fun yieldsToForegroundReadsUpToBoundedCap() {
        val boundedPipeline = ThumbnailPipeline(
            concurrency = 2,
            foregroundIdle = { false },
            maxYieldWaitMs = 150L,
        )
        try {
            val key = ThumbnailPipeline.Key("drive:yield.jpg", 10L, 100L, ThumbnailCache.BUCKET_SMALL)
            val payload = "yielded-ok".encodeToByteArray()
            val submitAt = SystemClock.elapsedRealtime()
            var startedAt = 0L

            val result = boundedPipeline.submit(key, null) {
                startedAt = SystemClock.elapsedRealtime()
                payload
            }

            val waitedMs = startedAt - submitAt
            assertArrayEquals(payload, result)
            assertTrue("Expected yield wait >= 120ms, got ${waitedMs}ms", waitedMs >= 120L)
            assertTrue("Expected bounded yield wait < 2000ms, got ${waitedMs}ms", waitedMs < 2_000L)
        } finally {
            boundedPipeline.shutdown()
        }

        val cancelPipeline = ThumbnailPipeline(
            concurrency = 2,
            foregroundIdle = { false },
            maxYieldWaitMs = 5_000L,
        )
        try {
            val key = ThumbnailPipeline.Key("drive:yield-cancel.jpg", 10L, 100L, ThumbnailCache.BUCKET_SMALL)
            val signal = CancellationSignal()
            val generated = AtomicBoolean(false)
            val start = SystemClock.elapsedRealtime()

            val cancelThread = Thread {
                Thread.sleep(60L)
                signal.cancel()
            }
            cancelThread.start()

            assertThrows(OperationCanceledException::class.java) {
                cancelPipeline.submit(key, signal) {
                    generated.set(true)
                    "never".encodeToByteArray()
                }
            }
            val elapsedMs = SystemClock.elapsedRealtime() - start
            cancelThread.join(2_000L)
            assertTrue("Expected prompt cancel during yield, took ${elapsedMs}ms", elapsedMs < 1_500L)
            Thread.sleep(100L)
            assertFalse("generate should not run after cancellation during yield", generated.get())
        } finally {
            cancelPipeline.shutdown()
        }
    }

    @Test
    fun providerServesCachedJpegThumbnailHonorsAppLockAndInvalidatesOnMutation() {
        val suffix = RandomUtils.generatePassword(16, RandomUtils.ASCII_ALPHANUMERIC)
        val remote = "testing.$suffix"
        val rootDir = File(appContext.cacheDir, remote).apply { mkdirs() }
        val resolver = appContext.contentResolver
        val prefs = Preferences(appContext)
        val prevRequireAuth = prefs.requireAuth
        val wasLocked = AppLock.isLocked
        val hint = Point(200, 200)
        val bucket = ThumbnailCache.bucketFor(hint.x, hint.y)

        try {
            ThumbnailCache.existing(appContext)?.clear()
            configureAlias(remote, rootDir.absolutePath)
            val rootDoc = listedRootId(remote)
            val publicDocId = rootDoc + "sample.png"
            val docUri = DocumentsContract.buildDocumentUri(BuildConfig.DOCUMENTS_AUTHORITY, publicDocId)

            val png1 = createPngBytes(64, 64, Color.RED, Color.BLUE)
            File(rootDir, "sample.png").writeBytes(png1)
            val (size1, modTime1) = querySizeAndModTime(docUri)

            // 1. First request generates JPEG thumbnail and populates ThumbnailCache
            // without marking ImagePrefetch foreground reads busy.
            retryTimeout(2_000, intervalMs = 20) {
                assertTrue(ImagePrefetch.foregroundIdle())
            }
            val bmp1 = DocumentsContract.getDocumentThumbnail(resolver, docUri, hint, null)
            assertNotNull(bmp1)
            bmp1!!.recycle()
            assertTrue(
                "Internal thumbnail read must not disturb ImagePrefetch.foregroundIdle()",
                ImagePrefetch.foregroundIdle(),
            )

            val cache = ThumbnailCache.get(appContext)
            assertTrue(cache.stats().count >= 1)
            assertTrue(cache.hasFresh(publicDocId, size1, modTime1, bucket))
            val cachedBytes1 = readBytes(cache.open(publicDocId, size1, modTime1, bucket))
            assertTrue(cachedBytes1.size >= 2)
            assertEquals(0xFF.toByte(), cachedBytes1[0])
            assertEquals(0xD8.toByte(), cachedBytes1[1])

            val (atimeBefore, payloadBefore) = requireNotNull(readThumbnailMeta(publicDocId, bucket))

            // 2. Second request is served from ThumbnailCache (atime advances, same payload).
            Thread.sleep(10L)
            val bmp2 = DocumentsContract.getDocumentThumbnail(resolver, docUri, hint, null)
            assertNotNull(bmp2)
            bmp2!!.recycle()

            val (atimeAfter, payloadAfter) = requireNotNull(readThumbnailMeta(publicDocId, bucket))
            assertTrue("Expected cache hit atime to advance ($atimeAfter > $atimeBefore)", atimeAfter > atimeBefore)
            assertEquals(payloadBefore, payloadAfter)

            // 3. Overwriting the image with a different-sized PNG invalidates and regenerates.
            val png2 = createPngBytes(128, 128, Color.GREEN, Color.YELLOW)
            assertNotEquals(png1.size, png2.size)
            resolver.openOutputStream(docUri, "wt")!!.use { it.write(png2) }
            retryTimeout(10_000) {
                assertEquals(png2.size.toLong(), File(rootDir, "sample.png").length())
                assertFalse(cache.hasFresh(publicDocId, size1, modTime1, bucket))
            }

            val (size2, modTime2) = querySizeAndModTime(docUri)
            assertEquals(png2.size.toLong(), size2)
            val bmp3 = DocumentsContract.getDocumentThumbnail(resolver, docUri, hint, null)
            assertNotNull(bmp3)
            bmp3!!.recycle()

            assertTrue(cache.hasFresh(publicDocId, size2, modTime2, bucket))
            val (_, payloadUpdated) = requireNotNull(readThumbnailMeta(publicDocId, bucket))
            assertNotEquals(payloadBefore, payloadUpdated)
            val cachedBytes2 = readBytes(cache.open(publicDocId, size2, modTime2, bucket))
            assertTrue(cachedBytes2.size >= 2)
            assertEquals(0xFF.toByte(), cachedBytes2[0])
            assertEquals(0xD8.toByte(), cachedBytes2[1])

            // 4. Locking AppLock with softBlocked = true must NOT leak the cached thumbnail.
            RcloneRpc.setRemoteConfig(remote, RcloneRpc.RemoteConfig(softBlocked = true))
            prefs.requireAuth = true
            AppLock.onLock()
            assertTrue(AppLock.isLocked)

            val lockedBmp = try {
                DocumentsContract.getDocumentThumbnail(resolver, docUri, hint, null)
            } catch (_: FileNotFoundException) {
                null
            } catch (_: SecurityException) {
                null
            } catch (_: IllegalStateException) {
                null
            }
            assertNull("Locked remote must not serve cached thumbnail", lockedBmp)

            // Unlock before rename/delete checks.
            AppLock.onAuthSuccess()
            prefs.requireAuth = prevRequireAuth
            RcloneRpc.setRemoteConfig(remote, RcloneRpc.RemoteConfig(softBlocked = false))

            // 5. Rename invalidates the old doc entry.
            val renamedUri = DocumentsContract.renameDocument(resolver, docUri, "renamed.png")!!
            val renamedDocId = DocumentsContract.getDocumentId(renamedUri)
            assertNull(cache.open(publicDocId, size2, modTime2, bucket))

            // Populate cache for renamed doc, then delete and verify invalidation.
            val (renamedSize, renamedModTime) = querySizeAndModTime(renamedUri)
            val bmpRenamed = DocumentsContract.getDocumentThumbnail(resolver, renamedUri, hint, null)
            assertNotNull(bmpRenamed)
            bmpRenamed!!.recycle()
            assertTrue(cache.hasFresh(renamedDocId, renamedSize, renamedModTime, bucket))

            assertTrue(DocumentsContract.deleteDocument(resolver, renamedUri))
            assertNull(cache.open(renamedDocId, renamedSize, renamedModTime, bucket))
        } finally {
            prefs.requireAuth = prevRequireAuth
            if (!wasLocked) AppLock.onAuthSuccess()
            if (remote in RcloneRpc.remoteNames) {
                retryTimeout(10_000) { RcloneRpc.deleteRemote(remote) }
            }
            rootDir.deleteRecursively()
            ThumbnailCache.existing(appContext)?.clear()
        }
    }
}
