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
) {
    private val logger = VoirileanLogger.getLogger<JobService>()

    sealed interface AcceptanceDispatchClaim {
        data class Claimed(val job: JobRecord, val refreshedFromSeq: Long?) : AcceptanceDispatchClaim
        data object Deferred : AcceptanceDispatchClaim
        data object Skipped : AcceptanceDispatchClaim
        data class Aborted(val projectId: ProjectId, val projectChanged: Boolean) : AcceptanceDispatchClaim
    }

    private data class MaintenancePartition(
        val mainlineOverlay: Map<String, FileEntry?>,
        val stagedTargets: Map<String, FileEntry>,
        val editedTargetCodes: List<String>,
        val targetBaseShas: Map<String, String>,
    )

    private data class AcceptanceCandidate(
        val changed: List<String>,
        val candidateFiles: Map<String, FileEntry>,
        val payload: PendingMaintenancePayload?,
    )

    private data class RebuiltAcceptanceCandidate(
        val candidateFiles: Map<String, FileEntry>? = null,
        val payloadJson: String? = null,
        val errorReason: String? = null,
    )

    private fun validateMaintenanceStubs(
        moduleRoot: String,
        card: CardRecord,
        rawStubs: Map<String, String>,
        mainlineFiles: Map<String, FileEntry>,
        overlayKeys: Set<String>,
    ): Map<String, FileEntry> {
        if (rawStubs.isEmpty()) return emptyMap()
        if (card.kind != CardKind.MAINTENANCE) {
            finishCall(HttpStatus.BadRequest.subStatus("仅 MAINTENANCE 维护卡支持附带临时 stubFiles"))
        }
        val implPfx = LeanImportsGenerator.implPrefix(moduleRoot)
        val out = linkedMapOf<String, FileEntry>()
        for ((rawPath, content) in rawStubs) {
            val norm = runCatching { FileUtils.normalizeRelativePath(rawPath) }
                .getOrElse { finishCall(HttpStatus.BadRequest.subStatus("非法 stub 路径 '$rawPath': ${it.message}")) }
            if (!norm.startsWith(implPfx) || !norm.endsWith(".lean") || !LeanImportsGenerator.isSafeLeanModulePath(norm)) {
                finishCall(HttpStatus.BadRequest.subStatus("临时 stubFiles 必须位于 ${implPfx}*.lean 且路径合法: $norm"))
            }
            if (norm in mainlineFiles) {
                finishCall(HttpStatus.BadRequest.subStatus("临时 stub 文件不能覆盖已存在于主线的模块: $norm"))
            }
            if (norm in overlayKeys) {
                finishCall(HttpStatus.BadRequest.subStatus("临时 stub 文件不能与当前会话修改的正式文件重叠: $norm"))
            }
            val reverseScan = SourceChecks.scanTexts(mapOf(norm to content), emptyList())
            if (!reverseScan.passed) {
                val v = reverseScan.violations.first()
                finishCall(HttpStatus.BadRequest.subStatus("临时 stub 文件 '$norm' 禁止包含 '${v.token}' (line ${v.line})"))
            }
            out[norm] = sourceStore.putObjectBytes(content.toByteArray(Charsets.UTF_8))
        }
        return out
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

    private suspend fun rebuildAcceptanceCandidateInTx(
        project: ProjectRecord,
        session: SessionRecord,
        card: CardRecord,
        headFiles: Map<String, FileEntry>,
        maintPayload: PendingMaintenancePayload?,
    ): RebuiltAcceptanceCandidate {
        val overlay = workspaceManager.sessionOverlayChanges(session, LeanImportsGenerator.generatedPaths(project.moduleRoot), headFiles, card)
        val changed = if (card.kind == CardKind.MAINTENANCE) {
            overlay.keys.sorted()
        } else {
            overlay.keys.filter { !it.startsWith("src/Targets/") }.sorted()
        }
        if (changed.isEmpty()) {
            return RebuiltAcceptanceCandidate(errorReason = "主线推进后当前会话不再包含有效变更，请重新检查并提交 finish")
        }
        val outside = changed.filterNot { workspaceManager.ownsPath(card.ownedPaths, it) }
        if (outside.isNotEmpty()) {
            return RebuiltAcceptanceCandidate(errorReason = "存在越权修改的文件: ${outside.joinToString(", ")}")
        }
        val effectiveFull = headFiles.toMutableMap()
        for ((path, entry) in overlay) {
            if (entry == null) effectiveFull.remove(path) else effectiveFull[path] = entry
        }
        for (deliv in card.deliverables) {
            val p = deliv.trimEnd('/')
            if (effectiveFull.keys.none { it == p || it.startsWith("$p/") }) {
                return RebuiltAcceptanceCandidate(errorReason = "缺少必需交付物: $deliv")
            }
        }
        if (project.config.requireCardNotes && card.kind != CardKind.MAINTENANCE) {
            val notePath = "notes/${card.code}.tex"
            val noteEntry = effectiveFull[notePath]
                ?: return RebuiltAcceptanceCandidate(errorReason = "项目启用了 require_card_notes，缺少数学笔记 $notePath")
            if (sourceStore.readObjectBytes(noteEntry.sha256).toString(Charsets.UTF_8).isBlank()) {
                return RebuiltAcceptanceCandidate(errorReason = "数学笔记 $notePath 不能为空")
            }
        }
        val part = partitionMaintenanceTargetsResult(project.id, headFiles, overlay, card).getOrElse { err ->
            return RebuiltAcceptanceCandidate(errorReason = err.message ?: "维护卡目标校验失败")
        }
        val preservedStubs = maintPayload?.stagedStubs.orEmpty().filterKeys { it !in headFiles && it !in overlay.keys }
        val nextPayloadJson = if (card.kind == CardKind.MAINTENANCE &&
            (part.stagedTargets.isNotEmpty() || preservedStubs.isNotEmpty() || part.editedTargetCodes.isNotEmpty())
        ) {
            dataJson.encodeToString(
                PendingMaintenancePayload(
                    stagedTargets = part.stagedTargets,
                    stagedStubs = preservedStubs,
                    editedTargetCodes = part.editedTargetCodes,
                    targetBaseShas = part.targetBaseShas,
                )
            )
        } else null
        val nextCandidate = buildLeanCandidateFiles(project.moduleRoot, headFiles, part.mainlineOverlay, card)
        val filesToScan = LinkedHashMap<String, FileEntry>(nextCandidate.size + part.stagedTargets.size).apply {
            putAll(nextCandidate)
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
            return RebuiltAcceptanceCandidate(
                errorReason = "主线刷新后源码预检未通过: ${first.path}:${first.line}: forbidden '${first.token}': ${first.excerpt}"
            )
        }
        return RebuiltAcceptanceCandidate(candidateFiles = nextCandidate, payloadJson = nextPayloadJson)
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

        val preHeadRevSeq = project.headRevisionSeq
        val targetScratchPath = if (kind == JobKind.LEAN && targetPath != null && targetPath.startsWith(fileConfig.scratchPrefix)) {
            targetPath
        } else {
            null
        }
        val includeScratch = targetScratchPath != null
        val preHeadFiles = sourceStore.currentManifest(project.id)
        val generatedPaths = LeanImportsGenerator.generatedPaths(project.moduleRoot)
        val preOverlay = workspaceManager.sessionOverlayChanges(session, generatedPaths, preHeadFiles, card)
        val validatedStubs = validateMaintenanceStubs(project.moduleRoot, card, req.stubFiles, preHeadFiles, preOverlay.keys)

        suspend fun buildCheckManifestAndPayload(
            liveSess: SessionRecord,
            liveCard: CardRecord,
        ): Pair<MutableMap<String, FileEntry>, String?> {
            val headFiles = sourceStore.currentManifest(liveSess.projectId)
            val overlay = workspaceManager.sessionOverlayChanges(liveSess, generatedPaths, headFiles, liveCard)
            val stubs = validateMaintenanceStubs(project.moduleRoot, liveCard, req.stubFiles, headFiles, overlay.keys)
            if (kind == JobKind.CHECK && liveCard.kind == CardKind.MAINTENANCE) {
                val part = partitionMaintenanceTargets(liveSess.projectId, headFiles, overlay, liveCard)
                val leanFiles = buildLeanCandidateFiles(project.moduleRoot, headFiles, part.mainlineOverlay, liveCard).toMutableMap()
                val payloadJson = if (part.stagedTargets.isNotEmpty() || stubs.isNotEmpty() || part.editedTargetCodes.isNotEmpty()) {
                    dataJson.encodeToString(
                        PendingMaintenancePayload(
                            stagedTargets = part.stagedTargets,
                            stagedStubs = stubs,
                            editedTargetCodes = part.editedTargetCodes,
                            targetBaseShas = part.targetBaseShas,
                        )
                    )
                } else null
                return leanFiles to payloadJson
            }
            val fullFiles = workspaceManager.effectiveSessionFiles(liveSess, liveCard, includeScratch = includeScratch, persistTargetBlob = true)
            val leanFiles = buildDiagnosticLeanFiles(fullFiles, targetScratchPath)
            if (kind == JobKind.LEAN && targetPath !in leanFiles) {
                finishCall(HttpStatus.NotFound.subStatus("目标文件不存在于工作区: $targetPath"))
            }
            if (kind == JobKind.CHECK) {
                LeanImportsGenerator.regenerateImports(project.moduleRoot, leanFiles, jobConfig.allowedAxioms, sourceStore)
            }
            val payloadJson = if (stubs.isNotEmpty()) {
                dataJson.encodeToString(PendingMaintenancePayload(stagedStubs = stubs))
            } else null
            return leanFiles to payloadJson
        }

        val (preLeanFiles, prePayloadJson) = buildCheckManifestAndPayload(session, card)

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
            val (leanFiles, payloadJson) = if (lockedProject.headRevisionSeq == preHeadRevSeq && freshCard.kind != CardKind.MAINTENANCE && validatedStubs.isEmpty()) {
                val liveFull = workspaceManager.effectiveSessionFiles(
                    freshSess,
                    freshCard,
                    includeScratch = includeScratch,
                    persistTargetBlob = false,
                    computeTargetSha = true,
                )
                val liveLean = buildDiagnosticLeanFiles(liveFull, targetScratchPath)
                val ignoreGenerated = if (kind == JobKind.CHECK) generatedPaths else emptySet()
                val unchanged = liveLean.entries.filterNot { it.key in ignoreGenerated }.all { (k, v) -> preLeanFiles[k]?.sha256 == v.sha256 } &&
                    preLeanFiles.keys.filterNot { it in ignoreGenerated }.all { it in liveLean }
                if (unchanged) preLeanFiles to prePayloadJson else buildCheckManifestAndPayload(freshSess, freshCard)
            } else {
                buildCheckManifestAndPayload(freshSess, freshCard)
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

    private suspend fun validateAndBuildAcceptanceCandidate(
        project: ProjectRecord,
        card: CardRecord,
        headFiles: Map<String, FileEntry>,
        overlay: Map<String, FileEntry?>,
        rawStubs: Map<String, String>,
    ): AcceptanceCandidate {
        val changed = if (card.kind == CardKind.MAINTENANCE) {
            overlay.keys.sorted()
        } else {
            overlay.keys.filter { !it.startsWith("src/Targets/") }.sorted()
        }
        if (changed.isEmpty()) {
            finishCall(HttpStatus.BadRequest.subStatus("当前会话没有任何源码或文档变更"))
        }
        val outside = changed.filterNot { workspaceManager.ownsPath(card.ownedPaths, it) }
        if (outside.isNotEmpty()) {
            finishCall(HttpStatus.PathNotOwned.subStatus("存在越权修改的文件: ${outside.joinToString(", ")}"))
        }
        val effectiveFull = headFiles.toMutableMap()
        for ((path, entry) in overlay) {
            if (entry == null) effectiveFull.remove(path) else effectiveFull[path] = entry
        }
        for (deliv in card.deliverables) {
            val p = deliv.trimEnd('/')
            if (effectiveFull.keys.none { it == p || it.startsWith("$p/") }) {
                finishCall(HttpStatus.BadRequest.subStatus("缺少必需交付物: $deliv"))
            }
        }
        if (project.config.requireCardNotes && card.kind != CardKind.MAINTENANCE) {
            val notePath = "notes/${card.code}.tex"
            val noteEntry = effectiveFull[notePath]
                ?: finishCall(HttpStatus.BadRequest.subStatus("项目启用了 require_card_notes，缺少数学笔记 $notePath"))
            if (sourceStore.readObjectBytes(noteEntry.sha256).toString(Charsets.UTF_8).isBlank()) {
                finishCall(HttpStatus.BadRequest.subStatus("数学笔记 $notePath 不能为空"))
            }
        }
        val part = partitionMaintenanceTargets(project.id, headFiles, overlay, card)
        val stubs = validateMaintenanceStubs(project.moduleRoot, card, rawStubs, headFiles, overlay.keys)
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
            val msg = "${first.path}:${first.line}: forbidden '${first.token}': ${first.excerpt}"
            finishCall(
                HttpStatus.BadRequest.subStatus("源码预检未通过: $msg"),
                mapOf("errors" to scan.violations.map { "${it.path}:${it.line}: ${it.token}" })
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
        return AcceptanceCandidate(changed = changed, candidateFiles = candidateFiles, payload = payload)
    }

    suspend fun submitAcceptance(
        session: SessionRecord,
        req: FinishRequest,
    ): FinishResponse {
        if (req.review.isBlank()) {
            finishCall(HttpStatus.BadRequest.subStatus("正式验收必须提供非空的数学与范围审查说明 review"))
        }

        // Optimistically run overlay, deliverables, notes, and lexical source scan BEFORE locking the project row.
        val preProject = projects.findById(session.projectId)
            ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        if (preProject.status == ProjectStatus.ARCHIVED) {
            finishCall(HttpStatus.CardUnavailable.subStatus("项目已归档，禁止发起正式验收"))
        }
        val preCard = cards.findById(session.cardId)
            ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))
        if (preCard.kind == CardKind.GENESIS) {
            finishCall(HttpStatus.BadRequest.subStatus("GENESIS 卡片必须通过 /submit_terminal 提交终极 Card，不能直接 finish"))
        }
        val preHeadFiles = sourceStore.currentManifest(preProject.id)
        val preOverlay = workspaceManager.sessionOverlayChanges(session, LeanImportsGenerator.generatedPaths(preProject.moduleRoot), preHeadFiles, preCard)
        val preCandidate = validateAndBuildAcceptanceCandidate(preProject, preCard, preHeadFiles, preOverlay, req.stubFiles)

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
            val projectCards = cards.listByProject(project.id).associateBy { it.code }
            val missingDeps = card.dependsOn.filter { dep ->
                projectCards[dep]?.status?.isDependencySatisfied() != true
            }
            if (missingDeps.isNotEmpty()) {
                finishCall(HttpStatus.DependencyOrPathConflict.subStatus("依赖任务尚未完成: ${missingDeps.joinToString(", ")}"))
            }

            val headFiles = sourceStore.currentManifest(project.id)
            val overlay = workspaceManager.sessionOverlayChanges(freshSess, LeanImportsGenerator.generatedPaths(project.moduleRoot), headFiles, card)
            val fastPathValid = project.headRevisionSeq == preProject.headRevisionSeq &&
                overlay == preOverlay &&
                card.targetCode == preCard.targetCode &&
                card.ownedPaths == preCard.ownedPaths &&
                card.kind != CardKind.MAINTENANCE &&
                project.config.requireCardNotes == preProject.config.requireCardNotes
            val cand = if (fastPathValid) {
                preCandidate
            } else {
                // Re-run full validation against the actually committed snapshot to close any TOCTOU window.
                validateAndBuildAcceptanceCandidate(project, card, headFiles, overlay, req.stubFiles)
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
                val reason = "会话已不在验收状态 (${freshSession?.state})"
                jobs.markFinished(
                    id = freshJob.id,
                    state = JobState.CANCELLED,
                    exitCode = null,
                    failureReason = reason,
                    logExcerpt = jobLogStore.readLogTail(freshJob.id),
                )
                return@tx AcceptanceDispatchClaim.Aborted(lockedProject.id, projectChanged = false)
            }
            if (lockedProject.status == ProjectStatus.ARCHIVED) {
                val reason = "项目已归档，无法执行正式验收"
                jobs.markFinished(
                    id = freshJob.id,
                    state = JobState.CANCELLED,
                    exitCode = null,
                    failureReason = reason,
                    logExcerpt = jobLogStore.readLogTail(freshJob.id),
                )
                revertAcceptanceSessionInTx(freshSession.id, lockedProject.id, reason, lockedSession = freshSession)
                return@tx AcceptanceDispatchClaim.Aborted(lockedProject.id, projectChanged = true)
            }
            val card = freshJob.cardId?.let { cards.findById(it) }
            if (card == null || card.status.isVoided() || card.status.isTerminalComplete()) {
                val reason = "任务卡已不存在或已处于终态 (${card?.status})"
                jobs.markFinished(
                    id = freshJob.id,
                    state = JobState.CANCELLED,
                    exitCode = null,
                    failureReason = reason,
                    logExcerpt = jobLogStore.readLogTail(freshJob.id),
                )
                val reverted = revertAcceptanceSessionInTx(freshSession.id, lockedProject.id, reason, lockedSession = freshSession)
                return@tx AcceptanceDispatchClaim.Aborted(lockedProject.id, projectChanged = reverted)
            }

            val allProjectCards = cards.listByProject(lockedProject.id).associateBy { it.code }
            val missingDeps = card.dependsOn.filter { dep ->
                allProjectCards[dep]?.status?.isDependencySatisfied() != true
            }
            if (missingDeps.isNotEmpty()) {
                val reason = "依赖任务尚未完成: ${missingDeps.joinToString(", ")}"
                jobs.markFinished(
                    id = freshJob.id,
                    state = JobState.FAILED,
                    exitCode = null,
                    failureReason = reason,
                    logExcerpt = jobLogStore.readLogTail(freshJob.id),
                )
                revertAcceptanceSessionInTx(freshSession.id, lockedProject.id, reason, lockedSession = freshSession)
                return@tx AcceptanceDispatchClaim.Aborted(lockedProject.id, projectChanged = true)
            }

            val targetRevSeq = freshJob.targetMainlineRevisionSeq ?: 0L
            val maintPayload = if (card.kind == CardKind.MAINTENANCE) parseMaintenancePayload(freshJob.payloadJson) else null
            val currentTargetPath = card.targetPath
            val targetCodeChanged = if (!currentTargetPath.isNullOrBlank() && card.targetCode != null) {
                val currentSha = FileUtils.sha256Hex(card.targetCode.toByteArray(Charsets.UTF_8))
                freshJob.manifestFiles[currentTargetPath]?.sha256 != currentSha
            } else false

            if (card.kind == CardKind.MAINTENANCE && maintPayload != null && maintPayload.editedTargetCodes.isNotEmpty()) {
                val activeSessList = sessions.listActiveByProject(lockedProject.id)
                for (tc in maintPayload.editedTargetCodes) {
                    val tCard = allProjectCards[tc]
                    if (tCard == null || tCard.status.isVoided()) {
                        val goneReason = "目标卡片 $tc 在排队期间被删除或作废，请重新检查并提交 finish"
                        jobs.markFinished(
                            id = freshJob.id,
                            state = JobState.FAILED,
                            exitCode = null,
                            failureReason = goneReason,
                            logExcerpt = jobLogStore.readLogTail(freshJob.id),
                        )
                        revertAcceptanceSessionInTx(freshSession.id, lockedProject.id, goneReason, lockedSession = freshSession)
                        return@tx AcceptanceDispatchClaim.Aborted(lockedProject.id, projectChanged = true)
                    }
                    if (tCard.status == CardStatus.ACTIVE || activeSessList.any { it.cardId == tCard.id }) {
                        val busyReason = "目标卡片 $tc 当前正在活跃会话中，无法写入修复后的 targetCode"
                        jobs.markFinished(
                            id = freshJob.id,
                            state = JobState.FAILED,
                            exitCode = null,
                            failureReason = busyReason,
                            logExcerpt = jobLogStore.readLogTail(freshJob.id),
                        )
                        revertAcceptanceSessionInTx(freshSession.id, lockedProject.id, busyReason, lockedSession = freshSession)
                        return@tx AcceptanceDispatchClaim.Aborted(lockedProject.id, projectChanged = true)
                    }
                }
            }

            val editedTargetBaseChanged = if (card.kind == CardKind.MAINTENANCE && maintPayload != null) {
                maintPayload.targetBaseShas.any { (tc, expectedBaseSha) ->
                    val curSha = allProjectCards[tc]?.targetCode?.let { FileUtils.sha256Hex(it.toByteArray(Charsets.UTF_8)) }
                    curSha != expectedBaseSha
                }
            } else false

            val needsRefresh = lockedProject.headLeanRevisionSeq > targetRevSeq || targetCodeChanged || editedTargetBaseChanged
            var nextManifest = freshJob.manifestFiles
            var nextPayloadJson = freshJob.payloadJson
            var nextTargetSeq = freshJob.targetMainlineRevisionSeq
            var refreshedFromSeq: Long? = null
            var manifestUpdated = needsRefresh

            if (needsRefresh) {
                val headFiles = sourceStore.currentManifest(lockedProject.id)
                val rebuilt = rebuildAcceptanceCandidateInTx(lockedProject, freshSession, card, headFiles, maintPayload)
                if (rebuilt.errorReason != null) {
                    jobs.markFinished(
                        id = freshJob.id,
                        state = JobState.FAILED,
                        exitCode = null,
                        failureReason = rebuilt.errorReason,
                        logExcerpt = jobLogStore.readLogTail(freshJob.id),
                    )
                    revertAcceptanceSessionInTx(freshSession.id, lockedProject.id, rebuilt.errorReason, lockedSession = freshSession)
                    return@tx AcceptanceDispatchClaim.Aborted(lockedProject.id, projectChanged = true)
                }
                nextManifest = rebuilt.candidateFiles!!
                nextPayloadJson = rebuilt.payloadJson
                nextTargetSeq = lockedProject.headRevisionSeq
                refreshedFromSeq = targetRevSeq
            } else {
                val mutable = nextManifest.toMutableMap()
                val umbrellaPath = LeanImportsGenerator.umbrellaPath(lockedProject.moduleRoot)
                val prevUmbrella = mutable[umbrellaPath]?.sha256
                val prevAudit = mutable["test/Test/AxiomAudit.lean"]?.sha256
                LeanImportsGenerator.regenerateImports(lockedProject.moduleRoot, mutable, jobConfig.allowedAxioms, sourceStore)
                if (mutable[umbrellaPath]?.sha256 != prevUmbrella || mutable["test/Test/AxiomAudit.lean"]?.sha256 != prevAudit) {
                    nextManifest = mutable.toSortedMap()
                    manifestUpdated = true
                }
            }

            val claimed = jobs.markDispatchingWithCandidate(
                id = freshJob.id,
                workerNodeId = workerNodeId,
                newTargetMainlineSeq = if (needsRefresh) nextTargetSeq else null,
                newManifestFiles = if (manifestUpdated) nextManifest else null,
                newPayloadJson = nextPayloadJson,
                updatePayload = needsRefresh && card.kind == CardKind.MAINTENANCE,
                workerNodeName = workerNodeName,
            )
            if (!claimed) {
                return@tx AcceptanceDispatchClaim.Skipped
            }
            val dispatchedJob = freshJob.copy(
                state = JobState.DISPATCHING,
                workerNodeId = workerNodeId,
                targetMainlineRevisionSeq = nextTargetSeq,
                manifestFiles = nextManifest,
                payloadJson = if (needsRefresh && card.kind == CardKind.MAINTENANCE) nextPayloadJson else freshJob.payloadJson,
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
            failAcceptance(job, node.id, null, "节点 ${node.nodeName} 未获得管理员验收授权", excerpt, result)
            return
        }
        if (stateUpper == "CANCELLED") {
            buildArtifactStore.discardStagedArtifacts(job.id)
            val handled = SqlDatabase.tx {
                projects.lockForUpdate(job.projectId)
                val freshJob = jobs.lockForUpdate(job.id) ?: return@tx false
                if (!isJobResultFresh(freshJob, node.id, result.attempt)) return@tx false
                val marked = jobs.markFinished(
                    id = freshJob.id,
                    state = JobState.CANCELLED,
                    exitCode = result.exitCode,
                    failureReason = result.reason,
                    durationMs = result.durationMs,
                    prepareMs = result.prepareMs,
                    buildMs = result.buildMs,
                    auditMs = result.auditMs,
                    logExcerpt = excerpt,
                    logEndOffset = jobLogStore.currentSize(freshJob.id),
                    attemptSteps = progressTracker.getLiveSteps(freshJob.id.value, result.attempt),
                )
                if (!marked) return@tx false
                freshJob.sessionId?.let { revertAcceptanceSessionInTx(it, freshJob.projectId, result.reason) }
                true
            }
            if (handled) {
                progressTracker.clear(job.id.value)
                snapshotService.notifyChanged(job.projectId)
                snapshotService.notifyJobsChanged()
            }
            return
        }
        if (stateUpper != "PASSED" || result.exitCode != 0 || result.auditedDeclarations <= 0) {
            val reason = result.reason ?: when {
                result.exitCode == 0 && result.auditedDeclarations <= 0 -> "显式公理审计未通过或未检测到有效项目声明"
                else -> "正式验收构建失败 (exitCode=${result.exitCode})"
            }
            failAcceptance(job, node.id, result.exitCode, reason, excerpt, result)
            return
        }

        val (handled, notifyProject, promotedLeanRevSeq) = SqlDatabase.tx {
            val lockedProject = projects.lockForUpdate(job.projectId) ?: return@tx Triple(false, null, null)
            val freshJob = jobs.lockForUpdate(job.id) ?: return@tx Triple(false, null, null)
            if (!isJobResultFresh(freshJob, node.id, result.attempt)) return@tx Triple(false, null, null)
            if (result.runtimeEnvHash != lockedProject.runtimeEnvHash) {
                jobs.markFinished(freshJob.id, JobState.FAILED, result.exitCode, "节点工具链环境与项目 ${lockedProject.slug} 不一致", logExcerpt = excerpt, durationMs = result.durationMs)
                freshJob.sessionId?.let { revertAcceptanceSessionInTx(it, freshJob.projectId, "节点工具链环境不一致") }
                return@tx Triple(true, freshJob.projectId, null)
            }
            val freshSessId = freshJob.sessionId
            val freshSession = freshSessId?.let { sessions.lockForUpdate(it) }
            if (freshSession == null || freshSession.state != SessionState.REVIEW) {
                jobs.markFinished(freshJob.id, JobState.CANCELLED, result.exitCode, "会话已不在验收状态 (${freshSession?.state})", logExcerpt = excerpt, durationMs = result.durationMs)
                return@tx Triple(true, freshJob.projectId, null)
            }
            if (lockedProject.status == ProjectStatus.ARCHIVED) {
                val archivedReason = "项目已归档，无法合并验收结果"
                jobs.markFinished(freshJob.id, JobState.CANCELLED, result.exitCode, archivedReason, logExcerpt = excerpt, durationMs = result.durationMs)
                revertAcceptanceSessionInTx(freshSession.id, freshJob.projectId, archivedReason, lockedSession = freshSession)
                return@tx Triple(true, freshJob.projectId, null)
            }

            val targetRevSeq = freshJob.targetMainlineRevisionSeq ?: 0L
            val headFiles = sourceStore.currentManifest(freshJob.projectId)
            val card = freshJob.cardId?.let { cards.findById(it) }!!
            val maintPayload = if (card.kind == CardKind.MAINTENANCE) parseMaintenancePayload(freshJob.payloadJson) else null
            val currentTargetPath = card.targetPath
            val targetCodeChanged = if (!currentTargetPath.isNullOrBlank() && card.targetCode != null) {
                val currentSha = FileUtils.sha256Hex(card.targetCode.toByteArray(Charsets.UTF_8))
                freshJob.manifestFiles[currentTargetPath]?.sha256 != currentSha
            } else false

            if (card.kind == CardKind.MAINTENANCE && maintPayload != null && maintPayload.editedTargetCodes.isNotEmpty()) {
                val activeSessList = sessions.listActiveByProject(freshJob.projectId)
                for (tc in maintPayload.editedTargetCodes) {
                    val tCard = cards.findByProjectAndCode(freshJob.projectId, tc)
                    if (tCard == null || tCard.status.isVoided()) {
                        val goneReason = "目标卡片 $tc 在验收期间被删除或作废，请重新检查并提交 finish"
                        jobs.markFinished(freshJob.id, JobState.FAILED, result.exitCode, goneReason, durationMs = result.durationMs, logExcerpt = excerpt)
                        revertAcceptanceSessionInTx(freshJob.sessionId, freshJob.projectId, goneReason, lockedSession = freshSession)
                        return@tx Triple(true, freshJob.projectId, null)
                    }
                    if (tCard.status == CardStatus.ACTIVE || activeSessList.any { it.cardId == tCard.id }) {
                        val busyReason = "目标卡片 $tc 当前正在活跃会话中，无法写入修复后的 targetCode"
                        jobs.markFinished(freshJob.id, JobState.FAILED, result.exitCode, busyReason, durationMs = result.durationMs, logExcerpt = excerpt)
                        revertAcceptanceSessionInTx(freshJob.sessionId, freshJob.projectId, busyReason, lockedSession = freshSession)
                        return@tx Triple(true, freshJob.projectId, null)
                    }
                }
            }

            val editedTargetBaseChanged = if (card.kind == CardKind.MAINTENANCE && maintPayload != null) {
                maintPayload.targetBaseShas.any { (tc, expectedBaseSha) ->
                    val tCard = cards.findByProjectAndCode(freshJob.projectId, tc)
                    val curSha = tCard?.targetCode?.let { FileUtils.sha256Hex(it.toByteArray(Charsets.UTF_8)) }
                    curSha != expectedBaseSha
                }
            } else false

            // Rebase if Lean mainline advanced OR if targetCode changed while acceptance was running.
            if (lockedProject.headLeanRevisionSeq > targetRevSeq || targetCodeChanged || editedTargetBaseChanged) {
                if (freshJob.rebaseAttempt >= jobConfig.maxRebaseAttempts) {
                    val rebaseReason = if (targetCodeChanged || editedTargetBaseChanged) {
                        "验收期间卡片 targetCode 发生变更且超过最大自动重验次数，请重新提交 finish"
                    } else {
                        "验收期间主线 Lean 代码多次推进，超过最大自动重验次数，请重新提交 finish"
                    }
                    jobs.markFinished(
                        id = freshJob.id,
                        state = JobState.FAILED,
                        exitCode = result.exitCode,
                        failureReason = rebaseReason,
                        durationMs = result.durationMs,
                        logExcerpt = excerpt,
                    )
                    revertAcceptanceSessionInTx(freshSession.id, freshJob.projectId, rebaseReason, lockedSession = freshSession)
                    return@tx Triple(true, freshJob.projectId, null)
                }
                val rebuilt = rebuildAcceptanceCandidateInTx(lockedProject, freshSession, card, headFiles, maintPayload)
                if (rebuilt.errorReason != null) {
                    jobs.markFinished(
                        id = freshJob.id,
                        state = JobState.FAILED,
                        exitCode = result.exitCode,
                        failureReason = rebuilt.errorReason,
                        durationMs = result.durationMs,
                        logExcerpt = excerpt,
                    )
                    revertAcceptanceSessionInTx(freshSession.id, freshJob.projectId, rebuilt.errorReason, lockedSession = freshSession)
                    return@tx Triple(true, freshJob.projectId, null)
                }
                jobs.requeueForRebase(
                    id = freshJob.id,
                    newTargetMainlineSeq = lockedProject.headRevisionSeq,
                    newManifestFiles = rebuilt.candidateFiles!!,
                    newPayloadJson = rebuilt.payloadJson,
                    updatePayload = card.kind == CardKind.MAINTENANCE,
                    logEndOffset = jobLogStore.currentSize(freshJob.id),
                    attemptSteps = progressTracker.getLiveSteps(freshJob.id.value, result.attempt),
                )
                logger.info("Acceptance job ${freshJob.id.value} rebased onto Lean mainline #${lockedProject.headRevisionSeq} (targetChanged=$targetCodeChanged, editedTargetBaseChanged=$editedTargetBaseChanged, attempt ${freshJob.rebaseAttempt + 1})")
                return@tx Triple(true, null, null)
            }

            val overlay = workspaceManager.sessionOverlayChanges(freshSession, LeanImportsGenerator.generatedPaths(lockedProject.moduleRoot), headFiles, card)
            val part = partitionMaintenanceTargets(freshJob.projectId, headFiles, overlay, card)
            val stagedMap = maintPayload?.stagedTargets.orEmpty()
            // Defense-in-depth soundness check: every Lean build file in the overlay MUST match the worker-verified manifest or stagedTargets.
            val unverifiedLeanChange = overlay.entries.any { (path, entry) ->
                if (!SourceStore.isLeanBuildPath(path)) return@any false
                if (path in part.stagedTargets) {
                    entry == null || stagedMap[path]?.sha256 != entry.sha256
                } else {
                    if (entry == null) path in freshJob.manifestFiles else freshJob.manifestFiles[path]?.sha256 != entry.sha256
                }
            }
            if (unverifiedLeanChange) {
                val mismatchReason = "会话 Lean 源码与已验收作业清单不一致，拒绝合并；请重新提交 finish"
                jobs.markFinished(
                    id = freshJob.id,
                    state = JobState.FAILED,
                    exitCode = result.exitCode,
                    failureReason = mismatchReason,
                    durationMs = result.durationMs,
                    logExcerpt = excerpt,
                )
                revertAcceptanceSessionInTx(freshSession.id, freshJob.projectId, mismatchReason, lockedSession = freshSession)
                return@tx Triple(true, freshJob.projectId, null)
            }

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
        if (promotedLeanRevSeq != null) {
            runCatching {
                buildArtifactStore.promoteStagedArtifacts(job.id, result.attempt, promotedLeanRevSeq)
                projectDependencyService.pinSnapshotArtifactsForRevisionIfExists(job.projectId, promotedLeanRevSeq)
            }.onFailure { err ->
                logger.warning("Failed promoting verified build artifacts for job ${job.id.value}: ${err.message}")
            }
        } else {
            buildArtifactStore.discardStagedArtifacts(job.id)
        }
        if (notifyProject != null) {
            snapshotService.notifyChanged(notifyProject)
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
                finishCall(HttpStatus.BadRequest.subStatus("项目 '${lockedProject.slug}' 尚未初始化源码，无法执行重编译"))
            }
            val activeRebuild = jobs.findActiveRebuildForProject(lockedProject.id)
            if (activeRebuild != null) {
                finishCall(
                    HttpStatus.Conflict.subStatus(
                        "项目 '${lockedProject.slug}' 已有进行中的重编译校验作业 (${activeRebuild.id.value.take(8)}，状态 ${activeRebuild.state})"
                    )
                )
            }
            val headFiles = sourceStore.currentManifest(lockedProject.id)
            val leanFiles = SourceStore.filterLeanBuildFiles(headFiles)
            if ("lakefile.toml" !in leanFiles || "lean-toolchain" !in leanFiles) {
                finishCall(HttpStatus.BadRequest.subStatus("项目 '${lockedProject.slug}' 缺少 lakefile.toml 或 lean-toolchain"))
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
            "Queued REBUILD job ${created.id.value} for project=${project.slug} " +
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
            buildArtifactStore.discardStagedArtifacts(job.id)
            val handled = SqlDatabase.tx {
                projects.lockForUpdate(job.projectId)
                val freshJob = jobs.lockForUpdate(job.id) ?: return@tx false
                if (!isJobResultFresh(freshJob, node.id, result.attempt)) return@tx false
                jobs.markFinished(
                    id = freshJob.id,
                    state = JobState.FAILED,
                    exitCode = result.exitCode,
                    failureReason = "节点 ${node.nodeName} 未获得管理员验收授权，拒绝接收重编译缓存产物",
                    buildSeedUsed = result.buildSeedUsed,
                    durationMs = result.durationMs,
                    prepareMs = result.prepareMs,
                    buildMs = result.buildMs,
                    auditMs = result.auditMs,
                    logExcerpt = excerpt,
                    logEndOffset = jobLogStore.currentSize(freshJob.id),
                    attemptSteps = progressTracker.getLiveSteps(freshJob.id.value, result.attempt),
                )
            }
            if (handled) {
                progressTracker.clear(job.id.value)
                snapshotService.notifyChanged(job.projectId)
                snapshotService.notifyJobsChanged()
            }
            return
        }

        if (stateUpper == "CANCELLED") {
            buildArtifactStore.discardStagedArtifacts(job.id)
            val handled = SqlDatabase.tx {
                projects.lockForUpdate(job.projectId)
                val freshJob = jobs.lockForUpdate(job.id) ?: return@tx false
                if (!isJobResultFresh(freshJob, node.id, result.attempt)) return@tx false
                jobs.markFinished(
                    id = freshJob.id,
                    state = JobState.CANCELLED,
                    exitCode = result.exitCode,
                    failureReason = result.reason,
                    buildSeedUsed = result.buildSeedUsed,
                    durationMs = result.durationMs,
                    prepareMs = result.prepareMs,
                    buildMs = result.buildMs,
                    auditMs = result.auditMs,
                    logExcerpt = excerpt,
                    logEndOffset = jobLogStore.currentSize(freshJob.id),
                    attemptSteps = progressTracker.getLiveSteps(freshJob.id.value, result.attempt),
                )
            }
            if (handled) {
                progressTracker.clear(job.id.value)
                snapshotService.notifyChanged(job.projectId)
                snapshotService.notifyJobsChanged()
            }
            return
        }

        if (stateUpper != "PASSED" || result.exitCode != 0 || result.auditedDeclarations <= 0) {
            buildArtifactStore.discardStagedArtifacts(job.id)
            val reason = result.reason ?: when {
                result.exitCode == 0 && result.auditedDeclarations <= 0 -> "显式公理审计未通过或未检测到有效项目声明"
                else -> "项目全量重编译校验失败 (exitCode=${result.exitCode})"
            }
            val handled = SqlDatabase.tx {
                projects.lockForUpdate(job.projectId)
                val freshJob = jobs.lockForUpdate(job.id) ?: return@tx false
                if (!isJobResultFresh(freshJob, node.id, result.attempt)) return@tx false
                jobs.markFinished(
                    id = freshJob.id,
                    state = JobState.FAILED,
                    exitCode = result.exitCode,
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
            }
            if (handled) {
                progressTracker.clear(job.id.value)
                snapshotService.notifyChanged(job.projectId)
                snapshotService.notifyJobsChanged()
            }
            return
        }

        val (handled, promotedRevSeq) = SqlDatabase.tx {
            val lockedProject = projects.lockForUpdate(job.projectId) ?: return@tx (false to null)
            val freshJob = jobs.lockForUpdate(job.id) ?: return@tx (false to null)
            if (!isJobResultFresh(freshJob, node.id, result.attempt)) return@tx (false to null)
            if (result.runtimeEnvHash != lockedProject.runtimeEnvHash) {
                jobs.markFinished(
                    id = freshJob.id,
                    state = JobState.FAILED,
                    exitCode = result.exitCode,
                    failureReason = "节点工具链环境与项目 ${lockedProject.slug} 不一致",
                    buildSeedUsed = result.buildSeedUsed,
                    durationMs = result.durationMs,
                    prepareMs = result.prepareMs,
                    buildMs = result.buildMs,
                    auditMs = result.auditMs,
                    logExcerpt = excerpt,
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
                "Completed REBUILD job ${freshJob.id.value} for project=${lockedProject.slug} " +
                    "(targetLeanRev=#$targetRevSeq, headLeanRev=#${lockedProject.headLeanRevisionSeq}, " +
                    "promoteCache=$shouldPromote, decls=${result.auditedDeclarations})"
            )
            true to (if (shouldPromote) targetRevSeq else null)
        }
        if (!handled) return
        progressTracker.clear(job.id.value)

        if (promotedRevSeq != null) {
            runCatching {
                buildArtifactStore.promoteStagedArtifacts(job.id, result.attempt, promotedRevSeq)
                projectDependencyService.pinSnapshotArtifactsForRevisionIfExists(job.projectId, promotedRevSeq)
            }.onFailure { err ->
                logger.warning("Failed promoting verified build artifacts for REBUILD job ${job.id.value}: ${err.message}")
            }
        } else {
            buildArtifactStore.discardStagedArtifacts(job.id)
        }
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

    private suspend fun failAcceptance(
        job: JobSummary,
        nodeId: WorkerNodeId,
        exitCode: Int?,
        reason: String,
        excerpt: String,
        result: WorkerFrame.WorkerJobResult,
    ) {
        buildArtifactStore.discardStagedArtifacts(job.id)
        val handled = SqlDatabase.tx {
            projects.lockForUpdate(job.projectId)
            val freshJob = jobs.lockForUpdate(job.id) ?: return@tx false
            if (!isJobResultFresh(freshJob, nodeId, result.attempt)) return@tx false
            val marked = jobs.markFinished(
                id = freshJob.id,
                state = JobState.FAILED,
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
            val reverted = freshJob.sessionId?.let { revertAcceptanceSessionInTx(it, freshJob.projectId, reason) } ?: false
            if (!reverted) {
                projects.bumpStateVersion(freshJob.projectId)
            }
            true
        }
        if (handled) {
            progressTracker.clear(job.id.value)
            snapshotService.notifyChanged(job.projectId)
            snapshotService.notifyJobsChanged()
        }
    }

    suspend fun cancelJob(
        actor: AuthUser,
        jobId: JobId,
        expectedSessionId: SessionId? = null,
        reason: String? = null,
    ): CancelJobResponse {
        val preSummary = jobs.findSummaryById(jobId, includeLog = false)
            ?: finishCall(HttpStatus.NotFound.subStatus("作业不存在"))
        if (expectedSessionId != null && preSummary.sessionId != expectedSessionId) {
            finishCall(HttpStatus.NotFound.subStatus("作业不属于当前会话"))
        }
        val canAdminProject = actor.permission.isAdmin() || projectAdmins.isProjectAdmin(preSummary.projectId, actor.id)
        if (preSummary.userId != actor.id && !canAdminProject) {
            finishCall(HttpStatus.NotOwner.subStatus("无权取消他人的作业"))
        }
        if (preSummary.state.isTerminal()) {
            finishCall(HttpStatus.Conflict.subStatus("作业已处于终态 (${preSummary.state})，无法取消"))
        }

        val defaultReason = when {
            preSummary.userId == actor.id -> "已由用户 ${actor.username} 手动取消"
            actor.permission.isAdmin() -> "已由管理员 ${actor.username} 手动取消"
            else -> "已由项目管理员 ${actor.username} 手动取消"
        }
        val cancelReason = reason?.trim()?.takeIf { it.isNotEmpty() }?.take(500) ?: defaultReason

        val (cancelledJob, nextSessState, projectChanged) = SqlDatabase.tx {
            projects.lockForUpdate(preSummary.projectId)
                ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val freshJob = jobs.lockForUpdate(jobId)
                ?: finishCall(HttpStatus.NotFound.subStatus("作业不存在"))
            if (expectedSessionId != null && freshJob.sessionId != expectedSessionId) {
                finishCall(HttpStatus.NotFound.subStatus("作业不属于当前会话"))
            }
            if (freshJob.userId != actor.id && !actor.permission.isAdmin() && !projectAdmins.isProjectAdmin(freshJob.projectId, actor.id)) {
                finishCall(HttpStatus.NotOwner.subStatus("无权取消他人的作业"))
            }
            if (freshJob.state.isTerminal()) {
                finishCall(HttpStatus.Conflict.subStatus("作业已处于终态 (${freshJob.state})，无法取消"))
            }

            runCatching { jobLogStore.appendLog(freshJob.id, "\n[Voirilean] Cancelled: $cancelReason\n") }
            val excerpt = jobLogStore.readLogTail(freshJob.id)
            val marked = jobs.markFinished(
                id = freshJob.id,
                state = JobState.CANCELLED,
                exitCode = if (freshJob.workerNodeId != null) 143 else null,
                failureReason = cancelReason,
                logExcerpt = excerpt,
                logEndOffset = jobLogStore.currentSize(freshJob.id),
                attemptSteps = progressTracker.getLiveSteps(freshJob.id.value, freshJob.attempt),
            )
            if (!marked) {
                finishCall(HttpStatus.Conflict.subStatus("作业已结束，无法取消"))
            }

            val freshSess = freshJob.sessionId?.let { sessions.lockForUpdate(it) }
            if (freshJob.kind == JobKind.ACCEPTANCE && freshSess != null) {
                val reverted = revertAcceptanceSessionInTx(
                    sessionId = freshSess.id,
                    projectId = freshJob.projectId,
                    reason = cancelReason,
                    lockedSession = freshSess,
                )
                val sessState = if (reverted) SessionState.ACTIVE else freshSess.state
                Triple(freshJob, sessState, reverted)
            } else if (freshJob.kind == JobKind.REBUILD) {
                Triple(freshJob, null, true)
            } else {
                if (freshSess != null && freshSess.state.isActive()) {
                    sessions.touchActivity(freshSess.id, Clock.System.now() + sessionConfig.inactivityTimeoutSeconds.seconds)
                }
                Triple(freshJob, freshSess?.state, false)
            }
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
