/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf.rclone

import android.content.Context
import android.content.SharedPreferences
import com.chiller3.rsaf.binding.rcbridge.RbError
import com.chiller3.rsaf.binding.rcbridge.Rcbridge
import com.chiller3.rsaf.extension.toException
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

internal object ReaderBackupFolders {
    private lateinit var prefs: SharedPreferences
    @Volatile var selected: Map<String, String> = emptyMap()
        private set

    fun init(context: Context) {
        prefs = context.getSharedPreferences("reader-backup-folders", Context.MODE_PRIVATE)
    }

    // Both the document ID and the connection fingerprint must still match.
    // Reusing a remote name or importing another account cannot enable backups.
    internal fun resolve(saved: Map<String, *>, bindings: Map<String, RemoteDocuments.Binding>): Map<String, String> {
        val names = bindings.entries.associateBy { it.value.id }
        return buildMap {
            for ((id, fingerprint) in saved) {
                val binding = names[id.substringBefore(':')] ?: continue
                if (binding.value.fingerprint == fingerprint && ':' in id) {
                    put(id, binding.key + ":" + id.substringAfter(':'))
                }
            }
        }
    }

    // Caller holds the provider write lock throughout publication.
    fun publish(bindings: Map<String, RemoteDocuments.Binding>) {
        val active = resolve(prefs.all, bindings).filterValues(Rcbridge::rbIsReaderBackupFolder)
        val groups = active.values.groupBy({ it.substringBefore(':') }, { it.substringAfter(':') })
        val json = JSONObject()
        groups.forEach { (remote, paths) -> json.put(remote, JSONArray(paths.sorted())) }
        val error = RbError()
        if (!Rcbridge.rbSetReaderBackupFolders(json.toString(), error)) throw error.toException("Set reader backup folders")
        selected = active
    }

    fun set(id: String, fingerprint: String, enabled: Boolean, bindings: Map<String, RemoteDocuments.Binding>) {
        val editor = prefs.edit()
        if (enabled) editor.putString(id, fingerprint) else editor.remove(id)
        if (!editor.commit()) throw IOException("Could not save reader backup folders")
        publish(bindings)
    }
}
