// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

package top.schlen.terminal.runtime

import android.content.Context
import org.json.JSONObject
import top.schlen.terminal.runtime.api.AssetProgress
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

/**
 * ST-side Windows Runtime manager. Assets are downloaded by ST AssetStore and synchronized
 * to a shared media directory; ST MainActivity launches the com.winlator BridgeActivity
 * and the terminal stream is bridged over a loopback TCP socket.
 */
class WindowsRuntimeManager(
    private val context: Context,
    private val assets: AssetStore,
) {
    private val sharedAssetDir: File
        get() {
            val media = context.getExternalMediaDirs()?.firstOrNull()
            val base = media ?: File("/sdcard/Android/media/${context.packageName}")
            return File(base, "winlator-assets")
        }

    fun prepare(onProgress: ((AssetProgress) -> Unit)? = null): Result<String> = runCatching {
        val files = assets.ensureGroup(GROUP_ID, onProgress).getOrThrow()
        syncSharedAssets(files)
        "assets synced: ${files.size} files -> ${sharedAssetDir.absolutePath}"
    }

    private fun syncSharedAssets(files: List<File>) {
        val targetDir = sharedAssetDir
        if (!targetDir.mkdirs() && !targetDir.isDirectory) {
            throw IllegalStateException("cannot create shared asset directory: ${targetDir.absolutePath}")
        }
        for (source in files) {
            val target = File(targetDir, source.name)
            if (!target.isFile || target.length() != source.length() || target.lastModified() != source.lastModified()) {
                source.inputStream().use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
                target.setLastModified(source.lastModified())
            }
        }
    }

    fun openConsole(pty: PtySessionManager, guestExecutable: String = "wine cmd"): Result<String> = runCatching {
        val cached = assets.ensureGroup(GROUP_ID).getOrThrow()
        syncSharedAssets(cached)
        var lastError: Exception? = null
        var connected: Socket? = null
        for (attempt in 0 until 60) {
            try {
                val socket = Socket()
                socket.connect(InetSocketAddress("127.0.0.1", BRIDGE_PORT), 400)
                connected = socket
                break
            } catch (error: Exception) {
                lastError = error
                runCatching { Thread.sleep(200) }
            }
        }
        val socket = connected ?: throw IllegalStateException(
            "cannot connect to com.winlator loopback bridge: ${lastError?.message}"
        )
        if (!pty.openSocket(socket)) {
            runCatching { socket.close() }
            throw IllegalStateException("failed to open ST socket bridge")
        }
        val command = guestExecutable.ifBlank { "wine cmd" }
        "Windows console bridge connected: $command"
    }

    fun closeConsole() {
        // The socket close in PtySessionManager causes BridgeActivity to terminate the runtime process.
    }

    fun describe(): String = "loopback bridge 127.0.0.1:$BRIDGE_PORT"

    fun statusJson(): JSONObject = JSONObject().apply {
        put("prepared", true)
        put("assetDir", sharedAssetDir.absolutePath)
        put("companionBound", false)
        put("mode", "loopback-activity")
        put("port", BRIDGE_PORT)
    }

    companion object {
        const val GROUP_ID = "winlator-runtime"
        const val BRIDGE_PORT = 28765
    }
}
