// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

package top.schlen.terminal.runtime

import android.content.Context
import java.io.File

class QemuGuestControl(private val context: Context) {
    val shareDir: File = File(context.filesDir, "qemu-share").apply {
        mkdirs()
        setReadable(true, false)
        setWritable(true, false)
        setExecutable(true, false)
    }

    fun putFile(name: String, source: File): File {
        val dest = File(shareDir, name)
        source.copyTo(dest, overwrite = true)
        dest.setReadable(true, false)
        dest.setWritable(true, true)
        return dest
    }

    fun fetchFile(name: String, dest: File): File? {
        val source = File(shareDir, name)
        if (!source.isFile) return null
        dest.parentFile?.mkdirs()
        source.copyTo(dest, overwrite = true)
        return dest
    }

    fun run(script: String, timeoutMs: Long = 180_000L): Result<String> {
        val rcFile = File(shareDir, "command.rc")
        val outFile = File(shareDir, "command.out")
        val running = File(shareDir, "command.running")
        val command = File(shareDir, "command.sh")
        val temp = File(shareDir, "command.tmp")
        runCatching { rcFile.delete() }
        runCatching { outFile.delete() }
        runCatching { command.delete() }
        runCatching { running.delete() }
        temp.writeText("#!/bin/sh\n$script\n")
        temp.setReadable(true, false)
        temp.setWritable(true, true)
        if (!temp.renameTo(command)) {
            temp.copyTo(command, overwrite = true)
            temp.delete()
        }
        command.setReadable(true, false)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (rcFile.isFile) {
                val rc = runCatching { rcFile.readText().trim().toIntOrNull() ?: -1 }.getOrDefault(-1)
                val output = runCatching { outFile.readText() }.getOrDefault("")
                runCatching { rcFile.delete() }
                runCatching { outFile.delete() }
                runCatching { command.delete() }
                runCatching { running.delete() }
                return if (rc == 0) Result.success(output) else Result.failure(
                    IllegalStateException("guest command exit=$rc; tail=${output.takeLast(800)}"),
                )
            }
            Thread.sleep(200)
        }
        runCatching { command.delete() }
        val partial = runCatching { if (outFile.exists()) outFile.readText() else "" }.getOrDefault("")
        return Result.failure(IllegalStateException("guest command timed out; tail=${partial.takeLast(500)}"))
    }
}
