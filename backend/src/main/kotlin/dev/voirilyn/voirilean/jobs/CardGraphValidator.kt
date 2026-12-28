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

    fun ownsPath(ownedPaths: List<String>, relPath: String): Boolean = ownedPaths.any { pattern ->
        val p = pattern.trimEnd('/')
        val isDirPattern = pattern.endsWith("/") ||
            (!p.endsWith(".lean") && !p.endsWith(".tex") && !p.endsWith(".md"))
        relPath == pattern || (isDirPattern && relPath.startsWith("$p/"))
    }

    fun ownedCodePaths(ownedPaths: List<String>): List<String> =
        ownedPaths.filter { ownedModuleCodeRegex.matches(it) || it.startsWith("src/Targets/") }

    fun ownedTargetCodes(ownedPaths: List<String>): List<String> =
        ownedPaths.mapNotNull { path ->
            if (!path.startsWith("src/Targets/") || !path.endsWith(".lean")) return@mapNotNull null
            val inner = path.removePrefix("src/Targets/").removeSuffix(".lean")
            if (inner.isEmpty() || '/' in inner) null else inner
        }.distinct()

    fun initialStatusForDeps(dependsOn: List<String>, byCode: Map<String, CardRecord>): CardStatus =
        if (dependsOn.all { byCode[it]?.status?.isDependencySatisfied() == true }) CardStatus.READY else CardStatus.BLOCKED

    fun validateTargetCode(code: String, targetCode: String): String? {
        val scan = SourceChecks.scanTexts(mapOf("src/Targets/$code.lean" to targetCode), jobConfig.forbiddenTokens)
        if (scan.passed) return null
        val v = scan.violations.first()
        return "targetCode 包含禁用符号 '${v.token}' (line ${v.line})"
    }

    fun validateStubFiles(
        moduleRoot: String,
        existingMainlinePaths: Set<String>,
        stubFiles: Map<String, String>,
        allowedSpecOwnedPaths: Set<String> = emptySet(),
        forbidKeys: Set<String> = emptySet(),
        forbidExistingMainline: Boolean = false,
    ): Map<String, String> {
        val specsPfx = LeanImportsGenerator.specsPrefix(moduleRoot)
        val implPfx = LeanImportsGenerator.implPrefix(moduleRoot)
        val normStubs = linkedMapOf<String, String>()
        for ((rawPath, content) in stubFiles) {
            val norm = FileUtils.normalizeRelativePath(rawPath)
            val validImplStub = norm.startsWith(implPfx) && norm.endsWith(".lean")
            val validSpecStub = allowedSpecOwnedPaths.isNotEmpty() &&
                norm.startsWith(specsPfx) &&
                norm.endsWith(".lean") &&
                norm in allowedSpecOwnedPaths &&
                norm !in existingMainlinePaths &&
                norm !in forbidKeys
            require((validImplStub || validSpecStub) && LeanImportsGenerator.isSafeLeanModulePath(norm)) {
                if (allowedSpecOwnedPaths.isNotEmpty()) {
                    "Stub 文件 '$norm' 必须位于 ${implPfx}*.lean，或匹配新建 SPEC 子卡的 ${specsPfx}*.lean"
                } else {
                    "Stub 文件必须位于 ${implPfx}*.lean 且不含非法字符: $norm"
                }
            }
            if (forbidExistingMainline) {
                require(norm !in existingMainlinePaths) { "临时 stub 文件不能覆盖已存在于主线的模块: $norm" }
                require(norm !in forbidKeys) { "临时 stub 文件不能与当前会话修改的正式文件重叠: $norm" }
            }
            val reverseScan = SourceChecks.scanTexts(mapOf(norm to content), emptyList())
            if (!reverseScan.passed) {
                val v = reverseScan.violations.first()
                throw IllegalArgumentException("Stub '$norm' 禁止包含 '${v.token}' (line ${v.line})")
            }
            normStubs[norm] = content
        }
        return normStubs
    }

    fun validateSpecAndStubFiles(
        moduleRoot: String,
        existingMainlinePaths: Set<String>,
        specFiles: Map<String, String>,
        stubFiles: Map<String, String>,
        newSpecOwnedPaths: Set<String> = emptySet(),
        existingSpecOwnedPaths: List<String> = emptyList(),
    ): Pair<Map<String, String>, Map<String, String>> {
        val specsPfx = LeanImportsGenerator.specsPrefix(moduleRoot)
        val normSpecs = linkedMapOf<String, String>()
        for ((rawPath, content) in specFiles) {
            val norm = FileUtils.normalizeRelativePath(rawPath)
            require(norm.startsWith(specsPfx) && norm.endsWith(".lean") && LeanImportsGenerator.isSafeLeanModulePath(norm)) {
                "Spec 文件必须位于 ${specsPfx}*.lean 且不含非法字符: $norm"
            }
            findSpecPathConflict(listOf(norm), existingMainlinePaths, existingSpecOwnedPaths)?.let {
                throw IllegalArgumentException(it)
            }
            require(norm !in newSpecOwnedPaths) { "Spec 文件 '$norm' 与子卡 SPEC ownedPaths 冲突（请使用 stubFiles 提供临时桩文件）" }
            val scan = SourceChecks.scanTexts(mapOf(norm to content), jobConfig.forbiddenTokens)
            if (!scan.passed) {
                val v = scan.violations.first()
                throw IllegalArgumentException("Spec '$norm' 禁止包含 '${v.token}' (line ${v.line})")
            }
            normSpecs[norm] = content
        }
        val normStubs = validateStubFiles(
            moduleRoot = moduleRoot,
            existingMainlinePaths = existingMainlinePaths,
            stubFiles = stubFiles,
            allowedSpecOwnedPaths = newSpecOwnedPaths,
            forbidKeys = normSpecs.keys,
        )
        return normSpecs to normStubs
    }

    fun findCycleNode(edges: Map<String, Set<String>>): String? {
        val visiting = hashSetOf<String>()
        val visited = hashSetOf<String>()
        fun dfs(node: String): String? {
            if (node in visited) return null
            if (!visiting.add(node)) return node
            for (dep in edges[node].orEmpty()) {
                if (dep in edges) dfs(dep)?.let { return it }
            }
            visiting.remove(node)
            visited.add(node)
            return null
        }
        for (n in edges.keys) dfs(n)?.let { return it }
        return null
    }

    fun findSpecPathConflict(
        specPaths: List<String>,
        existingMainlinePaths: Set<String>,
        existingSpecOwnedPaths: List<String>,
    ): String? {
        for (p in specPaths) {
            if (p in existingMainlinePaths) return "Spec 文件 '$p' 已存在于主线，不能重复声明或覆盖"
            if (pathsOverlap(listOf(p), existingSpecOwnedPaths)) return "Spec 路径 '$p' 与已有卡片的 spec ownedPaths 重叠"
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
        when (project.status) {
            ProjectStatus.ARCHIVED -> return ClaimCheckResult(false, "项目已归档，禁止领取任务", ClaimBlockKind.UNAVAILABLE)
            ProjectStatus.COMPLETED -> return ClaimCheckResult(false, "项目已完成，禁止领取任务", ClaimBlockKind.UNAVAILABLE)
            else -> Unit
        }
        val statusMsg = when {
            card.status.isTerminalComplete() -> "任务已完成 (${card.status})"
            card.status.isVoided() -> "任务已终结 (${card.status})"
            card.status == CardStatus.PENDING_APPROVAL -> "TERMINAL 卡片等待审批 (PENDING_APPROVAL)"
            card.status == CardStatus.NEEDS_HUMAN_REVIEW -> "卡片等待人工介入 (NEEDS_HUMAN_REVIEW)"
            else -> null
        }
        if (statusMsg != null) return ClaimCheckResult(false, statusMsg, ClaimBlockKind.UNAVAILABLE)

        val act = activeSessions.firstOrNull { it.cardId == card.id }
        if (act != null || card.status == CardStatus.ACTIVE) {
            val ownerDesc = act?.let { activeUsers[it.userId]?.username ?: it.userId.toString() }
            return ClaimCheckResult(false, if (ownerDesc != null) "已被用户 $ownerDesc 领取" else "任务正在自动验收或已被其他会话锁定", ClaimBlockKind.UNAVAILABLE)
        }
        val missingDeps = card.dependsOn.filter { allByCode[it]?.status?.isDependencySatisfied() != true }
        if (missingDeps.isNotEmpty()) {
            return ClaimCheckResult(false, "前置依赖未完成: ${missingDeps.joinToString(", ")}", ClaimBlockKind.CONFLICT)
        }
        val activeCardIds = linkedSetOf<CardId>().apply {
            for (s in activeSessions) add(s.cardId)
            for (c in allById.values) if (c.status == CardStatus.ACTIVE) add(c.id)
        }
        val myCodePaths = ownedCodePaths(card.ownedPaths)
        val pathConflict = activeCardIds.firstOrNull { cid ->
            cid != card.id && allById[cid]?.let { pathsOverlap(myCodePaths, ownedCodePaths(it.ownedPaths)) } == true
        }
        if (pathConflict != null) {
            val otherCode = allById[pathConflict]?.code ?: pathConflict.cardCode()
            return ClaimCheckResult(false, "路径与活跃任务 $otherCode 重叠", ClaimBlockKind.CONFLICT)
        }
        if (card.kind == CardKind.MAINTENANCE) {
            for (tc in ownedTargetCodes(card.ownedPaths)) {
                val targetCard = allByCode[tc] ?: continue
                if (targetCard.id in activeCardIds) {
                    return ClaimCheckResult(false, "目标卡片 $tc 正在活跃处理中，无法并发领取维护卡", ClaimBlockKind.CONFLICT)
                }
            }
        }
        val activeRepair = activeCardIds.firstNotNullOfOrNull { cid ->
            allById[cid]?.takeIf { it.id != card.id && it.kind == CardKind.MAINTENANCE && card.code in ownedTargetCodes(it.ownedPaths) }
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
        includeNote: Boolean = true,
    ): List<String> {
        val specsPfx = LeanImportsGenerator.specsPrefix(moduleRoot)
        val implPfx = LeanImportsGenerator.implPrefix(moduleRoot)
        val umbrella = LeanImportsGenerator.umbrellaPath(moduleRoot)
        val notePath = "notes/$cardCode.tex"
        require(paths.isNotEmpty()) { "$cardCode ($kind) must declare at least one owned path" }
        val normalized = mutableListOf<String>()
        for (raw in paths) {
            val norm = FileUtils.normalizeRelativePath(raw)
            require(norm !in fileConfig.protectedPaths && norm != umbrella) {
                "$cardCode ownedPath cannot be a protected path: $norm"
            }
            if (norm == notePath || (kind == CardKind.MAINTENANCE && norm == "OVERVIEW.md")) {
                if (includeNote || norm != notePath) normalized.add(norm)
                continue
            }
            val isImpl = norm.startsWith(implPfx) && norm != implPfx
            val isSpec = norm.startsWith(specsPfx) && norm != specsPfx
            when (kind) {
                CardKind.MAINTENANCE -> when {
                    isImpl || isSpec -> Unit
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
                    }
                    else -> throw IllegalArgumentException(
                        "$cardCode (MAINTENANCE) ownedPath '$norm' must be src/Targets/<Code>.lean, ${specsPfx}..., ${implPfx}..., OVERVIEW.md, or $notePath"
                    )
                }
                CardKind.SPEC -> require((isSpec && norm.endsWith(".lean")) || isImpl) {
                    "$cardCode (SPEC) ownedPath '$norm' must be under ${specsPfx}*.lean or $implPfx"
                }
                else -> require(isImpl) {
                    "$cardCode ownedPath '$norm' must be under $implPfx (not Targets/Specs/docs)"
                }
            }
            require(LeanImportsGenerator.isSafeLeanModulePath(norm)) {
                "$cardCode ownedPath '$norm' contains illegal characters for Lean module path"
            }
            normalized.add(norm)
        }
        when (kind) {
            CardKind.MAINTENANCE -> require(normalized.any { it != notePath }) {
                "$cardCode (MAINTENANCE) must declare at least one non-note target/code/overview path"
            }
            CardKind.SPEC -> require(normalized.any { it.startsWith(specsPfx) }) {
                "$cardCode (SPEC) must declare at least one owned path under ${specsPfx}*.lean"
            }
            else -> require(normalized.any { it.startsWith(implPfx) }) {
                "$cardCode must declare at least one owned path under $implPfx"
            }
        }
        if (includeNote && notePath !in normalized) normalized.add(notePath)
        return normalized.distinct()
    }

    fun pathsOverlap(a: List<String>, b: List<String>): Boolean {
        for (pa in a) {
            val na = pa.trimEnd('/')
            for (pb in b) {
                val nb = pb.trimEnd('/')
                if (na == nb || nb.startsWith("$na/") || na.startsWith("$nb/")) return true
            }
        }
        return false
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
        require(parentCard.kind != CardKind.MAINTENANCE) { "MAINTENANCE card ${parentCard.code} cannot be split" }
        val cfg = project.config
        require(req.children.isNotEmpty()) { "split must create at least 1 child card" }
        require(req.children.size <= cfg.maxChildrenPerSplit) {
            "split child count (${req.children.size}) exceeds project maxChildrenPerSplit (${cfg.maxChildrenPerSplit})"
        }
        val nextDepth = parentCard.splitDepth + 1
        require(nextDepth <= cfg.maxSplitDepth) {
            "split depth ($nextDepth) exceeds project maxSplitDepth (${cfg.maxSplitDepth})"
        }

        val activeExistingByCode = allProjectCards.filter { !it.status.isVoided() }.associateBy { it.code }
        val allExistingCodes = allProjectCards.map { it.code }.toSet()

        val seenNewCodes = linkedSetOf<String>()
        val normalizedChildren = req.children.map { child ->
            val code = child.code.trim()
            require(CARD_CODE_REGEX.matches(code)) { "Invalid child card code: '$code'" }
            require(code != "GENESIS" && code != "TERMINAL") { "Reserved card code: '$code'" }
            require(seenNewCodes.add(code)) { "Duplicate child card code in split: '$code'" }
            require(code !in allExistingCodes) { "Child card code '$code' already exists in project '${project.id}'" }
            require(child.title.isNotBlank()) { "Child card $code title must not be blank" }
            require(child.kind != CardKind.GENESIS && child.kind != CardKind.TERMINAL && child.kind != CardKind.MAINTENANCE) {
                "Child card $code cannot have kind ${child.kind}"
            }
            when (parentCard.kind) {
                CardKind.GENESIS -> require(child.kind == CardKind.SPEC || child.kind == CardKind.MILESTONE) {
                    "GENESIS split child '$code' must have kind SPEC or MILESTONE"
                }
                CardKind.MILESTONE, CardKind.SPEC -> require(child.kind == CardKind.SPEC || child.kind == CardKind.PROOF) {
                    "${parentCard.kind} split child '$code' must have kind SPEC or PROOF"
                }
                else -> require(child.kind == CardKind.PROOF) {
                    "${parentCard.kind} split child '$code' must have kind PROOF"
                }
            }
            require(child.targetCode.isNotBlank()) { "Child card $code must specify non-blank Lean targetCode" }
            validateTargetCode(code, child.targetCode)?.let { throw IllegalArgumentException("Child $code $it") }
            child.copy(
                code = code,
                ownedPaths = validateOwnedPaths(child.ownedPaths, code, child.kind, project.moduleRoot),
                dependsOn = child.dependsOn.map { CardId(it.trim()).cardCode() }.distinct(),
            )
        }

        val newCodeSet = seenNewCodes.toSet()
        val existingParentDeps = parentCard.dependsOn.filter { it.isNotEmpty() && it != parentCard.code }.distinct()
        val existingParentDepSet = existingParentDeps.toSet()
        val rewireDeps = req.rewireParentDependsOn.map { CardId(it.trim()).cardCode() }.distinct()
        require(rewireDeps.isNotEmpty()) { "rewireParentDependsOn must not be empty" }
        for (dep in rewireDeps) {
            require(dep != parentCard.code) { "rewireParentDependsOn cannot self-reference parent ${parentCard.code}" }
            require(dep in newCodeSet || dep in activeExistingByCode || dep in existingParentDepSet) {
                "Unknown dependency '$dep' in rewireParentDependsOn"
            }
        }
        require(rewireDeps.any { it in newCodeSet }) { "rewireParentDependsOn must include at least one newly created child card" }
        val mergedParentDeps = (existingParentDeps + rewireDeps).distinct()

        for (child in normalizedChildren) {
            for (dep in child.dependsOn) {
                require(dep != parentCard.code) { "Child ${child.code} cannot depend on parent ${parentCard.code}" }
                require(dep != child.code) { "Self-dependency on child ${child.code}" }
                require(dep in newCodeSet || dep in activeExistingByCode) { "Child ${child.code} depends on unknown/voided card '$dep'" }
            }
        }
        if (requiresSplitProof(project, parentCard, normalizedChildren, allProjectCards)) {
            for (child in normalizedChildren) {
                val siblingDeps = child.dependsOn.filter { it in newCodeSet }
                require(siblingDeps.isEmpty()) {
                    "当前项目已开启 experimentalFeatures（平铺直拆一级子卡）：新子卡 '${child.code}' 不得依赖同次拆出的兄弟子卡 ${siblingDeps.joinToString(", ")}（共享引理请通过 specFiles 打包命题结构体并以假设参数传入，或仅依赖项目中已存在的历史卡）"
                }
            }
            val missingFromRewire = newCodeSet - rewireDeps.toSet()
            require(missingFromRewire.isEmpty()) {
                "当前项目已开启 experimentalFeatures（平铺直拆一级子卡）：rewireParentDependsOn 必须包含本次拆出的全部直接子卡，缺少: ${missingFromRewire.sorted().joinToString(", ")}"
            }
        }

        val edges = linkedMapOf<String, Set<String>>()
        for (c in activeExistingByCode.values) {
            edges[c.code] = if (c.code == parentCard.code) mergedParentDeps.toSet() else c.dependsOn.toSet()
        }
        for (child in normalizedChildren) edges[child.code] = child.dependsOn.toSet()
        findCycleNode(edges)?.let { throw IllegalArgumentException("Cycle detected in dependency graph involving card '$it'") }

        // Single-sink verification
        val newByCode = normalizedChildren.associateBy { it.code }
        val canReachParent = hashSetOf<String>()
        val queue = ArrayDeque<String>()
        for (dep in rewireDeps) if (dep in newCodeSet && canReachParent.add(dep)) queue.addLast(dep)
        while (queue.isNotEmpty()) {
            for (d in newByCode[queue.removeFirst()]?.dependsOn.orEmpty()) {
                if (d in newCodeSet && canReachParent.add(d)) queue.addLast(d)
            }
        }
        val unreachable = newCodeSet - canReachParent
        require(unreachable.isEmpty()) {
            "Split DAG must have parent '${parentCard.code}' as its unique sink; unreachable/dangling children: ${unreachable.sorted().joinToString(", ")}"
        }

        val ancestorMemo = hashMapOf<String, Set<String>>()
        fun ancestorsOf(code: String): Set<String> = ancestorMemo.getOrPut(code) {
            buildSet { for (d in edges[code].orEmpty()) { add(d); addAll(ancestorsOf(d)) } }
        }
        fun comparable(a: String, b: String): Boolean = b in ancestorsOf(a) || a in ancestorsOf(b)

        val unfinishedExisting = activeExistingByCode.values.filter { !it.status.isTerminalComplete() && it.code != parentCard.code }
        val specsPfx = LeanImportsGenerator.specsPrefix(project.moduleRoot)
        val implPfx = LeanImportsGenerator.implPrefix(project.moduleRoot)
        val allNewSpecOwnedPaths = linkedSetOf<String>()
        val allExistingSpecOwnedPaths = activeExistingByCode.values
            .filter { it.code != parentCard.code }
            .flatMap { it.ownedPaths.filter { p -> p.startsWith(specsPfx) } }

        for (i in normalizedChildren.indices) {
            val a = normalizedChildren[i]
            val aSpec = a.ownedPaths.filter { it.startsWith(specsPfx) }
            val aImpl = a.ownedPaths.filter { it.startsWith(implPfx) }
            findSpecPathConflict(aSpec, existingMainlinePaths, allExistingSpecOwnedPaths)?.let {
                throw IllegalArgumentException("SPEC child '${a.code}': $it")
            }
            for (p in aSpec) {
                require(allNewSpecOwnedPaths.add(p)) { "SPEC child '${a.code}' spec path '$p' duplicates another child's spec path" }
            }
            for (j in i + 1 until normalizedChildren.size) {
                val b = normalizedChildren[j]
                require(!pathsOverlap(aSpec, b.ownedPaths.filter { it.startsWith(specsPfx) })) {
                    "Split children '${a.code}' and '${b.code}' have overlapping $specsPfx ownedPaths"
                }
                if (!comparable(a.code, b.code)) {
                    require(!pathsOverlap(aImpl, b.ownedPaths.filter { it.startsWith(implPfx) })) {
                        "Concurrent split children '${a.code}' and '${b.code}' have overlapping ownedPaths"
                    }
                }
            }
            for (other in unfinishedExisting) {
                if (!comparable(a.code, other.code)) {
                    require(!pathsOverlap(aImpl, other.ownedPaths.filter { it.startsWith(implPfx) })) {
                        "Child '${a.code}' ownedPaths overlap concurrent unfinished card '${other.code}'"
                    }
                }
            }
        }

        val (normSpecs, normStubs) = validateSpecAndStubFiles(
            moduleRoot = project.moduleRoot,
            existingMainlinePaths = existingMainlinePaths,
            specFiles = req.specFiles,
            stubFiles = req.stubFiles,
            newSpecOwnedPaths = allNewSpecOwnedPaths,
            existingSpecOwnedPaths = allExistingSpecOwnedPaths,
        )
        return ValidatedSplit(normalizedChildren, mergedParentDeps, normSpecs, normStubs)
    }

    fun supportsReductionFiles(parentCard: CardRecord, children: List<SplitChildSpec>): Boolean =
        parentCard.kind !in setOf(CardKind.GENESIS, CardKind.SPEC, CardKind.MAINTENANCE) &&
            !parentCard.targetCode.isNullOrBlank() && children.isNotEmpty() && children.all { it.kind == CardKind.PROOF }

    fun requiresSplitProof(
        project: ProjectRecord,
        parentCard: CardRecord,
        children: List<SplitChildSpec>,
        allProjectCards: List<CardRecord>,
    ): Boolean {
        if (!project.config.experimentalFeatures || !supportsReductionFiles(parentCard, children)) return false
        val byCode = allProjectCards.associateBy { it.code }
        return parentCard.dependsOn.none { depCode ->
            byCode[depCode]?.let { !it.status.isTerminalComplete() && !it.status.isVoided() && it.kind == CardKind.SPEC } == true
        }
    }

    fun validateReductionFiles(
        project: ProjectRecord,
        parentCard: CardRecord,
        children: List<SplitChildSpec>,
        existingMainlinePaths: Set<String>,
        specPaths: Set<String>,
        stubPaths: Set<String>,
        reductionFiles: Map<String, String>,
    ): Map<String, String> {
        if (reductionFiles.isEmpty()) return emptyMap()
        require(supportsReductionFiles(parentCard, children)) {
            "仅拥有锁定 targetCode 且拆出纯 PROOF 子卡的非 GENESIS/SPEC/MAINTENANCE 父卡支持携带 reductionFiles"
        }
        val implPfx = LeanImportsGenerator.implPrefix(project.moduleRoot)
        val umbrella = LeanImportsGenerator.umbrellaPath(project.moduleRoot)
        val notePath = "notes/${parentCard.code}.tex"
        val normalized = linkedMapOf<String, String>()
        var hasLeanFile = false
        for ((rawPath, content) in reductionFiles) {
            val norm = FileUtils.normalizeRelativePath(rawPath)
            require(norm !in fileConfig.protectedPaths && norm != umbrella) { "reductionFiles 不能包含受保护路径: $norm" }
            require(norm !in specPaths && norm !in stubPaths) { "reductionFiles 路径 '$norm' 不能与 specFiles 或 stubFiles 重叠" }
            val isParentNote = norm == notePath && ownsPath(parentCard.ownedPaths, norm)
            val isParentLean = norm.startsWith(implPfx) && norm.endsWith(".lean") &&
                LeanImportsGenerator.isSafeLeanModulePath(norm) && ownsPath(parentCard.ownedPaths, norm)
            require(isParentNote || isParentLean) { "reductionFiles 路径 '$norm' 必须属于父卡 ${parentCard.code} 的 ownedPaths（${implPfx}*.lean 或 $notePath）" }
            if (isParentLean) {
                require(children.none { ownsPath(it.ownedPaths, norm) }) { "reductionFiles 路径 '$norm' 不能与子卡的 ownedPaths 重叠" }
                val scan = SourceChecks.scanTexts(mapOf(norm to content), jobConfig.forbiddenTokens)
                if (!scan.passed) throw IllegalArgumentException("reductionFiles '$norm' 禁止包含 '${scan.violations.first().token}' (line ${scan.violations.first().line})")
                hasLeanFile = true
            } else if (content.isBlank()) {
                throw IllegalArgumentException("reductionFiles 中的数学笔记 '$norm' 不能为空")
            }
            normalized[norm] = content
        }
        require(hasLeanFile) { "reductionFiles 必须包含至少一个父卡名下的 ${implPfx}*.lean 归约证明文件" }
        require(!project.config.requireCardNotes || notePath in existingMainlinePaths || notePath in normalized) {
            "项目启用了 require_card_notes，携带 reductionFiles 拆卡时需同时提供非空数学笔记 '$notePath'"
        }
        return normalized
    }

    /** Fixpoint propagation of unfinished cards whose outgoing dependents are all ERROR/CANCELED. */
    fun computeDeadOutgoingVoidedCodes(allCards: List<CardRecord>): LinkedHashMap<String, List<String>> {
        val statusByCode = allCards.associate { it.code to it.status }.toMutableMap()
        val cardByCode = allCards.associateBy { it.code }
        val dependentsByCode = hashMapOf<String, MutableList<String>>()
        for (c in allCards) {
            for (depCode in c.dependsOn) {
                if (depCode in cardByCode && depCode != c.code) {
                    dependentsByCode.getOrPut(depCode) { mutableListOf() }.add(c.code)
                }
            }
        }
        val voided = linkedMapOf<String, List<String>>()
        var changed = true
        while (changed) {
            changed = false
            for (c in allCards) {
                if (c.kind == CardKind.GENESIS || c.kind == CardKind.TERMINAL) continue
                val curStatus = statusByCode[c.code] ?: continue
                if (curStatus.isTerminalComplete() || curStatus.isVoided()) continue
                val outgoing = dependentsByCode[c.code]
                if (!outgoing.isNullOrEmpty() && outgoing.all { statusByCode[it]?.isVoided() == true }) {
                    statusByCode[c.code] = CardStatus.CANCELED
                    voided[c.code] = outgoing.distinct()
                    changed = true
                }
            }
        }
        return voided
    }
}
