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
import android.util.Log
import com.chiller3.rsaf.BuildConfig
import com.chiller3.rsaf.binding.rcbridge.RbError
import com.chiller3.rsaf.binding.rcbridge.Rcbridge
import java.io.Closeable
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal fun isMihonChapter(caller: String?, mode: Int, doc: String, size: Long) =
    caller == "app.mihon" && mode == ParcelFileDescriptor.MODE_READ_ONLY &&
        size > 0 && doc.endsWith(".cbz", ignoreCase = true)

internal data class ChapterFile(val uid: Int, val publicId: String, val doc: String, val size: Long)

private const val CHAPTER_OPEN_GRACE_MS = 5_000L
private const val CHAPTER_OPEN_QUIET_MS = 1_000L
private val CHAPTER_RETRY_DELAYS_MS = longArrayOf(1_000, 2_000, 4_000)
private const val CHAPTER_REARM_AFTER_MS = 30_000L

// Native policy, storage, dirty-file and authorization failures must not trigger another open.
private fun isTransientChapterError(errno: Int) = when (errno) {
    OsConstants.EINTR, OsConstants.EIO, OsConstants.EAGAIN, OsConstants.ETIMEDOUT,
    OsConstants.ECONNRESET, OsConstants.ECONNABORTED, OsConstants.ECONNREFUSED, OsConstants.EPIPE,
    OsConstants.ENETDOWN, OsConstants.ENETUNREACH, OsConstants.ENOTCONN, OsConstants.EHOSTUNREACH -> true
    else -> false
}

/** State is serialized by ChapterPrefetch. Duplicate descriptors share a cursor until the last release. */
internal class OpenChapters(private val nowMillis: () -> Long = SystemClock::elapsedRealtime) {
    class Chapter(val file: ChapterFile, var warmAfter: Long = 0L) {
        var readers = 0
        var offset = 0L
        var finished = false
        var retries = 0
        var retryAt = 0L
        var rearmAfterRead = 0L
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
            val now = nowMillis()
            if (chapter.rearmAfterRead > now) return
            if (chapter.rearmAfterRead != 0L) {
                chapter.rearmAfterRead = 0L
                chapter.retries = 0
            }
            if (chapter.offset == 0L) {
                // Mihon's page rendering happens after its SAF reads and is invisible to this provider.
                chapter.warmAfter = if (chapter !in pending) now + CHAPTER_OPEN_GRACE_MS
                    else maxOf(chapter.warmAfter, now + CHAPTER_OPEN_QUIET_MS)
            }
            pending.remove(chapter)
            pending.add(chapter)
        }
    }

    // Give the most recently read chapter priority, then resume other archives still open in the viewer.
    val next: Chapter? get() {
        val now = nowMillis()
        return pending.lastOrNull { it.retryAt <= now } ?: pending.minByOrNull { it.retryAt }
    }

    // An already-warm archive must also yield when another open chapter is starting.
    val startDelayMillis: Long get() =
        (maxOf(opened.values.maxOfOrNull { it.warmAfter } ?: 0L, next?.retryAt ?: 0L) - nowMillis())
            .coerceAtLeast(0L)

    fun canWarm(chapter: Chapter) = next === chapter && startDelayMillis == 0L

    fun advance(chapter: Chapter, offset: Long, errno: Int = 0) {
        if (chapter.finished || opened[chapter.file] !== chapter) return
        chapter.warmAfter = 0L
        if (offset < 0 && isTransientChapterError(errno)) {
            if (chapter.retries < CHAPTER_RETRY_DELAYS_MS.size) {
                chapter.retryAt = nowMillis() + CHAPTER_RETRY_DELAYS_MS[chapter.retries++]
            } else {
                pending.remove(chapter)
                chapter.rearmAfterRead = nowMillis() + CHAPTER_REARM_AFTER_MS
            }
        } else if (offset <= chapter.offset || offset >= chapter.file.size) {
            chapter.finished = true
            pending.remove(chapter)
        } else {
            chapter.offset = offset
            chapter.retryAt = 0L
            chapter.retries = 0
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
    private const val TAG = "ChapterPrefetch"
    private val chapters = OpenChapters()
    private val worker = ScheduledThreadPoolExecutor(1, { task ->
        Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); task.run() }, "ChapterPrefetch")
    })
    private var scheduled = false

    @Synchronized fun open(file: ChapterFile) = chapters.open(file)
    @Synchronized fun close(chapter: OpenChapters.Chapter) {
        chapters.close(chapter)
        if (chapter.readers == 0 && !chapter.finished && chapter.offset > 0) {
            Log.d(TAG, "Reader closed at byte ${chapter.offset}")
        }
    }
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
                } catch (e: Exception) {
                    val errno = when (e) {
                        is ErrnoException -> e.errno
                        is SecurityException -> OsConstants.EACCES
                        is FileNotFoundException -> OsConstants.ENOENT
                        is InterruptedException -> OsConstants.EINTR
                        is IOException -> OsConstants.EIO
                        else -> OsConstants.EINVAL
                    }
                    failed(chapter, errno, "Worker")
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

    @Synchronized private fun failed(chapter: OpenChapters.Chapter, errno: Int, operation: String) {
        if (PerformanceController.chapterPrefetchDelayMillis != 0L || !chapters.canWarm(chapter)) return
        chapters.advance(chapter, -1, errno)
        val action = when {
            chapter.finished -> "stopped"
            chapter.rearmAfterRead != 0L -> "awaiting another read"
            else -> "retry ${chapter.retries}"
        }
        Log.w(TAG, "$operation errno=$errno at byte ${chapter.offset}, $action")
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
            failed(chapter, OsConstants.EACCES, "Grant")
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
            failed(chapter, if (error.code == 0L) OsConstants.EACCES else error.code.toInt(), "Open")
            return
        }
        try {
            handle.markSpeculative()
            while (ready(chapter)) {
                val allowed = ImagePrefetch.openIfAccessible(remote, ::eligible) { true } == true
                if (!stillSelected()) break
                if (!allowed) {
                    failed(chapter, OsConstants.EACCES, "Access")
                    break
                }
                val offset = handle.prefetchChapterChunk(chapter.offset, file.size, error)
                if (offset <= chapter.offset || offset > file.size) {
                    failed(chapter, if (offset < 0) error.code.toInt() else OsConstants.EINVAL, "Range")
                    break
                }
                synchronized(this) { chapters.advance(chapter, offset) }
                if (offset == file.size) Log.d(TAG, "Completed at byte $offset")
            }
        } finally {
            handle.close(error)
        }
    }
}
