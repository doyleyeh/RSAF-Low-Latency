/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf.rclone

import org.json.JSONObject
import java.math.BigInteger

private const val MIB = 1024L * 1024

enum class PerformanceProfile(val label: String, val defaultPrefetchPages: Int) {
    BALANCED("Balanced", 3),
    LOW_LATENCY("Low Latency", 5),
    STORAGE_SAVER("Storage Saver", 0);

    fun defaults() = when (this) {
        BALANCED -> listOf(2048, 72, 512, 1, 5, 2, 60, 120, 60)
        LOW_LATENCY -> listOf(5120, 96, 1024, 2, 5, 3, 60, 180, 60)
        STORAGE_SAVER -> listOf(512, 12, 256, 0, 5, 1, 20, 60, 60)
    }
}

enum class PerformanceField(val label: String, val key: String, val multiplier: Long, val range: IntRange) {
    CAPACITY("Cache budget (MiB)", "cacheMaxBytes", MIB, 256..20480),
    AGE("Maximum cache age (hours)", "cacheMaxAgeSeconds", 3600, 1..8760),
    FREE("Minimum available storage (MiB)", "minFreeBytes", MIB, 0..20480),
    READ_AHEAD("Read ahead per file (MiB)", "readAheadBytes", MIB, 0..64),
    WRITE_BACK("Write-back delay (seconds)", "writeBackSeconds", 1, 1..3600),
    TRANSFERS("Concurrent uploads", "transfers", 1, 1..8),
    CLEANUP("Cache cleanup interval (seconds)", "cleanupSeconds", 1, 5..3600),
    DIRECTORY("Directory cache lifetime (seconds)", "dirCacheSeconds", 1, 5..3600),
    POLL("Drive change polling interval (seconds)", "pollSeconds", 1, 0..3600)
}

data class PerformanceOptions(
    val profile: PerformanceProfile = PerformanceProfile.BALANCED,
    val values: List<Int> = profile.defaults(),
    val paused: Boolean = false,
    val prefetchEnabled: Boolean = false,
    val prefetchPages: BigInteger = profile.defaultPrefetchPages.toBigInteger(),
    val chapterPrefetchEnabled: Boolean = false,
) {
    init {
        require(prefetchPages.signum() >= 0) { "Image prefetch window must be nonnegative" }
        require(values.size == PerformanceField.entries.size)
        PerformanceField.entries.forEach { require(values[it.ordinal] in it.range) { it.label } }
        require(value(PerformanceField.POLL) <= value(PerformanceField.DIRECTORY)) {
            "Change polling must be no longer than the directory cache lifetime."
        }
    }

    fun value(field: PerformanceField): Int = values[field.ordinal]

    val prefetchWindow: BigInteger
        get() = if (prefetchEnabled) prefetchPages else BigInteger.ZERO

    fun toJson(): JSONObject = JSONObject().apply {
        put("profile", profile.name)
        put("paused", paused)
        put("prefetchEnabled", prefetchEnabled)
        put("chapterPrefetchEnabled", chapterPrefetchEnabled)
        // Android's JSON parser can round large numeric literals through a Double.
        put(PREFETCH_WINDOW_KEY, prefetchPages.toString())
        for (field in PerformanceField.entries) {
            put(field.key, value(field) * field.multiplier)
        }
    }

    // Both readers share the native VFS prefetch gate. Only the image predictor uses a page count.
    fun toEngineJson(): JSONObject = toJson().put(PREFETCH_WINDOW_KEY,
        if (chapterPrefetchEnabled || prefetchWindow.signum() > 0) 1 else 0)

    companion object {
        private const val PREFETCH_WINDOW_KEY = "prefetchWindow"

        fun fromJson(data: JSONObject): PerformanceOptions {
            val profile = PerformanceProfile.valueOf(data.getString("profile"))
            val defaults = profile.defaults()
            val values = PerformanceField.entries.map { field ->
                if (data.has(field.key)) {
                    val raw = data.getLong(field.key)
                    require(raw >= 0 && raw % field.multiplier == 0L)
                    val value = raw / field.multiplier
                    require(value in field.range.first.toLong()..field.range.last.toLong())
                    value.toInt()
                } else {
                    defaults[field.ordinal]
                }
            }
            val pages = if (data.has(PREFETCH_WINDOW_KEY)) data.get(PREFETCH_WINDOW_KEY).toString().toBigInteger()
                else profile.defaultPrefetchPages.toBigInteger()
            return PerformanceOptions(profile, values, data.optBoolean("paused"),
                data.optBoolean("prefetchEnabled", false), pages, data.optBoolean("chapterPrefetchEnabled", false))
        }
    }
}
