/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf.rclone

import java.io.Closeable

/** A failed Android descriptor allocation must leave the underlying file untouched. */
internal inline fun <T : Closeable> registerProxyBeforeOpen(register: () -> T, open: () -> Unit): T {
    val descriptor = register()
    try {
        open()
        return descriptor
    } catch (e: Throwable) {
        try {
            descriptor.close()
        } catch (closeError: Throwable) {
            e.addSuppressed(closeError)
        }
        throw e
    }
}
