// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

package top.schlen.terminal.runtime

import android.os.RemoteException
import top.schlen.terminal.ipc.IRuntimeCallback
import top.schlen.terminal.ipc.OutputBatchDto
import top.schlen.terminal.native_runtime.PtyNative
import top.schlen.winlator.bridge.IConsoleBridge
import top.schlen.winlator.bridge.IConsoleCallback
import java.io.File
import android.util.Log
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class PtySessionManager {
    private val native = PtyNative.instance
    private val ptyId = AtomicInteger(-1)
    private val sequence = AtomicLong(0)
    private val callbacks = CopyOnWriteArrayList<Pair<String, IRuntimeCallback>>()

    @Volatile
    private var bridge: IConsoleBridge? = null

    @Volatile
    private var socket: java.net.Socket? = null

    private val outputCallback = PtyNative.OutputCallback { bytes -> emitOutput(bytes) }

    private fun emitOutput(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        val start = sequence.getAndAdd(bytes.size.toLong())
        val batch = OutputBatchDto(
            "pty-main",
            start,
            start + bytes.size,
            System.currentTimeMillis(),
            bytes,
            false,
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

    var nativeLibraryDir: String? = null
    var rootfsPath: String? = null

    fun open(command: String = "/system/bin/sh -i"): Boolean {
        return openInternal(buildContainerCommand(command))
    }

    /** Open a raw command without wrapping it in the PRoot container shell (used by Windows Runtime). */
    fun openRaw(command: String): Boolean {
        return openInternal(command)
    }

    private fun openInternal(actualCommand: String): Boolean {
        close()
        Log.i("SchlenPty", "open command=$actualCommand")
        val id = native.nativeOpen(actualCommand, outputCallback)
        return if (id >= 0) {
            ptyId.set(id)
            true
        } else {
            false
        }
    }

    private fun buildContainerCommand(fallback: String): String {
        val root = rootfsPath ?: return fallback
        val libDir = nativeLibraryDir ?: return fallback
        val proot = File(libDir, "libproot.so")
        val loader = File(libDir, "libproot_loader.so")
        val sh = File(root, "bin/sh")
        val shPresent = sh.exists() || java.nio.file.Files.isSymbolicLink(sh.toPath())
        Log.i("SchlenPty", "container check proot=${proot.exists()} path=${proot.absolutePath} sh=$shPresent loader=${loader.exists()}")
        if (!proot.exists() || !shPresent) return fallback
        val loaderEnv = if (loader.exists()) "PROOT_LOADER=${loader.absolutePath} " else ""
        val env = "HOME=/root PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin USER=root LOGNAME=root "
        return "$env$loaderEnv${proot.absolutePath} -r ${File(root).absolutePath} -b /proc -0 /bin/sh -i"
    }

    fun openSocket(connected: java.net.Socket): Boolean {
        close()
        socket = connected
        Thread({
            try {
                val input = connected.getInputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val count = input.read(buffer)
                    if (count <= 0) break
                    emitOutput(buffer.copyOf(count))
                }
            } catch (_: Exception) {
            } finally {
                if (socket === connected) {
                    socket = null
                    emitOutput("\r\n[windows console closed]\r\n".toByteArray())
                }
            }
        }, "SchlenWinSocket").start()
        return true
    }

    fun openBridge(service: IConsoleBridge, guestExecutable: String): Boolean {
        close()
        val callback = object : IConsoleCallback.Stub() {
            override fun onOutput(data: ByteArray?) {
                if (data != null) emitOutput(data)
            }

            override fun onExit(status: Int) {
                bridge = null
                emitOutput("\r\n[windows exit $status]\r\n".toByteArray())
            }

            override fun onError(message: String?) {
                bridge = null
                emitOutput("\r\n[windows error] ${message.orEmpty()}\r\n".toByteArray())
            }
        }
        return try {
            val result = service.startConsole(guestExecutable, callback)
            if (result == 0) {
                bridge = service
                true
            } else {
                false
            }
        } catch (error: Exception) {
            Log.e("SchlenPty", "bridge start failed", error)
            emitOutput("\r\n[windows bridge error] ${error.message}\r\n".toByteArray())
            false
        }
    }

    fun write(bytes: ByteArray) {
        val activeSocket = socket
        if (activeSocket != null) {
            if (bytes.isNotEmpty()) runCatching { activeSocket.getOutputStream().write(bytes); activeSocket.getOutputStream().flush() }
            return
        }
        val bridgeService = bridge
        if (bridgeService != null) {
            if (bytes.isNotEmpty()) runCatching { bridgeService.writeInput(bytes) }
            return
        }
        val id = ptyId.get()
        if (id >= 0 && bytes.isNotEmpty()) native.nativeWrite(id, bytes)
    }

    fun resize(columns: Int, rows: Int) {
        if (socket != null) return
        val bridgeService = bridge
        if (bridgeService != null) {
            runCatching { bridgeService.resize(columns, rows) }
            return
        }
        val id = ptyId.get()
        if (id >= 0) native.nativeResize(id, columns, rows)
    }

    fun close() {
        val activeSocket = socket
        socket = null
        if (activeSocket != null) runCatching { activeSocket.close() }
        val bridgeService = bridge
        bridge = null
        if (bridgeService != null) {
            runCatching { bridgeService.stopConsole() }
        }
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

    fun replay(fromSequence: Long) {
        // First milestone keeps the short-term output window in vtfx session memory.
        // A client that detects a gap calls syncRuntimeState and recreates the view.
        callbacks.forEach { (_, callback) ->
            try {
                callback.onError(
                    top.schlen.terminal.ipc.RuntimeErrorDto(
                        "REPLAY_NOT_IMPLEMENTED",
                        "Runtime replay cache is not implemented yet",
                        "session",
                        "pty-main",
                        System.currentTimeMillis(),
                    ),
                )
            } catch (_: RemoteException) {
            }
        }
    }
}
