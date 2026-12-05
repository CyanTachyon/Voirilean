package dev.voirilyn.voirilean.jobs

import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.config.systemConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.RuntimeProvisionManager
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.source.LeanImportsGenerator
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.HttpStatus
import kotlinx.datetime.Clock
import kotlinx.serialization.json.Json

/**
 * Project lifecycle service: atomic project creation (project + revision #1 + GENESIS card in one tx),
 * configuration updates, overview edits, and single/list project summary queries.
 */
class ProjectService(
    private val projects: Projects,
    private val cards: Cards,
    private val sessions: Sessions,
    private val workerRegistry: WorkerRegistry,
    private val sourceStore: SourceStore,
    private val runtimeProvisionManager: RuntimeProvisionManager,
    private val snapshotService: PanelSnapshotService,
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
    ): ProjectSummary = ProjectSummary(
        id = p.id,
        slug = p.slug,
        title = p.title,
        goal = p.goal,
        overviewPath = p.overviewPath,
        status = p.status,
        leanToolchain = p.leanToolchain,
        runtimeEnvHash = p.runtimeEnvHash,
        config = p.config,
        genesisCardId = p.genesisCardId,
        terminalCardId = p.terminalCardId,
        headRevisionSeq = p.headRevisionSeq,
        completedCards = completedCards,
        totalCards = totalCards,
        activeSessions = activeSessions,
        readyWorkers = onlineLiveWorkers.count { p.runtimeEnvHash in it.readyEnvs },
        createdAt = p.createdAt,
        updatedAt = p.updatedAt,
    )

    private fun onlineEnabledWorkers(): List<WorkerRegistry.LiveWorker> {
        val nowSec = Clock.System.now().epochSeconds
        return workerRegistry.listLive().filter {
            it.enabled && (it.isBuiltinCentral || (nowSec - it.lastHeartbeatAt.epochSeconds) <= jobConfig.workerHeartbeatTimeoutSeconds)
        }
    }

    suspend fun getProjectSummary(projectId: ProjectId): ProjectSummary? {
        val p = projects.findById(projectId) ?: return null
        val projectCards = cards.listByProject(projectId)
        val totalCnt = projectCards.count { !it.status.isVoided() }
        val completedCnt = projectCards.count { it.status.isTerminalComplete() }
        val activeCnt = sessions.listActiveByProject(projectId).size
        return buildProjectSummary(p, totalCnt, completedCnt, activeCnt, onlineEnabledWorkers())
    }

    suspend fun listProjectSummaries(): List<ProjectSummary> {
        val allProjects = projects.listAll()
        val cardCounts = cards.countSummaryByProject()
        val activeSessionCounts = sessions.countActiveByProject()
        val liveWorkers = onlineEnabledWorkers()
        return allProjects.map { p ->
            val (totalCnt, completedCnt) = cardCounts[p.id] ?: (0 to 0)
            buildProjectSummary(p, totalCnt, completedCnt, activeSessionCounts[p.id] ?: 0, liveWorkers)
        }
    }

    suspend fun createProject(admin: AuthUser, req: CreateProjectRequest): ProjectSummary {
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
        val genesisCardId = CardId.of(pid, genesisCode)
        val genesisDesc = req.genesisDescription?.takeIf { it.isNotBlank() } ?: buildString {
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
                genesisCardId = genesisCardId,
            )
            sourceStore.insertInitialRevision(
                projectId = pid,
                files = initialFiles,
                runtimeSha = runtimeEnvHash,
                createdByUserId = admin.id,
            )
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
                targetPath = null,
                targetCode = null,
                splitDepth = 0,
                createdBy = admin.id,
            )
            projects.bumpStateVersion(pid)
        }

        val spec = sourceStore.buildRuntimeSourceSpec(pid)
        runtimeProvisionManager.broadcastSpec(spec)
        snapshotService.notifyChanged(pid)
        return getProjectSummary(pid)
            ?: finishCall(HttpStatus.InternalServerError.subStatus("项目创建后读取摘要失败"))
    }

    suspend fun updateProjectConfig(
        admin: AuthUser,
        projectId: ProjectId,
        req: UpdateProjectConfigRequest,
    ): ProjectSummary {
        val existing = projects.findById(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        val nextConfig = existing.config.copy(
            maxChildrenPerSplit = req.maxChildrenPerSplit ?: existing.config.maxChildrenPerSplit,
            maxSplitDepth = req.maxSplitDepth ?: existing.config.maxSplitDepth,
            invalidStatementThreshold = req.invalidStatementThreshold ?: existing.config.invalidStatementThreshold,
            deduplicateInvalidBySameUser = req.deduplicateInvalidBySameUser ?: existing.config.deduplicateInvalidBySameUser,
            requireTerminalApproval = req.requireTerminalApproval ?: existing.config.requireTerminalApproval,
            autoRollbackGenesis = req.autoRollbackGenesis ?: existing.config.autoRollbackGenesis,
            requireCardNotes = req.requireCardNotes ?: existing.config.requireCardNotes,
            allowSorryPaths = req.allowSorryPaths ?: existing.config.allowSorryPaths,
        )
        var nextRuntimeEnvHash = existing.runtimeEnvHash
        val nextToolchain = req.leanToolchain?.trim()?.takeIf { it.isNotBlank() } ?: existing.leanToolchain

        SqlDatabase.tx {
            projects.lockForUpdate(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            if (nextToolchain != existing.leanToolchain) {
                val oldSpec = sourceStore.buildRuntimeSourceSpec(projectId)
                nextRuntimeEnvHash = sourceStore.computeRuntimeEnvHash(nextToolchain, oldSpec.lakefileToml, oldSpec.lakeManifestJson)
                sourceStore.commitDirectFiles(
                    projectId = projectId,
                    updatedTextFiles = mapOf("lean-toolchain" to "$nextToolchain\n"),
                    regenerateImports = false,
                    authorUserId = admin.id,
                    summary = "Update lean-toolchain to $nextToolchain",
                )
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
        }

        if (nextToolchain != existing.leanToolchain) {
            runtimeProvisionManager.broadcastSpec(sourceStore.buildRuntimeSourceSpec(projectId))
        }
        snapshotService.notifyChanged(projectId)
        return getProjectSummary(projectId)
            ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
    }

    suspend fun updateProjectOverview(
        admin: AuthUser,
        projectId: ProjectId,
        content: String,
    ): RevisionRecord {
        projects.findById(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        val rev = sourceStore.commitDirectFiles(
            projectId = projectId,
            updatedTextFiles = mapOf("OVERVIEW.md" to content),
            regenerateImports = false,
            authorUserId = admin.id,
            summary = "Update OVERVIEW.md",
        )
        snapshotService.notifyChanged(projectId)
        return rev
    }
}
