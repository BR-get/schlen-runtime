// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

package top.schlen.terminal.runtime

import android.content.Context
import com.winlator.runtime.WinlatorRuntime
import org.json.JSONArray
import org.json.JSONObject
import top.schlen.terminal.runtime.api.AssetProgress
import java.io.File

/** Bridges ST's AssetStore and PTY session manager to the LGPL Winlator runtime module. */
class WindowsRuntimeManager(
    private val context: Context,
    private val assets: AssetStore,
) {
    private val assetDir = File(context.filesDir, "asset-store/winlator-runtime-st")
    private val runtime: WinlatorRuntime by lazy { WinlatorRuntime(context, assetDir) }

    fun prepare(onProgress: ((AssetProgress) -> Unit)? = null): Result<String> = runCatching {
        val files = assets.ensureGroup(GROUP_ID, onProgress).getOrThrow()
        if (!runtime.prepareSystemFiles(null)) {
            throw IllegalStateException("Winlator system files prepare failed")
        }
        runtime.ensureContainer()
        "prepared ${files.size} assets; " + describe()
    }

    fun openConsole(pty: PtySessionManager, guestExecutable: String = "wine cmd"): Result<String> = runCatching {
        val containers = runtime.listContainers()
        val container = containers.lastOrNull()
            ?: throw IllegalStateException("no Windows container; prepare the Windows runtime first")
        val command = runtime.openConsoleCommand(container, guestExecutable)
            ?: throw IllegalStateException("Windows runtime is not prepared")
        if (!pty.openRaw(command)) {
            runtime.closeConsole()
            throw IllegalStateException("failed to open PTY for Windows console")
        }
        "Windows console started (${container.name}): $guestExecutable"
    }

    fun closeConsole() {
        runCatching { runtime.closeConsole() }
    }

    fun describe(): String = runCatching { runtime.describeState() }.getOrDefault("windows runtime unavailable")

    fun statusJson(): JSONObject {
        val json = JSONObject()
        return runCatching {
            json.put("prepared", runtime.isPrepared())
            json.put("assetDir", assetDir.absolutePath)
            val containers = JSONArray()
            runtime.listContainers().forEach { container ->
                containers.put(JSONObject().apply {
                    put("id", container.id)
                    put("name", container.name)
                })
            }
            json.put("containers", containers)
            json
        }.getOrElse { error ->
            json.put("prepared", false)
            json.put("error", error.message ?: error.javaClass.simpleName)
            json
        }
    }

    companion object {
        const val GROUP_ID = "winlator-runtime-st"
    }
}
