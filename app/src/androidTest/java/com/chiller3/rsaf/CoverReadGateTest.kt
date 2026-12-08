/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.chiller3.rsaf.rclone.CoverReadGate
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CoverReadGateTest {
    private val gate = CoverReadGate()
    private val cover = "drive:library/album/.thumb"

    // The worker executes only the second operation. WAITING therefore means the gate
    // has observed the first operation and is waiting for it to release its reservation.
    private fun checkPair(
        waits: Boolean,
        first: (() -> Unit) -> Unit,
        second: () -> Unit,
    ) {
        val result = FutureTask { second() }
        val worker = Thread(result).apply { isDaemon = true }
        try {
            first {
                worker.start()
                if (waits) {
                    val start = System.nanoTime()
                    while (worker.isAlive && worker.state != Thread.State.WAITING &&
                        System.nanoTime() - start < TimeUnit.SECONDS.toNanos(3)) {
                        Thread.yield()
                    }
                    assertEquals(Thread.State.WAITING, worker.state)
                } else {
                    result.get(3, TimeUnit.SECONDS)
                }
            }
            result.get(3, TimeUnit.SECONDS)
        } finally {
            worker.interrupt()
            worker.join(3_000)
        }
    }

    @Test fun activeReadDrainsBeforeMutationOfItsFileFolderOrRemote() {
        for (source in listOf(cover, "drive:library/album", "drive:library", "drive:")) {
            checkPair(true, { block -> gate.withRead(cover, block) }) {
                gate.withMutation(source) {}
            }
        }
    }

    @Test fun activeMutationKeepsNewCoverReadOutUntilItFinishes() {
        for (source in listOf(cover, "drive:library/album", "drive:")) {
            checkPair(true, { block -> gate.withMutation(source, block) }) {
                gate.withRead(cover) {}
            }
        }
    }

    @Test fun siblingWithSharedNamePrefixAndOtherRemoteCanProceed() {
        for (source in listOf("drive:library/al", "drive:library/album/page.jpg", "drive2:")) {
            checkPair(false, { block -> gate.withRead(cover, block) }) {
                gate.withMutation(source) {}
            }
        }
        checkPair(false, { block -> gate.withMutation("drive:album:", block) }) {
            gate.withRead("drive:album:two/.thumb") {}
        }
    }

    @Test fun throwingCallbacksStillReleaseBothReservations() {
        val failure = IllegalStateException()
        assertSame(failure, runCatching { gate.withRead(cover) { throw failure } }.exceptionOrNull())
        checkPair(false, { block -> block() }) { gate.withMutation(cover) {} }
        assertSame(failure, runCatching { gate.withMutation(cover) { throw failure } }.exceptionOrNull())
        checkPair(false, { block -> block() }) { gate.withRead(cover) {} }
    }
}
