package dev.voirilyn.voirilean.jobs

import dev.voirilyn.voirilean.config.fileConfig
import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.config.sessionConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.source.LeanImportsGenerator
import dev.voirilyn.voirilean.source.MergeEngine
import dev.voirilyn.voirilean.source.SourceChecks
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.source.WorkspaceManager
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.HttpStatus
import kotlinx.datetime.Clock
import java.io.File
import java.io.RandomAccessFile
import kotlin.time.Duration.Companion.seconds

class AcceptanceService(
    private val projects: Projects,
    private val sessions: Sessions,
    private val cards: Cards,
    private val acceptances: Acceptances,
    private val workerNodes: WorkerNodes,
    private val workerRegistry: WorkerRegistry,
    private val sourceStore: SourceStore,
    private val workspaceManager: WorkspaceManager,
    private val mergeEngine: MergeEngine,
    private val snapshotService: PanelSnapshotService,
) {
    private val logger = VoirileanLogger.getLogger<AcceptanceService>()

    private fun prepareCandidateManifest(
        mergedManifest: TreeManifest,
        card: CardRecord,
    ): TreeManifest {
        val mutable = mergedManifest.files.toMutableMap()
        if (!card.targetPath.isNullOrBlank() && card.targetCode != null) {
            mutable[card.targetPath] = sourceStore.putObjectBytes(card.targetCode.toByteArray(Charsets.UTF_8))
        }
        LeanImportsGenerator.regenerateImports(mutable, jobConfig.allowedAxioms, sourceStore)
        return sourceStore.buildManifest(mutable)
    }

    suspend fun submitAcceptance(
        user: AuthUser,
        session: SessionRecord,
        req: FinishRequest,
    ): FinishResponse {
        if (!session.state.isEditable()) {
            finishCall(HttpStatus.InvalidSessionState.subStatus("当前会话状态 (${session.state}) 不允许发起验收"))
        }
        if (acceptances.listActiveBySession(session.id).isNotEmpty()) {
            finishCall(HttpStatus.JobInFlight.subStatus("当前会话已有进行中的正式验收"))
        }
        if (req.review.isBlank()) {
            finishCall(HttpStatus.BadRequest.subStatus("正式验收必须提供非空的数学与范围审查说明 review"))
        }

        val accId = AcceptanceId.random()
        val (project, prepared) = sourceStore.integrationLock(session.projectId).withLock {
            val project = projects.findById(session.projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val card = cards.findById(session.cardId) ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))
            if (card.kind == CardKind.GENESIS) {
                finishCall(HttpStatus.BadRequest.subStatus("GENESIS 卡片必须通过 /submit_terminal 提交终极 Card，不能直接 finish"))
            }
            val projectCards = cards.listByProject(project.id).associateBy { it.code }
            val missingDeps = card.dependsOn.filter { dep ->
                val code = CardId(dep).cardCode()
                projectCards[code]?.status?.isTerminalComplete() != true
            }
            if (missingDeps.isNotEmpty()) {
                finishCall(HttpStatus.DependencyOrPathConflict.subStatus("依赖任务尚未完成: ${missingDeps.joinToString(", ")}"))
            }

            val wsDir = workspaceManager.workspaceDir(session.id)
            if (!wsDir.isDirectory) finishCall(HttpStatus.NotFound.subStatus("会话工作区目录不存在"))

            val baseManifest = sourceStore.revisionManifest(project.id, session.baseRevisionId)
            val wsManifest = sourceStore.ingestDirectory(wsDir)
            val excludedPrefixes = listOf(fileConfig.scratchPrefix, "src/Targets/")

            // Verify locked target wasn't corrupted if present in workspace
            if (!card.targetPath.isNullOrBlank() && card.targetSha256 != null) {
                val wsTarget = wsManifest.files[card.targetPath]
                if (wsTarget != null && wsTarget.sha256 != card.targetSha256) {
                    finishCall(
                        HttpStatus.PathNotOwned.subStatus("锁定目标文件 ${card.targetPath} 被篡改 (expected=${card.targetSha256}, actual=${wsTarget.sha256})")
                    )
                }
            }

            val changed = (baseManifest.files.keys + wsManifest.files.keys)
                .distinct()
                .filter {
                    it !in LeanImportsGenerator.GENERATED_PATHS &&
                        excludedPrefixes.none { pref -> it.startsWith(pref) } &&
                        baseManifest.files[it]?.sha256 != wsManifest.files[it]?.sha256
                }
                .sorted()

            if (changed.isEmpty()) {
                finishCall(HttpStatus.BadRequest.subStatus("当前会话没有任何源码或文档变更"))
            }
            val outside = changed.filterNot { workspaceManager.ownsPath(card.ownedPaths, it) }
            if (outside.isNotEmpty()) {
                finishCall(HttpStatus.PathNotOwned.subStatus("存在越权修改的文件: ${outside.joinToString(", ")}"))
            }
            for (deliv in card.deliverables) {
                val p = deliv.trimEnd('/')
                val exists = wsManifest.files.keys.any { it == p || it.startsWith("$p/") }
                if (!exists) {
                    finishCall(HttpStatus.BadRequest.subStatus("缺少必需交付物: $deliv"))
                }
            }

            if (project.config.requireCardNotes) {
                val notePath = "notes/${card.code}.tex"
                val noteEntry = wsManifest.files[notePath]
                    ?: finishCall(HttpStatus.BadRequest.subStatus("项目启用了 require_card_notes，缺少数学笔记 $notePath"))
                val noteText = sourceStore.readObjectBytes(noteEntry.sha256).toString(Charsets.UTF_8)
                if (noteText.isBlank()) {
                    finishCall(HttpStatus.BadRequest.subStatus("数学笔记 $notePath 不能为空"))
                }
            }

            val targetPtr = sourceStore.currentPointer(project.id)
            val mainlineManifest = sourceStore.revisionManifest(project.id, targetPtr.revisionId)
            val merged = mergeEngine.threeWayMerge(
                baseManifest,
                wsManifest,
                mainlineManifest,
                sourceStore,
                LeanImportsGenerator.GENERATED_PATHS,
                excludedPrefixes,
            )
            when (merged) {
                is MergeEngine.MergeResult.Conflict -> {
                    sessions.updateState(session.id, SessionState.CONFLICT, failureReason = merged.reason)
                    finishCall(
                        HttpStatus.MergeConflict.subStatus(merged.reason),
                        MergeConflictDetail(merged.conflictFiles)
                    )
                }
                is MergeEngine.MergeResult.Merged -> {
                    val candidateManifest = prepareCandidateManifest(merged.manifest, card)
                    val scan = SourceChecks.scanManifest(
                        manifest = candidateManifest,
                        sourceStore = sourceStore,
                        forbiddenTokens = jobConfig.forbiddenTokens,
                        exemptPaths = project.config.allowSorryPaths.toSet(),
                    )
                    if (!scan.passed) {
                        val first = scan.violations.first()
                        val msg = "${first.path}:${first.line}: forbidden '${first.token}': ${first.excerpt}"
                        finishCall(
                            HttpStatus.BadRequest.subStatus("源码预检未通过: $msg"),
                            mapOf("errors" to scan.violations.map { "${it.path}:${it.line}: ${it.token}" })
                        )
                    }
                    val manifestRel = "jobs/acceptances/${accId.value}/manifest.json"
                    val logRel = "jobs/acceptances/${accId.value}/output.log"
                    sourceStore.writeJobManifest(manifestRel, candidateManifest)
                    File(dataDir, logRel).apply { parentFile?.mkdirs(); writeText("") }

                    sessions.updateState(session.id, SessionState.REVIEW, failureReason = null)
                    val rec = acceptances.create(
                        id = accId,
                        projectId = project.id,
                        sessionId = session.id,
                        cardId = session.cardId,
                        userId = user.id,
                        baseRevisionId = session.baseRevisionId,
                        targetMainlineRevisionId = targetPtr.revisionId,
                        candidateTreeHash = candidateManifest.treeHash,
                        manifestPath = manifestRel,
                        reviewText = req.review,
                        changedFiles = merged.changedFiles,
                        logPath = logRel,
                        rebaseAttempt = 1,
                    )
                    snapshotService.notifyChanged(project.id)
                    project to rec
                }
            }
        }

        val queuePos = acceptances.listQueued().indexOfFirst { it.id == accId }.let { if (it < 0) 1 else it + 1 }
        val warning = if (!workerRegistry.hasOnlineReadyWorker(project.runtimeLockSha256, requireAcceptance = true)) {
            "当前无匹配 runtimeLock (${project.runtimeLockSha256.take(12)}) 且授权验收的在线 Worker，验收作业已排队等待。"
        } else null

        return FinishResponse(
            acceptanceId = prepared.id,
            projectId = project.id,
            sessionId = session.id,
            state = prepared.state,
            baseRevisionId = prepared.baseRevisionId,
            targetMainlineRevisionId = prepared.targetMainlineRevisionId,
            candidateTreeHash = prepared.candidateTreeHash,
            changedFiles = prepared.changedFiles,
            queuePosition = queuePos,
            warning = warning,
            createdAt = prepared.createdAt,
        )
    }

    suspend fun handleWorkerResult(accId: AcceptanceId, node: WorkerNodeRecord, result: WorkerFrame.WorkerJobResult) {
        val acc = acceptances.findById(accId) ?: return
        if (acc.state.isTerminal()) return
        if (acc.workerNodeId != null && acc.workerNodeId != node.id) {
            logger.warning("Ignoring acceptance result for ${accId.value} from non-owner node ${node.nodeName} (${node.id})")
            return
        }
        val excerpt = readLogTail(acc.logPath)

        val project = projects.findById(acc.projectId)
        if (project == null) {
            failAcceptance(acc, result.exitCode, "项目已不存在", excerpt, result.durationMs, result.prepareMs, result.buildMs, result.auditMs)
            return
        }

        if (!node.allowAcceptance) {
            failAcceptance(acc, null, "节点 ${node.nodeName} 未获得管理员验收授权", excerpt, result.durationMs, result.prepareMs, result.buildMs, result.auditMs)
            return
        }
        if (result.runtimeLockSha256 != project.runtimeLockSha256) {
            failAcceptance(acc, result.exitCode, "节点工具链锁与项目 ${project.slug} 不一致", excerpt, result.durationMs, result.prepareMs, result.buildMs, result.auditMs)
            return
        }

        val stateUpper = result.state.uppercase()
        if (stateUpper == "RESOURCE_FAILED" && result.retryable && acc.attempt <= jobConfig.maxDiagnosticRetries) {
            acceptances.requeueResourceFailure(accId, result.reason)
            return
        }
        if (stateUpper == "CANCELLED") {
            acceptances.markFinished(
                accId, AcceptanceState.CANCELLED, result.exitCode, result.reason,
                logExcerpt = excerpt, durationMs = result.durationMs,
                prepareMs = result.prepareMs, buildMs = result.buildMs, auditMs = result.auditMs,
            )
            val sess = sessions.findById(acc.sessionId)
            if (sess != null && sess.state == SessionState.REVIEW) {
                sessions.updateState(acc.sessionId, SessionState.ACTIVE, failureReason = result.reason)
                sessions.touchActivity(acc.sessionId, Clock.System.now() + sessionConfig.inactivityTimeoutSeconds.seconds)
                snapshotService.notifyChanged(acc.projectId)
            }
            return
        }
        if (stateUpper != "PASSED" || result.exitCode != 0 || !result.auditPassed || result.auditedDeclarations <= 0) {
            val reason = result.reason ?: when {
                !result.auditPassed -> "显式公理审计未通过"
                result.auditedDeclarations <= 0 -> "公理审计未检测到任何有效项目声明"
                else -> "正式验收构建失败 (exitCode=${result.exitCode})"
            }
            failAcceptance(acc, result.exitCode, reason, excerpt, result.durationMs, result.prepareMs, result.buildMs, result.auditMs)
            return
        }
        if (result.sourceTreeHash != acc.candidateTreeHash) {
            failAcceptance(acc, result.exitCode, "回执源码树哈希与候选树不一致", excerpt, result.durationMs, result.prepareMs, result.buildMs, result.auditMs)
            return
        }

        sourceStore.integrationLock(acc.projectId).withLock {
            val freshSession = sessions.findById(acc.sessionId)
            if (freshSession == null || !freshSession.state.isActive()) {
                acceptances.markFinished(accId, AcceptanceState.CANCELLED, result.exitCode, "会话已结束", logExcerpt = excerpt, durationMs = result.durationMs)
                return@withLock
            }
            val currentPtr = sourceStore.currentPointer(acc.projectId)
            if (currentPtr.revisionId != acc.targetMainlineRevisionId) {
                if (acc.rebaseAttempt >= jobConfig.maxRebaseAttempts) {
                    acceptances.markFinished(
                        id = accId,
                        state = AcceptanceState.CONFLICT,
                        exitCode = result.exitCode,
                        failureReason = "验收期间主线多次推进，超过最大自动重检次数",
                        durationMs = result.durationMs,
                        logExcerpt = excerpt,
                    )
                    sessions.updateState(acc.sessionId, SessionState.CONFLICT, failureReason = "主线已更新，请执行 refresh 后重试")
                    snapshotService.notifyChanged(acc.projectId)
                    return@withLock
                }
                val wsDir = workspaceManager.workspaceDir(acc.sessionId)
                val baseManifest = sourceStore.revisionManifest(acc.projectId, acc.baseRevisionId)
                val wsManifest = sourceStore.ingestDirectory(wsDir)
                val mainlineManifest = sourceStore.revisionManifest(acc.projectId, currentPtr.revisionId)
                val card = cards.findById(acc.cardId)!!
                when (val remerged = mergeEngine.threeWayMerge(
                    baseManifest,
                    wsManifest,
                    mainlineManifest,
                    sourceStore,
                    LeanImportsGenerator.GENERATED_PATHS,
                    listOf(fileConfig.scratchPrefix, "src/Targets/"),
                )) {
                    is MergeEngine.MergeResult.Conflict -> {
                        acceptances.markFinished(
                            id = accId,
                            state = AcceptanceState.CONFLICT,
                            exitCode = result.exitCode,
                            failureReason = remerged.reason,
                            conflictFiles = remerged.conflictFiles,
                            durationMs = result.durationMs,
                            logExcerpt = excerpt,
                        )
                        sessions.updateState(acc.sessionId, SessionState.CONFLICT, failureReason = remerged.reason)
                        snapshotService.notifyChanged(acc.projectId)
                    }
                    is MergeEngine.MergeResult.Merged -> {
                        val nextCandidate = prepareCandidateManifest(remerged.manifest, card)
                        val newManifestRel = "jobs/acceptances/${acc.id.value}/manifest.json"
                        sourceStore.writeJobManifest(newManifestRel, nextCandidate)
                        acceptances.requeueForRebase(
                            id = accId,
                            newTargetMainline = currentPtr.revisionId,
                            newCandidateTreeHash = nextCandidate.treeHash,
                            newManifestPath = newManifestRel,
                            newRebaseAttempt = acc.rebaseAttempt + 1,
                        )
                        logger.info("Acceptance ${accId.value} rebased onto ${currentPtr.revisionId} (attempt ${acc.rebaseAttempt + 1})")
                    }
                }
                return@withLock
            }

            val candidateManifest = sourceStore.loadManifest(acc.manifestPath)
            val card = cards.findById(acc.cardId)!!

            // Final Target SHA-256 verification against locked DB contract
            if (!card.targetPath.isNullOrBlank() && card.targetSha256 != null) {
                val candTarget = candidateManifest.files[card.targetPath]
                if (candTarget == null || candTarget.sha256 != card.targetSha256) {
                    failAcceptance(acc, result.exitCode, "候选树缺少或篡改了锁定目标 ${card.targetPath}", excerpt, result.durationMs, result.prepareMs, result.buildMs, result.auditMs)
                    return@withLock
                }
            }

            val rev = sourceStore.publishNewRevision(
                projectId = acc.projectId,
                expectedParent = acc.targetMainlineRevisionId,
                newManifest = candidateManifest,
                cardId = acc.cardId,
                sessionId = acc.sessionId,
                acceptanceId = acc.id,
                authorUserId = acc.userId,
                changedPaths = acc.changedFiles,
                summary = "Integrate ${card.code}: ${card.title}",
            )

            workspaceManager.deleteWorkspace(acc.sessionId)
            sessions.updateState(
                id = acc.sessionId,
                state = SessionState.COMPLETED,
                publishedRevisionId = rev.id,
                clearWorkspace = true,
                finished = true,
            )
            val nextCardStatus = if (card.kind == CardKind.DESIGN) CardStatus.DESIGN else CardStatus.COMPLETED
            cards.updateStatus(
                id = card.id,
                status = nextCardStatus,
                reviewSummary = acc.reviewText,
                resultRevisionId = rev.id,
            )
            cards.refreshBlockedToReady(acc.projectId)

            if (card.kind == CardKind.TERMINAL && nextCardStatus == CardStatus.COMPLETED) {
                projects.updateProject(acc.projectId, status = ProjectStatus.COMPLETED)
                logger.info("Project '${acc.projectId}' reached COMPLETED via terminal card '${card.code}'!")
            }

            acceptances.markFinished(
                id = accId,
                state = AcceptanceState.PASSED,
                exitCode = 0,
                failureReason = null,
                auditPassed = result.auditPassed,
                auditedDeclarations = result.auditedDeclarations,
                publishedRevisionId = rev.id,
                durationMs = result.durationMs,
                logExcerpt = excerpt,
                prepareMs = result.prepareMs,
                buildMs = result.buildMs,
                auditMs = result.auditMs,
            )
            snapshotService.notifyChanged(acc.projectId)
            logger.info("Acceptance ${accId.value} passed and published revision=${rev.id} (seq=${rev.seq})")
        }
    }

    private suspend fun failAcceptance(
        acc: AcceptanceRecord,
        exitCode: Int?,
        reason: String,
        excerpt: String,
        durationMs: Long,
        prepareMs: Long? = null,
        buildMs: Long? = null,
        auditMs: Long? = null,
    ) {
        acceptances.markFinished(
            id = acc.id,
            state = AcceptanceState.FAILED,
            exitCode = exitCode,
            failureReason = reason,
            durationMs = durationMs,
            logExcerpt = excerpt,
            prepareMs = prepareMs,
            buildMs = buildMs,
            auditMs = auditMs,
        )
        sessions.updateState(acc.sessionId, SessionState.VALIDATION_FAILED, failureReason = reason)
        sessions.touchActivity(acc.sessionId, Clock.System.now() + sessionConfig.inactivityTimeoutSeconds.seconds)
        snapshotService.notifyChanged(acc.projectId)
        logger.info("Acceptance ${acc.id.value} failed: $reason")
    }

    fun appendLog(logRelPath: String, chunk: String) {
        if (chunk.isEmpty()) return
        val logFile = FileUtils.resolveSafePath(dataDir, logRelPath)
        logFile.parentFile?.mkdirs()
        if (logFile.isFile && logFile.length() >= 32L * 1024 * 1024) return
        val capped = if (chunk.length > 262_144) chunk.take(262_144) else chunk
        logFile.appendText(capped, Charsets.UTF_8)
    }

    fun readLogTail(logRelPath: String, maxBytes: Int = 4096): String {
        val logFile = File(dataDir, logRelPath)
        if (!logFile.isFile) return ""
        val len = logFile.length()
        if (len <= 0L) return ""
        val start = (len - maxBytes).coerceAtLeast(0L)
        RandomAccessFile(logFile, "r").use { raf ->
            raf.seek(start)
            val buf = ByteArray((len - start).toInt())
            raf.readFully(buf)
            return buf.toString(Charsets.UTF_8)
        }
    }

    suspend fun readLogSlice(acc: AcceptanceRecord, offset: Long, limit: Int): JobLogSlice {
        val logFile = File(dataDir, acc.logPath)
        val safeOffset = offset.coerceAtLeast(0L)
        val safeLimit = limit.coerceIn(1, 262144)
        if (!logFile.isFile) {
            return JobLogSlice(acc.id.value, acc.state.name, safeOffset, safeOffset, acc.state.isTerminal(), "")
        }
        val len = logFile.length()
        if (safeOffset >= len) {
            return JobLogSlice(acc.id.value, acc.state.name, safeOffset, len, acc.state.isTerminal(), "")
        }
        val toRead = (len - safeOffset).coerceAtMost(safeLimit.toLong()).toInt()
        val buf = ByteArray(toRead)
        RandomAccessFile(logFile, "r").use { raf ->
            raf.seek(safeOffset)
            raf.readFully(buf)
        }
        val next = safeOffset + toRead
        return JobLogSlice(
            jobId = acc.id.value,
            state = acc.state.name,
            offset = safeOffset,
            nextOffset = next,
            eof = next >= len && acc.state.isTerminal(),
            content = buf.toString(Charsets.UTF_8),
        )
    }

    suspend fun listViewsForSession(sessionId: SessionId, limit: Int): List<AcceptanceView> {
        val list = acceptances.listBySession(sessionId, limit)
        val nodes = workerNodes.listAll().associateBy { it.id }
        return list.map { a ->
            AcceptanceView(
                id = a.id,
                projectId = a.projectId,
                state = a.state,
                phase = a.phase,
                workerNodeId = a.workerNodeId,
                workerNodeName = a.workerNodeId?.let { nodes[it]?.nodeName },
                slotIndex = a.slotIndex,
                baseRevisionId = a.baseRevisionId,
                targetMainlineRevisionId = a.targetMainlineRevisionId,
                candidateTreeHash = a.candidateTreeHash,
                publishedRevisionId = a.publishedRevisionId,
                changedFiles = a.changedFiles,
                conflictFiles = a.conflictFiles,
                auditPassed = a.auditPassed,
                auditedDeclarations = a.auditedDeclarations,
                rebaseAttempt = a.rebaseAttempt,
                attempt = a.attempt,
                exitCode = a.exitCode,
                failureReason = a.failureReason,
                durationMs = a.durationMs,
                logExcerpt = a.logExcerpt,
                createdAt = a.createdAt,
                startedAt = a.startedAt,
                finishedAt = a.finishedAt,
            )
        }
    }
}
