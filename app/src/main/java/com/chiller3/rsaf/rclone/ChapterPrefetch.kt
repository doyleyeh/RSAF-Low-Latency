/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf.rclone

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.provider.DocumentsContract
import android.system.ErrnoException
import android.system.OsConstants
import com.chiller3.rsaf.BuildConfig
import com.chiller3.rsaf.binding.rcbridge.RbError
import com.chiller3.rsaf.binding.rcbridge.Rcbridge
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal fun isMihonChapter(caller: String?, mode: Int, doc: String, size: Long) =
    caller == "app.mihon" && mode == ParcelFileDescriptor.MODE_READ_ONLY &&
        size > 0 && doc.endsWith(".cbz", ignoreCase = true)

internal data class ChapterFile(val uid: Int, val publicId: String, val doc: String, val size: Long)

private const val CHAPTER_OPEN_GRACE_MS = 5_000L
private const val CHAPTER_OPEN_QUIET_MS = 1_000L

/** State is serialized by ChapterPrefetch. Duplicate descriptors share a cursor until the last release. */
internal class OpenChapters(private val nowMillis: () -> Long = SystemClock::elapsedRealtime) {
    class Chapter(val file: ChapterFile, var warmAfter: Long = 0L) {
        var readers = 0
        var offset = 0L
        var finished = false
    }

    private val opened = mutableMapOf<ChapterFile, Chapter>()
    private val pending = LinkedHashSet<Chapter>()
    private val mutations = mutableMapOf<String, Int>()
    private var active: Chapter? = null
    private var released: CountDownLatch? = null

    fun open(file: ChapterFile): Chapter {
        val chapter = if (mutations.keys.any { contains(it, file.publicId) }) Chapter(file)
            else opened.getOrPut(file) { Chapter(file, nowMillis() + CHAPTER_OPEN_GRACE_MS) }
        return chapter.also { it.readers++ }
    }

    fun read(chapter: Chapter) {
        if (!chapter.finished && opened[chapter.file] === chapter) {
            if (chapter.offset == 0L) {
                val now = nowMillis()
                // Mihon's page rendering happens after its SAF reads and is invisible to this provider.
                chapter.warmAfter = if (chapter !in pending) now + CHAPTER_OPEN_GRACE_MS
                    else maxOf(chapter.warmAfter, now + CHAPTER_OPEN_QUIET_MS)
            }
            pending.remove(chapter)
            pending.add(chapter)
        }
    }

    // Give the most recently read chapter priority, then resume other archives still open in the viewer.
    val next: Chapter? get() = pending.lastOrNull()

    // An already-warm archive must also yield when another open chapter is starting.
    val startDelayMillis: Long get() =
        ((opened.values.maxOfOrNull { it.warmAfter } ?: 0L) - nowMillis()).coerceAtLeast(0L)

    fun canWarm(chapter: Chapter) = next === chapter && startDelayMillis == 0L

    fun advance(chapter: Chapter, offset: Long) {
        chapter.warmAfter = 0L
        if (offset <= chapter.offset || offset >= chapter.file.size) {
            chapter.finished = true
            pending.remove(chapter)
        } else {
            chapter.offset = offset
        }
    }

    fun close(chapter: Chapter) {
        if (--chapter.readers == 0 && opened[chapter.file] === chapter) {
            opened.remove(chapter.file)
            pending.remove(chapter)
        }
    }

    private fun contains(parent: String, id: String) =
        id == parent || id.startsWith(if (parent.endsWith(':')) parent else "$parent/")

    // Only the single worker takes a lease, before it can open the native descriptor.
    fun start(): Chapter? = next?.takeIf { startDelayMillis == 0L }?.also {
        check(active == null)
        active = it
        released = CountDownLatch(1)
    }

    fun finish() {
        active = null
        released?.countDown()
        released = null
    }

    fun beginMutation(publicId: String): CountDownLatch? {
        mutations[publicId] = mutations.getOrDefault(publicId, 0) + 1
        opened.entries.removeAll { (file, chapter) ->
            val changed = contains(publicId, file.publicId)
            if (changed) pending.remove(chapter)
            changed
        }
        return if (active?.file?.publicId?.let { contains(publicId, it) } == true) released else null
    }

    fun endMutation(publicId: String) {
        val remaining = mutations.getValue(publicId) - 1
        if (remaining == 0) mutations.remove(publicId) else mutations[publicId] = remaining
    }

    fun clear() {
        opened.clear()
        pending.clear()
    }
}

internal object ChapterPrefetch {
    private val chapters = OpenChapters()
    private val worker = ScheduledThreadPoolExecutor(1, { task ->
        Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); task.run() }, "ChapterPrefetch")
    })
    private var scheduled = false

    @Synchronized fun open(file: ChapterFile) = chapters.open(file)
    @Synchronized fun close(chapter: OpenChapters.Chapter) = chapters.close(chapter)
    @Synchronized fun reset() = chapters.clear()

    // Wait outside both the scheduler monitor and the provider configuration lock.
    fun quiesce(publicId: String): Closeable {
        val released = synchronized(this) { chapters.beginMutation(publicId) }
        val reservation = Closeable { synchronized(this) { chapters.endMutation(publicId) } }
        try {
            if (released?.await(3, TimeUnit.SECONDS) == false)
                throw ErrnoException("Chapter prefetch is still closing", OsConstants.EBUSY)
            return reservation
        } catch (e: Exception) {
            reservation.close()
            throw e
        }
    }

    @Synchronized fun read(context: Context, chapter: OpenChapters.Chapter) {
        if (PerformanceController.options.chapterPrefetchEnabled) {
            chapters.read(chapter)
            wake(context)
        }
    }

    @Synchronized fun wake(context: Context) {
        if (scheduled || chapters.next == null) return
        val delay = PerformanceController.chapterPrefetchDelayMillis ?: return
        scheduled = true
        worker.schedule({ drain(context) }, maxOf(delay, chapters.startDelayMillis), TimeUnit.MILLISECONDS)
    }

    private fun drain(context: Context) {
        try {
            while (PerformanceController.chapterPrefetchDelayMillis == 0L) {
                val chapter = synchronized(this) { chapters.start() } ?: break
                try {
                    warm(context, chapter)
                } catch (_: Exception) {
                    synchronized(this) { chapters.advance(chapter, -1) }
                } finally {
                    synchronized(this) { chapters.finish() }
                }
            }
        } finally {
            synchronized(this) {
                scheduled = false
                wake(context)
            }
        }
    }

    private fun ready(chapter: OpenChapters.Chapter): Boolean {
        while (PerformanceController.chapterPrefetchDelayMillis == 0L) {
            if (!synchronized(this) { chapters.canWarm(chapter) }) return false
            if (ImagePrefetch.foregroundIdle()) return true
            Thread.sleep(50)
        }
        return false
    }

    private fun warm(context: Context, chapter: OpenChapters.Chapter) {
        if (!ready(chapter)) return
        val file = chapter.file
        fun hasGrant(uri: Uri) = context.checkUriPermission(uri, -1, file.uid, Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
                PackageManager.PERMISSION_GRANTED
        val direct = DocumentsContract.buildDocumentUri(BuildConfig.DOCUMENTS_AUTHORITY, file.publicId)
        var grant = direct
        if (!hasGrant(direct) && !hasSiblingReadGrant(file.publicId) { uri ->
                hasGrant(uri).also { if (it) grant = uri }
            }) {
            synchronized(this) { chapters.advance(chapter, -1) }
            return
        }
        fun stillSelected() = PerformanceController.chapterPrefetchDelayMillis == 0L &&
                synchronized(this) { chapters.canWarm(chapter) }
        fun eligible(config: RcloneRpc.RemoteConfig) = stillSelected() && config.allowsImagePrefetch &&
                RemoteDocuments.toNative(file.publicId) == file.doc && hasGrant(grant)
        val remote = file.doc.substringBefore(':')
        val error = RbError()
        val handle = ImagePrefetch.openIfAccessible(remote, ::eligible) {
            Rcbridge.rbDocOpen(file.doc, OsConstants.O_RDONLY.toLong(), 0, error)
        }
        if (handle == null) {
            if (stillSelected()) synchronized(this) { chapters.advance(chapter, -1) }
            return
        }
        try {
            handle.markSpeculative()
            while (ready(chapter)) {
                val allowed = ImagePrefetch.openIfAccessible(remote, ::eligible) { true } == true
                if (!stillSelected()) break
                val offset = if (allowed) handle.prefetchChapterChunk(chapter.offset, file.size, error) else -1L
                synchronized(this) { chapters.advance(chapter, offset) }
            }
        } finally {
            handle.close(error)
        }
    }
}
