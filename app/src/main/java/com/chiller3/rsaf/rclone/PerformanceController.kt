/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf.rclone

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import com.chiller3.rsaf.binding.rcbridge.RbError
import com.chiller3.rsaf.binding.rcbridge.Rcbridge
import com.chiller3.rsaf.extension.toException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.write

object PerformanceController {
    private const val KEY = "profile"
    internal val providerLock = ReentrantReadWriteLock(true)
    private lateinit var context: Context
    private lateinit var connectivity: ConnectivityManager
    private val prefs get() = context.getSharedPreferences("performance", Context.MODE_PRIVATE)

    @Volatile var options = PerformanceOptions()
        private set
    @Volatile var online = false
        private set
    @Volatile private var metered = true
    @Volatile private var changedAt = 0L

    private val prefetchDelayMillis: Long?
        get() = if (online && !metered && !options.paused) {
            (5_000L - (SystemClock.elapsedRealtime() - changedAt)).coerceAtLeast(0)
        } else null

    val mayPrefetch: Boolean
        get() = options.prefetchWindow.signum() > 0 && prefetchDelayMillis == 0L

    internal val chapterPrefetchDelayMillis: Long?
        get() = if (options.chapterPrefetchEnabled) prefetchDelayMillis else null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (network == connectivity.activeNetwork) updateNetwork(caps)
        }
        override fun onLost(network: Network) {
            updateNetwork(connectivity.getNetworkCapabilities(connectivity.activeNetwork))
        }
    }

    @Synchronized private fun updateNetwork(caps: NetworkCapabilities?) {
        val nextOnline = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        val nextMetered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true
        val changed = online != nextOnline || metered != nextMetered
        if (changed) changedAt = SystemClock.elapsedRealtime()
        online = nextOnline
        metered = nextMetered
        Rcbridge.rbPerformanceNetwork(online, metered)
        if (changed) ChapterPrefetch.wake(context)
    }

    fun init(applicationContext: Context) {
        context = applicationContext.applicationContext
        val stored = prefs.getString(KEY, null)
        if (stored != null) {
            try {
                options = PerformanceOptions.fromJson(JSONObject(stored))
            } catch (_: Exception) {
                // A corrupt preference must not resume uploads that the user may have paused.
                options = PerformanceOptions(paused = true)
                Log.w("Performance", "Invalid saved profile; using Balanced with transfers paused")
            }
        }
        configure(options)
        connectivity = context.getSystemService(ConnectivityManager::class.java)
        updateNetwork(connectivity.getNetworkCapabilities(connectivity.activeNetwork))
        connectivity.registerDefaultNetworkCallback(callback)
    }

    fun shutdown() {
        connectivity.unregisterNetworkCallback(callback)
        ChapterPrefetch.reset()
    }

    private fun configure(value: PerformanceOptions) {
        val error = RbError()
        val engine = value.toEngineJson()
        if (!Rcbridge.rbPerformanceConfigure(engine.toString(), error)) {
            throw error.toException("rbPerformanceConfigure")
        }
    }

    private fun persist(value: PerformanceOptions) {
        if (!prefs.edit().putString(KEY, value.toJson().toString()).commit()) {
            throw IOException("Could not save performance settings")
        }
        options = value
    }

    @Synchronized fun apply(value: PerformanceOptions) {
        val previous = options
        val next = value.copy(paused = previous.paused)
        configure(next)
        try {
            persist(next)
        } catch (error: IOException) {
            configure(previous)
            throw error
        }
        if (previous.prefetchWindow != next.prefetchWindow) ImagePrefetch.reset()
        if (previous.chapterPrefetchEnabled != next.chapterPrefetchEnabled) ChapterPrefetch.wake(context)
    }

    @Synchronized fun action(name: String) {
        val previous = options
        val transition = when (name) {
            "pause" -> previous.copy(paused = true)
            "resume" -> previous.copy(paused = false)
            else -> null
        }
        if (transition != null) persist(transition)
        val error = RbError()
        if (name == "retry") VfsCache.initDirtyRemotes(includeConflicts = true)
        if (!Rcbridge.rbPerformanceAction(name, error)) {
            if (transition != null) persist(previous)
            throw error.toException("rbPerformanceAction")
        }
        if (name == "clearSafe") ThumbnailCache.existing(context)?.clear()
        if (transition != null) ChapterPrefetch.wake(context)
        if (name == "resume" || name == "retry") UploadRecoveryJob.enqueue(context)
    }

    fun <T> ifConfigurationIdle(action: () -> T): T = providerLock.write {
        if (Rcbridge.rbPerformanceBusy()) throw IOException(
            "This operation must wait for open files and recoverable uploads to finish."
        )
        action()
    }
}
