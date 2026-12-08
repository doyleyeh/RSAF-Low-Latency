/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf.rclone

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.PersistableBundle
import android.os.SystemClock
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
        internal const val CONTINUATION_A = 17296
        internal const val CONTINUATION_B = 17298
        private const val EXTRA_UNMETERED = "unmetered"
        private const val CONTINUATION_DELAY_MS = 10_000L
        private val scanLock = Mutex()
        private val current = MutableStateFlow(CoverSyncStatus())
        internal val status = current.asStateFlow()

        internal fun nextContinuationJobId(currentJobId: Int): Int =
            if (currentJobId == CONTINUATION_A) CONTINUATION_B else CONTINUATION_A

        internal fun pending(context: Context): Boolean {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            return scheduler.getPendingJob(MANUAL) != null ||
                scheduler.getPendingJob(CONTINUATION_A) != null ||
                scheduler.getPendingJob(CONTINUATION_B) != null
        }

        private fun progress(context: Context) = context.getSharedPreferences("cover-scan", Context.MODE_PRIVATE)

        internal fun enqueue(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            val component = ComponentName(context, CoverSyncJob::class.java)
            val existingPeriodic = scheduler.getPendingJob(PERIODIC)
            if (existingPeriodic == null || !existingPeriodic.isRequireBatteryNotLow) {
                val periodic = JobInfo.Builder(PERIODIC, component)
                    .setPeriodic(TimeUnit.DAYS.toMillis(1))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                    .setRequiresBatteryNotLow(true)
                    .setPersisted(true)
                    .build()
                if (scheduler.schedule(periodic) != JobScheduler.RESULT_SUCCESS)
                    throw IOException("Cannot schedule automatic cover refresh")
            }
            scheduler.cancel(CONTINUATION_A)
            scheduler.cancel(CONTINUATION_B)
            val manual = JobInfo.Builder(MANUAL, component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setBackoffCriteria(TimeUnit.MINUTES.toMillis(1), JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .setPersisted(true)
                .build()
            if (scheduler.schedule(manual) != JobScheduler.RESULT_SUCCESS)
                throw IOException("Cannot schedule cover refresh")
        }

        internal fun enqueueContinuation(context: Context, unmetered: Boolean, currentJobId: Int = MANUAL): Int {
            val nextJobId = nextContinuationJobId(currentJobId)
            val scheduler = context.getSystemService(JobScheduler::class.java)
            val component = ComponentName(context, CoverSyncJob::class.java)
            val extras = PersistableBundle().apply {
                putBoolean(EXTRA_UNMETERED, unmetered)
            }
            val builder = JobInfo.Builder(nextJobId, component)
                .setMinimumLatency(CONTINUATION_DELAY_MS)
                .setRequiredNetworkType(if (unmetered) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY)
                .setBackoffCriteria(TimeUnit.MINUTES.toMillis(1), JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .setExtras(extras)
                .setPersisted(true)
            if (unmetered) {
                builder.setRequiresBatteryNotLow(true)
            }
            if (scheduler.schedule(builder.build()) != JobScheduler.RESULT_SUCCESS)
                throw IOException("Cannot schedule cover refresh continuation")
            return nextJobId
        }

        internal fun cancel(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            scheduler.cancel(MANUAL)
            scheduler.cancel(PERIODIC)
            scheduler.cancel(CONTINUATION_A)
            scheduler.cancel(CONTINUATION_B)
            progress(context).edit().clear().apply()
            current.value = CoverSyncStatus()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val work = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val jobStartedAt = SystemClock.elapsedRealtime()
        val unmetered = when (params.jobId) {
            PERIODIC -> true
            CONTINUATION_A, CONTINUATION_B -> params.extras.getBoolean(EXTRA_UNMETERED, false)
            else -> false
        }
        work[params.jobId] = scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                scanLock.withLock {
                    val state = currentCoroutineContext()
                    state.ensureActive()
                    val remainingBudget = (DEFAULT_SYNC_BATCH_BUDGET_MS - (SystemClock.elapsedRealtime() - jobStartedAt))
                        .coerceAtLeast(0L)
                    if (remainingBudget == 0L) return@withLock SyncBatchOutcome.CONTINUE
                    current.value = CoverSyncStatus(running = true)
                    try {
                        val store = OfflineCovers.get(applicationContext)
                        val root = store.root ?: return@withLock SyncBatchOutcome.COMPLETED
                        RemoteDocuments.retryPublication()
                        val prefs = progress(applicationContext)
                        if (CoverIndexAccess.repairIfNeeded(applicationContext, store, root))
                            prefs.edit().clear().apply()
                        val resume = CoverCursor(prefs.getString("listing", "").orEmpty(),
                            prefs.getInt("next", 0), prefs.getInt("errors", 0))
                        syncCoverLibrary(
                            store = store,
                            root = root,
                            source = DriveCoverSource,
                            resume = resume,
                            checkpoint = { cursor ->
                                prefs.edit().putString("listing", cursor.listing).putInt("next", cursor.next)
                                    .putInt("errors", cursor.errors).apply()
                            },
                            report = { current.value = it },
                            check = {
                                state.ensureActive()
                                if (PerformanceController.options.paused || !PerformanceController.online)
                                    throw ScanDeferred()
                            },
                            batchBudgetMs = remainingBudget,
                        )
                    } catch (e: CancellationException) { throw e }
                    catch (_: ScanDeferred) { SyncBatchOutcome.RETRY_LATER }
                    catch (_: Exception) {
                        current.value = current.value.copy(errors = current.value.errors + 1)
                        SyncBatchOutcome.RETRY_LATER
                    } finally {
                        current.value = current.value.copy(running = false)
                    }
                }
            }
            work.remove(params.jobId)
            when (outcome) {
                SyncBatchOutcome.CONTINUE -> {
                    val hasRoot = withContext(Dispatchers.IO) {
                        OfflineCovers.selected(applicationContext)?.root != null
                    }
                    val rescheduled = if (hasRoot) {
                        try {
                            enqueueContinuation(applicationContext, unmetered, params.jobId)
                            false
                        } catch (_: Exception) {
                            true
                        }
                    } else {
                        false
                    }
                    // Never pass needsReschedule=true on a normal batch-budget yield;
                    // continuation is chained as a separate delayed one-shot job.
                    jobFinished(params, rescheduled)
                }
                SyncBatchOutcome.RETRY_LATER -> jobFinished(params, true)
                SyncBatchOutcome.COMPLETED -> jobFinished(params, false)
            }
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
