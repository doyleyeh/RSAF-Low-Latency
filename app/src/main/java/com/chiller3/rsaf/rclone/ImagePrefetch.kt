/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf.rclone

import android.os.Process
import android.os.SystemClock
import android.system.OsConstants
import com.chiller3.rsaf.AppLock
import com.chiller3.rsaf.binding.rcbridge.RbError
import com.chiller3.rsaf.binding.rcbridge.Rcbridge
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.read

internal data class ImagePage(val name: String, val doc: String, val size: Long)

/** Predict only consecutive numbered files present in a listing returned to the same caller. */
internal class ImageSequence {
    private val numbered = Regex("""(.*?)([0-9]{1,9})(\.(?:jpe?g|png|webp|gif|avif))""", RegexOption.IGNORE_CASE)
    private var previous: MatchResult? = null
    private var run = 0

    fun next(name: String, siblings: Map<String, ImagePage>, window: Int): List<ImagePage> {
        val image = numbered.matchEntire(name)
        val old = previous
        previous = image
        if (image == null || siblings[name] == null) {
            run = 0
            return emptyList()
        }
        val (prefix, digits, suffix) = image.destructured
        val number = digits.toInt()
        val sequential = old != null && old.groupValues[1] == prefix &&
                old.groupValues[3] == suffix && old.groupValues[2].toInt() + 1 == number
        run = if (sequential) run + 1 else 1
        if (run < 3) return emptyList()

        return buildList {
            for (offset in 1..window) {
                val candidate = prefix + (number + offset).toString().padStart(digits.length, '0') + suffix
                add(siblings[candidate] ?: break)
            }
        }
    }
}

internal object ImagePrefetch {
    private const val MAX_BYTES = 5L * 1024 * 1024
    private data class Directory(val uid: Int, val parent: String)
    private data class Listing(val pages: Map<String, ImagePage>, val sequence: ImageSequence = ImageSequence())
    private val listings = LinkedHashMap<Directory, Listing>(4, 0.75f, true)
    private val worker = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(1),
        { task -> Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); task.run() }, "ImagePrefetch") },
        ThreadPoolExecutor.DiscardOldestPolicy()).apply { allowCoreThreadTimeOut(true) }

    private var activeReads = 0
    private var generation = 0L
    private var lastRequest: Pair<Int, String>? = null
    private var lastReadAt = 0L

    @Synchronized fun listed(uid: Int, parent: String, pages: List<ImagePage>) {
        val key = Directory(uid, parent)
        val entries = pages.filter { it.size in 1..MAX_BYTES }.associateBy { it.name }
        val existing = listings[key]
        if (existing?.pages == entries) return
        listings[key] = Listing(entries)
        while (listings.size > 4) listings.remove(listings.entries.first().key)
    }

    @Synchronized fun reset() {
        listings.clear()
        lastRequest = null
        generation++
    }

    @Synchronized fun invalidate(parent: String) {
        listings.keys.removeAll { it.parent == parent }
        generation++
    }

    @Synchronized fun beginRead(uid: Int, doc: String) {
        activeReads++
        lastReadAt = SystemClock.elapsedRealtime()
        if (lastRequest != Pair(uid, doc)) {
            generation++
            lastRequest = Pair(uid, doc)
        }
    }

    @Synchronized fun endRead(uid: Int, doc: String, first: Boolean) {
        activeReads--
        lastReadAt = SystemClock.elapsedRealtime()
        if (!first || !PerformanceController.mayPrefetch || lastRequest != Pair(uid, doc)) return
        val (parent, name) = RcloneProvider.splitPath(doc)
        val listing = listings[Directory(uid, parent)] ?: return
        val pages = listing.sequence.next(name, listing.pages,
            PerformanceController.options.prefetchWindow)
        if (pages.isEmpty()) return
        val version = generation
        worker.execute {
            try {
                for (page in pages) {
                    if (!ready(version) || !warm(page, version)) break
                }
            } catch (_: Exception) {
                // A failed speculative request is discarded. A foreground read reports its own error.
            }
        }
    }

    private fun ready(version: Long): Boolean {
        while (PerformanceController.mayPrefetch) {
            synchronized(this) {
                if (generation != version) return false
                if (activeReads == 0 && SystemClock.elapsedRealtime() - lastReadAt >= 100) return true
            }
            Thread.sleep(50)
        }
        return false
    }

    internal fun <T> openIfAccessible(
        remote: String, eligible: (RcloneRpc.RemoteConfig) -> Boolean, open: () -> T?,
    ): T? = PerformanceController.providerLock.read {
        if (!RemoteDocuments.isAvailable(remote)) return@read null
        val config = RcloneRpc.remoteConfigs[remote] ?: return@read null
        if (!eligible(config) || config.hardBlockedOrDefault ||
            (config.softBlockedOrDefault && AppLock.isLocked)) return@read null
        open()
    }

    private fun warm(page: ImagePage, version: Long): Boolean {
        val error = RbError()
        val file = openIfAccessible(page.doc.substringBefore(':'), { config ->
            config.allowsImagePrefetch && Rcbridge.rbPerformanceCanPrefetch(page.doc) &&
                    synchronized(this) { generation == version }
        }) { Rcbridge.rbDocOpen(page.doc, OsConstants.O_RDONLY.toLong(), 0, error) } ?: return false
        try {
            file.markSpeculative()
            val size = file.getSize(error)
            if (size != page.size || size !in 1..MAX_BYTES) return false
            val buffer = ByteArray(64 * 1024)
            var offset = 0L
            while (offset < size && ready(version)) {
                val read = file.readAt(buffer, minOf(size - offset, buffer.size.toLong()), offset, error)
                if (read <= 0) return false
                offset += read
            }
            return offset == size
        } finally {
            file.close(error)
        }
    }
}
