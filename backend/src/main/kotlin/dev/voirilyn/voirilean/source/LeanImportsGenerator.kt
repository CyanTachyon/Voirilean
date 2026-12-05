package dev.voirilyn.voirilean.source

import dev.voirilyn.voirilean.dataClass.FileEntry
import dev.voirilyn.voirilean.dataClass.ProjectId

object LeanImportsGenerator {
    val MAINLINE_LIBRARIES = listOf("Specs", "Targets", "Impl", "Main")
    val TEST_LIBRARIES = listOf("Test")
    const val AXIOM_AUDIT_MODULE = "Test/AxiomAudit.lean"

    val GENERATED_PATHS = setOf(
        "src/Main.lean",
        "test/Test.lean",
        "test/Test/AxiomAudit.lean",
    )

    @JvmOverloads
    fun defaultLakefileTomlForSlug(
        slug: String,
        useMathlib: Boolean = false,
        mathlibRev: String? = null,
    ): String = defaultLakefileToml(ProjectId(slug), useMathlib, mathlibRev)

    @JvmOverloads
    fun defaultLakefileToml(
        projectId: ProjectId,
        useMathlib: Boolean = false,
        mathlibRev: String? = null,
    ): String {
        val pkgName = projectId.value.replace('-', '_')
        val rev = mathlibRev?.trim()?.takeIf { it.isNotBlank() } ?: "v4.16.0"
        val mathlibSection = if (useMathlib) {
            """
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
        } else {
            ""
        }
        return """
            |name = "$pkgName"
            |version = "0.1.0"
            |defaultTargets = ["Main"]$mathlibSection
            |
            |[[lean_lib]]
            |name = "Specs"
            |srcDir = "src"
            |
            |[[lean_lib]]
            |name = "Targets"
            |srcDir = "src"
            |
            |[[lean_lib]]
            |name = "Impl"
            |srcDir = "src"
            |
            |[[lean_lib]]
            |name = "Main"
            |srcDir = "src"
            |
            |[[lean_lib]]
            |name = "Test"
            |srcDir = "test"
        """.trimMargin() + "\n"
    }

    private fun stripTomlComment(line: String): String {
        var inDouble = false
        var inSingle = false
        var escaped = false
        for (i in line.indices) {
            val ch = line[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (inDouble) {
                if (ch == '\\') escaped = true else if (ch == '"') inDouble = false
            } else if (inSingle) {
                if (ch == '\'') inSingle = false
            } else {
                when (ch) {
                    '"' -> inDouble = true
                    '\'' -> inSingle = true
                    '#' -> return line.substring(0, i)
                }
            }
        }
        return line
    }

    fun validateCustomLakefileToml(lakefileToml: String): List<String> {
        val requiredLibs = MAINLINE_LIBRARIES + TEST_LIBRARIES
        val foundLibs = mutableSetOf<String>()
        var inLeanLib = false
        val headerRegex = Regex("""^\[{1,2}.*]{1,2}$""")
        val nameRegex = Regex("""^name\s*=\s*(?:"([^"]+)"|'([^']+)')\s*$""")

        for (rawLine in lakefileToml.lineSequence()) {
            val line = stripTomlComment(rawLine).trim()
            if (line.isEmpty()) continue
            if (headerRegex.matches(line)) {
                val normHeader = line.replace(Regex("""\s+"""), "")
                inLeanLib = (normHeader == "[[lean_lib]]" || normHeader == "[lean_lib]")
            } else if (inLeanLib) {
                val m = nameRegex.matchEntire(line)
                if (m != null) {
                    val libName = (m.groupValues[1].ifBlank { m.groupValues[2] }).trim()
                    if (libName.isNotEmpty()) foundLibs.add(libName)
                }
            }
        }
        return requiredLibs.filter { it !in foundLibs }
    }

    fun defaultOverviewMarkdown(title: String, goal: String): String =
        """
        |# $title
        |
        |## Formalization Goal
        |
        |$goal
        |
        |## Project Layout
        |
        |- `OVERVIEW.md`: High-level project overview and roadmap.
        |- `docs/`: Reference papers and mathematical notes.
        |- `src/Specs/`: Shared formal definitions and interface specifications (immutable once published).
        |- `src/Targets/<CardCode>.lean`: Locked verification targets bound to each card.
        |- `src/Impl/`: Implementation and proof modules owned by cards.
        |- `notes/<CardCode>.tex`: Per-card mathematical proof notes.
        |- `test/`: Test suites and `Test/AxiomAudit.lean`.
        |
        """.trimMargin()

    fun defaultProjectToml(projectId: ProjectId, title: String, leanToolchain: String): String =
        """
        |id = "${projectId.value}"
        |title = "${title.replace("\"", "\\\"")}"
        |lean_toolchain = "$leanToolchain"
        |layout = "voirilean-v2"
        |
        """.trimMargin()

    fun defaultCardNoteTex(cardCode: String, cardTitle: String): String =
        """
        |% Mathematical notes for card $cardCode
        |\section*{$cardCode: $cardTitle}
        |
        |TODO: Document proof strategy, lemmas, and Lean declaration mapping for $cardCode.
        |
        """.trimMargin()

    fun extractModules(files: Map<String, FileEntry>, prefix: String): List<String> =
        files.keys
            .filter { it.startsWith(prefix) && it.endsWith(".lean") }
            .map { rel ->
                rel.removePrefix(prefix)
                    .removeSuffix(".lean")
                    .split('/')
                    .filter { it.isNotBlank() }
                    .joinToString(".")
            }
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()

    fun generateMainLean(files: Map<String, FileEntry>): String {
        val specsMods = files.keys
            .filter { it.startsWith("src/Specs/") && it.endsWith(".lean") }
            .map { "Specs." + it.removePrefix("src/Specs/").removeSuffix(".lean").replace('/', '.') }
        val implMods = files.keys
            .filter { it.startsWith("src/Impl/") && it.endsWith(".lean") }
            .map { "Impl." + it.removePrefix("src/Impl/").removeSuffix(".lean").replace('/', '.') }
        val all = (specsMods + implMods).distinct().sorted()
        return buildString {
            appendLine("-- Auto-generated by Voirilean. Do not edit manually.")
            for (mod in all) {
                appendLine("import $mod")
            }
            if (all.isEmpty()) {
                appendLine("def voirileanMainAnchor : Unit := ()")
            }
        }
    }

    fun generateTestLean(files: Map<String, FileEntry>): String {
        val testMods = files.keys
            .filter {
                it.startsWith("test/") &&
                    it.endsWith(".lean") &&
                    it != "test/Test.lean" &&
                    it != "test/Test/AxiomAudit.lean"
            }
            .map { "Test." + it.removePrefix("test/Test/").removePrefix("test/").removeSuffix(".lean").replace('/', '.') }
            .distinct()
            .sorted()
        return buildString {
            appendLine("-- Auto-generated by Voirilean. Do not edit manually.")
            appendLine("import Main")
            for (mod in testMods) {
                appendLine("import $mod")
            }
            appendLine("import Test.AxiomAudit")
        }
    }

    private val validLeanIdentSegment = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

    fun toLeanModuleName(prefix: String, relPath: String, rootPrefix: String): String {
        val segments = relPath.removePrefix(rootPrefix).removeSuffix(".lean").split('/')
        val formatted = segments.joinToString(".") { seg ->
            if (validLeanIdentSegment.matches(seg)) seg else "«$seg»"
        }
        return "$prefix.$formatted"
    }

    fun generateAxiomAuditLean(files: Map<String, FileEntry>, allowedAxioms: List<String>): String {
        val specsMods = files.keys
            .filter { it.startsWith("src/Specs/") && it.endsWith(".lean") }
            .map { toLeanModuleName("Specs", it, "src/Specs/") }
        val implMods = files.keys
            .filter { it.startsWith("src/Impl/") && it.endsWith(".lean") }
            .map { toLeanModuleName("Impl", it, "src/Impl/") }
        val targetMods = files.keys
            .filter { it.startsWith("src/Targets/") && it.endsWith(".lean") }
            .map { toLeanModuleName("Targets", it, "src/Targets/") }
        val imports = (listOf("Lean.Elab.Command", "Lean.Util.CollectAxioms", "Main") + specsMods + implMods + targetMods).distinct()
        val allowedExpr = if (allowedAxioms.isEmpty()) {
            "false"
        } else {
            allowedAxioms.joinToString(" || ") { ax -> "ax == ``$ax" }
        }
        return buildString {
            appendLine("-- Auto-generated by Voirilean. Do not edit manually.")
            for (imp in imports) {
                appendLine("import $imp")
            }
            appendLine()
            appendLine("open Lean Elab Command in")
            appendLine("run_cmd do")
            appendLine("  let env <- getEnv")
            appendLine("  let moduleNames := env.header.moduleNames")
            appendLine("  let isProjectMod := moduleNames.map fun modName =>")
            appendLine("    let s := modName.toString")
            appendLine("    s.startsWith \"Specs.\" || s.startsWith \"Impl.\" || s.startsWith \"Targets.\" || s == \"Main\"")
            appendLine("  let mut count : Nat := 0")
            appendLine("  for (name, _) in env.constants.toList do")
            appendLine("    let some idx := env.getModuleIdxFor? name | continue")
            appendLine("    if isProjectMod[idx.toNat]! then")
            appendLine("      count := count + 1")
            appendLine("      let axs <- collectAxioms name")
            appendLine("      let bad := axs.filter fun ax => !($allowedExpr)")
            appendLine("      unless bad.isEmpty do")
            appendLine("        throwError \"Unapproved axioms in {name}: {bad}\"")
            appendLine("  if count == 0 then")
            appendLine("    throwError \"No project declarations were audited\"")
            appendLine("  logInfo m!\"Axiom audit passed: {count} declarations.\"")
        }
    }

    fun regenerateImports(
        files: MutableMap<String, FileEntry>,
        allowedAxioms: List<String>,
        sourceStore: SourceStore,
    ): Set<String> {
        val mainText = generateMainLean(files)
        val testText = generateTestLean(files)
        val auditText = generateAxiomAuditLean(files, allowedAxioms)
        files["src/Main.lean"] = sourceStore.putObjectBytes(mainText.toByteArray(Charsets.UTF_8))
        files["test/Test.lean"] = sourceStore.putObjectBytes(testText.toByteArray(Charsets.UTF_8))
        files["test/Test/AxiomAudit.lean"] = sourceStore.putObjectBytes(auditText.toByteArray(Charsets.UTF_8))
        return GENERATED_PATHS
    }
}
