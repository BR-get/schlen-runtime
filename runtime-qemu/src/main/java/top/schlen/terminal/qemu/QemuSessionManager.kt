// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

package top.schlen.terminal.qemu

import android.content.Context
import android.os.RemoteException
import android.util.Log
import top.schlen.terminal.ipc.IRuntimeCallback
import top.schlen.terminal.ipc.OutputBatchDto
import top.schlen.terminal.native_runtime.PtyNative
import top.schlen.terminal.runtime.api.Architecture
import top.schlen.terminal.runtime.api.AssetAccess
import top.schlen.terminal.runtime.api.FileShareMode
import top.schlen.terminal.runtime.api.InstanceSpec
import top.schlen.terminal.runtime.api.QemuCommandBuilder
import top.schlen.terminal.runtime.api.ResourceLimits
import top.schlen.terminal.runtime.api.RuntimeConfig
import top.schlen.terminal.runtime.api.RuntimeType
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class QemuSessionManager(
    private val context: Context,
    private val assets: AssetAccess,
) {
    private val native = PtyNative.instance
    private val ptyId = AtomicInteger(-1)
    private val sequence = AtomicLong(0)
    private val callbacks = CopyOnWriteArrayList<Pair<String, IRuntimeCallback>>()

    private val outputCallback = PtyNative.OutputCallback { bytes ->
        val start = sequence.getAndAdd(bytes.size.toLong())
        val batch = OutputBatchDto(
            "qemu-main", start, start + bytes.size, System.currentTimeMillis(), bytes, false,
        )
        callbacks.forEach { (_, callback) ->
            try {
                callback.onOutputBatch(batch)
            } catch (_: RemoteException) {
                callbacks.removeAll { it.second == callback }
            } catch (_: Exception) {
                callbacks.removeAll { it.second == callback }
            }
        }
    }

    fun open(instanceId: String = "qemu-default", diskOverride: File? = null): Boolean {
        close()
        val libDir = File(context.applicationInfo.nativeLibraryDir)
        val qemu = File(libDir, "libqemu-system-aarch64.so")
        if (!qemu.exists()) {
            Log.e("SchlenQemu", "missing qemu binary: ${qemu.absolutePath}")
            return false
        }
        return try {
            val images = File(context.filesDir, "qemu").apply { mkdirs() }
            val assetVersion = assets.groupVersion("qemu-guest") ?: ASSET_VERSION
            val marker = File(images, ".asset-version")
            if (marker.takeIf { it.exists() }?.readText()?.trim() != assetVersion) {
                images.listFiles()?.forEach { it.deleteRecursively() }
                images.mkdirs()
            }
            val kernel = copyAsset("vmlinuz-virt", File(images, "vmlinuz-virt"))
            val initrd = copyAsset("initramfs-virt", File(images, "initramfs-virt"))
            val templateDisk = copyAsset("alpine-root.qcow2", File(images, "alpine-root.qcow2"))
            if (marker.readTextOrNull()?.trim() != assetVersion) marker.writeText(assetVersion)
            val disk = if (diskOverride == null || diskOverride.absolutePath == templateDisk.absolutePath) {
                templateDisk
            } else {
                diskOverride.parentFile?.mkdirs()
                if (!diskOverride.exists() || diskOverride.length() == 0L) {
                    templateDisk.inputStream().use { input ->
                        FileOutputStream(diskOverride).use { output -> input.copyTo(output) }
                    }
                }
                diskOverride
            }
            val spec = InstanceSpec(
                id = instanceId,
                name = "Alpine AArch64 QEMU",
                config = RuntimeConfig(
                    runtimeType = RuntimeType.QEMU_TCG,
                    distribution = "Alpine",
                    architecture = Architecture.AARCH64,
                    resources = ResourceLimits.QEMU_DEFAULT,
                    fileShareMode = FileShareMode.VIRTFS_9P,
                ),
                diskRef = disk.absolutePath,
                kernelRef = kernel.absolutePath,
                initrdRef = initrd.absolutePath,
            )
            val controlDir = File(context.filesDir, "qemu-share").apply {
                mkdirs()
                setReadable(true, false)
                setWritable(true, false)
                setExecutable(true, false)
            }
            val args = QemuCommandBuilder(qemu.absolutePath).build(
                spec, kernel.absolutePath, initrd.absolutePath, disk.absolutePath,
                "/sdcard", 22222,
                controlDir = controlDir.absolutePath,
            )
            val command = buildString {
                append("LD_LIBRARY_PATH=").append(shellQuote(libDir.absolutePath))
                append(" HOME=").append(shellQuote(context.filesDir.absolutePath))
                args.forEach { append(' ').append(shellQuote(it)) }
            }
            Log.i("SchlenQemu", "start command=$command")
            val id = native.nativeOpen(command, outputCallback)
            if (id >= 0) {
                ptyId.set(id)
                true
            } else false
        } catch (t: Throwable) {
            Log.e("SchlenQemu", "open failed", t)
            false
        }
    }

    fun write(bytes: ByteArray) {
        val id = ptyId.get()
        if (id >= 0 && bytes.isNotEmpty()) native.nativeWrite(id, bytes)
    }

    fun resize(columns: Int, rows: Int) {
        val id = ptyId.get()
        if (id >= 0) native.nativeResize(id, columns, rows)
    }

    fun close() {
        val id = ptyId.getAndSet(-1)
        if (id >= 0) native.nativeClose(id)
    }

    fun register(clientToken: String, callback: IRuntimeCallback) {
        unregister(clientToken)
        callbacks.add(clientToken to callback)
    }

    fun unregister(clientToken: String) {
        callbacks.removeAll { it.first == clientToken }
    }

    private fun copyAsset(name: String, dest: File): File {
        if (dest.exists() && dest.length() > 0) return dest
        val cached = assets.ensureArtifact("qemu-guest", name).getOrThrow()
        cached.inputStream().use { input ->
            FileOutputStream(dest).use { output -> input.copyTo(output) }
        }
        Log.i("SchlenQemu", "asset ready $name bytes=${dest.length()} cached=${cached.absolutePath}")
        return dest
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun File.readTextOrNull(): String? = if (exists()) readText() else null

    companion object {
        private const val ASSET_VERSION = "2026.12.15-assets.1"
    }
}











