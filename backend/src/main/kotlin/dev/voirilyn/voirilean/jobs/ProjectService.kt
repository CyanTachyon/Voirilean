package dev.voirilyn.voirilean.jobs

import dev.voirilyn.voirilean.config.systemConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dashboard.ProjectCodeStatsService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.JobDispatcher
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.source.LeanImportsGenerator
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.HttpStatus
import kotlinx.serialization.json.Json

/**
 * Project lifecycle service: atomic project creation (project + revision #1 + GENESIS card in one tx),
 * configuration updates, overview edits, and single/list project summary queries.
 */
class ProjectService(
    private val projects: Projects,
    private val projectAdmins: ProjectAdmins,
    private val users: Users,
    private val cards: Cards,
    private val sessions: Sessions,
    private val workerRegistry: WorkerRegistry,
    private val sourceStore: SourceStore,
    private val jobDispatcher: JobDispatcher,
    private val snapshotService: PanelSnapshotService,
    private val codeStatsService: ProjectCodeStatsService,
) {
    /**
     * Resolves an optional project ID string.
     * If an explicit non-blank ID is given and invalid/unknown, returns `null` rather than silently
     * falling back to another project.
     */
    suspend fun resolveProject(requestedProjectId: String?, allowDefaultFallback: Boolean = true): ProjectRecord? =
        projects.resolve(requestedProjectId, allowDefaultFallback)

    suspend fun resolveProjectOrFail(requestedProjectId: String?): ProjectRecord {
        if (!requestedProjectId.isNullOrBlank()) {
            val pid = requestedProjectId.trim().toProjectIdOrNull()
                ?: finishCall(HttpStatus.BadRequest.subStatus("无效 projectId: $requestedProjectId"))
            return projects.findById(pid)
                ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在: $requestedProjectId"))
        }
        return projects.listAll().firstOrNull()
            ?: finishCall(HttpStatus.NotFound.subStatus("平台中尚无项目，请先由管理员创建项目"))
    }

    private fun buildProjectSummary(
        p: ProjectRecord,
        totalCards: Int,
        completedCards: Int,
        activeSessions: Int,
        onlineLiveWorkers: List<WorkerRegistry.LiveWorker>,
        codeStats: ProjectCodeStats,
    ): ProjectSummary = ProjectSummary(
        id = p.id,
        slug = p.slug,
        title = p.title,
        goal = p.goal,
        status = p.status,
        leanToolchain = p.leanToolchain,
        config = p.config,
        headRevisionSeq = p.headRevisionSeq,
        completedCards = completedCards,
        totalCards = totalCards,
        activeSessions = activeSessions,
        readyWorkers = onlineLiveWorkers.count { p.runtimeEnvHash in it.readyEnvs },
        codeStats = codeStats,
        createdAt = p.createdAt.toString(),
    )

    private fun onlineEnabledWorkers(): List<WorkerRegistry.LiveWorker> =
        workerRegistry.listOnlineEnabledWorkers()

    private suspend fun getProjectSummary(projectId: ProjectId): ProjectSummary? {
        val p = projects.findById(projectId) ?: return null
        val (totalCnt, completedCnt) = cards.countSummaryByProject(projectId)[projectId] ?: (0 to 0)
        val activeCnt = sessions.countActiveByProject(projectId)
        val stats = codeStatsService.getProjectStats(p)
        return buildProjectSummary(p, totalCnt, completedCnt, activeCnt, onlineEnabledWorkers(), stats)
    }

    suspend fun listProjectSummaries(): List<ProjectSummary> {
        val allProjects = projects.listAll()
        val cardCounts = cards.countSummaryByProject()
        val activeSessionCounts = sessions.countActiveByProject()
        val liveWorkers = onlineEnabledWorkers()
        return allProjects.map { p ->
            val (totalCnt, completedCnt) = cardCounts[p.id] ?: (0 to 0)
            val stats = codeStatsService.getProjectStats(p)
            buildProjectSummary(p, totalCnt, completedCnt, activeSessionCounts[p.id] ?: 0, liveWorkers, stats)
        }
    }

    suspend fun listProjectAdmins(projectId: ProjectId): ProjectAdminListResponse {
        projects.findById(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        val rows = projectAdmins.listByProject(projectId)
        val globalAdmins = users.listActiveGlobalAdmins()
        val userIds = (rows.map { it.userId } + rows.mapNotNull { it.grantedByUserId }).distinct()
        val userMap = users.findByIds(userIds)
        val members = rows.mapNotNull { r ->
            val target = userMap[r.userId] ?: return@mapNotNull null
            ProjectAdminMemberView(
                userId = target.id,
                username = target.username,
                displayName = target.displayName,
                grantedByUsername = r.grantedByUserId?.let { userMap[it]?.username },
                createdAt = r.createdAt.toString(),
            )
        }
        return ProjectAdminListResponse(
            projectId = projectId,
            admins = members,
            globalAdmins = globalAdmins.map {
                ProjectGlobalAdminBrief(userId = it.id, username = it.username, displayName = it.displayName)
            },
        )
    }

    suspend fun searchProjectAdminCandidates(projectId: ProjectId, query: String): List<ProjectAdminCandidateView> {
        projects.findById(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        val existingIds = projectAdmins.listByProject(projectId).mapTo(hashSetOf()) { it.userId }
        return users.searchProjectAdminCandidates(query, existingIds, limit = 20).map {
            ProjectAdminCandidateView(userId = it.id, username = it.username, displayName = it.displayName)
        }
    }

    suspend fun addProjectAdmin(
        actor: AuthUser,
        projectId: ProjectId,
        req: AddProjectAdminRequest,
    ): ProjectAdminListResponse {
        projects.findById(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        val target = when {
            req.userId != null -> users.findById(req.userId)
            !req.username.isNullOrBlank() -> users.findByUsername(req.username.trim())
            else -> finishCall(HttpStatus.BadRequest.subStatus("请提供 userId 或 username"))
        } ?: finishCall(HttpStatus.NotFound.subStatus("未找到指定用户"))
        if (target.disabled) {
            finishCall(HttpStatus.BadRequest.subStatus("不能将已禁用账号设为项目管理员"))
        }
        if (target.permission == Permission.ADMIN) {
            finishCall(HttpStatus.BadRequest.subStatus("用户 ${target.username} 已是全局管理员，默认拥有全部项目管理权限"))
        }
        projectAdmins.addProjectAdmin(projectId, target.id, actor.id)
        return listProjectAdmins(projectId)
    }

    suspend fun removeProjectAdmin(
        projectId: ProjectId,
        targetUserId: UserId,
    ): ProjectAdminListResponse {
        projects.findById(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        projectAdmins.removeProjectAdmin(projectId, targetUserId)
        return listProjectAdmins(projectId)
    }

    suspend fun createProject(actor: AuthUser, req: CreateProjectRequest): ProjectSummary {
        val pid = req.slug.trim().toProjectIdOrNull()
            ?: finishCall(HttpStatus.BadRequest.subStatus("无效项目 slug (需匹配 ^[a-z0-9][a-z0-9_-]{1,47}$)"))
        if (req.title.isBlank()) finishCall(HttpStatus.BadRequest.subStatus("项目标题不能为空"))
        if (req.goal.isBlank()) finishCall(HttpStatus.BadRequest.subStatus("项目总目标 goal 不能为空"))
        if (projects.findById(pid) != null) {
            finishCall(HttpStatus.Conflict.subStatus("项目 '${pid.value}' 已存在"))
        }

        val cfg = req.config ?: systemConfig.defaultProjectPolicy
        val effectiveToolchain = req.leanToolchain.trim().ifBlank { "leanprover/lean4:v4.16.0" }
        val trimmedManifest = req.lakeManifestJson?.takeIf { it.isNotBlank() }
        if (trimmedManifest != null) {
            runCatching { Json.parseToJsonElement(trimmedManifest) }.getOrElse {
                finishCall(HttpStatus.BadRequest.subStatus("lake-manifest.json 不是合法的 JSON"))
            }
        }
        val customLakefile = req.lakefileToml?.takeIf { it.isNotBlank() }
        val effectiveLakefile = if (customLakefile != null) {
            val missingLibs = LeanImportsGenerator.validateCustomLakefileToml(customLakefile)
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
            LeanImportsGenerator.defaultLakefileToml(pid, useMathlib = true, mathlibRev = rev)
        } else {
            LeanImportsGenerator.defaultLakefileToml(pid)
        }

        for (rawPath in req.seedFiles.keys) {
            runCatching { FileUtils.normalizeRelativePath(rawPath) }
                .getOrElse { finishCall(HttpStatus.BadRequest.subStatus("无效 seedFiles 路径: $rawPath")) }
        }
        for (rawPath in req.docs.keys) {
            runCatching { FileUtils.normalizeRelativePath(rawPath) }
                .getOrElse { finishCall(HttpStatus.BadRequest.subStatus("无效 docs 路径: $rawPath")) }
        }

        // Write initial content-addressed blobs to disk BEFORE starting the DB transaction.
        val (initialFiles, runtimeEnvHash) = sourceStore.prepareInitialProjectFiles(
            projectId = pid,
            title = req.title.trim(),
            goal = req.goal.trim(),
            leanToolchain = effectiveToolchain,
            overviewMarkdown = req.overviewMarkdown,
            lakefileToml = effectiveLakefile,
            lakeManifestJson = trimmedManifest,
            seedFiles = req.seedFiles,
            docs = req.docs,
        )

        val genesisCode = "GENESIS"
        val genesisDesc = buildString {
            appendLine("项目 ${req.title} 的初始元卡片 (GENESIS)。")
            appendLine("请阅读 OVERVIEW.md 与 docs/ 下的参考文档，将项目总目标形式化，并通过 submit_terminal 提交 TERMINAL 卡片及公共 Specs/。")
            appendLine("总目标: ${req.goal.trim()}")
        }

        SqlDatabase.tx {
            if (projects.findById(pid) != null) {
                finishCall(HttpStatus.Conflict.subStatus("项目 '${pid.value}' 已存在"))
            }
            projects.create(
                id = pid,
                title = req.title.trim(),
                goal = req.goal.trim(),
                leanToolchain = effectiveToolchain,
                runtimeEnvHash = runtimeEnvHash,
                config = cfg,
            )
            if (!actor.permission.isAdmin()) {
                projectAdmins.addProjectAdmin(
                    projectId = pid,
                    userId = actor.id,
                    grantedByUserId = actor.id,
                )
            }
            sourceStore.insertInitialManifest(
                projectId = pid,
                files = initialFiles,
                runtimeSha = runtimeEnvHash,
            )
            cards.insertCard(
                projectId = pid,
                code = genesisCode,
                title = "Initial Goal Formalization (GENESIS)",
                kind = CardKind.GENESIS,
                status = CardStatus.READY,
                priority = 2000,
                description = genesisDesc,
                dependsOn = emptyList(),
                ownedPaths = listOf("notes/GENESIS.tex"),
                targetCode = null,
                splitDepth = 0,
            )
            projects.bumpStateVersion(pid)
        }

        val spec = RuntimeSourceSpec(
            runtimeEnvHash = runtimeEnvHash,
            leanToolchain = effectiveToolchain,
            lakefileToml = effectiveLakefile,
            lakeManifestJson = trimmedManifest,
        )
        jobDispatcher.broadcastSpec(spec)
        snapshotService.notifyChanged(pid)
        return getProjectSummary(pid)
            ?: finishCall(HttpStatus.InternalServerError.subStatus("项目创建后读取摘要失败"))
    }

    suspend fun updateProjectConfig(
        projectId: ProjectId,
        req: UpdateProjectConfigRequest,
    ): ProjectSummary {
        val trimmedToolchain = req.leanToolchain?.trim()?.takeIf { it.isNotBlank() }
        val preWrittenToolchain = trimmedToolchain?.let { tc ->
            tc to sourceStore.putObjectBytes("$tc\n".toByteArray(Charsets.UTF_8))
        }
        val broadcastSpec = SqlDatabase.tx {
            val locked = projects.lockForUpdate(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val nextConfig = locked.config.copy(
                maxChildrenPerSplit = req.maxChildrenPerSplit ?: locked.config.maxChildrenPerSplit,
                maxSplitDepth = req.maxSplitDepth ?: locked.config.maxSplitDepth,
                invalidStatementThreshold = req.invalidStatementThreshold ?: locked.config.invalidStatementThreshold,
                deduplicateInvalidBySameUser = req.deduplicateInvalidBySameUser ?: locked.config.deduplicateInvalidBySameUser,
                requireTerminalApproval = req.requireTerminalApproval ?: locked.config.requireTerminalApproval,
                autoRollbackGenesis = req.autoRollbackGenesis ?: locked.config.autoRollbackGenesis,
                requireCardNotes = req.requireCardNotes ?: locked.config.requireCardNotes,
            )
            var nextRuntimeEnvHash = locked.runtimeEnvHash
            val nextToolchain = preWrittenToolchain?.first ?: locked.leanToolchain
            var newSpec: RuntimeSourceSpec? = null
            if (preWrittenToolchain != null && nextToolchain != locked.leanToolchain) {
                val files = sourceStore.currentManifest(projectId)
                val lf = files["lakefile.toml"]?.let { sourceStore.readObjectBytes(it.sha256).toString(Charsets.UTF_8) }
                    ?: LeanImportsGenerator.defaultLakefileToml(projectId)
                val lm = files["lake-manifest.json"]?.let { sourceStore.readObjectBytes(it.sha256).toString(Charsets.UTF_8) }
                nextRuntimeEnvHash = sourceStore.computeRuntimeEnvHash(nextToolchain, lf, lm)
                sourceStore.commitDirectFiles(
                    projectId = projectId,
                    updatedTextFiles = emptyMap(),
                    copiedEntries = mapOf("lean-toolchain" to preWrittenToolchain.second),
                    regenerateImports = false,
                    lockedProject = locked,
                    currentFiles = files,
                )
                newSpec = RuntimeSourceSpec(nextRuntimeEnvHash, nextToolchain, lf, lm)
            }
            projects.updateProject(
                id = projectId,
                title = req.title,
                goal = req.goal,
                status = req.status,
                leanToolchain = nextToolchain,
                runtimeEnvHash = nextRuntimeEnvHash,
                config = nextConfig,
            )
            newSpec
        }

        if (broadcastSpec != null) {
            jobDispatcher.broadcastSpec(broadcastSpec)
        }
        snapshotService.notifyChanged(projectId)
        return getProjectSummary(projectId)
            ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
    }

    suspend fun updateProjectOverview(
        projectId: ProjectId,
        content: String,
    ): MainlineCommit {
        projects.findById(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        val rev = sourceStore.commitDirectFiles(
            projectId = projectId,
            updatedTextFiles = mapOf("OVERVIEW.md" to content),
            regenerateImports = false,
        )
        snapshotService.notifyChanged(projectId)
        return rev
    }
}
