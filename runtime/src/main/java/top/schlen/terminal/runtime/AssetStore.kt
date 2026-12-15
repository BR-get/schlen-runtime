// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

package top.schlen.terminal.runtime

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import top.schlen.terminal.runtime.api.AssetAccess
import top.schlen.terminal.runtime.api.AssetArtifact
import top.schlen.terminal.runtime.api.AssetDownloadState
import top.schlen.terminal.runtime.api.AssetManifest
import top.schlen.terminal.runtime.api.AssetProgress
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Versioned runtime asset store backed by BR-get/schlen-assets Releases.
 *
 * Files are cached under filesDir/asset-store/<groupId>/<fileName> and verified
 * by SHA256 before use. Downloads use a .part file and HTTP Range requests for
 * resume. The manifest can be refreshed from the remote repository, with the
 * bundled app asset manifest as the offline fallback.
 */
class AssetStore private constructor(context: Context) : AssetAccess {
    private val appContext = context.applicationContext
    private val storeRoot = File(appContext.filesDir, "asset-store")
    private val manifestCache = File(storeRoot, "manifest.json")
    private val states = ConcurrentHashMap<String, AssetProgress>()

    @Volatile
    private var cachedManifest: AssetManifest? = null
    @Volatile
    private var manifestOrigin: String = "bundled"

    @Synchronized
    fun loadManifest(): AssetManifest {
        cachedManifest?.let { return it }
        val bundledText = appContext.assets.open(BUNDLED_MANIFEST_ASSET).bufferedReader().use { it.readText() }
        val bundled = AssetManifestParser.parse(bundledText)
        val fromCache = manifestCache.takeIf { it.isFile }?.let { file ->
            runCatching { AssetManifestParser.parse(file.readText()) }.onFailure {
                Log.w(TAG, "ignoring invalid cached manifest: ${it.message}")
            }.getOrNull()
        }
        if (fromCache != null && compareVersions(fromCache.assetSetVersion, bundled.assetSetVersion) >= 0) {
            manifestOrigin = "cached"
            cachedManifest = fromCache
            return fromCache
        }
        if (fromCache != null) {
            // A new APK bundles a newer asset set; drop the stale remote cache.
            runCatching { manifestCache.delete() }
        }
        manifestOrigin = "bundled"
        cachedManifest = bundled
        return bundled
    }

    private fun compareVersions(left: String, right: String): Int {
        val leftParts = left.split("-assets.").firstOrNull()?.split(".", "-") ?: left.split(".", "-")
        val rightParts = right.split("-assets.").firstOrNull()?.split(".", "-") ?: right.split(".", "-")
        val size = maxOf(leftParts.size, rightParts.size)
        for (i in 0 until size) {
            val a = leftParts.getOrNull(i)?.toIntOrNull()
            val b = rightParts.getOrNull(i)?.toIntOrNull()
            if (a != null && b != null) {
                if (a != b) return a.compareTo(b)
            } else {
                val c = leftParts.getOrNull(i).orEmpty().compareTo(rightParts.getOrNull(i).orEmpty())
                if (c != 0) return c
            }
        }
        return left.compareTo(right)
    }

    fun refreshManifest(): Result<AssetManifest> = runCatching {
        val text = httpGetText(MANIFEST_REMOTE_URL)
        val manifest = AssetManifestParser.parse(text)
        storeRoot.mkdirs()
        val tmp = File(storeRoot, "manifest.json.part")
        tmp.writeText(text)
        moveReplace(tmp, manifestCache)
        manifestOrigin = "remote"
        cachedManifest = manifest
        Log.i(TAG, "manifest refreshed: ${manifest.assetSetVersion}")
        manifest
    }

    override fun groupVersion(groupId: String): String? = runCatching { loadManifest().group(groupId)?.version }.getOrNull()

    @Synchronized
    fun ensureGroup(
        groupId: String,
        onProgress: ((AssetProgress) -> Unit)? = null,
    ): Result<List<File>> = runCatching {
        val manifest = loadManifest()
        val group = manifest.group(groupId)
            ?: throw IllegalArgumentException("unknown asset group: $groupId")
        group.artifacts.map { artifact ->
            ensureArtifact(manifest, groupId, artifact, onProgress)
        }
    }

    override fun ensureArtifact(groupId: String, artifactId: String): Result<File> =
        ensureArtifact(groupId, artifactId, null)

    @Synchronized
    fun ensureArtifact(
        groupId: String,
        artifactId: String,
        onProgress: ((AssetProgress) -> Unit)?,
    ): Result<File> = runCatching {
        val manifest = loadManifest()
        val group = manifest.group(groupId)
            ?: throw IllegalArgumentException("unknown asset group: $groupId")
        val artifact = group.artifactById(artifactId)
            ?: group.artifactByFileName(artifactId)
            ?: throw IllegalArgumentException("unknown asset: $groupId/$artifactId")
        ensureArtifact(manifest, groupId, artifact, onProgress)
    }

    private fun ensureArtifact(
        manifest: AssetManifest,
        groupId: String,
        artifact: AssetArtifact,
        onProgress: ((AssetProgress) -> Unit)?,
    ): File {
        val target = cacheFile(groupId, artifact)
        val marker = markerFile(target)
        if (target.isFile && target.length() == artifact.sizeBytes) {
            if (isFastVerified(target, artifact)) {
                publish(groupId, artifact, artifact.sizeBytes, AssetDownloadState.VERIFIED, null, onProgress)
                return target
            }
            if (sha256(target).equals(artifact.sha256, ignoreCase = true)) {
                writeMarker(marker, artifact, target)
                publish(groupId, artifact, artifact.sizeBytes, AssetDownloadState.VERIFIED, null, onProgress)
                return target
            }
            runCatching { target.delete() }
            runCatching { marker.delete() }
        } else if (target.exists()) {
            runCatching { target.delete() }
            runCatching { marker.delete() }
        }

        target.parentFile?.mkdirs()
        val part = partFile(target)
        if (part.isFile && part.length() > artifact.sizeBytes) runCatching { part.delete() }
        val startBytes = if (part.isFile) part.length() else 0L
        publish(groupId, artifact, startBytes, AssetDownloadState.DOWNLOADING, null, onProgress)

        val candidates = buildCandidateUrls(manifest, artifact)
        var lastError: Throwable? = null
        for (url in candidates) {
            repeat(MAX_ATTEMPTS_PER_URL) {
                try {
                    downloadFromUrl(groupId, artifact, url, part, target, marker, onProgress)
                    // Re-check the target after the atomic replace.
                    if (target.isFile && isFastVerified(target, artifact)) {
                        publish(groupId, artifact, artifact.sizeBytes, AssetDownloadState.VERIFIED, null, onProgress)
                        return target
                    }
                    throw IOException("downloaded file failed post-verify: ${artifact.fileName}")
                } catch (t: Throwable) {
                    lastError = t
                    Log.w(TAG, "asset attempt failed ${artifact.fileName} via $url: ${t.message}")
                    if (t.message?.contains("sha256 mismatch") == true) {
                        runCatching { part.delete() }
                    }
                }
            }
        }
        val message = lastError?.message ?: "download failed"
        publish(groupId, artifact, if (part.isFile) part.length() else 0L, AssetDownloadState.FAILED, message, onProgress)
        throw IOException("failed to download ${artifact.fileName}: $message", lastError)
    }

    private fun downloadFromUrl(
        groupId: String,
        artifact: AssetArtifact,
        url: String,
        part: File,
        target: File,
        marker: File,
        onProgress: ((AssetProgress) -> Unit)?,
    ) {
        val existing = if (part.isFile) part.length() else 0L
        val useRange = existing in 1 until artifact.sizeBytes
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "SchlenTerminal-AssetStore/1")
            if (useRange) setRequestProperty("Range", "bytes=$existing-")
        }
        try {
            connection.connect()
            val code = connection.responseCode
            if (code == 416) {
                runCatching { part.delete() }
                throw IOException("HTTP 416 range not satisfiable from $url")
            }
            if (code != 200 && code != 206) {
                throw IOException("HTTP $code from $url")
            }
            val append = code == 206 && existing in 1 until artifact.sizeBytes
            if (!append) {
                runCatching { part.delete() }
            }
            var downloaded = if (append) existing else 0L
            var lastNotify = 0L
            publish(groupId, artifact, downloaded, AssetDownloadState.DOWNLOADING, null, onProgress)
            connection.inputStream.use { input ->
                FileOutputStream(part, append).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count <= 0) break
                        output.write(buffer, 0, count)
                        downloaded += count
                        val now = System.currentTimeMillis()
                        if (now - lastNotify >= PROGRESS_INTERVAL_MS) {
                            publish(groupId, artifact, downloaded, AssetDownloadState.DOWNLOADING, null, onProgress)
                            lastNotify = now
                        }
                    }
                }
            }
            if (downloaded != artifact.sizeBytes) {
                throw IOException("size mismatch for ${artifact.fileName}: expected=${artifact.sizeBytes} actual=$downloaded from $url")
            }
            val actual = sha256(part)
            if (!actual.equals(artifact.sha256, ignoreCase = true)) {
                runCatching { part.delete() }
                throw IOException("sha256 mismatch for ${artifact.fileName}: expected=${artifact.sha256} actual=$actual")
            }
            moveReplace(part, target)
            writeMarker(marker, artifact, target)
        } finally {
            connection.disconnect()
        }
    }

    fun clearGroup(groupId: String?): Int {
        val manifest = loadManifest()
        val groups = if (groupId.isNullOrBlank() || groupId.equals("all", ignoreCase = true)) {
            manifest.groups.map { it.id }
        } else {
            listOfNotNull(manifest.group(groupId)?.id ?: groupId.takeIf { it.isNotBlank() })
        }
        var removed = 0
        groups.forEach { id ->
            val dir = File(storeRoot, id)
            if (dir.exists()) {
                removed += dir.walkTopDown().count { it.isFile }
                dir.deleteRecursively()
            }
            states.keys.removeIf { it.startsWith("$id/") }
        }
        return removed
    }

    fun statusJson(): JSONObject {
        val manifest = loadManifest()
        val root = JSONObject()
        root.put("schemaVersion", manifest.schemaVersion)
        root.put("assetSetVersion", manifest.assetSetVersion)
        root.put("releaseTag", manifest.releaseTag)
        root.put("licenseNotice", manifest.licenseNotice)
        root.put("manifestOrigin", manifestOrigin)
        root.put("storePath", storeRoot.absolutePath)
        root.put("mirrorCount", manifest.mirrorPrefixes.size)
        val groups = JSONArray()
        manifest.groups.forEach { group ->
            val groupJson = JSONObject()
            groupJson.put("id", group.id)
            groupJson.put("engine", group.engine)
            groupJson.put("version", group.version)
            groupJson.put("description", group.description)
            groupJson.put("runtimeTargets", JSONArray(group.runtimeTargets))
            val artifactsJson = JSONArray()
            var verified = 0
            var failed = 0
            var downloading = 0
            var totalBytes = 0L
            var verifiedBytes = 0L
            group.artifacts.forEach { artifact ->
                val target = cacheFile(group.id, artifact)
                totalBytes += artifact.sizeBytes
                val progress = progressFor(group.id, artifact, target)
                when (progress.state) {
                    AssetDownloadState.VERIFIED -> {
                        verified += 1
                        verifiedBytes += artifact.sizeBytes
                    }
                    AssetDownloadState.FAILED -> failed += 1
                    AssetDownloadState.DOWNLOADING -> downloading += 1
                    AssetDownloadState.MISSING -> Unit
                }
                artifactsJson.put(JSONObject().apply {
                    put("id", artifact.id)
                    put("fileName", artifact.fileName)
                    put("sizeBytes", artifact.sizeBytes)
                    put("downloadedBytes", progress.bytesDownloaded)
                    put("percent", progress.percent)
                    put("state", progress.state.name.lowercase())
                    put("license", artifact.license)
                    put("licenseFile", artifact.licenseFile)
                    put("sourceUrl", artifact.sourceUrl)
                    put("installPath", artifact.installPath)
                    if (!progress.error.isNullOrBlank()) put("error", progress.error)
                })
            }
            val state = when {
                verified == group.artifacts.size -> "verified"
                failed > 0 -> "failed"
                downloading > 0 -> "downloading"
                verified > 0 -> "partial"
                else -> "missing"
            }
            groupJson.put("state", state)
            groupJson.put("totalArtifacts", group.artifacts.size)
            groupJson.put("verifiedArtifacts", verified)
            groupJson.put("totalBytes", totalBytes)
            groupJson.put("verifiedBytes", verifiedBytes)
            groupJson.put("artifacts", artifactsJson)
            groups.put(groupJson)
        }
        root.put("groups", groups)
        return root
    }

    private fun progressFor(groupId: String, artifact: AssetArtifact, target: File): AssetProgress {
        if (isFastVerified(target, artifact)) {
            return AssetProgress(groupId, artifact.id, artifact.fileName, artifact.sizeBytes, artifact.sizeBytes, AssetDownloadState.VERIFIED)
        }
        val key = stateKey(groupId, artifact)
        val recorded = states[key]
        if (recorded != null && recorded.state != AssetDownloadState.FAILED) {
            if (recorded.state == AssetDownloadState.VERIFIED) {
                return recorded.copy(state = AssetDownloadState.MISSING, bytesDownloaded = 0L, error = null)
            }
            return recorded
        }
        return recorded ?: AssetProgress(groupId, artifact.id, artifact.fileName, 0L, artifact.sizeBytes, AssetDownloadState.MISSING)
    }

    private fun publish(
        groupId: String,
        artifact: AssetArtifact,
        bytes: Long,
        state: AssetDownloadState,
        error: String?,
        onProgress: ((AssetProgress) -> Unit)?,
    ) {
        val progress = AssetProgress(groupId, artifact.id, artifact.fileName, bytes, artifact.sizeBytes, state, error)
        states[stateKey(groupId, artifact)] = progress
        runCatching { onProgress?.invoke(progress) }
    }

    private fun buildCandidateUrls(manifest: AssetManifest, artifact: AssetArtifact): List<String> {
        val mirrors = manifest.mirrorPrefixes
            .filter { it.isNotBlank() }
            .map { prefix -> prefix.trimEnd('/') + "/" + artifact.url }
        return (mirrors + artifact.url).distinct()
    }

    private fun cacheFile(groupId: String, artifact: AssetArtifact): File = File(File(storeRoot, groupId), artifact.fileName)

    private fun partFile(target: File): File = File(target.parentFile, target.name + ".part")

    private fun markerFile(target: File): File = File(target.parentFile, target.name + ".sha256")

    private fun writeMarker(marker: File, artifact: AssetArtifact, target: File) {
        marker.parentFile?.mkdirs()
        val tmp = File(marker.parentFile, marker.name + ".part")
        tmp.writeText("${artifact.sha256.lowercase()}\n${target.length()}\n${target.lastModified()}\n")
        moveReplace(tmp, marker)
    }

    private fun isFastVerified(target: File, artifact: AssetArtifact): Boolean {
        if (!target.isFile || target.length() != artifact.sizeBytes) return false
        val marker = markerFile(target)
        if (!marker.isFile) return false
        val lines = runCatching { marker.readLines() }.getOrNull() ?: return false
        if (lines.size < 3) return false
        return lines[0].trim().equals(artifact.sha256, ignoreCase = true) &&
            lines[1].trim().toLongOrNull() == target.length() &&
            lines[2].trim().toLongOrNull() == target.lastModified()
    }

    private fun stateKey(groupId: String, artifact: AssetArtifact): String = "$groupId/${artifact.id}"

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count <= 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun moveReplace(source: File, target: File) {
        target.parentFile?.mkdirs()
        try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Throwable) {
            if (target.exists()) target.delete()
            if (!source.renameTo(target)) {
                source.copyTo(target, overwrite = true)
                source.delete()
            }
        }
    }

    private fun httpGetText(url: String): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "SchlenTerminal-AssetStore/1")
        }
        try {
            connection.connect()
            val code = connection.responseCode
            if (code !in 200..299) throw IOException("HTTP $code from $url")
            val bytes = connection.inputStream.use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count <= 0) break
                    total += count
                    if (total > MAX_MANIFEST_BYTES) throw IOException("manifest too large")
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            return String(bytes, Charsets.UTF_8)
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private const val TAG = "SchlenAssets"
        private const val BUNDLED_MANIFEST_ASSET = "asset-manifest.json"
        const val MANIFEST_REMOTE_URL = "https://raw.githubusercontent.com/BR-get/schlen-assets/main/MANIFEST.json"
        private const val CONNECT_TIMEOUT_MS = 20_000
        private const val READ_TIMEOUT_MS = 60_000
        private const val PROGRESS_INTERVAL_MS = 250L
        private const val MAX_ATTEMPTS_PER_URL = 2
        private const val MAX_MANIFEST_BYTES = 4 * 1024 * 1024

        @Volatile
        private var instance: AssetStore? = null

        fun get(context: Context): AssetStore {
            val appContext = context.applicationContext
            return instance ?: synchronized(this) {
                instance ?: AssetStore(appContext).also { instance = it }
            }
        }
    }
}
