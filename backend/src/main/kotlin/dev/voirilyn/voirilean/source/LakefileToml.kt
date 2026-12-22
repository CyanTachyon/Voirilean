package dev.voirilyn.voirilean.source

import dev.voirilyn.voirilean.dataClass.ExternalLakeDependency

/**
 * Unified lightweight `lakefile.toml` parser & renderer shared across
 * `SourceStore`, `LeanImportsGenerator`, and `LeanExecutor`.
 */
object LakefileToml {
    private val headerRegex =
        Regex("""^(?:\[\[\s*[A-Za-z0-9_.-]+(?:\s*\.\s*[A-Za-z0-9_.-]+)*\s*]]|\[\s*[A-Za-z0-9_.-]+(?:\s*\.\s*[A-Za-z0-9_.-]+)*\s*])$""")
    private val nameAssignRegex = Regex("""^name\s*=\s*(?:"([^"]+)"|'([^']+)')\s*$""")
    private val pathAssignRegex = Regex("""^path\s*=\s*(?:"([^"]+)"|'([^']+)')\s*$""")
    private val gitAssignRegex = Regex("""^git\s*=\s*(?:"([^"]+)"|'([^']+)')\s*$""")
    private val revAssignRegex = Regex("""^rev\s*=\s*(?:"([^"]+)"|'([^']+)')\s*$""")
    private val subDirAssignRegex = Regex("""^subDir\s*=\s*(?:"([^"]+)"|'([^']+)')\s*$""")
    private val defaultTargetsRegex = Regex("""^defaultTargets\s*=\s*.*$""")

    data class Block(
        val header: String?,
        val normalizedHeader: String?,
        val rawLines: List<String>,
    ) {
        val cleanedLines: List<String> by lazy {
            rawLines.map { stripLineComment(it).trim() }.filter { it.isNotEmpty() }
        }
    }

    fun stripLineComment(line: String): String {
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
                if (ch == '\\') escaped = true
                else if (ch == '"') inDouble = false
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

    fun parseBlocks(toml: String): List<Block> {
        val blocks = mutableListOf<Block>()
        var currentHeader: String? = null
        var currentNormHeader: String? = null
        var currentLines = mutableListOf<String>()

        fun flush() {
            if (currentHeader != null || currentLines.isNotEmpty()) {
                blocks.add(Block(currentHeader, currentNormHeader, currentLines))
            }
            currentLines = mutableListOf()
        }

        for (rawLine in toml.lineSequence()) {
            val stripped = stripLineComment(rawLine).trim()
            if (stripped.isNotEmpty() && headerRegex.matches(stripped)) {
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

    fun parseTables(toml: String): List<Pair<String, List<String>>> =
        parseBlocks(toml).mapNotNull { block ->
            val hdr = block.normalizedHeader ?: return@mapNotNull null
            hdr to block.cleanedLines
        }

    fun isRequireHeader(normalizedHeader: String?): Boolean =
        normalizedHeader == "[[require]]" || normalizedHeader == "[require]"

    fun isLeanLibHeader(normalizedHeader: String?): Boolean =
        normalizedHeader == "[[lean_lib]]" || normalizedHeader == "[lean_lib]"

    fun isDefaultTargetsLine(rawLine: String): Boolean =
        defaultTargetsRegex.matches(stripLineComment(rawLine).trim())

    private fun extractField(lines: List<String>, regex: Regex): String? {
        for (rawLine in lines) {
            val line = stripLineComment(rawLine).trim()
            if (line.isEmpty()) continue
            val m = regex.matchEntire(line) ?: continue
            val value = (m.groupValues[1].ifBlank { m.groupValues[2] }).trim()
            if (value.isNotEmpty()) return value
        }
        return null
    }

    fun nameField(lines: List<String>): String? = extractField(lines, nameAssignRegex)

    fun pathField(lines: List<String>): String? = extractField(lines, pathAssignRegex)

    fun isInternalRequireLines(lines: List<String>): Boolean {
        val p = pathField(lines) ?: return false
        return LeanImportsGenerator.isInternalDepPath(p)
    }

    fun isInternalRequireBlock(block: Block): Boolean =
        isRequireHeader(block.normalizedHeader) && isInternalRequireLines(block.rawLines)

    fun extractExternalDependencies(lakefileToml: String): List<ExternalLakeDependency> =
        parseTables(lakefileToml).mapNotNull { (header, lines) ->
            if (!isRequireHeader(header) || isInternalRequireLines(lines)) return@mapNotNull null
            val name = nameField(lines) ?: return@mapNotNull null
            val git = extractField(lines, gitAssignRegex) ?: return@mapNotNull null
            val rev = extractField(lines, revAssignRegex) ?: ""
            val subDir = extractField(lines, subDirAssignRegex)
            ExternalLakeDependency(name = name, git = git, rev = rev, subDir = subDir)
        }.sortedBy { it.name.lowercase() }

    fun extractExternalRequireMap(lakefileToml: String): Map<String, List<String>>? {
        val out = linkedMapOf<String, List<String>>()
        for ((header, lines) in parseTables(lakefileToml)) {
            if (!isRequireHeader(header) || isInternalRequireLines(lines)) continue
            val name = nameField(lines)?.lowercase() ?: return null
            out[name] = lines.sorted()
        }
        return out
    }

    fun isExternalEnvSuperset(upstreamLakefile: String, downstreamLakefile: String): Boolean {
        val up = extractExternalRequireMap(upstreamLakefile) ?: return false
        val down = extractExternalRequireMap(downstreamLakefile) ?: return false
        return up.all { (name, lines) -> down[name] == lines }
    }

    fun extractDirectDepSlugs(lakefileToml: String): Set<String> {
        val prefix = "${LeanImportsGenerator.INTERNAL_DEPS_DIR}/"
        val out = linkedSetOf<String>()
        for ((header, lines) in parseTables(lakefileToml)) {
            if (!isRequireHeader(header)) continue
            val p = pathField(lines)?.removePrefix("./") ?: continue
            if (p.startsWith(prefix)) {
                val slug = p.removePrefix(prefix).trimEnd('/')
                if (slug.isNotEmpty() && '/' !in slug) out.add(slug)
            }
        }
        return out
    }

    fun renderBlocks(blocks: List<Block>): String {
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
}
