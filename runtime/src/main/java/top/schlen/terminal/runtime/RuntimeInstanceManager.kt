// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

package top.schlen.terminal.runtime

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import top.schlen.terminal.ipc.InstanceDto
import top.schlen.terminal.ipc.InstancePage
import top.schlen.terminal.runtime.api.RuntimeType
import java.io.File
import java.util.concurrent.atomic.AtomicLong

data class ManagedInstance(
    val id: String,
    val name: String,
    val distro: String,
    val runtimeType: RuntimeType,
    val status: String,
    val rootfsPath: String,
    val environmentProfileRef: String?,
    val createdAt: Long,
    val updatedAt: Long,
)

class RuntimeInstanceManager(private val context: Context) {
    private val stateFile = File(context.filesDir, "runtime/instances.json")
    private val instances = linkedMapOf<String, ManagedInstance>()
    private val idSeq = AtomicLong(0)

    init {
        load()
        if (instances.isEmpty()) {
            val now = System.currentTimeMillis()
            instances["default"] = ManagedInstance(
                id = "default",
                name = "Alpine PRoot",
                distro = "Alpine",
                runtimeType = RuntimeType.PROOT,
                status = "ready",
                rootfsPath = File(context.filesDir, "instances/default").absolutePath,
                environmentProfileRef = "proot-alpine",
                createdAt = now,
                updatedAt = now,
            )
            instances["qemu-default"] = ManagedInstance(
                id = "qemu-default",
                name = "Alpine QEMU",
                distro = "Alpine",
                runtimeType = RuntimeType.QEMU_TCG,
                status = "stopped",
                rootfsPath = File(context.filesDir, "qemu/alpine-root.qcow2").absolutePath,
                environmentProfileRef = "qemu-tcg-alpine",
                createdAt = now,
                updatedAt = now,
            )
            save()
        }
    }

    @Synchronized
    fun list(): List<ManagedInstance> = instances.values.toList()

    @Synchronized
    fun get(id: String): ManagedInstance? = instances[id]

    @Synchronized
    fun create(name: String, distro: String, environmentProfileRef: String?): ManagedInstance {
        val now = System.currentTimeMillis()
        idSeq.set(maxOf(idSeq.get(), now))
        val id = "inst-${idSeq.incrementAndGet()}"
        val runtimeType = if (environmentProfileRef?.contains("qemu", ignoreCase = true) == true) {
            RuntimeType.QEMU_TCG
        } else {
            RuntimeType.PROOT
        }
        val rootfs = if (runtimeType == RuntimeType.PROOT) {
            File(context.filesDir, "instances/$id").absolutePath
        } else {
            File(context.filesDir, "instances/$id/alpine-root.qcow2").absolutePath
        }
        val instance = ManagedInstance(
            id = id,
            name = name.ifBlank { "Instance $id" },
            distro = distro.ifBlank { "Alpine" },
            runtimeType = runtimeType,
            status = "created",
            rootfsPath = rootfs,
            environmentProfileRef = environmentProfileRef,
            createdAt = now,
            updatedAt = now,
        )
        instances[id] = instance
        save()
        return instance
    }

    @Synchronized
    fun updateStatus(id: String, status: String): ManagedInstance? {
        val old = instances[id] ?: return null
        val updated = old.copy(status = status, updatedAt = System.currentTimeMillis())
        instances[id] = updated
        save()
        return updated
    }

    @Synchronized
    fun delete(id: String): Boolean {
        if (id == "default" || id == "qemu-default") return false
        if (instances.remove(id) == null) return false
        save()
        return true
    }

    @Synchronized
    fun page(): InstancePage {
        val items = instances.values.map { it.toDto() }
        return InstancePage(items, null, items.size)
    }

    private fun ManagedInstance.toDto() = InstanceDto(
        id, name, distro, status, rootfsPath, null, environmentProfileRef, createdAt, updatedAt,
    )

    private fun load() {
        if (!stateFile.exists()) return
        runCatching {
            val array = JSONArray(stateFile.readText())
            for (i in 0 until array.length()) {
                val o = array.getJSONObject(i)
                val inst = ManagedInstance(
                    id = o.getString("id"),
                    name = o.getString("name"),
                    distro = o.getString("distro"),
                    runtimeType = RuntimeType.valueOf(o.getString("runtimeType")),
                    status = o.getString("status"),
                    rootfsPath = o.getString("rootfsPath"),
                    environmentProfileRef = o.optString("environmentProfileRef").ifBlank { null },
                    createdAt = o.getLong("createdAt"),
                    updatedAt = o.getLong("updatedAt"),
                )
                instances[inst.id] = inst
            }
        }
    }

    private fun save() {
        runCatching {
            stateFile.parentFile?.mkdirs()
            val array = JSONArray()
            instances.values.forEach { inst ->
                array.put(JSONObject().apply {
                    put("id", inst.id)
                    put("name", inst.name)
                    put("distro", inst.distro)
                    put("runtimeType", inst.runtimeType.name)
                    put("status", inst.status)
                    put("rootfsPath", inst.rootfsPath)
                    put("environmentProfileRef", inst.environmentProfileRef ?: "")
                    put("createdAt", inst.createdAt)
                    put("updatedAt", inst.updatedAt)
                })
            }
            stateFile.writeText(array.toString())
        }
    }
}
