/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf.rclone

import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.Process
import android.os.SystemClock
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Deduplicates in-flight thumbnail generation by document version and size bucket, runs at most
 * [concurrency] background-priority workers, and yields briefly to active foreground reads.
 */
internal class ThumbnailPipeline(
    concurrency: Int = 2,
    private val foregroundIdle: () -> Boolean = ImagePrefetch::foregroundIdle,
    private val maxYieldWaitMs: Long = 2_000L,
    private val nowMillis: () -> Long = SystemClock::elapsedRealtime,
) {
    companion object {
        private const val YIELD_POLL_MS = 50L
    }

    data class Key(
        val doc: String,
        val size: Long,
        val modTime: Long,
        val bucket: Int,
    )

    private class SharedTask {
        val sharedSignal = CancellationSignal()
        val future = CompletableFuture<ByteArray>()
        var waiters = 0
        var canceled = false
    }

    private val lock = Any()
    private val inFlight = mutableMapOf<Key, SharedTask>()
    private val workerIndex = AtomicInteger(0)
    private val executor: ThreadPoolExecutor

    init {
        require(concurrency > 0) { "concurrency must be positive" }
        executor = ThreadPoolExecutor(
            concurrency,
            concurrency,
            30L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(),
        ) { runnable ->
            Thread(
                {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                    runnable.run()
                },
                "ThumbnailPipeline-${workerIndex.incrementAndGet()}",
            )
        }.apply {
            allowCoreThreadTimeOut(true)
        }
    }

    fun submit(
        key: Key,
        signal: CancellationSignal?,
        generate: (CancellationSignal) -> ByteArray,
    ): ByteArray {
        signal?.throwIfCanceled()

        val task = synchronized(lock) {
            val existing = inFlight[key]
            if (existing != null && !existing.canceled) {
                existing.waiters++
                existing
            } else {
                val created = SharedTask().apply { waiters = 1 }
                inFlight[key] = created
                try {
                    executor.execute { runTask(key, created, generate) }
                } catch (t: Throwable) {
                    created.waiters--
                    created.canceled = true
                    if (inFlight[key] === created) {
                        inFlight.remove(key)
                    }
                    created.future.completeExceptionally(t)
                    throw t
                }
                created
            }
        }

        val waiterDetached = AtomicBoolean(false)
        val waiterFuture = CompletableFuture<ByteArray>()

        fun detachWaiter(canceledByCaller: Boolean) {
            if (!waiterDetached.compareAndSet(false, true)) return
            var shouldCancelShared = false
            synchronized(lock) {
                task.waiters--
                if (canceledByCaller && task.waiters == 0 && !task.future.isDone) {
                    task.canceled = true
                    if (inFlight[key] === task) {
                        inFlight.remove(key)
                    }
                    shouldCancelShared = true
                }
            }
            if (shouldCancelShared) {
                task.sharedSignal.cancel()
            }
        }

        task.future.whenComplete { value, error ->
            if (error != null) {
                val cause = if (error is CompletionException) error.cause ?: error else error
                waiterFuture.completeExceptionally(cause)
            } else {
                waiterFuture.complete(value)
            }
        }

        signal?.setOnCancelListener {
            detachWaiter(canceledByCaller = true)
            waiterFuture.completeExceptionally(OperationCanceledException())
        }

        return try {
            val result = waiterFuture.get()
            signal?.throwIfCanceled()
            result
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            detachWaiter(canceledByCaller = true)
            throw OperationCanceledException("Thumbnail generation interrupted")
        } catch (e: ExecutionException) {
            throw (e.cause ?: e)
        } finally {
            signal?.setOnCancelListener(null)
            detachWaiter(canceledByCaller = false)
        }
    }

    private fun runTask(
        key: Key,
        task: SharedTask,
        generate: (CancellationSignal) -> ByteArray,
    ) {
        var result: ByteArray? = null
        var failure: Throwable? = null
        try {
            awaitForegroundIdle(task.sharedSignal)
            val bytes = generate(task.sharedSignal)
            task.sharedSignal.throwIfCanceled()
            result = bytes
        } catch (t: Throwable) {
            failure = t
        } finally {
            synchronized(lock) {
                if (inFlight[key] === task) {
                    inFlight.remove(key)
                }
            }
            if (failure != null) {
                task.future.completeExceptionally(failure)
            } else {
                task.future.complete(result!!)
            }
        }
    }

    private fun awaitForegroundIdle(sharedSignal: CancellationSignal) {
        sharedSignal.throwIfCanceled()
        if (maxYieldWaitMs <= 0L || foregroundIdle()) return

        val yieldLock = ReentrantLock()
        val yieldCondition = yieldLock.newCondition()
        sharedSignal.setOnCancelListener {
            yieldLock.withLock { yieldCondition.signalAll() }
        }
        try {
            val start = nowMillis()
            while (!foregroundIdle()) {
                sharedSignal.throwIfCanceled()
                val remaining = maxYieldWaitMs - (nowMillis() - start)
                if (remaining <= 0L) break
                val waitMs = minOf(YIELD_POLL_MS, remaining)
                yieldLock.withLock {
                    if (!sharedSignal.isCanceled) {
                        yieldCondition.await(waitMs, TimeUnit.MILLISECONDS)
                    }
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw OperationCanceledException("Thumbnail worker interrupted")
        } finally {
            sharedSignal.setOnCancelListener(null)
        }
        sharedSignal.throwIfCanceled()
    }

    fun shutdown() {
        val toCancel = synchronized(lock) {
            val active = inFlight.values.toList()
            inFlight.clear()
            for (task in active) {
                task.canceled = true
            }
            active
        }
        for (task in toCancel) {
            task.sharedSignal.cancel()
        }
        executor.shutdown()
        if (!executor.awaitTermination(5L, TimeUnit.SECONDS)) {
            executor.shutdownNow()
        }
        for (task in toCancel) {
            task.future.completeExceptionally(OperationCanceledException("Thumbnail pipeline shut down"))
        }
    }
}
