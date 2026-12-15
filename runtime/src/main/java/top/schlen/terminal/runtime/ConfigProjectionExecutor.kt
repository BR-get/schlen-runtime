// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

package top.schlen.terminal.runtime

import top.schlen.terminal.runtime.api.AgentConfigProjectionPlanner
import top.schlen.terminal.runtime.api.Architecture
import top.schlen.terminal.runtime.api.RuntimePromptContext
import top.schlen.terminal.runtime.api.RuntimeType
import java.io.File

class ConfigProjectionExecutor {
    fun apply(
        rootfsPath: String,
        instanceId: String,
        agentId: String,
        runtimeType: RuntimeType = RuntimeType.PROOT,
        distribution: String = "Alpine",
    ): List<String> {
        val rootfs = File(rootfsPath)
        if (!rootfs.isDirectory) throw IllegalArgumentException("rootfs not found: $rootfsPath")
        val home = File(rootfs, "root")
        val context = RuntimePromptContext(
            instanceId = instanceId,
            runtimeType = runtimeType,
            distribution = distribution,
            architecture = Architecture.AARCH64,
        )
        val plan = AgentConfigProjectionPlanner.plan(agentId, context)
        plan.directories.forEach { dir ->
            val rel = dir.trimStart('/')
            File(rootfs, rel).mkdirs()
        }
        val existing = linkedMapOf<String, String>()
        val paths = (plan.files.map { it.relativePath } + plan.promptLayers.map { it.relativePath }).distinct()
        paths.forEach { rel ->
            val target = resolveHomeFile(home, rel)
            if (target.exists() && target.isFile) existing[rel] = target.readText()
        }
        val projected = AgentConfigProjectionPlanner.projectFiles(existing, plan, overwriteConfigFiles = false)
        val written = mutableListOf<String>()
        plan.files.forEach { file ->
            val target = resolveHomeFile(home, file.relativePath)
            if (!target.exists() || target.length() == 0L) {
                target.parentFile?.mkdirs()
                target.writeText(projected[file.relativePath] ?: file.content)
                target.setReadable(true, false)
                target.setWritable(true, true)
            }
        }
        plan.promptLayers.forEach { layer ->
            val target = resolveHomeFile(home, layer.relativePath)
            target.parentFile?.mkdirs()
            target.writeText(projected[layer.relativePath] ?: "")
            written += "/root/${layer.relativePath.removePrefix("~/")}"
        }
        return written
    }

    fun applyToQemu(
        control: QemuGuestControl,
        instanceId: String,
        agentId: String,
        distribution: String = "Alpine",
    ): List<String> {
        val context = RuntimePromptContext(
            instanceId = instanceId,
            runtimeType = RuntimeType.QEMU_TCG,
            distribution = distribution,
            architecture = Architecture.AARCH64,
        )
        val plan = AgentConfigProjectionPlanner.plan(agentId, context)
        val share = control.shareDir
        val script = StringBuilder("#!/bin/sh\nset -e\nexport HOME=/root\n")
        val tempFiles = mutableListOf<File>()
        plan.directories.forEach { dir ->
            script.append("mkdir -p '/root/${dir.removePrefix("/root/")}'\n")
        }
        plan.files.forEachIndexed { idx, file ->
            val name = ".schlen-proj-$agentId-$idx.tmp"
            val shareFile = File(share, name).apply { writeText(file.content) }
            shareFile.setReadable(true, false)
            tempFiles += shareFile
            val target = "/root/${file.relativePath.removePrefix("~/")}"
            script.append("if [ ! -f '$target' ]; then cp '/mnt/schlenctl/$name' '$target'; fi\n")
        }
        plan.promptLayers.forEachIndexed { idx, layer ->
            val name = ".schlen-layer-$agentId-$idx.tmp"
            val target = "/root/${layer.relativePath.removePrefix("~/")}"
            val content = if (layer.appendToExisting) layer.content.trimEnd() + "\n"
            else "<!-- ${layer.marker} -->\n" + layer.content.trimEnd() + "\n"
            val shareFile = File(share, name).apply { writeText(content) }
            shareFile.setReadable(true, false)
            tempFiles += shareFile
            if (layer.appendToExisting) {
                script.append("if ! grep -q '${layer.marker}' '$target' 2>/dev/null; then printf '\\n<!-- ${layer.marker} -->\\n' >> '$target'; cat '/mnt/schlenctl/$name' >> '$target'; fi\n")
            } else {
                script.append("cp '/mnt/schlenctl/$name' '$target'\n")
            }
        }
        script.append("echo PROJECTION_OK\n")
        return try {
            control.run(script.toString(), 60_000L).getOrThrow()
            plan.promptLayers.map { "/root/${it.relativePath.removePrefix("~/")}" }
        } finally {
            tempFiles.forEach { runCatching { it.delete() } }
        }
    }

    private fun resolveHomeFile(home: File, relativePath: String): File {
        val rel = relativePath.removePrefix("~/")
        return File(home, rel)
    }
}
