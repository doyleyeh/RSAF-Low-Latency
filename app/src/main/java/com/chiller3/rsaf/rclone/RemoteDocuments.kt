/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf.rclone

import android.content.Context
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import com.chiller3.rsaf.binding.rcbridge.RbError
import com.chiller3.rsaf.binding.rcbridge.Rcbridge
import com.chiller3.rsaf.extension.toException
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import kotlin.concurrent.write

/**
 * Keep the names shown in Settings independent of the document IDs Android grants to other apps.
 * Only the installed app owns these IDs. Exporting or importing an rclone config cannot copy them.
 */
internal object RemoteDocuments {
    internal data class Binding(val id: String, val fingerprint: String)

    private lateinit var file: AtomicFile
    private var saved: Map<String, Binding>? = null
    private var byId = emptyMap<String, String>()
    private var byName = emptyMap<String, Binding>()
    private var upToDate = false

    fun init(context: Context) {
        file = AtomicFile(File(context.noBackupFilesDir, "document-roots.json"))
        saved = try {
            val json = file.openRead().use { JSONObject(it.readBytes().toString(Charsets.UTF_8)) }
            json.keys().asSequence().associateWith { name ->
                val row = json.getJSONArray(name)
                Binding(row.getString(0), row.getString(1))
            }
        } catch (e: FileNotFoundException) {
            if (file.baseFile.exists()) throw e
            null
        }
        refresh()
    }

    /** Called under the provider write lock, including when an RPC partially saves then throws. */
    fun <T> change(needsIdle: Boolean, operation: () -> T): T = PerformanceController.providerLock.write {
        // Complete an interrupted publication before another edit can reuse the same name.
        if (!upToDate) refresh()
        fun applyChange(): T = try {
            operation()
        } finally {
            refresh()
        }
        if (needsIdle) PerformanceController.ifConfigurationIdle { applyChange() } else applyChange()
    }

    private fun refresh() {
        // A failed backend read, cache retirement or atomic write must leave old grants unavailable.
        upToDate = false
        byName = emptyMap()
        byId = emptyMap()
        val before = saved
        val after = update(before, RcloneRpc.remoteConfigsRaw)
        if (before != after) {
            val retired = before.orEmpty().filter { (name, binding) -> after[name] != binding }.keys
            if (retired.isNotEmpty()) {
                val error = RbError()
                if (!Rcbridge.rbRetireConfigCaches(JSONArray(retired).toString(), error)) {
                    throw error.toException("retire reconfigured storage")
                }
                ImagePrefetch.reset()
            }
            val json = JSONObject()
            for ((name, binding) in after) json.put(name, JSONArray().put(binding.id).put(binding.fingerprint))
            persist(json.toString().toByteArray(Charsets.UTF_8))
            saved = after
        }
        byName = after
        byId = after.entries.associate { (name, binding) -> binding.id to name }
        upToDate = true
    }

    private fun persist(bytes: ByteArray) {
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            stream.fd.sync()
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
        // AtomicFile logs rename failures instead of reporting them to the caller.
        file.finishWrite(stream)
        if (!file.openRead().use { it.readBytes().contentEquals(bytes) }) {
            throw IOException("Could not persist the storage connection identity")
        }
        val parent = Os.open(file.baseFile.parent, OsConstants.O_RDONLY or OsConstants.O_DIRECTORY, 0)
        try {
            Os.fsync(parent)
        } finally {
            Os.close(parent)
        }
    }

    internal fun update(
        previous: Map<String, Binding>?,
        config: Map<String, Map<String, String>>,
    ): Map<String, Binding> {
        val options = config.mapValues { (_, values) ->
            values.filterKeys { !it.startsWith("rsaf:") }.mapValues { (key, value) ->
                // A desktop OAuth refresh changes the access token and expiry during normal use.
                // Preserve its stable refresh credential in the fingerprint, when available.
                if (key == "token") {
                    runCatching { JSONObject(value).getString("refresh_token") }.getOrNull()
                        ?.takeIf { it.isNotEmpty() } ?: value
                } else value
            }
        }
        val hashes = options.mapValues { (_, values) ->
            val fields = JSONArray()
            for ((key, value) in values.toSortedMap()) fields.put(key).put(value)
            digest(fields.toString())
        }
        // Wrapping backends accept a named remote followed by ':' or inline options with ','.
        // Union/combine and on-the-fly backends can embed more than one such reference.
        val dependencies = options.mapValues { (_, values) ->
            config.keys.filter { name -> values.values.any { "$name:" in it || "$name," in it } }
        }
        return config.keys.associateWith { name ->
            val reachable = mutableSetOf<String>()
            fun visit(next: String) {
                if (reachable.add(next)) dependencies[next]?.forEach(::visit)
            }
            visit(name)
            val fields = JSONArray()
            for (part in reachable.sorted()) fields.put(part).put(hashes.getValue(part))
            val fingerprint = digest(fields.toString())
            previous?.get(name)?.takeIf { it.fingerprint == fingerprint }
                ?: Binding(if (previous == null) name else "rsaf-" + UUID.randomUUID(), fingerprint)
        }
    }

    private fun digest(value: String): String =
        Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8)))

    /** Callers hold the provider lock through translation and their entire storage operation. */
    fun toNative(id: String): String {
        val colon = id.indexOf(':')
        val remote = if (colon > 0) byId[id.substring(0, colon)] else null
        return (remote ?: throw FileNotFoundException("The selected storage connection has changed")) +
                id.substring(colon)
    }

    fun toPublic(doc: String): String {
        val colon = doc.indexOf(':')
        val binding = if (colon > 0) byName[doc.substring(0, colon)] else null
        return (binding ?: throw FileNotFoundException("Storage connection unavailable")).id +
                doc.substring(colon)
    }
}
