/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf

import android.os.ParcelFileDescriptor
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.chiller3.rsaf.rclone.ChapterFile
import com.chiller3.rsaf.rclone.OpenChapters
import com.chiller3.rsaf.rclone.isMihonChapter
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChapterPrefetchTest {
    private var now = 0L
    private val files = OpenChapters { now }
    private fun open(path: String) = files.open(ChapterFile(100, "bound:$path", "drive:$path", 100))

    @Test fun interruptedRangeResumesAtTheLastConfirmedOffsetWithoutAnotherForegroundRead() {
        val chapter = open("one.cbz")
        files.read(chapter)
        now += 5_000
        assertSame(chapter, files.start())
        files.advance(chapter, 25)
        // rcbridge reports (-1, EIO) when a Drive range response is interrupted mid-body.
        files.advance(chapter, -1, OsConstants.EIO)
        files.finish()

        assertEquals(1_000L, files.startDelayMillis)
        now += 999
        assertNull(files.start())
        now++
        assertSame(chapter, files.start())
        assertEquals(25L, chapter.offset)
        files.advance(chapter, 100)
        files.finish()
        files.read(chapter)
        assertNull(files.next)
    }

    @Test fun consecutiveRangeFailuresBackOffAndRequireANewReadAfterExhaustion() {
        val chapter = open("one.cbz")
        files.read(chapter)
        now += 5_000
        files.advance(chapter, 25)
        for (delay in listOf(1_000L, 2_000L, 4_000L)) {
            assertSame(chapter, files.start())
            files.advance(chapter, -1, OsConstants.EAGAIN)
            files.finish()
            files.read(chapter)
            assertEquals(delay, files.startDelayMillis)
            assertNull(files.start())
            now += delay
        }
        assertSame(chapter, files.start())
        files.advance(chapter, -1, OsConstants.ETIMEDOUT)
        files.finish()
        files.read(chapter)
        assertNull(files.next)
        now += 30_000
        assertNull(files.next)
        files.read(chapter)
        assertSame(chapter, files.start())
        assertEquals(25L, chapter.offset)
        files.advance(chapter, 60)
        files.advance(chapter, -1, OsConstants.EIO)
        files.finish()
        assertEquals(1_000L, files.startDelayMillis)
    }

    @Test fun accessStorageAndUnsafeArchiveFailuresStayStoppedForTheLifetimeOfTheOpen() {
        for (errno in listOf(OsConstants.EACCES, OsConstants.EPERM, OsConstants.ENOSPC,
                OsConstants.EBUSY, OsConstants.ENOENT, OsConstants.EINVAL)) {
            val chapter = open("one.cbz")
            files.read(chapter)
            now += 5_000
            assertSame(chapter, files.start())
            files.advance(chapter, -1, errno)
            files.finish()
            now += 60_000
            files.read(chapter)
            assertNull("unexpected retry for errno=$errno", files.next)
            files.close(chapter)
        }
    }

    @Test fun coolingDownDoesNotBlockOtherEligibleChaptersAndCloseCancelsTheRetry() {
        val earlier = open("one.cbz")
        val current = open("two.cbz")
        files.read(earlier)
        files.read(current)
        now += 5_000
        assertSame(current, files.start())
        files.advance(current, -1, OsConstants.EAGAIN)
        files.finish()
        assertSame(earlier, files.start())
        files.advance(earlier, 100)
        files.finish()
        files.close(current)
        now += 1_000
        assertNull(files.start())
    }

    @Test fun firstArchiveReadLeavesTheForegroundReaderTimeToDisplayItsPage() {
        val chapter = open("one.cbz")
        files.read(chapter)
        assertNull("opening a chapter must defer speculative I/O", files.start())
        now = 4_999
        assertNull(files.start())
        now = 5_000
        assertSame(chapter, files.start())
        files.finish()
    }

    @Test fun lateStartupReadsExtendOnlyTheQuietPeriodAndShareItAcrossHandles() {
        val chapter = open("one.cbz")
        files.read(chapter)
        now = 4_800
        val duplicate = open("one.cbz")
        files.read(duplicate)
        now = 5_799
        assertNull(files.start())
        now = 5_800
        assertSame(chapter, files.start())
        files.advance(chapter, 25)
        files.finish()
        files.read(duplicate)
        assertTrue(files.canWarm(chapter))
    }

    @Test fun openingAnotherChapterAlsoDefersOlderBackgroundReads() {
        val first = open("one.cbz")
        files.read(first)
        now = 5_000
        assertSame(first, files.start())
        files.advance(first, 25)
        val second = open("two.cbz")
        assertFalse("a newly opened chapter has priority before its first bytes arrive", files.canWarm(first))
        now += 5_000
        assertTrue("an unread handle cannot stall other chapters forever", files.canWarm(first))
        files.read(second)
        files.read(first)
        assertFalse(files.canWarm(first))
        files.finish()
        assertNull(files.start())
        files.close(second)
        assertSame(first, files.start())
        files.finish()
        val reopened = open("two.cbz")
        files.read(reopened)
        assertEquals(5_000L, files.startDelayMillis)
    }

    @Test fun onlyFinalReadOnlyMihonArchivesAreCandidates() {
        val read = ParcelFileDescriptor.MODE_READ_ONLY
        assertTrue(isMihonChapter("app.mihon", read, "drive:series/001.CBZ", 1))
        assertFalse(isMihonChapter(null, read, "drive:series/001.cbz", 1))
        assertFalse(isMihonChapter("com.xjs.ehviewer", read, "drive:series/001.cbz", 1))
        assertFalse(isMihonChapter("app.mihon", read, "drive:series/001.cbz_tmp", 1))
        assertFalse(isMihonChapter("app.mihon", read, "drive:series/001.jpg", 1))
        assertFalse(isMihonChapter("app.mihon", read, "drive:series/001.cbz", 0))
        assertFalse(isMihonChapter("app.mihon", ParcelFileDescriptor.MODE_READ_WRITE, "drive:series/001.cbz", 1))
    }

    @Test fun opensDoNotReadAndOnlyTheLastReleaseCancelsDuplicateHandles() {
        val chapter = open("one.cbz")
        val duplicate = open("one.cbz")
        assertSame(chapter, duplicate)
        assertNull(files.next)
        files.read(chapter)
        files.advance(chapter, 25)
        files.close(chapter)
        assertSame(duplicate, files.next)
        assertEquals(25L, duplicate.offset)
        files.close(duplicate)
        files.read(duplicate)
        assertNull(files.next)
        val reopened = open("one.cbz")
        files.read(reopened)
        assertSame(reopened, files.next)
    }

    @Test fun foregroundReadingSelectsAChapterAndOtherOpenChaptersResume() {
        val first = open("one.cbz")
        val second = open("two.cbz")
        files.read(first)
        files.advance(first, 35)
        files.read(second)
        assertSame(second, files.next)
        files.read(first)
        assertSame(first, files.next)
        assertEquals(35L, first.offset)
        files.advance(first, 100)
        files.read(first)
        assertSame(second, files.next)
        files.advance(second, -1)
        files.read(second)
        assertNull(files.next)
    }

    @Test fun mutationsAndRebindingSuppressOldDescriptorsUntilReopened() {
        val stale = open("series/one.cbz")
        val other = open("series2/two.cbz")
        files.read(other)
        files.read(stale)
        files.beginMutation("bound:series")
        files.endMutation("bound:series")
        files.read(stale)
        assertSame(other, files.next)
        val replaced = open("series/one.cbz")
        files.read(replaced)
        files.close(stale)
        assertSame(replaced, files.next)
        files.clear()
        files.read(other)
        files.read(replaced)
        assertNull(files.next)
    }

    @Test fun mutationWaitsForTheNativeCloseEvenAfterMihonReleasesItsLastDescriptor() {
        val reader = open("series/one.cbz")
        files.read(reader)
        now += 5_000
        assertSame(reader, files.start())
        files.close(reader)

        assertNull(files.beginMutation("bound:series2"))
        files.endMutation("bound:series2")
        val release = requireNotNull(files.beginMutation("bound:series"))
        assertSame(release, files.beginMutation("bound:series"))
        assertFalse(release.await(0, TimeUnit.MILLISECONDS))
        files.finish()
        assertTrue(release.await(0, TimeUnit.MILLISECONDS))

        files.endMutation("bound:series")
        val duringMutation = open("series/one.cbz")
        files.read(duringMutation)
        assertNull(files.start())
        files.endMutation("bound:series")
        files.read(duringMutation)
        assertNull(files.start())
        val reopened = open("series/one.cbz")
        files.read(reopened)
        now += 5_000
        assertSame(reopened, files.start())
        files.finish()
    }
}
