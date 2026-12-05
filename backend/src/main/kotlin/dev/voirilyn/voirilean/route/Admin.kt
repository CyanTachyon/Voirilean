package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.config.fileConfig
import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.config.systemConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataClass.AcceptanceId.Companion.toAcceptanceIdOrNull
import dev.voirilyn.voirilean.dataClass.DiagnosticId.Companion.toDiagnosticIdOrNull
import dev.voirilyn.voirilean.dataClass.SessionId.Companion.toSessionIdOrNull
import dev.voirilyn.voirilean.dataClass.SplitId.Companion.toSplitIdOrNull
import dev.voirilyn.voirilean.dataClass.UserId.Companion.toUserIdOrNull
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.RuntimeProvisionManager
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.jobs.CardGraphValidator
import dev.voirilyn.voirilean.jobs.CardSplitService
import dev.voirilyn.voirilean.jobs.SessionLifecycleService
import dev.voirilyn.voirilean.jobs.SplitRollbackService
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.route.utils.getPage
import dev.voirilyn.voirilean.route.utils.loginUser
import dev.voirilyn.voirilean.route.utils.requireAdmin
import dev.voirilyn.voirilean.source.SourceChecks
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.source.WorkspaceManager
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.getKoin
import io.ktor.http.content.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.routing.*
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray

fun Route.adminRoutes() = authenticate("auth-jwt") {
    val projects = getKoin().get<Projects>()
    val cards = getKoin().get<Cards>()
    val cardFeedbacks = getKoin().get<CardFeedbacks>()
    val users = getKoin().get<Users>()
    val sessions = getKoin().get<Sessions>()
    val diagnostics = getKoin().get<Diagnostics>()
    val acceptances = getKoin().get<Acceptances>()
    val sourceStore = getKoin().get<SourceStore>()
    val workspaceManager = getKoin().get<WorkspaceManager>()
    val sessionLifecycle = getKoin().get<SessionLifecycleService>()
    val splitRollbackService = getKoin().get<SplitRollbackService>()
    val cardSplitService = getKoin().get<CardSplitService>()
    val workerRegistry = getKoin().get<WorkerRegistry>()
    val runtimeProvisionManager = getKoin().get<RuntimeProvisionManager>()
    val snapshotService = getKoin().get<PanelSnapshotService>()

    suspend fun approveTerminalHandler(actor: AuthUser, rawId: String, projectIdParam: String?, req: AdminApproveTerminalRequest): CardDetail {
        if (!actor.permission.isAdmin() && !actor.canApproveTerminal) {
            finishCall(HttpStatus.Forbidden.subStatus("当前用户未获 TERMINAL 审批权限 (canApproveTerminal=false)"))
        }
        val card = if (rawId.contains(':')) {
            cards.findById(CardId(rawId))
        } else {
            val pid = projectIdParam?.toProjectIdOrNull()
                ?: projects.listAll().firstOrNull()?.id
                ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 projectId"))
            cards.findByProjectAndCode(pid, rawId)
        } ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))

        if (card.kind != CardKind.TERMINAL) {
            finishCall(HttpStatus.BadRequest.subStatus("只有 TERMINAL 卡片需要审批"))
        }
        val project = projects.findById(card.projectId) ?: finishCall(HttpStatus.NotFound)

        val rejected = SqlDatabase.tx {
            projects.lockForUpdate(project.id) ?: finishCall(HttpStatus.NotFound)
            val freshCard = cards.findById(card.id) ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))
            if (freshCard.status != CardStatus.PENDING_APPROVAL) {
                finishCall(HttpStatus.InvalidSessionState.subStatus("TERMINAL 卡片当前状态为 ${freshCard.status}，无法审批"))
            }
            if (req.approved) {
                val projectCards = cards.listByProject(project.id).associateBy { it.code }
                val depsDone = freshCard.dependsOn.all { projectCards[CardId(it).cardCode()]?.status?.isTerminalComplete() == true }
                val nextStatus = if (depsDone) CardStatus.READY else CardStatus.BLOCKED
                cards.approveTerminal(freshCard.id, actor.id, nextStatus)
                if (!req.reason.isNullOrBlank()) {
                    cardFeedbacks.create(project.id, freshCard.id, null, actor.id, null, FeedbackKind.HUMAN_NOTE, "APPROVED", req.reason)
                }
                projects.bumpStateVersion(project.id)
                null
            } else {
                freshCard
            }
        }
        if (rejected != null) {
            splitRollbackService.rollbackTerminalToGenesis(
                project,
                rejected,
                req.reason ?: "Rejected by ${actor.username}",
                workerRegistry,
            )
        }
        snapshotService.notifyChanged(project.id)
        val updated = cards.findById(card.id)!!
        return CardDetail(
            id = updated.id,
            projectId = updated.projectId,
            code = updated.code,
            title = updated.title,
            kind = updated.kind,
            groupCode = updated.groupCode,
            status = updated.status,
            priority = updated.priority,
            scope = updated.scope,
            description = updated.description,
            dependsOn = emptyList(),
            ownedPaths = updated.ownedPaths,
            deliverables = updated.deliverables,
            notesPaths = updated.notesPaths,
            targetPath = updated.targetPath,
            targetCode = updated.targetCode,
            splitDepth = updated.splitDepth,
            createdBySplitId = updated.createdBySplitId,
            invalidStatementStreak = updated.invalidStatementStreak,
            claimable = updated.status == CardStatus.READY,
            unclaimableReason = if (updated.status == CardStatus.READY) null else "状态为 ${updated.status}",
            activeSession = null,
            feedbacks = sessionLifecycle.loadFeedbackViews(updated.id),
            reviewSummary = updated.reviewSummary,
            resultRevisionId = updated.resultRevisionId,
            createdAt = updated.createdAt,
            updatedAt = updated.updatedAt,
        )
    }

    route("api") {
        get("/cards/{id}/approval-context") {
            val actor = call.loginUser
            if (!actor.permission.isAdmin() && !actor.canApproveTerminal) {
                finishCall(HttpStatus.Forbidden.subStatus("当前用户未获审批权限 (canApproveTerminal=false)"))
            }
            val rawId = call.parameters["id"] ?: finishCall(HttpStatus.BadRequest)
            val projectIdParam = call.request.queryParameters["projectId"]
            val card = if (rawId.contains(':')) {
                cards.findById(CardId(rawId))
            } else {
                val pid = projectIdParam?.toProjectIdOrNull()
                    ?: projects.listAll().firstOrNull()?.id
                    ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 projectId"))
                cards.findByProjectAndCode(pid, rawId)
            } ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))

            val project = projects.findById(card.projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val allCards = cards.listByProject(project.id)
            val allByCode = allCards.associateBy { it.code }
            val manifest = sourceStore.currentManifest(project.id)

            val depsView = card.dependsOn.map { dep ->
                val code = CardId(dep).cardCode()
                val dc = allByCode[code]
                CardDependencyView(dc?.id ?: CardId.of(project.id, code), code, dc?.title ?: code, dc?.status ?: CardStatus.PLANNED)
            }
            val detail = CardDetail(
                id = card.id,
                projectId = card.projectId,
                code = card.code,
                title = card.title,
                kind = card.kind,
                groupCode = card.groupCode,
                status = card.status,
                priority = card.priority,
                scope = card.scope,
                description = card.description,
                dependsOn = depsView,
                ownedPaths = card.ownedPaths,
                deliverables = card.deliverables,
                notesPaths = card.notesPaths,
                targetPath = card.targetPath,
                targetCode = card.targetCode,
                splitDepth = card.splitDepth,
                createdBySplitId = card.createdBySplitId,
                invalidStatementStreak = card.invalidStatementStreak,
                claimable = card.status == CardStatus.READY,
                unclaimableReason = if (card.status == CardStatus.READY) null else "状态为 ${card.status}",
                activeSession = null,
                feedbacks = sessionLifecycle.loadFeedbackViews(card.id),
                reviewSummary = card.reviewSummary,
                resultRevisionId = card.resultRevisionId,
                createdAt = card.createdAt,
                updatedAt = card.updatedAt,
            )

            val targetFile = if (!card.targetPath.isNullOrBlank() && card.targetCode != null) {
                val bytes = card.targetCode.toByteArray(Charsets.UTF_8)
                ApprovalReviewFile(
                    path = card.targetPath,
                    content = card.targetCode,
                    sha256 = FileUtils.sha256Hex(bytes),
                    size = bytes.size.toLong(),
                )
            } else null

            val specFiles = manifest.files.entries
                .filter { (p, _) -> p.startsWith("src/Specs/") && p.endsWith(".lean") }
                .sortedBy { it.key }
                .map { (p, entry) ->
                    val bytes = sourceStore.readObjectBytes(entry.sha256)
                    ApprovalReviewFile(
                        path = p,
                        content = bytes.toString(Charsets.UTF_8),
                        sha256 = entry.sha256,
                        size = entry.size,
                    )
                }

            val specCards = allCards
                .filter { !it.status.isVoided() && it.kind == CardKind.SPEC }
                .sortedBy { it.code }
                .map { sc ->
                    ApprovalSpecCardBrief(
                        code = sc.code,
                        title = sc.title,
                        status = sc.status,
                        ownedPaths = sc.ownedPaths,
                        targetPath = sc.targetPath,
                    )
                }

            val genesisReview = project.genesisCardId?.let { cards.findById(it)?.reviewSummary }
            finishCall(
                HttpStatus.OK,
                CardApprovalContextResponse(
                    card = detail,
                    targetFile = targetFile,
                    specFiles = specFiles,
                    specCards = specCards,
                    genesisReview = genesisReview,
                )
            )
        }

        post("/cards/{id}/approve") {
            val user = call.loginUser
            val id = call.parameters["id"] ?: finishCall(HttpStatus.BadRequest)
            val projectId = call.request.queryParameters["projectId"]
            val req = runCatching { call.receive<AdminApproveTerminalRequest>() }.getOrElse { AdminApproveTerminalRequest() }
            finishCall(HttpStatus.OK, approveTerminalHandler(user, id, projectId, req))
        }
    }

    route("api/admin") {
        get("/projects") {
            call.requireAdmin()
            finishCall(HttpStatus.OK, snapshotService.listProjectSummaries())
        }

        post("/projects") {
            val admin = call.requireAdmin()
            val req = call.receive<CreateProjectRequest>()
            val pid = req.slug.trim().toProjectIdOrNull()
                ?: finishCall(HttpStatus.BadRequest.subStatus("无效项目 slug (需匹配 ^[a-z0-9][a-z0-9_-]{1,47}$)"))
            if (req.title.isBlank()) finishCall(HttpStatus.BadRequest.subStatus("项目标题不能为空"))
            if (req.goal.isBlank()) finishCall(HttpStatus.BadRequest.subStatus("项目总目标 goal 不能为空"))
            if (projects.findById(pid) != null) {
                finishCall(HttpStatus.Conflict.subStatus("项目 '${pid.value}' 已存在"))
            }

            val cfg = req.config ?: ProjectPolicyConfig(
                maxChildrenPerSplit = systemConfig.defaultMaxChildrenPerSplit,
                maxSplitDepth = systemConfig.defaultMaxSplitDepth,
                invalidStatementThreshold = systemConfig.defaultInvalidStatementThreshold,
                deduplicateInvalidBySameUser = systemConfig.defaultDeduplicateInvalidBySameUser,
                requireTerminalApproval = systemConfig.defaultRequireTerminalApproval,
                autoRollbackGenesis = systemConfig.defaultAutoRollbackGenesis,
                requireCardNotes = systemConfig.defaultRequireCardNotes,
                autoGenerateImports = true,
            )

            val effectiveToolchain = req.leanToolchain.trim().ifBlank { "leanprover/lean4:v4.16.0" }
            val trimmedManifest = req.lakeManifestJson?.takeIf { it.isNotBlank() }
            if (trimmedManifest != null) {
                runCatching { kotlinx.serialization.json.Json.parseToJsonElement(trimmedManifest) }.getOrElse {
                    finishCall(HttpStatus.BadRequest.subStatus("lake-manifest.json 不是合法的 JSON"))
                }
            }
            val customLakefile = req.lakefileToml?.takeIf { it.isNotBlank() }
            val effectiveLakefile = if (customLakefile != null) {
                val missingLibs = dev.voirilyn.voirilean.source.LeanImportsGenerator.validateCustomLakefileToml(customLakefile)
                if (missingLibs.isNotEmpty()) {
                    finishCall(
                        HttpStatus.BadRequest.subStatus(
                            "自定义 lakefile.toml 缺少必需的 [[lean_lib]] 定义: ${missingLibs.joinToString(", ")}"
                        )
                    )
                }
                customLakefile
            } else if (req.useMathlib) {
                val rev = req.mathlibRev?.trim()?.takeIf { it.isNotBlank() }
                    ?: effectiveToolchain.substringAfter(':', effectiveToolchain).trim()
                dev.voirilyn.voirilean.source.LeanImportsGenerator.defaultLakefileToml(
                    pid,
                    useMathlib = true,
                    mathlibRev = rev,
                )
            } else {
                dev.voirilyn.voirilean.source.LeanImportsGenerator.defaultLakefileToml(pid)
            }
            val runtimeSha = sourceStore.computeRuntimeLockSha256(effectiveToolchain, effectiveLakefile, trimmedManifest)
            val genesisCode = "GENESIS"
            val genesisCardId = CardId.of(pid, genesisCode)

            // Pre-validate seedFiles and docs paths before committing project row to DB
            for (rawPath in req.seedFiles.keys) {
                runCatching { FileUtils.normalizeRelativePath(rawPath) }
                    .getOrElse { finishCall(HttpStatus.BadRequest.subStatus("无效 seedFiles 路径: $rawPath")) }
            }
            for (rawPath in req.docs.keys) {
                runCatching { FileUtils.normalizeRelativePath(rawPath) }
                    .getOrElse { finishCall(HttpStatus.BadRequest.subStatus("无效 docs 路径: $rawPath")) }
            }

            val createdProject = projects.create(
                id = pid,
                title = req.title.trim(),
                goal = req.goal.trim(),
                leanToolchain = effectiveToolchain,
                runtimeLockSha256 = runtimeSha,
                config = cfg,
                genesisCardId = genesisCardId,
                createdByUserId = admin.id,
            )

            try {
                sourceStore.initializeProject(
                    projectId = pid,
                    title = req.title.trim(),
                    goal = req.goal.trim(),
                    leanToolchain = effectiveToolchain,
                    overviewMarkdown = req.overviewMarkdown,
                    lakefileToml = effectiveLakefile,
                    lakeManifestJson = req.lakeManifestJson,
                    seedFiles = req.seedFiles,
                    docs = req.docs,
                    createdByUserId = admin.id,
                )
            } catch (t: Throwable) {
                runCatching { projects.deleteById(pid) }
                throw t
            }
            val genesisDesc = req.genesisDescription?.takeIf { it.isNotBlank() } ?: buildString {
                appendLine("项目 ${req.title} 的初始元卡片 (GENESIS)。")
                appendLine("请阅读 OVERVIEW.md 与 docs/ 下的参考文档，将项目总目标形式化，并通过 submit_terminal 提交 TERMINAL 卡片及公共 Specs/。")
                appendLine("总目标: ${req.goal.trim()}")
            }
            cards.insertCard(
                projectId = pid,
                code = genesisCode,
                title = "Initial Goal Formalization (GENESIS)",
                kind = CardKind.GENESIS,
                groupCode = "ROOT",
                status = CardStatus.READY,
                priority = 2000,
                scope = "Initial Formalization Bootstrap",
                description = genesisDesc,
                dependsOn = emptyList(),
                ownedPaths = listOf("notes/GENESIS.tex"),
                deliverables = emptyList(),
                notesPaths = listOf("notes/GENESIS.tex"),
                targetPath = null,
                targetCode = null,
                splitDepth = 0,
                createdBy = admin.id,
            )

            val spec = sourceStore.buildRuntimeSourceSpec(pid)
            runtimeProvisionManager.broadcastSpec(spec)
            snapshotService.notifyChanged(pid)

            val summary = snapshotService.listProjectSummaries().firstOrNull { it.id == pid }
                ?: ProjectSummary(
                    id = createdProject.id,
                    slug = createdProject.slug,
                    title = createdProject.title,
                    goal = createdProject.goal,
                    overviewPath = createdProject.overviewPath,
                    status = createdProject.status,
                    leanToolchain = createdProject.leanToolchain,
                    runtimeLockSha256 = createdProject.runtimeLockSha256,
                    config = createdProject.config,
                    genesisCardId = createdProject.genesisCardId,
                    terminalCardId = createdProject.terminalCardId,
                    headRevisionSeq = 1,
                    completedCards = 0,
                    totalCards = 1,
                    activeSessions = 0,
                    readyWorkers = 0,
                    createdAt = createdProject.createdAt,
                    updatedAt = createdProject.updatedAt,
                )
            finishCall(HttpStatus.Created, summary)
        }

        get("/projects/{id}") {
            call.requireAdmin()
            val pid = call.parameters["id"]?.toProjectIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val summary = snapshotService.listProjectSummaries().firstOrNull { it.id == pid }
                ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            finishCall(HttpStatus.OK, summary)
        }

        patch("/projects/{id}/config") {
            val admin = call.requireAdmin()
            val pid = call.parameters["id"]?.toProjectIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val existing = projects.findById(pid) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val req = call.receive<UpdateProjectConfigRequest>()

            val nextConfig = existing.config.copy(
                maxChildrenPerSplit = req.maxChildrenPerSplit ?: existing.config.maxChildrenPerSplit,
                maxSplitDepth = req.maxSplitDepth ?: existing.config.maxSplitDepth,
                invalidStatementThreshold = req.invalidStatementThreshold ?: existing.config.invalidStatementThreshold,
                deduplicateInvalidBySameUser = req.deduplicateInvalidBySameUser ?: existing.config.deduplicateInvalidBySameUser,
                requireTerminalApproval = req.requireTerminalApproval ?: existing.config.requireTerminalApproval,
                autoRollbackGenesis = req.autoRollbackGenesis ?: existing.config.autoRollbackGenesis,
                requireCardNotes = req.requireCardNotes ?: existing.config.requireCardNotes,
                autoGenerateImports = req.autoGenerateImports ?: existing.config.autoGenerateImports,
                allowSorryPaths = req.allowSorryPaths ?: existing.config.allowSorryPaths,
            )

            var nextRuntimeSha = existing.runtimeLockSha256
            val nextToolchain = req.leanToolchain?.trim()?.takeIf { it.isNotBlank() } ?: existing.leanToolchain
            SqlDatabase.tx {
                projects.lockForUpdate(pid) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
                if (nextToolchain != existing.leanToolchain) {
                    val oldSpec = sourceStore.buildRuntimeSourceSpec(pid)
                    nextRuntimeSha = sourceStore.computeRuntimeLockSha256(nextToolchain, oldSpec.lakefileToml, oldSpec.lakeManifestJson)
                    sourceStore.commitDirectFiles(
                        projectId = pid,
                        updatedTextFiles = mapOf("lean-toolchain" to "$nextToolchain\n"),
                        regenerateImports = false,
                        authorUserId = admin.id,
                        summary = "Update lean-toolchain to $nextToolchain",
                    )
                }

                projects.updateProject(
                    id = pid,
                    title = req.title,
                    goal = req.goal,
                    status = req.status,
                    leanToolchain = nextToolchain,
                    runtimeLockSha256 = nextRuntimeSha,
                    config = nextConfig,
                )
            }
            if (nextToolchain != existing.leanToolchain) {
                runtimeProvisionManager.broadcastSpec(sourceStore.buildRuntimeSourceSpec(pid))
            }
            snapshotService.notifyChanged(pid)
            finishCall(HttpStatus.OK, snapshotService.listProjectSummaries().first { it.id == pid })
        }

        put("/projects/{id}/overview") {
            val admin = call.requireAdmin()
            val pid = call.parameters["id"]?.toProjectIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            projects.findById(pid) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val req = call.receive<UpdateProjectOverviewRequest>()
            val rev = sourceStore.commitDirectFiles(
                projectId = pid,
                updatedTextFiles = mapOf("OVERVIEW.md" to req.content),
                regenerateImports = false,
                authorUserId = admin.id,
                summary = "Update OVERVIEW.md",
            )
            snapshotService.notifyChanged(pid)
            finishCall(HttpStatus.OK, mapOf("revisionId" to rev.id.value, "seq" to rev.seq.toString()))
        }

        fun normalizeDocsPath(raw: String): String {
            val cleaned = raw.trim().trimStart('/')
            if (cleaned.isEmpty() || cleaned == "docs") {
                finishCall(HttpStatus.BadRequest.subStatus("无效的 docs 文档路径: $raw"))
            }
            val norm = FileUtils.normalizeRelativePath(if (cleaned.startsWith("docs/")) cleaned else "docs/$cleaned")
            if (!norm.startsWith("docs/") || norm == "docs/") {
                finishCall(HttpStatus.BadRequest.subStatus("文档路径必须位于 docs/ 下: $norm"))
            }
            return norm
        }

        fun normalizeDocsDir(raw: String?): String {
            val cleaned = (raw ?: "").trim().trim('/')
            if (cleaned.isEmpty() || cleaned == "docs") return "docs"
            val norm = FileUtils.normalizeRelativePath(if (cleaned.startsWith("docs/")) cleaned else "docs/$cleaned")
            if (!norm.startsWith("docs/")) {
                finishCall(HttpStatus.BadRequest.subStatus("目录路径必须位于 docs/ 下: $norm"))
            }
            return norm
        }

        get("/projects/{id}/files") {
            call.requireAdmin()
            val pid = call.parameters["id"]?.toProjectIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            projects.findById(pid) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val entries = workspaceManager.listAllProjectFilesWithTargets(pid, cards.listByProject(pid))
            finishCall(HttpStatus.OK, entries)
        }

        get("/projects/{id}/docs") {
            call.requireAdmin()
            val pid = call.parameters["id"]?.toProjectIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            projects.findById(pid) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val entries = workspaceManager.listFilesInProject(pid, "docs", recursive = true)
            finishCall(HttpStatus.OK, entries)
        }

        post("/projects/{id}/docs") {
            val admin = call.requireAdmin()
            val pid = call.parameters["id"]?.toProjectIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            projects.findById(pid) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val req = call.receive<ProjectDocUploadRequest>()
            if (req.content.toByteArray(Charsets.UTF_8).size.toLong() > fileConfig.maxDocUploadBytes) {
                finishCall(HttpStatus.PayloadTooLarge.subStatus("文档大小超出上限"))
            }
            val docPath = normalizeDocsPath(req.path)
            val rev = sourceStore.commitDirectFiles(
                projectId = pid,
                updatedTextFiles = mapOf(docPath to req.content),
                regenerateImports = false,
                authorUserId = admin.id,
                summary = "Upload reference doc $docPath",
            )
            snapshotService.notifyChanged(pid)
            finishCall(HttpStatus.Created, mapOf("path" to docPath, "revisionId" to rev.id.value))
        }

        post("/projects/{id}/docs/batch") {
            val admin = call.requireAdmin()
            val pid = call.parameters["id"]?.toProjectIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            projects.findById(pid) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val req = call.receive<ProjectDocBatchUploadRequest>()
            if (req.files.isEmpty()) finishCall(HttpStatus.BadRequest.subStatus("files 不能为空"))
            val textMap = linkedMapOf<String, String>()
            for ((rawPath, text) in req.files) {
                if (text.toByteArray(Charsets.UTF_8).size.toLong() > fileConfig.maxDocUploadBytes) {
                    finishCall(HttpStatus.PayloadTooLarge.subStatus("文件 $rawPath 超出上传大小上限"))
                }
                textMap[normalizeDocsPath(rawPath)] = text
            }
            val rev = sourceStore.commitDirectFiles(
                projectId = pid,
                updatedTextFiles = textMap,
                regenerateImports = false,
                authorUserId = admin.id,
                summary = "Batch upload ${textMap.size} docs files",
            )
            snapshotService.notifyChanged(pid)
            finishCall(
                HttpStatus.Created,
                mapOf(
                    "count" to textMap.size.toString(),
                    "paths" to textMap.keys.joinToString(","),
                    "revisionId" to rev.id.value,
                )
            )
        }

        post("/projects/{id}/docs/upload") {
            val admin = call.requireAdmin()
            val pid = call.parameters["id"]?.toProjectIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            projects.findById(pid) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))

            val multipart = call.receiveMultipart(formFieldLimit = fileConfig.maxDocUploadBytes)
            var targetDir = call.request.queryParameters["dir"] ?: "docs"
            var explicitPath: String? = null
            val uploaded = linkedMapOf<String, ByteArray>()

            var totalUploadedBytes = 0L
            val maxBatchBytes = fileConfig.maxDocUploadBytes * 2L

            multipart.forEachPart { part ->
                try {
                    when (part) {
                        is PartData.FormItem -> {
                            when (part.name) {
                                "dir" -> targetDir = part.value
                                "path" -> explicitPath = part.value
                            }
                        }
                        is PartData.FileItem -> {
                            val rawName = explicitPath?.takeIf { it.isNotBlank() }
                                ?: part.originalFileName?.takeIf { it.isNotBlank() }
                                ?: "uploaded-${uploaded.size + 1}"
                            val normDir = normalizeDocsDir(targetDir)
                            val relName = rawName.replace('\\', '/').trimStart('/')
                            val destPath = if (explicitPath != null && (relName.startsWith("docs/") || relName.contains('/'))) {
                                normalizeDocsPath(relName)
                            } else {
                                normalizeDocsPath("$normDir/$relName")
                            }
                            val bytes = part.provider().readRemaining(fileConfig.maxDocUploadBytes + 1L).readByteArray()
                            if (bytes.size.toLong() > fileConfig.maxDocUploadBytes) {
                                finishCall(HttpStatus.PayloadTooLarge.subStatus("文件 $destPath 超出最大上传限制 (${fileConfig.maxDocUploadBytes} bytes)"))
                            }
                            totalUploadedBytes += bytes.size.toLong()
                            if (totalUploadedBytes > maxBatchBytes) {
                                finishCall(HttpStatus.PayloadTooLarge.subStatus("单次批量上传总大小超出限制 (${maxBatchBytes} bytes)"))
                            }
                            uploaded[destPath] = bytes
                            explicitPath = null
                        }
                        else -> Unit
                    }
                } finally {
                    part.dispose()
                }
            }

            if (uploaded.isEmpty()) {
                finishCall(HttpStatus.BadRequest.subStatus("未检测到上传文件"))
            }
            val rev = sourceStore.commitDirectFiles(
                projectId = pid,
                updatedTextFiles = emptyMap(),
                updatedBinaryFiles = uploaded,
                regenerateImports = false,
                authorUserId = admin.id,
                summary = "Upload ${uploaded.size} docs file(s)",
            )
            snapshotService.notifyChanged(pid)
            finishCall(
                HttpStatus.Created,
                mapOf(
                    "count" to uploaded.size.toString(),
                    "paths" to uploaded.keys.joinToString(","),
                    "revisionId" to rev.id.value,
                )
            )
        }

        post("/projects/{id}/docs/rename") {
            val admin = call.requireAdmin()
            val pid = call.parameters["id"]?.toProjectIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            projects.findById(pid) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val req = call.receive<ProjectDocRenameRequest>()
            val fromNorm = normalizeDocsPath(req.fromPath).trimEnd('/')
            val toNorm = normalizeDocsPath(req.toPath).trimEnd('/')
            if (fromNorm == toNorm) finishCall(HttpStatus.BadRequest.subStatus("源路径与目标路径相同"))
            if (toNorm.startsWith("$fromNorm/")) finishCall(HttpStatus.BadRequest.subStatus("不能移动到自身子目录"))

            val rev = SqlDatabase.tx {
                projects.lockForUpdate(pid) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
                val files = sourceStore.currentManifest(pid).files
                val copied = linkedMapOf<String, FileEntry>()
                val deleted = linkedSetOf<String>()

                val directEntry = files[fromNorm]
                if (directEntry != null) {
                    if (toNorm in files || files.keys.any { it.startsWith("$toNorm/") }) {
                        finishCall(HttpStatus.Conflict.subStatus("目标路径已存在: $toNorm"))
                    }
                    copied[toNorm] = directEntry
                    deleted += fromNorm
                } else {
                    val prefix = "$fromNorm/"
                    val matched = files.filterKeys { it.startsWith(prefix) }
                    if (matched.isEmpty()) {
                        finishCall(HttpStatus.NotFound.subStatus("源文档或目录不存在: $fromNorm"))
                    }
                    for ((oldKey, entry) in matched) {
                        val newKey = toNorm + "/" + oldKey.removePrefix(prefix)
                        if (newKey in files && !newKey.startsWith(prefix)) {
                            finishCall(HttpStatus.Conflict.subStatus("目标路径已存在冲突文件: $newKey"))
                        }
                        copied[newKey] = entry
                        deleted += oldKey
                    }
                }

                sourceStore.commitDirectFiles(
                    projectId = pid,
                    updatedTextFiles = emptyMap(),
                    copiedEntries = copied,
                    deletedPaths = deleted,
                    regenerateImports = false,
                    authorUserId = admin.id,
                    summary = "Rename/move $fromNorm -> $toNorm",
                )
            }
            snapshotService.notifyChanged(pid)
            finishCall(HttpStatus.OK, mapOf("fromPath" to fromNorm, "toPath" to toNorm, "revisionId" to rev.id.value))
        }

        delete("/projects/{id}/docs") {
            val admin = call.requireAdmin()
            val pid = call.parameters["id"]?.toProjectIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            projects.findById(pid) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val rawPath = call.request.queryParameters["path"] ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 path 参数"))
            val recursive = call.request.queryParameters["recursive"]?.toBooleanStrictOrNull() ?: false
            val norm = normalizeDocsPath(rawPath).trimEnd('/')
            if (norm == "docs/.keep") finishCall(HttpStatus.BadRequest.subStatus("不能删除 docs/.keep 根占位文件"))

            val (deletedCount, rev) = SqlDatabase.tx {
                projects.lockForUpdate(pid) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
                val files = sourceStore.currentManifest(pid).files
                val toDelete = linkedSetOf<String>()
                if (norm in files) {
                    toDelete += norm
                } else if (recursive) {
                    val prefix = "$norm/"
                    files.keys.filter { it.startsWith(prefix) }.forEach { toDelete += it }
                }
                if (toDelete.isEmpty()) {
                    finishCall(HttpStatus.NotFound.subStatus("文档或目录不存在: $norm"))
                }
                val r = sourceStore.commitDirectFiles(
                    projectId = pid,
                    updatedTextFiles = emptyMap(),
                    deletedPaths = toDelete,
                    regenerateImports = false,
                    authorUserId = admin.id,
                    summary = "Delete docs (${toDelete.size} file(s)) under $norm",
                )
                toDelete.size to r
            }
            snapshotService.notifyChanged(pid)
            finishCall(HttpStatus.OK, mapOf("deletedCount" to deletedCount.toString(), "revisionId" to rev.id.value))
        }

        post("/cards") {
            val admin = call.requireAdmin()
            val req = call.receive<AdminCreateCardRequest>()
            val project = projects.findById(req.projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在: ${req.projectId}"))
            if (!CARD_CODE_REGEX.matches(req.code)) finishCall(HttpStatus.BadRequest.subStatus("无效卡片代号"))
            if (cards.findByProjectAndCode(project.id, req.code) != null) {
                finishCall(HttpStatus.Conflict.subStatus("项目 ${project.slug} 中卡片代号 '${req.code}' 已存在"))
            }
            val cleanOwned = runCatching { CardGraphValidator.validateOwnedPaths(req.ownedPaths, req.code, req.kind) }
                .getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "ownedPaths 不合法")) }

            val allCardsList = cards.listByProject(project.id)
            if (req.kind == CardKind.SPEC) {
                val mainlineFiles = sourceStore.currentManifest(project.id).files.keys
                val specOwned = cleanOwned.filter { it.startsWith("src/Specs/") }
                val existingSpecs = allCardsList.filter { !it.status.isVoided() }.flatMap { it.ownedPaths.filter { p -> p.startsWith("src/Specs/") } }
                for (sp in specOwned) {
                    if (sp in mainlineFiles) {
                        finishCall(HttpStatus.Conflict.subStatus("Spec 文件 '$sp' 已存在于主线"))
                    }
                    if (CardGraphValidator.pathsOverlap(listOf(sp), existingSpecs)) {
                        finishCall(HttpStatus.Conflict.subStatus("Spec 路径 '$sp' 与已有卡片冲突"))
                    }
                }
            }

            var targetPath: String? = null
            if (!req.targetCode.isNullOrBlank()) {
                targetPath = "src/Targets/${req.code}.lean"
                val scan = SourceChecks.scanTexts(mapOf(targetPath to req.targetCode), jobConfig.forbiddenTokens)
                if (!scan.passed) {
                    val v = scan.violations.first()
                    finishCall(HttpStatus.BadRequest.subStatus("targetCode 包含禁用符号 '${v.token}' (line ${v.line})"))
                }
            }

            val allCards = allCardsList.associateBy { it.code }
            val normalizedDeps = req.dependsOn.map { CardId(it.trim()).cardCode() }.distinct()
            val unknownDeps = normalizedDeps.filter { it !in allCards || allCards[it]!!.status.isVoided() }
            if (unknownDeps.isNotEmpty()) {
                finishCall(HttpStatus.BadRequest.subStatus("未知或已作废前置依赖: ${unknownDeps.joinToString(", ")}"))
            }
            val depsDone = normalizedDeps.all { allCards[it]?.status?.isTerminalComplete() == true }
            val initialStatus = if (req.status == CardStatus.READY && !depsDone) CardStatus.BLOCKED else req.status
            val deliverables = req.deliverables ?: cleanOwned.filter {
                it.startsWith("src/Impl/") || (req.kind == CardKind.SPEC && it.startsWith("src/Specs/"))
            }
            val notesPaths = if (req.notesPaths.isEmpty()) listOf("notes/${req.code}.tex") else req.notesPaths

            val created = SqlDatabase.tx {
                val c = cards.insertCard(
                    projectId = project.id,
                    code = req.code,
                    title = req.title,
                    kind = req.kind,
                    groupCode = req.groupCode,
                    status = initialStatus,
                    priority = req.priority,
                    scope = req.scope,
                    description = req.description,
                    dependsOn = normalizedDeps,
                    ownedPaths = cleanOwned,
                    deliverables = deliverables,
                    notesPaths = notesPaths,
                    targetPath = targetPath,
                    targetCode = req.targetCode,
                    createdBy = admin.id,
                )
                projects.bumpStateVersion(project.id)
                c
            }
            snapshotService.notifyChanged(project.id)
            finishCall(
                HttpStatus.Created,
                CardDetail(
                    id = created.id,
                    projectId = created.projectId,
                    code = created.code,
                    title = created.title,
                    kind = created.kind,
                    groupCode = created.groupCode,
                    status = created.status,
                    priority = created.priority,
                    scope = created.scope,
                    description = created.description,
                    dependsOn = created.dependsOn.map { d ->
                        val dc = allCards[d]
                        CardDependencyView(dc?.id ?: CardId.of(project.id, d), d, dc?.title ?: d, dc?.status ?: CardStatus.PLANNED)
                    },
                    ownedPaths = created.ownedPaths,
                    deliverables = created.deliverables,
                    notesPaths = created.notesPaths,
                    targetPath = created.targetPath,
                    targetCode = created.targetCode,
                    splitDepth = created.splitDepth,
                    createdBySplitId = created.createdBySplitId,
                    invalidStatementStreak = created.invalidStatementStreak,
                    claimable = created.status == CardStatus.READY && depsDone,
                    unclaimableReason = if (depsDone) null else "前置依赖未完成",
                    activeSession = null,
                    feedbacks = emptyList(),
                    reviewSummary = created.reviewSummary,
                    resultRevisionId = created.resultRevisionId,
                    createdAt = created.createdAt,
                    updatedAt = created.updatedAt,
                )
            )
        }

        put("/cards/{id}") {
            call.requireAdmin()
            val id = call.parameters["id"]?.let(::CardId) ?: finishCall(HttpStatus.BadRequest)
            val existing = cards.findById(id) ?: finishCall(HttpStatus.NotFound)
            val req = call.receive<AdminUpdateCardRequest>()
            val cleanOwned = if (req.ownedPaths != null) {
                val validated = runCatching { CardGraphValidator.validateOwnedPaths(req.ownedPaths, existing.code, req.kind ?: existing.kind) }
                    .getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "ownedPaths 不合法")) }
                if (sessions.findActiveByCard(id) != null && validated != existing.ownedPaths) {
                    finishCall(HttpStatus.Conflict.subStatus("任务正在活跃会话中，不能修改 ownedPaths"))
                }
                validated
            } else null
            req.targetCode?.let {
                val tp = existing.targetPath ?: "src/Targets/${existing.code}.lean"
                val scan = SourceChecks.scanTexts(mapOf(tp to it), jobConfig.forbiddenTokens)
                if (!scan.passed) finishCall(HttpStatus.BadRequest.subStatus("targetCode 包含禁用符号 '${scan.violations.first().token}'"))
            }
            val newTargetPath = if (existing.targetPath.isNullOrBlank() && req.targetCode != null) {
                "src/Targets/${existing.code}.lean"
            } else null
            val normalizedReq = if (cleanOwned != null) req.copy(ownedPaths = cleanOwned) else req
            val updated = SqlDatabase.tx {
                val u = cards.updateCard(id, normalizedReq, newTargetPath) ?: finishCall(HttpStatus.NotFound)
                cards.refreshBlockedToReady(u.projectId)
                projects.bumpStateVersion(u.projectId)
                u
            }
            snapshotService.notifyChanged(updated.projectId)
            finishCall(HttpStatus.OK, AdminCardStateView(id = updated.id.value, status = updated.status.name))
        }

        post("/cards/{id}/approve") {
            val admin = call.requireAdmin()
            val id = call.parameters["id"] ?: finishCall(HttpStatus.BadRequest)
            val projectId = call.request.queryParameters["projectId"]
            val req = runCatching { call.receive<AdminApproveTerminalRequest>() }.getOrElse { AdminApproveTerminalRequest() }
            finishCall(HttpStatus.OK, approveTerminalHandler(admin, id, projectId, req))
        }

        post("/cards/{id}/rollback") {
            val admin = call.requireAdmin()
            val rawId = call.parameters["id"] ?: finishCall(HttpStatus.BadRequest)
            val projectId = call.request.queryParameters["projectId"]?.toProjectIdOrNull()
            val card = if (rawId.contains(':')) cards.findById(CardId(rawId))
            else projectId?.let { cards.findByProjectAndCode(it, rawId) }
            if (card == null) finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))
            val project = projects.findById(card.projectId) ?: finishCall(HttpStatus.NotFound)
            val req = runCatching { call.receive<AdminRollbackDecisionRequest>() }
                .getOrElse { AdminRollbackDecisionRequest("reopen") }

            when (req.action.lowercase()) {
                "rollback_to_genesis" -> {
                    if (card.kind != CardKind.TERMINAL) {
                        finishCall(HttpStatus.BadRequest.subStatus("仅 TERMINAL 卡片支持 rollback_to_genesis"))
                    }
                    splitRollbackService.rollbackTerminalToGenesis(project, card, req.reason ?: "Admin rolled back to GENESIS", workerRegistry)
                }
                "rollback_split" -> {
                    val sid = card.createdBySplitId ?: finishCall(HttpStatus.BadRequest.subStatus("该卡片没有关联的父拆卡记录"))
                    splitRollbackService.adminRollbackSplit(project.id, sid, req.reason ?: "Admin rolled back split", workerRegistry)
                }
                "reopen" -> {
                    SqlDatabase.tx {
                        projects.lockForUpdate(project.id) ?: finishCall(HttpStatus.NotFound)
                        if (sessions.findActiveByCard(card.id) != null) {
                            finishCall(HttpStatus.Conflict.subStatus("任务正在活跃会话中，无法直接 reopen"))
                        }
                        if (req.targetCode != null) {
                            val tp = card.targetPath ?: "src/Targets/${card.code}.lean"
                            val scan = SourceChecks.scanTexts(mapOf(tp to req.targetCode), jobConfig.forbiddenTokens)
                            if (!scan.passed) {
                                finishCall(HttpStatus.BadRequest.subStatus("targetCode 包含禁用符号 '${scan.violations.first().token}'"))
                            }
                            val newTp = if (card.targetPath.isNullOrBlank()) tp else null
                            cards.updateCard(card.id, AdminUpdateCardRequest(targetCode = req.targetCode), newTp)
                        }
                        cards.updateInvalidStreak(card.id, 0)
                        cardFeedbacks.markResolvedForCard(card.id)
                        val projectCards = cards.listByProject(project.id).associateBy { it.code }
                        val depsDone = card.dependsOn.all { projectCards[CardId(it).cardCode()]?.status?.isTerminalComplete() == true }
                        cards.updateStatus(card.id, if (depsDone) CardStatus.READY else CardStatus.BLOCKED)
                        cardFeedbacks.create(project.id, card.id, null, admin.id, null, FeedbackKind.HUMAN_NOTE, "ADMIN_REOPEN", req.reason ?: "Admin reopened card")
                        projects.bumpStateVersion(project.id)
                    }
                }
                else -> finishCall(HttpStatus.BadRequest.subStatus("未知 action: ${req.action}"))
            }
            snapshotService.notifyChanged(project.id)
            finishCall(HttpStatus.OK, AdminCardStateView(id = card.id.value, status = (cards.findById(card.id)?.status ?: card.status).name))
        }

        post("/splits/{splitId}/rollback") {
            call.requireAdmin()
            val sid = call.parameters["splitId"]?.toSplitIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val projectId = call.request.queryParameters["projectId"]?.toProjectIdOrNull()
                ?: finishCall(HttpStatus.BadRequest.subStatus("缺少 projectId"))
            val req = runCatching { call.receive<GiveUpRequest>() }.getOrNull()
            val reverted = splitRollbackService.adminRollbackSplit(projectId, sid, req?.reason ?: "Rolled back by admin", workerRegistry)
            finishCall(HttpStatus.OK, mapOf("splitId" to sid.value, "revertedCards" to reverted.joinToString(",")))
        }

        delete("/cards/{id}") {
            call.requireAdmin()
            val id = call.parameters["id"]?.let(::CardId) ?: finishCall(HttpStatus.BadRequest)
            val archCard = cards.findById(id) ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))
            SqlDatabase.tx {
                projects.lockForUpdate(archCard.projectId) ?: finishCall(HttpStatus.NotFound)
                if (sessions.findActiveByCard(id) != null) {
                    finishCall(HttpStatus.Conflict.subStatus("无法归档正在进行的任务卡"))
                }
                cards.updateStatus(id, CardStatus.ARCHIVED)
                projects.bumpStateVersion(archCard.projectId)
            }
            snapshotService.notifyChanged(archCard.projectId)
            finishCall(HttpStatus.OK, AdminCardStateView(id = id.value, status = CardStatus.ARCHIVED.name))
        }

        get("/users") {
            call.requireAdmin()
            val (begin, count) = call.getPage(defaultCount = 20, maxCount = 100)
            val slice = users.listUsers(begin, count).map {
                AdminUserView(
                    id = it.id,
                    username = it.username,
                    displayName = it.displayName,
                    email = it.email,
                    permission = it.permission,
                    canCreateCard = it.canCreateCard,
                    canSplitCard = it.canSplitCard,
                    canApproveTerminal = it.canApproveTerminal,
                    workUuid = it.workUuid,
                    disabled = it.disabled,
                    createdAt = it.createdAt,
                    updatedAt = it.updatedAt,
                )
            }
            finishCall(HttpStatus.OK, slice)
        }

        patch("/users/{id}") {
            val admin = call.requireAdmin()
            val targetId = call.parameters["id"]?.toUserIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val target = users.findById(targetId) ?: finishCall(HttpStatus.NotFound)
            val req = call.receive<AdminUpdateUserRequest>()
            val removingAdmin = target.permission == Permission.ADMIN && !target.disabled &&
                ((req.permission != null && req.permission != Permission.ADMIN) || req.disabled == true)
            if (removingAdmin && users.countAdmins() <= 1) {
                finishCall(HttpStatus.Conflict.subStatus("不能降级或禁用最后一个管理员账号"))
            }
            if (admin.id == targetId && req.disabled == true) {
                finishCall(HttpStatus.BadRequest.subStatus("不能禁用自己"))
            }
            val updated = users.updateUserAdmin(
                userId = targetId,
                permission = req.permission,
                disabled = req.disabled,
                displayName = req.displayName,
                canCreateCard = req.canCreateCard,
                canSplitCard = req.canSplitCard,
                canApproveTerminal = req.canApproveTerminal,
            ) ?: finishCall(HttpStatus.NotFound)
            finishCall(
                HttpStatus.OK,
                AdminUserView(
                    id = updated.id,
                    username = updated.username,
                    displayName = updated.displayName,
                    email = updated.email,
                    permission = updated.permission,
                    canCreateCard = updated.canCreateCard,
                    canSplitCard = updated.canSplitCard,
                    canApproveTerminal = updated.canApproveTerminal,
                    workUuid = updated.workUuid,
                    disabled = updated.disabled,
                    createdAt = updated.createdAt,
                    updatedAt = updated.updatedAt,
                )
            )
        }

        post("/sessions/{id}/force_close") {
            val admin = call.requireAdmin()
            val sid = call.parameters["id"]?.toSessionIdOrNull() ?: finishCall(HttpStatus.BadRequest)
            val req = runCatching { call.receive<GiveUpRequest>() }.getOrNull()
            finishCall(HttpStatus.OK, sessionLifecycle.forceCloseByAdmin(admin, sid, req?.reason, workerRegistry))
        }

        post("/jobs/{category}/{id}/cancel") {
            call.requireAdmin()
            val category = call.parameters["category"]?.lowercase()
            val rawId = call.parameters["id"] ?: finishCall(HttpStatus.BadRequest)
            val reason = runCatching { call.receive<GiveUpRequest>() }.getOrNull()?.reason ?: "Cancelled by admin"
            when (category) {
                "diagnostic" -> {
                    val id = rawId.toDiagnosticIdOrNull() ?: finishCall(HttpStatus.BadRequest)
                    val diag = diagnostics.findById(id) ?: finishCall(HttpStatus.NotFound)
                    if (diag.state.isTerminal()) finishCall(HttpStatus.Conflict.subStatus("作业已结束"))
                    diag.workerNodeId?.let { workerRegistry.sendCancel(it, diag.id.value, reason) }
                    diagnostics.markFinished(id, DiagnosticState.CANCELLED, 143, reason, diag.buildSeedUsed, null, diag.logExcerpt)
                    if (diag.kind == DiagnosticKind.SPLIT_TYPECHECK) {
                        runCatching { cardSplitService.handleSplitTypecheckResult(diag, false, reason) }
                    }
                    finishCall(HttpStatus.OK, AdminCancelJobView(jobId = id.value, state = "CANCELLED"))
                }
                "acceptance" -> {
                    val id = rawId.toAcceptanceIdOrNull() ?: finishCall(HttpStatus.BadRequest)
                    val acc = acceptances.findById(id) ?: finishCall(HttpStatus.NotFound)
                    if (acc.state.isTerminal()) finishCall(HttpStatus.Conflict.subStatus("作业已结束"))
                    acc.workerNodeId?.let { workerRegistry.sendCancel(it, acc.id.value, reason) }
                    acceptances.markFinished(id, AcceptanceState.CANCELLED, 143, reason)
                    val sess = sessions.findById(acc.sessionId)
                    if (sess != null && sess.state == SessionState.REVIEW) {
                        sessions.updateState(acc.sessionId, SessionState.ACTIVE, failureReason = reason)
                        snapshotService.notifyChanged(acc.projectId)
                    }
                    finishCall(HttpStatus.OK, AdminCancelJobView(jobId = id.value, state = "CANCELLED"))
                }
                else -> finishCall(HttpStatus.BadRequest.subStatus("category 必须是 diagnostic 或 acceptance"))
            }
        }
    }
}
