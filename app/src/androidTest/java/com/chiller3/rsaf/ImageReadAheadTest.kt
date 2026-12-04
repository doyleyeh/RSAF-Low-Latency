/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf

import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.chiller3.rsaf.rclone.ImagePage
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

    @Test fun listedGalleryStopsAtFirstGapEvenForAnArbitrarilyLargeWindow() {
        val names = listOf("001.jpg", "002.jpg", "003.jpg", "004.jpg", "006.jpg", "cover.jpg")
        val pages = names.associateWith { ImagePage(it, "drive:album/$it", 100) }
        val window = ImageWarmWindow()
        fun next(name: String): List<String> {
            window.observe(name, BigInteger.TEN.pow(50), pages)
            return window.takeNames(8)
        }
        assertTrue(next("001.jpg").isEmpty())
        assertTrue(next("002.jpg").isEmpty())
        assertEquals(listOf("004.jpg"), next("003.jpg"))
        assertTrue(next("cover.jpg").isEmpty())
        assertTrue(next("003.jpg").isEmpty())
    }

    @Test fun randomOrUnlistedReadsNeverWarmOtherPages() {
        val names = (1..6).map { "$it.png" }
        val pages = names.associateWith { ImagePage(it, "drive:gallery/$it", 200) }
        val window = ImageWarmWindow()
        for (name in listOf("4.png", "1.png", "5.png", "2.png")) {
            window.observe(name, 5.toBigInteger(), pages)
            assertEquals(null, window.candidate(window.generation))
        }
        for (name in listOf("0.png", "1.png", "2.png")) window.observe(name, 5.toBigInteger(), pages)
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
