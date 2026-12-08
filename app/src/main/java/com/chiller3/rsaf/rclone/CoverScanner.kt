/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf.rclone

import android.os.SystemClock
import android.system.ErrnoException
import android.system.OsConstants
import com.chiller3.rsaf.AppLock
import com.chiller3.rsaf.binding.rcbridge.RbDirEntry
import com.chiller3.rsaf.binding.rcbridge.RbError
import com.chiller3.rsaf.binding.rcbridge.Rcbridge
import com.chiller3.rsaf.extension.toException
import java.io.IOException
import java.security.MessageDigest
import kotlin.concurrent.read

internal enum class SyncBatchOutcome { COMPLETED, CONTINUE, RETRY_LATER }
internal const val DEFAULT_SYNC_BATCH_BUDGET_MS = 360_000L

internal data class CoverSyncStatus(
    val running: Boolean = false, val processed: Int = 0, val total: Int = 0, val errors: Int = 0,
)
internal data class CoverCursor(val listing: String = "", val next: Int = 0, val errors: Int = 0)
internal data class CoverLibrary(val directory: CoverStat, val albums: List<CoverStat>)

internal interface CoverSource {
    fun listLibrary(root: String): CoverLibrary
    fun cover(album: CoverStat): CoverStat?
    fun read(cover: CoverStat, check: () -> Unit): ByteArray
}

/** Caller holds the binding read lock. */
internal fun RbDirEntry.publicCoverStat() = CoverStat(RemoteDocuments.toPublic(doc), name, size, mode, modTime)

internal object DriveCoverSource : CoverSource {
    private fun nativeId(id: String): String {
        val doc = RemoteDocuments.toNative(id)
        val config = RcloneRpc.remoteConfigs[doc.substringBefore(':')]
        if (config?.supportsDriveReadFeatures != true || config.hardBlockedOrDefault ||
            config.softBlockedOrDefault && AppLock.isLocked) {
            throw SecurityException("Gallery library is unavailable")
        }
        return doc
    }

    fun supports(id: String): Boolean {
        val colon = id.indexOf(':')
        if (colon < 1 || '/' in id.take(colon) || '\u0000' in id) return false
        val path = id.substring(colon + 1)
        if (path.isNotEmpty() && path.split('/').any { it.isEmpty() || it == "." || it == ".." }) return false
        RemoteDocuments.retryPublication()
        return try {
            PerformanceController.providerLock.read { nativeId(id) }
            true
        } catch (_: Exception) { false }
    }

    override fun listLibrary(root: String) = PerformanceController.providerLock.read {
        val doc = nativeId(root)
        val error = RbError()
        val directory = Rcbridge.rbDocStat(doc, error)?.publicCoverStat()
            ?: throw error.toException("stat library")
        val entries = Rcbridge.rbDocListDir(doc, error) ?: throw error.toException("list library")
        val prefix = documentChildPrefix(root)
        val albums = buildList {
            for (i in 0 until entries.size()) {
                val entry = entries.get(i)
                if (!OsConstants.S_ISDIR(entry.mode.toInt())) continue
                val name = entry.name
                if (name.isEmpty() || name.startsWith('.') || '/' in name || '\u0000' in name) continue
                val album = entry.publicCoverStat()
                if (album.doc == prefix + name) add(album)
            }
        }
        CoverLibrary(directory, albums)
    }

    override fun cover(album: CoverStat): CoverStat? = PerformanceController.providerLock.read {
        val doc = nativeId("${album.doc}/.thumb")
        val error = RbError()
        val stat = Rcbridge.rbDocStat(doc, error) ?: run {
            if (error.code.toInt() == OsConstants.ENOENT) return@read null
            throw error.toException("stat gallery cover")
        }
        stat.publicCoverStat().takeIf {
            OsConstants.S_ISREG(it.mode.toInt()) && it.size in 1..OfflineCovers.MAX_BYTES.toLong()
        }
    }

    override fun read(cover: CoverStat, check: () -> Unit): ByteArray = PerformanceController.providerLock.read {
        readCoverFromVfs(nativeId(cover.doc), cover, check)
    }
}

/** Read exactly one cover from its current VFS binding. Caller holds the provider read lock. */
internal fun readCoverFromVfs(doc: String, cover: CoverStat, check: () -> Unit): ByteArray {
    val error = RbError()
    val file = Rcbridge.rbDocOpen(doc, OsConstants.O_RDONLY.toLong(), 0L, error)
        ?: throw error.toException("open gallery cover")
    try {
        file.markSpeculative()
        if (cover.size !in 1..OfflineCovers.MAX_BYTES.toLong() || file.getSize(error) != cover.size)
            throw IOException("Cover size changed")
        val bytes = ByteArray(cover.size.toInt())
        val buffer = ByteArray(minOf(bytes.size, 64 * 1024))
        var offset = 0
        while (offset < bytes.size) {
            check()
            val wanted = minOf(buffer.size, bytes.size - offset)
            val n = file.readAt(buffer, wanted.toLong(), offset.toLong(), error).toInt()
            if (n !in 1..wanted) throw IOException("Incomplete gallery cover")
            buffer.copyInto(bytes, offset, 0, n)
            offset += n
        }
        if (Rcbridge.rbDocStat(doc, error)?.publicCoverStat() != cover)
            throw IOException("Cover changed during sync")
        return bytes
    } finally { file.close(error) }
}

private class LibraryChanged : IOException()

/** A stopped job restarts at its last album only while the sorted library listing still matches. */
internal fun syncCoverLibrary(
    store: OfflineCovers, root: String, source: CoverSource, resume: CoverCursor,
    checkpoint: (CoverCursor) -> Unit, report: (CoverSyncStatus) -> Unit, check: () -> Unit,
    batchBudgetMs: Long = DEFAULT_SYNC_BATCH_BUDGET_MS,
    nowMillis: () -> Long = SystemClock::elapsedRealtime,
): SyncBatchOutcome {
    val startedAt = nowMillis()
    val token = store.beginScan(root) ?: return SyncBatchOutcome.RETRY_LATER
    fun active() {
        check()
        if (!store.isCurrent(token)) throw LibraryChanged()
    }
    try {
        active()
        val library = source.listLibrary(root)
        active()
        // EhViewer stats its library directory before opening any album. Publish only after
        // both the native stat and directory listing succeeded for this scan.
        if (!store.putRoot(token, library.directory)) throw LibraryChanged()
        val albums = library.albums.sortedBy { it.doc }
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(root.toByteArray())
        for (album in albums) {
            digest.update(0.toByte())
            digest.update(album.doc.toByteArray())
            digest.update(0.toByte())
            digest.update(album.modTime.toString().toByteArray())
        }
        val listing = android.util.Base64.encodeToString(digest.digest(), android.util.Base64.NO_WRAP)
        val start = resume.takeIf { it.listing == listing && it.next in 0..albums.size } ?: CoverCursor()
        var errors = start.errors
        report(CoverSyncStatus(true, start.next, albums.size, errors))
        for (index in start.next until albums.size) {
            active()
            if (index > start.next && nowMillis() - startedAt >= batchBudgetMs) {
                checkpoint(CoverCursor(listing, index, errors))
                report(CoverSyncStatus(true, index, albums.size, errors))
                return SyncBatchOutcome.CONTINUE
            }
            val album = albums[index]
            try {
                val cover = source.cover(album)
                when {
                    cover == null -> store.missing(token, album.doc)
                    !store.unchanged(token, album, cover) -> {
                        store.requireSpace(cover.size)
                        val bytes = source.read(cover, ::active)
                        active()
                        if (!store.put(token, album, cover, bytes)) errors++
                    }
                }
            } catch (e: LibraryChanged) { throw e }
            catch (_: CoverSpaceException) {
                checkpoint(CoverCursor(listing, index, errors))
                report(CoverSyncStatus(true, index, albums.size, errors + 1))
                return SyncBatchOutcome.RETRY_LATER
            }
            catch (_: IOException) { errors++ }
            catch (_: ErrnoException) { errors++ }
            active()
            checkpoint(CoverCursor(listing, index + 1, errors))
            report(CoverSyncStatus(true, index + 1, albums.size, errors))
        }
        active()
        store.finish(token, albums.mapTo(HashSet()) { it.doc })
        active()
        checkpoint(CoverCursor())
        return if (errors > 0) SyncBatchOutcome.RETRY_LATER else SyncBatchOutcome.COMPLETED
    } catch (_: LibraryChanged) {
        checkpoint(CoverCursor())
        return SyncBatchOutcome.RETRY_LATER
    }
}
