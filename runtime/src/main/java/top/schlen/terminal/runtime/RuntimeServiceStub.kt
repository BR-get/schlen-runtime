// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

package top.schlen.terminal.runtime

import android.os.ParcelFileDescriptor
import org.json.JSONArray
import org.json.JSONObject
import top.schlen.terminal.credential.AndroidKeystoreCredentialStore
import top.schlen.terminal.ipc.*
import top.schlen.terminal.qemu.QemuSessionManager
import top.schlen.terminal.runtime.api.ResourceMonitor
import top.schlen.terminal.runtime.api.RuntimeType
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

class RuntimeServiceStub(private val application: android.app.Application) : IRuntimeService.Stub() {
    private val stateVersion = AtomicLong(0)
    private val assets = AssetStore.get(application)
    private val windows = WindowsRuntimeManager(application, assets)
    private val pty = PtySessionManager()
    private val qemu = QemuSessionManager(application, assets)
    private val defaultRootfs = AlpineRootfsManager(application)
    @Volatile
    private var qemuActive = false
    @Volatile
    private var ptyOpen = false
    @Volatile
    private var activeInstanceId = "default"

    private val operations = OperationRegistry()
    private val instances = RuntimeInstanceManager(application)
    private val configProjection = ConfigProjectionExecutor()
    private val sshRoutes = SshRouteManager(application)
    private val snapshots = SnapshotManager(application)
    private val resourceMonitor = ResourceMonitor()
    private val resourceSampler = LocalResourceSampler(application)
    private val executor = Executors.newSingleThreadExecutor()
    private val nativeLibraryDir = application.applicationInfo.nativeLibraryDir
    private val prootRunner = ProotCommandRunner(nativeLibraryDir)
    private val packages = SharedPackageManager(application, nativeLibraryDir, defaultRootfs.path())
    private val plugins = PluginServiceManager(application, nativeLibraryDir)
    private val migrationExecutor = SessionMigrationExecutor(application)
    private val credentialStore = AndroidKeystoreCredentialStore(application)
    private val agentSessions = AgentSessionStore(application)
    private val qemuControl = QemuGuestControl(application)

    init {
        pty.nativeLibraryDir = nativeLibraryDir
        if (defaultRootfs.isInstalled()) {
            defaultRootfs.ensureRuntimeConfig()
            pty.rootfsPath = defaultRootfs.path()
        }
    }

    override fun getProtocolVersion(): ProtocolVersion = buildProtocolVersion()

    override fun getRuntimeCapabilities(): RuntimeCapabilities = buildRuntimeCapabilities()

    override fun syncRuntimeState(version: Long): RuntimeSnapshotMeta {
        if (version != stateVersion.get()) stateVersion.incrementAndGet()
        val active = if (qemuActive) "qemu-default" else if (activeInstanceId.isNotBlank()) activeInstanceId else "default"
        val rt = if (qemuActive) RuntimeType.QEMU_TCG else RuntimeType.PROOT
        resourceSampler.sample(active, rt, if (qemuActive) 1 else 2)?.let { resourceMonitor.record(it) }
        val sessionCount = if (qemuActive || ptyOpen) 1 else 0
        return RuntimeSnapshotMeta(
            stateVersion.get(),
            instances.page().totalHint,
            sessionCount,
            operations.count(),
            snapshots.count(),
            buildProtocolVersion(),
            buildRuntimeCapabilities(),
        )
    }

    private fun buildProtocolVersion() = ProtocolVersion(1, 0, 0, 1, android.os.Bundle())

    private fun buildRuntimeCapabilities() = RuntimeCapabilities(
        android.os.Bundle(),
        listOf("open-shell", "system-pty", "install-agent-package", "config-projection", "ssh-routes", "snapshots", "session-migration", "asset-manifest", "plugin-runtime"),
        emptyList<String>(),
        64 * 1024,
        64 * 1024,
        false,
        false,
    )

    override fun listInstances(page: PageRequest?): InstancePage = instances.page()

    override fun createInstance(request: CreateInstanceRequest?): OperationHandle {
        val op = operations.create("createInstance", "instance", request?.name ?: "instance")
        val created = instances.create(
            request?.name ?: "",
            request?.distro ?: "Alpine",
            request?.environmentProfileRef,
        )
        operations.complete(op.id, "Instance ${created.id} created", created.id)
        stateVersion.incrementAndGet()
        return OperationHandle(op.id)
    }

    override fun deleteInstance(instanceId: String?): OperationHandle {
        val op = operations.create("deleteInstance", "instance", instanceId ?: "")
        val id = instanceId ?: throw IllegalArgumentException("instanceId is null")
        if (instances.delete(id)) operations.complete(op.id, "Instance $id deleted")
        else operations.fail(op.id, "NOT_DELETED", "instance not found or protected")
        stateVersion.incrementAndGet()
        return OperationHandle(op.id)
    }

    override fun startInstance(instanceId: String?): OperationHandle {
        val id = instanceId ?: "default"
        return launch("startInstance", "instance", id) {
            val inst = instances.get(id) ?: throw IllegalArgumentException("unknown instance: $id")
            when {
                inst.runtimeType == RuntimeType.QEMU_TCG -> {
                    if (qemuActive) qemu.close()
                    pty.close()
                    ptyOpen = false
                    val diskOverride = if (id == "qemu-default") null else File(inst.rootfsPath)
                    val ok = qemu.open(id, diskOverride)
                    if (!ok) throw IllegalStateException("failed to open QEMU instance $id")
                    qemuActive = true
                    activeInstanceId = id
                    instances.updateStatus(id, "ready")
                    "QEMU instance $id started"
                }
                else -> {
                    val targetRootfs = if (id == "default") defaultRootfs else AlpineRootfsManager(application, id)
                    val installed = targetRootfs.install(MirrorRegistry.defaultOrder.map { it.alpineBaseUrl })
                    if (!installed) throw IllegalStateException("failed to install Alpine rootfs for $id")
                    targetRootfs.ensureRuntimeConfig()
                    if (qemuActive) {
                        qemu.close()
                        qemuActive = false
                    }
                    pty.close()
                    pty.rootfsPath = targetRootfs.path()
                    val ok = pty.open()
                    if (!ok) throw IllegalStateException("failed to open PRoot shell for $id")
                    qemuActive = false
                    ptyOpen = true
                    activeInstanceId = id
                    instances.updateStatus(id, "ready")
                    "PRoot instance $id started"
                }
            }
        }
    }

    override fun stopInstance(instanceId: String?): OperationHandle {
        val id = instanceId ?: "default"
        return launch("stopInstance", "instance", id) {
            val inst = instances.get(id)
            if (id == "qemu-default" || inst?.runtimeType == RuntimeType.QEMU_TCG) {
                if (qemuActive) {
                    qemu.close(); qemuActive = false
                }
            } else if (activeInstanceId == id || id == "default") {
                if (ptyOpen) pty.close()
                ptyOpen = false
            }
            instances.updateStatus(id, "stopped")
            "Instance $id stopped"
        }
    }

    override fun listSessions(page: PageRequest?): SessionPage = SessionPage(emptyList(), null, 0)

    override fun openSession(request: OpenSessionRequest?): OperationHandle {
        val op = operations.create("openSession", "session", "default")
        if (qemuActive) {
            qemu.close()
            qemuActive = false
        }
        windows.closeConsole()
        val installed = defaultRootfs.install(MirrorRegistry.defaultOrder.map { it.alpineBaseUrl })
        if (installed) {
            defaultRootfs.ensureRuntimeConfig()
            pty.rootfsPath = defaultRootfs.path()
        }
        val ok = pty.open()
        ptyOpen = ok
        activeInstanceId = "default"
        instances.updateStatus("default", if (ok) "ready" else "error")
        operations.complete(op.id, if (ok) "PRoot session opened" else "PRoot open failed")
        stateVersion.incrementAndGet()
        return OperationHandle(op.id)
    }

    override fun openQemuSession(instanceId: String?): OperationHandle {
        val op = operations.create("openQemuSession", "session", instanceId ?: "qemu-default")
        executor.execute {
            windows.closeConsole()
            qemuActive = true
            pty.close()
            ptyOpen = false
            activeInstanceId = "qemu-default"
            val ok = runCatching { qemu.open() }.getOrDefault(false)
            if (!ok) qemuActive = false
            instances.updateStatus("qemu-default", if (ok) "ready" else "error")
            operations.complete(op.id, if (ok) "QEMU session opened" else "QEMU open failed")
            stateVersion.incrementAndGet()
        }
        return OperationHandle(op.id)
    }

    override fun closeSession(sessionId: String?): OperationHandle {
        val op = operations.create("closeSession", "session", sessionId ?: "")
        val wasQemu = qemuActive
        val wasPty = ptyOpen
        pty.close()
        windows.closeConsole()
        ptyOpen = false
        qemu.close()
        qemuActive = false
        if (wasPty) instances.updateStatus(activeInstanceId, "stopped")
        if (wasQemu) instances.updateStatus(activeInstanceId, "stopped")
        operations.complete(op.id, "Session closed")
        stateVersion.incrementAndGet()
        return OperationHandle(op.id)
    }

    override fun sendInput(sessionId: String?, request: InputBatch?): OperationResult {
        if (request == null || request.bytes.isEmpty()) return ok()
        val max = buildRuntimeCapabilities().maxInputBatchBytes
        if (request.bytes.size > max) return error("INPUT_TOO_LARGE", "input exceeds $max bytes")
        if (qemuActive) qemu.write(request.bytes) else pty.write(request.bytes)
        return ok()
    }

    override fun resizePty(sessionId: String?, rows: Int, cols: Int): OperationResult {
        if (qemuActive) qemu.resize(cols, rows) else pty.resize(cols, rows)
        return ok()
    }

    override fun migrateSession(sessionId: String?, targetInstanceId: String?, preference: String?): OperationHandle {
        val sid = sessionId ?: ""
        return launch("migrateSession", "session", sid) {
            val targetId = targetInstanceId ?: throw IllegalArgumentException("targetInstanceId is null")
            val sourceId = activeInstanceId.ifBlank { "default" }
            val source = instances.get(sourceId) ?: throw IllegalArgumentException("unknown source instance: $sourceId")
            val target = instances.get(targetId) ?: throw IllegalArgumentException("unknown target instance: $targetId")
            val engine = when {
                sid.startsWith("freehand") -> "freehand"
                sid.startsWith("grok") -> "grok-build"
                else -> "opencode"
            }
            val effectiveSid = sid.ifBlank { "session-${System.currentTimeMillis()}" }
            val result = migrationExecutor.migrate(
                sessionId = effectiveSid,
                engineId = engine,
                source = source,
                target = target,
                preference = preference ?: "AUTO",
                qemuRunning = qemuActive,
                prootRunner = prootRunner,
            ) { percent, label -> currentOperationId?.let { operations.progress(it, percent, label) } }
            agentSessions.ensureMigratedSession(effectiveSid, engine, targetId)
            result
        }
    }

    @Volatile
    private var currentOperationId: String? = null

    override fun installAgentPackage(packageId: String?, version: String?, runtimeType: String?): OperationHandle {
        val id = packageId ?: ""
        return launch("installAgentPackage", "package", id) {
            val rt = parseRuntimeType(runtimeType)
            val inst = instances.get(if (rt == RuntimeType.PROOT) activeInstanceId else "qemu-default")
            val rootfsOverride = if (rt == RuntimeType.PROOT) inst?.rootfsPath else null
            packages.install(rt, id, version, qemuRunning = qemuActive, rootfsOverride = rootfsOverride).getOrThrow()
        }
    }

    override fun applyConfigProjection(instanceId: String?, agentId: String?): OperationHandle {
        val id = instanceId ?: "default"
        val agent = agentId ?: ""
        return launch("applyConfigProjection", "instance", id) {
            val inst = instances.get(id)
            if (inst != null && inst.runtimeType == RuntimeType.QEMU_TCG) {
                if (!qemuActive) throw IllegalStateException("start QEMU before projecting configuration into guest")
                val written = configProjection.applyToQemu(qemuControl, id, agent, inst.distro)
                return@launch "projected(QEMU) ${written.size} files: ${written.joinToString(",")}"
            }
            val targetRoot = if (inst != null) inst.rootfsPath else defaultRootfs.path()
            val written = configProjection.apply(targetRoot, id, agent, RuntimeType.PROOT, inst?.distro ?: "Alpine")
            "projected ${written.size} files: ${written.joinToString(",")}"
        }
    }

    override fun configureProviderEnv(instanceId: String?, engineId: String?, provider: String?): OperationHandle {
        val providerName = (provider ?: "deepseek").lowercase()
        return launch("configureProviderEnv", "provider", providerName) {
            val record = credentialStore.list().lastOrNull { rec ->
                rec.label.equals(providerName, ignoreCase = true) || rec.kind.equals(providerName, ignoreCase = true)
            } ?: throw IllegalStateException("no stored credential for provider: $providerName")
            val keyBytes = credentialStore.readOnce(record.refId)
                ?: throw IllegalStateException("credential cannot be decrypted: ${record.refId}")
            val key = String(keyBytes)
            keyBytes.fill(0)
            val spec = top.schlen.terminal.runtime.api.EngineProviderConfig.spec(providerName)
            val envContent = top.schlen.terminal.runtime.api.EngineProviderConfig.providerEnvContent(spec, key)
            val opencode = top.schlen.terminal.runtime.api.EngineProviderConfig.openCodeOverlayJson(spec)
            val grok = top.schlen.terminal.runtime.api.EngineProviderConfig.grokOverlayToml(spec)
            key.toCharArray().fill('\u0000')
            val id = instanceId?.takeIf { it.isNotBlank() } ?: activeInstanceId.ifBlank { "default" }
            val inst = instances.get(id)
            val written = mutableListOf<String>()
            if (qemuActive && (inst == null || inst.runtimeType == RuntimeType.QEMU_TCG)) {
                val share = qemuControl.shareDir
                val files = linkedMapOf(
                    "provider.env" to envContent,
                    "opencode-provider.json" to (opencode ?: ""),
                    "grok-provider.toml" to (grok ?: ""),
                )
                files.forEach { (name, content) ->
                    if (content.isNotEmpty()) {
                        val f = File(share, name).apply { writeText(content) }
                        f.setReadable(true, false)
                    }
                }
                qemuControl.run(
                    "mkdir -p /root/.schlen /root/.grok && cp /mnt/schlenctl/provider.env /root/.schlen/provider.env && chmod 600 /root/.schlen/provider.env" +
                        (if (opencode != null) " && cp /mnt/schlenctl/opencode-provider.json /root/.schlen/opencode-provider.json" else "") +
                        (if (grok != null) " && cp /mnt/schlenctl/grok-provider.toml /root/.grok/config.toml" else ""),
                    30_000L,
                ).getOrThrow()
                files.keys.forEach { name -> runCatching { File(share, name).delete() } }
                written += "/root/.schlen/provider.env"
                if (opencode != null) written += "/root/.schlen/opencode-provider.json"
                if (grok != null) written += "/root/.grok/config.toml"
                "configured ${spec.envVar} for QEMU guest: ${written.joinToString(",")}"
            } else {
                val rootfs = inst?.rootfsPath ?: defaultRootfs.path()
                val dir = File(rootfs, "root/.schlen").apply { mkdirs() }
                val envFile = File(dir, "provider.env")
                envFile.writeText(envContent)
                envFile.setReadable(true, true)
                envFile.setWritable(true, true)
                written += "/root/.schlen/provider.env"
                if (opencode != null) {
                    val f = File(dir, "opencode-provider.json")
                    f.writeText(opencode)
                    f.setReadable(true, true)
                    written += "/root/.schlen/opencode-provider.json"
                }
                if (grok != null) {
                    val grokDir = File(rootfs, "root/.grok").apply { mkdirs() }
                    val f = File(grokDir, "config.toml")
                    f.writeText(grok)
                    f.setReadable(true, true)
                    written += "/root/.grok/config.toml"
                }
                "configured ${spec.envVar} for $id: ${written.joinToString(",")}"
            }
        }
    }

    override fun launchEngine(instanceId: String?, engineId: String?, provider: String?): OperationHandle {
        val engine = engineId ?: ""
        return launch("launchEngine", "engine", engine) {
            val qemuMode = qemuActive
            if (!qemuMode && !ptyOpen) throw IllegalStateException("terminal session is not open")
            val id = instanceId?.takeIf { it.isNotBlank() } ?: activeInstanceId.ifBlank { "default" }
            val inst = instances.get(id) ?: throw IllegalArgumentException("unknown instance: $id")
            val bin = when (engine) {
                "freehand" -> "freehand"
                "opencode" -> "opencode"
                "grok-build" -> "grok"
                else -> throw IllegalArgumentException("unsupported engine: $engine")
            }
            if (!qemuMode) {
                val wrapper = File(inst.rootfsPath, "usr/local/bin/$bin")
                if (!wrapper.exists()) throw IllegalStateException("$bin is not installed in instance $id")
            }
            val prov = (provider ?: "deepseek").lowercase()
            val command = top.schlen.terminal.runtime.api.EngineProviderConfig.launchCommand(engine, prov)
            if (qemuMode) {
                val withLoopback = "ifconfig lo up 2>/dev/null || ip link set lo up 2>/dev/null || true; $command"
                qemu.write((withLoopback + "\n").toByteArray())
                "sent launch command: $bin on $id (QEMU serial shell)"
            } else {
                pty.write((command + "\n").toByteArray())
                "sent launch command: $bin on $id"
            }
        }
    }

    override fun createAgentSession(name: String?, engineId: String?, instanceId: String?): OperationHandle {
        return launch("createAgentSession", "session", engineId ?: "opencode") {
            val instance = instanceId?.takeIf { it.isNotBlank() } ?: activeInstanceId.ifBlank { "default" }
            val record = agentSessions.create(name ?: "", engineId ?: "opencode", instance)
            "created ${record.id} (${record.engineId} -> ${record.instanceId})"
        }
    }

    override fun provisionSsh(instanceId: String?, runtimeType: String?): OperationHandle {
        val id = instanceId ?: "default"
        return launch("provisionSsh", "ssh", id) {
            val rt = parseRuntimeType(runtimeType)
            val inst = instances.get(id) ?: instances.get("default")
            val plan = sshRoutes.provision(id, rt)
            if (rt == RuntimeType.PROOT) {
                val rootfs = inst?.rootfsPath ?: defaultRootfs.path()
                var status = ""
                if (!File(rootfs, "usr/sbin/sshd").exists()) {
                    val pkgDir = File(rootfs, "root/.schlen-openssh").apply { mkdirs() }
                    val cachedApks = assets.ensureGroup("openssh-offline") { progress ->
                        currentOperationId?.let { operations.progress(it, progress.percent, "openssh ${progress.fileName}") }
                    }.getOrElse { throw it }
                    cachedApks.forEach { cached ->
                        runCatching {
                            cached.inputStream().use { input ->
                                File(pkgDir, cached.name).outputStream().use { output -> input.copyTo(output) }
                            }
                        }
                    }
                    val apkFiles = cachedApks.map { it.name }
                    val install = if (apkFiles.isNotEmpty()) {
                        prootRunner.run(
                            rootfs,
                            "apk add --no-network --allow-untrusted /root/.schlen-openssh/*.apk >/tmp/apk-ssh.log 2>&1",
                            60_000L,
                        )
                    } else {
                        Result.failure(IllegalStateException("no offline openssh packages"))
                    }
                    runCatching { pkgDir.deleteRecursively() }
                    status += if (install.isSuccess) "openssh installed offline; " else "openssh offline install failed: ${install.exceptionOrNull()?.message?.take(120)}; "
                }
                status += sshRoutes.configureProot(rootfs, plan)
                if (File(rootfs, "usr/sbin/sshd").exists()) {
                    val start = prootRunner.run(
                        rootfs,
                        "mkdir -p /run/sshd; ssh-keygen -A >/tmp/ssh-keygen.log 2>&1 || true; /usr/sbin/sshd -p ${plan.sshdListenPort} 2>/tmp/sshd.err || true; sleep 1; pidof sshd >/dev/null && echo SSHD_OK || { echo SSHD_FAIL; cat /tmp/sshd.err; }",
                        30_000L,
                    )
                    status += "; " + start.getOrElse { "sshd start failed: ${it.message}" }.trim()
                }
                status
            } else {
                val args = plan.hostForwardArguments.joinToString(" ")
                "route ${plan.route.address}:${plan.route.hostPort} guestPort=${plan.sshdListenPort} $args".trim()
            }
        }
    }

    override fun ensureAssetGroup(groupId: String?): OperationHandle {
        val id = groupId?.takeIf { it.isNotBlank() } ?: return stubOperation()
        return launch("ensureAssetGroup", "assets", id) {
            val progressCallback: (top.schlen.terminal.runtime.api.AssetProgress) -> Unit = { progress ->
                currentOperationId?.let {
                    operations.progress(it, progress.percent, "${progress.fileName} ${progress.bytesDownloaded}/${progress.totalBytes}")
                }
            }
            val files = if (id == "all") {
                assets.loadManifest().groups.flatMap { group ->
                    assets.ensureGroup(group.id, progressCallback).getOrThrow()
                }
            } else {
                assets.ensureGroup(id, progressCallback).getOrThrow()
            }
            "verified ${files.size} artifacts in $id"
        }
    }

    override fun refreshAssetManifest(): OperationHandle =
        launch("refreshAssetManifest", "assets", "manifest") {
            val manifest = assets.refreshManifest().getOrThrow()
            "manifest ${manifest.assetSetVersion} (${manifest.releaseTag}) with ${manifest.groups.size} groups"
        }

    override fun clearAssetCache(groupId: String?): OperationHandle =
        launch("clearAssetCache", "assets", groupId ?: "all") {
            val removed = assets.clearGroup(groupId)
            "removed $removed cached files"
        }

    override fun prepareWindowsRuntime(): OperationHandle =
        launch("prepareWindowsRuntime", "windows", "runtime") {
            windows.prepare { progress ->
                currentOperationId?.let {
                    operations.progress(it, progress.percent, "${progress.fileName} ${progress.bytesDownloaded}/${progress.totalBytes}")
                }
            }.getOrThrow()
        }

    override fun openWindowsConsole(guestExecutable: String?): OperationHandle =
        launch("openWindowsConsole", "windows", "console") {
            if (qemuActive) {
                qemu.close()
                qemuActive = false
            }
            val command = guestExecutable?.takeIf { it.isNotBlank() } ?: "wine cmd"
            val result = windows.openConsole(pty, command).getOrThrow()
            ptyOpen = true
            activeInstanceId = "windows-default"
            stateVersion.incrementAndGet()
            result
        }

    override fun startPlugin(pluginId: String?): OperationHandle {
        val id = pluginId?.trim().orEmpty()
        if (id.isEmpty()) return stubOperation()
        return launch("startPlugin", "plugins", id) { plugins.start(id) }
    }

    override fun stopPlugin(pluginId: String?): OperationHandle {
        val id = pluginId?.trim().orEmpty()
        if (id.isEmpty()) return stubOperation()
        return launch("stopPlugin", "plugins", id) { plugins.stop(id) }
    }

    override fun getPluginRuntimeStatus(): String = plugins.statusJson().toString()

    override fun getRuntimeOverview(): String {
        val root = JSONObject()
        val instArray = JSONArray()
        instances.list().forEach { inst ->
            instArray.put(JSONObject().apply {
                put("id", inst.id)
                put("name", inst.name)
                put("distro", inst.distro)
                put("runtimeType", inst.runtimeType.name)
                put("status", inst.status)
                put("rootfsPath", inst.rootfsPath)
            })
        }
        root.put("instances", instArray)
        root.put("packages", JSONArray(packages.statusJson()))
        root.put("sshRoutes", JSONArray(sshRoutes.statusJson()))
        root.put("snapshots", JSONArray(snapshots.listJson()))
        root.put("sessions", JSONArray(agentSessions.statusJson()))
        val credArray = JSONArray()
        credentialStore.list().forEach { rec ->
            credArray.put(JSONObject().apply {
                put("id", rec.refId)
                put("label", rec.label)
                put("kind", rec.kind)
                put("maskedHint", rec.maskedHint)
                put("createdAt", rec.createdAt)
            })
        }
        root.put("credentials", credArray)
        root.put("operations", operations.count())
        val activeId = if (qemuActive) "qemu-default" else activeInstanceId.ifBlank { "default" }
        resourceMonitor.latest(activeId)?.let { sample ->
            root.put("resources", JSONObject().apply {
                put("instanceId", sample.instanceId)
                put("runtimeType", sample.runtimeType.name)
                put("cpuPercent", sample.cpuPercent)
                put("memoryUsedMb", sample.memoryUsedMb)
                put("memoryTotalMb", sample.memoryTotalMb)
                put("diskUsedMb", sample.diskUsedMb)
                put("diskTotalMb", sample.diskTotalMb)
                put("processCount", sample.processCount)
                put("timestampMs", sample.timestampMs)
            })
        }
        root.put("assets", runCatching { assets.statusJson() }.getOrElse { error ->
            JSONObject().put("error", error.message ?: error.javaClass.simpleName)
        })
        root.put("windowsRuntime", windows.statusJson())
        root.put("plugins", plugins.statusJson())
        root.put("activeInstanceId", activeId)
        root.put("qemuActive", qemuActive)
        root.put("stateVersion", stateVersion.get())
        return root.toString()
    }

    override fun createSnapshot(request: CreateSnapshotRequest?): OperationHandle {
        val type = request?.type ?: "qemu-disk"
        val targetId = request?.targetId ?: "qemu-default"
        return launch("createSnapshot", "snapshot", targetId) {
            val dto = snapshots.create(
                type = type,
                targetId = targetId,
                credentialPolicy = request?.credentialPolicy ?: "mask",
                qemuRunning = qemuActive,
            ) { percent, label -> currentOperationId?.let { operations.progress(it, percent, label) } }.getOrThrow()
            "${dto.id} ${dto.path}"
        }
    }

    override fun restoreSnapshot(snapshotId: String?): OperationHandle {
        val id = snapshotId ?: ""
        return launch("restoreSnapshot", "snapshot", id) {
            snapshots.restore(id, qemuActive) { percent, label ->
                currentOperationId?.let { operations.progress(it, percent, label) }
            }.getOrThrow()
        }
    }

    override fun deleteSnapshot(snapshotId: String?): OperationHandle {
        val id = snapshotId ?: ""
        return launch("deleteSnapshot", "snapshot", id) {
            snapshots.delete(id).getOrThrow()
        }
    }

    override fun submitCredential(request: CredentialSubmitRequest?): OperationHandle {
        val op = operations.create("submitCredential", "credential", request?.label ?: "")
        if (request == null) {
            operations.fail(op.id, "INVALID", "credential request is null")
            return OperationHandle(op.id)
        }
        runCatching {
            val bytes = request.readFd?.let { pfd ->
                ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
            } ?: ByteArray(0)
            credentialStore.storeOnce(request.label.ifBlank { "default" }, request.kind.ifBlank { "api_key" }, bytes)
        }.onSuccess { rec ->
            operations.complete(op.id, "Credential stored (${rec.maskedHint})", rec.refId)
        }.onFailure { err ->
            operations.fail(op.id, "CREDENTIAL_STORE_FAILED", err.message ?: "failed")
        }
        stateVersion.incrementAndGet()
        return OperationHandle(op.id)
    }

    override fun listCredentialRefs(page: PageRequest?): CredentialRefPage {
        val items = credentialStore.list().map {
            CredentialRefDto(it.refId, it.label, it.kind, it.maskedHint, it.keystoreAliasRef, it.createdAt)
        }
        return CredentialRefPage(items, null, items.size)
    }

    override fun deleteCredentialRef(credentialRefId: String?): OperationResult {
        if (credentialRefId == null) return error("INVALID", "credentialRefId is null")
        credentialStore.delete(credentialRefId)
        stateVersion.incrementAndGet()
        return ok()
    }

    override fun getOperation(operationId: String?): OperationDto = operations.get(operationId)

    override fun listOperations(page: PageRequest?): OperationPage = operations.list()

    override fun cancelOperation(operationId: String?): OperationResult = ok()

    override fun requestOutputReplay(clientToken: String?, sessionId: String?, fromSequence: Long): OperationResult {
        pty.replay(fromSequence)
        return ok()
    }

    override fun ackOutput(clientToken: String?, sessionId: String?, upToSequence: Long): OperationResult = ok()

    override fun registerCallback(clientToken: String?, callback: IRuntimeCallback?) {
        if (clientToken != null && callback != null) {
            pty.register(clientToken, callback)
            qemu.register(clientToken, callback)
        }
    }

    override fun unregisterCallback(clientToken: String?) {
        if (clientToken != null) {
            pty.unregister(clientToken)
            qemu.unregister(clientToken)
        }
    }

    fun close() {
        pty.close()
        qemu.close()
        executor.shutdownNow()
    }

    private fun parseRuntimeType(value: String?): RuntimeType = when (value?.uppercase()) {
        "QEMU", "QEMU_TCG" -> RuntimeType.QEMU_TCG
        else -> RuntimeType.PROOT
    }

    private fun launch(type: String, targetType: String, targetId: String, block: () -> String): OperationHandle {
        val op = operations.create(type, targetType, targetId)
        executor.execute {
            currentOperationId = op.id
            try {
                runCatching { block() }
                    .onSuccess { result -> operations.complete(op.id, "Completed", result) }
                    .onFailure { error -> operations.fail(op.id, "FAILED", error.message ?: error.javaClass.simpleName) }
            } finally {
                currentOperationId = null
                stateVersion.incrementAndGet()
            }
        }
        return OperationHandle(op.id)
    }

    private fun ok() = OperationResult(true, "OK", "ok", "")
    private fun error(code: String, message: String) = OperationResult(false, code, message, "")
    private fun stubOperation(): OperationHandle {
        val op = operations.create("stub", "system", "stub")
        operations.complete(op.id, "Stub operation")
        return OperationHandle(op.id)
    }
}
