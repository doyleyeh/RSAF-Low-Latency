/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf.rclone

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Let Android run recovery when background foreground-service starts are restricted. */
class UploadRecoveryJob : JobService() {
    companion object {
        private const val JOB_ID = 17291

        @Synchronized fun enqueue(context: Context) {
            if (PerformanceController.options.paused) return
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (scheduler.getPendingJob(JOB_ID) != null) return
            val job = JobInfo.Builder(JOB_ID, ComponentName(context, UploadRecoveryJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build()
            if (scheduler.schedule(job) != JobScheduler.RESULT_SUCCESS) {
                Log.w("UploadRecovery", "Android deferred upload recovery scheduling")
            }
        }
    }

    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        if (PerformanceController.options.paused) return false
        work = CoroutineScope(Dispatchers.Main.immediate).launch {
            val retry = withContext(Dispatchers.IO) {
                try {
                    VfsCache.initDirtyRemotes()
                    val deadline = SystemClock.elapsedRealtime() + 120_000
                    while (!PerformanceController.options.paused) {
                        if (!VfsCache.hasOngoingUploads(null)) {
                            // Ask Android for backoff if the remote could not be opened (e.g. offline).
                            return@withContext VfsCache.hasRecoverableRemotes()
                        }
                        if (!PerformanceController.online || SystemClock.elapsedRealtime() >= deadline) {
                            return@withContext VfsCache.hasRecoverableRemotes() ||
                                    VfsCache.syncUploadProgress(null).uploading > 0
                        }
                        delay(3_000)
                    }
                    false
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    Log.w("UploadRecovery", "Unable to finish recovery scan")
                    true
                }
            }
            jobFinished(params, retry)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        return !PerformanceController.options.paused
    }

    override fun onDestroy() {
        work?.cancel()
        super.onDestroy()
    }
}
