package dev.voirilyn.voirilean.source

import dev.voirilyn.voirilean.dataClass.ExternalLakeDependency
import dev.voirilyn.voirilean.dataClass.FileEntry
import dev.voirilyn.voirilean.dataClass.MODULE_ROOT_REGEX
import dev.voirilyn.voirilean.dataClass.ProjectId
import dev.voirilyn.voirilean.utils.FileUtils
import java.net.URI

data class InternalDepSpec(
    val projectId: ProjectId,
    val lakePackageName: String,
    val moduleRoot: String,
)

object LeanImportsGenerator {
    const val AXIOM_AUDIT_MODULE = "Test/AxiomAudit.lean"
    const val TARGETS_PREFIX = "src/Targets/"
    const val INTERNAL_DEPS_DIR = ".voirilean-deps"
    const val INTERNAL_DEPS_START_MARKER = "# BEGIN VOIRILEAN INTERNAL DEPS (managed by platform - do not edit)"
    const val INTERNAL_DEPS_END_MARKER = "# END VOIRILEAN INTERNAL DEPS"

    val RESERVED_MODULE_ROOTS: Set<String> = setOf(
        "Specs",
        "Impl",
        "Targets",
        "Main",
        "Test",
        "Lean",
        "Init",
        "Std",
        "Lake",
        "Mathlib",
        "Batteries",
        "Aesop",
        "Qq",
        "ProofWidgets",
        "ImportGraph",
        "Cli",
        "Plausible",
        "Archive",
        "Counterexamples",
    )

    val RESERVED_LAKE_PACKAGE_NAMES: Set<String> = setOf(
        "mathlib",
        "std",
        "batteries",
        "aesop",
        "qq",
        "proofwidgets",
        "importgraph",
        "cli",
        "plausible",
    )

    fun lakePackageName(projectId: ProjectId): String = lakePackageName(projectId.value)

    fun lakePackageName(slug: String): String = slug.replace('-', '_')

    fun defaultModuleRootFromSlug(slug: String): String {
        val parts = slug.trim().split(Regex("[-_]+")).filter { it.isNotBlank() }
        var candidate = parts.joinToString("") { part ->
            part.replaceFirstChar { ch -> ch.uppercaseChar() }
        }
        candidate = candidate.filter { it.isLetterOrDigit() || it == '_' }
        if (candidate.isEmpty()) candidate = "Project"
        if (!candidate.first().isLetter()) candidate = "P$candidate"
        if (candidate.first().isLowerCase()) candidate = candidate.replaceFirstChar { it.uppercaseChar() }
        if (candidate.length < 2) candidate += "Lib"
        if (candidate.length > 48) candidate = candidate.take(48)
        if (candidate in RESERVED_MODULE_ROOTS) {
            candidate = (candidate + "Proj").take(48)
        }
        return candidate
    }

    /**
     * Returns null if valid, otherwise a human-readable validation error message.
     */
    fun validateModuleRoot(raw: String): String? {
        val trimmed = raw.trim()
        if (!MODULE_ROOT_REGEX.matches(trimmed)) {
            return "moduleRoot 必须匹配 ^[A-Z][A-Za-z0-9_]{1,47}$，当前值: '$raw'"
        }
        if (trimmed in RESERVED_MODULE_ROOTS) {
            return "moduleRoot '$trimmed' 为系统或标准库保留名称，请换用其他模块根名"
        }
        return null
    }

    fun specsPrefix(moduleRoot: String): String = "src/$moduleRoot/Specs/"

    fun implPrefix(moduleRoot: String): String = "src/$moduleRoot/Impl/"

    fun umbrellaPath(moduleRoot: String): String = "src/$moduleRoot.lean"

    fun generatedPaths(moduleRoot: String): Set<String> = setOf(
        umbrellaPath(moduleRoot),
        "test/Test/AxiomAudit.lean",
    )

    fun isSpecsPath(path: String, moduleRoot: String): Boolean = path.startsWith(specsPrefix(moduleRoot))

    fun isImplPath(path: String, moduleRoot: String): Boolean = path.startsWith(implPrefix(moduleRoot))

    fun isTargetsPath(path: String): Boolean = path.startsWith(TARGETS_PREFIX)

    fun isInternalDepPath(rawPath: String): Boolean {
        val cleaned = rawPath.trim().removePrefix("./")
        return cleaned == INTERNAL_DEPS_DIR || cleaned.startsWith("$INTERNAL_DEPS_DIR/")
    }

    fun stripInternalRequires(lakefileToml: String): String {
        val withoutMarked = buildString {
            var skipping = false
            for (line in lakefileToml.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed == INTERNAL_DEPS_START_MARKER) {
                    skipping = true
                    continue
                }
                if (trimmed == INTERNAL_DEPS_END_MARKER) {
                    skipping = false
                    continue
                }
                if (!skipping) {
                    appendLine(line)
                }
            }
        }
        val filtered = LakefileToml.parseBlocks(withoutMarked).filterNot(LakefileToml::isInternalRequireBlock)
        return LakefileToml.renderBlocks(filtered)
    }

    fun syncInternalRequires(
        lakefileToml: String,
        internalDeps: List<InternalDepSpec>,
    ): String {
        val base = stripInternalRequires(lakefileToml).trimEnd()
        if (internalDeps.isEmpty()) {
            return "$base\n"
        }
        val sorted = internalDeps.distinctBy { it.projectId }.sortedBy { it.projectId.value }
        return buildString {
            append(base)
            append("\n\n")
            appendLine(INTERNAL_DEPS_START_MARKER)
            for (dep in sorted) {
                appendLine("[[require]]")
                appendLine("""name = "${dep.lakePackageName}"""")
                appendLine("""path = "$INTERNAL_DEPS_DIR/${dep.projectId.value}"""")
                appendLine()
            }
            appendLine(INTERNAL_DEPS_END_MARKER)
        }
    }

    fun buildExportedUpstreamLakefileToml(
        lakefileToml: String,
        moduleRoot: String,
        internalDeps: List<InternalDepSpec>,
    ): String {
        val cleaned = stripInternalRequires(lakefileToml)
        val blocks = LakefileToml.parseBlocks(cleaned)
        val kept = mutableListOf<LakefileToml.Block>()
        var hasModuleRootLib = false
        for (block in blocks) {
            if (block.header == null) {
                val rewritten = block.rawLines.map { line ->
                    if (LakefileToml.isDefaultTargetsLine(line)) """defaultTargets = ["$moduleRoot"]""" else line
                }
                kept.add(block.copy(rawLines = rewritten))
                continue
            }
            if (LakefileToml.isLeanLibHeader(block.normalizedHeader)) {
                val libName = LakefileToml.nameField(block.rawLines)
                if (libName == "Targets") continue
                if (libName == moduleRoot) hasModuleRootLib = true
            }
            kept.add(block)
        }
        if (!hasModuleRootLib) {
            kept.add(
                LakefileToml.Block(
                    header = "[[lean_lib]]",
                    normalizedHeader = "[[lean_lib]]",
                    rawLines = listOf("""name = "$moduleRoot"""", """srcDir = "src""""),
                )
            )
        }
        return syncInternalRequires(LakefileToml.renderBlocks(kept), internalDeps)
    }

    private val EXTERNAL_DEP_NAME_REGEX = Regex("^[A-Za-z][A-Za-z0-9_-]{0,63}$")
    private val EXTERNAL_DEP_REV_REGEX = Regex("^[A-Za-z0-9._/@+-]{1,128}$")
    private val EXTERNAL_DEP_SUBDIR_REGEX = Regex("^[A-Za-z0-9._/-]{1,128}$")
    private const val MAX_EXTERNAL_DEPS = 32

    fun validateExternalDependencies(
        rawDeps: List<ExternalLakeDependency>,
        lakePkgName: String,
    ): List<ExternalLakeDependency> {
        require(rawDeps.size <= MAX_EXTERNAL_DEPS) { "外部 Lean 依赖数量不能超过 $MAX_EXTERNAL_DEPS 个" }
        val seenNames = hashSetOf<String>()
        val normalized = mutableListOf<ExternalLakeDependency>()
        for (raw in rawDeps) {
            val name = raw.name.trim()
            require(EXTERNAL_DEP_NAME_REGEX.matches(name)) {
                "无效外部依赖包名 '$name'（仅允许字母开头，含字母/数字/_/-，长度 1..64）"
            }
            val lowerName = name.lowercase()
            require(lowerName != "targets" && lowerName != lakePkgName.lowercase()) {
                "外部依赖包名 '$name' 不能与项目自身包名或 Targets 冲突"
            }
            require(seenNames.add(lowerName)) { "存在重复的外部依赖包名: '$name'" }

            val git = raw.git.trim()
            require(git.isNotEmpty() && git.length <= 512 && git.startsWith("https://")) {
                "外部依赖 '$name' 的 Git 地址必须以 https:// 开头且长度不超过 512"
            }
            require(git.none { it.isWhitespace() || it == '"' || it == '\'' || it == '\\' || it.code < 0x20 }) {
                "外部依赖 '$name' 的 Git 地址包含非法字符"
            }
            val uri = runCatching { URI(git) }.getOrElse {
                throw IllegalArgumentException("外部依赖 '$name' 的 Git 地址不是合法 URI: $git")
            }
            require(uri.scheme == "https" && !uri.host.isNullOrBlank()) {
                "外部依赖 '$name' 的 Git 地址必须包含有效的 https 主机名"
            }

            val rev = raw.rev.trim()
            require(EXTERNAL_DEP_REV_REGEX.matches(rev) && !rev.startsWith("-") && ".." !in rev) {
                "外部依赖 '$name' 的版本 (rev) 无效: '$rev'"
            }

            val subDir = raw.subDir?.trim()?.takeIf { it.isNotEmpty() }?.let { rawSub ->
                require(EXTERNAL_DEP_SUBDIR_REGEX.matches(rawSub)) {
                    "外部依赖 '$name' 的子目录 (subDir) 包含非法字符: '$rawSub'"
                }
                runCatching { FileUtils.normalizeRelativePath(rawSub, allowEmpty = false) }.getOrElse {
                    throw IllegalArgumentException("外部依赖 '$name' 的子目录 (subDir) 无效: '$rawSub'")
                }
            }
            normalized.add(ExternalLakeDependency(name = name, git = git, rev = rev, subDir = subDir))
        }
        return normalized.sortedBy { it.name.lowercase() }
    }

    fun defaultLakefileToml(
        projectId: ProjectId,
        moduleRoot: String = defaultModuleRootFromSlug(projectId.value),
        externalDeps: List<ExternalLakeDependency> = emptyList(),
        internalDeps: List<InternalDepSpec> = emptyList(),
        externalEnvSnippet: String? = null,
    ): String {
        val pkgName = lakePackageName(projectId)
        val envSection = when {
            !externalEnvSnippet.isNullOrBlank() -> "\n\n${externalEnvSnippet.trim()}"
            externalDeps.isNotEmpty() -> buildString {
                val sorted = externalDeps.sortedBy { it.name.lowercase() }
                if (sorted.any { it.name.equals("mathlib", ignoreCase = true) }) {
                    append("\n\n[leanOptions]\npp.unicode.fun = true\nrelaxedAutoImplicit = false")
                }
                for (dep in sorted) {
                    append("\n\n[[require]]\n")
                    append("name = \"${dep.name}\"\n")
                    append("git = \"${dep.git}\"\n")
                    append("rev = \"${dep.rev}\"")
                    dep.subDir?.takeIf { it.isNotBlank() }?.let { append("\nsubDir = \"$it\"") }
                }
            }
            else -> ""
        }
        val base = """
            |name = "$pkgName"
            |version = "0.1.0"
            |defaultTargets = ["$moduleRoot"]$envSection
            |
            |[[lean_lib]]
            |name = "$moduleRoot"
            |srcDir = "src"
            |
            |[[lean_lib]]
            |name = "Targets"
            |srcDir = "src"
        """.trimMargin() + "\n"
        return syncInternalRequires(base, internalDeps)
    }

    fun defaultOverviewMarkdown(title: String, goal: String, moduleRoot: String): String =
        """
        |# $title
        |
        |## Formalization Goal
        |
        |$goal
        |
        |## Project Layout (Module Root: `$moduleRoot`)
        |
        |- `OVERVIEW.md`: High-level project overview and roadmap.
        |- `docs/`: Reference papers and mathematical notes (`docs/shared/` is writable by agents for sharing papers and reference notes).
        |- `src/$moduleRoot.lean`: Auto-generated umbrella module exporting `$moduleRoot.Specs.*` and `$moduleRoot.Impl.*`.
        |- `src/$moduleRoot/Specs/`: Shared formal definitions and interface specifications (immutable once published).
        |- `src/$moduleRoot/Impl/`: Implementation and proof modules owned by cards (strictly forbidden from importing `Targets.*`).
        |- `src/Targets/<CardCode>.lean`: Private per-card verification targets (never exported to downstream projects).
        |- `.deps/<upstream-slug>/`: Read-only view of pinned upstream project dependencies (`OVERVIEW.md` and exported `src/<UpstreamModuleRoot>/**`).
        |- `notes/<CardCode>.tex`: Per-card mathematical proof notes.
        |- `test/Test/AxiomAudit.lean`: Auto-generated explicit axiom audit script.
        |
        """.trimMargin()

    fun generateUmbrellaLean(moduleRoot: String, files: Map<String, FileEntry>): String {
        val specsPfx = specsPrefix(moduleRoot)
        val implPfx = implPrefix(moduleRoot)
        val specsMods = files.keys
            .filter { it.startsWith(specsPfx) && it.endsWith(".lean") }
            .map { toLeanModuleName("$moduleRoot.Specs", it, specsPfx) }
        val implMods = files.keys
            .filter { it.startsWith(implPfx) && it.endsWith(".lean") }
            .map { toLeanModuleName("$moduleRoot.Impl", it, implPfx) }
        val all = (specsMods + implMods).distinct().sorted()
        return buildString {
            appendLine("-- Auto-generated by Voirilean. Do not edit manually.")
            for (mod in all) {
                appendLine("import $mod")
            }
            if (all.isEmpty()) {
                appendLine("namespace $moduleRoot")
                appendLine("def voirileanModuleAnchor : Unit := ()")
                appendLine("end $moduleRoot")
            }
        }
    }

    private val validLeanIdentSegment = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

    fun isSafeLeanModulePath(relPath: String): Boolean {
        if (!relPath.endsWith(".lean")) return true
        return relPath.none { c ->
            c == '«' || c == '»' || c == '"' || c == '\'' || c == '\\' ||
                c.isWhitespace() || c.code < 0x20 || c.code == 0x7F
        }
    }

    private fun escapeLeanString(raw: String): String = buildString(raw.length + 4) {
        append('"')
        for (c in raw) {
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(c)
            }
        }
        append('"')
    }

    private fun leanNameExpr(segments: List<String>): String =
        "voirileanMkName [${segments.joinToString(", ") { escapeLeanString(it) }}]"

    fun toLeanModuleName(prefix: String, relPath: String, rootPrefix: String): String {
        require(isSafeLeanModulePath(relPath)) { "Illegal characters in Lean module path: $relPath" }
        val segments = relPath.removePrefix(rootPrefix).removeSuffix(".lean").split('/')
        val formatted = segments.joinToString(".") { seg ->
            if (validLeanIdentSegment.matches(seg)) seg else "«$seg»"
        }
        return "$prefix.$formatted"
    }

    fun generateAxiomAuditLean(
        moduleRoot: String,
        files: Map<String, FileEntry>,
        allowedAxioms: List<String>,
    ): String {
        val targetModules = files.keys
            .filter { it.startsWith(TARGETS_PREFIX) && it.endsWith(".lean") }
            .sorted()
            .map { relPath ->
                require(isSafeLeanModulePath(relPath)) { "Illegal characters in Lean target path: $relPath" }
                listOf("Targets") + relPath.removePrefix(TARGETS_PREFIX).removeSuffix(".lean").split('/')
            }
            .distinct()
        val importModulesList = listOf(listOf(moduleRoot)) + targetModules
        val allowedNames = allowedAxioms
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .map { it.split('.').filter { seg -> seg.isNotEmpty() } }
            .filter { it.isNotEmpty() }
        val escapedRoot = escapeLeanString(moduleRoot)
        val escapedRootDot = escapeLeanString("$moduleRoot.")
        return buildString {
            appendLine("-- Auto-generated by Voirilean. Do not edit manually.")
            appendLine("import Lean")
            appendLine()
            appendLine("open Lean")
            appendLine()
            appendLine("private def voirileanMkName (segs : List String) : Name :=")
            appendLine("  segs.foldl Name.str .anonymous")
            appendLine()
            appendLine("private def voirileanIsInternalModuloPrivate : Name → Bool")
            appendLine("  | n@(.str p s) => (s.startsWith \"_\" && n != privateHeader) || voirileanIsInternalModuloPrivate p")
            appendLine("  | .num p _ => voirileanIsInternalModuloPrivate p")
            appendLine("  | _ => false")
            appendLine()
            appendLine("private def voirileanIsProjectModule (modName : Name) : Bool :=")
            appendLine("  match modName.getRoot with")
            appendLine("  | .str .anonymous root =>")
            appendLine("    if root == $escapedRoot || root == \"Targets\" then")
            appendLine("      let s := modName.toString")
            appendLine("      s == $escapedRoot || s.startsWith $escapedRootDot || s.startsWith \"Targets.\"")
            appendLine("    else")
            appendLine("      false")
            appendLine("  | _ => false")
            appendLine()
            appendLine("private def voirileanAuditMain : IO Unit := do")
            appendLine("  initSearchPath (← findSysroot)")
            appendLine("  let imports : Array Import := #[")
            importModulesList.forEachIndexed { idx, segs ->
                val comma = if (idx + 1 < importModulesList.size) "," else ""
                appendLine("    { module := ${leanNameExpr(segs)} }$comma")
            }
            appendLine("  ]")
            appendLine("  let env ← importModules imports {} (trustLevel := 0)")
            if (allowedNames.isEmpty()) {
                appendLine("  let allowed : Array Name := #[]")
            } else {
                appendLine("  let allowed : Array Name := #[")
                allowedNames.forEachIndexed { idx, segs ->
                    val comma = if (idx + 1 < allowedNames.size) "," else ""
                    appendLine("    ${leanNameExpr(segs)}$comma")
                }
                appendLine("  ]")
            }
            appendLine("  let moduleNames := env.header.moduleNames")
            appendLine("  let moduleData := env.header.moduleData")
            appendLine("  let mut seen : NameHashSet := {}")
            appendLine("  let mut cleanVisited : NameSet := {}")
            appendLine("  let mut count : Nat := 0")
            appendLine("  let mut modIdx : Nat := 0")
            appendLine("  for modName in moduleNames do")
            appendLine("    let curIdx := modIdx")
            appendLine("    modIdx := modIdx + 1")
            appendLine("    if voirileanIsProjectModule modName then")
            appendLine("      let some md := moduleData[curIdx]? | continue")
            appendLine("      for cinfo in md.constants do")
            appendLine("        let name := cinfo.name")
            appendLine("        if seen.contains name then")
            appendLine("          continue")
            appendLine("        seen := seen.insert name")
            appendLine("        if cinfo.isUnsafe then")
            appendLine("          if voirileanIsInternalModuloPrivate name then")
            appendLine("            continue")
            appendLine("          else")
            appendLine("            throw <| IO.userError s!\"Unapproved unsafe declaration: {name}\"")
            appendLine("        count := count + 1")
            appendLine("        if cleanVisited.contains name then")
            appendLine("          continue")
            appendLine("        let (_, st) := (CollectAxioms.collect name).run env { visited := cleanVisited, axioms := #[] }")
            appendLine("        let bad := st.axioms.filter fun ax => !allowed.contains ax")
            appendLine("        unless bad.isEmpty do")
            appendLine("          let (_, fullSt) := (CollectAxioms.collect name).run env {}")
            appendLine("          let fullBad := fullSt.axioms.filter fun ax => !allowed.contains ax")
            appendLine("          throw <| IO.userError s!\"Unapproved axioms in {name}: {fullBad.toList}\"")
            appendLine("        cleanVisited := st.visited")
            appendLine("  if count == 0 then")
            appendLine("    throw <| IO.userError \"No project declarations were audited\"")
            appendLine("  IO.println s!\"Axiom audit passed: {count} declarations.\"")
            appendLine()
            appendLine("#eval voirileanAuditMain")
        }
    }

    fun regenerateImports(
        moduleRoot: String,
        files: MutableMap<String, FileEntry>,
        allowedAxioms: List<String>,
        sourceStore: SourceStore,
    ): Set<String> {
        val umbrellaText = generateUmbrellaLean(moduleRoot, files)
        val auditText = generateAxiomAuditLean(moduleRoot, files, allowedAxioms)
        files[umbrellaPath(moduleRoot)] = sourceStore.putObjectBytes(umbrellaText.toByteArray(Charsets.UTF_8))
        files["test/Test/AxiomAudit.lean"] = sourceStore.putObjectBytes(auditText.toByteArray(Charsets.UTF_8))
        return generatedPaths(moduleRoot)
    }
}
