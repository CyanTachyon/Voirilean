package dev.voirilyn.voirilean.jobs

import dev.voirilyn.voirilean.config.fileConfig
import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.source.SourceChecks
import dev.voirilyn.voirilean.utils.FileUtils

object CardGraphValidator {
    data class ValidatedSplit(
        val children: List<SplitChildSpec>,
        val rewireParentDependsOn: List<String>,
        val normalizedSpecFiles: Map<String, String>,
        val normalizedStubFiles: Map<String, String>,
    )

    fun ownedCodePaths(ownedPaths: List<String>): List<String> =
        ownedPaths.filter { it.startsWith("src/Impl/") || it.startsWith("src/Specs/") }

    fun validateOwnedPaths(paths: List<String>, cardCode: String, kind: CardKind): List<String> {
        if (kind == CardKind.SPEC) {
            require(paths.isNotEmpty()) { "$cardCode must declare at least one owned path under src/Specs/*.lean" }
            val normalized = mutableListOf<String>()
            for (raw in paths) {
                val norm = FileUtils.normalizeRelativePath(raw)
                require(norm !in fileConfig.protectedPaths) { "$cardCode ownedPath cannot be a protected path: $norm" }
                if (norm == "notes/$cardCode.tex") {
                    normalized.add(norm)
                    continue
                }
                val isSpec = norm.startsWith("src/Specs/") && norm != "src/Specs/" && norm.endsWith(".lean")
                val isImpl = norm.startsWith("src/Impl/") && norm != "src/Impl/"
                require(isSpec || isImpl) {
                    "$cardCode (SPEC) ownedPath '$norm' must be under src/Specs/*.lean or src/Impl/"
                }
                normalized.add(norm)
            }
            require(normalized.any { it.startsWith("src/Specs/") }) {
                "$cardCode (SPEC) must declare at least one owned path under src/Specs/*.lean"
            }
            val notePath = "notes/$cardCode.tex"
            if (notePath !in normalized) normalized.add(notePath)
            return normalized.distinct()
        }
        return validateOwnedImplPaths(paths, cardCode)
    }

    fun validateOwnedImplPaths(paths: List<String>, cardCode: String, existingOwnedNotice: String = ""): List<String> {
        require(paths.isNotEmpty()) { "$cardCode must declare at least one owned path under src/Impl/" }
        val normalized = mutableListOf<String>()
        for (raw in paths) {
            val norm = FileUtils.normalizeRelativePath(raw)
            require(norm !in fileConfig.protectedPaths) { "$cardCode ownedPath cannot be a protected path: $norm" }
            if (norm == "notes/$cardCode.tex") {
                normalized.add(norm)
                continue
            }
            require(norm.startsWith("src/Impl/") && norm != "src/Impl/") {
                "$cardCode ownedPath '$norm' must be under src/Impl/ (not Targets/Specs/docs)"
            }
            normalized.add(norm)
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
    ): ValidatedSplit {
        val now = kotlinx.datetime.Clock.System.now()
        val cfg = ProjectPolicyConfig(maxChildrenPerSplit = maxChildren, maxSplitDepth = maxDepth)
        val pid = ProjectId(projectSlug)
        val project = ProjectRecord(
            id = pid, slug = projectSlug, title = projectSlug, goal = "Goal",
            overviewPath = "OVERVIEW.md", status = ProjectStatus.ACTIVE,
            leanToolchain = "leanprover/lean4:v4.16.0", runtimeLockSha256 = "0".repeat(64),
            config = cfg, genesisCardId = CardId.of(pid, "GENESIS"),
            terminalCardId = CardId.of(pid, parentCode), headRevisionId = null, headRevisionSeq = 1L,
            headLeanRevisionSeq = 1L, stateVersion = 1L, createdByUserId = null,
            createdAt = now, updatedAt = now,
        )
        val parent = CardRecord(
            id = CardId.of(pid, parentCode), projectId = pid, code = parentCode,
            title = "Parent", kind = CardKind.TERMINAL, groupCode = "ROOT",
            status = CardStatus.READY, priority = 100, scope = "", description = "",
            dependsOn = emptyList(), ownedPaths = listOf("src/Impl/Main.lean", "notes/$parentCode.tex"),
            deliverables = listOf("src/Impl/Main.lean"), notesPaths = listOf("notes/$parentCode.tex"),
            targetPath = "src/Targets/$parentCode.lean", targetCode = "example : True := trivial",
            splitDepth = 0, createdBySplitId = null, createdBySessionId = null,
            invalidStatementStreak = 0, approvedByUserId = null, approvedAt = null, rolledBackAt = null,
            reviewSummary = null, resultRevisionId = null, createdBy = null, createdAt = now, updatedAt = now,
        )
        return validateSplit(project, parent, listOf(parent), setOf("OVERVIEW.md"), req)
    }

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
        val project = ProjectRecord(
            id = pid, slug = projectSlug, title = projectSlug, goal = "Goal",
            overviewPath = "OVERVIEW.md", status = ProjectStatus.ACTIVE,
            leanToolchain = "leanprover/lean4:v4.16.0", runtimeLockSha256 = "0".repeat(64),
            config = cfg, genesisCardId = CardId.of(pid, "GENESIS"),
            terminalCardId = null, headRevisionId = null, headRevisionSeq = 1L,
            headLeanRevisionSeq = 1L, stateVersion = 1L, createdByUserId = null,
            createdAt = now, updatedAt = now,
        )
        val parent = CardRecord(
            id = CardId.of(pid, parentCode), projectId = pid, code = parentCode,
            title = "Parent", kind = parentKind, groupCode = "ROOT",
            status = CardStatus.READY, priority = 100, scope = "", description = "",
            dependsOn = emptyList(),
            ownedPaths = if (parentKind == CardKind.SPEC) listOf("src/Specs/Parent.lean", "notes/$parentCode.tex") else listOf("src/Impl/Main.lean", "notes/$parentCode.tex"),
            deliverables = if (parentKind == CardKind.SPEC) listOf("src/Specs/Parent.lean") else listOf("src/Impl/Main.lean"),
            notesPaths = listOf("notes/$parentCode.tex"),
            targetPath = if (parentKind == CardKind.GENESIS) null else "src/Targets/$parentCode.lean",
            targetCode = if (parentKind == CardKind.GENESIS) null else "example : True := trivial",
            splitDepth = 0, createdBySplitId = null, createdBySessionId = null,
            invalidStatementStreak = 0, approvedByUserId = null, approvedAt = null, rolledBackAt = null,
            reviewSummary = null, resultRevisionId = null, createdBy = null, createdAt = now, updatedAt = now,
        )
        return validateSplit(project, parent, listOf(parent), existingMainlinePaths, req)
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
            require(child.kind != CardKind.GENESIS && child.kind != CardKind.TERMINAL) {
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
            val cleanOwned = validateOwnedPaths(child.ownedPaths, code, child.kind)
            normalizedChildren.add(
                child.copy(
                    code = code,
                    ownedPaths = cleanOwned,
                    dependsOn = child.dependsOn.map { CardId(it.trim()).cardCode() }.distinct(),
                )
            )
        }

        val newCodeSet = seenNewCodes.toSet()
        val rewireDeps = req.rewireParentDependsOn.map { CardId(it.trim()).cardCode() }.distinct()
        require(rewireDeps.isNotEmpty()) { "rewireParentDependsOn must not be empty" }
        for (dep in rewireDeps) {
            require(dep != parentCard.code) { "rewireParentDependsOn cannot self-reference parent ${parentCard.code}" }
            require(dep in newCodeSet || dep in activeExistingByCode) {
                "Unknown dependency '$dep' in rewireParentDependsOn"
            }
        }
        require(rewireDeps.any { it in newCodeSet }) {
            "rewireParentDependsOn must include at least one newly created child card"
        }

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
                edges[c.code] = rewireDeps.toSet()
            } else {
                edges[c.code] = c.dependsOn.map { CardId(it).cardCode() }.toSet()
            }
        }
        for (child in normalizedChildren) {
            edges[child.code] = child.dependsOn.toSet()
        }

        val visiting = hashSetOf<String>()
        val visited = hashSetOf<String>()
        fun dfsCycle(node: String) {
            if (node in visited) return
            require(visiting.add(node)) { "Cycle detected in dependency graph involving card '$node'" }
            for (dep in edges[node].orEmpty()) {
                if (dep in edges) dfsCycle(dep)
            }
            visiting.remove(node)
            visited.add(node)
        }
        for (n in edges.keys) dfsCycle(n)

        // Single-sink verification: every new child C must have a directed path within (C -> dependents -> parentCard)
        val reverseNewGraph = hashMapOf<String, MutableList<String>>()
        for (child in normalizedChildren) {
            for (dep in child.dependsOn) {
                if (dep in newCodeSet) {
                    reverseNewGraph.getOrPut(dep) { mutableListOf() }.add(child.code)
                }
            }
        }
        val canReachParent = hashSetOf<String>()
        val queue = ArrayDeque<String>()
        for (dep in rewireDeps) {
            if (dep in newCodeSet && canReachParent.add(dep)) {
                queue.addLast(dep)
            }
        }
        // Wait: dependencies point child -> dep. Reverse edges dep -> dependent!
        // A child feeds parent directly if child in rewireDeps, OR feeds another child that reaches parent.
        // Wait: above `reverseNewGraph.getOrPut(dep).add(child.code)` maps dep -> dependent!
        // So traversing FORWARD from a child following `reverseNewGraph` leads toward dependents (up toward parent)!
        // Let's invert: start backwards from `rewireDeps ∩ newCodeSet` following `child.dependsOn ∩ newCodeSet`!
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            val curSpec = normalizedChildren.first { it.code == cur }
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
        val allNewSpecOwnedPaths = linkedSetOf<String>()
        val allExistingSpecOwnedPaths = activeExistingByCode.values
            .filter { it.code != parentCard.code }
            .flatMap { it.ownedPaths.filter { p -> p.startsWith("src/Specs/") } }

        for (i in normalizedChildren.indices) {
            val a = normalizedChildren[i]
            val aSpec = a.ownedPaths.filter { it.startsWith("src/Specs/") }
            for (p in aSpec) {
                require(p !in existingMainlinePaths) {
                    "SPEC child '${a.code}' cannot claim existing mainline spec file '$p'"
                }
                require(!pathsOverlap(listOf(p), allExistingSpecOwnedPaths)) {
                    "SPEC child '${a.code}' spec path '$p' overlaps existing card spec ownedPaths"
                }
                require(allNewSpecOwnedPaths.add(p)) {
                    "SPEC child '${a.code}' spec path '$p' duplicates another child's spec path"
                }
            }
            for (j in i + 1 until normalizedChildren.size) {
                val b = normalizedChildren[j]
                val bSpec = b.ownedPaths.filter { it.startsWith("src/Specs/") }
                require(!pathsOverlap(aSpec, bSpec)) {
                    "Split children '${a.code}' and '${b.code}' have overlapping src/Specs/ ownedPaths"
                }
            }

            val aImpl = a.ownedPaths.filter { it.startsWith("src/Impl/") }
            for (j in i + 1 until normalizedChildren.size) {
                val b = normalizedChildren[j]
                if (!comparable(a.code, b.code)) {
                    val bImpl = b.ownedPaths.filter { it.startsWith("src/Impl/") }
                    require(!pathsOverlap(aImpl, bImpl)) {
                        "Concurrent split children '${a.code}' and '${b.code}' have overlapping ownedPaths"
                    }
                }
            }
            for (other in unfinishedExisting) {
                if (!comparable(a.code, other.code)) {
                    val otherImpl = other.ownedPaths.filter { it.startsWith("src/Impl/") }
                    require(!pathsOverlap(aImpl, otherImpl)) {
                        "Child '${a.code}' ownedPaths overlap concurrent unfinished card '${other.code}'"
                    }
                }
            }
        }

        val normSpecs = linkedMapOf<String, String>()
        for ((rawPath, content) in req.specFiles) {
            val norm = FileUtils.normalizeRelativePath(rawPath)
            require(norm.startsWith("src/Specs/") && norm.endsWith(".lean")) {
                "Spec file '$norm' must be under src/Specs/*.lean"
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
            val validImplStub = norm.startsWith("src/Impl/") && norm.endsWith(".lean")
            val validSpecStub = norm.startsWith("src/Specs/") &&
                norm.endsWith(".lean") &&
                norm in allNewSpecOwnedPaths &&
                norm !in existingMainlinePaths &&
                norm !in normSpecs
            require(validImplStub || validSpecStub) {
                "Stub file '$norm' must be under src/Impl/*.lean, or under src/Specs/*.lean matching a new SPEC child's ownedPaths"
            }
            normStubs[norm] = content
        }

        return ValidatedSplit(
            children = normalizedChildren,
            rewireParentDependsOn = rewireDeps,
            normalizedSpecFiles = normSpecs,
            normalizedStubFiles = normStubs,
        )
    }
}
