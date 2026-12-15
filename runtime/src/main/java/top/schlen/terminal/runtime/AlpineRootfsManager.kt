// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

package top.schlen.terminal.runtime

import android.content.Context
import android.system.Os
import android.util.Log
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.zip.GZIPInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream

class AlpineRootfsManager(
    private val context: Context,
    instanceId: String = "default",
) {
    private val root = File(context.filesDir, "instances/$instanceId")
    private val cache = File(context.cacheDir, "downloads")
    private val version = "3.25.0"
    private val fileName = "alpine-minirootfs-$version-aarch64.tar.gz"
    private val expectedSha256 = "d5b86450b26f7c28fd3a9384615e5b7054d1fb16addcabd8444478598dfb7672"
    private val rootfsFormatVersion = "$version-symlink-v1"
    private val marker = File(root, ".rootfs-format")

    fun isInstalled(): Boolean {
        val sh = File(root, "bin/sh")
        val shPresent = sh.exists() || java.nio.file.Files.isSymbolicLink(sh.toPath())
        return shPresent && marker.exists() && marker.readText().trim() == rootfsFormatVersion
    }

    fun install(alpineBaseUrls: List<String>): Boolean {
        if (isInstalled()) return true
        Log.i("SchlenRootfs", "install start roots=${alpineBaseUrls.size}")
        cache.mkdirs()
        if (root.exists()) root.deleteRecursively()
        root.mkdirs()

        val archive = File(cache, fileName)
        if (!archive.exists() || !archive.sha256().equals(expectedSha256, ignoreCase = true)) {
            val bytes = downloadFirstValid(alpineBaseUrls) ?: return false
            FileOutputStream(archive).use { it.write(bytes) }
            Log.i("SchlenRootfs", "download cached bytes=${bytes.size}")
        }

        val actualSha = archive.sha256()
        if (!actualSha.equals(expectedSha256, ignoreCase = true)) {
            Log.e("SchlenRootfs", "sha mismatch expected=$expectedSha256 actual=$actualSha")
            return false
        }

        GZIPInputStream(archive.inputStream()).use { gzip ->
            TarArchiveInputStream(gzip).use { tar ->
                var entry = tar.nextTarEntry
                while (entry != null) {
                    val safeName = entry.name.removePrefix("./").replace("\\", "/")
                    if (safeName.startsWith("../") || safeName.contains("/../")) {
                        entry = tar.nextTarEntry
                        continue
                    }
                    val target = File(root, safeName)
                    if (entry.isDirectory) {
                        target.mkdirs()
                    } else if (entry.isSymbolicLink) {
                        target.parentFile?.mkdirs()
                        removeExisting(target)
                        try {
                            Os.symlink(entry.linkName, target.absolutePath)
                        } catch (t: Throwable) {
                            Log.e("SchlenRootfs", "symlink failed ${entry.name} -> ${entry.linkName}: ${t.message}")
                        }
                    } else if (entry.isLink) {
                        val linkName = entry.linkName.removePrefix("./").replace("\\", "/")
                        if (linkName.startsWith("../") || linkName.contains("/../")) {
                            entry = tar.nextTarEntry
                            continue
                        }
                        val source = File(root, linkName)
                        target.parentFile?.mkdirs()
                        removeExisting(target)
                        try {
                            Os.link(source.absolutePath, target.absolutePath)
                        } catch (t: Throwable) {
                            if (source.exists()) source.copyTo(target, overwrite = true)
                            else Log.e("SchlenRootfs", "hardlink missing ${entry.name} -> $linkName")
                        }
                    } else {
                        target.parentFile?.mkdirs()
                        removeExisting(target)
                        FileOutputStream(target).use { output -> tar.copyTo(output) }
                        if (entry.mode and 0b111000 != 0) target.setExecutable(true, false)
                    }
                    entry = tar.nextTarEntry
                }
            }
        }
        marker.writeText(rootfsFormatVersion)
        ensureRuntimeConfig()
        Log.i("SchlenRootfs", "extract done installed=${isInstalled()}")
        return isInstalled()
    }

    fun ensureRuntimeConfig() {
        if (!root.exists()) return
        val resolv = File(root, "etc/resolv.conf")
        resolv.parentFile?.mkdirs()
        if (!resolv.exists() || resolv.readText().isBlank()) {
            resolv.writeText("nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
        }
    }

    private fun removeExisting(target: File) {
        if (target.exists() || java.nio.file.Files.isSymbolicLink(target.toPath())) {
            target.delete()
        }
    }

    private fun downloadFirstValid(urls: List<String>): ByteArray? {
        val executor: ExecutorService = Executors.newFixedThreadPool(urls.size.coerceAtLeast(1))
        try {
            val tasks = mutableListOf<Future<ByteArray?>>()
            urls.forEach { base ->
                tasks += executor.submit(Callable {
                    try {
                        val url = base + fileName
                        Log.i("SchlenRootfs", "try $url")
                        val bytes = URL(url).openStream().use { it.readBytes() }
                        val sha = ByteArrayInputStream(bytes).sha256()
                        if (sha.equals(expectedSha256, ignoreCase = true)) {
                            Log.i("SchlenRootfs", "valid from $url bytes=${bytes.size}")
                            bytes
                        } else {
                            Log.w("SchlenRootfs", "sha mismatch from $url actual=$sha")
                            null
                        }
                    } catch (t: Throwable) {
                        Log.w("SchlenRootfs", "failed ${base + fileName}: ${t.message}")
                        null
                    }
                })
            }
            for (task in tasks) {
                val result = task.get()
                if (result != null) return result
            }
            return null
        } finally {
            executor.shutdownNow()
        }
    }

    fun path(): String = root.absolutePath

    private fun ByteArrayInputStream.sha256(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(8192)
        while (true) {
            val n = read(buffer)
            if (n <= 0) break
            digest.update(buffer, 0, n)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun File.sha256(): String {
        if (!exists()) return ""
        val digest = MessageDigest.getInstance("SHA-256")
        inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n <= 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
