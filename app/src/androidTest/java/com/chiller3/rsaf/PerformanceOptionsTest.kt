/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.chiller3.rsaf.rclone.PerformanceField
import com.chiller3.rsaf.rclone.PerformanceOptions
import com.chiller3.rsaf.rclone.PerformanceProfile
import com.chiller3.rsaf.rclone.RcloneRpc
import java.math.BigInteger
import org.json.JSONObject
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
            assertEquals(BigInteger.ZERO, defaults.prefetchWindow)
            val legacy = defaults.toJson().also { it.remove("prefetchEnabled") }
            assertEquals(BigInteger.ZERO, PerformanceOptions.fromJson(legacy).prefetchWindow)
            val enabled = defaults.copy(prefetchEnabled = true)
            assertEquals(profile.defaultPrefetchPages.toBigInteger(), PerformanceOptions.fromJson(enabled.toJson()).prefetchWindow)
        }
    }

    @Test fun customWindowPersistsExactlyAndLegacyNumbersStillLoad() {
        val legacy = PerformanceOptions(prefetchEnabled = true).toJson().put("prefetchWindow", 5)
        assertEquals(5.toBigInteger(), PerformanceOptions.fromJson(legacy).prefetchWindow)
        for (pages in listOf("0", "17", "200", "123456789012345678901234567890")) {
            val enabled = PerformanceOptions(prefetchEnabled = true, prefetchPages = pages.toBigInteger())
            assertEquals(enabled, PerformanceOptions.fromJson(JSONObject(enabled.toJson().toString())))
            assertEquals(enabled.prefetchWindow.signum(), enabled.toEngineJson().getInt("prefetchWindow"))
            val disabled = enabled.copy(prefetchEnabled = false)
            assertEquals(BigInteger.ZERO, disabled.prefetchWindow)
            assertEquals(enabled.prefetchPages, PerformanceOptions.fromJson(disabled.toJson()).prefetchPages)
            assertEquals(0, disabled.toEngineJson().getInt("prefetchWindow"))
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectNegativePrefetchPages() {
        PerformanceOptions.fromJson(PerformanceOptions().toJson().put("prefetchWindow", "-1"))
    }

    @Test fun chapterPrefetchIsIndependentOfImageWindowAcrossRestarts() {
        val imagesOff = PerformanceOptions(prefetchPages = BigInteger.ZERO)
        val previousVersion = imagesOff.toJson().also { it.remove("chapterPrefetchEnabled") }
        assertFalse(PerformanceOptions.fromJson(previousVersion).chapterPrefetchEnabled)
        val chaptersOn = imagesOff.copy(chapterPrefetchEnabled = true)
        assertEquals(chaptersOn, PerformanceOptions.fromJson(JSONObject(chaptersOn.toJson().toString())))
        assertEquals(BigInteger.ZERO, chaptersOn.prefetchWindow)
        assertEquals(1, chaptersOn.toEngineJson().getInt("prefetchWindow"))
        assertEquals(0, imagesOff.toEngineJson().getInt("prefetchWindow"))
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

}
