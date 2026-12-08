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

/** Private persistent LRU cache of SAF document thumbnails, keyed by public document ID and size bucket. */
internal class ThumbnailCache(
    directory: File,
    maxBytes: Long = DEFAULT_MAX_BYTES,
    private val minimumFree: () -> Long,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : Closeable {
    companion object {
        const val MIN_MAX_MIB = 64
        const val DEFAULT_MAX_MIB = 256
        const val MAX_MAX_MIB = 2048
        const val DEFAULT_MAX_BYTES = DEFAULT_MAX_MIB.toLong() * 1024L * 1024L
        const val BUCKET_SMALL = 256
        const val BUCKET_LARGE = 512

        private const val PREFS_NAME = "thumbnail-prewarm"
        private const val KEY_CACHE_MAX_MIB = "cache_max_mib"

        private var instance: ThumbnailCache? = null

        fun bucketFor(width: Int, height: Int): Int =
            if (maxOf(width, height) <= BUCKET_SMALL) BUCKET_SMALL else BUCKET_LARGE

        fun privateDirectory(context: Context): File =
            File(context.applicationContext.noBackupFilesDir, "thumbnails")

        fun configuredMaxMiB(context: Context): Int {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getInt(KEY_CACHE_MAX_MIB, DEFAULT_MAX_MIB).coerceIn(MIN_MAX_MIB, MAX_MAX_MIB)
        }

        fun configuredMaxBytes(context: Context): Long =
            configuredMaxMiB(context).toLong() * 1024L * 1024L

        fun setConfiguredMaxMiB(context: Context, maxMiB: Int) {
            require(maxMiB in MIN_MAX_MIB..MAX_MAX_MIB) {
                "Thumbnail cache limit must be between $MIN_MAX_MIB and $MAX_MAX_MIB MiB"
            }
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_CACHE_MAX_MIB, maxMiB)
                .commit()
            existing(context)?.setMaxBytes(maxMiB.toLong() * 1024L * 1024L)
        }

        @Synchronized fun existing(context: Context): ThumbnailCache? {
            instance?.let { return it }
            if (!File(privateDirectory(context), "index.db").isFile) return null
            return get(context)
        }

        @Synchronized fun get(context: Context): ThumbnailCache = instance ?: ThumbnailCache(
            privateDirectory(context),
            maxBytes = configuredMaxBytes(context),
            minimumFree = {
                PerformanceController.options.value(PerformanceField.FREE) * PerformanceField.FREE.multiplier
            },
        ).also { instance = it }

        private fun escapeLike(value: String): String = buildString(value.length) {
            for (ch in value) {
                if (ch == '\\' || ch == '%' || ch == '_') append('\\')
                append(ch)
            }
        }
    }

    data class Stats(val count: Int, val bytes: Long, val maxBytes: Long)

    private var maxBytes: Long = maxBytes.coerceAtLeast(1L)
    private val payloads = File(directory, "images")
    private val db: SQLiteDatabase
    private val preparing = mutableSetOf<String>()
    private var generation = 0L
    private var closed = false

    init {
        require(maxBytes > 0L) { "maxBytes must be positive" }
        if (!payloads.isDirectory && !payloads.mkdirs()) {
            throw IOException("Cannot create private thumbnail directory")
        }
        db = SQLiteDatabase.openDatabase(
            File(directory, "index.db"),
            SQLiteDatabase.OpenParams.Builder()
                .addOpenFlags(SQLiteDatabase.CREATE_IF_NECESSARY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
                .setJournalMode("DELETE")
                .setSynchronousMode("FULL")
                .build(),
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS thumbnails(
                doc TEXT NOT NULL,
                bucket INTEGER NOT NULL,
                size INTEGER NOT NULL,
                mtime INTEGER NOT NULL,
                mime TEXT NOT NULL,
                bytes INTEGER NOT NULL,
                atime INTEGER NOT NULL,
                payload TEXT NOT NULL UNIQUE,
                PRIMARY KEY(doc, bucket)
            )""",
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS thumbnails_by_atime ON thumbnails(atime)")
        removeOrphans()
        trimToMaxBytesLocked(bumpGeneration = false)
    }

    // A crash may leave a payload on either side of the SQLite commit. Only committed names are live.
    private fun removeOrphans() {
        val files = payloads.listFiles() ?: return
        val live = synchronized(this) {
            db.rawQuery("SELECT payload FROM thumbnails", null).use { cursor ->
                buildSet {
                    addAll(preparing)
                    while (cursor.moveToNext()) add(cursor.getString(0))
                }
            }
        }
        for (file in files) {
            if (file.name !in live) synchronized(this) {
                if (file.name !in preparing && DatabaseUtils.longForQuery(
                        db,
                        "SELECT count(*) FROM thumbnails WHERE payload=?",
                        arrayOf(file.name),
                    ) == 0L
                ) {
                    file.delete()
                }
            }
        }
    }

    private fun hasFreeSpace(neededBytes: Long): Boolean {
        val free = payloads.usableSpace
        val reserve = minimumFree()
        return neededBytes <= free && free - neededBytes >= reserve
    }

    @Synchronized fun open(publicDocId: String, size: Long, modTime: Long, bucket: Int): ParcelFileDescriptor? {
        val payload = db.rawQuery(
            "SELECT size, mtime, payload FROM thumbnails WHERE doc=? AND bucket=?",
            arrayOf(publicDocId, bucket.toString()),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            if (cursor.getLong(0) != size || cursor.getLong(1) != modTime) return null
            cursor.getString(2)
        }
        val file = File(payloads, payload)
        val descriptor = try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (_: FileNotFoundException) {
            db.delete("thumbnails", "doc=? AND bucket=?", arrayOf(publicDocId, bucket.toString()))
            return null
        }
        try {
            db.execSQL(
                "UPDATE thumbnails SET atime=? WHERE doc=? AND bucket=?",
                arrayOf<Any>(nowMillis(), publicDocId, bucket),
            )
        } catch (e: Exception) {
            descriptor.close()
            throw e
        }
        return descriptor
    }

    @Synchronized fun hasFresh(publicDocId: String, size: Long, modTime: Long, bucket: Int): Boolean {
        val payload = db.rawQuery(
            "SELECT size, mtime, payload FROM thumbnails WHERE doc=? AND bucket=?",
            arrayOf(publicDocId, bucket.toString()),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return false
            if (cursor.getLong(0) != size || cursor.getLong(1) != modTime) return false
            cursor.getString(2)
        }
        if (File(payloads, payload).isFile) return true
        db.delete("thumbnails", "doc=? AND bucket=?", arrayOf(publicDocId, bucket.toString()))
        return false
    }

    enum class PutResult {
        STORED,
        CACHE_FULL,
        REJECTED,
    }

    @Synchronized fun currentGeneration(): Long = generation

    fun put(
        publicDocId: String,
        size: Long,
        modTime: Long,
        mimeType: String,
        bucket: Int,
        bytes: ByteArray,
        expectedGeneration: Long? = null,
    ): Boolean = putInternal(
        publicDocId = publicDocId,
        size = size,
        modTime = modTime,
        mimeType = mimeType,
        bucket = bucket,
        bytes = bytes,
        expectedGeneration = expectedGeneration,
        allowEviction = true,
    ) == PutResult.STORED

    /**
     * Atomically stores a pre-warmed thumbnail only if it fits within [maxBytes] and the device's
     * free-space reserve without evicting any existing entries.
     */
    fun putIfRoom(
        publicDocId: String,
        size: Long,
        modTime: Long,
        mimeType: String,
        bucket: Int,
        bytes: ByteArray,
        expectedGeneration: Long? = null,
    ): PutResult = putInternal(
        publicDocId = publicDocId,
        size = size,
        modTime = modTime,
        mimeType = mimeType,
        bucket = bucket,
        bytes = bytes,
        expectedGeneration = expectedGeneration,
        allowEviction = false,
    )

    private fun putInternal(
        publicDocId: String,
        size: Long,
        modTime: Long,
        mimeType: String,
        bucket: Int,
        bytes: ByteArray,
        expectedGeneration: Long?,
        allowEviction: Boolean,
    ): PutResult {
        val byteCount = bytes.size.toLong()
        if (byteCount <= 0L) return PutResult.REJECTED
        val (fresh, startGeneration) = synchronized(this) {
            if (byteCount > maxBytes) {
                return if (allowEviction) PutResult.REJECTED else PutResult.CACHE_FULL
            }
            if (closed || (expectedGeneration != null && generation != expectedGeneration)) {
                return PutResult.REJECTED
            }
            if (!hasFreeSpace(byteCount)) {
                return if (allowEviction) PutResult.REJECTED else PutResult.CACHE_FULL
            }
            if (!allowEviction) {
                var replacedBytes = 0L
                db.rawQuery(
                    "SELECT bytes FROM thumbnails WHERE doc=? AND bucket=?",
                    arrayOf(publicDocId, bucket.toString()),
                ).use { cursor ->
                    if (cursor.moveToFirst()) {
                        replacedBytes = cursor.getLong(0)
                    }
                }
                val totalBytes = DatabaseUtils.longForQuery(
                    db,
                    "SELECT COALESCE(SUM(bytes), 0) FROM thumbnails",
                    null,
                )
                if (totalBytes - replacedBytes + byteCount > maxBytes) {
                    return PutResult.CACHE_FULL
                }
            }
            File.createTempFile("thumb-", null, payloads).also { preparing.add(it.name) } to generation
        }
        var installed = false
        val obsoletePayloads = mutableListOf<String>()
        try {
            fresh.outputStream().use {
                it.write(bytes)
                it.fd.sync()
            }
            val dirFd = Os.open(payloads.path, OsConstants.O_RDONLY, 0)
            try {
                Os.fsync(dirFd)
            } finally {
                Os.close(dirFd)
            }
            synchronized(this) {
                if (closed ||
                    generation != startGeneration ||
                    (expectedGeneration != null && generation != expectedGeneration)
                ) {
                    return PutResult.REJECTED
                }
                if (byteCount > maxBytes) {
                    return if (allowEviction) PutResult.REJECTED else PutResult.CACHE_FULL
                }
                if (!hasFreeSpace(0L)) {
                    return if (allowEviction) PutResult.REJECTED else PutResult.CACHE_FULL
                }
                val now = nowMillis()
                db.beginTransaction()
                try {
                    var replacedBytes = 0L
                    var replacedPayload: String? = null
                    db.rawQuery(
                        "SELECT bytes, payload FROM thumbnails WHERE doc=? AND bucket=?",
                        arrayOf(publicDocId, bucket.toString()),
                    ).use { cursor ->
                        if (cursor.moveToFirst()) {
                            replacedBytes = cursor.getLong(0)
                            replacedPayload = cursor.getString(1)
                        }
                    }
                    val totalBytes = DatabaseUtils.longForQuery(
                        db,
                        "SELECT COALESCE(SUM(bytes), 0) FROM thumbnails",
                        null,
                    )
                    var projectedBytes = totalBytes - replacedBytes + byteCount
                    if (projectedBytes > maxBytes) {
                        if (!allowEviction) {
                            return PutResult.CACHE_FULL
                        }
                        val evictedKeys = mutableListOf<Pair<String, Int>>()
                        db.rawQuery(
                            "SELECT doc, bucket, bytes, payload FROM thumbnails " +
                                "WHERE NOT (doc=? AND bucket=?) ORDER BY atime ASC, rowid ASC",
                            arrayOf(publicDocId, bucket.toString()),
                        ).use { cursor ->
                            while (projectedBytes > maxBytes && cursor.moveToNext()) {
                                evictedKeys.add(cursor.getString(0) to cursor.getInt(1))
                                projectedBytes -= cursor.getLong(2)
                                obsoletePayloads.add(cursor.getString(3))
                            }
                        }
                        for ((evictDoc, evictBucket) in evictedKeys) {
                            db.delete(
                                "thumbnails",
                                "doc=? AND bucket=?",
                                arrayOf(evictDoc, evictBucket.toString()),
                            )
                        }
                    }
                    val values = ContentValues().apply {
                        put("doc", publicDocId)
                        put("bucket", bucket)
                        put("size", size)
                        put("mtime", modTime)
                        put("mime", mimeType)
                        put("bytes", byteCount)
                        put("atime", now)
                        put("payload", fresh.name)
                    }
                    db.replaceOrThrow("thumbnails", null, values)
                    db.setTransactionSuccessful()
                    replacedPayload?.let { obsoletePayloads.add(it) }
                } finally {
                    db.endTransaction()
                }
                installed = true
                preparing.remove(fresh.name)
            }
            for (payload in obsoletePayloads) {
                File(payloads, payload).delete()
            }
            return PutResult.STORED
        } finally {
            if (!installed) {
                synchronized(this) {
                    preparing.remove(fresh.name)
                    fresh.delete()
                }
            }
        }
    }

    @Synchronized fun isFullForPrewarm(neededBytes: Long = 0L): Boolean {
        val needed = neededBytes.coerceAtLeast(0L)
        val used = stats().bytes
        if (needed >= maxBytes || used >= maxBytes - needed) return true
        return !hasFreeSpace(needed)
    }

    @Synchronized fun invalidate(publicDocId: String) {
        generation++
        val prefix = documentChildPrefix(publicDocId)
        val likePattern = "${escapeLike(prefix)}%"
        val victims = mutableListOf<Triple<String, Int, String>>()
        db.rawQuery(
            "SELECT doc, bucket, payload FROM thumbnails WHERE doc=? OR doc LIKE ? ESCAPE '\\'",
            arrayOf(publicDocId, likePattern),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val doc = cursor.getString(0)
                if (doc == publicDocId || doc.startsWith(prefix)) {
                    victims.add(Triple(doc, cursor.getInt(1), cursor.getString(2)))
                }
            }
        }
        deleteVictims(victims)
    }

    @Synchronized fun purgeRemotePrefix(publicRemoteId: String) {
        if (publicRemoteId.isEmpty()) return
        generation++
        val prefix = "$publicRemoteId:"
        val likePattern = "${escapeLike(prefix)}%"
        val victims = mutableListOf<Triple<String, Int, String>>()
        db.rawQuery(
            "SELECT doc, bucket, payload FROM thumbnails WHERE doc LIKE ? ESCAPE '\\'",
            arrayOf(likePattern),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val doc = cursor.getString(0)
                if (doc.startsWith(prefix)) {
                    victims.add(Triple(doc, cursor.getInt(1), cursor.getString(2)))
                }
            }
        }
        deleteVictims(victims)
    }

    private fun deleteVictims(victims: List<Triple<String, Int, String>>) {
        if (victims.isEmpty()) return
        db.beginTransaction()
        try {
            for ((doc, bucket, _) in victims) {
                db.delete("thumbnails", "doc=? AND bucket=?", arrayOf(doc, bucket.toString()))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        for ((_, _, payload) in victims) {
            File(payloads, payload).delete()
        }
    }

    private fun trimToMaxBytesLocked(bumpGeneration: Boolean) {
        if (closed) return
        var totalBytes = DatabaseUtils.longForQuery(
            db,
            "SELECT COALESCE(SUM(bytes), 0) FROM thumbnails",
            null,
        )
        if (totalBytes <= maxBytes) return
        val victims = mutableListOf<Triple<String, Int, String>>()
        db.rawQuery(
            "SELECT doc, bucket, bytes, payload FROM thumbnails ORDER BY atime ASC, rowid ASC",
            null,
        ).use { cursor ->
            while (totalBytes > maxBytes && cursor.moveToNext()) {
                victims.add(Triple(cursor.getString(0), cursor.getInt(1), cursor.getString(3)))
                totalBytes -= cursor.getLong(2)
            }
        }
        if (victims.isNotEmpty()) {
            if (bumpGeneration) {
                generation++
            }
            deleteVictims(victims)
        }
    }

    @Synchronized fun setMaxBytes(newMaxBytes: Long) {
        require(newMaxBytes > 0L) { "Thumbnail cache limit must be positive" }
        maxBytes = newMaxBytes
        trimToMaxBytesLocked(bumpGeneration = true)
    }

    @Synchronized fun clear() {
        generation++
        db.beginTransaction()
        try {
            db.delete("thumbnails", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        removeOrphans()
    }

    @Synchronized fun stats(): Stats = db.rawQuery(
        "SELECT count(*), COALESCE(SUM(bytes), 0) FROM thumbnails",
        null,
    ).use { cursor ->
        if (cursor.moveToFirst()) Stats(cursor.getInt(0), cursor.getLong(1), maxBytes)
        else Stats(0, 0L, maxBytes)
    }

    @Synchronized override fun close() {
        closed = true
        generation++
        db.close()
    }
}
