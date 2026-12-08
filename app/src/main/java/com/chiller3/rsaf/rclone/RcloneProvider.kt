/*
 * SPDX-FileCopyrightText: 2023-2026 Andrew Gunnerson
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.rsaf.rclone

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.Point
import android.os.BadParcelableException
import android.os.Binder
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.NetworkOnMainThreadException
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import android.os.Process
import android.os.ProxyFileDescriptorCallback
import android.os.SystemClock
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import android.security.KeyChain
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import android.util.Size
import android.webkit.MimeTypeMap
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.chiller3.rsaf.AppLock
import com.chiller3.rsaf.BuildConfig
import com.chiller3.rsaf.Notifications
import com.chiller3.rsaf.Permissions
import com.chiller3.rsaf.Preferences
import com.chiller3.rsaf.R
import com.chiller3.rsaf.binding.rcbridge.RbError
import com.chiller3.rsaf.binding.rcbridge.RbFile
import com.chiller3.rsaf.binding.rcbridge.Rcbridge
import com.chiller3.rsaf.extension.toException
import com.chiller3.rsaf.extension.toSingleLineString
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.read

class RcloneProvider : DocumentsProvider(), SharedPreferences.OnSharedPreferenceChangeListener {
    companion object {
        private val TAG = RcloneProvider::class.java.simpleName

        const val MIME_TYPE_BINARY = "application/octet-stream"

        const val ANDROID_SEMANTICS_ATTEMPTS = 32
        private const val THUMBNAIL_JPEG_QUALITY = 82
        private const val THUMBNAIL_MIME_TYPE = "image/jpeg"

        private val DEFAULT_ROOT_PROJECTION: Array<String> = arrayOf(
            DocumentsContract.Root.COLUMN_ROOT_ID,
            DocumentsContract.Root.COLUMN_FLAGS,
            DocumentsContract.Root.COLUMN_ICON,
            DocumentsContract.Root.COLUMN_TITLE,
            DocumentsContract.Root.COLUMN_SUMMARY,
            DocumentsContract.Root.COLUMN_DOCUMENT_ID,
            DocumentsContract.Root.COLUMN_CAPACITY_BYTES,
            DocumentsContract.Root.COLUMN_AVAILABLE_BYTES,
        )
        private val DEFAULT_DOCUMENT_PROJECTION: Array<String> = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_FLAGS,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        private const val ROOT_FLAGS =
            DocumentsContract.Root.FLAG_SUPPORTS_CREATE or
            DocumentsContract.Root.FLAG_SUPPORTS_IS_CHILD
        // rclone can handle all of these. We don't try to detect readability or writability and
        // just let things fail during the actual file operations. Detecting beforehand would be a
        // TOCTOU issue anyway.
        private const val DOCUMENT_FLAGS =
            DocumentsContract.Document.FLAG_SUPPORTS_COPY or
            DocumentsContract.Document.FLAG_SUPPORTS_DELETE or
            DocumentsContract.Document.FLAG_SUPPORTS_MOVE or
            DocumentsContract.Document.FLAG_SUPPORTS_REMOVE or
            DocumentsContract.Document.FLAG_SUPPORTS_RENAME or
            DocumentsContract.Document.FLAG_SUPPORTS_WRITE
        private val DIRECTORY_PERMS =
            OsConstants.S_IRWXU or
            OsConstants.S_IRGRP or OsConstants.S_IXGRP or
            OsConstants.S_IROTH or OsConstants.S_IXOTH
        private val FILE_PERMS =
            OsConstants.S_IRUSR or OsConstants.S_IWUSR or
            OsConstants.S_IRGRP or
            OsConstants.S_IROTH

        private fun getRootProjection(projection: Array<String>?): Array<String> =
            if (projection.isNullOrEmpty()) {
                DEFAULT_ROOT_PROJECTION
            } else {
                projection
            }

        private fun getDocumentProjection(projection: Array<String>?): Array<String> =
            if (projection.isNullOrEmpty()) {
                DEFAULT_DOCUMENT_PROJECTION
            } else {
                projection
            }

        fun documentsUiIntent(remote: String) = Intent(Intent.ACTION_VIEW).apply {
            val uri = DocumentsContract.buildRootUri(BuildConfig.DOCUMENTS_AUTHORITY, remote)
            setDataAndType(uri, DocumentsContract.Root.MIME_TYPE_ITEM)
        }

        private fun updateShortcuts(context: Context, remoteConfigs: Map<String, RcloneRpc.RemoteConfig>) {
            val icon = IconCompat.createWithResource(context, R.mipmap.ic_launcher)
            val maxShortcuts = ShortcutManagerCompat.getMaxShortcutCountPerActivity(context)
            val shortcuts = mutableListOf<ShortcutInfoCompat>()
            var rank = 0

            for ((remote, config) in remoteConfigs) {
                if (!RemoteDocuments.canShare(remote) || config.hardBlockedOrDefault || !config.dynamicShortcutOrDefault) {
                    continue
                }

                if (rank < maxShortcuts) {
                    val shortcut = ShortcutInfoCompat.Builder(context, remote)
                        .setShortLabel(remote)
                        .setIcon(icon)
                        .setIntent(documentsUiIntent(remote))
                        .setRank(rank)
                        .build()

                    shortcuts.add(shortcut)
                }

                rank += 1
            }

            if (rank > maxShortcuts) {
                Log.w(TAG, "Truncating dynamic shortcuts from $rank to $maxShortcuts")
            }

            // We can't report usage because the shortcut opens DocumentsUI directly.
            @SuppressLint("ReportShortcutUsage")
            if (!ShortcutManagerCompat.setDynamicShortcuts(context, shortcuts)) {
                Log.w(TAG, "Failed to update dynamic shortcuts")
            }
        }

        /**
         * Notify SAF that [queryRoots] should be performed again.
         *
         * This should be called whenever the remotes or [Preferences.pretendLocal] change.
         */
        fun notifyRootsChanged(context: Context) {
            Log.d(TAG, "Notifying system of new SAF roots")
            val rootsUri = DocumentsContract.buildRootsUri(BuildConfig.DOCUMENTS_AUTHORITY)
            context.contentResolver.notifyChange(rootsUri, null)

            Log.d(TAG, "Updating dynamic shortcuts")
            updateShortcuts(context, RcloneRpc.remoteConfigs)
        }

        /** Split a document ID into the remote and path. */
        fun splitRemote(documentId: String): Pair<String, String> {
            val error = RbError()
            val split = Rcbridge.rbRemoteSplit(documentId, error)
                ?: throw error.toException("rbRemoteSplit")

            return Pair(split.remote, split.path)
        }

        /** Split a document ID into the parent document ID and leaf name. */
        fun splitPath(documentId: String): Pair<String, String> {
            val error = RbError()
            val split = Rcbridge.rbPathSplit(documentId, error)
                ?: throw error.toException("rbPathSplit")

            return Pair(split.parentDoc, split.leafName)
        }

        /**
         * Split a document ID or filename into the base and file extension
         *
         * @param isDir if true, the name is treated as a directory name and the returned extension
         * will always be null
         * @return Base component and extension. Neither include the dot delimiter.
         */
        private fun splitExt(documentIdOrName: String,
                             isDir: Boolean = false): Pair<String, String?> {
            val (parent, name) = splitPath(documentIdOrName)
            val dot = name.lastIndexOf('.')

            // A leading dot belongs to the basename (for example, .nomedia).
            val (baseName, ext) = if (dot <= 0 || isDir) {
                Pair(name, null)
            } else {
                Pair(name.substring(0, dot), name.substring(dot + 1))
            }

            return Pair(Rcbridge.rbPathJoin(parent, baseName), ext)
        }

        /** Split a document ID into its path components, starting at the remote root. */
        private fun splitComponents(documentId: String): List<String> {
            val components = arrayListOf<String>()
            var currentDoc = documentId

            while (true) {
                val (parent, name) = splitPath(currentDoc)

                if (name.isNotEmpty()) {
                    components.add(name)
                }

                if (parent.isEmpty() || parent.indexOf(':') == parent.lastIndex) {
                    // Root of the remote.
                    components.add(parent)
                    break
                }

                currentDoc = parent
            }

            return components.asReversed()
        }

        /**
         * Convert a list of path components to a list of document IDs representing each part of the
         * path. The list of components must be absolute, as the first component will be treated as
         * the remote.
         */
        private fun componentsToDocumentIds(components: List<String>): List<String> {
            var documentId = ""

            return components.mapIndexed { index, name ->
                if (index == 0) {
                    documentId = name
                } else {
                    documentId = Rcbridge.rbPathJoin(documentId, name)
                }

                documentId
            }
        }

        /**
         * Construct a document ID with a counter.
         *
         * The counter is added before the optional extension if provided. If the counter is zero,
         * it is omitted.
         */
        private fun pathWithCounter(docBase: String, ext: String?, counter: Int): String =
            buildString {
                append(docBase)

                if (counter != 0) {
                    append('(')
                    append(counter)
                    append(')')
                }

                if (ext != null) {
                    append('.')
                    append(ext)
                }
            }

        /** Method for determining if there's a conflicting target path. */
        private enum class ConflictDetection {
            /** The path will be stat'ed to determine if it exists. */
            STAT,
            /**
             * The operation will throw [ErrnoException] with [OsConstants.EEXIST] if the path
             * already exists.
             */
            EEXIST,
        }

        /**
         * Find a unique document that does not exist by adding a counter suffix if needed.
         *
         * @param method The method for determining if the target path already exists.
         *
         * @throws IOException if [ErrnoException] with [OsConstants.EEXIST] is thrown every time
         */
        private fun retryUnique(baseDocumentId: String, ext: String?, method: ConflictDetection,
                                block: (String) -> Unit): String {
            for (counter in 0 until ANDROID_SEMANTICS_ATTEMPTS) {
                val documentId = pathWithCounter(baseDocumentId, ext, counter)

                if (method == ConflictDetection.STAT && documentExists(documentId)) {
                    continue
                }

                try {
                    block(documentId)
                } catch (e: ErrnoException) {
                    if (method == ConflictDetection.EEXIST && e.errno == OsConstants.EEXIST) {
                        continue
                    } else {
                        throw e
                    }
                }
                return documentId
            }

            throw FileNotFoundException("Failed to find unique file")
        }

        /**
         * Check if a document exists.
         *
         * This does not throw.
         */
        private fun documentExists(documentId: String): Boolean =
            Rcbridge.rbDocStat(documentId, null) != null

        /**
         * Check if a document is a directory.
         *
         * This does not throw.
         */
        private fun documentIsDir(documentId: String): Boolean {
            val stat = Rcbridge.rbDocStat(documentId, null) ?: return false
            return OsConstants.S_ISDIR(stat.mode.toInt())
        }

        private fun mimeTypeForFileName(name: String): String {
            val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            return if (mimeType.isNullOrEmpty()) MIME_TYPE_BINARY else mimeType
        }

        /**
         * Add a cursor row corresponding to a document directory entry.
         *
         * If the MIME type cannot be determined from the filename, then it is set to
         * [MIME_TYPE_BINARY].
         */
        private fun addDocumentRow(row: MatrixCursor.RowBuilder, entry: CoverStat,
                                   allowThumbnails: Boolean) {
            var flags = DOCUMENT_FLAGS
            val mimeType: String

            if (OsConstants.S_ISDIR(entry.mode.toInt())) {
                flags = flags or DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE
                mimeType = DocumentsContract.Document.MIME_TYPE_DIR
            } else {
                mimeType = mimeTypeForFileName(entry.name)
            }

            if (allowThumbnails) {
                flags = flags or DocumentsContract.Document.FLAG_SUPPORTS_THUMBNAIL
            }

            row.add(DocumentsContract.Document.COLUMN_DOCUMENT_ID, entry.doc)
            row.add(DocumentsContract.Document.COLUMN_MIME_TYPE, mimeType)
            row.add(DocumentsContract.Document.COLUMN_DISPLAY_NAME, entry.name)
            row.add(DocumentsContract.Document.COLUMN_FLAGS, flags)
            row.add(DocumentsContract.Document.COLUMN_SIZE, entry.size)
            row.add(DocumentsContract.Document.COLUMN_LAST_MODIFIED, entry.modTime)
        }

        private fun remoteConfigForDocument(
            documentId: String,
            configs: Map<String, RcloneRpc.RemoteConfig> = RcloneRpc.remoteConfigs,
        ): Pair<String, RcloneRpc.RemoteConfig> {
            val remote = splitRemote(documentId).first.trimEnd(':')
            if (remote.isEmpty()) {
                // Local paths are not exposed remotes in SAF.
                throw IllegalArgumentException("Document ID is local file path")
            }

            val config = configs[remote]
                ?: throw IllegalArgumentException("Remote does not exist: $remote")

            return remote to config
        }

        private fun <T> List<T>.startsWith(prefix: List<T>): Boolean =
            prefix.size <= size && prefix.withIndex().all { it.value == this[it.index] }
    }

    private lateinit var prefs: Preferences
    private lateinit var notifications: Notifications

    // DocumentsProvider checks the URI grant before these callbacks. Other granted clients
    // keep their ordinary VFS view, including when the gallery cover has changed remotely.
    private fun usesOfflineCovers(): Boolean =
        Binder.getCallingUid() == Process.myUid() || callingPackage == "com.xjs.ehviewer"

    // The client can rename a temporary file before Android delivers its proxy release or
    // the background thread closes the native handle. Track each descriptor until native close.
    private val descriptorMonitor = Object()
    private val openDescriptors = mutableSetOf<ProxyFd>()
    private val thumbnailPipeline = ThumbnailPipeline(concurrency = 2)
    private val thumbnailPipes = Executors.newCachedThreadPool { task ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            task.run()
        }, "ThumbnailPipe")
    }
    private val coverSaves = Executors.newSingleThreadExecutor()
    private val coverReadGate = CoverReadGate()

    private val trustStoreListener = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == KeyChain.ACTION_TRUST_STORE_CHANGED) {
                Rcbridge.rbReloadCerts()
            }
        }
    }

    private fun waitForSourceDescriptors(documentId: String, includeReaders: Boolean = false) {
        val path = splitComponents(documentId)
        val started = SystemClock.elapsedRealtime()
        synchronized(descriptorMonitor) {
            while (true) {
                val matching = openDescriptors.filter { (includeReaders || it.isWrite) && it.components.startsWith(path) }
                if (matching.isEmpty()) return
                // A client can still be using its descriptor. Allow more time for a rename only
                // once Android has released every matching descriptor and local close is underway.
                val timeout = if (includeReaders && matching.all { it.released }) 30_000L else 1_500L
                val remaining = started + timeout - SystemClock.elapsedRealtime()
                if (remaining <= 0) throw ErrnoException("File is still in use", OsConstants.EBUSY)
                descriptorMonitor.wait(remaining)
            }
        }
    }

    private inline fun commitDependentOperation(name: String, block: (RbError) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 3_000
        while (true) {
            val error = RbError()
            if (block(error)) return
            if (error.code.toInt() != OsConstants.EBUSY || !PerformanceController.online ||
                PerformanceController.options.paused || SystemClock.elapsedRealtime() >= deadline) {
                throw error.toException(name)
            }
            Thread.sleep(150)
        }
    }

    private fun debugLog(msg: String) {
        if (prefs.isDebugMode) {
            Log.d(TAG, msg)
        }
    }

    private fun notifyChildrenChanged(parentDocumentId: String) {
        debugLog("notifyChildrenChanged($parentDocumentId)")
        ImagePrefetch.invalidate(parentDocumentId)

        val uri = DocumentsContract.buildChildDocumentsUri(
            BuildConfig.DOCUMENTS_AUTHORITY, RemoteDocuments.toPublic(parentDocumentId))
        context!!.contentResolver.notifyChange(uri, null)
    }

    override fun onCreate(): Boolean {
        val context = context!!

        prefs = Preferences(context)
        prefs.registerListener(this)

        notifications = Notifications(context)

        // Some of the rclone backend packages' init() functions set default values based on the
        // value of config.GetCacheDir(). However, there's no way to call config.SetCacheDir() early
        // enough that it'll be set before those init() functions. Instead, we'll set the
        // XDG_CACHE_HOME environment variable to achieve the same effect. Environment variables set
        // in libc's global environ variable are never read by golang, so rcbridge has an envhack
        // package to explicitly copy env vars from C land to Go land.
        Os.setenv("XDG_CACHE_HOME", context.filesDir.path, true)

        // We use filesDir for rclone's cache directory to avoid data loss due to removal of the VFS
        // cache directory. It may be holding pending uploads. We just need to make sure the legacy
        // directory gets moved, which is just done on the main thread since a single rename syscall
        // is fast enough.
        try {
            Os.rename(
                File(context.cacheDir, "rclone").path,
                File(context.filesDir, "rclone").path,
            )
        } catch (e: ErrnoException) {
            if (e.errno != OsConstants.ENOENT) {
                Log.w(TAG, "Failed to move legacy cache directory", e)
            }
        }

        Rcbridge.rbInit()
        Rcbridge.rbSetAndroidAccountTokens(AndroidDriveTokens(context))
        RcloneConfig.init(context)
        RemoteDocuments.init(context)
        PerformanceController.init(context)
        updateRcloneVerbosity()

        context.registerReceiver(
            trustStoreListener,
            IntentFilter(KeyChain.ACTION_TRUST_STORE_CHANGED),
        )

        return true
    }

    private fun updateRcloneVerbosity() {
        val verbosity = if (prefs.isDebugMode) {
            if (prefs.verboseRcloneLogs) {
                2L
            } else {
                1L
            }
        } else {
            0L
        }
        Rcbridge.rbSetLogVerbosity(verbosity)
    }

    override fun shutdown() {
        coverSaves.shutdown()
        coverSaves.awaitTermination(Long.MAX_VALUE, TimeUnit.DAYS)
        PerformanceController.shutdown()
        context!!.unregisterReceiver(trustStoreListener)

        prefs.unregisterListener(this)

        thumbnailPipeline.shutdown()
        thumbnailPipes.shutdown()
        thumbnailPipes.awaitTermination(5, TimeUnit.SECONDS)
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        when (key) {
            Preferences.PREF_PRETEND_LOCAL -> notifyRootsChanged(context!!)
            Preferences.PREF_DEBUG_MODE, Preferences.PREF_VERBOSE_RCLONE_LOGS ->
                updateRcloneVerbosity()
        }
    }

    private fun enforceNotBlocked(remote: String, config: RcloneRpc.RemoteConfig) {
        if (config.hardBlockedOrDefault) {
            throw SecurityException("Access to remote is hard blocked: $remote")
        }

        val softBlocked = config.softBlockedOrDefault
        if (softBlocked && AppLock.isLocked) {
            throw FileNotFoundException("Remote inaccessible while app is locked: $remote")
        }
    }

    /** Run [block] but only throw exceptions supported by [android.os.Parcel.writeException]. */
    private inline fun <R> withParcelableException(
        fnfOk: Boolean = true, mutatingDocument: String? = null, block: () -> R,
    ): R {
        try {
            mutatingDocument?.let(ChapterPrefetch::quiesce).use {
                val readLock = PerformanceController.providerLock.readLock()
                readLock.lock()
                try {
                    return block()
                } finally {
                    readLock.unlock()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Operation failed", e)

            // FileNotFoundException is handled locally in DocumentsProvider. All other exceptions
            // will be rethrown in the client app as the same type.

            when (e) {
                // See Parcel.getExceptionCode(). These can be thrown as is.
                is Parcelable,
                is SecurityException,
                is BadParcelableException,
                is IllegalArgumentException,
                is NullPointerException,
                is IllegalStateException,
                is NetworkOnMainThreadException,
                is UnsupportedOperationException -> throw e

                is FileNotFoundException -> if (fnfOk) {
                    throw e
                }

                is ErrnoException -> if (fnfOk && e.errno == OsConstants.ENOENT) {
                    throw FileNotFoundException(e.message)
                } else if (e.errno == OsConstants.EINVAL) {
                    throw IllegalArgumentException(e.message)
                } else if (e.errno == OsConstants.ENOSYS) {
                    throw UnsupportedOperationException(e.message)
                }
            }

            throw IllegalStateException(e.message)
        }
    }

    override fun queryRoots(projection: Array<String>?): Cursor {
        RemoteDocuments.retryPublication()
        return listRoots(projection)
    }

    private fun listRoots(projection: Array<String>?): Cursor = withParcelableException {
        debugLog("queryRoots(${projection.contentToString()})")

        val projection = getRootProjection(projection)
        val remoteConfigs = RcloneRpc.remoteConfigs

        return MatrixCursor(projection, remoteConfigs.size).apply {
            var flags = ROOT_FLAGS
            if (prefs.pretendLocal) {
                flags = flags or DocumentsContract.Root.FLAG_LOCAL_ONLY
            }

            for ((remote, config) in remoteConfigs) {
                if (!RemoteDocuments.isAvailable(remote) || !RemoteDocuments.canShare(remote)) continue
                if (config.hardBlockedOrDefault) {
                    debugLog("Skipping blocked remote: $remote")
                    continue
                }

                val usage = if (config.reportUsageOrDefault
                        && (DocumentsContract.Root.COLUMN_CAPACITY_BYTES in projection
                                || DocumentsContract.Root.COLUMN_AVAILABLE_BYTES in projection)) {
                    debugLog("Querying filesystem usage: $remote")
                    try {
                        RcloneRpc.getUsage("$remote:")
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to query filesystem usage: $remote", e)
                        null
                    }
                } else {
                    null
                }

                newRow().apply {
                    // Required
                    add(DocumentsContract.Root.COLUMN_ROOT_ID, remote)
                    add(DocumentsContract.Root.COLUMN_ICON, R.mipmap.ic_launcher)
                    add(DocumentsContract.Root.COLUMN_TITLE, remote)
                    add(DocumentsContract.Root.COLUMN_FLAGS, flags)
                    add(DocumentsContract.Root.COLUMN_DOCUMENT_ID, RemoteDocuments.toPublic("$remote:"))

                    usage?.total?.let {
                        debugLog("Remote reports total space: $remote: $it")
                        add(DocumentsContract.Root.COLUMN_CAPACITY_BYTES, it)
                    }
                    usage?.free?.let {
                        debugLog("Remote reports free space: $remote: $it")
                        add(DocumentsContract.Root.COLUMN_AVAILABLE_BYTES, it)
                    }
                }
            }
        }
    }

    override fun queryChildDocuments(
        publicParentDocumentId: String,
        projection: Array<String>?,
        sortOrder: String?,
    ): Cursor = withParcelableException {
        val parentDocumentId = RemoteDocuments.toNative(publicParentDocumentId)
        debugLog("queryChildDocuments($parentDocumentId, ${projection.contentToString()}, $sortOrder)")
        val (remote, config) = remoteConfigForDocument(parentDocumentId)
        enforceNotBlocked(remote, config)

        val error = RbError()
        val entries = Rcbridge.rbDocListDir(parentDocumentId, error)
            ?: throw error.toException("rbDocListDir")

        return MatrixCursor(getDocumentProjection(projection), entries.size().toInt()).apply {
            val pages = if (config.allowsImagePrefetch &&
                entries.size() <= 4096 && PerformanceController.options.prefetchWindow.signum() > 0) {
                mutableListOf<ImagePage>()
            } else null
            for (i in 0 until entries.size()) {
                val entry = entries.get(i)
                addDocumentRow(newRow(), entry.publicCoverStat(), config.thumbnailsOrDefault)
                if (OsConstants.S_ISREG(entry.mode.toInt())) {
                    pages?.add(ImagePage(entry.name, entry.doc, entry.size))
                }
            }
            if (pages != null) ImagePrefetch.listed(android.os.Binder.getCallingUid(), parentDocumentId, pages)
            else ImagePrefetch.invalidate(parentDocumentId)

            val uri = DocumentsContract.buildChildDocumentsUri(
                BuildConfig.DOCUMENTS_AUTHORITY, publicParentDocumentId)
            setNotificationUri(context!!.contentResolver, uri)
        }
    }

    override fun queryDocument(
        publicDocumentId: String,
        projection: Array<String>?,
    ): Cursor = withParcelableException {
        val documentId = RemoteDocuments.toNative(publicDocumentId)
        debugLog("queryDocument($documentId, ${projection.contentToString()})")
        val (remote, config) = remoteConfigForDocument(documentId)
        enforceNotBlocked(remote, config)

        val cached = if (usesOfflineCovers()) {
            CoverIndexAccess.withSelected(context!!) { it.stat(publicDocumentId) }
        } else null
        val entry = cached ?: run {
            val error = RbError()
            Rcbridge.rbDocStat(documentId, error)?.publicCoverStat() ?: throw error.toException("rbDocStat")
        }

        return MatrixCursor(getDocumentProjection(projection), 1).apply {
            addDocumentRow(newRow(), entry, config.thumbnailsOrDefault)
        }
    }

    /**
     * Check if a document is a child of another document.
     *
     * This does not perform I/O. The result is computed from the document IDs only.
     */
    override fun isChildDocument(
        publicParentDocumentId: String,
        publicDocumentId: String,
    ): Boolean = withParcelableException(false) {
        val parentDocumentId = RemoteDocuments.toNative(publicParentDocumentId)
        val documentId = RemoteDocuments.toNative(publicDocumentId)
        debugLog("isChildDocument($parentDocumentId, $documentId)")
        val configs = RcloneRpc.remoteConfigs
        for (id in arrayOf(parentDocumentId, documentId)) {
            val (remote, config) = remoteConfigForDocument(id, configs)
            enforceNotBlocked(remote, config)
        }

        // AOSP's FileSystemProvider [1] returns true [2] if parentDocumentId and documentId refer
        // to the same path, but this conflicts with the documented behavior of isChildDocument(),
        // which is supposed to test "if a document is descendant (child, grandchild, etc) from the
        // given parent". We'll match AOSP's behavior because some apps expect providers to behave
        // this way.
        //
        // [1] https://cs.android.com/android/platform/superproject/+/android-15.0.0_r36:frameworks/base/core/java/com/android/internal/content/FileSystemProvider.java;l=143
        // [2] https://cs.android.com/android/platform/superproject/+/android-15.0.0_r36:frameworks/base/core/java/android/os/FileUtils.java;l=1022

        val parentDocumentIdComponents = splitComponents(parentDocumentId)
        val documentIdComponents = splitComponents(documentId)

        return documentIdComponents.startsWith(parentDocumentIdComponents)
    }

    override fun findDocumentPath(
        publicParentDocumentId: String?,
        publicChildDocumentId: String,
    ): DocumentsContract.Path = withParcelableException {
        val parentDocumentId = publicParentDocumentId?.let(RemoteDocuments::toNative)
        val childDocumentId = RemoteDocuments.toNative(publicChildDocumentId)
        debugLog("findDocumentPath($parentDocumentId, $childDocumentId)")
        val configs = RcloneRpc.remoteConfigs
        for (id in arrayOf(parentDocumentId, childDocumentId)) {
            if (id != null) {
                val (remote, config) = remoteConfigForDocument(id, configs)
                enforceNotBlocked(remote, config)
            }
        }

        // The documentation does not say if this method should operate purely on paths or not.
        // We'll match the behavior of AOSP's FileSystemProvider here [1].
        //
        // [1] https://cs.android.com/android/platform/superproject/+/android-15.0.0_r36:frameworks/base/core/java/com/android/internal/content/FileSystemProvider.java;l=230
        if (!documentExists(childDocumentId)) {
            throw FileNotFoundException("$childDocumentId does not exist")
        }

        val (childRemote, _) = splitRemote(childDocumentId)
        val actualParentDocumentId = parentDocumentId ?: childRemote
        val parentComponentIds = componentsToDocumentIds(splitComponents(actualParentDocumentId))
        val childComponentIds = componentsToDocumentIds(splitComponents(childDocumentId))

        if (!childComponentIds.startsWith(parentComponentIds)) {
            throw FileNotFoundException("$childDocumentId is not a child of $actualParentDocumentId")
        }

        return DocumentsContract.Path(
            if (parentDocumentId == null) {
                childRemote.trimEnd(':')
            } else {
                null
            },
            // The path should include the parent document ID.
            childComponentIds.subList(parentComponentIds.size - 1, childComponentIds.size).map(RemoteDocuments::toPublic),
        )
    }

    /**
     * Open a document.
     *
     * This provides a file descriptor that supports random reads and writes. If the rclone backend
     * does not support random writes, the file may be buffered to disk before being uploaded.
     */
    override fun openDocument(
        publicDocumentId: String,
        mode: String,
        signal: CancellationSignal?,
    ): ParcelFileDescriptor = openDocumentInternal(
        publicDocumentId = publicDocumentId,
        mode = mode,
        signal = signal,
        trackForegroundReads = true,
    )

    private fun openDocumentInternal(
        publicDocumentId: String,
        mode: String,
        signal: CancellationSignal?,
        trackForegroundReads: Boolean,
    ): ParcelFileDescriptor = withParcelableException(mutatingDocument = publicDocumentId.takeIf {
        mode != "r" && it.endsWith(".cbz", ignoreCase = true)
    }) {
        val documentId = RemoteDocuments.toNative(publicDocumentId)
        debugLog("openDocument($documentId, $mode, $signal)")
        val (remote, config) = remoteConfigForDocument(documentId)
        enforceNotBlocked(remote, config)

        val pfdMode = ParcelFileDescriptor.parseMode(mode)
        if (pfdMode == ParcelFileDescriptor.MODE_READ_ONLY && publicDocumentId.endsWith("/.thumb") && usesOfflineCovers()) {
            signal?.throwIfCanceled()
            CoverIndexAccess.withSelected(context!!) { it.open(publicDocumentId) }?.let {
                return@withParcelableException it
            }
        }
        val pfdModeHasFlags = { flags: Int ->
            (pfdMode and flags) == flags
        }

        var (fcntlMode, isWrite) = if (pfdModeHasFlags(ParcelFileDescriptor.MODE_READ_WRITE)) {
            OsConstants.O_RDWR to true
        } else if (pfdModeHasFlags(ParcelFileDescriptor.MODE_WRITE_ONLY)) {
            OsConstants.O_WRONLY to true
        } else if (pfdModeHasFlags(ParcelFileDescriptor.MODE_READ_ONLY)) {
            OsConstants.O_RDONLY to false
        } else {
            throw IllegalArgumentException("Invalid mode: $mode")
        }

        if (pfdModeHasFlags(ParcelFileDescriptor.MODE_CREATE)) {
            fcntlMode = fcntlMode or OsConstants.O_CREAT
        }
        if (pfdModeHasFlags(ParcelFileDescriptor.MODE_TRUNCATE)) {
            fcntlMode = fcntlMode or OsConstants.O_TRUNC
        }
        if (pfdModeHasFlags(ParcelFileDescriptor.MODE_APPEND)) {
            fcntlMode = fcntlMode or OsConstants.O_APPEND
        }

        // Android can ask for the size while registering the proxy. Do all remote I/O
        // outside that callback and keep destructive open flags away from a rejected proxy.
        val error = RbError()
        val initialSize = if (pfdModeHasFlags(ParcelFileDescriptor.MODE_TRUNCATE)) 0L else {
            val entry = Rcbridge.rbDocStat(documentId, error)
            if (entry != null) entry.size
            else if (error.code.toInt() == OsConstants.ENOENT && pfdModeHasFlags(ParcelFileDescriptor.MODE_CREATE)) 0L
            else throw error.toException("rbDocStat")
        }

        val chapterFile = if (trackForegroundReads && config.allowsImagePrefetch && isMihonChapter(callingPackage, pfdMode, documentId, initialSize)) {
            ChapterFile(Binder.getCallingUid(), publicDocumentId, documentId, initialSize)
        } else null

        // We spawn a new thread for every opened file to handle I/O. When opening a file with
        // StorageManager.openProxyFileDescriptor(), which calls IVold.openAppFuseFile(), a
        // FUSE_LOOKUP request is sent to FuseAppLoop. The response depends on onGetSize(), which
        // runs on the I/O thread. If a single I/O thread is used, a slow onGetSize(), onRead(),
        // onWrite(), or onFsync() operation on a different file will prevent FuseAppLoop from
        // responding to FUSE_LOOKUP for the newly opened file quickly. Since openAppFuseFile()
        // holds the main vold lock, IVold.monitor() will be blocked from acquiring the main lock as
        // well and the watchdog will kill system_server. See onRelease() for a similar issue that
        // needs to be worked around when closing files too.
        val ioThread = HandlerThread(javaClass.simpleName).apply { start() }
        val ioHandler = Handler(ioThread.looper)

        val storageManager = context!!.getSystemService(StorageManager::class.java)
        val saveCover = isWrite && publicDocumentId.endsWith("/.thumb") && usesOfflineCovers()
        val proxyFd = ProxyFd(
            ioThread = ioThread,
            publicDocumentId = publicDocumentId,
            documentId = documentId,
            initialSize = initialSize,
            isWrite = isWrite,
            allowsImagePrefetch = config.allowsImagePrefetch,
            chapterFile = chapterFile,
            saveCover = saveCover,
            trackForegroundReads = trackForegroundReads,
        )

        try {
            return registerProxyBeforeOpen(
                { storageManager.openProxyFileDescriptor(pfdMode, proxyFd, ioHandler) },
                { proxyFd.open(fcntlMode) },
            )
        } catch (e: Exception) {
            ioThread.quitSafely()
            throw e
        }
    }

    private fun invalidateThumbnailCache(publicDocumentId: String) {
        try {
            ThumbnailCache.existing(context!!)?.invalidate(publicDocumentId)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to invalidate thumbnail cache for $publicDocumentId", e)
        }
    }

    /**
     * Open a document thumbnail.
     *
     * This is only implemented for audio, image, and video files. If generating a thumbnail is
     * supported, but the process fails, the client will see an empty file.
     */
    override fun openDocumentThumbnail(
        publicDocumentId: String,
        sizeHint: Point,
        signal: CancellationSignal?,
    ): AssetFileDescriptor? = withParcelableException {
        val documentId = RemoteDocuments.toNative(publicDocumentId)
        debugLog("openDocumentThumbnail($documentId, $sizeHint, $signal)")
        val (remote, config) = remoteConfigForDocument(documentId)
        enforceNotBlocked(remote, config)

        if (!config.thumbnailsOrDefault) {
            Log.w(TAG, "Thumbnails are disabled for remote: $remote")
            return null
        }

        val error = RbError()
        val entry = Rcbridge.rbDocStat(documentId, error)
            ?: throw error.toException("rbDocStat")

        if (OsConstants.S_ISDIR(entry.mode.toInt())) {
            Log.d(TAG, "Thumbnail not supported for directory: $documentId")
            return null
        }

        val mimeType = mimeTypeForFileName(entry.name)
        if (!Thumbnailer.isSupported(mimeType)) {
            Log.d(TAG, "Thumbnail not supported for: $mimeType")
            return null
        }

        val bucket = ThumbnailCache.bucketFor(sizeHint.x, sizeHint.y)
        try {
            val cache = ThumbnailCache.get(context!!)
            val cached = cache.open(publicDocumentId, entry.size, entry.modTime, bucket)
                ?: if (bucket == ThumbnailCache.BUCKET_SMALL) {
                    cache.open(publicDocumentId, entry.size, entry.modTime, ThumbnailCache.BUCKET_LARGE)
                } else {
                    null
                }
            if (cached != null) {
                return AssetFileDescriptor(cached, 0, AssetFileDescriptor.UNKNOWN_LENGTH)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read thumbnail cache", e)
        }

        val pipe = try {
            ParcelFileDescriptor.createReliablePipe()
        } catch (e: IOException) {
            Log.w(TAG, "Failed to create thumbnail pipe", e)
            return null
        }

        try {
            thumbnailPipes.execute {
                writeThumbnailPipe(
                    publicDocumentId = publicDocumentId,
                    documentId = documentId,
                    entrySize = entry.size,
                    entryModTime = entry.modTime,
                    mimeType = mimeType,
                    bucket = bucket,
                    thumbnailOutput = pipe[1],
                    signal = signal,
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to schedule thumbnail task", e)
            try {
                pipe[0].close()
            } catch (_: IOException) {
            }
            try {
                pipe[1].close()
            } catch (_: IOException) {
            }
            return null
        }

        return AssetFileDescriptor(pipe[0], 0, AssetFileDescriptor.UNKNOWN_LENGTH)
    }

    /**
     * Create a document.
     *
     * If the target already exists, a counter suffix is added to the display name to find a unique
     * name. If a unique name cannot be found, the operation will fail.
     *
     * @param displayName The filename. If [Preferences.addFileExtension] is enabled and the
     * specified MIME type is known to Android, the corresponding extension will be appended to the
     * filename unless that exact extension is already included.
     * @throws IOException if the target already exists and adding a counter suffix was not
     * sufficient to find a unique target
     */
    override fun createDocument(
        publicParentDocumentId: String,
        mimeType: String,
        displayName: String,
    ): String = withParcelableException {
        val parentDocumentId = RemoteDocuments.toNative(publicParentDocumentId)
        debugLog("createDocument($parentDocumentId, $mimeType, $displayName)")
        val (remote, config) = remoteConfigForDocument(parentDocumentId)
        enforceNotBlocked(remote, config)

        val isDir = mimeType == DocumentsContract.Document.MIME_TYPE_DIR
        // Adding a .bin extension is allowed, but AOSP's FileSystemProvider does not do it and
        // some applications rely on that being the case.
        val allowExt = !isDir && mimeType != MIME_TYPE_BINARY

        var (baseName, ext) = splitExt(displayName, isDir)
        val expectedExt = if (allowExt && prefs.addFileExtension) {
            MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)
        } else {
            null
        }
        if (ext != expectedExt) {
            if (ext != null) {
                baseName += ".$ext"
            }
            ext = expectedExt
        }
        val base = Rcbridge.rbPathJoin(parentDocumentId, baseName)
        val error = RbError()

        return retryUnique(base, ext, ConflictDetection.EEXIST) {
            if (isDir) {
                if (!Rcbridge.rbDocMkdir(it, DIRECTORY_PERMS.toLong(), error)) {
                    throw error.toException("rbDocMkdir")
                }
            } else {
                val flags = OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL
                val handle = Rcbridge.rbDocOpen(it, flags.toLong(), FILE_PERMS.toLong(), error)
                    ?: throw error.toException("rbDocOpen")

                if (!handle.close(error)) {
                    throw error.toException("RbFile.close")
                }
            }
        }.also {
            val createdPublic = RemoteDocuments.toPublic(it)
            CoverIndexAccess.withSelected(context!!) { store -> store.invalidate(createdPublic) }
            invalidateThumbnailCache(createdPublic)
            notifyChildrenChanged(parentDocumentId)
        }.let(RemoteDocuments::toPublic)
    }

    /**
     * Rename a document.
     *
     * If the target already exists, a counter suffix is added to the display name (before the
     * extension, if any) to find a unique name. If a unique name cannot be found, the operation
     * will fail. Managed Drive journals eligible closed files at their new local
     * names. Other moves wait for remote verification.
     *
     * @param displayName The filename, including the extension (if any)
     * @throws IOException if the target already exists and adding a counter suffix was not
     * sufficient to find a unique target
     */
    override fun renameDocument(
        publicDocumentId: String,
        displayName: String,
    ): String = withParcelableException(mutatingDocument = publicDocumentId) {
        val documentId = RemoteDocuments.toNative(publicDocumentId)
        debugLog("renameDocument($documentId, $displayName)")
        val (remote, config) = remoteConfigForDocument(documentId)
        enforceNotBlocked(remote, config)

        waitForSourceDescriptors(documentId, includeReaders = true)

        // The displayName will include the extension because our queryDocument() exposes it
        val (parent, _) = splitPath(documentId)
        val (baseName, ext) = splitExt(displayName, documentIsDir(documentId))
        val base = Rcbridge.rbPathJoin(parent, baseName)

        return coverReadGate.withMutation(publicDocumentId) {
            retryUnique(base, ext, ConflictDetection.EEXIST) { target ->
                val error = RbError()
                if (!Rcbridge.rbDocRename(documentId, target, error)) throw error.toException("rbDocRename")
            }.also {
                val renamedPublic = RemoteDocuments.toPublic(it)
                CoverIndexAccess.withSelected(context!!) { store ->
                    store.invalidate(publicDocumentId)
                    store.invalidate(renamedPublic)
                }
                invalidateThumbnailCache(publicDocumentId)
                invalidateThumbnailCache(renamedPublic)
            }
        }.also { notifyChildrenChanged(parent) }.let(RemoteDocuments::toPublic)
    }

    /**
     * Recursively delete a document.
     *
     * This does not fail if the document has already been deleted.
     */
    override fun deleteDocument(publicDocumentId: String) = withParcelableException(mutatingDocument = publicDocumentId) {
        deleteUnderLock(publicDocumentId)
    }

    private fun deleteUnderLock(publicDocumentId: String) {
        val documentId = RemoteDocuments.toNative(publicDocumentId)
        debugLog("deleteDocument($documentId)")
        val (remote, config) = remoteConfigForDocument(documentId)
        enforceNotBlocked(remote, config)

        // A reader may have closed the last page it copied into a CBZ before
        // Android delivers the proxy descriptor's release callback.
        waitForSourceDescriptors(documentId, includeReaders = true)
        coverReadGate.withMutation(publicDocumentId) {
            val error = RbError()
            if (!Rcbridge.rbDocRemove(documentId, true, error)
                && error.code.toInt() != OsConstants.ENOENT) {
                throw error.toException("rbDocRemove")
            }
            CoverIndexAccess.withSelected(context!!) { it.invalidate(publicDocumentId) }
            invalidateThumbnailCache(publicDocumentId)
        }
        val (parent, _) = splitPath(documentId)
        notifyChildrenChanged(parent)

        // DocumentsProvider calls revokeDocumentPermission() already.
    }

    override fun removeDocument(
        publicDocumentId: String,
        publicParentDocumentId: String,
    ) = withParcelableException(mutatingDocument = publicDocumentId) {
        val documentId = RemoteDocuments.toNative(publicDocumentId)
        val parentDocumentId = RemoteDocuments.toNative(publicParentDocumentId)
        debugLog("removeDocument($documentId, $parentDocumentId)")
        val configs = RcloneRpc.remoteConfigs
        for (id in arrayOf(documentId, parentDocumentId)) {
            val (remote, config) = remoteConfigForDocument(id, configs)
            enforceNotBlocked(remote, config)
        }

        if (!isChildDocument(publicParentDocumentId, publicDocumentId)) {
            throw IllegalArgumentException("$documentId is not a child of $parentDocumentId")
        }

        deleteUnderLock(publicDocumentId)
        revokeDocumentPermission(publicDocumentId)
    }

    /**
     * Try to copy or move a document, attempting to ensure that the target is unique.
     *
     * If the target already exists, a counter suffix is added to the display name (before the
     * extension, if any) to find a unique name. If a unique name cannot be found, the operation
     * will fail. The check is done in a way that is subject to TOCTOU issues because the underlying
     * rclone operation overwrites conflicting files and merges directories.
     *
     * @throws IOException if the target already exists and adding a counter suffix was not
     * sufficient to find a unique target
     */
    private fun copyOrMove(
        sourceDocumentId: String,
        targetParentDocumentId: String,
        copy: Boolean,
    ): String {
        val (sourceRemote, _) = splitRemote(sourceDocumentId)
        val (targetRemote, _) = splitRemote(targetParentDocumentId)
        if (sourceRemote != targetRemote) {
            throw UnsupportedOperationException("Copying/moving across remotes is not supported")
        }

        val error = RbError()
        val features = Rcbridge.rbRemoteFeatures(sourceRemote, error)
            ?: throw error.toException("rbRemoteFeatures")
        val serverSide = if (copy) { features.copy } else { features.move }
        if (!serverSide) {
            // Otherwise, it's really easy for the binder transaction to time out and cause Android
            // to kill our process. copyDocument() and moveDocument() aren't really meant to block
            // for very long.
            throw UnsupportedOperationException("Copying/moving must be done server-side")
        }

        val (sourceParentDocumentId, fileName) = splitPath(sourceDocumentId)
        val (baseName, ext) = splitExt(fileName, documentIsDir(sourceDocumentId))
        val targetBaseDocumentId = Rcbridge.rbPathJoin(targetParentDocumentId, baseName)

        val publicSource = RemoteDocuments.toPublic(sourceDocumentId)
        return coverReadGate.withMutation(publicSource) {
            retryUnique(targetBaseDocumentId, ext, ConflictDetection.STAT) { target ->
                commitDependentOperation("rbDocCopyOrMove") { mutationError ->
                    Rcbridge.rbDocCopyOrMove(sourceDocumentId, target, copy, mutationError)
                }
            }.also {
                val targetPublic = RemoteDocuments.toPublic(it)
                CoverIndexAccess.withSelected(context!!) { store ->
                    if (!copy) store.invalidate(publicSource)
                    store.invalidate(targetPublic)
                }
                if (!copy) invalidateThumbnailCache(publicSource)
                invalidateThumbnailCache(targetPublic)
            }
        }.also {
            notifyChildrenChanged(sourceParentDocumentId)
            notifyChildrenChanged(targetParentDocumentId)
        }
    }

    override fun copyDocument(
        publicSourceDocumentId: String,
        publicTargetParentDocumentId: String,
    ): String = withParcelableException {
        val sourceDocumentId = RemoteDocuments.toNative(publicSourceDocumentId)
        val targetParentDocumentId = RemoteDocuments.toNative(publicTargetParentDocumentId)
        debugLog("copyDocument($sourceDocumentId, $targetParentDocumentId)")
        val configs = RcloneRpc.remoteConfigs
        for (id in arrayOf(sourceDocumentId, targetParentDocumentId)) {
            val (remote, config) = remoteConfigForDocument(id, configs)
            enforceNotBlocked(remote, config)
        }

        waitForSourceDescriptors(sourceDocumentId)

        return RemoteDocuments.toPublic(copyOrMove(sourceDocumentId, targetParentDocumentId, true))
    }

    override fun moveDocument(
        publicSourceDocumentId: String,
        publicSourceParentDocumentId: String,
        publicTargetParentDocumentId: String,
    ): String = withParcelableException(mutatingDocument = publicSourceDocumentId) {
        val sourceDocumentId = RemoteDocuments.toNative(publicSourceDocumentId)
        val sourceParentDocumentId = RemoteDocuments.toNative(publicSourceParentDocumentId)
        val targetParentDocumentId = RemoteDocuments.toNative(publicTargetParentDocumentId)
        debugLog("moveDocument($sourceDocumentId, $sourceParentDocumentId, $targetParentDocumentId)")
        val configs = RcloneRpc.remoteConfigs
        for (id in arrayOf(sourceDocumentId, sourceParentDocumentId, targetParentDocumentId)) {
            val (remote, config) = remoteConfigForDocument(id, configs)
            enforceNotBlocked(remote, config)
        }

        waitForSourceDescriptors(sourceDocumentId)

        return copyOrMove(sourceDocumentId, targetParentDocumentId, false).also {
            revokeDocumentPermission(publicSourceDocumentId)
        }.let(RemoteDocuments::toPublic)
    }

    private fun enqueueClosedCover(capture: OfflineCovers.Capture, writtenDoc: String) {
        try {
            coverSaves.execute {
                capture.use {
                    try {
                        saveClosedCover(capture, writtenDoc)
                    } catch (e: Exception) {
                        Log.w(TAG, "Could not save closed gallery cover (${e.javaClass.simpleName})")
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            capture.close()
        }
    }

    private fun saveClosedCover(capture: OfflineCovers.Capture, writtenDoc: String) {
        PerformanceController.providerLock.read {
            coverReadGate.withRead(capture.cover) { readAndPublishClosedCover(capture, writtenDoc) }
        }
    }

    private fun readAndPublishClosedCover(capture: OfflineCovers.Capture, writtenDoc: String) {
        if (!capture.isCurrent() || RemoteDocuments.toNative(capture.cover) != writtenDoc) return
        val (remote, config) = remoteConfigForDocument(writtenDoc)
        fun checkAccess() {
            enforceNotBlocked(remote, config)
            if (!capture.isCurrent()) throw IOException("Gallery cover changed")
        }
        fun stat(publicId: String): CoverStat? =
            Rcbridge.rbDocStat(RemoteDocuments.toNative(publicId), RbError())?.publicCoverStat()

        checkAccess()
        val cover = stat(capture.cover) ?: return
        if (!OsConstants.S_ISREG(cover.mode.toInt()) || cover.size !in 1..OfflineCovers.MAX_BYTES.toLong()) return
        capture.requireSpace(cover.size)
        val directory = stat(capture.root) ?: return
        val album = stat(capture.album) ?: return
        val bytes = readCoverFromVfs(writtenDoc, cover, ::checkAccess)
        checkAccess()
        capture.publish(directory, album, cover, bytes)
    }

    private inner class ProxyFd(
        private val ioThread: HandlerThread,
        private val publicDocumentId: String,
        private val documentId: String,
        private val initialSize: Long,
        val isWrite: Boolean,
        private val allowsImagePrefetch: Boolean,
        private val chapterFile: ChapterFile?,
        private val saveCover: Boolean,
        private val trackForegroundReads: Boolean,
    ) : ProxyFileDescriptorCallback() {
        private val callerUid = android.os.Binder.getCallingUid()
        private var observedRead = false
        private var chapter: OpenChapters.Chapter? = null
        private var coverWrite: CoverWrite? = null
        private var wroteBytes = false
        private var writeFailed = false
        @Volatile private var opened: RbFile? = null
        val components by lazy { splitComponents(documentId) }
        var released = false
            private set
        private val handle: RbFile get() = opened ?: throw ErrnoException("proxy", OsConstants.EBADF)

        @Synchronized fun open(flags: Int) {
            if (released) throw ErrnoException("proxy", OsConstants.EBADF)
            val error = RbError()
            if (isWrite && documentId.endsWith("/.thumb")) {
                coverWrite = CoverIndexAccess.beginWrite(context!!, publicDocumentId)
            }
            try {
                opened = Rcbridge.rbDocOpen(documentId, flags.toLong(), FILE_PERMS.toLong(), error)
                    ?: throw error.toException("rbDocOpen")
            } catch (e: Throwable) {
                coverWrite?.finish(CoverWriteResult.FAILED)
                throw e
            }
            chapter = chapterFile?.let(ChapterPrefetch::open)
            synchronized(descriptorMonitor) { openDescriptors.add(this) }
            val context = context!!
            try {
                if (isWrite) UploadRecoveryJob.enqueue(context)
                if (Permissions.isInhibitingBatteryOpt(context)) KeepAliveService.start(context, +1, 0)
            } catch (e: RuntimeException) {
                // Scheduling can be refused after the native open has already succeeded.
                Log.w(TAG, "Background transfer scheduling is unavailable", e)
            }
        }

        private fun debugLog(msg: String) {
            this@RcloneProvider.debugLog("ProxyFd[$documentId].$msg")
        }

        override fun onGetSize(): Long {
            debugLog("onGetSize()")

            val error = RbError()
            val size = opened?.getSize(error) ?: return initialSize
            if (size < 0) {
                throw error.toException("RbFile.getSize")
            }
            return size
        }

        override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
            // This is too verbose
            if (prefs.isDebugMode && prefs.verboseRcloneLogs) {
                debugLog("onRead($offset, $size, <data[${data.size}]>)")
            }

            val error = RbError()
            val read = if (trackForegroundReads) {
                ImagePrefetch.beginRead(callerUid, documentId, !observedRead, allowsImagePrefetch && !isWrite)
            } else {
                null
            }
            var first = false
            var gotBytes = false
            try {
                val n = handle.readAt(data, size.toLong(), offset, error)
                if (n < 0) throw error.toException("RbFile.readAt")
                first = !isWrite && !observedRead && n > 0 && offset == 0L
                gotBytes = n > 0
                if (gotBytes) observedRead = true
                return n.toInt()
            } finally {
                if (trackForegroundReads) {
                    ImagePrefetch.endRead(context!!.applicationContext, read, first, initialSize)
                    if (gotBytes) chapter?.let { ChapterPrefetch.read(context!!.applicationContext, it) }
                }
            }
        }

        override fun onWrite(offset: Long, size: Int, data: ByteArray): Int {
            // This is too verbose
            if (prefs.isDebugMode && prefs.verboseRcloneLogs) {
                debugLog("onWrite($offset, $size, <data[${data.size}]>)")
            }

            val error = RbError()
            var written = -1L
            try {
                written = handle.writeAt(data, size.toLong(), offset, error)
                if (written < 0) throw error.toException("RbFile.writeAt")
                if (written > 0) wroteBytes = true
                return written.toInt()
            } finally {
                if (written != size.toLong()) writeFailed = true
            }
        }

        override fun onFsync() {
            debugLog("onFsync()")

            val error = RbError()
            var flushed = false
            try {
                flushed = handle.flush(error)
                if (!flushed) throw error.toException("RbFile.flush")
            } finally {
                if (!flushed) writeFailed = true
            }
        }

        @Synchronized override fun onRelease() {
            if (released) return
            chapter?.let(ChapterPrefetch::close)
            synchronized(descriptorMonitor) {
                released = true
                descriptorMonitor.notifyAll()
            }
            if (opened == null) {
                ioThread.quitSafely()
                return
            }
            debugLog("onRelease()")

            // Do not block this FUSE operation. StorageManagerService.AppFuseMountScope.close() has
            // a comment that indicates the AOSP devs were aware that unmounting the FUSE mountpoint
            // could take a while, so it's done on a background thread. However, they didn't account
            // for the fact that IVold.unmountAppFuse() holds the main vold lock until the operation
            // completes. StorageManagerService.monitor() calls IVold.monitor(), which also requires
            // holding the same lock. Since monitor() is registered with Android's watchdog service,
            // the slow unmount causes system_server to be killed, which, to the user, appears as if
            // the system rebooted. This is a pretty nasty Android bug that allows denial of service
            // from any unprivileged app.
            //
            // With RSAF defaulting to vfs_cache_mode=writes for rclone's VFS, files do not begin to
            // upload until they are closed. This operation could take an indefinite amount of time.
            Thread(::onReleaseBackground).start()
        }

        private fun onReleaseBackground() {
            debugLog("onReleaseBackground()")

            ioThread.quit()

            val context = context!!
            val remote = splitRemote(documentId).first.trimEnd(':')

            if (isWrite) {
                VfsCache.syncUploadIncrement(remote)

                try {
                    if (Permissions.isInhibitingBatteryOpt(context)) KeepAliveService.start(context, -1, +1)
                } catch (e: RuntimeException) {
                    // A rejected service start must still let the native writer seal its data.
                    Log.w(TAG, "Background transfer scheduling is unavailable", e)
                }
            }

            val error = RbError()
            var closed = false
            try {
                closed = handle.close(error)
            } finally {
                synchronized(descriptorMonitor) {
                    openDescriptors.remove(this)
                    descriptorMonitor.notifyAll()
                }
                coverWrite?.let { write ->
                    val result = when {
                        !closed || writeFailed -> CoverWriteResult.FAILED
                        !wroteBytes -> CoverWriteResult.UNCHANGED
                        saveCover -> CoverWriteResult.WRITTEN
                        else -> CoverWriteResult.FAILED
                    }
                    write.finish(result)?.let { enqueueClosedCover(it, documentId) }
                }
                if (isWrite && wroteBytes) {
                    invalidateThumbnailCache(publicDocumentId)
                }
            }
            if (!closed) {
                val exception = error.toException("RbFile.close")

                // This method is not supposed to throw.
                Log.w(TAG, "Error when closing file", exception)

                // Don't notify if the file is read only. There would have been no data loss anyway.
                if (isWrite) {
                    notifications.notifyBackgroundUploadFailed(
                        documentId,
                        exception.toSingleLineString(),
                    )
                }
            }

            if (isWrite) {
                VfsCache.syncUploadDecrement(remote)
                UploadRecoveryJob.enqueue(context)
            }

            if (Permissions.isInhibitingBatteryOpt(context)) {
                val (adjOpen, adjUploading) = if (isWrite) {
                    Pair(0, -1)
                } else {
                    Pair(-1, 0)
                }

                KeepAliveService.start(context, adjOpen, adjUploading)
            }
            debugLog("onReleaseBackground() complete")
        }
    }

    private fun writeThumbnailPipe(
        publicDocumentId: String,
        documentId: String,
        entrySize: Long,
        entryModTime: Long,
        mimeType: String,
        bucket: Int,
        thumbnailOutput: ParcelFileDescriptor,
        signal: CancellationSignal?,
    ) {
        debugLog("writeThumbnailPipe[$documentId]($bucket)")
        val key = ThumbnailPipeline.Key(publicDocumentId, entrySize, entryModTime, bucket)
        var outputClosed = false
        try {
            val bytes = thumbnailPipeline.submit(key, signal) { sharedSignal ->
                generateAndCacheThumbnail(
                    publicDocumentId = publicDocumentId,
                    entrySize = entrySize,
                    entryModTime = entryModTime,
                    mimeType = mimeType,
                    bucket = bucket,
                    signal = sharedSignal,
                )
            }
            outputClosed = true
            ParcelFileDescriptor.AutoCloseOutputStream(thumbnailOutput).use { output ->
                output.write(bytes)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to generate thumbnail", e)
            if (!outputClosed) {
                outputClosed = true
                try {
                    thumbnailOutput.closeWithError(e.toSingleLineString())
                } catch (closeError: IOException) {
                    Log.w(TAG, "Failed to close thumbnail pipe with error", closeError)
                }
            }
        } finally {
            if (!outputClosed) {
                try {
                    thumbnailOutput.close()
                } catch (_: IOException) {
                }
            }
        }
    }

    private fun generateAndCacheThumbnail(
        publicDocumentId: String,
        entrySize: Long,
        entryModTime: Long,
        mimeType: String,
        bucket: Int,
        signal: CancellationSignal,
    ): ByteArray {
        val cache = try {
            ThumbnailCache.get(context!!)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to open thumbnail cache", e)
            null
        }
        val cacheGeneration = cache?.currentGeneration()
        val bytes = openDocumentInternal(
            publicDocumentId = publicDocumentId,
            mode = "r",
            signal = signal,
            trackForegroundReads = false,
        ).use { input ->
            val bitmap = Thumbnailer.createThumbnail(
                input.fileDescriptor,
                mimeType,
                Size(bucket, bucket),
                signal,
            )
            try {
                signal.throwIfCanceled()
                ByteArrayOutputStream().use { out ->
                    if (!bitmap.compress(Bitmap.CompressFormat.JPEG, THUMBNAIL_JPEG_QUALITY, out)) {
                        throw IOException("Failed to compress thumbnail")
                    }
                    out.toByteArray()
                }
            } finally {
                bitmap.recycle()
            }
        }

        signal.throwIfCanceled()
        if (cache != null) {
            try {
                cache.put(
                    publicDocumentId,
                    entrySize,
                    entryModTime,
                    THUMBNAIL_MIME_TYPE,
                    bucket,
                    bytes,
                    expectedGeneration = cacheGeneration,
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed to persist thumbnail in cache", e)
            }
        }

        return bytes
    }
}
