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
 * configuration updates, and single/list project summary queries.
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
    suspend fun resolveProjectOrFail(requestedProjectId: String?): ProjectRecord {
        val raw = requestedProjectId?.trim()?.takeIf { it.isNotEmpty() }
            ?: finishCall(HttpStatus.BadRequest.subStatus("缺少必填参数 projectId（或使用 <projectId>:<cardCode> 形式）"))
        val pid = raw.toProjectIdOrNull()
            ?: finishCall(HttpStatus.BadRequest.subStatus("无效 projectId: $requestedProjectId"))
        return projects.findById(pid) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在: $requestedProjectId"))
    }

    private fun buildCacheStatusFor(p: ProjectRecord, rebuildPair: Pair<RebuildJobStatus?, RebuildJobStatus?>?): ProjectBuildCacheStatus {
        val manifest = buildArtifactStore.getActiveManifest(p.id)
        val cachedRev = manifest?.leanRevisionSeq
        val cachedModules = manifest?.modules?.size ?: 0
        val cached = manifest != null && cachedModules > 0
        val activeRebuild = rebuildPair?.first
        val lastRebuild = rebuildPair?.second
        return ProjectBuildCacheStatus(
            cached = cached, cachedLeanRevisionSeq = cachedRev, cachedModules = cachedModules,
            upToDate = cached && cachedRev == p.headLeanRevisionSeq,
            activeRebuildJobId = activeRebuild?.id?.value, activeRebuildState = activeRebuild?.state?.name,
            activeRebuildPhase = activeRebuild?.phase?.name, lastRebuildJobId = lastRebuild?.id?.value,
            lastRebuildState = lastRebuild?.state?.name, lastRebuildFinishedAt = lastRebuild?.finishedAt?.epochSeconds,
            lastRebuildDurationMs = lastRebuild?.durationMs, lastRebuildFailureReason = lastRebuild?.failureReason,
        )
    }

    private suspend fun assembleSummaries(list: List<ProjectRecord>, singleProjectId: ProjectId?): List<ProjectSummary> {
        if (list.isEmpty()) return emptyList()
        val cardCounts = cards.countSummaryByProject(singleProjectId)
        val activeSessionCounts = sessions.countActiveByProject(singleProjectId)
        val pendingReqCounts = projectDependencyRequests.countPendingByProject(singleProjectId)
        val rebuildStatusByProject = jobs.findRebuildStatusByProjectMap(singleProjectId)
        val liveWorkers = workerRegistry.listOnlineEnabledWorkers()
        val depsByProject: Map<ProjectId, List<ProjectDependencyBrief>> = if (singleProjectId != null) {
            mapOf(singleProjectId to projectDependencyService.listDirectDependencyBriefs(singleProjectId))
        } else {
            val projectById = list.associateBy { it.id }
            projectDependencies.listAll().groupBy { it.projectId }.mapValues { (_, rows) ->
                rows.map { ProjectDependencyService.toDependencyBrief(it, projectById) }
            }
        }
        return list.map { p ->
            val (totalCnt, completedCnt) = cardCounts[p.id] ?: (0 to 0)
            val depBriefs = depsByProject[p.id].orEmpty()
            ProjectSummary(
                id = p.id, moduleRoot = p.moduleRoot, title = p.title, goal = p.goal, status = p.status,
                leanToolchain = p.leanToolchain, config = p.config,
                headRevisionSeq = p.headRevisionSeq, headLeanRevisionSeq = p.headLeanRevisionSeq,
                completedCards = completedCnt, totalCards = totalCnt,
                activeSessions = activeSessionCounts[p.id] ?: 0,
                readyWorkers = liveWorkers.count { p.runtimeEnvHash in it.readyEnvs },
                dependencyCount = depBriefs.size,
                pendingDependencyRequests = pendingReqCounts[p.id] ?: 0,
                dependencies = depBriefs,
                codeStats = codeStatsService.getProjectStats(p),
                buildCache = buildCacheStatusFor(p, rebuildStatusByProject[p.id]),
                createdAt = p.createdAt.toString(),
            )
        }
    }

    private suspend fun getProjectSummary(projectId: ProjectId): ProjectSummary? =
        projects.findById(projectId)?.let { assembleSummaries(listOf(it), projectId).firstOrNull() }

    suspend fun listProjectSummaries(): List<ProjectSummary> = assembleSummaries(projects.listAll(), null)

    suspend fun listProjectAdmins(projectId: ProjectId): ProjectAdminListResponse {
        projects.findById(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        val rows = projectAdmins.listByProject(projectId)
        val globalAdmins = users.listActiveGlobalAdmins()
        val userMap = users.findByIds((rows.map { it.userId } + rows.mapNotNull { it.grantedByUserId }).distinct())
        val members = rows.mapNotNull { r ->
            val target = userMap[r.userId] ?: return@mapNotNull null
            ProjectAdminMemberView(
                userId = target.id, username = target.username, displayName = target.displayName,
                grantedByUsername = r.grantedByUserId?.let { userMap[it]?.username },
                createdAt = r.createdAt.toString(),
            )
        }
        return ProjectAdminListResponse(
            admins = members,
            globalAdmins = globalAdmins.map { ProjectAdminMemberView(it.id, it.username, it.displayName) },
        )
    }

    suspend fun searchProjectAdminCandidates(projectId: ProjectId, query: String): List<ProjectAdminMemberView> {
        projects.findById(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        val existingIds = projectAdmins.listByProject(projectId).mapTo(hashSetOf()) { it.userId }
        return users.searchProjectAdminCandidates(query, existingIds, limit = 20)
            .map { ProjectAdminMemberView(it.id, it.username, it.displayName) }
    }

    suspend fun addProjectAdmin(actor: AuthUser, projectId: ProjectId, req: AddProjectAdminRequest): ProjectAdminListResponse {
        projects.findById(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        val target = when {
            req.userId != null -> users.findById(req.userId)
            !req.username.isNullOrBlank() -> users.findByUsername(req.username.trim())
            else -> finishCall(HttpStatus.BadRequest.subStatus("请提供 userId 或 username"))
        } ?: finishCall(HttpStatus.NotFound.subStatus("未找到指定用户"))
        if (target.disabled) finishCall(HttpStatus.BadRequest.subStatus("不能将已禁用账号设为项目管理员"))
        if (target.permission == Permission.ADMIN) {
            finishCall(HttpStatus.BadRequest.subStatus("用户 ${target.username} 已是全局管理员，默认拥有全部项目管理权限"))
        }
        projectAdmins.addProjectAdmin(projectId, target.id, actor.id)
        return listProjectAdmins(projectId)
    }

    suspend fun removeProjectAdmin(projectId: ProjectId, targetUserId: UserId): ProjectAdminListResponse {
        projects.findById(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        projectAdmins.removeProjectAdmin(projectId, targetUserId)
        return listProjectAdmins(projectId)
    }

    suspend fun createProject(actor: AuthUser, req: CreateProjectRequest): ProjectSummary {
        val pid = req.slug.trim().toProjectIdOrNull()
            ?: finishCall(HttpStatus.BadRequest.subStatus("无效项目 slug (需匹配 ^[a-z0-9][a-z0-9_-]{1,47}$)"))
        if (req.title.isBlank()) finishCall(HttpStatus.BadRequest.subStatus("项目标题不能为空"))
        if (req.goal.isBlank()) finishCall(HttpStatus.BadRequest.subStatus("项目总目标 goal 不能为空"))

        val moduleRoot = req.moduleRoot?.trim()?.takeIf { it.isNotEmpty() } ?: LeanImportsGenerator.defaultModuleRootFromSlug(pid.value)
        LeanImportsGenerator.validateModuleRoot(moduleRoot)?.let { finishCall(HttpStatus.BadRequest.subStatus(it)) }
        val lakePkgName = LeanImportsGenerator.lakePackageName(pid)
        if (lakePkgName in LeanImportsGenerator.RESERVED_LAKE_PACKAGE_NAMES) {
            finishCall(HttpStatus.BadRequest.subStatus("项目 slug 对应的 Lake 包名 '$lakePkgName' 为保留名称，请更换 slug"))
        }

        val cfg = req.config ?: systemConfig.defaultProjectPolicy
        val initialGitConfig = req.gitConfig?.let { rawGit ->
            runCatching { GitMirrorService.validateAndMergeConfig(rawGit) }
                .getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "无效的 Git 配置")) }
        } ?: ProjectGitConfig()
        val effectiveToolchain = req.leanToolchain.trim().ifBlank { "leanprover/lean4:v4.16.0" }
        val mergedDeps = runCatching {
            LeanImportsGenerator.validateExternalDependencies(req.externalDependencies, lakePkgName)
        }.getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "无效的外部 Lean 依赖配置")) }
            .associateByTo(linkedMapOf()) { it.name.lowercase() }

        if (req.dependencies.isNotEmpty()) {
            val upMap = projects.findByIds(req.dependencies.map { it.dependsOnProjectId })
            for (depInput in req.dependencies) {
                val up = upMap[depInput.dependsOnProjectId]
                    ?: finishCall(HttpStatus.NotFound.subStatus("上游依赖项目不存在: ${depInput.dependsOnProjectId.value}"))
                if (up.leanToolchain.trim() != effectiveToolchain) {
                    finishCall(HttpStatus.Conflict.subStatus("上游项目 '${up.id.value}' 的 Lean 工具链 (${up.leanToolchain}) 与当前项目 ($effectiveToolchain) 不一致"))
                }
                val upLakefile = sourceStore.currentManifestOrNull(up.id)?.get("lakefile.toml")
                    ?.let { sourceStore.readObjectBytes(it.sha256).toString(Charsets.UTF_8) } ?: ""
                for (upDep in LakefileToml.extractExternalDependencies(upLakefile)) {
                    val existing = mergedDeps[upDep.name.lowercase()]
                    if (existing == null) mergedDeps[upDep.name.lowercase()] = upDep
                    else if (existing.git != upDep.git || existing.rev != upDep.rev || existing.subDir != upDep.subDir) {
                        finishCall(HttpStatus.Conflict.subStatus("外部依赖 '${upDep.name}' 与上游项目 '${up.id.value}' 版本不一致"))
                    }
                }
            }
        }
        val effectiveLakefile = LeanImportsGenerator.defaultLakefileToml(pid, moduleRoot, mergedDeps.values.toList())
        for ((label, map) in listOf("seedFiles" to req.seedFiles, "docs" to req.docs)) {
            for (rawPath in map.keys) {
                runCatching { FileUtils.normalizeRelativePath(rawPath) }
                    .getOrElse { finishCall(HttpStatus.BadRequest.subStatus("无效 $label 路径: $rawPath")) }
            }
        }

        // Write initial content-addressed blobs to disk BEFORE starting the DB transaction.
        val (initialFiles, runtimeEnvHash) = sourceStore.prepareInitialProjectFiles(
            projectId = pid, moduleRoot = moduleRoot, title = req.title.trim(), goal = req.goal.trim(),
            leanToolchain = effectiveToolchain, lakefileToml = effectiveLakefile,
            seedFiles = req.seedFiles, docs = req.docs,
        )
        val genesisDesc = buildString {
            appendLine("项目 ${req.title} 的初始元卡片 (GENESIS)。")
            appendLine("项目模块根: $moduleRoot（公共定义位于 src/$moduleRoot/Specs/，证明实现位于 src/$moduleRoot/Impl/，私有验证目标位于 src/Targets/）。")
            appendLine("请阅读 OVERVIEW.md、docs/ 下的参考文档以及 .deps/（若有上游依赖），将项目总目标形式化，并通过 submit_terminal 提交 TERMINAL 卡片及公共 Specs/。")
            appendLine("总目标: ${req.goal.trim()}")
        }

        SqlDatabase.tx {
            advisoryXactLock(AdvisoryLockKey.DEPENDENCY_GRAPH)
            val txExisting = projects.listAll()
            if (txExisting.any { it.id == pid }) finishCall(HttpStatus.Conflict.subStatus("项目 '${pid.value}' 已存在"))
            if (txExisting.any { it.moduleRoot == moduleRoot }) finishCall(HttpStatus.Conflict.subStatus("moduleRoot '$moduleRoot' 已被其他项目使用"))
            if (txExisting.any { LeanImportsGenerator.lakePackageName(it.id) == lakePkgName }) {
                finishCall(HttpStatus.Conflict.subStatus("项目 slug 对应的 Lake 包名 '$lakePkgName' 与已有项目冲突"))
            }
            projects.create(pid, moduleRoot, req.title.trim(), req.goal.trim(), effectiveToolchain, runtimeEnvHash, cfg, initialGitConfig)
            val createdProject = projects.findById(pid)!!
            if (!actor.permission.isAdmin()) projectAdmins.addProjectAdmin(pid, actor.id, actor.id)
            val finalInitialFiles = if (req.dependencies.isNotEmpty()) {
                projectDependencyService.applyInitialDependenciesInTx(createdProject, req.dependencies, initialFiles)
            } else initialFiles
            sourceStore.insertInitialManifest(pid, finalInitialFiles, runtimeEnvHash)
            cards.insertCard(
                projectId = pid, code = "GENESIS", title = "Initial Goal Formalization (GENESIS)",
                kind = CardKind.GENESIS, status = CardStatus.READY, priority = 2000,
                description = genesisDesc, dependsOn = emptyList(), ownedPaths = listOf("notes/GENESIS.tex"),
                targetCode = null, splitDepth = 0,
            )
            projects.bumpStateVersion(pid)
        }

        jobDispatcher.broadcastSpec(RuntimeSourceSpec(runtimeEnvHash, effectiveToolchain, LeanImportsGenerator.stripInternalRequires(effectiveLakefile), null))
        snapshotService.notifyChanged(pid)
        req.dependencies.forEach { snapshotService.notifyChanged(it.dependsOnProjectId) }
        if (initialGitConfig.enabled) gitMirrorService.syncAfterMainlineChange(pid, "chore: initialize repository")
        return getProjectSummary(pid) ?: finishCall(HttpStatus.InternalServerError.subStatus("项目创建后读取摘要失败"))
    }

    suspend fun updateProjectConfig(projectId: ProjectId, req: UpdateProjectConfigRequest, actor: AuthUser? = null): ProjectSummary {
        val preWrittenToolchain = req.leanToolchain?.trim()?.takeIf { it.isNotBlank() }
            ?.let { tc -> tc to sourceStore.putObjectBytes("$tc\n".toByteArray(Charsets.UTF_8)) }
        val broadcastSpec = SqlDatabase.tx {
            if (preWrittenToolchain != null) advisoryXactLock(AdvisoryLockKey.DEPENDENCY_GRAPH)
            val locked = projects.lockForUpdate(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val nextConfig = locked.config.copy(
                maxChildrenPerSplit = req.maxChildrenPerSplit ?: locked.config.maxChildrenPerSplit,
                maxSplitDepth = req.maxSplitDepth ?: locked.config.maxSplitDepth,
                invalidStatementThreshold = req.invalidStatementThreshold ?: locked.config.invalidStatementThreshold,
                deduplicateInvalidBySameUser = req.deduplicateInvalidBySameUser ?: locked.config.deduplicateInvalidBySameUser,
                requireTerminalApproval = req.requireTerminalApproval ?: locked.config.requireTerminalApproval,
                autoRollbackGenesis = req.autoRollbackGenesis ?: locked.config.autoRollbackGenesis,
                requireCardNotes = req.requireCardNotes ?: locked.config.requireCardNotes,
                experimentalFeatures = req.experimentalFeatures ?: locked.config.experimentalFeatures,
            )
            var nextRuntimeEnvHash = locked.runtimeEnvHash
            val nextToolchain = preWrittenToolchain?.first ?: locked.leanToolchain
            var newSpec: RuntimeSourceSpec? = null
            if (preWrittenToolchain != null && nextToolchain != locked.leanToolchain) {
                if (projectDependencies.listByProject(projectId).isNotEmpty() || projectDependencies.listByUpstream(projectId).isNotEmpty()) {
                    finishCall(HttpStatus.Conflict.subStatus("项目 '${locked.id.value}' 当前存在上游依赖或被下游项目依赖，禁止修改 leanToolchain（请先解除相关项目间依赖）"))
                }
                val files = sourceStore.currentManifest(projectId)
                val lf = files["lakefile.toml"]?.let { sourceStore.readObjectBytes(it.sha256).toString(Charsets.UTF_8) }
                    ?: LeanImportsGenerator.defaultLakefileToml(projectId, locked.moduleRoot)
                val cleanLf = LeanImportsGenerator.stripInternalRequires(lf)
                val lm = files["lake-manifest.json"]?.let { sourceStore.readObjectBytes(it.sha256).toString(Charsets.UTF_8) }
                nextRuntimeEnvHash = SourceStore.computeRuntimeEnvHash(nextToolchain, cleanLf, lm)
                sourceStore.commitDirectFiles(
                    projectId, emptyMap(), copiedEntries = mapOf("lean-toolchain" to preWrittenToolchain.second),
                    regenerateImports = false, lockedProject = locked, currentFiles = files,
                )
                newSpec = RuntimeSourceSpec(nextRuntimeEnvHash, nextToolchain, cleanLf, lm)
            }
            projects.updateProject(projectId, req.title, req.goal, req.status, nextToolchain, nextRuntimeEnvHash, nextConfig)
            newSpec
        }
        if (broadcastSpec != null) {
            jobDispatcher.broadcastSpec(broadcastSpec)
            gitMirrorService.syncAfterMainlineChange(projectId, "chore: update lean-toolchain", actor = actor)
        }
        snapshotService.notifyChanged(projectId)
        return getProjectSummary(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
    }
}
