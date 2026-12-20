package dev.voirilyn.voirilean.jobs

import dev.voirilyn.voirilean.dashboard.LeanSourceIndexer
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.source.InternalDepSpec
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
        fun computeDepCacheKey(
            snapshot: ProjectRevisionSnapshotRecord,
            childDepsFingerprint: String,
        ): String {
            val payload = buildString {
                append("dep-v1:")
                append(snapshot.projectId.value)
                append(':')
                append(snapshot.leanRevisionSeq)
                append(':')
                append(snapshot.runtimeEnvHash)
                append(':')
                append(childDepsFingerprint)
                for ((path, entry) in snapshot.exportedManifest.toSortedMap()) {
                    append('\n')
                    append(path)
                    append('=')
                    append(entry.sha256)
                }
            }
            return FileUtils.sha256Hex(payload)
        }

        fun computeDirectChildrenDepsFingerprint(
            sortedChildren: List<PinnedDependencyRef>,
            cacheKeyByProject: Map<ProjectId, String>,
        ): String {
            if (sortedChildren.isEmpty()) return ""
            val payload = "deps-v1:" + sortedChildren.joinToString(";") { c ->
                "${c.projectId.value}@${c.leanRevisionSeq}:${cacheKeyByProject.getValue(c.projectId)}"
            }
            return FileUtils.sha256Hex(payload)
        }

        fun computeDepsFingerprint(ordered: List<ResolvedUpstreamSnapshot>): String {
            if (ordered.isEmpty()) return ""
            val payload = "deps-v1:" + ordered.joinToString(";") {
                "${it.snapshot.projectId.value}@${it.snapshot.leanRevisionSeq}:${it.depCacheKey}"
            }
            return FileUtils.sha256Hex(payload)
        }
    }

    private suspend fun pinSnapshotArtifactsBestEffort(snapshot: ProjectRevisionSnapshotRecord): Boolean {
        val sortedChildren = snapshot.directDependencies.sortedBy { it.projectId.value }
        val childDepsFp = if (sortedChildren.isEmpty()) {
            ""
        } else {
            val childClosure = resolveTransitiveSnapshotsForDirect(snapshot.projectId, sortedChildren)
            val cacheKeyMap = childClosure.ordered.associate { it.snapshot.projectId to it.depCacheKey }
            computeDirectChildrenDepsFingerprint(sortedChildren, cacheKeyMap)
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

    suspend fun pinSnapshotArtifactsForRevisionIfExists(
        projectId: ProjectId,
        leanRevisionSeq: Long,
    ): Boolean {
        val snapshot = projectRevisionSnapshots.find(projectId, leanRevisionSeq) ?: return false
        return runCatching { pinSnapshotArtifactsBestEffort(snapshot) }.getOrDefault(false)
    }

    /**
     * Ensures an immutable snapshot exists for `(upstream.id, targetLeanRevSeq)`.
     * Must be called inside an active transaction where `upstream` is locked (or read consistently).
     */
    suspend fun ensureSnapshotInTx(
        upstream: ProjectRecord,
        targetLeanRevSeq: Long,
    ): ProjectRevisionSnapshotRecord {
        projectRevisionSnapshots.find(upstream.id, targetLeanRevSeq)?.let { existing ->
            runCatching { pinSnapshotArtifactsBestEffort(existing) }
            return existing
        }
        if (targetLeanRevSeq != upstream.headLeanRevisionSeq) {
            finishCall(
                HttpStatus.BadRequest.subStatus(
                    "上游项目 '${upstream.slug}' 的历史 Lean 版本 #$targetLeanRevSeq 不存在快照，当前最新 Lean 版本为 #${upstream.headLeanRevisionSeq}"
                )
            )
        }
        val mainlineFiles = sourceStore.currentManifest(upstream.id)
        val directDepRows = projectDependencies.listByProject(upstream.id)
        val depProjectMap = projects.findByIds(directDepRows.map { it.dependsOnProjectId })
        val internalSpecs = directDepRows.map { row ->
            val modRoot = depProjectMap[row.dependsOnProjectId]?.moduleRoot
                ?: projectRevisionSnapshots.find(row.dependsOnProjectId, row.pinnedLeanRevisionSeq)?.moduleRoot
                ?: LeanImportsGenerator.defaultModuleRootFromSlug(row.dependsOnProjectId.value)
            InternalDepSpec(
                projectId = row.dependsOnProjectId,
                lakePackageName = LeanImportsGenerator.lakePackageName(row.dependsOnProjectId),
                moduleRoot = modRoot,
            )
        }
        val rawLakefile = mainlineFiles["lakefile.toml"]
            ?.let { sourceStore.readObjectBytes(it.sha256).toString(Charsets.UTF_8) }
            ?: LeanImportsGenerator.defaultLakefileToml(upstream.id, upstream.moduleRoot)
        val cleanExportedLakefile = LeanImportsGenerator.buildExportedUpstreamLakefileToml(
            lakefileToml = rawLakefile,
            moduleRoot = upstream.moduleRoot,
            internalDeps = internalSpecs,
        )
        val cleanLakefileEntry = sourceStore.putObjectBytes(cleanExportedLakefile.toByteArray(Charsets.UTF_8))
        val exportedManifest = SourceStore.filterExportedUpstreamLeanFiles(
            moduleRoot = upstream.moduleRoot,
            files = mainlineFiles,
            cleanExportedLakefileEntry = cleanLakefileEntry,
        )
        val snapshot = ProjectRevisionSnapshotRecord(
            projectId = upstream.id,
            leanRevisionSeq = targetLeanRevSeq,
            moduleRoot = upstream.moduleRoot,
            runtimeEnvHash = upstream.runtimeEnvHash,
            exportedManifest = exportedManifest,
            overviewEntry = mainlineFiles["OVERVIEW.md"],
            directDependencies = directDepRows.map {
                PinnedDependencyRef(it.dependsOnProjectId, it.pinnedLeanRevisionSeq)
            },
            createdAt = Clock.System.now(),
        )
        projectRevisionSnapshots.upsertSnapshot(snapshot)
        runCatching { pinSnapshotArtifactsBestEffort(snapshot) }
        return snapshot
    }

    /**
     * Resolves the full transitive closure of pinned upstream snapshots in topological order
     * (deepest upstream first), enforcing DAG acyclicity and diamond revision consistency.
     */
    suspend fun resolveTransitiveSnapshots(projectId: ProjectId): ResolvedDependencyClosure {
        val direct = projectDependencies.listByProject(projectId)
        val directRefs = direct.map { PinnedDependencyRef(it.dependsOnProjectId, it.pinnedLeanRevisionSeq) }
        return resolveTransitiveSnapshotsForDirect(rootProjectId = projectId, directRefs = directRefs)
    }

    suspend fun resolveTransitiveSnapshotsForDirect(
        rootProjectId: ProjectId?,
        directRefs: List<PinnedDependencyRef>,
        overrideSnapshots: Map<Pair<ProjectId, Long>, ProjectRevisionSnapshotRecord> = emptyMap(),
    ): ResolvedDependencyClosure {
        if (directRefs.isEmpty()) {
            return ResolvedDependencyClosure(emptyList(), "")
        }

        val directSet = directRefs.map { it.projectId }.toSet()
        val pinnedRevByProject = linkedMapOf<ProjectId, Long>()
        val viaByProject = linkedMapOf<ProjectId, LinkedHashSet<ProjectId>>()
        val visiting = linkedSetOf<ProjectId>()
        val visited = linkedSetOf<ProjectId>()
        val orderedSnapshots = mutableListOf<ProjectRevisionSnapshotRecord>()
        val cacheKeyByProject = hashMapOf<ProjectId, String>()
        val resolvedByProject = linkedMapOf<ProjectId, ResolvedUpstreamSnapshot>()

        suspend fun loadSnapshot(ref: PinnedDependencyRef): ProjectRevisionSnapshotRecord {
            val key = ref.projectId to ref.leanRevisionSeq
            return overrideSnapshots[key]
                ?: projectRevisionSnapshots.find(ref.projectId, ref.leanRevisionSeq)
                ?: throw IllegalStateException("缺少上游项目快照 ${ref.projectId.value}@#${ref.leanRevisionSeq}")
        }

        suspend fun dfs(ref: PinnedDependencyRef, viaParent: ProjectId?) {
            val pid = ref.projectId
            if (rootProjectId != null && pid == rootProjectId) {
                throw IllegalArgumentException("检测到项目间循环依赖: 路径回环至 '${rootProjectId.value}'")
            }
            if (pid in visiting) {
                throw IllegalArgumentException("检测到项目间循环依赖: 涉及项目 '${pid.value}'")
            }
            val prevRev = pinnedRevByProject[pid]
            if (prevRev != null && prevRev != ref.leanRevisionSeq) {
                throw IllegalArgumentException(
                    "检测到菱形依赖版本冲突: 项目 '${pid.value}' 同时被锁定到版本 #$prevRev 与 #${ref.leanRevisionSeq}，请先统一上游依赖版本"
                )
            }
            pinnedRevByProject[pid] = ref.leanRevisionSeq
            if (viaParent != null) {
                viaByProject.getOrPut(pid) { linkedSetOf() }.add(viaParent)
            }
            if (pid in visited) return

            visiting.add(pid)
            val snap = loadSnapshot(ref)
            val sortedChildren = snap.directDependencies.sortedBy { it.projectId.value }
            for (child in sortedChildren) {
                dfs(child, pid)
            }
            visiting.remove(pid)
            visited.add(pid)
            orderedSnapshots.add(snap)
        }

        for (ref in directRefs.sortedBy { it.projectId.value }) {
            dfs(ref, viaParent = null)
        }

        val ordered = mutableListOf<ResolvedUpstreamSnapshot>()
        for (snap in orderedSnapshots) {
            val sortedChildren = snap.directDependencies.sortedBy { it.projectId.value }
            val childDepsFp = computeDirectChildrenDepsFingerprint(sortedChildren, cacheKeyByProject)
            val depCacheKey = computeDepCacheKey(snap, childDepsFp)
            cacheKeyByProject[snap.projectId] = depCacheKey
            val portableCompatKey = BuildArtifactLayout.portableCompatibilityKey(
                manifest = snap.exportedManifest,
                runtimeEnvHash = snap.runtimeEnvHash,
                depsFingerprint = childDepsFp,
            )
            val item = ResolvedUpstreamSnapshot(
                snapshot = snap,
                depCacheKey = depCacheKey,
                portableCompatKey = portableCompatKey,
                directDepSlugs = sortedChildren.map { it.projectId.value },
                direct = snap.projectId in directSet,
                viaProjectIds = viaByProject[snap.projectId]?.toList().orEmpty(),
            )
            resolvedByProject[snap.projectId] = item
            ordered.add(item)
        }

        return ResolvedDependencyClosure(
            ordered = ordered,
            depsFingerprint = computeDepsFingerprint(ordered),
        )
    }

    fun toAssignedDependencies(closure: ResolvedDependencyClosure): List<AssignedProjectDependency> =
        closure.ordered.map { item ->
            val snap = item.snapshot
            val cachedArtifactCompat = buildArtifactStore
                .getManifestForRevision(snap.projectId, snap.leanRevisionSeq)
                ?.portableCompatKey
                ?.takeIf { it == item.portableCompatKey }
            AssignedProjectDependency(
                projectId = snap.projectId,
                moduleRoot = snap.moduleRoot,
                lakePackageName = LeanImportsGenerator.lakePackageName(snap.projectId),
                leanRevisionSeq = snap.leanRevisionSeq,
                directDepSlugs = item.directDepSlugs,
                depCacheKey = item.depCacheKey,
                portableCompatKey = item.portableCompatKey,
                artifactCacheCompatibilityKey = cachedArtifactCompat,
                manifest = snap.exportedManifest,
            )
        }

    /**
     * Checks live `project_dependencies` adjacency graph with proposed edges for [projectId] to prevent cycles.
     */
    private suspend fun assertNoLiveGraphCycleInTx(
        projectId: ProjectId,
        proposedDirectUpstreams: Set<ProjectId>,
    ) {
        val allEdges = projectDependencies.listAll()
        val adj = hashMapOf<ProjectId, MutableSet<ProjectId>>()
        for (edge in allEdges) {
            if (edge.projectId == projectId) continue
            adj.getOrPut(edge.projectId) { linkedSetOf() }.add(edge.dependsOnProjectId)
        }
        adj[projectId] = proposedDirectUpstreams.toMutableSet()

        // Verify projectId cannot reach itself in live graph
        val visited = hashSetOf<ProjectId>()
        val queue = ArrayDeque<ProjectId>()
        for (u in proposedDirectUpstreams) {
            if (u == projectId) {
                finishCall(HttpStatus.Conflict.subStatus("项目不能依赖自身"))
            }
            if (visited.add(u)) queue.addLast(u)
        }
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            for (next in adj[cur].orEmpty()) {
                if (next == projectId) {
                    finishCall(HttpStatus.Conflict.subStatus("检测到项目间循环依赖: '${cur.value}' 已直接或间接依赖 '${projectId.value}'"))
                }
                if (visited.add(next)) queue.addLast(next)
            }
        }
    }

    /**
     * Applies initial dependencies during atomic project creation.
     * Caller MUST hold `projects.lockDependencyGraph()` and have already inserted `project` into `projects`.
     * Returns the updated initial manifest (with synced internal `[[require]]`s in `lakefile.toml`).
     */
    suspend fun applyInitialDependenciesInTx(
        actor: AuthUser,
        project: ProjectRecord,
        rawInputs: List<CreateProjectDependencyInput>,
        baseFiles: Map<String, FileEntry>,
    ): Map<String, FileEntry> {
        if (rawInputs.isEmpty()) return baseFiles
        val deduped = linkedMapOf<ProjectId, Long?>()
        for (inp in rawInputs) {
            if (inp.dependsOnProjectId == project.id) {
                finishCall(HttpStatus.BadRequest.subStatus("项目不能依赖自身"))
            }
            if (deduped.containsKey(inp.dependsOnProjectId)) {
                finishCall(HttpStatus.BadRequest.subStatus("重复声明了上游依赖 '${inp.dependsOnProjectId.value}'"))
            }
            deduped[inp.dependsOnProjectId] = inp.pinnedLeanRevisionSeq
        }

        val upstreamIds = deduped.keys.sorted()
        val upstreams = linkedMapOf<ProjectId, ProjectRecord>()
        for (uid in upstreamIds) {
            val up = projects.lockForUpdate(uid)
                ?: finishCall(HttpStatus.NotFound.subStatus("上游依赖项目不存在: ${uid.value}"))
            if (up.status == ProjectStatus.ARCHIVED) {
                finishCall(HttpStatus.Conflict.subStatus("上游项目 '${up.slug}' 已归档 (ARCHIVED)，不能新增为依赖"))
            }
            if (up.runtimeEnvHash != project.runtimeEnvHash) {
                finishCall(
                    HttpStatus.Conflict.subStatus(
                        "上游项目 '${up.slug}' 的 Lean 工具链/外部依赖环境 (${up.leanToolchain}, env=${up.runtimeEnvHash.take(12)}) " +
                            "与当前项目 (${project.leanToolchain}, env=${project.runtimeEnvHash.take(12)}) 不一致"
                    )
                )
            }
            upstreams[uid] = up
        }

        assertNoLiveGraphCycleInTx(project.id, upstreams.keys)

        val directRefs = mutableListOf<PinnedDependencyRef>()
        val overrideSnapshots = linkedMapOf<Pair<ProjectId, Long>, ProjectRevisionSnapshotRecord>()
        for ((uid, requestedSeq) in deduped) {
            val up = upstreams.getValue(uid)
            val effectiveSeq = requestedSeq ?: up.headLeanRevisionSeq
            if (effectiveSeq <= 0L) {
                finishCall(HttpStatus.BadRequest.subStatus("上游项目 '${up.slug}' 尚未初始化 Lean 主线版本"))
            }
            val snap = ensureSnapshotInTx(up, effectiveSeq)
            directRefs.add(PinnedDependencyRef(uid, effectiveSeq))
            overrideSnapshots[uid to effectiveSeq] = snap
        }

        runCatching {
            resolveTransitiveSnapshotsForDirect(project.id, directRefs, overrideSnapshots)
        }.getOrElse { err ->
            finishCall(HttpStatus.Conflict.subStatus(err.message ?: "依赖闭包校验失败"))
        }

        for (ref in directRefs) {
            projectDependencies.upsert(
                projectId = project.id,
                dependsOnProjectId = ref.projectId,
                pinnedLeanRevisionSeq = ref.leanRevisionSeq,
                addedByUserId = actor.id,
            )
        }

        val internalSpecs = directRefs.map { ref ->
            val up = upstreams.getValue(ref.projectId)
            InternalDepSpec(
                projectId = up.id,
                lakePackageName = LeanImportsGenerator.lakePackageName(up.id),
                moduleRoot = up.moduleRoot,
            )
        }
        val rawLakefile = baseFiles["lakefile.toml"]
            ?.let { sourceStore.readObjectBytes(it.sha256).toString(Charsets.UTF_8) }
            ?: LeanImportsGenerator.defaultLakefileToml(project.id, project.moduleRoot)
        val syncedLakefile = LeanImportsGenerator.syncInternalRequires(rawLakefile, internalSpecs)
        val updated = baseFiles.toMutableMap()
        updated["lakefile.toml"] = sourceStore.putObjectBytes(syncedLakefile.toByteArray(Charsets.UTF_8))
        return updated.toSortedMap()
    }

    private suspend fun syncDownstreamLakefileAndAdvanceInTx(
        lockedProject: ProjectRecord,
    ) {
        val directRows = projectDependencies.listByProject(lockedProject.id)
        val depProjects = projects.findByIds(directRows.map { it.dependsOnProjectId })
        val internalSpecs = directRows.map { row ->
            val modRoot = depProjects[row.dependsOnProjectId]?.moduleRoot
                ?: projectRevisionSnapshots.find(row.dependsOnProjectId, row.pinnedLeanRevisionSeq)?.moduleRoot
                ?: LeanImportsGenerator.defaultModuleRootFromSlug(row.dependsOnProjectId.value)
            InternalDepSpec(
                projectId = row.dependsOnProjectId,
                lakePackageName = LeanImportsGenerator.lakePackageName(row.dependsOnProjectId),
                moduleRoot = modRoot,
            )
        }
        val headFiles = sourceStore.currentManifest(lockedProject.id)
        val rawLakefile = headFiles["lakefile.toml"]
            ?.let { sourceStore.readObjectBytes(it.sha256).toString(Charsets.UTF_8) }
            ?: LeanImportsGenerator.defaultLakefileToml(lockedProject.id, lockedProject.moduleRoot)
        val syncedLakefile = LeanImportsGenerator.syncInternalRequires(rawLakefile, internalSpecs)
        val commit = sourceStore.commitDirectFiles(
            projectId = lockedProject.id,
            updatedTextFiles = mapOf("lakefile.toml" to syncedLakefile),
            regenerateImports = true,
            lockedProject = lockedProject,
            currentFiles = headFiles,
        )
        // Even if lakefile.toml bytes didn't change (e.g. upgrading pinnedLeanRevisionSeq on an existing dep),
        // we MUST advance headLeanRevisionSeq so in-flight ACCEPTANCE jobs rebase against the new dependency snapshot!
        if (commit.seq == lockedProject.headRevisionSeq) {
            projects.advanceRevision(lockedProject.id, leanChanged = true)
        }
    }

    private suspend fun applyUpsertInTx(
        actor: AuthUser,
        lockedProject: ProjectRecord,
        lockedUpstream: ProjectRecord,
        requestedSeq: Long?,
    ): Long {
        if (lockedProject.id == lockedUpstream.id) {
            finishCall(HttpStatus.BadRequest.subStatus("项目不能依赖自身"))
        }
        if (lockedProject.status == ProjectStatus.ARCHIVED) {
            finishCall(HttpStatus.Conflict.subStatus("项目 '${lockedProject.slug}' 已归档，禁止修改依赖"))
        }
        if (lockedUpstream.status == ProjectStatus.ARCHIVED) {
            finishCall(HttpStatus.Conflict.subStatus("上游项目 '${lockedUpstream.slug}' 已归档 (ARCHIVED)，不能新增或升级依赖"))
        }
        if (lockedUpstream.runtimeEnvHash != lockedProject.runtimeEnvHash) {
            finishCall(
                HttpStatus.Conflict.subStatus(
                    "上游项目 '${lockedUpstream.slug}' 的 Lean 工具链/外部依赖环境 (${lockedUpstream.leanToolchain}, env=${lockedUpstream.runtimeEnvHash.take(12)}) " +
                        "与当前项目 (${lockedProject.leanToolchain}, env=${lockedProject.runtimeEnvHash.take(12)}) 不一致"
                )
            )
        }

        val targetSeq = requestedSeq ?: lockedUpstream.headLeanRevisionSeq
        if (targetSeq <= 0L) {
            finishCall(HttpStatus.BadRequest.subStatus("上游项目 '${lockedUpstream.slug}' 尚无可用的 Lean 主线版本"))
        }

        val currentDirect = projectDependencies.listByProject(lockedProject.id)
        val proposedDirectMap = currentDirect.associate { it.dependsOnProjectId to it.pinnedLeanRevisionSeq }.toMutableMap()
        proposedDirectMap[lockedUpstream.id] = targetSeq

        assertNoLiveGraphCycleInTx(lockedProject.id, proposedDirectMap.keys)

        val snap = ensureSnapshotInTx(lockedUpstream, targetSeq)
        val proposedRefs = proposedDirectMap.map { (k, v) -> PinnedDependencyRef(k, v) }
        runCatching {
            resolveTransitiveSnapshotsForDirect(
                rootProjectId = lockedProject.id,
                directRefs = proposedRefs,
                overrideSnapshots = mapOf((lockedUpstream.id to targetSeq) to snap),
            )
        }.getOrElse { err ->
            finishCall(HttpStatus.Conflict.subStatus(err.message ?: "依赖闭包校验失败"))
        }

        projectDependencies.upsert(
            projectId = lockedProject.id,
            dependsOnProjectId = lockedUpstream.id,
            pinnedLeanRevisionSeq = targetSeq,
            addedByUserId = actor.id,
        )
        syncDownstreamLakefileAndAdvanceInTx(lockedProject)
        return targetSeq
    }

    private suspend fun applyRemoveInTx(
        lockedProject: ProjectRecord,
        lockedUpstream: ProjectRecord,
        force: Boolean,
    ) {
        if (lockedProject.status == ProjectStatus.ARCHIVED) {
            finishCall(HttpStatus.Conflict.subStatus("项目 '${lockedProject.slug}' 已归档，禁止修改依赖"))
        }
        projectDependencies.find(lockedProject.id, lockedUpstream.id)
            ?: finishCall(HttpStatus.NotFound.subStatus("项目 '${lockedProject.slug}' 当前未直接依赖 '${lockedUpstream.slug}'"))

        if (!force) {
            val headFiles = sourceStore.currentManifest(lockedProject.id)
            val leanTexts = linkedMapOf<String, String>()
            for ((path, entry) in headFiles) {
                if (!path.endsWith(".lean")) continue
                if (path == "test/Test/AxiomAudit.lean") continue
                leanTexts[path] = sourceStore.readObjectBytes(entry.sha256).toString(Charsets.UTF_8)
            }
            for (c in cards.listByProject(lockedProject.id)) {
                if (c.status.isVoided() || c.targetCode.isNullOrBlank()) continue
                val tp = "src/Targets/${c.code}.lean"
                leanTexts.putIfAbsent(tp, c.targetCode)
            }
            val hits = SourceChecks.findImportsOfModuleRoot(leanTexts, lockedUpstream.moduleRoot)
            if (hits.isNotEmpty()) {
                val preview = hits.take(10).joinToString(", ") { "${it.first}:${it.second}" }
                val more = if (hits.size > 10) " 等共 ${hits.size} 处" else ""
                finishCall(
                    HttpStatus.Conflict.subStatus(
                        "项目代码中仍存在对上游模块 '${lockedUpstream.moduleRoot}' 的 import 引用 ($preview$more)；请先清理引用，或传入 force=true 强制移除"
                    )
                )
            }
        }

        projectDependencies.delete(lockedProject.id, lockedUpstream.id)
        syncDownstreamLakefileAndAdvanceInTx(lockedProject)
    }

    suspend fun adminUpsertDependency(
        actor: AuthUser,
        projectId: ProjectId,
        req: AdminUpsertDependencyRequest,
    ): ProjectDependenciesResponse {
        if (projectId == req.dependsOnProjectId) {
            finishCall(HttpStatus.BadRequest.subStatus("项目不能依赖自身"))
        }
        SqlDatabase.tx {
            projects.lockDependencyGraph()
            val lockedMap = listOf(projectId, req.dependsOnProjectId).distinct().sorted().associateWith { pid ->
                projects.lockForUpdate(pid)
            }
            val lockedProject = lockedMap[projectId]
                ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在: ${projectId.value}"))
            val lockedUpstream = lockedMap[req.dependsOnProjectId]
                ?: finishCall(HttpStatus.NotFound.subStatus("上游依赖项目不存在: ${req.dependsOnProjectId.value}"))
            applyUpsertInTx(actor, lockedProject, lockedUpstream, req.pinnedLeanRevisionSeq)
        }
        snapshotService.notifyChanged(projectId)
        snapshotService.notifyChanged(req.dependsOnProjectId)
        return listProjectDependencies(projectId)
    }

    suspend fun adminRemoveDependency(
        actor: AuthUser,
        projectId: ProjectId,
        depProjectId: ProjectId,
        force: Boolean = false,
    ): ProjectDependenciesResponse {
        SqlDatabase.tx {
            projects.lockDependencyGraph()
            val lockedMap = listOf(projectId, depProjectId).distinct().sorted().associateWith { pid ->
                projects.lockForUpdate(pid)
            }
            val lockedProject = lockedMap[projectId]
                ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在: ${projectId.value}"))
            val lockedUpstream = lockedMap[depProjectId]
                ?: finishCall(HttpStatus.NotFound.subStatus("上游依赖项目不存在: ${depProjectId.value}"))
            applyRemoveInTx(lockedProject, lockedUpstream, force = force)
        }
        snapshotService.notifyChanged(projectId)
        snapshotService.notifyChanged(depProjectId)
        return listProjectDependencies(projectId)
    }

    suspend fun submitDependencyRequest(
        actor: AuthUser,
        projectId: ProjectId,
        req: SubmitDependencyRequestBody,
    ): ProjectDependencyRequestView {
        val reason = req.reason.trim()
        if (reason.length < 10) {
            finishCall(HttpStatus.BadRequest.subStatus("依赖变更申请说明 reason 至少需要 10 个字符"))
        }
        if (projectId == req.dependsOnProjectId) {
            finishCall(HttpStatus.BadRequest.subStatus("项目不能依赖自身"))
        }

        val created = SqlDatabase.tx {
            projects.lockDependencyGraph()
            val lockedMap = listOf(projectId, req.dependsOnProjectId).distinct().sorted().associateWith { pid ->
                projects.lockForUpdate(pid)
            }
            val project = lockedMap[projectId]
                ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在: ${projectId.value}"))
            val upstream = lockedMap[req.dependsOnProjectId]
                ?: finishCall(HttpStatus.NotFound.subStatus("上游依赖项目不存在: ${req.dependsOnProjectId.value}"))
            if (project.status == ProjectStatus.ARCHIVED) {
                finishCall(HttpStatus.Conflict.subStatus("项目 '${project.slug}' 已归档，禁止提交依赖变更申请"))
            }
            if (projectDependencyRequests.hasPending(projectId, upstream.id, req.action)) {
                finishCall(
                    HttpStatus.Conflict.subStatus(
                        "已存在针对上游 '${upstream.slug}' 的待审批 ${req.action.name} 申请，请等待审批或先取消原申请"
                    )
                )
            }

            if (req.sessionId != null) {
                val sess = sessions.findById(req.sessionId)
                    ?: finishCall(HttpStatus.BadRequest.subStatus("关联的会话不存在: ${req.sessionId.value}"))
                if (sess.projectId != projectId) {
                    finishCall(HttpStatus.BadRequest.subStatus("关联会话不属于项目 '${project.slug}'"))
                }
            }

            val existingDep = projectDependencies.find(projectId, upstream.id)
            var resolvedRequestedSeq = req.targetLeanRevisionSeq
            when (req.action) {
                DependencyRequestAction.ADD -> {
                    if (existingDep != null) {
                        finishCall(HttpStatus.Conflict.subStatus("项目已直接依赖 '${upstream.slug}' (Rev #${existingDep.pinnedLeanRevisionSeq})，如需更新请提交 UPGRADE 申请"))
                    }
                    if (upstream.status == ProjectStatus.ARCHIVED) {
                        finishCall(HttpStatus.Conflict.subStatus("上游项目 '${upstream.slug}' 已归档，不能申请新增依赖"))
                    }
                    if (upstream.runtimeEnvHash != project.runtimeEnvHash) {
                        finishCall(HttpStatus.Conflict.subStatus("上游项目 '${upstream.slug}' 的 Lean 环境与当前项目不一致"))
                    }
                    val currentDirect = projectDependencies.listByProject(projectId).map { it.dependsOnProjectId }.toSet()
                    assertNoLiveGraphCycleInTx(projectId, currentDirect + upstream.id)
                    if (resolvedRequestedSeq != null) {
                        if (resolvedRequestedSeq != upstream.headLeanRevisionSeq &&
                            projectRevisionSnapshots.find(upstream.id, resolvedRequestedSeq) == null
                        ) {
                            finishCall(HttpStatus.BadRequest.subStatus("上游项目 '${upstream.slug}' 不存在历史版本 #$resolvedRequestedSeq 的快照"))
                        }
                        ensureSnapshotInTx(upstream, resolvedRequestedSeq)
                    }
                }
                DependencyRequestAction.UPGRADE -> {
                    if (existingDep == null) {
                        finishCall(HttpStatus.NotFound.subStatus("项目尚未依赖 '${upstream.slug}'，请提交 ADD 申请"))
                    }
                    if (upstream.status == ProjectStatus.ARCHIVED) {
                        finishCall(HttpStatus.Conflict.subStatus("上游项目 '${upstream.slug}' 已归档，不能申请升级依赖"))
                    }
                    if (upstream.runtimeEnvHash != project.runtimeEnvHash) {
                        finishCall(HttpStatus.Conflict.subStatus("上游项目 '${upstream.slug}' 的 Lean 环境与当前项目不一致"))
                    }
                    val targetSeq = resolvedRequestedSeq ?: upstream.headLeanRevisionSeq
                    if (targetSeq == existingDep.pinnedLeanRevisionSeq) {
                        finishCall(HttpStatus.Conflict.subStatus("当前已锁定到上游 '${upstream.slug}' 的版本 #$targetSeq，无需升级"))
                    }
                    if (resolvedRequestedSeq != null && resolvedRequestedSeq != upstream.headLeanRevisionSeq &&
                        projectRevisionSnapshots.find(upstream.id, resolvedRequestedSeq) == null
                    ) {
                        finishCall(HttpStatus.BadRequest.subStatus("上游项目 '${upstream.slug}' 不存在历史版本 #$resolvedRequestedSeq 的快照"))
                    }
                    ensureSnapshotInTx(upstream, targetSeq)
                    resolvedRequestedSeq = targetSeq
                }
                DependencyRequestAction.REMOVE -> {
                    if (existingDep == null) {
                        finishCall(HttpStatus.NotFound.subStatus("项目当前未直接依赖 '${upstream.slug}'，无需移除"))
                    }
                    resolvedRequestedSeq = null
                }
            }

            val rec = ProjectDependencyRequestRecord(
                id = DependencyRequestId.random(),
                projectId = projectId,
                dependsOnProjectId = upstream.id,
                action = req.action,
                requestedLeanRevisionSeq = resolvedRequestedSeq,
                appliedLeanRevisionSeq = null,
                status = DependencyRequestStatus.PENDING,
                reason = reason,
                requestedByUserId = actor.id,
                sessionId = req.sessionId,
                cardCode = req.cardCode?.trim()?.takeIf { it.isNotEmpty() }?.take(64),
                reviewedByUserId = null,
                reviewNote = null,
                createdAt = Clock.System.now(),
                reviewedAt = null,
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
            projects.lockDependencyGraph()
            val lockedReq = projectDependencyRequests.lockForUpdate(reqId)
                ?: finishCall(HttpStatus.NotFound.subStatus("依赖变更申请不存在: ${reqId.value}"))
            if (lockedReq.projectId != projectId) {
                finishCall(HttpStatus.NotFound.subStatus("依赖变更申请不属于项目 '${projectId.value}'"))
            }
            if (lockedReq.status != DependencyRequestStatus.PENDING) {
                finishCall(HttpStatus.Conflict.subStatus("该依赖变更申请已处理 (${lockedReq.status})"))
            }
            val lockedMap = listOf(projectId, lockedReq.dependsOnProjectId).distinct().sorted().associateWith { pid ->
                projects.lockForUpdate(pid)
            }
            val lockedProject = lockedMap[projectId]
                ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在: ${projectId.value}"))
            val lockedUpstream = lockedMap[lockedReq.dependsOnProjectId]
                ?: finishCall(HttpStatus.NotFound.subStatus("上游依赖项目不存在: ${lockedReq.dependsOnProjectId.value}"))

            val cleanNote = req.reviewNote?.trim()?.takeIf { it.isNotEmpty() }?.take(1000)
            if (!req.approved) {
                projectDependencyRequests.updateReview(
                    id = lockedReq.id,
                    status = DependencyRequestStatus.REJECTED,
                    appliedLeanRevisionSeq = null,
                    reviewedByUserId = admin.id,
                    reviewNote = cleanNote,
                )
                projects.bumpStateVersion(projectId)
            } else {
                val appliedSeq: Long? = when (lockedReq.action) {
                    DependencyRequestAction.ADD, DependencyRequestAction.UPGRADE -> {
                        val desiredSeq = req.overrideLeanRevisionSeq ?: lockedReq.requestedLeanRevisionSeq
                        applyUpsertInTx(admin, lockedProject, lockedUpstream, desiredSeq)
                    }
                    DependencyRequestAction.REMOVE -> {
                        applyRemoveInTx(lockedProject, lockedUpstream, force = req.force)
                        null
                    }
                }
                projectDependencyRequests.updateReview(
                    id = lockedReq.id,
                    status = DependencyRequestStatus.APPROVED,
                    appliedLeanRevisionSeq = appliedSeq,
                    reviewedByUserId = admin.id,
                    reviewNote = cleanNote,
                )
            }
            val refreshed = projectDependencyRequests.findById(lockedReq.id) ?: lockedReq
            refreshed to lockedUpstream.id
        }

        snapshotService.notifyChanged(projectId)
        snapshotService.notifyChanged(upstreamId)
        return buildRequestViews(listOf(updatedRecord)).first()
    }

    suspend fun cancelDependencyRequest(
        actor: AuthUser,
        projectId: ProjectId,
        reqId: DependencyRequestId,
    ): ProjectDependencyRequestView {
        val isProjectAdmin = projectAdmins.canManageProject(actor, projectId)
        val updated = SqlDatabase.tx {
            projects.lockForUpdate(projectId)
                ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在: ${projectId.value}"))
            val lockedReq = projectDependencyRequests.lockForUpdate(reqId)
                ?: finishCall(HttpStatus.NotFound.subStatus("依赖变更申请不存在: ${reqId.value}"))
            if (lockedReq.projectId != projectId) {
                finishCall(HttpStatus.NotFound.subStatus("依赖变更申请不属于项目 '${projectId.value}'"))
            }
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

    suspend fun listDependencyRequests(
        projectId: ProjectId,
        status: DependencyRequestStatus? = null,
    ): List<ProjectDependencyRequestView> {
        projects.findById(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在: ${projectId.value}"))
        val records = projectDependencyRequests.listByProject(projectId, status)
        return buildRequestViews(records)
    }

    private suspend fun buildRequestViews(
        records: List<ProjectDependencyRequestRecord>,
    ): List<ProjectDependencyRequestView> {
        if (records.isEmpty()) return emptyList()
        val projIds = records.map { it.dependsOnProjectId }.distinct()
        val projMap = projects.findByIds(projIds)
        val userIds = (records.mapNotNull { it.requestedByUserId } + records.mapNotNull { it.reviewedByUserId }).distinct()
        val userMap = users.findByIds(userIds)
        return records.map { r ->
            val up = projMap[r.dependsOnProjectId]
            val reqUser = r.requestedByUserId?.let { userMap[it] }
            val revUser = r.reviewedByUserId?.let { userMap[it] }
            ProjectDependencyRequestView(
                id = r.id,
                projectId = r.projectId,
                dependsOnProjectId = r.dependsOnProjectId,
                dependsOnTitle = up?.title ?: r.dependsOnProjectId.value,
                dependsOnModuleRoot = up?.moduleRoot ?: LeanImportsGenerator.defaultModuleRootFromSlug(r.dependsOnProjectId.value),
                action = r.action,
                requestedLeanRevisionSeq = r.requestedLeanRevisionSeq,
                appliedLeanRevisionSeq = r.appliedLeanRevisionSeq,
                status = r.status,
                reason = r.reason,
                requestedByUserId = r.requestedByUserId,
                requestedByUsername = reqUser?.username,
                requestedByDisplayName = reqUser?.displayName,
                sessionId = r.sessionId,
                cardCode = r.cardCode,
                reviewedByUserId = r.reviewedByUserId,
                reviewedByUsername = revUser?.username,
                reviewNote = r.reviewNote,
                createdAt = r.createdAt.toString(),
                reviewedAt = r.reviewedAt?.toString(),
            )
        }
    }

    suspend fun listProjectDependencies(projectId: ProjectId): ProjectDependenciesResponse {
        val project = projects.findById(projectId)
            ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在: ${projectId.value}"))
        val directRows = projectDependencies.listByProject(projectId)
        val dependentRows = projectDependencies.listByUpstream(projectId)
        val requestRows = projectDependencyRequests.listByProject(projectId)
        val closure = runCatching { resolveTransitiveSnapshots(projectId) }
            .getOrDefault(ResolvedDependencyClosure(emptyList(), ""))

        val relatedProjectIds = (
            directRows.map { it.dependsOnProjectId } +
                closure.ordered.map { it.snapshot.projectId } +
                dependentRows.map { it.projectId }
            ).distinct()
        val projMap = projects.findByIds(relatedProjectIds)
        val directRowByUpstream = directRows.associateBy { it.dependsOnProjectId }

        val directViews = directRows.map { row ->
            val up = projMap[row.dependsOnProjectId]
            val latest = up?.headLeanRevisionSeq ?: row.pinnedLeanRevisionSeq
            ProjectDependencyView(
                dependsOnProjectId = row.dependsOnProjectId,
                dependsOnTitle = up?.title ?: row.dependsOnProjectId.value,
                dependsOnModuleRoot = up?.moduleRoot ?: LeanImportsGenerator.defaultModuleRootFromSlug(row.dependsOnProjectId.value),
                dependsOnStatus = up?.status ?: ProjectStatus.ARCHIVED,
                pinnedLeanRevisionSeq = row.pinnedLeanRevisionSeq,
                latestLeanRevisionSeq = latest,
                updateAvailable = latest > row.pinnedLeanRevisionSeq && up?.status != ProjectStatus.ARCHIVED,
                direct = true,
                viaProjectIds = emptyList(),
                createdAt = row.createdAt.toString(),
                updatedAt = row.updatedAt.toString(),
            )
        }

        val transitiveViews = closure.ordered
            .filter { !it.direct }
            .map { item ->
                val snap = item.snapshot
                val up = projMap[snap.projectId]
                val latest = up?.headLeanRevisionSeq ?: snap.leanRevisionSeq
                ProjectDependencyView(
                    dependsOnProjectId = snap.projectId,
                    dependsOnTitle = up?.title ?: snap.projectId.value,
                    dependsOnModuleRoot = snap.moduleRoot,
                    dependsOnStatus = up?.status ?: ProjectStatus.ARCHIVED,
                    pinnedLeanRevisionSeq = snap.leanRevisionSeq,
                    latestLeanRevisionSeq = latest,
                    updateAvailable = latest > snap.leanRevisionSeq && up?.status != ProjectStatus.ARCHIVED,
                    direct = false,
                    viaProjectIds = item.viaProjectIds,
                    createdAt = directRowByUpstream[snap.projectId]?.createdAt?.toString(),
                    updatedAt = directRowByUpstream[snap.projectId]?.updatedAt?.toString(),
                )
            }

        val dependents = dependentRows.mapNotNull { row ->
            val down = projMap[row.projectId] ?: return@mapNotNull null
            ProjectDependentBrief(
                projectId = down.id,
                title = down.title,
                moduleRoot = down.moduleRoot,
                status = down.status,
                pinnedLeanRevisionSeq = row.pinnedLeanRevisionSeq,
            )
        }

        return ProjectDependenciesResponse(
            projectId = project.id,
            moduleRoot = project.moduleRoot,
            runtimeEnvHash = project.runtimeEnvHash,
            headLeanRevisionSeq = project.headLeanRevisionSeq,
            dependencies = directViews,
            transitiveDependencies = transitiveViews,
            dependents = dependents,
            requests = buildRequestViews(requestRows),
        )
    }

    /**
     * Builds the read-only virtual `.deps/<upstream-slug>/...` tree from frozen transitive snapshots.
     * NEVER write these paths into `session_files` or `jobs.manifest_json`!
     */
    suspend fun buildVirtualDepFiles(projectId: ProjectId): Map<String, FileEntry> {
        val closure = runCatching { resolveTransitiveSnapshots(projectId) }.getOrNull() ?: return emptyMap()
        if (closure.ordered.isEmpty()) return emptyMap()
        val out = sortedMapOf<String, FileEntry>()
        for (item in closure.ordered) {
            val snap = item.snapshot
            val slug = snap.projectId.value
            val modRoot = snap.moduleRoot
            val umbrella = LeanImportsGenerator.umbrellaPath(modRoot)
            val specsPfx = LeanImportsGenerator.specsPrefix(modRoot)
            val implPfx = LeanImportsGenerator.implPrefix(modRoot)
            snap.overviewEntry?.let { ov ->
                out[".deps/$slug/OVERVIEW.md"] = ov
            }
            for ((path, entry) in snap.exportedManifest) {
                if (path == umbrella || path.startsWith(specsPfx) || path.startsWith(implPfx)) {
                    out[".deps/$slug/$path"] = entry
                }
            }
        }
        return out
    }

    suspend fun resolveVirtualDepFile(projectId: ProjectId, normPath: String): FileEntry? {
        if (!normPath.startsWith(".deps/")) return null
        return buildVirtualDepFiles(projectId)[normPath]
    }

    suspend fun searchDeclarations(
        projectId: ProjectId,
        rawQuery: String,
        limit: Int = 60,
    ): ProjectDeclarationSearchResponse {
        val project = projects.findById(projectId)
            ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在: ${projectId.value}"))
        val q = rawQuery.trim()
        if (q.isEmpty()) return ProjectDeclarationSearchResponse(query = "", hits = emptyList())
        val qLower = q.lowercase()
        val maxHits = limit.coerceIn(1, 200)

        data class ScoredHit(val score: Int, val hit: DeclarationSearchHit)
        val scored = mutableListOf<ScoredHit>()

        fun scanEntries(
            targetProjectId: ProjectId,
            moduleRoot: String,
            entries: Map<String, FileEntry>,
            pathPrefix: String,
            isDependency: Boolean,
        ) {
            val umbrella = LeanImportsGenerator.umbrellaPath(moduleRoot)
            for ((relPath, entry) in entries) {
                if (!relPath.endsWith(".lean")) continue
                if (relPath == "test/Test/AxiomAudit.lean" || relPath == umbrella) continue
                if (isDependency && relPath.startsWith("src/Targets/")) continue
                val parsed = indexer.indexLeanCached(relPath, entry.sha256) {
                    sourceStore.readObjectBytes(entry.sha256).toString(Charsets.UTF_8)
                }
                for (decl in parsed.declarations) {
                    val shortLow = decl.shortName.lowercase()
                    val fullLow = decl.name.lowercase()
                    val sigLow = decl.signature.lowercase()
                    val modLow = parsed.id.lowercase()
                    val score = when {
                        shortLow == qLower || fullLow == qLower -> 0
                        shortLow.startsWith(qLower) || fullLow.endsWith(".$qLower") -> 1
                        fullLow.contains(qLower) -> 2
                        modLow.contains(qLower) -> 3
                        sigLow.contains(qLower) -> 4
                        else -> continue
                    }
                    scored.add(
                        ScoredHit(
                            score = score * 2 + if (isDependency) 1 else 0,
                            hit = DeclarationSearchHit(
                                projectId = targetProjectId,
                                moduleRoot = moduleRoot,
                                moduleId = parsed.id,
                                path = if (pathPrefix.isEmpty()) relPath else "$pathPrefix/$relPath",
                                declarationName = decl.name,
                                shortName = decl.shortName,
                                kind = decl.kind,
                                signature = decl.signature.take(320),
                                line = decl.line,
                                isDependency = isDependency,
                            ),
                        )
                    )
                }
            }
        }

        val mainline = sourceStore.currentManifestOrNull(project.id).orEmpty()
        scanEntries(project.id, project.moduleRoot, mainline, pathPrefix = "", isDependency = false)

        val closure = runCatching { resolveTransitiveSnapshots(project.id) }.getOrNull()
        if (closure != null) {
            for (item in closure.ordered) {
                val snap = item.snapshot
                scanEntries(
                    targetProjectId = snap.projectId,
                    moduleRoot = snap.moduleRoot,
                    entries = snap.exportedManifest,
                    pathPrefix = ".deps/${snap.projectId.value}",
                    isDependency = true,
                )
            }
        }

        val hits = scored
            .sortedWith(compareBy<ScoredHit>({ it.score }, { it.hit.declarationName }, { it.hit.path }))
            .take(maxHits)
            .map { it.hit }
        return ProjectDeclarationSearchResponse(query = q, hits = hits)
    }

    suspend fun listDirectDependencyBriefs(projectId: ProjectId): List<ProjectDependencyBrief> {
        val rows = projectDependencies.listByProject(projectId)
        if (rows.isEmpty()) return emptyList()
        val projMap = projects.findByIds(rows.map { it.dependsOnProjectId })
        return rows.map { r ->
            ProjectDependencyBrief(
                dependsOnProjectId = r.dependsOnProjectId,
                dependsOnModuleRoot = projMap[r.dependsOnProjectId]?.moduleRoot
                    ?: LeanImportsGenerator.defaultModuleRootFromSlug(r.dependsOnProjectId.value),
                pinnedLeanRevisionSeq = r.pinnedLeanRevisionSeq,
            )
        }
    }
}
