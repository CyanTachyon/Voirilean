package dev.voirilyn.voirilean.source

import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.config.systemConfig
import dev.voirilyn.voirilean.dataClass.FileEntry
import dev.voirilyn.voirilean.dataClass.TreeManifest

class LeanImportsGenerator {

    fun generatedPaths(): Set<String> {
        val set = mutableSetOf<String>()
        systemConfig.leanLibraries.forEach { set.add("$it.lean") }
        systemConfig.testLibraries.forEach { set.add("$it.lean") }
        if (systemConfig.axiomAuditModule.isNotBlank()) {
            set.add(systemConfig.axiomAuditModule)
        }
        return set
    }

    fun applyToManifest(manifest: TreeManifest, sourceStore: SourceStore): TreeManifest {
        if (!systemConfig.autoGenerateImports) return manifest
        val files = manifest.files.toMutableMap()

        for (lib in systemConfig.leanLibraries) {
            val prefix = "$lib/"
            val modules = files.keys
                .filter { it.startsWith(prefix) && it.endsWith(".lean") }
                .sorted()
                .map { it.removeSuffix(".lean").replace('/', '.') }
            if (modules.isNotEmpty() || files.containsKey("$lib.lean")) {
                val content = modules.joinToString("\n") { "import $it" } + if (modules.isNotEmpty()) "\n" else ""
                files["$lib.lean"] = sourceStore.putObjectBytes(content.toByteArray(Charsets.UTF_8))
            }
        }

        val auditRel = systemConfig.axiomAuditModule
        if (auditRel.isNotBlank()) {
            val testLibs = systemConfig.testLibraries
            val testModules = mutableListOf<String>()
            for (lib in testLibs) {
                val prefix = "$lib/"
                files.keys
                    .filter { it.startsWith(prefix) && it.endsWith(".lean") && it != auditRel }
                    .sorted()
                    .mapTo(testModules) { it.removeSuffix(".lean").replace('/', '.') }
            }
            if (testModules.isNotEmpty() || files.containsKey(auditRel) || systemConfig.leanLibraries.any { files.containsKey("$it.lean") }) {
                val auditContent = buildAuditSource(testModules, systemConfig.leanLibraries, jobConfig.allowedAxioms)
                files[auditRel] = sourceStore.putObjectBytes(auditContent.toByteArray(Charsets.UTF_8))
                for (testLib in testLibs) {
                    val auditImport = auditRel.removeSuffix(".lean").replace('/', '.')
                    if (auditImport.startsWith("$testLib.")) {
                        files["$testLib.lean"] = sourceStore.putObjectBytes("import $auditImport\n".toByteArray(Charsets.UTF_8))
                    }
                }
            }
        }

        return sourceStore.buildManifest(files)
    }

    private fun buildAuditSource(
        testModules: List<String>,
        leanLibs: List<String>,
        allowedAxioms: List<String>,
    ): String {
        val sb = StringBuilder()
        sb.appendLine("import Lean.Elab.Command")
        sb.appendLine("import Lean.Util.CollectAxioms")
        leanLibs.forEach { sb.appendLine("import $it") }
        testModules.forEach { sb.appendLine("import $it") }
        sb.appendLine()
        val libChecks = if (leanLibs.isEmpty()) "true"
        else leanLibs.joinToString(" || ") { "modName.toString.startsWith \"$it\"" }
        val axiomChecks = if (allowedAxioms.isEmpty()) "false"
        else allowedAxioms.joinToString(" || ") { "ax == ``$it" }
        sb.appendLine(
            """
            open Lean Elab Command in
            run_cmd do
              let env ← getEnv
              let moduleNames := env.header.moduleNames
              let project := moduleNames.map fun modName => $libChecks
              let mut count : Nat := 0
              for (name, _) in env.constants.toList do
                let some idx := env.getModuleIdxFor? name | continue
                if project[idx.toNat]! then
                  count := count + 1
                  let axs ← collectAxioms name
                  let bad := axs.filter fun ax => !($axiomChecks)
                  unless bad.isEmpty do
                    throwError "Unapproved axioms in {name}: {bad}"
              if count == 0 then
                throwError "No project declarations were audited"
              logInfo m!"Axiom audit passed: {count} declarations."
            """.trimIndent()
        )
        return sb.toString()
    }
}
