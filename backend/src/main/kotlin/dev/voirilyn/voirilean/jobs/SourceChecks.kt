package dev.voirilyn.voirilean.jobs

import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.config.systemConfig
import dev.voirilyn.voirilean.dataClass.TreeManifest
import dev.voirilyn.voirilean.source.SourceStore

object SourceChecks {
    private val importRegex = Regex("""^\s*(?:public\s+)?import\s+([A-Za-z0-9_.]+)""", RegexOption.MULTILINE)

    fun maskLeanCommentsAndStrings(text: String): String {
        val out = text.toCharArray()
        var i = 0
        var depth = 0
        var inString = false
        while (i < text.length) {
            if (depth > 0) {
                if (text.startsWith("/-", i)) {
                    out[i] = ' '; out[i + 1] = ' '; depth++; i += 2
                } else if (text.startsWith("-/", i)) {
                    out[i] = ' '; out[i + 1] = ' '; depth--; i += 2
                } else {
                    if (text[i] != '\n') out[i] = ' '
                    i++
                }
            } else if (inString) {
                if (text[i] == '\\' && i + 1 < text.length) {
                    out[i] = ' '; out[i + 1] = ' '; i += 2
                } else {
                    if (text[i] == '"') inString = false
                    if (text[i] != '\n') out[i] = ' '
                    i++
                }
            } else if (text.startsWith("/-", i)) {
                out[i] = ' '; out[i + 1] = ' '; depth = 1; i += 2
            } else if (text.startsWith("--", i)) {
                val end = text.indexOf('\n', i).let { if (it < 0) text.length else it }
                for (j in i until end) out[j] = ' '
                i = end
            } else if (text[i] == '"') {
                out[i] = ' '; inString = true; i++
            } else {
                i++
            }
        }
        if (depth > 0 || inString) {
            throw IllegalArgumentException("存在未闭合的 Lean 注释或字符串字面量")
        }
        return String(out)
    }

    fun checkManifest(manifest: TreeManifest, sourceStore: SourceStore): List<String> {
        val errors = mutableListOf<String>()
        val libs = (systemConfig.leanLibraries + systemConfig.testLibraries).toSet()
        val forbiddenPattern = if (jobConfig.forbiddenTokens.isEmpty()) null
        else Regex("""\b(${jobConfig.forbiddenTokens.joinToString("|") { Regex.escape(it) }})\b""")

        val modules = mutableMapOf<String, Set<String>>()
        for ((relPath, entry) in manifest.files) {
            if (!relPath.endsWith(".lean")) continue
            val isProjectFile = libs.any { relPath == "$it.lean" || relPath.startsWith("$it/") }
            if (!isProjectFile) continue

            val text = sourceStore.readObjectBytes(entry.sha256).toString(Charsets.UTF_8)
            val code = try {
                maskLeanCommentsAndStrings(text)
            } catch (e: IllegalArgumentException) {
                errors.add("$relPath: ${e.message}")
                continue
            }

            if (forbiddenPattern != null) {
                for (match in forbiddenPattern.findAll(code)) {
                    val line = code.substring(0, match.range.first).count { it == '\n' } + 1
                    errors.add("$relPath:$line: 禁止使用 '${match.value}'")
                }
            }

            val modName = relPath.removeSuffix(".lean").replace('/', '.')
            modules[modName] = importRegex.findAll(code).map { it.groupValues[1] }.toSet()
        }

        if (modules.isNotEmpty() && libs.isNotEmpty()) {
            val seen = mutableSetOf<String>()
            val queue = ArrayDeque<String>()
            libs.filter { it in modules }.forEach { queue.add(it) }
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                if (!seen.add(cur)) continue
                for (dep in modules[cur].orEmpty()) {
                    if (dep in modules) queue.add(dep)
                }
            }
            for (unreachable in (modules.keys - seen).sorted()) {
                errors.add("模块未被根导入引用: $unreachable")
            }
            for ((mod, deps) in modules) {
                for (dep in deps) {
                    if (libs.any { dep == it || dep.startsWith("$it.") } && dep !in modules) {
                        errors.add("$mod 导入了不存在的项目模块: $dep")
                    }
                }
            }
        }
        return errors
    }
}
