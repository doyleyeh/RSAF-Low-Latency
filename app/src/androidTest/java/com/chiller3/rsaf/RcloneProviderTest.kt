/*
 * SPDX-FileCopyrightText: 2023-2026 Andrew Gunnerson
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.rsaf

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chiller3.rsaf.binding.rcbridge.Rcbridge
import com.chiller3.rsaf.rclone.CoverIndexAccess
import com.chiller3.rsaf.rclone.CoverStat
import com.chiller3.rsaf.rclone.DriveCoverSource
import com.chiller3.rsaf.rclone.ImagePrefetch
import com.chiller3.rsaf.rclone.OfflineCovers
import com.chiller3.rsaf.rclone.PerformanceController
import com.chiller3.rsaf.rclone.RcloneProvider
import com.chiller3.rsaf.rclone.RcloneRpc
import com.chiller3.rsaf.rclone.RemoteDocuments
import com.chiller3.rsaf.rclone.registerProxyBeforeOpen
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.write
import kotlin.reflect.KMutableProperty0

@RunWith(AndroidJUnit4::class)
class RcloneProviderTest {
    companion object {
        private const val MIME_BINARY = RcloneProvider.MIME_TYPE_BINARY
        private const val MIME_TEXT = "text/plain"
        private const val MIME_DIR = DocumentsContract.Document.MIME_TYPE_DIR

        private fun Cursor.asSequence() = generateSequence(seed = takeIf { it.moveToFirst() }) {
            takeIf { it.moveToNext() }
        }

        private fun <R> retryTimeout(timeoutMs: Long, intervalMs: Long = 100, block: () -> R): R {
            val start = Instant.now()

            while (true) {
                try {
                    return block()
                } catch (e: Throwable) {
                    if (Duration.between(start, Instant.now()).toMillis() >= timeoutMs) {
                        throw IllegalStateException(
                            "Condition did not become true after $timeoutMs ms", e)
                    }

                    Thread.sleep(intervalMs)
                }
            }
        }

        private fun <T, R> withValue(ref: KMutableProperty0<T>, value: T, block: () -> R): R {
            val oldValue = ref.get()

            try {
                ref.set(value)
                return block()
            } finally {
                ref.set(oldValue)
            }
        }

        private fun Uri.docBasename(): String {
            val documentId = DocumentsContract.getDocumentId(this)
            val (_, name) = RcloneProvider.splitPath(documentId)
            return name
        }

        private fun Uri.docParent(): Uri {
            val documentId = DocumentsContract.getDocumentId(this)
            val (parent, _) = RcloneProvider.splitPath(documentId)
            return DocumentsContract.buildDocumentUri(authority, parent)
        }
    }

    private lateinit var appContext: Context
    private lateinit var prefs: Preferences
    private lateinit var remote: String
    private lateinit var rootDir: File
    private lateinit var rootDoc: String
    private lateinit var rootDocUri: Uri

    private fun docFromRoot(vararg components: String): String {
        var result = rootDoc

        for (component in components) {
            result = Rcbridge.rbPathJoin(result, component)
        }

        return result
    }

    private fun docUri(doc: String): Uri =
        DocumentsContract.buildDocumentUri(BuildConfig.DOCUMENTS_AUTHORITY, doc)

    private fun docTreeUri(parent: String, child: String): Uri =
        DocumentsContract.buildDocumentUriUsingTree(
            DocumentsContract.buildTreeDocumentUri(BuildConfig.DOCUMENTS_AUTHORITY, parent),
            child,
        )

    private fun docUriFromRoot(vararg components: String): Uri =
        docUri(docFromRoot(*components))

    @Before
    fun createTempRemote() {
        appContext = InstrumentationRegistry.getInstrumentation().targetContext
        prefs = Preferences(appContext)

        remote = "testing." + RandomUtils.generatePassword(16, RandomUtils.ASCII_ALPHANUMERIC)
        rootDir = File(appContext.cacheDir, remote)
        rootDir.mkdirs()
        configureAlias(remote, rootDir.absolutePath)
        rootDoc = listedRootId(remote)
        rootDocUri = docUriFromRoot()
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
        val columns = arrayOf(DocumentsContract.Root.COLUMN_ROOT_ID, DocumentsContract.Root.COLUMN_DOCUMENT_ID)
        appContext.contentResolver.query(roots, columns, null, null, null)!!.use { cursor ->
            for (row in cursor.asSequence()) {
                if (row.getString(0) == name) return row.getString(1)
            }
        }
        throw IllegalStateException("Missing test root")
    }

    @Test
    fun changedDestinationRetiresTheOldViewAndDependentGrants() {
        val next = File(appContext.cacheDir, "$remote-replacement").apply { mkdirs() }
        val wrapper = "$remote-wrapper"
        try {
            File(rootDir, "marker").writeText("old")
            File(next, "marker").writeText("new")
            configureAlias(wrapper, "$remote:")
            val oldWrapper = listedRootId(wrapper)
            val resolver = appContext.contentResolver
            val previous = docUriFromRoot("marker")
            assertEquals("old", resolver.openInputStream(previous)!!.bufferedReader().use { it.readText() })
            // onRelease is asynchronous even on read-only proxy descriptors.
            retryTimeout(10_000) { PerformanceController.ifConfigurationIdle { Unit } }
            configureAlias(remote, next.absolutePath)
            val replacement = listedRootId(remote)
            assertNotEquals(rootDoc, replacement)
            assertNotEquals(oldWrapper, listedRootId(wrapper))
            assertThrows(FileNotFoundException::class.java) { resolver.openFileDescriptor(previous, "r")?.close() }
            assertThrows(FileNotFoundException::class.java) {
                resolver.openFileDescriptor(docUri(oldWrapper + "marker"), "r")?.close()
            }
            val fresh = docUri(replacement + "marker")
            assertEquals("new", resolver.openInputStream(fresh)!!.bufferedReader().use { it.readText() })
            resolver.openOutputStream(docUri(replacement + "after"), "wt")!!.use { it.write(42) }
            retryTimeout(10_000) { assertArrayEquals(byteArrayOf(42), File(next, "after").readBytes()) }
            assertFalse(File(rootDir, "after").exists())
        } finally {
            if (wrapper in RcloneRpc.remoteNames) retryTimeout(10_000) { RcloneRpc.deleteRemote(wrapper) }
            next.deleteRecursively()
        }
    }

    @Test
    fun recreateRemoteNeverReusesItsPriorDocumentId() {
        RcloneRpc.deleteRemote(remote)
        configureAlias(remote, rootDir.absolutePath)
        assertNotEquals(rootDoc, listedRootId(remote))
    }

    @Test
    fun renamedCacheAliasAndItsWrappersRejectOldGrants() {
        val alias = "$remote-cache"
        val wrapper = "$remote-wrapper"
        val ordinary = File(rootDir, "marker").apply { writeText("ordinary") }
        val resolver = appContext.contentResolver
        try {
            configureAlias(alias, File(appContext.filesDir, "rclone").path)
            configureAlias(wrapper, "$alias:")
            val registry = JSONObject(File(appContext.noBackupFilesDir, "document-roots.json").readText())
            val rootsUri = DocumentsContract.buildRootsUri(BuildConfig.DOCUMENTS_AUTHORITY)
            val columns = arrayOf(DocumentsContract.Root.COLUMN_ROOT_ID)
            val published = resolver.query(rootsUri, columns, null, null, null)!!.use { cursor ->
                cursor.asSequence().map { it.getString(0) }.toSet()
            }
            assertTrue(remote in published)
            for (name in listOf(alias, wrapper)) {
                assertFalse(name in published)
                val oldRoot = registry.getJSONArray(name).getString(0) + ":"
                val guess = docTreeUri(oldRoot, oldRoot + "vfs")
                assertThrows(SecurityException::class.java) { resolver.openFileDescriptor(guess, "r")?.close() }
            }
            assertEquals("ordinary", resolver.openInputStream(docUriFromRoot(ordinary.name))!!.bufferedReader().use { it.readText() })
        } finally {
            if (wrapper in RcloneRpc.remoteNames) retryTimeout(10_000) { RcloneRpc.deleteRemote(wrapper) }
            if (alias in RcloneRpc.remoteNames) retryTimeout(10_000) { RcloneRpc.deleteRemote(alias) }
        }
    }

    @Test
    fun pinnedCoverCanBeReadWithoutItsRemoteDirectoryButStillHonorsAppLock() {
        val store = OfflineCovers.get(appContext)
        assumeTrue(store.root == null)
        val library = docFromRoot("books")
        val album = docFromRoot("books", "album")
        val cover = docFromRoot("books", "album", ".thumb")
        val resolver = appContext.contentResolver
        val bytes = "private cover".toByteArray()
        store.select(library)
        try {
            store.put(store.beginScan(library)!!,
                CoverStat(album, "album", 0, OsConstants.S_IFDIR.toLong(), 1000),
                CoverStat(cover, ".thumb", bytes.size.toLong(), OsConstants.S_IFREG.toLong(), 2000),
                bytes)
            // Neither the album nor its cover exists on the local-alias backend.
            val uri = docTreeUri(library, cover)
            assertEquals(MIME_DIR, resolver.getType(docTreeUri(library, album)))
            val columns = arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            resolver.query(uri, columns, null, null, null)!!.use { row ->
                assertTrue(row.moveToFirst())
                assertEquals(".thumb", row.getString(0))
                assertEquals(bytes.size.toLong(), row.getLong(1))
                assertEquals(2000, row.getLong(2))
            }
            assertArrayEquals(bytes, resolver.openInputStream(uri)!!.use { it.readBytes() })
            RcloneRpc.setRemoteConfig(remote, RcloneRpc.RemoteConfig(softBlocked = true))
            withValue(prefs::requireAuth, true) {
                val wasLocked = AppLock.isLocked
                try {
                    AppLock.onLock()
                    val denied = assertThrows(IllegalStateException::class.java) {
                        resolver.openFileDescriptor(uri, "r")?.close()
                    }
                    assertTrue(denied.message.orEmpty().contains("locked"))
                } finally {
                    if (!wasLocked) AppLock.onAuthSuccess()
                }
            }
        } finally {
            store.select(null)
        }
    }

    @Test
    fun closingANewGalleryCoverPinsOnlyThatCoverWithoutARefresh() {
        val store = OfflineCovers.get(appContext)
        assumeTrue(store.root == null)
        val library = docFromRoot("books")
        val album = docFromRoot("books", "new gallery")
        val existing = File(rootDir, "books/older gallery")
        assertTrue(existing.mkdirs())
        File(existing, ".thumb").writeText("existing cover")
        val resolver = appContext.contentResolver
        store.select(library)
        try {
            val galleryUri = DocumentsContract.createDocument(
                resolver, docTreeUri(library, library), MIME_DIR, "new gallery",
            )!!
            val uri = DocumentsContract.createDocument(resolver, galleryUri, MIME_BINARY, ".thumb")!!
            val cover = DocumentsContract.getDocumentId(uri)
            val bytes = "complete gallery cover".toByteArray()
            assertEquals("$album/.thumb", cover)

            // EhViewer's ThumbDataContainer opens the newly created file with this default mode.
            resolver.openOutputStream(uri)!!.use { writer ->
                writer.write(bytes, 0, 5)
                writer.flush()
                assertEquals(null, store.stat(cover))
                writer.write(bytes, 5, bytes.size - 5)
            }
            assertPrivatelySavedCover(store, cover, bytes)
            assertNotNull(store.stat(library))
            assertNotNull(store.stat(album))
            assertEquals(1, store.count)
            assertEquals(null, store.stat(docFromRoot("books", "older gallery", ".thumb")))
        } finally {
            store.select(null)
        }
    }

    private fun assertPrivatelySavedCover(store: OfflineCovers, id: String, bytes: ByteArray) {
        retryTimeout(10_000) {
            val pinned = requireNotNull(store.open(id)) { "Closed .thumb was not saved privately" }
            assertArrayEquals(bytes, ParcelFileDescriptor.AutoCloseInputStream(pinned).use { it.readBytes() })
        }
    }

    @Test
    fun overlappingWritesToDifferentGalleryCoversSaveBothFinalFiles() {
        val store = OfflineCovers.get(appContext)
        assumeTrue(store.root == null)
        val library = docFromRoot("books")
        val one = docFromRoot("books", "one", ".thumb")
        val two = docFromRoot("books", "two", ".thumb")
        assertTrue(File(rootDir, "books/one").mkdirs())
        assertTrue(File(rootDir, "books/two").mkdir())
        val resolver = appContext.contentResolver
        store.select(library)
        try {
            val first = "first cover".toByteArray()
            val second = "second cover".toByteArray()
            resolver.openOutputStream(docTreeUri(library, one))!!.use { writer ->
                writer.write(first)
                resolver.openOutputStream(docTreeUri(library, two))!!.use { it.write(second) }
            }
            assertPrivatelySavedCover(store, one, first)
            assertPrivatelySavedCover(store, two, second)
            assertEquals(2, store.count)
        } finally {
            store.select(null)
        }
    }

    @Test
    fun automaticCoverSavingSkipsHiddenNestedOutsideAndOversizedCovers() {
        val store = OfflineCovers.get(appContext)
        assumeTrue(store.root == null)
        val library = docFromRoot("books")
        val resolver = appContext.contentResolver
        val sources = listOf("books/.hidden", "books/one/nested", "elsewhere/one", "books/large")
        for (path in sources) assertTrue(File(rootDir, path).mkdirs())
        assertTrue(File(rootDir, "books/visible").mkdir())
        store.select(library)
        try {
            for (path in sources) {
                val file = docFromRoot(*path.split('/').toTypedArray(), ".thumb")
                val bytes = if (path == "books/large") ByteArray(OfflineCovers.MAX_BYTES + 1) else byteArrayOf(1)
                resolver.openOutputStream(docUri(file))!!.use { it.write(bytes) }
                retryTimeout(10_000) { assertEquals(bytes.size.toLong(), File(rootDir, "$path/.thumb").length()) }
            }
            val visible = docFromRoot("books", "visible", ".thumb")
            val bytes = byteArrayOf(2)
            resolver.openOutputStream(docTreeUri(library, visible))!!.use { it.write(bytes) }
            assertPrivatelySavedCover(store, visible, bytes)
            assertEquals(1, store.count)
        } finally {
            store.select(null)
        }
    }

    @Test
    fun changesToCoversAndAlbumNamesInvalidateOnlyTheAffectedSnapshots() {
        val store = OfflineCovers.get(appContext)
        assumeTrue(store.root == null)
        val library = docFromRoot("books")
        val album = docFromRoot("books", "album")
        val cover = docFromRoot("books", "album", ".thumb")
        val resolver = appContext.contentResolver
        val uri = docTreeUri(library, cover)
        val bytes = "pinned".toByteArray()
        val folder = File(rootDir, "books/album")
        assertTrue(folder.mkdirs())
        File(folder, ".thumb").writeText("old")
        store.select(library)
        fun pin() {
            store.put(store.beginScan(library)!!,
                CoverStat(album, "album", 0, OsConstants.S_IFDIR.toLong(), 1000),
                CoverStat(cover, ".thumb", bytes.size.toLong(), OsConstants.S_IFREG.toLong(), 2000),
                bytes)
        }
        try {
            pin()
            assertNotNull(DocumentsContract.createDocument(resolver, docTreeUri(library, album), MIME_BINARY, ".ehviewer"))
            assertArrayEquals(bytes, resolver.openInputStream(uri)!!.use { it.readBytes() })
            resolver.openOutputStream(uri, "wt")!!.use { it.write("replacement".toByteArray()) }
            retryTimeout(10_000) {
                assertEquals("replacement", resolver.openInputStream(uri)!!.bufferedReader().use { it.readText() })
            }
            retryTimeout(10_000) {
                pin()
                assertNotNull(store.stat(cover))
            }
            assertNotNull(DocumentsContract.renameDocument(resolver, docTreeUri(library, album), "renamed"))
            assertEquals(null, store.stat(cover))
            assertThrows(FileNotFoundException::class.java) { resolver.openFileDescriptor(uri, "r")?.close() }
        } finally {
            store.select(null)
        }
    }

    @Test
    fun failedCoverInvalidationStillReturnsTheDriveMutationAndSuppressesStaleRows() {
        val store = OfflineCovers.get(appContext)
        assumeTrue(store.root == null)
        val library = docFromRoot("books")
        val album = docFromRoot("books", "album")
        val cover = docFromRoot("books", "album", ".thumb")
        val folder = File(rootDir, "books/album")
        assertTrue(folder.mkdirs())
        File(folder, ".thumb").writeText("online")
        val resolver = appContext.contentResolver
        val uri = docTreeUri(library, cover)
        store.select(library)
        try {
            assertTrue(store.put(store.beginScan(library)!!,
                CoverStat(album, "album", 0, OsConstants.S_IFDIR.toLong(), 1000),
                CoverStat(cover, ".thumb", 3, OsConstants.S_IFREG.toLong(), 2000), "old".toByteArray()))
            val index = File(appContext.noBackupFilesDir, "offline-covers/index.db")
            SQLiteDatabase.openDatabase(index.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.execSQL("CREATE TRIGGER fail_cover_delete BEFORE DELETE ON covers BEGIN " +
                    "SELECT RAISE(ABORT, 'simulated index failure'); END")
                try {
                    val renamed = DocumentsContract.renameDocument(resolver, uri, "previous")!!
                    assertEquals("online", resolver.openInputStream(renamed)!!.bufferedReader().use { it.readText() })
                    assertNotNull(store.stat(cover)) // The stale row still exists in the broken index.
                    assertThrows(FileNotFoundException::class.java) { resolver.openFileDescriptor(uri, "r")?.close() }
                    resolver.openOutputStream(uri, "wt")!!.use { it.write("replacement".toByteArray()) }
                    retryTimeout(10_000) {
                        assertEquals("replacement", File(folder, ".thumb").readText())
                        val columns = arrayOf(DocumentsContract.Document.COLUMN_SIZE)
                        resolver.query(uri, columns, null, null, null)!!.use { row ->
                            assertTrue(row.moveToFirst())
                            assertEquals(11L, row.getLong(0))
                        }
                    }
                } finally {
                    db.execSQL("DROP TRIGGER fail_cover_delete")
                }
            }
            retryTimeout(10_000) { assertTrue(CoverIndexAccess.repairIfNeeded(appContext, store, library)) }
            assertEquals(null, store.stat(cover))
        } finally {
            retryTimeout(10_000) { CoverIndexAccess.repairIfNeeded(appContext, store, library) }
            store.select(null)
        }
    }

    @Test
    fun stockWritePrefetchSurvivesUnrelatedRemoteEdits() {
        val key = "rsaf:prefetch_with_stock_writes"
        assertFalse(RcloneRpc.remoteConfigsRaw.getValue(remote).containsKey(key))
        RcloneRpc.setRemoteConfig(remote, RcloneRpc.RemoteConfig(prefetchWithStockWrites = true))
        RcloneRpc.setRemoteConfig(remote, RcloneRpc.RemoteConfig(thumbnails = false))
        assertEquals("true", RcloneRpc.remoteConfigsRaw.getValue(remote)[key])
        assertEquals(true, RcloneRpc.remoteConfigs.getValue(remote).prefetchWithStockWrites)
        assertFalse(RcloneRpc.remoteConfigs.getValue(remote).allowsImagePrefetch) // Alias backend
        RcloneRpc.setRemoteConfig(remote, RcloneRpc.RemoteConfig(prefetchWithStockWrites = false))
        assertEquals("false", RcloneRpc.remoteConfigsRaw.getValue(remote)[key])
        assertEquals(false, RcloneRpc.remoteConfigs.getValue(remote).prefetchWithStockWrites)
    }

    @Test
    fun cryptOnDriveAllowsStockPrefetchAndOfflineCoversWithoutManagedWrites() {
        val rawDrive = "$remote-raw-drive"
        val cryptRemote = "$remote-crypt-drive"
        try {
            RemoteDocuments.change(needsIdle = false) {
                val driveRes = Rcbridge.rbRpcCall(
                    "config/create",
                    JSONObject()
                        .put("name", rawDrive)
                        .put("type", "drive")
                        .put("parameters", JSONObject())
                        .put("opt", JSONObject().put("nonInteractive", true).put("obscure", true))
                        .toString(),
                )
                assertEquals(200L, driveRes.status)
                val cryptRes = Rcbridge.rbRpcCall(
                    "config/create",
                    JSONObject()
                        .put("name", cryptRemote)
                        .put("type", "crypt")
                        .put(
                            "parameters",
                            JSONObject()
                                .put("remote", "$rawDrive:Vault")
                                .put("password", "test-password"),
                        )
                        .put("opt", JSONObject().put("nonInteractive", true).put("obscure", true))
                        .toString(),
                )
                assertEquals(200L, cryptRes.status)
            }

            val publicCryptRoot = listedRootId(cryptRemote)
            val initialConfig = RcloneRpc.remoteConfigs[cryptRemote]
            assertNotNull(initialConfig)
            assertTrue(initialConfig!!.isCryptOnDrive)
            assertFalse(initialConfig.isDirectDrive)
            assertTrue(initialConfig.supportsDriveReadFeatures)
            assertFalse(initialConfig.allowsImagePrefetch)
            assertTrue(DriveCoverSource.supports("${publicCryptRoot}Downloads"))

            RcloneRpc.setRemoteConfig(cryptRemote, RcloneRpc.RemoteConfig(prefetchWithStockWrites = true))
            assertTrue(RcloneRpc.remoteConfigs[cryptRemote]?.allowsImagePrefetch == true)

            RcloneRpc.setRemoteConfig(
                cryptRemote,
                RcloneRpc.RemoteConfig(vfsOptions = mapOf("vfs_cache_mode" to "writes")),
            )
            assertFalse(RcloneRpc.remoteConfigs[cryptRemote]?.allowsImagePrefetch == true)
        } finally {
            if (cryptRemote in RcloneRpc.remoteNames) retryTimeout(10_000) { RcloneRpc.deleteRemote(cryptRemote) }
            if (rawDrive in RcloneRpc.remoteNames) retryTimeout(10_000) { RcloneRpc.deleteRemote(rawDrive) }
        }
    }

    @Test
    fun queuedPrefetchRechecksRemoteAccessBeforeOpening() {
        File(rootDir, "marker").writeText("ok")
        val uri = docUriFromRoot("marker")
        val resolver = appContext.contentResolver
        fun canOpen() = ImagePrefetch.openIfAccessible(remote, { true }) { true } == true
        assertTrue(canOpen())

        val pending = FutureTask { canOpen() }
        val worker = Thread(pending)
        val lock = PerformanceController.providerLock
        lock.write {
            worker.start()
            retryTimeout(5_000) { assertTrue(lock.hasQueuedThread(worker)) }
            RcloneRpc.setRemoteConfig(remote, RcloneRpc.RemoteConfig(hardBlocked = true))
        }
        assertFalse(pending.get(5, TimeUnit.SECONDS))
        assertThrows(SecurityException::class.java) { resolver.openFileDescriptor(uri, "r")?.close() }

        RcloneRpc.setRemoteConfig(remote, RcloneRpc.RemoteConfig(hardBlocked = false, softBlocked = true))
        withValue(prefs::requireAuth, true) {
            val wasLocked = AppLock.isLocked
            try {
                AppLock.onAuthSuccess()
                assertTrue(canOpen())
                AppLock.onLock()
                assertFalse(canOpen())
                assertThrows(FileNotFoundException::class.java) { resolver.openFileDescriptor(uri, "r")?.close() }
            } finally {
                if (!wasLocked) AppLock.onAuthSuccess()
            }
        }
    }

    @After
    fun deleteTempRemote() {
        // SAF may deliver onRelease after the client has closed its descriptor.
        retryTimeout(10_000) { RcloneRpc.deleteRemote(remote) }
        rootDir.deleteRecursively()
    }

    private fun getRootFlags(): Int {
        val uri = DocumentsContract.buildRootsUri(BuildConfig.DOCUMENTS_AUTHORITY)
        // DocumentsProviders don't accept selections
        appContext.contentResolver.query(uri, null, null, null)!!.use { cursor ->
            val indexRootId = cursor.getColumnIndexOrThrow(DocumentsContract.Root.COLUMN_ROOT_ID)
            val indexFlags = cursor.getColumnIndexOrThrow(DocumentsContract.Root.COLUMN_FLAGS)
            val indexDocumentId = cursor.getColumnIndexOrThrow(
                DocumentsContract.Root.COLUMN_DOCUMENT_ID)

            for (row in cursor.asSequence()) {
                if (row.getString(indexRootId) == remote) {
                    assertEquals(docFromRoot(), row.getString(indexDocumentId))

                    return row.getInt(indexFlags)
                }
            }
        }

        throw IllegalStateException("Remote $remote not found")
    }

    @Test
    fun queryRoots() {
        withValue(prefs::pretendLocal, false) {
            assertEquals(
                0,
                getRootFlags() and DocumentsContract.Root.FLAG_LOCAL_ONLY,
            )
        }

        withValue(prefs::pretendLocal, true) {
            assertEquals(
                DocumentsContract.Root.FLAG_LOCAL_ONLY,
                getRootFlags() and DocumentsContract.Root.FLAG_LOCAL_ONLY,
            )
        }
    }

    @Test
    fun queryChildDocuments() {
        File(rootDir, "file.txt").apply {
            assertTrue(createNewFile())
            assertTrue(setLastModified(1234L))
        }
        File(rootDir, "dir").apply {
            assertTrue(mkdir())
            assertTrue(setLastModified(5678L))
        }

        val uri = DocumentsContract.buildChildDocumentsUri(
            BuildConfig.DOCUMENTS_AUTHORITY, rootDoc)

        appContext.contentResolver.query(uri, null, null, null)!!.use { cursor ->
            val indexDocumentId = cursor.getColumnIndexOrThrow(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val indexMimeType = cursor.getColumnIndexOrThrow(
                DocumentsContract.Document.COLUMN_MIME_TYPE)
            val indexDisplayName = cursor.getColumnIndexOrThrow(
                DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val indexLastModified = cursor.getColumnIndexOrThrow(
                DocumentsContract.Document.COLUMN_LAST_MODIFIED)

            for (row in cursor.asSequence()) {
                val documentId = row.getString(indexDocumentId)
                val mimeType = row.getString(indexMimeType)
                val displayName = row.getString(indexDisplayName)
                val lastModified = row.getLong(indexLastModified)

                assertEquals(docFromRoot(displayName), documentId)

                when (displayName) {
                    "file.txt" -> {
                        assertEquals(MIME_TEXT, mimeType)
                        assertEquals(1234L, lastModified)
                    }
                    "dir" -> {
                        assertEquals(MIME_DIR, mimeType)
                        assertEquals(5678L, lastModified)
                    }
                    else -> throw IllegalStateException("Unexpected child: $displayName")
                }
            }
        }
    }

    @Test
    fun queryDocument() {
        val dir = File(rootDir, "dir").apply {
            assertTrue(mkdir())
            assertTrue(setLastModified(1234L))
        }
        val doc = docFromRoot(dir.name)
        val uri = docUri(doc)

        appContext.contentResolver.query(uri, null, null, null)!!.use { cursor ->
            assertEquals(1, cursor.count)
            assertTrue(cursor.moveToFirst())

            val indexDocumentId = cursor.getColumnIndexOrThrow(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val indexMimeType = cursor.getColumnIndexOrThrow(
                DocumentsContract.Document.COLUMN_MIME_TYPE)
            val indexDisplayName = cursor.getColumnIndexOrThrow(
                DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val indexLastModified = cursor.getColumnIndexOrThrow(
                DocumentsContract.Document.COLUMN_LAST_MODIFIED)

            assertEquals(doc, cursor.getString(indexDocumentId))
            assertEquals(MIME_DIR, cursor.getString(indexMimeType))
            assertEquals(dir.name, cursor.getString(indexDisplayName))
            assertEquals(1234L, cursor.getLong(indexLastModified))
        }
    }

    @Test
    fun isChildDocument() {
        // Our implementation is defined to operate on paths only and will not perform IO.

        val isChild = { parent: Uri, child: Uri ->
            DocumentsContract.isChildDocument(appContext.contentResolver, parent, child)
        }

        assertTrue(isChild(docUriFromRoot(), docUriFromRoot("child")))
        assertTrue(isChild(docUriFromRoot(), docUriFromRoot("nested", "child")))
        assertTrue(isChild(docUriFromRoot("dir"), docUriFromRoot("dir", "child")))
        assertTrue(isChild(docUriFromRoot("dir"), docUriFromRoot("dir", "nested", "child")))
        assertTrue(isChild(docUriFromRoot(), docUriFromRoot()))
        assertTrue(isChild(docUriFromRoot("dir"), docUriFromRoot("dir")))
        val libraryWithColon = docUri("${rootDoc}books:")
        assertTrue(isChild(libraryWithColon, docUri("${rootDoc}books:/new gallery/.thumb")))
        assertFalse(isChild(libraryWithColon, docUri("${rootDoc}books:other/.thumb")))

        // Some apps, like X-plore, do their own URI manipulation instead of working with URIs
        // returned by queryChildDocuments(). In particular, they might add trailing slashes.
        assertTrue(isChild(docUri("${rootDoc}dir/"), docUriFromRoot("dir", "child")))
        assertTrue(isChild(docUri("${rootDoc}dir/"), docUri("${rootDoc}dir/child/")))
        assertTrue(isChild(docUri("${rootDoc}//dir/////"), docUri("${rootDoc}dir///nested//child///")))
    }

    @Test
    fun findDocumentPath() {
        // The DocumentsProvider implementation calls findDocumentPath(parent, child) if passed a
        // tree URI. Otherwise, it calls findDocumentPath(null, child). We have no way of testing
        // the latter scenario because only apps with the MANAGE_DOCUMENTS permission can make those
        // calls and this is a privileged permission. We also can't test the scenario where the
        // child is not a descendant of the parent because DocumentsProvider.enforceTree() calls
        // isChildDocument() for all tree URIs and throws a SecurityException if it returns false.
        val findPath = { uri: Uri ->
            DocumentsContract.findDocumentPath(appContext.contentResolver, uri)
        }

        File(rootDir, "a").apply {
            assertTrue(mkdir())
            File(this, "b").apply {
                assertTrue(mkdir())
                File(this, "c").apply {
                    assertTrue(createNewFile())
                }
            }
        }

        assertEquals(
            DocumentsContract.Path(null, listOf(docFromRoot())),
            findPath(docTreeUri(docFromRoot(), docFromRoot())),
        )
        assertEquals(
            DocumentsContract.Path(null, listOf(docFromRoot(), docFromRoot("a"))),
            findPath(docTreeUri(docFromRoot(), docFromRoot("a"))),
        )
        assertEquals(
            DocumentsContract.Path(null, listOf(
                docFromRoot(),
                docFromRoot("a"),
                docFromRoot("a", "b"),
            )),
            findPath(docTreeUri(docFromRoot(), docFromRoot("a", "b"))),
        )
        assertEquals(
            DocumentsContract.Path(null, listOf(docFromRoot("a"))),
            findPath(docTreeUri(docFromRoot("a"), docFromRoot("a"))),
        )
        assertEquals(
            DocumentsContract.Path(null, listOf(
                docFromRoot("a"),
                docFromRoot("a", "b"),
            )),
            findPath(docTreeUri(docFromRoot("a"), docFromRoot("a", "b"))),
        )
        assertEquals(
            DocumentsContract.Path(null, listOf(
                docFromRoot("a"),
                docFromRoot("a", "b"),
                docFromRoot("a", "b", "c"),
            )),
            findPath(docTreeUri(docFromRoot("a"), docFromRoot("a", "b", "c"))),
        )
        // This function does not operate purely on paths.
        assertThrows(FileNotFoundException::class.java) {
            findPath(docTreeUri(docFromRoot(), docFromRoot("z")))
        }
    }

    private fun setVfsCaching(enabled: Boolean?) {
        val config = RcloneRpc.remoteConfigs[remote]!!
        val vfsOptions = config.vfsOptionsOrDefault.toMutableMap()

        when (enabled) {
            true -> vfsOptions["vfs_cache_mode"] = "writes"
            false -> vfsOptions["vfs_cache_mode"] = "off"
            null -> vfsOptions.remove("vfs_cache_mode")
        }

        RcloneRpc.setRemoteConfig(remote, config.copy(vfsOptions = vfsOptions))
        Rcbridge.rbCacheClearRemote("$remote:", false)
    }

    private fun <R> withVfsCaching(enabled: Boolean, block: () -> R): R {
        try {
            setVfsCaching(enabled)
            return block()
        } finally {
            setVfsCaching(null)
        }
    }

    @Test
    fun acknowledgedLocalWriteSurvivesClearAndBlocksRemoteRebinding() {
        val name = "checkpoint-$remote.bin"
        val expected = ByteArray(128 * 1024) { (it * 37).toByte() }
        val resolver = appContext.contentResolver
        resolver.openFileDescriptor(docUriFromRoot(name), "rw")!!.use { descriptor ->
            val file = descriptor.fileDescriptor
            var pos = 0
            while (pos < expected.size) {
                val count = Os.write(file, expected, pos, expected.size - pos)
                assertTrue(count > 0)
                pos += count
            }
            Os.fsync(file)
            assertThrows(IOException::class.java) { RcloneRpc.deleteRemote(remote) }
            assertTrue(RcloneRpc.remoteNames.contains(remote))
            PerformanceController.action("clearSafe")

            val data = File(appContext.filesDir, "rclone/vfs").walkTopDown()
                .single { it.isFile && it.name == name }
            assertArrayEquals(expected, data.readBytes())
            val metadata = File(appContext.filesDir, "rclone/vfsMeta").walkTopDown()
                .single { it.isFile && it.name == name }
            assertTrue(JSONObject(metadata.readText()).getBoolean("Dirty"))
        }
        retryTimeout(10_000) { assertArrayEquals(expected, File(rootDir, name).readBytes()) }
    }

    @Test
    fun pauseAndResumePersistWithoutDiscardingConfiguration() {
        val initial = PerformanceController.options
        try {
            PerformanceController.action("pause")
            assertTrue(PerformanceController.options.paused)
            PerformanceController.action("resume")
            assertFalse(PerformanceController.options.paused)
            assertEquals(initial.copy(paused = false), PerformanceController.options)
            val status = JSONObject(Rcbridge.rbPerformanceStatus())
            for (key in listOf("cacheBytes", "pendingCount", "pendingBytes", "uploading", "completed")) {
                assertTrue("Missing or negative dashboard metric $key", status.getLong(key) >= 0)
            }
        } finally {
            PerformanceController.action(if (initial.paused) "pause" else "resume")
        }
    }

    @Test
    fun openDocumentCaching() {
        withVfsCaching(true) {
            // FUSE file close is asynchronous so we have to resort to manual polling.
            val timeout = 2000L

            val file = File(rootDir, "file.txt")
            val uri = docUriFromRoot(file.name)

            appContext.contentResolver.openFileDescriptor(uri, "w")!!.use {
                Os.write(it.fileDescriptor, "helloworld".toByteArray(), 0, 10)
                Os.fsync(it.fileDescriptor)
            }
            retryTimeout(timeout) {
                assertEquals("helloworld", file.readText())
            }

            appContext.contentResolver.openFileDescriptor(uri, "rw")!!.use {
                Os.lseek(it.fileDescriptor, 5, OsConstants.SEEK_SET)
                Os.write(it.fileDescriptor, "WORLD".toByteArray(), 0, 5)
            }
            retryTimeout(timeout) {
                assertEquals("helloWORLD", file.readText())
            }

            appContext.contentResolver.openFileDescriptor(uri, "rwt")!!.use {
                Os.write(it.fileDescriptor, "bye".toByteArray(), 0, 3)
            }
            retryTimeout(timeout) {
                assertEquals("bye", file.readText())
            }

            appContext.contentResolver.openFileDescriptor(uri, "r")!!.use {
                val data = ByteArray(3)
                Os.read(it.fileDescriptor, data, 0, data.size)
                assertArrayEquals("bye".toByteArray(), data)

                // EOF
                assertEquals(0, Os.read(it.fileDescriptor, data, 0, data.size))
            }
        }
    }

    @Test
    fun openDocumentStreaming() {
        withVfsCaching(false) {
            // FUSE file close is asynchronous so we have to resort to manual polling.
            val timeout = 2000L

            val file = File(rootDir, "file.txt")
            val uri = docUriFromRoot(file.name)

            appContext.contentResolver.openFileDescriptor(uri, "w")!!.use {
                Os.write(it.fileDescriptor, "helloworld".toByteArray(), 0, 10)
                Os.fsync(it.fileDescriptor)
            }
            retryTimeout(timeout) {
                assertEquals("helloworld", file.readText())
            }

            appContext.contentResolver.openFileDescriptor(uri, "rw")!!.use {
                Os.write(it.fileDescriptor, "WORLD".toByteArray(), 0, 5)
            }
            retryTimeout(timeout) {
                assertEquals("WORLD", file.readText())
            }

            appContext.contentResolver.openFileDescriptor(uri, "rwt")!!.use {
                Os.write(it.fileDescriptor, "bye".toByteArray(), 0, 3)
            }
            retryTimeout(timeout) {
                assertEquals("bye", file.readText())
            }

            appContext.contentResolver.openFileDescriptor(uri, "r")!!.use {
                val data = ByteArray(3)
                Os.read(it.fileDescriptor, data, 0, data.size)
                assertArrayEquals("bye".toByteArray(), data)

                // EOF
                assertEquals(0, Os.read(it.fileDescriptor, data, 0, data.size))
            }
        }
    }

    fun testCreateDocumentNaming() {
        data class TestCase(
            val addExt: Boolean,
            val mime: String,
            val display: String,
            val expected: String,
        )
        val testCases = listOf(
            TestCase(false, MIME_BINARY, "file1", "file1"),
            TestCase(false, MIME_TEXT, "file2", "file2"),
            TestCase(false, MIME_TEXT, "file3.txt", "file3.txt"),
            TestCase(false, MIME_DIR, "dir1", "dir1"),
            TestCase(true, MIME_BINARY, "file4", "file4"),
            TestCase(true, MIME_TEXT, "file5", "file5.txt"),
            TestCase(true, MIME_TEXT, "file6.txt", "file6.txt"),
            TestCase(true, MIME_TEXT, "file7.mp4", "file7.mp4.txt"),
            TestCase(true, MIME_DIR, "dir2", "dir2"),
        )

        for (testCase in testCases) {
            withValue(prefs::addFileExtension, testCase.addExt) {
                val childUri = DocumentsContract.createDocument(
                    appContext.contentResolver, rootDocUri, testCase.mime, testCase.display)
                assertEquals(testCase.expected, childUri?.docBasename())
            }
        }
    }

    @Test
    fun createDocumentNamingCaching() {
        withVfsCaching(true) {
            testCreateDocumentNaming()
        }
    }

    @Test
    fun createDocumentNamingStreaming() {
        withVfsCaching(false) {
            testCreateDocumentNaming()
        }
    }

    fun testCreateDocument() {
        for ((mime, name) in arrayOf(
            Pair(MIME_TEXT, "file"),
            Pair(MIME_DIR, "dir"),
        )) {
            val uniqueUris = mutableSetOf<Uri>()

            for (counter in 0..RcloneProvider.ANDROID_SEMANTICS_ATTEMPTS) {
                if (counter == RcloneProvider.ANDROID_SEMANTICS_ATTEMPTS) {
                    assertThrows(FileNotFoundException::class.java) {
                        DocumentsContract.createDocument(
                            appContext.contentResolver, rootDocUri, mime, name,
                        )
                    }
                } else {
                    val childUri = DocumentsContract.createDocument(
                        appContext.contentResolver, rootDocUri, mime, name,
                    )

                    assertNotNull(childUri)
                    uniqueUris.add(childUri!!)
                }
            }

            assertEquals(RcloneProvider.ANDROID_SEMANTICS_ATTEMPTS, uniqueUris.size)
        }
    }

    @Test
    fun createDocumentCaching() {
        withVfsCaching(true) {
            testCreateDocument()
        }
    }

    @Test
    fun createDocumentStreaming() {
        withVfsCaching(false) {
            testCreateDocument()
        }
    }

    @Test
    fun rejectedProxyPreservesContentsAndDeliveredEmptySaveTruncates() {
        val file = File(rootDir, "existing.txt").apply { writeText("previous version") }
        assertThrows(IOException::class.java) {
            registerProxyBeforeOpen<android.os.ParcelFileDescriptor>({ throw IOException("allocation failed") }) {
                Rcbridge.rbDocOpen("$remote:${file.name}", OsConstants.O_WRONLY.toLong() or
                        OsConstants.O_TRUNC.toLong(), 0, null)?.close(null)
            }
        }
        assertEquals("previous version", file.readText())
        appContext.contentResolver.openFileDescriptor(docUriFromRoot(file.name), "wt")!!.close()
        retryTimeout(3000L) { assertEquals(0L, file.length()) }
    }

    @Test
    fun twoReadersCanUseSiblingTreesOnOneRemote() {
        val resolver = appContext.contentResolver
        val readers = listOf("Ehviewer", "Mihon")
        readers.forEach { assertTrue(File(rootDir, "Android_main/$it").mkdirs()) }
        for (name in readers) {
            val parent = File(rootDir, "Android_main/$name")
            val tree = docFromRoot("Android_main", name)
            val grant = docTreeUri(tree, tree)
            val chapter = DocumentsContract.createDocument(resolver, grant, MIME_BINARY, "chapter.bin")!!
            resolver.openOutputStream(chapter, "wt")!!.use { it.write(name.toByteArray()) }
            retryTimeout(4000) { assertEquals(name, File(parent, "chapter.bin").readText()) }
            assertEquals(name, resolver.openInputStream(chapter)!!.bufferedReader().use { it.readText() })
            val other = readers.single { it != name }
            assertFalse(DocumentsContract.isChildDocument(resolver, docUriFromRoot("Android_main", other), chapter))
        }
    }

    @Test
    fun renameWaitsForAnImageTypeReaderToReleaseThePage() {
        val resolver = appContext.contentResolver
        val page = File(rootDir, "001.tmp").apply { writeText("page bytes") }
        val pageUri = docUriFromRoot(page.name)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val started = CountDownLatch(1)
            val renamed = resolver.openInputStream(pageUri)!!.use { reader ->
                assertEquals('p'.code, reader.read())
                executor.submit<Uri?> {
                    started.countDown()
                    DocumentsContract.renameDocument(resolver, pageUri, "001.jpg")
                }.also {
                    assertTrue(started.await(3, TimeUnit.SECONDS))
                    // Android can deliver its release callback after the reader requests the rename.
                    Thread.sleep(250)
                }
            }.get(5, TimeUnit.SECONDS)
            assertEquals("001.jpg", renamed?.docBasename())
            assertEquals("page bytes", File(rootDir, "001.jpg").readText())
            assertFalse(page.exists())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun renameDocument() {
        withValue(prefs::addFileExtension, false) {
            val childUri1 = DocumentsContract.createDocument(
                appContext.contentResolver, rootDocUri, MIME_TEXT, "file1.txt")
            assertNotNull(childUri1)

            val childUri2 = DocumentsContract.createDocument(
                appContext.contentResolver, rootDocUri, MIME_TEXT, "file2.txt")
            assertNotNull(childUri2)

            val renamedUri = DocumentsContract.renameDocument(
                appContext.contentResolver, childUri2!!, "file1.txt")

            assertNotEquals(childUri1, renamedUri)
            assertEquals("file1(1).txt", renamedUri?.docBasename())
        }
    }

    private fun testDelete(deleteFn: (Uri) -> Boolean) {
        val file = File(rootDir, "file").apply {
            assertTrue(createNewFile())
        }
        val dir = File(rootDir, "dir").apply {
            assertTrue(mkdir())
            File(this, "file").apply {
                assertTrue(createNewFile())
            }
        }

        val fileUri = docUriFromRoot(file.name)
        val dirUri = docUriFromRoot(dir.name)

        assertTrue(deleteFn(fileUri))
        assertTrue(deleteFn(dirUri))

        assertArrayEquals(arrayOf(), rootDir.list())
    }

    @Test
    fun deleteDocument() {
        testDelete { DocumentsContract.deleteDocument(appContext.contentResolver, it) }
    }

    @Test
    fun removeDocument() {
        testDelete { DocumentsContract.removeDocument(appContext.contentResolver, it, rootDocUri) }

        // Try deleting a file from the wrong parent
        File(rootDir, "dir1").apply {
            assertTrue(mkdir())
            File(this, "file").apply {
                assertTrue(createNewFile())
            }
        }
        File(rootDir, "dir2").apply {
            assertTrue(mkdir())
        }

        assertThrows(IllegalArgumentException::class.java) {
            DocumentsContract.removeDocument(
                appContext.contentResolver,
                docUriFromRoot("dir1", "file"),
                docUriFromRoot("dir2"),
            )
        }
    }

    @Test
    fun copyDocument() {
        val file = File(rootDir, "file.txt").apply {
            writeText("helloworld")
        }

        // We can't easily test a successful copy because it requires server-side copy support,
        // which is not the case for local filesystem paths. However, we can test the detection of
        // server-side copy support.

        assertThrows(UnsupportedOperationException::class.java) {
            DocumentsContract.copyDocument(
                appContext.contentResolver,
                docUriFromRoot("file.txt"),
                docUriFromRoot(),
            )
        }

        assertTrue(file.exists())
        assertFalse(File("file(1).txt").exists())
    }

    @Test
    fun copyDotfileKeepsBothCopiesInTheirSelectedDirectories() {
        val name = "$remote-copy"
        configureAlias(name, ":memory:$remote")
        val resolver = appContext.contentResolver
        try {
            val root = docUri(listedRootId(name))
            val target = DocumentsContract.createDocument(resolver, root, MIME_DIR, "held")!!
            fun create(parent: Uri, contents: String): Uri {
                val file = DocumentsContract.createDocument(resolver, parent, MIME_BINARY, ".nomedia")!!
                resolver.openOutputStream(file, "wt")!!.use { it.write(contents.toByteArray()) }
                return file
            }
            val source = create(root, "new")
            val existing = create(target, "keep")
            val copied = DocumentsContract.copyDocument(resolver, source, target)!!
            assertEquals(target, copied.docParent())
            assertEquals(".nomedia(1)", copied.docBasename())
            fun read(file: Uri) = resolver.openInputStream(file)!!.bufferedReader().use { it.readText() }
            assertEquals("new", read(copied))
            assertEquals("keep", read(existing))
            assertEquals("new", read(source))
        } finally {
            retryTimeout(10_000) { RcloneRpc.deleteRemote(name) }
        }
    }

    @Test
    fun moveDotfileStaysInsideDestination() {
        File(rootDir, ".nomedia").writeText("page")
        File(rootDir, ".settings").writeText("new")
        val held = File(rootDir, "held").apply { assertTrue(mkdir()) }
        File(held, ".settings").writeText("keep")
        val target = docUriFromRoot("held")
        for ((name, expected) in listOf(".nomedia" to ".nomedia", ".settings" to ".settings(1)")) {
            val moved = DocumentsContract.moveDocument(
                appContext.contentResolver, docUriFromRoot(name), rootDocUri, target,
            )!!
            assertEquals(target, moved.docParent())
            assertEquals(expected, moved.docBasename())
            assertFalse(File(rootDir, name).exists())
        }
        assertEquals("page", File(held, ".nomedia").readText())
        assertEquals("new", File(held, ".settings(1)").readText())
        assertEquals("keep", File(held, ".settings").readText())
    }

    @Test
    fun moveDocument() {
        val file = File(rootDir, "file.txt").apply {
            writeText("helloworld")
        }
        val dir = File(rootDir, "dir").apply {
            assertTrue(mkdir())
            assertTrue(File(this, "file").createNewFile())
        }

        // Move file
        var sourceDoc = docUriFromRoot("file.txt")
        var newUri = DocumentsContract.moveDocument(
            appContext.contentResolver,
            sourceDoc,
            sourceDoc.docParent(),
            docUriFromRoot(),
        )
        assertEquals("file(1).txt", newUri?.docBasename())
        assertEquals("helloworld", File(rootDir, "file(1).txt").readText())
        assertFalse(file.exists())

        // Move directory
        sourceDoc = docUriFromRoot("dir")
        newUri = DocumentsContract.moveDocument(
            appContext.contentResolver,
            sourceDoc,
            sourceDoc.docParent(),
            docUriFromRoot(),
        )
        assertEquals("dir(1)", newUri?.docBasename())
        assertTrue(File(File(rootDir, "dir(1)"), "file").exists())
        assertFalse(dir.exists())
    }
}
