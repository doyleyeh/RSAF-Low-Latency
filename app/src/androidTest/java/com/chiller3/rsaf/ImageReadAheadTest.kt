/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf

import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.chiller3.rsaf.rclone.ImagePage
import com.chiller3.rsaf.rclone.ImagePrefetch
import com.chiller3.rsaf.rclone.ImageWarmWindow
import com.chiller3.rsaf.rclone.PageReadOrder
import com.chiller3.rsaf.rclone.hasSiblingReadGrant
import java.math.BigInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ImageReadAheadTest {
    private fun ImageWarmWindow.takeNames(limit: Int): List<String> = buildList {
        repeat(limit) {
            val page = candidate(generation) ?: return@buildList
            add(page.name)
            complete(page)
        }
    }

    @Test fun overlappingDecodersCountSuccessfulPagesInRequestOrder() {
        val order = PageReadOrder()
        val window = ImageWarmWindow()
        val first = order.begin("001.png")
        val second = order.begin("002.png")
        fun finish(ticket: PageReadOrder.Read, success: Boolean): List<String> {
            order.finish(ticket, success) { read ->
                if (read.success == true) window.observe(read.name, 2.toBigInteger()) else window.clear()
            }
            return window.takeNames(3)
        }
        assertTrue(finish(second, true).isEmpty())
        assertTrue(finish(first, true).isEmpty())
        assertEquals(listOf("004.png", "005.png"), finish(order.begin("003.png"), true))
        assertTrue(finish(order.begin("004.png"), false).isEmpty())
        assertTrue(finish(order.begin("005.png"), true).isEmpty())
        val old = order.begin("006.png")
        order.clear()
        order.finish(old, true) { throw AssertionError("Observed a read after invalidation") }
    }

    @Test fun directNumberedReadsPredictOnlyAfterThreeMatchingPages() {
        val window = ImageWarmWindow()
        fun next(name: String): List<String> {
            window.observe(name, 3.toBigInteger())
            return window.takeNames(4)
        }
        assertTrue(next("001.webp").isEmpty())
        assertTrue(next("002.webp").isEmpty())
        assertEquals(listOf("004.webp", "005.webp", "006.webp"), next("003.webp"))
        assertTrue(next("009.webp").isEmpty())
        assertTrue(next("010.png").isEmpty())
        assertTrue(next("011.cbz").isEmpty())
    }

    @Test fun advancingOnePageRetainsOverlappingWorkAndSkipsCompletedPages() {
        val window = ImageWarmWindow()
        fun observe(number: Int) = window.observe("$number.jpg", 3.toBigInteger())
        (1..3).forEach(::observe)
        val started = window.generation
        assertEquals(listOf("4.jpg", "5.jpg"), window.takeNames(2))
        val inFlight = window.candidate(started)!!
        window.foreground("4.jpg")
        observe(4)
        assertEquals(started, window.generation)
        assertTrue(window.needed(inFlight))
        window.complete(inFlight)
        assertEquals(listOf("7.jpg"), window.takeNames(2))

        window.foreground("20.jpg")
        assertEquals(null, window.candidate(started))
        assertFalse(window.needed(inFlight))
        (20..22).forEach(::observe)
        assertEquals(null, window.candidate(started))
        assertEquals(listOf("23.jpg"), window.takeNames(1))
    }

    @Test fun hugeWindowGeneratesOnePageAtATimeAndForegroundPromotesAnInflightPage() {
        val window = ImageWarmWindow()
        val count = BigInteger.TEN.pow(100)
        for (index in 1..3) window.observe("book-$index.png", count)
        val current = window.candidate(window.generation)!!
        assertEquals("book-4.png", current.name)
        window.foreground("book-4.png")
        assertFalse(window.needed(current))
        window.complete(current)
        window.observe("book-4.png", count)
        assertEquals((5..40).map { "book-$it.png" }, window.takeNames(36))
    }

    @Test fun listedGalleryCrossesGapsAndStopsAtListingEndForAnArbitrarilyLargeWindow() {
        val names = listOf("001.jpg", "002.jpg", "003.jpg", "004.jpg", "006.jpg", "cover.jpg")
        val pages = names.map { ImagePage(it, "drive:album/$it", 100) }
        val window = ImageWarmWindow()
        fun next(name: String): List<String> {
            window.observe(name, BigInteger.TEN.pow(50), pages)
            return window.takeNames(8)
        }
        assertTrue(next("001.jpg").isEmpty())
        assertEquals(listOf("003.jpg", "004.jpg", "006.jpg", "cover.jpg"), next("002.jpg"))
        assertTrue(next("cover.jpg").isEmpty())
        assertTrue(next("003.jpg").isEmpty())
    }

    @Test fun listedGalleryPrefetchesAfterTwoAdjacentReadsForwardAndBackwardAcrossGaps() {
        val names = listOf(
            "001.jpg",
            "002.jpg",
            "004.jpg",
            "006.jpg",
            "IMG_20261201_140211.heic",
            "IMG_20261201_140530.jpg",
        )
        val pages = names.map { ImagePage(it, "drive:camera/$it", 2_000_000) }
        val window = ImageWarmWindow()

        window.observe("001.jpg", 3.toBigInteger(), pages)
        assertTrue(window.takeNames(4).isEmpty())

        window.observe("002.jpg", 3.toBigInteger(), pages)
        assertEquals(
            listOf("004.jpg", "006.jpg", "IMG_20261201_140211.heic"),
            window.takeNames(4),
        )

        window.observe("IMG_20261201_140530.jpg", 2.toBigInteger(), pages)
        assertTrue(window.takeNames(4).isEmpty())

        window.observe("IMG_20261201_140211.heic", 2.toBigInteger(), pages)
        assertEquals(listOf("006.jpg", "004.jpg"), window.takeNames(4))
    }

    @Test fun listedNonImageEntriesAreIgnoredAndNonAdjacentReadsDoNotPrefetch() {
        val uid = 10421
        val parentSkip = "drive:mixed-skip"
        val skipEntries = listOf(
            "a.jpg",
            "b.jpg",
            "c.jpg",
            "clip.mp4",
            "notes.txt",
            "archive.cbz",
        ).map { ImagePage(it, "$parentSkip/$it", 1024) }

        val parentInterleaved = "drive:mixed-interleaved"
        val interleavedEntries = listOf(
            "a.heif",
            "notes.txt",
            "b.webp",
            "clip.mp4",
            "c.HEIC",
        ).map { ImagePage(it, "$parentInterleaved/$it", 1024) }

        try {
            ImagePrefetch.reset()
            ImagePrefetch.listed(uid, parentSkip, skipEntries)
            val filteredSkip = ImagePrefetch.listedPages(uid, parentSkip)
            assertEquals(listOf("a.jpg", "b.jpg", "c.jpg"), filteredSkip?.map { it.name })

            val skipWindow = ImageWarmWindow()
            skipWindow.observe("a.jpg", 3.toBigInteger(), filteredSkip)
            assertTrue(skipWindow.takeNames(3).isEmpty())
            skipWindow.observe("c.jpg", 3.toBigInteger(), filteredSkip)
            assertTrue(skipWindow.takeNames(3).isEmpty())

            ImagePrefetch.listed(uid, parentInterleaved, interleavedEntries)
            val filteredInterleaved = ImagePrefetch.listedPages(uid, parentInterleaved)
            assertEquals(
                listOf("a.heif", "b.webp", "c.HEIC"),
                filteredInterleaved?.map { it.name },
            )

            val interleavedWindow = ImageWarmWindow()
            interleavedWindow.observe("a.heif", 3.toBigInteger(), filteredInterleaved)
            assertTrue(interleavedWindow.takeNames(3).isEmpty())
            interleavedWindow.observe("b.webp", 3.toBigInteger(), filteredInterleaved)
            assertEquals(listOf("c.HEIC"), interleavedWindow.takeNames(3))
        } finally {
            ImagePrefetch.reset()
        }
    }

    @Test fun unlistedDirectNumberedReadsStillRequireThreeSequentialPages() {
        val window = ImageWarmWindow()
        fun next(name: String): List<String> {
            window.observe(name, 2.toBigInteger())
            return window.takeNames(4)
        }
        assertTrue(next("IMG_001.heic").isEmpty())
        assertTrue(next("IMG_002.heic").isEmpty())
        assertEquals(listOf("IMG_004.heic", "IMG_005.heic"), next("IMG_003.heic"))

        assertTrue(next("photo-01.HEIF").isEmpty())
        assertTrue(next("photo-02.HEIF").isEmpty())
        assertEquals(listOf("photo-04.HEIF", "photo-05.HEIF"), next("photo-03.HEIF"))
    }

    @Test fun fifteenMiBPhotoIsEligibleAndSixteenMiBIsExcluded() {
        assertEquals(15L * 1024 * 1024, ImagePrefetch.MAX_BYTES)
        val uid = 10422
        val parent = "drive:photos"
        val entries = listOf(
            ImagePage("empty.jpg", "$parent/empty.jpg", 0L),
            ImagePage("photo_15mib.heic", "$parent/photo_15mib.heic", 15L * 1024 * 1024),
            ImagePage("photo_15mib_plus_1.jpg", "$parent/photo_15mib_plus_1.jpg", 15L * 1024 * 1024 + 1),
            ImagePage("photo_16mib.jpg", "$parent/photo_16mib.jpg", 16L * 1024 * 1024),
            ImagePage("unknown_size.png", "$parent/unknown_size.png", null),
        )
        try {
            ImagePrefetch.reset()
            ImagePrefetch.listed(uid, parent, entries)
            assertEquals(
                listOf("photo_15mib.heic"),
                ImagePrefetch.listedPages(uid, parent)?.map { it.name },
            )
        } finally {
            ImagePrefetch.reset()
        }
    }

    @Test fun listedGalleryAdvancingOnePageRetainsOverlappingWorkForwardAndBackward() {
        val names = listOf("a.jpg", "b.jpg", "c.heic", "d.heif", "e.webp", "f.png")
        val pages = names.map { ImagePage(it, "drive:roll/$it", 1024) }
        val window = ImageWarmWindow()

        // Forward: read a.jpg then b.jpg -> window [c.heic, d.heif, e.webp]
        window.observe("a.jpg", 3.toBigInteger(), pages)
        window.observe("b.jpg", 3.toBigInteger(), pages)
        val forwardGen = window.generation
        assertEquals(listOf("c.heic", "d.heif"), window.takeNames(2))
        val forwardInFlight = window.candidate(forwardGen)!!
        assertEquals("e.webp", forwardInFlight.name)

        // Advance forward to c.heic: retains generation and in-flight e.webp, extends to f.png
        window.foreground("c.heic")
        window.observe("c.heic", 3.toBigInteger(), pages)
        assertEquals(forwardGen, window.generation)
        assertTrue(window.needed(forwardInFlight))
        window.complete(forwardInFlight)
        assertEquals(listOf("f.png"), window.takeNames(2))

        // Jump to f.png then step backward to e.webp -> window [d.heif, c.heic, b.jpg]
        window.foreground("f.png")
        assertEquals(null, window.candidate(forwardGen))
        window.observe("f.png", 3.toBigInteger(), pages)
        window.observe("e.webp", 3.toBigInteger(), pages)
        val backwardGen = window.generation
        assertEquals(listOf("d.heif"), window.takeNames(1))
        val backwardInFlight = window.candidate(backwardGen)!!
        assertEquals("c.heic", backwardInFlight.name)

        // Advance backward to d.heif: retains generation and in-flight c.heic, extends to a.jpg
        window.foreground("d.heif")
        window.observe("d.heif", 3.toBigInteger(), pages)
        assertEquals(backwardGen, window.generation)
        assertTrue(window.needed(backwardInFlight))
        window.complete(backwardInFlight)
        assertEquals(listOf("b.jpg", "a.jpg"), window.takeNames(3))

        // Foreground promotion cancels currently in-flight item immediately
        window.observe("a.jpg", 2.toBigInteger(), pages)
        window.observe("b.jpg", 2.toBigInteger(), pages)
        val current = window.candidate(window.generation)!!
        assertEquals("c.heic", current.name)
        window.foreground("c.heic")
        assertFalse(window.needed(current))
    }

    @Test fun randomOrUnlistedReadsNeverWarmOtherPages() {
        val names = (1..6).map { "$it.png" }
        val pages = names.map { ImagePage(it, "drive:gallery/$it", 200) }
        val window = ImageWarmWindow()
        for (name in listOf("4.png", "1.png", "5.png", "2.png")) {
            window.observe(name, 5.toBigInteger(), pages)
            assertEquals(null, window.candidate(window.generation))
        }
        window.observe("0.png", 5.toBigInteger(), pages)
        assertEquals(null, window.candidate(window.generation))
        window.observe("1.png", 5.toBigInteger(), pages)
        assertEquals(null, window.candidate(window.generation))
        window.observe("2.png", 5.toBigInteger(), pages)
        window.observe("3.png", BigInteger.ZERO, pages)
        assertEquals(null, window.candidate(window.generation))
    }

    @Test fun speculativeSiblingRequiresAnActualReadableDocumentInAnAncestorTree() {
        val album = "drive:library/album"
        val candidate = "$album/004.jpg"
        fun readable(tree: String, doc: String) = hasSiblingReadGrant(candidate) { uri ->
            DocumentsContract.getTreeDocumentId(uri) == tree &&
                DocumentsContract.getDocumentId(uri) == doc
        }
        assertTrue(readable("drive:library", candidate))
        assertTrue(readable(album, candidate))
        assertTrue(readable("drive:", candidate))
        assertFalse(readable("$album/003.jpg", candidate))
        assertFalse(readable(album, "$album/003.jpg"))
        assertFalse(readable("drive:library2", candidate))
        assertFalse(hasSiblingReadGrant("$album/../other/004.jpg") { true })
    }
}
