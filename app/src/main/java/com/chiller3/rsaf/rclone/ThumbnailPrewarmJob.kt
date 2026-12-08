/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf.rclone

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.CancellationSignal
import android.os.OperationCanceledException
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

class ThumbnailPrewarmJob : JobService() {
    companion object {
        private const val MANUAL = 17294
        private const val PERIODIC = 17295
        internal const val CONTINUATION_A = 17297
        internal const val CONTINUATION_B = 17299
        private const val EXTRA_UNMETERED = "unmetered"
        private const val CONTINUATION_DELAY_MS = 10_000L

        private val scanLock = Mutex()
        private val current = MutableStateFlow(ThumbnailPrewarmStatus())
        internal val status = current.asStateFlow()
        @Volatile private var runningUnmetered: Boolean? = null

        internal fun nextContinuationJobId(currentJobId: Int): Int =
            if (currentJobId == CONTINUATION_A) CONTINUATION_B else CONTINUATION_A

        internal fun pending(context: Context): Boolean {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            return scheduler.getPendingJob(MANUAL) != null ||
                scheduler.getPendingJob(CONTINUATION_A) != null ||
                scheduler.getPendingJob(CONTINUATION_B) != null
        }

        private fun activeUnmeteredMode(context: Context): Boolean? {
            val runningMode = runningUnmetered
            if (runningMode == false) return false
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (scheduler.getPendingJob(MANUAL) != null) return false
            val contA = scheduler.getPendingJob(CONTINUATION_A)
            val contB = scheduler.getPendingJob(CONTINUATION_B)
            var foundAutomatic = runningMode == true
            for (job in listOfNotNull(contA, contB)) {
                if (!job.extras.getBoolean(EXTRA_UNMETERED, false)) {
                    return false
                }
                foundAutomatic = true
            }
            return if (foundAutomatic) true else null
        }

        private fun ensurePeriodicScheduled(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            val component = ComponentName(context, ThumbnailPrewarmJob::class.java)
            val existingPeriodic = scheduler.getPendingJob(PERIODIC)
            if (existingPeriodic == null || !existingPeriodic.isRequireBatteryNotLow) {
                val periodic = JobInfo.Builder(PERIODIC, component)
                    .setPeriodic(TimeUnit.DAYS.toMillis(1))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                    .setRequiresBatteryNotLow(true)
                    .setPersisted(true)
                    .build()
                if (scheduler.schedule(periodic) != JobScheduler.RESULT_SUCCESS)
                    throw IOException("Cannot schedule automatic media thumbnail pre-warming")
            }
        }

        internal fun resetStatus() {
            if (!current.value.running) {
                current.value = ThumbnailPrewarmStatus()
            }
        }

        internal fun enqueue(context: Context) {
            ensurePeriodicScheduled(context)
            val scheduler = context.getSystemService(JobScheduler::class.java)
            val component = ComponentName(context, ThumbnailPrewarmJob::class.java)
            scheduler.cancel(CONTINUATION_A)
            scheduler.cancel(CONTINUATION_B)
            val manual = JobInfo.Builder(MANUAL, component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setBackoffCriteria(TimeUnit.MINUTES.toMillis(1), JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .setPersisted(true)
                .build()
            if (scheduler.schedule(manual) != JobScheduler.RESULT_SUCCESS)
                throw IOException("Cannot schedule media thumbnail pre-warming")
        }

        internal fun enqueueContinuation(context: Context, unmetered: Boolean, currentJobId: Int = MANUAL): Int {
            val nextJobId = nextContinuationJobId(currentJobId)
            val scheduler = context.getSystemService(JobScheduler::class.java)
            val component = ComponentName(context, ThumbnailPrewarmJob::class.java)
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
                throw IOException("Cannot schedule media thumbnail pre-warming continuation")
            return nextJobId
        }

        internal fun cancel(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            scheduler.cancel(MANUAL)
            scheduler.cancel(PERIODIC)
            scheduler.cancel(CONTINUATION_A)
            scheduler.cancel(CONTINUATION_B)
            ThumbnailPrewarmStore.clearProgress(context)
            current.value = ThumbnailPrewarmStatus()
        }

        internal fun removeRoot(context: Context, id: String) {
            val mode = activeUnmeteredMode(context)
            ThumbnailPrewarmStore.removeRoot(context, id)
            if (ThumbnailPrewarmStore.selectedRoots(context).isEmpty()) {
                cancel(context)
            } else {
                resetStatus()
                when (mode) {
                    false -> enqueue(context)
                    true -> {
                        ensurePeriodicScheduled(context)
                        val scheduler = context.getSystemService(JobScheduler::class.java)
                        val currentContId = when {
                            scheduler.getPendingJob(CONTINUATION_A) != null -> CONTINUATION_A
                            scheduler.getPendingJob(CONTINUATION_B) != null -> CONTINUATION_B
                            else -> PERIODIC
                        }
                        scheduler.cancel(MANUAL)
                        scheduler.cancel(CONTINUATION_A)
                        scheduler.cancel(CONTINUATION_B)
                        enqueueContinuation(context, unmetered = true, currentJobId = currentContId)
                    }
                    null -> Unit
                }
            }
        }
    }

    private data class ActiveWork(val job: Job, val signal: CancellationSignal)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val work = mutableMapOf<Int, ActiveWork>()

    override fun onStartJob(params: JobParameters): Boolean {
        val jobStartedAt = SystemClock.elapsedRealtime()
        val unmetered = when (params.jobId) {
            PERIODIC -> true
            CONTINUATION_A, CONTINUATION_B -> params.extras.getBoolean(EXTRA_UNMETERED, false)
            else -> false
        }
        val signal = CancellationSignal()
        val job = scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                scanLock.withLock {
                    val state = currentCoroutineContext()
                    state.ensureActive()
                    if (signal.isCanceled) throw CancellationException("Pre-warm job stopped")
                    val remainingBudget = (DEFAULT_SYNC_BATCH_BUDGET_MS - (SystemClock.elapsedRealtime() - jobStartedAt))
                        .coerceAtLeast(0L)
                    if (remainingBudget == 0L) return@withLock SyncBatchOutcome.CONTINUE
                    current.value = ThumbnailPrewarmStatus(running = true)
                    runningUnmetered = unmetered
                    try {
                        val roots = ThumbnailPrewarmStore.selectedRoots(applicationContext)
                        if (roots.isEmpty()) return@withLock SyncBatchOutcome.COMPLETED
                        RemoteDocuments.retryPublication()
                        val cache = ThumbnailCache.get(applicationContext)
                        val resume = ThumbnailPrewarmStore.readCursor(applicationContext)
                        syncThumbnailLibraries(
                            cache = cache,
                            roots = roots,
                            source = DirectMediaThumbnailSource(applicationContext),
                            resume = resume,
                            checkpoint = { cursor ->
                                ThumbnailPrewarmStore.writeCursor(applicationContext, cursor)
                            },
                            report = { current.value = it },
                            check = {
                                state.ensureActive()
                                if (signal.isCanceled) throw CancellationException("Pre-warm job stopped")
                                if (ThumbnailPrewarmStore.selectedRoots(applicationContext) != roots) {
                                    throw SelectionChanged()
                                }
                                if (PerformanceController.options.paused || !PerformanceController.online) {
                                    throw ScanDeferred()
                                }
                            },
                            batchBudgetMs = remainingBudget,
                            signal = signal,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: OperationCanceledException) {
                        throw CancellationException("Pre-warm cancelled", e)
                    } catch (_: SelectionChanged) {
                        ThumbnailPrewarmStore.clearProgress(applicationContext)
                        current.value = ThumbnailPrewarmStatus()
                        SyncBatchOutcome.COMPLETED
                    } catch (_: ScanDeferred) {
                        SyncBatchOutcome.RETRY_LATER
                    } catch (_: MediaLibraryLockedException) {
                        SyncBatchOutcome.RETRY_LATER
                    } catch (_: SecurityException) {
                        SyncBatchOutcome.COMPLETED
                    } catch (_: Exception) {
                        current.value = current.value.copy(errors = current.value.errors + 1)
                        SyncBatchOutcome.RETRY_LATER
                    } finally {
                        runningUnmetered = null
                        val finished = current.value.copy(running = false)
                        current.value = finished
                        if (ThumbnailPrewarmStore.selectedRoots(applicationContext).isNotEmpty()) {
                            ThumbnailPrewarmStore.writeLastStatus(applicationContext, finished)
                        }
                    }
                }
            }
            work.remove(params.jobId)
            when (outcome) {
                SyncBatchOutcome.CONTINUE -> {
                    val hasRoots = withContext(Dispatchers.IO) {
                        ThumbnailPrewarmStore.selectedRoots(applicationContext).isNotEmpty()
                    }
                    val rescheduled = if (hasRoots) {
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
        work[params.jobId] = ActiveWork(job, signal)
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work.remove(params.jobId)?.let { active ->
            active.signal.cancel()
            active.job.cancel()
        }
        return true
    }

    override fun onDestroy() {
        for (active in work.values) {
            active.signal.cancel()
        }
        work.clear()
        scope.cancel()
        super.onDestroy()
    }

    private class ScanDeferred : Exception()
    private class SelectionChanged : Exception()
}
