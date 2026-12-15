// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

package top.schlen.terminal.runtime

import top.schlen.terminal.native_runtime.PtyNative
import java.io.File

class ProotCommandRunner(
    private val nativeLibraryDir: String,
) {
    private val native = PtyNative.instance

    fun run(rootfsPath: String, guestScript: String, timeoutMs: Long = 180_000L): Result<String> {
        val rootfs = File(rootfsPath)
        if (!rootfs.isDirectory) return Result.failure(IllegalStateException("rootfs not found: $rootfsPath"))
        val proot = File(nativeLibraryDir, "libproot.so")
        val loader = File(nativeLibraryDir, "libproot_loader.so")
        if (!proot.exists()) return Result.failure(IllegalStateException("libproot.so missing"))
        val dir = File(rootfs, "root/.schlen-run").apply { mkdirs() }
        val task = File(dir, "task.sh")
        val wrapper = File(dir, "run.sh")
        val exit = File(dir, "exit")
        exit.delete()
        task.writeText("#!/bin/sh\n$guestScript\n")
        wrapper.writeText("#!/bin/sh\nsh /root/.schlen-run/task.sh\nrc=\$?\necho \$rc > /root/.schlen-run/exit\nexit \$rc\n")
        val env = "HOME=/root PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin USER=root LOGNAME=root " +
            (if (loader.exists()) "PROOT_LOADER=${loader.absolutePath} " else "")
        val command = "$env${proot.absolutePath} -r ${rootfs.absolutePath} -b /proc -0 /bin/sh /root/.schlen-run/run.sh"
        val buffer = StringBuilder()
        val callback = PtyNative.OutputCallback { bytes ->
            buffer.append(String(bytes))
            if (buffer.length > 12000) buffer.delete(0, buffer.length - 8000)
        }
        val sessionId = native.nativeOpen(command, callback)
        if (sessionId < 0) return Result.failure(IllegalStateException("failed to open PRoot command PTY"))
        return try {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (!exit.exists() && System.currentTimeMillis() < deadline) {
                Thread.sleep(150)
            }
            if (!exit.exists()) {
                Result.failure(IllegalStateException("PRoot command timed out; tail=${buffer.takeLast(500)}"))
            } else {
                val rc = exit.readText().trim().toIntOrNull() ?: -1
                val output = buffer.toString()
                if (rc == 0) Result.success(output)
                else Result.failure(IllegalStateException("PRoot command exit=$rc; tail=${output.takeLast(800)}"))
            }
        } finally {
            runCatching { native.nativeClose(sessionId) }
            runCatching { task.delete() }
            runCatching { wrapper.delete() }
            runCatching { exit.delete() }
        }
    }
}
