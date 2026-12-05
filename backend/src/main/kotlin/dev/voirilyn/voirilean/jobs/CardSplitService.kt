package dev.voirilyn.voirilean.jobs

import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.config.sessionConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.source.LeanImportsGenerator
import dev.voirilyn.voirilean.source.SourceChecks
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.source.WorkspaceManager
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.HttpStatus
import kotlinx.datetime.Clock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File

@Serializable
data class PendingSplitPayload(
    val splitId: SplitId,
    val projectId: ProjectId,
    val parentCardId: CardId,
    val sessionId: SessionId,
    val userId: UserId,
    val req: SplitCardRequest,
)

@Serializable
data class PendingTerminalPayload(
    val diagId: DiagnosticId,
    val projectId: ProjectId,
    val genesisCardId: CardId,
    val sessionId: SessionId,
    val userId: UserId,
    val req: SubmitTerminalRequest,
)

class CardSplitService(
    private val projects: Projects,
    private val cards: Cards,
    private val cardSplits: CardSplits,
    private val sessions: Sessions,
    private val diagnostics: Diagnostics,
    private val acceptances: Acceptances,
    private val sourceStore: SourceStore,
    private val workspaceManager: WorkspaceManager,
    private val snapshotService: PanelSnapshotService,
) {
    private val logger = VoirileanLogger.getLogger<CardSplitService>()

    private fun pendingSplitFile(projectId: ProjectId, splitId: SplitId): File =
        File(sourceStore.projectRootDir(projectId), "splits/${splitId.value}.json")

    fun stubPathsForSplit(projectId: ProjectId, splitId: SplitId): List<String> {
        val file = pendingSplitFile(projectId, splitId)
        if (!file.isFile) return emptyList()
        return runCatching {
            dataJson.decodeFromString<PendingSplitPayload>(file.readText()).req.stubFiles.keys.toList()
        }.getOrDefault(emptyList())
    }

    private fun pendingTerminalFile(projectId: ProjectId, diagId: DiagnosticId): File =
        File(sourceStore.projectRootDir(projectId), "terminal-checks/${diagId.value}.json")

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
        if (diagnostics.listActiveBySession(session.id).isNotEmpty() || acceptances.listActiveBySession(session.id).isNotEmpty()) {
            finishCall(HttpStatus.JobInFlight.subStatus("请等待当前进行中的诊断或验收完成后再拆卡"))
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
        val mainlineManifest = sourceStore.currentManifest(project.id)

        val validated = runCatching {
            CardGraphValidator.validateSplit(project, parentCard, allCards, mainlineManifest.files.keys, req)
        }.getOrElse { e ->
            finishCall(HttpStatus.BadRequest.subStatus(e.message ?: "拆卡参数或 DAG 校验失败"))
        }

        val splitId = SplitId.random()
        val diagId = DiagnosticId.random()
        val childIds = validated.children.map { CardId.of(project.id, it.code).value }
        val normalizedReq = req.copy(
            children = validated.children,
            rewireParentDependsOn = validated.rewireParentDependsOn,
            specFiles = validated.normalizedSpecFiles,
            stubFiles = validated.normalizedStubFiles,
        )

        cardSplits.create(
            id = splitId,
            projectId = project.id,
            parentCardId = parentCard.id,
            bySessionId = session.id,
            byUserId = user.id,
            childCardIds = childIds,
            specPaths = validated.normalizedSpecFiles.keys.toList(),
            parentPrevDependsOn = parentCard.dependsOn,
            parentPrevStatus = parentCard.status,
            splitTypecheckJobId = diagId,
            status = SplitStatus.PENDING_TYPECHECK,
        )

        val mergedFiles = mainlineManifest.files.toMutableMap()
        val targetPaths = mutableListOf<String>()
        for ((p, content) in validated.normalizedSpecFiles) {
            mergedFiles[p] = sourceStore.putObjectBytes(content.toByteArray(Charsets.UTF_8))
        }
        for ((p, content) in validated.normalizedStubFiles) {
            mergedFiles[p] = sourceStore.putObjectBytes(content.toByteArray(Charsets.UTF_8))
        }
        for (c in validated.children) {
            val tp = "src/Targets/${c.code}.lean"
            mergedFiles[tp] = sourceStore.putObjectBytes(c.targetCode.toByteArray(Charsets.UTF_8))
            targetPaths.add(tp)
        }
        LeanImportsGenerator.regenerateImports(mergedFiles, jobConfig.allowedAxioms, sourceStore)
        val checkManifest = sourceStore.buildManifest(mergedFiles)

        val manifestRel = "jobs/diagnostics/${diagId.value}/manifest.json"
        val logRel = "jobs/diagnostics/${diagId.value}/output.log"
        sourceStore.writeJobManifest(manifestRel, checkManifest)
        File(dataDir, logRel).apply { parentFile?.mkdirs(); writeText("") }

        FileUtils.atomicWriteText(
            pendingSplitFile(project.id, splitId),
            dataJson.encodeToString(PendingSplitPayload(splitId, project.id, parentCard.id, session.id, user.id, normalizedReq))
        )

        diagnostics.create(
            id = diagId,
            projectId = project.id,
            sessionId = session.id,
            cardId = parentCard.id,
            userId = user.id,
            splitId = splitId,
            kind = DiagnosticKind.SPLIT_TYPECHECK,
            targetPath = targetPaths.joinToString(","),
            sourceTreeHash = checkManifest.treeHash,
            manifestPath = manifestRel,
            logPath = logRel,
        )

        val warn = if (!hasReadyWorker(project.runtimeLockSha256)) {
            "当前无匹配 runtimeLock (${project.runtimeLockSha256.take(12)}) 的在线 Worker，SPLIT_TYPECHECK 已进入等待队列。"
        } else null

        return SplitCardResponse(
            splitId = splitId,
            parentCardId = parentCard.id,
            status = SplitStatus.PENDING_TYPECHECK,
            typecheckDiagnosticId = diagId,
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
        if (!sessionConfig.allowConcurrentJobsPerSession && diagnostics.listActiveBySession(session.id).isNotEmpty()) {
            finishCall(HttpStatus.JobInFlight.subStatus("当前会话已有未完成的诊断/预检作业"))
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
            if (norm in mainline.files) {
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

        val diagId = DiagnosticId.random()
        val mergedFiles = mainline.files.toMutableMap()
        for ((p, c) in normSpecs) {
            mergedFiles[p] = sourceStore.putObjectBytes(c.toByteArray(Charsets.UTF_8))
        }
        for ((p, c) in normStubs) {
            mergedFiles[p] = sourceStore.putObjectBytes(c.toByteArray(Charsets.UTF_8))
        }
        mergedFiles["src/Targets/TERMINAL.lean"] = sourceStore.putObjectBytes(req.targetCode.toByteArray(Charsets.UTF_8))
        LeanImportsGenerator.regenerateImports(mergedFiles, jobConfig.allowedAxioms, sourceStore)
        val checkManifest = sourceStore.buildManifest(mergedFiles)

        val manifestRel = "jobs/diagnostics/${diagId.value}/manifest.json"
        val logRel = "jobs/diagnostics/${diagId.value}/output.log"
        sourceStore.writeJobManifest(manifestRel, checkManifest)
        File(dataDir, logRel).apply { parentFile?.mkdirs(); writeText("") }

        val cleanReq = req.copy(ownedPaths = cleanOwned, specFiles = normSpecs, stubFiles = normStubs)
        FileUtils.atomicWriteText(
            pendingTerminalFile(project.id, diagId),
            dataJson.encodeToString(PendingTerminalPayload(diagId, project.id, card.id, session.id, user.id, cleanReq))
        )

        diagnostics.create(
            id = diagId,
            projectId = project.id,
            sessionId = session.id,
            cardId = card.id,
            userId = user.id,
            splitId = null,
            kind = DiagnosticKind.SPLIT_TYPECHECK,
            targetPath = "src/Targets/TERMINAL.lean",
            sourceTreeHash = checkManifest.treeHash,
            manifestPath = manifestRel,
            logPath = logRel,
        )

        val warn = if (!hasReadyWorker(project.runtimeLockSha256)) {
            "当前无匹配 runtimeLock (${project.runtimeLockSha256.take(12)}) 的在线 Worker，TERMINAL 预检已进入等待队列。"
        } else null

        val existingTerm = cards.findByProjectAndCode(project.id, "TERMINAL")
        val plannedTermCode = if (existingTerm == null) "TERMINAL" else {
            var idx = 2
            while (cards.findByProjectAndCode(project.id, "TERMINAL-$idx") != null) idx++
            "TERMINAL-$idx"
        }
        val termId = CardId.of(project.id, plannedTermCode)
        return SubmitTerminalResponse(
            terminalCardId = termId,
            terminalCardCode = plannedTermCode,
            status = if (project.config.requireTerminalApproval) CardStatus.PENDING_APPROVAL else CardStatus.READY,
            typecheckDiagnosticId = diagId,
            approvalRequired = project.config.requireTerminalApproval,
            warning = warn,
            message = "TERMINAL 预检已入队，通过后将完成 GENESIS 并创建 TERMINAL 卡。",
        )
    }

    suspend fun handleSplitTypecheckResult(diag: DiagnosticRecord, passed: Boolean, failureReason: String?): Boolean {
        if (diag.kind != DiagnosticKind.SPLIT_TYPECHECK) return false

        // Case 1: Split
        val spId = diag.splitId
        if (spId != null) {
            val payloadFile = pendingSplitFile(diag.projectId, spId)
            if (!passed) {
                cardSplits.markFailed(spId, failureReason ?: "SPLIT_TYPECHECK failed")
                payloadFile.delete()
                snapshotService.notifyChanged(diag.projectId)
                return true
            }
            if (!payloadFile.isFile) return true
            val payload = dataJson.decodeFromString<PendingSplitPayload>(payloadFile.readText())
            sourceStore.integrationLock(payload.projectId).withLock {
                val liveSession = sessions.findById(payload.sessionId)
                if (liveSession == null || !liveSession.state.isActive()) {
                    cardSplits.markFailed(spId, "Splitting session is no longer active")
                    throw IllegalStateException("Splitting session is no longer active")
                }
                val project = projects.findById(payload.projectId) ?: return@withLock
                val parentCard = cards.findById(payload.parentCardId) ?: return@withLock
                val allCards = cards.listByProject(project.id)
                val mainlineManifest = sourceStore.currentManifest(project.id)

                val validated = runCatching {
                    CardGraphValidator.validateSplit(project, parentCard, allCards, mainlineManifest.files.keys, payload.req)
                }.getOrElse { e ->
                    cardSplits.markFailed(spId, "Post-typecheck revalidation failed: ${e.message}")
                    throw IllegalStateException("Post-typecheck revalidation failed: ${e.message}", e)
                }

                // 1. Commit Specs to mainline (stubFiles are NEVER committed)
                var revId: RevisionId? = null
                if (validated.normalizedSpecFiles.isNotEmpty()) {
                    val rev = sourceStore.commitDirectFiles(
                        projectId = project.id,
                        updatedTextFiles = validated.normalizedSpecFiles,
                        cardId = parentCard.id,
                        sessionId = payload.sessionId,
                        authorUserId = payload.userId,
                        summary = "Publish Specs for split of ${parentCard.code} (${validated.normalizedSpecFiles.size} files)",
                    )
                    revId = rev.id
                }

                // 2. Insert child cards
                val existingCompletedCodes = allCards.filter { it.status.isTerminalComplete() }.map { it.code }.toSet()
                for (child in validated.children) {
                    val depsReady = child.dependsOn.all { it in existingCompletedCodes }
                    val childStatus = if (depsReady) CardStatus.READY else CardStatus.BLOCKED
                    val targetSha = FileUtils.sha256Hex(child.targetCode)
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
                        notesPaths = listOf("notes/${child.code}.tex"),
                        targetPath = "src/Targets/${child.code}.lean",
                        targetCode = child.targetCode,
                        targetSha256 = targetSha,
                        splitDepth = parentCard.splitDepth + 1,
                        createdBySplitId = spId,
                        createdBySessionId = payload.sessionId,
                        createdBy = payload.userId,
                    )
                }

                // 3. Close splitting session and update parent card dependencies
                workspaceManager.deleteWorkspace(payload.sessionId)
                sessions.updateState(
                    id = payload.sessionId,
                    state = SessionState.COMPLETED,
                    publishedRevisionId = revId,
                    clearWorkspace = true,
                    finished = true,
                )
                cards.updateAfterSplit(parentCard.id, validated.rewireParentDependsOn, CardStatus.BLOCKED)
                cards.refreshBlockedToReady(project.id)
                cardSplits.markApplied(spId)
                snapshotService.notifyChanged(project.id)
                logger.info("Applied split $spId on ${parentCard.code}: ${validated.children.map { it.code }}")
            }
            payloadFile.delete()
            return true
        }

        // Case 2: GENESIS submit_terminal
        val termFile = pendingTerminalFile(diag.projectId, diag.id)
        if (!termFile.isFile) return true
        if (!passed) {
            termFile.delete()
            snapshotService.notifyChanged(diag.projectId)
            return true
        }
        val payload = dataJson.decodeFromString<PendingTerminalPayload>(termFile.readText())
        sourceStore.integrationLock(payload.projectId).withLock {
            val liveSession = sessions.findById(payload.sessionId)
            if (liveSession == null || !liveSession.state.isActive()) {
                throw IllegalStateException("GENESIS session is no longer active")
            }
            val project = projects.findById(payload.projectId) ?: return@withLock
            val genesisCard = cards.findById(payload.genesisCardId) ?: return@withLock
            if (genesisCard.status.isTerminalComplete()) {
                throw IllegalStateException("GENESIS card is already completed")
            }
            if (project.terminalCardId != null) {
                val curTerm = cards.findById(project.terminalCardId)
                if (curTerm != null && !curTerm.status.isVoided()) {
                    throw IllegalStateException("Project already has active TERMINAL card ${curTerm.code}")
                }
            }
            val req = payload.req

            // Determine terminal card code and validate ownedPaths BEFORE mutating mainline
            val existingTerm = cards.findByProjectAndCode(project.id, "TERMINAL")
            val termCode = if (existingTerm == null) "TERMINAL" else {
                var idx = 2
                while (cards.findByProjectAndCode(project.id, "TERMINAL-$idx") != null) idx++
                "TERMINAL-$idx"
            }
            val strippedOwned = req.ownedPaths.filterNot { it.startsWith("notes/TERMINAL") && it.endsWith(".tex") }
            val cleanOwned = CardGraphValidator.validateOwnedImplPaths(strippedOwned, termCode)

            var revId = sourceStore.currentPointer(project.id).revisionId
            if (req.specFiles.isNotEmpty()) {
                val rev = sourceStore.commitDirectFiles(
                    projectId = project.id,
                    updatedTextFiles = req.specFiles,
                    cardId = genesisCard.id,
                    sessionId = payload.sessionId,
                    authorUserId = payload.userId,
                    summary = "Publish TERMINAL Specs for project ${project.slug}",
                )
                revId = rev.id
            }

            val initialTermStatus = if (project.config.requireTerminalApproval) {
                CardStatus.PENDING_APPROVAL
            } else {
                CardStatus.READY
            }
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
                notesPaths = listOf("notes/$termCode.tex"),
                targetPath = "src/Targets/$termCode.lean",
                targetCode = req.targetCode,
                targetSha256 = FileUtils.sha256Hex(req.targetCode),
                splitDepth = 0,
                createdBySessionId = payload.sessionId,
                createdBy = payload.userId,
            )

            workspaceManager.deleteWorkspace(payload.sessionId)
            sessions.updateState(
                id = payload.sessionId,
                state = SessionState.COMPLETED,
                publishedRevisionId = revId,
                clearWorkspace = true,
                finished = true,
            )
            cards.updateStatus(
                id = genesisCard.id,
                status = CardStatus.COMPLETED,
                reviewSummary = req.review,
                resultRevisionId = revId,
            )
            projects.updateProject(project.id, terminalCardId = termCard.id)
            cards.refreshBlockedToReady(project.id)
            snapshotService.notifyChanged(project.id)
            logger.info("GENESIS completed and TERMINAL card '$termCode' created (status=$initialTermStatus) in project ${project.id}")
        }
        termFile.delete()
        return true
    }
}
