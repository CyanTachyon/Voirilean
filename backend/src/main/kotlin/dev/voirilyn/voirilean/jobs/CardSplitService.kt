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
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.HttpStatus
import kotlinx.serialization.encodeToString

data class CancelJobEffect(val workerId: WorkerNodeId, val jobId: String, val reason: String)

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
                dataJson.decodeFromString<PendingSplitPayload>(raw).req.stubFiles.keys.toList()
            }.getOrDefault(emptyList())
            JobKind.TERMINAL_TYPECHECK -> runCatching {
                dataJson.decodeFromString<PendingTerminalPayload>(raw).req.stubFiles.keys.toList()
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
        card: CardRecord,
        user: AuthUser,
        jobId: JobId,
        kind: JobKind,
        splitId: SplitId?,
        mainlineFiles: Map<String, FileEntry>,
        specFiles: Map<String, String>,
        stubFiles: Map<String, String>,
        targetFiles: Map<String, String>,
        payloadStr: String,
        hasReadyWorker: (String) -> Boolean,
        beforeJobCreate: (suspend () -> Unit)? = null,
    ): String? {
        val mergedFiles = SourceStore.filterLeanBuildFiles(mainlineFiles).toMutableMap()
        for ((p, c) in specFiles) mergedFiles[p] = sourceStore.putObjectBytes(c.toByteArray(Charsets.UTF_8))
        for ((p, c) in stubFiles) mergedFiles[p] = sourceStore.putObjectBytes(c.toByteArray(Charsets.UTF_8))
        for ((p, c) in targetFiles) mergedFiles[p] = sourceStore.putObjectBytes(c.toByteArray(Charsets.UTF_8))
        LeanImportsGenerator.regenerateImports(mergedFiles, jobConfig.allowedAxioms, sourceStore)

        jobLogStore.ensureLogFile(jobId)
        SqlDatabase.tx {
            beforeJobCreate?.invoke()
            jobs.create(
                id = jobId,
                projectId = project.id,
                sessionId = session.id,
                cardId = card.id,
                userId = user.id,
                splitId = splitId,
                kind = kind,
                targetPaths = targetFiles.keys.toList(),
                manifestFiles = mergedFiles,
                payloadJson = payloadStr,
            )
        }
        snapshotService.notifyJobsChanged()
        return if (!hasReadyWorker(project.runtimeEnvHash)) {
            val label = if (kind == JobKind.SPLIT_TYPECHECK) "SPLIT_TYPECHECK" else "TERMINAL 预检"
            "当前无匹配环境 (${project.leanToolchain}) 的在线 Worker，$label 已进入等待队列。"
        } else null
    }

    suspend fun submitSplit(
        user: AuthUser,
        session: SessionRecord,
        req: SplitCardRequest,
        hasReadyWorker: (String) -> Boolean,
    ): SplitCardResponse {
        if (!user.permission.isAdmin() && !user.canSplitCard) {
            finishCall(HttpStatus.Forbidden.subStatus("当前用户未获授权拆卡 (canSplitCard=false)"))
        }
        if (!session.state.isEditable()) {
            finishCall(HttpStatus.InvalidSessionState.subStatus("当前会话状态 (${session.state}) 不允许拆卡"))
        }
        if (jobs.listActiveBySession(session.id).isNotEmpty()) {
            finishCall(HttpStatus.JobInFlight.subStatus("请等待当前进行中的作业完成后再拆卡"))
        }

        val project = projects.findById(session.projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        val parentCard = cards.findById(session.cardId) ?: finishCall(HttpStatus.NotFound.subStatus("父任务卡不存在"))
        if (parentCard.kind == CardKind.GENESIS && project.terminalCardId != null) {
            val existingTerm = cards.findById(project.terminalCardId)
            if (existingTerm != null && !existingTerm.status.isVoided()) {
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

        val splitId = SplitId.random()
        val jobId = JobId.random()
        val childIds = validated.children.map { CardId.of(project.id, it.code).value }
        val normalizedReq = req.copy(
            children = validated.children,
            rewireParentDependsOn = validated.rewireParentDependsOn,
            specFiles = validated.normalizedSpecFiles,
            stubFiles = validated.normalizedStubFiles,
        )
        val targetFiles = validated.children.associate { "src/Targets/${it.code}.lean" to it.targetCode }
        val payloadStr = dataJson.encodeToString(
            PendingSplitPayload(splitId, project.id, parentCard.id, session.id, user.id, normalizedReq)
        )
        val warn = enqueueTypecheckJob(
            project = project,
            session = session,
            card = parentCard,
            user = user,
            jobId = jobId,
            kind = JobKind.SPLIT_TYPECHECK,
            splitId = splitId,
            mainlineFiles = mainlineFiles,
            specFiles = validated.normalizedSpecFiles,
            stubFiles = validated.normalizedStubFiles,
            targetFiles = targetFiles,
            payloadStr = payloadStr,
            hasReadyWorker = hasReadyWorker,
        ) {
            cardSplits.create(
                id = splitId,
                projectId = project.id,
                parentCardId = parentCard.id,
                childCardIds = childIds,
                parentPrevDependsOn = parentCard.dependsOn,
                status = SplitStatus.PENDING_TYPECHECK,
            )
        }

        return SplitCardResponse(
            splitId = splitId,
            parentCardId = parentCard.id,
            status = SplitStatus.PENDING_TYPECHECK,
            typecheckJobId = jobId,
            childCardCodes = validated.children.map { it.code },
            warning = warn,
            message = "SPLIT_TYPECHECK 已入队，通过后将自动写入 Specs 并生成 ${validated.children.size} 张子卡。",
        )
    }

    suspend fun submitTerminal(
        user: AuthUser,
        session: SessionRecord,
        req: SubmitTerminalRequest,
        hasReadyWorker: (String) -> Boolean,
    ): SubmitTerminalResponse {
        if (!session.state.isEditable()) {
            finishCall(HttpStatus.InvalidSessionState.subStatus("当前会话状态 (${session.state}) 不允许提交终极 Card"))
        }
        if (!sessionConfig.allowConcurrentJobsPerSession && jobs.listActiveBySession(session.id).isNotEmpty()) {
            finishCall(HttpStatus.JobInFlight.subStatus("当前会话已有未完成的作业"))
        }
        val project = projects.findById(session.projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        val card = cards.findById(session.cardId) ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))
        if (card.kind != CardKind.GENESIS) {
            finishCall(HttpStatus.BadRequest.subStatus("只有 GENESIS 卡片允许调用 submit_terminal"))
        }
        if (project.terminalCardId != null) {
            val existingTerm = cards.findById(project.terminalCardId)
            if (existingTerm != null && !existingTerm.status.isVoided()) {
                finishCall(HttpStatus.CardUnavailable.subStatus("项目已存在活跃的 TERMINAL 卡片 (${existingTerm.code})"))
            }
        }
        if (req.targetCode.isBlank()) {
            finishCall(HttpStatus.BadRequest.subStatus("TERMINAL 卡片必须提供 Lean targetCode"))
        }
        val targetScan = SourceChecks.scanTexts(mapOf("src/Targets/TERMINAL.lean" to req.targetCode), jobConfig.forbiddenTokens)
        if (!targetScan.passed) {
            val v = targetScan.violations.first()
            finishCall(HttpStatus.BadRequest.subStatus("TERMINAL targetCode 禁止包含 '${v.token}' (line ${v.line})"))
        }
        val cleanOwned = runCatching { CardGraphValidator.validateOwnedImplPaths(req.ownedPaths, "TERMINAL") }
            .getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "ownedPaths 不合法")) }

        val mainline = sourceStore.currentManifest(project.id)
        val normSpecs = linkedMapOf<String, String>()
        for ((rawPath, content) in req.specFiles) {
            val norm = FileUtils.normalizeRelativePath(rawPath)
            if (!norm.startsWith("src/Specs/") || !norm.endsWith(".lean")) {
                finishCall(HttpStatus.BadRequest.subStatus("Spec 文件必须位于 src/Specs/*.lean: $norm"))
            }
            if (norm in mainline) {
                finishCall(HttpStatus.BadRequest.subStatus("Spec 文件已存在于主线且不可覆盖: $norm"))
            }
            val scan = SourceChecks.scanTexts(mapOf(norm to content), jobConfig.forbiddenTokens)
            if (!scan.passed) {
                val v = scan.violations.first()
                finishCall(HttpStatus.BadRequest.subStatus("Spec '$norm' 禁止包含 '${v.token}' (line ${v.line})"))
            }
            normSpecs[norm] = content
        }
        val normStubs = linkedMapOf<String, String>()
        for ((rawPath, content) in req.stubFiles) {
            val norm = FileUtils.normalizeRelativePath(rawPath)
            if (!norm.startsWith("src/Impl/") || !norm.endsWith(".lean")) {
                finishCall(HttpStatus.BadRequest.subStatus("Stub 文件必须位于 src/Impl/*.lean: $norm"))
            }
            normStubs[norm] = content
        }

        val jobId = JobId.random()
        val cleanReq = req.copy(ownedPaths = cleanOwned, specFiles = normSpecs, stubFiles = normStubs)
        val payloadStr = dataJson.encodeToString(
            PendingTerminalPayload(jobId, project.id, card.id, session.id, user.id, cleanReq)
        )
        val warn = enqueueTypecheckJob(
            project = project,
            session = session,
            card = card,
            user = user,
            jobId = jobId,
            kind = JobKind.TERMINAL_TYPECHECK,
            splitId = null,
            mainlineFiles = mainline,
            specFiles = normSpecs,
            stubFiles = normStubs,
            targetFiles = mapOf("src/Targets/TERMINAL.lean" to req.targetCode),
            payloadStr = payloadStr,
            hasReadyWorker = hasReadyWorker,
        )

        val plannedTermCode = allocateTerminalCode(project.id)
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
     * Never throws after marking split failed, so `cardSplits.markFailed` always commits cleanly.
     * Returns `null` when handled cleanly, or an error message if post-typecheck validation failed.
     */
    suspend fun applyTypecheckResult(job: JobRecord, passed: Boolean, failureReason: String?): String? {
        val rawPayload = job.payloadJson ?: return null

        if (job.kind == JobKind.SPLIT_TYPECHECK) {
            val spId = job.splitId ?: return null
            if (!passed) {
                SqlDatabase.tx {
                    cardSplits.markFailed(spId)
                    projects.bumpStateVersion(job.projectId)
                }
                return null
            }
            val payload = dataJson.decodeFromString<PendingSplitPayload>(rawPayload)
            return SqlDatabase.tx {
                suspend fun failSplit(reason: String): String {
                    cardSplits.markFailed(spId)
                    projects.bumpStateVersion(payload.projectId)
                    return reason
                }
                val project = projects.lockForUpdate(payload.projectId) ?: return@tx "Project no longer exists"
                val liveSession = sessions.findById(payload.sessionId)
                if (liveSession == null || !liveSession.state.isActive()) {
                    return@tx failSplit("Splitting session is no longer active")
                }
                val parentCard = cards.findById(payload.parentCardId) ?: return@tx failSplit("Parent card no longer exists")
                val allCards = cards.listByProject(project.id)
                val mainlineFiles = sourceStore.currentManifest(project.id)
                val validated = runCatching {
                    CardGraphValidator.validateSplit(project, parentCard, allCards, mainlineFiles.keys, payload.req)
                }.getOrElse { e ->
                    return@tx failSplit("Post-typecheck revalidation failed: ${e.message}")
                }

                val revId = if (validated.normalizedSpecFiles.isNotEmpty()) {
                    sourceStore.commitDirectFiles(
                        projectId = project.id,
                        updatedTextFiles = validated.normalizedSpecFiles,
                        cardId = parentCard.id,
                        sessionId = payload.sessionId,
                        authorUserId = payload.userId,
                        summary = "Publish Specs for split of ${parentCard.code} (${validated.normalizedSpecFiles.size} files)",
                    ).id
                } else null

                val existingCompletedCodes = allCards.filter { it.status.isTerminalComplete() }.map { it.code }.toSet()
                for (child in validated.children) {
                    val childStatus = if (child.dependsOn.all { it in existingCompletedCodes }) CardStatus.READY else CardStatus.BLOCKED
                    cards.insertCard(
                        projectId = project.id,
                        code = child.code,
                        title = child.title,
                        kind = child.kind,
                        groupCode = child.groupCode,
                        status = childStatus,
                        priority = child.priority,
                        scope = child.scope,
                        description = child.description,
                        dependsOn = child.dependsOn,
                        ownedPaths = child.ownedPaths,
                        deliverables = child.ownedPaths.filter {
                            it.startsWith("src/Impl/") || (child.kind == CardKind.SPEC && it.startsWith("src/Specs/"))
                        },
                        targetPath = "src/Targets/${child.code}.lean",
                        targetCode = child.targetCode,
                        splitDepth = parentCard.splitDepth + 1,
                        createdBySplitId = spId,
                        createdBy = payload.userId,
                    )
                }

                workspaceManager.deleteWorkspace(payload.sessionId)
                sessions.updateState(payload.sessionId, SessionState.COMPLETED, publishedRevisionId = revId, finished = true)
                cards.updateAfterSplit(parentCard.id, validated.rewireParentDependsOn, CardStatus.BLOCKED)
                cards.refreshBlockedToReady(project.id)
                cardSplits.markApplied(spId)
                projects.bumpStateVersion(project.id)
                logger.info("Applied split $spId on ${parentCard.code}: ${validated.children.map { it.code }}")
                null
            }
        }

        if (job.kind == JobKind.TERMINAL_TYPECHECK) {
            if (!passed) return null
            val payload = dataJson.decodeFromString<PendingTerminalPayload>(rawPayload)
            return SqlDatabase.tx {
                val project = projects.lockForUpdate(payload.projectId) ?: return@tx "Project no longer exists"
                val liveSession = sessions.findById(payload.sessionId)
                if (liveSession == null || !liveSession.state.isActive()) return@tx "GENESIS session is no longer active"
                val genesisCard = cards.findById(payload.genesisCardId) ?: return@tx "GENESIS card no longer exists"
                if (genesisCard.status.isTerminalComplete()) return@tx "GENESIS card is already completed"
                if (project.terminalCardId != null) {
                    val curTerm = cards.findById(project.terminalCardId)
                    if (curTerm != null && !curTerm.status.isVoided()) {
                        return@tx "Project already has active TERMINAL card ${curTerm.code}"
                    }
                }
                val req = payload.req
                val termCode = allocateTerminalCode(project.id)
                val strippedOwned = req.ownedPaths.filterNot { it.startsWith("notes/TERMINAL") && it.endsWith(".tex") }
                val cleanOwned = CardGraphValidator.validateOwnedImplPaths(strippedOwned, termCode)

                val revId = if (req.specFiles.isNotEmpty()) {
                    sourceStore.commitDirectFiles(
                        projectId = project.id,
                        updatedTextFiles = req.specFiles,
                        cardId = genesisCard.id,
                        sessionId = payload.sessionId,
                        authorUserId = payload.userId,
                        summary = "Publish TERMINAL Specs for project ${project.slug}",
                    ).id
                } else {
                    sourceStore.currentRevision(project.id).id
                }

                val initialTermStatus = if (project.config.requireTerminalApproval) CardStatus.PENDING_APPROVAL else CardStatus.READY
                val termCard = cards.insertCard(
                    projectId = project.id,
                    code = termCode,
                    title = req.title,
                    kind = CardKind.TERMINAL,
                    groupCode = "ROOT",
                    status = initialTermStatus,
                    priority = 1000,
                    scope = "Project Terminal Formalization Goal",
                    description = req.description,
                    dependsOn = listOf(genesisCard.code),
                    ownedPaths = cleanOwned,
                    deliverables = cleanOwned.filter { it.startsWith("src/Impl/") },
                    targetPath = "src/Targets/$termCode.lean",
                    targetCode = req.targetCode,
                    splitDepth = 0,
                    createdBy = payload.userId,
                )

                workspaceManager.deleteWorkspace(payload.sessionId)
                sessions.updateState(payload.sessionId, SessionState.COMPLETED, publishedRevisionId = revId, finished = true)
                cards.updateStatus(genesisCard.id, CardStatus.COMPLETED, reviewSummary = req.review, resultRevisionId = revId)
                projects.updateProject(project.id, terminalCardId = termCard.id)
                cards.refreshBlockedToReady(project.id)
                logger.info("GENESIS completed and TERMINAL card '$termCode' created (status=$initialTermStatus) in project ${project.id}")
                null
            }
        }

        return null
    }

    /**
     * Cancels every active job belonging to [sessionId] inside an open transaction, marks pending
     * `SPLIT_TYPECHECK` records failed, and collects out-of-band worker cancel frames into [cancelEffects].
     */
    suspend fun cancelSessionJobsInTx(
        sessionId: SessionId,
        reason: String,
        cancelEffects: MutableList<CancelJobEffect>,
    ): Int {
        var count = 0
        for (j in jobs.listActiveBySession(sessionId)) {
            j.workerNodeId?.let { cancelEffects.add(CancelJobEffect(it, j.id.value, reason)) }
            jobs.markFinished(j.id, JobState.CANCELLED, null, reason, buildSeedUsed = j.buildSeedUsed, logExcerpt = j.logExcerpt)
            if (j.kind == JobKind.SPLIT_TYPECHECK && j.splitId != null) {
                runCatching { cardSplits.markFailed(j.splitId) }
            }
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
                projectId = project.id,
                cardId = card.id,
                byUserId = actor.id,
                splitId = null,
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

    suspend fun rollbackTerminalToGenesis(
        project: ProjectRecord,
        terminalCard: CardRecord,
        reason: String,
    ) {
        val cancelEffects = mutableListOf<CancelJobEffect>()
        SqlDatabase.tx {
            val locked = projects.lockForUpdate(project.id) ?: return@tx
            rollbackTerminalInTx(locked, terminalCard, reason, cancelEffects)
        }
        for (eff in cancelEffects) {
            runCatching { workerRegistry.sendCancel(eff.workerId, eff.jobId, eff.reason) }
        }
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
        for (eff in cancelEffects) {
            runCatching { workerRegistry.sendCancel(eff.workerId, eff.jobId, eff.reason) }
        }
        snapshotService.notifyChanged(projectId)
        snapshotService.notifyJobsChanged()
        return res
    }

    private suspend fun rollbackTerminalInTx(
        project: ProjectRecord,
        terminalCard: CardRecord,
        reason: String,
        cancelEffects: MutableList<CancelJobEffect>,
    ) {
        val childSplits = cardSplits.listByProject(project.id)
            .filter { it.status == SplitStatus.APPLIED && it.parentCardId == terminalCard.id }
        for (sp in childSplits) {
            executeRollbackInTx(project, sp, null, "TERMINAL rolled back: $reason", cancelEffects, allowActiveParent = true)
        }
        sessions.findActiveByCard(terminalCard.id)?.let { cancelAndCloseSessionInTx(it, reason, cancelEffects) }
        cards.markRolledBack(terminalCard.id)
        cardFeedbacks.markResolvedForCard(terminalCard.id)
        projects.updateProject(project.id, status = ProjectStatus.ACTIVE, clearTerminalCard = true)
        project.genesisCardId?.let { genesisId ->
            cards.updateStatus(genesisId, CardStatus.READY)
            cardFeedbacks.create(
                projectId = project.id,
                cardId = genesisId,
                byUserId = null,
                splitId = null,
                kind = FeedbackKind.ROLLBACK_NOTICE,
                reason = "TERMINAL_ROLLED_BACK",
                message = "终极卡 ${terminalCard.code} 已被撤销并退回 GENESIS: $reason",
            )
        }
        logger.info("Rolled back TERMINAL card ${terminalCard.code} in project ${project.id} to GENESIS")
    }

    private suspend fun cancelAndCloseSessionInTx(
        sess: SessionRecord,
        reason: String,
        cancelEffects: MutableList<CancelJobEffect>,
    ) {
        cancelSessionJobsInTx(sess.id, reason, cancelEffects)
        workspaceManager.deleteWorkspace(sess.id)
        sessions.updateState(sess.id, SessionState.ROLLED_BACK, failureReason = reason, finished = true)
    }

    private suspend fun executeRollbackInTx(
        project: ProjectRecord,
        rootSplit: CardSplitRecord,
        triggerCard: CardRecord?,
        reason: String,
        cancelEffects: MutableList<CancelJobEffect>,
        allowActiveParent: Boolean = false,
    ): List<String> {
        val parentBefore = cards.findById(rootSplit.parentCardId)
        if (parentBefore != null && !allowActiveParent) {
            if (parentBefore.status.isTerminalComplete()) {
                finishCall(HttpStatus.Conflict.subStatus("父卡 ${parentBefore.code} 已完成集成，无法回退该拆卡"))
            }
            if (sessions.findActiveByCard(parentBefore.id) != null) {
                finishCall(HttpStatus.Conflict.subStatus("父卡 ${parentBefore.code} 当前存在活跃会话，请先关闭后再回退"))
            }
        }
        val allProjectSplits = cardSplits.listByProject(project.id).filter { it.status == SplitStatus.APPLIED }
        val allProjectCards = cards.listByProject(project.id).associateBy { it.id.value }

        val splitsToRollback = linkedMapOf<SplitId, CardSplitRecord>()
        val queue = ArrayDeque<CardSplitRecord>()
        queue.addLast(rootSplit)
        splitsToRollback[rootSplit.id] = rootSplit

        val allAffectedCardIds = linkedSetOf<String>()
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            for (cid in cur.childCardIds) {
                allAffectedCardIds.add(cid)
                for (sub in allProjectSplits) {
                    if (sub.parentCardId.value == cid && sub.id !in splitsToRollback) {
                        splitsToRollback[sub.id] = sub
                        queue.addLast(sub)
                    }
                }
            }
        }

        val preservedCompleted = mutableListOf<String>()
        val revertedCodes = mutableListOf<String>()
        val evidenceSummary = StringBuilder()

        for (cid in allAffectedCardIds) {
            val c = allProjectCards[cid] ?: continue
            if (c.status.isTerminalComplete()) {
                preservedCompleted.add(c.code)
                continue
            }
            if (!c.status.isVoided()) {
                sessions.findActiveByCard(c.id)?.let {
                    cancelAndCloseSessionInTx(it, "Split rolled back: $reason", cancelEffects)
                }
                cards.markRolledBack(c.id)
                revertedCodes.add(c.code)
                for (fb in cardFeedbacks.listUnresolvedInvalidForCard(c.id)) {
                    evidenceSummary.append("- [${c.code}] ${fb.message.take(240)}\n")
                }
                cardFeedbacks.markResolvedForCard(c.id)
            }
        }

        for (sp in splitsToRollback.values) cardSplits.markRolledBack(sp.id)

        val parentCard = cards.findById(rootSplit.parentCardId)
        if (parentCard != null) {
            val activeCardsNow = cards.listByProject(project.id).filter { !it.status.isVoided() }.associateBy { it.code }
            val restoredDeps = rootSplit.parentPrevDependsOn
                .map { CardId(it).cardCode() }
                .filter { it in activeCardsNow }
            val depsDone = restoredDeps.all { activeCardsNow[it]?.status?.isTerminalComplete() == true }
            cards.updateAfterSplit(parentCard.id, restoredDeps, if (depsDone) CardStatus.READY else CardStatus.BLOCKED)

            val notice = buildString {
                appendLine("拆卡 ${rootSplit.id} 已自动回退: $reason")
                if (triggerCard != null) appendLine("触发子卡: ${triggerCard.code}")
                if (revertedCodes.isNotEmpty()) appendLine("已作废未完成子卡: ${revertedCodes.joinToString(", ")}")
                if (preservedCompleted.isNotEmpty()) {
                    appendLine("已保留已完成并集成的兄弟子卡: ${preservedCompleted.joinToString(", ")} (主线代码仍可正常引用)")
                }
                if (evidenceSummary.isNotEmpty()) {
                    appendLine("汇总的无效声明/反馈依据:")
                    append(evidenceSummary.toString())
                }
            }
            cardFeedbacks.create(
                projectId = project.id,
                cardId = parentCard.id,
                byUserId = triggerCard?.createdBy,
                splitId = rootSplit.id,
                kind = FeedbackKind.ROLLBACK_NOTICE,
                reason = "SPLIT_ROLLED_BACK",
                message = notice.trim(),
            )
        }

        cards.refreshBlockedToReady(project.id)
        logger.info("Rolled back split ${rootSplit.id} on ${rootSplit.parentCardId}: reverted=$revertedCodes preserved=$preservedCompleted")
        return revertedCodes
    }
}
