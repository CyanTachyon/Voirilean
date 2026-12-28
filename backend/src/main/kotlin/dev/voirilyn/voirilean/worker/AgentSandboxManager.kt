package dev.voirilyn.voirilean.worker

import dev.voirilyn.voirilean.dataClass.AgentSandboxSnapshot
import dev.voirilyn.voirilean.dataClass.WorkerFrame
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.utils.FileUtils
import kotlinx.coroutines.*
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream
import javax.imageio.ImageIO

/**
 * Worker-side Docker cloud-computer sandbox manager with 6-layer anti-Docker-leak defense:
 *  1. Instance-scoped Docker labels (`voirilean.managed=true`, `voirilean.owner=<hash>`)
 *  2. Container PID-1 self-reaping watchdog checking read-only `/run/vl-bridge/alive` mtime (survives SIGKILL/OOM)
 *  3. Synchronous batched `closeAll()` wired to Power.shutdown + JVM ShutdownHook + in-flight exec cancellation
 *  4. Startup orphan sweep (`cleanupStaleSandboxes()`)
 *  5. Pre-registration before `docker run` + `cancelledBeforeOpen` race guard
 *  6. Periodic lifetime/liveness reaper + `reconcileActiveSandboxes()` on Central welcome
 */
class AgentSandboxManager(private val customRoot: File? = null) {
    private val logger = VoirileanLogger.getLogger<AgentSandboxManager>()
    private val sandboxesRoot: File get() = (customRoot ?: File(dataDir, "agent-sandboxes")).apply { mkdirs() }
    val instanceKey: String by lazy { FileUtils.sha256Hex(sandboxesRoot.canonicalPath).take(12) }

    private data class ActiveSandbox(
        val sandboxId: String,
        val rootDir: File,
        val workspaceDir: File,
        val tmpDir: File,
        val aliveFile: File,
        val containerName: String,
        val watchdogJob: Job,
        val closed: AtomicBoolean = AtomicBoolean(false),
    )

    private val active = ConcurrentHashMap<String, ActiveSandbox>()
    private val trackedDockerContainers = ConcurrentHashMap.newKeySet<String>()
    private val cancelledBeforeOpen = ConcurrentHashMap.newKeySet<String>()
    private val activeExecJobs = ConcurrentHashMap<String, MutableSet<Job>>()
    private val imagePrepScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val imagePreparing = AtomicBoolean(false)

    @Volatile var sandboxEnabled: Boolean = false; private set
    @Volatile var maxSlots: Int = 2; private set
    @Volatile var memoryMb: Int = DEFAULT_MEMORY_MB; private set
    @Volatile var cpuCores: Double = DEFAULT_CPU_CORES; private set
    @Volatile var pidsLimit: Int = DEFAULT_PIDS_LIMIT; private set

    @Volatile private var cachedDockerOk = false
    @Volatile private var cachedImageReady = false
    @Volatile private var lastProbeMs = 0L
    @Volatile private var lastImagePrepAttemptMs = 0L

    companion object {
        const val DEFAULT_DOCKER_IMAGE = "voirilean-agent-sandbox:latest"
        const val DEFAULT_MEMORY_MB = 1536
        const val DEFAULT_CPU_CORES = 1.5
        const val DEFAULT_PIDS_LIMIT = 256
        private const val DEFAULT_CMD_TIMEOUT_SEC = 180
        private const val MAX_CMD_TIMEOUT_SEC = 900
        private const val DEFAULT_MAX_LIFETIME_SEC = 86_400
        private const val MAX_OUTPUT_CHARS = 65_536
        private const val MAX_READ_LINES = 400
        private const val IMAGE_COMPRESS_THRESHOLD = 1_500_000
        private const val IMAGE_MAX_DIM = 1600
        private val IMAGE_EXTS = setOf("png", "jpg", "jpeg", "webp")

        // Container PID 1 self-reaps within <=45s if Worker stops touching /run/vl-bridge/alive (even after kill -9)
        const val WATCHDOG_ENTRYPOINT: String =
            "max=\${VOIRILEAN_MAX_TTL_SEC:-7200}; elapsed=0; " +
                "while [ -e /run/vl-bridge/alive ] && [ \"\$elapsed\" -lt \"\$max\" ]; do " +
                "now=\$(date +%s); mt=\$(stat -c %Y /run/vl-bridge/alive 2>/dev/null || echo 0); " +
                "if [ \$((now - mt)) -ge 45 ]; then exit 0; fi; " +
                "sleep 5; elapsed=\$((elapsed + 5)); done; exit 0"

        fun sanitizeSandboxId(raw: String): String =
            raw.lowercase().replace(Regex("[^a-z0-9-]"), "").take(28).ifEmpty { "sbx" }

        fun containerNameFor(instanceKey: String, sandboxId: String): String =
            "vl-sbx-${instanceKey.take(8)}-${sanitizeSandboxId(sandboxId)}"

        internal fun buildDockerRunArgs(
            containerName: String, instanceKey: String, sandboxId: String,
            workspaceDir: File, tmpDir: File, bridgeDir: File, dockerImage: String,
            memoryMb: Int, cpuCores: Double, pidsLimit: Int, maxLifetimeSec: Int,
        ): List<String> = listOf(
            "docker", "run", "-d", "--rm", "--name", containerName,
            "--label", "voirilean.managed=true",
            "--label", "voirilean.owner=$instanceKey",
            "--label", "voirilean.worker_pid=${ProcessHandle.current().pid()}",
            "--label", "voirilean.sandbox_id=$sandboxId",
            "--cap-drop=ALL", "--security-opt=no-new-privileges",
            "--memory=${memoryMb.coerceIn(256, 32768)}m",
            "--cpus=${cpuCores.coerceIn(0.25, 32.0)}",
            "--pids-limit=${pidsLimit.coerceIn(64, 4096)}",
            "-v", "${workspaceDir.absolutePath}:/workspace:rw",
            "-v", "${tmpDir.absolutePath}:/tmp:rw",
            "-v", "${bridgeDir.absolutePath}:/run/vl-bridge:ro",
            "-e", "VOIRILEAN_MAX_TTL_SEC=$maxLifetimeSec",
            "-w", "/workspace", dockerImage,
            "/bin/sh", "-c", WATCHDOG_ENTRYPOINT,
        )

        internal fun resolveSandboxPath(workspaceDir: File, tmpDir: File, rawPath: String): Pair<File, File> {
            val cleaned = rawPath.replace('\\', '/').trim()
            if (cleaned.isEmpty() || '\u0000' in cleaned) throw IllegalArgumentException("Invalid path: $rawPath")
            val full = if (cleaned.startsWith('/')) cleaned else "/workspace/$cleaned"
            val parts = ArrayDeque<String>()
            for (seg in full.split('/')) {
                when (seg) {
                    "", "." -> Unit
                    ".." -> if (parts.isNotEmpty()) parts.removeLast()
                    else -> parts.addLast(seg)
                }
            }
            val norm = "/" + parts.joinToString("/")
            val (base, rel) = when {
                norm.startsWith("/workspace/") -> workspaceDir to norm.removePrefix("/workspace/")
                norm.startsWith("/tmp/") -> tmpDir to norm.removePrefix("/tmp/")
                else -> throw IllegalArgumentException("Path must be a file inside /workspace or /tmp: $rawPath")
            }
            val realBase = base.toPath().toRealPath()
            var cur = realBase
            for (seg in rel.split('/')) {
                cur = cur.resolve(seg)
                if (Files.isSymbolicLink(cur)) {
                    val resolved = runCatching { cur.toRealPath() }.getOrElse { throw IllegalArgumentException("Broken or unsafe symlink: $rawPath") }
                    if (!resolved.startsWith(realBase)) throw IllegalArgumentException("Symlink escapes sandbox: $rawPath")
                }
            }
            val target = cur.toFile()
            if (!target.canonicalFile.toPath().startsWith(realBase)) throw IllegalArgumentException("Path escapes sandbox: $rawPath")
            return base to target
        }

        fun truncateHeadTail(text: String, limit: Int = MAX_OUTPUT_CHARS): String {
            if (text.length <= limit) return text
            val half = (limit - 80).coerceAtLeast(128) / 2
            return text.take(half) + "\n... [truncated ${text.length - half * 2} chars] ...\n" + text.takeLast(half)
        }
    }

    fun configure(enabled: Boolean, slots: Int, memMb: Int = DEFAULT_MEMORY_MB, cpus: Double = DEFAULT_CPU_CORES, pids: Int = DEFAULT_PIDS_LIMIT) {
        val wasEnabled = sandboxEnabled
        sandboxEnabled = enabled
        maxSlots = slots.coerceIn(1, 32)
        memoryMb = memMb.coerceIn(256, 32768)
        cpuCores = (if (cpus.isFinite()) cpus else DEFAULT_CPU_CORES).coerceIn(0.25, 32.0)
        pidsLimit = pids.coerceIn(64, 4096)
        if (enabled && !wasEnabled) { lastProbeMs = 0L; probeDocker() }
    }

    private fun dockerOk(vararg args: String, timeoutSec: Long = 4): Boolean =
        runCatching { ProcessRunner.runQuick(listOf("docker") + args, timeoutSec).exitCode == 0 }.getOrDefault(false)

    private fun probeDocker(): Pair<Boolean, Boolean> {
        val now = System.currentTimeMillis()
        if (lastProbeMs > 0L && now - lastProbeMs < 30_000L) {
            if (sandboxEnabled && cachedDockerOk && !cachedImageReady) ensureImageReadyAsync()
            return cachedDockerOk to cachedImageReady
        }
        val dOk = dockerOk("info", "--format", "{{.ID}}")
        val imgOk = dOk && dockerOk("image", "inspect", DEFAULT_DOCKER_IMAGE)
        cachedDockerOk = dOk; cachedImageReady = imgOk; lastProbeMs = now
        if (sandboxEnabled && dOk && !imgOk) ensureImageReadyAsync()
        return dOk to imgOk
    }

    fun ensureImageReadyAsync() {
        val now = System.currentTimeMillis()
        if (!sandboxEnabled || now - lastImagePrepAttemptMs < 120_000L || !imagePreparing.compareAndSet(false, true)) return
        lastImagePrepAttemptMs = now
        imagePrepScope.launch {
            val buildDir = File(sandboxesRoot, ".image-build")
            try {
                if (dockerOk("image", "inspect", DEFAULT_DOCKER_IMAGE)) {
                    cachedImageReady = true; lastProbeMs = System.currentTimeMillis(); return@launch
                }
                val dockerfile = javaClass.getResourceAsStream("/agent-sandbox/Dockerfile")?.use { it.readBytes() }
                    ?: return@launch logger.warning("Embedded /agent-sandbox/Dockerfile not found in JAR; cannot auto-build $DEFAULT_DOCKER_IMAGE")
                FileUtils.deleteRecursivelySafe(buildDir); buildDir.mkdirs()
                File(buildDir, "Dockerfile").writeBytes(dockerfile)
                logger.info("Auto-building Docker sandbox image $DEFAULT_DOCKER_IMAGE from embedded Dockerfile…")
                val build = ProcessRunner.runStreaming(listOf("docker", "build", "-t", DEFAULT_DOCKER_IMAGE, "."), buildDir, timeoutMs = 900_000L, tailLimitChars = 2000)
                if (build.exitCode == 0) {
                    cachedImageReady = true; lastProbeMs = System.currentTimeMillis()
                    logger.info("Auto-built Docker sandbox image $DEFAULT_DOCKER_IMAGE successfully")
                } else {
                    logger.warning("Auto-build of $DEFAULT_DOCKER_IMAGE failed (exit ${build.exitCode}): ${build.outputTail.takeLast(400)}")
                }
            } catch (t: Throwable) {
                logger.warning("Failed preparing Docker sandbox image $DEFAULT_DOCKER_IMAGE: ${t.message}")
            } finally {
                FileUtils.deleteRecursivelySafe(buildDir); imagePreparing.set(false)
            }
        }
    }

    fun snapshot(): AgentSandboxSnapshot {
        val (dOk, imgOk) = probeDocker()
        return AgentSandboxSnapshot(sandboxEnabled && dOk, if (dOk) "DOCKER" else "NONE", if (dOk) maxSlots else 0, active.keys.sorted(), imgOk)
    }

    /** Layer 4: Startup sweep of any leftover Docker containers owned by this Worker instance + stale dirs. */
    fun cleanupStaleSandboxes() {
        runCatching {
            val ps = ProcessRunner.runQuick(
                listOf("docker", "ps", "-aq", "--filter", "label=voirilean.managed=true", "--filter", "label=voirilean.owner=$instanceKey"), 8,
            )
            val ids = if (ps.exitCode == 0) ps.outputTail.lineSequence().map(String::trim).filter(String::isNotEmpty).toList() else emptyList()
            if (ids.isNotEmpty()) {
                logger.warning("Cleaning up ${ids.size} stale Voirilean sandbox Docker container(s): $ids")
                ProcessRunner.runQuick(listOf("docker", "rm", "-f") + ids, 15)
            }
        }
        sandboxesRoot.listFiles()?.filter { !it.name.startsWith(".") && !active.containsKey(it.name) }?.forEach(FileUtils::deleteRecursivelySafe)
        probeDocker()
    }

    suspend fun open(
        scope: CoroutineScope, sandboxId: String, workspaceZipBytes: ByteArray,
        maxLifetimeSec: Int? = null, onUnexpectedExit: (suspend (String, String) -> Unit)? = null,
    ): Result<Unit> {
        if (!sandboxEnabled) return Result.failure(IllegalStateException("本节点未在网站开启云电脑沙箱（请在「算力网」勾选「负责云电脑沙箱」）"))
        if (active.containsKey(sandboxId)) return Result.success(Unit)
        if (active.size >= maxSlots.coerceAtLeast(1)) return Result.failure(IllegalStateException("本节点沙箱槽位已满 (${active.size}/$maxSlots)"))
        val (dOk, imgOk) = probeDocker()
        if (!dOk) return Result.failure(IllegalStateException("本节点未检测到可用 Docker"))
        if (!imgOk) {
            return Result.failure(IllegalStateException(
                if (imagePreparing.get()) "Docker 沙箱镜像 $DEFAULT_DOCKER_IMAGE 正在后台自动构建中，请稍候 1~2 分钟重试"
                else "未找到 Docker 镜像 $DEFAULT_DOCKER_IMAGE（请确认 Docker 网络畅通以便自动构建）",
            ))
        }

        val rootDir = File(sandboxesRoot, sanitizeSandboxId(sandboxId)).also(FileUtils::deleteRecursivelySafe)
        val workspaceDir = File(rootDir, "workspace").apply { mkdirs() }
        val tmpDir = File(rootDir, "tmp").apply { mkdirs() }
        val bridgeDir = File(rootDir, "bridge").apply { mkdirs() }
        val aliveFile = File(bridgeDir, "alive").apply { writeText("1\n") }
        setPosixPerm(rootDir, "rwxr-xr-x"); setPosixPerm(bridgeDir, "rwxr-xr-x")
        setPosixPerm(aliveFile, "rw-r--r--"); setPosixPerm(workspaceDir, "rwxrwxrwx"); setPosixPerm(tmpDir, "rwxrwxrwx")
        cancelledBeforeOpen.remove(sandboxId)

        val containerName = containerNameFor(instanceKey, sandboxId)
        val ttlSec = (maxLifetimeSec ?: DEFAULT_MAX_LIFETIME_SEC).coerceAtLeast(300)
        var watchdogJob: Job? = null
        try {
            extractWorkspaceZip(workspaceZipBytes, workspaceDir)
            // Layer 5: Register BEFORE `docker run` so mid-creation failure/cancellation/close cleans up!
            trackedDockerContainers.add(containerName)
            val runArgs = buildDockerRunArgs(containerName, instanceKey, sandboxId, workspaceDir, tmpDir, bridgeDir, DEFAULT_DOCKER_IMAGE, memoryMb, cpuCores, pidsLimit, ttlSec)
            val res = ProcessRunner.runStreaming(runArgs, rootDir, timeoutMs = 30_000L, tailLimitChars = 2000)
            if (res.exitCode != 0) error("docker run failed (exit ${res.exitCode}): ${res.outputTail.trim()}")
            if (cancelledBeforeOpen.remove(sandboxId)) throw CancellationException("Sandbox $sandboxId was closed during open")

            val createdAt = System.currentTimeMillis()
            // Layer 2 & 6: Keepalive mtime touch every 10s + liveness/TTL monitor every 30s
            watchdogJob = scope.launch(Dispatchers.IO) {
                var ticks = 0
                while (isActive) {
                    delay(10_000L)
                    if (aliveFile.exists()) aliveFile.setLastModified(System.currentTimeMillis())
                    val exitReason = when {
                        (System.currentTimeMillis() - createdAt) / 1000L >= ttlSec -> "max_lifetime_exceeded"
                        ++ticks % 3 == 0 && runCatching { ProcessRunner.runQuick(listOf("docker", "inspect", "-f", "{{.State.Running}}", containerName), 5) }.getOrNull()?.let { it.outputTail.trim() != "true" } == true -> "container_exited"
                        else -> null
                    }
                    if (exitReason != null) { close(sandboxId, exitReason); onUnexpectedExit?.invoke(sandboxId, exitReason); return@launch }
                }
            }
            if (cancelledBeforeOpen.remove(sandboxId)) throw CancellationException("Sandbox $sandboxId was closed during open")
            active[sandboxId] = ActiveSandbox(sandboxId, rootDir, workspaceDir, tmpDir, aliveFile, containerName, watchdogJob)
            logger.info("Opened DOCKER sandbox $sandboxId (container=$containerName)")
            return Result.success(Unit)
        } catch (t: Throwable) {
            teardownContainer(containerName, rootDir, aliveFile, watchdogJob, rmTimeoutSec = 5)
            if (t is CancellationException) throw t
            return Result.failure(t)
        }
    }

    private fun toolResp(
        req: WorkerFrame.CentralSandboxToolReq, ok: Boolean, text: String? = null,
        error: String? = null, exitCode: Int? = null, imgB64: String? = null, imgMime: String? = null,
    ) = WorkerFrame.WorkerSandboxToolResp(req.sandboxId, req.requestId, ok, text, imgB64, imgMime, exitCode, error)

    suspend fun handleTool(req: WorkerFrame.CentralSandboxToolReq): WorkerFrame.WorkerSandboxToolResp {
        val sb = active[req.sandboxId] ?: return toolResp(req, false, error = "Sandbox ${req.sandboxId} is not open on this worker")
        return try {
            when (req.op.uppercase()) {
                "EXEC" -> handleExec(sb, req)
                "READ" -> handleRead(sb, req)
                "WRITE" -> handleWrite(sb, req)
                "EDIT" -> handleEdit(sb, req)
                else -> toolResp(req, false, error = "Unsupported sandbox op: ${req.op}")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            toolResp(req, false, error = t.message ?: t.javaClass.simpleName)
        }
    }

    private suspend fun handleExec(sb: ActiveSandbox, req: WorkerFrame.CentralSandboxToolReq): WorkerFrame.WorkerSandboxToolResp {
        val cmd = req.command?.takeIf { it.isNotBlank() } ?: return toolResp(req, false, error = "Missing command")
        val timeoutSec = (req.timeoutSec ?: DEFAULT_CMD_TIMEOUT_SEC).coerceIn(1, MAX_CMD_TIMEOUT_SEC)
        val execJob = currentCoroutineContext()[Job]
        val jobSet = activeExecJobs.computeIfAbsent(sb.sandboxId) { ConcurrentHashMap.newKeySet() }
        execJob?.let(jobSet::add)
        val res = try {
            ProcessRunner.runStreaming(
                listOf("docker", "exec", "-w", "/workspace", sb.containerName, "bash", "-lc", cmd),
                sb.workspaceDir, timeoutMs = timeoutSec * 1000L, tailLimitChars = MAX_OUTPUT_CHARS,
            )
        } finally {
            execJob?.let(jobSet::remove)
        }
        val out = truncateHeadTail(res.outputTail) + if (res.timedOut) "\n[command timed out after ${timeoutSec}s]" else ""
        return toolResp(req, !res.timedOut && res.exitCode == 0, out, if (res.timedOut) "Command timed out after ${timeoutSec}s" else null, res.exitCode)
    }

    private fun handleRead(sb: ActiveSandbox, req: WorkerFrame.CentralSandboxToolReq): WorkerFrame.WorkerSandboxToolResp {
        val rawPath = req.path?.trim()?.takeIf { it.isNotEmpty() } ?: return toolResp(req, false, error = "Missing path")
        val (_, target) = resolveSandboxPath(sb.workspaceDir, sb.tmpDir, rawPath)
        if (!target.isFile) return toolResp(req, false, error = "File not found: $rawPath")
        val ext = target.extension.lowercase()
        if (ext in IMAGE_EXTS) {
            val (imgBytes, mime) = prepareImageForVision(target, ext)
            return toolResp(req, true, "[image: $rawPath, ${imgBytes.size} bytes, $mime]", imgB64 = Base64.getEncoder().encodeToString(imgBytes), imgMime = mime)
        }
        val lines = target.readLines(Charsets.UTF_8)
        val start = (req.startLine ?: 1).coerceIn(1, lines.size.coerceAtLeast(1))
        val end = (req.endLine ?: (start + MAX_READ_LINES - 1)).coerceIn(start, (start + MAX_READ_LINES - 1).coerceAtMost(lines.size))
        val slice = if (lines.isEmpty()) "" else (start..end).joinToString("\n") { "$it: ${lines[it - 1]}" }
        return toolResp(req, true, truncateHeadTail("[file: $rawPath | lines $start..$end of ${lines.size}]\n$slice"))
    }

    private fun prepareImageForVision(file: File, ext: String): Pair<ByteArray, String> {
        val raw = file.readBytes()
        val mime = when (ext) { "png" -> "image/png"; "webp" -> "image/webp"; else -> "image/jpeg" }
        if (raw.size <= IMAGE_COMPRESS_THRESHOLD) return raw to mime
        val img = runCatching { ImageIO.read(ByteArrayInputStream(raw)) }.getOrNull() ?: return raw to mime
        val scale = (IMAGE_MAX_DIM.toDouble() / maxOf(img.width, img.height)).coerceAtMost(1.0)
        val w = (img.width * scale).toInt().coerceAtLeast(1); val h = (img.height * scale).toInt().coerceAtLeast(1)
        val outImg = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).apply {
            createGraphics().apply { setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR); drawImage(img, 0, 0, w, h, null); dispose() }
        }
        return ByteArrayOutputStream().also { ImageIO.write(outImg, "jpg", it) }.toByteArray() to "image/jpeg"
    }

    private fun handleWrite(sb: ActiveSandbox, req: WorkerFrame.CentralSandboxToolReq): WorkerFrame.WorkerSandboxToolResp {
        val rawPath = req.path?.trim()?.takeIf { it.isNotEmpty() } ?: return toolResp(req, false, error = "Missing path")
        val content = req.content ?: return toolResp(req, false, error = "Missing content")
        val (baseDir, target) = resolveSandboxPath(sb.workspaceDir, sb.tmpDir, rawPath)
        val exec = (target.isFile && target.canExecute()) || rawPath.endsWith(".sh")
        val bytes = content.toByteArray(Charsets.UTF_8)
        writeSandboxFile(baseDir, target, bytes, atomic = true, executable = exec)
        return toolResp(req, true, "Wrote ${bytes.size} bytes to $rawPath")
    }

    private fun handleEdit(sb: ActiveSandbox, req: WorkerFrame.CentralSandboxToolReq): WorkerFrame.WorkerSandboxToolResp {
        val rawPath = req.path?.trim()?.takeIf { it.isNotEmpty() } ?: return toolResp(req, false, error = "Missing path")
        val oldText = req.oldText ?: return toolResp(req, false, error = "Missing oldText")
        val newText = req.newText ?: return toolResp(req, false, error = "Missing newText")
        val (baseDir, target) = resolveSandboxPath(sb.workspaceDir, sb.tmpDir, rawPath)
        if (!target.isFile) return toolResp(req, false, error = "File not found: $rawPath")
        val text = target.readText(Charsets.UTF_8)
        val first = text.indexOf(oldText)
        if (first < 0) return toolResp(req, false, error = "oldText not found in $rawPath")
        if (text.indexOf(oldText, first + oldText.length) >= 0) return toolResp(req, false, error = "oldText matched multiple locations in $rawPath")
        val exec = target.canExecute()
        writeSandboxFile(baseDir, target, (text.substring(0, first) + newText + text.substring(first + oldText.length)).toByteArray(Charsets.UTF_8), atomic = true, executable = exec)
        return toolResp(req, true, "Edited $rawPath (replaced ${oldText.length} chars with ${newText.length} chars)")
    }

    private fun teardownContainer(containerName: String, rootDir: File, aliveFile: File, watchdogJob: Job?, rmTimeoutSec: Long = 8) {
        runCatching { aliveFile.delete() }
        runCatching { watchdogJob?.cancel() }
        runCatching { ProcessRunner.runQuick(listOf("docker", "rm", "-f", containerName), rmTimeoutSec) }
        trackedDockerContainers.remove(containerName)
        FileUtils.deleteRecursivelySafe(rootDir)
    }

    fun close(sandboxId: String, reason: String = "closed") {
        activeExecJobs.remove(sandboxId)?.forEach { runCatching { it.cancel() } }
        val sb = active.remove(sandboxId)
        if (sb == null) {
            cancelledBeforeOpen.add(sandboxId)
            val cname = containerNameFor(instanceKey, sandboxId)
            if (trackedDockerContainers.remove(cname)) runCatching { ProcessRunner.runQuick(listOf("docker", "rm", "-f", cname), 8) }
            return
        }
        if (!sb.closed.compareAndSet(false, true)) return
        teardownContainer(sb.containerName, sb.rootDir, sb.aliveFile, sb.watchdogJob)
        logger.info("Closed sandbox $sandboxId (reason=$reason)")
    }

    /** Layer 6: Close any local sandbox not confirmed active by Central upon reconnection. */
    fun reconcileActiveSandboxes(keepIds: Set<String>) {
        active.keys.toList().filter { it !in keepIds }.forEach { close(it, "reconciled_orphan") }
    }

    /** Layer 3: Synchronous, idempotent, single-batch teardown of ALL containers on shutdown/disconnect. */
    fun closeAll(reason: String = "shutdown") {
        activeExecJobs.values.forEach { set -> set.forEach { runCatching { it.cancel() } } }
        activeExecJobs.clear()
        val snapshot = active.values.toList().also { active.clear() }
        snapshot.forEach { sb -> sb.closed.set(true); runCatching { sb.aliveFile.delete() }; runCatching { sb.watchdogJob.cancel() } }
        val containers = (snapshot.map { it.containerName } + trackedDockerContainers).distinct()
        trackedDockerContainers.clear()
        if (containers.isNotEmpty()) {
            logger.info("Force-removing ${containers.size} Docker sandbox container(s) on $reason: $containers")
            runCatching { ProcessRunner.runQuick(listOf("docker", "rm", "-f") + containers, 5) }
        }
        snapshot.forEach { FileUtils.deleteRecursivelySafe(it.rootDir) }
    }

    private fun setPosixPerm(file: File, perms: String) {
        runCatching { Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString(perms)) }
    }

    private fun writeSandboxFile(workspaceDir: File, target: File, content: ByteArray, atomic: Boolean, executable: Boolean = false) {
        val root = workspaceDir.canonicalFile
        target.parentFile?.mkdirs()
        generateSequence(target.parentFile) { it.parentFile }
            .takeWhile { it != root && it != workspaceDir && it.path.startsWith(root.path) }
            .forEach { setPosixPerm(it, "rwxrwxrwx") }
        if (atomic) FileUtils.atomicWriteBytes(target, content) else target.writeBytes(content)
        if (executable) {
            setPosixPerm(target, "rwxrwxrwx"); runCatching { target.setExecutable(true, false) }
        } else {
            setPosixPerm(target, "rw-rw-rw-")
        }
    }

    private fun extractWorkspaceZip(zipBytes: ByteArray, destDir: File) {
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            generateSequence { zis.nextEntry }.filter { !it.isDirectory }.forEach { entry ->
                val norm = FileUtils.normalizeRelativePath(entry.name)
                val out = FileUtils.resolveSafePath(destDir, norm)
                writeSandboxFile(destDir, out, zis.readAllBytes(), atomic = false, executable = norm == "scripts/vl.sh" || norm == "scripts/voirilean.py")
            }
        }
    }
}
