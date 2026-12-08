/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf.rclone

import android.content.Context
import android.util.Log
import java.io.IOException

/** A failed index invalidation must neither fail a Drive mutation nor leave old covers readable. */
internal object CoverIndexAccess {
    private var needsRebuild: Boolean? = null
    private var writesWithoutIndex = 0

    private fun health(context: Context) = context.getSharedPreferences("cover-index-health", Context.MODE_PRIVATE)

    private fun needsRebuild(context: Context): Boolean = needsRebuild ?:
        health(context).getBoolean("rebuild", false).also { needsRebuild = it }

    private fun quarantine(context: Context, cause: Exception) {
        if (needsRebuild == true) return
        needsRebuild = true
        Log.w("CoverIndexAccess", "Using source files after a cover index failure (${cause.javaClass.simpleName})")
        try {
            if (!health(context).edit().putBoolean("rebuild", true).commit())
                Log.w("CoverIndexAccess", "Could not persist the cover rebuild request")
        } catch (_: RuntimeException) {
            Log.w("CoverIndexAccess", "Cover rebuild request is only available in memory")
        }
    }

    @Synchronized fun <T> withSelected(context: Context, block: (OfflineCovers) -> T): T? = try {
        if (needsRebuild(context)) null else OfflineCovers.selected(context)?.let(block)
    } catch (e: Exception) {
        quarantine(context, e)
        null
    }

    @Synchronized fun beginWrite(context: Context, publicId: String): CoverWrite {
        val lease = withSelected(context) { it.beginWrite(publicId) }
        if (lease == null) writesWithoutIndex++
        var closed = false
        return CoverWrite { result ->
            synchronized(this) {
                if (closed) return@synchronized null
                closed = true
                if (lease == null) {
                    writesWithoutIndex--
                    null
                } else {
                    try {
                        lease.finish(if (needsRebuild(context)) CoverWriteResult.FAILED else result)
                    } catch (e: Exception) {
                        quarantine(context, e)
                        null
                    }
                }
            }
        }
    }

    /** Drop all possibly stale rows before resuming hits. The scanner must start at the first album. */
    @Synchronized fun repairIfNeeded(context: Context, store: OfflineCovers, root: String): Boolean {
        if (writesWithoutIndex != 0) throw IOException("Waiting for an open gallery cover")
        if (!needsRebuild(context)) return false
        store.invalidate(root)
        if (!health(context).edit().remove("rebuild").commit()) throw IOException("Cannot clear cover rebuild request")
        needsRebuild = false
        return true
    }
}
