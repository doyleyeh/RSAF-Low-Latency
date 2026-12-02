/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chiller3.rsaf.binding.rcbridge.RbError
import com.chiller3.rsaf.binding.rcbridge.Rcbridge
import com.chiller3.rsaf.rclone.PerformanceController
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class RecoveryDiscardTest {
    @Test
    fun discardOneInterruptedWritePreservesOtherPendingFilesAndLocalBackend() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = "discard-test-${UUID.randomUUID()}"
        val backend = File(context.cacheDir, fixture)
        // The local backend uses its absolute path below the VFS's "local" namespace.
        val relative = "local/" + backend.canonicalPath.trimStart('/')
        val data = File(context.filesDir, "rclone/vfs/$relative")
        val metadata = File(context.filesDir, "rclone/vfsMeta/$relative")
        val previousPaused = PerformanceController.options.paused
        val filename = "$fixture.bin"
        val payload = "local interrupted write".toByteArray()
        val serverBytes = "existing backend bytes".toByteArray()

        fun records(): List<JSONObject> {
            val items = JSONArray(Rcbridge.rbRecoveryList())
            return (0 until items.length()).map(items::getJSONObject)
                .filter { it.getString("location").contains(fixture) }
        }

        fun seed(directory: String, interrupted: Boolean): File {
            val source = File(data, "$directory/$filename")
            val info = File(metadata, "$directory/$filename")
            val remote = File(backend, "$directory/$filename")
            for (file in listOf(source, info, remote)) assertTrue(file.parentFile!!.mkdirs())
            source.writeBytes(payload)
            val state = JSONObject().apply {
                put("Size", payload.size)
                put("Dirty", true)
                put("WriterOpen", interrupted)
                put("Rs", JSONArray().put(JSONObject().put("Pos", 0).put("Size", payload.size)))
            }
            info.writeText(state.toString())
            remote.writeBytes(serverBytes)
            return info
        }

        try {
            PerformanceController.action("pause")
            seed("selected", true)
            val siblingMeta = seed("sibling", true).readBytes()
            val sealedMeta = seed("sealed", false).readBytes()
            val before = records()
            assertEquals(3, before.size)
            fun entry(name: String) = before.single {
                it.getString("location").endsWith("/$name/$filename")
            }
            val selected = entry("selected")
            assertTrue(selected.getBoolean("discardable"))
            assertTrue(entry("sibling").getBoolean("discardable"))
            assertFalse(entry("sealed").getBoolean("discardable"))
            val id = selected.getString("id")
            val snapshot = JSONObject(Rcbridge.rbRecoverySnapshot(id, RbError()))
            val hash = MessageDigest.getInstance("SHA-256").digest(payload)
                .joinToString("") { "%02x".format(it) }
            assertEquals(hash, snapshot.getString("sha256"))
            assertEquals(payload.size, snapshot.getInt("size"))
            val token = snapshot.getString("token")
            val discardError = RbError()
            val discarded = Rcbridge.rbRecoveryDiscard(id, token, discardError)
            assertTrue("Discard failed with errno ${discardError.code}", discarded)
            assertFalse(Rcbridge.rbRecoveryDiscard(id, token, RbError()))

            assertFalse(File(data, "selected/$filename").exists())
            assertFalse(File(metadata, "selected/$filename").exists())
            val after = records().map { it.getString("id") }.toSet()
            assertEquals(setOf(entry("sibling").getString("id"), entry("sealed").getString("id")), after)
            for ((name, bytes) in listOf("sibling" to siblingMeta, "sealed" to sealedMeta)) {
                assertArrayEquals(payload, File(data, "$name/$filename").readBytes())
                assertArrayEquals(bytes, File(metadata, "$name/$filename").readBytes())
            }
            for (name in listOf("selected", "sibling", "sealed")) {
                assertArrayEquals(serverBytes, File(backend, "$name/$filename").readBytes())
            }
        } finally {
            for (dir in listOf(data, metadata, backend)) dir.deleteRecursively()
            if (!previousPaused) PerformanceController.action("resume")
        }
    }
}
