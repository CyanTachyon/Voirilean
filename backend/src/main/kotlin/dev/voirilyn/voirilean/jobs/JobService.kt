package dev.voirilyn.voirilean.jobs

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
import dev.voirilyn.voirilean.source.SourceChecks
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.source.WorkspaceManager
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.HttpStatus
import kotlinx.datetime.Clock
import java.io.File
import java.io.RandomAccessFile
import kotlin.time.Duration.Companion.seconds

/**
 * Unified job submission, log management, and worker completion service for
 * LEAN, CHECK, ACCEPTANCE, SPLIT_TYPECHECK, and TERMINAL_TYPECHECK jobs.
 * Synchronous `SOURCE` checks run in-process without persisting a job row or log file.
 */
class JobService(
    private val projects: Projects,
    private val sessions: Sessions,
    private val cards: Cards,
    private val revisions: Revisions,
    private val jobs: Jobs,
    private val workerNodes: WorkerNodes,
    private val workerRegistry: WorkerRegistry,
    private val sourceStore: SourceStore,
    private val workspaceManager: WorkspaceManager,
    private val cardSplitService: CardSplitService,
    private val snapshotService: PanelSnapshotService,
) {
    private val logger = VoirileanLogger.getLogger<JobService>()

    private fun buildLeanCandidateFiles(
        mainlineFiles: Map<String, FileEntry>,
        overlayChanges: Map<String, FileEntry?>,
        card: CardRecord,
    ): Map<String, FileEntry> {
        val leanFiles = SourceStore.filterLeanBuildFiles(mainlineFiles).toMutableMap()
        for ((path, entry) in overlayChanges) {
            if (!SourceStore.isLeanBuildPath(path)) continue
            if (entry == null) leanFiles.remove(path) else leanFiles[path] = entry
        }
        if (!card.targetPath.isNullOrBlank() && card.targetCode != null) {
            leanFiles[card.targetPath] = sourceStore.putObjectBytes(card.targetCode.toByteArray(Charsets.UTF_8))
        }
        LeanImportsGenerator.regenerateImports(leanFiles, jobConfig.allowedAxioms, sourceStore)
        return leanFiles.toSortedMap()
    }

    suspend fun submitCheck(
        user: AuthUser,
        session: SessionRecord,
        req: CheckRequest,
    ): CheckResponse {
        if (!session.state.isEditable()) {
            finishCall(HttpStatus.InvalidSessionState.subStatus("当前会话状态 (${session.state}) 不允许发起诊断"))
        }
        val rawKind = (req.kind?.trim()?.uppercase() ?: if (req.path != null) "LEAN" else "CHECK")
        val project = projects.findById(session.projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        val card = cards.findById(session.cardId) ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))

        // Synchronous in-process SOURCE lint (zero DB row, zero manifest/log file!)
        if (rawKind == "SOURCE") {
            val fullFiles = workspaceManager.effectiveSessionFiles(session, card, includeScratch = false)
            val leanFiles = SourceStore.filterLeanBuildFiles(fullFiles).toMutableMap()
            LeanImportsGenerator.regenerateImports(leanFiles, jobConfig.allowedAxioms, sourceStore)
            val scan = SourceChecks.scanManifest(
                files = leanFiles,
                sourceStore = sourceStore,
                forbiddenTokens = jobConfig.forbiddenTokens,
                exemptPaths = project.config.allowSorryPaths.toSet(),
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
                queuePosition = 0,
                logExcerpt = text,
                createdAt = Clock.System.now(),
            )
        }

        if (!sessionConfig.allowConcurrentJobsPerSession && jobs.listActiveBySession(session.id).isNotEmpty()) {
            finishCall(HttpStatus.JobInFlight.subStatus("当前会话已有进行中的作业"))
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

        val fullFiles = workspaceManager.effectiveSessionFiles(session, card, includeScratch = false)
        val leanFiles = SourceStore.filterLeanBuildFiles(fullFiles).toMutableMap()
        if (kind == JobKind.LEAN && targetPath !in leanFiles) {
            finishCall(HttpStatus.NotFound.subStatus("目标文件不存在于工作区: $targetPath"))
        }
        LeanImportsGenerator.regenerateImports(leanFiles, jobConfig.allowedAxioms, sourceStore)

        val jobId = JobId.random()
        val logRel = "jobs/${jobId.value}.log"
        File(dataDir, logRel).apply { parentFile?.mkdirs(); writeText("") }

        val rec = jobs.create(
            id = jobId,
            projectId = project.id,
            sessionId = session.id,
            cardId = session.cardId,
            userId = user.id,
            kind = kind,
            targetPaths = targetPath?.let(::listOf) ?: emptyList(),
            manifestFiles = leanFiles,
        )
        snapshotService.notifyJobsChanged()

        val queuePos = jobs.listQueuedByKindSummaries(acceptanceOnly = false).indexOfFirst { it.id == jobId }.let { if (it < 0) 1 else it + 1 }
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
            queuePosition = queuePos,
            warning = warning,
            createdAt = rec.createdAt,
        )
    }

    suspend fun submitAcceptance(
        user: AuthUser,
        session: SessionRecord,
        req: FinishRequest,
    ): FinishResponse {
        if (req.review.isBlank()) {
            finishCall(HttpStatus.BadRequest.subStatus("正式验收必须提供非空的数学与范围审查说明 review"))
        }

        // Run disk-heavy overlay, notes check, and lexical source scan BEFORE acquiring the DB project row lock.
        val preProject = projects.findById(session.projectId)
            ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        val preCard = cards.findById(session.cardId)
            ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))
        if (preCard.kind == CardKind.GENESIS) {
            finishCall(HttpStatus.BadRequest.subStatus("GENESIS 卡片必须通过 /submit_terminal 提交终极 Card，不能直接 finish"))
        }
        val preOverlay = workspaceManager.sessionOverlayChanges(session, LeanImportsGenerator.GENERATED_PATHS)
        val preChanged = preOverlay.keys.filter { !it.startsWith("src/Targets/") }.sorted()
        if (preChanged.isEmpty()) {
            finishCall(HttpStatus.BadRequest.subStatus("当前会话没有任何源码或文档变更"))
        }
        val preOutside = preChanged.filterNot { workspaceManager.ownsPath(preCard.ownedPaths, it) }
        if (preOutside.isNotEmpty()) {
            finishCall(HttpStatus.PathNotOwned.subStatus("存在越权修改的文件: ${preOutside.joinToString(", ")}"))
        }
        val preHeadRev = sourceStore.currentRevision(preProject.id)
        val preEffectiveFull = preHeadRev.files.toMutableMap()
        for ((path, entry) in preOverlay) {
            if (entry == null) preEffectiveFull.remove(path) else preEffectiveFull[path] = entry
        }
        for (deliv in preCard.deliverables) {
            val p = deliv.trimEnd('/')
            val exists = preEffectiveFull.keys.any { it == p || it.startsWith("$p/") }
            if (!exists) {
                finishCall(HttpStatus.BadRequest.subStatus("缺少必需交付物: $deliv"))
            }
        }
        if (preProject.config.requireCardNotes) {
            val notePath = "notes/${preCard.code}.tex"
            val noteEntry = preEffectiveFull[notePath]
                ?: finishCall(HttpStatus.BadRequest.subStatus("项目启用了 require_card_notes，缺少数学笔记 $notePath"))
            val noteText = sourceStore.readObjectBytes(noteEntry.sha256).toString(Charsets.UTF_8)
            if (noteText.isBlank()) {
                finishCall(HttpStatus.BadRequest.subStatus("数学笔记 $notePath 不能为空"))
            }
        }
        val preCandidateFiles = buildLeanCandidateFiles(preHeadRev.files, preOverlay, preCard)
        val preScan = SourceChecks.scanManifest(
            files = preCandidateFiles,
            sourceStore = sourceStore,
            forbiddenTokens = jobConfig.forbiddenTokens,
            exemptPaths = preProject.config.allowSorryPaths.toSet(),
        )
        if (!preScan.passed) {
            val first = preScan.violations.first()
            val msg = "${first.path}:${first.line}: forbidden '${first.token}': ${first.excerpt}"
            finishCall(
                HttpStatus.BadRequest.subStatus("源码预检未通过: $msg"),
                mapOf("errors" to preScan.violations.map { "${it.path}:${it.line}: ${it.token}" })
            )
        }

        val jobId = JobId.random()
        val logRel = "jobs/${jobId.value}.log"
        File(dataDir, logRel).apply { parentFile?.mkdirs(); writeText("") }

        val (project, prepared) = SqlDatabase.tx {
            val project = projects.lockForUpdate(session.projectId)
                ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val freshSess = sessions.findById(session.id)
                ?: finishCall(HttpStatus.NotFound.subStatus("会话不存在"))
            if (!freshSess.state.isEditable()) {
                finishCall(HttpStatus.InvalidSessionState.subStatus("当前会话状态 (${freshSess.state}) 不允许发起验收"))
            }
            if (jobs.listActiveBySession(freshSess.id).isNotEmpty()) {
                finishCall(HttpStatus.JobInFlight.subStatus("当前会话已有进行中的作业"))
            }
            val card = cards.findById(freshSess.cardId) ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))
            val projectCards = cards.listByProject(project.id).associateBy { it.code }
            val missingDeps = card.dependsOn.filter { dep ->
                val code = CardId(dep).cardCode()
                projectCards[code]?.status?.isTerminalComplete() != true
            }
            if (missingDeps.isNotEmpty()) {
                finishCall(HttpStatus.DependencyOrPathConflict.subStatus("依赖任务尚未完成: ${missingDeps.joinToString(", ")}"))
            }

            val headRev = sourceStore.currentRevision(project.id)
            val overlay = workspaceManager.sessionOverlayChanges(freshSess, LeanImportsGenerator.GENERATED_PATHS)
            val changed = overlay.keys.filter { !it.startsWith("src/Targets/") }.sorted()
            if (changed.isEmpty()) {
                finishCall(HttpStatus.BadRequest.subStatus("当前会话没有任何源码或文档变更"))
            }
            val outside = changed.filterNot { workspaceManager.ownsPath(card.ownedPaths, it) }
            if (outside.isNotEmpty()) {
                finishCall(HttpStatus.PathNotOwned.subStatus("存在越权修改的文件: ${outside.joinToString(", ")}"))
            }
            val candidateFiles = if (headRev.id == preHeadRev.id && overlay == preOverlay) {
                preCandidateFiles
            } else {
                buildLeanCandidateFiles(headRev.files, overlay, card)
            }

            sessions.updateState(freshSess.id, SessionState.REVIEW, failureReason = null)
            val rec = jobs.create(
                id = jobId,
                projectId = project.id,
                sessionId = freshSess.id,
                cardId = freshSess.cardId,
                userId = user.id,
                kind = JobKind.ACCEPTANCE,
                targetPaths = card.targetPath?.let(::listOf) ?: emptyList(),
                targetMainlineRevisionId = headRev.id,
                manifestFiles = candidateFiles,
                changedFiles = changed,
                reviewText = req.review,
                rebaseAttempt = 0,
            )
            projects.bumpStateVersion(project.id)
            project to rec
        }

        snapshotService.notifyChanged(project.id)
        snapshotService.notifyJobsChanged()
        val queuePos = jobs.listQueuedByKindSummaries(acceptanceOnly = true).indexOfFirst { it.id == jobId }.let { if (it < 0) 1 else it + 1 }
        val warning = if (!workerRegistry.hasOnlineReadyWorker(project.runtimeEnvHash, requireAcceptance = true)) {
            "当前无匹配环境 (${project.leanToolchain}) 且授权验收的在线 Worker，验收作业已排队等待。"
        } else null

        return FinishResponse(
            jobId = prepared.id,
            projectId = project.id,
            sessionId = session.id,
            state = prepared.state,
            baseRevisionId = session.baseRevisionId,
            targetMainlineRevisionId = prepared.targetMainlineRevisionId ?: session.baseRevisionId,
            changedFiles = prepared.changedFiles,
            queuePosition = queuePos,
            warning = warning,
            createdAt = prepared.createdAt,
        )
    }

    suspend fun handleWorkerResult(jobId: JobId, node: WorkerNodeRecord, result: WorkerFrame.WorkerJobResult) {
        val job = jobs.findById(jobId) ?: return
        if (job.state.isTerminal()) return
        if (job.workerNodeId != null && job.workerNodeId != node.id) {
            logger.warning("Ignoring job result for ${jobId.value} from non-owner node ${node.nodeName} (${node.id})")
            return
        }
        if (result.attempt != job.attempt) {
            logger.warning("Ignoring stale job result for ${jobId.value}: expected attempt=${job.attempt}, got=${result.attempt}")
            return
        }
        val excerpt = readLogTail(job.logPath)
        val stateUpper = result.state.uppercase()

        if (stateUpper == "RESOURCE_FAILED" && result.retryable && job.attempt <= jobConfig.maxDiagnosticRetries) {
            jobs.requeue(jobId, result.reason)
            snapshotService.notifyJobsChanged()
            return
        }

        if (job.kind == JobKind.ACCEPTANCE) {
            handleAcceptanceResult(job, node, result, excerpt, stateUpper)
            return
        }

        // Non-acceptance jobs: LEAN / CHECK / SPLIT_TYPECHECK / TERMINAL_TYPECHECK
        val finalState = when (stateUpper) {
            "PASSED" -> if (result.exitCode == 0 && (job.kind != JobKind.CHECK || (result.auditPassed && result.auditedDeclarations > 0))) {
                JobState.PASSED
            } else {
                JobState.FAILED
            }
            "CANCELLED" -> JobState.CANCELLED
            "RESOURCE_FAILED" -> JobState.RESOURCE_FAILED
            else -> JobState.FAILED
        }
        val notifyProject = SqlDatabase.tx {
            var appliedState = finalState
            var appliedReason = result.reason ?: if (finalState == JobState.FAILED && job.kind == JobKind.CHECK && !result.auditPassed) {
                "显式公理审计未通过"
            } else null
            var changedProject: ProjectId? = null
            if (job.kind.isTypecheck()) {
                val applyErr = cardSplitService.applyTypecheckResult(
                    job = job,
                    passed = finalState == JobState.PASSED,
                    failureReason = appliedReason ?: excerpt.takeLast(500),
                )
                if (applyErr != null) {
                    appliedState = JobState.FAILED
                    appliedReason = applyErr
                }
                changedProject = job.projectId
            }
            jobs.markFinished(
                id = jobId,
                state = appliedState,
                exitCode = result.exitCode,
                failureReason = appliedReason,
                auditPassed = result.auditPassed,
                auditedDeclarations = result.auditedDeclarations,
                buildSeedUsed = result.buildSeedUsed,
                durationMs = result.durationMs,
                prepareMs = result.prepareMs,
                buildMs = result.buildMs,
                auditMs = result.auditMs,
                logExcerpt = excerpt,
            )
            changedProject
        }
        if (notifyProject != null) {
            snapshotService.notifyChanged(notifyProject)
        }
        snapshotService.notifyJobsChanged()
    }

    private suspend fun handleAcceptanceResult(
        job: JobRecord,
        node: WorkerNodeRecord,
        result: WorkerFrame.WorkerJobResult,
        excerpt: String,
        stateUpper: String,
    ) {
        val project = projects.findById(job.projectId)
        if (project == null) {
            failAcceptance(job, result.exitCode, "项目已不存在", excerpt, result)
            return
        }
        if (!node.allowAcceptance) {
            failAcceptance(job, null, "节点 ${node.nodeName} 未获得管理员验收授权", excerpt, result)
            return
        }
        if (result.runtimeEnvHash != project.runtimeEnvHash) {
            failAcceptance(job, result.exitCode, "节点工具链环境与项目 ${project.slug} 不一致", excerpt, result)
            return
        }
        if (stateUpper == "CANCELLED") {
            SqlDatabase.tx {
                jobs.markFinished(
                    id = job.id,
                    state = JobState.CANCELLED,
                    exitCode = result.exitCode,
                    failureReason = result.reason,
                    durationMs = result.durationMs,
                    prepareMs = result.prepareMs,
                    buildMs = result.buildMs,
                    auditMs = result.auditMs,
                    logExcerpt = excerpt,
                )
                val sess = sessions.findById(job.sessionId)
                if (sess != null && sess.state == SessionState.REVIEW) {
                    sessions.updateState(job.sessionId, SessionState.ACTIVE, failureReason = result.reason)
                    sessions.touchActivity(job.sessionId, Clock.System.now() + sessionConfig.inactivityTimeoutSeconds.seconds)
                    projects.bumpStateVersion(job.projectId)
                }
            }
            snapshotService.notifyChanged(job.projectId)
            snapshotService.notifyJobsChanged()
            return
        }
        if (stateUpper != "PASSED" || result.exitCode != 0 || !result.auditPassed || result.auditedDeclarations <= 0) {
            val reason = result.reason ?: when {
                !result.auditPassed -> "显式公理审计未通过"
                result.auditedDeclarations <= 0 -> "公理审计未检测到任何有效项目声明"
                else -> "正式验收构建失败 (exitCode=${result.exitCode})"
            }
            failAcceptance(job, result.exitCode, reason, excerpt, result)
            return
        }

        val notifyProject = SqlDatabase.tx {
            val lockedProject = projects.lockForUpdate(job.projectId) ?: return@tx null
            val freshSession = sessions.findById(job.sessionId)
            if (freshSession == null || !freshSession.state.isActive()) {
                jobs.markFinished(job.id, JobState.CANCELLED, result.exitCode, "会话已结束", logExcerpt = excerpt, durationMs = result.durationMs)
                return@tx job.projectId
            }

            val targetRevSeq = job.targetMainlineRevisionId?.let { revisions.findSeqById(it) } ?: 0L
            val headRev = sourceStore.currentRevision(job.projectId)

            // Only rebase if Lean files changed on mainline; concurrent docs/OVERVIEW edits are preserved without rebase!
            if (lockedProject.headLeanRevisionSeq > targetRevSeq) {
                if (job.rebaseAttempt >= jobConfig.maxRebaseAttempts) {
                    jobs.markFinished(
                        id = job.id,
                        state = JobState.FAILED,
                        exitCode = result.exitCode,
                        failureReason = "验收期间主线 Lean 代码多次推进，超过最大自动重验次数，请重新提交 finish",
                        durationMs = result.durationMs,
                        logExcerpt = excerpt,
                    )
                    sessions.updateState(job.sessionId, SessionState.VALIDATION_FAILED, failureReason = "主线已更新，请重新 check/finish")
                    projects.bumpStateVersion(job.projectId)
                    return@tx job.projectId
                }
                val card = cards.findById(job.cardId)!!
                val overlay = workspaceManager.sessionOverlayChanges(freshSession, LeanImportsGenerator.GENERATED_PATHS)
                val nextCandidate = buildLeanCandidateFiles(headRev.files, overlay, card)
                jobs.requeueForRebase(
                    id = job.id,
                    newTargetMainline = headRev.id,
                    newManifestFiles = nextCandidate,
                )
                logger.info("Acceptance job ${job.id.value} rebased onto Lean mainline #${headRev.seq} (attempt ${job.rebaseAttempt + 1})")
                return@tx null
            }

            val card = cards.findById(job.cardId)!!
            val overlay = workspaceManager.sessionOverlayChanges(freshSession, LeanImportsGenerator.GENERATED_PATHS)
            val rev = sourceStore.publishNewRevision(
                projectId = job.projectId,
                expectedLeanRevisionSeq = lockedProject.headLeanRevisionSeq,
                overlayChanges = overlay,
                card = card,
                sessionId = job.sessionId,
                jobId = job.id,
                authorUserId = job.userId,
                changedPaths = job.changedFiles,
                summary = "Integrate ${card.code}: ${card.title}",
            )

            workspaceManager.deleteWorkspace(job.sessionId)
            sessions.updateState(
                id = job.sessionId,
                state = SessionState.COMPLETED,
                publishedRevisionId = rev.id,
                finished = true,
            )
            val nextCardStatus = if (card.kind == CardKind.DESIGN) CardStatus.DESIGN else CardStatus.COMPLETED
            cards.updateStatus(
                id = card.id,
                status = nextCardStatus,
                reviewSummary = job.reviewText,
                resultRevisionId = rev.id,
            )
            cards.refreshBlockedToReady(job.projectId)

            if (card.kind == CardKind.TERMINAL) {
                projects.updateProject(job.projectId, status = ProjectStatus.COMPLETED)
                logger.info("TERMINAL card ${card.code} integrated; project ${job.projectId} marked COMPLETED!")
            }

            jobs.markFinished(
                id = job.id,
                state = JobState.PASSED,
                exitCode = 0,
                failureReason = null,
                publishedRevisionId = rev.id,
                auditPassed = true,
                auditedDeclarations = result.auditedDeclarations,
                buildSeedUsed = result.buildSeedUsed,
                durationMs = result.durationMs,
                prepareMs = result.prepareMs,
                buildMs = result.buildMs,
                auditMs = result.auditMs,
                logExcerpt = excerpt,
            )
            logger.info("Integrated card ${card.code} (project=${job.projectId}, session=${job.sessionId}, rev=${rev.id}, decls=${result.auditedDeclarations})")
            job.projectId
        }
        if (notifyProject != null) {
            snapshotService.notifyChanged(notifyProject)
        }
        snapshotService.notifyJobsChanged()
    }

    private suspend fun failAcceptance(
        job: JobRecord,
        exitCode: Int?,
        reason: String,
        excerpt: String,
        result: WorkerFrame.WorkerJobResult,
    ) {
        SqlDatabase.tx {
            jobs.markFinished(
                id = job.id,
                state = JobState.FAILED,
                exitCode = exitCode,
                failureReason = reason,
                auditPassed = false,
                auditedDeclarations = 0,
                buildSeedUsed = result.buildSeedUsed,
                durationMs = result.durationMs,
                prepareMs = result.prepareMs,
                buildMs = result.buildMs,
                auditMs = result.auditMs,
                logExcerpt = excerpt,
            )
            val sess = sessions.findById(job.sessionId)
            if (sess != null && sess.state.isActive()) {
                sessions.updateState(job.sessionId, SessionState.VALIDATION_FAILED, failureReason = reason)
                sessions.touchActivity(job.sessionId, Clock.System.now() + sessionConfig.inactivityTimeoutSeconds.seconds)
            }
            projects.bumpStateVersion(job.projectId)
        }
        snapshotService.notifyChanged(job.projectId)
        snapshotService.notifyJobsChanged()
    }

    fun appendLog(logRelPath: String, chunk: String) {
        if (chunk.isEmpty()) return
        val file = File(dataDir, logRelPath)
        if (file.exists() && file.length() >= MAX_LOG_FILE_BYTES) return
        file.parentFile?.mkdirs()
        file.appendText(chunk)
    }

    fun readLogTail(logRelPath: String, maxChars: Int = 4096): String {
        val file = File(dataDir, logRelPath)
        if (!file.isFile) return ""
        val len = file.length()
        val toRead = minOf(len, maxChars.toLong()).toInt()
        if (toRead <= 0) return ""
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(len - toRead)
            val buf = ByteArray(toRead)
            raf.readFully(buf)
            return buf.toString(Charsets.UTF_8)
        }
    }

    fun readLogSlice(job: JobSummary, offset: Long, limit: Int): JobLogSlice {
        val file = File(dataDir, job.logPath)
        val total = if (file.isFile) file.length() else 0L
        val safeOff = offset.coerceIn(0L, total)
        val safeLim = limit.coerceIn(1, 262144)
        val toRead = minOf(safeLim.toLong(), total - safeOff).toInt()
        val content = if (toRead > 0 && file.isFile) {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(safeOff)
                val buf = ByteArray(toRead)
                raf.readFully(buf)
                buf.toString(Charsets.UTF_8)
            }
        } else ""
        val nextOffset = safeOff + toRead
        val eof = job.state.isTerminal() && nextOffset >= total
        return JobLogSlice(
            jobId = job.id.value,
            state = job.state.name,
            phase = job.phase,
            offset = safeOff,
            nextOffset = nextOffset,
            totalBytes = total,
            eof = eof,
            content = content,
        )
    }

    suspend fun listViewsForSession(sessionId: SessionId, limit: Int = 30): List<JobView> {
        val list = jobs.listSummariesBySession(sessionId, limit)
        val nodeIds = list.mapNotNull { it.workerNodeId }.distinct()
        val nodeNames = nodeIds.mapNotNull { workerNodes.findById(it) }.associate { it.id to it.nodeName }
        return list.map { j ->
            JobView(
                id = j.id,
                projectId = j.projectId,
                splitId = j.splitId,
                kind = j.kind,
                targetPaths = j.targetPaths,
                state = j.state,
                phase = j.phase,
                workerNodeId = j.workerNodeId,
                workerNodeName = j.workerNodeId?.let { nodeNames[it] },
                slotIndex = j.slotIndex,
                targetMainlineRevisionId = j.targetMainlineRevisionId,
                publishedRevisionId = j.publishedRevisionId,
                changedFiles = j.changedFiles,
                auditPassed = j.auditPassed,
                auditedDeclarations = j.auditedDeclarations,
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

    companion object {
        private const val MAX_LOG_FILE_BYTES = 32L * 1024 * 1024
    }
}
