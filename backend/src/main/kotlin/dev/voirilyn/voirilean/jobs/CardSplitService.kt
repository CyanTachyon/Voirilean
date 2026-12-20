package dev.voirilyn.voirilean.jobs

import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.config.sessionConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.source.LeanImportsGenerator
import dev.voirilyn.voirilean.source.SourceChecks
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.source.WorkspaceManager
import dev.voirilyn.voirilean.storage.JobLogStore
import dev.voirilyn.voirilean.utils.HttpStatus
import kotlinx.serialization.encodeToString

data class CancelJobEffect(val workerId: WorkerNodeId, val jobId: String)

data class ThresholdRollbackOutcome(
    val rollbackTriggered: Boolean = false,
    val rolledBackSplitId: SplitId? = null,
    val revertedCardIds: List<String> = emptyList(),
    val needsHumanReview: Boolean = false,
)

/**
 * Unified service for DAG card splitting, GENESIS -> TERMINAL submission, async typecheck
 * application, and cascading split / TERMINAL -> GENESIS rollbacks.
 */
class CardSplitService(
    private val projects: Projects,
    private val projectAdmins: ProjectAdmins,
    private val cards: Cards,
    private val cardSplits: CardSplits,
    private val cardFeedbacks: CardFeedbacks,
    private val sessions: Sessions,
    private val jobs: Jobs,
    private val sourceStore: SourceStore,
    private val workspaceManager: WorkspaceManager,
    private val jobLogStore: JobLogStore,
    private val workerRegistry: WorkerRegistry,
    private val snapshotService: PanelSnapshotService,
) {
    private val logger = VoirileanLogger.getLogger<CardSplitService>()

    /** Extracts temporary stub paths directly from the DB-stored `jobs.payload_json` (zero disk payload files). */
    fun stubPathsForJob(job: JobRecord): List<String> {
        val raw = job.payloadJson ?: return emptyList()
        return when (job.kind) {
            JobKind.SPLIT_TYPECHECK -> runCatching {
                dataJson.decodeFromString<PendingSplitPayload>(raw).stubPaths
            }.getOrDefault(emptyList())
            JobKind.TERMINAL_TYPECHECK -> runCatching {
                dataJson.decodeFromString<PendingTerminalPayload>(raw).stubPaths
            }.getOrDefault(emptyList())
            else -> emptyList()
        }
    }

    private suspend fun allocateTerminalCode(projectId: ProjectId): String {
        if (cards.findByProjectAndCode(projectId, "TERMINAL") == null) return "TERMINAL"
        var idx = 2
        while (cards.findByProjectAndCode(projectId, "TERMINAL-$idx") != null) idx++
        return "TERMINAL-$idx"
    }

    private suspend fun enqueueTypecheckJob(
        project: ProjectRecord,
        session: SessionRecord,
        jobId: JobId,
        kind: JobKind,
        mainlineFiles: Map<String, FileEntry>,
        specFiles: Map<String, String>,
        stubFiles: Map<String, String>,
        targetFiles: Map<String, String>,
        payloadStr: String,
    ): String? {
        val preSpecEntries = specFiles.mapValues { (_, c) -> sourceStore.putObjectBytes(c.toByteArray(Charsets.UTF_8)) }
        val preStubEntries = stubFiles.mapValues { (_, c) -> sourceStore.putObjectBytes(c.toByteArray(Charsets.UTF_8)) }
        val preTargetEntries = targetFiles.mapValues { (_, c) -> sourceStore.putObjectBytes(c.toByteArray(Charsets.UTF_8)) }
        val preMergedFiles = SourceStore.filterLeanBuildFiles(mainlineFiles).toMutableMap().apply {
            putAll(preSpecEntries)
            putAll(preStubEntries)
            putAll(preTargetEntries)
            LeanImportsGenerator.regenerateImports(project.moduleRoot, this, jobConfig.allowedAxioms, sourceStore)
        }

        SqlDatabase.tx {
            val lockedProject = projects.lockForUpdate(project.id)
                ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            if (lockedProject.status == ProjectStatus.ARCHIVED) {
                finishCall(HttpStatus.CardUnavailable.subStatus("项目已归档，禁止提交拆卡或终极卡预检"))
            }
            val freshSess = sessions.lockForUpdate(session.id)
                ?: finishCall(HttpStatus.NotFound.subStatus("会话不存在"))
            if (!freshSess.state.isEditable()) {
                finishCall(HttpStatus.InvalidSessionState.subStatus("当前会话状态 (${freshSess.state}) 不允许提交预检"))
            }
            if (!sessionConfig.allowConcurrentJobsPerSession && jobs.hasActiveBySession(freshSess.id)) {
                finishCall(HttpStatus.JobInFlight.subStatus("当前会话已有进行中的作业"))
            }
            val mergedFiles = if (lockedProject.headRevisionSeq == project.headRevisionSeq) {
                preMergedFiles
            } else {
                SourceStore.filterLeanBuildFiles(sourceStore.currentManifest(lockedProject.id)).toMutableMap().apply {
                    putAll(preSpecEntries)
                    putAll(preStubEntries)
                    putAll(preTargetEntries)
                    LeanImportsGenerator.regenerateImports(lockedProject.moduleRoot, this, jobConfig.allowedAxioms, sourceStore)
                }
            }
            jobs.create(
                id = jobId,
                projectId = lockedProject.id,
                sessionId = freshSess.id,
                userId = freshSess.userId,
                kind = kind,
                targetPaths = targetFiles.keys.toList(),
                targetMainlineRevisionSeq = lockedProject.headLeanRevisionSeq,
                manifestFiles = mergedFiles,
                payloadJson = payloadStr,
            )
        }
        jobLogStore.ensureLogFile(jobId)
        snapshotService.notifyJobsChanged()
        return if (!workerRegistry.hasOnlineReadyWorker(project.runtimeEnvHash, requireAcceptance = true)) {
            val label = if (kind == JobKind.SPLIT_TYPECHECK) "SPLIT_TYPECHECK" else "TERMINAL 预检"
            "当前无匹配环境 (${project.leanToolchain}) 的在线受信任验收节点 (allowAcceptance=true)，$label 已进入等待队列。"
        } else null
    }

    suspend fun submitSplit(
        user: AuthUser,
        session: SessionRecord,
        req: SplitCardRequest,
    ): SplitCardResponse {
        if (!session.state.isEditable()) {
            finishCall(HttpStatus.InvalidSessionState.subStatus("当前会话状态 (${session.state}) 不允许拆卡"))
        }

        val project = projects.findById(session.projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        if (project.status == ProjectStatus.ARCHIVED) {
            finishCall(HttpStatus.CardUnavailable.subStatus("项目已归档，禁止拆卡"))
        }
        val parentCard = cards.findById(session.cardId) ?: finishCall(HttpStatus.NotFound.subStatus("父任务卡不存在"))
        if (parentCard.kind == CardKind.GENESIS) {
            val existingTerm = cards.findActiveTerminal(project.id)
            if (existingTerm != null) {
                finishCall(HttpStatus.CardUnavailable.subStatus("项目已存在活跃的 TERMINAL 卡片 (${existingTerm.code})，GENESIS 不能再拆出前置卡"))
            }
        }
        val allCards = cards.listByProject(project.id)
        val mainlineFiles = sourceStore.currentManifest(project.id)

        val validated = runCatching {
            CardGraphValidator.validateSplit(project, parentCard, allCards, mainlineFiles.keys, req)
        }.getOrElse { e ->
            finishCall(HttpStatus.BadRequest.subStatus(e.message ?: "拆卡参数或 DAG 校验失败"))
        }

        val jobId = JobId.random()
        val targetFiles = validated.children.associate { "src/Targets/${it.code}.lean" to it.targetCode }
        val payloadStr = dataJson.encodeToString(
            PendingSplitPayload(
                children = validated.children,
                rewireParentDependsOn = validated.rewireParentDependsOn,
                specPaths = validated.normalizedSpecFiles.keys.toList(),
                stubPaths = validated.normalizedStubFiles.keys.toList(),
            )
        )
        val warn = enqueueTypecheckJob(
            project = project,
            session = session,
            jobId = jobId,
            kind = JobKind.SPLIT_TYPECHECK,
            mainlineFiles = mainlineFiles,
            specFiles = validated.normalizedSpecFiles,
            stubFiles = validated.normalizedStubFiles,
            targetFiles = targetFiles,
            payloadStr = payloadStr,
        )

        return SplitCardResponse(
            parentCardId = parentCard.id,
            status = "PENDING_TYPECHECK",
            typecheckJobId = jobId,
            childCardCodes = validated.children.map { it.code },
            warning = warn,
            message = "SPLIT_TYPECHECK 已入队，通过后将自动写入 Specs 并生成 ${validated.children.size} 张子卡。",
        )
    }

    suspend fun submitTerminal(
        session: SessionRecord,
        req: SubmitTerminalRequest,
    ): SubmitTerminalResponse {
        if (!session.state.isEditable()) {
            finishCall(HttpStatus.InvalidSessionState.subStatus("当前会话状态 (${session.state}) 不允许提交终极 Card"))
        }
        val project = projects.findById(session.projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        if (project.status == ProjectStatus.ARCHIVED) {
            finishCall(HttpStatus.CardUnavailable.subStatus("项目已归档，禁止提交终极卡"))
        }
        val card = cards.findById(session.cardId) ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))
        if (card.kind != CardKind.GENESIS) {
            finishCall(HttpStatus.BadRequest.subStatus("只有 GENESIS 卡片允许调用 submit_terminal"))
        }
        val existingTerm = cards.findActiveTerminal(project.id)
        if (existingTerm != null) {
            finishCall(HttpStatus.CardUnavailable.subStatus("项目已存在活跃的 TERMINAL 卡片 (${existingTerm.code})"))
        }
        if (req.targetCode.isBlank()) {
            finishCall(HttpStatus.BadRequest.subStatus("TERMINAL 卡片必须提供 Lean targetCode"))
        }
        val plannedTermCode = allocateTerminalCode(project.id)
        val termTargetPath = "src/Targets/$plannedTermCode.lean"
        val targetScan = SourceChecks.scanTexts(mapOf(termTargetPath to req.targetCode), jobConfig.forbiddenTokens)
        if (!targetScan.passed) {
            val v = targetScan.violations.first()
            finishCall(HttpStatus.BadRequest.subStatus("TERMINAL targetCode 禁止包含 '${v.token}' (line ${v.line})"))
        }
        val requestedOwned = req.ownedPaths.ifEmpty {
            listOf("${LeanImportsGenerator.implPrefix(project.moduleRoot)}MainTheorem.lean")
        }
        val cleanOwned = runCatching { CardGraphValidator.validateOwnedImplPaths(requestedOwned, plannedTermCode, project.moduleRoot) }
            .getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "ownedPaths 不合法")) }

        val mainline = sourceStore.currentManifest(project.id)
        val (normSpecs, normStubs) = runCatching {
            CardGraphValidator.validateSpecAndStubFiles(project.moduleRoot, mainline.keys, req.specFiles, req.stubFiles)
        }.getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "specFiles / stubFiles 不合法")) }

        val jobId = JobId.random()
        val payloadStr = dataJson.encodeToString(
            PendingTerminalPayload(
                title = req.title,
                description = req.description,
                targetCode = req.targetCode,
                ownedPaths = cleanOwned,
                specPaths = normSpecs.keys.toList(),
                stubPaths = normStubs.keys.toList(),
                review = req.review,
            )
        )
        val warn = enqueueTypecheckJob(
            project = project,
            session = session,
            jobId = jobId,
            kind = JobKind.TERMINAL_TYPECHECK,
            mainlineFiles = mainline,
            specFiles = normSpecs,
            stubFiles = normStubs,
            targetFiles = mapOf(termTargetPath to req.targetCode),
            payloadStr = payloadStr,
        )

        return SubmitTerminalResponse(
            terminalCardId = CardId.of(project.id, plannedTermCode),
            terminalCardCode = plannedTermCode,
            status = if (project.config.requireTerminalApproval) CardStatus.PENDING_APPROVAL else CardStatus.READY,
            typecheckJobId = jobId,
            approvalRequired = project.config.requireTerminalApproval,
            warning = warn,
            message = "TERMINAL 预检已入队，通过后将完成 GENESIS 并创建 TERMINAL 卡。",
        )
    }

    /**
     * Applies SPLIT_TYPECHECK / TERMINAL_TYPECHECK outcome inside the caller's (or a new) DB transaction.
     * Returns `null` when handled cleanly, or an error message if post-typecheck validation failed.
     */
    suspend fun applyTypecheckResult(
        job: JobRecord,
        passed: Boolean,
        workerRuntimeEnvHash: String? = null,
    ): String? {
        if (!passed) return null
        val rawPayload = job.payloadJson ?: return null

        if (job.kind == JobKind.SPLIT_TYPECHECK) {
            val payload = dataJson.decodeFromString<PendingSplitPayload>(rawPayload)
            return SqlDatabase.tx {
                val project = projects.lockForUpdate(job.projectId) ?: return@tx "Project no longer exists"
                if (project.status == ProjectStatus.ARCHIVED) {
                    return@tx "Project is archived"
                }
                if (workerRuntimeEnvHash != null && workerRuntimeEnvHash != project.runtimeEnvHash) {
                    return@tx "Worker runtime environment mismatch (${workerRuntimeEnvHash.take(12)} vs ${project.runtimeEnvHash.take(12)})"
                }
                val expectedLeanSeq = job.targetMainlineRevisionSeq
                if (expectedLeanSeq != null && project.headLeanRevisionSeq > expectedLeanSeq) {
                    return@tx "Mainline Lean code advanced during SPLIT_TYPECHECK (#$expectedLeanSeq -> #${project.headLeanRevisionSeq}); please resubmit split"
                }
                val jobSessionId = job.sessionId ?: return@tx "Missing session for SPLIT_TYPECHECK"
                val jobCardId = job.cardId ?: return@tx "Missing card for SPLIT_TYPECHECK"
                val liveSession = sessions.lockForUpdate(jobSessionId)
                if (liveSession == null || !liveSession.state.isEditable()) {
                    return@tx "Splitting session is no longer editable (${liveSession?.state})"
                }
                val parentCard = cards.findById(jobCardId) ?: return@tx "Parent card no longer exists"
                val allCards = cards.listByProject(project.id)
                val mainlineFiles = sourceStore.currentManifest(project.id)
                val revalidateReq = SplitCardRequest(
                    children = payload.children,
                    rewireParentDependsOn = payload.rewireParentDependsOn,
                    specFiles = payload.specPaths.associateWith { "" },
                )
                val validated = runCatching {
                    CardGraphValidator.validateSplit(project, parentCard, allCards, mainlineFiles.keys, revalidateReq)
                }.getOrElse { e ->
                    return@tx "Post-typecheck revalidation failed: ${e.message}"
                }

                val specEntries = linkedMapOf<String, FileEntry>()
                for (sp in payload.specPaths) {
                    val entry = job.manifestFiles[sp]
                        ?: return@tx "Missing verified spec blob in job manifest: $sp"
                    specEntries[sp] = entry
                }
                if (specEntries.isNotEmpty()) {
                    sourceStore.commitDirectFiles(
                        projectId = project.id,
                        updatedTextFiles = emptyMap(),
                        copiedEntries = specEntries,
                        lockedProject = project,
                        currentFiles = mainlineFiles,
                    )
                }

                val splitId = SplitId.random()
                cardSplits.create(
                    id = splitId,
                    parentCardId = parentCard.id,
                    sessionId = jobSessionId,
                    status = SplitStatus.APPLIED,
                )

                val existingSatisfiedCodes = allCards.filter { it.status.isDependencySatisfied() }.map { it.code }.toSet()
                for (child in validated.children) {
                    val childStatus = if (child.dependsOn.all { it in existingSatisfiedCodes }) CardStatus.READY else CardStatus.BLOCKED
                    cards.insertCard(
                        projectId = project.id,
                        code = child.code,
                        title = child.title,
                        kind = child.kind,
                        status = childStatus,
                        priority = child.priority,
                        description = child.description,
                        dependsOn = child.dependsOn,
                        ownedPaths = child.ownedPaths,
                        targetCode = child.targetCode,
                        splitDepth = parentCard.splitDepth + 1,
                        createdBySplitId = splitId,
                    )
                }

                workspaceManager.deleteWorkspace(jobSessionId)
                sessions.updateState(jobSessionId, SessionState.COMPLETED)
                cardFeedbacks.markResolvedForCard(parentCard.id)
                cards.updateAfterSplit(parentCard.id, validated.rewireParentDependsOn, CardStatus.BLOCKED)
                cards.refreshBlockedToReady(project.id)
                projects.bumpStateVersion(project.id)
                logger.info("Applied split $splitId on ${parentCard.code}: ${validated.children.map { it.code }}")
                null
            }
        }

        if (job.kind == JobKind.TERMINAL_TYPECHECK) {
            val payload = dataJson.decodeFromString<PendingTerminalPayload>(rawPayload)
            return SqlDatabase.tx {
                val project = projects.lockForUpdate(job.projectId) ?: return@tx "Project no longer exists"
                if (project.status == ProjectStatus.ARCHIVED) {
                    return@tx "Project is archived"
                }
                if (workerRuntimeEnvHash != null && workerRuntimeEnvHash != project.runtimeEnvHash) {
                    return@tx "Worker runtime environment mismatch (${workerRuntimeEnvHash.take(12)} vs ${project.runtimeEnvHash.take(12)})"
                }
                val expectedLeanSeq = job.targetMainlineRevisionSeq
                if (expectedLeanSeq != null && project.headLeanRevisionSeq > expectedLeanSeq) {
                    return@tx "Mainline Lean code advanced during TERMINAL_TYPECHECK (#$expectedLeanSeq -> #${project.headLeanRevisionSeq}); please resubmit terminal"
                }
                val jobSessionId = job.sessionId ?: return@tx "Missing session for TERMINAL_TYPECHECK"
                val jobCardId = job.cardId ?: return@tx "Missing card for TERMINAL_TYPECHECK"
                val liveSession = sessions.lockForUpdate(jobSessionId)
                if (liveSession == null || !liveSession.state.isEditable()) return@tx "GENESIS session is no longer editable (${liveSession?.state})"
                val genesisCard = cards.findById(jobCardId) ?: return@tx "GENESIS card no longer exists"
                if (genesisCard.status.isTerminalComplete()) return@tx "GENESIS card is already completed"
                val curTerm = cards.findActiveTerminal(project.id)
                if (curTerm != null) {
                    return@tx "Project already has active TERMINAL card ${curTerm.code}"
                }
                val mainlineFiles = sourceStore.currentManifest(project.id)
                val specEntries = linkedMapOf<String, FileEntry>()
                for (sp in payload.specPaths) {
                    if (sp in mainlineFiles) {
                        return@tx "Spec file '$sp' already exists in mainline and cannot be overwritten"
                    }
                    val entry = job.manifestFiles[sp]
                        ?: return@tx "Missing verified spec blob in job manifest: $sp"
                    specEntries[sp] = entry
                }
                val termCode = allocateTerminalCode(project.id)
                val strippedOwned = payload.ownedPaths.filterNot { it.startsWith("notes/TERMINAL") && it.endsWith(".tex") }
                val cleanOwned = CardGraphValidator.validateOwnedImplPaths(strippedOwned, termCode, project.moduleRoot)

                if (specEntries.isNotEmpty()) {
                    sourceStore.commitDirectFiles(
                        projectId = project.id,
                        updatedTextFiles = emptyMap(),
                        copiedEntries = specEntries,
                        lockedProject = project,
                        currentFiles = mainlineFiles,
                    )
                }

                val initialTermStatus = if (project.config.requireTerminalApproval) CardStatus.PENDING_APPROVAL else CardStatus.READY
                cards.insertCard(
                    projectId = project.id,
                    code = termCode,
                    title = payload.title,
                    kind = CardKind.TERMINAL,
                    status = initialTermStatus,
                    priority = 1000,
                    description = payload.description,
                    dependsOn = listOf(genesisCard.code),
                    ownedPaths = cleanOwned,
                    targetCode = payload.targetCode,
                    splitDepth = 0,
                )

                val now = kotlinx.datetime.Clock.System.now()
                val completionDurationMs = (now - liveSession.createdAt).inWholeMilliseconds.coerceAtLeast(0L)
                workspaceManager.deleteWorkspace(jobSessionId)
                sessions.updateState(jobSessionId, SessionState.COMPLETED)
                cards.updateStatus(
                    id = genesisCard.id,
                    status = CardStatus.COMPLETED,
                    reviewSummary = payload.review,
                    completedByUserId = job.userId,
                    completedAt = now,
                    completionDurationMs = completionDurationMs,
                )
                projects.bumpStateVersion(project.id)
                cards.refreshBlockedToReady(project.id)
                logger.info("GENESIS completed and TERMINAL card '$termCode' created (status=$initialTermStatus) in project ${project.id}")
                null
            }
        }

        return null
    }

    /**
     * Cancels every active job belonging to [sessionId] inside an open transaction
     * and collects out-of-band worker cancel frames into [cancelEffects].
     */
    suspend fun cancelSessionJobsInTx(
        sessionId: SessionId,
        reason: String,
        cancelEffects: MutableList<CancelJobEffect>,
    ): Int {
        var count = 0
        for (j in jobs.listActiveBySession(sessionId)) {
            j.workerNodeId?.let { cancelEffects.add(CancelJobEffect(it, j.id.value)) }
            jobs.markFinished(j.id, JobState.CANCELLED, null, reason, buildSeedUsed = j.buildSeedUsed, logExcerpt = jobLogStore.readLogTail(j.id))
            count++
        }
        return count
    }

    /**
     * Called inside an active [SqlDatabase.tx] holding `projects.lockForUpdate(project.id)`
     * when a card's `INVALID_STATEMENT` streak reaches `project.config.invalidStatementThreshold`.
     */
    suspend fun handleInvalidThresholdInTx(
        project: ProjectRecord,
        card: CardRecord,
        actor: AuthUser,
        streak: Int,
        cancelEffects: MutableList<CancelJobEffect>,
    ): ThresholdRollbackOutcome {
        if (card.kind == CardKind.TERMINAL && !project.config.autoRollbackGenesis) {
            cards.updateStatus(card.id, CardStatus.NEEDS_HUMAN_REVIEW)
            cardFeedbacks.create(
                cardId = card.id,
                byUserId = actor.id,
                kind = FeedbackKind.ROLLBACK_NOTICE,
                reason = "TERMINAL_INVALID_THRESHOLD",
                message = "TERMINAL 卡片累计 $streak 次 INVALID_STATEMENT 报告，已转入 NEEDS_HUMAN_REVIEW 等待人工决定。",
            )
            return ThresholdRollbackOutcome(needsHumanReview = true)
        }
        if (card.kind == CardKind.TERMINAL && project.config.autoRollbackGenesis) {
            rollbackTerminalInTx(project, card, "Auto rollback from TERMINAL invalidation ($streak reports)", cancelEffects)
            return ThresholdRollbackOutcome(rollbackTriggered = true, revertedCardIds = listOf(card.code))
        }
        if (card.createdBySplitId != null) {
            val split = cardSplits.findById(card.createdBySplitId)
            if (split != null && split.status == SplitStatus.APPLIED) {
                val reverted = executeRollbackInTx(
                    project = project,
                    rootSplit = split,
                    triggerCard = card,
                    reason = "Child ${card.code} reached $streak INVALID_STATEMENT reports",
                    cancelEffects = cancelEffects,
                )
                return ThresholdRollbackOutcome(
                    rollbackTriggered = true,
                    rolledBackSplitId = split.id,
                    revertedCardIds = reverted,
                )
            }
        }
        cards.updateStatus(card.id, CardStatus.NEEDS_HUMAN_REVIEW)
        return ThresholdRollbackOutcome(needsHumanReview = true)
    }

    suspend fun dispatchCancelEffects(cancelEffects: List<CancelJobEffect>) {
        for (eff in cancelEffects) {
            runCatching { workerRegistry.cancelJob(eff.workerId, eff.jobId) }
        }
    }

    suspend fun rollbackTerminalToGenesis(
        project: ProjectRecord,
        terminalCard: CardRecord,
        reason: String,
    ) {
        val cancelEffects = mutableListOf<CancelJobEffect>()
        SqlDatabase.tx {
            val locked = projects.lockForUpdate(project.id) ?: return@tx
            val freshTerminal = cards.findById(terminalCard.id) ?: return@tx
            if (freshTerminal.status.isVoided()) return@tx
            rollbackTerminalInTx(locked, freshTerminal, reason, cancelEffects)
        }
        dispatchCancelEffects(cancelEffects)
        snapshotService.notifyChanged(project.id)
        snapshotService.notifyJobsChanged()
    }

    suspend fun adminRollbackSplit(
        projectId: ProjectId,
        splitId: SplitId,
        reason: String,
    ): List<String> {
        val cancelEffects = mutableListOf<CancelJobEffect>()
        val res = SqlDatabase.tx {
            val project = projects.lockForUpdate(projectId)
                ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val split = cardSplits.findById(splitId) ?: finishCall(HttpStatus.NotFound.subStatus("Split 记录不存在"))
            if (split.projectId != projectId) finishCall(HttpStatus.BadRequest)
            if (split.status != SplitStatus.APPLIED) {
                finishCall(HttpStatus.InvalidSessionState.subStatus("Split 状态为 ${split.status}，无法回退"))
            }
            val reverted = executeRollbackInTx(project, split, null, reason, cancelEffects)
            projects.bumpStateVersion(projectId)
            reverted
        }
        dispatchCancelEffects(cancelEffects)
        snapshotService.notifyChanged(projectId)
        snapshotService.notifyJobsChanged()
        return res
    }

    internal suspend fun rollbackTerminalInTx(
        project: ProjectRecord,
        terminalCard: CardRecord,
        reason: String,
        cancelEffects: MutableList<CancelJobEffect>,
    ) {
        val childSplits = cardSplits.listByParentCard(terminalCard.id)
            .filter { it.status == SplitStatus.APPLIED }
        for (sp in childSplits) {
            executeRollbackInTx(project, sp, null, "TERMINAL rolled back: $reason", cancelEffects)
        }
        sessions.findActiveByCard(terminalCard.id)?.let { cancelAndCloseSessionInTx(it, reason, cancelEffects) }
        cards.updateStatus(terminalCard.id, CardStatus.CANCELED, clearCompletion = true)
        val terminalTargetPath = terminalCard.targetPath
        if (!terminalTargetPath.isNullOrBlank()) {
            sourceStore.commitDirectFiles(
                projectId = project.id,
                updatedTextFiles = emptyMap(),
                deletedPaths = setOf(terminalTargetPath),
                regenerateImports = true,
                lockedProject = project,
            )
        }
        if (project.status == ProjectStatus.COMPLETED) {
            projects.updateProject(project.id, status = ProjectStatus.ACTIVE)
        } else {
            projects.bumpStateVersion(project.id)
        }
        cards.updateStatus(project.genesisCardId, CardStatus.READY, clearCompletion = true)
        propagateDeadOutgoingEdgesInTx(project, "TERMINAL rolled back: $reason", cancelEffects)
        cards.refreshBlockedToReady(project.id)
        cardFeedbacks.create(
            cardId = project.genesisCardId,
            byUserId = null,
            kind = FeedbackKind.ROLLBACK_NOTICE,
            reason = "TERMINAL_ROLLED_BACK",
            message = "终极卡 ${terminalCard.code} 已被撤销并退回 GENESIS: $reason",
        )
        logger.info("Rolled back TERMINAL card ${terminalCard.code} in project ${project.id} to GENESIS")
    }

    internal suspend fun cancelAndCloseSessionInTx(
        sess: SessionRecord,
        reason: String,
        cancelEffects: MutableList<CancelJobEffect>,
    ) {
        cancelSessionJobsInTx(sess.id, reason, cancelEffects)
        sessions.lockForUpdate(sess.id)
        workspaceManager.deleteWorkspace(sess.id)
        sessions.updateState(sess.id, SessionState.ROLLED_BACK, failureReason = reason)
    }

    /**
     * Fixed-point DAG propagation: any uncompleted, non-voided, non-GENESIS/non-TERMINAL card
     * with at least one outgoing edge (at least one card depends on it) whose outgoing targets
     * are ALL voided (`ERROR` or `CANCELED`) is marked `CANCELED` (closing any active session).
     * Repeats until convergence so multi-hop upstream chains also cascade cleanly.
     */
    internal suspend fun propagateDeadOutgoingEdgesInTx(
        project: ProjectRecord,
        reason: String,
        cancelEffects: MutableList<CancelJobEffect>,
    ): List<String> {
        val allCards = cards.listByProject(project.id)
        val statusByCode = allCards.associate { it.code to it.status }.toMutableMap()
        val cardByCode = allCards.associateBy { it.code }
        val dependentsByCode = hashMapOf<String, MutableList<String>>()
        for (c in allCards) {
            for (depCode in c.dependsOn) {
                if (depCode in cardByCode && depCode != c.code) {
                    dependentsByCode.getOrPut(depCode) { mutableListOf() }.add(c.code)
                }
            }
        }

        val propagatedCodes = mutableListOf<String>()
        var changed = true
        while (changed) {
            changed = false
            for (c in allCards) {
                if (c.kind == CardKind.GENESIS || c.kind == CardKind.TERMINAL) continue
                val curStatus = statusByCode[c.code] ?: continue
                if (curStatus.isTerminalComplete() || curStatus.isVoided()) continue
                val outgoing = dependentsByCode[c.code]
                if (outgoing.isNullOrEmpty()) continue
                if (outgoing.all { depTarget -> statusByCode[depTarget]?.isVoided() == true }) {
                    sessions.findActiveByCard(c.id)?.let {
                        cancelAndCloseSessionInTx(it, "All outgoing dependents voided: $reason", cancelEffects)
                    }
                    cards.updateStatus(c.id, CardStatus.CANCELED, clearCompletion = true)
                    cardFeedbacks.create(
                        cardId = c.id,
                        byUserId = null,
                        kind = FeedbackKind.ROLLBACK_NOTICE,
                        reason = "OUTGOING_ALL_VOIDED",
                        message = "该卡片的全部下游依赖方 (${outgoing.distinct().joinToString(", ")}) 均已处于 ERROR / CANCELED 状态，本卡自动标记为 CANCELED：$reason",
                    )
                    statusByCode[c.code] = CardStatus.CANCELED
                    propagatedCodes.add(c.code)
                    changed = true
                }
            }
        }
        return propagatedCodes
    }

    internal suspend fun executeRollbackInTx(
        project: ProjectRecord,
        rootSplit: CardSplitRecord,
        triggerCard: CardRecord?,
        reason: String,
        cancelEffects: MutableList<CancelJobEffect>,
    ): List<String> {
        val allProjectSplits = cardSplits.listByProject(project.id).filter { it.status == SplitStatus.APPLIED }
        val allProjectCardsList = cards.listByProject(project.id)
        val allProjectCards = allProjectCardsList.associateBy { it.id.value }
        val childrenBySplit = allProjectCardsList.groupBy { it.createdBySplitId }

        val splitsToRollback = linkedMapOf<SplitId, CardSplitRecord>()
        val queue = ArrayDeque<CardSplitRecord>()
        queue.addLast(rootSplit)
        splitsToRollback[rootSplit.id] = rootSplit

        val allAffectedCardIds = linkedSetOf<String>()
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            for (child in childrenBySplit[cur.id].orEmpty()) {
                val cid = child.id.value
                allAffectedCardIds.add(cid)
                if (!child.status.isTerminalComplete()) {
                    for (sub in allProjectSplits) {
                        if (sub.parentCardId.value == cid && sub.id !in splitsToRollback) {
                            splitsToRollback[sub.id] = sub
                            queue.addLast(sub)
                        }
                    }
                }
            }
        }

        val preservedCompleted = mutableListOf<String>()
        val errorCodes = mutableListOf<String>()
        val canceledCodes = mutableListOf<String>()
        val evidenceSummary = StringBuilder()

        for (cid in allAffectedCardIds) {
            val c = allProjectCards[cid] ?: continue
            if (c.status.isTerminalComplete()) {
                preservedCompleted.add(c.code)
                continue
            }
            if (!c.status.isVoided()) {
                sessions.findActiveByCard(c.id)?.let {
                    cancelAndCloseSessionInTx(it, "Split canceled: $reason", cancelEffects)
                }
                val nextStatus = if (triggerCard != null && c.id == triggerCard.id) {
                    errorCodes.add(c.code)
                    CardStatus.ERROR
                } else {
                    canceledCodes.add(c.code)
                    CardStatus.CANCELED
                }
                cards.updateStatus(c.id, nextStatus, clearCompletion = true)
                for (fb in cardFeedbacks.listUnresolvedInvalidForCard(c.id)) {
                    evidenceSummary.append("- [${c.code} / ${c.title}] ${fb.message.take(1000)}\n")
                }
            }
        }

        for (sp in splitsToRollback.values) {
            cardSplits.markRolledBack(sp.id)
            sp.sessionId?.let { splitSessionId ->
                sessions.lockForUpdate(splitSessionId)?.let { splitSess ->
                    if (splitSess.state == SessionState.COMPLETED) {
                        sessions.updateState(
                            id = splitSessionId,
                            state = SessionState.ROLLED_BACK,
                            failureReason = "拆卡 ${sp.id} 已回滚：$reason",
                        )
                    }
                }
            }
        }

        val parentCard = allProjectCards[rootSplit.parentCardId.value] ?: cards.findById(rootSplit.parentCardId)
        if (parentCard != null) {
            val notice = buildString {
                appendLine("拆卡 ${rootSplit.id} 触发错误终结: $reason")
                if (errorCodes.isNotEmpty()) appendLine("错误子卡 (ERROR): ${errorCodes.joinToString(", ")}")
                if (canceledCodes.isNotEmpty()) appendLine("已取消的同次拆卡未完成子卡 (CANCELED): ${canceledCodes.joinToString(", ")}")
                if (preservedCompleted.isNotEmpty()) {
                    appendLine("已保留的已完成兄弟子卡 (COMPLETED): ${preservedCompleted.joinToString(", ")} (主线代码仍可正常引用)")
                }
                if (evidenceSummary.isNotEmpty()) {
                    appendLine("汇总的无效声明/反馈依据:")
                    append(evidenceSummary.toString())
                }
                appendLine("提示：可通过 vl.sh card <子卡CODE> 或 vl.sh doc src/Targets/<子卡CODE>.lean 查看失败子卡的完整目标契约与反例，避免重复拆出不可证子卡。")
            }
            cardFeedbacks.create(
                cardId = parentCard.id,
                byUserId = null,
                kind = FeedbackKind.ROLLBACK_NOTICE,
                reason = "SPLIT_ROLLED_BACK",
                message = notice.trim(),
            )
        }

        // Propagate CANCELED upstream to any uncompleted card whose outgoing dependents are all ERROR/CANCELED.
        val propagatedCodes = propagateDeadOutgoingEdgesInTx(project, reason, cancelEffects)
        // Rule 2: COMPLETED / ERROR / CANCELED all satisfy dependsOn; refreshing automatically unlocks parentCard to READY.
        cards.refreshBlockedToReady(project.id)
        val affectedCodes = (errorCodes + canceledCodes + propagatedCodes).distinct()
        logger.info("Finalized failed split ${rootSplit.id} on ${rootSplit.parentCardId}: error=$errorCodes canceled=$canceledCodes propagated=$propagatedCodes preserved=$preservedCompleted")
        return affectedCodes
    }
}
