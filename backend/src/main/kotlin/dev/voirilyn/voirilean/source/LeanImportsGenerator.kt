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
    const val SPLIT_REDUCTION_AUDIT_MODULE = "Test/SplitReductionAudit.lean"
    const val SPLIT_REDUCTION_AUDIT_PATH = "test/$SPLIT_REDUCTION_AUDIT_MODULE"
    const val REFUTATION_MODULE_NAME = "__VoirileanRefutation"
    const val REFUTATION_MODULE_PATH = "src/Targets/$REFUTATION_MODULE_NAME.lean"
    const val REFUTATION_AUDIT_PATH = "test/Test/RefutationAudit.lean"
    val AUDIT_SCRIPT_PATHS: Set<String> = setOf("test/$AXIOM_AUDIT_MODULE", SPLIT_REDUCTION_AUDIT_PATH, REFUTATION_AUDIT_PATH)
    const val TARGETS_PREFIX = "src/Targets/"
    const val TARGETS_UMBRELLA_PATH = "src/Targets.lean"
    const val INTERNAL_DEPS_DIR = ".voirilean-deps"
    const val INTERNAL_DEPS_START_MARKER = "# BEGIN VOIRILEAN INTERNAL DEPS (managed by platform - do not edit)"
    const val INTERNAL_DEPS_END_MARKER = "# END VOIRILEAN INTERNAL DEPS"

    val RESERVED_MODULE_ROOTS: Set<String> = setOf(
        "Specs", "Impl", "Targets", "Main", "Test", "Lean", "Init", "Std", "Lake",
        "Mathlib", "Batteries", "Aesop", "Qq", "ProofWidgets", "ImportGraph", "Cli",
        "Plausible", "Archive", "Counterexamples",
    )

    val RESERVED_LAKE_PACKAGE_NAMES: Set<String> = setOf(
        "mathlib", "std", "batteries", "aesop", "qq", "proofwidgets", "importgraph", "cli", "plausible",
    )

    fun lakePackageName(projectId: ProjectId): String = lakePackageName(projectId.value)

    fun lakePackageName(slug: String): String = slug.replace('-', '_')

    fun defaultModuleRootFromSlug(slug: String): String {
        val parts = slug.trim().split(Regex("[-_]+")).filter { it.isNotBlank() }
        var candidate = parts.joinToString("") { part ->
            part.replaceFirstChar { ch -> ch.uppercaseChar() }
        }.filter { it.isLetterOrDigit() || it == '_' }
        if (candidate.isEmpty()) candidate = "Project"
        if (!candidate.first().isLetter()) candidate = "P$candidate"
        if (candidate.first().isLowerCase()) candidate = candidate.replaceFirstChar { it.uppercaseChar() }
        if (candidate.length < 2) candidate += "Lib"
        if (candidate.length > 48) candidate = candidate.take(48)
        if (candidate in RESERVED_MODULE_ROOTS) candidate = (candidate + "Proj").take(48)
        return candidate
    }

    /** Returns null if valid, otherwise a human-readable validation error message. */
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

    fun generatedPaths(moduleRoot: String): Set<String> = setOf(umbrellaPath(moduleRoot)) + AUDIT_SCRIPT_PATHS

    fun isInternalDepPath(rawPath: String): Boolean {
        val cleaned = rawPath.trim().removePrefix("./")
        return cleaned == INTERNAL_DEPS_DIR || cleaned.startsWith("$INTERNAL_DEPS_DIR/")
    }

    fun stripInternalRequires(lakefileToml: String): String {
        val withoutMarked = buildString {
            var skipping = false
            for (line in lakefileToml.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed == INTERNAL_DEPS_START_MARKER) { skipping = true; continue }
                if (trimmed == INTERNAL_DEPS_END_MARKER) { skipping = false; continue }
                if (!skipping) appendLine(line)
            }
        }
        return LakefileToml.renderBlocks(LakefileToml.parseBlocks(withoutMarked).filterNot(LakefileToml::isInternalRequireBlock))
    }

    fun syncInternalRequires(lakefileToml: String, internalDeps: List<InternalDepSpec>): String {
        val base = stripInternalRequires(lakefileToml).trimEnd()
        if (internalDeps.isEmpty()) return "$base\n"
        val sorted = internalDeps.distinctBy { it.projectId }.sortedBy { it.projectId.value }
        return buildString {
            append(base).append("\n\n").appendLine(INTERNAL_DEPS_START_MARKER)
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
        val blocks = LakefileToml.parseBlocks(stripInternalRequires(lakefileToml))
        val kept = mutableListOf<LakefileToml.Block>()
        var hasModuleRootLib = false
        for (block in blocks) {
            if (block.header == null) {
                kept.add(block.copy(rawLines = block.rawLines.map { line ->
                    if (LakefileToml.isDefaultTargetsLine(line)) """defaultTargets = ["$moduleRoot"]""" else line
                }))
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

    fun validateHttpsGitUrl(rawUrl: String, label: String, forbidUserInfo: Boolean = false): String {
        val url = rawUrl.trim()
        require(url.isNotEmpty() && url.length <= 512 && url.startsWith("https://")) {
            "$label 的 Git 地址必须以 https:// 开头且长度不超过 512"
        }
        require(url.none { it.isWhitespace() || it == '"' || it == '\'' || it == '\\' || it.code < 0x20 }) {
            "$label 的 Git 地址包含非法字符"
        }
        val uri = runCatching { URI(url) }.getOrElse {
            throw IllegalArgumentException("$label 的 Git 地址不是合法 URI: $url")
        }
        require(uri.scheme == "https" && !uri.host.isNullOrBlank()) {
            "$label 的 Git 地址必须包含有效的 https 主机名"
        }
        if (forbidUserInfo) {
            require(uri.userInfo == null) { "$label URL 禁止内嵌用户名/密码，请使用独立凭据栏位" }
        }
        return url
    }

    fun validateExternalDependencies(
        rawDeps: List<ExternalLakeDependency>,
        lakePkgName: String,
    ): List<ExternalLakeDependency> {
        require(rawDeps.size <= MAX_EXTERNAL_DEPS) { "外部 Lean 依赖数量不能超过 $MAX_EXTERNAL_DEPS 个" }
        val seenNames = hashSetOf<String>()
        return rawDeps.map { raw ->
            val name = raw.name.trim()
            require(EXTERNAL_DEP_NAME_REGEX.matches(name)) {
                "无效外部依赖包名 '$name'（仅允许字母开头，含字母/数字/_/-，长度 1..64）"
            }
            val lowerName = name.lowercase()
            require(lowerName != "targets" && lowerName != lakePkgName.lowercase()) {
                "外部依赖包名 '$name' 不能与项目自身包名或 Targets 冲突"
            }
            require(seenNames.add(lowerName)) { "存在重复的外部依赖包名: '$name'" }

            val git = validateHttpsGitUrl(raw.git, "外部依赖 '$name'")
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
            ExternalLakeDependency(name = name, git = git, rev = rev, subDir = subDir)
        }.sortedBy { it.name.lowercase() }
    }

    fun defaultLakefileToml(
        projectId: ProjectId,
        moduleRoot: String = defaultModuleRootFromSlug(projectId.value),
        externalDeps: List<ExternalLakeDependency> = emptyList(),
        internalDeps: List<InternalDepSpec> = emptyList(),
    ): String {
        val pkgName = lakePackageName(projectId)
        val requiresSection = if (externalDeps.isEmpty()) "" else buildString {
            for (dep in externalDeps.sortedBy { it.name.lowercase() }) {
                append("\n\n[[require]]\nname = \"${dep.name}\"\ngit = \"${dep.git}\"\nrev = \"${dep.rev}\"")
                dep.subDir?.takeIf { it.isNotBlank() }?.let { append("\nsubDir = \"$it\"") }
            }
        }
        val base = """
            |name = "$pkgName"
            |version = "0.1.0"
            |defaultTargets = ["$moduleRoot"]
            |allowNonModules = true
            |
            |[leanOptions]
            |pp.unicode.fun = true
            |autoImplicit = false$requiresSection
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
        val prefixes = listOf(specsPrefix(moduleRoot) to "$moduleRoot.Specs", implPrefix(moduleRoot) to "$moduleRoot.Impl")
        val all = prefixes.flatMap { (pfx, modPrefix) ->
            files.keys.filter { it.startsWith(pfx) && it.endsWith(".lean") }.map { toLeanModuleName(modPrefix, it, pfx) }
        }.distinct().sorted()
        return buildString {
            appendLine("-- Auto-generated by Voirilean. Do not edit manually.")
            if (all.isEmpty()) {
                appendLine("namespace $moduleRoot")
                appendLine("def voirileanModuleAnchor : Unit := ()")
                appendLine("end $moduleRoot")
            } else {
                all.forEach { appendLine("import $it") }
            }
        }
    }

    fun generateTargetsUmbrellaLean(paths: Collection<String>): String? {
        val mods = paths
            .filter { it.startsWith(TARGETS_PREFIX) && it.endsWith(".lean") }
            .sorted()
            .map { toLeanModuleName("Targets", it, TARGETS_PREFIX) }
            .distinct()
        if (mods.isEmpty()) return null
        return buildString {
            appendLine("-- Auto-generated by Voirilean. Do not edit manually.")
            mods.forEach { appendLine("import $it") }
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

    private fun escapeLeanString(raw: String): String =
        "\"" + raw.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\""

    private fun leanNameExpr(segments: List<String>): String =
        "voirileanMkName [${segments.joinToString(", ") { escapeLeanString(it) }}]"

    private fun formatLeanModuleSegments(segments: List<String>): String =
        segments.joinToString(".") { seg ->
            require(isSafeLeanModulePath("$seg.lean")) { "Illegal characters in Lean module segment: $seg" }
            if (validLeanIdentSegment.matches(seg)) seg else "«$seg»"
        }

    private fun leanImportHeaderLiteral(modules: List<List<String>>): String =
        escapeLeanString(modules.distinct().joinToString("\n") { "import ${formatLeanModuleSegments(it)}" } + "\n")

    fun toLeanModuleName(prefix: String, relPath: String, rootPrefix: String): String {
        require(isSafeLeanModulePath(relPath)) { "Illegal characters in Lean module path: $relPath" }
        return "$prefix.${formatLeanModuleSegments(relPath.removePrefix(rootPrefix).removeSuffix(".lean").split('/'))}"
    }

    private fun leanAuditCommonHeader(): String = """
-- Auto-generated by Voirilean. Do not edit manually.
import Lean

open Lean

private def voirileanMkName (segs : List String) : Name :=
  segs.foldl Name.str .anonymous

private def voirileanIsInternalModuloPrivate : Name → Bool
  | n@(.str p s) => (s.startsWith "_" && n != privateHeader) || voirileanIsInternalModuloPrivate p
  | .num p _ => voirileanIsInternalModuloPrivate p
  | _ => false
""".trimStart('\n')

    private fun leanAuditPreamble(moduleRoot: String): String {
        val escapedRoot = escapeLeanString(moduleRoot)
        return leanAuditCommonHeader() + """

private def voirileanIsProjectModule (modName : Name) : Bool :=
  match modName.getRoot with
  | .str .anonymous root => root == $escapedRoot || root == "Targets"
  | _ => false

private def voirileanCheckAxioms (env : Environment) (allowed : NameHashSet) (cleanVisited : NameHashSet) (root : Name) : IO NameHashSet := do
  if cleanVisited.contains root then return cleanVisited
  let mut vis := cleanVisited
  let mut stk : Array Name := #[root]
  let mut bad : Array Name := #[]
  while !stk.isEmpty do
    let cur := stk.back!; stk := stk.pop
    if vis.contains cur then continue
    vis := vis.insert cur
    match env.find? cur with
    | some (.axiomInfo _)  => unless allowed.contains cur do bad := bad.push cur
    | some (.defnInfo v)   =>
      for d in v.type.getUsedConstants do if !vis.contains d then stk := stk.push d
      for d in v.value.getUsedConstants do if !vis.contains d then stk := stk.push d
    | some (.thmInfo v)    =>
      for d in v.type.getUsedConstants do if !vis.contains d then stk := stk.push d
      for d in v.value.getUsedConstants do if !vis.contains d then stk := stk.push d
    | some (.opaqueInfo v) =>
      for d in v.type.getUsedConstants do if !vis.contains d then stk := stk.push d
      for d in v.value.getUsedConstants do if !vis.contains d then stk := stk.push d
    | some (.ctorInfo v)   => for d in v.type.getUsedConstants do if !vis.contains d then stk := stk.push d
    | some (.recInfo v)    => for d in v.type.getUsedConstants do if !vis.contains d then stk := stk.push d
    | some (.inductInfo v) =>
      for d in v.type.getUsedConstants do if !vis.contains d then stk := stk.push d
      for d in v.ctors do if !vis.contains d then stk := stk.push d
    | _                    => pure ()
  unless bad.isEmpty do
    throw <| IO.userError s!"Unapproved axioms in {root}: {bad.toList}"
  return vis
""".trimStart('\n')
    }

    private fun leanArrayBlock(varName: String, elemType: String, items: List<String>): String =
        if (items.isEmpty()) "  let $varName : Array $elemType := #[]"
        else "  let $varName : Array $elemType := #[\n" + items.joinToString(",\n") { "    $it" } + "\n  ]"

    private fun leanAllowedSetBlock(allowedAxioms: List<String>, varName: String = "allowed"): String {
        val exprs = allowedAxioms.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            .map { it.split('.').filter(String::isNotEmpty) }.filter { it.isNotEmpty() }.map(::leanNameExpr)
        return if (exprs.isEmpty()) "  let $varName : NameHashSet := {}"
        else "  let $varName : NameHashSet := (#[${exprs.joinToString(", ")}]).foldl (·.insert ·) {}"
    }

    /** External non-unsafe axioms & safe wrappers in Lean 4 / Mathlib that bypass soundness. */
    private val DEFAULT_FORBIDDEN_AXIOM_CONSTS = listOf(
        "sorryAx", "Lean.ofReduceBool", "Lean.ofReduceNat", "Lean.trustCompiler", "Lean.reduceBool", "Lean.reduceNat",
    )

    /**
     * Generates an incremental `.olean` axiom audit script using `Lean.readModuleData` + `Expr.foldConsts`
     * + `CompactedRegion.free` over only dirty modules, avoiding full `importModules` of Mathlib/project trees.
     */
    fun generateIncrementalAxiomAuditLean(oleanPaths: List<String>, allowedAxioms: List<String>): String {
        val allowedSet = allowedAxioms.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val forbidden = DEFAULT_FORBIDDEN_AXIOM_CONSTS.filterNot { it in allowedSet }
        val pathsBlock = leanArrayBlock("paths", "System.FilePath", oleanPaths.map { "System.FilePath.mk ${escapeLeanString(it)}" })
        val allowedBlock = leanAllowedSetBlock(allowedAxioms, "allowed")
        val forbiddenBlock = leanAllowedSetBlock(forbidden, "forbidden")
        return leanAuditCommonHeader() + """

private def voirileanFindForbidden (forbidden : NameHashSet) (e : Expr) : Option Name :=
  e.foldConsts none fun c acc => if acc.isSome then acc else if forbidden.contains c then some c else none

private def voirileanAuditOleanData (md : ModuleData) (allowed forbidden : NameHashSet) : Except String Nat := Id.run do
  let mut count : Nat := 0
  for cinfo in md.constants do
    let name := cinfo.name
    if cinfo.isUnsafe then
      if voirileanIsInternalModuloPrivate name then continue
      else return .error s!"Unapproved unsafe declaration: {name}"
    if let .axiomInfo _ := cinfo then
      unless allowed.contains name do return .error s!"Unapproved axiom declaration: {name}"
    if let some bad := voirileanFindForbidden forbidden cinfo.type then
      return .error s!"Unapproved constant {bad} in type of {name}"
    if let some val := cinfo.value? (allowOpaque := true) then
      if let some bad := voirileanFindForbidden forbidden val then
        return .error s!"Unapproved constant {bad} in value of {name}"
    count := count + 1
  return .ok count

private unsafe def voirileanIncrementalAuditMain : IO Unit := do
$pathsBlock
  if paths.isEmpty then throw <| IO.userError "No dirty .olean modules to audit"
$allowedBlock
$forbiddenBlock
  let mut total : Nat := 0
  for p in paths do
    unless ← p.pathExists do throw <| IO.userError s!"Missing compiled .olean for dirty module: {p}"
    let (md, region) ← readModuleData p
    let res := voirileanAuditOleanData md allowed forbidden
    region.free
    match res with
    | .error msg => throw <| IO.userError msg
    | .ok n => total := total + n
  if total == 0 then throw <| IO.userError "No project declarations were audited"
  IO.println s!"Axiom audit passed: {total} declarations."

#eval voirileanIncrementalAuditMain
"""
    }

    fun generateAxiomAuditLean(
        moduleRoot: String,
        files: Map<String, FileEntry>,
        allowedAxioms: List<String>,
    ): String {
        val targetPaths = files.keys.filter { it.startsWith(TARGETS_PREFIX) && it.endsWith(".lean") }
        targetPaths.forEach { require(isSafeLeanModulePath(it)) { "Illegal characters in Lean target path: $it" } }
        val rootImports = buildList {
            add(listOf(moduleRoot))
            if (targetPaths.isNotEmpty()) add(listOf("Targets"))
        }
        val importsBlock = rootImports.joinToString(",\n") { "    { module := ${leanNameExpr(it)} }" }
        val allowedBlock = leanAllowedSetBlock(allowedAxioms)
        return leanAuditPreamble(moduleRoot) + """

private def voirileanAuditMain : IO Unit := do
  initSearchPath (← findSysroot)
  let imports : Array Import := #[
$importsBlock
  ]
  let env ← importModules imports {} (trustLevel := 0)
$allowedBlock
  let mut seen : NameHashSet := {}
  let mut cleanVisited : NameHashSet := {}
  let mut count : Nat := 0
  let mut modIdx : Nat := 0
  for modName in env.header.moduleNames do
    let curIdx := modIdx; modIdx := modIdx + 1
    if voirileanIsProjectModule modName then
      let some md := env.header.moduleData[curIdx]? | continue
      for cinfo in md.constants do
        let name := cinfo.name
        if seen.contains name then continue
        seen := seen.insert name
        if cinfo.isUnsafe then
          if voirileanIsInternalModuloPrivate name then continue
          else throw <| IO.userError s!"Unapproved unsafe declaration: {name}"
        count := count + 1
        cleanVisited ← voirileanCheckAxioms env allowed cleanVisited name
  if count == 0 then throw <| IO.userError "No project declarations were audited"
  IO.println s!"Axiom audit passed: {count} declarations."

#eval voirileanAuditMain
"""
    }

    private fun leanModuleNameSegments(prefixSegments: List<String>, relPath: String, rootPrefix: String): List<String> {
        require(isSafeLeanModulePath(relPath)) { "Illegal characters in Lean module path: $relPath" }
        return prefixSegments + relPath.removePrefix(rootPrefix).removeSuffix(".lean").split('/')
    }

    private fun stubPathsToModExprs(moduleRoot: String, stubPaths: List<String>): List<String> {
        val implPfx = implPrefix(moduleRoot); val specsPfx = specsPrefix(moduleRoot)
        return stubPaths.mapNotNull { p ->
            when {
                p.startsWith(implPfx) && p.endsWith(".lean") -> leanNameExpr(leanModuleNameSegments(listOf(moduleRoot, "Impl"), p, implPfx))
                p.startsWith(specsPfx) && p.endsWith(".lean") -> leanNameExpr(leanModuleNameSegments(listOf(moduleRoot, "Specs"), p, specsPfx))
                else -> null
            }
        }.distinct().sorted()
    }

    private fun leanModuleMapAndStubGuardHelpers(): String = """
private unsafe def voirileanLoadEnv (headerSrc : String) : IO Environment := do
  initSearchPath (← findSysroot)
  enableInitializersExecution
  let hctx := Parser.mkInputContext headerSrc "<audit-header>"
  let (header, _, msgs0) ← Parser.parseHeader hctx
  let (env, msgs1) ← Elab.processHeader header {} msgs0 hctx (trustLevel := 0)
  if msgs1.hasErrors then
    let mut err := "Failed to import audit modules:"
    for m in msgs1.toList do
      if m.severity == .error then err := err ++ "\n" ++ (← m.toString)
    throw <| IO.userError err
  return env

private def voirileanIndexProjectModules (env : Environment) : NameMap Name × NameMap (Array ConstantInfo) := Id.run do
  let mut constToMod : NameMap Name := {}; let mut modToConsts : NameMap (Array ConstantInfo) := {}; let mut idx : Nat := 0
  for modName in env.header.moduleNames do
    let curIdx := idx; idx := idx + 1
    if voirileanIsProjectModule modName then
      let some md := env.header.moduleData[curIdx]? | continue
      modToConsts := modToConsts.insert modName md.constants
      for ci in md.constants do constToMod := constToMod.insert ci.name modName
  return (constToMod, modToConsts)

private def voirileanValueHasSorry (ci : ConstantInfo) : Bool :=
  (ci.value? (allowOpaque := true)).map (·.getUsedConstantsAsSet.contains ``sorryAx) |>.getD false

private def voirileanCheckTargetTypeNoStubDef (env : Environment) (constToMod : NameMap Name) (allStubMods : Array Name) (tMod : Name) (tCi : ConstantInfo) : IO Unit := do
  let mut tVis : NameSet := {}; let mut tStk : Array Name := #[]
  for dep in tCi.type.getUsedConstantsAsSet do tStk := tStk.push dep
  while !tStk.isEmpty do
    let d := tStk.back!; tStk := tStk.pop
    if tVis.contains d then continue
    tVis := tVis.insert d
    let some dMod := constToMod.find? d | continue
    let some dCi := env.find? d | continue
    let dHasSorry := voirileanValueHasSorry dCi
    if allStubMods.contains dMod && !dHasSorry then
      throw <| IO.userError s!"Target contract {tCi.name} (in {tMod}) type must not reference non-sorry declaration from ephemeral stub module {dMod}: {d}"
    for dep in (if dHasSorry then dCi.type.getUsedConstantsAsSet else dCi.getUsedConstantsAsSet) do
      if !tVis.contains dep then tStk := tStk.push dep
"""

    /** Generates the Lean 4 kernel (`trustLevel := 0`) Proof-Carrying Split audit script. */
    fun generateSplitReductionAuditLean(
        moduleRoot: String,
        parentCardCode: String,
        reductionPaths: List<String>,
        stubPathToTargetCodes: Map<String, List<String>>,
        allowedAxioms: List<String>,
        allStubPaths: List<String> = stubPathToTargetCodes.keys.toList(),
        newChildTargetCodes: List<String> = stubPathToTargetCodes.values.flatten().distinct(),
        existingTargets: List<Pair<String, String>> = emptyList(),
    ): String {
        val implPfx = implPrefix(moduleRoot)
        val parentTargetSegs = listOf("Targets", parentCardCode)
        val allTargetCodes = (newChildTargetCodes + stubPathToTargetCodes.values.flatten()).distinct().sorted()
        val importHeaderLiteral = leanImportHeaderLiteral(listOf(listOf(moduleRoot), parentTargetSegs) + allTargetCodes.map { listOf("Targets", it) })
        val allowedBlock = leanAllowedSetBlock(allowedAxioms)
        val reductionModsBlock = leanArrayBlock(
            "reductionMods", "Name",
            reductionPaths.filter { it.startsWith(implPfx) && it.endsWith(".lean") }.distinct().sorted()
                .map { leanNameExpr(leanModuleNameSegments(listOf(moduleRoot, "Impl"), it, implPfx)) },
        )
        val allStubModsBlock = leanArrayBlock("allStubMods", "Name", stubPathsToModExprs(moduleRoot, allStubPaths))
        val allTargetModsBlock = leanArrayBlock("allTargetMods", "Name", allTargetCodes.map { leanNameExpr(listOf("Targets", it)) })
        val newChildTargetModsBlock = leanArrayBlock("newChildTargetMods", "Name", newChildTargetCodes.distinct().sorted().map { leanNameExpr(listOf("Targets", it)) })
        val existingTargetsBlock = leanArrayBlock(
            "existingTargets", "(String × String)",
            existingTargets.map { (code, src) -> "(${escapeLeanString(code)}, ${escapeLeanString(src)})" },
        )
        val stubPairsBlock = leanArrayBlock(
            "stubPairs", "(Name × Array Name)",
            stubPathToTargetCodes.entries.filter { (p, t) -> p.startsWith(implPfx) && p.endsWith(".lean") && t.isNotEmpty() }
                .sortedBy { it.key }.map { (stubPath, codes) ->
                    val stubExpr = leanNameExpr(leanModuleNameSegments(listOf(moduleRoot, "Impl"), stubPath, implPfx))
                    val targetArr = codes.distinct().sorted().joinToString(", ") { leanNameExpr(listOf("Targets", it)) }
                    "($stubExpr, #[$targetArr])"
                },
        )

        return leanAuditPreamble(moduleRoot) + leanModuleMapAndStubGuardHelpers() + """

private def voirileanTypesDefEq (env : Environment) (a b : ConstantInfo) : IO Bool := do
  if a.levelParams.length != b.levelParams.length then return false
  let bType := b.type.instantiateLevelParams b.levelParams (a.levelParams.map Level.param)
  let ((ok, _), _) ← ((Meta.isDefEq a.type bType).run {} {}).toIO { fileName := "<split-audit>", fileMap := default } { env := env }
  return ok

private def voirileanKeyDecls (decls : Array ConstantInfo) : Array ConstantInfo :=
  let thms := decls.filter fun ci => match ci with | .thmInfo _ => true | _ => false
  if thms.isEmpty then decls else thms

private def voirileanCoversAll (env : Environment) (refDecls targetDecls : Array ConstantInfo) : IO Bool := do
  if refDecls.isEmpty then return false
  for rCi in refDecls do
    if !(← targetDecls.anyM (voirileanTypesDefEq env rCi ·)) then return false
  return true

private partial def voirileanFindDeclVal : Syntax → Option Syntax
  | stx@(.node _ k args) => if k == ``Parser.Command.declValSimple then some stx else args.findSome? voirileanFindDeclVal
  | _ => none

private partial def voirileanIsPropDecl : Syntax → Bool
  | .node _ k args => k == ``Parser.Command.theorem || k.toString.endsWith ".lemma" || args.any voirileanIsPropDecl
  | _ => false

private partial def voirileanRewriteDecl (sorryVal : Syntax) (pfx : String) (stx : Syntax) : Syntax :=
  let kind := stx.getKind
  if kind == ``Parser.Command.declValSimple || kind == ``Parser.Command.declValEqns then sorryVal
  else if kind == ``Parser.Command.declId then
    let args := stx.getArgs
    if args.size >= 1 then
      if let .ident info raw n preres := args[0]! then
        let newName := match n with | .str p s => Name.str p (pfx ++ s) | other => Name.mkSimple (pfx ++ other.toString)
        stx.setArg 0 (.ident info raw newName preres)
      else stx
    else stx
  else match stx with
    | .node info k args => .node info k (args.map (voirileanRewriteDecl sorryVal pfx))
    | other => other

private def voirileanElabTargetDecls (env : Environment) (sorryVal : Syntax) (tag rawSrc : String) : IO (Environment × Array ConstantInfo) := do
  let body := String.intercalate "\n" ((rawSrc.splitOn "\n").filter fun l => !(List.isPrefixOf "import ".toList (l.toList.dropWhile Char.isWhitespace)))
  let ictx := Parser.mkInputContext body s!"<existing:{tag}>"
  let pfx := s!"vlDup{tag}_"
  let runCmd (c : Syntax) (s0 : Elab.Command.State) : IO (Option Elab.Command.State) := do
    let fSt : Elab.Frontend.State := { commandState := { s0 with messages := {} }, parserState := {}, cmdPos := 0 }
    match ← (((Elab.Frontend.runCommandElabM (Elab.Command.elabCommand c)).run { inputCtx := ictx }).run fSt).toBaseIO with
    | .ok (_, fs1) => return if fs1.commandState.messages.hasErrors then none else some fs1.commandState
    | .error _ => return none
  let mut st := Elab.Command.mkState env {} {}
  let mut pstate : Parser.ModuleParserState := {}
  let mut propFailed := false
  for _ in [0:256] do
    let (cmd, pstate', msgs) := Parser.parseCommand ictx ({ env := st.env, options := {} } : Parser.ParserModuleContext) pstate {}
    pstate := pstate'
    if msgs.hasErrors || Parser.isTerminalCommand cmd then break
    let isProp := voirileanIsPropDecl cmd
    match ← runCmd (if isProp then voirileanRewriteDecl sorryVal pfx cmd else cmd) st with
    | some s1 => st := s1
    | none =>
      if isProp then propFailed := true
      else if let some s2 ← runCmd (voirileanRewriteDecl sorryVal pfx cmd) st then st := s2
  if propFailed then return (env, #[])
  let mut out : Array ConstantInfo := #[]
  for (n, ci) in st.env.constants.map₂.toList do
    if !env.contains n && !voirileanIsInternalModuloPrivate n && !ci.isUnsafe then out := out.push ci
  return (st.env, voirileanKeyDecls out)

private def voirileanTransitivelyUses (env : Environment) (root target : Name) : Bool := Id.run do
  let mut visited : NameSet := {}; let mut stack : Array Name := #[root]
  while !stack.isEmpty do
    let cur := stack.back!; stack := stack.pop
    if visited.contains cur then continue
    visited := visited.insert cur
    let some ci := env.find? cur | continue
    let used := ci.getUsedConstantsAsSet
    if used.contains target then return true
    for dep in used do if !visited.contains dep then stack := stack.push dep
  return false

private unsafe def voirileanSplitAuditMain : IO Unit := do
  let env ← voirileanLoadEnv $importHeaderLiteral
$allowedBlock
$reductionModsBlock
$allStubModsBlock
$allTargetModsBlock
$newChildTargetModsBlock
$existingTargetsBlock
$stubPairsBlock
  let parentTargetMod : Name := ${leanNameExpr(parentTargetSegs)}
  let (constToMod, modToConsts) := voirileanIndexProjectModules env
  let stubModToTargets : NameMap (Array Name) := stubPairs.foldl (fun m (k, v) => m.insert k v) {}

  for rMod in reductionMods do
    let some consts := modToConsts.find? rMod | throw <| IO.userError s!"Reduction module not loaded: {rMod}"
    for ci in consts do
      if ci.isUnsafe then if voirileanIsInternalModuloPrivate ci.name then continue else throw <| IO.userError s!"Unapproved unsafe declaration in reduction module {rMod}: {ci.name}"
      if let .axiomInfo _ := ci then unless allowed.contains ci.name do throw <| IO.userError s!"Unapproved axiom in reduction module {rMod}: {ci.name}"
      if ci.type.getUsedConstantsAsSet.contains ``sorryAx || voirileanValueHasSorry ci then
        throw <| IO.userError s!"Forbidden sorry in reduction module {rMod}: {ci.name}"

  for tMod in allTargetMods do
    let some tConsts := modToConsts.find? tMod | continue
    for tCi in tConsts do
      if !voirileanIsInternalModuloPrivate tCi.name then
        voirileanCheckTargetTypeNoStubDef env constToMod allStubMods tMod tCi

  let some parentConsts := modToConsts.find? parentTargetMod | throw <| IO.userError s!"Parent target module not loaded: {parentTargetMod}"
  let parentKeyDecls := voirileanKeyDecls (parentConsts.filter fun ci => !voirileanIsInternalModuloPrivate ci.name && !ci.isUnsafe)
  let mut newChildEntries : Array (Name × Array ConstantInfo) := #[]
  for cMod in newChildTargetMods do
    let some cConsts := modToConsts.find? cMod | throw <| IO.userError s!"Child target module not loaded: {cMod}"
    newChildEntries := newChildEntries.push (cMod, cConsts.filter fun ci => !voirileanIsInternalModuloPrivate ci.name && !ci.isUnsafe)
  let checkNoDup (checkEnv : Environment) (refCode : String) (refKeyDecls : Array ConstantInfo) : IO Unit := do
    for (cMod, cDecls) in newChildEntries do
      if ← voirileanCoversAll checkEnv refKeyDecls cDecls then
        throw <| IO.userError s!"Child target {cMod} duplicates existing uncompleted target Targets.{refCode} (isDefEq; trivial wrapper, cyclic decomposition, or duplicate card forbidden)"
  checkNoDup env ${escapeLeanString(parentCardCode)} parentKeyDecls
  if !existingTargets.isEmpty then
    let tmplCtx := Parser.mkInputContext "theorem _vl_t : True := sorry\n" "<tmpl>"
    let (tmplCmd, _, _) := Parser.parseCommand tmplCtx ({ env := env, options := {} } : Parser.ParserModuleContext) {} {}
    if let some sorryVal := voirileanFindDeclVal tmplCmd then
      let mut eIdx : Nat := 0
      for (code, rawSrc) in existingTargets do
        eIdx := eIdx + 1
        let (candEnv, candKeyDecls) ← voirileanElabTargetDecls env sorryVal (toString eIdx) rawSrc
        if !candKeyDecls.isEmpty then checkNoDup candEnv code candKeyDecls

  let mut stack : Array Name := #[]; let mut parentDeclCount : Nat := 0
  for ci in parentConsts do
    if !voirileanIsInternalModuloPrivate ci.name then parentDeclCount := parentDeclCount + 1
    stack := stack.push ci.name
  if parentDeclCount == 0 then throw <| IO.userError s!"No parent target declarations found in {parentTargetMod}"

  let mut visited : NameSet := {}; let mut cleanVisited : NameHashSet := {}
  while !stack.isEmpty do
    let cur := stack.back!; stack := stack.pop
    if visited.contains cur then continue
    visited := visited.insert cur
    let some ci := env.find? cur | continue
    if ci.isUnsafe then if voirileanIsInternalModuloPrivate ci.name then continue else throw <| IO.userError s!"Parent target transitively depends on unsafe declaration: {ci.name}"
    if let .axiomInfo _ := ci then
      if ci.name != ``sorryAx && !allowed.contains ci.name then throw <| IO.userError s!"Parent target transitively depends on unapproved axiom: {ci.name}"
      continue
    let some ownerMod := constToMod.find? ci.name | do
      cleanVisited ← voirileanCheckAxioms env allowed cleanVisited ci.name; continue
    if ci.type.getUsedConstantsAsSet.contains ``sorryAx then throw <| IO.userError s!"Forbidden sorry in declaration type: {ci.name}"
    if voirileanValueHasSorry ci then
      let some targetMods := stubModToTargets.find? ownerMod | throw <| IO.userError s!"Forbidden sorry in non-stub module {ownerMod}: {ci.name}"
      let mut matched := false
      for tMod in targetMods do
        if matched then break
        let some tConsts := modToConsts.find? tMod | continue
        for tCi in tConsts do
          if voirileanIsInternalModuloPrivate tCi.name || tCi.isUnsafe || tCi.type.getUsedConstantsAsSet.contains ``sorryAx then continue
          let kindOk := match ci, tCi with | .thmInfo _, .thmInfo _ => true | .defnInfo _, .defnInfo _ => voirileanTransitivelyUses env tCi.name ci.name | _, _ => false
          if kindOk && (← voirileanTypesDefEq env ci tCi) then matched := true; break
      unless matched do throw <| IO.userError s!"Sorry stub {ci.name} (in {ownerMod}) does not match any bound child target contract in {targetMods.toList}"
      for dep in ci.type.getUsedConstantsAsSet do if !visited.contains dep then stack := stack.push dep
      continue
    if allStubMods.contains ownerMod then
      throw <| IO.userError s!"Forbidden non-sorry declaration from ephemeral stub module {ownerMod}: {ci.name}"
    for dep in ci.getUsedConstantsAsSet do if !visited.contains dep then stack := stack.push dep

  IO.println s!"Split reduction audit passed: {parentDeclCount} parent declarations."

#eval voirileanSplitAuditMain
"""
    }

    /** Generates the Lean 4 kernel (`trustLevel := 0`) Proof-Carrying Refutation (`Target -> False`) audit script. */
    fun generateRefutationAuditLean(moduleRoot: String, targetCardCode: String, stubPaths: List<String>, allowedAxioms: List<String>): String {
        val targetModExpr = leanNameExpr(listOf("Targets", targetCardCode))
        val refuteModExpr = leanNameExpr(listOf("Targets", REFUTATION_MODULE_NAME))
        val importHeaderLiteral = leanImportHeaderLiteral(listOf(listOf(moduleRoot), listOf("Targets", targetCardCode), listOf("Targets", REFUTATION_MODULE_NAME)))
        val allowedBlock = leanAllowedSetBlock(allowedAxioms)
        val allStubModsBlock = leanArrayBlock("allStubMods", "Name", stubPathsToModExprs(moduleRoot, stubPaths))
        return leanAuditPreamble(moduleRoot) + leanModuleMapAndStubGuardHelpers() + """

private def voirileanRefutesTarget (env : Environment) (rCi tCi : ConstantInfo) : IO Bool := do
  if rCi.levelParams.length != tCi.levelParams.length then return false
  let expectedNeg := Expr.forallE `_ (tCi.type.instantiateLevelParams tCi.levelParams (rCi.levelParams.map Level.param)) (mkConst ``False) .default
  let ((ok, _), _) ← ((Meta.isDefEq rCi.type expectedNeg).run {} {}).toIO { fileName := "<refutation-audit>", fileMap := default } { env := env }
  return ok

private unsafe def voirileanRefutationAuditMain : IO Unit := do
  let env ← voirileanLoadEnv $importHeaderLiteral
$allowedBlock
$allStubModsBlock
  let targetMod : Name := $targetModExpr; let refuteMod : Name := $refuteModExpr
  let (constToMod, modToConsts) := voirileanIndexProjectModules env
  let some targetConsts := modToConsts.find? targetMod | throw <| IO.userError s!"Target module not loaded: {targetMod}"
  let targetDecls := targetConsts.filter fun ci => !voirileanIsInternalModuloPrivate ci.name && !ci.isUnsafe
  if targetDecls.isEmpty then throw <| IO.userError s!"No target declarations found in {targetMod}"
  for tCi in targetDecls do
    if tCi.type.getUsedConstantsAsSet.contains ``sorryAx then throw <| IO.userError s!"Target {tCi.name} type contains sorryAx"
    voirileanCheckTargetTypeNoStubDef env constToMod allStubMods targetMod tCi
  let some refuteConsts := modToConsts.find? refuteMod | throw <| IO.userError s!"Refutation module not loaded: {refuteMod}"
  let mut visited : NameSet := {}; let mut cleanVisited : NameHashSet := {}
  let mut matchedName : Option Name := none; let mut matchedTarget : Option Name := none
  for rCi in refuteConsts do
    let mut stk : Array Name := #[rCi.name]
    while !stk.isEmpty do
      let cur := stk.back!; stk := stk.pop
      if visited.contains cur then continue
      visited := visited.insert cur
      let some ci := env.find? cur | continue
      if ci.isUnsafe then if voirileanIsInternalModuloPrivate ci.name then continue else throw <| IO.userError s!"Refutation depends on unsafe declaration: {ci.name}"
      if let .axiomInfo _ := ci then
        unless allowed.contains ci.name do throw <| IO.userError s!"Refutation depends on unapproved axiom: {ci.name}"
        continue
      let some ownerMod := constToMod.find? ci.name | do cleanVisited ← voirileanCheckAxioms env allowed cleanVisited ci.name; continue
      if allStubMods.contains ownerMod then throw <| IO.userError s!"Refutation must not depend on ephemeral stub module {ownerMod}: {ci.name}"
      if ci.type.getUsedConstantsAsSet.contains ``sorryAx || voirileanValueHasSorry ci then
        throw <| IO.userError s!"Forbidden sorry in refutation dependency {ci.name}"
      for dep in ci.getUsedConstantsAsSet do if !visited.contains dep then stk := stk.push dep
    if matchedName.isNone && !voirileanIsInternalModuloPrivate rCi.name && !rCi.isUnsafe then
      for tCi in targetDecls do
        if ← voirileanRefutesTarget env rCi tCi then matchedName := some rCi.name; matchedTarget := some tCi.name; break
  match matchedName, matchedTarget with
  | some rn, some tn => IO.println s!"Refutation audit passed: {rn} refutes {tn}."
  | _, _ => throw <| IO.userError s!"Refutation module {refuteMod} contains no theorem matching ¬ Target (Target -> False) for {targetMod}"

#eval voirileanRefutationAuditMain
"""
    }

    fun regenerateImports(
        moduleRoot: String,
        files: MutableMap<String, FileEntry>,
        allowedAxioms: List<String>,
        sourceStore: SourceStore,
    ): Set<String> {
        files[umbrellaPath(moduleRoot)] = sourceStore.putObjectBytes(generateUmbrellaLean(moduleRoot, files).toByteArray(Charsets.UTF_8))
        files["test/Test/AxiomAudit.lean"] = sourceStore.putObjectBytes(generateAxiomAuditLean(moduleRoot, files, allowedAxioms).toByteArray(Charsets.UTF_8))
        return generatedPaths(moduleRoot)
    }
}
