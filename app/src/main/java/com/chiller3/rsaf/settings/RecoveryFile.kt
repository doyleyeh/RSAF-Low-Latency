/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf.settings

import org.json.JSONArray
import org.json.JSONObject

internal data class RecoveryFile(
    val id: String,
    val location: String,
    val name: String,
    val size: Long,
    val complete: Boolean,
    val discardable: Boolean,
) {
    companion object {
        fun list(json: String): List<RecoveryFile> {
            val entries = JSONArray(json)
            return List(entries.length()) { i ->
                val entry = entries.getJSONObject(i)
                val name = entry.getString("name")
                val location = entry.opt("location") as? String
                RecoveryFile(
                    entry.getString("id"), location?.takeIf { it.isNotBlank() } ?: name, name,
                    entry.getLong("size"), entry.getBoolean("complete"),
                    !location.isNullOrBlank() && entry.opt("discardable") == true,
                )
            }
        }
    }

    fun discardSnapshot(json: String): DiscardSnapshot {
        val snapshot = JSONObject(json)
        require(discardable && snapshot.getString("id") == id && snapshot.getString("name") == name
                && snapshot.getString("location") == location && snapshot.getLong("size") == size)
        val sha256 = snapshot.getString("sha256")
        val token = snapshot.getString("token")
        require(sha256.matches(Regex("[0-9a-f]{64}")) && token.isNotBlank())
        return DiscardSnapshot(this, sha256, token, snapshot.optBoolean("needsBackup"))
    }
}

internal class DiscardSnapshot(val file: RecoveryFile, val sha256: String, val token: String, val needsBackup: Boolean)
