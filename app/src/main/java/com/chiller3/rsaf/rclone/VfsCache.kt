/*
 * SPDX-FileCopyrightText: 2024-2026 Andrew Gunnerson
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.rsaf.rclone

import android.util.Log
import com.chiller3.rsaf.binding.rcbridge.RbError
import com.chiller3.rsaf.binding.rcbridge.RbVfsOpt
import com.chiller3.rsaf.binding.rcbridge.RbVfsOptList
import com.chiller3.rsaf.binding.rcbridge.Rcbridge
import com.chiller3.rsaf.extension.toException
import org.json.JSONArray
import kotlin.concurrent.read

object VfsCache {
    data class SyncProgress(val uploading: Int)

    data class AsyncProgress(val uploading: Int, val pending: Int) {
        val total = uploading + pending
    }

    private val TAG = VfsCache::class.java.simpleName

    private val syncUploads = mutableMapOf<String, Int>()

    private fun normalizeRemote(s: String): String {
        return RcloneProvider.splitRemote(s).first.trimEnd(':')
    }

    fun syncUploadIncrement(remote: String) {
        synchronized(syncUploads) {
            syncUploads[remote] = syncUploads.getOrDefault(remote, 0) + 1
        }
    }

    fun syncUploadDecrement(remote: String) {
        synchronized(syncUploads) {
            val count = syncUploads[remote]!! - 1
            if (count == 0) {
                syncUploads.remove(remote)
            } else {
                syncUploads[remote] = count
            }
        }
    }

    fun syncUploadProgress(remote: String?): SyncProgress {
        synchronized(syncUploads) {
            var uploading = 0

            if (remote == null) {
                for (value in syncUploads.values) {
                    uploading += value
                }
            } else {
                uploading += syncUploads[remote] ?: 0
            }

            return SyncProgress(uploading)
        }
    }

    fun asyncUploadProgress(remote: String?): AsyncProgress {
        var uploading = 0
        var pending = 0

        val vfses = RcloneRpc.vfses.asSequence().filter {
            remote == null || remote == normalizeRemote(it)
        }
        for (vfs in vfses) {
            val vfsQueueStats = try {
                RcloneRpc.vfsQueueStats(vfs)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to query VFS queue stats for $vfs", e)
                continue
            }

            uploading += vfsQueueStats.inProgress
            pending += vfsQueueStats.pending
        }

        return AsyncProgress(uploading, pending)
    }

    fun hasOngoingUploads(remote: String?): Boolean =
        syncUploadProgress(remote).uploading > 0 || asyncUploadProgress(remote).total > 0

    /** Get complete VFS options, falling back to default values when not overridden. */
    fun getVfsOptions(overrides: Map<String, String>): Map<String, String> {
        val overridesList = RbVfsOptList()
        for ((key, value) in overrides) {
            val opt = RbVfsOpt()
            opt.key = key
            opt.value = value

            overridesList.add(opt)
        }

        val error = RbError()
        val vfsOptionsList = Rcbridge.rbVfsGetOpts(overridesList, error)
            ?: throw error.toException("rbVfsGetOpts")

        val vfsOptions = mutableMapOf<String, String>()

        for (i in 0 until vfsOptionsList.size()) {
            val vfsOption = vfsOptionsList.get(i)

            vfsOptions[vfsOption.key] = vfsOption.value
        }

        return vfsOptions
    }

    private fun recoverableRemotes() = JSONArray(Rcbridge.rbPerformanceRecoveryRemotes())

    fun hasRecoverableRemotes(): Boolean = PerformanceController.providerLock.read {
        val entries = recoverableRemotes()
        (0 until entries.length()).any { RemoteDocuments.isAvailable(entries.getString(it)) }
    }

    fun initDirtyRemotes(includeConflicts: Boolean = false) {
        RemoteDocuments.retryPublication()
        PerformanceController.providerLock.read { initPublishedRemotes(includeConflicts) }
    }

    private fun initPublishedRemotes(includeConflicts: Boolean) {
        if (PerformanceController.options.paused) return
        val remotes = if (includeConflicts) JSONArray(Rcbridge.rbPerformanceManualRetryRemotes()) else recoverableRemotes()
        if (remotes.length() == 0) return
        val configs = RcloneRpc.remoteConfigs
        for (i in 0 until remotes.length()) {
            val remote = remotes.getString(i)
            if (!RemoteDocuments.isAvailable(remote)) continue
            val config = configs[remote] ?: continue
            try {
                if (getVfsOptions(config.vfsOptionsOrDefault)["vfs_cache_mode"] == "off") continue
                val error = RbError()
                if (!Rcbridge.rbDocVfsInit("$remote:", error)) {
                    Log.w(TAG, "Could not initialize a remote with pending uploads")
                }
            } catch (_: Exception) {
                Log.w(TAG, "Could not recover a remote with pending uploads")
            }
        }
    }
}
