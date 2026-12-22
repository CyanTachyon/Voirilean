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
    ): Result<Map<String, FileEntry>> {
        if (rawStubs.isEmpty()) return Result.success(emptyMap())
        if (card.kind != CardKind.MAINTENANCE) {
            return Result.failure(IllegalArgumentException("仅 MAINTENANCE 维护卡支持附带临时 stubFiles"))
        }
        val implPfx = LeanImportsGenerator.implPrefix(moduleRoot)
        val out = linkedMapOf<String, FileEntry>()
        for ((rawPath, content) in rawStubs) {
            val norm = runCatching { FileUtils.normalizeRelativePath(rawPath) }
                .getOrElse { return Result.failure(IllegalArgumentException("非法 stub 路径 '$rawPath': ${it.message}")) }
            if (!norm.startsWith(implPfx) || !norm.endsWith(".lean") || !LeanImportsGenerator.isSafeLeanModulePath(norm)) {
                return Result.failure(IllegalArgumentException("临时 stubFiles 必须位于 ${implPfx}*.lean 且路径合法: $norm"))
            }
            if (norm in mainlineFiles) {
                return Result.failure(IllegalArgumentException("临时 stub 文件不能覆盖已存在于主线的模块: $norm"))
            }
            if (norm in overlayKeys) {
                return Result.failure(IllegalArgumentException("临时 stub 文件不能与当前会话修改的正式文件重叠: $norm"))
            }
            val reverseScan = SourceChecks.scanTexts(mapOf(norm to content), emptyList())
            if (!reverseScan.passed) {
                val v = reverseScan.violations.first()
                return Result.failure(IllegalArgumentException("临时 stub 文件 '$norm' 禁止包含 '${v.token}' (line ${v.line})"))
            }
            out[norm] = sourceStore.putObjectBytes(content.toByteArray(Charsets.UTF_8))
        }
        return Result.success(out)
    }

    private fun validateMaintenanceStubs(
        moduleRoot: String,
        card: CardRecord,
        rawStubs: Map<String, String>,
        mainlineFiles: Map<String, FileEntry>,
        overlayKeys: Set<String>,
    ): Map<String, FileEntry> =
        validateMaintenanceStubsResult(moduleRoot, card, rawStubs, mainlineFiles, overlayKeys).getOrElse { err ->
            finishCall(HttpStatus.BadRequest.subStatus(err.message ?: "临时 stubFiles 校验失败"))
        }

    private suspend fun partitionMaintenanceTargetsResult(
        projectId: ProjectId,
        headFiles: Map<String, FileEntry>,
        overlay: Map<String, FileEntry?>,
        card: CardRecord,
    ): Result<MaintenancePartition> {
        if (card.kind != CardKind.MAINTENANCE) {
            return Result.success(
                MaintenancePartition(
                    mainlineOverlay = overlay,
                    stagedTargets = emptyMap(),
                    editedTargetCodes = emptyList(),
                    targetBaseShas = emptyMap(),
                )
            )
        }
        val mainlineOverlay = linkedMapOf<String, FileEntry?>()
        val stagedTargets = linkedMapOf<String, FileEntry>()
        val editedCodes = mutableListOf<String>()
        val baseShas = linkedMapOf<String, String>()
        for ((path, entry) in overlay) {
            if (path.startsWith("src/Targets/") && path.endsWith(".lean")) {
                if (entry == null) {
                    return Result.failure(IllegalArgumentException("不能删除已有任务卡的目标文件: $path"))
                }
                val tCode = path.removePrefix("src/Targets/").removeSuffix(".lean")
                val tCard = cards.findByProjectAndCode(projectId, tCode)
                    ?: return Result.failure(IllegalArgumentException("待修复目标卡片 '$tCode' 不存在"))
                if (tCard.status.isVoided() || tCard.targetCode == null) {
                    return Result.failure(IllegalArgumentException("待修复目标卡片 '$tCode' 已作废或无锁定 targetCode"))
                }
                editedCodes.add(tCode)
                baseShas[tCode] = FileUtils.sha256Hex(tCard.targetCode.toByteArray(Charsets.UTF_8))
                if (tCard.status.isTerminalComplete() || path in headFiles) {
                    mainlineOverlay[path] = entry
                } else {
                    stagedTargets[path] = entry
                }
            } else {
                mainlineOverlay[path] = entry
            }
        }
        return Result.success(
            MaintenancePartition(
                mainlineOverlay = mainlineOverlay,
                stagedTargets = stagedTargets,
                editedTargetCodes = editedCodes.distinct().sorted(),
                targetBaseShas = baseShas,
            )
        )
    }

    private suspend fun partitionMaintenanceTargets(
        projectId: ProjectId,
        headFiles: Map<String, FileEntry>,
        overlay: Map<String, FileEntry?>,
        card: CardRecord,
    ): MaintenancePartition = partitionMaintenanceTargetsResult(projectId, headFiles, overlay, card).getOrElse { err ->
        finishCall(HttpStatus.BadRequest.subStatus(err.message ?: "维护卡目标校验失败"))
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
        val changed = if (card.kind == CardKind.MAINTENANCE) {
            overlay.keys.sorted()
        } else {
            overlay.keys.filter { !it.startsWith("src/Targets/") }.sorted()
        }
        if (changed.isEmpty()) {
            val msg = if (isRefresh) {
                "主线推进后当前会话不再包含有效变更，请重新检查并提交 finish"
            } else {
                "当前会话没有任何源码或文档变更"
            }
            return CandidateBuildResult.Err(HttpStatus.BadRequest, msg)
        }
        val outside = changed.filterNot { workspaceManager.ownsPath(card.ownedPaths, it) }
        if (outside.isNotEmpty()) {
            return CandidateBuildResult.Err(HttpStatus.PathNotOwned, "存在越权修改的文件: ${outside.joinToString(", ")}")
        }
        val effectiveFull = headFiles.toMutableMap()
        for ((path, entry) in overlay) {
            if (entry == null) effectiveFull.remove(path) else effectiveFull[path] = entry
        }
        for (deliv in card.deliverables) {
            val p = deliv.trimEnd('/')
            if (effectiveFull.keys.none { it == p || it.startsWith("$p/") }) {
                return CandidateBuildResult.Err(HttpStatus.BadRequest, "缺少必需交付物: $deliv")
            }
        }
        if (project.config.requireCardNotes && card.kind != CardKind.MAINTENANCE) {
            val notePath = "notes/${card.code}.tex"
            val noteEntry = effectiveFull[notePath]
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
            putAll(candidateFiles)
            putAll(part.stagedTargets)
        }
        val scan = SourceChecks.scanManifest(
            files = filesToScan,
            sourceStore = sourceStore,
            forbiddenTokens = jobConfig.forbiddenTokens,
            exemptPaths = emptySet(),
        )
        if (!scan.passed) {
            val first = scan.violations.first()
            val detail = "${first.path}:${first.line}: forbidden '${first.token}': ${first.excerpt}"
            val prefix = if (isRefresh) "主线刷新后源码预检未通过" else "源码预检未通过"
            return CandidateBuildResult.Err(
                status = HttpStatus.BadRequest,
                reason = "$prefix: $detail",
                data = mapOf("errors" to scan.violations.map { "${it.path}:${it.line}: ${it.token}" }),
            )
        }
        val payload = if (card.kind == CardKind.MAINTENANCE &&
            (part.stagedTargets.isNotEmpty() || stubs.isNotEmpty() || part.editedTargetCodes.isNotEmpty())
        ) {
            PendingMaintenancePayload(
                stagedTargets = part.stagedTargets,
                stagedStubs = stubs,
                editedTargetCodes = part.editedTargetCodes,
                targetBaseShas = part.targetBaseShas,
            )
        } else null
        return CandidateBuildResult.Ok(changed = changed, candidateFiles = candidateFiles, payload = payload)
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
            val currentSha = FileUtils.sha256Hex(card.targetCode.toByteArray(Charsets.UTF_8))
            freshJob.manifestFiles[currentTargetPath]?.sha256 != currentSha
        } else false

        suspend fun lookupCard(code: String): CardRecord? =
            allProjectCards?.get(code) ?: cards.findByProjectAndCode(lockedProject.id, code)

        if (card.kind == CardKind.MAINTENANCE && maintPayload != null && maintPayload.editedTargetCodes.isNotEmpty()) {
            val activeSessList = sessions.listActiveByProject(lockedProject.id)
            for (tc in maintPayload.editedTargetCodes) {
                val tCard = lookupCard(tc)
                if (tCard == null || tCard.status.isVoided()) {
                    return AcceptanceDriftCheck(
                        maintPayload = maintPayload,
                        abortReason = "目标卡片 $tc 在${stageLabel}期间被删除或作废，请重新检查并提交 finish",
                    )
                }
                if (tCard.status == CardStatus.ACTIVE || activeSessList.any { it.cardId == tCard.id }) {
                    return AcceptanceDriftCheck(
                        maintPayload = maintPayload,
                        abortReason = "目标卡片 $tc 当前正在活跃会话中，无法写入修复后的 targetCode",
                    )
                }
            }
        }

        val editedTargetBaseChanged = if (card.kind == CardKind.MAINTENANCE && maintPayload != null) {
            maintPayload.targetBaseShas.any { (tc, expectedBaseSha) ->
                val curSha = lookupCard(tc)?.targetCode?.let { FileUtils.sha256Hex(it.toByteArray(Charsets.UTF_8)) }
                curSha != expectedBaseSha
            }
        } else false

        val needsRefresh = lockedProject.headLeanRevisionSeq > targetRevSeq || targetCodeChanged || editedTargetBaseChanged
        return AcceptanceDriftCheck(
            maintPayload = maintPayload,
            targetCodeChanged = targetCodeChanged,
            editedTargetBaseChanged = editedTargetBaseChanged,
            needsRefresh = needsRefresh,
        )
    }

    private suspend fun abortAcceptanceInTx(
        job: JobRecord,
        state: JobState,
        reason: String?,
        session: SessionRecord? = null,
        revertSession: Boolean = true,
        bumpOnNoRevert: Boolean = false,
        result: WorkerFrame.WorkerJobResult? = null,
        exitCodeOverride: Int? = result?.exitCode,
        excerpt: String? = null,
    ): Boolean {
        val marked = jobs.markFinished(
            id = job.id,
            state = state,
            exitCode = exitCodeOverride,
            failureReason = reason,
            buildSeedUsed = result?.buildSeedUsed ?: false,
            durationMs = result?.durationMs,
            prepareMs = result?.prepareMs,
            buildMs = result?.buildMs,
            auditMs = result?.auditMs,
            logExcerpt = excerpt ?: jobLogStore.readLogTail(job.id),
            logEndOffset = jobLogStore.currentSize(job.id),
            attemptSteps = progressTracker.getLiveSteps(job.id.value, result?.attempt ?: job.attempt),
        )
        if (!marked) return false
        if (revertSession) {
            val sid = session?.id ?: job.sessionId
            val reverted = sid?.let { revertAcceptanceSessionInTx(it, job.projectId, reason, lockedSession = session) } ?: false
            if (!reverted && bumpOnNoRevert) {
                projects.bumpStateVersion(job.projectId)
            }
            return reverted || bumpOnNoRevert
        }
        return false
    }

    private suspend fun finishJobSimple(
        job: JobSummary,
        nodeId: WorkerNodeId,
        state: JobState,
        exitCode: Int?,
        reason: String?,
        result: WorkerFrame.WorkerJobResult,
        excerpt: String,
        revertAcceptanceSession: Boolean = false,
        bumpProjectOnNoRevert: Boolean = false,
    ) {
        buildArtifactStore.discardStagedArtifacts(job.id)
        val handled = SqlDatabase.tx {
            projects.lockForUpdate(job.projectId)
            val freshJob = jobs.lockForUpdate(job.id) ?: return@tx false
            if (!isJobResultFresh(freshJob, nodeId, result.attempt)) return@tx false
            val marked = jobs.markFinished(
                id = freshJob.id,
                state = state,
                exitCode = exitCode,
                failureReason = reason,
                buildSeedUsed = result.buildSeedUsed,
                durationMs = result.durationMs,
                prepareMs = result.prepareMs,
                buildMs = result.buildMs,
                auditMs = result.auditMs,
                logExcerpt = excerpt,
                logEndOffset = jobLogStore.currentSize(freshJob.id),
                attemptSteps = progressTracker.getLiveSteps(freshJob.id.value, result.attempt),
            )
            if (!marked) return@tx false
            if (revertAcceptanceSession) {
                val reverted = freshJob.sessionId?.let { revertAcceptanceSessionInTx(it, freshJob.projectId, reason) } ?: false
                if (!reverted && bumpProjectOnNoRevert) {
                    projects.bumpStateVersion(freshJob.projectId)
                }
            }
            true
        }
        if (handled) {
            progressTracker.clear(job.id.value)
            snapshotService.notifyChanged(job.projectId)
            snapshotService.notifyJobsChanged()
        }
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

    private fun parseMaintenancePayload(raw: String?): PendingMaintenancePayload? {
        if (raw.isNullOrBlank()) return null
        return runCatching { dataJson.decodeFromString<PendingMaintenancePayload>(raw) }.getOrNull()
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

    private fun buildDiagnosticLeanFiles(
        fullFiles: Map<String, FileEntry>,
        targetScratchPath: String?,
    ): MutableMap<String, FileEntry> {
        val leanFiles = SourceStore.filterLeanBuildFiles(fullFiles).toMutableMap()
        if (targetScratchPath != null) {
            fullFiles[targetScratchPath]?.let { leanFiles[targetScratchPath] = it }
        }
        return leanFiles
    }

    suspend fun submitCheck(
        session: SessionRecord,
        req: CheckRequest,
    ): CheckResponse {
        if (!session.state.isEditable()) {
            finishCall(HttpStatus.InvalidSessionState.subStatus("当前会话状态 (${session.state}) 不允许发起诊断"))
        }
        val rawKind = (req.kind?.trim()?.uppercase() ?: if (req.path != null) "LEAN" else "CHECK")
        val project = projects.findById(session.projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        val card = cards.findById(session.cardId) ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))

        // Synchronous in-process SOURCE lint (zero DB row, zero manifest/log file, zero disk writes!)
        if (rawKind == "SOURCE") {
            val fullFiles = workspaceManager.effectiveSessionFiles(session, card, includeScratch = false, persistTargetBlob = false)
            val leanFiles = SourceStore.filterLeanBuildFiles(fullFiles)
            val targetInline = card.targetPath?.let { tp -> card.targetCode?.let { mapOf(tp to it) } } ?: emptyMap()
            val scan = SourceChecks.scanManifest(
                files = leanFiles,
                sourceStore = sourceStore,
                forbiddenTokens = jobConfig.forbiddenTokens,
                exemptPaths = emptySet(),
                inlineTexts = targetInline,
            )
            val text = if (scan.passed) {
                "Source checks passed (${scan.checkedFiles} Lean files).\n"
            } else {
                scan.violations.joinToString("\n", postfix = "\n") { v ->
                    "${v.path}:${v.line}: forbidden '${v.token}': ${v.excerpt}"
                }
            }
            return CheckResponse(
                jobId = null,
                projectId = project.id,
                sessionId = session.id,
                kind = "SOURCE",
                targetPath = null,
                state = if (scan.passed) JobState.PASSED else JobState.FAILED,
                logExcerpt = text,
                createdAt = Clock.System.now(),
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

        val targetScratchPath = if (kind == JobKind.LEAN && targetPath != null && targetPath.startsWith(fileConfig.scratchPrefix)) {
            targetPath
        } else {
            null
        }
        val includeScratch = targetScratchPath != null
        val generatedPaths = LeanImportsGenerator.generatedPaths(project.moduleRoot)

        val jobId = JobId.random()
        val rec = SqlDatabase.tx {
            val lockedProject = projects.lockForUpdate(project.id)
                ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val freshSess = sessions.lockForUpdate(session.id)
                ?: finishCall(HttpStatus.NotFound.subStatus("会话不存在"))
            if (!freshSess.state.isEditable()) {
                finishCall(HttpStatus.InvalidSessionState.subStatus("当前会话状态 (${freshSess.state}) 不允许发起诊断"))
            }
            if (!sessionConfig.allowConcurrentJobsPerSession && jobs.hasActiveBySession(freshSess.id)) {
                finishCall(HttpStatus.JobInFlight.subStatus("当前会话已有进行中的作业"))
            }
            val freshCard = cards.findById(freshSess.cardId) ?: card
            val headFiles = sourceStore.currentManifest(lockedProject.id)
            val overlay = workspaceManager.sessionOverlayChanges(freshSess, generatedPaths, headFiles, freshCard)
            val stubs = validateMaintenanceStubs(lockedProject.moduleRoot, freshCard, req.stubFiles, headFiles, overlay.keys)
            val (leanFiles, payloadJson) = if (kind == JobKind.CHECK && freshCard.kind == CardKind.MAINTENANCE) {
                val part = partitionMaintenanceTargets(lockedProject.id, headFiles, overlay, freshCard)
                val built = buildLeanCandidateFiles(lockedProject.moduleRoot, headFiles, part.mainlineOverlay, freshCard).toMutableMap()
                val payload = if (part.stagedTargets.isNotEmpty() || stubs.isNotEmpty() || part.editedTargetCodes.isNotEmpty()) {
                    dataJson.encodeToString(
                        PendingMaintenancePayload(
                            stagedTargets = part.stagedTargets,
                            stagedStubs = stubs,
                            editedTargetCodes = part.editedTargetCodes,
                            targetBaseShas = part.targetBaseShas,
                        )
                    )
                } else null
                built to payload
            } else {
                val fullFiles = workspaceManager.effectiveSessionFiles(freshSess, freshCard, includeScratch = includeScratch, persistTargetBlob = true)
                val built = buildDiagnosticLeanFiles(fullFiles, targetScratchPath)
                if (kind == JobKind.LEAN && targetPath !in built) {
                    finishCall(HttpStatus.NotFound.subStatus("目标文件不存在于工作区: $targetPath"))
                }
                if (kind == JobKind.CHECK) {
                    LeanImportsGenerator.regenerateImports(lockedProject.moduleRoot, built, jobConfig.allowedAxioms, sourceStore)
                }
                val payload = if (stubs.isNotEmpty()) {
                    dataJson.encodeToString(PendingMaintenancePayload(stagedStubs = stubs))
                } else null
                built to payload
            }
            jobs.create(
                id = jobId,
                projectId = lockedProject.id,
                sessionId = freshSess.id,
                userId = freshSess.userId,
                kind = kind,
                targetPaths = targetPath?.let(::listOf) ?: emptyList(),
                manifestFiles = leanFiles,
                payloadJson = payloadJson,
            )
        }
        jobLogStore.ensureLogFile(jobId)
        snapshotService.notifyJobsChanged()

        val warning = if (!workerRegistry.hasOnlineReadyWorker(project.runtimeEnvHash, requireAcceptance = false)) {
            "当前无匹配环境 (${project.leanToolchain}) 的在线 Worker，诊断任务已进入排队等待。"
        } else null

        return CheckResponse(
            jobId = rec.id,
            projectId = project.id,
            sessionId = session.id,
            kind = kind.name,
            targetPath = targetPath,
            state = rec.state,
            warning = warning,
            createdAt = rec.createdAt,
        )
    }

    suspend fun submitAcceptance(
        session: SessionRecord,
        req: FinishRequest,
    ): FinishResponse {
        if (req.review.isBlank()) {
            finishCall(HttpStatus.BadRequest.subStatus("正式验收必须提供非空的数学与范围审查说明 review"))
        }

        val jobId = JobId.random()

        val (project, prepared, changedFiles) = SqlDatabase.tx {
            val project = projects.lockForUpdate(session.projectId)
                ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            if (project.status == ProjectStatus.ARCHIVED) {
                finishCall(HttpStatus.CardUnavailable.subStatus("项目已归档，禁止发起正式验收"))
            }
            val freshSess = sessions.lockForUpdate(session.id)
                ?: finishCall(HttpStatus.NotFound.subStatus("会话不存在"))
            if (!freshSess.state.isEditable()) {
                finishCall(HttpStatus.InvalidSessionState.subStatus("当前会话状态 (${freshSess.state}) 不允许发起验收"))
            }
            if (jobs.hasActiveBySession(freshSess.id)) {
                finishCall(HttpStatus.JobInFlight.subStatus("当前会话已有进行中的作业"))
            }
            val card = cards.findById(freshSess.cardId) ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))
            if (card.kind == CardKind.GENESIS) {
                finishCall(HttpStatus.BadRequest.subStatus("GENESIS 卡片必须通过 /submit_terminal 提交终极 Card，不能直接 finish"))
            }
            val projectCards = cards.listByProject(project.id).associateBy { it.code }
            val missingDeps = card.dependsOn.filter { dep ->
                projectCards[dep]?.status?.isDependencySatisfied() != true
            }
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

            if (card.kind == CardKind.MAINTENANCE && cand.payload != null && cand.payload.editedTargetCodes.isNotEmpty()) {
                val activeSessList = sessions.listActiveByProject(project.id)
                for (tc in cand.payload.editedTargetCodes) {
                    val tCard = projectCards[tc]
                    if (tCard != null && (tCard.status == CardStatus.ACTIVE || activeSessList.any { it.cardId == tCard.id })) {
                        finishCall(HttpStatus.DependencyOrPathConflict.subStatus("目标卡片 $tc 当前正处于活跃会话中，无法提交目标修复验收"))
                    }
                }
            }

            sessions.updateState(freshSess.id, SessionState.REVIEW, failureReason = null)
            val rec = jobs.create(
                id = jobId,
                projectId = project.id,
                sessionId = freshSess.id,
                userId = freshSess.userId,
                kind = JobKind.ACCEPTANCE,
                targetPaths = card.targetPath?.let(::listOf) ?: emptyList(),
                targetMainlineRevisionSeq = project.headRevisionSeq,
                manifestFiles = cand.candidateFiles,
                payloadJson = cand.payload?.let { dataJson.encodeToString(it) },
                reviewText = req.review,
                rebaseAttempt = 0,
            )
            projects.bumpStateVersion(project.id)
            Triple(project, rec, cand.changed)
        }

        jobLogStore.ensureLogFile(jobId)
        snapshotService.notifyChanged(project.id)
        snapshotService.notifyJobsChanged()
        val warning = if (!workerRegistry.hasOnlineReadyWorker(project.runtimeEnvHash, requireAcceptance = true)) {
            "当前无匹配环境 (${project.leanToolchain}) 且授权验收的在线 Worker，验收作业已排队等待。"
        } else null

        return FinishResponse(
            jobId = prepared.id,
            projectId = project.id,
            sessionId = session.id,
            state = prepared.state,
            targetMainlineRevisionSeq = prepared.targetMainlineRevisionSeq ?: project.headRevisionSeq,
            changedFiles = changedFiles,
            warning = warning,
            createdAt = prepared.createdAt,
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
        val preSummary = jobs.findSummaryById(jobId, includeLog = false) ?: return AcceptanceDispatchClaim.Skipped
        if (preSummary.state != JobState.QUEUED || preSummary.kind != JobKind.ACCEPTANCE) {
            return AcceptanceDispatchClaim.Skipped
        }
        val outcome = SqlDatabase.tx {
            val lockedProject = projects.lockForUpdate(preSummary.projectId)
                ?: return@tx AcceptanceDispatchClaim.Skipped
            val freshJob = jobs.lockForUpdate(jobId)
                ?: return@tx AcceptanceDispatchClaim.Skipped
            if (freshJob.state != JobState.QUEUED || freshJob.kind != JobKind.ACCEPTANCE) {
                return@tx AcceptanceDispatchClaim.Skipped
            }
            if (jobs.hasInFlightAcceptanceForProject(lockedProject.id, excludeJobId = freshJob.id)) {
                return@tx AcceptanceDispatchClaim.Deferred
            }
            val freshSessId = freshJob.sessionId
            val freshSession = freshSessId?.let { sessions.lockForUpdate(it) }
            if (freshSession == null || freshSession.state != SessionState.REVIEW) {
                abortAcceptanceInTx(freshJob, JobState.CANCELLED, "会话已不在验收状态 (${freshSession?.state})", revertSession = false)
                return@tx AcceptanceDispatchClaim.Aborted(lockedProject.id, projectChanged = false)
            }
            if (lockedProject.status == ProjectStatus.ARCHIVED) {
                val changed = abortAcceptanceInTx(freshJob, JobState.CANCELLED, "项目已归档，无法执行正式验收", session = freshSession)
                return@tx AcceptanceDispatchClaim.Aborted(lockedProject.id, projectChanged = changed)
            }
            val card = freshJob.cardId?.let { cards.findById(it) }
            if (card == null || card.status.isVoided() || card.status.isTerminalComplete()) {
                val changed = abortAcceptanceInTx(freshJob, JobState.CANCELLED, "任务卡已不存在或已处于终态 (${card?.status})", session = freshSession)
                return@tx AcceptanceDispatchClaim.Aborted(lockedProject.id, projectChanged = changed)
            }

            val allProjectCards = cards.listByProject(lockedProject.id).associateBy { it.code }
            val missingDeps = card.dependsOn.filter { dep ->
                allProjectCards[dep]?.status?.isDependencySatisfied() != true
            }
            if (missingDeps.isNotEmpty()) {
                abortAcceptanceInTx(freshJob, JobState.FAILED, "依赖任务尚未完成: ${missingDeps.joinToString(", ")}", session = freshSession)
                return@tx AcceptanceDispatchClaim.Aborted(lockedProject.id, projectChanged = true)
            }

            val drift = inspectAcceptanceDriftInTx(lockedProject, freshJob, card, allProjectCards, stageLabel = "排队")
            if (drift.abortReason != null) {
                abortAcceptanceInTx(freshJob, JobState.FAILED, drift.abortReason, session = freshSession)
                return@tx AcceptanceDispatchClaim.Aborted(lockedProject.id, projectChanged = true)
            }

            val targetRevSeq = freshJob.targetMainlineRevisionSeq ?: 0L
            var nextManifest = freshJob.manifestFiles
            var nextPayloadJson = freshJob.payloadJson
            var nextTargetSeq = freshJob.targetMainlineRevisionSeq
            var refreshedFromSeq: Long? = null

            if (drift.needsRefresh) {
                val headFiles = sourceStore.currentManifest(lockedProject.id)
                val overlay = workspaceManager.sessionOverlayChanges(freshSession, LeanImportsGenerator.generatedPaths(lockedProject.moduleRoot), headFiles, card)
                val rebuilt = buildAcceptanceCandidate(
                    project = lockedProject,
                    card = card,
                    headFiles = headFiles,
                    overlay = overlay,
                    preservedStubs = drift.maintPayload?.stagedStubs.orEmpty(),
                    isRefresh = true,
                )
                when (rebuilt) {
                    is CandidateBuildResult.Err -> {
                        abortAcceptanceInTx(freshJob, JobState.FAILED, rebuilt.reason, session = freshSession)
                        return@tx AcceptanceDispatchClaim.Aborted(lockedProject.id, projectChanged = true)
                    }
                    is CandidateBuildResult.Ok -> {
                        nextManifest = rebuilt.candidateFiles
                        nextPayloadJson = rebuilt.payload?.let { dataJson.encodeToString(it) }
                        nextTargetSeq = lockedProject.headRevisionSeq
                        refreshedFromSeq = targetRevSeq
                    }
                }
            }

            val claimed = jobs.markDispatching(
                id = freshJob.id,
                workerNodeId = workerNodeId,
                workerNodeName = workerNodeName,
                newTargetMainlineSeq = if (drift.needsRefresh) nextTargetSeq else null,
                newManifestFiles = if (drift.needsRefresh) nextManifest else null,
                newPayloadJson = nextPayloadJson,
                updatePayload = drift.needsRefresh && card.kind == CardKind.MAINTENANCE,
            )
            if (!claimed) {
                return@tx AcceptanceDispatchClaim.Skipped
            }
            val dispatchedJob = freshJob.copy(
                state = JobState.DISPATCHING,
                workerNodeId = workerNodeId,
                targetMainlineRevisionSeq = nextTargetSeq,
                manifestFiles = nextManifest,
                payloadJson = if (drift.needsRefresh && card.kind == CardKind.MAINTENANCE) nextPayloadJson else freshJob.payloadJson,
            )
            AcceptanceDispatchClaim.Claimed(dispatchedJob, refreshedFromSeq)
        }

        when (outcome) {
            is AcceptanceDispatchClaim.Claimed -> {
                if (outcome.refreshedFromSeq != null) {
                    val msg = "[Voirilean] Refreshed queued acceptance candidate onto latest mainline #${outcome.job.targetMainlineRevisionSeq} before dispatch (was #${outcome.refreshedFromSeq}).\n"
                    runCatching { jobLogStore.appendLog(outcome.job.id, msg) }
                    logger.info("Pre-dispatch refreshed acceptance job ${outcome.job.id.value} onto mainline #${outcome.job.targetMainlineRevisionSeq} (was #${outcome.refreshedFromSeq}, rebaseAttempt=${outcome.job.rebaseAttempt})")
                }
            }
            is AcceptanceDispatchClaim.Aborted -> {
                if (outcome.projectChanged) snapshotService.notifyChanged(outcome.projectId)
                snapshotService.notifyJobsChanged()
            }
            else -> Unit
        }
        return outcome
    }

    private fun isJobResultFresh(state: JobState, jobAttempt: Int, workerNodeId: WorkerNodeId?, nodeId: WorkerNodeId, attempt: Int): Boolean =
        !state.isTerminal() &&
            jobAttempt == attempt &&
            (workerNodeId == null || workerNodeId == nodeId)

    private fun isJobResultFresh(freshJob: JobRecord, nodeId: WorkerNodeId, attempt: Int): Boolean =
        isJobResultFresh(freshJob.state, freshJob.attempt, freshJob.workerNodeId, nodeId, attempt)

    suspend fun handleWorkerResult(job: JobSummary, node: WorkerNodeRecord, result: WorkerFrame.WorkerJobResult) {
        if (!isJobResultFresh(job.state, job.attempt, job.workerNodeId, node.id, result.attempt)) {
            logger.warning("Ignoring stale/unauthorized job result for ${job.id.value} from ${node.nodeName} (state=${job.state}, attempt=${result.attempt}/${job.attempt})")
            return
        }
        val excerpt = jobLogStore.readLogTail(job.id)
        val stateUpper = result.state.uppercase()

        if (stateUpper == "RESOURCE_FAILED" && result.retryable && (job.attempt - job.rebaseAttempt) <= jobConfig.maxDiagnosticRetries) {
            val requeued = SqlDatabase.tx {
                projects.lockForUpdate(job.projectId)
                val freshJob = jobs.lockForUpdate(job.id) ?: return@tx false
                if (!isJobResultFresh(freshJob, node.id, result.attempt)) return@tx false
                if ((freshJob.attempt - freshJob.rebaseAttempt) > jobConfig.maxDiagnosticRetries) return@tx false
                jobs.requeue(
                    id = job.id,
                    reason = result.reason,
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

        if (job.kind == JobKind.ACCEPTANCE) {
            handleAcceptanceResult(job, node, result, excerpt, stateUpper)
            return
        }
        if (job.kind == JobKind.REBUILD) {
            handleRebuildResult(job, node, result, excerpt, stateUpper)
            return
        }

        // Non-acceptance jobs: LEAN / CHECK / SPLIT_TYPECHECK / TERMINAL_TYPECHECK
        val finalState = when (stateUpper) {
            "PASSED" -> if (result.exitCode == 0 && (job.kind != JobKind.CHECK || result.auditedDeclarations > 0)) {
                JobState.PASSED
            } else {
                JobState.FAILED
            }
            "CANCELLED" -> JobState.CANCELLED
            "RESOURCE_FAILED" -> JobState.RESOURCE_FAILED
            else -> JobState.FAILED
        }
        val (applied, notifyProject) = SqlDatabase.tx {
            projects.lockForUpdate(job.projectId)
            val freshJob = jobs.lockForUpdate(job.id) ?: return@tx (false to null)
            if (!isJobResultFresh(freshJob, node.id, result.attempt)) return@tx (false to null)

            var appliedState = finalState
            var appliedReason = result.reason ?: if (finalState == JobState.FAILED && freshJob.kind == JobKind.CHECK && result.auditedDeclarations <= 0) {
                "显式公理审计未通过或未检测到有效项目声明"
            } else null
            var changedProject: ProjectId? = null
            if (freshJob.kind.isTypecheck()) {
                if (!node.allowAcceptance) {
                    appliedState = JobState.FAILED
                    appliedReason = "节点 ${node.nodeName} 未获得管理员验收授权，禁止执行 ${freshJob.kind}"
                } else {
                    val applyErr = cardSplitService.applyTypecheckResult(
                        job = freshJob,
                        passed = finalState == JobState.PASSED,
                        workerRuntimeEnvHash = result.runtimeEnvHash,
                    )
                    if (applyErr != null) {
                        appliedState = JobState.FAILED
                        appliedReason = applyErr
                    }
                    if (appliedState == JobState.PASSED) {
                        changedProject = freshJob.projectId
                    }
                }
            }
            val finished = jobs.markFinished(
                id = job.id,
                state = appliedState,
                exitCode = result.exitCode,
                failureReason = appliedReason,
                buildSeedUsed = result.buildSeedUsed,
                durationMs = result.durationMs,
                prepareMs = result.prepareMs,
                buildMs = result.buildMs,
                auditMs = result.auditMs,
                logExcerpt = excerpt,
                logEndOffset = jobLogStore.currentSize(job.id),
                attemptSteps = progressTracker.getLiveSteps(job.id.value, result.attempt),
            )
            if (!finished) return@tx (false to null)
            val liveSess = freshJob.sessionId?.let { sessions.findById(it) }
            if (liveSess != null && liveSess.state.isActive()) {
                sessions.touchActivity(liveSess.id, Clock.System.now() + sessionConfig.inactivityTimeoutSeconds.seconds)
            }
            true to changedProject
        }
        if (!applied) return
        progressTracker.clear(job.id.value)
        if (notifyProject != null) {
            snapshotService.notifyChanged(notifyProject)
            val code = job.cardId?.cardCode() ?: "specs"
            gitMirrorService.syncAfterMainlineChange(
                projectId = notifyProject,
                subject = "feat($code): publish specs from ${job.kind.name.lowercase()}",
                actorUserId = job.userId,
            )
        }
        snapshotService.notifyJobsChanged()
    }

    private suspend fun handleAcceptanceResult(
        job: JobSummary,
        node: WorkerNodeRecord,
        result: WorkerFrame.WorkerJobResult,
        excerpt: String,
        stateUpper: String,
    ) {
        if (!node.allowAcceptance) {
            finishJobSimple(
                job, node.id, JobState.FAILED, null, "节点 ${node.nodeName} 未获得管理员验收授权",
                result, excerpt, revertAcceptanceSession = true, bumpProjectOnNoRevert = true,
            )
            return
        }
        if (stateUpper == "CANCELLED") {
            finishJobSimple(
                job, node.id, JobState.CANCELLED, result.exitCode, result.reason,
                result, excerpt, revertAcceptanceSession = true,
            )
            return
        }
        if (stateUpper != "PASSED" || result.exitCode != 0 || result.auditedDeclarations <= 0) {
            val reason = result.reason ?: when {
                result.exitCode == 0 && result.auditedDeclarations <= 0 -> "显式公理审计未通过或未检测到有效项目声明"
                else -> "正式验收构建失败 (exitCode=${result.exitCode})"
            }
            finishJobSimple(
                job, node.id, JobState.FAILED, result.exitCode, reason,
                result, excerpt, revertAcceptanceSession = true, bumpProjectOnNoRevert = true,
            )
            return
        }

        val (handled, notifyProject, promotedLeanRevSeq) = SqlDatabase.tx {
            val lockedProject = projects.lockForUpdate(job.projectId) ?: return@tx Triple(false, null, null)
            val freshJob = jobs.lockForUpdate(job.id) ?: return@tx Triple(false, null, null)
            if (!isJobResultFresh(freshJob, node.id, result.attempt)) return@tx Triple(false, null, null)
            if (result.runtimeEnvHash != lockedProject.runtimeEnvHash) {
                abortAcceptanceInTx(
                    freshJob, JobState.FAILED, "节点工具链环境与项目 ${lockedProject.id.value} 不一致",
                    result = result, excerpt = excerpt,
                )
                return@tx Triple(true, freshJob.projectId, null)
            }
            val freshSessId = freshJob.sessionId
            val freshSession = freshSessId?.let { sessions.lockForUpdate(it) }
            if (freshSession == null || freshSession.state != SessionState.REVIEW) {
                abortAcceptanceInTx(
                    freshJob, JobState.CANCELLED, "会话已不在验收状态 (${freshSession?.state})",
                    revertSession = false, result = result, excerpt = excerpt,
                )
                return@tx Triple(true, freshJob.projectId, null)
            }
            if (lockedProject.status == ProjectStatus.ARCHIVED) {
                abortAcceptanceInTx(
                    freshJob, JobState.CANCELLED, "项目已归档，无法合并验收结果",
                    session = freshSession, result = result, excerpt = excerpt,
                )
                return@tx Triple(true, freshJob.projectId, null)
            }

            val headFiles = sourceStore.currentManifest(freshJob.projectId)
            val card = freshJob.cardId?.let { cards.findById(it) }!!
            val drift = inspectAcceptanceDriftInTx(lockedProject, freshJob, card, allProjectCards = null, stageLabel = "验收")
            if (drift.abortReason != null) {
                abortAcceptanceInTx(
                    freshJob, JobState.FAILED, drift.abortReason,
                    session = freshSession, result = result, excerpt = excerpt,
                )
                return@tx Triple(true, freshJob.projectId, null)
            }

            // Rebase if Lean mainline advanced OR if targetCode changed while acceptance was running.
            if (drift.needsRefresh) {
                if (freshJob.rebaseAttempt >= jobConfig.maxRebaseAttempts) {
                    val rebaseReason = if (drift.targetCodeChanged || drift.editedTargetBaseChanged) {
                        "验收期间卡片 targetCode 发生变更且超过最大自动重验次数，请重新提交 finish"
                    } else {
                        "验收期间主线 Lean 代码多次推进，超过最大自动重验次数，请重新提交 finish"
                    }
                    abortAcceptanceInTx(
                        freshJob, JobState.FAILED, rebaseReason,
                        session = freshSession, result = result, excerpt = excerpt,
                    )
                    return@tx Triple(true, freshJob.projectId, null)
                }
                val overlay = workspaceManager.sessionOverlayChanges(freshSession, LeanImportsGenerator.generatedPaths(lockedProject.moduleRoot), headFiles, card)
                val rebuilt = buildAcceptanceCandidate(
                    project = lockedProject,
                    card = card,
                    headFiles = headFiles,
                    overlay = overlay,
                    preservedStubs = drift.maintPayload?.stagedStubs.orEmpty(),
                    isRefresh = true,
                )
                when (rebuilt) {
                    is CandidateBuildResult.Err -> {
                        abortAcceptanceInTx(
                            freshJob, JobState.FAILED, rebuilt.reason,
                            session = freshSession, result = result, excerpt = excerpt,
                        )
                        return@tx Triple(true, freshJob.projectId, null)
                    }
                    is CandidateBuildResult.Ok -> {
                        jobs.requeue(
                            id = freshJob.id,
                            newTargetMainlineSeq = lockedProject.headRevisionSeq,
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
            val overlay = workspaceManager.sessionOverlayChanges(freshSession, LeanImportsGenerator.generatedPaths(lockedProject.moduleRoot), headFiles, card)
            val part = partitionMaintenanceTargets(freshJob.projectId, headFiles, overlay, card)

            val publishedSeq = if (part.mainlineOverlay.isNotEmpty() || (!currentTargetPath.isNullOrBlank() && card.targetCode != null)) {
                sourceStore.publishNewRevision(
                    projectId = freshJob.projectId,
                    expectedLeanRevisionSeq = lockedProject.headLeanRevisionSeq,
                    overlayChanges = part.mainlineOverlay,
                    card = card,
                    lockedProject = lockedProject,
                    currentFiles = headFiles,
                    preWrittenTargetEntry = currentTargetPath?.let { freshJob.manifestFiles[it] },
                ).seq
            } else {
                projects.bumpStateVersion(freshJob.projectId)
                lockedProject.headRevisionSeq
            }
            val finalLeanRevSeq = projects.findById(freshJob.projectId)?.headLeanRevisionSeq ?: publishedSeq

            if (card.kind == CardKind.MAINTENANCE && part.editedTargetCodes.isNotEmpty()) {
                val allProjectCardsByCode = cards.listByProject(freshJob.projectId).associateBy { it.code }
                for (tc in part.editedTargetCodes) {
                    val tPath = "src/Targets/$tc.lean"
                    val entry = overlay[tPath] ?: continue
                    val tCard = cards.findByProjectAndCode(freshJob.projectId, tc) ?: continue
                    val newTargetText = sourceStore.readObjectBytes(entry.sha256).toString(Charsets.UTF_8)
                    cards.updateTargetCode(tCard.id, newTargetText)
                    val noteMsg = "目标文件 $tPath 已由维护卡 ${card.code} 修复更新" +
                        (freshJob.reviewText?.trim()?.take(240)?.takeIf { it.isNotEmpty() }?.let { "：$it" } ?: "")
                    cardFeedbacks.create(tCard.id, freshJob.userId, FeedbackKind.HUMAN_NOTE, "TARGET_REPAIRED", noteMsg)
                    if (!tCard.status.isVoided()) {
                        cardFeedbacks.markResolvedForCard(tCard.id)
                    }
                    if (tCard.status == CardStatus.NEEDS_HUMAN_REVIEW) {
                        val depsDone = tCard.dependsOn.all { dep ->
                            allProjectCardsByCode[dep]?.status?.isDependencySatisfied() == true
                        }
                        cards.updateStatus(
                            id = tCard.id,
                            status = if (depsDone) CardStatus.READY else CardStatus.BLOCKED,
                        )
                    }
                }
            }

            val now = Clock.System.now()
            val completionDurationMs = (now - freshSession.createdAt).inWholeMilliseconds.coerceAtLeast(0L)
            workspaceManager.deleteWorkspace(freshSession.id)
            sessions.updateState(
                id = freshSession.id,
                state = SessionState.COMPLETED,
            )
            cards.updateStatus(
                id = card.id,
                status = CardStatus.COMPLETED,
                reviewSummary = freshJob.reviewText,
                completedByUserId = freshJob.userId,
                completedAt = now,
                completionDurationMs = completionDurationMs,
            )
            cardFeedbacks.markResolvedForCard(card.id)
            cards.refreshBlockedToReady(freshJob.projectId)

            if (card.kind == CardKind.TERMINAL) {
                projects.updateProject(freshJob.projectId, status = ProjectStatus.COMPLETED)
                logger.info("TERMINAL card ${card.code} integrated; project ${freshJob.projectId} marked COMPLETED!")
            }

            jobs.markFinished(
                id = freshJob.id,
                state = JobState.PASSED,
                exitCode = 0,
                failureReason = null,
                publishedRevisionSeq = publishedSeq,
                buildSeedUsed = result.buildSeedUsed,
                durationMs = result.durationMs,
                prepareMs = result.prepareMs,
                buildMs = result.buildMs,
                auditMs = result.auditMs,
                logExcerpt = excerpt,
                logEndOffset = jobLogStore.currentSize(freshJob.id),
                attemptSteps = progressTracker.getLiveSteps(freshJob.id.value, result.attempt),
            )
            logger.info("Integrated card ${card.code} (project=${freshJob.projectId}, session=${freshJob.sessionId}, rev=#$publishedSeq, decls=${result.auditedDeclarations})")
            Triple(true, freshJob.projectId, finalLeanRevSeq)
        }
        if (!handled) return
        progressTracker.clear(job.id.value)
        finalizeArtifactPromotion(job.id, job.projectId, result.attempt, promotedLeanRevSeq, "ACCEPTANCE")
        if (notifyProject != null) {
            snapshotService.notifyChanged(notifyProject)
            val c = job.cardId?.let { cards.findById(it) }
            val code = c?.code ?: job.cardId?.cardCode() ?: "card"
            val title = c?.title?.takeIf { it.isNotBlank() } ?: "complete card"
            gitMirrorService.syncAfterMainlineChange(
                projectId = notifyProject,
                subject = "feat($code): $title",
                body = c?.reviewSummary,
                actorUserId = job.userId,
            )
        }
        snapshotService.notifyJobsChanged()
    }

    /**
     * Enqueues a read-only project-level `REBUILD` verification & central build-artifact cache pre-warm job.
     * Works on projects in ANY status (`ACTIVE`, `COMPLETED`, `ARCHIVED`) without mutating mainline or status.
     */
    suspend fun submitProjectRebuild(
        actor: AuthUser?,
        projectId: ProjectId,
        clean: Boolean = false,
    ): RebuildProjectResponse {
        val jobId = JobId.random()
        val (project, created) = SqlDatabase.tx {
            val lockedProject = projects.lockForUpdate(projectId)
                ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在: ${projectId.value}"))
            if (lockedProject.headRevisionSeq <= 0L) {
                finishCall(HttpStatus.BadRequest.subStatus("项目 '${lockedProject.id.value}' 尚未初始化源码，无法执行重编译"))
            }
            val activeRebuild = jobs.findActiveRebuildForProject(lockedProject.id)
            if (activeRebuild != null) {
                finishCall(
                    HttpStatus.Conflict.subStatus(
                        "项目 '${lockedProject.id.value}' 已有进行中的重编译校验作业 (${activeRebuild.id.value.take(8)}，状态 ${activeRebuild.state})"
                    )
                )
            }
            val headFiles = sourceStore.currentManifest(lockedProject.id)
            val leanFiles = SourceStore.filterLeanBuildFiles(headFiles)
            if ("lakefile.toml" !in leanFiles || "lean-toolchain" !in leanFiles) {
                finishCall(HttpStatus.BadRequest.subStatus("项目 '${lockedProject.id.value}' 缺少 lakefile.toml 或 lean-toolchain"))
            }
            val payloadJson = if (clean) dataJson.encodeToString(PendingRebuildPayload(clean = true)) else null
            val rec = jobs.create(
                id = jobId,
                projectId = lockedProject.id,
                sessionId = null,
                userId = actor?.id,
                kind = JobKind.REBUILD,
                targetPaths = emptyList(),
                targetMainlineRevisionSeq = lockedProject.headLeanRevisionSeq,
                manifestFiles = leanFiles,
                payloadJson = payloadJson,
            )
            lockedProject to rec
        }

        jobLogStore.ensureLogFile(jobId)
        snapshotService.notifyChanged(project.id)
        snapshotService.notifyJobsChanged()

        val warning = if (!workerRegistry.hasOnlineReadyWorker(project.runtimeEnvHash, requireAcceptance = true)) {
            "当前无匹配环境 (${project.leanToolchain}) 且授权验收的在线 Worker，重编译预热作业已进入队列等待。"
        } else null

        logger.info(
            "Queued REBUILD job ${created.id.value} for project=${project.id.value} " +
                "(leanRev=#${project.headLeanRevisionSeq}, clean=$clean, by=${actor?.username ?: "console"})"
        )
        return RebuildProjectResponse(
            jobId = created.id,
            projectId = project.id,
            moduleRoot = project.moduleRoot,
            targetLeanRevisionSeq = project.headLeanRevisionSeq,
            clean = clean,
            state = created.state,
            warning = warning,
            createdAt = created.createdAt,
        )
    }

    private suspend fun handleRebuildResult(
        job: JobSummary,
        node: WorkerNodeRecord,
        result: WorkerFrame.WorkerJobResult,
        excerpt: String,
        stateUpper: String,
    ) {
        if (!node.allowAcceptance) {
            finishJobSimple(
                job, node.id, JobState.FAILED, result.exitCode,
                "节点 ${node.nodeName} 未获得管理员验收授权，拒绝接收重编译缓存产物",
                result, excerpt,
            )
            return
        }
        if (stateUpper == "CANCELLED") {
            finishJobSimple(job, node.id, JobState.CANCELLED, result.exitCode, result.reason, result, excerpt)
            return
        }
        if (stateUpper != "PASSED" || result.exitCode != 0 || result.auditedDeclarations <= 0) {
            val reason = result.reason ?: when {
                result.exitCode == 0 && result.auditedDeclarations <= 0 -> "显式公理审计未通过或未检测到有效项目声明"
                else -> "项目全量重编译校验失败 (exitCode=${result.exitCode})"
            }
            finishJobSimple(job, node.id, JobState.FAILED, result.exitCode, reason, result, excerpt)
            return
        }

        val (handled, promotedRevSeq) = SqlDatabase.tx {
            val lockedProject = projects.lockForUpdate(job.projectId) ?: return@tx (false to null)
            val freshJob = jobs.lockForUpdate(job.id) ?: return@tx (false to null)
            if (!isJobResultFresh(freshJob, node.id, result.attempt)) return@tx (false to null)
            if (result.runtimeEnvHash != lockedProject.runtimeEnvHash) {
                abortAcceptanceInTx(
                    freshJob, JobState.FAILED, "节点工具链环境与项目 ${lockedProject.id.value} 不一致",
                    revertSession = false, result = result, excerpt = excerpt,
                )
                return@tx (true to null)
            }
            val targetRevSeq = freshJob.targetMainlineRevisionSeq ?: lockedProject.headLeanRevisionSeq
            val shouldPromote = lockedProject.headLeanRevisionSeq == targetRevSeq
            val marked = jobs.markFinished(
                id = freshJob.id,
                state = JobState.PASSED,
                exitCode = 0,
                failureReason = null,
                publishedRevisionSeq = targetRevSeq,
                buildSeedUsed = result.buildSeedUsed,
                durationMs = result.durationMs,
                prepareMs = result.prepareMs,
                buildMs = result.buildMs,
                auditMs = result.auditMs,
                logExcerpt = excerpt,
                logEndOffset = jobLogStore.currentSize(freshJob.id),
                attemptSteps = progressTracker.getLiveSteps(freshJob.id.value, result.attempt),
            )
            if (!marked) return@tx (false to null)
            logger.info(
                "Completed REBUILD job ${freshJob.id.value} for project=${lockedProject.id.value} " +
                    "(targetLeanRev=#$targetRevSeq, headLeanRev=#${lockedProject.headLeanRevisionSeq}, " +
                    "promoteCache=$shouldPromote, decls=${result.auditedDeclarations})"
            )
            true to (if (shouldPromote) targetRevSeq else null)
        }
        if (!handled) return
        progressTracker.clear(job.id.value)
        finalizeArtifactPromotion(job.id, job.projectId, result.attempt, promotedRevSeq, "REBUILD")
        snapshotService.notifyChanged(job.projectId)
        snapshotService.notifyJobsChanged()
    }

    /**
     * Reverts an acceptance job's session out of `REVIEW` back to `ACTIVE` and bumps project stateVersion.
     * Returns true iff the session state was updated.
     */
    private suspend fun revertAcceptanceSessionInTx(
        sessionId: SessionId,
        projectId: ProjectId,
        reason: String?,
        lockedSession: SessionRecord? = null,
    ): Boolean {
        val sess = lockedSession ?: sessions.findById(sessionId) ?: return false
        if (sess.state != SessionState.REVIEW) return false
        sessions.updateState(sessionId, SessionState.ACTIVE, failureReason = reason)
        sessions.touchActivity(sessionId, Clock.System.now() + sessionConfig.inactivityTimeoutSeconds.seconds)
        projects.bumpStateVersion(projectId)
        return true
    }

    /**
     * Marks a single job `RESOURCE_FAILED` inside a transaction (used by worker disconnect/reconnect cleanup),
     * reverting a `REVIEW` session back to `ACTIVE` and refreshing session activity.
     */
    suspend fun terminateActiveJobInTx(
        job: JobSummary,
        reason: String,
    ): Pair<Boolean, Boolean> {
        val marked = jobs.markFinished(
            id = job.id,
            state = JobState.RESOURCE_FAILED,
            exitCode = 125,
            failureReason = reason,
            buildSeedUsed = job.buildSeedUsed,
            logExcerpt = jobLogStore.readLogTail(job.id),
            logEndOffset = jobLogStore.currentSize(job.id),
            attemptSteps = progressTracker.getLiveSteps(job.id.value, job.attempt),
        )
        if (!marked) return false to false
        progressTracker.clear(job.id.value)
        var projectChanged = false
        if (job.kind == JobKind.ACCEPTANCE) {
            projectChanged = job.sessionId?.let { revertAcceptanceSessionInTx(it, job.projectId, reason) } ?: false
        } else if (job.kind == JobKind.REBUILD) {
            projectChanged = true
        } else {
            val liveSess = job.sessionId?.let { sessions.findById(it) }
            if (liveSess != null && liveSess.state.isActive()) {
                sessions.touchActivity(liveSess.id, Clock.System.now() + sessionConfig.inactivityTimeoutSeconds.seconds)
            }
        }
        return true to projectChanged
    }

    suspend fun cancelJob(
        actor: AuthUser,
        jobId: JobId,
        expectedSessionId: SessionId? = null,
        reason: String? = null,
    ): CancelJobResponse {
        val preSummary = jobs.findSummaryById(jobId, includeLog = false)
            ?: finishCall(HttpStatus.NotFound.subStatus("作业不存在"))
        val explicitReason = reason?.trim()?.takeIf { it.isNotEmpty() }?.take(500)

        val (cancelledJob, cancelReason, nextSessState, projectChanged) = SqlDatabase.tx {
            projects.lockForUpdate(preSummary.projectId)
                ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val freshJob = jobs.lockForUpdate(jobId)
                ?: finishCall(HttpStatus.NotFound.subStatus("作业不存在"))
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
            val excerpt = jobLogStore.readLogTail(freshJob.id)
            val marked = jobs.markFinished(
                id = freshJob.id,
                state = JobState.CANCELLED,
                exitCode = if (freshJob.workerNodeId != null) 143 else null,
                failureReason = resolvedReason,
                logExcerpt = excerpt,
                logEndOffset = jobLogStore.currentSize(freshJob.id),
                attemptSteps = progressTracker.getLiveSteps(freshJob.id.value, freshJob.attempt),
            )
            if (!marked) {
                finishCall(HttpStatus.Conflict.subStatus("作业已结束，无法取消"))
            }

            val freshSess = freshJob.sessionId?.let { sessions.lockForUpdate(it) }
            val (sessState, changed) = if (freshJob.kind == JobKind.ACCEPTANCE && freshSess != null) {
                val reverted = revertAcceptanceSessionInTx(
                    sessionId = freshSess.id,
                    projectId = freshJob.projectId,
                    reason = resolvedReason,
                    lockedSession = freshSess,
                )
                (if (reverted) SessionState.ACTIVE else freshSess.state) to reverted
            } else if (freshJob.kind == JobKind.REBUILD) {
                null to true
            } else {
                if (freshSess != null && freshSess.state.isActive()) {
                    sessions.touchActivity(freshSess.id, Clock.System.now() + sessionConfig.inactivityTimeoutSeconds.seconds)
                }
                freshSess?.state to false
            }
            CancelTxResult(freshJob, resolvedReason, sessState, changed)
        }

        buildArtifactStore.discardStagedArtifacts(cancelledJob.id)
        progressTracker.clear(cancelledJob.id.value)
        val workerId = cancelledJob.workerNodeId
        if (workerId != null) {
            runCatching { workerRegistry.cancelJob(workerId, cancelledJob.id.value) }
        }
        if (projectChanged) {
            snapshotService.notifyChanged(cancelledJob.projectId)
        }
        snapshotService.notifyJobsChanged()
        logger.info("Cancelled job ${cancelledJob.id.value} (kind=${cancelledJob.kind}, session=${cancelledJob.sessionId}, by=${actor.username}, workerNotified=${workerId != null}): $cancelReason")

        return CancelJobResponse(
            jobId = cancelledJob.id,
            projectId = cancelledJob.projectId,
            sessionId = cancelledJob.sessionId,
            kind = cancelledJob.kind,
            state = JobState.CANCELLED,
            sessionState = nextSessState,
            workerNotified = workerId != null,
            reason = cancelReason,
        )
    }

    suspend fun listViewsForSession(sessionId: SessionId, limit: Int = 30): List<JobView> {
        val list = jobs.listSummariesBySession(sessionId, limit)
        val nodeIds = list.mapNotNull { it.workerNodeId }.distinct()
        val nodeNames = workerNodes.findByIds(nodeIds).mapValues { it.value.nodeName }
        return list.map { j ->
            JobView(
                id = j.id,
                projectId = j.projectId,
                kind = j.kind,
                targetPaths = j.targetPaths,
                state = j.state,
                phase = j.phase,
                workerNodeId = j.workerNodeId,
                workerNodeName = j.workerNodeId?.let { nodeNames[it] },
                slotIndex = j.slotIndex,
                targetMainlineRevisionSeq = j.targetMainlineRevisionSeq,
                publishedRevisionSeq = j.publishedRevisionSeq,
                buildSeedUsed = j.buildSeedUsed,
                attempt = j.attempt,
                rebaseAttempt = j.rebaseAttempt,
                exitCode = j.exitCode,
                failureReason = j.failureReason,
                durationMs = j.durationMs,
                prepareMs = j.prepareMs,
                buildMs = j.buildMs,
                auditMs = j.auditMs,
                logExcerpt = j.logExcerpt,
                createdAt = j.createdAt,
                startedAt = j.startedAt,
                finishedAt = j.finishedAt,
            )
        }
    }

    suspend fun readPanelJobLog(jobId: JobId, offset: Long, limit: Int): JobLogSlice {
        val logFileExists = jobLogStore.logFile(jobId).isFile
        val summary = jobs.findSummaryById(jobId, includeLog = !logFileExists)
            ?: finishCall(HttpStatus.NotFound.subStatus("作业不存在"))
        if (logFileExists) {
            return jobLogStore.readLogSlice(summary, offset, limit)
        }
        if (offset <= 0L && summary.logExcerpt.isNotEmpty()) {
            val bytes = summary.logExcerpt.toByteArray(Charsets.UTF_8)
            return JobLogSlice(
                jobId = summary.id.value,
                state = summary.state.name,
                phase = summary.phase,
                offset = 0L,
                nextOffset = bytes.size.toLong(),
                eof = summary.state.isTerminal(),
                content = summary.logExcerpt,
            )
        }
        return jobLogStore.readLogSlice(summary, offset, limit)
    }
}
