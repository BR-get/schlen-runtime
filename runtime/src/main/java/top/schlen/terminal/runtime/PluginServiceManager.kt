// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

package top.schlen.terminal.runtime

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import top.schlen.terminal.pluginhost.PluginPermissionStore
import top.schlen.terminal.pluginhost.PluginRepository
import top.schlen.terminal.pluginhost.PluginRuntimePlanner
import top.schlen.terminal.pluginhost.ProviderRegistryStore
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/** Generic plugin service lifecycle manager using the default PRoot instance. */
class PluginServiceManager(
    private val context: Context,
    private val nativeLibraryDir: String,
) {
    private data class RunningPlugin(
        val pluginId: String,
        val process: Process,
        val port: Int?,
        val healthUrl: String?,
        val logFile: File,
        var state: String = "starting",
        val startedAt: Long = System.currentTimeMillis(),
    )

    private val running = ConcurrentHashMap<String, RunningPlugin>()
    private val permissions = PluginPermissionStore(context)
    private val repository = PluginRepository(context)
    private val planner = PluginRuntimePlanner(permissions)
    private val providers = ProviderRegistryStore(context)

    @Synchronized
    fun start(pluginId: String): String {
        val plugin = repository.scan().firstOrNull { it.manifest.id == pluginId }
            ?: throw IllegalArgumentException("plugin not found: $pluginId")
        val permissions = this.permissions
        val plan = planner.plan(plugin)
        if (!plan.runnable) throw IllegalStateException(plan.reason ?: "plugin is not runnable")
        if (!permissions.isEnabled(pluginId)) throw IllegalStateException("plugin is not enabled")
        stopInternal(pluginId, updateProvider = false)

        val manifest = plugin.manifest
        val runtime = manifest.runtime ?: throw IllegalStateException("runtime missing")
        val rootfs = File(context.filesDir, "instances/default")
        if (!rootfs.isDirectory) throw IllegalStateException("default PRoot rootfs not found: ${rootfs.absolutePath}")
        val guestDir = "/opt/schlen/plugins/${manifest.name}"
        val hostGuestDir = File(rootfs, guestDir.removePrefix("/"))
        if (!File(hostGuestDir, runtime.entry).isFile) {
            throw IllegalStateException("plugin code not installed in PRoot instance: $guestDir/${runtime.entry}")
        }
        val proot = File(nativeLibraryDir, "libproot.so")
        val loader = File(nativeLibraryDir, "libproot_loader.so")
        if (!proot.isFile) throw IllegalStateException("libproot.so missing in nativeLibraryDir")

        val port = plan.port ?: 8788
        val runner = when (runtime.type.lowercase()) {
            "python", "python3" -> "/usr/bin/python3"
            "shell", "sh", "bash" -> "/bin/sh"
            else -> throw IllegalStateException("unsupported plugin runtime type: ${runtime.type}")
        }
        val args = runtime.args.map { it.replace("\${PORT}", port.toString()) }
        val command = mutableListOf(
            proot.absolutePath,
            "-r", rootfs.absolutePath,
            "-b", "/proc",
            "-b", "/dev",
            "-w", guestDir,
            "-0",
            runner,
            runtime.entry,
        )
        command.addAll(args)

        val logsDir = File(context.filesDir, "plugins/runtime").apply { mkdirs() }
        val logFile = File(logsDir, "${manifest.name}.log")
        val builder = ProcessBuilder(command)
        builder.directory(File("/"))
        builder.redirectErrorStream(true)
        builder.redirectOutput(ProcessBuilder.Redirect.to(logFile))
        val environment = builder.environment()
        environment["PROOT_TMP_DIR"] = File(rootfs, "tmp").absolutePath
        environment["PROOT_LOADER"] = loader.absolutePath
        environment["LD_LIBRARY_PATH"] = nativeLibraryDir
        environment["HOME"] = "/root"
        environment["USER"] = "root"
        environment["SCHLEN_PLUGIN_ID"] = manifest.id
        environment["SCHLEN_PLUGIN_ROOT"] = guestDir
        environment["PORT"] = port.toString()
        runtime.env.forEach { (key, value) ->
            environment[key] = value.replace("\${PORT}", port.toString())
        }

        val process = builder.start()
        val entry = RunningPlugin(
            pluginId = pluginId,
            process = process,
            port = port,
            healthUrl = plan.healthUrl,
            logFile = logFile,
        )
        running[pluginId] = entry
        providers.setHealth(pluginId, "starting")

        val healthy = waitForHealth(entry, 15_000L)
        if (!healthy || !process.isAlive) {
            val tail = logTail(logFile)
            stopInternal(pluginId, updateProvider = false)
            providers.setHealth(pluginId, "unhealthy")
            throw IllegalStateException("plugin health check failed (${plan.healthUrl ?: "no health url"}): $tail")
        }
        entry.state = "running"
        providers.setHealth(pluginId, "healthy")
        return "plugin started: ${manifest.name} port=$port health=${plan.healthUrl ?: "-"}"
    }

    @Synchronized
    fun stop(pluginId: String): String {
        val existed = stopInternal(pluginId, updateProvider = true)
        return if (existed) "plugin stopped: $pluginId" else "plugin was not running: $pluginId"
    }

    private fun stopInternal(pluginId: String, updateProvider: Boolean): Boolean {
        val entry = running.remove(pluginId) ?: return false
        val process = entry.process
        val rootPid = processPid(process)
        if (rootPid > 0) {
            val pids = mutableListOf<Int>()
            collectDescendantPids(rootPid, pids)
            pids.reversed().forEach { pid ->
                runCatching { android.os.Process.sendSignal(pid, 9) }
            }
            runCatching { android.os.Process.sendSignal(rootPid, 9) }
        }
        if (process.isAlive) {
            runCatching { process.destroyForcibly() }
        }
        if (updateProvider) providers.setHealth(pluginId, "stopped")
        return true
    }

    private fun collectDescendantPids(pid: Int, out: MutableList<Int>) {
        runCatching {
            val seen = out.toMutableSet()
            fun addChildren(parent: Int) {
                val procDirs = File("/proc").listFiles() ?: return
                for (dir in procDirs) {
                    val childPid = dir.name.toIntOrNull() ?: continue
                    if (childPid in seen) continue
                    val statText = runCatching { File(dir, "stat").readText() }.getOrNull() ?: continue
                    val close = statText.lastIndexOf(')')
                    if (close < 0) continue
                    val fields = statText.substring(close + 1).trim().split(Regex("\\s+"))
                    val ppid = fields.getOrNull(1)?.toIntOrNull() ?: continue
                    if (ppid == parent) {
                        seen += childPid
                        out += childPid
                        addChildren(childPid)
                    }
                }
            }
            addChildren(pid)
        }
    }

    private fun processPid(process: Process): Int = runCatching {
        val field = process.javaClass.getDeclaredField("pid")
        field.isAccessible = true
        field.getInt(process)
    }.getOrDefault(-1)

    private fun waitForHealth(entry: RunningPlugin, timeoutMs: Long): Boolean {
        val url = entry.healthUrl ?: return entry.process.isAlive
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!entry.process.isAlive) return false
            if (checkHealth(url)) return true
            Thread.sleep(400)
        }
        return false
    }

    private fun checkHealth(url: String): Boolean = runCatching {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 900
            readTimeout = 900
        }
        try {
            connection.connect()
            connection.responseCode in 200..299
        } finally {
            connection.disconnect()
        }
    }.getOrDefault(false)

    private fun logTail(file: File): String = runCatching {
        if (!file.isFile) return@runCatching "no log"
        val lines = file.readLines().takeLast(12)
        lines.joinToString(" | ").takeLast(1000)
    }.getOrDefault("log unreadable")

    fun statusJson(): JSONObject {
        val root = JSONObject()
        val array = JSONArray()
        running.values.sortedBy { it.pluginId }.forEach { entry ->
            array.put(JSONObject().apply {
                put("pluginId", entry.pluginId)
                put("state", if (entry.process.isAlive) entry.state else "exited")
                put("pid", processPid(entry.process))
                put("port", entry.port ?: JSONObject.NULL)
                put("healthUrl", entry.healthUrl ?: JSONObject.NULL)
                put("logFile", entry.logFile.absolutePath)
                put("uptimeMs", System.currentTimeMillis() - entry.startedAt)
            })
        }
        root.put("running", array)
        val plugins = JSONArray()
        repository.scan().forEach { plugin ->
            val plan = planner.plan(plugin)
            val entry = running[plugin.manifest.id]
            plugins.put(JSONObject().apply {
                put("id", plugin.manifest.id)
                put("name", plugin.manifest.name)
                put("enabled", permissions.isEnabled(plugin.manifest.id))
                put("runnable", plan.runnable)
                put("reason", plan.reason ?: JSONObject.NULL)
                put("running", entry != null && entry.process.isAlive)
                put("state", if (entry != null && entry.process.isAlive) entry.state else "stopped")
            })
        }
        root.put("plugins", plugins)
        return root
    }
}
