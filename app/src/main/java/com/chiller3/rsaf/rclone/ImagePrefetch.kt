/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf.rclone

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.os.SystemClock
import android.provider.DocumentsContract
import android.system.OsConstants
import com.chiller3.rsaf.AppLock
import com.chiller3.rsaf.BuildConfig
import com.chiller3.rsaf.binding.rcbridge.RbError
import com.chiller3.rsaf.binding.rcbridge.Rcbridge
import java.math.BigInteger
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.read

internal data class ImagePage(val name: String, val doc: String, val size: Long? = null)

private val imageExtensionRegex =
    Regex("""\.(?:jpe?g|png|webp|gif|avif|heic|heif)$""", RegexOption.IGNORE_CASE)

/** EhViewer's decoders can finish first reads in a different order from their requests. */
internal class PageReadOrder {
    class Read(val name: String) {
        var success: Boolean? = null
    }

    private val pending = ArrayDeque<Read>()
    val full get() = pending.size >= 16

    fun begin(name: String) = Read(name).also { pending.addLast(it) }

    fun finish(read: Read, success: Boolean, observe: (Read) -> Unit) {
        read.success = success
        while (pending.firstOrNull()?.success != null) observe(pending.removeFirst())
    }

    fun clear() = pending.clear()
}

/** A single worker advances this cursor in order. Foreground reads can slide it past stale work. */
internal class ImageWarmWindow {
    private val numbered =
        Regex("""(.*?)([0-9]+)(\.(?:jpe?g|png|webp|gif|avif|heic|heif))""", RegexOption.IGNORE_CASE)
    private data class PageName(val prefix: String, val digits: String, val suffix: String) {
        val number = digits.toBigInteger()
        fun nameAt(index: BigInteger) = prefix + index.toString().padStart(digits.length, '0') + suffix
    }
    data class Candidate(val name: String, val number: BigInteger, val generation: Long, val listedPage: ImagePage?)

    // Unlisted direct-open numbered mode state.
    private var previous: PageName? = null
    private var run = 0
    private var anchor: PageName? = null
    private var next = BigInteger.ZERO
    private var last = BigInteger.ZERO

    // Listed directory-order mode state (forward or backward).
    private var listing: List<ImagePage>? = null
    private var indexByName: Map<String, Int> = emptyMap()
    private var lastListedIndex: Int? = null
    private var listedAnchor = -1
    private var listedDir = 0
    private var listedNext = -1
    private var listedEnd = -1

    var generation = 0L
        private set

    private fun parse(name: String) = numbered.matchEntire(name)?.let {
        val (prefix, digits, suffix) = it.destructured
        PageName(prefix, digits, suffix)
    }

    private fun cancelWindow() {
        if (anchor != null || listedDir != 0) generation++
        anchor = null
        listedAnchor = -1
        listedDir = 0
        listedNext = -1
        listedEnd = -1
    }

    fun clear() {
        cancelWindow()
        previous = null
        run = 0
        listing = null
        indexByName = emptyMap()
        lastListedIndex = null
    }

    private fun listedInBounds(index: Int): Boolean {
        val pages = listing ?: return false
        return listedDir != 0 &&
            index in pages.indices &&
            (listedEnd - index) * listedDir >= 0
    }

    fun foreground(name: String) {
        if (listedDir != 0) {
            val idx = indexByName[name]
            if (idx != null &&
                (idx - listedAnchor) * listedDir > 0 &&
                (listedEnd - idx) * listedDir >= 0) {
                val after = idx + listedDir
                listedNext = if (listedDir > 0) maxOf(listedNext, after) else minOf(listedNext, after)
            } else {
                cancelWindow()
            }
            return
        }
        val current = anchor ?: return
        val page = parse(name)
        if (page != null && page.number > current.number && page.number <= last &&
            current.nameAt(page.number) == name) {
            next = next.max(page.number + BigInteger.ONE)
        } else {
            cancelWindow()
        }
    }

    fun observe(name: String, count: BigInteger, siblings: List<ImagePage>? = null) {
        if (siblings != null) {
            observeListed(name, count, siblings)
        } else {
            observeNumbered(name, count)
        }
    }

    private fun observeListed(name: String, count: BigInteger, siblings: List<ImagePage>) {
        if (anchor != null || previous != null) {
            cancelWindow()
            previous = null
            run = 0
        }
        if (listing !== siblings && listing != siblings) {
            cancelWindow()
            listing = siblings
            indexByName = buildMap(siblings.size) {
                siblings.forEachIndexed { index, page -> putIfAbsent(page.name, index) }
            }
            lastListedIndex = null
        }
        val idx = indexByName[name]
        if (idx == null) {
            clear()
            return
        }
        val prev = lastListedIndex
        lastListedIndex = idx

        if (prev == idx) {
            if (count.signum() <= 0) {
                cancelWindow()
                return
            }
            if (listedDir != 0) {
                val remaining = if (listedDir > 0) siblings.lastIndex - idx else idx
                val steps = count.min(BigInteger.valueOf(remaining.toLong())).toInt()
                if (steps <= 0) {
                    cancelWindow()
                } else {
                    listedEnd = idx + steps * listedDir
                }
            }
            return
        }

        val diff = if (prev != null) idx - prev else 0
        if ((diff != 1 && diff != -1) || count.signum() <= 0) {
            cancelWindow()
            return
        }

        val dir = diff
        val remaining = if (dir > 0) siblings.lastIndex - idx else idx
        val steps = count.min(BigInteger.valueOf(remaining.toLong())).toInt()
        if (steps <= 0) {
            cancelWindow()
            return
        }

        val first = idx + dir
        val continuing = listedDir == dir &&
            (idx - listedAnchor) * dir > 0 &&
            (listedEnd - idx) * dir >= 0
        if (!continuing) {
            cancelWindow()
            listedNext = first
        } else {
            listedNext = if (dir > 0) maxOf(listedNext, first) else minOf(listedNext, first)
        }
        listedAnchor = idx
        listedDir = dir
        listedEnd = idx + steps * dir
    }

    private fun observeNumbered(name: String, count: BigInteger) {
        if (listing != null || listedDir != 0 || lastListedIndex != null) {
            cancelWindow()
            listing = null
            indexByName = emptyMap()
            lastListedIndex = null
        }
        val page = parse(name)
        if (page == null) {
            clear()
            return
        }
        val old = previous
        previous = page
        if (page != old) {
            val sequential = old != null && old.prefix == page.prefix && old.suffix == page.suffix &&
                old.number + BigInteger.ONE == page.number
            run = if (sequential) minOf(run + 1, 3) else 1
        }
        if (run < 3 || count.signum() <= 0) {
            cancelWindow()
            return
        }

        val first = page.number + BigInteger.ONE
        if (anchor?.nameAt(first) != page.nameAt(first)) {
            cancelWindow()
            next = first
        } else {
            next = next.max(first)
        }
        anchor = page
        last = page.number + count
    }

    fun candidate(version: Long): Candidate? {
        if (version != generation) return null
        if (listedDir != 0) {
            val pages = listing ?: return null
            if (!listedInBounds(listedNext)) return null
            val page = pages[listedNext]
            return Candidate(page.name, BigInteger.valueOf(listedNext.toLong()), version, page)
        }
        val page = anchor ?: return null
        if (next > last) return null
        return Candidate(page.nameAt(next), next, version, null)
    }

    fun needed(page: Candidate): Boolean {
        if (page.generation != generation) return false
        if (listedDir != 0) {
            return listedInBounds(listedNext) && page.number == BigInteger.valueOf(listedNext.toLong())
        }
        return anchor != null && page.number == next && next <= last
    }

    fun complete(page: Candidate) {
        if (!needed(page)) return
        if (listedDir != 0) {
            listedNext += listedDir
        } else {
            next += BigInteger.ONE
        }
    }
}

/** Android URI grants name the tree as well as the actual document within that tree. */
internal fun hasSiblingReadGrant(publicDoc: String, hasRead: (Uri) -> Boolean): Boolean {
    val colon = publicDoc.indexOf(':')
    if (colon <= 0) return false
    val root = publicDoc.substring(0, colon + 1)
    val path = publicDoc.substring(colon + 1).split('/')
    if (path.any { it.isEmpty() || it == "." || it == ".." }) return false
    var ancestor = root
    for (part in path) {
        val tree = DocumentsContract.buildTreeDocumentUri(BuildConfig.DOCUMENTS_AUTHORITY, ancestor)
        if (hasRead(DocumentsContract.buildDocumentUriUsingTree(tree, publicDoc))) return true
        ancestor = if (ancestor == root) root + part else "$ancestor/$part"
    }
    return false
}

internal object ImagePrefetch {
    internal const val MAX_BYTES = 15L * 1024 * 1024
    private data class Directory(val uid: Int, val parent: String)
    private val listings = LinkedHashMap<Directory, List<ImagePage>>(4, 0.75f, true)
    private val worker = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(1),
        { task -> Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); task.run() }, "ImagePrefetch") },
        ThreadPoolExecutor.DiscardOldestPolicy()).apply { allowCoreThreadTimeOut(true) }

    private var activeReads = 0
    private val window = ImageWarmWindow()
    private var directory: Directory? = null
    private val order = PageReadOrder()
    private var lastRequestedDoc: String? = null
    private var lastReadAt = 0L

    @Synchronized fun foregroundIdle() = activeReads == 0 && SystemClock.elapsedRealtime() - lastReadAt >= 100

    @Synchronized fun listed(uid: Int, parent: String, pages: List<ImagePage>) {
        val key = Directory(uid, parent)
        val entries = pages.filter {
            it.size != null && it.size in 1..MAX_BYTES && imageExtensionRegex.containsMatchIn(it.name)
        }
        if (listings[key] == entries) return
        listings[key] = entries
        if (directory == key) clearSequence()
        while (listings.size > 4) listings.remove(listings.entries.first().key)
    }

    @Synchronized internal fun listedPages(uid: Int, parent: String): List<ImagePage>? =
        listings[Directory(uid, parent)]

    @Synchronized fun reset() {
        listings.clear()
        clearSequence()
    }

    @Synchronized fun invalidate(parent: String) {
        listings.keys.removeAll { it.parent == parent }
        if (directory?.parent == parent) clearSequence()
    }

    private fun clearSequence() {
        directory = null
        lastRequestedDoc = null
        order.clear()
        window.clear()
    }

    @Synchronized fun beginRead(
        uid: Int, doc: String, firstForHandle: Boolean, eligible: Boolean,
    ): PageReadOrder.Read? {
        activeReads++
        lastReadAt = SystemClock.elapsedRealtime()
        if (!firstForHandle || !PerformanceController.mayPrefetch) return null
        if (!eligible) {
            if (directory != null) clearSequence()
            return null
        }
        val (parent, name) = RcloneProvider.splitPath(doc)
        val key = Directory(uid, parent)
        if (directory != key || order.full) {
            clearSequence()
            directory = key
        }
        if (lastRequestedDoc != doc) window.foreground(name)
        lastRequestedDoc = doc
        return order.begin(name)
    }

    @Synchronized fun endRead(context: Context, read: PageReadOrder.Read?, first: Boolean, size: Long) {
        activeReads--
        lastReadAt = SystemClock.elapsedRealtime()
        if (read == null) return
        if (!PerformanceController.mayPrefetch) {
            clearSequence()
            return
        }
        val key = directory ?: return
        order.finish(read, first && size in 1..MAX_BYTES) { observed ->
            if (observed.success == true) predict(context, key, observed.name) else {
                window.clear()
            }
        }
    }

    private fun predict(context: Context, key: Directory, name: String) {
        window.observe(name, PerformanceController.options.prefetchWindow, listings[key])
        val version = window.generation
        if (window.candidate(version) == null) return
        worker.execute {
            try {
                while (true) {
                    val candidate = synchronized(this) { window.candidate(version) } ?: break
                    // Readers may open pages by filename without listing the album first.
                    val page = candidate.listedPage ?:
                        ImagePage(candidate.name, Rcbridge.rbPathJoin(key.parent, candidate.name))
                    if (!ready(candidate) || !warm(context, key.uid, page, candidate)) break
                    synchronized(this) { window.complete(candidate) }
                }
            } catch (_: Exception) {
                // A failed speculative request is discarded. A foreground read reports its own error.
            }
        }
    }

    private fun ready(candidate: ImageWarmWindow.Candidate): Boolean {
        while (PerformanceController.mayPrefetch) {
            synchronized(this) {
                if (!window.needed(candidate)) return false
                if (foregroundIdle()) return true
            }
            Thread.sleep(50)
        }
        return false
    }

    internal fun <T> openIfAccessible(
        remote: String, eligible: (RcloneRpc.RemoteConfig) -> Boolean, open: () -> T?,
    ): T? = PerformanceController.providerLock.read {
        if (!RemoteDocuments.isAvailable(remote)) return@read null
        val config = RcloneConfig.prefetchConfig(remote) ?: return@read null
        if (!eligible(config) || config.hardBlockedOrDefault ||
            (config.softBlockedOrDefault && AppLock.isLocked)) return@read null
        open()
    }

    private fun warm(context: Context, uid: Int, page: ImagePage, candidate: ImageWarmWindow.Candidate): Boolean {
        val error = RbError()
        val file = openIfAccessible(page.doc.substringBefore(':'), { config ->
            config.allowsImagePrefetch && Rcbridge.rbPerformanceCanPrefetch(page.doc) &&
                    synchronized(this) { window.needed(candidate) } &&
                    hasSiblingReadGrant(RemoteDocuments.toPublic(page.doc)) { uri ->
                        context.checkUriPermission(uri, -1, uid, Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
                                PackageManager.PERMISSION_GRANTED
                    }
        }) { Rcbridge.rbDocOpen(page.doc, OsConstants.O_RDONLY.toLong(), 0, error) } ?: return false
        try {
            file.markSpeculative()
            val size = file.getSize(error)
            if (size !in 1..MAX_BYTES || (page.size != null && size != page.size)) return false
            val buffer = ByteArray(64 * 1024)
            var offset = 0L
            while (offset < size && ready(candidate)) {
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
