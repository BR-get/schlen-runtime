// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

package top.schlen.terminal.runtime

import android.content.Context
import org.json.JSONObject
import top.schlen.terminal.agent.EngineCapabilities
import top.schlen.terminal.agent.MigrationPreference
import top.schlen.terminal.agent.SessionMigrationPlanner
import top.schlen.terminal.agent.SessionMigrationRequest
import top.schlen.terminal.runtime.api.Architecture
import top.schlen.terminal.runtime.api.RuntimeType
import java.io.File

class SessionMigrationExecutor(private val context: Context) {
    private val qemuControl = QemuGuestControl(context)
    private val migrationsDir = File(context.filesDir, "migrations").apply { mkdirs() }

    private val exportDirs = listOf(
        ".freehand", ".config/opencode", ".grok", ".local/share/opencode", "workspace",
    )

    fun migrate(
        sessionId: String,
        engineId: String,
        source: ManagedInstance,
        target: ManagedInstance,
        preference: String,
        qemuRunning: Boolean,
        prootRunner: ProotCommandRunner,
        onProgress: (Int, String) -> Unit = { _, _ -> },
    ): String {
        onProgress(5, "planning migration")
        val pref = runCatching { MigrationPreference.valueOf(preference.uppercase()) }
            .getOrDefault(MigrationPreference.AUTO)
        val plan = SessionMigrationPlanner.plan(
            SessionMigrationRequest(
                sessionId = sessionId,
                title = sessionId,
                engineId = engineId,
                sourceInstanceId = source.id,
                targetInstanceId = target.id,
                sourceRuntime = source.runtimeType,
                targetRuntime = target.runtimeType,
                sourceCapabilities = EngineCapabilities(true, true, true),
                targetCapabilities = EngineCapabilities(true, true, true),
                preference = pref,
                targetDistribution = target.distro,
                targetArchitecture = Architecture.AARCH64,
            ),
        )
        if (!plan.allowed) {
            throw IllegalStateException("migration blocked: ${plan.blockers.joinToString(",")}")
        }
        val backupDir = File(migrationsDir, "$sessionId-${System.currentTimeMillis()}")
        backupDir.mkdirs()
        val share = qemuControl.shareDir
        onProgress(15, "exporting source session")
        val exported = File(backupDir, "export.tar.gz")
        exportSource(source, exported, prootRunner, qemuRunning, share)
        onProgress(45, "backing up target")
        val targetBackup = File(backupDir, "target-backup.tar.gz")
        runCatching { exportSource(target, targetBackup, prootRunner, qemuRunning, share) }
        onProgress(65, "importing into target")
        try {
            importTarget(target, exported, prootRunner, qemuRunning, share)
            onProgress(90, "verifying")
            if (!exported.isFile || exported.length() == 0L) {
                throw IllegalStateException("exported session archive is empty")
            }
        } catch (t: Throwable) {
            if (targetBackup.isFile && targetBackup.length() > 0L) {
                onProgress(75, "rolling back target")
                runCatching { importTarget(target, targetBackup, prootRunner, qemuRunning, share) }
            }
            throw t
        }
        val manifest = JSONObject().apply {
            put("sessionId", sessionId)
            put("engineId", engineId)
            put("sourceInstanceId", source.id)
            put("targetInstanceId", target.id)
            put("migrationType", plan.migrationType.name)
            put("backupDir", backupDir.absolutePath)
            put("createdAt", System.currentTimeMillis())
            put("projectedPromptLayerPath", plan.projectedPromptLayerPath ?: "")
        }
        File(migrationsDir, "$sessionId-latest.json").writeText(manifest.toString())
        onProgress(100, "migration completed")
        return "migrated $sessionId ${source.id} -> ${target.id} (${plan.migrationType.name}) backup=${backupDir.absolutePath}"
    }

    private fun exportSource(
        instance: ManagedInstance,
        dest: File,
        prootRunner: ProotCommandRunner,
        qemuRunning: Boolean,
        share: File,
    ) {
        when (instance.runtimeType) {
            RuntimeType.PROOT -> {
                val rootfs = File(instance.rootfsPath)
                if (!rootfs.isDirectory) throw IllegalStateException("source rootfs missing: ${rootfs.absolutePath}")
                val dirs = exportDirs.filter { File(rootfs, "root/$it").exists() }
                if (dirs.isEmpty()) {
                    dest.writeBytes(ByteArray(0))
                    return
                }
                val out = "/root/.schlen-export.tar.gz"
                val args = dirs.joinToString(" ") { "'$it'" }
                val script = "cd /root && tar -czf $out $args"
                prootRunner.run(rootfs.absolutePath, script, 120_000L).getOrThrow()
                File(rootfs, "root/.schlen-export.tar.gz").copyTo(dest, overwrite = true)
                File(rootfs, "root/.schlen-export.tar.gz").delete()
            }
            RuntimeType.QEMU_TCG -> {
                if (!qemuRunning) throw IllegalStateException("start QEMU to migrate from guest")
                val name = "migration-export.tar.gz"
                val list = exportDirs.joinToString("; ") { "if [ -e '$it' ]; then echo '$it'; fi" }
                val script = "cd /root && dirs=\$( ($list) ) && if [ -n \"\$dirs\" ]; then tar -czf /mnt/schlenctl/$name \$dirs; else : > /mnt/schlenctl/$name; fi"
                qemuControl.run(script, 120_000L).getOrThrow()
                qemuControl.fetchFile(name, dest) ?: dest.writeBytes(ByteArray(0))
                runCatching { File(share, name).delete() }
            }
        }
    }

    private fun importTarget(
        instance: ManagedInstance,
        archive: File,
        prootRunner: ProotCommandRunner,
        qemuRunning: Boolean,
        share: File,
    ) {
        if (!archive.isFile || archive.length() == 0L) return
        when (instance.runtimeType) {
            RuntimeType.PROOT -> {
                val rootfs = File(instance.rootfsPath)
                if (!rootfs.isDirectory) throw IllegalStateException("target rootfs missing: ${rootfs.absolutePath}")
                val staged = File(rootfs, "root/.schlen-import.tar.gz")
                archive.copyTo(staged, overwrite = true)
                prootRunner.run(rootfs.absolutePath, "cd /root && tar -xzf /root/.schlen-import.tar.gz && rm -f /root/.schlen-import.tar.gz", 120_000L).getOrThrow()
            }
            RuntimeType.QEMU_TCG -> {
                if (!qemuRunning) throw IllegalStateException("start QEMU to migrate into guest")
                val name = "migration-import.tar.gz"
                val shared = File(share, name)
                archive.copyTo(shared, overwrite = true)
                shared.setReadable(true, false)
                qemuControl.run("cd /root && tar -xzf /mnt/schlenctl/$name && rm -f /mnt/schlenctl/$name", 120_000L).getOrThrow()
            }
        }
    }
}
