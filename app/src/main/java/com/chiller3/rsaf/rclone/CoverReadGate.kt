/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf.rclone

/** Only the remote separator can precede a child name without a slash (e.g. "drive:book"). */
internal fun documentChildPrefix(id: String): String =
    if (id.endsWith(':') && id.indexOf(':') == id.lastIndex) id else "$id/"

/** Coordinates private cover readback with mutations of the same public document or an ancestor. */
internal class CoverReadGate {
    private val monitor = Object()
    private val reads = mutableListOf<String>()
    private val mutations = mutableListOf<String>()

    private fun covers(source: String, cover: String) =
        source == cover || cover.startsWith(documentChildPrefix(source))

    fun <T> withRead(coverId: String, block: () -> T): T {
        synchronized(monitor) {
            while (mutations.any { covers(it, coverId) }) monitor.wait()
            reads.add(coverId)
        }
        try {
            return block()
        } finally {
            synchronized(monitor) {
                reads.remove(coverId)
                monitor.notifyAll()
            }
        }
    }

    fun <T> withMutation(sourceId: String, block: () -> T): T {
        // Reserve before draining existing reads so a newly queued capture cannot slip through.
        synchronized(monitor) { mutations.add(sourceId) }
        try {
            synchronized(monitor) {
                while (reads.any { covers(sourceId, it) }) monitor.wait()
            }
            return block()
        } finally {
            synchronized(monitor) {
                mutations.remove(sourceId)
                monitor.notifyAll()
            }
        }
    }
}
