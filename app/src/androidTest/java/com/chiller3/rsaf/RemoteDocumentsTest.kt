/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.chiller3.rsaf.rclone.RemoteDocuments
import com.chiller3.rsaf.rclone.ReaderBackupFolders
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import java.io.IOException
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RemoteDocumentsTest {
    @Test
    fun readerFolderPolicyBelongsToTheSelectedAccountAndRoot() {
        val saved = mapOf("local-id:Mihon" to "original-root")
        val binding = RemoteDocuments.Binding("local-id", "original-root")
        assertEquals(mapOf("local-id:Mihon" to "Books:Mihon"),
            ReaderBackupFolders.resolve(saved, mapOf("Books" to binding)))
        for (replacement in listOf(binding.copy(fingerprint = "other-root"), binding.copy(id = "new-id"))) {
            assertEquals(emptyMap<String, String>(), ReaderBackupFolders.resolve(saved, mapOf("Books" to replacement)))
        }
    }

    @Test
    fun addingAnUnrelatedRemoteDoesNotRotateLibraryGrants() {
        val library = mapOf(
            "GoogleDrive" to mapOf("type" to "drive", "description" to "Drive: note"),
            "Alias" to mapOf("type" to "alias", "remote" to "GoogleDrive:books/Drive:titles"),
        )
        val before = RemoteDocuments.update(null, library)
        val additional = library + ("Drive" to mapOf("type" to "drive"))
        val after = RemoteDocuments.update(before, additional)
        for (name in library.keys) assertEquals(before.getValue(name), after.getValue(name))
        val replaced = additional + ("GoogleDrive" to mapOf("type" to "drive", "root_folder_id" to "new"))
        assertNotEquals(after.getValue("Alias").id, RemoteDocuments.update(after, replaced).getValue("Alias").id)
    }

    @Test
    fun failedRetirementOrPersistenceKeepsOnlyPreviouslyVerifiedConnectionsAvailable() {
        val reader = RemoteDocuments.Binding("reader", "same")
        val before = mapOf("Reader" to reader, "Moved" to RemoteDocuments.Binding("old", "first"))
        val after = mapOf("Reader" to reader, "Moved" to RemoteDocuments.Binding("new", "second"),
            "Added" to RemoteDocuments.Binding("added", "third"))
        var available = before
        for (busy in listOf(true, false)) {
            assertThrows(IOException::class.java) {
                RemoteDocuments.publish(before, after, { available = it }, { retired ->
                    assertEquals(setOf("Moved"), retired)
                    if (busy) throw IOException("busy")
                }) { throw IOException("write failed") }
            }
            assertEquals(mapOf("Reader" to reader), available)
        }
        RemoteDocuments.publish(before, after, { available = it }, {}, {})
        assertEquals(after, available)
    }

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
