package dev.voirilyn.voirilean.source

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.Projects
import dev.voirilyn.voirilean.database.Users
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.worker.ProcessRunner
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Clock
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** One-way PG mainline -> local Git mirror (`dataDir/git-mirrors/<projectId>/`) -> multi-remote async push. */
class GitMirrorService(
    private val projects: Projects,
    private val users: Users,
    private val sourceStore: SourceStore,
    private val customMirrorsRoot: File? = null,
) {
    private val logger = VoirileanLogger.getLogger<GitMirrorService>()
    private val commitMutexes = ConcurrentHashMap<ProjectId, Mutex>()
    private val pushMutexes = ConcurrentHashMap<ProjectId, Mutex>()
    private val pendingPush = ConcurrentHashMap.newKeySet<ProjectId>()
    private var supervisorJob: Job? = null
    private var bgScope: CoroutineScope? = null

    private fun repoDirFor(projectId: ProjectId) = File((customMirrorsRoot ?: File(dataDir, "git-mirrors")).apply { mkdirs() }, projectId.value)

    fun start(parentScope: CoroutineScope) {
        stop()
        val job = SupervisorJob(parentScope.coroutineContext[Job])
        supervisorJob = job
        bgScope = CoroutineScope(parentScope.coroutineContext + job + Dispatchers.IO).also { scope ->
            scope.launch {
                runCatching { catchUpAllEnabledOnStartup() }
                    .onFailure { logger.warning("Git mirror startup catch-up failed: ${it.message}") }
            }
        }
    }

    fun stop() { supervisorJob?.cancel(); supervisorJob = null; bgScope = null }

    private suspend fun catchUpAllEnabledOnStartup() {
        for (p in projects.listAll().filter { it.gitConfig.enabled }) {
            if (p.headRevisionSeq > p.gitState.lastCommittedRevisionSeq || p.gitState.lastCommitSha.isNullOrBlank()) {
                commitNow(p.id, "chore: catch-up git mirror snapshot (rev #${p.headRevisionSeq})", null, null, null)
            }
            val latest = projects.findById(p.id) ?: continue
            val headSha = latest.gitState.lastCommitSha ?: continue
            if (latest.gitConfig.remotes.any { it.enabled && latest.gitState.remoteStates[it.name]?.lastPushedCommitSha != headSha }) {
                schedulePush(p.id)
            }
        }
    }

    suspend fun getGitView(projectId: ProjectId): ProjectGitView =
        (projects.findById(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))).let { it.gitConfig.toView(it.gitState) }

    suspend fun updateGitConfig(projectId: ProjectId, req: ProjectGitConfig): ProjectGitView {
        val existing = projects.findById(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        val merged = runCatching { validateAndMergeConfig(req, existing.gitConfig) }
            .getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "无效的 Git 配置")) }
        projects.updateGitConfig(projectId, merged)
        if (merged.enabled) {
            if (!existing.gitConfig.enabled || existing.headRevisionSeq > existing.gitState.lastCommittedRevisionSeq ||
                existing.gitState.lastCommitSha.isNullOrBlank() || existing.gitConfig.branch != merged.branch
            ) {
                val action = if (!existing.gitConfig.enabled) "enable git mirror snapshot" else "sync git mirror"
                commitNow(projectId, "chore: $action (rev #${existing.headRevisionSeq})", null, null, null)
            }
            if (merged.remotes.any { it.enabled }) schedulePush(projectId)
        }
        return getGitView(projectId)
    }

    suspend fun manualSync(projectId: ProjectId): ProjectGitView {
        val p = projects.findById(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        if (!p.gitConfig.enabled) finishCall(HttpStatus.BadRequest.subStatus("该项目尚未启用 Git 同步"))
        if (p.headRevisionSeq > p.gitState.lastCommittedRevisionSeq || p.gitState.lastCommitSha.isNullOrBlank()) {
            commitNow(projectId, "chore: manual git mirror sync (rev #${p.headRevisionSeq})", null, null, null)
        }
        if (p.gitConfig.remotes.any { it.enabled }) schedulePush(projectId)
        return getGitView(projectId)
    }

    suspend fun syncAfterMainlineChange(
        projectId: ProjectId,
        subject: String,
        body: String? = null,
        actor: AuthUser? = null,
        actorUserId: UserId? = null,
    ) {
        val p = projects.findById(projectId) ?: return
        if (!p.gitConfig.enabled) return
        commitNow(projectId, "$subject (rev #${p.headRevisionSeq})", body, actor, actorUserId)
        if (p.gitConfig.remotes.any { it.enabled }) schedulePush(projectId)
    }

    private suspend fun resolveAuthor(cfg: ProjectGitConfig, actor: AuthUser?, actorUserId: UserId?): Pair<String, String> {
        val (name, email) = when {
            actor != null && !actor.email.isNullOrBlank() -> actor.displayName.ifBlank { actor.username } to actor.email
            actorUserId != null -> users.findById(actorUserId)?.takeIf { !it.email.isNullOrBlank() }
                ?.let { it.displayName.ifBlank { it.username } to it.email!! } ?: return cfg.systemUserName to cfg.systemUserEmail
            else -> return cfg.systemUserName to cfg.systemUserEmail
        }
        return sanitizeName(name, cfg.systemUserName) to sanitizeEmail(email, cfg.systemUserEmail)
    }

    private suspend fun commitNow(projectId: ProjectId, subject: String, body: String?, actor: AuthUser?, actorUserId: UserId?) {
        commitMutexes.computeIfAbsent(projectId) { Mutex() }.withLock {
            val p = projects.findById(projectId)?.takeIf { it.gitConfig.enabled } ?: return
            val cfg = p.gitConfig
            try {
                val manifest = sourceStore.currentManifestOrNull(projectId) ?: return
                val repoDir = repoDirFor(projectId)
                syncWorktree(repoDir, manifest) { sourceStore.readObjectBytes(it) }
                val (authorName, authorEmail) = resolveAuthor(cfg, actor, actorUserId)
                val headSha = commitWorktree(repoDir, cfg, subject, body, authorName, authorEmail)
                val nowIso = Clock.System.now().toString()
                projects.transformGitState(projectId) { st ->
                    st.copy(
                        lastCommittedRevisionSeq = p.headRevisionSeq,
                        lastCommitSha = headSha ?: st.lastCommitSha,
                        lastCommittedAt = if (headSha != null && headSha != st.lastCommitSha) nowIso else (st.lastCommittedAt ?: nowIso),
                        lastCommitError = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val msg = redactSecrets(t.message ?: t.javaClass.simpleName, cfg.remotes.mapNotNull { it.token })
                logger.warning("Git local commit failed for project=${projectId.value}: $msg")
                runCatching { projects.transformGitState(projectId) { it.copy(lastCommitError = msg.take(1000)) } }
            }
        }
    }

    private fun schedulePush(projectId: ProjectId) {
        val scope = bgScope ?: return
        if (!pendingPush.add(projectId)) return
        scope.launch {
            pushMutexes.computeIfAbsent(projectId) { Mutex() }.withLock {
                while (pendingPush.remove(projectId)) runPushPass(projectId)
            }
        }
    }

    private suspend fun runPushPass(projectId: ProjectId) {
        val cfg = projects.findById(projectId)?.gitConfig?.takeIf { it.enabled } ?: return
        val repoDir = repoDirFor(projectId)
        if (!File(repoDir, ".git").isDirectory) return
        val headSha = readHeadSha(repoDir) ?: return
        for (remote in cfg.remotes.filter { it.enabled }) {
            val res = try { pushRemote(repoDir, cfg, remote) } catch (e: CancellationException) { throw e } catch (t: Throwable) { Result.failure(t) }
            val nowIso = Clock.System.now().toString()
            val errMsg = res.exceptionOrNull()?.let { redactSecrets(it.message ?: it.javaClass.simpleName, listOfNotNull(remote.token)).take(1000) }
            if (errMsg != null) logger.warning("Git push failed for project=${projectId.value} remote=${remote.name}: $errMsg")
            runCatching {
                projects.transformGitState(projectId) { st ->
                    val next = if (errMsg == null) GitRemotePushState(headSha, nowIso, null)
                    else (st.remoteStates[remote.name] ?: GitRemotePushState()).copy(lastError = errMsg)
                    st.copy(remoteStates = st.remoteStates + (remote.name to next))
                }
            }
        }
    }

    companion object {
        private val BRANCH_REGEX = Regex("^[A-Za-z0-9._/-]{1,128}$")
        private val REMOTE_NAME_REGEX = Regex("^[A-Za-z0-9._-]{1,64}$")
        private const val COMMIT_TIMEOUT_MS = 30_000L
        private const val PUSH_TIMEOUT_MS = 120_000L

        private fun baseGitEnv() = linkedMapOf(
            "GIT_TERMINAL_PROMPT" to "0", "GIT_CONFIG_NOSYSTEM" to "1", "GIT_CONFIG_GLOBAL" to "/dev/null",
        )
        private fun sanitizeName(raw: String, fallback: String) = raw.replace(Regex("[\\r\\n<>]"), "").trim().take(128).ifBlank { fallback }
        private fun sanitizeEmail(raw: String, fallback: String) = raw.replace(Regex("[\\r\\n<>\\s]"), "").trim().take(256).ifBlank { fallback }

        private fun validateBranch(raw: String, label: String): String = raw.trim().also { b ->
            require(BRANCH_REGEX.matches(b) && !b.startsWith("-") && !b.startsWith("/") && !b.endsWith("/") &&
                !b.endsWith(".lock") && ".." !in b && "//" !in b && "@{" !in b) { "无效的$label: '$b'" }
        }

        fun redactSecrets(text: String, secrets: Collection<String>): String =
            secrets.filter { it.length >= 4 }.fold(text) { acc, s -> acc.replace(s, "***") }

        fun validateAndMergeConfig(
            req: ProjectGitConfig,
            existing: ProjectGitConfig = ProjectGitConfig(),
            allowLocalBareRemote: Boolean = false,
        ): ProjectGitConfig {
            val branch = validateBranch(req.branch, "默认分支名")
            val sysName = sanitizeName(req.systemUserName, "").also { require(it.isNotBlank()) { "系统用户名不能为空" } }
            val sysEmail = sanitizeEmail(req.systemUserEmail, "").also { require(it.isNotBlank() && '@' in it) { "系统邮箱格式无效" } }
            require(req.remotes.size <= 16) { "Remote 数量不能超过 16 个" }

            val existingByName = existing.remotes.associateBy { it.name.lowercase() }
            val seen = hashSetOf<String>()
            val remotes = req.remotes.map { inp ->
                val name = inp.name.trim()
                require(REMOTE_NAME_REGEX.matches(name) && !name.startsWith("-")) { "无效 Remote 名称: '$name'" }
                require(seen.add(name.lowercase())) { "存在重复的 Remote 名称: '$name'" }
                val url = inp.url.trim()
                require(url.isNotEmpty() && url.length <= 512 && !url.startsWith("-") &&
                    url.none { it.isWhitespace() || it == '"' || it == '\'' || it == '\\' || it.code < 0x20 }) { "Remote '$name' URL 无效" }
                if (!allowLocalBareRemote) {
                    require(url.startsWith("https://")) { "Remote '$name' URL 仅允许 https:// 协议" }
                    val uri = runCatching { URI(url) }.getOrElse { throw IllegalArgumentException("Remote '$name' URL 不是合法 URI") }
                    require(uri.scheme == "https" && !uri.host.isNullOrBlank()) { "Remote '$name' 必须包含有效 HTTPS 主机名" }
                    require(uri.userInfo == null) { "Remote '$name' URL 禁止内嵌用户名/密码，请使用独立凭据栏位" }
                }
                val targetBranch = inp.branch?.trim()?.takeIf { it.isNotEmpty() }?.let { validateBranch(it, "Remote '$name' 分支名") }
                val token = when {
                    inp.clearToken -> null
                    !inp.token.isNullOrBlank() -> inp.token.trim().also { t ->
                        require(t.none { it == '\r' || it == '\n' || it.code < 0x20 }) { "Remote '$name' Token 包含非法控制字符" }
                    }
                    else -> existingByName[name.lowercase()]?.token
                }
                inp.copy(name = name, url = url, branch = targetBranch, username = sanitizeName(inp.username, "git")).forStorage(token)
            }
            return ProjectGitConfig(req.enabled, branch, sysName, sysEmail, remotes)
        }

        private fun isExcludedFromGit(path: String): Boolean =
            path == ".git" || path.startsWith(".git/") ||
                path == LeanImportsGenerator.INTERNAL_DEPS_DIR || path.startsWith("${LeanImportsGenerator.INTERNAL_DEPS_DIR}/") ||
                path == ".deps" || path.startsWith(".deps/")

        fun syncWorktree(repoDir: File, manifest: Map<String, FileEntry>, readBytes: (String) -> ByteArray) {
            repoDir.mkdirs()
            val desired = manifest.filterKeys { !isExcludedFromGit(it) }
            fun prune(dir: File, prefix: String) {
                for (child in dir.listFiles().orEmpty()) {
                    if (prefix.isEmpty() && child.name == ".git") continue
                    val rel = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                    if (child.isDirectory && !Files.isSymbolicLink(child.toPath())) {
                        prune(child, rel)
                        if (child.list().isNullOrEmpty()) child.delete()
                    } else if (rel !in desired) FileUtils.deleteRecursivelySafe(child)
                }
            }
            prune(repoDir, "")
            for ((rel, entry) in desired) {
                val target = FileUtils.resolveSafePath(repoDir, rel)
                if (target.isFile && !Files.isSymbolicLink(target.toPath()) && target.length() == entry.size && FileUtils.sha256File(target) == entry.sha256) continue
                if (target.exists() || Files.isSymbolicLink(target.toPath())) FileUtils.deleteRecursivelySafe(target)
                target.parentFile?.mkdirs()
                target.writeBytes(readBytes(entry.sha256))
            }
        }

        private suspend fun runGit(repoDir: File, args: List<String>, env: Map<String, String> = baseGitEnv(), timeoutMs: Long = COMMIT_TIMEOUT_MS) =
            ProcessRunner.runStreaming(command = listOf("git") + args, workDir = repoDir, env = env, timeoutMs = timeoutMs, tailLimitChars = 4000)

        private suspend fun readHeadSha(repoDir: File): String? =
            runGit(repoDir, listOf("rev-parse", "--verify", "HEAD")).takeIf { it.exitCode == 0 }?.outputTail?.trim()?.takeIf { it.length >= 7 }

        suspend fun commitWorktree(repoDir: File, cfg: ProjectGitConfig, subject: String, body: String?, authorName: String, authorEmail: String): String? {
            if (!File(repoDir, ".git").isDirectory) {
                runGit(repoDir, listOf("init", "-b", cfg.branch)).also { if (it.exitCode != 0) error("git init failed: ${it.outputTail.trim()}") }
            } else if (runGit(repoDir, listOf("symbolic-ref", "--short", "HEAD")).outputTail.trim() != cfg.branch) {
                val cmd = if (readHeadSha(repoDir) != null) listOf("checkout", "-B", cfg.branch) else listOf("symbolic-ref", "HEAD", "refs/heads/${cfg.branch}")
                runGit(repoDir, cmd).also { if (it.exitCode != 0) error("git switch branch failed: ${it.outputTail.trim()}") }
            }
            runGit(repoDir, listOf("add", "-A")).also { if (it.exitCode != 0) error("git add failed: ${it.outputTail.trim()}") }
            if (runGit(repoDir, listOf("diff", "--cached", "--quiet")).exitCode == 0) return readHeadSha(repoDir)

            val env = baseGitEnv().apply {
                put("GIT_AUTHOR_NAME", authorName); put("GIT_AUTHOR_EMAIL", authorEmail)
                put("GIT_COMMITTER_NAME", cfg.systemUserName); put("GIT_COMMITTER_EMAIL", cfg.systemUserEmail)
            }
            val args = buildList {
                add("commit"); add("-m"); add(subject.trim().take(200))
                body?.trim()?.takeIf { it.isNotEmpty() }?.let { add("-m"); add(it.take(4000)) }
            }
            runGit(repoDir, args, env).also { if (it.exitCode != 0) error("git commit failed: ${it.outputTail.trim()}") }
            return readHeadSha(repoDir) ?: error("git rev-parse HEAD failed after commit")
        }

        suspend fun pushRemote(repoDir: File, cfg: ProjectGitConfig, remote: GitRemoteConfig): Result<String> {
            val targetBranch = remote.branch?.takeIf { it.isNotBlank() } ?: cfg.branch
            val env = baseGitEnv()
            var askPass: File? = null
            return try {
                if (!remote.token.isNullOrBlank()) {
                    val f = File(repoDir, ".git/voirilean-askpass-${UUID.randomUUID()}.sh")
                    f.writeText("#!/bin/sh\ncase \"\$1\" in\n  *[Uu]sername*) printf '%s\\n' \"\$VOIRILEAN_GIT_USERNAME\" ;;\n  *) printf '%s\\n' \"\$VOIRILEAN_GIT_TOKEN\" ;;\nesac\n")
                    runCatching { Files.setPosixFilePermissions(f.toPath(), PosixFilePermissions.fromString("rwx------")) }.onFailure { f.setExecutable(true, true) }
                    askPass = f
                    env["GIT_ASKPASS"] = f.absolutePath
                    env["VOIRILEAN_GIT_USERNAME"] = remote.username.ifBlank { "git" }
                    env["VOIRILEAN_GIT_TOKEN"] = remote.token
                }
                val args = buildList {
                    add("push"); if (remote.forcePush) add("--force")
                    add("--"); add(remote.url); add("HEAD:refs/heads/$targetBranch")
                }
                val res = runGit(repoDir, args, env, PUSH_TIMEOUT_MS)
                when {
                    res.timedOut -> Result.failure(IllegalStateException("git push timed out after ${PUSH_TIMEOUT_MS / 1000}s"))
                    res.exitCode != 0 -> Result.failure(IllegalStateException("git push exited ${res.exitCode}: ${res.outputTail.trim()}"))
                    else -> Result.success(readHeadSha(repoDir) ?: "")
                }
            } finally {
                askPass?.delete()
            }
        }
    }
}
