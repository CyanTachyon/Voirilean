package dev.voirilyn.voirilean.jobs

import dev.voirilyn.voirilean.config.fileConfig
import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.config.sessionConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.source.GitMirrorService
import dev.voirilyn.voirilean.source.LeanImportsGenerator
import dev.voirilyn.voirilean.source.SourceChecks
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.source.WorkspaceManager
import dev.voirilyn.voirilean.storage.BuildArtifactStore
import dev.voirilyn.voirilean.storage.JobLogStore
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.HttpStatus
import kotlinx.datetime.Clock
import kotlinx.serialization.encodeToString
import kotlin.time.Duration.Companion.seconds

/**
 * Unified job submission and worker completion service for
 * LEAN, CHECK, ACCEPTANCE, REBUILD, SPLIT_TYPECHECK, and TERMINAL_TYPECHECK jobs.
 * Synchronous `SOURCE` checks run in-process without persisting a job row or log file.
 */
class JobService(
    private val projects: Projects,
    private val projectAdmins: ProjectAdmins,
    private val sessions: Sessions,
    private val cards: Cards,
    private val cardSplits: CardSplits,
    private val cardFeedbacks: CardFeedbacks,
    private val jobs: Jobs,
    private val workerNodes: WorkerNodes,
    private val workerRegistry: WorkerRegistry,
    private val sourceStore: SourceStore,
    private val workspaceManager: WorkspaceManager,
    private val jobLogStore: JobLogStore,
    private val cardSplitService: CardSplitService,
    private val projectDependencyService: ProjectDependencyService,
    private val snapshotService: PanelSnapshotService,
    private val buildArtifactStore: BuildArtifactStore,
    private val progressTracker: JobAttemptProgressTracker,
    private val gitMirrorService: GitMirrorService,
) {
    private val logger = VoirileanLogger.getLogger<JobService>()

    @Volatile
    var onDominoEnqueued: () -> Unit = {}

    sealed interface AcceptanceDispatchClaim {
        data class Claimed(val job: JobRecord, val refreshedFromSeq: Long?) : AcceptanceDispatchClaim
        data object Deferred : AcceptanceDispatchClaim
        data object Skipped : AcceptanceDispatchClaim
        data class Aborted(val projectId: ProjectId, val projectChanged: Boolean) : AcceptanceDispatchClaim
    }

    private data class CancelTxResult(
        val job: JobRecord,
        val reason: String,
        val nextSessionState: SessionState?,
        val projectChanged: Boolean,
    )

    private data class MaintenancePartition(
        val mainlineOverlay: Map<String, FileEntry?>,
        val stagedTargets: Map<String, FileEntry>,
        val editedTargetCodes: List<String>,
        val targetBaseShas: Map<String, String>,
    )

    private sealed interface CandidateBuildResult {
        data class Ok(
            val changed: List<String>,
            val candidateFiles: Map<String, FileEntry>,
            val payload: PendingMaintenancePayload?,
        ) : CandidateBuildResult

        data class Err(
            val status: HttpStatus,
            val reason: String,
            val data: Map<String, List<String>>? = null,
        ) : CandidateBuildResult
    }

    private data class AcceptanceDriftCheck(
        val maintPayload: PendingMaintenancePayload?,
        val targetCodeChanged: Boolean = false,
        val editedTargetBaseChanged: Boolean = false,
        val needsRefresh: Boolean = false,
        val abortReason: String? = null,
    )

    private fun validateMaintenanceStubsResult(
        moduleRoot: String,
        card: CardRecord,
        rawStubs: Map<String, String>,
        mainlineFiles: Map<String, FileEntry>,
        overlayKeys: Set<String>,
    ): Result<Map<String, FileEntry>> = runCatching {
        if (rawStubs.isEmpty()) return@runCatching emptyMap()
        require(card.kind == CardKind.MAINTENANCE) { "仅 MAINTENANCE 维护卡支持附带临时 stubFiles" }
        CardGraphValidator.validateStubFiles(
            moduleRoot = moduleRoot,
            existingMainlinePaths = mainlineFiles.keys,
            stubFiles = rawStubs,
            forbidKeys = overlayKeys,
            forbidExistingMainline = true,
        ).mapValues { (_, content) -> sourceStore.putObjectBytes(content.toByteArray(Charsets.UTF_8)) }
    }

    private suspend fun partitionMaintenanceTargetsResult(
        projectId: ProjectId,
        headFiles: Map<String, FileEntry>,
        overlay: Map<String, FileEntry?>,
        card: CardRecord,
    ): Result<MaintenancePartition> {
        if (card.kind != CardKind.MAINTENANCE) {
            return Result.success(MaintenancePartition(overlay, emptyMap(), emptyList(), emptyMap()))
        }
        val mainlineOverlay = linkedMapOf<String, FileEntry?>()
        val stagedTargets = linkedMapOf<String, FileEntry>()
        val editedCodes = mutableListOf<String>()
        val baseShas = linkedMapOf<String, String>()
        for ((path, entry) in overlay) {
            if (path.startsWith("src/Targets/") && path.endsWith(".lean")) {
                if (entry == null) return Result.failure(IllegalArgumentException("不能删除已有任务卡的目标文件: $path"))
                val tCode = path.removePrefix("src/Targets/").removeSuffix(".lean")
                val tCard = cards.findByProjectAndCode(projectId, tCode)
                    ?: return Result.failure(IllegalArgumentException("待修复目标卡片 '$tCode' 不存在"))
                if (tCard.status.isVoided() || tCard.targetCode == null) {
                    return Result.failure(IllegalArgumentException("待修复目标卡片 '$tCode' 已作废或无锁定 targetCode"))
                }
                editedCodes.add(tCode)
                baseShas[tCode] = FileUtils.sha256Hex(tCard.targetCode.toByteArray(Charsets.UTF_8))
                if (tCard.status.isTerminalComplete() || path in headFiles) mainlineOverlay[path] = entry
                else stagedTargets[path] = entry
            } else {
                mainlineOverlay[path] = entry
            }
        }
        return Result.success(MaintenancePartition(mainlineOverlay, stagedTargets, editedCodes.distinct().sorted(), baseShas))
    }

    private suspend fun findEditedTargetConflictInTx(
        projectId: ProjectId,
        editedTargetCodes: List<String>,
        lookupCard: suspend (String) -> CardRecord?,
        voidedMsg: (String) -> String,
        activeMsg: (String) -> String,
    ): String? {
        if (editedTargetCodes.isEmpty()) return null
        val activeSessList = sessions.listActiveByProject(projectId)
        for (tc in editedTargetCodes) {
            val tCard = lookupCard(tc)
            if (tCard == null || tCard.status.isVoided()) return voidedMsg(tc)
            if (tCard.status == CardStatus.ACTIVE || activeSessList.any { it.cardId == tCard.id }) return activeMsg(tc)
        }
        return null
    }

    private suspend fun buildAcceptanceCandidate(
        project: ProjectRecord,
        card: CardRecord,
        headFiles: Map<String, FileEntry>,
        overlay: Map<String, FileEntry?>,
        rawStubs: Map<String, String>? = null,
        preservedStubs: Map<String, FileEntry>? = null,
        isRefresh: Boolean = false,
    ): CandidateBuildResult {
        val changed = if (card.kind == CardKind.MAINTENANCE) overlay.keys.sorted()
        else overlay.keys.filter { !it.startsWith("src/Targets/") }.sorted()
        if (changed.isEmpty()) {
            val msg = if (isRefresh) "主线推进后当前会话不再包含有效变更，请重新检查并提交 finish" else "当前会话没有任何源码或文档变更"
            return CandidateBuildResult.Err(HttpStatus.BadRequest, msg)
        }
        val outside = changed.filterNot { workspaceManager.ownsPath(card.ownedPaths, it) }
        if (outside.isNotEmpty()) {
            return CandidateBuildResult.Err(HttpStatus.PathNotOwned, "存在越权修改的文件: ${outside.joinToString(", ")}")
        }
        if (project.config.requireCardNotes && card.kind != CardKind.MAINTENANCE) {
            val notePath = "notes/${card.code}.tex"
            val noteEntry = (if (notePath in overlay) overlay[notePath] else headFiles[notePath])
                ?: return CandidateBuildResult.Err(HttpStatus.BadRequest, "项目启用了 require_card_notes，缺少数学笔记 $notePath")
            if (sourceStore.readObjectBytes(noteEntry.sha256).toString(Charsets.UTF_8).isBlank()) {
                return CandidateBuildResult.Err(HttpStatus.BadRequest, "数学笔记 $notePath 不能为空")
            }
        }
        val part = partitionMaintenanceTargetsResult(project.id, headFiles, overlay, card).getOrElse { err ->
            return CandidateBuildResult.Err(HttpStatus.BadRequest, err.message ?: "维护卡目标校验失败")
        }
        val stubs = when {
            rawStubs != null -> validateMaintenanceStubsResult(project.moduleRoot, card, rawStubs, headFiles, overlay.keys).getOrElse { err ->
                return CandidateBuildResult.Err(HttpStatus.BadRequest, err.message ?: "临时 stubFiles 校验失败")
            }
            preservedStubs != null -> preservedStubs.filterKeys { it !in headFiles && it !in overlay.keys }
            else -> emptyMap()
        }
        val candidateFiles = buildLeanCandidateFiles(project.moduleRoot, headFiles, part.mainlineOverlay, card)
        val filesToScan = LinkedHashMap<String, FileEntry>(candidateFiles.size + part.stagedTargets.size).apply {
            putAll(candidateFiles); putAll(part.stagedTargets)
        }
        val scan = SourceChecks.scanManifest(filesToScan, sourceStore::readObjectBytes, jobConfig.forbiddenTokens)
        if (!scan.passed) {
            val first = scan.violations.first()
            val prefix = if (isRefresh) "主线刷新后源码预检未通过" else "源码预检未通过"
            return CandidateBuildResult.Err(
                status = HttpStatus.BadRequest,
                reason = "$prefix: ${first.path}:${first.line}: forbidden '${first.token}': ${first.excerpt}",
                data = mapOf("errors" to scan.violations.map { "${it.path}:${it.line}: ${it.token}" }),
            )
        }
        val payload = if (card.kind == CardKind.MAINTENANCE &&
            (part.stagedTargets.isNotEmpty() || stubs.isNotEmpty() || part.editedTargetCodes.isNotEmpty())
        ) {
            PendingMaintenancePayload(part.stagedTargets, stubs, part.editedTargetCodes, part.targetBaseShas)
        } else null
        return CandidateBuildResult.Ok(changed, candidateFiles, payload)
    }

    private data class AcceptanceTarget(
        val session: SessionRecord,
        val card: CardRecord,
        val domino: AutoDominoPayload?,
    )

    private suspend fun resolveAcceptanceTargetInTx(
        lockedProject: ProjectRecord,
        freshJob: JobRecord,
    ): Pair<AcceptanceTarget?, String?> {
        val domino = decodeAutoDominoPayloadOrNull(freshJob.payloadJson)
        val freshSession = freshJob.sessionId?.let { sessions.lockForUpdate(it) }
        if (freshSession == null || (!freshSession.state.isActive() && domino == null)) {
            return null to "会话已结束 (${freshSession?.state})"
        }
        if (lockedProject.status == ProjectStatus.ARCHIVED) {
            return null to "项目已归档，无法执行正式验收"
        }
        val card = freshJob.cardId?.let { cards.findById(it) }
        if (card == null || card.status.isVoided() || card.status.isTerminalComplete() || (domino != null && card.status != CardStatus.ACTIVE)) {
            return null to "任务卡已不存在或状态已变更 (${card?.status})"
        }
        return AcceptanceTarget(freshSession, card, domino) to null
    }

    private suspend fun loadAcceptanceOverlayInTx(
        lockedProject: ProjectRecord,
        session: SessionRecord,
        card: CardRecord,
        headFiles: Map<String, FileEntry>,
        domino: AutoDominoPayload?,
    ): Map<String, FileEntry?>? = if (domino != null) {
        cardSplits.findById(domino.splitId)?.reductionFiles?.takeIf { it.isNotEmpty() }
    } else {
        workspaceManager.sessionOverlayChanges(
            session, LeanImportsGenerator.generatedPaths(lockedProject.moduleRoot), headFiles, card,
        )
    }

    private suspend fun rebuildAcceptanceCandidateInTx(
        lockedProject: ProjectRecord,
        session: SessionRecord,
        card: CardRecord,
        headFiles: Map<String, FileEntry>,
        maintPayload: PendingMaintenancePayload?,
        domino: AutoDominoPayload? = null,
    ): CandidateBuildResult {
        val overlay = loadAcceptanceOverlayInTx(lockedProject, session, card, headFiles, domino)
            ?: return CandidateBuildResult.Err(HttpStatus.BadRequest, "拆卡归约证明已不存在，无法刷新自动多米诺验收候选")
        return buildAcceptanceCandidate(
            project = lockedProject,
            card = card,
            headFiles = headFiles,
            overlay = overlay,
            preservedStubs = maintPayload?.stagedStubs.orEmpty(),
            isRefresh = true,
        )
    }

    private suspend fun inspectAcceptanceDriftInTx(
        lockedProject: ProjectRecord,
        freshJob: JobRecord,
        card: CardRecord,
        allProjectCards: Map<String, CardRecord>?,
        stageLabel: String,
    ): AcceptanceDriftCheck {
        val targetRevSeq = freshJob.targetMainlineRevisionSeq ?: 0L
        val maintPayload = if (card.kind == CardKind.MAINTENANCE) parseMaintenancePayload(freshJob.payloadJson) else null
        val currentTargetPath = card.targetPath
        val targetCodeChanged = if (!currentTargetPath.isNullOrBlank() && card.targetCode != null) {
            freshJob.manifestFiles[currentTargetPath]?.sha256 != FileUtils.sha256Hex(card.targetCode.toByteArray(Charsets.UTF_8))
        } else false

        suspend fun lookupCard(code: String): CardRecord? =
            allProjectCards?.get(code) ?: cards.findByProjectAndCode(lockedProject.id, code)

        if (card.kind == CardKind.MAINTENANCE && maintPayload != null) {
            findEditedTargetConflictInTx(
                projectId = lockedProject.id,
                editedTargetCodes = maintPayload.editedTargetCodes,
                lookupCard = ::lookupCard,
                voidedMsg = { tc -> "目标卡片 $tc 在${stageLabel}期间被删除或作废，请重新检查并提交 finish" },
                activeMsg = { tc -> "目标卡片 $tc 当前正在活跃会话中，无法写入修复后的 targetCode" },
            )?.let { return AcceptanceDriftCheck(maintPayload = maintPayload, abortReason = it) }
        }

        val editedTargetBaseChanged = if (card.kind == CardKind.MAINTENANCE && maintPayload != null) {
            maintPayload.targetBaseShas.any { (tc, expectedBaseSha) ->
                lookupCard(tc)?.targetCode?.let { FileUtils.sha256Hex(it.toByteArray(Charsets.UTF_8)) } != expectedBaseSha
            }
        } else false

        return AcceptanceDriftCheck(
            maintPayload = maintPayload,
            targetCodeChanged = targetCodeChanged,
            editedTargetBaseChanged = editedTargetBaseChanged,
            needsRefresh = lockedProject.headLeanRevisionSeq > targetRevSeq || targetCodeChanged || editedTargetBaseChanged,
        )
    }

    private suspend fun finishJobInTx(
        jobId: JobId,
        attempt: Int,
        state: JobState,
        exitCode: Int? = null,
        reason: String? = null,
        publishedRevisionSeq: Long? = null,
        buildSeedUsed: Boolean = false,
        result: WorkerFrame.WorkerJobResult? = null,
    ): Boolean = jobs.markFinished(
        id = jobId,
        state = state,
        exitCode = exitCode ?: result?.exitCode,
        failureReason = reason,
        publishedRevisionSeq = publishedRevisionSeq,
        buildSeedUsed = result?.buildSeedUsed ?: buildSeedUsed,
        durationMs = result?.durationMs,
        prepareMs = result?.prepareMs,
        buildMs = result?.buildMs,
        auditMs = result?.auditMs,
        logEndOffset = jobLogStore.currentSize(jobId),
        attemptSteps = progressTracker.getLiveSteps(jobId.value, result?.attempt ?: attempt),
    )

    private fun decodeAutoDominoPayloadOrNull(raw: String?): AutoDominoPayload? =
        raw?.takeIf { "\"splitId\"" in it }?.let { runCatching { dataJson.decodeFromString<AutoDominoPayload>(it) }.getOrNull() }

    /** Triggers standard `ACCEPTANCE` jobs for ready proof-carrying splits in [lockedProject] (caller holds project lock). */
    suspend fun tryTriggerPendingDominoesInTx(
        lockedProject: ProjectRecord,
        fallbackUserId: UserId? = null,
        dominoOut: MutableList<JobId>,
    ) {
        if (lockedProject.status != ProjectStatus.ACTIVE) return
        val pendingSplits = cardSplits.listPendingDominoByProject(lockedProject.id)
        if (pendingSplits.isEmpty()) return

        val allCards = cards.listByProject(lockedProject.id)
        val byId = allCards.associateByTo(linkedMapOf()) { it.id }
        val byCode = allCards.associateByTo(linkedMapOf()) { it.code }
        val activeSessions = sessions.listActiveByProject(lockedProject.id)
        val headFiles = sourceStore.currentManifest(lockedProject.id)

        for (split in pendingSplits) {
            val reductionFiles = split.reductionFiles?.takeIf { it.isNotEmpty() } ?: continue
            val parent = byId[split.parentCardId] ?: continue
            val splitChildren = allCards.filter { it.createdBySplitId == split.id }
            if (parent.status.isTerminalComplete() || parent.status.isVoided() ||
                splitChildren.isEmpty() || splitChildren.any { it.status.isVoided() }
            ) {
                cardSplits.markDominoAttempted(split.id)
                continue
            }
            if (!splitChildren.all { it.status.isTerminalComplete() } ||
                !parent.dependsOn.all { byCode[it]?.status?.isDependencySatisfied() == true } ||
                !CardGraphValidator.checkClaimable(lockedProject, parent, byCode, byId, activeSessions).claimable
            ) continue
            val splitSessionId = split.sessionId
                ?: run { cardSplits.markDominoAttempted(split.id); continue }
            val ownerUserId = sessions.findById(splitSessionId)?.userId ?: fallbackUserId
                ?: run { cardSplits.markDominoAttempted(split.id); continue }
            val cand = when (val res = buildAcceptanceCandidate(lockedProject, parent, headFiles, reductionFiles)) {
                is CandidateBuildResult.Ok -> res
                is CandidateBuildResult.Err -> {
                    cardSplits.markDominoAttempted(split.id)
                    cardFeedbacks.create(
                        parent.id, null, FeedbackKind.HUMAN_NOTE, "AUTO_DOMINO_SKIPPED",
                        "自动多米诺验收未能启动：${res.reason}。拆卡归约证明草稿仍已保留（见 CardDetail.splitReductionDraft），请人工领取卡片完成验收。",
                    )
                    projects.bumpStateVersion(lockedProject.id)
                    continue
                }
            }
            if (!cardSplits.markDominoAttempted(split.id)) continue
            cards.updateStatus(parent.id, CardStatus.ACTIVE)
            val dominoJobId = JobId.random()
            jobs.create(
                id = dominoJobId, projectId = lockedProject.id, sessionId = splitSessionId, userId = ownerUserId,
                kind = JobKind.ACCEPTANCE, targetPaths = parent.targetPath?.let(::listOf) ?: emptyList(),
                targetMainlineRevisionSeq = lockedProject.headRevisionSeq, manifestFiles = cand.candidateFiles,
                payloadJson = dataJson.encodeToString(AutoDominoPayload(split.id)),
                reviewText = "Auto-domino acceptance from proof-carrying split ${split.id.value}",
            )
            parent.copy(status = CardStatus.ACTIVE).also { byId[parent.id] = it; byCode[parent.code] = it }
            projects.bumpStateVersion(lockedProject.id)
            dominoOut.add(dominoJobId)
            logger.info("Auto-domino triggered for parent ${parent.code} (split=${split.id.value}, session=${splitSessionId.value}, job=${dominoJobId.value})")
        }
    }

    /** Post-commit finalizer for auto-domino jobs appended by [tryTriggerPendingDominoesInTx]. */
    fun finalizeDominoJobs(projectId: ProjectId, dominoJobIds: List<JobId>) {
        if (dominoJobIds.isEmpty()) return
        dominoJobIds.forEach { jobLogStore.ensureLogFile(it) }
        snapshotService.notifyChanged(projectId)
        snapshotService.notifyJobsChanged()
        onDominoEnqueued()
    }

    private suspend fun onJobStoppedInTx(
        lockedProject: ProjectRecord?,
        job: JobRecord,
        reason: String? = null,
        lockedSession: SessionRecord? = null,
        dominoOut: MutableList<JobId>? = null,
    ): Pair<SessionState?, Boolean> {
        if (job.kind == JobKind.REBUILD) return null to true
        val sess = lockedSession ?: job.sessionId?.let { sessions.lockForUpdate(it) }
        if (job.kind == JobKind.ACCEPTANCE && decodeAutoDominoPayloadOrNull(job.payloadJson) != null) {
            val cardId = sess?.cardId ?: job.cardId ?: return sess?.state to false
            val failText = reason?.takeIf { it.isNotBlank() } ?: "未知原因"
            val card = cards.findById(cardId)
            val changed = if (card != null && card.status == CardStatus.ACTIVE) {
                cards.updateStatus(card.id, CardStatus.READY)
                cardFeedbacks.create(
                    card.id, null, FeedbackKind.HUMAN_NOTE, "AUTO_DOMINO_FAILED",
                    "自动多米诺验收未能通过（$failText），已释放卡片锁并退回 READY；拆卡归约证明草稿仍已保留（见 CardDetail.splitReductionDraft），请人工领取卡片继续修复。",
                )
                projects.bumpStateVersion(job.projectId)
                true
            } else false
            if (changed && lockedProject != null && dominoOut != null) {
                tryTriggerPendingDominoesInTx(lockedProject, fallbackUserId = sess?.userId ?: job.userId, dominoOut = dominoOut)
            }
            return sess?.state to changed
        }
        if (sess != null && sess.state.isActive()) {
            sessions.touchActivity(sess.id, Clock.System.now() + sessionConfig.inactivityTimeoutSeconds.seconds)
        }
        return sess?.state to false
    }

    private suspend fun abortAcceptanceInTx(
        lockedProject: ProjectRecord?,
        job: JobRecord,
        state: JobState,
        reason: String?,
        result: WorkerFrame.WorkerJobResult? = null,
        exitCodeOverride: Int? = result?.exitCode,
        dominoOut: MutableList<JobId>? = null,
    ): Boolean {
        if (!finishJobInTx(job.id, job.attempt, state, exitCodeOverride, reason, result = result)) return false
        return onJobStoppedInTx(lockedProject, job, reason, dominoOut = dominoOut).second
    }

    private suspend fun finishJobSimple(
        job: JobSummary,
        nodeId: WorkerNodeId,
        state: JobState,
        exitCode: Int?,
        reason: String?,
        result: WorkerFrame.WorkerJobResult,
    ) {
        buildArtifactStore.discardStagedArtifacts(job.id)
        val dominoJobIds = mutableListOf<JobId>()
        val (handled, projectChanged) = SqlDatabase.tx {
            dominoJobIds.clear()
            val lockedProject = projects.lockForUpdate(job.projectId)
            val freshJob = jobs.lockForUpdate(job.id) ?: return@tx (false to false)
            if (!isJobResultFresh(freshJob, nodeId, result.attempt)) return@tx (false to false)
            if (!finishJobInTx(freshJob.id, freshJob.attempt, state, exitCode, reason, result = result)) return@tx (false to false)
            true to onJobStoppedInTx(lockedProject, freshJob, reason, dominoOut = dominoJobIds).second
        }
        if (handled) {
            progressTracker.clear(job.id.value)
            if (projectChanged) snapshotService.notifyChanged(job.projectId)
            snapshotService.notifyJobsChanged()
            finalizeDominoJobs(job.projectId, dominoJobIds)
        }
    }

    /** Common pre-checks for trusted-worker ACCEPTANCE / REBUILD results; returns true if already finalized. */
    private suspend fun handleTrustedResultPrecheck(
        job: JobSummary,
        node: WorkerNodeRecord,
        result: WorkerFrame.WorkerJobResult,
        stateUpper: String,
        unauthorizedMsg: String,
        defaultFailPrefix: String,
    ): Boolean {
        if (!node.allowsJobKind(job.kind)) {
            finishJobSimple(job, node.id, JobState.FAILED, result.exitCode, unauthorizedMsg, result)
            return true
        }
        if (stateUpper == "CANCELLED") {
            finishJobSimple(job, node.id, JobState.CANCELLED, result.exitCode, result.reason, result)
            return true
        }
        if (stateUpper != "PASSED" || result.exitCode != 0 || result.auditedDeclarations <= 0) {
            val reason = result.reason ?: if (result.exitCode == 0 && result.auditedDeclarations <= 0) {
                "显式公理审计未通过或未检测到有效项目声明"
            } else {
                "$defaultFailPrefix (exitCode=${result.exitCode})"
            }
            finishJobSimple(job, node.id, JobState.FAILED, result.exitCode, reason, result)
            return true
        }
        return false
    }

    private suspend fun finalizeArtifactPromotion(
        jobId: JobId,
        projectId: ProjectId,
        attempt: Int,
        promotedLeanRevSeq: Long?,
        label: String,
    ) {
        if (promotedLeanRevSeq != null) {
            runCatching {
                buildArtifactStore.promoteStagedArtifacts(jobId, attempt, promotedLeanRevSeq)
                projectDependencyService.pinSnapshotArtifactsForRevisionIfExists(projectId, promotedLeanRevSeq)
            }.onFailure { err ->
                logger.warning("Failed promoting verified build artifacts for $label job ${jobId.value}: ${err.message}")
            }
        } else {
            buildArtifactStore.discardStagedArtifacts(jobId)
        }
    }

    private fun parseMaintenancePayload(raw: String?): PendingMaintenancePayload? =
        raw?.takeIf { it.isNotBlank() }?.let { runCatching { dataJson.decodeFromString<PendingMaintenancePayload>(it) }.getOrNull() }

    private fun buildLeanCandidateFiles(
        moduleRoot: String,
        mainlineFiles: Map<String, FileEntry>,
        overlayChanges: Map<String, FileEntry?>,
        card: CardRecord,
    ): Map<String, FileEntry> {
        val leanFiles = SourceStore.filterLeanBuildFiles(mainlineFiles).toMutableMap()
        for ((path, entry) in overlayChanges) {
            if (!SourceStore.isLeanBuildPath(path)) continue
            if (entry == null) leanFiles.remove(path) else leanFiles[path] = entry
        }
        val targetPath = card.targetPath
        if (!targetPath.isNullOrBlank() && card.targetCode != null) {
            leanFiles[targetPath] = sourceStore.putObjectBytes(card.targetCode.toByteArray(Charsets.UTF_8))
        }
        LeanImportsGenerator.regenerateImports(moduleRoot, leanFiles, jobConfig.allowedAxioms, sourceStore)
        return leanFiles.toSortedMap()
    }

    suspend fun submitCheck(session: SessionRecord, req: CheckRequest): CheckResponse {
        if (!session.state.isActive()) {
            finishCall(HttpStatus.InvalidSessionState.subStatus("当前会话状态 (${session.state}) 不允许发起诊断"))
        }
        val rawKind = req.kind?.trim()?.uppercase() ?: if (req.path != null) "LEAN" else "CHECK"
        val project = projects.findById(session.projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        val card = cards.findById(session.cardId) ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))

        if (rawKind == "SOURCE") {
            val fullFiles = workspaceManager.effectiveSessionFiles(session, card, includeScratch = false, persistTargetBlob = false)
            val targetInline = card.targetPath?.let { tp -> card.targetCode?.let { mapOf(tp to it) } } ?: emptyMap()
            val scan = SourceChecks.scanManifest(
                files = SourceStore.filterLeanBuildFiles(fullFiles),
                readBytes = sourceStore::readObjectBytes,
                forbiddenTokens = jobConfig.forbiddenTokens,
                inlineTexts = targetInline,
            )
            val text = if (scan.passed) "Source checks passed (${scan.checkedFiles} Lean files).\n"
            else scan.violations.joinToString("\n", postfix = "\n") { "${it.path}:${it.line}: forbidden '${it.token}': ${it.excerpt}" }
            return CheckResponse(
                jobId = null, projectId = project.id, sessionId = session.id, kind = "SOURCE",
                targetPath = null, state = if (scan.passed) JobState.PASSED else JobState.FAILED,
                logExcerpt = text, createdAt = Clock.System.now(),
            )
        }

        val kind = when (rawKind) {
            "LEAN" -> JobKind.LEAN
            "CHECK" -> JobKind.CHECK
            else -> finishCall(HttpStatus.BadRequest.subStatus("诊断 kind 仅支持 SOURCE / LEAN / CHECK: $rawKind"))
        }
        val targetPath = req.path?.let { FileUtils.normalizeRelativePath(it) }
        if (kind == JobKind.LEAN && (targetPath == null || !targetPath.endsWith(".lean"))) {
            finishCall(HttpStatus.BadRequest.subStatus("kind=LEAN 时必须指定 .lean 文件相对路径"))
        }
        val targetScratchPath = targetPath?.takeIf { kind == JobKind.LEAN && it.startsWith(fileConfig.scratchPrefix) }
        val generatedPaths = LeanImportsGenerator.generatedPaths(project.moduleRoot)

        val jobId = JobId.random()
        val rec = SqlDatabase.tx {
            val lockedProject = projects.lockForUpdate(project.id) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val freshSess = sessions.lockForUpdate(session.id) ?: finishCall(HttpStatus.NotFound.subStatus("会话不存在"))
            if (!freshSess.state.isActive()) {
                finishCall(HttpStatus.InvalidSessionState.subStatus("当前会话状态 (${freshSess.state}) 不允许发起诊断"))
            }
            if (!sessionConfig.allowConcurrentJobsPerSession && jobs.hasActiveBySession(freshSess.id)) {
                finishCall(HttpStatus.JobInFlight.subStatus("当前会话已有进行中的作业"))
            }
            val freshCard = cards.findById(freshSess.cardId) ?: card
            val headFiles = sourceStore.currentManifest(lockedProject.id)
            val overlay = workspaceManager.sessionOverlayChanges(freshSess, generatedPaths, headFiles, freshCard)
            val stubs = validateMaintenanceStubsResult(lockedProject.moduleRoot, freshCard, req.stubFiles, headFiles, overlay.keys)
                .getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "临时 stubFiles 校验失败")) }
            val (leanFiles, payloadJson) = if (kind == JobKind.CHECK && freshCard.kind == CardKind.MAINTENANCE) {
                val part = partitionMaintenanceTargetsResult(lockedProject.id, headFiles, overlay, freshCard)
                    .getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "维护卡目标校验失败")) }
                val built = buildLeanCandidateFiles(lockedProject.moduleRoot, headFiles, part.mainlineOverlay, freshCard)
                val payload = if (part.stagedTargets.isNotEmpty() || stubs.isNotEmpty() || part.editedTargetCodes.isNotEmpty()) {
                    dataJson.encodeToString(PendingMaintenancePayload(part.stagedTargets, stubs, part.editedTargetCodes, part.targetBaseShas))
                } else null
                built to payload
            } else {
                val fullFiles = workspaceManager.effectiveSessionFiles(freshSess, freshCard, includeScratch = targetScratchPath != null, persistTargetBlob = true)
                val built = SourceStore.filterLeanBuildFiles(fullFiles).toMutableMap().apply {
                    if (targetScratchPath != null) fullFiles[targetScratchPath]?.let { put(targetScratchPath, it) }
                }
                if (kind == JobKind.LEAN && targetPath !in built) {
                    finishCall(HttpStatus.NotFound.subStatus("目标文件不存在于工作区: $targetPath"))
                }
                if (kind == JobKind.CHECK) {
                    LeanImportsGenerator.regenerateImports(lockedProject.moduleRoot, built, jobConfig.allowedAxioms, sourceStore)
                }
                val payload = if (stubs.isNotEmpty()) dataJson.encodeToString(PendingMaintenancePayload(stagedStubs = stubs)) else null
                built to payload
            }
            jobs.create(
                id = jobId, projectId = lockedProject.id, sessionId = freshSess.id, userId = freshSess.userId,
                kind = kind, targetPaths = targetPath?.let(::listOf) ?: emptyList(),
                manifestFiles = leanFiles, payloadJson = payloadJson,
            )
        }
        jobLogStore.ensureLogFile(jobId)
        snapshotService.notifyJobsChanged()

        val warning = if (!workerRegistry.hasOnlineReadyWorker(project.runtimeEnvHash, kind)) {
            "当前无匹配环境 (${project.leanToolchain}) 的在线 Worker，诊断任务已进入排队等待。"
        } else null
        return CheckResponse(rec.id, project.id, session.id, kind.name, targetPath, rec.state, warning, createdAt = rec.createdAt)
    }

    suspend fun submitAcceptance(session: SessionRecord, req: FinishRequest): FinishResponse {
        if (req.review.isBlank()) {
            finishCall(HttpStatus.BadRequest.subStatus("正式验收必须提供非空的数学与范围审查说明 review"))
        }
        val jobId = JobId.random()
        val (project, prepared, changedFiles) = SqlDatabase.tx {
            val project = projects.lockForUpdate(session.projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            if (project.status == ProjectStatus.ARCHIVED) {
                finishCall(HttpStatus.CardUnavailable.subStatus("项目已归档，禁止发起正式验收"))
            }
            val freshSess = sessions.lockForUpdate(session.id) ?: finishCall(HttpStatus.NotFound.subStatus("会话不存在"))
            if (!freshSess.state.isActive()) {
                finishCall(HttpStatus.InvalidSessionState.subStatus("当前会话状态 (${freshSess.state}) 不允许发起验收"))
            }
            if (jobs.hasActiveBySession(freshSess.id)) {
                finishCall(HttpStatus.JobInFlight.subStatus("当前会话已有进行中的作业"))
            }
            val card = cards.findById(freshSess.cardId) ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))
            if (card.kind == CardKind.GENESIS) {
                finishCall(HttpStatus.BadRequest.subStatus("GENESIS 卡片必须通过 /submit_terminal 提交终极 Card，或通过 /split 拆出 MILESTONE/SPEC 阶段切片，不能直接 finish"))
            }
            val projectCards = cards.listByProject(project.id).associateBy { it.code }
            val missingDeps = card.dependsOn.filter { projectCards[it]?.status?.isDependencySatisfied() != true }
            if (missingDeps.isNotEmpty()) {
                finishCall(HttpStatus.DependencyOrPathConflict.subStatus("依赖任务尚未完成: ${missingDeps.joinToString(", ")}"))
            }
            val headFiles = sourceStore.currentManifest(project.id)
            val overlay = workspaceManager.sessionOverlayChanges(freshSess, LeanImportsGenerator.generatedPaths(project.moduleRoot), headFiles, card)
            val cand = when (val res = buildAcceptanceCandidate(project, card, headFiles, overlay, rawStubs = req.stubFiles)) {
                is CandidateBuildResult.Ok -> res
                is CandidateBuildResult.Err -> {
                    val errStatus = res.status.subStatus(res.reason)
                    if (res.data != null) finishCall(errStatus, res.data) else finishCall(errStatus)
                }
            }
            if (card.kind == CardKind.MAINTENANCE && cand.payload != null) {
                findEditedTargetConflictInTx(
                    projectId = project.id,
                    editedTargetCodes = cand.payload.editedTargetCodes,
                    lookupCard = { projectCards[it] },
                    voidedMsg = { tc -> "待修复目标卡片 '$tc' 不存在或已作废" },
                    activeMsg = { tc -> "目标卡片 $tc 当前正处于活跃会话中，无法提交目标修复验收" },
                )?.let { finishCall(HttpStatus.DependencyOrPathConflict.subStatus(it)) }
            }
            val rec = jobs.create(
                id = jobId, projectId = project.id, sessionId = freshSess.id, userId = freshSess.userId,
                kind = JobKind.ACCEPTANCE, targetPaths = card.targetPath?.let(::listOf) ?: emptyList(),
                targetMainlineRevisionSeq = project.headRevisionSeq, manifestFiles = cand.candidateFiles,
                payloadJson = cand.payload?.let { dataJson.encodeToString(it) }, reviewText = req.review,
            )
            Triple(project, rec, cand.changed)
        }

        jobLogStore.ensureLogFile(jobId)
        snapshotService.notifyJobsChanged()
        val warning = if (!workerRegistry.hasOnlineReadyWorker(project.runtimeEnvHash, JobKind.ACCEPTANCE)) {
            "当前无匹配环境 (${project.leanToolchain}) 且授权验收的在线 Worker，验收作业已排队等待。"
        } else null
        return FinishResponse(
            prepared.id, project.id, session.id, prepared.state,
            prepared.targetMainlineRevisionSeq ?: project.headRevisionSeq, changedFiles, warning, prepared.createdAt,
        )
    }

    /**
     * Atomically enforces per-project serial acceptance and refreshes a queued `ACCEPTANCE`
     * candidate onto the latest mainline before dispatch (without incrementing `rebaseAttempt`).
     */
    suspend fun prepareAndClaimAcceptanceForDispatch(
        jobId: JobId,
        workerNodeId: WorkerNodeId,
        workerNodeName: String? = null,
    ): AcceptanceDispatchClaim {
        val preSummary = jobs.findSummaryById(jobId) ?: return AcceptanceDispatchClaim.Skipped
        if (preSummary.state != JobState.QUEUED || preSummary.kind != JobKind.ACCEPTANCE) return AcceptanceDispatchClaim.Skipped
        val dominoJobIds = mutableListOf<JobId>()
        val outcome = SqlDatabase.tx {
            dominoJobIds.clear()
            val lockedProject = projects.lockForUpdate(preSummary.projectId) ?: return@tx AcceptanceDispatchClaim.Skipped
            val freshJob = jobs.lockForUpdate(jobId) ?: return@tx AcceptanceDispatchClaim.Skipped
            if (freshJob.state != JobState.QUEUED || freshJob.kind != JobKind.ACCEPTANCE) return@tx AcceptanceDispatchClaim.Skipped
            if (jobs.hasInFlightAcceptanceForProject(lockedProject.id, excludeJobId = freshJob.id)) return@tx AcceptanceDispatchClaim.Deferred
            suspend fun abort(state: JobState, reason: String) =
                AcceptanceDispatchClaim.Aborted(lockedProject.id, abortAcceptanceInTx(lockedProject, freshJob, state, reason, dominoOut = dominoJobIds))

            val (target, cancelErr) = resolveAcceptanceTargetInTx(lockedProject, freshJob)
            if (target == null) return@tx abort(JobState.CANCELLED, cancelErr!!)
            val (freshSession, card, domino) = target
            val allProjectCards = cards.listByProject(lockedProject.id).associateBy { it.code }
            val missingDeps = card.dependsOn.filter { allProjectCards[it]?.status?.isDependencySatisfied() != true }
            if (missingDeps.isNotEmpty()) return@tx abort(JobState.FAILED, "依赖任务尚未完成: ${missingDeps.joinToString(", ")}")
            val drift = inspectAcceptanceDriftInTx(lockedProject, freshJob, card, allProjectCards, stageLabel = "排队")
            if (drift.abortReason != null) return@tx abort(JobState.FAILED, drift.abortReason)

            val targetRevSeq = freshJob.targetMainlineRevisionSeq ?: 0L
            var nextManifest = freshJob.manifestFiles
            var nextPayloadJson = freshJob.payloadJson
            var nextTargetSeq = freshJob.targetMainlineRevisionSeq
            var refreshedFromSeq: Long? = null
            if (drift.needsRefresh) {
                val headFiles = sourceStore.currentManifest(lockedProject.id)
                when (val rebuilt = rebuildAcceptanceCandidateInTx(lockedProject, freshSession, card, headFiles, drift.maintPayload, domino)) {
                    is CandidateBuildResult.Err -> return@tx abort(JobState.FAILED, rebuilt.reason)
                    is CandidateBuildResult.Ok -> {
                        nextManifest = rebuilt.candidateFiles
                        nextPayloadJson = rebuilt.payload?.let { dataJson.encodeToString(it) }
                        nextTargetSeq = lockedProject.headRevisionSeq
                        refreshedFromSeq = targetRevSeq
                    }
                }
            }
            val updatePayload = drift.needsRefresh && card.kind == CardKind.MAINTENANCE
            val claimed = jobs.markDispatching(
                id = freshJob.id, workerNodeId = workerNodeId, workerNodeName = workerNodeName,
                newTargetMainlineSeq = if (drift.needsRefresh) nextTargetSeq else null,
                newManifestFiles = if (drift.needsRefresh) nextManifest else null,
                newPayloadJson = nextPayloadJson, updatePayload = updatePayload,
            )
            if (!claimed) return@tx AcceptanceDispatchClaim.Skipped
            AcceptanceDispatchClaim.Claimed(
                freshJob.copy(
                    state = JobState.DISPATCHING, workerNodeId = workerNodeId,
                    targetMainlineRevisionSeq = nextTargetSeq, manifestFiles = nextManifest,
                    payloadJson = if (updatePayload) nextPayloadJson else freshJob.payloadJson,
                ),
                refreshedFromSeq,
            )
        }

        when (outcome) {
            is AcceptanceDispatchClaim.Claimed -> outcome.refreshedFromSeq?.let { fromSeq ->
                val msg = "[Voirilean] Refreshed queued acceptance candidate onto latest mainline #${outcome.job.targetMainlineRevisionSeq} before dispatch (was #$fromSeq).\n"
                runCatching { jobLogStore.appendLog(outcome.job.id, msg) }
                logger.info("Pre-dispatch refreshed acceptance job ${outcome.job.id.value} onto mainline #${outcome.job.targetMainlineRevisionSeq} (was #$fromSeq, rebaseAttempt=${outcome.job.rebaseAttempt})")
            }
            is AcceptanceDispatchClaim.Aborted -> {
                if (outcome.projectChanged) snapshotService.notifyChanged(outcome.projectId)
                snapshotService.notifyJobsChanged()
                finalizeDominoJobs(outcome.projectId, dominoJobIds)
            }
            else -> Unit
        }
        return outcome
    }

    private fun isJobResultFresh(state: JobState, jobAttempt: Int, workerNodeId: WorkerNodeId?, nodeId: WorkerNodeId, attempt: Int): Boolean =
        !state.isTerminal() && jobAttempt == attempt && (workerNodeId == null || workerNodeId == nodeId)

    private fun isJobResultFresh(freshJob: JobRecord, nodeId: WorkerNodeId, attempt: Int): Boolean =
        isJobResultFresh(freshJob.state, freshJob.attempt, freshJob.workerNodeId, nodeId, attempt)

    suspend fun handleWorkerResult(job: JobSummary, node: WorkerNodeRecord, result: WorkerFrame.WorkerJobResult) {
        if (!isJobResultFresh(job.state, job.attempt, job.workerNodeId, node.id, result.attempt)) {
            logger.warning("Ignoring stale/unauthorized job result for ${job.id.value} from ${node.nodeName} (state=${job.state}, attempt=${result.attempt}/${job.attempt})")
            return
        }
        val stateUpper = result.state.uppercase()

        if (stateUpper == "RESOURCE_FAILED" && result.retryable && (job.attempt - job.rebaseAttempt) <= jobConfig.maxDiagnosticRetries) {
            val requeued = SqlDatabase.tx {
                projects.lockForUpdate(job.projectId)
                val freshJob = jobs.lockForUpdate(job.id) ?: return@tx false
                if (!isJobResultFresh(freshJob, node.id, result.attempt)) return@tx false
                if ((freshJob.attempt - freshJob.rebaseAttempt) > jobConfig.maxDiagnosticRetries) return@tx false
                jobs.requeue(
                    id = job.id, reason = result.reason,
                    logEndOffset = jobLogStore.currentSize(job.id),
                    attemptSteps = progressTracker.getLiveSteps(job.id.value, result.attempt),
                )
            }
            if (requeued) {
                progressTracker.clear(job.id.value)
                snapshotService.notifyJobsChanged()
            }
            return
        }

        if (job.kind == JobKind.ACCEPTANCE) { handleAcceptanceResult(job, node, result, stateUpper); return }
        if (job.kind == JobKind.REBUILD) { handleRebuildResult(job, node, result, stateUpper); return }

        // Non-acceptance jobs: LEAN / CHECK / SPLIT_TYPECHECK / TERMINAL_TYPECHECK
        val finalState = when (stateUpper) {
            "PASSED" -> if (result.exitCode == 0 && (job.kind != JobKind.CHECK || result.auditedDeclarations > 0)) JobState.PASSED else JobState.FAILED
            "CANCELLED" -> JobState.CANCELLED
            "RESOURCE_FAILED" -> JobState.RESOURCE_FAILED
            else -> JobState.FAILED
        }
        val dominoJobIds = mutableListOf<JobId>()
        val cancelEffects = mutableListOf<CancelJobEffect>()
        val (applied, notifyProject) = SqlDatabase.tx {
            dominoJobIds.clear()
            cancelEffects.clear()
            val lockedProject = projects.lockForUpdate(job.projectId) ?: return@tx (false to null)
            val freshJob = jobs.lockForUpdate(job.id) ?: return@tx (false to null)
            if (!isJobResultFresh(freshJob, node.id, result.attempt)) return@tx (false to null)

            var appliedState = finalState
            var appliedReason = result.reason ?: if (finalState == JobState.FAILED && freshJob.kind == JobKind.CHECK && result.auditedDeclarations <= 0) {
                "显式公理审计未通过或未检测到有效项目声明"
            } else null
            var changedProject: ProjectId? = null
            if (freshJob.kind.isTypecheck()) {
                if (!node.allowsJobKind(freshJob.kind)) {
                    appliedState = JobState.FAILED
                    appliedReason = "节点 ${node.nodeName} 未获得受信任预检授权，禁止执行 ${freshJob.kind}"
                } else {
                    val applyErr = cardSplitService.applyTypecheckResultInTx(
                        lockedProject = lockedProject,
                        job = freshJob,
                        passed = finalState == JobState.PASSED,
                        workerRuntimeEnvHash = result.runtimeEnvHash,
                        cancelEffects = cancelEffects,
                    )
                    if (applyErr != null) { appliedState = JobState.FAILED; appliedReason = applyErr }
                    if (appliedState == JobState.PASSED) changedProject = freshJob.projectId
                }
            }
            if (!finishJobInTx(job.id, result.attempt, appliedState, reason = appliedReason, result = result)) {
                return@tx (false to null)
            }
            onJobStoppedInTx(lockedProject, freshJob, appliedReason)
            if (changedProject != null) tryTriggerPendingDominoesInTx(lockedProject, freshJob.userId, dominoJobIds)
            true to changedProject
        }
        if (!applied) return
        progressTracker.clear(job.id.value)
        if (cancelEffects.isNotEmpty()) cardSplitService.dispatchCancelEffects(cancelEffects)
        if (notifyProject != null) {
            snapshotService.notifyChanged(notifyProject)
            if (job.kind != JobKind.REFUTATION_CHECK) {
                val code = job.cardId?.cardCode() ?: "specs"
                gitMirrorService.syncAfterMainlineChange(
                    projectId = notifyProject,
                    subject = "feat($code): publish specs from ${job.kind.name.lowercase()}",
                    actorUserId = job.userId,
                )
            }
        }
        snapshotService.notifyJobsChanged()
        finalizeDominoJobs(job.projectId, dominoJobIds)
    }

    private suspend fun handleAcceptanceResult(
        job: JobSummary,
        node: WorkerNodeRecord,
        result: WorkerFrame.WorkerJobResult,
        stateUpper: String,
    ) {
        if (handleTrustedResultPrecheck(
                job, node, result, stateUpper,
                unauthorizedMsg = "节点 ${node.nodeName} 未获得管理员验收授权",
                defaultFailPrefix = "正式验收构建失败",
            )
        ) return

        val dominoJobIds = mutableListOf<JobId>()
        val (handled, notifyProject, promotedLeanRevSeq) = SqlDatabase.tx {
            dominoJobIds.clear()
            val lockedProject = projects.lockForUpdate(job.projectId) ?: return@tx Triple(false, null, null)
            val freshJob = jobs.lockForUpdate(job.id) ?: return@tx Triple(false, null, null)
            if (!isJobResultFresh(freshJob, node.id, result.attempt)) return@tx Triple(false, null, null)
            suspend fun abort(state: JobState, reason: String) = Triple(
                true,
                if (abortAcceptanceInTx(lockedProject, freshJob, state, reason, result = result, dominoOut = dominoJobIds)) lockedProject.id else null,
                null,
            )
            if (result.runtimeEnvHash != lockedProject.runtimeEnvHash) {
                return@tx abort(JobState.FAILED, "节点工具链环境与项目 ${lockedProject.id.value} 不一致")
            }
            val (target, cancelErr) = resolveAcceptanceTargetInTx(lockedProject, freshJob)
            if (target == null) return@tx abort(JobState.CANCELLED, cancelErr!!)
            val (freshSession, card, domino) = target
            val headFiles = sourceStore.currentManifest(freshJob.projectId)
            val drift = inspectAcceptanceDriftInTx(lockedProject, freshJob, card, allProjectCards = null, stageLabel = "验收")
            if (drift.abortReason != null) {
                return@tx abort(JobState.FAILED, drift.abortReason)
            }

            if (drift.needsRefresh) {
                if (freshJob.rebaseAttempt >= jobConfig.maxRebaseAttempts) {
                    val rebaseReason = if (drift.targetCodeChanged || drift.editedTargetBaseChanged) {
                        "验收期间卡片 targetCode 发生变更且超过最大自动重验次数，请重新提交 finish"
                    } else {
                        "验收期间主线 Lean 代码多次推进，超过最大自动重验次数，请重新提交 finish"
                    }
                    return@tx abort(JobState.FAILED, rebaseReason)
                }
                when (val rebuilt = rebuildAcceptanceCandidateInTx(lockedProject, freshSession, card, headFiles, drift.maintPayload, domino)) {
                    is CandidateBuildResult.Err -> {
                        return@tx abort(JobState.FAILED, rebuilt.reason)
                    }
                    is CandidateBuildResult.Ok -> {
                        jobs.requeue(
                            id = freshJob.id, newTargetMainlineSeq = lockedProject.headRevisionSeq,
                            newManifestFiles = rebuilt.candidateFiles,
                            newPayloadJson = rebuilt.payload?.let { dataJson.encodeToString(it) },
                            updatePayload = card.kind == CardKind.MAINTENANCE,
                            logEndOffset = jobLogStore.currentSize(freshJob.id),
                            attemptSteps = progressTracker.getLiveSteps(freshJob.id.value, result.attempt),
                        )
                        logger.info("Acceptance job ${freshJob.id.value} rebased onto Lean mainline #${lockedProject.headRevisionSeq} (targetChanged=${drift.targetCodeChanged}, editedTargetBaseChanged=${drift.editedTargetBaseChanged}, attempt ${freshJob.rebaseAttempt + 1})")
                        return@tx Triple(true, null, null)
                    }
                }
            }

            val currentTargetPath = card.targetPath
            val overlay = loadAcceptanceOverlayInTx(lockedProject, freshSession, card, headFiles, domino)
                ?: return@tx abort(JobState.FAILED, "拆卡归约证明已不存在，无法合并自动多米诺验收结果")
            val part = partitionMaintenanceTargetsResult(freshJob.projectId, headFiles, overlay, card).getOrElse { err ->
                return@tx abort(JobState.FAILED, err.message ?: "维护卡目标校验失败")
            }

            val publishedSeq = if (part.mainlineOverlay.isNotEmpty() || (!currentTargetPath.isNullOrBlank() && card.targetCode != null)) {
                sourceStore.publishNewRevision(
                    projectId = freshJob.projectId, expectedLeanRevisionSeq = lockedProject.headLeanRevisionSeq,
                    overlayChanges = part.mainlineOverlay, card = card, lockedProject = lockedProject,
                    currentFiles = headFiles, preWrittenTargetEntry = currentTargetPath?.let { freshJob.manifestFiles[it] },
                ).seq
            } else {
                projects.bumpStateVersion(freshJob.projectId)
                lockedProject.headRevisionSeq
            }
            val updatedProject = projects.findById(freshJob.projectId) ?: lockedProject
            val finalLeanRevSeq = updatedProject.headLeanRevisionSeq

            if (card.kind == CardKind.MAINTENANCE && part.editedTargetCodes.isNotEmpty()) {
                val allProjectCardsByCode = cards.listByProject(freshJob.projectId).associateBy { it.code }
                for (tc in part.editedTargetCodes) {
                    val tPath = "src/Targets/$tc.lean"
                    val entry = overlay[tPath] ?: continue
                    val tCard = cards.findByProjectAndCode(freshJob.projectId, tc) ?: continue
                    cards.updateTargetCode(tCard.id, sourceStore.readObjectBytes(entry.sha256).toString(Charsets.UTF_8))
                    val noteMsg = "目标文件 $tPath 已由维护卡 ${card.code} 修复更新" +
                        (freshJob.reviewText?.trim()?.take(240)?.takeIf { it.isNotEmpty() }?.let { "：$it" } ?: "")
                    cardFeedbacks.create(tCard.id, freshJob.userId, FeedbackKind.HUMAN_NOTE, "TARGET_REPAIRED", noteMsg)
                    if (!tCard.status.isVoided()) cardFeedbacks.markResolvedForCard(tCard.id)
                    if (tCard.status == CardStatus.NEEDS_HUMAN_REVIEW) {
                        cards.updateStatus(tCard.id, CardGraphValidator.initialStatusForDeps(tCard.dependsOn, allProjectCardsByCode))
                    }
                }
            }

            val now = Clock.System.now()
            val completionDurationMs = if (domino != null) {
                result.durationMs.coerceAtLeast(0L)
            } else {
                workspaceManager.deleteWorkspace(freshSession.id)
                sessions.updateState(freshSession.id, SessionState.COMPLETED)
                (now - freshSession.createdAt).inWholeMilliseconds.coerceAtLeast(0L)
            }
            cards.updateStatus(
                id = card.id, status = CardStatus.COMPLETED, reviewSummary = freshJob.reviewText,
                completedByUserId = freshJob.userId, completedAt = now, completionDurationMs = completionDurationMs,
            )
            cardFeedbacks.markResolvedForCard(card.id)
            cards.refreshBlockedToReady(freshJob.projectId)
            val finalProject = if (card.kind == CardKind.TERMINAL) {
                projects.updateProject(freshJob.projectId, status = ProjectStatus.COMPLETED)
                logger.info("TERMINAL card ${card.code} integrated; project ${freshJob.projectId} marked COMPLETED!")
                updatedProject.copy(status = ProjectStatus.COMPLETED)
            } else updatedProject

            finishJobInTx(freshJob.id, result.attempt, JobState.PASSED, exitCode = 0, publishedRevisionSeq = publishedSeq, result = result)
            tryTriggerPendingDominoesInTx(finalProject, freshJob.userId, dominoJobIds)
            logger.info("Integrated card ${card.code} (project=${freshJob.projectId}, session=${freshJob.sessionId}, rev=#$publishedSeq, decls=${result.auditedDeclarations})")
            Triple(true, freshJob.projectId, finalLeanRevSeq)
        }
        if (!handled) return
        progressTracker.clear(job.id.value)
        if (notifyProject != null) snapshotService.notifyChanged(notifyProject)
        finalizeArtifactPromotion(job.id, job.projectId, result.attempt, promotedLeanRevSeq, "ACCEPTANCE")
        if (notifyProject != null && promotedLeanRevSeq != null) {
            val c = job.cardId?.let { cards.findById(it) }
            val code = c?.code ?: job.cardId?.cardCode() ?: "card"
            val title = c?.title?.takeIf { it.isNotBlank() } ?: "complete card"
            gitMirrorService.syncAfterMainlineChange(notifyProject, "feat($code): $title", body = c?.reviewSummary, actorUserId = job.userId)
        }
        snapshotService.notifyJobsChanged()
        finalizeDominoJobs(job.projectId, dominoJobIds)
    }

    /**
     * Enqueues a read-only project-level `REBUILD` verification & central build-artifact cache pre-warm job.
     * Works on projects in ANY status (`ACTIVE`, `COMPLETED`, `ARCHIVED`) without mutating mainline or status.
     */
    suspend fun submitProjectRebuild(actor: AuthUser?, projectId: ProjectId, clean: Boolean = false): RebuildProjectResponse {
        val jobId = JobId.random()
        val (project, created) = SqlDatabase.tx {
            val lockedProject = projects.lockForUpdate(projectId)
                ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在: ${projectId.value}"))
            if (lockedProject.headRevisionSeq <= 0L) {
                finishCall(HttpStatus.BadRequest.subStatus("项目 '${lockedProject.id.value}' 尚未初始化源码，无法执行重编译"))
            }
            val activeRebuild = jobs.findRebuildStatusByProjectMap(lockedProject.id)[lockedProject.id]?.first
            if (activeRebuild != null) {
                finishCall(HttpStatus.Conflict.subStatus("项目 '${lockedProject.id.value}' 已有进行中的重编译校验作业 (${activeRebuild.id.value.take(8)}，状态 ${activeRebuild.state})"))
            }
            val leanFiles = SourceStore.filterLeanBuildFiles(sourceStore.currentManifest(lockedProject.id)).toMutableMap()
            if ("lakefile.toml" !in leanFiles || "lean-toolchain" !in leanFiles) {
                finishCall(HttpStatus.BadRequest.subStatus("项目 '${lockedProject.id.value}' 缺少 lakefile.toml 或 lean-toolchain"))
            }
            leanFiles["test/${LeanImportsGenerator.AXIOM_AUDIT_MODULE}"] = sourceStore.putObjectBytes(
                LeanImportsGenerator.generateAxiomAuditLean(lockedProject.moduleRoot, leanFiles, jobConfig.allowedAxioms).toByteArray(Charsets.UTF_8)
            )
            val rec = jobs.create(
                id = jobId, projectId = lockedProject.id, sessionId = null, userId = actor?.id,
                kind = JobKind.REBUILD, targetMainlineRevisionSeq = lockedProject.headLeanRevisionSeq,
                manifestFiles = leanFiles,
                payloadJson = if (clean) dataJson.encodeToString(PendingRebuildPayload(clean = true)) else null,
            )
            lockedProject to rec
        }

        jobLogStore.ensureLogFile(jobId)
        snapshotService.notifyChanged(project.id)
        snapshotService.notifyJobsChanged()
        val warning = if (!workerRegistry.hasOnlineReadyWorker(project.runtimeEnvHash, JobKind.REBUILD)) {
            "当前无匹配环境 (${project.leanToolchain}) 且授权验收的在线 Worker，重编译预热作业已进入队列等待。"
        } else null
        logger.info("Queued REBUILD job ${created.id.value} for project=${project.id.value} (leanRev=#${project.headLeanRevisionSeq}, clean=$clean, by=${actor?.username ?: "console"})")
        return RebuildProjectResponse(created.id, project.id, project.moduleRoot, project.headLeanRevisionSeq, clean, created.state, warning, created.createdAt)
    }

    private suspend fun handleRebuildResult(
        job: JobSummary,
        node: WorkerNodeRecord,
        result: WorkerFrame.WorkerJobResult,
        stateUpper: String,
    ) {
        if (handleTrustedResultPrecheck(
                job, node, result, stateUpper,
                unauthorizedMsg = "节点 ${node.nodeName} 未获得管理员验收授权，拒绝接收重编译缓存产物",
                defaultFailPrefix = "项目全量重编译校验失败",
            )
        ) return

        val (handled, promotedRevSeq) = SqlDatabase.tx {
            val lockedProject = projects.lockForUpdate(job.projectId) ?: return@tx (false to null)
            val freshJob = jobs.lockForUpdate(job.id) ?: return@tx (false to null)
            if (!isJobResultFresh(freshJob, node.id, result.attempt)) return@tx (false to null)
            if (result.runtimeEnvHash != lockedProject.runtimeEnvHash) {
                abortAcceptanceInTx(lockedProject, freshJob, JobState.FAILED, "节点工具链环境与项目 ${lockedProject.id.value} 不一致", result = result)
                return@tx (true to null)
            }
            val targetRevSeq = freshJob.targetMainlineRevisionSeq ?: lockedProject.headLeanRevisionSeq
            val shouldPromote = lockedProject.headLeanRevisionSeq == targetRevSeq
            if (!finishJobInTx(freshJob.id, result.attempt, JobState.PASSED, exitCode = 0, publishedRevisionSeq = targetRevSeq, result = result)) {
                return@tx (false to null)
            }
            logger.info("Completed REBUILD job ${freshJob.id.value} for project=${lockedProject.id.value} (targetLeanRev=#$targetRevSeq, headLeanRev=#${lockedProject.headLeanRevisionSeq}, promoteCache=$shouldPromote, decls=${result.auditedDeclarations})")
            true to (if (shouldPromote) targetRevSeq else null)
        }
        if (!handled) return
        progressTracker.clear(job.id.value)
        finalizeArtifactPromotion(job.id, job.projectId, result.attempt, promotedRevSeq, "REBUILD")
        snapshotService.notifyChanged(job.projectId)
        snapshotService.notifyJobsChanged()
    }

    /** Marks a single job `RESOURCE_FAILED` inside a transaction (used by worker disconnect/reconnect cleanup). */
    suspend fun terminateActiveJobInTx(
        lockedProject: ProjectRecord?,
        job: JobRecord,
        reason: String,
        buildSeedUsed: Boolean = false,
        dominoOut: MutableList<JobId>,
    ): Pair<Boolean, Boolean> {
        if (!finishJobInTx(job.id, job.attempt, JobState.RESOURCE_FAILED, exitCode = 125, reason = reason, buildSeedUsed = buildSeedUsed)) {
            return false to false
        }
        progressTracker.clear(job.id.value)
        return true to onJobStoppedInTx(lockedProject, job, reason, dominoOut = dominoOut).second
    }

    suspend fun cancelJob(
        actor: AuthUser,
        jobId: JobId,
        expectedSessionId: SessionId? = null,
        reason: String? = null,
    ): CancelJobResponse {
        val preSummary = jobs.findSummaryById(jobId) ?: finishCall(HttpStatus.NotFound.subStatus("作业不存在"))
        val explicitReason = reason?.trim()?.takeIf { it.isNotEmpty() }?.take(500)
        val dominoJobIds = mutableListOf<JobId>()

        val (cancelledJob, cancelReason, nextSessState, projectChanged) = SqlDatabase.tx {
            dominoJobIds.clear()
            val lockedProject = projects.lockForUpdate(preSummary.projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val freshJob = jobs.lockForUpdate(jobId) ?: finishCall(HttpStatus.NotFound.subStatus("作业不存在"))
            if (expectedSessionId != null && freshJob.sessionId != expectedSessionId) {
                finishCall(HttpStatus.NotFound.subStatus("作业不属于当前会话"))
            }
            if (freshJob.userId != actor.id && !projectAdmins.canManageProject(actor, freshJob.projectId)) {
                finishCall(HttpStatus.NotOwner.subStatus("无权取消他人的作业"))
            }
            if (freshJob.state.isTerminal()) {
                finishCall(HttpStatus.Conflict.subStatus("作业已处于终态 (${freshJob.state})，无法取消"))
            }
            val resolvedReason = explicitReason ?: when {
                freshJob.userId == actor.id -> "已由用户 ${actor.username} 手动取消"
                actor.permission.isAdmin() -> "已由管理员 ${actor.username} 手动取消"
                else -> "已由项目管理员 ${actor.username} 手动取消"
            }
            runCatching { jobLogStore.appendLog(freshJob.id, "\n[Voirilean] Cancelled: $resolvedReason\n") }
            val marked = finishJobInTx(
                freshJob.id, freshJob.attempt, JobState.CANCELLED,
                exitCode = if (freshJob.workerNodeId != null) 143 else null, reason = resolvedReason,
            )
            if (!marked) finishCall(HttpStatus.Conflict.subStatus("作业已结束，无法取消"))

            val freshSess = freshJob.sessionId?.let { sessions.lockForUpdate(it) }
            val (sessState, changed) = onJobStoppedInTx(lockedProject, freshJob, resolvedReason, freshSess, dominoJobIds)
            CancelTxResult(freshJob, resolvedReason, sessState, changed)
        }

        buildArtifactStore.discardStagedArtifacts(cancelledJob.id)
        progressTracker.clear(cancelledJob.id.value)
        val workerId = cancelledJob.workerNodeId
        if (workerId != null) runCatching { workerRegistry.cancelJob(workerId, cancelledJob.id.value) }
        if (projectChanged) snapshotService.notifyChanged(cancelledJob.projectId)
        snapshotService.notifyJobsChanged()
        finalizeDominoJobs(cancelledJob.projectId, dominoJobIds)
        logger.info("Cancelled job ${cancelledJob.id.value} (kind=${cancelledJob.kind}, session=${cancelledJob.sessionId}, by=${actor.username}, workerNotified=${workerId != null}): $cancelReason")
        return CancelJobResponse(
            cancelledJob.id, cancelledJob.projectId, cancelledJob.sessionId, cancelledJob.kind,
            JobState.CANCELLED, nextSessState, workerId != null, cancelReason,
        )
    }

    suspend fun listViewsForSession(sessionId: SessionId, limit: Int = 30): List<JobView> {
        val list = jobs.listSummariesBySession(sessionId, limit)
        val nodeNames = workerNodes.findByIds(list.mapNotNull { it.workerNodeId }.distinct()).mapValues { it.value.nodeName }
        return list.map { j ->
            JobView(
                id = j.id, projectId = j.projectId, kind = j.kind, targetPaths = j.targetPaths,
                state = j.state, phase = j.phase, workerNodeId = j.workerNodeId,
                workerNodeName = j.workerNodeId?.let { nodeNames[it] },
                targetMainlineRevisionSeq = j.targetMainlineRevisionSeq, publishedRevisionSeq = j.publishedRevisionSeq,
                buildSeedUsed = j.buildSeedUsed, attempt = j.attempt, rebaseAttempt = j.rebaseAttempt,
                exitCode = j.exitCode, failureReason = j.failureReason, durationMs = j.durationMs,
                prepareMs = j.prepareMs, buildMs = j.buildMs, auditMs = j.auditMs,
                createdAt = j.createdAt, startedAt = j.startedAt, finishedAt = j.finishedAt,
            )
        }
    }
}
