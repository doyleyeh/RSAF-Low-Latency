/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf.rclone

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class CoverSyncJob : JobService() {
    companion object {
        private const val MANUAL = 17292
        private const val PERIODIC = 17293
        private val scanLock = Mutex()
        private val current = MutableStateFlow(CoverSyncStatus())
        internal val status = current.asStateFlow()

        internal fun pending(context: Context) =
            context.getSystemService(JobScheduler::class.java).getPendingJob(MANUAL) != null

        private fun progress(context: Context) = context.getSharedPreferences("cover-scan", Context.MODE_PRIVATE)

        internal fun enqueue(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            val component = ComponentName(context, CoverSyncJob::class.java)
            if (scheduler.getPendingJob(PERIODIC) == null) {
                val periodic = JobInfo.Builder(PERIODIC, component)
                    .setPeriodic(TimeUnit.DAYS.toMillis(1))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                    .setPersisted(true)
                    .build()
                if (scheduler.schedule(periodic) != JobScheduler.RESULT_SUCCESS)
                    throw IOException("Cannot schedule automatic cover refresh")
            }
            val manual = JobInfo.Builder(MANUAL, component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setBackoffCriteria(TimeUnit.MINUTES.toMillis(1), JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .setPersisted(true)
                .build()
            if (scheduler.schedule(manual) != JobScheduler.RESULT_SUCCESS)
                throw IOException("Cannot schedule cover refresh")
        }

        internal fun cancel(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            scheduler.cancel(MANUAL)
            scheduler.cancel(PERIODIC)
            progress(context).edit().clear().apply()
            current.value = CoverSyncStatus()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val work = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        work[params.jobId] = scope.launch {
            val retry = withContext(Dispatchers.IO) {
                scanLock.withLock {
                    val state = currentCoroutineContext()
                    current.value = CoverSyncStatus(running = true)
                    try {
                        val store = OfflineCovers.get(applicationContext)
                        val root = store.root ?: return@withLock false
                        RemoteDocuments.retryPublication()
                        val prefs = progress(applicationContext)
                        if (CoverIndexAccess.repairIfNeeded(applicationContext, store, root))
                            prefs.edit().clear().apply()
                        val resume = CoverCursor(prefs.getString("listing", "").orEmpty(),
                            prefs.getInt("next", 0), prefs.getInt("errors", 0))
                        syncCoverLibrary(store, root, DriveCoverSource, resume, { cursor ->
                            prefs.edit().putString("listing", cursor.listing).putInt("next", cursor.next)
                                .putInt("errors", cursor.errors).apply()
                        }, { current.value = it }, {
                            state.ensureActive()
                            if (PerformanceController.options.paused || !PerformanceController.online)
                                throw ScanDeferred()
                        })
                    } catch (e: CancellationException) { throw e }
                    catch (_: ScanDeferred) { true }
                    catch (_: Exception) {
                        current.value = current.value.copy(errors = current.value.errors + 1)
                        true
                    } finally {
                        current.value = current.value.copy(running = false)
                    }
                }
            }
            work.remove(params.jobId)
            jobFinished(params, retry)
        }
        return true
    }

    // JobScheduler owns the retry. A stopped worker may still be returning from a native call;
    // scanLock and the selection token keep it from racing the next pass.
    override fun onStopJob(params: JobParameters): Boolean {
        work.remove(params.jobId)?.cancel()
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private class ScanDeferred : Exception()
}
