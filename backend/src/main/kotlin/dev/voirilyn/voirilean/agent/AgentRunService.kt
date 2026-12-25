package dev.voirilyn.voirilean.agent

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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Clock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.io.RandomAccessFile
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

@Serializable
data class SidecarMetricsCallback(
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
    private val workerRegistry: WorkerRegistry,
    private val sidecarClient: AgentSidecarClient,
    private val sessionLifecycle: SessionLifecycleService,
    private val snapshotService: PanelSnapshotService,
) {
    private val logger = VoirileanLogger.getLogger<AgentRunService>()

    private data class ActiveSandboxBinding(
        val sandboxId: String,
        val runId: String,
        val runToken: String,
        val workerNodeId: WorkerNodeId,
        val workerNodeName: String,
        val userId: UserId,
        val projectId: ProjectId?,
        val maxDurationMinutes: Int,
        val secrets: List<String>,
        val extraInstruction: String? = null,
        val attemptedCardKeys: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        val eventSeq: AtomicLong = AtomicLong(0L),
        @Volatile var runTimer: Job? = null,
        @Volatile var currentRound: Int = 1,
        @Volatile var roundBaseSteps: Int = 0,
        @Volatile var roundBaseTokens: Long = 0L,
        @Volatile var sandboxOpened: Boolean = false,
        @Volatile var waitingForCard: Boolean = false,
        @Volatile var userStopped: Boolean = false,
        @Volatile var nudgeCount: Int = 0,
    )

    private data class PendingOAuthFlow(
        val userId: UserId,
        val provider: String,
        val profileId: String?,
        val name: String?,
        val baseUrl: String?,
        val createdAtMs: Long = System.currentTimeMillis(),
    )

    private val activeRuns = ConcurrentHashMap<String, ActiveSandboxBinding>()
    private val startingResumeSessions = ConcurrentHashMap.newKeySet<SessionId>()
    private val pendingReplies = ConcurrentHashMap<String, CompletableDeferred<WorkerFrame>>()
    private val pendingOAuthFlows = ConcurrentHashMap<String, PendingOAuthFlow>()
    private val disconnectGraceJobs = ConcurrentHashMap<WorkerNodeId, Job>()
    private val eventLocks = ConcurrentHashMap<String, Any>()
    private val wakeMutex = Mutex()
    private var serviceScope: CoroutineScope? = null

    @Volatile private var cachedProviders: List<CatalogProviderView>? = null
    @Volatile private var cachedProvidersAtMs: Long = 0L

    private val formalJobKinds = setOf(JobKind.ACCEPTANCE, JobKind.SPLIT_TYPECHECK, JobKind.TERMINAL_TYPECHECK)
    private val providerRegex = Regex("^[a-z0-9][a-z0-9._-]{0,47}$")
    private val effortLevels = setOf("off", "minimal", "low", "medium", "high", "xhigh", "max")

    private val runsDir: File get() = File(dataDir, "agent-runs").apply { mkdirs() }
    private fun eventsFile(runId: String): File = File(runsDir, "${runId.replace(Regex("[^A-Za-z0-9_-]"), "")}.jsonl")
    private fun scopeLabel(projectId: ProjectId?): String = projectId?.let { "项目 ${it.value}" } ?: "全局活跃项目"

    fun start(parentScope: CoroutineScope) {
        val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]) + Dispatchers.IO)
        serviceScope = scope
        suspend fun tryWake(pid: String?) {
            if (activeRuns.values.any { it.waitingForCard && !it.userStopped }) {
                runCatching { wakeWaitingRuns(pid) }.onFailure { logger.warning("wakeWaitingRuns failed: ${it.message}") }
            }
        }
        scope.launch {
            snapshotService.revisionUpdates.collect { ev -> if (ev.eventType == "project_changed") tryWake(ev.projectId) }
        }
        scope.launch {
            while (isActive) { delay(30_000L); tryWake(null) }
        }
    }

    fun stop() {
        disconnectGraceJobs.values.forEach { it.cancel() }; disconnectGraceJobs.clear()
        val bindings = activeRuns.values.toList()
        activeRuns.clear()
        bindings.forEach { it.runTimer?.cancel() }
        if (bindings.isNotEmpty()) {
            runCatching {
                runBlocking {
                    withTimeoutOrNull(2_000L) {
                        bindings.forEach { b ->
                            runCatching { workerRegistry.sendFrame(b.workerNodeId, WorkerFrame.CentralSandboxClose(b.sandboxId, "central_shutdown")) }
                        }
                    }
                }
            }
        }
        sidecarClient.close()
        serviceScope?.cancel()
        serviceScope = null
    }

    suspend fun recoverOrphanedRunsOnStartup() {
        val count = runs.recoverOrphanedRunsOnStartup()
        if (count > 0) logger.warning("Marked $count orphaned active agent run(s) as STOPPED (server_restarted)")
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

    private fun emitStepSse(rec: AgentRunSummary, ev: AgentRunEventDto?) {
        snapshotService.notifyAgentRunStep(
            AgentRunStepSseEvent(
                rec.id, rec.status, rec.stepCount, rec.cardsCompleted,
                rec.promptTokens, rec.completionTokens, rec.cachedTokens,
                rec.cacheWriteTokens, rec.contextTokens,
                rec.currentSessionId?.value, rec.targetCardCode, rec.stopReason, rec.rounds, ev,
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

    private suspend fun loadRunCredentials(rec: AgentRunSummary): Triple<AuthUser, UserLlmProfileRecord, String>? {
        val owner = users.findById(rec.userId)?.toAuthUser() ?: return null
        val prof = rec.profileId?.let { profiles.findById(it) } ?: return null
        val cred = runCatching { AgentCrypto.decrypt(prof.apiKeyEnc, agentCentralConfig.encryptionKey) }.getOrNull() ?: return null
        if (rec.model.isNullOrBlank()) return null
        return Triple(owner, prof, cred)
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
            validateBaseUrl(req.baseUrl), encryptSecret(apiKey), AgentCrypto.maskApiKey(apiKey),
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
        val manualKey = req.apiKey?.trim()?.takeIf { it.isNotEmpty() }
        val authType = if (manualKey != null) LlmAuthType.API_KEY else (saved?.authType ?: LlmAuthType.API_KEY)
        val credential = manualKey ?: saved?.let { decryptSecret(it.apiKeyEnc) } ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 API Key 或 OAuth 凭据"))
        val resp = sidecarClient.testProfile(SidecarProfilePayload(saved?.id, provider, authType, baseUrl, model, credential, null))
        return resp.copy(error = resp.error?.let { AgentCrypto.redactSecrets(it, listOf(credential)) })
    }

    suspend fun startOAuthFlow(user: AuthUser, req: StartOAuthFlowRequest): OAuthFlowStatusView {
        requireAgentEnabled()
        val provider = validateProvider(req.provider)
        val profileId = req.profileId?.trim()?.takeIf { it.isNotEmpty() }?.also { requireProfileOwner(user, it) }
        val baseUrl = validateBaseUrl(req.baseUrl)
        val snap = runCatching { sidecarClient.startOAuth(provider) }
            .getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "启动 OAuth 登录失败")) }
        val now = System.currentTimeMillis()
        pendingOAuthFlows.entries.removeIf { now - it.value.createdAtMs > 16 * 60_000L }
        pendingOAuthFlows[snap.flowId] = PendingOAuthFlow(
            user.id, provider, profileId, req.name?.trim()?.take(64)?.takeIf { it.isNotEmpty() }, baseUrl,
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
                    pending.baseUrl ?: existing.baseUrl, enc, hint,
                ) ?: finishCall(HttpStatus.NotFound)
            } else {
                val catName = runCatching { listProviders().firstOrNull { it.id == pending.provider }?.name }.getOrNull()
                profiles.create(user.id, (pending.name ?: catName ?: pending.provider).take(64), pending.provider, LlmAuthType.OAUTH, pending.baseUrl, enc, hint)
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

    fun listAvailableSandboxes(): List<AgentSandboxNodeView> {
        val nowSec = Clock.System.now().epochSeconds
        return workerRegistry.listLive()
            .filter { WorkerRegistry.isOnline(it.record, it, nowSec) && it.record.enabled && it.record.allowAgentSandbox }
            .map { live ->
                val rec = live.record; val sb = live.sandbox
                val slots = (if (rec.agentSandboxSlots > 0) rec.agentSandboxSlots else 2).coerceIn(1, 32)
                val busy = activeRuns.values.count { it.workerNodeId == rec.id }
                val backend = sb?.backend ?: "NONE"
                AgentSandboxNodeView(
                    rec.id.value, rec.nodeName, backend, backend == "DOCKER" && sb?.imageReady == true,
                    slots, if (backend == "DOCKER") (slots - busy).coerceAtLeast(0) else 0,
                    rec.agentSandboxMemoryMb, rec.agentSandboxCpuCores, rec.agentSandboxPidsLimit,
                )
            }
            .sortedWith(
                compareByDescending<AgentSandboxNodeView> { it.backend == "DOCKER" && it.imageReady && it.freeSlots > 0 }
                    .thenByDescending { it.freeSlots }.thenBy { it.nodeName }
            )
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
        return avail.firstOrNull { it.backend == "DOCKER" && it.imageReady && it.freeSlots > 0 }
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

    suspend fun listRuns(viewer: AuthUser?, onlyMine: Boolean = false, projectId: ProjectId? = null, limit: Int = 50): List<AgentRunSummary> =
        hydrateSummaries(runs.list(if (onlyMine && viewer != null) viewer.id else null, projectId, limit))

    private suspend fun isSessionResumable(sid: SessionId?): Boolean {
        if (sid == null || sid in startingResumeSessions) return false
        val (_, activeIdle) = isSessionActiveWithoutFormalJob(sid)
        return activeIdle && !runs.hasActiveForSession(sid)
    }

    suspend fun getRun(runId: String): AgentRunSummary {
        val summary = hydrateSummaries(listOf(requireRunExists(runId))).first()
        val canResume = !summary.status.isActive() && isSessionResumable(summary.currentSessionId)
        return if (canResume) summary.copy(resumable = true) else summary
    }

    private suspend fun listClaimableCandidates(scopedProjectId: ProjectId?): MutableList<Pair<ProjectRecord, CardRecord>> {
        val targetProjects = if (scopedProjectId != null) {
            listOfNotNull(projects.findById(scopedProjectId)?.takeIf { it.status == ProjectStatus.ACTIVE })
        } else {
            projects.listAll().filter { it.status == ProjectStatus.ACTIVE }
        }
        val candidates = ArrayList<Pair<ProjectRecord, CardRecord>>()
        for (proj in targetProjects) {
            val allCards = cards.listByProject(proj.id, includeText = false)
            if (allCards.none { it.status == CardStatus.READY }) continue
            val byCode = allCards.associateBy { it.code }
            val byId = allCards.associateBy { it.id }
            val activeSessions = sessions.listActiveByProject(proj.id)
            for (c in allCards) {
                if (c.status == CardStatus.READY && CardGraphValidator.checkClaimable(proj, c, byCode, byId, activeSessions).claimable) {
                    candidates.add(proj to c)
                }
            }
        }
        candidates.sortWith(compareByDescending<Pair<ProjectRecord, CardRecord>> { it.second.priority }.thenBy { it.first.id.value }.thenBy { it.second.code })
        return candidates
    }

    private suspend fun claimFromCandidates(
        user: AuthUser, candidates: MutableList<Pair<ProjectRecord, CardRecord>>,
        scopedProjectId: ProjectId?, attemptedKeys: MutableSet<String>,
    ): Pair<ProjectRecord, SessionView>? {
        val it = candidates.iterator()
        while (it.hasNext()) {
            val (proj, card) = it.next()
            if (scopedProjectId != null && proj.id != scopedProjectId) continue
            val key = "${proj.id.value}:${card.code}"
            if (key in attemptedKeys) continue
            val claimed = runCatching { sessionLifecycle.createSession(user, proj.id, card.code) }.getOrNull() ?: continue
            it.remove()
            attemptedKeys.add(key)
            return proj to claimed
        }
        return null
    }

    private suspend fun claimNextCardForRun(
        user: AuthUser, scopedProjectId: ProjectId?, attemptedKeys: MutableSet<String>,
    ): Pair<ProjectRecord, SessionView>? =
        claimFromCandidates(user, listClaimableCandidates(scopedProjectId), scopedProjectId, attemptedKeys)

    private suspend fun resolveInitialTarget(
        user: AuthUser, req: StartAgentRunRequest, resumeSid: SessionRecord?, scopedProject: ProjectRecord?,
        waitWhenIdle: Boolean, attempted: MutableSet<String>,
    ): Triple<ProjectRecord, SessionId, String>? {
        if (resumeSid != null) {
            val code = cards.findById(resumeSid.cardId)?.code ?: req.targetCardCode?.trim()?.takeIf { it.isNotEmpty() }
                ?: finishCall(HttpStatus.NotFound.subStatus("待续跑会话的卡片不存在"))
            return Triple(scopedProject!!, resumeSid.id, code)
        }
        val requestedCode = req.targetCardCode?.trim()?.takeIf { it.isNotEmpty() }
        return when {
            req.mode == AgentRunMode.SINGLE_CARD -> {
                val code = requestedCode ?: finishCall(HttpStatus.BadRequest.subStatus("单卡模式必须指定 targetCardCode"))
                val claimed = sessionLifecycle.createSession(user, scopedProject!!.id, code)
                Triple(scopedProject, claimed.sessionId, claimed.cardCode)
            }
            requestedCode != null -> {
                val p = scopedProject ?: finishCall(HttpStatus.BadRequest.subStatus("指定目标卡号时必须同时选择目标项目"))
                val claimed = sessionLifecycle.createSession(user, p.id, requestedCode)
                Triple(p, claimed.sessionId, claimed.cardCode)
            }
            else -> {
                val found = claimNextCardForRun(user, scopedProject?.id, attempted)
                if (found != null) Triple(found.first, found.second.sessionId, found.second.cardCode)
                else if (waitWhenIdle) null
                else finishCall(HttpStatus.Conflict.subStatus("${scopeLabel(scopedProject?.id)}当前没有可领取的 READY 任务卡"))
            }
        }
    }

    private suspend fun seedSandboxSession(runId: String, projectId: String, sessionId: String, cardCode: String) {
        val sessJson = """{"sessionId":"$sessionId","projectId":"$projectId","cardCode":"$cardCode"}"""
        handleSidecarSandboxTool(runId, WorkerFrame.CentralSandboxToolReq(op = "WRITE", path = ".voirilean/session.json", content = "$sessJson\n"))
        handleSidecarSandboxTool(runId, WorkerFrame.CentralSandboxToolReq(op = "EXEC", command = "mkdir -p sessions/$sessionId"))
    }

    private suspend fun ensureSandboxOpenAndLaunch(
        runId: String, binding: ActiveSandboxBinding, proj: ProjectRecord,
        cardCode: String, sessionId: SessionId,
        profile: UserLlmProfileRecord, modelName: String, reasoningEffort: String?, credential: String,
        isResume: Boolean, isFreshClaim: Boolean,
    ) {
        var startedPrompt = false
        try {
            if (!binding.sandboxOpened) {
                val reqId = UUID.randomUUID().toString()
                val res = sendAndAwait<WorkerFrame.WorkerSandboxOpenAck>(
                    binding.workerNodeId, reqId,
                    WorkerFrame.CentralSandboxOpen(binding.sandboxId, reqId, binding.runToken, maxLifetimeSec = binding.maxDurationMinutes * 60 + 300),
                    60_000L,
                )
                val ack = res.getOrElse {
                    error(if (it.message == "offline") "无法向节点 ${binding.workerNodeName} 发送开启沙箱指令" else "等待节点 ${binding.workerNodeName} 启动云电脑沙箱超时 (60s)")
                }
                if (!ack.ok) error("启动云电脑沙箱失败: ${ack.error ?: "unknown"}")
                binding.sandboxOpened = true
                if (binding.userStopped || !activeRuns.containsKey(runId)) {
                    runCatching { workerRegistry.sendFrame(binding.workerNodeId, WorkerFrame.CentralSandboxClose(binding.sandboxId, "stopped_during_open")) }
                    return
                }
                appendEvent(runId, AgentRunEventDto(type = "system", text = "云电脑沙箱已就绪，开始调用 ${profile.provider}/$modelName${reasoningEffort?.let { " [$it]" } ?: ""}…"))
            }
            seedSandboxSession(runId, proj.id.value, sessionId.value, cardCode)
            runs.updateRuntime(runId, status = AgentRunStatus.RUNNING)
            val currentRec = runs.findById(runId) ?: return
            emitStepSse(currentRec, null)
            startedPrompt = true
            launchSidecarPrompt(
                currentRec, proj,
                SidecarProfilePayload(profile.id, profile.provider, profile.authType, profile.baseUrl, modelName, credential, reasoningEffort),
                cardCode, sessionId.value, isResume, binding.extraInstruction,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            val cleanErr = AgentCrypto.redactSecrets(t.message ?: t.javaClass.simpleName, binding.secrets)
            logger.warning("Agent run $runId failed during startup: $cleanErr")
            appendEvent(runId, AgentRunEventDto(type = "error", text = cleanErr, isError = true), binding)
            finalizeRun(runId, AgentRunStatus.FAILED, cleanErr, forceGiveUp = !startedPrompt && isFreshClaim)
        }
    }

    private suspend fun advanceToClaimedCard(
        rec: AgentRunSummary, binding: ActiveSandboxBinding, baseRounds: List<AgentRunRoundMeta>,
        nextProj: ProjectRecord, nextSess: SessionView, startOff: Long,
        prof: UserLlmProfileRecord, cred: String, bannerText: String, asyncLaunch: Boolean,
    ) {
        val nextRoundNum = (baseRounds.maxOfOrNull { it.round } ?: 0) + 1
        val nextRounds = baseRounds + AgentRunRoundMeta(
            round = nextRoundNum, projectId = nextProj.id.value, cardCode = nextSess.cardCode,
            sessionId = nextSess.sessionId.value, status = "RUNNING", startOffset = startOff,
            startedAt = Clock.System.now().toString(),
        )
        binding.waitingForCard = false
        binding.currentRound = nextRoundNum
        binding.roundBaseSteps = rec.stepCount
        binding.roundBaseTokens = rec.totalTokens()
        binding.nudgeCount = 0
        runs.updateRuntime(
            rec.id,
            status = if (binding.sandboxOpened) AgentRunStatus.RUNNING else AgentRunStatus.STARTING,
            currentSessionId = nextSess.sessionId, targetCardCode = nextSess.cardCode,
            contextTokens = 0, rounds = nextRounds,
        )
        val ev = appendEvent(rec.id, AgentRunEventDto(type = "system", text = bannerText), binding)
        snapshotService.notifyAgentRunsChanged()
        runs.findById(rec.id)?.let { emitStepSse(it, ev) }
        val launchBlock: suspend () -> Unit = {
            ensureSandboxOpenAndLaunch(
                rec.id, binding, nextProj, nextSess.cardCode, nextSess.sessionId,
                prof, rec.model!!, rec.reasoningEffort, cred, isResume = false, isFreshClaim = true,
            )
        }
        if (asyncLaunch) serviceScope?.launch { launchBlock() } else launchBlock()
    }

    suspend fun startRun(user: AuthUser, req: StartAgentRunRequest): AgentRunSummary {
        requireAgentEnabled()
        val cfg = agentCentralConfig
        val profile = requireProfileOwner(user, req.profileId)
        val chosenModel = req.model.trim().take(128).ifBlank { finishCall(HttpStatus.BadRequest.subStatus("请选择模型")) }
        val chosenEffort = validateEffort(req.reasoningEffort)
        val (maxSteps, maxTokens, maxDurMin) = runCatching {
            resolveRunBudgets(req.maxSteps, req.maxTotalTokens, req.maxDurationMinutes, cfg.maxDurationMinutes)
        }.getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "运行预算参数不合法")) }
        if (runs.countActive(user.id) >= cfg.maxConcurrentRunsPerUser) {
            finishCall(HttpStatus.TooManyRequests.subStatus("当前活跃托管 Agent 数已达个人上限 (${cfg.maxConcurrentRunsPerUser})"))
        }
        if (runs.countActive() >= cfg.maxGlobalRuns) {
            finishCall(HttpStatus.TooManyRequests.subStatus("平台当前活跃托管 Agent 数已达全局上限 (${cfg.maxGlobalRuns})"))
        }

        val resumeSid = req.resumeSessionId?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            val sid = raw.toSessionIdOrNull() ?: finishCall(HttpStatus.BadRequest.subStatus("无效的 resumeSessionId"))
            val sess = sessions.findById(sid) ?: finishCall(HttpStatus.NotFound.subStatus("待续跑的会话不存在"))
            if (sess.userId != user.id) finishCall(HttpStatus.NotOwner)
            if (req.projectId != null && sess.projectId != req.projectId) finishCall(HttpStatus.BadRequest.subStatus("待续跑会话不属于当前项目"))
            if (sess.state != SessionState.ACTIVE) finishCall(HttpStatus.InvalidSessionState.subStatus("会话当前状态为 ${sess.state}，无法续跑"))
            if (jobs.listActiveBySession(sid).any { it.kind in formalJobKinds }) {
                finishCall(HttpStatus.Conflict.subStatus("该会话当前存在进行中的正式验收/拆卡/终检作业，无法续跑"))
            }
            sess
        }

        if (resumeSid != null && !startingResumeSessions.add(resumeSid.id)) {
            finishCall(HttpStatus.Conflict.subStatus("该会话正在启动续跑，请勿重复提交"))
        }
        return try {
            if (resumeSid != null && runs.hasActiveForSession(resumeSid.id)) {
                finishCall(HttpStatus.Conflict.subStatus("该会话已由另一个运行中的内置 Agent 托管，无法重复续跑"))
            }

            val scopedProjectId: ProjectId? = resumeSid?.projectId ?: req.projectId
            val scopedProject: ProjectRecord? = scopedProjectId?.let { pid ->
                val p = projects.findById(pid) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
                if (p.status == ProjectStatus.ARCHIVED) finishCall(HttpStatus.CardUnavailable.subStatus("项目已归档，无法启动托管 Agent"))
                p
            }
            if (req.mode == AgentRunMode.SINGLE_CARD && scopedProject == null) {
                finishCall(HttpStatus.BadRequest.subStatus("单卡模式必须指定目标项目"))
            }

            val waitWhenIdle = req.mode == AgentRunMode.AUTO_LOOP && req.waitWhenIdle
            val credential = decryptSecret(profile.apiKeyEnc)
            val chosenNode = pickSandboxNode(req.workerNodeId)
            val workerNodeId = WorkerNodeId(chosenNode.id)
            val attempted = ConcurrentHashMap.newKeySet<String>()
            val target = resolveInitialTarget(user, req, resumeSid, scopedProject, waitWhenIdle, attempted)
            target?.let { (p, _, code) -> attempted.add("${p.id.value}:$code") }

            val sandboxId = UUID.randomUUID().toString().replace("-", "").take(20)
            val runToken = "agt_" + ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
            val maxCards = (req.maxCards ?: if (req.mode == AgentRunMode.SINGLE_CARD) 1 else 10).coerceIn(1, 100)
            val contextWindow = runCatching {
                listProviders().firstOrNull { it.id == profile.provider }?.models?.firstOrNull { it.id == chosenModel }?.contextWindow
            }.getOrNull()

            val now = Clock.System.now()
            val initialRounds = target?.let { (p, sid, code) ->
                listOf(AgentRunRoundMeta(1, p.id.value, code, sid.value, "RUNNING", 0L, startedAt = now.toString()))
            } ?: emptyList()
            val runRec = runs.create(
                AgentRunSummary(
                    id = UUID.randomUUID().toString(), userId = user.id, projectId = scopedProjectId,
                    profileId = profile.id, model = chosenModel, reasoningEffort = chosenEffort,
                    mode = req.mode, targetCardCode = target?.third, waitWhenIdle = waitWhenIdle,
                    autoGiveUpOnFailure = req.autoGiveUpOnFailure, workerNodeId = workerNodeId, sandboxId = sandboxId,
                    currentSessionId = target?.second,
                    status = if (target == null) AgentRunStatus.WAITING else AgentRunStatus.STARTING,
                    maxCards = maxCards, maxSteps = maxSteps, maxTotalTokens = maxTokens,
                    contextWindow = contextWindow, rounds = initialRounds, startedAt = now, createdAt = now,
                )
            )
            val binding = ActiveSandboxBinding(
                sandboxId, runRec.id, runToken, workerNodeId, chosenNode.nodeName, user.id, scopedProjectId,
                maxDurMin, listOf(credential, runToken), req.extraInstruction?.trim()?.takeIf { it.isNotEmpty() }, attempted,
                currentRound = if (target == null) 0 else 1, waitingForCard = target == null,
            )
            activeRuns[runRec.id] = binding

            val scope = serviceScope ?: finishCall(HttpStatus.InternalServerError.subStatus("AgentRunService 未启动"))
            binding.runTimer = scope.launch {
                delay(maxDurMin * 60_000L)
                logger.warning("Agent run ${runRec.id} reached maxDurationMinutes=$maxDurMin; stopping")
                sidecarClient.stopRun(runRec.id)
                finalizeRun(runRec.id, AgentRunStatus.STOPPED, "max_duration_reached (${maxDurMin}m)")
            }
            if (target == null) {
                appendEvent(runRec.id, AgentRunEventDto(type = "system", text = "${scopeLabel(scopedProjectId)}当前暂无可领取的 READY 任务卡，已进入等待状态（有新卡时将自动领取并在节点 ${chosenNode.nodeName} 启动沙箱）…"), binding)
                snapshotService.notifyAgentRunsChanged()
                return getRun(runRec.id)
            }
            val (claimedProj, activeSid, activeCode) = target
            val startMsg = if (resumeSid != null) {
                "已接管活跃会话 ${activeSid.value.take(8)} 续跑卡片 ${claimedProj.id.value}/$activeCode，正在节点 ${chosenNode.nodeName} 创建云电脑沙箱…"
            } else {
                "已为本次运行领取卡片 ${claimedProj.id.value}/$activeCode（会话 ${activeSid.value.take(8)}），正在节点 ${chosenNode.nodeName} 创建云电脑沙箱…"
            }
            appendEvent(runRec.id, AgentRunEventDto(type = "system", text = startMsg), binding)
            snapshotService.notifyAgentRunsChanged()
            scope.launch {
                ensureSandboxOpenAndLaunch(
                    runRec.id, binding, claimedProj, activeCode, activeSid,
                    profile, chosenModel, chosenEffort, credential,
                    isResume = resumeSid != null, isFreshClaim = resumeSid == null,
                )
            }
            getRun(runRec.id)
        } finally {
            resumeSid?.let { startingResumeSessions.remove(it.id) }
        }
    }

    private suspend fun launchSidecarPrompt(
        runRec: AgentRunSummary, project: ProjectRecord, profilePayload: SidecarProfilePayload,
        targetCardCode: String, sessionId: String, isResume: Boolean, extraInstruction: String?,
    ) {
        val sysPrompt = """
            You are an autonomous Voirilean Lean 4 formalization agent inside an isolated Linux cloud sandbox (/workspace).
            CRITICAL RULES:
            1. First read AGENTS.md and relevant skills/*/SKILL.md inside /workspace using `read` before acting.
            2. Use `bash` with `bash scripts/vl.sh ...` for ALL Voirilean operations (workspace credentials & active session are pre-configured).
            3. Focus on the assigned card in project `${project.id.value}` (moduleRoot `${project.moduleRoot}`).
            4. For PDFs in docs/ or docs/shared/, download via `vl.sh download`, render pages with `pdftoppm -png -r 150`, then inspect the PNG with `read`.
            5. Do NOT stop while a session is still ACTIVE! Only finish after `vl.sh finish --wait` PASSED, `vl.sh split --wait` PASSED, `vl.sh submit-terminal --wait` PASSED, or `vl.sh giveup`.
        """.trimIndent()
        val taskLine = if (isResume) {
            "RESUME existing ACTIVE Voirilean session `$sessionId` on project `${project.id.value}` (${project.title}), card `$targetCardCode` (pre-written to `.voirilean/session.json`, temp dir `sessions/$sessionId/`). Do NOT call `vl.sh start`. Read AGENTS.md, inspect current progress via `bash scripts/vl.sh status --session $sessionId` and `bash scripts/vl.sh ls --session $sessionId`, then continue proving and complete it cleanly."
        } else {
            "Voirilean session `$sessionId` on project `${project.id.value}` (${project.title}), card `$targetCardCode` has ALREADY been claimed for you and saved to `.voirilean/session.json` (temp dir `sessions/$sessionId/`). Do NOT call `vl.sh start` again. Read AGENTS.md, inspect OVERVIEW.md, `bash scripts/vl.sh card --project ${project.id.value} $targetCardCode`, and `bash scripts/vl.sh status --session $sessionId`, then complete this card cleanly."
        }
        val userPrompt = if (extraInstruction.isNullOrBlank()) taskLine else "$taskLine\n\nUser extra instruction:\n$extraInstruction"
        val wsCfg = agentCentralConfig.webSearch.takeIf { it.provider.uppercase() != "NONE" }
        sidecarClient.startRun(
            SidecarStartRunRequest(
                runRec.id, profilePayload, sysPrompt, userPrompt,
                runRec.maxSteps, runRec.maxTotalTokens,
                runRec.stepCount, runRec.promptTokens, runRec.completionTokens, runRec.cachedTokens,
                runRec.cacheWriteTokens, wsCfg,
            )
        )
    }

    suspend fun stopRun(user: AuthUser, runId: String, req: StopAgentRunRequest): AgentRunSummary {
        val rec = requireRunOwner(user, runId)
        if (!rec.status.isActive()) return getRun(runId)
        val binding = activeRuns[runId]?.apply { userStopped = true; waitingForCard = false }
        sidecarClient.stopRun(runId)
        val reason = req.reason?.trim()?.takeIf { it.isNotEmpty() } ?: "user_stopped"
        if (req.giveUpSession && rec.currentSessionId != null) {
            releaseActiveSessionIfIdle(rec.userId, rec.currentSessionId, runId, "手动停止并放弃: $reason", binding)
        }
        appendEvent(runId, AgentRunEventDto(type = "system", text = "收到停止指令：$reason"), binding)
        finalizeRun(runId, AgentRunStatus.STOPPED, reason, skipAutoGiveUp = !req.giveUpSession)
        return getRun(runId)
    }

    suspend fun steerRun(user: AuthUser, runId: String, req: SteerAgentRunRequest) {
        val rec = requireRunOwner(user, runId)
        if (!rec.status.isActive()) finishCall(HttpStatus.InvalidSessionState.subStatus("该运行已结束，无法插话引导"))
        if (rec.status == AgentRunStatus.WAITING) finishCall(HttpStatus.InvalidSessionState.subStatus("当前正在等待新任务卡，暂不可发送引导消息"))
        val msg = req.message.trim().take(4000).ifBlank { finishCall(HttpStatus.BadRequest.subStatus("引导消息不能为空")) }
        if (!sidecarClient.steerRun(runId, msg)) finishCall(HttpStatus.Conflict.subStatus("Agent 当前不可接收引导消息"))
        appendEvent(runId, AgentRunEventDto(type = "steer", text = msg))
    }

    // ---- Callbacks from Sidecar & Worker Frames ----

    suspend fun handleSidecarSandboxTool(runId: String, cb: WorkerFrame.CentralSandboxToolReq): WorkerFrame.WorkerSandboxToolResp {
        val binding = activeRuns[runId] ?: return WorkerFrame.WorkerSandboxToolResp("", "", ok = false, error = "Run $runId has no active sandbox")
        val reqId = UUID.randomUUID().toString()
        val res = sendAndAwait<WorkerFrame.WorkerSandboxToolResp>(
            binding.workerNodeId, reqId, cb.copy(sandboxId = binding.sandboxId, requestId = reqId),
            ((cb.timeoutSec ?: 180).coerceIn(10, 900) + 30) * 1000L,
        )
        return res.getOrElse {
            WorkerFrame.WorkerSandboxToolResp(binding.sandboxId, reqId, ok = false, error = if (it.message == "offline") "Target sandbox worker is offline" else "Sandbox tool timed out")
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
        var cur = rec
        if (clean.step != null || clean.promptTokens != null || clean.contextTokens != null) {
            cur = rec.withUsage(clean.step, clean.promptTokens, clean.completionTokens, clean.cachedTokens, clean.cacheWriteTokens, clean.contextTokens)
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
        return sess to (sess.state == SessionState.ACTIVE && jobs.listActiveBySession(sid).none { it.kind in formalJobKinds })
    }

    suspend fun handleSidecarBeforeComplete(runId: String, cb: SidecarMetricsCallback): SidecarBeforeCompleteResponse {
        val rec = runs.findById(runId) ?: return SidecarBeforeCompleteResponse("finish")
        val binding = activeRuns[runId]?.takeIf { !it.userStopped } ?: return SidecarBeforeCompleteResponse("finish")
        val (sess, incomplete) = isSessionActiveWithoutFormalJob(rec.currentSessionId)
        val totalTok = cb.promptTokens + cb.completionTokens + cb.cachedTokens + cb.cacheWriteTokens
        if (incomplete && sess != null && binding.nudgeCount < 2 && rec.withinBudget(cb.stepCount, totalTok)) {
            binding.nudgeCount += 1
            return SidecarBeforeCompleteResponse(
                "nudge",
                "STOP REJECTED (nudge ${binding.nudgeCount}/2): Voirilean session `${sess.id.value}` on card `${rec.targetCardCode ?: sess.cardId.value}` is STILL ACTIVE with no running acceptance/split/terminal job. Continue working and either pass `bash scripts/vl.sh finish --wait`, `vl.sh split --wait`, `vl.sh submit-terminal --wait`, or formally release with `vl.sh giveup`.",
            )
        }
        return SidecarBeforeCompleteResponse("finish")
    }

    suspend fun handleSidecarComplete(runId: String, cb: SidecarMetricsCallback) {
        val rawRec = runs.findById(runId)?.takeIf { it.status.isActive() } ?: return
        val binding = activeRuns[runId]
        val rec = rawRec.withUsage(cb.stepCount, cb.promptTokens, cb.completionTokens, cb.cachedTokens, cb.cacheWriteTokens, cb.contextTokens)
        var finalStatus = runCatching { AgentRunStatus.valueOf(cb.status.uppercase()) }.getOrDefault(AgentRunStatus.FAILED)
        var stopReason = cb.stopReason

        val (sess, incompleteActive) = isSessionActiveWithoutFormalJob(rec.currentSessionId)
        if (finalStatus == AgentRunStatus.COMPLETED && incompleteActive) {
            finalStatus = AgentRunStatus.FAILED
            stopReason = "incomplete_session: 模型提前结束但会话 ${rec.currentSessionId?.value?.take(8)} 仍处于 ACTIVE 未提交验收/拆分/放弃"
        }
        val (roundOutcome, countedComplete) = when {
            finalStatus != AgentRunStatus.COMPLETED -> finalStatus.name to false
            sess?.state == SessionState.GIVEN_UP -> {
                val fb = cardFeedbacks.findLatestBySession(sess.id)
                when {
                    fb?.kind == FeedbackKind.INVALID_STATEMENT -> "INVALID_STATEMENT" to true
                    fb?.reason == GiveUpReason.TOO_HARD.name -> "TOO_HARD" to false
                    else -> "GIVEN_UP" to false
                }
            }
            else -> {
                val isSplit = sess != null && jobs.listSummariesBySession(sess.id, 10)
                    .any { it.kind == JobKind.SPLIT_TYPECHECK && it.state == JobState.PASSED }
                (if (isSplit) "SPLIT" else "COMPLETED") to true
            }
        }
        val nextCards = if (countedComplete) rec.cardsCompleted + 1 else rec.cardsCompleted
        runs.updateRuntime(
            runId, clearSessionId = sess == null || sess.state != SessionState.ACTIVE, cardsCompleted = nextCards,
            stepCount = rec.stepCount, promptTokens = rec.promptTokens, completionTokens = rec.completionTokens,
            cachedTokens = rec.cachedTokens, cacheWriteTokens = rec.cacheWriteTokens, contextTokens = rec.contextTokens,
        )

        val curRoundPid = rec.rounds.firstOrNull { it.round == binding?.currentRound }?.projectId ?: rec.projectId?.value
        if (curRoundPid != null && !rec.targetCardCode.isNullOrBlank()) binding?.attemptedCardKeys?.add("$curRoundPid:${rec.targetCardCode}")

        if (rec.mode == AgentRunMode.AUTO_LOOP && finalStatus == AgentRunStatus.COMPLETED &&
            binding != null && !binding.userStopped && nextCards < rec.maxCards && rec.withinBudget()
        ) {
            val scopeOk = rec.projectId == null || projects.findById(rec.projectId)?.status == ProjectStatus.ACTIVE
            val creds = if (scopeOk) loadRunCredentials(rec) else null
            if (creds != null) {
                val (owner, prof, cred) = creds
                val endOff = currentEventsFileLength(runId)
                val closedRounds = closeRound(rec.rounds, binding, rec, roundOutcome, endOff)
                val claimedNext = claimNextCardForRun(owner, rec.projectId, binding.attemptedCardKeys)
                if (claimedNext != null) {
                    val (nextProj, nextSess) = claimedNext
                    advanceToClaimedCard(
                        rec, binding, closedRounds, nextProj, nextSess, endOff, prof, cred,
                        "AUTO_LOOP 第 ${nextCards + 1}/${rec.maxCards} 轮：已自动领取卡片 ${nextProj.id.value}/${nextSess.cardCode}（会话 ${nextSess.sessionId.value.take(8)}）",
                        asyncLaunch = false,
                    )
                    return
                }
                if (rec.waitWhenIdle) {
                    binding.waitingForCard = true; binding.roundBaseSteps = rec.stepCount
                    binding.roundBaseTokens = rec.totalTokens(); binding.nudgeCount = 0
                    runs.updateRuntime(
                        runId, status = AgentRunStatus.WAITING, clearSessionId = true, clearTargetCardCode = true,
                        contextTokens = 0, rounds = closedRounds,
                    )
                    val ev = appendEvent(runId, AgentRunEventDto(type = "system", text = "AUTO_LOOP：${scopeLabel(rec.projectId)}当前暂无更多未尝试的可领取 READY 卡片，已进入等待状态（有新卡时将自动领取恢复）…"), binding)
                    snapshotService.notifyAgentRunsChanged()
                    runs.findById(runId)?.let { emitStepSse(it, ev) }
                    return
                }
                appendEvent(runId, AgentRunEventDto(type = "system", text = "AUTO_LOOP：${scopeLabel(rec.projectId)}已无更多未尝试的可领取 READY 卡片，运行结束。"), binding)
            }
        }
        val cleanReason = stopReason?.let { AgentCrypto.redactSecrets(it, binding?.secrets.orEmpty()) }
        appendEvent(runId, AgentRunEventDto(type = "complete", text = "运行结束 (${finalStatus.name}): ${cleanReason ?: "done"}", isError = finalStatus == AgentRunStatus.FAILED), binding)
        finalizeRun(runId, finalStatus, cleanReason, finalRoundOutcome = roundOutcome)
    }

    private suspend fun wakeWaitingRuns(changedProjectId: String?) = wakeMutex.withLock {
        if (serviceScope == null) return@withLock
        val waiters = activeRuns.values.filter {
            it.waitingForCard && !it.userStopped && (changedProjectId == null || it.projectId == null || it.projectId.value == changedProjectId)
        }
        if (waiters.isEmpty()) return@withLock
        val candidates = listClaimableCandidates(changedProjectId?.let(::ProjectId))
        if (candidates.isEmpty()) return@withLock
        for (binding in waiters) {
            if (candidates.isEmpty()) break
            val rec = runs.findById(binding.runId) ?: continue
            if (rec.status != AgentRunStatus.WAITING) { binding.waitingForCard = false; continue }
            if (rec.cardsCompleted >= rec.maxCards || !rec.withinBudget()) {
                binding.waitingForCard = false
                finalizeRun(rec.id, AgentRunStatus.COMPLETED, "budget_reached_while_waiting")
                continue
            }
            val (owner, prof, cred) = loadRunCredentials(rec) ?: continue
            val (nextProj, nextSess) = claimFromCandidates(owner, candidates, rec.projectId, binding.attemptedCardKeys) ?: continue
            advanceToClaimedCard(
                rec, binding, rec.rounds, nextProj, nextSess, currentEventsFileLength(rec.id), prof, cred,
                "检测到新的可领取卡片 ${nextProj.id.value}/${nextSess.cardCode}（会话 ${nextSess.sessionId.value.take(8)}），自动恢复执行…",
                asyncLaunch = true,
            )
        }
    }

    suspend fun onWorkerFrame(node: WorkerNodeRecord, frame: WorkerFrame) {
        when (frame) {
            is WorkerFrame.WorkerSandboxOpenAck -> pendingReplies.remove(frame.requestId)?.complete(frame)
            is WorkerFrame.WorkerSandboxToolResp -> pendingReplies.remove(frame.requestId)?.complete(frame)
            is WorkerFrame.WorkerSandboxClosed -> {
                val b = activeRuns.values.firstOrNull { it.sandboxId == frame.sandboxId && it.workerNodeId == node.id } ?: return
                logger.warning("Worker ${node.nodeName} reported sandbox ${frame.sandboxId} closed (${frame.reason})")
                sidecarClient.stopRun(b.runId)
                finalizeRun(b.runId, AgentRunStatus.FAILED, "sandbox_closed: ${frame.reason ?: "unexpected"}")
            }
            else -> Unit
        }
    }

    fun onWorkerDisconnected(nodeId: WorkerNodeId) {
        if (activeRuns.values.none { it.workerNodeId == nodeId }) return
        val scope = serviceScope ?: return
        disconnectGraceJobs.remove(nodeId)?.cancel()
        disconnectGraceJobs[nodeId] = scope.launch {
            delay(30_000L)
            if (workerRegistry.getLive(nodeId) != null) return@launch
            for (b in activeRuns.values.filter { it.workerNodeId == nodeId }) {
                logger.warning("Worker $nodeId did not reconnect within 30s; aborting agent run ${b.runId}")
                sidecarClient.stopRun(b.runId)
                appendEvent(b.runId, AgentRunEventDto(type = "error", text = "云电脑节点断连超过 30 秒，已自动止损停机。", isError = true), b)
                finalizeRun(b.runId, AgentRunStatus.FAILED, "worker_disconnected")
            }
        }
    }

    fun onWorkerReconnected(nodeId: WorkerNodeId) { disconnectGraceJobs.remove(nodeId)?.cancel() }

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

    private suspend fun finalizeRun(
        runId: String, status: AgentRunStatus, stopReason: String?,
        skipAutoGiveUp: Boolean = false, forceGiveUp: Boolean = false, finalRoundOutcome: String? = null,
    ) {
        val binding = activeRuns.remove(runId)
        binding?.let { b ->
            b.runTimer?.cancel()
            b.waitingForCard = false
            if (b.sandboxOpened) {
                runCatching { workerRegistry.sendFrame(b.workerNodeId, WorkerFrame.CentralSandboxClose(b.sandboxId, stopReason ?: status.name)) }
            }
        }
        val recBefore = runs.findById(runId)
        if (recBefore != null && status != AgentRunStatus.COMPLETED && recBefore.currentSessionId != null) {
            val (sess, incompleteActive) = isSessionActiveWithoutFormalJob(recBefore.currentSessionId)
            if (incompleteActive && sess != null) {
                if (forceGiveUp || (!skipAutoGiveUp && recBefore.autoGiveUpOnFailure)) {
                    releaseActiveSessionIfIdle(recBefore.userId, sess.id, runId, "内置 Agent 异常/超限终止自动释放: ${stopReason ?: status.name}", binding)
                } else {
                    appendEvent(runId, AgentRunEventDto(type = "system", round = binding?.currentRound, text = "已保留活跃会话 ${sess.id.value.take(8)}（代码改动已保存至云端虚拟层，可点击「基于此会话续跑」接管或手动放弃）。"), binding)
                }
            }
        }
        if (recBefore != null && recBefore.rounds.isNotEmpty()) {
            val outcome = finalRoundOutcome ?: when (status) {
                AgentRunStatus.COMPLETED -> "COMPLETED"; AgentRunStatus.STOPPED -> "STOPPED"; else -> "FAILED"
            }
            val closedRounds = closeRound(recBefore.rounds, binding, recBefore, outcome, currentEventsFileLength(runId), onlyIfOpen = true)
            if (closedRounds != recBefore.rounds) runs.updateRuntime(runId, rounds = closedRounds)
        }
        runs.markFinished(runId, status, stopReason)
        runs.findById(runId)?.let { finalRec ->
            snapshotService.notifyAgentRunsChanged()
            emitStepSse(finalRec, null)
        }
    }

    // ---- JSONL Event Trace Persistence (Forward + Tail/Reverse + Bounded Round Pagination) ----

    private fun appendEvent(runId: String, ev: AgentRunEventDto, binding: ActiveSandboxBinding? = activeRuns[runId]): AgentRunEventDto {
        val dto = ev.copy(seq = binding?.eventSeq?.incrementAndGet() ?: 0L, round = ev.round ?: binding?.currentRound)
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
