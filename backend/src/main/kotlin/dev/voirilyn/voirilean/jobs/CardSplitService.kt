package dev.voirilyn.voirilean.jobs

import dev.voirilyn.voirilean.config.jobConfig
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
import dev.voirilyn.voirilean.utils.HttpStatus
import kotlinx.datetime.Clock
import kotlinx.serialization.encodeToString

data class CancelJobEffect(val jobId: JobId, val workerId: WorkerNodeId?)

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
    private val gitMirrorService: GitMirrorService,
    private val buildArtifactStore: BuildArtifactStore,
    private val progressTracker: JobAttemptProgressTracker,
) {
    private val logger = VoirileanLogger.getLogger<CardSplitService>()

    @Volatile var onTryTriggerDominoesInTx: (suspend (ProjectRecord, MutableList<JobId>) -> Unit)? = null
    @Volatile var onFinalizeDominoJobs: (suspend (ProjectId, List<JobId>) -> Unit)? = null

    /** Extracts incremental typecheck overlay files and allowed temporary stub paths from `jobs.payload_json`. */
    fun typecheckOverlayAndStubs(job: JobRecord): Pair<Map<String, FileEntry>, List<String>> {
        val raw = job.payloadJson ?: return emptyMap<String, FileEntry>() to emptyList()
        return when (job.kind) {
            JobKind.SPLIT_TYPECHECK -> runCatching { dataJson.decodeFromString<PendingSplitPayload>(raw) }.getOrNull()?.let { it.overlayFiles to it.stubPaths }
            JobKind.TERMINAL_TYPECHECK -> runCatching { dataJson.decodeFromString<PendingTerminalPayload>(raw) }.getOrNull()?.let { it.overlayFiles to it.stubPaths }
            JobKind.REFUTATION_CHECK -> runCatching { dataJson.decodeFromString<PendingRefutationPayload>(raw) }.getOrNull()?.let { it.overlayFiles to it.stubPaths }
            else -> null
        } ?: (emptyMap<String, FileEntry>() to emptyList())
    }

    private suspend fun allocateTerminalCode(projectId: ProjectId): String {
        if (cards.findByProjectAndCode(projectId, "TERMINAL") == null) return "TERMINAL"
        var idx = 2
        while (cards.findByProjectAndCode(projectId, "TERMINAL-$idx") != null) idx++
        return "TERMINAL-$idx"
    }

    private suspend fun requireEditableSplitContext(session: SessionRecord, action: String): Pair<ProjectRecord, CardRecord> {
        if (!session.state.isActive()) {
            finishCall(HttpStatus.InvalidSessionState.subStatus("当前会话状态 (${session.state}) 不允许$action"))
        }
        val project = projects.findById(session.projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        if (project.status == ProjectStatus.ARCHIVED) {
            finishCall(HttpStatus.CardUnavailable.subStatus("项目已归档，禁止$action"))
        }
        val card = cards.findById(session.cardId) ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))
        return project to card
    }

    internal data class SessionJobSpec<T>(
        val targetPaths: List<String> = emptyList(),
        val payloadJson: String? = null,
        val autoDomino: Boolean = false,
        val extra: T,
    )

    internal data class EnqueuedSessionJob<T>(val project: ProjectRecord, val job: CreatedJobInfo, val extra: T, val warning: String?)

    internal suspend fun <T> enqueueSessionJob(
        projectId: ProjectId, sessionId: SessionId, kind: JobKind, actionLabel: String,
        jobId: JobId = JobId.random(), allowArchivedProject: Boolean = false, allowConcurrentJobs: Boolean = false,
        prepareInTx: suspend (ProjectRecord, SessionRecord) -> SessionJobSpec<T>,
    ): EnqueuedSessionJob<T> {
        val (lockedProject, rec, extra) = SqlDatabase.tx {
            val lockedProject = projects.lockForUpdate(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            if (!allowArchivedProject && lockedProject.status == ProjectStatus.ARCHIVED) {
                finishCall(HttpStatus.CardUnavailable.subStatus("项目已归档，禁止$actionLabel"))
            }
            val freshSess = sessions.lockForUpdate(sessionId) ?: finishCall(HttpStatus.NotFound.subStatus("会话不存在"))
            if (!freshSess.state.isActive()) finishCall(HttpStatus.InvalidSessionState.subStatus("当前会话状态 (${freshSess.state}) 不允许$actionLabel"))
            if (!allowConcurrentJobs && jobs.hasActiveBySession(freshSess.id)) finishCall(HttpStatus.JobInFlight.subStatus("当前会话已有进行中的作业"))
            val spec = prepareInTx(lockedProject, freshSess)
            val created = jobs.create(
                id = jobId, projectId = lockedProject.id, sessionId = freshSess.id,
                kind = kind, targetPaths = spec.targetPaths, payloadJson = spec.payloadJson, autoDomino = spec.autoDomino,
            )
            Triple(lockedProject, created, spec.extra)
        }
        jobLogStore.ensureLogFile(jobId)
        snapshotService.notifyJobsChanged()
        val warning = if (!workerRegistry.hasOnlineReadyWorker(lockedProject.runtimeEnvHash, kind)) when (kind) {
            JobKind.ACCEPTANCE -> "当前无匹配环境 (${lockedProject.leanToolchain}) 且授权验收的在线 Worker，验收作业已排队等待。"
            JobKind.SPLIT_TYPECHECK, JobKind.TERMINAL_TYPECHECK, JobKind.REFUTATION_CHECK ->
                "当前无匹配环境 (${lockedProject.leanToolchain}) 且授权预检的在线受信任节点 (trusted & allowTypecheck)，${if (kind == JobKind.TERMINAL_TYPECHECK) "TERMINAL 预检" else kind.name} 已进入等待队列。"
            else -> "当前无匹配环境 (${lockedProject.leanToolchain}) 的在线 Worker，诊断任务已进入排队等待。"
        } else null
        return EnqueuedSessionJob(lockedProject, rec, extra, warning)
    }

    private suspend fun enqueueTypecheckJob(
        project: ProjectRecord, session: SessionRecord, jobId: JobId, kind: JobKind,
        specFiles: Map<String, String>, stubFiles: Map<String, String>,
        targetFiles: Map<String, String>, extraFiles: Map<String, String> = emptyMap(),
        encodePayload: (Map<String, FileEntry>) -> String,
    ): String? {
        val overlayEntries = LinkedHashMap<String, FileEntry>(specFiles.size + stubFiles.size + targetFiles.size + extraFiles.size).apply {
            for (src in listOf(specFiles, stubFiles, targetFiles, extraFiles)) {
                for ((k, v) in src) put(k, sourceStore.putObjectBytes(v.toByteArray(Charsets.UTF_8)))
            }
        }
        val payloadStr = encodePayload(overlayEntries)
        return enqueueSessionJob(project.id, session.id, kind, "提交拆卡或终极卡预检", jobId) { _, _ ->
            SessionJobSpec(targetPaths = targetFiles.keys.toList(), payloadJson = payloadStr, extra = Unit)
        }.warning
    }

    suspend fun submitSplit(session: SessionRecord, req: SplitCardRequest): SplitCardResponse {
        val (project, parentCard) = requireEditableSplitContext(session, "拆卡")
        if (parentCard.kind == CardKind.GENESIS) {
            cards.findActiveTerminal(project.id)?.let { existingTerm ->
                finishCall(HttpStatus.CardUnavailable.subStatus("项目已存在活跃的 TERMINAL 卡片 (${existingTerm.code})，GENESIS 不能再拆出前置卡"))
            }
        }
        val allCards = cards.listByProject(project.id)
        val mainlineFiles = sourceStore.currentManifest(project.id)
        val validated = runCatching {
            CardGraphValidator.validateSplit(project, parentCard, allCards, mainlineFiles.keys, req)
        }.getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "拆卡参数或 DAG 校验失败")) }

        if (CardGraphValidator.requiresSplitProof(parentCard, validated.children) && req.reductionFiles.isEmpty()) {
            finishCall(HttpStatus.BadRequest.subStatus("拆卡时必须提供 reductionFiles，证明子卡目标足以推出父卡 ${parentCard.code} 的锁定目标"))
        }
        val normalizedReductions = runCatching {
            CardGraphValidator.validateReductionFiles(
                project, parentCard, validated.children, mainlineFiles.keys,
                validated.normalizedSpecFiles.keys, validated.normalizedStubFiles.keys, req.reductionFiles,
            )
        }.getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "reductionFiles 校验失败")) }

        val targetFiles = validated.children.associateTo(linkedMapOf()) { "src/Targets/${it.code}.lean" to it.targetCode }
        val extraFiles = linkedMapOf<String, String>()
        if (normalizedReductions.isNotEmpty()) {
            extraFiles.putAll(normalizedReductions)
            targetFiles["src/Targets/${parentCard.code}.lean"] = parentCard.targetCode
                ?: finishCall(HttpStatus.BadRequest.subStatus("父卡 ${parentCard.code} 缺少锁定 targetCode，无法校验 reductionFiles"))

            val existingByCode = allCards.associateBy { it.code }
            val newChildCodes = validated.children.mapTo(hashSetOf()) { it.code }
            val unfinishedProofDeps = validated.rewireParentDependsOn.filter { it !in newChildCodes }
                .mapNotNull { existingByCode[it] }
                .filter { !it.status.isTerminalComplete() && !it.status.isVoided() && it.kind == CardKind.PROOF && !it.targetCode.isNullOrBlank() }
            unfinishedProofDeps.forEach { targetFiles["src/Targets/${it.code}.lean"] = it.targetCode!! }

            val implPfx = LeanImportsGenerator.implPrefix(project.moduleRoot)
            val stubOwners = validated.children.map { it.code to it.ownedPaths } + unfinishedProofDeps.map { it.code to it.ownedPaths }
            val stubPathToTargetCodes = validated.normalizedStubFiles.keys
                .filter { it.startsWith(implPfx) && it.endsWith(".lean") }
                .associateWith { p -> stubOwners.filter { (_, owned) -> CardGraphValidator.ownsPath(owned, p) }.map { it.first }.distinct() }
                .filterValues { it.isNotEmpty() }
            val uncompletedTargets = allCards
                .filter { it.code != parentCard.code && !it.status.isVoided() && !it.status.isTerminalComplete() && !it.targetCode.isNullOrBlank() }
                .sortedBy { it.code }
                .map { it.code to it.targetCode!! }
            extraFiles[LeanImportsGenerator.SPLIT_REDUCTION_AUDIT_PATH] = LeanImportsGenerator.generateSplitReductionAuditLean(
                project.moduleRoot, parentCard.code, normalizedReductions.keys.toList(),
                stubPathToTargetCodes, jobConfig.allowedAxioms,
                allStubPaths = validated.normalizedStubFiles.keys.toList(),
                newChildTargetCodes = validated.children.map { it.code },
                existingTargets = uncompletedTargets,
            )
        }

        val jobId = JobId.random()
        val warn = enqueueTypecheckJob(
            project, session, jobId, JobKind.SPLIT_TYPECHECK,
            validated.normalizedSpecFiles, validated.normalizedStubFiles,
            targetFiles, extraFiles,
        ) { overlayEntries ->
            dataJson.encodeToString(
                PendingSplitPayload(
                    children = validated.children,
                    rewireParentDependsOn = validated.rewireParentDependsOn,
                    specPaths = validated.normalizedSpecFiles.keys.toList(),
                    stubPaths = validated.normalizedStubFiles.keys.toList(),
                    reductionPaths = normalizedReductions.keys.toList(),
                    overlayFiles = overlayEntries,
                )
            )
        }
        val msg = if (normalizedReductions.isNotEmpty()) {
            "SPLIT_TYPECHECK（含父卡归约证明内核审计）已入队，通过后将自动写入 Specs、生成 ${validated.children.size} 张子卡并暂存归约证明。"
        } else {
            "SPLIT_TYPECHECK 已入队，通过后将自动写入 Specs 并生成 ${validated.children.size} 张子卡。"
        }
        return SplitCardResponse(
            parentCardId = parentCard.id, status = "PENDING_TYPECHECK", typecheckJobId = jobId,
            childCardCodes = validated.children.map { it.code }, warning = warn,
            message = msg,
        )
    }

    suspend fun submitTerminal(session: SessionRecord, req: SubmitTerminalRequest): SubmitTerminalResponse {
        val (project, card) = requireEditableSplitContext(session, "提交终极卡")
        if (card.kind != CardKind.GENESIS) {
            finishCall(HttpStatus.BadRequest.subStatus("只有 GENESIS 卡片允许调用 submit_terminal"))
        }
        cards.findActiveTerminal(project.id)?.let { existingTerm ->
            finishCall(HttpStatus.CardUnavailable.subStatus("项目已存在活跃的 TERMINAL 卡片 (${existingTerm.code})"))
        }
        if (req.targetCode.isBlank()) finishCall(HttpStatus.BadRequest.subStatus("TERMINAL 卡片必须提供 Lean targetCode"))

        val plannedTermCode = allocateTerminalCode(project.id)
        CardGraphValidator.validateTargetCode(plannedTermCode, req.targetCode)?.let {
            finishCall(HttpStatus.BadRequest.subStatus("TERMINAL $it"))
        }
        val requestedOwned = req.ownedPaths.ifEmpty { listOf("${LeanImportsGenerator.implPrefix(project.moduleRoot)}MainTheorem.lean") }
        val cleanOwned = runCatching {
            CardGraphValidator.validateOwnedPaths(requestedOwned, plannedTermCode, CardKind.PROOF, project.moduleRoot, includeNote = false)
        }.getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "ownedPaths 不合法")) }

        val mainline = sourceStore.currentManifest(project.id)
        val existingSpecOwnedPaths = if (req.specFiles.isEmpty()) emptyList() else {
            val specsPfx = LeanImportsGenerator.specsPrefix(project.moduleRoot)
            cards.listByProject(project.id).filter { !it.status.isVoided() && it.id != card.id }.flatMap { it.ownedPaths.filter { p -> p.startsWith(specsPfx) } }
        }
        val (normSpecs, normStubs) = runCatching {
            CardGraphValidator.validateSpecAndStubFiles(project.moduleRoot, mainline.keys, req.specFiles, req.stubFiles, existingSpecOwnedPaths = existingSpecOwnedPaths)
        }.getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "specFiles / stubFiles 不合法")) }

        val jobId = JobId.random()
        val warn = enqueueTypecheckJob(
            project, session, jobId, JobKind.TERMINAL_TYPECHECK,
            normSpecs, normStubs, mapOf("src/Targets/$plannedTermCode.lean" to req.targetCode),
        ) { overlayEntries ->
            dataJson.encodeToString(
                PendingTerminalPayload(
                    title = req.title, description = req.description, targetCode = req.targetCode,
                    ownedPaths = cleanOwned, specPaths = normSpecs.keys.toList(),
                    stubPaths = normStubs.keys.toList(), review = req.review,
                    overlayFiles = overlayEntries,
                )
            )
        }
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

    suspend fun submitRefutation(session: SessionRecord, req: RefuteCardRequest): RefuteCardResponse {
        val (project, card) = requireEditableSplitContext(session, "提交机器证伪")
        if (card.kind == CardKind.GENESIS || card.kind == CardKind.MAINTENANCE || card.targetCode.isNullOrBlank()) {
            finishCall(HttpStatus.BadRequest.subStatus("仅具备锁定 targetCode 的非 GENESIS/MAINTENANCE 卡片支持机器证伪"))
        }
        val code = req.refutationCode.trim().ifEmpty { finishCall(HttpStatus.BadRequest.subStatus("refutationCode 不能为空")) }
        SourceChecks.scanTexts(mapOf("src/${project.moduleRoot}/Impl/__refute.lean" to code), jobConfig.forbiddenTokens).violations.firstOrNull()?.let { v ->
            finishCall(HttpStatus.BadRequest.subStatus("refutationCode 包含禁止构造 '${v.token}' (line ${v.line}): ${v.excerpt}"))
        }
        val mainline = sourceStore.currentManifest(project.id)
        val implPfx = LeanImportsGenerator.implPrefix(project.moduleRoot)
        val rawStubs = req.stubFiles.ifEmpty {
            workspaceManager.sessionOverlayChanges(session, baseFiles = mainline).entries
                .filter { (p, e) -> e != null && p.startsWith(implPfx) && p.endsWith(".lean") }
                .associate { (p, e) -> p to sourceStore.readObjectBytes(e!!.sha256).toString(Charsets.UTF_8) }
        }
        val (_, normStubs) = runCatching { CardGraphValidator.validateSpecAndStubFiles(project.moduleRoot, mainline.keys, emptyMap(), rawStubs) }
            .getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "stubFiles 不合法")) }
        val jobId = JobId.random()
        val auditLean = LeanImportsGenerator.generateRefutationAuditLean(project.moduleRoot, card.code, normStubs.keys.toList(), jobConfig.allowedAxioms)
        val warn = enqueueTypecheckJob(
            project, session, jobId, JobKind.REFUTATION_CHECK, emptyMap(), normStubs,
            linkedMapOf("src/Targets/${card.code}.lean" to card.targetCode, LeanImportsGenerator.REFUTATION_MODULE_PATH to "$code\n"),
            mapOf(LeanImportsGenerator.REFUTATION_AUDIT_PATH to auditLean),
        ) { overlayEntries ->
            dataJson.encodeToString(
                PendingRefutationPayload(
                    summary = req.summary.trim().take(1000).ifBlank { "Lean 4 内核机器证伪 (${card.code} -> False)" },
                    refutationCode = code.take(16_000), stubPaths = normStubs.keys.toList(),
                    overlayFiles = overlayEntries,
                )
            )
        }
        return RefuteCardResponse(card.id, card.code, jobId, warning = warn, message = "REFUTATION_CHECK 已入队，Lean 4 内核验证通过后将 1 击终结卡片 ${card.code} 并标记当前会话完成。")
    }

    /**
     * Applies SPLIT_TYPECHECK / TERMINAL_TYPECHECK / REFUTATION_CHECK outcome inside the caller's DB transaction
     * (caller MUST already hold `projects.lockForUpdate(lockedProject.id)`).
     * Returns `null` when handled cleanly, or an error message if post-typecheck validation failed.
     */
    suspend fun applyTypecheckResultInTx(
        lockedProject: ProjectRecord,
        job: JobRecord,
        passed: Boolean,
        workerRuntimeEnvHash: String? = null,
        dispatchedLeanRevSeq: Long? = null,
        cancelEffects: MutableList<CancelJobEffect> = mutableListOf(),
        markJobPassedInTx: (suspend () -> Boolean)? = null,
    ): String? {
        if (!passed || !job.kind.isTypecheck()) return null
        val rawPayload = job.payloadJson ?: return null

        if (lockedProject.status == ProjectStatus.ARCHIVED) return "Project is archived"
        if (workerRuntimeEnvHash != null && workerRuntimeEnvHash != lockedProject.runtimeEnvHash) {
            return "Worker runtime environment mismatch (${workerRuntimeEnvHash.take(12)} vs ${lockedProject.runtimeEnvHash.take(12)})"
        }
        if (dispatchedLeanRevSeq != null && lockedProject.headLeanRevisionSeq > dispatchedLeanRevSeq) {
            val action = when (job.kind) {
                JobKind.SPLIT_TYPECHECK -> "split"
                JobKind.REFUTATION_CHECK -> "refute"
                else -> "terminal"
            }
            return "Mainline Lean code advanced during ${job.kind} (#$dispatchedLeanRevSeq -> #${lockedProject.headLeanRevisionSeq}); please resubmit $action"
        }
        val jobSessionId = job.sessionId ?: return "Missing session for ${job.kind}"
        val jobCardId = job.cardId ?: return "Missing card for ${job.kind}"
        val liveSession = sessions.lockForUpdate(jobSessionId)
        if (liveSession == null || !liveSession.state.isActive()) return "Session is no longer active (${liveSession?.state})"
        val sourceCard = cards.findById(jobCardId) ?: return "Source card no longer exists"
        val mainlineFiles = sourceStore.currentManifest(lockedProject.id)

        fun collectSpecEntries(overlayFiles: Map<String, FileEntry>, specPaths: List<String>, checkMainline: Boolean): Pair<Map<String, FileEntry>?, String?> {
            val out = linkedMapOf<String, FileEntry>()
            for (sp in specPaths) {
                if (checkMainline && sp in mainlineFiles) return null to "Spec file '$sp' already exists in mainline and cannot be overwritten"
                out[sp] = overlayFiles[sp] ?: return null to "Missing verified spec blob in typecheck payload: $sp"
            }
            return out to null
        }

        if (job.kind == JobKind.REFUTATION_CHECK) {
            if (sourceCard.status.isTerminalComplete() || sourceCard.status.isVoided()) return "Source card ${sourceCard.code} is already ${sourceCard.status}"
            val payload = dataJson.decodeFromString<PendingRefutationPayload>(rawPayload)
            if (markJobPassedInTx != null && !markJobPassedInTx()) return "Job state changed concurrently"
            closeSessionInTx(jobSessionId, SessionState.COMPLETED)
            val fbMsg = "[MACHINE_REFUTED] ${payload.summary}\n```lean\n${payload.refutationCode}\n```"
            cardFeedbacks.create(sourceCard.id, job.userId, FeedbackKind.INVALID_STATEMENT, "MACHINE_REFUTED", fbMsg, jobSessionId)
            handleInvalidThresholdInTx(lockedProject, sourceCard, job.userId, streak = 1, cancelEffects = cancelEffects, machineRefuted = true)
            projects.bumpStateVersion(lockedProject.id)
            logger.info("Machine-refuted card ${sourceCard.code} in project ${lockedProject.id} via session $jobSessionId")
            return null
        }

        if (job.kind == JobKind.SPLIT_TYPECHECK) {
            val payload = dataJson.decodeFromString<PendingSplitPayload>(rawPayload)
            val allCards = cards.listByProject(lockedProject.id)
            val revalidateReq = SplitCardRequest(payload.children, payload.rewireParentDependsOn, payload.specPaths.associateWith { "" })
            val validated = runCatching {
                CardGraphValidator.validateSplit(lockedProject, sourceCard, allCards, mainlineFiles.keys, revalidateReq)
            }.getOrElse { return "Post-typecheck revalidation failed: ${it.message}" }
            val (specEntries, specErr) = collectSpecEntries(payload.overlayFiles, payload.specPaths, checkMainline = false)
            if (specErr != null) return specErr
            if (CardGraphValidator.requiresSplitProof(sourceCard, validated.children) && payload.reductionPaths.isEmpty()) {
                return "Post-typecheck revalidation failed: split requires reduction proof (reductionFiles)"
            }
            val reductionEntries = payload.reductionPaths.takeIf { it.isNotEmpty() }?.associateWithTo(linkedMapOf()) { rp ->
                payload.overlayFiles[rp] ?: return "Missing verified reduction proof blob in typecheck payload: $rp"
            }
            if (!specEntries.isNullOrEmpty()) {
                sourceStore.commitDirectFiles(lockedProject.id, emptyMap(), copiedEntries = specEntries, lockedProject = lockedProject, currentFiles = mainlineFiles)
            }

            val splitId = SplitId.random()
            cardSplits.create(splitId, sourceCard.id, jobSessionId, SplitStatus.APPLIED, reductionEntries)
            val allByCode = allCards.associateBy { it.code }
            for (child in validated.children) {
                cards.insertCard(
                    projectId = lockedProject.id, code = child.code, title = child.title, kind = child.kind,
                    status = CardGraphValidator.initialStatusForDeps(child.dependsOn, allByCode),
                    priority = child.priority, description = child.description, dependsOn = child.dependsOn,
                    ownedPaths = child.ownedPaths, targetCode = child.targetCode,
                    splitDepth = sourceCard.splitDepth + 1, createdBySplitId = splitId,
                )
            }
            cardFeedbacks.markResolvedForCard(sourceCard.id)
            cards.updateAfterSplit(sourceCard.id, validated.rewireParentDependsOn, CardStatus.BLOCKED)
            logger.info("Applied split $splitId on ${sourceCard.code}: ${validated.children.map { it.code }}")
        } else {
            val payload = dataJson.decodeFromString<PendingTerminalPayload>(rawPayload)
            if (sourceCard.status.isTerminalComplete()) return "GENESIS card is already completed"
            cards.findActiveTerminal(lockedProject.id)?.let { return "Project already has active TERMINAL card ${it.code}" }
            val (specEntries, specErr) = collectSpecEntries(payload.overlayFiles, payload.specPaths, checkMainline = true)
            if (specErr != null) return specErr
            val termCode = allocateTerminalCode(lockedProject.id)
            val cleanOwned = CardGraphValidator.validateOwnedPaths(payload.ownedPaths, termCode, CardKind.PROOF, lockedProject.moduleRoot)
            if (!specEntries.isNullOrEmpty()) {
                sourceStore.commitDirectFiles(lockedProject.id, emptyMap(), copiedEntries = specEntries, lockedProject = lockedProject, currentFiles = mainlineFiles)
            }
            val initialTermStatus = if (lockedProject.config.requireTerminalApproval) CardStatus.PENDING_APPROVAL else CardStatus.READY
            val completedMilestones = cards.listByProject(lockedProject.id)
                .filter { it.kind == CardKind.MILESTONE && it.status.isTerminalComplete() }
                .map { it.code }
            cards.insertCard(
                projectId = lockedProject.id, code = termCode, title = payload.title, kind = CardKind.TERMINAL,
                status = initialTermStatus, priority = 1000, description = payload.description,
                dependsOn = completedMilestones, ownedPaths = cleanOwned, targetCode = payload.targetCode, splitDepth = 0,
            )
            val now = Clock.System.now()
            cards.updateStatus(
                id = sourceCard.id, status = CardStatus.COMPLETED, reviewSummary = payload.review,
                completedByUserId = job.userId, completedByModel = liveSession.agentModel, completedAt = now,
                completionDurationMs = (now - liveSession.createdAt).inWholeMilliseconds.coerceAtLeast(0L),
            )
            logger.info("GENESIS completed and TERMINAL card '$termCode' created (status=$initialTermStatus) in project ${lockedProject.id}")
        }

        closeSessionInTx(jobSessionId, SessionState.COMPLETED)
        cards.refreshBlockedToReady(lockedProject.id)
        projects.bumpStateVersion(lockedProject.id)
        return null
    }

    internal suspend fun closeSessionInTx(
        sessionId: SessionId,
        state: SessionState,
        failureReason: String? = null,
        releaseCardId: CardId? = null,
    ): Boolean {
        val deleted = workspaceManager.deleteWorkspace(sessionId)
        sessions.updateState(sessionId, state, failureReason = failureReason)
        if (releaseCardId != null) {
            val card = cards.findById(releaseCardId)
            if (card != null && card.status == CardStatus.ACTIVE) cards.updateStatus(card.id, CardStatus.READY)
        }
        return deleted
    }

    private suspend fun cancelJobsInTx(
        activeJobs: List<JobSummary>,
        reason: String,
        cancelEffects: MutableList<CancelJobEffect>,
    ): Int {
        var count = 0
        for (j in activeJobs) {
            val fresh = jobs.lockForUpdate(j.id) ?: continue
            if (fresh.state.isTerminal()) continue
            runCatching { jobLogStore.appendLog(fresh.id, "\n[Voirilean] Cancelled: $reason\n") }
            val marked = jobs.markFinished(
                id = fresh.id,
                state = JobState.CANCELLED,
                exitCode = if (fresh.workerNodeId != null) 143 else null,
                failureReason = reason,
                logEndOffset = jobLogStore.currentSize(fresh.id),
                attemptSteps = progressTracker.getLiveSteps(fresh.id.value, fresh.attempt),
            )
            if (marked) {
                cancelEffects.add(CancelJobEffect(fresh.id, fresh.workerNodeId))
                count++
            }
        }
        return count
    }

    /** Cancels every active job belonging to [sessionId] inside an open transaction. */
    suspend fun cancelSessionJobsInTx(
        sessionId: SessionId,
        reason: String,
        cancelEffects: MutableList<CancelJobEffect>,
    ): Int = cancelJobsInTx(jobs.listActiveBySession(sessionId), reason, cancelEffects)

    suspend fun handleInvalidThresholdInTx(
        project: ProjectRecord,
        card: CardRecord,
        actorUserId: UserId?,
        streak: Int,
        cancelEffects: MutableList<CancelJobEffect>,
        machineRefuted: Boolean = false,
        tooHard: Boolean = false,
    ): ThresholdRollbackOutcome {
        val causeDesc = when {
            machineRefuted -> "Lean 4 内核机器证伪 (Target -> False)"
            tooHard -> "累计 $streak 次 TOO_HARD 放弃"
            else -> "累计 $streak 次 INVALID_STATEMENT 报告"
        }
        val triggerStatus = if (tooHard) CardStatus.CANCELED else CardStatus.ERROR
        val actionWord = if (tooHard) "canceled" else "invalidated"
        if (card.kind == CardKind.TERMINAL && (tooHard || !project.config.autoRollbackGenesis)) {
            cards.updateStatus(card.id, CardStatus.NEEDS_HUMAN_REVIEW)
            val noticeReason = when {
                machineRefuted -> "TERMINAL_MACHINE_REFUTED"
                tooHard -> "TOO_HARD_THRESHOLD"
                else -> "TERMINAL_INVALID_THRESHOLD"
            }
            cardFeedbacks.create(
                card.id, actorUserId, FeedbackKind.ROLLBACK_NOTICE, noticeReason,
                "TERMINAL 卡片触发$causeDesc，已转入 NEEDS_HUMAN_REVIEW 等待人工决定。",
            )
            return ThresholdRollbackOutcome(needsHumanReview = true)
        }
        if (card.kind == CardKind.TERMINAL && project.config.autoRollbackGenesis) {
            rollbackTerminalInTx(project, card, "Auto rollback from TERMINAL invalidation ($causeDesc)", cancelEffects)
            return ThresholdRollbackOutcome(rollbackTriggered = true, revertedCardIds = listOf(card.code))
        }
        if (card.kind == CardKind.MILESTONE) {
            val reverted = rollbackMilestoneInTx(project, card, triggerStatus, "Milestone ${card.code} $actionWord ($causeDesc)", cancelEffects)
            return ThresholdRollbackOutcome(rollbackTriggered = true, revertedCardIds = reverted)
        }
        if (card.createdBySplitId != null) {
            val split = cardSplits.findById(card.createdBySplitId)
            if (split != null && split.status == SplitStatus.APPLIED) {
                val reverted = executeRollbackInTx(project, split, card, "Child ${card.code} $actionWord ($causeDesc)", cancelEffects, triggerStatus = triggerStatus)
                return ThresholdRollbackOutcome(rollbackTriggered = true, rolledBackSplitId = split.id, revertedCardIds = reverted)
            }
        }
        cards.updateStatus(card.id, if (machineRefuted) CardStatus.ERROR else CardStatus.NEEDS_HUMAN_REVIEW, clearCompletion = machineRefuted)
        if (tooHard) {
            cardFeedbacks.create(
                card.id, actorUserId, FeedbackKind.ROLLBACK_NOTICE, "TOO_HARD_THRESHOLD",
                "卡片 ${card.code} 触发$causeDesc，已转入 NEEDS_HUMAN_REVIEW 等待人工决定。",
            )
        }
        if (machineRefuted) cards.refreshBlockedToReady(project.id)
        return ThresholdRollbackOutcome(needsHumanReview = !machineRefuted, revertedCardIds = if (machineRefuted) listOf(card.code) else emptyList())
    }

    suspend fun dispatchCancelEffects(cancelEffects: List<CancelJobEffect>) {
        for (eff in cancelEffects) {
            buildArtifactStore.discardStagedArtifacts(eff.jobId)
            progressTracker.clear(eff.jobId.value)
            eff.workerId?.let { wid -> runCatching { workerRegistry.cancelJob(wid, eff.jobId.value) } }
        }
    }

    internal suspend fun <R> runProjectMutationTx(
        projectId: ProjectId,
        actor: AuthUser? = null,
        gitSubject: String? = null,
        notifyJobs: Boolean = true,
        block: suspend (ProjectRecord, MutableList<CancelJobEffect>) -> R,
    ): R {
        val cancelEffects = mutableListOf<CancelJobEffect>()
        val dominoJobIds = mutableListOf<JobId>()
        val res = SqlDatabase.tx {
            cancelEffects.clear()
            dominoJobIds.clear()
            val lockedProject = projects.lockForUpdate(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val out = block(lockedProject, cancelEffects)
            val refreshed = projects.findById(projectId) ?: lockedProject
            onTryTriggerDominoesInTx?.invoke(refreshed, dominoJobIds)
            out
        }
        if (cancelEffects.isNotEmpty()) dispatchCancelEffects(cancelEffects)
        snapshotService.notifyChanged(projectId)
        if (gitSubject != null) gitMirrorService.syncAfterMainlineChange(projectId, gitSubject, actor = actor)
        if (notifyJobs || cancelEffects.isNotEmpty()) snapshotService.notifyJobsChanged()
        onFinalizeDominoJobs?.invoke(projectId, dominoJobIds)
        return res
    }

    suspend fun rollbackTerminalToGenesis(project: ProjectRecord, terminalCard: CardRecord, reason: String) {
        runProjectMutationTx(project.id, gitSubject = "revert: rollback ${terminalCard.code} to GENESIS") { locked, cancelEffects ->
            val freshTerminal = cards.findById(terminalCard.id) ?: return@runProjectMutationTx
            if (!freshTerminal.status.isVoided()) rollbackTerminalInTx(locked, freshTerminal, reason, cancelEffects)
        }
    }

    suspend fun adminRollbackSplit(projectId: ProjectId, splitId: SplitId, reason: String): List<String> =
        runProjectMutationTx(projectId) { project, cancelEffects ->
            val split = cardSplits.findById(splitId) ?: finishCall(HttpStatus.NotFound.subStatus("Split 记录不存在"))
            if (split.projectId != projectId) finishCall(HttpStatus.BadRequest)
            if (split.status != SplitStatus.APPLIED) {
                finishCall(HttpStatus.InvalidSessionState.subStatus("Split 状态为 ${split.status}，无法回退"))
            }
            val reverted = executeRollbackInTx(project, split, null, reason, cancelEffects)
            projects.bumpStateVersion(projectId)
            reverted
        }

    suspend fun adminRollbackMilestone(projectId: ProjectId, cardId: CardId, reason: String): List<String> =
        runProjectMutationTx(projectId) { project, cancelEffects ->
            val fresh = cards.findById(cardId) ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))
            if (fresh.kind != CardKind.MILESTONE) finishCall(HttpStatus.BadRequest.subStatus("仅 MILESTONE 卡片支持里程碑回退"))
            if (fresh.status.isTerminalComplete() || fresh.status.isVoided()) {
                finishCall(HttpStatus.InvalidSessionState.subStatus("卡片状态为 ${fresh.status}，无法回退"))
            }
            val reverted = rollbackMilestoneInTx(project, fresh, CardStatus.CANCELED, reason, cancelEffects)
            projects.bumpStateVersion(projectId)
            reverted
        }

    internal suspend fun rollbackMilestoneInTx(
        project: ProjectRecord,
        milestoneCard: CardRecord,
        targetStatus: CardStatus,
        reason: String,
        cancelEffects: MutableList<CancelJobEffect>,
    ): List<String> {
        val childReverted = mutableListOf<String>()
        for (sp in cardSplits.listByParentCard(milestoneCard.id).filter { it.status == SplitStatus.APPLIED }) {
            childReverted += executeRollbackInTx(project, sp, null, "MILESTONE ${milestoneCard.code} rolled back: $reason", cancelEffects)
        }
        cancelCardActiveWorkInTx(milestoneCard.id, reason, cancelEffects)
        val evidence = cardFeedbacks.listUnresolvedBlockerForCard(milestoneCard.id)
        cards.updateStatus(milestoneCard.id, targetStatus, clearCompletion = true)
        val propagated = propagateDeadOutgoingEdgesInTx(project, "MILESTONE ${milestoneCard.code} rolled back: $reason", cancelEffects)
        cards.refreshBlockedToReady(project.id)
        val notice = buildString {
            appendLine("里程碑 ${milestoneCard.code} 已隔离标记为 ${targetStatus.name}（不影响并发兄弟里程碑）: $reason")
            if (childReverted.isNotEmpty()) appendLine("回退子卡: ${childReverted.distinct().joinToString(", ")}")
            if (propagated.isNotEmpty()) appendLine("级联取消的前置卡: ${propagated.distinct().joinToString(", ")}")
            if (evidence.isNotEmpty()) {
                appendLine("汇总的无效声明/卡点反馈依据:")
                for (fb in evidence) appendLine("- [${milestoneCard.code}] ${fb.message.take(1000)}")
            }
        }
        cardFeedbacks.create(project.genesisCardId, null, FeedbackKind.ROLLBACK_NOTICE, "MILESTONE_ROLLED_BACK", notice.trim())
        val affected = (listOf(milestoneCard.code) + childReverted + propagated).distinct()
        logger.info("Rolled back MILESTONE ${milestoneCard.code} -> $targetStatus in project ${project.id}: affected=$affected")
        return affected
    }

    internal suspend fun rollbackTerminalInTx(
        project: ProjectRecord,
        terminalCard: CardRecord,
        reason: String,
        cancelEffects: MutableList<CancelJobEffect>,
    ) {
        for (sp in cardSplits.listByParentCard(terminalCard.id).filter { it.status == SplitStatus.APPLIED }) {
            executeRollbackInTx(project, sp, null, "TERMINAL rolled back: $reason", cancelEffects)
        }
        cancelCardActiveWorkInTx(terminalCard.id, reason, cancelEffects)
        cards.updateStatus(terminalCard.id, CardStatus.CANCELED, clearCompletion = true)
        val terminalTargetPath = terminalCard.targetPath
        if (!terminalTargetPath.isNullOrBlank()) {
            sourceStore.commitDirectFiles(project.id, emptyMap(), deletedPaths = setOf(terminalTargetPath), regenerateImports = true, lockedProject = project)
        }
        if (project.status == ProjectStatus.COMPLETED) projects.updateProject(project.id, status = ProjectStatus.ACTIVE)
        else projects.bumpStateVersion(project.id)
        cards.updateStatus(project.genesisCardId, CardStatus.READY, clearCompletion = true)
        propagateDeadOutgoingEdgesInTx(project, "TERMINAL rolled back: $reason", cancelEffects)
        cards.refreshBlockedToReady(project.id)
        cardFeedbacks.create(
            project.genesisCardId, null, FeedbackKind.ROLLBACK_NOTICE, "TERMINAL_ROLLED_BACK",
            "终极卡 ${terminalCard.code} 已被撤销并退回 GENESIS: $reason",
        )
        logger.info("Rolled back TERMINAL card ${terminalCard.code} in project ${project.id} to GENESIS")
    }

    /** Cancels all active jobs on [cardId] (including sessionless AutoDomino) and aborts its live session if any. */
    internal suspend fun cancelCardActiveWorkInTx(
        cardId: CardId,
        reason: String,
        cancelEffects: MutableList<CancelJobEffect>,
    ) {
        cancelJobsInTx(jobs.listActiveByCard(cardId), reason, cancelEffects)
        sessions.findActiveByCard(cardId)?.let { sess ->
            sessions.lockForUpdate(sess.id)
            closeSessionInTx(sess.id, SessionState.ABORTED, failureReason = reason)
        }
    }

    internal suspend fun propagateDeadOutgoingEdgesInTx(
        project: ProjectRecord,
        reason: String,
        cancelEffects: MutableList<CancelJobEffect>,
    ): List<String> {
        val allCards = cards.listByProject(project.id)
        val cardByCode = allCards.associateBy { it.code }
        val voidedMap = CardGraphValidator.computeDeadOutgoingVoidedCodes(allCards)
        for ((code, outgoing) in voidedMap) {
            val c = cardByCode[code] ?: continue
            cancelCardActiveWorkInTx(c.id, "All outgoing dependents voided: $reason", cancelEffects)
            cards.updateStatus(c.id, CardStatus.CANCELED, clearCompletion = true)
            cardFeedbacks.create(
                c.id, null, FeedbackKind.ROLLBACK_NOTICE, "OUTGOING_ALL_VOIDED",
                "该卡片的全部下游依赖方 (${outgoing.joinToString(", ")}) 均已处于 ERROR / CANCELED 状态，本卡自动标记为 CANCELED：$reason",
            )
        }
        return voidedMap.keys.toList()
    }

    internal suspend fun executeRollbackInTx(
        project: ProjectRecord,
        rootSplit: CardSplitRecord,
        triggerCard: CardRecord?,
        reason: String,
        cancelEffects: MutableList<CancelJobEffect>,
        triggerStatus: CardStatus = CardStatus.ERROR,
    ): List<String> {
        val allProjectSplits = cardSplits.listByProject(project.id).filter { it.status == SplitStatus.APPLIED }
        val allProjectCardsList = cards.listByProject(project.id)
        val allProjectCards = allProjectCardsList.associateBy { it.id.value }
        val childrenBySplit = allProjectCardsList.groupBy { it.createdBySplitId }
        val rootChildren = childrenBySplit[rootSplit.id].orEmpty()
        val rootTargetCodes = computeAffectedCodesForRollback(rootChildren, triggerCard?.code)

        val splitsToRollback = linkedMapOf<SplitId, CardSplitRecord>()
        if (triggerCard == null) splitsToRollback[rootSplit.id] = rootSplit
        val subSplitQueue = ArrayDeque<CardSplitRecord>()
        val allAffectedCardIds = linkedSetOf<String>()
        fun collectCardAndSubSplits(child: CardRecord) {
            val cid = child.id.value
            if (!allAffectedCardIds.add(cid)) return
            if (!child.status.isTerminalComplete()) {
                for (sub in allProjectSplits) {
                    if (sub.parentCardId.value == cid && sub.id !in splitsToRollback) {
                        splitsToRollback[sub.id] = sub
                        subSplitQueue.addLast(sub)
                    }
                }
            }
        }
        for (child in rootChildren) if (child.code in rootTargetCodes) collectCardAndSubSplits(child)
        while (subSplitQueue.isNotEmpty()) {
            for (child in childrenBySplit[subSplitQueue.removeFirst().id].orEmpty()) collectCardAndSubSplits(child)
        }

        val preservedCompleted = mutableListOf<String>()
        val errorCodes = mutableListOf<String>()
        val canceledCodes = mutableListOf<String>()
        val evidenceSummary = StringBuilder()

        for (cid in allAffectedCardIds) {
            val c = allProjectCards[cid] ?: continue
            if (c.status.isTerminalComplete()) { preservedCompleted.add(c.code); continue }
            if (!c.status.isVoided()) {
                cancelCardActiveWorkInTx(c.id, "Split canceled: $reason", cancelEffects)
                val nextStatus = if (triggerCard != null && c.id == triggerCard.id && triggerStatus == CardStatus.ERROR) {
                    errorCodes.add(c.code); CardStatus.ERROR
                } else {
                    canceledCodes.add(c.code); CardStatus.CANCELED
                }
                cards.updateStatus(c.id, nextStatus, clearCompletion = true)
                for (fb in cardFeedbacks.listUnresolvedBlockerForCard(c.id)) {
                    evidenceSummary.append("- [${c.code} / ${c.title}] ${fb.message.take(1000)}\n")
                }
            }
        }

        val survivingSiblings = rootChildren.filter {
            it.id.value !in allAffectedCardIds && !it.status.isTerminalComplete() && !it.status.isVoided()
        }.map { it.code }
        cardSplits.markDominoAttempted(rootSplit.id)
        if (triggerCard == null || survivingSiblings.isEmpty()) splitsToRollback[rootSplit.id] = rootSplit
        for (sp in splitsToRollback.values) cardSplits.markRolledBack(sp.id)

        val parentCard = allProjectCards[rootSplit.parentCardId.value] ?: cards.findById(rootSplit.parentCardId)
        if (parentCard != null) {
            val notice = buildString {
                appendLine("拆卡 ${rootSplit.id} 触发${if (triggerStatus == CardStatus.CANCELED) "取消回退" else "错误终结"}: $reason")
                if (errorCodes.isNotEmpty()) appendLine("错误子卡 (ERROR): ${errorCodes.joinToString(", ")}")
                if (canceledCodes.isNotEmpty()) appendLine("已取消的受影响子卡 (CANCELED): ${canceledCodes.joinToString(", ")}")
                if (survivingSiblings.isNotEmpty()) appendLine("已保留的独立平铺兄弟卡（未受连坐）: ${survivingSiblings.joinToString(", ")}")
                if (preservedCompleted.isNotEmpty()) {
                    appendLine("已保留的已完成兄弟子卡 (COMPLETED): ${preservedCompleted.joinToString(", ")} (主线代码仍可正常引用)")
                }
                if (evidenceSummary.isNotEmpty()) appendLine("汇总的无效声明/卡点反馈依据:").append(evidenceSummary)
                appendLine("提示：可通过 vl.sh card <子卡CODE> 或 vl.sh doc src/Targets/<子卡CODE>.lean 查看失败/取消子卡的完整目标契约与反馈，避免重复拆出不可证或过难子卡。")
            }
            cardFeedbacks.create(parentCard.id, null, FeedbackKind.ROLLBACK_NOTICE, "SPLIT_ROLLED_BACK", notice.trim())
        }

        val propagatedCodes = propagateDeadOutgoingEdgesInTx(project, reason, cancelEffects)
        cards.refreshBlockedToReady(project.id)
        val affectedCodes = (errorCodes + canceledCodes + propagatedCodes).distinct()
        logger.info("Finalized failed split ${rootSplit.id} on ${rootSplit.parentCardId}: error=$errorCodes canceled=$canceledCodes surviving=$survivingSiblings propagated=$propagatedCodes preserved=$preservedCompleted")
        return affectedCodes
    }

    companion object {
        /** Computes which child cards within a single split must be voided: all when [triggerCardCode] is null, or only [triggerCardCode] + its downstream dependents otherwise. */
        internal fun computeAffectedCodesForRollback(splitChildren: List<CardRecord>, triggerCardCode: String?): Set<String> {
            val allCodes = splitChildren.mapTo(linkedSetOf()) { it.code }
            if (triggerCardCode == null || triggerCardCode !in allCodes) return allCodes
            val dependents = hashMapOf<String, MutableList<String>>()
            for (c in splitChildren) for (dep in c.dependsOn) if (dep in allCodes) dependents.getOrPut(dep) { mutableListOf() }.add(c.code)
            val affected = linkedSetOf(triggerCardCode)
            val q = ArrayDeque<String>().apply { addLast(triggerCardCode) }
            while (q.isNotEmpty()) for (next in dependents[q.removeFirst()].orEmpty()) if (affected.add(next)) q.addLast(next)
            return affected
        }
    }
}
