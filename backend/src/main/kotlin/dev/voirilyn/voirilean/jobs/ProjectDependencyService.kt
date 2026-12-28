package dev.voirilyn.voirilean.jobs

import dev.voirilyn.voirilean.dashboard.LeanSourceIndexer
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.source.GitMirrorService
import dev.voirilyn.voirilean.source.InternalDepSpec
import dev.voirilyn.voirilean.source.LakefileToml
import dev.voirilyn.voirilean.source.LeanImportsGenerator
import dev.voirilyn.voirilean.source.SourceChecks
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.storage.BuildArtifactStore
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.worker.BuildArtifactLayout
import kotlinx.datetime.Clock

class ProjectDependencyService(
    private val projects: Projects,
    private val projectAdmins: ProjectAdmins,
    private val projectDependencies: ProjectDependencies,
    private val projectRevisionSnapshots: ProjectRevisionSnapshots,
    private val projectDependencyRequests: ProjectDependencyRequests,
    private val cards: Cards,
    private val sessions: Sessions,
    private val users: Users,
    private val sourceStore: SourceStore,
    private val buildArtifactStore: BuildArtifactStore,
    private val indexer: LeanSourceIndexer,
    private val snapshotService: PanelSnapshotService,
    private val gitMirrorService: GitMirrorService,
) {
    data class ResolvedUpstreamSnapshot(
        val snapshot: ProjectRevisionSnapshotRecord,
        val depCacheKey: String,
        val portableCompatKey: String,
        val directDepSlugs: List<String>,
        val direct: Boolean,
        val viaProjectIds: List<ProjectId>,
    )

    data class ResolvedDependencyClosure(
        val ordered: List<ResolvedUpstreamSnapshot>,
        val depsFingerprint: String,
    )

    companion object {
        fun computeDepCacheKey(snapshot: ProjectRevisionSnapshotRecord, childDepsFingerprint: String): String {
            val payload = buildString {
                append("dep-v1:").append(snapshot.projectId.value).append(':').append(snapshot.leanRevisionSeq)
                    .append(':').append(snapshot.runtimeEnvHash).append(':').append(childDepsFingerprint)
                for ((path, entry) in snapshot.exportedManifest.toSortedMap()) {
                    append('\n').append(path).append('=').append(entry.sha256)
                }
            }
            return FileUtils.sha256Hex(payload)
        }

        private fun computeDepsFingerprint(entries: List<Triple<ProjectId, Long, String>>): String =
            if (entries.isEmpty()) ""
            else FileUtils.sha256Hex("deps-v1:" + entries.joinToString(";") { (pid, rev, key) -> "${pid.value}@$rev:$key" })

        fun toDependencyBrief(row: ProjectDependencyRecord, projectById: Map<ProjectId, ProjectRecord>) =
            ProjectDependencyBrief(
                dependsOnProjectId = row.dependsOnProjectId,
                dependsOnModuleRoot = projectById[row.dependsOnProjectId]?.moduleRoot
                    ?: LeanImportsGenerator.defaultModuleRootFromSlug(row.dependsOnProjectId.value),
                pinnedLeanRevisionSeq = row.pinnedLeanRevisionSeq,
            )
    }

    private fun readLakefileOrDefault(project: ProjectRecord, files: Map<String, FileEntry>): String =
        files["lakefile.toml"]?.let { sourceStore.readObjectBytes(it.sha256).toString(Charsets.UTF_8) }
            ?: LeanImportsGenerator.defaultLakefileToml(project.id, project.moduleRoot)

    private suspend fun lockProjectPairInTx(projectId: ProjectId, upstreamId: ProjectId): Pair<ProjectRecord, ProjectRecord> {
        val lockedMap = listOf(projectId, upstreamId).distinct().sorted().associateWith { projects.lockForUpdate(it) }
        val lockedProject = lockedMap[projectId] ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在: ${projectId.value}"))
        val lockedUpstream = lockedMap[upstreamId] ?: finishCall(HttpStatus.NotFound.subStatus("上游依赖项目不存在: ${upstreamId.value}"))
        return lockedProject to lockedUpstream
    }

    private suspend fun validateUpstreamEdgeInTx(
        project: ProjectRecord,
        upstream: ProjectRecord,
        actionDesc: String,
        projectFiles: Map<String, FileEntry>? = null,
    ) {
        if (upstream.status == ProjectStatus.ARCHIVED) {
            finishCall(HttpStatus.Conflict.subStatus("上游项目 '${upstream.id.value}' 已归档 (ARCHIVED)，不能$actionDesc"))
        }
        if (upstream.leanToolchain.trim() != project.leanToolchain.trim()) {
            finishCall(HttpStatus.Conflict.subStatus("上游项目 '${upstream.id.value}' 的 Lean 工具链 (${upstream.leanToolchain}) 与当前项目 (${project.leanToolchain}) 不一致"))
        }
        if (upstream.runtimeEnvHash == project.runtimeEnvHash) return
        val downLakefile = (projectFiles ?: sourceStore.currentManifestOrNull(project.id))
            ?.get("lakefile.toml")?.let { sourceStore.readObjectBytes(it.sha256).toString(Charsets.UTF_8) } ?: ""
        val upLakefile = sourceStore.currentManifestOrNull(upstream.id)
            ?.get("lakefile.toml")?.let { sourceStore.readObjectBytes(it.sha256).toString(Charsets.UTF_8) } ?: ""
        if (!LakefileToml.isExternalEnvSuperset(upLakefile, downLakefile)) {
            finishCall(HttpStatus.Conflict.subStatus("上游项目 '${upstream.id.value}' 的外部 Lean 依赖未被当前项目完整兼容（同名外部包版本必须一致且不得缺失）"))
        }
    }

    private suspend fun buildInternalDepSpecs(directRows: List<ProjectDependencyRecord>): List<InternalDepSpec> {
        if (directRows.isEmpty()) return emptyList()
        val depProjectMap = projects.findByIds(directRows.map { it.dependsOnProjectId })
        return directRows.map { row ->
            val modRoot = depProjectMap[row.dependsOnProjectId]?.moduleRoot
                ?: projectRevisionSnapshots.find(row.dependsOnProjectId, row.pinnedLeanRevisionSeq)?.moduleRoot
                ?: LeanImportsGenerator.defaultModuleRootFromSlug(row.dependsOnProjectId.value)
            InternalDepSpec(row.dependsOnProjectId, LeanImportsGenerator.lakePackageName(row.dependsOnProjectId), modRoot)
        }
    }

    private suspend fun pinSnapshotArtifactsBestEffort(snapshot: ProjectRevisionSnapshotRecord): Boolean {
        val sortedChildren = snapshot.directDependencies.sortedBy { it.projectId.value }
        val childDepsFp = if (sortedChildren.isEmpty()) "" else {
            val cacheKeyMap = resolveTransitiveSnapshotsForDirect(snapshot.projectId, sortedChildren).ordered
                .associate { it.snapshot.projectId to it.depCacheKey }
            computeDepsFingerprint(sortedChildren.map { Triple(it.projectId, it.leanRevisionSeq, cacheKeyMap.getValue(it.projectId)) })
        }
        val exportedPortableCompatKey = BuildArtifactLayout.portableCompatibilityKey(
            manifest = snapshot.exportedManifest,
            runtimeEnvHash = snapshot.runtimeEnvHash,
            depsFingerprint = childDepsFp,
        )
        return buildArtifactStore.pinRevisionArtifactsIfMatching(
            projectId = snapshot.projectId,
            leanRevisionSeq = snapshot.leanRevisionSeq,
            overridePortableCompatKey = exportedPortableCompatKey,
            allowedSrcPaths = snapshot.exportedManifest.keys,
        )
    }

    suspend fun pinSnapshotArtifactsForRevisionIfExists(projectId: ProjectId, leanRevisionSeq: Long): Boolean {
        val snapshot = projectRevisionSnapshots.find(projectId, leanRevisionSeq) ?: return false
        return runCatching { pinSnapshotArtifactsBestEffort(snapshot) }.getOrDefault(false)
    }

    suspend fun ensureSnapshotInTx(upstream: ProjectRecord, targetLeanRevSeq: Long): ProjectRevisionSnapshotRecord {
        projectRevisionSnapshots.find(upstream.id, targetLeanRevSeq)?.let { existing ->
            runCatching { pinSnapshotArtifactsBestEffort(existing) }
            return existing
        }
        if (targetLeanRevSeq != upstream.headLeanRevisionSeq) {
            finishCall(HttpStatus.BadRequest.subStatus("上游项目 '${upstream.id.value}' 的历史 Lean 版本 #$targetLeanRevSeq 不存在快照，当前最新 Lean 版本为 #${upstream.headLeanRevisionSeq}"))
        }
        val mainlineFiles = sourceStore.currentManifest(upstream.id)
        val directDepRows = projectDependencies.listByProject(upstream.id)
        val cleanExportedLakefile = LeanImportsGenerator.buildExportedUpstreamLakefileToml(
            lakefileToml = readLakefileOrDefault(upstream, mainlineFiles),
            moduleRoot = upstream.moduleRoot,
            internalDeps = buildInternalDepSpecs(directDepRows),
        )
        val cleanLakefileEntry = sourceStore.putObjectBytes(cleanExportedLakefile.toByteArray(Charsets.UTF_8))
        val snapshot = ProjectRevisionSnapshotRecord(
            projectId = upstream.id,
            leanRevisionSeq = targetLeanRevSeq,
            moduleRoot = upstream.moduleRoot,
            runtimeEnvHash = upstream.runtimeEnvHash,
            exportedManifest = SourceStore.filterExportedUpstreamLeanFiles(upstream.moduleRoot, mainlineFiles, cleanLakefileEntry),
            overviewEntry = mainlineFiles["OVERVIEW.md"],
            directDependencies = directDepRows.map { PinnedDependencyRef(it.dependsOnProjectId, it.pinnedLeanRevisionSeq) },
            createdAt = Clock.System.now(),
        )
        projectRevisionSnapshots.upsertSnapshot(snapshot)
        runCatching { pinSnapshotArtifactsBestEffort(snapshot) }
        return snapshot
    }

    suspend fun resolveTransitiveSnapshots(projectId: ProjectId): ResolvedDependencyClosure {
        val directRefs = projectDependencies.listByProject(projectId).map { PinnedDependencyRef(it.dependsOnProjectId, it.pinnedLeanRevisionSeq) }
        return resolveTransitiveSnapshotsForDirect(rootProjectId = projectId, directRefs = directRefs)
    }

    suspend fun resolveTransitiveSnapshotsForDirect(
        rootProjectId: ProjectId?,
        directRefs: List<PinnedDependencyRef>,
        overrideSnapshots: Map<Pair<ProjectId, Long>, ProjectRevisionSnapshotRecord> = emptyMap(),
    ): ResolvedDependencyClosure {
        if (directRefs.isEmpty()) return ResolvedDependencyClosure(emptyList(), "")
        val directSet = directRefs.map { it.projectId }.toSet()
        val pinnedRevByProject = linkedMapOf<ProjectId, Long>()
        val viaByProject = linkedMapOf<ProjectId, LinkedHashSet<ProjectId>>()
        val visiting = linkedSetOf<ProjectId>()
        val visited = linkedSetOf<ProjectId>()
        val orderedSnapshots = mutableListOf<ProjectRevisionSnapshotRecord>()
        val cacheKeyByProject = hashMapOf<ProjectId, String>()

        suspend fun dfs(ref: PinnedDependencyRef, viaParent: ProjectId?) {
            val pid = ref.projectId
            if (rootProjectId != null && pid == rootProjectId) throw IllegalArgumentException("检测到项目间循环依赖: 路径回环至 '${rootProjectId.value}'")
            if (pid in visiting) throw IllegalArgumentException("检测到项目间循环依赖: 涉及项目 '${pid.value}'")
            val prevRev = pinnedRevByProject[pid]
            if (prevRev != null && prevRev != ref.leanRevisionSeq) {
                throw IllegalArgumentException("检测到菱形依赖版本冲突: 项目 '${pid.value}' 同时被锁定到版本 #$prevRev 与 #${ref.leanRevisionSeq}，请先统一上游依赖版本")
            }
            pinnedRevByProject[pid] = ref.leanRevisionSeq
            if (viaParent != null) viaByProject.getOrPut(pid) { linkedSetOf() }.add(viaParent)
            if (pid in visited) return
            visiting.add(pid)
            val snap = overrideSnapshots[pid to ref.leanRevisionSeq]
                ?: projectRevisionSnapshots.find(pid, ref.leanRevisionSeq)
                ?: throw IllegalStateException("缺少上游项目快照 ${pid.value}@#${ref.leanRevisionSeq}")
            for (child in snap.directDependencies.sortedBy { it.projectId.value }) dfs(child, pid)
            visiting.remove(pid)
            visited.add(pid)
            orderedSnapshots.add(snap)
        }

        for (ref in directRefs.sortedBy { it.projectId.value }) dfs(ref, viaParent = null)

        val ordered = orderedSnapshots.map { snap ->
            val sortedChildren = snap.directDependencies.sortedBy { it.projectId.value }
            val childDepsFp = computeDepsFingerprint(sortedChildren.map { Triple(it.projectId, it.leanRevisionSeq, cacheKeyByProject.getValue(it.projectId)) })
            val depCacheKey = computeDepCacheKey(snap, childDepsFp)
            cacheKeyByProject[snap.projectId] = depCacheKey
            ResolvedUpstreamSnapshot(
                snapshot = snap,
                depCacheKey = depCacheKey,
                portableCompatKey = BuildArtifactLayout.portableCompatibilityKey(snap.exportedManifest, snap.runtimeEnvHash, childDepsFp),
                directDepSlugs = sortedChildren.map { it.projectId.value },
                direct = snap.projectId in directSet,
                viaProjectIds = viaByProject[snap.projectId]?.toList().orEmpty(),
            )
        }
        return ResolvedDependencyClosure(
            ordered = ordered,
            depsFingerprint = computeDepsFingerprint(ordered.map { Triple(it.snapshot.projectId, it.snapshot.leanRevisionSeq, it.depCacheKey) }),
        )
    }

    fun toAssignedDependencies(closure: ResolvedDependencyClosure): List<AssignedProjectDependency> =
        closure.ordered.map { item ->
            val snap = item.snapshot
            val cachedArtifactCompat = buildArtifactStore
                .getManifestForRevision(snap.projectId, snap.leanRevisionSeq)
                ?.portableCompatKey?.takeIf { it == item.portableCompatKey }
            AssignedProjectDependency(
                projectId = snap.projectId, moduleRoot = snap.moduleRoot,
                lakePackageName = LeanImportsGenerator.lakePackageName(snap.projectId),
                leanRevisionSeq = snap.leanRevisionSeq, directDepSlugs = item.directDepSlugs,
                depCacheKey = item.depCacheKey, portableCompatKey = item.portableCompatKey,
                artifactCacheCompatibilityKey = cachedArtifactCompat, manifest = snap.exportedManifest,
            )
        }

    private suspend fun assertNoLiveGraphCycleInTx(projectId: ProjectId, proposedDirectUpstreams: Set<ProjectId>) {
        if (projectId in proposedDirectUpstreams) finishCall(HttpStatus.Conflict.subStatus("项目不能依赖自身"))
        val edges = hashMapOf<String, MutableSet<String>>()
        for (edge in projectDependencies.listAll()) {
            if (edge.projectId == projectId) continue
            edges.getOrPut(edge.projectId.value) { linkedSetOf() }.add(edge.dependsOnProjectId.value)
        }
        edges[projectId.value] = proposedDirectUpstreams.mapTo(linkedSetOf()) { it.value }
        CardGraphValidator.findCycleNode(edges)?.let { cycle ->
            finishCall(HttpStatus.Conflict.subStatus("检测到项目间循环依赖: 涉及项目 '$cycle'"))
        }
    }

    suspend fun applyInitialDependenciesInTx(
        project: ProjectRecord,
        rawInputs: List<ProjectDependencyInput>,
        baseFiles: Map<String, FileEntry>,
    ): Map<String, FileEntry> {
        if (rawInputs.isEmpty()) return baseFiles
        val deduped = linkedMapOf<ProjectId, Long?>()
        for (inp in rawInputs) {
            if (inp.dependsOnProjectId == project.id) finishCall(HttpStatus.BadRequest.subStatus("项目不能依赖自身"))
            if (deduped.containsKey(inp.dependsOnProjectId)) {
                finishCall(HttpStatus.BadRequest.subStatus("重复声明了上游依赖 '${inp.dependsOnProjectId.value}'"))
            }
            deduped[inp.dependsOnProjectId] = inp.pinnedLeanRevisionSeq
        }
        val upstreams = deduped.keys.sorted().associateWith { uid ->
            val up = projects.lockForUpdate(uid) ?: finishCall(HttpStatus.NotFound.subStatus("上游依赖项目不存在: ${uid.value}"))
            validateUpstreamEdgeInTx(project, up, "新增为依赖", projectFiles = baseFiles)
            up
        }
        assertNoLiveGraphCycleInTx(project.id, upstreams.keys)

        val directRefs = mutableListOf<PinnedDependencyRef>()
        val overrideSnapshots = linkedMapOf<Pair<ProjectId, Long>, ProjectRevisionSnapshotRecord>()
        for ((uid, requestedSeq) in deduped) {
            val up = upstreams.getValue(uid)
            val effectiveSeq = requestedSeq ?: up.headLeanRevisionSeq
            if (effectiveSeq <= 0L) finishCall(HttpStatus.BadRequest.subStatus("上游项目 '${up.id.value}' 尚未初始化 Lean 主线版本"))
            overrideSnapshots[uid to effectiveSeq] = ensureSnapshotInTx(up, effectiveSeq)
            directRefs.add(PinnedDependencyRef(uid, effectiveSeq))
        }
        runCatching { resolveTransitiveSnapshotsForDirect(project.id, directRefs, overrideSnapshots) }
            .getOrElse { finishCall(HttpStatus.Conflict.subStatus(it.message ?: "依赖闭包校验失败")) }

        for (ref in directRefs) projectDependencies.upsert(project.id, ref.projectId, ref.leanRevisionSeq)
        val internalSpecs = directRefs.map { ref ->
            val up = upstreams.getValue(ref.projectId)
            InternalDepSpec(up.id, LeanImportsGenerator.lakePackageName(up.id), up.moduleRoot)
        }
        val syncedLakefile = LeanImportsGenerator.syncInternalRequires(readLakefileOrDefault(project, baseFiles), internalSpecs)
        return baseFiles.toMutableMap().apply {
            put("lakefile.toml", sourceStore.putObjectBytes(syncedLakefile.toByteArray(Charsets.UTF_8)))
        }.toSortedMap()
    }

    private suspend fun syncDownstreamLakefileAndAdvanceInTx(lockedProject: ProjectRecord) {
        val internalSpecs = buildInternalDepSpecs(projectDependencies.listByProject(lockedProject.id))
        val headFiles = sourceStore.currentManifest(lockedProject.id)
        val syncedLakefile = LeanImportsGenerator.syncInternalRequires(readLakefileOrDefault(lockedProject, headFiles), internalSpecs)
        val commit = sourceStore.commitDirectFiles(
            projectId = lockedProject.id,
            updatedTextFiles = mapOf("lakefile.toml" to syncedLakefile),
            regenerateImports = true,
            lockedProject = lockedProject,
            currentFiles = headFiles,
        )
        // Always advance headLeanRevisionSeq so any concurrent in-flight job fails its revision check cleanly against the new dependency snapshot.
        if (commit.seq == lockedProject.headRevisionSeq) projects.advanceRevision(lockedProject.id, leanChanged = true)
    }

    private suspend fun applyUpsertInTx(
        lockedProject: ProjectRecord,
        lockedUpstream: ProjectRecord,
        requestedSeq: Long?,
    ): Long {
        if (lockedProject.id == lockedUpstream.id) finishCall(HttpStatus.BadRequest.subStatus("项目不能依赖自身"))
        if (lockedProject.status == ProjectStatus.ARCHIVED) {
            finishCall(HttpStatus.Conflict.subStatus("项目 '${lockedProject.id.value}' 已归档，禁止修改依赖"))
        }
        validateUpstreamEdgeInTx(lockedProject, lockedUpstream, "新增或升级依赖")
        val targetSeq = requestedSeq ?: lockedUpstream.headLeanRevisionSeq
        if (targetSeq <= 0L) finishCall(HttpStatus.BadRequest.subStatus("上游项目 '${lockedUpstream.id.value}' 尚无可用的 Lean 主线版本"))

        val proposedDirectMap = projectDependencies.listByProject(lockedProject.id)
            .associate { it.dependsOnProjectId to it.pinnedLeanRevisionSeq }.toMutableMap()
        proposedDirectMap[lockedUpstream.id] = targetSeq
        assertNoLiveGraphCycleInTx(lockedProject.id, proposedDirectMap.keys)

        val snap = ensureSnapshotInTx(lockedUpstream, targetSeq)
        runCatching {
            resolveTransitiveSnapshotsForDirect(
                rootProjectId = lockedProject.id,
                directRefs = proposedDirectMap.map { (k, v) -> PinnedDependencyRef(k, v) },
                overrideSnapshots = mapOf((lockedUpstream.id to targetSeq) to snap),
            )
        }.getOrElse { finishCall(HttpStatus.Conflict.subStatus(it.message ?: "依赖闭包校验失败")) }

        projectDependencies.upsert(lockedProject.id, lockedUpstream.id, targetSeq)
        syncDownstreamLakefileAndAdvanceInTx(lockedProject)
        return targetSeq
    }

    private suspend fun applyRemoveInTx(lockedProject: ProjectRecord, lockedUpstream: ProjectRecord, force: Boolean) {
        if (lockedProject.status == ProjectStatus.ARCHIVED) {
            finishCall(HttpStatus.Conflict.subStatus("项目 '${lockedProject.id.value}' 已归档，禁止修改依赖"))
        }
        projectDependencies.find(lockedProject.id, lockedUpstream.id)
            ?: finishCall(HttpStatus.NotFound.subStatus("项目 '${lockedProject.id.value}' 当前未直接依赖 '${lockedUpstream.id.value}'"))

        if (!force) {
            val leanTexts = linkedMapOf<String, String>()
            for ((path, entry) in sourceStore.currentManifest(lockedProject.id)) {
                if (path.endsWith(".lean") && path !in LeanImportsGenerator.AUDIT_SCRIPT_PATHS) {
                    leanTexts[path] = sourceStore.readObjectBytes(entry.sha256).toString(Charsets.UTF_8)
                }
            }
            for (c in cards.listByProject(lockedProject.id)) {
                if (!c.status.isVoided() && !c.targetCode.isNullOrBlank()) {
                    leanTexts.putIfAbsent("src/Targets/${c.code}.lean", c.targetCode)
                }
            }
            val hits = SourceChecks.findImportsOfModuleRoot(leanTexts, lockedUpstream.moduleRoot)
            if (hits.isNotEmpty()) {
                val preview = hits.take(10).joinToString(", ") { "${it.first}:${it.second}" }
                val more = if (hits.size > 10) " 等共 ${hits.size} 处" else ""
                finishCall(HttpStatus.Conflict.subStatus("项目代码中仍存在对上游模块 '${lockedUpstream.moduleRoot}' 的 import 引用 ($preview$more)；请先清理引用，或传入 force=true 强制移除"))
            }
        }
        projectDependencies.delete(lockedProject.id, lockedUpstream.id)
        syncDownstreamLakefileAndAdvanceInTx(lockedProject)
    }

    private suspend fun mutateDependencyAndSync(
        actor: AuthUser,
        projectId: ProjectId,
        depProjectId: ProjectId,
        gitMessage: String,
        action: suspend (ProjectRecord, ProjectRecord) -> Unit,
    ): ProjectDependenciesResponse {
        SqlDatabase.tx {
            advisoryXactLock(AdvisoryLockKey.DEPENDENCY_GRAPH)
            val (lockedProject, lockedUpstream) = lockProjectPairInTx(projectId, depProjectId)
            action(lockedProject, lockedUpstream)
        }
        snapshotService.notifyChanged(projectId)
        snapshotService.notifyChanged(depProjectId)
        gitMirrorService.syncAfterMainlineChange(projectId, gitMessage, actor = actor)
        return listProjectDependencies(projectId)
    }

    suspend fun adminUpsertDependency(actor: AuthUser, projectId: ProjectId, req: ProjectDependencyInput): ProjectDependenciesResponse {
        if (projectId == req.dependsOnProjectId) finishCall(HttpStatus.BadRequest.subStatus("项目不能依赖自身"))
        return mutateDependencyAndSync(actor, projectId, req.dependsOnProjectId, "chore: update dependency ${req.dependsOnProjectId.value}") { p, u ->
            applyUpsertInTx(p, u, req.pinnedLeanRevisionSeq)
        }
    }

    suspend fun adminRemoveDependency(actor: AuthUser, projectId: ProjectId, depProjectId: ProjectId, force: Boolean = false): ProjectDependenciesResponse =
        mutateDependencyAndSync(actor, projectId, depProjectId, "chore: remove dependency ${depProjectId.value}") { p, u ->
            applyRemoveInTx(p, u, force = force)
        }

    suspend fun submitDependencyRequest(actor: AuthUser, projectId: ProjectId, req: SubmitDependencyRequestBody): ProjectDependencyRequestView {
        val reason = req.reason.trim()
        if (reason.length < 10) finishCall(HttpStatus.BadRequest.subStatus("依赖变更申请说明 reason 至少需要 10 个字符"))
        if (projectId == req.dependsOnProjectId) finishCall(HttpStatus.BadRequest.subStatus("项目不能依赖自身"))

        val created = SqlDatabase.tx {
            advisoryXactLock(AdvisoryLockKey.DEPENDENCY_GRAPH)
            val (project, upstream) = lockProjectPairInTx(projectId, req.dependsOnProjectId)
            if (project.status == ProjectStatus.ARCHIVED) {
                finishCall(HttpStatus.Conflict.subStatus("项目 '${project.id.value}' 已归档，禁止提交依赖变更申请"))
            }
            if (projectDependencyRequests.hasPending(projectId, upstream.id, req.action)) {
                finishCall(HttpStatus.Conflict.subStatus("已存在针对上游 '${upstream.id.value}' 的待审批 ${req.action.name} 申请，请等待审批或先取消原申请"))
            }
            if (req.sessionId != null) {
                val sess = sessions.findById(req.sessionId) ?: finishCall(HttpStatus.BadRequest.subStatus("关联的会话不存在: ${req.sessionId.value}"))
                if (sess.projectId != projectId) finishCall(HttpStatus.BadRequest.subStatus("关联会话不属于项目 '${project.id.value}'"))
            }

            val existingDep = projectDependencies.find(projectId, upstream.id)
            var resolvedRequestedSeq = req.targetLeanRevisionSeq
            when (req.action) {
                DependencyRequestAction.ADD -> {
                    if (existingDep != null) finishCall(HttpStatus.Conflict.subStatus("项目已直接依赖 '${upstream.id.value}' (Rev #${existingDep.pinnedLeanRevisionSeq})，如需更新请提交 UPGRADE 申请"))
                    validateUpstreamEdgeInTx(project, upstream, "申请新增依赖")
                    assertNoLiveGraphCycleInTx(projectId, projectDependencies.listByProject(projectId).mapTo(hashSetOf()) { it.dependsOnProjectId } + upstream.id)
                    if (resolvedRequestedSeq != null) ensureSnapshotInTx(upstream, resolvedRequestedSeq)
                }
                DependencyRequestAction.UPGRADE -> {
                    if (existingDep == null) finishCall(HttpStatus.NotFound.subStatus("项目尚未依赖 '${upstream.id.value}'，请提交 ADD 申请"))
                    validateUpstreamEdgeInTx(project, upstream, "申请升级依赖")
                    val targetSeq = resolvedRequestedSeq ?: upstream.headLeanRevisionSeq
                    if (targetSeq == existingDep.pinnedLeanRevisionSeq) {
                        finishCall(HttpStatus.Conflict.subStatus("当前已锁定到上游 '${upstream.id.value}' 的版本 #$targetSeq，无需升级"))
                    }
                    ensureSnapshotInTx(upstream, targetSeq)
                    resolvedRequestedSeq = targetSeq
                }
                DependencyRequestAction.REMOVE -> {
                    if (existingDep == null) finishCall(HttpStatus.NotFound.subStatus("项目当前未直接依赖 '${upstream.id.value}'，无需移除"))
                    resolvedRequestedSeq = null
                }
            }

            val rec = ProjectDependencyRequestRecord(
                id = DependencyRequestId.random(), projectId = projectId, dependsOnProjectId = upstream.id,
                action = req.action, requestedLeanRevisionSeq = resolvedRequestedSeq, appliedLeanRevisionSeq = null,
                status = DependencyRequestStatus.PENDING, reason = reason, requestedByUserId = actor.id,
                sessionId = req.sessionId, cardCode = req.cardCode?.trim()?.takeIf { it.isNotEmpty() }?.take(64),
                reviewedByUserId = null, reviewNote = null, createdAt = Clock.System.now(), reviewedAt = null,
            )
            projectDependencyRequests.create(rec)
            projects.bumpStateVersion(projectId)
            rec
        }
        snapshotService.notifyChanged(projectId)
        return buildRequestViews(listOf(created)).first()
    }

    suspend fun reviewDependencyRequest(
        admin: AuthUser,
        projectId: ProjectId,
        reqId: DependencyRequestId,
        req: ReviewDependencyRequestBody,
    ): ProjectDependencyRequestView {
        val (updatedRecord, upstreamId) = SqlDatabase.tx {
            advisoryXactLock(AdvisoryLockKey.DEPENDENCY_GRAPH)
            val lockedReq = projectDependencyRequests.lockForUpdate(reqId)
                ?: finishCall(HttpStatus.NotFound.subStatus("依赖变更申请不存在: ${reqId.value}"))
            if (lockedReq.projectId != projectId) finishCall(HttpStatus.NotFound.subStatus("依赖变更申请不属于项目 '${projectId.value}'"))
            if (lockedReq.status != DependencyRequestStatus.PENDING) finishCall(HttpStatus.Conflict.subStatus("该依赖变更申请已处理 (${lockedReq.status})"))
            val (lockedProject, lockedUpstream) = lockProjectPairInTx(projectId, lockedReq.dependsOnProjectId)
            val cleanNote = req.reviewNote?.trim()?.takeIf { it.isNotEmpty() }?.take(1000)

            if (!req.approved) {
                projectDependencyRequests.updateReview(lockedReq.id, DependencyRequestStatus.REJECTED, null, admin.id, cleanNote)
                projects.bumpStateVersion(projectId)
            } else {
                val appliedSeq: Long? = when (lockedReq.action) {
                    DependencyRequestAction.ADD, DependencyRequestAction.UPGRADE ->
                        applyUpsertInTx(lockedProject, lockedUpstream, req.overrideLeanRevisionSeq ?: lockedReq.requestedLeanRevisionSeq)
                    DependencyRequestAction.REMOVE -> {
                        applyRemoveInTx(lockedProject, lockedUpstream, force = req.force); null
                    }
                }
                projectDependencyRequests.updateReview(lockedReq.id, DependencyRequestStatus.APPROVED, appliedSeq, admin.id, cleanNote)
            }
            (projectDependencyRequests.findById(lockedReq.id) ?: lockedReq) to lockedUpstream.id
        }
        snapshotService.notifyChanged(projectId)
        snapshotService.notifyChanged(upstreamId)
        if (req.approved) gitMirrorService.syncAfterMainlineChange(projectId, "chore: apply dependency change ${upstreamId.value}", actor = admin)
        return buildRequestViews(listOf(updatedRecord)).first()
    }

    suspend fun cancelDependencyRequest(actor: AuthUser, projectId: ProjectId, reqId: DependencyRequestId): ProjectDependencyRequestView {
        val isProjectAdmin = projectAdmins.canManageProject(actor, projectId)
        val updated = SqlDatabase.tx {
            advisoryXactLock(AdvisoryLockKey.DEPENDENCY_GRAPH)
            val lockedReq = projectDependencyRequests.lockForUpdate(reqId)
                ?: finishCall(HttpStatus.NotFound.subStatus("依赖变更申请不存在: ${reqId.value}"))
            if (lockedReq.projectId != projectId) finishCall(HttpStatus.NotFound.subStatus("依赖变更申请不属于项目 '${projectId.value}'"))
            projects.lockForUpdate(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在: ${projectId.value}"))
            if (lockedReq.requestedByUserId != actor.id && !isProjectAdmin) {
                finishCall(HttpStatus.Forbidden.subStatus("仅申请人本人或项目管理员可取消该依赖申请"))
            }
            if (lockedReq.status != DependencyRequestStatus.PENDING) {
                finishCall(HttpStatus.Conflict.subStatus("仅 PENDING 状态的申请可取消 (当前: ${lockedReq.status})"))
            }
            projectDependencyRequests.markCanceled(lockedReq.id)
            projects.bumpStateVersion(projectId)
            projectDependencyRequests.findById(lockedReq.id) ?: lockedReq.copy(status = DependencyRequestStatus.CANCELED)
        }
        snapshotService.notifyChanged(projectId)
        return buildRequestViews(listOf(updated)).first()
    }

    private suspend fun buildRequestViews(records: List<ProjectDependencyRequestRecord>): List<ProjectDependencyRequestView> {
        if (records.isEmpty()) return emptyList()
        val projMap = projects.findByIds(records.map { it.dependsOnProjectId }.distinct())
        val userMap = users.findByIds((records.mapNotNull { it.requestedByUserId } + records.mapNotNull { it.reviewedByUserId }).distinct())
        return records.map { r ->
            val up = projMap[r.dependsOnProjectId]
            val reqUser = r.requestedByUserId?.let { userMap[it] }
            ProjectDependencyRequestView(
                id = r.id, projectId = r.projectId, dependsOnProjectId = r.dependsOnProjectId,
                dependsOnTitle = up?.title ?: r.dependsOnProjectId.value,
                dependsOnModuleRoot = up?.moduleRoot ?: LeanImportsGenerator.defaultModuleRootFromSlug(r.dependsOnProjectId.value),
                action = r.action, requestedLeanRevisionSeq = r.requestedLeanRevisionSeq,
                appliedLeanRevisionSeq = r.appliedLeanRevisionSeq, status = r.status, reason = r.reason,
                requestedByUsername = reqUser?.username, requestedByDisplayName = reqUser?.displayName,
                sessionId = r.sessionId, cardCode = r.cardCode,
                reviewedByUsername = r.reviewedByUserId?.let { userMap[it]?.username },
                reviewNote = r.reviewNote, createdAt = r.createdAt.toString(),
            )
        }
    }

    private fun toDependencyView(
        depId: ProjectId,
        pinnedRev: Long,
        fallbackModuleRoot: String,
        projMap: Map<ProjectId, ProjectRecord>,
        viaProjectIds: List<ProjectId> = emptyList(),
        createdAt: String? = null,
        updatedAt: String? = null,
    ): ProjectDependencyView {
        val up = projMap[depId]
        val latest = up?.headLeanRevisionSeq ?: pinnedRev
        return ProjectDependencyView(
            dependsOnProjectId = depId,
            dependsOnTitle = up?.title ?: depId.value,
            dependsOnModuleRoot = up?.moduleRoot ?: fallbackModuleRoot,
            dependsOnStatus = up?.status ?: ProjectStatus.ARCHIVED,
            pinnedLeanRevisionSeq = pinnedRev,
            latestLeanRevisionSeq = latest,
            updateAvailable = latest > pinnedRev && up?.status != ProjectStatus.ARCHIVED,
            viaProjectIds = viaProjectIds,
            createdAt = createdAt,
            updatedAt = updatedAt,
        )
    }

    suspend fun listProjectDependencies(projectId: ProjectId): ProjectDependenciesResponse {
        val project = projects.findById(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在: ${projectId.value}"))
        val directRows = projectDependencies.listByProject(projectId)
        val dependentRows = projectDependencies.listByUpstream(projectId)
        val requestRows = projectDependencyRequests.listByProject(projectId)
        val closure = runCatching { resolveTransitiveSnapshots(projectId) }.getOrDefault(ResolvedDependencyClosure(emptyList(), ""))
        val projMap = projects.findByIds((directRows.map { it.dependsOnProjectId } + closure.ordered.map { it.snapshot.projectId } + dependentRows.map { it.projectId }).distinct())

        val directViews = directRows.map { row ->
            toDependencyView(
                depId = row.dependsOnProjectId, pinnedRev = row.pinnedLeanRevisionSeq,
                fallbackModuleRoot = LeanImportsGenerator.defaultModuleRootFromSlug(row.dependsOnProjectId.value),
                projMap = projMap, createdAt = row.createdAt.toString(), updatedAt = row.updatedAt.toString(),
            )
        }
        val transitiveViews = closure.ordered.filterNot { it.direct }.map { item ->
            toDependencyView(
                depId = item.snapshot.projectId, pinnedRev = item.snapshot.leanRevisionSeq,
                fallbackModuleRoot = item.snapshot.moduleRoot, projMap = projMap, viaProjectIds = item.viaProjectIds,
            )
        }
        val dependents = dependentRows.mapNotNull { row ->
            projMap[row.projectId]?.let { ProjectDependentBrief(it.id, it.title, it.moduleRoot, it.status, row.pinnedLeanRevisionSeq) }
        }
        return ProjectDependenciesResponse(
            projectId = project.id, moduleRoot = project.moduleRoot, headLeanRevisionSeq = project.headLeanRevisionSeq,
            dependencies = directViews, transitiveDependencies = transitiveViews,
            dependents = dependents, requests = buildRequestViews(requestRows),
        )
    }

    /** Builds the read-only virtual `.deps/<upstream-slug>/...` tree from frozen transitive snapshots. */
    suspend fun buildVirtualDepFiles(projectId: ProjectId): Map<String, FileEntry> {
        val closure = runCatching { resolveTransitiveSnapshots(projectId) }.getOrNull() ?: return emptyMap()
        if (closure.ordered.isEmpty()) return emptyMap()
        val out = sortedMapOf<String, FileEntry>()
        for (item in closure.ordered) {
            val snap = item.snapshot
            val slug = snap.projectId.value
            val umbrella = LeanImportsGenerator.umbrellaPath(snap.moduleRoot)
            val specsPfx = LeanImportsGenerator.specsPrefix(snap.moduleRoot)
            val implPfx = LeanImportsGenerator.implPrefix(snap.moduleRoot)
            snap.overviewEntry?.let { out[".deps/$slug/OVERVIEW.md"] = it }
            for ((path, entry) in snap.exportedManifest) {
                if (path == umbrella || path.startsWith(specsPfx) || path.startsWith(implPfx)) out[".deps/$slug/$path"] = entry
            }
        }
        return out
    }

    suspend fun resolveVirtualDepFile(projectId: ProjectId, normPath: String): FileEntry? =
        if (normPath.startsWith(".deps/")) buildVirtualDepFiles(projectId)[normPath] else null

    suspend fun searchDeclarations(projectId: ProjectId, rawQuery: String, limit: Int = 60): ProjectDeclarationSearchResponse {
        val project = projects.findById(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在: ${projectId.value}"))
        val q = rawQuery.trim()
        if (q.isEmpty()) return ProjectDeclarationSearchResponse(query = "", hits = emptyList())
        val qLower = q.lowercase()
        val maxHits = limit.coerceIn(1, 200)

        data class ScoredHit(val score: Int, val hit: DeclarationSearchHit)
        val scored = mutableListOf<ScoredHit>()

        fun scanEntries(targetProjectId: ProjectId, moduleRoot: String, entries: Map<String, FileEntry>, pathPrefix: String, isDependency: Boolean) {
            val umbrella = LeanImportsGenerator.umbrellaPath(moduleRoot)
            for ((relPath, entry) in entries) {
                if (!relPath.endsWith(".lean") || relPath in LeanImportsGenerator.AUDIT_SCRIPT_PATHS || relPath == umbrella) continue
                if (isDependency && relPath.startsWith("src/Targets/")) continue
                val parsed = indexer.indexLeanCached(relPath, entry.sha256) { sourceStore.readObjectBytes(entry.sha256).toString(Charsets.UTF_8) }
                for (decl in parsed.declarations) {
                    val shortLow = decl.shortName.lowercase()
                    val fullLow = decl.name.lowercase()
                    val score = when {
                        shortLow == qLower || fullLow == qLower -> 0
                        shortLow.startsWith(qLower) || fullLow.endsWith(".$qLower") -> 1
                        fullLow.contains(qLower) -> 2
                        parsed.id.lowercase().contains(qLower) -> 3
                        decl.signature.lowercase().contains(qLower) -> 4
                        else -> continue
                    }
                    scored.add(
                        ScoredHit(
                            score = score * 2 + if (isDependency) 1 else 0,
                            hit = DeclarationSearchHit(
                                projectId = targetProjectId, moduleRoot = moduleRoot, moduleId = parsed.id,
                                path = if (pathPrefix.isEmpty()) relPath else "$pathPrefix/$relPath",
                                declarationName = decl.name, shortName = decl.shortName, kind = decl.kind,
                                signature = decl.signature.take(320), line = decl.line, isDependency = isDependency,
                            ),
                        )
                    )
                }
            }
        }

        scanEntries(project.id, project.moduleRoot, sourceStore.currentManifestOrNull(project.id).orEmpty(), "", false)
        runCatching { resolveTransitiveSnapshots(project.id) }.getOrNull()?.ordered?.forEach { item ->
            val snap = item.snapshot
            scanEntries(snap.projectId, snap.moduleRoot, snap.exportedManifest, ".deps/${snap.projectId.value}", true)
        }
        return ProjectDeclarationSearchResponse(
            query = q,
            hits = scored.sortedWith(compareBy<ScoredHit>({ it.score }, { it.hit.declarationName }, { it.hit.path })).take(maxHits).map { it.hit },
        )
    }

    suspend fun listDirectDependencyBriefs(projectId: ProjectId): List<ProjectDependencyBrief> {
        val rows = projectDependencies.listByProject(projectId)
        if (rows.isEmpty()) return emptyList()
        val projMap = projects.findByIds(rows.map { it.dependsOnProjectId })
        return rows.map { toDependencyBrief(it, projMap) }
    }
}
