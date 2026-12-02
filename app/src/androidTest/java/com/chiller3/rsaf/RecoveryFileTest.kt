/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.chiller3.rsaf.settings.RecoveryFile
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecoveryFileTest {
    private fun row(id: String, location: String) = JSONObject()
        .put("id", id).put("name", "page.zip").put("location", location)
        .put("size", 1024L).put("complete", false).put("discardable", true)

    @Test fun sameLeafNameHasDistinctLocationAndCannotConfirmTheOtherFile() {
        val first = row("first", "first-drive:folder/page.zip")
        val second = row("second", "second-drive:folder/page.zip")
        val files = RecoveryFile.list(JSONArray().put(first).put(second).toString())
        assertTrue(files.all { it.discardable && !it.complete })
        assertEquals(listOf("first-drive:folder/page.zip", "second-drive:folder/page.zip"), files.map { it.location })
        val snapshot = second.put("sha256", "a".repeat(64)).put("token", "opaque").toString()
        assertEquals("opaque", files[1].discardSnapshot(snapshot).token)
        assertTrue(runCatching { files[0].discardSnapshot(snapshot) }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun missingOrIneligibleMarkerKeepsExportOnly() {
        val legacy = row("legacy", "remote:page.zip").also { it.remove("location") }
        val sealed = row("sealed", "remote:sealed/page.zip").put("discardable", false)
        val files = RecoveryFile.list(JSONArray().put(legacy).put(sealed).toString())
        assertFalse(files.any { it.discardable })
        assertEquals(listOf("page.zip", "remote:sealed/page.zip"), files.map { it.location })
    }

    @Test fun changedSizeOrMissingHashCannotReachDiscardConfirmation() {
        val entry = row("id", "remote:page.zip")
        val file = RecoveryFile.list(JSONArray().put(entry).toString()).single()
        entry.put("token", "opaque").put("sha256", "")
        assertTrue(runCatching { file.discardSnapshot(entry.toString()) }.isFailure)
        entry.put("sha256", "a".repeat(64)).put("size", 2048L)
        assertTrue(runCatching { file.discardSnapshot(entry.toString()) }.isFailure)
    }
}
