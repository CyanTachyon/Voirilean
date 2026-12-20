package dev.voirilyn.voirilean.jobs

import dev.voirilyn.voirilean.config.fileConfig
import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.source.LeanImportsGenerator
import dev.voirilyn.voirilean.source.SourceChecks
import dev.voirilyn.voirilean.utils.FileUtils

object CardGraphValidator {
    data class ValidatedSplit(
        val children: List<SplitChildSpec>,
        val rewireParentDependsOn: List<String>,
        val normalizedSpecFiles: Map<String, String>,
        val normalizedStubFiles: Map<String, String>,
    )

    enum class ClaimBlockKind { UNAVAILABLE, CONFLICT }

    data class ClaimCheckResult(
        val claimable: Boolean,
        val reason: String? = null,
        val blockKind: ClaimBlockKind? = null,
    )

    private val ownedModuleCodeRegex = Regex("""^src/[^/]+/(?:Impl|Specs)(?:/.*)?$""")

    @JvmStatic
    fun ownedCodePaths(ownedPaths: List<String>): List<String> =
        ownedPaths.filter { ownedModuleCodeRegex.matches(it) || it.startsWith("src/Targets/") }

    @JvmStatic
    fun ownedTargetCodes(ownedPaths: List<String>): List<String> =
        ownedPaths.mapNotNull { path ->
            if (!path.startsWith("src/Targets/") || !path.endsWith(".lean")) return@mapNotNull null
            val inner = path.removePrefix("src/Targets/").removeSuffix(".lean")
            if (inner.isEmpty() || '/' in inner) null else inner
        }.distinct()

    fun validateSpecAndStubFiles(
        moduleRoot: String,
        existingMainlinePaths: Set<String>,
        specFiles: Map<String, String>,
        stubFiles: Map<String, String>,
    ): Pair<Map<String, String>, Map<String, String>> {
        val specsPfx = LeanImportsGenerator.specsPrefix(moduleRoot)
        val implPfx = LeanImportsGenerator.implPrefix(moduleRoot)
        val normSpecs = linkedMapOf<String, String>()
        for ((rawPath, content) in specFiles) {
            val norm = FileUtils.normalizeRelativePath(rawPath)
            require(norm.startsWith(specsPfx) && norm.endsWith(".lean") && LeanImportsGenerator.isSafeLeanModulePath(norm)) {
                "Spec 文件必须位于 ${specsPfx}*.lean 且不含非法字符: $norm"
            }
            require(norm !in existingMainlinePaths) {
                "Spec 文件已存在于主线且不可覆盖: $norm"
            }
            val scan = SourceChecks.scanTexts(mapOf(norm to content), jobConfig.forbiddenTokens)
            if (!scan.passed) {
                val v = scan.violations.first()
                throw IllegalArgumentException("Spec '$norm' 禁止包含 '${v.token}' (line ${v.line})")
            }
            normSpecs[norm] = content
        }
        val normStubs = linkedMapOf<String, String>()
        for ((rawPath, content) in stubFiles) {
            val norm = FileUtils.normalizeRelativePath(rawPath)
            require(norm.startsWith(implPfx) && norm.endsWith(".lean") && LeanImportsGenerator.isSafeLeanModulePath(norm)) {
                "Stub 文件必须位于 ${implPfx}*.lean 且不含非法字符: $norm"
            }
            val reverseScan = SourceChecks.scanTexts(mapOf(norm to content), emptyList())
            if (!reverseScan.passed) {
                val v = reverseScan.violations.first()
                throw IllegalArgumentException("Stub '$norm' 禁止包含 '${v.token}' (line ${v.line})")
            }
            normStubs[norm] = content
        }
        return normSpecs to normStubs
    }

    fun findCycleNode(edges: Map<String, Set<String>>): String? {
        val visiting = hashSetOf<String>()
        val visited = hashSetOf<String>()
        fun dfs(node: String): String? {
            if (node in visited) return null
            if (!visiting.add(node)) return node
            for (dep in edges[node].orEmpty()) {
                if (dep in edges) {
                    dfs(dep)?.let { return it }
                }
            }
            visiting.remove(node)
            visited.add(node)
            return null
        }
        for (n in edges.keys) {
            dfs(n)?.let { return it }
        }
        return null
    }

    fun findSpecPathConflict(
        specPaths: List<String>,
        existingMainlinePaths: Set<String>,
        existingSpecOwnedPaths: List<String>,
    ): String? {
        for (p in specPaths) {
            if (p in existingMainlinePaths) {
                return "Spec 文件 '$p' 已存在于主线，不能重复声明或覆盖"
            }
            if (pathsOverlap(listOf(p), existingSpecOwnedPaths)) {
                return "Spec 路径 '$p' 与已有卡片的 spec ownedPaths 重叠"
            }
        }
        return null
    }

    fun checkClaimable(
        project: ProjectRecord,
        card: CardRecord,
        allByCode: Map<String, CardRecord>,
        allById: Map<CardId, CardRecord>,
        activeSessions: List<SessionRecord>,
        activeUsers: Map<UserId, UserRecord> = emptyMap(),
    ): ClaimCheckResult {
        if (project.status == ProjectStatus.ARCHIVED) {
            return ClaimCheckResult(false, "项目已归档，禁止领取任务", ClaimBlockKind.UNAVAILABLE)
        }
        if (project.status == ProjectStatus.COMPLETED) {
            return ClaimCheckResult(false, "项目已完成，禁止领取任务", ClaimBlockKind.UNAVAILABLE)
        }
        if (card.status.isTerminalComplete()) {
            return ClaimCheckResult(false, "任务已完成 (${card.status})", ClaimBlockKind.UNAVAILABLE)
        }
        if (card.status.isVoided()) {
            return ClaimCheckResult(false, "任务已终结 (${card.status})", ClaimBlockKind.UNAVAILABLE)
        }
        if (card.status == CardStatus.PENDING_APPROVAL) {
            return ClaimCheckResult(false, "TERMINAL 卡片等待审批 (PENDING_APPROVAL)", ClaimBlockKind.UNAVAILABLE)
        }
        if (card.status == CardStatus.NEEDS_HUMAN_REVIEW) {
            return ClaimCheckResult(false, "卡片等待人工介入 (NEEDS_HUMAN_REVIEW)", ClaimBlockKind.UNAVAILABLE)
        }
        val act = activeSessions.firstOrNull { it.cardId == card.id }
        if (act != null || card.status == CardStatus.ACTIVE) {
            val ownerDesc = act?.let { activeUsers[it.userId]?.username ?: it.userId.toString() }
            val msg = if (ownerDesc != null) "已被用户 $ownerDesc 领取" else "任务已被其他会话领取"
            return ClaimCheckResult(false, msg, ClaimBlockKind.UNAVAILABLE)
        }
        val missingDeps = card.dependsOn.filter { code ->
            allByCode[code]?.status?.isDependencySatisfied() != true
        }
        if (missingDeps.isNotEmpty()) {
            return ClaimCheckResult(false, "前置依赖未完成: ${missingDeps.joinToString(", ")}", ClaimBlockKind.CONFLICT)
        }
        val myCodePaths = ownedCodePaths(card.ownedPaths)
        val pathConflict = activeSessions.firstOrNull { s ->
            s.cardId != card.id && allById[s.cardId]?.let { other ->
                pathsOverlap(myCodePaths, ownedCodePaths(other.ownedPaths))
            } == true
        }
        if (pathConflict != null) {
            val otherCode = allById[pathConflict.cardId]?.code ?: pathConflict.cardId.cardCode()
            return ClaimCheckResult(false, "路径与活跃任务 $otherCode 重叠", ClaimBlockKind.CONFLICT)
        }
        if (card.kind == CardKind.MAINTENANCE) {
            for (tc in ownedTargetCodes(card.ownedPaths)) {
                val targetCard = allByCode[tc] ?: continue
                val targetActive = targetCard.status == CardStatus.ACTIVE || activeSessions.any { it.cardId == targetCard.id }
                if (targetActive) {
                    return ClaimCheckResult(false, "目标卡片 $tc 正在活跃会话中，无法并发领取维护卡", ClaimBlockKind.CONFLICT)
                }
            }
        }
        val activeRepair = activeSessions.firstNotNullOfOrNull { s ->
            val other = allById[s.cardId]
            if (other != null && other.id != card.id && other.kind == CardKind.MAINTENANCE && card.code in ownedTargetCodes(other.ownedPaths)) {
                other
            } else null
        }
        if (activeRepair != null) {
            return ClaimCheckResult(false, "目标文件 src/Targets/${card.code}.lean 正在被维护卡 ${activeRepair.code} 修复中", ClaimBlockKind.CONFLICT)
        }
        if (card.status != CardStatus.READY) {
            return ClaimCheckResult(false, "任务状态为 ${card.status}", ClaimBlockKind.UNAVAILABLE)
        }
        return ClaimCheckResult(true)
    }

    fun validateOwnedPaths(
        paths: List<String>,
        cardCode: String,
        kind: CardKind,
        moduleRoot: String,
    ): List<String> {
        val specsPfx = LeanImportsGenerator.specsPrefix(moduleRoot)
        val implPfx = LeanImportsGenerator.implPrefix(moduleRoot)
        val umbrella = LeanImportsGenerator.umbrellaPath(moduleRoot)
        if (kind == CardKind.MAINTENANCE) {
            require(paths.isNotEmpty()) { "$cardCode (MAINTENANCE) must declare at least one owned path" }
            val normalized = mutableListOf<String>()
            for (raw in paths) {
                val norm = FileUtils.normalizeRelativePath(raw)
                require(norm !in fileConfig.protectedPaths && norm != umbrella) {
                    "$cardCode ownedPath cannot be a protected path: $norm"
                }
                require(!norm.startsWith(".")) { "$cardCode ownedPath cannot be a hidden path: $norm" }
                require(!norm.startsWith("docs/")) { "$cardCode ownedPath cannot be under docs/: $norm" }
                require(!norm.startsWith(fileConfig.scratchPrefix)) { "$cardCode ownedPath cannot be under scratch/: $norm" }
                when {
                    norm == "OVERVIEW.md" || norm == "notes/$cardCode.tex" -> {
                        normalized.add(norm)
                    }
                    norm.startsWith(implPfx) && norm != implPfx -> {
                        require(LeanImportsGenerator.isSafeLeanModulePath(norm)) {
                            "$cardCode ownedPath '$norm' contains illegal characters for Lean module path"
                        }
                        normalized.add(norm)
                    }
                    norm.startsWith(specsPfx) && norm != specsPfx -> {
                        require(LeanImportsGenerator.isSafeLeanModulePath(norm)) {
                            "$cardCode ownedPath '$norm' contains illegal characters for Lean module path"
                        }
                        normalized.add(norm)
                    }
                    norm.startsWith("src/Targets/") -> {
                        require(norm.endsWith(".lean")) {
                            "$cardCode (MAINTENANCE) src/Targets/ path must specify an exact .lean file: $norm"
                        }
                        val targetCardCode = norm.removePrefix("src/Targets/").removeSuffix(".lean")
                        require('/' !in targetCardCode && CARD_CODE_REGEX.matches(targetCardCode)) {
                            "$cardCode (MAINTENANCE) invalid target card file path: $norm"
                        }
                        require(targetCardCode != cardCode) {
                            "$cardCode (MAINTENANCE) cannot edit its own verification target: $norm"
                        }
                        require(LeanImportsGenerator.isSafeLeanModulePath(norm)) {
                            "$cardCode ownedPath '$norm' contains illegal characters for Lean module path"
                        }
                        normalized.add(norm)
                    }
                    else -> throw IllegalArgumentException(
                        "$cardCode (MAINTENANCE) ownedPath '$norm' must be src/Targets/<Code>.lean, ${specsPfx}..., ${implPfx}..., OVERVIEW.md, or notes/$cardCode.tex"
                    )
                }
            }
            val notePath = "notes/$cardCode.tex"
            require(normalized.any { it != notePath }) {
                "$cardCode (MAINTENANCE) must declare at least one non-note target/code/overview path"
            }
            if (notePath !in normalized) normalized.add(notePath)
            return normalized.distinct()
        }
        if (kind == CardKind.SPEC) {
            require(paths.isNotEmpty()) { "$cardCode must declare at least one owned path under ${specsPfx}*.lean" }
            val normalized = mutableListOf<String>()
            for (raw in paths) {
                val norm = FileUtils.normalizeRelativePath(raw)
                require(norm !in fileConfig.protectedPaths && norm != umbrella) {
                    "$cardCode ownedPath cannot be a protected path: $norm"
                }
                if (norm == "notes/$cardCode.tex") {
                    normalized.add(norm)
                    continue
                }
                val isSpec = norm.startsWith(specsPfx) && norm != specsPfx && norm.endsWith(".lean")
                val isImpl = norm.startsWith(implPfx) && norm != implPfx
                require(isSpec || isImpl) {
                    "$cardCode (SPEC) ownedPath '$norm' must be under ${specsPfx}*.lean or $implPfx"
                }
                require(LeanImportsGenerator.isSafeLeanModulePath(norm)) {
                    "$cardCode ownedPath '$norm' contains illegal characters for Lean module path"
                }
                normalized.add(norm)
            }
            require(normalized.any { it.startsWith(specsPfx) }) {
                "$cardCode (SPEC) must declare at least one owned path under ${specsPfx}*.lean"
            }
            val notePath = "notes/$cardCode.tex"
            if (notePath !in normalized) normalized.add(notePath)
            return normalized.distinct()
        }
        return validateOwnedImplPaths(paths, cardCode, moduleRoot)
    }

    fun validateOwnedImplPaths(paths: List<String>, cardCode: String, moduleRoot: String): List<String> {
        val implPfx = LeanImportsGenerator.implPrefix(moduleRoot)
        val umbrella = LeanImportsGenerator.umbrellaPath(moduleRoot)
        require(paths.isNotEmpty()) { "$cardCode must declare at least one owned path under $implPfx" }
        val normalized = mutableListOf<String>()
        for (raw in paths) {
            val norm = FileUtils.normalizeRelativePath(raw)
            require(norm !in fileConfig.protectedPaths && norm != umbrella) {
                "$cardCode ownedPath cannot be a protected path: $norm"
            }
            if (norm == "notes/$cardCode.tex") {
                normalized.add(norm)
                continue
            }
            require(norm.startsWith(implPfx) && norm != implPfx) {
                "$cardCode ownedPath '$norm' must be under $implPfx (not Targets/Specs/docs)"
            }
            require(LeanImportsGenerator.isSafeLeanModulePath(norm)) {
                "$cardCode ownedPath '$norm' contains illegal characters for Lean module path"
            }
            normalized.add(norm)
        }
        require(normalized.any { it.startsWith(implPfx) }) {
            "$cardCode must declare at least one owned path under $implPfx"
        }
        val notePath = "notes/$cardCode.tex"
        if (notePath !in normalized) normalized.add(notePath)
        return normalized.distinct()
    }

    fun pathsOverlap(a: List<String>, b: List<String>): Boolean {
        for (pa in a) {
            for (pb in b) {
                val na = pa.trimEnd('/')
                val nb = pb.trimEnd('/')
                if (na == nb || nb.startsWith("$na/") || na.startsWith("$nb/")) {
                    return true
                }
            }
        }
        return false
    }

    fun validateSplitForTest(
        projectSlug: String,
        parentCode: String,
        maxChildren: Int,
        maxDepth: Int,
        req: SplitCardRequest,
    ): ValidatedSplit = validateSplitForTestWithKind(
        projectSlug = projectSlug,
        parentCode = parentCode,
        parentKind = CardKind.TERMINAL,
        maxChildren = maxChildren,
        maxDepth = maxDepth,
        existingMainlinePaths = setOf("OVERVIEW.md"),
        req = req,
    )

    fun validateSplitForTestWithKind(
        projectSlug: String,
        parentCode: String,
        parentKind: CardKind,
        maxChildren: Int,
        maxDepth: Int,
        existingMainlinePaths: Set<String>,
        req: SplitCardRequest,
    ): ValidatedSplit {
        val now = kotlinx.datetime.Clock.System.now()
        val cfg = ProjectPolicyConfig(maxChildrenPerSplit = maxChildren, maxSplitDepth = maxDepth)
        val pid = ProjectId(projectSlug)
        val modRoot = LeanImportsGenerator.defaultModuleRootFromSlug(projectSlug)
        val project = ProjectRecord(
            id = pid, moduleRoot = modRoot, title = projectSlug, goal = "Goal",
            status = ProjectStatus.ACTIVE,
            leanToolchain = "leanprover/lean4:v4.16.0", runtimeEnvHash = "0".repeat(64),
            config = cfg,
            headRevisionSeq = 1L,
            headLeanRevisionSeq = 1L, stateVersion = 1L,
        )
        val parent = CardRecord(
            id = CardId.of(pid, parentCode), projectId = pid, code = parentCode,
            title = "Parent", kind = parentKind,
            status = CardStatus.READY, priority = 100, description = "",
            dependsOn = emptyList(),
            ownedPaths = if (parentKind == CardKind.SPEC) listOf("src/$modRoot/Specs/Parent.lean", "notes/$parentCode.tex") else listOf("src/$modRoot/Impl/Main.lean", "notes/$parentCode.tex"),
            targetCode = if (parentKind == CardKind.GENESIS) null else "example : True := trivial",
            splitDepth = 0, createdBySplitId = null,
            reviewSummary = null, completedAt = null,
            updatedAt = now,
        )
        return validateSplit(project, parent, listOf(parent), existingMainlinePaths, req)
    }

    fun validateReSplitRetainsHistoryForTest(req: SplitCardRequest): ValidatedSplit {
        val now = kotlinx.datetime.Clock.System.now()
        val pid = ProjectId("demo")
        val modRoot = "Demo"
        val project = ProjectRecord(
            id = pid, moduleRoot = modRoot, title = "Demo", goal = "Goal", status = ProjectStatus.ACTIVE,
            leanToolchain = "leanprover/lean4:v4.16.0", runtimeEnvHash = "0".repeat(64),
            config = ProjectPolicyConfig(),
            headRevisionSeq = 1L, headLeanRevisionSeq = 1L, stateVersion = 1L,
        )
        val a1 = CardRecord(
            id = CardId.of(pid, "A1"), projectId = pid, code = "A1", title = "Completed Child",
            kind = CardKind.PROOF, status = CardStatus.COMPLETED, priority = 10, description = "",
            dependsOn = emptyList(), ownedPaths = listOf("src/$modRoot/Impl/A1.lean", "notes/A1.tex"),
            targetCode = "example : True := trivial", splitDepth = 1, createdBySplitId = null,
            reviewSummary = null, completedAt = now, updatedAt = now,
        )
        val a2 = CardRecord(
            id = CardId.of(pid, "A2"), projectId = pid, code = "A2", title = "Errored Child",
            kind = CardKind.PROOF, status = CardStatus.ERROR, priority = 10, description = "",
            dependsOn = emptyList(), ownedPaths = listOf("src/$modRoot/Impl/A2.lean", "notes/A2.tex"),
            targetCode = "example : True := trivial", splitDepth = 1, createdBySplitId = null,
            reviewSummary = null, completedAt = null, updatedAt = now,
        )
        val otherErr = CardRecord(
            id = CardId.of(pid, "OTHER_ERR"), projectId = pid, code = "OTHER_ERR", title = "Unrelated Errored Card",
            kind = CardKind.PROOF, status = CardStatus.ERROR, priority = 10, description = "",
            dependsOn = emptyList(), ownedPaths = listOf("src/$modRoot/Impl/OtherErr.lean", "notes/OTHER_ERR.tex"),
            targetCode = "example : True := trivial", splitDepth = 0, createdBySplitId = null,
            reviewSummary = null, completedAt = null, updatedAt = now,
        )
        val parent = CardRecord(
            id = CardId.of(pid, "A"), projectId = pid, code = "A", title = "Parent A",
            kind = CardKind.PROOF, status = CardStatus.READY, priority = 100, description = "",
            dependsOn = listOf("A1", "A2"), ownedPaths = listOf("src/$modRoot/Impl/A.lean", "notes/A.tex"),
            targetCode = "example : True := trivial", splitDepth = 0, createdBySplitId = null,
            reviewSummary = null, completedAt = null, updatedAt = now,
        )
        return validateSplit(project, parent, listOf(parent, a1, a2, otherErr), setOf("OVERVIEW.md"), req)
    }

    fun checkMaintenanceTargetLockForTest(activeCode: String, candidateCode: String): ClaimCheckResult {
        val now = kotlinx.datetime.Clock.System.now()
        val pid = ProjectId("demo")
        val modRoot = "Demo"
        val proj = ProjectRecord(
            id = pid, moduleRoot = modRoot, title = "Demo", goal = "Goal", status = ProjectStatus.ACTIVE,
            leanToolchain = "leanprover/lean4:v4.16.0", runtimeEnvHash = "0".repeat(64),
            config = ProjectPolicyConfig(),
            headRevisionSeq = 1L, headLeanRevisionSeq = 1L, stateVersion = 1L,
        )
        val c03 = CardRecord(
            id = CardId.of(pid, "C03"), projectId = pid, code = "C03", title = "Target Card",
            kind = CardKind.PROOF, status = CardStatus.READY, priority = 10, description = "",
            dependsOn = emptyList(),
            ownedPaths = listOf("src/$modRoot/Impl/C03.lean", "notes/C03.tex"),
            targetCode = "example : True := trivial",
            splitDepth = 0, createdBySplitId = null, reviewSummary = null, completedAt = null,
            updatedAt = now, hasTargetCode = true,
        )
        val fixC03 = CardRecord(
            id = CardId.of(pid, "FIX_C03"), projectId = pid, code = "FIX_C03", title = "Fix C03",
            kind = CardKind.MAINTENANCE, status = CardStatus.READY, priority = 200, description = "",
            dependsOn = emptyList(),
            ownedPaths = listOf("src/Targets/C03.lean", "notes/FIX_C03.tex"),
            targetCode = null,
            splitDepth = 0, createdBySplitId = null, reviewSummary = null, completedAt = null,
            updatedAt = now, hasTargetCode = false,
        )
        val byCode = mapOf("C03" to c03, "FIX_C03" to fixC03)
        val byId = mapOf(c03.id to c03, fixC03.id to fixC03)
        val activeCard = byCode.getValue(activeCode)
        val candidateCard = byCode.getValue(candidateCode)
        val activeSess = SessionRecord(
            id = SessionId("sess-test-1"), projectId = pid, cardId = activeCard.id, userId = UserId(1),
            state = SessionState.ACTIVE, expiresAt = now, failureReason = null,
            createdAt = now,
        )
        return checkClaimable(proj, candidateCard, byCode, byId, listOf(activeSess), emptyMap())
    }

    fun validateSplit(
        project: ProjectRecord,
        parentCard: CardRecord,
        allProjectCards: List<CardRecord>,
        existingMainlinePaths: Set<String>,
        req: SplitCardRequest,
    ): ValidatedSplit {
        require(!parentCard.status.isTerminalComplete() && !parentCard.status.isVoided()) {
            "Parent card ${parentCard.code} in status ${parentCard.status} cannot be split"
        }
        require(parentCard.kind != CardKind.MAINTENANCE) {
            "MAINTENANCE card ${parentCard.code} cannot be split"
        }
        val cfg = project.config
        require(req.children.isNotEmpty()) { "split must create at least 1 child card" }
        require(req.children.size <= cfg.maxChildrenPerSplit) {
            "split child count (${req.children.size}) exceeds project maxChildrenPerSplit (${cfg.maxChildrenPerSplit})"
        }
        val nextDepth = parentCard.splitDepth + 1
        require(nextDepth <= cfg.maxSplitDepth) {
            "split depth ($nextDepth) exceeds project maxSplitDepth (${cfg.maxSplitDepth})"
        }

        val activeExistingByCode = allProjectCards
            .filter { !it.status.isVoided() }
            .associateBy { it.code }
        val allExistingCodes = allProjectCards.map { it.code }.toSet()

        val seenNewCodes = linkedSetOf<String>()
        val normalizedChildren = mutableListOf<SplitChildSpec>()
        for (child in req.children) {
            val code = child.code.trim()
            require(CARD_CODE_REGEX.matches(code)) { "Invalid child card code: '$code'" }
            require(code != "GENESIS" && code != "TERMINAL") { "Reserved card code: '$code'" }
            require(seenNewCodes.add(code)) { "Duplicate child card code in split: '$code'" }
            require(code !in allExistingCodes) { "Child card code '$code' already exists in project '${project.id}'" }
            require(child.title.isNotBlank()) { "Child card $code title must not be blank" }
            require(child.kind != CardKind.GENESIS && child.kind != CardKind.TERMINAL && child.kind != CardKind.MAINTENANCE) {
                "Child card $code cannot have kind ${child.kind}"
            }
            if (parentCard.kind == CardKind.GENESIS) {
                require(child.kind == CardKind.SPEC) {
                    "GENESIS split child '$code' must have kind SPEC"
                }
            } else if (parentCard.kind != CardKind.SPEC) {
                require(child.kind != CardKind.SPEC) {
                    "Only GENESIS or SPEC cards may split into SPEC child cards (child '$code')"
                }
            }
            require(child.targetCode.isNotBlank()) { "Child card $code must specify non-blank Lean targetCode" }
            val targetCheck = SourceChecks.scanTexts(
                mapOf("src/Targets/$code.lean" to child.targetCode),
                jobConfig.forbiddenTokens,
            )
            require(targetCheck.passed) {
                val first = targetCheck.violations.first()
                "Child targetCode for $code contains forbidden token '${first.token}' at line ${first.line}"
            }
            val cleanOwned = validateOwnedPaths(child.ownedPaths, code, child.kind, project.moduleRoot)
            normalizedChildren.add(
                child.copy(
                    code = code,
                    ownedPaths = cleanOwned,
                    dependsOn = child.dependsOn.map { CardId(it.trim()).cardCode() }.distinct(),
                )
            )
        }

        val newCodeSet = seenNewCodes.toSet()
        val existingParentDeps = parentCard.dependsOn
            .filter { it.isNotEmpty() && it != parentCard.code }
            .distinct()
        val existingParentDepSet = existingParentDeps.toSet()
        val rewireDeps = req.rewireParentDependsOn.map { CardId(it.trim()).cardCode() }.distinct()
        require(rewireDeps.isNotEmpty()) { "rewireParentDependsOn must not be empty" }
        for (dep in rewireDeps) {
            require(dep != parentCard.code) { "rewireParentDependsOn cannot self-reference parent ${parentCard.code}" }
            require(dep in newCodeSet || dep in activeExistingByCode || dep in existingParentDepSet) {
                "Unknown dependency '$dep' in rewireParentDependsOn"
            }
        }
        require(rewireDeps.any { it in newCodeSet }) {
            "rewireParentDependsOn must include at least one newly created child card"
        }
        // Always retain parentCard's existing dependencies (including previously COMPLETED or ERROR/CANCELED
        // split children) so re-splitting never disconnects historical dependencies into orphan nodes.
        val mergedParentDeps = (existingParentDeps + rewireDeps).distinct()

        for (child in normalizedChildren) {
            for (dep in child.dependsOn) {
                require(dep != parentCard.code) {
                    "Child ${child.code} cannot depend on parent ${parentCard.code}"
                }
                require(dep != child.code) { "Self-dependency on child ${child.code}" }
                require(dep in newCodeSet || dep in activeExistingByCode) {
                    "Child ${child.code} depends on unknown/voided card '$dep'"
                }
            }
        }

        // Cycle detection on full graph after rewiring
        val edges = linkedMapOf<String, Set<String>>()
        for (c in activeExistingByCode.values) {
            if (c.code == parentCard.code) {
                edges[c.code] = mergedParentDeps.toSet()
            } else {
                edges[c.code] = c.dependsOn.toSet()
            }
        }
        for (child in normalizedChildren) {
            edges[child.code] = child.dependsOn.toSet()
        }

        findCycleNode(edges)?.let { cycleNode ->
            throw IllegalArgumentException("Cycle detected in dependency graph involving card '$cycleNode'")
        }

        // Single-sink verification: every new child C must have a directed path within (C -> dependents -> parentCard)
        val newByCode = normalizedChildren.associateBy { it.code }
        val canReachParent = hashSetOf<String>()
        val queue = ArrayDeque<String>()
        for (dep in rewireDeps) {
            if (dep in newCodeSet && canReachParent.add(dep)) {
                queue.addLast(dep)
            }
        }
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            val curSpec = newByCode[cur] ?: continue
            for (d in curSpec.dependsOn) {
                if (d in newCodeSet && canReachParent.add(d)) {
                    queue.addLast(d)
                }
            }
        }
        val unreachableChildren = newCodeSet - canReachParent
        require(unreachableChildren.isEmpty()) {
            "Split DAG must have parent '${parentCard.code}' as its unique sink; unreachable/dangling children: ${unreachableChildren.sorted().joinToString(", ")}"
        }

        // Compute transitive dependencies (ancestors) for path disjointness among concurrent unfinished cards
        val ancestorMemo = hashMapOf<String, Set<String>>()
        fun ancestorsOf(code: String): Set<String> {
            ancestorMemo[code]?.let { return it }
            val res = hashSetOf<String>()
            for (d in edges[code].orEmpty()) {
                res.add(d)
                res.addAll(ancestorsOf(d))
            }
            ancestorMemo[code] = res
            return res
        }

        val unfinishedExisting = activeExistingByCode.values.filter {
            !it.status.isTerminalComplete() && it.code != parentCard.code
        }

        fun comparable(a: String, b: String): Boolean =
            b in ancestorsOf(a) || a in ancestorsOf(b)

        // Check new children pairwise & vs other concurrent unfinished cards
        val specsPfx = LeanImportsGenerator.specsPrefix(project.moduleRoot)
        val implPfx = LeanImportsGenerator.implPrefix(project.moduleRoot)
        val allNewSpecOwnedPaths = linkedSetOf<String>()
        val allExistingSpecOwnedPaths = activeExistingByCode.values
            .filter { it.code != parentCard.code }
            .flatMap { it.ownedPaths.filter { p -> p.startsWith(specsPfx) } }

        for (i in normalizedChildren.indices) {
            val a = normalizedChildren[i]
            val aSpec = a.ownedPaths.filter { it.startsWith(specsPfx) }
            findSpecPathConflict(aSpec, existingMainlinePaths, allExistingSpecOwnedPaths)?.let { err ->
                throw IllegalArgumentException("SPEC child '${a.code}': $err")
            }
            for (p in aSpec) {
                require(allNewSpecOwnedPaths.add(p)) {
                    "SPEC child '${a.code}' spec path '$p' duplicates another child's spec path"
                }
            }
            for (j in i + 1 until normalizedChildren.size) {
                val b = normalizedChildren[j]
                val bSpec = b.ownedPaths.filter { it.startsWith(specsPfx) }
                require(!pathsOverlap(aSpec, bSpec)) {
                    "Split children '${a.code}' and '${b.code}' have overlapping $specsPfx ownedPaths"
                }
            }

            val aImpl = a.ownedPaths.filter { it.startsWith(implPfx) }
            for (j in i + 1 until normalizedChildren.size) {
                val b = normalizedChildren[j]
                if (!comparable(a.code, b.code)) {
                    val bImpl = b.ownedPaths.filter { it.startsWith(implPfx) }
                    require(!pathsOverlap(aImpl, bImpl)) {
                        "Concurrent split children '${a.code}' and '${b.code}' have overlapping ownedPaths"
                    }
                }
            }
            for (other in unfinishedExisting) {
                if (!comparable(a.code, other.code)) {
                    val otherImpl = other.ownedPaths.filter { it.startsWith(implPfx) }
                    require(!pathsOverlap(aImpl, otherImpl)) {
                        "Child '${a.code}' ownedPaths overlap concurrent unfinished card '${other.code}'"
                    }
                }
            }
        }

        val normSpecs = linkedMapOf<String, String>()
        for ((rawPath, content) in req.specFiles) {
            val norm = FileUtils.normalizeRelativePath(rawPath)
            require(norm.startsWith(specsPfx) && norm.endsWith(".lean")) {
                "Spec file '$norm' must be under ${specsPfx}*.lean"
            }
            require(norm !in existingMainlinePaths) {
                "Spec file '$norm' already exists in mainline and cannot be overwritten"
            }
            require(norm !in allNewSpecOwnedPaths) {
                "Spec file '$norm' conflicts with SPEC child ownedPaths (use stubFiles for temporary stubs)"
            }
            val scan = SourceChecks.scanTexts(mapOf(norm to content), jobConfig.forbiddenTokens)
            require(scan.passed) {
                val v = scan.violations.first()
                "Spec file '$norm' contains forbidden token '${v.token}' at line ${v.line}"
            }
            normSpecs[norm] = content
        }

        val normStubs = linkedMapOf<String, String>()
        for ((rawPath, content) in req.stubFiles) {
            val norm = FileUtils.normalizeRelativePath(rawPath)
            val validImplStub = norm.startsWith(implPfx) && norm.endsWith(".lean")
            val validSpecStub = norm.startsWith(specsPfx) &&
                norm.endsWith(".lean") &&
                norm in allNewSpecOwnedPaths &&
                norm !in existingMainlinePaths &&
                norm !in normSpecs
            require(validImplStub || validSpecStub) {
                "Stub file '$norm' must be under ${implPfx}*.lean, or under ${specsPfx}*.lean matching a new SPEC child's ownedPaths"
            }
            val reverseScan = SourceChecks.scanTexts(mapOf(norm to content), emptyList())
            require(reverseScan.passed) {
                val v = reverseScan.violations.first()
                "Stub file '$norm' contains forbidden '${v.token}' at line ${v.line}"
            }
            normStubs[norm] = content
        }

        return ValidatedSplit(
            children = normalizedChildren,
            rewireParentDependsOn = mergedParentDeps,
            normalizedSpecFiles = normSpecs,
            normalizedStubFiles = normStubs,
        )
    }
}
