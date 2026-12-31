package dev.voirilyn.voirilean.agent

import dev.voirilyn.voirilean.config.McpServerConfig
import dev.voirilyn.voirilean.config.agentCentralConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.jobs.CardGraphValidator
import dev.voirilyn.voirilean.jobs.SessionLifecycleService
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.authentication.AgentPrincipal
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.utils.HttpStatus
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.io.RandomAccessFile
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@Serializable
data class SidecarMetricsCallback(
    val attemptId: String? = null,
    val status: String = "",
    val stopReason: String? = null,
    val stepCount: Int = 0,
    val promptTokens: Long = 0L,
    val completionTokens: Long = 0L,
    val cachedTokens: Long = 0L,
    val cacheWriteTokens: Long = 0L,
    val contextTokens: Int = 0,
)

@Serializable
data class SidecarBeforeCompleteResponse(val action: String, val message: String? = null)

class AgentRunService(
    private val users: Users,
    private val projects: Projects,
    private val cards: Cards,
    private val cardFeedbacks: CardFeedbacks,
    private val sessions: Sessions,
    private val jobs: Jobs,
    private val workerNodes: WorkerNodes,
    private val profiles: UserLlmProfiles,
    private val runs: AgentRuns,
    private val usageHourly: AgentUsageHourly,
    private val workerRegistry: WorkerRegistry,
    private val sidecarClient: AgentSidecarClient,
    private val sessionLifecycle: SessionLifecycleService,
    private val snapshotService: PanelSnapshotService,
) {
    private val logger = VoirileanLogger.getLogger<AgentRunService>()

    private data class StopSignal(val status: AgentRunStatus, val reason: String, val giveUpSession: Boolean? = null)
    private data class AcquiredTarget(val project: ProjectRecord, val sessionId: SessionId, val cardCode: String, val isResume: Boolean)
    private sealed interface RoundResult {
        data class SidecarDone(val metrics: SidecarMetricsCallback) : RoundResult
        data class InfraLost(val reason: String) : RoundResult
    }
    private class SuspendRunException(val status: AgentRunStatus, message: String) : RuntimeException(message)
    private class InfraRetryableException(message: String, val retryDelayMs: Long = 2_000L) : RuntimeException(message)

    private data class ActiveSandboxBinding(
        val runId: String,
        @Volatile var sandboxId: String,
        @Volatile var runToken: String,
        @Volatile var workerNodeId: WorkerNodeId?,
        @Volatile var workerNodeName: String?,
        val preferredNodeId: WorkerNodeId?,
        val userId: UserId,
        val projectId: ProjectId?,
        val maxDurationMinutes: Int,
        val baseElapsedMs: Long,
        val segmentStartedAt: Instant,
        val secrets: CopyOnWriteArrayList<String>,
        val extraInstruction: String? = null,
        val attemptedCardKeys: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        val eventSeq: AtomicLong = AtomicLong(0L),
        @Volatile var loopJob: Job? = null,
        @Volatile var currentRound: Int = 0,
        @Volatile var roundBaseSteps: Int = 0,
        @Volatile var roundBaseTokens: Long = 0L,
        @Volatile var sandboxOpened: Boolean = false,
        @Volatile var nudgeCount: Int = 0,
        @Volatile var stopSignal: StopSignal? = null,
        @Volatile var activeAttemptId: String? = null,
        @Volatile var roundDone: CompletableDeferred<RoundResult>? = null,
    ) {
        fun stop(signal: StopSignal) {
            if (stopSignal == null) stopSignal = signal
            loopJob?.cancel(CancellationException(signal.reason))
        }
    }

    private data class PendingOAuthFlow(
        val userId: UserId,
        val provider: String,
        val profileId: String?,
        val name: String?,
        val baseUrl: String?,
        val userAgent: String?,
        val createdAtMs: Long = System.currentTimeMillis(),
    )

    private val activeRuns = ConcurrentHashMap<String, ActiveSandboxBinding>()
    private val startingResumeSessions = ConcurrentHashMap.newKeySet<SessionId>()
    private val pendingReplies = ConcurrentHashMap<String, CompletableDeferred<WorkerFrame>>()
    private val pendingOAuthFlows = ConcurrentHashMap<String, PendingOAuthFlow>()
    private val eventLocks = ConcurrentHashMap<String, Any>()
    private val sandboxPickLock = Any()
    private val cardChangeSeq = MutableStateFlow(0L)
    private val jobChangeSeq = MutableStateFlow(0L)
    private val workerChangeSeq = MutableStateFlow(0L)
    private var serviceScope: CoroutineScope? = null

    @Volatile private var cachedProviders: List<CatalogProviderView>? = null
    @Volatile private var cachedProvidersAtMs: Long = 0L
    @Volatile private var shuttingDown: Boolean = false
    private val stopped = AtomicBoolean(false)
    @Volatile private var pendingStartupRuns: List<AgentRunSummary> = emptyList()

    private val providerRegex = Regex("^[a-z0-9][a-z0-9._-]{0,47}$")
    private val effortLevels = setOf("off", "minimal", "low", "medium", "high", "xhigh", "max")
    private val maxInfraRetries = 3

    private val runsDir: File get() = File(dataDir, "agent-runs").apply { mkdirs() }
    private fun eventsFile(runId: String): File = File(runsDir, "${runId.replace(Regex("[^A-Za-z0-9_-]"), "")}.jsonl")
    private fun scopeLabel(projectId: ProjectId?): String = projectId?.let { "项目 ${it.value}" } ?: "全局活跃项目"
    private fun newSandboxIdentity(): Pair<String, String> =
        UUID.randomUUID().toString().replace("-", "").take(20) to
            ("agt_" + ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) })

    private fun readLastEventSeq(runId: String): Long = synchronized(eventLocks.computeIfAbsent(runId) { Any() }) {
        readLastEventSeqFromFile(eventsFile(runId))
    }

    fun start() {
        stopped.set(false)
        shuttingDown = false
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        serviceScope = scope
        scope.launch {
            snapshotService.revisionUpdates.collect { ev ->
                when (ev.eventType) {
                    "project_changed" -> { cardChangeSeq.update { it + 1 }; jobChangeSeq.update { it + 1 } }
                    "jobs_changed" -> jobChangeSeq.update { it + 1 }
                    "workers_changed", "agent_runs_changed" -> workerChangeSeq.update { it + 1 }
                }
            }
        }
        val toRecover = pendingStartupRuns.also { pendingStartupRuns = emptyList() }
        if (toRecover.isNotEmpty()) {
            scope.launch { resumeStartupRuns(toRecover) }
        }
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        shuttingDown = true
        val bindings = activeRuns.values.toList()
        activeRuns.clear()
        bindings.forEach { it.loopJob?.cancel() }
        if (bindings.isNotEmpty()) {
            runCatching {
                runBlocking {
                    withTimeoutOrNull(2_500L) {
                        bindings.forEach { b ->
                            b.workerNodeId?.let { nid ->
                                runCatching { workerRegistry.sendFrame(nid, WorkerFrame.CentralSandboxClose(b.sandboxId, "central_shutdown")) }
                            }
                        }
                        bindings.forEach { b -> runCatching { b.loopJob?.join() } }
                    }
                }
            }
        }
        sidecarClient.close()
        serviceScope?.cancel()
        serviceScope = null
    }

    suspend fun recoverOrphanedRunsOnStartup() {
        val autoResume = agentCentralConfig.enabled && agentCentralConfig.autoResumeOnRestart
        val queued = runs.prepareStartupRecovery(autoResume)
        if (autoResume && queued.isNotEmpty()) {
            pendingStartupRuns = queued
            logger.info("Scheduled ${queued.size} interrupted active agent run(s) for auto-resume via unified loop")
        } else if (!autoResume) {
            logger.info("Startup recovery checked (autoResumeOnRestart=false)")
        }
    }

    private suspend fun resumeStartupRuns(candidates: List<AgentRunSummary>) {
        // Brief grace so fast-reconnecting workers register before the unified self-healing loop picks nodes
        delay(3_000L)
        if (shuttingDown) return
        for (item in candidates) {
            val fresh = runs.findById(item.id) ?: continue
            if (!fresh.status.isActive() || activeRuns.containsKey(fresh.id)) continue
            val resolved = resolveRunProfilePayload(fresh)
            if (resolved == null) {
                val reason = "server_restarted: 账号或 LLM 凭据不可用"
                val nextRounds = fresh.rounds.map { if (it.endOffset == null) it.copy(status = "INTERRUPTED") else it }
                runs.markFinished(fresh.id, AgentRunStatus.STOPPED, reason, rounds = nextRounds.takeIf { it != fresh.rounds })
                appendEvent(fresh.id, AgentRunEventDto(type = "system", text = "服务端重启后无法自动恢复（$reason），已保留现场待手动继续。"))
                runs.findById(fresh.id)?.let { snapshotService.notifyAgentRunsChanged(); emitStepSse(it, null) }
                continue
            }
            val (owner, payload) = resolved
            val (sbxId, tok) = newSandboxIdentity()
            spawnLoop(
                run = fresh, user = owner, profilePayload = payload, workerNode = null,
                preferredNodeId = fresh.workerNodeId, sandboxId = sbxId, runToken = tok,
                resumeNotice = "服务端重启完成，正在等待云电脑沙箱节点就绪并自动接续…",
            )
        }
    }

    // ---- Validation, Crypto & Shared Helpers ----

    private fun requireAgentEnabled() {
        if (!agentCentralConfig.enabled) {
            finishCall(HttpStatus.BadRequest.subStatus("服务器尚未启用内置 Agent 功能（请在 central.yaml 设置 agent.enabled: true 并配置 encryptionKey）"))
        }
    }

    private fun validateProvider(raw: String): String =
        raw.trim().lowercase().also { if (!providerRegex.matches(it)) finishCall(HttpStatus.BadRequest.subStatus("无效的厂商标识: $raw")) }

    private fun validateBaseUrl(raw: String?): String? =
        raw?.trim()?.takeIf { it.isNotEmpty() }?.let { u ->
            runCatching { AgentUrlGuard.validateUrl(u, allowPrivate = agentCentralConfig.allowPrivateBaseUrl) }
                .getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "无效的 baseUrl")) }
        }

    private fun validateUserAgent(raw: String?): String? =
        raw?.trim()?.takeIf { it.isNotEmpty() }?.also { ua ->
            if (ua.length > 256) finishCall(HttpStatus.BadRequest.subStatus("User-Agent 不能超过 256 个字符"))
            if (ua.any { it < ' ' || it == '\u007F' }) finishCall(HttpStatus.BadRequest.subStatus("User-Agent 不能包含换行或控制字符"))
        }

    private fun UserLlmProfileRecord.toSidecarPayload(model: String, credential: String, reasoningEffort: String?): SidecarProfilePayload =
        SidecarProfilePayload(id, provider, authType, baseUrl, userAgent, model, credential, reasoningEffort)

    private fun validateEffort(raw: String?): String? =
        raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.also {
            if (it !in effortLevels) finishCall(HttpStatus.BadRequest.subStatus("无效的 reasoningEffort: $it"))
        }

    private fun encryptSecret(raw: String): String =
        runCatching { AgentCrypto.encrypt(raw, agentCentralConfig.encryptionKey) }
            .getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "凭据加密失败")) }

    private fun decryptSecret(enc: String): String =
        runCatching { AgentCrypto.decrypt(enc, agentCentralConfig.encryptionKey) }
            .getOrElse { finishCall(HttpStatus.InternalServerError.subStatus("解密 LLM 凭据失败")) }

    private suspend fun requireProfileOwner(user: AuthUser, id: String): UserLlmProfileRecord {
        val rec = profiles.findById(id) ?: finishCall(HttpStatus.NotFound.subStatus("LLM 配置不存在"))
        if (rec.userId != user.id) finishCall(HttpStatus.NotOwner)
        return rec
    }

    private suspend fun requireRunExists(runId: String): AgentRunSummary =
        runs.findById(runId) ?: finishCall(HttpStatus.NotFound.subStatus("Agent 运行记录不存在"))

    private suspend fun requireRunOwner(user: AuthUser, runId: String): AgentRunSummary {
        val rec = requireRunExists(runId)
        if (rec.userId != user.id) finishCall(HttpStatus.NotOwner)
        return rec
    }

    private fun requirePendingOAuth(user: AuthUser, flowId: String, remove: Boolean = false): PendingOAuthFlow {
        val pending = (if (remove) pendingOAuthFlows.remove(flowId) else pendingOAuthFlows[flowId])
            ?: finishCall(HttpStatus.NotFound.subStatus("OAuth 登录会话不存在或已过期"))
        if (pending.userId != user.id) {
            if (remove) pendingOAuthFlows[flowId] = pending
            finishCall(HttpStatus.NotOwner)
        }
        return pending
    }

    private fun currentEventsFileLength(runId: String): Long =
        synchronized(eventLocks.computeIfAbsent(runId) { Any() }) { eventsFile(runId).takeIf { it.isFile }?.length() ?: 0L }

    private fun AgentRunSummary.withUsage(
        step: Int?, p: Long?, c: Long?, cr: Long?, cw: Long?, ctx: Int?,
    ): AgentRunSummary = copy(
        stepCount = maxOf(stepCount, step ?: stepCount),
        promptTokens = maxOf(promptTokens, p ?: promptTokens),
        completionTokens = maxOf(completionTokens, c ?: completionTokens),
        cachedTokens = maxOf(cachedTokens, cr ?: cachedTokens),
        cacheWriteTokens = maxOf(cacheWriteTokens, cw ?: cacheWriteTokens),
        contextTokens = ctx?.takeIf { it > 0 } ?: contextTokens,
    )

    private fun closeRound(
        rounds: List<AgentRunRoundMeta>, binding: ActiveSandboxBinding?, rec: AgentRunSummary,
        outcome: String, endOff: Long, onlyIfOpen: Boolean = false,
    ): List<AgentRunRoundMeta> {
        val target = binding?.currentRound ?: rounds.lastOrNull()?.round ?: return rounds
        val nowStr = Clock.System.now().toString()
        val totalTok = rec.totalTokens()
        return rounds.map {
            if (it.round != target || (onlyIfOpen && it.endOffset != null)) it
            else it.copy(
                status = outcome, endOffset = endOff, finishedAt = nowStr,
                stepCount = (rec.stepCount - (binding?.roundBaseSteps ?: 0)).coerceAtLeast(if (onlyIfOpen) it.stepCount else 0),
                totalTokens = (totalTok - (binding?.roundBaseTokens ?: 0L)).coerceAtLeast(if (onlyIfOpen) it.totalTokens else 0L),
            )
        }
    }

    private fun emitStepSse(rec: AgentRunSummary, ev: AgentRunEventDto?, workerNodeNameOverride: String? = null) {
        val resolvedName = workerNodeNameOverride ?: rec.workerNodeName ?: activeRuns[rec.id]?.workerNodeName
        snapshotService.notifyAgentRunStep(
            AgentRunStepSseEvent(
                rec.id, rec.status, rec.stepCount, rec.cardsCompleted,
                rec.promptTokens, rec.completionTokens, rec.cachedTokens,
                rec.cacheWriteTokens, rec.contextTokens,
                rec.currentSessionId?.value, rec.targetCardCode,
                rec.workerNodeId?.value, resolvedName, rec.elapsedMs, rec.startedAt,
                rec.stopReason, rec.rounds, ev,
            ),
        )
    }

    private suspend inline fun <reified R : WorkerFrame> sendAndAwait(
        nodeId: WorkerNodeId, requestId: String, frame: WorkerFrame, timeoutMs: Long,
    ): Result<R> {
        val def = CompletableDeferred<WorkerFrame>()
        pendingReplies[requestId] = def
        return try {
            if (!workerRegistry.sendFrame(nodeId, frame)) Result.failure(IllegalStateException("offline"))
            else (withTimeoutOrNull(timeoutMs) { def.await() } as? R)?.let { Result.success(it) }
                ?: Result.failure(IllegalStateException("timeout"))
        } finally {
            pendingReplies.remove(requestId)
        }
    }

    // ---- Provider Catalog, Profiles & OAuth Flows ----

    suspend fun listProviders(): List<CatalogProviderView> {
        val now = System.currentTimeMillis()
        cachedProviders?.takeIf { now - cachedProvidersAtMs < 600_000L }?.let { return it }
        requireAgentEnabled()
        return sidecarClient.listProviders().also { cachedProviders = it; cachedProvidersAtMs = now }
    }

    suspend fun listProfiles(user: AuthUser): List<UserLlmProfileView> = profiles.listByUser(user.id).map { it.toView() }

    suspend fun createProfile(user: AuthUser, req: UpsertLlmProfileRequest): UserLlmProfileView {
        requireAgentEnabled()
        val name = req.name.trim().take(64).ifBlank { finishCall(HttpStatus.BadRequest.subStatus("账号名称不能为空")) }
        val apiKey = req.apiKey?.trim()?.takeIf { it.isNotEmpty() } ?: finishCall(HttpStatus.BadRequest.subStatus("API Key 不能为空"))
        return profiles.create(
            user.id, name, validateProvider(req.provider), LlmAuthType.API_KEY,
            validateBaseUrl(req.baseUrl), validateUserAgent(req.userAgent), encryptSecret(apiKey), AgentCrypto.maskApiKey(apiKey),
        ).toView()
    }

    suspend fun updateProfile(user: AuthUser, profileId: String, req: UpsertLlmProfileRequest): UserLlmProfileView {
        requireAgentEnabled()
        val existing = requireProfileOwner(user, profileId)
        val name = req.name.trim().take(64).ifBlank { finishCall(HttpStatus.BadRequest.subStatus("账号名称不能为空")) }
        val newKey = req.apiKey?.trim()?.takeIf { it.isNotEmpty() }
        return (profiles.update(
            profileId, name, validateProvider(req.provider),
            if (newKey != null) LlmAuthType.API_KEY else existing.authType,
            validateBaseUrl(req.baseUrl),
            validateUserAgent(req.userAgent),
            newKey?.let(::encryptSecret) ?: existing.apiKeyEnc,
            newKey?.let(AgentCrypto::maskApiKey) ?: existing.keyHint,
        ) ?: finishCall(HttpStatus.NotFound)).toView()
    }

    suspend fun deleteProfile(user: AuthUser, profileId: String) {
        requireProfileOwner(user, profileId)
        profiles.deleteById(profileId)
    }

    suspend fun testProfile(user: AuthUser, req: TestLlmProfileRequest): TestLlmProfileResponse {
        requireAgentEnabled()
        val saved = req.profileId?.trim()?.takeIf { it.isNotEmpty() }?.let { requireProfileOwner(user, it) }
        val provider = req.provider?.let(::validateProvider) ?: saved?.provider ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 provider"))
        val catProv = runCatching { listProviders().firstOrNull { it.id == provider } }.getOrNull()
        val model = req.model?.trim()?.takeIf { it.isNotEmpty() }
            ?: catProv?.defaultModelId ?: catProv?.models?.firstOrNull()?.id
            ?: finishCall(HttpStatus.BadRequest.subStatus("该自定义中转缺少默认模型，请填写一个测试模型 ID"))
        val baseUrl = if (req.baseUrl != null) validateBaseUrl(req.baseUrl) else saved?.baseUrl
        val userAgent = if (req.userAgent != null) validateUserAgent(req.userAgent) else saved?.userAgent
        val manualKey = req.apiKey?.trim()?.takeIf { it.isNotEmpty() }
        val authType = if (manualKey != null) LlmAuthType.API_KEY else (saved?.authType ?: LlmAuthType.API_KEY)
        val credential = manualKey ?: saved?.let { decryptSecret(it.apiKeyEnc) } ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 API Key 或 OAuth 凭据"))
        val resp = sidecarClient.testProfile(SidecarProfilePayload(saved?.id, provider, authType, baseUrl, userAgent, model, credential, null))
        return resp.copy(error = resp.error?.let { AgentCrypto.redactSecrets(it, listOf(credential)) })
    }

    suspend fun startOAuthFlow(user: AuthUser, req: StartOAuthFlowRequest): OAuthFlowStatusView {
        requireAgentEnabled()
        val provider = validateProvider(req.provider)
        val profileId = req.profileId?.trim()?.takeIf { it.isNotEmpty() }?.also { requireProfileOwner(user, it) }
        val baseUrl = validateBaseUrl(req.baseUrl)
        val userAgent = validateUserAgent(req.userAgent)
        val snap = runCatching { sidecarClient.startOAuth(provider) }
            .getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "启动 OAuth 登录失败")) }
        if (snap.status == "FAILED") finishCall(HttpStatus.BadRequest.subStatus(snap.error ?: "启动 OAuth 登录失败"))
        val now = System.currentTimeMillis()
        pendingOAuthFlows.entries.removeIf { now - it.value.createdAtMs > 16 * 60_000L }
        pendingOAuthFlows[snap.flowId] = PendingOAuthFlow(
            user.id, provider, profileId, req.name?.trim()?.take(64)?.takeIf { it.isNotEmpty() }, baseUrl, userAgent,
        )
        return snap
    }

    suspend fun pollOAuthFlow(user: AuthUser, flowId: String): OAuthFlowStatusView {
        val pending = requirePendingOAuth(user, flowId)
        val (snap, credJson) = sidecarClient.getOAuthFlow(flowId) ?: run {
            pendingOAuthFlows.remove(flowId)
            finishCall(HttpStatus.NotFound.subStatus("OAuth 登录会话已过期"))
        }
        if (snap.status == "COMPLETED" && !credJson.isNullOrBlank()) {
            pendingOAuthFlows.remove(flowId)
            val enc = encryptSecret(credJson)
            val hint = "OAuth (${pending.provider})"
            val saved = if (pending.profileId != null) {
                val existing = requireProfileOwner(user, pending.profileId)
                profiles.update(
                    existing.id, pending.name ?: existing.name, pending.provider, LlmAuthType.OAUTH,
                    pending.baseUrl ?: existing.baseUrl, pending.userAgent ?: existing.userAgent, enc, hint,
                ) ?: finishCall(HttpStatus.NotFound)
            } else {
                val catName = runCatching { listProviders().firstOrNull { it.id == pending.provider }?.name }.getOrNull()
                profiles.create(user.id, (pending.name ?: catName ?: pending.provider).take(64), pending.provider, LlmAuthType.OAUTH, pending.baseUrl, pending.userAgent, enc, hint)
            }
            return snap.copy(profile = saved.toView())
        }
        if (snap.status == "FAILED" || snap.status == "CANCELLED") pendingOAuthFlows.remove(flowId)
        return snap
    }

    suspend fun submitOAuthInput(user: AuthUser, flowId: String, value: String) {
        requirePendingOAuth(user, flowId)
        val trimmed = value.trim().take(2048).ifBlank { finishCall(HttpStatus.BadRequest.subStatus("输入不能为空")) }
        if (!sidecarClient.submitOAuthInput(flowId, trimmed)) finishCall(HttpStatus.Conflict.subStatus("OAuth 会话当前未等待输入"))
    }

    suspend fun cancelOAuthFlow(user: AuthUser, flowId: String) {
        if (!pendingOAuthFlows.containsKey(flowId)) return
        requirePendingOAuth(user, flowId, remove = true)
        sidecarClient.cancelOAuthFlow(flowId)
    }

    suspend fun handleSidecarOAuthRefresh(profileId: String, credentialJson: String) {
        val existing = profiles.findById(profileId)?.takeIf { it.authType == LlmAuthType.OAUTH } ?: return
        val enc = runCatching { AgentCrypto.encrypt(credentialJson, agentCentralConfig.encryptionKey) }.getOrNull() ?: return
        profiles.updateCredential(profileId, enc)
        logger.info("Persisted refreshed OAuth credential for profile $profileId (${existing.provider})")
    }

    // ---- Sandbox Discovery, Selection & Auth ----

    private fun isSandboxReady(sb: AgentSandboxNodeView): Boolean = sb.backend == "DOCKER" && sb.imageReady && sb.freeSlots > 0

    fun listAvailableSandboxes(excludeRunId: String? = null): List<AgentSandboxNodeView> {
        val nowSec = Clock.System.now().epochSeconds
        return workerRegistry.listLive()
            .filter { WorkerRegistry.isOnline(it.record, it, nowSec) && it.record.allowAgentSandbox }
            .map { live ->
                val rec = live.record; val sb = live.sandbox
                val slots = rec.agentSandboxSlots.coerceIn(1, 32)
                val busy = activeRuns.values.count { it.workerNodeId == rec.id && it.runId != excludeRunId }
                val backend = sb?.backend ?: "NONE"
                AgentSandboxNodeView(
                    rec.id.value, rec.nodeName, backend, backend == "DOCKER" && sb?.imageReady == true,
                    slots, if (backend == "DOCKER") (slots - busy).coerceAtLeast(0) else 0,
                    rec.agentSandboxMemoryMb, rec.agentSandboxCpuCores, rec.agentSandboxPidsLimit,
                )
            }
            .sortedWith(
                compareByDescending<AgentSandboxNodeView> { isSandboxReady(it) }
                    .thenByDescending { it.freeSlots }.thenBy { it.nodeName }
            )
    }

    private fun pickSandboxNodeOrNull(
        preferredNodeId: String?,
        allowFallback: Boolean = true,
        excludeRunId: String? = null,
    ): AgentSandboxNodeView? {
        val avail = listAvailableSandboxes(excludeRunId)
        if (!preferredNodeId.isNullOrBlank()) {
            avail.firstOrNull { it.id == preferredNodeId.trim() && isSandboxReady(it) }?.let { return it }
            if (!allowFallback) return null
        }
        return avail.firstOrNull(::isSandboxReady)
    }

    private fun pickSandboxNode(requestedNodeId: String?): AgentSandboxNodeView {
        val avail = listAvailableSandboxes()
        if (!requestedNodeId.isNullOrBlank()) {
            val found = avail.firstOrNull { it.id == requestedNodeId.trim() }
                ?: finishCall(HttpStatus.BadRequest.subStatus("指定的云电脑节点不可用、不在线或未开启沙箱"))
            if (found.backend != "DOCKER") finishCall(HttpStatus.Conflict.subStatus("节点 ${found.nodeName} 未检测到可用 Docker"))
            if (!found.imageReady) finishCall(HttpStatus.Conflict.subStatus("节点 ${found.nodeName} 的沙箱镜像正在自动构建中，请稍候重试"))
            if (found.freeSlots <= 0) finishCall(HttpStatus.Conflict.subStatus("节点 ${found.nodeName} 沙箱槽位已满"))
            return found
        }
        return avail.firstOrNull(::isSandboxReady)
            ?: finishCall(HttpStatus.Conflict.subStatus("当前没有可用的空闲云电脑沙箱节点（请在「算力网」为至少一个装有 Docker 的节点开启云电脑沙箱）"))
    }

    fun activeSandboxIdsForWorker(workerNodeId: WorkerNodeId): List<String> =
        activeRuns.values.filter { it.workerNodeId == workerNodeId }.map { it.sandboxId }

    suspend fun resolveRunToken(token: String): AgentPrincipal? {
        val b = activeRuns.values.firstOrNull { it.runToken == token } ?: return null
        val u = users.findById(b.userId)?.takeIf { !it.disabled } ?: return null
        return AgentPrincipal(u.toAuthUser(), agentRunToken = token)
    }

    // ---- Run Lifecycle ----

    private suspend fun hydrateSummaries(list: List<AgentRunSummary>): List<AgentRunSummary> {
        if (list.isEmpty()) return emptyList()
        val uMap = users.findByIds(list.map { it.userId }.distinct())
        val pMap = profiles.findByIds(list.mapNotNull { it.profileId })
        val wMap = workerNodes.findByIds(list.mapNotNull { it.workerNodeId })
        return list.map { r ->
            r.copy(
                username = uMap[r.userId]?.username,
                profileName = r.profileId?.let { pMap[it]?.name },
                workerNodeName = r.workerNodeId?.let { wMap[it]?.nodeName },
            )
        }
    }

    suspend fun listRunsPage(
        viewer: AuthUser?,
        begin: Long = 0L,
        count: Int = 30,
        onlyMine: Boolean = false,
        statusFilter: String = "all",
        sortBy: String = "finished",
        projectId: ProjectId? = null,
        searchQuery: String? = null,
    ): AgentRunsPageResponse {
        val scopedUserId = if (onlyMine && viewer != null) viewer.id else null
        val slice = runs.listSlice(begin, count, scopedUserId, projectId, statusFilter, sortBy, searchQuery)
        val (activeCount, totalCount) = runs.countScope(scopedUserId, projectId)
        return AgentRunsPageResponse(
            runs = Slice(slice.totalSize, slice.begin, hydrateSummaries(slice.list)),
            activeCount = activeCount,
            totalCount = totalCount,
        )
    }

    private suspend fun isRunResumable(summary: AgentRunSummary): Boolean {
        if (summary.status.isActive() || summary.status == AgentRunStatus.COMPLETED) return false
        if (summary.profileId.isNullOrBlank() || summary.model.isNullOrBlank()) return false
        if (summary.cardsCompleted >= summary.maxCards || !summary.withinBudget() || summary.remainingDurationMs() <= 0L) return false
        val sid = summary.currentSessionId
        if (sid != null) {
            if (sid in startingResumeSessions) return false
            if (sessions.findById(sid)?.state == SessionState.ACTIVE) return !runs.hasActiveForSession(sid)
        }
        // Targeted single-card run whose only card session is already closed has no remaining cards to attempt
        if (summary.maxCards == 1 && !summary.targetCardCode.isNullOrBlank() && summary.rounds.isNotEmpty()) return false
        return true
    }

    suspend fun getRun(runId: String): AgentRunSummary {
        val summary = hydrateSummaries(listOf(requireRunExists(runId))).first()
        return if (isRunResumable(summary)) summary.copy(resumable = true) else summary
    }

    private suspend fun resolveRunProfilePayload(run: AgentRunSummary): Pair<AuthUser, SidecarProfilePayload>? {
        val owner = users.findById(run.userId)?.takeIf { !it.disabled }?.toAuthUser() ?: return null
        val profile = run.profileId?.let { profiles.findById(it) }?.takeIf { it.userId == owner.id } ?: return null
        val model = run.model?.takeIf { it.isNotBlank() } ?: return null
        val cred = runCatching { AgentCrypto.decrypt(profile.apiKeyEnc, agentCentralConfig.encryptionKey) }.getOrNull() ?: return null
        return owner to profile.toSidecarPayload(model, cred, run.reasoningEffort)
    }

    private suspend fun closeSandboxQuietly(binding: ActiveSandboxBinding, reason: String) {
        if (!binding.sandboxOpened) return
        binding.sandboxOpened = false
        binding.workerNodeId?.let { nid ->
            runCatching { workerRegistry.sendFrame(nid, WorkerFrame.CentralSandboxClose(binding.sandboxId, reason)) }
        }
    }

    private suspend fun requireRunQuotaAndProject(user: AuthUser, projectId: ProjectId?) {
        val cfg = agentCentralConfig
        if (runs.countActive(user.id) >= cfg.maxConcurrentRunsPerUser) {
            finishCall(HttpStatus.TooManyRequests.subStatus("当前活跃托管 Agent 数已达个人上限 (${cfg.maxConcurrentRunsPerUser})"))
        }
        if (runs.countActive() >= cfg.maxGlobalRuns) {
            finishCall(HttpStatus.TooManyRequests.subStatus("平台当前活跃托管 Agent 数已达全局上限 (${cfg.maxGlobalRuns})"))
        }
        projectId?.let { pid ->
            val p = projects.findById(pid) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            if (p.status == ProjectStatus.ARCHIVED) finishCall(HttpStatus.CardUnavailable.subStatus("项目已归档，无法运行托管 Agent"))
        }
    }

    private suspend fun waitAndPickSandboxNode(binding: ActiveSandboxBinding, windowMs: Long): AgentSandboxNodeView? {
        val deadline = System.currentTimeMillis() + windowMs
        while (!shuttingDown) {
            val seqBefore = workerChangeSeq.value
            val picked = synchronized(sandboxPickLock) {
                val node = pickSandboxNodeOrNull(
                    binding.preferredNodeId?.value,
                    allowFallback = true,
                    excludeRunId = binding.runId,
                )
                if (node != null) {
                    binding.workerNodeId = WorkerNodeId(node.id)
                    binding.workerNodeName = node.nodeName
                }
                node
            }
            if (picked != null) return picked
            val remain = deadline - System.currentTimeMillis()
            if (remain <= 0L) return null
            withTimeoutOrNull(minOf(remain, 5_000L)) { workerChangeSeq.first { it != seqBefore } }
        }
        return null
    }

    private suspend fun rebindSandboxIdentity(binding: ActiveSandboxBinding, node: AgentSandboxNodeView) {
        val (newSbxId, newTok) = newSandboxIdentity()
        val nid = WorkerNodeId(node.id)
        binding.sandboxId = newSbxId; binding.runToken = newTok
        binding.workerNodeId = nid; binding.workerNodeName = node.nodeName
        binding.secrets.add(newTok)
        val cur = runs.findById(binding.runId) ?: return
        val updatedRounds = cur.rounds.map {
            if (it.round == binding.currentRound && it.endOffset == null) it.copy(workerNodeId = node.id) else it
        }
        runs.updateRuntime(
            binding.runId, workerNodeId = nid, sandboxId = newSbxId,
            rounds = updatedRounds.takeIf { it != cur.rounds },
        )
        emitStepSse(cur.copy(workerNodeId = nid, sandboxId = newSbxId, rounds = updatedRounds), null, node.nodeName)
    }

    private suspend fun reconcileClosedSessionOutcome(sess: SessionRecord?): Pair<String, Boolean> = when {
        sess?.state == SessionState.ABORTED -> {
            val fb = cardFeedbacks.findLatestBySession(sess.id)
            when {
                fb?.kind == FeedbackKind.INVALID_STATEMENT -> "INVALID_STATEMENT" to true
                fb?.reason == GiveUpReason.TOO_HARD.name -> "TOO_HARD" to false
                else -> "GIVEN_UP" to false
            }
        }
        sess?.state == SessionState.COMPLETED -> {
            val passedJobs = jobs.listSummariesBySession(sess.id, 10).filter { it.state == JobState.PASSED }
            when {
                passedJobs.any { it.kind == JobKind.REFUTATION_CHECK } -> "REFUTED" to true
                passedJobs.any { it.kind == JobKind.SPLIT_TYPECHECK } -> "SPLIT" to true
                else -> "COMPLETED" to true
            }
        }
        else -> "GIVEN_UP" to false
    }

    private suspend fun acquireNextTarget(
        user: AuthUser, scopedProjectId: ProjectId?, resumeSid: SessionRecord?, resumeCardCode: String?,
        requestedCode: String?, attemptedKeys: MutableSet<String>,
    ): AcquiredTarget? {
        if (resumeSid != null && resumeCardCode != null) {
            val key = "${resumeSid.projectId.value}:$resumeCardCode"
            if (key in attemptedKeys || sessions.findById(resumeSid.id)?.state != SessionState.ACTIVE) return null
            val proj = projects.findById(resumeSid.projectId)?.takeIf { it.status == ProjectStatus.ACTIVE } ?: return null
            attemptedKeys.add(key)
            return AcquiredTarget(proj, resumeSid.id, resumeCardCode, isResume = true)
        }
        if (requestedCode != null) {
            val pid = scopedProjectId ?: return null
            val key = "${pid.value}:$requestedCode"
            if (key in attemptedKeys) return null
            val proj = projects.findById(pid)?.takeIf { it.status == ProjectStatus.ACTIVE } ?: error("项目 ${pid.value} 不存在或已归档")
            val claimed = runCatching { sessionLifecycle.createSession(user, pid, requestedCode) }
                .getOrElse { error("无法领取指定卡片 ${pid.value}/$requestedCode：${it.message ?: it.javaClass.simpleName}") }
            attemptedKeys.add(key)
            return AcquiredTarget(proj, claimed.sessionId, claimed.cardCode, isResume = false)
        }
        val targetProjects = scopedProjectId?.let { listOfNotNull(projects.findById(it)?.takeIf { p -> p.status == ProjectStatus.ACTIVE }) }
            ?: projects.listAll().filter { it.status == ProjectStatus.ACTIVE }
        val candidates = targetProjects.flatMap { proj ->
            val allCards = cards.listByProject(proj.id, includeText = false)
            if (allCards.none { it.status == CardStatus.READY }) return@flatMap emptyList()
            val byCode = allCards.associateBy { it.code }; val byId = allCards.associateBy { it.id }
            val activeSessions = sessions.listActiveByProject(proj.id)
            val tooHardCounts = cardFeedbacks.countUnresolvedByProject(proj.id, false, FeedbackKind.GIVE_UP, GiveUpReason.TOO_HARD.name)
            allCards.filter { it.status == CardStatus.READY && CardGraphValidator.checkClaimable(proj, it, byCode, byId, activeSessions).claimable }
                .map { Triple(proj, it, tooHardCounts[it.id] ?: 0) }
        }.sortedWith(compareBy<Triple<ProjectRecord, CardRecord, Int>> { it.third }.thenByDescending { it.second.priority }.thenBy { it.first.id.value }.thenBy { it.second.code })
        for ((proj, card) in candidates) {
            val key = "${proj.id.value}:${card.code}"
            if (key in attemptedKeys) continue
            val claimed = runCatching { sessionLifecycle.createSession(user, proj.id, card.code) }.getOrNull() ?: continue
            attemptedKeys.add(key)
            return AcquiredTarget(proj, claimed.sessionId, claimed.cardCode, isResume = false)
        }
        return null
    }

    private suspend fun openSandboxIfNeeded(runId: String, binding: ActiveSandboxBinding, payload: SidecarProfilePayload) {
        if (binding.sandboxOpened) return
        val nid = binding.workerNodeId ?: throw InfraRetryableException("尚未分配云电脑沙箱节点")
        val nodeName = binding.workerNodeName ?: nid.value.take(8)
        val reqId = UUID.randomUUID().toString()
        val remainingSec = ((binding.maxDurationMinutes * 60_000L - binding.baseElapsedMs) / 1000L).toInt().coerceAtLeast(300)
        val ack = sendAndAwait<WorkerFrame.WorkerSandboxOpenAck>(
            nid, reqId,
            WorkerFrame.CentralSandboxOpen(binding.sandboxId, reqId, binding.runToken, maxLifetimeSec = remainingSec + 300),
            60_000L,
        ).getOrElse {
            throw InfraRetryableException(if (it.message == "offline") "无法向节点 $nodeName 发送开启沙箱指令" else "等待节点 $nodeName 启动云电脑沙箱超时 (60s)")
        }
        if (!ack.ok) throw InfraRetryableException("启动云电脑沙箱失败: ${ack.error ?: "unknown"}")
        binding.sandboxOpened = true
        if (binding.stopSignal != null || !activeRuns.containsKey(runId)) {
            closeSandboxQuietly(binding, "stopped_during_open")
            throw CancellationException("stopped_during_open")
        }
        appendEvent(runId, AgentRunEventDto(type = "system", text = "云电脑沙箱已就绪（节点 $nodeName），开始调用 ${payload.provider}/${payload.model}${payload.reasoningEffort?.let { " [$it]" } ?: ""}…"), binding)
    }

    private suspend fun prepareSessionInSandbox(runId: String, target: AcquiredTarget) {
        val sid = target.sessionId.value
        val m = handleSidecarSandboxTool(runId, WorkerFrame.CentralSandboxToolReq(op = "EXEC", command = "mkdir -p sessions/$sid"))
        if (!m.ok) throw InfraRetryableException("初始化沙箱会话目录失败: ${m.error ?: "unknown"}")
    }

    private fun collectMcpSecrets(servers: List<McpServerConfig>): List<String> = buildList {
        for (s in servers) {
            s.headers.values.filter { it.isNotBlank() }.forEach(::add)
            runCatching { java.net.URI(s.url).rawQuery }.getOrNull()?.split('&')?.forEach { pair ->
                val v = pair.substringAfter('=', "").trim()
                if (v.length >= 6) add(v)
            }
        }
    }

    private fun spawnLoop(
        run: AgentRunSummary,
        user: AuthUser,
        profilePayload: SidecarProfilePayload,
        workerNode: AgentSandboxNodeView?,
        sandboxId: String,
        runToken: String,
        preferredNodeId: WorkerNodeId? = workerNode?.id?.let(::WorkerNodeId) ?: run.workerNodeId,
        initialRequestedCode: String? = null,
        initialResumeSid: SessionRecord? = null,
        initialResumeCardCode: String? = null,
        resumeNotice: String? = null,
    ) {
        val scope = serviceScope ?: finishCall(HttpStatus.InternalServerError.subStatus("AgentRunService 未启动"))
        val binding = ActiveSandboxBinding(
            runId = run.id,
            sandboxId = sandboxId,
            runToken = runToken,
            workerNodeId = workerNode?.id?.let(::WorkerNodeId),
            workerNodeName = workerNode?.nodeName,
            preferredNodeId = preferredNodeId,
            userId = user.id,
            projectId = run.projectId,
            maxDurationMinutes = run.maxDurationMinutes,
            baseElapsedMs = run.elapsedMs,
            segmentStartedAt = run.startedAt ?: Clock.System.now(),
            secrets = CopyOnWriteArrayList(listOf(profilePayload.credential, runToken) + collectMcpSecrets(agentCentralConfig.mcpServers)),
            extraInstruction = run.extraInstruction,
            eventSeq = AtomicLong(readLastEventSeq(run.id)),
            currentRound = run.rounds.lastOrNull()?.round ?: 0,
        )
        run.rounds.filter { it.endOffset != null }.forEach { r ->
            val pid = r.projectId ?: run.projectId?.value
            if (pid != null) binding.attemptedCardKeys.add("$pid:${r.cardCode}")
        }
        activeRuns[run.id] = binding
        if (!resumeNotice.isNullOrBlank()) {
            val ev = appendEvent(run.id, AgentRunEventDto(type = "system", text = resumeNotice), binding)
            emitStepSse(run, ev, workerNode?.nodeName)
        }
        snapshotService.notifyAgentRunsChanged()
        binding.loopJob = scope.launch {
            runAgentLoop(binding, user, initialResumeSid, initialResumeCardCode, initialRequestedCode, run.waitWhenIdle, profilePayload)
        }
    }

    suspend fun startRun(user: AuthUser, req: StartAgentRunRequest): AgentRunSummary {
        requireAgentEnabled()
        val profile = requireProfileOwner(user, req.profileId)
        val chosenModel = req.model.trim().take(128).ifBlank { finishCall(HttpStatus.BadRequest.subStatus("请选择模型")) }
        val chosenEffort = validateEffort(req.reasoningEffort)
        val (maxSteps, maxTokens, maxDurMin) = runCatching {
            resolveRunBudgets(req.maxSteps, req.maxTotalTokens, req.maxDurationMinutes, agentCentralConfig.maxDurationMinutes)
        }.getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "运行预算参数不合法")) }

        val resumeSid = req.resumeSessionId?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            val sid = raw.toSessionIdOrNull() ?: finishCall(HttpStatus.BadRequest.subStatus("无效的 resumeSessionId"))
            val sess = sessions.findById(sid) ?: finishCall(HttpStatus.NotFound.subStatus("待续跑的会话不存在"))
            if (sess.userId != user.id) finishCall(HttpStatus.NotOwner)
            if (req.projectId != null && sess.projectId != req.projectId) finishCall(HttpStatus.BadRequest.subStatus("待续跑会话不属于当前项目"))
            if (sess.state != SessionState.ACTIVE) finishCall(HttpStatus.InvalidSessionState.subStatus("会话当前状态为 ${sess.state}，无法续跑"))
            if (jobs.listActiveBySession(sid).any { it.kind.isSessionFormal() }) {
                finishCall(HttpStatus.Conflict.subStatus("该会话当前存在进行中的正式验收/拆卡/终检作业，无法续跑"))
            }
            sess
        }
        val resumeCardCode = resumeSid?.let {
            cards.findById(it.cardId)?.code ?: finishCall(HttpStatus.NotFound.subStatus("待续跑会话的卡片不存在"))
        }
        val requestedCode = req.targetCardCode?.trim()?.takeIf { it.isNotEmpty() }
        val scopedProjectId: ProjectId? = resumeSid?.projectId ?: req.projectId
        val (maxCards, waitWhenIdle) = runCatching {
            resolveRunTargeting(scopedProjectId, requestedCode, resumeSid != null, req.maxCards, req.waitWhenIdle)
        }.getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "运行目标参数不合法")) }
        requireRunQuotaAndProject(user, scopedProjectId)

        if (resumeSid != null && !startingResumeSessions.add(resumeSid.id)) {
            finishCall(HttpStatus.Conflict.subStatus("该会话正在启动续跑，请勿重复提交"))
        }
        return try {
            if (resumeSid != null && runs.hasActiveForSession(resumeSid.id)) {
                finishCall(HttpStatus.Conflict.subStatus("该会话已由另一个运行中的内置 Agent 托管，无法重复续跑"))
            }
            val credential = decryptSecret(profile.apiKeyEnc)
            val chosenNode = pickSandboxNode(req.workerNodeId)
            val (sandboxId, runToken) = newSandboxIdentity()
            val contextWindow = runCatching {
                listProviders().firstOrNull { it.id == profile.provider }?.models?.firstOrNull { it.id == chosenModel }?.contextWindow
            }.getOrNull()
            val now = Clock.System.now()
            val runRec = runs.create(
                AgentRunSummary(
                    id = UUID.randomUUID().toString(), userId = user.id, projectId = scopedProjectId,
                    profileId = profile.id, model = chosenModel, reasoningEffort = chosenEffort,
                    targetCardCode = resumeCardCode ?: requestedCode, waitWhenIdle = waitWhenIdle,
                    autoGiveUpOnFailure = req.autoGiveUpOnFailure, workerNodeId = WorkerNodeId(chosenNode.id), sandboxId = sandboxId,
                    currentSessionId = resumeSid?.id, status = AgentRunStatus.STARTING,
                    maxCards = maxCards, maxSteps = maxSteps, maxTotalTokens = maxTokens,
                    maxDurationMinutes = maxDurMin, elapsedMs = 0L, extraInstruction = req.extraInstruction?.trim()?.takeIf { it.isNotEmpty() },
                    contextWindow = contextWindow, rounds = emptyList(), startedAt = now, createdAt = now,
                )
            )
            spawnLoop(
                run = runRec, user = user,
                profilePayload = profile.toSidecarPayload(chosenModel, credential, chosenEffort),
                workerNode = chosenNode, sandboxId = sandboxId, runToken = runToken,
                initialRequestedCode = requestedCode, initialResumeSid = resumeSid, initialResumeCardCode = resumeCardCode,
            )
            getRun(runRec.id)
        } finally {
            resumeSid?.let { startingResumeSessions.remove(it.id) }
        }
    }

    suspend fun resumeRun(user: AuthUser, runId: String, req: ResumeAgentRunRequest = ResumeAgentRunRequest()): AgentRunSummary {
        requireAgentEnabled()
        val rec = requireRunOwner(user, runId)
        if (rec.status.isActive()) finishCall(HttpStatus.Conflict.subStatus("该运行当前处于活跃状态，无需恢复"))
        if (rec.status == AgentRunStatus.COMPLETED || rec.cardsCompleted >= rec.maxCards) finishCall(HttpStatus.Conflict.subStatus("该运行已完成全部目标卡片，无法继续恢复"))
        if (!rec.withinBudget() || rec.remainingDurationMs() <= 0L) finishCall(HttpStatus.Conflict.subStatus("该运行已达到步数、Token 或时长上限，无法继续恢复"))
        requireRunQuotaAndProject(user, rec.projectId)

        val sid = rec.currentSessionId
        val (sess, activeIdle) = isSessionActiveWithoutFormalJob(sid)
        val waitingFormalJob = sess?.state == SessionState.ACTIVE && !activeIdle
        if (sess?.state == SessionState.ACTIVE) {
            if (runs.hasActiveForSession(sid!!)) finishCall(HttpStatus.Conflict.subStatus("关联会话已由另一个运行中的内置 Agent 托管"))
        } else if (rec.maxCards == 1 && !rec.targetCardCode.isNullOrBlank() && rec.rounds.isNotEmpty()) {
            finishCall(HttpStatus.InvalidSessionState.subStatus("单卡会话已结束，无法继续恢复"))
        }

        val (_, payload) = resolveRunProfilePayload(rec) ?: finishCall(HttpStatus.NotFound.subStatus("原 LLM 厂商账号配置不可用，无法恢复"))
        val chosenNode = when {
            !req.workerNodeId.isNullOrBlank() -> pickSandboxNode(req.workerNodeId)
            waitingFormalJob -> null
            else -> pickSandboxNodeOrNull(rec.workerNodeId?.value, allowFallback = true)
                ?: finishCall(HttpStatus.Conflict.subStatus("当前没有可用的空闲云电脑沙箱节点"))
        }
        val (sandboxId, runToken) = newSandboxIdentity()
        if (!runs.casReopenForResume(runId, chosenNode?.id?.let(::WorkerNodeId), Clock.System.now())) {
            finishCall(HttpStatus.Conflict.subStatus("该运行状态已变更，请刷新后重试"))
        }
        runs.updateRuntime(runId, sandboxId = sandboxId)
        val reopened = requireRunExists(runId)
        val switchedHint = if (chosenNode != null && rec.workerNodeId != null && rec.workerNodeId.value != chosenNode.id) "（已切换至节点 ${chosenNode.nodeName}）" else ""
        val notice = if (waitingFormalJob) "已手动恢复运行，将等待当前正式验收/预检作业完成后自动接续…" else "已手动恢复运行$switchedHint，正在重建沙箱接续…"
        spawnLoop(
            run = reopened, user = user, profilePayload = payload, workerNode = chosenNode,
            sandboxId = sandboxId, runToken = runToken,
            initialRequestedCode = if (reopened.maxCards == 1 && reopened.rounds.isEmpty()) reopened.targetCardCode else null,
            resumeNotice = notice,
        )
        return getRun(runId)
    }

    private suspend fun runAgentLoop(
        binding: ActiveSandboxBinding, user: AuthUser, resumeSid: SessionRecord?, resumeCardCode: String?,
        requestedCode: String?, waitWhenIdle: Boolean, profilePayload: SidecarProfilePayload,
    ) {
        val runId = binding.runId
        val scopedProjectId = binding.projectId
        var loopStatus: AgentRunStatus? = null
        var loopStopReason: String? = null
        var finalRoundOutcome: String? = null
        var pendingFreshClaim = false
        var preserveSessionOnExit = false
        var inWaiting = false

        try {
            val remainingMs = (binding.maxDurationMinutes * 60_000L - binding.baseElapsedMs).coerceAtLeast(1_000L)
            val timedOut = withTimeoutOrNull(remainingMs) {
                while (true) {
                    val cur = runs.findById(runId) ?: break
                    if (cur.cardsCompleted >= cur.maxCards || !cur.withinBudget()) break
                    if (scopedProjectId != null && projects.findById(scopedProjectId)?.status != ProjectStatus.ACTIVE) {
                        appendEvent(runId, AgentRunEventDto(type = "system", text = "项目 ${scopedProjectId.value} 已归档或不存在，运行结束。"), binding)
                        loopStopReason = "project_unavailable"; break
                    }

                    // 1) Reconcile an interrupted open round (from restart or manual resume) before claiming any new card
                    var target: AcquiredTarget? = null
                    val openRound = cur.rounds.lastOrNull()?.takeIf { it.endOffset == null }
                    if (openRound != null) {
                        val openSid = cur.currentSessionId ?: openRound.sessionId?.toSessionIdOrNull()
                        val (sess, activeIdle) = isSessionActiveWithoutFormalJob(openSid)
                        if (sess != null && sess.state == SessionState.ACTIVE) {
                            if (!activeIdle) {
                                val seqBefore = jobChangeSeq.value
                                binding.workerNodeId = null
                                if (!inWaiting) {
                                    inWaiting = true
                                    runs.updateRuntime(runId, status = AgentRunStatus.WAITING, currentSessionId = sess.id, targetCardCode = openRound.cardCode)
                                    val ev = appendEvent(runId, AgentRunEventDto(type = "system", text = "会话 ${sess.id.value.take(8)} 存在进行中的正式验收/预检作业，已挂起等待作业结束后自动接续…"), binding)
                                    snapshotService.notifyAgentRunsChanged()
                                    runs.findById(runId)?.let { emitStepSse(it, ev) }
                                }
                                withTimeoutOrNull(30_000L) { jobChangeSeq.first { it != seqBefore } }
                                continue
                            }
                            inWaiting = false
                            val proj = projects.findById(sess.projectId)?.takeIf { it.status == ProjectStatus.ACTIVE }
                                ?: throw SuspendRunException(AgentRunStatus.STOPPED, "项目 ${sess.projectId.value} 已归档或不存在")
                            binding.currentRound = openRound.round
                            binding.roundBaseSteps = (cur.stepCount - openRound.stepCount).coerceAtLeast(0)
                            binding.roundBaseTokens = (cur.totalTokens() - openRound.totalTokens).coerceAtLeast(0L)
                            binding.nudgeCount = 0
                            val resumedRounds = cur.rounds.map {
                                if (it.round == openRound.round) it.copy(status = "RUNNING", workerNodeId = binding.workerNodeId?.value ?: it.workerNodeId) else it
                            }
                            runs.updateRuntime(
                                runId, status = AgentRunStatus.STARTING,
                                currentSessionId = sess.id, targetCardCode = openRound.cardCode,
                                contextTokens = 0, rounds = resumedRounds,
                            )
                            val ev = appendEvent(
                                runId,
                                AgentRunEventDto(type = "system", text = "继续第 ${openRound.round} 轮：接管活跃会话 ${proj.id.value}/${openRound.cardCode}（会话 ${sess.id.value.take(8)}）"),
                                binding,
                            )
                            runs.findById(runId)?.let { emitStepSse(it, ev) }
                            target = AcquiredTarget(proj, sess.id, openRound.cardCode, isResume = true)
                        } else {
                            inWaiting = false
                            // Session already finished/aborted while paused or restarting — reconcile & close round before advancing
                            val (outcome, counted) = reconcileClosedSessionOutcome(sess)
                            val closedRounds = closeRound(cur.rounds, binding, cur, outcome, currentEventsFileLength(runId), onlyIfOpen = true)
                            runs.updateRuntime(
                                runId, clearSessionId = true,
                                cardsCompleted = cur.cardsCompleted + if (counted) 1 else 0,
                                rounds = closedRounds,
                            )
                            val pid = openRound.projectId ?: cur.projectId?.value
                            if (pid != null) binding.attemptedCardKeys.add("$pid:${openRound.cardCode}")
                            appendEvent(runId, AgentRunEventDto(type = "system", text = "第 ${openRound.round} 轮会话在中断期间已结清（$outcome），继续下一轮…"), binding)
                            continue
                        }
                    }

                    // 2) No open round to continue — acquire next card or wait when idle
                    if (target == null) {
                        val seqBefore = cardChangeSeq.value
                        val nextTarget = acquireNextTarget(user, scopedProjectId, resumeSid, resumeCardCode, requestedCode, binding.attemptedCardKeys)
                        if (nextTarget == null) {
                            if (waitWhenIdle) {
                                if (!inWaiting) {
                                    inWaiting = true
                                    runs.updateRuntime(runId, status = AgentRunStatus.WAITING, clearSessionId = true, clearTargetCardCode = true, contextTokens = 0)
                                    val ev = appendEvent(runId, AgentRunEventDto(type = "system", text = "${scopeLabel(scopedProjectId)}当前暂无可领取 READY 卡片，已挂起等待新卡…"), binding)
                                    snapshotService.notifyAgentRunsChanged()
                                    runs.findById(runId)?.let { emitStepSse(it, ev) }
                                }
                                withTimeoutOrNull(30_000L) { cardChangeSeq.first { it != seqBefore } }
                                continue
                            }
                            if (requestedCode == null && resumeSid == null) {
                                appendEvent(runId, AgentRunEventDto(type = "system", text = "${scopeLabel(scopedProjectId)}暂无更多未尝试的可领取 READY 卡片，运行结束。"), binding)
                                if (cur.rounds.isEmpty()) loopStopReason = "no_claimable_cards"
                            }
                            break
                        }

                        inWaiting = false
                        val roundNum = (cur.rounds.lastOrNull()?.round ?: 0) + 1
                        val nextRounds = cur.rounds + AgentRunRoundMeta(
                            round = roundNum, projectId = nextTarget.project.id.value, cardCode = nextTarget.cardCode,
                            sessionId = nextTarget.sessionId.value, workerNodeId = binding.workerNodeId?.value,
                            status = "RUNNING", startOffset = currentEventsFileLength(runId),
                            startedAt = Clock.System.now().toString(),
                        )
                        binding.currentRound = roundNum; binding.roundBaseSteps = cur.stepCount
                        binding.roundBaseTokens = cur.totalTokens(); binding.nudgeCount = 0
                        runs.updateRuntime(
                            runId, status = if (binding.sandboxOpened) AgentRunStatus.RUNNING else AgentRunStatus.STARTING,
                            currentSessionId = nextTarget.sessionId, targetCardCode = nextTarget.cardCode, contextTokens = 0, rounds = nextRounds,
                        )
                        val ev = appendEvent(
                            runId,
                            AgentRunEventDto(type = "system", text = "第 $roundNum 轮：${if (nextTarget.isResume) "接管活跃会话" else "领取卡片"} ${nextTarget.project.id.value}/${nextTarget.cardCode}（会话 ${nextTarget.sessionId.value.take(8)}）"),
                            binding,
                        )
                        snapshotService.notifyAgentRunsChanged()
                        runs.findById(runId)?.let { emitStepSse(it, ev) }
                        target = nextTarget
                    }

                    // 3) Inner sandbox self-healing loop for the current round (rebuilds/switches node on infra loss)
                    profilePayload.model.trim().take(128).takeIf { it.isNotEmpty() }?.let { sessions.updateAgentModel(target.sessionId, it) }
                    inWaiting = false
                    pendingFreshClaim = !target.isResume
                    var infraRetries = 0
                    var isRoundResume = target.isResume
                    var cb: SidecarMetricsCallback? = null
                    while (true) {
                        try {
                            val curNodeId = binding.workerNodeId
                            if (!binding.sandboxOpened || curNodeId == null || workerRegistry.getLive(curNodeId) == null) {
                                val prevNodeId = curNodeId ?: binding.preferredNodeId
                                val prevNodeName = binding.workerNodeName
                                closeSandboxQuietly(binding, "sandbox_rebind")
                                binding.workerNodeId = null
                                val node = waitAndPickSandboxNode(binding, 60_000L)
                                    ?: throw InfraRetryableException("当前无可用空闲云电脑沙箱节点", retryDelayMs = 1_000L)
                                val switched = prevNodeId != null && prevNodeId.value != node.id
                                if (curNodeId == null || switched || infraRetries > 0) {
                                    rebindSandboxIdentity(binding, node)
                                    if (switched) {
                                        val ev = appendEvent(runId, AgentRunEventDto(type = "system", text = "原节点 ${prevNodeName ?: prevNodeId.value.take(8)} 不可用，已切换至节点 ${node.nodeName} 重建云电脑沙箱并继续第 ${binding.currentRound} 轮…"), binding)
                                        runs.findById(runId)?.let { emitStepSse(it, ev, node.nodeName) }
                                    }
                                }
                            }
                            openSandboxIfNeeded(runId, binding, profilePayload)
                            prepareSessionInSandbox(runId, target)
                            runs.updateRuntime(runId, status = AgentRunStatus.RUNNING)
                            val runningRec = runs.findById(runId) ?: break
                            emitStepSse(runningRec, null)
                            val attemptId = UUID.randomUUID().toString()
                            val done = CompletableDeferred<RoundResult>()
                            binding.activeAttemptId = attemptId
                            binding.roundDone = done
                            pendingFreshClaim = false
                            launchSidecarPrompt(binding, runningRec, target.project, profilePayload, target.cardCode, target.sessionId.value, isRoundResume, binding.extraInstruction, attemptId)
                            when (val roundRes = try { done.await() } finally { binding.roundDone = null; binding.activeAttemptId = null }) {
                                is RoundResult.SidecarDone -> { cb = roundRes.metrics; break }
                                is RoundResult.InfraLost -> throw InfraRetryableException(roundRes.reason)
                            }
                        } catch (e: InfraRetryableException) {
                            sidecarClient.stopRun(runId)
                            closeSandboxQuietly(binding, e.message ?: "infra_lost")
                            binding.workerNodeId = null
                            if (++infraRetries > maxInfraRetries) {
                                throw SuspendRunException(AgentRunStatus.FAILED, "沙箱连续中断重建失败超过 $maxInfraRetries 次（${e.message}），已保留活跃会话待手动恢复")
                            }
                            val waitHint = if (e.retryDelayMs >= 10_000L) "，${e.retryDelayMs / 1000L} 秒后重试" else "，继续等待并重建沙箱"
                            val ev = appendEvent(runId, AgentRunEventDto(type = "system", text = "检测到基础设施中断（${e.message}）${waitHint}并接续第 ${binding.currentRound} 轮（$infraRetries/$maxInfraRetries）…"), binding)
                            runs.findById(runId)?.let { emitStepSse(it, ev) }
                            isRoundResume = isRoundResume || !pendingFreshClaim
                            delay(e.retryDelayMs)
                        }
                    }

                    val doneMetrics = cb ?: break
                    val prevRec = runs.findById(runId) ?: break
                    val latestRec = prevRec
                        .withUsage(doneMetrics.stepCount, doneMetrics.promptTokens, doneMetrics.completionTokens, doneMetrics.cachedTokens, doneMetrics.cacheWriteTokens, doneMetrics.contextTokens)
                    recordUsageDelta(prevRec, latestRec, target.project.id.value)
                    var roundStatus = runCatching { AgentRunStatus.valueOf(doneMetrics.status.uppercase()) }.getOrDefault(AgentRunStatus.FAILED)
                    var roundReason = doneMetrics.stopReason
                    val (sess, incompleteActive) = isSessionActiveWithoutFormalJob(target.sessionId)
                    if (roundStatus == AgentRunStatus.COMPLETED && incompleteActive) {
                        roundStatus = AgentRunStatus.FAILED
                        roundReason = "incomplete_session: 模型提前结束但会话 ${target.sessionId.value.take(8)} 仍处于 ACTIVE 未提交验收/拆分/放弃"
                    }
                    val (roundOutcome, countedComplete) = if (roundStatus != AgentRunStatus.COMPLETED) {
                        roundStatus.name to false
                    } else {
                        reconcileClosedSessionOutcome(sess)
                    }
                    val closedRounds = closeRound(latestRec.rounds, binding, latestRec, roundOutcome, currentEventsFileLength(runId))
                    runs.updateRuntime(
                        runId, clearSessionId = sess == null || sess.state != SessionState.ACTIVE,
                        cardsCompleted = latestRec.cardsCompleted + if (countedComplete) 1 else 0,
                        stepCount = latestRec.stepCount, promptTokens = latestRec.promptTokens, completionTokens = latestRec.completionTokens,
                        cachedTokens = latestRec.cachedTokens, cacheWriteTokens = latestRec.cacheWriteTokens, contextTokens = latestRec.contextTokens,
                        rounds = closedRounds,
                    )
                    finalRoundOutcome = roundOutcome
                    if (roundStatus != AgentRunStatus.COMPLETED) { loopStatus = roundStatus; loopStopReason = roundReason; break }
                    loopStopReason = roundReason ?: "completed"
                }
                if (loopStatus == null) {
                    loopStatus = AgentRunStatus.COMPLETED
                    if (loopStopReason == null) loopStopReason = "completed"
                }
                true
            } == null
            if (timedOut && binding.stopSignal == null) {
                logger.warning("Agent run $runId reached maxDurationMinutes=${binding.maxDurationMinutes}; stopping")
                sidecarClient.stopRun(runId)
                loopStatus = AgentRunStatus.STOPPED
                loopStopReason = "max_duration_reached (${binding.maxDurationMinutes}m)"
            }
        } catch (_: CancellationException) {
            if (!shuttingDown && binding.stopSignal == null) {
                preserveSessionOnExit = true
                loopStatus = AgentRunStatus.STOPPED
                loopStopReason = "interrupted_by_shutdown"
            }
        } catch (s: SuspendRunException) {
            preserveSessionOnExit = true
            val cleanErr = AgentCrypto.redactSecrets(s.message ?: "suspended", binding.secrets)
            logger.warning("Agent run $runId suspended (session preserved): $cleanErr")
            appendEvent(runId, AgentRunEventDto(type = "system", text = cleanErr, isError = s.status == AgentRunStatus.FAILED), binding)
            loopStatus = s.status; loopStopReason = cleanErr
        } catch (t: Throwable) {
            val cleanErr = AgentCrypto.redactSecrets(t.message ?: t.javaClass.simpleName, binding.secrets)
            logger.warning("Agent run $runId failed: $cleanErr")
            appendEvent(runId, AgentRunEventDto(type = "error", text = cleanErr, isError = true), binding)
            loopStatus = AgentRunStatus.FAILED; loopStopReason = cleanErr
        } finally {
            withContext(NonCancellable) {
                activeRuns.remove(runId)
                val totalElapsedMs = binding.baseElapsedMs + (Clock.System.now() - binding.segmentStartedAt).inWholeMilliseconds.coerceAtLeast(0L)
                if (shuttingDown) {
                    // Graceful central shutdown: flush elapsed time & clear startedAt so startup recovery won't double-count
                    runCatching { runs.updateRuntime(runId, elapsedMs = totalElapsedMs, clearStartedAt = true) }
                    return@withContext
                }
                val finalStatus = binding.stopSignal?.status ?: loopStatus ?: AgentRunStatus.STOPPED
                val cleanReason = (binding.stopSignal?.reason ?: loopStopReason)?.let { AgentCrypto.redactSecrets(it, binding.secrets) }
                closeSandboxQuietly(binding, cleanReason ?: finalStatus.name)
                val recBefore = runs.findById(runId)
                var sessionStillActive = false
                if (recBefore != null && finalStatus != AgentRunStatus.COMPLETED && recBefore.currentSessionId != null) {
                    val (sess, incompleteActive) = isSessionActiveWithoutFormalJob(recBefore.currentSessionId)
                    if (sess != null && sess.state == SessionState.ACTIVE) {
                        if (!incompleteActive) {
                            sessionStillActive = true
                        } else {
                            val shouldGiveUp = !preserveSessionOnExit && (pendingFreshClaim || (binding.stopSignal?.giveUpSession ?: recBefore.autoGiveUpOnFailure))
                            if (shouldGiveUp) {
                                releaseActiveSessionIfIdle(recBefore.userId, sess.id, runId, "内置 Agent 异常/超限终止自动释放: ${cleanReason ?: finalStatus.name}", binding)
                            } else {
                                sessionStillActive = true
                                appendEvent(runId, AgentRunEventDto(type = "system", round = binding.currentRound.takeIf { it > 0 }, text = "已保留活跃会话 ${sess.id.value.take(8)}（代码改动已保存至云端虚拟层，可点击「继续运行」原地接续或手动放弃）。"), binding)
                            }
                        }
                    }
                }
                var finalRounds: List<AgentRunRoundMeta>? = null
                if (recBefore != null && recBefore.rounds.isNotEmpty()) {
                    val openIdx = recBefore.rounds.indexOfLast { it.endOffset == null }
                    if (openIdx >= 0) {
                        finalRounds = if (sessionStillActive) {
                            // Keep endOffset=null so resuming later seamlessly continues the exact same round in the JSONL stream
                            recBefore.rounds.mapIndexed { idx, r -> if (idx == openIdx) r.copy(status = "INTERRUPTED") else r }
                        } else {
                            val outcome = finalRoundOutcome ?: when (finalStatus) {
                                AgentRunStatus.COMPLETED -> "COMPLETED"; AgentRunStatus.STOPPED -> "STOPPED"; else -> "FAILED"
                            }
                            closeRound(recBefore.rounds, binding, recBefore, outcome, currentEventsFileLength(runId), onlyIfOpen = true)
                        }
                    }
                }
                appendEvent(runId, AgentRunEventDto(type = "complete", text = "运行结束 (${finalStatus.name}): ${cleanReason ?: "done"}", isError = finalStatus == AgentRunStatus.FAILED), binding)
                runs.markFinished(runId, finalStatus, cleanReason, elapsedMs = totalElapsedMs, rounds = finalRounds)
                runs.findById(runId)?.let { snapshotService.notifyAgentRunsChanged(); emitStepSse(it, null) }
            }
        }
    }

    private suspend fun launchSidecarPrompt(
        binding: ActiveSandboxBinding, runRec: AgentRunSummary, project: ProjectRecord, profilePayload: SidecarProfilePayload,
        targetCardCode: String, sessionId: String, isResume: Boolean, extraInstruction: String?,
        attemptId: String,
    ) {
        val sysPrompt = """
            You are an autonomous Voirilean Lean 4 formalization agent inside an isolated Linux cloud sandbox (/workspace).
            CRITICAL RULES:
            1. First read AGENTS.md and relevant skills/*/SKILL.md inside /workspace using `read` before acting.
            2. Use `bash` with `bash scripts/vl.sh ...` for ALL Voirilean operations (workspace credentials & active session are pre-configured).
            3. Focus on the assigned card in project `${project.id.value}` (moduleRoot `${project.moduleRoot}`).
            4. For PDFs in docs/ or docs/shared/, download via `vl.sh download`, render pages with `pdftoppm -png -r 150`, then inspect the PNG with `read`.
            5. Before spending heavy effort proving a PROOF card, spend 1-2 quick steps testing trivial boundary counterexamples (0, 1, 2, 6, -1, empty set, constant 0/1 functions, missing hypotheses like p.Prime or g 1 = 1); if the target is false, disprove it immediately via `vl.sh refute --wait` (a passing refutation counts as a completed card!).
            6. Do NOT stop while a session is still ACTIVE! Only finish after `vl.sh finish --wait` PASSED, `vl.sh split --wait` PASSED, `vl.sh submit-terminal --wait` PASSED, `vl.sh refute --wait` PASSED, or `vl.sh giveup`.
        """.trimIndent()
        val taskLine = if (isResume) {
            "RESUME existing ACTIVE Voirilean session `$sessionId` on project `${project.id.value}` (${project.title}), card `$targetCardCode` (temp dir `sessions/$sessionId/`). Pass `--session $sessionId` to all session commands; do NOT call `vl.sh start`. Read AGENTS.md, inspect current progress via `bash scripts/vl.sh status --session $sessionId` and `bash scripts/vl.sh ls --session $sessionId`, then continue proving and complete it cleanly."
        } else {
            "Voirilean session `$sessionId` on project `${project.id.value}` (${project.title}), card `$targetCardCode` has ALREADY been claimed for you (temp dir `sessions/$sessionId/`). Pass `--session $sessionId` to all session commands; do NOT call `vl.sh start` again. Read AGENTS.md, inspect OVERVIEW.md, `bash scripts/vl.sh card --project ${project.id.value} $targetCardCode`, and `bash scripts/vl.sh status --session $sessionId`, then complete this card cleanly."
        }
        val userPrompt = if (extraInstruction.isNullOrBlank()) taskLine else "$taskLine\n\nUser extra instruction:\n$extraInstruction"
        val cfg = agentCentralConfig
        val wsCfg = cfg.webSearch.takeIf { it.provider.uppercase() != "NONE" }
        val activeMcp = cfg.mcpServers.filter { it.enabled && it.name.isNotBlank() && it.url.isNotBlank() }
        collectMcpSecrets(activeMcp).forEach { if (it !in binding.secrets) binding.secrets.add(it) }
        sidecarClient.startRun(
            SidecarStartRunRequest(
                runRec.id, attemptId, profilePayload, sysPrompt, userPrompt,
                runRec.maxSteps, runRec.maxTotalTokens,
                runRec.stepCount, runRec.promptTokens, runRec.completionTokens, runRec.cachedTokens,
                runRec.cacheWriteTokens, wsCfg, activeMcp, cfg.allowPrivateBaseUrl,
            )
        )
    }

    suspend fun stopRun(user: AuthUser, runId: String, req: StopAgentRunRequest): AgentRunSummary {
        val rec = requireRunOwner(user, runId)
        if (!rec.status.isActive()) return getRun(runId)
        val reason = req.reason?.trim()?.takeIf { it.isNotEmpty() } ?: "user_stopped"
        val binding = activeRuns[runId]
        if (binding != null) {
            appendEvent(runId, AgentRunEventDto(type = "system", text = "收到停止指令：$reason"), binding)
            binding.stop(StopSignal(AgentRunStatus.STOPPED, reason, giveUpSession = req.giveUpSession))
            sidecarClient.stopRun(runId)
            withTimeoutOrNull(5_000L) { binding.loopJob?.join() }
        } else {
            runs.markFinished(runId, AgentRunStatus.STOPPED, reason)
            snapshotService.notifyAgentRunsChanged()
        }
        return getRun(runId)
    }

    suspend fun steerRun(user: AuthUser, runId: String, req: SteerAgentRunRequest) {
        val rec = requireRunOwner(user, runId)
        when (rec.status) {
            AgentRunStatus.RUNNING -> Unit
            AgentRunStatus.WAITING -> finishCall(HttpStatus.InvalidSessionState.subStatus("当前正在等待新任务卡，暂不可发送引导消息"))
            else -> finishCall(HttpStatus.InvalidSessionState.subStatus(if (rec.status.isActive()) "Agent 正在启动或领取任务卡，请稍候再发送引导消息" else "该运行已结束，无法插话引导"))
        }
        val msg = req.message.trim().take(4000).ifBlank { finishCall(HttpStatus.BadRequest.subStatus("引导消息不能为空")) }
        if (!sidecarClient.steerRun(runId, msg)) finishCall(HttpStatus.Conflict.subStatus("Agent 当前不可接收引导消息"))
        appendEvent(runId, AgentRunEventDto(type = "steer", text = msg))
    }

    // ---- Callbacks from Sidecar & Worker Frames ----

    suspend fun handleSidecarSandboxTool(runId: String, cb: WorkerFrame.CentralSandboxToolReq): WorkerFrame.WorkerSandboxToolResp {
        val binding = activeRuns[runId] ?: return WorkerFrame.WorkerSandboxToolResp("", "", ok = false, error = "Run $runId has no active sandbox")
        val nid = binding.workerNodeId ?: return WorkerFrame.WorkerSandboxToolResp("", "", ok = false, error = "Run $runId has no assigned sandbox worker")
        val reqId = UUID.randomUUID().toString()
        val res = sendAndAwait<WorkerFrame.WorkerSandboxToolResp>(
            nid, reqId, cb.copy(sandboxId = binding.sandboxId, requestId = reqId),
            ((cb.timeoutSec ?: 180).coerceIn(10, 900) + 30) * 1000L,
        )
        return res.getOrElse {
            WorkerFrame.WorkerSandboxToolResp(binding.sandboxId, reqId, ok = false, error = if (it.message == "offline") "Target sandbox worker is offline" else "Sandbox tool timed out")
        }
    }

    private suspend fun recordUsageDelta(before: AgentRunSummary, after: AgentRunSummary, projectId: String?) {
        val model = after.model?.trim()?.take(128)?.takeIf { it.isNotEmpty() } ?: return
        val dSteps = (after.stepCount - before.stepCount).coerceAtLeast(0)
        val delta = TokenUsage(
            (after.promptTokens - before.promptTokens).coerceAtLeast(0L),
            (after.cachedTokens - before.cachedTokens).coerceAtLeast(0L),
            (after.cacheWriteTokens - before.cacheWriteTokens).coerceAtLeast(0L),
            (after.completionTokens - before.completionTokens).coerceAtLeast(0L),
        )
        if (dSteps > 0 || delta.total > 0L) {
            runCatching {
                usageHourly.recordDelta(AgentUsageHourly.floorToHourUtc(Clock.System.now()), after.userId, projectId.orEmpty(), model, dSteps, delta)
            }.onFailure { logger.warning("Failed recording hourly usage delta for run ${after.id}: ${it.message}") }
        }
    }

    suspend fun handleSidecarEvent(runId: String, cb: AgentRunEventDto) {
        val rec = runs.findById(runId) ?: return
        val binding = activeRuns[runId]
        val secrets = binding?.secrets.orEmpty()
        val clean = cb.copy(
            text = cb.text?.let { AgentCrypto.redactSecrets(it, secrets) },
            toolArgs = cb.toolArgs?.let { AgentCrypto.redactSecrets(it, secrets) },
            toolResult = cb.toolResult?.let { AgentCrypto.redactSecrets(it, secrets) },
        )
        val ev = appendEvent(runId, clean, binding)
        if (clean.type == "tool_start" && binding != null) binding.nudgeCount = 0
        var cur = rec
        if (clean.step != null || clean.promptTokens != null || clean.contextTokens != null) {
            cur = rec.withUsage(clean.step, clean.promptTokens, clean.completionTokens, clean.cachedTokens, clean.cacheWriteTokens, clean.contextTokens)
            val activeProjectId = rec.rounds.firstOrNull { binding != null && it.round == binding.currentRound }?.projectId
                ?: rec.rounds.lastOrNull()?.projectId
                ?: rec.projectId?.value
            recordUsageDelta(rec, cur, activeProjectId)
            val totalTok = cur.totalTokens()
            val updatedRounds = if (binding != null && rec.rounds.isNotEmpty()) {
                rec.rounds.map {
                    if (it.round != binding.currentRound) it else it.copy(
                        stepCount = (cur.stepCount - binding.roundBaseSteps).coerceAtLeast(0),
                        totalTokens = (totalTok - binding.roundBaseTokens).coerceAtLeast(0L),
                    )
                }
            } else rec.rounds
            runs.updateRuntime(
                runId, stepCount = cur.stepCount, promptTokens = cur.promptTokens, completionTokens = cur.completionTokens,
                cachedTokens = cur.cachedTokens, cacheWriteTokens = cur.cacheWriteTokens, contextTokens = cur.contextTokens,
                rounds = updatedRounds.takeIf { it != rec.rounds },
            )
            cur = cur.copy(rounds = updatedRounds)
        }
        emitStepSse(cur, ev)
    }

    private suspend fun isSessionActiveWithoutFormalJob(sid: SessionId?): Pair<SessionRecord?, Boolean> {
        val sess = sid?.let { sessions.findById(it) } ?: return null to false
        return sess to (sess.state == SessionState.ACTIVE && jobs.listActiveBySession(sid).none { it.kind.isSessionFormal() })
    }

    suspend fun handleSidecarBeforeComplete(runId: String, cb: SidecarMetricsCallback): SidecarBeforeCompleteResponse {
        val rec = runs.findById(runId) ?: return SidecarBeforeCompleteResponse("finish")
        val binding = activeRuns[runId]?.takeIf { it.stopSignal == null } ?: return SidecarBeforeCompleteResponse("finish")
        val (sess, incomplete) = isSessionActiveWithoutFormalJob(rec.currentSessionId)
        val totalTok = cb.promptTokens + cb.completionTokens + cb.cachedTokens + cb.cacheWriteTokens
        if (incomplete && sess != null && binding.nudgeCount < 2 && rec.withinBudget(cb.stepCount, totalTok)) {
            binding.nudgeCount += 1
            return SidecarBeforeCompleteResponse(
                "nudge",
                "STOP REJECTED (nudge ${binding.nudgeCount}/2): Voirilean session `${sess.id.value}` on card `${rec.targetCardCode ?: sess.cardId.value}` is STILL ACTIVE with no running acceptance/split/terminal/refutation job. Continue working and either pass `bash scripts/vl.sh finish --wait`, `vl.sh split --wait`, `vl.sh submit-terminal --wait`, `vl.sh refute --wait`, or formally release with `vl.sh giveup`.",
            )
        }
        return SidecarBeforeCompleteResponse("finish")
    }

    fun handleSidecarComplete(runId: String, cb: SidecarMetricsCallback) {
        val b = activeRuns[runId] ?: return
        if (cb.attemptId != null && b.activeAttemptId != null && cb.attemptId != b.activeAttemptId) return
        b.roundDone?.complete(RoundResult.SidecarDone(cb))
    }

    private fun handleInfraLost(b: ActiveSandboxBinding, reason: String) {
        b.sandboxOpened = false
        b.activeAttemptId = null
        b.roundDone?.complete(RoundResult.InfraLost(reason))
    }

    suspend fun onWorkerFrame(node: WorkerNodeRecord, frame: WorkerFrame) {
        when (frame) {
            is WorkerFrame.WorkerSandboxOpenAck -> pendingReplies.remove(frame.requestId)?.complete(frame)
            is WorkerFrame.WorkerSandboxToolResp -> pendingReplies.remove(frame.requestId)?.complete(frame)
            is WorkerFrame.WorkerSandboxClosed -> {
                val b = activeRuns.values.firstOrNull { it.sandboxId == frame.sandboxId && it.workerNodeId == node.id } ?: return
                logger.warning("Worker ${node.nodeName} reported sandbox ${frame.sandboxId} closed (${frame.reason}); triggering self-healing recovery")
                handleInfraLost(b, "sandbox_closed: ${frame.reason ?: "unexpected"}")
            }
            else -> Unit
        }
    }

    fun hasActiveSandboxOnWorker(nodeId: WorkerNodeId): Boolean = activeRuns.values.any { it.workerNodeId == nodeId }

    suspend fun onWorkerLost(nodeId: WorkerNodeId) {
        for (b in activeRuns.values.filter { it.workerNodeId == nodeId }) {
            logger.warning("Worker $nodeId lost; triggering self-healing recovery for run ${b.runId}")
            handleInfraLost(b, "worker_disconnected (${b.workerNodeName ?: nodeId.value.take(8)})")
        }
    }

    private suspend fun releaseActiveSessionIfIdle(
        userId: UserId, sid: SessionId, runId: String, reason: String, binding: ActiveSandboxBinding?,
    ) {
        val (sess, incompleteActive) = isSessionActiveWithoutFormalJob(sid)
        if (!incompleteActive || sess == null) return
        val owner = users.findById(userId)?.toAuthUser() ?: return
        if (runCatching { sessionLifecycle.giveUp(owner, sid, GiveUpRequest(GiveUpReason.OTHER, reason.take(500))); true }.getOrDefault(false)) {
            runs.updateRuntime(runId, clearSessionId = true)
            appendEvent(runId, AgentRunEventDto(type = "system", text = "已自动放弃未验收会话 ${sid.value.take(8)} 并释放卡片锁。"), binding)
        }
    }

    // ---- JSONL Event Trace Persistence (Forward + Tail/Reverse + Bounded Round Pagination) ----

    private fun appendEvent(runId: String, ev: AgentRunEventDto, binding: ActiveSandboxBinding? = activeRuns[runId]): AgentRunEventDto {
        val roundNum = ev.round ?: binding?.currentRound?.takeIf { it > 0 }
        val ts = if (ev.ts > 0L) ev.ts else System.currentTimeMillis()
        val dto = ev.copy(seq = binding?.eventSeq?.incrementAndGet() ?: 0L, ts = ts, round = roundNum)
        synchronized(eventLocks.computeIfAbsent(runId) { Any() }) {
            eventsFile(runId).appendText(dataJson.encodeToString(dto) + "\n", Charsets.UTF_8)
        }
        return dto
    }

    suspend fun readEventsSlice(
        runId: String, offset: Long? = null, before: Long? = null, limit: Int = 80, round: Int? = null,
    ): AgentRunEventsSlice {
        val rec = requireRunExists(runId)
        val roundMeta = round?.let { r -> rec.rounds.firstOrNull { it.round == r } }
        if (round != null && roundMeta == null) return AgentRunEventsSlice(runId, emptyList(), 0L, 0L, false, true)
        val sliceActive = rec.status.isActive() && (roundMeta == null || roundMeta.endOffset == null)
        return synchronized(eventLocks.computeIfAbsent(runId) { Any() }) {
            readJsonlSlice(eventsFile(runId), runId, offset, before, limit, sliceActive, roundMeta?.startOffset ?: 0L, roundMeta?.endOffset ?: Long.MAX_VALUE)
        }
    }

    companion object {
        internal fun readLastEventSeqFromFile(file: File, maxScanBytes: Long = 2L * 1024 * 1024): Long {
            if (!file.isFile || file.length() == 0L) return 0L
            return runCatching {
                RandomAccessFile(file, "r").use { raf ->
                    val len = raf.length()
                    val stopPos = (len - maxScanBytes).coerceAtLeast(0L)
                    var pos = len
                    var carry = ""
                    while (pos > stopPos) {
                        val readLen = minOf(65_536L, pos - stopPos).toInt()
                        val chunkStart = pos - readLen
                        val buf = ByteArray(readLen).also { raf.seek(chunkStart); raf.readFully(it) }
                        val combined = String(buf, Charsets.UTF_8) + carry
                        val parts = combined.split('\n')
                        carry = if (chunkStart > stopPos) parts.first() else ""
                        val startIdx = if (chunkStart > stopPos) 1 else 0
                        for (i in parts.lastIndex downTo startIdx) {
                            val line = parts[i].trim()
                            if (line.isEmpty()) continue
                            val seq = runCatching { dataJson.decodeFromString<AgentRunEventDto>(line).seq }.getOrNull()
                            if (seq != null && seq > 0L) return@use seq
                        }
                        pos = chunkStart
                    }
                    0L
                }
            }.getOrDefault(0L)
        }

        internal fun resolveRunTargeting(
            scopedProjectId: ProjectId?,
            targetCardCode: String?,
            hasResumeSession: Boolean,
            reqMaxCards: Int?,
            reqWaitWhenIdle: Boolean,
        ): Pair<Int, Boolean> {
            val targeted = hasResumeSession || !targetCardCode.isNullOrBlank()
            if (targeted) {
                require(scopedProjectId != null) { "指定目标卡片或续跑会话时必须指定目标项目" }
                require(reqMaxCards == null || reqMaxCards == 1) { "指定目标卡片或续跑会话时最大连续卡数只能为 1" }
                require(!reqWaitWhenIdle) { "指定目标卡片或续跑会话时不能开启无卡挂起等待" }
                return 1 to false
            }
            val maxCards = reqMaxCards ?: 10
            require(maxCards in 1..100) { "最大连续卡数必须在 1 到 100 之间" }
            return maxCards to reqWaitWhenIdle
        }

        internal fun resolveRunBudgets(
            maxSteps: Int?, maxTotalTokens: Long?, maxDurationMinutes: Int?, maxAllowedDurationMinutes: Int,
        ): Triple<Int, Long, Int> {
            val steps = maxSteps ?: 0
            require(steps >= 0) { "总步数上限不能小于 0" }
            val tokens = maxTotalTokens ?: 0L
            require(tokens >= 0L) { "总 Token 预算不能小于 0" }
            val maxAllowed = maxAllowedDurationMinutes.coerceAtLeast(1)
            val durMin = maxDurationMinutes ?: minOf(360, maxAllowed)
            require(durMin >= 1) { "总时长上限必须大于等于 1 分钟" }
            require(durMin <= maxAllowed) { "总时长上限（${durMin} 分钟）超过系统允许的最大时间上限（${maxAllowed} 分钟）" }
            return Triple(steps, tokens, durMin)
        }

        internal fun readJsonlSlice(
            file: File, runId: String, offset: Long?, before: Long?, limit: Int, isActive: Boolean,
            minOffset: Long = 0L, maxOffset: Long = Long.MAX_VALUE,
        ): AgentRunEventsSlice {
            if (!file.isFile) return AgentRunEventsSlice(runId, emptyList(), 0L, 0L, false, !isActive)
            val fileLen = file.length()
            val clampedMin = minOffset.coerceIn(0L, fileLen)
            val clampedMax = maxOffset.coerceIn(clampedMin, fileLen)
            val maxEvents = limit.coerceIn(1, 300)

            if (offset != null && before == null) {
                val safeOff = offset.coerceIn(clampedMin, clampedMax)
                val out = mutableListOf<AgentRunEventDto>()
                var nextPos = safeOff
                if (safeOff < clampedMax) {
                    RandomAccessFile(file, "r").use { raf ->
                        raf.seek(safeOff)
                        while (out.size < maxEvents && raf.filePointer < clampedMax) {
                            val raw = raf.readLine() ?: break
                            val utf8 = String(raw.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8).trim()
                            if (utf8.isNotEmpty()) runCatching { dataJson.decodeFromString<AgentRunEventDto>(utf8) }.getOrNull()?.let(out::add)
                            nextPos = minOf(raf.filePointer, clampedMax)
                        }
                    }
                }
                return AgentRunEventsSlice(runId, out, nextPos, safeOff, safeOff > clampedMin, !isActive && nextPos >= clampedMax)
            }

            val endPos = (before ?: clampedMax).coerceIn(clampedMin, clampedMax)
            if (endPos <= clampedMin) {
                return AgentRunEventsSlice(runId, emptyList(), clampedMin, clampedMin, false, !isActive && endPos >= clampedMax)
            }
            val chunks = ArrayList<ByteArray>()
            var pos = endPos
            var newlineCount = 0
            RandomAccessFile(file, "r").use { raf ->
                while (pos > clampedMin && newlineCount <= maxEvents) {
                    val readLen = minOf(32_768L, pos - clampedMin).toInt()
                    val chunkStart = pos - readLen
                    val buf = ByteArray(readLen).also { raf.seek(chunkStart); raf.readFully(it) }
                    chunks.add(buf)
                    for (i in readLen - 1 downTo 0) if (buf[i] == '\n'.code.toByte() && (chunkStart + i) < endPos - 1) newlineCount++
                    pos = chunkStart
                }
            }
            val combined = ByteArray((endPos - pos).toInt()).also { dst ->
                var off = 0
                for (c in chunks.asReversed()) { System.arraycopy(c, 0, dst, off, c.size); off += c.size }
            }
            val parsed = ArrayList<Pair<Long, AgentRunEventDto>>()
            var lineStart = 0
            for (i in 0..combined.size) {
                if (i == combined.size || combined[i] == '\n'.code.toByte()) {
                    if (i > lineStart) {
                        val text = String(combined, lineStart, i - lineStart, Charsets.UTF_8).trim()
                        if (text.isNotEmpty()) runCatching { dataJson.decodeFromString<AgentRunEventDto>(text) }.getOrNull()?.let { parsed.add((pos + lineStart) to it) }
                    }
                    lineStart = i + 1
                }
            }
            val slice = if (parsed.size > maxEvents) parsed.takeLast(maxEvents) else parsed
            val earliestPos = slice.firstOrNull()?.first ?: pos
            return AgentRunEventsSlice(runId, slice.map { it.second }, endPos, earliestPos, earliestPos > clampedMin, !isActive && endPos >= clampedMax)
        }
    }
}
