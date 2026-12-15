// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

package top.schlen.terminal.runtime

import android.content.Context
import android.os.StatFs
import top.schlen.terminal.runtime.api.CpuTimes
import top.schlen.terminal.runtime.api.MeminfoParser
import top.schlen.terminal.runtime.api.ProcStatParser
import top.schlen.terminal.runtime.api.ResourceSample
import top.schlen.terminal.runtime.api.RuntimeType
import java.io.File

class LocalResourceSampler(private val context: Context) {
    private var previousCpu: CpuTimes? = null
    private var previousProcessJiffies: Long? = null
    private var previousProcessNanos: Long? = null

    @Synchronized
    fun sample(instanceId: String, runtimeType: RuntimeType, processCount: Int = 0): ResourceSample? {
        val statText = runCatching { File("/proc/stat").readText() }.getOrNull()
        val currentCpu = statText?.let { ProcStatParser.parseCpuLine(it) }
        val cpuPercent = if (currentCpu != null) {
            val pct = previousCpu?.let { ProcStatParser.cpuPercent(it, currentCpu) } ?: 0.0
            previousCpu = currentCpu
            pct
        } else {
            sampleProcessCpuPercent()
        }

        val memText = runCatching { File("/proc/meminfo").readText() }.getOrNull()
        val memory = memText?.let { MeminfoParser.parse(it) }
        val stat = StatFs(context.filesDir.absolutePath)
        val totalMb = stat.totalBytes / (1024 * 1024)
        val availableMb = stat.availableBytes / (1024 * 1024)
        val usedMb = (totalMb - availableMb).coerceAtLeast(0)

        return ResourceSample(
            instanceId = instanceId,
            runtimeType = runtimeType,
            cpuPercent = cpuPercent,
            memoryUsedMb = memory?.usedMb ?: 0L,
            memoryTotalMb = memory?.totalMb ?: 0L,
            diskUsedMb = usedMb,
            diskTotalMb = totalMb,
            processCount = processCount.coerceAtLeast(0),
            timestampMs = System.currentTimeMillis(),
        )
    }

    private fun sampleProcessCpuPercent(): Double {
        val stat = runCatching { File("/proc/self/stat").readText() }.getOrNull() ?: return 0.0
        val end = stat.lastIndexOf(')')
        if (end < 0) return 0.0
        val parts = stat.substring(end + 2).trim().split(Regex("\\s+"))
        if (parts.size < 13) return 0.0
        val utime = parts[11].toLongOrNull() ?: return 0.0
        val stime = parts[12].toLongOrNull() ?: return 0.0
        val total = utime + stime
        val nowNanos = System.nanoTime()
        val prevJiffies = previousProcessJiffies
        val prevNanos = previousProcessNanos
        previousProcessJiffies = total
        previousProcessNanos = nowNanos
        if (prevJiffies == null || prevNanos == null) return 0.0
        val deltaJiffies = total - prevJiffies
        val deltaSeconds = (nowNanos - prevNanos) / 1_000_000_000.0
        if (deltaJiffies <= 0 || deltaSeconds <= 0.0) return 0.0
        return (deltaJiffies / (deltaSeconds * 100.0) * 100.0).coerceIn(0.0, 100.0)
    }
}
