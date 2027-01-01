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
import dev.voirilyn.voirilean.worker.BuildArtifactLayout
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

    data class DispatchedJobSnapshot(
        val mainlineLeanRevisionSeq: Long,
        val targetCodeSha: String? = null,
        val targetFileEntry: FileEntry? = null,
        val overlay: Map<String, FileEntry?> = emptyMap(),
        val maintEditedTargetCodes: List<String> = emptyList(),
        val maintTargetBaseShas: Map<String, String> = emptyMap(),
    )

    data class PreparedDispatchJob(
        val job: JobRecord,
        val manifestFiles: Map<String, FileEntry>,
        val stagedTargets: Map<String, FileEntry> = emptyMap(),
        val stagedStubs: Map<String, FileEntry> = emptyMap(),
        val allowSorryPaths: List<String> = emptyList(),
        val auditTargetPaths: List<String> = emptyList(),
        val forceClean: Boolean = false,
        val snapshot: DispatchedJobSnapshot,
    )

    sealed interface DispatchClaim {
        data class Claimed(val prepared: PreparedDispatchJob) : DispatchClaim
        data object Deferred : DispatchClaim
        data object Skipped : DispatchClaim
        data class Aborted(val projectId: ProjectId, val projectChanged: Boolean) : DispatchClaim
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
            val stagedTargets: Map<String, FileEntry>,
            val stagedStubs: Map<String, FileEntry>,
            val editedTargetCodes: List<String>,
            val targetBaseShas: Map<String, String>,
        ) : CandidateBuildResult

        data class Err(
            val status: HttpStatus,
            val reason: String,
            val data: Map<String, List<String>>? = null,
        ) : CandidateBuildResult
    }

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
        val filesToScan = LinkedHashMap<String, FileEntry>(part.mainlineOverlay.size + part.stagedTargets.size + 1).apply {
            for ((path, entry) in part.mainlineOverlay) {
                if (entry != null) candidateFiles[path]?.let { put(path, it) }
            }
            putAll(part.stagedTargets)
            card.targetPath?.let { tp -> candidateFiles[tp]?.let { put(tp, it) } }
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
        return CandidateBuildResult.Ok(
            changed = changed,
            candidateFiles = candidateFiles,
            stagedTargets = part.stagedTargets,
            stagedStubs = stubs,
            editedTargetCodes = part.editedTargetCodes,
            targetBaseShas = part.targetBaseShas,
        )
    }

    private data class AcceptanceTarget(
        val session: SessionRecord,
        val card: CardRecord,
        val payload: PendingSessionJobPayload?,
    )

    private fun parseSessionJobPayload(raw: String?): PendingSessionJobPayload? =
        raw?.takeIf { it.isNotBlank() }?.let { runCatching { dataJson.decodeFromString<PendingSessionJobPayload>(it) }.getOrNull() }

    private suspend fun resolveAcceptanceTargetInTx(
        lockedProject: ProjectRecord,
        freshJob: JobRecord,
    ): Pair<AcceptanceTarget?, String?> {
        val payload = parseSessionJobPayload(freshJob.payloadJson)
        val isDomino = freshJob.autoDomino
        val freshSession = freshJob.sessionId?.let { sessions.lockForUpdate(it) }
        if (freshSession == null || (!freshSession.state.isActive() && !isDomino)) {
            return null to "会话已结束 (${freshSession?.state})"
        }
        if (lockedProject.status == ProjectStatus.ARCHIVED) {
            return null to "项目已归档，无法执行正式验收"
        }
        val card = freshJob.cardId?.let { cards.findById(it) }
        if (card == null || card.status.isVoided() || card.status.isTerminalComplete() || (isDomino && card.status != CardStatus.ACTIVE)) {
            return null to "任务卡已不存在或状态已变更 (${card?.status})"
        }
        return AcceptanceTarget(freshSession, card, payload) to null
    }

    private suspend fun loadAcceptanceOverlayInTx(
        lockedProject: ProjectRecord,
        session: SessionRecord,
        card: CardRecord,
        headFiles: Map<String, FileEntry>,
        dominoSplitId: SplitId?,
    ): Map<String, FileEntry?>? = if (dominoSplitId != null) {
        cardSplits.findById(dominoSplitId)?.reductionFiles?.takeIf { it.isNotEmpty() }
    } else {
        workspaceManager.sessionOverlayChanges(
            session, LeanImportsGenerator.generatedPaths(lockedProject.moduleRoot), headFiles, card,
        )
    }

    private suspend fun finishJobInTx(
        jobId: JobId,
        attempt: Int,
        state: JobState,
        exitCode: Int? = null,
        reason: String? = null,
        publishedRevisionSeq: Long? = null,
        result: WorkerFrame.WorkerJobResult? = null,
    ): Boolean = jobs.markFinished(
        id = jobId,
        state = state,
        exitCode = exitCode ?: result?.exitCode,
        failureReason = reason,
        publishedRevisionSeq = publishedRevisionSeq,
        durationMs = result?.durationMs,
        prepareMs = result?.prepareMs,
        buildMs = result?.buildMs,
        auditMs = result?.auditMs,
        logEndOffset = jobLogStore.currentSize(jobId),
        attemptSteps = progressTracker.getLiveSteps(jobId.value, result?.attempt ?: attempt),
    )

    /** Triggers standard `ACCEPTANCE` jobs for ready proof-carrying splits in [lockedProject] (caller holds project lock). */
    suspend fun tryTriggerPendingDominoesInTx(
        lockedProject: ProjectRecord,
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
            when (val res = buildAcceptanceCandidate(lockedProject, parent, headFiles, reductionFiles)) {
                is CandidateBuildResult.Ok -> Unit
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
            val payload = PendingSessionJobPayload(
                review = "Auto-domino acceptance from proof-carrying split ${split.id.value}",
                dominoSplitId = split.id,
            )
            jobs.create(
                id = dominoJobId, projectId = lockedProject.id, sessionId = splitSessionId,
                kind = JobKind.ACCEPTANCE, targetPaths = parent.targetPath?.let(::listOf) ?: emptyList(),
                payloadJson = dataJson.encodeToString(payload), autoDomino = true,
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
        if (job.kind == JobKind.ACCEPTANCE && job.autoDomino) {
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
                tryTriggerPendingDominoesInTx(lockedProject, dominoOut = dominoOut)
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
        defaultFailPrefix: String,
    ): Boolean {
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
        if (rawKind == "SOURCE") {
            val project = projects.findById(session.projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val card = cards.findById(session.cardId) ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))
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

        val enqueued = cardSplitService.enqueueSessionJob(
            projectId = session.projectId, sessionId = session.id, kind = kind, actionLabel = "发起诊断",
            allowArchivedProject = true, allowConcurrentJobs = sessionConfig.allowConcurrentJobsPerSession,
        ) { lockedProject, freshSess ->
            val freshCard = cards.findById(freshSess.cardId) ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))
            val headFiles = sourceStore.currentManifest(lockedProject.id)
            val overlay = workspaceManager.sessionOverlayChanges(freshSess, LeanImportsGenerator.generatedPaths(lockedProject.moduleRoot), headFiles, freshCard)
            val stubs = validateMaintenanceStubsResult(lockedProject.moduleRoot, freshCard, req.stubFiles, headFiles, overlay.keys)
                .getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "临时 stubFiles 校验失败")) }
            if (kind == JobKind.CHECK && freshCard.kind == CardKind.MAINTENANCE) {
                partitionMaintenanceTargetsResult(lockedProject.id, headFiles, overlay, freshCard)
                    .getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "维护卡目标校验失败")) }
            } else if (kind == JobKind.LEAN) {
                val fullFiles = workspaceManager.effectiveSessionFiles(freshSess, freshCard, includeScratch = targetScratchPath != null, persistTargetBlob = false)
                if (targetPath !in fullFiles) {
                    finishCall(HttpStatus.NotFound.subStatus("目标文件不存在于工作区: $targetPath"))
                }
            }
            val payloadJson = stubs.takeIf { it.isNotEmpty() }?.let { dataJson.encodeToString(PendingSessionJobPayload(stagedStubs = it)) }
            CardSplitService.SessionJobSpec(
                targetPaths = targetPath?.let(::listOf) ?: emptyList(),
                payloadJson = payloadJson, extra = Unit,
            )
        }
        return CheckResponse(
            enqueued.job.id, enqueued.project.id, session.id, kind.name, targetPath,
            enqueued.job.state, enqueued.warning, createdAt = enqueued.job.createdAt,
        )
    }

    suspend fun submitAcceptance(session: SessionRecord, req: FinishRequest): FinishResponse {
        if (req.review.isBlank()) {
            finishCall(HttpStatus.BadRequest.subStatus("正式验收必须提供非空的数学与范围审查说明 review"))
        }
        val enqueued = cardSplitService.enqueueSessionJob(
            projectId = session.projectId, sessionId = session.id, kind = JobKind.ACCEPTANCE, actionLabel = "发起正式验收",
        ) { project, freshSess ->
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
            if (card.kind == CardKind.MAINTENANCE && cand.editedTargetCodes.isNotEmpty()) {
                findEditedTargetConflictInTx(
                    projectId = project.id,
                    editedTargetCodes = cand.editedTargetCodes,
                    lookupCard = { projectCards[it] },
                    voidedMsg = { tc -> "待修复目标卡片 '$tc' 不存在或已作废" },
                    activeMsg = { tc -> "目标卡片 $tc 当前正处于活跃会话中，无法提交目标修复验收" },
                )?.let { finishCall(HttpStatus.DependencyOrPathConflict.subStatus(it)) }
            }
            val payload = PendingSessionJobPayload(review = req.review, stagedStubs = cand.stagedStubs)
            CardSplitService.SessionJobSpec(
                targetPaths = card.targetPath?.let(::listOf) ?: emptyList(),
                payloadJson = dataJson.encodeToString(payload), extra = cand.changed,
            )
        }
        return FinishResponse(
            enqueued.job.id, enqueued.project.id, session.id, enqueued.job.state,
            enqueued.project.headRevisionSeq, enqueued.extra, enqueued.warning, enqueued.job.createdAt,
        )
    }

    /**
     * Computes dirty `src/**/*.lean` paths relative to mainline for incremental `.olean` axiom auditing.
     * Returns empty (forcing full `AxiomAudit.lean`) if build config changed or no Lean module changed.
     */
    private fun computeAuditTargetPaths(
        moduleRoot: String,
        headFiles: Map<String, FileEntry>,
        candidateFiles: Map<String, FileEntry>,
    ): List<String> {
        for (cfg in listOf("lakefile.toml", "lakefile.lean", "lean-toolchain", "lake-manifest.json")) {
            if (headFiles[cfg]?.sha256 != candidateFiles[cfg]?.sha256) return emptyList()
        }
        val generated = LeanImportsGenerator.generatedPaths(moduleRoot)
        return candidateFiles.entries.mapNotNull { (path, entry) ->
            if (path !in generated && BuildArtifactLayout.isCompilableSrcModule(path) && headFiles[path]?.sha256 != entry.sha256) path
            else null
        }.sorted()
    }

    /**
     * Atomically claims any queued job for dispatch and assembles its live Lean manifest onto the latest mainline.
     * Enforces per-project FIFO-fair RW lock (`WRITE`: ACCEPTANCE/TERMINAL_TYPECHECK/spec-writing SPLIT_TYPECHECK;
     * `READ`: read-only SPLIT_TYPECHECK/REFUTATION_CHECK/REBUILD) and captures an in-memory [DispatchedJobSnapshot].
     */
    suspend fun prepareAndClaimJobForDispatch(
        jobId: JobId,
        workerNodeId: WorkerNodeId,
        workerNodeName: String? = null,
    ): DispatchClaim {
        val preSummary = jobs.findSummaryById(jobId) ?: return DispatchClaim.Skipped
        if (preSummary.state != JobState.QUEUED) return DispatchClaim.Skipped
        val dominoJobIds = mutableListOf<JobId>()
        val outcome = SqlDatabase.tx {
            dominoJobIds.clear()
            val lockedProject = projects.lockForUpdate(preSummary.projectId) ?: return@tx DispatchClaim.Skipped
            val freshJob = jobs.lockForUpdate(jobId) ?: return@tx DispatchClaim.Skipped
            if (freshJob.state != JobState.QUEUED) return@tx DispatchClaim.Skipped
            val lockMode = Jobs.projectLockMode(freshJob.kind, freshJob.payloadJson)
            if (lockMode != ProjectLockMode.NONE && jobs.isProjectLockDeferred(lockedProject.id, freshJob.id, preSummary.createdAt, lockMode)) {
                return@tx DispatchClaim.Deferred
            }
            suspend fun abort(state: JobState, reason: String) =
                DispatchClaim.Aborted(lockedProject.id, abortAcceptanceInTx(lockedProject, freshJob, state, reason, dominoOut = dominoJobIds))

            val prepared: PreparedDispatchJob = when (freshJob.kind) {
                JobKind.REBUILD -> {
                    val leanFiles = SourceStore.filterLeanBuildFiles(sourceStore.currentManifest(lockedProject.id)).toMutableMap()
                    if ("lakefile.toml" !in leanFiles || "lean-toolchain" !in leanFiles) {
                        return@tx abort(JobState.FAILED, "项目 '${lockedProject.id.value}' 缺少 lakefile.toml 或 lean-toolchain")
                    }
                    leanFiles["test/${LeanImportsGenerator.AXIOM_AUDIT_MODULE}"] = sourceStore.putObjectBytes(
                        LeanImportsGenerator.generateAxiomAuditLean(lockedProject.moduleRoot, leanFiles, jobConfig.allowedAxioms).toByteArray(Charsets.UTF_8)
                    )
                    val forceClean = freshJob.payloadJson?.takeIf { it.isNotBlank() }?.let {
                        runCatching { dataJson.decodeFromString<PendingRebuildPayload>(it).clean }.getOrDefault(false)
                    } ?: false
                    PreparedDispatchJob(
                        job = freshJob,
                        manifestFiles = leanFiles.toSortedMap(),
                        forceClean = forceClean,
                        snapshot = DispatchedJobSnapshot(mainlineLeanRevisionSeq = lockedProject.headLeanRevisionSeq),
                    )
                }

                JobKind.SPLIT_TYPECHECK, JobKind.TERMINAL_TYPECHECK, JobKind.REFUTATION_CHECK -> {
                    if (lockedProject.status == ProjectStatus.ARCHIVED) {
                        return@tx abort(JobState.CANCELLED, "项目已归档，无法执行预检")
                    }
                    val freshSession = freshJob.sessionId?.let { sessions.lockForUpdate(it) }
                    if (freshSession == null || !freshSession.state.isActive()) {
                        return@tx abort(JobState.CANCELLED, "会话已结束 (${freshSession?.state})")
                    }
                    val (overlayFiles, stubPaths) = cardSplitService.typecheckOverlayAndStubs(freshJob)
                    val manifest = SourceStore.filterLeanBuildFiles(sourceStore.currentManifest(lockedProject.id)).toMutableMap().apply {
                        putAll(overlayFiles)
                        LeanImportsGenerator.regenerateImports(lockedProject.moduleRoot, this, jobConfig.allowedAxioms, sourceStore)
                    }.toSortedMap()
                    PreparedDispatchJob(
                        job = freshJob,
                        manifestFiles = manifest,
                        allowSorryPaths = stubPaths.distinct(),
                        snapshot = DispatchedJobSnapshot(mainlineLeanRevisionSeq = lockedProject.headLeanRevisionSeq),
                    )
                }

                JobKind.LEAN, JobKind.CHECK -> {
                    val freshSession = freshJob.sessionId?.let { sessions.lockForUpdate(it) }
                    if (freshSession == null || !freshSession.state.isActive()) {
                        return@tx abort(JobState.CANCELLED, "会话已结束 (${freshSession?.state})")
                    }
                    val card = freshJob.cardId?.let { cards.findById(it) }
                        ?: return@tx abort(JobState.CANCELLED, "任务卡已不存在")
                    val headFiles = sourceStore.currentManifest(lockedProject.id)
                    val overlay = workspaceManager.sessionOverlayChanges(freshSession, LeanImportsGenerator.generatedPaths(lockedProject.moduleRoot), headFiles, card)
                    val stagedStubs = parseSessionJobPayload(freshJob.payloadJson)?.stagedStubs.orEmpty()
                        .filterKeys { it !in headFiles && it !in overlay.keys }
                    val targetPath = freshJob.targetPaths.firstOrNull()
                    val targetScratchPath = targetPath?.takeIf { freshJob.kind == JobKind.LEAN && it.startsWith(fileConfig.scratchPrefix) }
                    val (manifest, stagedTargets) = if (freshJob.kind == JobKind.CHECK && card.kind == CardKind.MAINTENANCE) {
                        val part = partitionMaintenanceTargetsResult(lockedProject.id, headFiles, overlay, card)
                            .getOrElse { return@tx abort(JobState.FAILED, it.message ?: "维护卡目标校验失败") }
                        buildLeanCandidateFiles(lockedProject.moduleRoot, headFiles, part.mainlineOverlay, card) to part.stagedTargets
                    } else {
                        val fullFiles = workspaceManager.effectiveSessionFiles(freshSession, card, includeScratch = targetScratchPath != null, persistTargetBlob = true)
                        val built = SourceStore.filterLeanBuildFiles(fullFiles).toMutableMap().apply {
                            if (targetScratchPath != null) fullFiles[targetScratchPath]?.let { put(targetScratchPath, it) }
                        }
                        if (freshJob.kind == JobKind.LEAN && (targetPath == null || targetPath !in built)) {
                            return@tx abort(JobState.FAILED, "目标文件不存在于工作区: $targetPath")
                        }
                        if (freshJob.kind == JobKind.CHECK) {
                            LeanImportsGenerator.regenerateImports(lockedProject.moduleRoot, built, jobConfig.allowedAxioms, sourceStore)
                        }
                        built.toSortedMap() to emptyMap()
                    }
                    PreparedDispatchJob(
                        job = freshJob,
                        manifestFiles = manifest,
                        stagedTargets = stagedTargets,
                        stagedStubs = stagedStubs,
                        auditTargetPaths = if (freshJob.kind == JobKind.CHECK) computeAuditTargetPaths(lockedProject.moduleRoot, headFiles, manifest) else emptyList(),
                        snapshot = DispatchedJobSnapshot(mainlineLeanRevisionSeq = lockedProject.headLeanRevisionSeq),
                    )
                }

                JobKind.ACCEPTANCE -> {
                    val (target, cancelErr) = resolveAcceptanceTargetInTx(lockedProject, freshJob)
                    if (target == null) return@tx abort(JobState.CANCELLED, cancelErr!!)
                    val (freshSession, card, payload) = target
                    val allProjectCards = cards.listByProject(lockedProject.id).associateBy { it.code }
                    val missingDeps = card.dependsOn.filter { allProjectCards[it]?.status?.isDependencySatisfied() != true }
                    if (missingDeps.isNotEmpty()) return@tx abort(JobState.FAILED, "依赖任务尚未完成: ${missingDeps.joinToString(", ")}")
                    val headFiles = sourceStore.currentManifest(lockedProject.id)
                    val overlay = loadAcceptanceOverlayInTx(lockedProject, freshSession, card, headFiles, payload?.dominoSplitId)
                        ?: return@tx abort(JobState.FAILED, "拆卡归约证明已不存在，无法启动自动多米诺验收")
                    val cand = when (val rebuilt = buildAcceptanceCandidate(
                        project = lockedProject, card = card, headFiles = headFiles, overlay = overlay,
                        preservedStubs = payload?.stagedStubs.orEmpty(), isRefresh = freshJob.attempt > 1,
                    )) {
                        is CandidateBuildResult.Err -> return@tx abort(JobState.FAILED, rebuilt.reason)
                        is CandidateBuildResult.Ok -> rebuilt
                    }
                    if (card.kind == CardKind.MAINTENANCE && cand.editedTargetCodes.isNotEmpty()) {
                        findEditedTargetConflictInTx(
                            projectId = lockedProject.id,
                            editedTargetCodes = cand.editedTargetCodes,
                            lookupCard = { allProjectCards[it] },
                            voidedMsg = { tc -> "目标卡片 $tc 在排队期间被删除或作废，请重新检查并提交 finish" },
                            activeMsg = { tc -> "目标卡片 $tc 当前正在活跃会话中，无法写入修复后的 targetCode" },
                        )?.let { return@tx abort(JobState.FAILED, it) }
                    }
                    val targetCodeSha = card.targetCode?.let { FileUtils.sha256Hex(it.toByteArray(Charsets.UTF_8)) }
                    PreparedDispatchJob(
                        job = freshJob,
                        manifestFiles = cand.candidateFiles,
                        stagedTargets = cand.stagedTargets,
                        stagedStubs = cand.stagedStubs,
                        auditTargetPaths = computeAuditTargetPaths(lockedProject.moduleRoot, headFiles, cand.candidateFiles),
                        snapshot = DispatchedJobSnapshot(
                            mainlineLeanRevisionSeq = lockedProject.headLeanRevisionSeq,
                            targetCodeSha = targetCodeSha,
                            targetFileEntry = card.targetPath?.let { cand.candidateFiles[it] },
                            overlay = overlay,
                            maintEditedTargetCodes = cand.editedTargetCodes,
                            maintTargetBaseShas = cand.targetBaseShas,
                        ),
                    )
                }
            }

            if (!jobs.markDispatching(freshJob.id, workerNodeId, workerNodeName)) return@tx DispatchClaim.Skipped
            DispatchClaim.Claimed(
                prepared.copy(job = freshJob.copy(state = JobState.DISPATCHING, workerNodeId = workerNodeId))
            )
        }

        if (outcome is DispatchClaim.Aborted) {
            if (outcome.projectChanged) snapshotService.notifyChanged(outcome.projectId)
            snapshotService.notifyJobsChanged()
            finalizeDominoJobs(outcome.projectId, dominoJobIds)
        }
        return outcome
    }

    private fun isJobResultFresh(state: JobState, jobAttempt: Int, workerNodeId: WorkerNodeId?, nodeId: WorkerNodeId, attempt: Int): Boolean =
        !state.isTerminal() && jobAttempt == attempt && (workerNodeId == null || workerNodeId == nodeId)

    private fun isJobResultFresh(freshJob: JobRecord, nodeId: WorkerNodeId, attempt: Int): Boolean =
        isJobResultFresh(freshJob.state, freshJob.attempt, freshJob.workerNodeId, nodeId, attempt)

    suspend fun handleWorkerResult(
        job: JobSummary,
        node: WorkerNodeRecord,
        result: WorkerFrame.WorkerJobResult,
        snapshot: DispatchedJobSnapshot? = null,
    ) {
        if (!isJobResultFresh(job.state, job.attempt, job.workerNodeId, node.id, result.attempt)) {
            logger.warning("Ignoring stale/unauthorized job result for ${job.id.value} from ${node.nodeName} (state=${job.state}, attempt=${result.attempt}/${job.attempt})")
            return
        }
        val stateUpper = result.state.uppercase()

        if (stateUpper == "RESOURCE_FAILED" && result.retryable && job.attempt <= jobConfig.maxDiagnosticRetries) {
            val requeued = SqlDatabase.tx {
                projects.lockForUpdate(job.projectId)
                val freshJob = jobs.lockForUpdate(job.id) ?: return@tx false
                if (!isJobResultFresh(freshJob, node.id, result.attempt)) return@tx false
                if (freshJob.attempt > jobConfig.maxDiagnosticRetries) return@tx false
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

        if (job.kind == JobKind.ACCEPTANCE) { handleAcceptanceResult(job, node, result, stateUpper, snapshot); return }
        if (job.kind == JobKind.REBUILD) { handleRebuildResult(job, node, result, stateUpper, snapshot); return }

        // Non-acceptance jobs: LEAN / CHECK / SPLIT_TYPECHECK / TERMINAL_TYPECHECK / REFUTATION_CHECK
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
            var jobFinished = false
            if (freshJob.kind.isTypecheck()) {
                val applyErr = cardSplitService.applyTypecheckResultInTx(
                    lockedProject = lockedProject,
                    job = freshJob,
                    passed = finalState == JobState.PASSED,
                    workerRuntimeEnvHash = result.runtimeEnvHash,
                    dispatchedLeanRevSeq = snapshot?.mainlineLeanRevisionSeq,
                    cancelEffects = cancelEffects,
                    markJobPassedInTx = {
                        finishJobInTx(job.id, result.attempt, JobState.PASSED, result = result).also { jobFinished = it }
                    },
                )
                if (applyErr != null) { appliedState = JobState.FAILED; appliedReason = applyErr }
                if (appliedState == JobState.PASSED) changedProject = freshJob.projectId
            }
            if (!jobFinished && !finishJobInTx(job.id, result.attempt, appliedState, reason = appliedReason, result = result)) {
                return@tx (false to null)
            }
            onJobStoppedInTx(lockedProject, freshJob, appliedReason)
            if (changedProject != null) tryTriggerPendingDominoesInTx(lockedProject, dominoJobIds)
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
        snapshot: DispatchedJobSnapshot?,
    ) {
        if (handleTrustedResultPrecheck(job, node, result, stateUpper, defaultFailPrefix = "正式验收构建失败")) return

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
            if (snapshot == null) {
                return@tx abort(JobState.FAILED, "缺少验收派发基线上下文，请重新提交 finish")
            }
            val (target, cancelErr) = resolveAcceptanceTargetInTx(lockedProject, freshJob)
            if (target == null) return@tx abort(JobState.CANCELLED, cancelErr!!)
            val (freshSession, card, payload) = target
            val headFiles = sourceStore.currentManifest(freshJob.projectId)

            if (card.kind == CardKind.MAINTENANCE && snapshot.maintEditedTargetCodes.isNotEmpty()) {
                findEditedTargetConflictInTx(
                    projectId = lockedProject.id,
                    editedTargetCodes = snapshot.maintEditedTargetCodes,
                    lookupCard = { cards.findByProjectAndCode(lockedProject.id, it) },
                    voidedMsg = { tc -> "目标卡片 $tc 在验收期间被删除或作废，请重新检查并提交 finish" },
                    activeMsg = { tc -> "目标卡片 $tc 当前正在活跃会话中，无法写入修复后的 targetCode" },
                )?.let { return@tx abort(JobState.FAILED, it) }
            }
            val currentTargetSha = card.targetCode?.let { FileUtils.sha256Hex(it.toByteArray(Charsets.UTF_8)) }
            val targetCodeChanged = currentTargetSha != snapshot.targetCodeSha
            val editedTargetBaseChanged = card.kind == CardKind.MAINTENANCE && snapshot.maintTargetBaseShas.any { (tc, expectedBaseSha) ->
                cards.findByProjectAndCode(lockedProject.id, tc)?.targetCode?.let { FileUtils.sha256Hex(it.toByteArray(Charsets.UTF_8)) } != expectedBaseSha
            }
            val mainlineMoved = lockedProject.headLeanRevisionSeq > snapshot.mainlineLeanRevisionSeq

            if (mainlineMoved || targetCodeChanged || editedTargetBaseChanged) {
                val driftReason = if (targetCodeChanged || editedTargetBaseChanged) {
                    "验收期间卡片 targetCode 发生变更，请重新提交 finish"
                } else {
                    "验收期间主线 Lean 代码已推进 (#${snapshot.mainlineLeanRevisionSeq} -> #${lockedProject.headLeanRevisionSeq})，请重新提交 finish"
                }
                return@tx abort(JobState.FAILED, driftReason)
            }

            val currentTargetPath = card.targetPath
            val overlay = snapshot.overlay
            val part = partitionMaintenanceTargetsResult(freshJob.projectId, headFiles, overlay, card).getOrElse { err ->
                return@tx abort(JobState.FAILED, err.message ?: "维护卡目标校验失败")
            }

            val publishedSeq = if (part.mainlineOverlay.isNotEmpty() || (!currentTargetPath.isNullOrBlank() && card.targetCode != null)) {
                sourceStore.publishNewRevision(
                    projectId = freshJob.projectId, expectedLeanRevisionSeq = lockedProject.headLeanRevisionSeq,
                    overlayChanges = part.mainlineOverlay, card = card, lockedProject = lockedProject,
                    currentFiles = headFiles, preWrittenTargetEntry = snapshot.targetFileEntry,
                ).seq
            } else {
                projects.bumpStateVersion(freshJob.projectId)
                lockedProject.headRevisionSeq
            }
            val updatedProject = projects.findById(freshJob.projectId) ?: lockedProject
            val finalLeanRevSeq = updatedProject.headLeanRevisionSeq
            val reviewText = payload?.review

            if (card.kind == CardKind.MAINTENANCE && part.editedTargetCodes.isNotEmpty()) {
                val allProjectCardsByCode = cards.listByProject(freshJob.projectId).associateBy { it.code }
                for (tc in part.editedTargetCodes) {
                    val tPath = "src/Targets/$tc.lean"
                    val entry = overlay[tPath] ?: continue
                    val tCard = cards.findByProjectAndCode(freshJob.projectId, tc) ?: continue
                    cards.updateTargetCode(tCard.id, sourceStore.readObjectBytes(entry.sha256).toString(Charsets.UTF_8))
                    val noteMsg = "目标文件 $tPath 已由维护卡 ${card.code} 修复更新" +
                        (reviewText?.trim()?.take(240)?.takeIf { it.isNotEmpty() }?.let { "：$it" } ?: "")
                    cardFeedbacks.create(tCard.id, freshJob.userId, FeedbackKind.HUMAN_NOTE, "TARGET_REPAIRED", noteMsg)
                    if (!tCard.status.isVoided()) cardFeedbacks.markResolvedForCard(tCard.id)
                    if (tCard.status == CardStatus.NEEDS_HUMAN_REVIEW) {
                        cards.updateStatus(tCard.id, CardGraphValidator.initialStatusForDeps(tCard.dependsOn, allProjectCardsByCode))
                    }
                }
            }

            val now = Clock.System.now()
            val completionDurationMs = if (freshJob.autoDomino) {
                result.durationMs.coerceAtLeast(0L)
            } else {
                cardSplitService.closeSessionInTx(freshSession.id, SessionState.COMPLETED)
                (now - freshSession.createdAt).inWholeMilliseconds.coerceAtLeast(0L)
            }
            cards.updateStatus(
                id = card.id, status = CardStatus.COMPLETED, reviewSummary = reviewText,
                completedByUserId = freshJob.userId, completedByModel = freshSession.agentModel,
                completedAt = now, completionDurationMs = completionDurationMs,
            )
            cardFeedbacks.markResolvedForCard(card.id)
            cards.refreshBlockedToReady(freshJob.projectId)
            val finalProject = if (card.kind == CardKind.TERMINAL) {
                projects.updateProject(freshJob.projectId, status = ProjectStatus.COMPLETED)
                logger.info("TERMINAL card ${card.code} integrated; project ${freshJob.projectId} marked COMPLETED!")
                updatedProject.copy(status = ProjectStatus.COMPLETED)
            } else updatedProject

            finishJobInTx(freshJob.id, result.attempt, JobState.PASSED, exitCode = 0, publishedRevisionSeq = publishedSeq, result = result)
            tryTriggerPendingDominoesInTx(finalProject, dominoJobIds)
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
            val manifest = sourceStore.currentManifest(lockedProject.id)
            if ("lakefile.toml" !in manifest || "lean-toolchain" !in manifest) {
                finishCall(HttpStatus.BadRequest.subStatus("项目 '${lockedProject.id.value}' 缺少 lakefile.toml 或 lean-toolchain"))
            }
            val rec = jobs.create(
                id = jobId, projectId = lockedProject.id, sessionId = null,
                kind = JobKind.REBUILD,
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
        snapshot: DispatchedJobSnapshot?,
    ) {
        if (handleTrustedResultPrecheck(job, node, result, stateUpper, defaultFailPrefix = "项目全量重编译校验失败")) return

        val (handled, promotedRevSeq) = SqlDatabase.tx {
            val lockedProject = projects.lockForUpdate(job.projectId) ?: return@tx (false to null)
            val freshJob = jobs.lockForUpdate(job.id) ?: return@tx (false to null)
            if (!isJobResultFresh(freshJob, node.id, result.attempt)) return@tx (false to null)
            if (result.runtimeEnvHash != lockedProject.runtimeEnvHash) {
                abortAcceptanceInTx(lockedProject, freshJob, JobState.FAILED, "节点工具链环境与项目 ${lockedProject.id.value} 不一致", result = result)
                return@tx (true to null)
            }
            val targetRevSeq = snapshot?.mainlineLeanRevisionSeq ?: lockedProject.headLeanRevisionSeq
            val shouldPromote = snapshot != null && lockedProject.headLeanRevisionSeq == targetRevSeq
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
        dominoOut: MutableList<JobId>,
    ): Pair<Boolean, Boolean> {
        if (!finishJobInTx(job.id, job.attempt, JobState.RESOURCE_FAILED, exitCode = 125, reason = reason)) {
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

        cardSplitService.dispatchCancelEffects(listOf(CancelJobEffect(cancelledJob.id, cancelledJob.workerNodeId)))
        val workerId = cancelledJob.workerNodeId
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
                state = j.state, phase = progressTracker.resolvePhase(j.id.value, j.state), workerNodeId = j.workerNodeId,
                workerNodeName = j.workerNodeId?.let { nodeNames[it] },
                publishedRevisionSeq = j.publishedRevisionSeq,
                autoDomino = j.autoDomino, attempt = j.attempt,
                exitCode = j.exitCode, failureReason = j.failureReason, durationMs = j.durationMs,
                prepareMs = j.prepareMs, buildMs = j.buildMs, auditMs = j.auditMs,
                createdAt = j.createdAt, startedAt = j.startedAt, finishedAt = j.finishedAt,
            )
        }
    }
}
