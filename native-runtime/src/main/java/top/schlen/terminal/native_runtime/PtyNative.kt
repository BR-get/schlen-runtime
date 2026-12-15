// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

package top.schlen.terminal.native_runtime

class PtyNative private constructor() {
    external fun nativeOpen(command: String, callback: OutputCallback): Int
    external fun nativeWrite(id: Int, bytes: ByteArray)
    external fun nativeResize(id: Int, columns: Int, rows: Int)
    external fun nativeClose(id: Int)

    fun interface OutputCallback {
        fun onOutput(bytes: ByteArray)
    }

    companion object {
        init {
            System.loadLibrary("schlen_pty")
        }

        val instance = PtyNative()
    }
}
