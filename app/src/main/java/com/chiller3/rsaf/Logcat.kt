/*
 * SPDX-FileCopyrightText: 2023 Andrew Gunnerson
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.chiller3.rsaf

import android.content.ContentResolver
import android.content.Context
import android.net.TrafficStats
import android.net.Uri
import android.os.Build
import android.os.Process
import androidx.core.net.toFile
import com.chiller3.rsaf.binding.rcbridge.Rcbridge
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.OutputStream

object Logcat {
    const val FILENAME_DEFAULT = "rsaf-diagnostics.txt"
    const val FILENAME_CRASH = "crash.log"
    const val MIMETYPE = "text/plain"
    private lateinit var app: Context

    fun init(context: Context) { app = context.applicationContext }

    // Only fixed event classes and aggregate counts cross the export boundary.
    internal fun counts(lines: Sequence<String>): Map<String, Int> {
        val sources = setOf("GoLog", "RcloneProvider", "KeepAliveService", "RcloneConfig", "AndroidRuntime")
        val prefix = Regex("^([WEF])/([A-Za-z0-9_]+)\\s*\\(")
        val counts = sortedMapOf<String, Int>()
        for (line in lines) {
            val match = prefix.find(line) ?: continue
            val (level, source) = match.destructured
            if (source !in sources) continue
            val key = "$source.$level"
            counts[key] = counts.getOrDefault(key, 0) + 1
        }
        return counts
    }

    private fun write(output: OutputStream, includePerformance: Boolean = false) {
        output.bufferedWriter().use { out ->
            out.appendLine("RSAF Low-Latency diagnostic summary")
            out.appendLine("version=" + BuildConfig.VERSION_NAME)
            out.appendLine("android_api=" + Build.VERSION.SDK_INT)
            out.appendLine("available_bytes=" + app.filesDir.usableSpace)
            val uid = Process.myUid()
            val received = TrafficStats.getUidRxBytes(uid)
            val sent = TrafficStats.getUidTxBytes(uid)
            if (received >= 0) out.appendLine("uid_received_bytes_since_boot=$received")
            if (sent >= 0) out.appendLine("uid_sent_bytes_since_boot=$sent")
            // Skip engine calls in the crash handler. Export only explicitly named numeric fields.
            if (includePerformance) {
                val perf = runCatching { JSONObject(Rcbridge.rbPerformanceStatus()) }.getOrNull()
                if (perf != null) {
                    out.appendLine("process_start_elapsed_ms=" + Process.getStartElapsedRealtime())
                    for (key in listOf("foregroundReadBytes", "foregroundCachedBytes", "cacheBytes",
                            "pendingCount", "pendingBytes", "uploading", "completed", "failed")) {
                        val value = perf.optLong(key, -1)
                        if (value >= 0) out.appendLine("$key=$value")
                    }
                }
            }
            val process = try {
                ProcessBuilder("logcat", "-d", "-t", "500", "--pid=" + Process.myPid(), "-v", "brief", "*:W")
                    .redirectErrorStream(true).start()
            } catch (_: IOException) { null }
            if (process != null) {
                try {
                    process.inputStream.bufferedReader().useLines { lines ->
                        counts(lines).forEach { (key, count) -> out.appendLine("$key=$count") }
                    }
                } finally {
                    process.destroy()
                }
            }
        }
    }

    fun dump(file: File) = write(file.outputStream())
    fun dump(uri: Uri) {
        val stream = if (uri.scheme == ContentResolver.SCHEME_FILE) uri.toFile().outputStream()
            else app.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("Cannot open diagnostic destination")
        write(stream, includePerformance = true)
    }
}
