// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

package top.schlen.terminal.runtime

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import top.schlen.terminal.runtime.api.RuntimeType
import top.schlen.terminal.runtime.api.SharedAgentPackageInstaller
import top.schlen.terminal.runtime.api.SharedPackageInstallRequest
import java.io.File

data class BundledAgentPackage(
    val id: String,
    val version: String,
    val artifact: String,
    val sha256: String,
    val executable: String,
    val requiredRootfsPackages: List<String>,
)

class SharedPackageManager(
    private val context: Context,
    private val nativeLibraryDir: String,
    private val rootfsPath: String,
) {
    private val prootRunner = ProotCommandRunner(nativeLibraryDir)
    private val qemuControl = QemuGuestControl(context)
    private val assets = AssetStore.get(context)

    val catalog: List<BundledAgentPackage> = listOf(
        BundledAgentPackage(
            "freehand", "0.1.5", "freehand-0.1.5-aarch64-musl-alpine.tar.zst",
            "bd410a1f76a272f6e8e57db751800844167c6fa9fb795ebe4edf59df797c43a6",
            "/usr/local/bin/freehand", listOf("python3", "py3-pip", "zstd"),
        ),
        BundledAgentPackage(
            "opencode", "2.5.1", "opencode-2.5.1-aarch64-musl-alpine.tar.zst",
            "8e11c559cf02836831ea4d4c576d35dda20647cffbd75fef4c8fa3af014fe5f1",
            "/usr/local/bin/opencode", listOf("libstdc++", "zstd"),
        ),
        BundledAgentPackage(
            "grok-build", "1.0.45", "grok-build-1.0.45-aarch64-musl-alpine.tar.zst",
            "03d7d7a2bd93ef2f733d88700c461dc98af8b524fc605c33f8529da1aae5554b",
            "/usr/local/bin/grok", listOf("zstd"),
        ),
    )

    fun find(id: String, version: String? = null): BundledAgentPackage? =
        catalog.firstOrNull { it.id == id && (version.isNullOrBlank() || it.version == version) }

    fun statusJson(): String {
        val rootfs = File(rootfsPath)
        val array = JSONArray()
        catalog.forEach { pkg ->
            val marker = File(rootfs, "opt/schlen/packages/.markers/${pkg.id}.installed")
            val bin = File(rootfs, pkg.executable.trimStart('/'))
            val installed = marker.exists() || bin.exists()
            array.put(JSONObject().apply {
                put("id", pkg.id)
                put("version", pkg.version)
                put("installed", installed)
                put("marker", marker.exists())
            })
        }
        return array.toString()
    }

    fun install(
        runtimeType: RuntimeType,
        packageId: String,
        version: String?,
        qemuRunning: Boolean = false,
        rootfsOverride: String? = null,
    ): Result<String> {
        val pkg = find(packageId, version)
            ?: return Result.failure(IllegalArgumentException("unknown package: $packageId"))
        return when (runtimeType) {
            RuntimeType.PROOT -> installProot(pkg, rootfsOverride ?: rootfsPath)
            RuntimeType.QEMU_TCG -> installQemu(pkg, qemuRunning)
        }
    }

    private fun installProot(pkg: BundledAgentPackage, targetRootfs: String): Result<String> {
        val rootfs = File(targetRootfs)
        if (!rootfs.isDirectory) return Result.failure(IllegalStateException("PRoot rootfs not installed"))
        val installDir = File(rootfs, "root/.schlen-install").apply { mkdirs() }
        val staged = File(installDir, pkg.artifact)
        val cached = assets.ensureArtifact("agent-packages", pkg.artifact).getOrElse { return Result.failure(it) }
        runCatching {
            cached.inputStream().use { input ->
                staged.outputStream().use { output -> input.copyTo(output) }
            }
        }.onFailure { return Result.failure(it) }
        val request = SharedPackageInstallRequest(
            packageId = pkg.id,
            packageVersion = pkg.version,
            artifactFileName = pkg.artifact,
            sha256 = pkg.sha256,
            runtimeType = RuntimeType.PROOT,
            instanceId = "default",
            packageTransferPath = "/root/.schlen-install/${pkg.artifact}",
            requiredRootfsPackages = pkg.requiredRootfsPackages,
        )
        val plan = SharedAgentPackageInstaller.plan(request).getOrElse { return Result.failure(it) }
        val installScript = File(installDir, "install.sh")
        installScript.writeText(plan.installScript)
        return try {
            val result = prootRunner.run(rootfs.absolutePath, "sh /root/.schlen-install/install.sh", 180_000L)
            result.map { it.takeLast(800) }
        } finally {
            runCatching { installScript.delete() }
            runCatching { staged.delete() }
        }
    }

    private fun installQemu(pkg: BundledAgentPackage, qemuRunning: Boolean): Result<String> {
        if (!qemuRunning) return Result.failure(IllegalStateException("start QEMU before installing packages into the guest"))
        val share = qemuControl.shareDir
        val staged = File(share, pkg.artifact)
        val cached = assets.ensureArtifact("agent-packages", pkg.artifact).getOrElse { return Result.failure(it) }
        runCatching {
            cached.inputStream().use { input ->
                staged.outputStream().use { output -> input.copyTo(output) }
            }
            staged.setReadable(true, false)
            staged.setWritable(true, true)
        }.onFailure { return Result.failure(it) }
        val request = SharedPackageInstallRequest(
            packageId = pkg.id,
            packageVersion = pkg.version,
            artifactFileName = pkg.artifact,
            sha256 = pkg.sha256,
            runtimeType = RuntimeType.QEMU_TCG,
            instanceId = "qemu-default",
            packageTransferPath = "/tmp/${pkg.artifact}",
            requiredRootfsPackages = pkg.requiredRootfsPackages,
        )
        val plan = SharedAgentPackageInstaller.plan(request).getOrElse { return Result.failure(it) }
        val installScript = File(share, "install.sh")
        installScript.writeText(plan.installScript)
        installScript.setReadable(true, false)
        val command = """
            cp /mnt/schlenctl/${pkg.artifact} /tmp/${pkg.artifact} || exit 11
            sh /mnt/schlenctl/install.sh
        """.trimIndent()
        return try {
            qemuControl.run(command, 180_000L).map { it.takeLast(800) }
        } finally {
            runCatching { installScript.delete() }
            runCatching { staged.delete() }
        }
    }
}
