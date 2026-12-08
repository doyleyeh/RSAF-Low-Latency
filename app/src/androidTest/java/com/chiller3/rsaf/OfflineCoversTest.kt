/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf

import android.database.sqlite.SQLiteDatabase
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chiller3.rsaf.rclone.CoverStat
import com.chiller3.rsaf.rclone.CoverWriteResult
import com.chiller3.rsaf.rclone.OfflineCovers
import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OfflineCoversTest {
    private val root = "bound-root:books"
    private val album = CoverStat("$root/One", "One", 0, OsConstants.S_IFDIR.toLong(), 10)
    private val image = CoverStat("${album.doc}/.thumb", ".thumb", 3, OsConstants.S_IFREG.toLong(), 20)

    private fun withDirectory(test: (File) -> Unit) {
        val parent = InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir
        val dir = java.nio.file.Files.createTempDirectory(parent.toPath(), "test-covers-").toFile()
        try { test(dir) } finally { dir.deleteRecursively() }
    }

    private fun contents(fd: ParcelFileDescriptor?) =
        ParcelFileDescriptor.AutoCloseInputStream(requireNotNull(fd)).use { it.readBytes().decodeToString() }

    @Test fun completedCoverWritesAreIndependentAndSurviveAnOlderLibraryListing() = withDirectory { dir ->
        val directory = CoverStat(root, "books", 0, OsConstants.S_IFDIR.toLong(), 77)
        val secondAlbum = album.copy(doc = "$root/Two", name = "Two")
        val secondImage = image.copy(doc = "${secondAlbum.doc}/.thumb")
        OfflineCovers(dir) { 0L }.use { store ->
            store.select(root)
            val first = requireNotNull(store.beginWrite(image.doc).finish(CoverWriteResult.WRITTEN))
            val second = requireNotNull(store.beginWrite(secondImage.doc).finish(CoverWriteResult.WRITTEN))
            val scan = store.beginScan(root)!!
            first.use { assertTrue(it.publish(directory, album, image, "one".encodeToByteArray())) }
            second.use { assertTrue(it.publish(directory, secondAlbum, secondImage, "two".encodeToByteArray())) }
            store.finish(scan, emptySet())
        }
        OfflineCovers(dir) { 0L }.use { store ->
            assertEquals(directory, store.stat(root))
            assertEquals("one", contents(store.open(image.doc)))
            assertEquals("two", contents(store.open(secondImage.doc)))
        }
    }

    @Test fun onlyCurrentClosedWritesCanPublishTheirOwnGallery() = withDirectory { dir ->
        val directory = CoverStat(root, "books", 0, OsConstants.S_IFDIR.toLong(), 77)
        OfflineCovers(dir) { 0L }.use { store ->
            store.select(root)
            val writer = store.beginWrite(image.doc)
            val overlapping = store.beginWrite(image.doc)
            assertNull(overlapping.finish(CoverWriteResult.WRITTEN))
            val old = requireNotNull(writer.finish(CoverWriteResult.WRITTEN))
            val other = album.copy(doc = "$root/Two", name = "Two")
            assertFalse(old.publish(directory, other, image.copy(doc = "${other.doc}/.thumb"),
                "old".encodeToByteArray()))
            assertNull(store.stat(root))
            val replacement = store.beginWrite(image.doc)
            assertFalse(old.isCurrent())
            old.close()
            val changed = requireNotNull(replacement.finish(CoverWriteResult.WRITTEN))
            store.invalidate(album.doc)
            assertFalse(changed.publish(directory, album, image, "old".encodeToByteArray()))
            changed.close()
            val beforeReselect = store.beginWrite(image.doc)
            store.select(null)
            store.select(root)
            assertNull(beforeReselect.finish(CoverWriteResult.WRITTEN))
            assertNull(store.beginWrite("$root/.hidden/.thumb").finish(CoverWriteResult.WRITTEN))
            assertNull(store.beginWrite("$root/album/nested/.thumb").finish(CoverWriteResult.WRITTEN))
            assertNull(store.beginWrite(image.doc).finish(CoverWriteResult.UNCHANGED))
            assertEquals(0, store.count)
        }
    }

    @Test fun libraryFolderEndingInColonCapturesOnlyItsOwnDirectChildren() = withDirectory { dir ->
        val library = CoverStat("drive:books:", "books:", 0, OsConstants.S_IFDIR.toLong(), 77)
        val child = album.copy(doc = "drive:books:/One")
        val thumb = image.copy(doc = "drive:books:/One/.thumb")
        OfflineCovers(dir) { 0L }.use { store ->
            store.select(library.doc)
            assertNull(store.beginWrite("drive:books:other/.thumb").finish(CoverWriteResult.WRITTEN))
            requireNotNull(store.beginWrite(thumb.doc).finish(CoverWriteResult.WRITTEN)).use {
                assertTrue(it.publish(library, child, thumb, "one".encodeToByteArray()))
            }
            assertEquals("one", contents(store.open(thumb.doc)))
        }
    }

    @Test fun anEarlierSuccessfulWriteIsCapturedWhenTheLastWriterChangedNothing() = withDirectory { dir ->
        OfflineCovers(dir) { 0L }.use { store ->
            store.select(root)
            val writer = store.beginWrite(image.doc)
            val unchanged = store.beginWrite(image.doc)
            assertNull(writer.finish(CoverWriteResult.WRITTEN))
            val directory = CoverStat(root, "books", 0, OsConstants.S_IFDIR.toLong(), 77)
            requireNotNull(unchanged.finish(CoverWriteResult.UNCHANGED)).use {
                assertTrue(it.publish(directory, album, image, "one".encodeToByteArray()))
            }
            assertEquals("one", contents(store.open(image.doc)))
        }
    }

    @Test fun aFailedWriterBlocksCaptureUntilAllOverlappingWritersClose() = withDirectory { dir ->
        OfflineCovers(dir) { 0L }.use { store ->
            store.select(root)
            val failed = store.beginWrite(image.doc)
            val second = store.beginWrite(image.doc)
            assertNull(failed.finish(CoverWriteResult.FAILED))
            val third = store.beginWrite(image.doc)
            assertNull(second.finish(CoverWriteResult.WRITTEN))
            assertNull(third.finish(CoverWriteResult.WRITTEN))
            assertNull(store.open(image.doc))
            requireNotNull(store.beginWrite(image.doc).finish(CoverWriteResult.WRITTEN)).close()
        }
    }

    @Test fun failedCaptureLeavesNeitherLibraryMetadataNorUnreferencedBytes() = withDirectory { dir ->
        val directory = CoverStat(root, "books", 0, OsConstants.S_IFDIR.toLong(), 77)
        OfflineCovers(dir) { 0L }.use { store ->
            store.select(root)
            SQLiteDatabase.openDatabase(File(dir, "index.db").path, null, SQLiteDatabase.OPEN_READWRITE).use {
                it.execSQL("CREATE TRIGGER reject_cover BEFORE INSERT ON covers " +
                    "BEGIN SELECT RAISE(ABORT, 'test cover insertion failure'); END")
            }
            requireNotNull(store.beginWrite(image.doc).finish(CoverWriteResult.WRITTEN)).use { capture ->
                assertThrows(android.database.sqlite.SQLiteException::class.java) {
                    capture.publish(directory, album, image, "one".encodeToByteArray())
                }
            }
            assertNull(store.stat(root))
            assertNull(store.open(image.doc))
            assertTrue(File(dir, "images").listFiles()!!.isEmpty())
        }
    }

    @Test fun anExistingIndexServesLibraryMetadataOnlyAfterVerifiedRootObservation() = withDirectory { dir ->
        val library = CoverStat(root, "books", 0, OsConstants.S_IFDIR.toLong(), 77)
        OfflineCovers(dir) { 0L }.use { store ->
            store.select(root)
            assertTrue(store.put(store.beginScan(root)!!, album, image, "one".encodeToByteArray()))
        }
        // Earlier installations have a selection and covers but no library_stat table.
        SQLiteDatabase.openDatabase(File(dir, "index.db").path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("DROP TABLE IF EXISTS library_stat")
        }
        OfflineCovers(dir) { 0L }.use { store ->
            assertNull(store.stat(root))
            assertEquals("one", contents(store.open(image.doc)))
            val token = store.beginScan(root)!!
            assertFalse(store.putRoot(token, album))
            assertFalse(store.putRoot(token, library.copy(mode = OsConstants.S_IFREG.toLong())))
            assertTrue(store.putRoot(token, library))
        }
        OfflineCovers(dir) { 0L }.use { store ->
            assertEquals(library, store.stat(root))
            assertNull(store.open(root))
            val old = store.beginScan(root)!!
            store.invalidate("bound-root:")
            assertNull(store.stat(root))
            assertFalse(store.putRoot(old, library))
            store.beginWrite(root).use {
                assertFalse(store.putRoot(store.beginScan(root)!!, library))
            }
            assertTrue(store.putRoot(store.beginScan(root)!!, library))
            store.select("bound-root:other")
            assertNull(store.stat(root))
            store.select(root)
            assertNull(store.stat(root))
        }
    }

    @Test fun openingTheIndexDefersCrashCleanupUntilABackgroundScan() = withDirectory { dir ->
        OfflineCovers(dir) { 0L }.use { store ->
            store.select(root)
            assertTrue(store.put(store.beginScan(root)!!, album, image, "one".encodeToByteArray()))
        }
        val abandoned = File(dir, "images/abandoned-payload").apply { writeText("partial") }
        OfflineCovers(dir) { 0L }.use { store ->
            assertEquals("one", contents(store.open(image.doc)))
            assertTrue(abandoned.exists())
            assertNotNull(store.beginScan(root))
            assertFalse(abandoned.exists())
            assertEquals("one", contents(store.open(image.doc)))
        }
    }

    @Test fun retainedCoverSurvivesRestartAndAnOpenDescriptorKeepsItsOriginalBytes() = withDirectory { dir ->
        OfflineCovers(dir) { 0L }.use { store ->
            store.select(root)
            val token = store.beginScan(root)!!
            assertTrue(store.put(token, album, image, "one".encodeToByteArray()))
            assertNull(store.open(album.doc))
            assertNull(store.stat("${album.doc}/page.png"))
            assertNull(store.stat("another-root:books/One/.thumb"))
            assertEquals(album, store.stat(album.doc))
            assertEquals(image, store.stat(image.doc))
        }
        OfflineCovers(dir) { 0L }.use { store ->
            assertEquals(root, store.root)
            assertEquals(1, store.count)
            val fd = store.open(image.doc)
            val token = store.beginScan(root)!!
            assertTrue(store.unchanged(token, album, image))
            assertTrue(store.put(token, album, image.copy(modTime = 21), "two".encodeToByteArray()))
            assertEquals("one", contents(fd))
            assertEquals("two", contents(store.open(image.doc)))
            store.select(null)
            assertNull(store.stat(album.doc))
            assertNull(store.open(image.doc))
            assertEquals(0, store.count)
        }
    }

    @Test fun writeInvalidationAndLibrarySwitchFenceLateResults() = withDirectory { dir ->
        OfflineCovers(dir) { 0L }.use { store ->
            store.select(root)
            val first = store.beginScan(root)!!
            assertTrue(store.put(first, album, image, byteArrayOf(1, 2, 3)))
            store.beginWrite(image.doc).use {
                assertNull(store.open(image.doc))
                assertFalse(store.put(first, album, image, byteArrayOf(4, 5, 6)))
                val racing = store.beginScan(root)!!
                assertFalse(store.put(racing, album, image, byteArrayOf(4, 5, 6)))
            }
            val fresh = store.beginScan(root)!!
            assertTrue(store.put(fresh, album, image, byteArrayOf(7, 8, 9)))
            store.invalidate("$root/On")
            assertNotNull(store.stat(image.doc))
            store.select("bound-root:elsewhere")
            assertFalse(store.put(fresh, album, image, byteArrayOf(7, 8, 9)))
            assertNull(store.stat(image.doc))
        }
    }

    @Test fun lackOfSpacePreservesPreviousVersionAndPruningRequiresCurrentScan() = withDirectory { dir ->
        var reserve = 0L
        OfflineCovers(dir) { reserve }.use { store ->
            store.select(root)
            val token = store.beginScan(root)!!
            assertTrue(store.put(token, album, image, "one".encodeToByteArray()))
            reserve = Long.MAX_VALUE
            assertThrows(IOException::class.java) { store.put(token, album, image, "two".encodeToByteArray()) }
            assertEquals("one", contents(store.open(image.doc)))
            val next = store.beginScan(root)!!
            store.finish(token, emptySet())
            store.missing(token, album.doc)
            assertEquals(1, store.count)
            store.finish(next, emptySet())
            assertEquals(0, store.count)
        }
    }
}
