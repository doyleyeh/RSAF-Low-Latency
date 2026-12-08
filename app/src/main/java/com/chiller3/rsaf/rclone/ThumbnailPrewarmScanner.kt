/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf.rclone

import android.content.Context
import android.graphics.Bitmap
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.SystemClock
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Size
import android.webkit.MimeTypeMap
import com.chiller3.rsaf.AppLock
import com.chiller3.rsaf.binding.rcbridge.RbDirectReader
import com.chiller3.rsaf.binding.rcbridge.RbError
import com.chiller3.rsaf.binding.rcbridge.Rcbridge
import com.chiller3.rsaf.extension.toException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.read
import org.json.JSONArray
import org.json.JSONObject

internal const val MAX_IMAGE_BYTES = 25L * 1024 * 1024
internal const val MAX_VIDEO_READ_BYTES = 16L * 1024 * 1024
private const val PREWARM_JPEG_QUALITY = 82
private const val PREWARM_THUMBNAIL_MIME_TYPE = "image/jpeg"

internal data class ThumbnailPrewarmStatus(
    val running: Boolean = false,
    val processed: Int = 0,
    val total: Int = 0,
    val errors: Int = 0,
    val cacheFull: Boolean = false,
)

internal data class PendingDir(
    val doc: String,
    val nextEntryDoc: String = "",
)

internal data class ThumbnailPrewarmCursor(
    val roots: List<String> = emptyList(),
    val pendingDirs: List<PendingDir> = emptyList(),
    val processed: Int = 0,
    val total: Int = 0,
    val errors: Int = 0,
) {
    val isEmpty: Boolean
        get() = roots.isEmpty() || pendingDirs.isEmpty()
}

internal data class MediaEntry(
    val doc: String,
    val name: String,
    val size: Long,
    val mode: Long,
    val modTime: Long,
)

internal interface MediaThumbnailSource {
    fun listDirectory(dir: String): List<MediaEntry>
    fun generateThumbnail(
        entry: MediaEntry,
        mimeType: String,
        maxReadBytes: Long,
        check: () -> Unit,
        signal: CancellationSignal? = null,
    ): ByteArray
}

internal fun mediaMimeTypeForFileName(name: String): String? {
    val dot = name.lastIndexOf('.')
    if (dot <= 0 || dot == name.lastIndex) return null
    val ext = name.substring(dot + 1).lowercase(Locale.ROOT)
    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: when (ext) {
        "avif" -> "image/avif"
        "heic" -> "image/heic"
        "heif" -> "image/heif"
        "mkv" -> "video/x-matroska"
        else -> null
    }
    return mime?.takeIf { it.startsWith("image/") || it.startsWith("video/") }
}

internal object ThumbnailPrewarmStore {
    private const val PREFS_NAME = "thumbnail-prewarm"
    private const val KEY_ROOT = "root"
    private const val KEY_ROOTS_JSON = "roots_json"
    private const val KEY_CURSOR_JSON = "cursor_json"
    private const val KEY_LISTING = "listing"
    private const val KEY_NEXT = "next"
    private const val KEY_ERRORS = "errors"
    private const val KEY_LAST_PROCESSED = "last_processed"
    private const val KEY_LAST_TOTAL = "last_total"
    private const val KEY_LAST_ERRORS = "last_errors"
    private const val KEY_LAST_CACHE_FULL = "last_cache_full"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    internal fun validPublicId(id: String): Boolean {
        val colon = id.indexOf(':')
        if (colon < 1 || '/' in id.take(colon) || '\u0000' in id) return false
        val path = id.substring(colon + 1)
        return path.isEmpty() || path.split('/').all { it.isNotEmpty() && it != "." && it != ".." }
    }

    fun selectedRoots(context: Context): List<String> {
        val p = prefs(context)
        val raw = p.getString(KEY_ROOTS_JSON, null)
        if (raw != null) {
            return try {
                val array = JSONArray(raw)
                val seen = LinkedHashSet<String>(array.length())
                for (i in 0 until array.length()) {
                    val id = array.optString(i, "")
                    if (validPublicId(id)) {
                        seen.add(id)
                    }
                }
                seen.toList()
            } catch (_: Exception) {
                emptyList()
            }
        }
        val legacy = p.getString(KEY_ROOT, null)?.takeIf { validPublicId(it) }
        return if (legacy != null) listOf(legacy) else emptyList()
    }

    fun selectedRoot(context: Context): String? = selectedRoots(context).firstOrNull()

    private fun writeRoots(context: Context, roots: List<String>) {
        val cleaned = roots.distinct()
        val editor = prefs(context).edit()
            .remove(KEY_ROOT)
            .remove(KEY_CURSOR_JSON)
            .remove(KEY_LISTING)
            .remove(KEY_NEXT)
            .remove(KEY_ERRORS)
            .remove(KEY_LAST_PROCESSED)
            .remove(KEY_LAST_TOTAL)
            .remove(KEY_LAST_ERRORS)
            .remove(KEY_LAST_CACHE_FULL)
        if (cleaned.isEmpty()) {
            editor.remove(KEY_ROOTS_JSON)
        } else {
            val array = JSONArray()
            for (id in cleaned) {
                array.put(id)
            }
            editor.putString(KEY_ROOTS_JSON, array.toString())
        }
        editor.apply()
    }

    fun selectRoot(context: Context, id: String?) {
        require(id == null || validPublicId(id)) { "Invalid media thumbnail folder" }
        val target = if (id == null) emptyList() else listOf(id)
        if (selectedRoots(context) == target && prefs(context).getString(KEY_ROOT, null) == null) return
        writeRoots(context, target)
    }

    fun addRoot(context: Context, id: String): Boolean {
        require(validPublicId(id)) { "Invalid media thumbnail folder" }
        val current = selectedRoots(context)
        if (id in current) return false
        writeRoots(context, current + id)
        return true
    }

    fun removeRoot(context: Context, id: String): Boolean {
        val current = selectedRoots(context)
        if (id !in current) return false
        writeRoots(context, current.filterNot { it == id })
        return true
    }

    fun removeRootsForRemote(context: Context, publicRemoteId: String): Boolean {
        if (publicRemoteId.isEmpty()) return false
        val prefix = "$publicRemoteId:"
        val current = selectedRoots(context)
        val kept = current.filterNot { it.startsWith(prefix) }
        if (kept.size == current.size) return false
        writeRoots(context, kept)
        return true
    }

    internal fun encodeCursor(cursor: ThumbnailPrewarmCursor): String {
        val roots = JSONArray()
        for (root in cursor.roots) {
            roots.put(root)
        }
        val pending = JSONArray()
        for (dir in cursor.pendingDirs) {
            pending.put(
                JSONObject()
                    .put("doc", dir.doc)
                    .put("nextEntryDoc", dir.nextEntryDoc),
            )
        }
        return JSONObject()
            .put("roots", roots)
            .put("pendingDirs", pending)
            .put("processed", cursor.processed)
            .put("total", cursor.total)
            .put("errors", cursor.errors)
            .toString()
    }

    internal fun decodeCursor(raw: String?): ThumbnailPrewarmCursor {
        if (raw.isNullOrEmpty()) return ThumbnailPrewarmCursor()
        return try {
            val obj = JSONObject(raw)
            val rootsArray = obj.optJSONArray("roots")
            val roots = if (rootsArray != null) {
                buildList(rootsArray.length()) {
                    for (i in 0 until rootsArray.length()) {
                        val root = rootsArray.optString(i, "")
                        if (!validPublicId(root)) return ThumbnailPrewarmCursor()
                        add(root)
                    }
                }.distinct()
            } else {
                val legacyRoot = obj.optString("root", "")
                if (validPublicId(legacyRoot)) listOf(legacyRoot) else emptyList()
            }
            if (roots.isEmpty()) return ThumbnailPrewarmCursor()

            val legacyCurrentDir = obj.optString("currentDir", "")
            val legacyNextEntryDoc = obj.optString("nextEntryDoc", "")
            if (legacyCurrentDir.isNotEmpty() && !validPublicId(legacyCurrentDir)) {
                return ThumbnailPrewarmCursor()
            }
            if (legacyCurrentDir.isEmpty() && legacyNextEntryDoc.isNotEmpty()) {
                return ThumbnailPrewarmCursor()
            }
            if (legacyNextEntryDoc.isNotEmpty() && !validPublicId(legacyNextEntryDoc)) {
                return ThumbnailPrewarmCursor()
            }

            val pendingArray = obj.optJSONArray("pendingDirs") ?: JSONArray()
            val pendingDirs = buildList(pendingArray.length() + 1) {
                if (legacyCurrentDir.isNotEmpty()) {
                    add(PendingDir(doc = legacyCurrentDir, nextEntryDoc = legacyNextEntryDoc))
                }
                for (i in 0 until pendingArray.length()) {
                    val item = pendingArray.optJSONObject(i) ?: return ThumbnailPrewarmCursor()
                    val doc = item.optString("doc", "")
                    val nextEntryDoc = item.optString("nextEntryDoc", "")
                    if (!validPublicId(doc)) {
                        return ThumbnailPrewarmCursor()
                    }
                    if (nextEntryDoc.isNotEmpty() && !validPublicId(nextEntryDoc)) {
                        return ThumbnailPrewarmCursor()
                    }
                    add(PendingDir(doc = doc, nextEntryDoc = nextEntryDoc))
                }
            }
            val processed = obj.optInt("processed", 0).coerceAtLeast(0)
            val total = obj.optInt("total", processed).coerceAtLeast(processed)
            val errors = obj.optInt("errors", 0).coerceAtLeast(0)
            ThumbnailPrewarmCursor(
                roots = roots,
                pendingDirs = pendingDirs,
                processed = processed,
                total = total,
                errors = errors,
            )
        } catch (_: Exception) {
            ThumbnailPrewarmCursor()
        }
    }

    fun readCursor(context: Context): ThumbnailPrewarmCursor =
        decodeCursor(prefs(context).getString(KEY_CURSOR_JSON, null))

    fun writeCursor(context: Context, cursor: ThumbnailPrewarmCursor) {
        val editor = prefs(context).edit()
            .remove(KEY_LISTING)
            .remove(KEY_NEXT)
            .remove(KEY_ERRORS)
        if (cursor.isEmpty) {
            editor.remove(KEY_CURSOR_JSON)
        } else {
            editor.putString(KEY_CURSOR_JSON, encodeCursor(cursor))
        }
        editor.apply()
    }

    fun clearProgress(context: Context) {
        prefs(context).edit()
            .remove(KEY_CURSOR_JSON)
            .remove(KEY_LISTING)
            .remove(KEY_NEXT)
            .remove(KEY_ERRORS)
            .remove(KEY_LAST_PROCESSED)
            .remove(KEY_LAST_TOTAL)
            .remove(KEY_LAST_ERRORS)
            .remove(KEY_LAST_CACHE_FULL)
            .apply()
    }

    fun readLastStatus(context: Context): ThumbnailPrewarmStatus {
        val p = prefs(context)
        return ThumbnailPrewarmStatus(
            running = false,
            processed = p.getInt(KEY_LAST_PROCESSED, 0),
            total = p.getInt(KEY_LAST_TOTAL, 0),
            errors = p.getInt(KEY_LAST_ERRORS, 0),
            cacheFull = p.getBoolean(KEY_LAST_CACHE_FULL, false),
        )
    }

    fun writeLastStatus(context: Context, status: ThumbnailPrewarmStatus) {
        prefs(context).edit()
            .putInt(KEY_LAST_PROCESSED, status.processed)
            .putInt(KEY_LAST_TOTAL, status.total)
            .putInt(KEY_LAST_ERRORS, status.errors)
            .putBoolean(KEY_LAST_CACHE_FULL, status.cacheFull)
            .apply()
    }
}

internal class MediaLibraryLockedException : SecurityException("Media thumbnail library is locked")

internal class MediaPendingWriteException(message: String) : IOException(message)

/**
 * Generates thumbnails by streaming bounded byte ranges directly from rclone via
 * [Rcbridge.rbDocOpenDirectRead], bypassing the shared VFS disk cache.
 */
internal class DirectMediaThumbnailSource(
    context: Context,
    private val requireDriveReadFeatures: Boolean = true,
) : MediaThumbnailSource {
    private val appContext = context.applicationContext

    companion object {
        fun supports(id: String): Boolean {
            if (!ThumbnailPrewarmStore.validPublicId(id)) return false
            RemoteDocuments.retryPublication()
            return try {
                PerformanceController.providerLock.read {
                    val doc = RemoteDocuments.toNative(id)
                    val config = RcloneRpc.remoteConfigs[doc.substringBefore(':')]
                    config != null &&
                        config.supportsDriveReadFeatures &&
                        config.thumbnailsOrDefault &&
                        !config.hardBlockedOrDefault &&
                        !(config.softBlockedOrDefault && AppLock.isLocked)
                }
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun nativeId(id: String): String {
        val doc = RemoteDocuments.toNative(id)
        val config = RcloneRpc.remoteConfigs[doc.substringBefore(':')]
        if (config == null ||
            (requireDriveReadFeatures && !config.supportsDriveReadFeatures) ||
            !config.thumbnailsOrDefault ||
            config.hardBlockedOrDefault
        ) {
            throw SecurityException("Media thumbnail library is unavailable")
        }
        if (config.softBlockedOrDefault && AppLock.isLocked) {
            throw MediaLibraryLockedException()
        }
        return doc
    }

    override fun listDirectory(dir: String): List<MediaEntry> = PerformanceController.providerLock.read {
        val doc = nativeId(dir)
        val error = RbError()
        val entries = Rcbridge.rbDocListDir(doc, error) ?: throw error.toException("list media folder")
        val prefix = documentChildPrefix(dir)
        buildList {
            for (i in 0 until entries.size()) {
                val entry = entries.get(i)
                val name = entry.name
                if (name.isEmpty() || name.startsWith('.') || '/' in name || '\u0000' in name) continue
                val publicDoc = RemoteDocuments.toPublic(entry.doc)
                if (publicDoc != prefix + name) continue
                add(MediaEntry(publicDoc, name, entry.size, entry.mode, entry.modTime))
            }
        }
    }

    override fun generateThumbnail(
        entry: MediaEntry,
        mimeType: String,
        maxReadBytes: Long,
        check: () -> Unit,
        signal: CancellationSignal?,
    ): ByteArray {
        check()
        signal?.throwIfCanceled()
        val reader = PerformanceController.providerLock.read {
            val doc = nativeId(entry.doc)
            val error = RbError()
            Rcbridge.rbDocOpenDirectRead(doc, maxReadBytes, error) ?: run {
                if (error.code.toInt() == OsConstants.EBUSY) {
                    throw MediaPendingWriteException("Media file has pending local changes: ${entry.doc}")
                }
                throw error.toException("open direct media")
            }
        }

        val readerSize = reader.getSize()
        val readerModTime = reader.getModTime()
        if (readerSize != entry.size || readerModTime != entry.modTime) {
            reader.close()
            throw MediaPendingWriteException(
                "Direct media version mismatch for ${entry.doc}: " +
                    "listed=(${entry.size}, ${entry.modTime}) direct=($readerSize, $readerModTime)",
            )
        }
        if (readerSize <= 0L || (mimeType.startsWith("image/") && readerSize > MAX_IMAGE_BYTES)) {
            reader.close()
            throw IOException("Media file size is ineligible for direct thumbnailing: $readerSize")
        }

        val firstErrno = AtomicInteger(0)
        val ioThread = HandlerThread("DirectThumbIO").apply { start() }
        val callback = DirectReadProxyCallback(
            reader = reader,
            readerSize = readerSize,
            ioThread = ioThread,
            signal = signal,
            onErrno = { errno -> firstErrno.compareAndSet(0, errno) },
        )

        val storageManager = appContext.getSystemService(StorageManager::class.java)
        val pfd: ParcelFileDescriptor = try {
            storageManager.openProxyFileDescriptor(
                ParcelFileDescriptor.MODE_READ_ONLY,
                callback,
                Handler(ioThread.looper),
            )
        } catch (e: Throwable) {
            reader.close()
            ioThread.quitSafely()
            throw e
        }

        try {
            signal?.setOnCancelListener { reader.close() }
            pfd.use { descriptor ->
                check()
                signal?.throwIfCanceled()
                val bitmap = Thumbnailer.createThumbnail(
                    descriptor.fileDescriptor,
                    mimeType,
                    Size(ThumbnailCache.BUCKET_LARGE, ThumbnailCache.BUCKET_LARGE),
                    signal,
                )
                try {
                    check()
                    signal?.throwIfCanceled()
                    return ByteArrayOutputStream().use { out ->
                        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, PREWARM_JPEG_QUALITY, out)) {
                            throw IOException("Failed to compress pre-warmed thumbnail")
                        }
                        out.toByteArray()
                    }
                } finally {
                    bitmap.recycle()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: OperationCanceledException) {
            throw e
        } catch (e: SecurityException) {
            throw e
        } catch (e: Exception) {
            if (firstErrno.get() == OsConstants.EFBIG && e !is ErrnoException) {
                throw ErrnoException("RbDirectReader.readAt", OsConstants.EFBIG, e)
            }
            throw e
        } finally {
            signal?.setOnCancelListener(null)
            reader.close()
        }
    }

    private class DirectReadProxyCallback(
        private val reader: RbDirectReader,
        private val readerSize: Long,
        private val ioThread: HandlerThread,
        private val signal: CancellationSignal?,
        private val onErrno: (Int) -> Unit,
    ) : ProxyFileDescriptorCallback() {
        @Volatile private var released = false

        override fun onGetSize(): Long {
            if (released) throw ErrnoException("DirectReadProxy", OsConstants.EBADF)
            return readerSize
        }

        override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
            if (released) throw ErrnoException("DirectReadProxy", OsConstants.EBADF)
            if (signal?.isCanceled == true) {
                throw ErrnoException("DirectReadProxy", OsConstants.ECANCELED)
            }
            val error = RbError()
            val n = reader.readAt(data, size.toLong(), offset, error)
            if (n < 0) {
                val errno = error.code.toInt().takeIf { it > 0 } ?: OsConstants.EIO
                onErrno(errno)
                throw error.toException("RbDirectReader.readAt")
            }
            return n.toInt()
        }

        override fun onRelease() {
            if (released) return
            released = true
            try {
                reader.close()
            } finally {
                ioThread.quitSafely()
            }
        }
    }
}

/**
 * Incrementally pre-warms [ThumbnailCache.BUCKET_LARGE] thumbnails for non-hidden image and video
 * files across all subdirectory levels without touching the shared VFS disk cache or evicting
 * existing thumbnails when the cache budget is full.
 */
internal fun syncThumbnailLibrary(
    cache: ThumbnailCache,
    root: String,
    source: MediaThumbnailSource,
    resume: ThumbnailPrewarmCursor,
    checkpoint: (ThumbnailPrewarmCursor) -> Unit,
    report: (ThumbnailPrewarmStatus) -> Unit,
    check: () -> Unit,
    batchBudgetMs: Long = DEFAULT_SYNC_BATCH_BUDGET_MS,
    nowMillis: () -> Long = SystemClock::elapsedRealtime,
    foregroundIdle: () -> Boolean = ImagePrefetch::foregroundIdle,
    sleepMillis: (Long) -> Unit = Thread::sleep,
    signal: CancellationSignal? = null,
): SyncBatchOutcome = syncThumbnailLibraries(
    cache = cache,
    roots = listOf(root),
    source = source,
    resume = resume,
    checkpoint = checkpoint,
    report = report,
    check = check,
    batchBudgetMs = batchBudgetMs,
    nowMillis = nowMillis,
    foregroundIdle = foregroundIdle,
    sleepMillis = sleepMillis,
    signal = signal,
)

internal fun syncThumbnailLibraries(
    cache: ThumbnailCache,
    roots: List<String>,
    source: MediaThumbnailSource,
    resume: ThumbnailPrewarmCursor,
    checkpoint: (ThumbnailPrewarmCursor) -> Unit,
    report: (ThumbnailPrewarmStatus) -> Unit,
    check: () -> Unit,
    batchBudgetMs: Long = DEFAULT_SYNC_BATCH_BUDGET_MS,
    nowMillis: () -> Long = SystemClock::elapsedRealtime,
    foregroundIdle: () -> Boolean = ImagePrefetch::foregroundIdle,
    sleepMillis: (Long) -> Unit = Thread::sleep,
    signal: CancellationSignal? = null,
): SyncBatchOutcome {
    val startedAt = nowMillis()
    check()

    val normalizedRoots = roots.distinct()
    if (normalizedRoots.isEmpty()) {
        checkpoint(ThumbnailPrewarmCursor())
        report(ThumbnailPrewarmStatus(running = true))
        return SyncBatchOutcome.COMPLETED
    }
    val rootSet = normalizedRoots.toSet()

    val validResume = resume.takeIf {
        !it.isEmpty &&
            it.roots == normalizedRoots &&
            it.processed >= 0 &&
            it.total >= it.processed &&
            it.errors >= 0
    }
    val pendingDirs = ArrayDeque<PendingDir>()
    val deferredLockedDirs = mutableListOf<PendingDir>()
    var processed: Int
    var total: Int
    var errors: Int

    if (validResume != null) {
        pendingDirs.addAll(validResume.pendingDirs)
        processed = validResume.processed
        total = validResume.total
        errors = validResume.errors
    } else {
        for (root in normalizedRoots) {
            pendingDirs.addLast(PendingDir(doc = root))
        }
        processed = 0
        total = 0
        errors = 0
    }

    var didWork = false

    fun currentCursor(activeDir: PendingDir? = null): ThumbnailPrewarmCursor {
        val combinedPending = buildList(pendingDirs.size + deferredLockedDirs.size + 1) {
            if (activeDir != null) {
                add(activeDir)
            }
            addAll(pendingDirs)
            addAll(deferredLockedDirs)
        }
        return ThumbnailPrewarmCursor(
            roots = normalizedRoots,
            pendingDirs = combinedPending,
            processed = processed,
            total = total,
            errors = errors,
        )
    }

    fun reportProgress(cacheFull: Boolean = false) {
        report(
            ThumbnailPrewarmStatus(
                running = true,
                processed = processed,
                total = total,
                errors = errors,
                cacheFull = cacheFull,
            ),
        )
    }

    fun listFiltered(dir: String): Pair<List<MediaEntry>, List<Pair<MediaEntry, String>>> {
        val entries = source.listDirectory(dir).sortedBy { it.doc }
        val prefix = documentChildPrefix(dir)
        val childDirs = mutableListOf<MediaEntry>()
        val mediaFiles = mutableListOf<Pair<MediaEntry, String>>()
        for (entry in entries) {
            check()
            val name = entry.name
            if (name.isEmpty() || name.startsWith('.') || '/' in name || '\u0000' in name) continue
            if (entry.doc != prefix + name) continue
            val mode = entry.mode.toInt()
            if (OsConstants.S_ISDIR(mode)) {
                childDirs.add(entry)
            } else if (OsConstants.S_ISREG(mode)) {
                val mimeType = mediaMimeTypeForFileName(name) ?: continue
                mediaFiles.add(entry to mimeType)
            }
        }
        return childDirs to mediaFiles
    }

    fun processMediaEntries(
        dirDoc: String,
        mediaFiles: List<Pair<MediaEntry, String>>,
    ): SyncBatchOutcome? {
        for (index in mediaFiles.indices) {
            check()
            val (entry, mimeType) = mediaFiles[index]
            if (didWork && nowMillis() - startedAt >= batchBudgetMs) {
                checkpoint(currentCursor(activeDir = PendingDir(doc = dirDoc, nextEntryDoc = entry.doc)))
                reportProgress()
                return SyncBatchOutcome.CONTINUE
            }

            val nextPendingDir = mediaFiles.getOrNull(index + 1)?.first?.doc
                ?.let { PendingDir(doc = dirDoc, nextEntryDoc = it) }

            val isImage = mimeType.startsWith("image/")
            if (entry.size <= 0L || (isImage && entry.size > MAX_IMAGE_BYTES)) {
                didWork = true
                processed++
                checkpoint(currentCursor(activeDir = nextPendingDir))
                reportProgress()
                continue
            }

            if (cache.hasFresh(entry.doc, entry.size, entry.modTime, ThumbnailCache.BUCKET_LARGE)) {
                didWork = true
                processed++
                checkpoint(currentCursor(activeDir = nextPendingDir))
                reportProgress()
                continue
            }

            if (cache.isFullForPrewarm()) {
                checkpoint(ThumbnailPrewarmCursor())
                reportProgress(cacheFull = true)
                return SyncBatchOutcome.COMPLETED
            }

            while (!foregroundIdle()) {
                check()
                if (nowMillis() - startedAt >= batchBudgetMs) {
                    checkpoint(currentCursor(activeDir = PendingDir(doc = dirDoc, nextEntryDoc = entry.doc)))
                    reportProgress()
                    return SyncBatchOutcome.CONTINUE
                }
                sleepMillis(50L)
            }

            check()
            val maxReadBytes = if (isImage) MAX_IMAGE_BYTES else MAX_VIDEO_READ_BYTES
            val cacheGeneration = cache.currentGeneration()
            try {
                val bytes = source.generateThumbnail(entry, mimeType, maxReadBytes, check, signal)
                check()
                if (bytes.isEmpty()) {
                    errors++
                } else {
                    when (
                        cache.putIfRoom(
                            entry.doc,
                            entry.size,
                            entry.modTime,
                            PREWARM_THUMBNAIL_MIME_TYPE,
                            ThumbnailCache.BUCKET_LARGE,
                            bytes,
                            expectedGeneration = cacheGeneration,
                        )
                    ) {
                        ThumbnailCache.PutResult.STORED -> Unit
                        ThumbnailCache.PutResult.CACHE_FULL -> {
                            checkpoint(ThumbnailPrewarmCursor())
                            reportProgress(cacheFull = true)
                            return SyncBatchOutcome.COMPLETED
                        }
                        ThumbnailCache.PutResult.REJECTED -> {
                            if (cache.currentGeneration() == cacheGeneration) {
                                errors++
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: OperationCanceledException) {
                throw e
            } catch (_: MediaLibraryLockedException) {
                deferredLockedDirs.add(PendingDir(doc = dirDoc, nextEntryDoc = entry.doc))
                checkpoint(currentCursor())
                reportProgress()
                return null
            } catch (e: SecurityException) {
                throw e
            } catch (_: MediaPendingWriteException) {
                check()
            } catch (_: ErrnoException) {
                check()
                errors++
            } catch (_: IOException) {
                check()
                errors++
            } catch (_: IllegalArgumentException) {
                check()
                errors++
            } catch (_: IllegalStateException) {
                check()
                errors++
            } catch (_: RuntimeException) {
                check()
                errors++
            }

            check()
            didWork = true
            processed++
            checkpoint(currentCursor(activeDir = nextPendingDir))
            reportProgress()
        }
        return null
    }

    reportProgress()

    while (pendingDirs.isNotEmpty()) {
        check()
        if (didWork && nowMillis() - startedAt >= batchBudgetMs) {
            checkpoint(currentCursor())
            reportProgress()
            return SyncBatchOutcome.CONTINUE
        }

        val dir = pendingDirs.removeFirst()
        val isResumingDir = dir.nextEntryDoc.isNotEmpty()
        val listed = try {
            listFiltered(dir.doc)
        } catch (_: MediaLibraryLockedException) {
            deferredLockedDirs.add(dir)
            checkpoint(currentCursor())
            continue
        } catch (e: SecurityException) {
            if (normalizedRoots.size > 1) {
                errors++
                didWork = true
                checkpoint(currentCursor())
                reportProgress()
                continue
            }
            throw e
        } catch (e: ErrnoException) {
            if ((dir.doc !in rootSet || normalizedRoots.size > 1) &&
                (e.errno == OsConstants.ENOENT || e.errno == OsConstants.ENOTDIR)
            ) {
                if (dir.doc in rootSet) errors++
                didWork = true
                checkpoint(currentCursor())
                reportProgress()
                continue
            }
            throw e
        }
        val (childDirs, allMediaFiles) = listed
        val mediaFiles = if (isResumingDir) {
            allMediaFiles.filter { (entry, _) -> entry.doc >= dir.nextEntryDoc }
        } else {
            for (child in childDirs) {
                if (child.doc !in rootSet) {
                    pendingDirs.addLast(PendingDir(doc = child.doc))
                }
            }
            allMediaFiles
        }
        if (isResumingDir) {
            total = maxOf(total, processed + mediaFiles.size)
        } else {
            total += mediaFiles.size
        }
        val activePendingDir = mediaFiles.firstOrNull()?.first?.doc
            ?.let { PendingDir(doc = dir.doc, nextEntryDoc = it) }
        checkpoint(currentCursor(activeDir = activePendingDir))
        reportProgress()

        if (mediaFiles.isNotEmpty()) {
            processMediaEntries(dir.doc, mediaFiles)?.let { return it }
        }
        didWork = true
        checkpoint(currentCursor())
    }

    check()
    if (deferredLockedDirs.isNotEmpty()) {
        checkpoint(currentCursor())
        reportProgress()
        throw MediaLibraryLockedException()
    }
    checkpoint(ThumbnailPrewarmCursor())
    reportProgress()
    return SyncBatchOutcome.COMPLETED
}
