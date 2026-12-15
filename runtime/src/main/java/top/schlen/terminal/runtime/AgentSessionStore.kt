// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

package top.schlen.terminal.runtime

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class AgentSessionRecord(
    val id: String,
    val name: String,
    val engineId: String,
    val instanceId: String,
    val status: String,
    val createdAt: Long,
    val updatedAt: Long,
)

class AgentSessionStore(context: Context) {
    private val stateFile = File(context.filesDir, "runtime/sessions.json")
    private val sessions = linkedMapOf<String, AgentSessionRecord>()

    init {
        load()
    }

    @Synchronized
    fun list(): List<AgentSessionRecord> = sessions.values.toList()

    @Synchronized
    fun get(id: String): AgentSessionRecord? = sessions[id]

    @Synchronized
    fun create(name: String, engineId: String, instanceId: String): AgentSessionRecord {
        val now = System.currentTimeMillis()
        val id = "session-${now}-${(1000..9999).random()}"
        val record = AgentSessionRecord(
            id = id,
            name = name.ifBlank { "Session $id" },
            engineId = engineId.ifBlank { "opencode" },
            instanceId = instanceId.ifBlank { "default" },
            status = "active",
            createdAt = now,
            updatedAt = now,
        )
        sessions[id] = record
        save()
        return record
    }

    @Synchronized
    fun ensureMigratedSession(requestedId: String, engineId: String, targetInstanceId: String): AgentSessionRecord {
        val existing = sessions[requestedId]
        val now = System.currentTimeMillis()
        val updated = if (existing != null) {
            existing.copy(instanceId = targetInstanceId, updatedAt = now)
        } else {
            AgentSessionRecord(
                id = requestedId,
                name = requestedId,
                engineId = engineId,
                instanceId = targetInstanceId,
                status = "active",
                createdAt = now,
                updatedAt = now,
            )
        }
        sessions[requestedId] = updated
        save()
        return updated
    }

    @Synchronized
    fun delete(id: String): Boolean {
        val removed = sessions.remove(id) != null
        if (removed) save()
        return removed
    }

    @Synchronized
    fun statusJson(): String {
        val array = JSONArray()
        sessions.values.forEach { record ->
            array.put(JSONObject().apply {
                put("id", record.id)
                put("name", record.name)
                put("engineId", record.engineId)
                put("instanceId", record.instanceId)
                put("status", record.status)
                put("updatedAt", record.updatedAt)
            })
        }
        return array.toString()
    }

    private fun load() {
        if (!stateFile.isFile) return
        runCatching {
            val array = JSONArray(stateFile.readText())
            for (i in 0 until array.length()) {
                val o = array.getJSONObject(i)
                val record = AgentSessionRecord(
                    id = o.getString("id"),
                    name = o.optString("name"),
                    engineId = o.optString("engineId", "opencode"),
                    instanceId = o.optString("instanceId", "default"),
                    status = o.optString("status", "active"),
                    createdAt = o.optLong("createdAt"),
                    updatedAt = o.optLong("updatedAt"),
                )
                sessions[record.id] = record
            }
        }
    }

    private fun save() {
        runCatching {
            stateFile.parentFile?.mkdirs()
            val tmp = File(stateFile.absolutePath + ".tmp")
            tmp.writeText(statusJson())
            if (!tmp.renameTo(stateFile)) {
                tmp.copyTo(stateFile, overwrite = true)
                tmp.delete()
            }
        }
    }
}
