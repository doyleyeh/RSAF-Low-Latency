/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.chiller3.rsaf.rclone.RemoteDocuments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RemoteDocumentsTest {
    @Test
    fun upgradeKeepsReaderIdsAndRenewedConsentKeepsTheBinding() {
        val config = mapOf("Drive" to mapOf("type" to "drive", "rsaf_android_account" to "first",
            "root_folder_id" to "library"))
        val migration = RemoteDocuments.update(null, config)
        assertEquals("Drive", migration.getValue("Drive").id)
        val preferences = config.getValue("Drive") + ("rsaf:thumbnails" to "false")
        assertEquals(migration, RemoteDocuments.update(migration, mapOf("Drive" to preferences)))
        for ((key, value) in listOf("rsaf_android_account" to "second", "root_folder_id" to "other")) {
            val changed = RemoteDocuments.update(migration, mapOf("Drive" to (preferences + (key to value))))
            assertNotEquals("Drive", changed.getValue("Drive").id)
        }
    }

    @Test
    fun replacementInvalidatesNestedWrappersButKeepsUnrelatedConnections() {
        val base = mapOf(
            "library" to mapOf("type" to "drive", "root_folder_id" to "first"),
            "wrapped" to mapOf("type" to "crypt", "remote" to "library:books"),
            "combined" to mapOf("type" to "combine", "upstreams" to "part=wrapped,filename_encoding=off:"),
            "unrelated" to mapOf("type" to "drive", "root_folder_id" to "different"),
        )
        val original = RemoteDocuments.update(emptyMap(), base)
        val replacement = base + ("library" to (base.getValue("library") + ("root_folder_id" to "second")))
        val after = RemoteDocuments.update(original, replacement)
        for (name in listOf("library", "wrapped", "combined")) {
            assertNotEquals(original.getValue(name).id, after.getValue(name).id)
        }
        assertEquals(original.getValue("unrelated"), after.getValue("unrelated"))
    }
}
