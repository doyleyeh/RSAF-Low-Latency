/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.chiller3.rsaf.rclone.ImagePage
import com.chiller3.rsaf.rclone.ImageSequence
import com.chiller3.rsaf.rclone.PerformanceField
import com.chiller3.rsaf.rclone.PerformanceOptions
import com.chiller3.rsaf.rclone.PerformanceProfile
import com.chiller3.rsaf.rclone.RcloneRpc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PerformanceOptionsTest {
    @Test fun profilesRoundTripAcrossProcessRestart() {
        for (profile in PerformanceProfile.entries) {
            val state = PerformanceOptions(profile, paused = true)
            assertEquals(state, PerformanceOptions.fromJson(state.toJson()))
        }
        assertEquals(2048, PerformanceOptions().value(PerformanceField.CAPACITY))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectCacheSizeBelowMinimum() {
        val options = PerformanceOptions().toJson().put("cacheMaxBytes", 255L * 1024 * 1024)
        PerformanceOptions.fromJson(options)
    }

    @Test fun prefetchRemainsDisabledUntilExplicitlyEnabled() {
        for (profile in PerformanceProfile.entries) {
            val defaults = PerformanceOptions(profile)
            assertEquals(0, defaults.prefetchWindow)
            val legacy = defaults.toJson().also { it.remove("prefetchEnabled") }
            assertEquals(0, PerformanceOptions.fromJson(legacy).prefetchWindow)
            val enabled = defaults.copy(prefetchEnabled = true)
            assertEquals(profile.defaults().last(), PerformanceOptions.fromJson(enabled.toJson()).prefetchWindow)
        }
    }

    @Test fun predictorRequiresThreeNumberedPagesAndStopsAtGap() {
        val names = listOf("001.jpg", "002.jpg", "003.jpg", "004.jpg", "006.jpg", "cover.jpg")
        val pages = names.associateWith { ImagePage(it, "drive:album/$it", 100) }
        val sequence = ImageSequence()
        assertTrue(sequence.next("001.jpg", pages, 5).isEmpty())
        assertTrue(sequence.next("002.jpg", pages, 5).isEmpty())
        assertEquals(listOf("004.jpg"), sequence.next("003.jpg", pages, 5).map { it.name })
        assertTrue(sequence.next("cover.jpg", pages, 5).isEmpty())
        assertTrue(sequence.next("003.jpg", pages, 5).isEmpty())
    }

    @Test fun stockWritesRequireAnExplicitDrivePrefetchOptInAndFullReadCache() {
        val managed = RcloneRpc.RemoteConfig(mapOf("type" to "drive"))
        val stock = managed.copy(performanceDisabled = true)
        val optedIn = RcloneRpc.RemoteConfig(mapOf(
            "type" to "drive",
            "rsaf:performance_disabled" to "TRUE",
            "rsaf:prefetch_with_stock_writes" to "true",
        ))
        assertTrue(managed.allowsImagePrefetch)
        assertFalse(stock.allowsImagePrefetch)
        assertTrue(optedIn.allowsImagePrefetch)
        assertFalse(optedIn.copy(type = "alias").allowsImagePrefetch)
        assertTrue(optedIn.copy(vfsOptions = mapOf("vfs_cache_mode" to "FULL")).allowsImagePrefetch)
        for (mode in listOf("off", "minimal", "writes")) {
            val overridden = optedIn.copy(vfsOptions = mapOf("vfs_cache_mode" to mode))
            assertFalse(overridden.allowsFullReadCache)
            assertFalse(overridden.allowsImagePrefetch)
        }
    }

    @Test fun randomOrUnlistedReadsNeverWarmOtherPages() {
        val names = listOf("1.png", "2.png", "3.png", "4.png", "5.png", "6.png")
        val pages = names.associateWith { ImagePage(it, "drive:gallery/$it", 200) }
        val sequence = ImageSequence()
        for (name in listOf("4.png", "1.png", "5.png", "2.png")) {
            assertTrue(sequence.next(name, pages, 5).isEmpty())
        }
        sequence.next("0.png", pages, 5)
        sequence.next("1.png", pages, 5)
        sequence.next("2.png", pages, 5)
        assertTrue(sequence.next("3.png", pages, 0).isEmpty())
    }
}
