package dev.voirilyn.voirilean.source

import dev.voirilyn.voirilean.dataClass.FileEntry
import dev.voirilyn.voirilean.dataClass.MODULE_ROOT_REGEX
import dev.voirilyn.voirilean.dataClass.ProjectId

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

    private val tomlHeaderLineRegex =
        Regex("""^(?:\[\[\s*[A-Za-z0-9_.-]+(?:\s*\.\s*[A-Za-z0-9_.-]+)*\s*]]|\[\s*[A-Za-z0-9_.-]+(?:\s*\.\s*[A-Za-z0-9_.-]+)*\s*])$""")
    private val tomlNameAssignRegex = Regex("""^name\s*=\s*(?:"([^"]+)"|'([^']+)')\s*$""")
    private val tomlPathAssignRegex = Regex("""^path\s*=\s*(?:"([^"]+)"|'([^']+)')\s*$""")
    private val tomlDefaultTargetsRegex = Regex("""^defaultTargets\s*=\s*.*$""")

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

    private data class RawTomlBlock(
        val header: String?,
        val normalizedHeader: String?,
        val rawLines: List<String>,
    )

    private fun parseRawTomlBlocks(toml: String): List<RawTomlBlock> {
        val blocks = mutableListOf<RawTomlBlock>()
        var currentHeader: String? = null
        var currentNormHeader: String? = null
        var currentLines = mutableListOf<String>()

        fun flush() {
            if (currentHeader != null || currentLines.isNotEmpty()) {
                blocks.add(RawTomlBlock(currentHeader, currentNormHeader, currentLines))
            }
            currentLines = mutableListOf()
        }

        for (rawLine in toml.lineSequence()) {
            val stripped = SourceStore.stripTomlLineComment(rawLine).trim()
            if (stripped.isNotEmpty() && tomlHeaderLineRegex.matches(stripped)) {
                flush()
                currentHeader = rawLine
                currentNormHeader = stripped.replace(Regex("""\s+"""), "")
            } else {
                currentLines.add(rawLine)
            }
        }
        flush()
        return blocks
    }

    private fun blockFieldValue(lines: List<String>, regex: Regex): String? {
        for (rawLine in lines) {
            val line = SourceStore.stripTomlLineComment(rawLine).trim()
            if (line.isEmpty()) continue
            val m = regex.matchEntire(line) ?: continue
            val value = (m.groupValues[1].ifBlank { m.groupValues[2] }).trim()
            if (value.isNotEmpty()) return value
        }
        return null
    }

    private fun isInternalRequireBlock(block: RawTomlBlock): Boolean {
        if (block.normalizedHeader != "[[require]]" && block.normalizedHeader != "[require]") return false
        val path = blockFieldValue(block.rawLines, tomlPathAssignRegex) ?: return false
        return isInternalDepPath(path)
    }

    private fun renderBlocks(blocks: List<RawTomlBlock>): String {
        val joined = buildString {
            for ((idx, block) in blocks.withIndex()) {
                if (block.header != null) {
                    if (isNotEmpty() && !endsWith("\n\n")) {
                        if (!endsWith("\n")) append('\n')
                        append('\n')
                    }
                    appendLine(block.header.trimEnd())
                }
                val trimmedBody = block.rawLines
                    .dropWhile { idx == 0 && block.header == null && it.isBlank() }
                    .dropLastWhile { it.isBlank() }
                for (line in trimmedBody) {
                    appendLine(line.trimEnd())
                }
            }
        }
        return joined.trimEnd() + "\n"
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
        val filtered = parseRawTomlBlocks(withoutMarked).filterNot(::isInternalRequireBlock)
        return renderBlocks(filtered)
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
        val blocks = parseRawTomlBlocks(cleaned)
        val kept = mutableListOf<RawTomlBlock>()
        var hasModuleRootLib = false
        for (block in blocks) {
            if (block.header == null) {
                val rewritten = block.rawLines.map { line ->
                    val stripped = SourceStore.stripTomlLineComment(line).trim()
                    if (tomlDefaultTargetsRegex.matches(stripped)) {
                        """defaultTargets = ["$moduleRoot"]"""
                    } else {
                        line
                    }
                }
                kept.add(block.copy(rawLines = rewritten))
                continue
            }
            if (block.normalizedHeader == "[[lean_lib]]" || block.normalizedHeader == "[lean_lib]") {
                val libName = blockFieldValue(block.rawLines, tomlNameAssignRegex)
                if (libName == "Targets") continue
                if (libName == moduleRoot) hasModuleRootLib = true
            }
            kept.add(block)
        }
        if (!hasModuleRootLib) {
            kept.add(
                RawTomlBlock(
                    header = "[[lean_lib]]",
                    normalizedHeader = "[[lean_lib]]",
                    rawLines = listOf("""name = "$moduleRoot"""", """srcDir = "src""""),
                )
            )
        }
        return syncInternalRequires(renderBlocks(kept), internalDeps)
    }

    @JvmOverloads
    fun defaultLakefileTomlForSlug(
        slug: String,
        moduleRoot: String = defaultModuleRootFromSlug(slug),
        useMathlib: Boolean = false,
        mathlibRev: String? = null,
    ): String = defaultLakefileToml(ProjectId(slug), moduleRoot, useMathlib, mathlibRev)

    @JvmOverloads
    fun defaultLakefileToml(
        projectId: ProjectId,
        moduleRoot: String = defaultModuleRootFromSlug(projectId.value),
        useMathlib: Boolean = false,
        mathlibRev: String? = null,
        internalDeps: List<InternalDepSpec> = emptyList(),
        externalEnvSnippet: String? = null,
    ): String {
        val pkgName = lakePackageName(projectId)
        val rev = mathlibRev?.trim()?.takeIf { it.isNotBlank() } ?: "v4.16.0"
        val envSection = when {
            !externalEnvSnippet.isNullOrBlank() -> "\n\n${externalEnvSnippet.trim()}"
            useMathlib -> """
                |
                |[leanOptions]
                |pp.unicode.fun = true
                |relaxedAutoImplicit = false
                |
                |[[require]]
                |name = "mathlib"
                |git = "https://github.com/leanprover-community/mathlib4.git"
                |rev = "$rev"
            """.trimMargin()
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

    /**
     * Validates a custom `lakefile.toml` against the Option B 2-library contract.
     * Returns a list of human-readable error strings (empty if valid).
     */
    fun validateCustomLakefileToml(lakefileToml: String, moduleRoot: String): List<String> {
        val errors = mutableListOf<String>()
        val tables = SourceStore.parseTomlTables(lakefileToml)

        val foundLibs = tables
            .filter { (header, _) -> header == "[[lean_lib]]" || header == "[lean_lib]" }
            .mapNotNull { (_, lines) -> blockFieldValue(lines, tomlNameAssignRegex) }
            .toSet()

        if (moduleRoot !in foundLibs) {
            errors.add("缺少必需的 [[lean_lib]] \"$moduleRoot\"")
        }
        if ("Targets" !in foundLibs) {
            errors.add("缺少必需的 [[lean_lib]] \"Targets\"")
        }

        val hasForbiddenInternalReq = tables
            .filter { (header, _) -> header == "[[require]]" || header == "[require]" }
            .any { (_, lines) ->
                val path = blockFieldValue(lines, tomlPathAssignRegex)
                path != null && isInternalDepPath(path)
            }
        if (hasForbiddenInternalReq) {
            errors.add("禁止手动声明指向 $INTERNAL_DEPS_DIR/ 的 [[require]]，请通过项目依赖配置添加上游项目")
        }
        return errors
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
