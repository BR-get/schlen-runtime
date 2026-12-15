// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

package top.schlen.terminal.runtime

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import top.schlen.terminal.runtime.api.RuntimeType
import top.schlen.terminal.runtime.api.SshProvisionPlan
import top.schlen.terminal.runtime.api.SshProvisionRequest
import top.schlen.terminal.runtime.api.SshProvisioningPlanner
import top.schlen.terminal.runtime.api.SshRouteTable
import java.io.File

class SshRouteManager(private val context: Context) {
    private val table = SshRouteTable()
    private val stateFile = File(context.filesDir, "runtime/ssh_routes.json")

    init {
        load()
        if (table.list().none { it.instanceId == "qemu-default" }) {
            table.allocate("qemu-default", RuntimeType.QEMU_TCG, "schlen-app-ssh", 22222)
            table.markHealthy("qemu-default", true)
            save()
        }
    }

    @Synchronized
    fun provision(instanceId: String, runtimeType: RuntimeType): SshProvisionPlan {
        val preferred = if (runtimeType == RuntimeType.QEMU_TCG) 22222 else null
        val plan = SshProvisioningPlanner.plan(
            SshProvisionRequest(
                instanceId = instanceId,
                runtimeType = runtimeType,
                publicKeyRef = "schlen-app-ssh",
                preferredPort = preferred,
            ),
            table,
        )
        table.markHealthy(instanceId, true)
        save()
        return plan
    }

    @Synchronized
    fun configureProot(rootfsPath: String, plan: SshProvisionPlan): String {
        val rootfs = File(rootfsPath)
        if (!rootfs.isDirectory) throw IllegalStateException("PRoot rootfs not found: $rootfsPath")
        val publicKey = runCatching { context.assets.open("app_ssh_key.pub").bufferedReader().readText().trim() }.getOrNull().orEmpty()
        val sshDir = File(rootfs, "root/.ssh").apply { mkdirs() }
        val authorized = File(sshDir, "authorized_keys")
        if (publicKey.isNotBlank()) {
            authorized.writeText(publicKey + "\n")
            authorized.setReadable(true, true)
            authorized.setWritable(true, true)
        }
        val etcSsh = File(rootfs, "etc/ssh").apply { mkdirs() }
        File(etcSsh, "sshd_config").writeText(plan.guestSshdConfigLines.joinToString("\n") + "\n")
        val sshd = File(rootfs, "usr/sbin/sshd")
        return if (sshd.exists()) {
            "PRoot sshd present; config written for port ${plan.sshdListenPort}"
        } else {
            "PRoot sshd missing in rootfs; route and authorized_keys/config written for port ${plan.sshdListenPort}"
        }
    }

    @Synchronized
    fun markHealthy(instanceId: String, healthy: Boolean) {
        table.markHealthy(instanceId, healthy)
        save()
    }

    @Synchronized
    fun setAuthorized(instanceId: String, authorized: Boolean) {
        table.setAuthorized(instanceId, authorized)
        save()
    }

    @Synchronized
    fun statusJson(): String {
        val array = JSONArray()
        table.list().forEach { route ->
            array.put(JSONObject().apply {
                put("instanceId", route.instanceId)
                put("runtimeType", route.runtimeType.name)
                put("address", route.address)
                put("port", route.hostPort)
                put("keyRef", route.publicKeyRef)
                put("authorized", route.authorized)
                put("healthy", route.healthy)
            })
        }
        return array.toString()
    }

    @Synchronized
    fun connectionCommand(instanceId: String): String? =
        table.connectionInfo(instanceId)?.command?.joinToString(" ")

    private fun load() {
        if (!stateFile.isFile) return
        runCatching {
            val array = JSONArray(stateFile.readText())
            for (i in 0 until array.length()) {
                val o = array.getJSONObject(i)
                table.restore(
                    instanceId = o.getString("instanceId"),
                    runtimeType = RuntimeType.valueOf(o.getString("runtimeType")),
                    publicKeyRef = o.optString("keyRef", "schlen-app-ssh"),
                    hostPort = o.getInt("port"),
                    authorized = o.optBoolean("authorized", true),
                    healthy = o.optBoolean("healthy", false),
                )
            }
        }
    }

    private fun save() {
        runCatching {
            stateFile.parentFile?.mkdirs()
            stateFile.writeText(statusJson())
        }
    }
}
