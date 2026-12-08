/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf.rclone

import android.content.ContentValues
import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.TimeUnit

internal data class CoverStat(val doc: String, val name: String, val size: Long, val mode: Long, val modTime: Long)
internal class CoverSpaceException : IOException("Insufficient free storage for covers")

internal enum class CoverWriteResult { UNCHANGED, WRITTEN, FAILED }

internal fun interface CoverWrite : Closeable {
    fun finish(result: CoverWriteResult): OfflineCovers.Capture?
    override fun close() { finish(CoverWriteResult.UNCHANGED)?.close() }
}

/** Private snapshots of ordinary gallery covers, keyed by identity-bound public document IDs. */
internal class OfflineCovers(directory: File, private val minimumFree: () -> Long) : Closeable {
    companion object {
        const val MAX_BYTES = 5 * 1024 * 1024
        private var instance: OfflineCovers? = null
        private var checkedForIndex = false

        private fun privateDirectory(context: Context) = File(context.applicationContext.noBackupFilesDir, "offline-covers")

        /** Keep ordinary provider traffic out of the private store until a library has been selected. */
        @Synchronized fun selected(context: Context): OfflineCovers? {
            instance?.let { return it.takeIf { store -> store.root != null } }
            if (checkedForIndex) return null
            if (!File(privateDirectory(context), "index.db").isFile) {
                checkedForIndex = true
                return null
            }
            return get(context).takeIf { it.root != null }
        }

        @Synchronized fun get(context: Context): OfflineCovers = instance ?: OfflineCovers(
            privateDirectory(context),
        ) {
            PerformanceController.options.value(PerformanceField.FREE) * PerformanceField.FREE.multiplier
        }.also { instance = it }

        private fun within(id: String, parent: String) = id == parent || id.startsWith(documentChildPrefix(parent))
        private fun validId(id: String): Boolean {
            val colon = id.indexOf(':')
            if (colon <= 0 || '/' in id.take(colon) || '\u0000' in id) return false
            val path = id.substring(colon + 1)
            return path.isEmpty() || path.split('/').all { it.isNotEmpty() && it != "." && it != ".." }
        }
    }

    private val payloads = File(directory, "images")
    private val db: SQLiteDatabase
    private var generation = 0L
    private class OpenWrites(val candidate: Capture?) {
        var count = 0
        var result = CoverWriteResult.UNCHANGED
    }

    private val writers = mutableMapOf<String, OpenWrites>()
    private val captures = mutableMapOf<String, Capture>()
    private val preparing = mutableSetOf<String>()
    private var checkOrphansOnScan = true

    @Volatile var root: String? = null
        private set

    val count: Int
        @Synchronized get() = DatabaseUtils.queryNumEntries(db, "covers").toInt()

    init {
        if (!payloads.isDirectory && !payloads.mkdirs()) throw IOException("Cannot create private cover directory")
        db = SQLiteDatabase.openDatabase(File(directory, "index.db"), SQLiteDatabase.OpenParams.Builder()
            .addOpenFlags(SQLiteDatabase.CREATE_IF_NECESSARY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
            .setJournalMode("DELETE").setSynchronousMode("FULL").build())
        db.execSQL("CREATE TABLE IF NOT EXISTS selection(root TEXT PRIMARY KEY NOT NULL)")
        db.execSQL("""CREATE TABLE IF NOT EXISTS library_stat(
            root TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL, size INTEGER NOT NULL,
            mode INTEGER NOT NULL, mtime INTEGER NOT NULL)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS covers(
            album TEXT PRIMARY KEY NOT NULL, dirSize INTEGER NOT NULL, dirMode INTEGER NOT NULL,
            dirTime INTEGER NOT NULL, size INTEGER NOT NULL, mode INTEGER NOT NULL, mtime INTEGER NOT NULL,
            verified INTEGER NOT NULL, payload TEXT NOT NULL)""")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS covers_by_payload ON covers(payload)")
        root = db.rawQuery("SELECT root FROM selection", null).use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }

    // A crash may leave a payload on either side of the SQLite commit. Only committed names are live.
    private fun removeOrphans() {
        val files = payloads.listFiles() ?: return
        val live = synchronized(this) {
            db.rawQuery("SELECT payload FROM covers", null).use { cursor ->
                buildSet {
                    addAll(preparing)
                    while (cursor.moveToNext()) add(cursor.getString(0))
                }
            }
        }
        for (file in files) if (file.name !in live) synchronized(this) {
            if (file.name !in preparing && DatabaseUtils.longForQuery(db,
                    "SELECT count(*) FROM covers WHERE payload=?", arrayOf(file.name)) == 0L) file.delete()
        }
    }

    @Synchronized fun select(id: String?) {
        require(id == null || validId(id)) { "Invalid cover library" }
        if (root == id) return
        db.beginTransaction()
        try {
            db.delete("covers", null, null)
            db.delete("library_stat", null, null)
            db.delete("selection", null, null)
            if (id != null) db.execSQL("INSERT INTO selection(root) VALUES (?)", arrayOf(id))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        root = id
        generation++
        captures.clear()
        removeOrphans()
    }

    fun beginScan(id: String): Long? {
        val (token, cleanup) = synchronized(this) {
            if (root != id) return null
            (++generation to checkOrphansOnScan).also { checkOrphansOnScan = false }
        }
        if (cleanup) removeOrphans()
        return token
    }

    @Synchronized fun isCurrent(token: Long) = token == generation && root != null

    private fun eligibleRoot(directory: CoverStat) =
        directory.doc == root && OsConstants.S_ISDIR(directory.mode.toInt()) &&
            writers.keys.none { within(directory.doc, it) }

    private fun writeRoot(directory: CoverStat) {
        db.execSQL("INSERT OR REPLACE INTO library_stat(root,name,size,mode,mtime) VALUES(?,?,?,?,?)",
            arrayOf<Any>(directory.doc, directory.name, directory.size, directory.mode, directory.modTime))
    }

    @Synchronized fun putRoot(token: Long, directory: CoverStat): Boolean {
        if (!isCurrent(token) || !eligibleRoot(directory)) return false
        writeRoot(directory)
        return true
    }

    private fun albumName(id: String): String? {
        val prefix = documentChildPrefix(root ?: return null)
        if (!id.startsWith(prefix)) return null
        return id.substring(prefix.length).takeIf {
            it.isNotEmpty() && '/' !in it && it != "." && it != ".." && '\u0000' !in it
        }
    }

    private data class Row(val album: CoverStat, val cover: CoverStat, val verified: Long, val payload: String)

    private fun row(id: String): Row? {
        val name = albumName(id) ?: return null
        return db.rawQuery(
            "SELECT dirSize,dirMode,dirTime,size,mode,mtime,verified,payload FROM covers WHERE album=?",
            arrayOf(id),
        ).use {
            if (!it.moveToFirst()) return@use null
            Row(CoverStat(id, name, it.getLong(0), it.getLong(1), it.getLong(2)),
                CoverStat("$id/.thumb", ".thumb", it.getLong(3), it.getLong(4), it.getLong(5)),
                it.getLong(6), it.getString(7))
        }
    }

    @Synchronized fun stat(id: String): CoverStat? {
        if (id == root) return db.rawQuery("SELECT name,size,mode,mtime FROM library_stat WHERE root=?",
            arrayOf(id)).use {
            if (it.moveToFirst()) CoverStat(id, it.getString(0), it.getLong(1), it.getLong(2), it.getLong(3)) else null
        }
        if (albumName(id) != null) return row(id)?.album
        if (!id.endsWith("/.thumb")) return null
        return row(id.removeSuffix("/.thumb"))?.cover
    }

    @Synchronized fun open(id: String): ParcelFileDescriptor? {
        if (!id.endsWith("/.thumb")) return null
        val item = row(id.removeSuffix("/.thumb")) ?: return null
        return try {
            ParcelFileDescriptor.open(File(payloads, item.payload), ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (_: FileNotFoundException) {
            null
        }
    }

    private fun eligible(album: CoverStat, cover: CoverStat) =
        albumName(album.doc) == album.name && cover.name == ".thumb" &&
            cover.doc == "${album.doc}/.thumb" && OsConstants.S_ISDIR(album.mode.toInt()) &&
            OsConstants.S_ISREG(cover.mode.toInt()) && cover.size in 1..MAX_BYTES.toLong() &&
            writers.keys.none { within(cover.doc, it) }

    @Synchronized fun unchanged(token: Long, album: CoverStat, cover: CoverStat): Boolean {
        if (!isCurrent(token) || !eligible(album, cover)) return false
        val item = row(album.doc) ?: return false
        val age = System.currentTimeMillis() - item.verified
        if (item.cover != cover || age !in 0 until TimeUnit.DAYS.toMillis(7) ||
            File(payloads, item.payload).length() != cover.size) return false
        if (item.album != album) {
            db.execSQL("UPDATE covers SET dirSize=?,dirMode=?,dirTime=? WHERE album=?",
                arrayOf<Any>(album.size, album.mode, album.modTime, album.doc))
        }
        return true
    }

    fun requireSpace(bytes: Long) {
        if (payloads.usableSpace - bytes < minimumFree()) throw CoverSpaceException()
    }

    fun put(token: Long, album: CoverStat, cover: CoverStat, bytes: ByteArray): Boolean =
        putCover(null, album, cover, bytes) { isCurrent(token) }

    private fun putCover(
        directory: CoverStat?, album: CoverStat, cover: CoverStat, bytes: ByteArray, current: () -> Boolean,
    ): Boolean {
        fun canPublish() = current() && eligible(album, cover) && (directory == null || eligibleRoot(directory))
        val fresh = synchronized(this) {
            if (!canPublish() || cover.size != bytes.size.toLong()) return false
            requireSpace(cover.size)
            File.createTempFile("cover-", null, payloads).also { preparing.add(it.name) }
        }
        var installed = false
        try {
            fresh.outputStream().use {
                it.write(bytes)
                it.fd.sync()
            }
            val dirFd = Os.open(payloads.path, OsConstants.O_RDONLY, 0)
            try { Os.fsync(dirFd) } finally { Os.close(dirFd) }
            synchronized(this) {
                if (!canPublish()) return false
                requireSpace(0)
                val old = row(album.doc)
                val values = ContentValues().apply {
                    put("album", album.doc)
                    put("dirSize", album.size)
                    put("dirMode", album.mode)
                    put("dirTime", album.modTime)
                    put("size", cover.size)
                    put("mode", cover.mode)
                    put("mtime", cover.modTime)
                    put("verified", System.currentTimeMillis())
                    put("payload", fresh.name)
                }
                db.beginTransaction()
                try {
                    if (directory != null) writeRoot(directory)
                    db.replaceOrThrow("covers", null, values)
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
                installed = true
                // A full scan that listed albums before this write cannot prune the new gallery.
                if (directory != null) generation++
                if (old != null) File(payloads, old.payload).delete()
            }
            return true
        } finally {
            synchronized(this) {
                preparing.remove(fresh.name)
                if (!installed) fresh.delete()
            }
        }
    }

    private fun removeAlbum(id: String) {
        val item = row(id) ?: return
        db.delete("covers", "album=?", arrayOf(id))
        File(payloads, item.payload).delete()
    }

    @Synchronized fun missing(token: Long, albumId: String) {
        if (isCurrent(token)) removeAlbum(albumId)
    }

    @Synchronized fun finish(token: Long, albums: Set<String>) {
        if (!isCurrent(token)) return
        val gone = db.rawQuery("SELECT album FROM covers", null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    if (id !in albums) add(id)
                }
            }
        }
        gone.forEach(::removeAlbum)
    }

    @Synchronized fun invalidate(id: String) {
        captures.keys.removeAll { within(it, id) }
        invalidateRows(id)
    }

    private fun invalidateRows(id: String) {
        val selected = root ?: return
        if (within(selected, id)) {
            generation++
            db.beginTransaction()
            try {
                db.delete("covers", null, null)
                db.delete("library_stat", null, null)
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            removeOrphans()
            return
        }
        val album = if (albumName(id) != null) id else id.removeSuffix("/.thumb")
        if (albumName(album) != null) {
            generation++
            removeAlbum(album)
        }
    }

    /** A capture is bound to one gallery and one selection lifetime, independent of other galleries. */
    inner class Capture internal constructor(val root: String, val album: String, val cover: String) : Closeable {
        fun isCurrent(): Boolean = synchronized(this@OfflineCovers) {
            captures[cover] === this && writers.keys.none { within(cover, it) }
        }

        fun requireSpace(bytes: Long) = this@OfflineCovers.requireSpace(bytes)

        fun publish(directory: CoverStat, album: CoverStat, cover: CoverStat, bytes: ByteArray): Boolean =
            directory.doc == root && album.doc == this.album && cover.doc == this.cover &&
                putCover(directory, album, cover, bytes, ::isCurrent)

        override fun close() {
            synchronized(this@OfflineCovers) { captures.remove(cover, this) }
        }
    }

    @Synchronized fun beginWrite(id: String): CoverWrite {
        val selected = root
        if (!id.endsWith("/.thumb") && (selected == null || !within(selected, id) && albumName(id) == null)) {
            return CoverWrite { null }
        }
        val group = writers.getOrPut(id) {
            invalidate(id)
            val album = id.substringBeforeLast('/')
            val candidate = if (selected != null && id.endsWith("/.thumb") &&
                albumName(album)?.startsWith('.') == false) {
                Capture(selected, album, id).also { captures[id] = it }
            } else null
            OpenWrites(candidate)
        }
        group.count++
        return object : CoverWrite {
            private var closed = false
            override fun finish(result: CoverWriteResult): Capture? = synchronized(this@OfflineCovers) {
                if (closed) return@synchronized null
                closed = true
                // A write survives an unchanged close, but a failed descriptor vetoes the shared bytes.
                if (group.result == CoverWriteResult.UNCHANGED || result == CoverWriteResult.FAILED) {
                    group.result = result
                }
                if (--group.count != 0) return@synchronized null
                writers.remove(id)
                val candidate = group.candidate
                if (group.result == CoverWriteResult.WRITTEN && candidate?.isCurrent() == true) {
                    try {
                        invalidateRows(id)
                        candidate
                    } catch (e: Exception) {
                        candidate.close()
                        throw e
                    }
                } else {
                    invalidate(id)
                    null
                }
            }
        }
    }

    @Synchronized override fun close() {
        root = null
        generation++
        captures.clear()
        db.close()
    }
}
