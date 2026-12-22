package dev.voirilyn.voirilean.jobs

import dev.voirilyn.voirilean.config.systemConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dashboard.ProjectCodeStatsService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.JobDispatcher
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.source.GitMirrorService
import dev.voirilyn.voirilean.source.LakefileToml
import dev.voirilyn.voirilean.source.LeanImportsGenerator
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.storage.BuildArtifactStore
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.HttpStatus

/**
 * Project lifecycle service: atomic project creation (project + revision #1 + GENESIS card in one tx),
 * configuration updates, overview edits, and single/list project summary queries.
 */
class ProjectService(
    private val projects: Projects,
    private val projectAdmins: ProjectAdmins,
    private val projectDependencies: ProjectDependencies,
    private val projectDependencyRequests: ProjectDependencyRequests,
    private val projectDependencyService: ProjectDependencyService,
    private val users: Users,
    private val cards: Cards,
    private val sessions: Sessions,
    private val jobs: Jobs,
    private val workerRegistry: WorkerRegistry,
    private val sourceStore: SourceStore,
    private val buildArtifactStore: BuildArtifactStore,
    private val jobDispatcher: JobDispatcher,
    private val snapshotService: PanelSnapshotService,
    private val codeStatsService: ProjectCodeStatsService,
    private val gitMirrorService: GitMirrorService,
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

    private fun buildCacheStatusFor(
        p: ProjectRecord,
        rebuildPair: Pair<RebuildJobStatus?, RebuildJobStatus?>?,
    ): ProjectBuildCacheStatus {
        val manifest = buildArtifactStore.getActiveManifest(p.id)
        val cachedRev = manifest?.leanRevisionSeq
        val cachedModules = manifest?.modules?.size ?: 0
        val cached = manifest != null && cachedModules > 0
        val upToDate = cached && cachedRev == p.headLeanRevisionSeq
        val activeRebuild = rebuildPair?.first
        val lastRebuild = rebuildPair?.second
        return ProjectBuildCacheStatus(
            cached = cached,
            cachedLeanRevisionSeq = cachedRev,
            cachedModules = cachedModules,
            upToDate = upToDate,
            activeRebuildJobId = activeRebuild?.id?.value,
            activeRebuildState = activeRebuild?.state?.name,
            activeRebuildPhase = activeRebuild?.phase?.name,
            lastRebuildJobId = lastRebuild?.id?.value,
            lastRebuildState = lastRebuild?.state?.name,
            lastRebuildFinishedAt = lastRebuild?.finishedAt?.epochSeconds,
            lastRebuildDurationMs = lastRebuild?.durationMs,
            lastRebuildFailureReason = lastRebuild?.failureReason,
        )
    }

    private fun buildProjectSummary(
        p: ProjectRecord,
        totalCards: Int,
        completedCards: Int,
        activeSessions: Int,
        onlineLiveWorkers: List<WorkerRegistry.LiveWorker>,
        codeStats: ProjectCodeStats,
        dependencies: List<ProjectDependencyBrief>,
        pendingDependencyRequests: Int,
        buildCache: ProjectBuildCacheStatus,
    ): ProjectSummary = ProjectSummary(
        id = p.id,
        moduleRoot = p.moduleRoot,
        title = p.title,
        goal = p.goal,
        status = p.status,
        leanToolchain = p.leanToolchain,
        runtimeEnvHash = p.runtimeEnvHash,
        config = p.config,
        headRevisionSeq = p.headRevisionSeq,
        headLeanRevisionSeq = p.headLeanRevisionSeq,
        completedCards = completedCards,
        totalCards = totalCards,
        activeSessions = activeSessions,
        readyWorkers = onlineLiveWorkers.count { p.runtimeEnvHash in it.readyEnvs },
        dependencyCount = dependencies.size,
        pendingDependencyRequests = pendingDependencyRequests,
        dependencies = dependencies,
        codeStats = codeStats,
        buildCache = buildCache,
        createdAt = p.createdAt.toString(),
    )

    private fun onlineEnabledWorkers(): List<WorkerRegistry.LiveWorker> =
        workerRegistry.listOnlineEnabledWorkers()

    private suspend fun getProjectSummary(projectId: ProjectId): ProjectSummary? {
        val p = projects.findById(projectId) ?: return null
        val (totalCnt, completedCnt) = cards.countSummaryByProject(projectId)[projectId] ?: (0 to 0)
        val activeCnt = sessions.countActiveByProject(projectId)
        val stats = codeStatsService.getProjectStats(p)
        val depBriefs = projectDependencyService.listDirectDependencyBriefs(projectId)
        val pendingReqs = projectDependencyRequests.countPendingByProject(projectId)
        val rebuildStatus = jobs.findRebuildStatusByProjectMap(projectId)[projectId]
        return buildProjectSummary(
            p = p,
            totalCards = totalCnt,
            completedCards = completedCnt,
            activeSessions = activeCnt,
            onlineLiveWorkers = onlineEnabledWorkers(),
            codeStats = stats,
            dependencies = depBriefs,
            pendingDependencyRequests = pendingReqs,
            buildCache = buildCacheStatusFor(p, rebuildStatus),
        )
    }

    suspend fun listProjectSummaries(): List<ProjectSummary> {
        val allProjects = projects.listAll()
        val projectById = allProjects.associateBy { it.id }
        val cardCounts = cards.countSummaryByProject()
        val activeSessionCounts = sessions.countActiveByProject()
        val depsByProject = projectDependencies.listByProjectMap()
        val pendingReqCounts = projectDependencyRequests.countPendingByProjectMap()
        val rebuildStatusByProject = jobs.findRebuildStatusByProjectMap()
        val liveWorkers = onlineEnabledWorkers()
        return allProjects.map { p ->
            val (totalCnt, completedCnt) = cardCounts[p.id] ?: (0 to 0)
            val stats = codeStatsService.getProjectStats(p)
            val depBriefs = depsByProject[p.id].orEmpty().map { row ->
                ProjectDependencyService.toDependencyBrief(row, projectById)
            }
            buildProjectSummary(
                p = p,
                totalCards = totalCnt,
                completedCards = completedCnt,
                activeSessions = activeSessionCounts[p.id] ?: 0,
                onlineLiveWorkers = liveWorkers,
                codeStats = stats,
                dependencies = depBriefs,
                pendingDependencyRequests = pendingReqCounts[p.id] ?: 0,
                buildCache = buildCacheStatusFor(p, rebuildStatusByProject[p.id]),
            )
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
                ProjectAdminUserBrief(userId = it.id, username = it.username, displayName = it.displayName)
            },
        )
    }

    suspend fun searchProjectAdminCandidates(projectId: ProjectId, query: String): List<ProjectAdminUserBrief> {
        projects.findById(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        val existingIds = projectAdmins.listByProject(projectId).mapTo(hashSetOf()) { it.userId }
        return users.searchProjectAdminCandidates(query, existingIds, limit = 20).map {
            ProjectAdminUserBrief(userId = it.id, username = it.username, displayName = it.displayName)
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

        val moduleRoot = req.moduleRoot?.trim()?.takeIf { it.isNotEmpty() }
            ?: LeanImportsGenerator.defaultModuleRootFromSlug(pid.value)
        LeanImportsGenerator.validateModuleRoot(moduleRoot)?.let { err ->
            finishCall(HttpStatus.BadRequest.subStatus(err))
        }
        val lakePkgName = LeanImportsGenerator.lakePackageName(pid)
        if (lakePkgName in LeanImportsGenerator.RESERVED_LAKE_PACKAGE_NAMES) {
            finishCall(HttpStatus.BadRequest.subStatus("项目 slug 对应的 Lake 包名 '$lakePkgName' 为保留名称，请更换 slug"))
        }

        val existingProjects = projects.listAll()
        if (existingProjects.any { it.id == pid }) {
            finishCall(HttpStatus.Conflict.subStatus("项目 '${pid.value}' 已存在"))
        }
        existingProjects.firstOrNull { it.moduleRoot == moduleRoot }?.let { conflict ->
            finishCall(HttpStatus.Conflict.subStatus("moduleRoot '$moduleRoot' 已被项目 '${conflict.id.value}' 使用"))
        }
        existingProjects.firstOrNull { LeanImportsGenerator.lakePackageName(it.id) == lakePkgName }?.let { conflict ->
            finishCall(HttpStatus.Conflict.subStatus("项目 slug 对应的 Lake 包名 '$lakePkgName' 与已有项目 '${conflict.id.value}' 冲突"))
        }

        val cfg = req.config ?: systemConfig.defaultProjectPolicy
        val initialGitConfig = req.gitConfig?.let { rawGit ->
            runCatching { GitMirrorService.validateAndMergeConfig(rawGit) }
                .getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "无效的 Git 配置")) }
        } ?: ProjectGitConfig()
        val effectiveToolchain = req.leanToolchain.trim().ifBlank { "leanprover/lean4:v4.16.0" }
        val normalizedUserDeps = runCatching {
            LeanImportsGenerator.validateExternalDependencies(req.externalDependencies, lakePkgName)
        }.getOrElse {
            finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "无效的外部 Lean 依赖配置"))
        }
        val mergedDeps = linkedMapOf<String, ExternalLakeDependency>()
        for (dep in normalizedUserDeps) {
            mergedDeps[dep.name.lowercase()] = dep
        }
        val projectById = existingProjects.associateBy { it.id }
        for (depInput in req.dependencies) {
            val up = projectById[depInput.dependsOnProjectId]
                ?: finishCall(HttpStatus.NotFound.subStatus("上游依赖项目不存在: ${depInput.dependsOnProjectId.value}"))
            if (up.leanToolchain.trim() != effectiveToolchain) {
                finishCall(
                    HttpStatus.Conflict.subStatus(
                        "上游项目 '${up.id.value}' 的 Lean 工具链 (${up.leanToolchain}) 与当前项目 ($effectiveToolchain) 不一致"
                    )
                )
            }
            val upLakefile = sourceStore.currentManifestOrNull(up.id)?.get("lakefile.toml")
                ?.let { sourceStore.readObjectBytes(it.sha256).toString(Charsets.UTF_8) } ?: ""
            for (upDep in LakefileToml.extractExternalDependencies(upLakefile)) {
                val key = upDep.name.lowercase()
                val existing = mergedDeps[key]
                if (existing == null) {
                    mergedDeps[key] = upDep
                } else if (existing.git != upDep.git || existing.rev != upDep.rev || existing.subDir != upDep.subDir) {
                    finishCall(
                        HttpStatus.Conflict.subStatus(
                            "外部依赖 '${upDep.name}' 与上游项目 '${up.id.value}' 版本不一致"
                        )
                    )
                }
            }
        }
        val effectiveLakefile = LeanImportsGenerator.defaultLakefileToml(
            projectId = pid,
            moduleRoot = moduleRoot,
            externalDeps = mergedDeps.values.toList(),
        )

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
            moduleRoot = moduleRoot,
            title = req.title.trim(),
            goal = req.goal.trim(),
            leanToolchain = effectiveToolchain,
            lakefileToml = effectiveLakefile,
            lakeManifestJson = null,
            seedFiles = req.seedFiles,
            docs = req.docs,
        )

        val genesisCode = "GENESIS"
        val genesisDesc = buildString {
            appendLine("项目 ${req.title} 的初始元卡片 (GENESIS)。")
            appendLine("项目模块根: $moduleRoot（公共定义位于 src/$moduleRoot/Specs/，证明实现位于 src/$moduleRoot/Impl/，私有验证目标位于 src/Targets/）。")
            appendLine("请阅读 OVERVIEW.md、docs/ 下的参考文档以及 .deps/（若有上游依赖），将项目总目标形式化，并通过 submit_terminal 提交 TERMINAL 卡片及公共 Specs/。")
            appendLine("总目标: ${req.goal.trim()}")
        }

        SqlDatabase.tx {
            projects.lockDependencyGraph()
            val txExisting = projects.listAll()
            if (txExisting.any { it.id == pid }) {
                finishCall(HttpStatus.Conflict.subStatus("项目 '${pid.value}' 已存在"))
            }
            if (txExisting.any { it.moduleRoot == moduleRoot }) {
                finishCall(HttpStatus.Conflict.subStatus("moduleRoot '$moduleRoot' 已被其他项目使用"))
            }
            if (txExisting.any { LeanImportsGenerator.lakePackageName(it.id) == lakePkgName }) {
                finishCall(HttpStatus.Conflict.subStatus("项目 slug 对应的 Lake 包名 '$lakePkgName' 与已有项目冲突"))
            }
            projects.create(
                id = pid,
                moduleRoot = moduleRoot,
                title = req.title.trim(),
                goal = req.goal.trim(),
                leanToolchain = effectiveToolchain,
                runtimeEnvHash = runtimeEnvHash,
                config = cfg,
                gitConfig = initialGitConfig,
            )
            val createdProject = projects.findById(pid)!!
            if (!actor.permission.isAdmin()) {
                projectAdmins.addProjectAdmin(
                    projectId = pid,
                    userId = actor.id,
                    grantedByUserId = actor.id,
                )
            }
            val finalInitialFiles = if (req.dependencies.isNotEmpty()) {
                projectDependencyService.applyInitialDependenciesInTx(
                    actor = actor,
                    project = createdProject,
                    rawInputs = req.dependencies,
                    baseFiles = initialFiles,
                )
            } else {
                initialFiles
            }
            sourceStore.insertInitialManifest(
                projectId = pid,
                files = finalInitialFiles,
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
            lakefileToml = LeanImportsGenerator.stripInternalRequires(effectiveLakefile),
            lakeManifestJson = null,
        )
        jobDispatcher.broadcastSpec(spec)
        snapshotService.notifyChanged(pid)
        for (dep in req.dependencies) {
            snapshotService.notifyChanged(dep.dependsOnProjectId)
        }
        if (initialGitConfig.enabled) {
            gitMirrorService.syncAfterMainlineChange(pid, "chore: initialize repository")
        }
        return getProjectSummary(pid)
            ?: finishCall(HttpStatus.InternalServerError.subStatus("项目创建后读取摘要失败"))
    }

    suspend fun updateProjectConfig(
        projectId: ProjectId,
        req: UpdateProjectConfigRequest,
        actor: AuthUser? = null,
    ): ProjectSummary {
        val trimmedToolchain = req.leanToolchain?.trim()?.takeIf { it.isNotBlank() }
        val preWrittenToolchain = trimmedToolchain?.let { tc ->
            tc to sourceStore.putObjectBytes("$tc\n".toByteArray(Charsets.UTF_8))
        }
        val broadcastSpec = SqlDatabase.tx {
            if (preWrittenToolchain != null) {
                projects.lockDependencyGraph()
            }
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
                val hasDeps = projectDependencies.listByProject(projectId).isNotEmpty()
                val hasDependents = projectDependencies.listByUpstream(projectId).isNotEmpty()
                if (hasDeps || hasDependents) {
                    finishCall(
                        HttpStatus.Conflict.subStatus(
                            "项目 '${locked.id.value}' 当前存在上游依赖或被下游项目依赖，禁止修改 leanToolchain（请先解除相关项目间依赖）"
                        )
                    )
                }
                val files = sourceStore.currentManifest(projectId)
                val lf = files["lakefile.toml"]?.let { sourceStore.readObjectBytes(it.sha256).toString(Charsets.UTF_8) }
                    ?: LeanImportsGenerator.defaultLakefileToml(projectId, locked.moduleRoot)
                val cleanLf = LeanImportsGenerator.stripInternalRequires(lf)
                val lm = files["lake-manifest.json"]?.let { sourceStore.readObjectBytes(it.sha256).toString(Charsets.UTF_8) }
                nextRuntimeEnvHash = sourceStore.computeRuntimeEnvHash(nextToolchain, cleanLf, lm)
                sourceStore.commitDirectFiles(
                    projectId = projectId,
                    updatedTextFiles = emptyMap(),
                    copiedEntries = mapOf("lean-toolchain" to preWrittenToolchain.second),
                    regenerateImports = false,
                    lockedProject = locked,
                    currentFiles = files,
                )
                newSpec = RuntimeSourceSpec(nextRuntimeEnvHash, nextToolchain, cleanLf, lm)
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
            gitMirrorService.syncAfterMainlineChange(projectId, "chore: update lean-toolchain", actor = actor)
        }
        snapshotService.notifyChanged(projectId)
        return getProjectSummary(projectId)
            ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
    }

    suspend fun updateProjectOverview(
        projectId: ProjectId,
        content: String,
        actor: AuthUser? = null,
    ): MainlineCommit {
        projects.findById(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        val rev = sourceStore.commitDirectFiles(
            projectId = projectId,
            updatedTextFiles = mapOf("OVERVIEW.md" to content),
            regenerateImports = false,
        )
        snapshotService.notifyChanged(projectId)
        gitMirrorService.syncAfterMainlineChange(projectId, "docs: update OVERVIEW.md", actor = actor)
        return rev
    }
}
