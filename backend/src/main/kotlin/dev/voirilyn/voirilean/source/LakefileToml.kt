package dev.voirilyn.voirilean.source

import dev.voirilyn.voirilean.dataClass.ExternalLakeDependency

/**
 * Unified lightweight `lakefile.toml` parser & renderer shared across
 * `SourceStore`, `LeanImportsGenerator`, and `LeanExecutor`.
 */
object LakefileToml {
    private val headerRegex =
        Regex("""^(?:\[\[\s*[A-Za-z0-9_.-]+(?:\s*\.\s*[A-Za-z0-9_.-]+)*\s*]]|\[\s*[A-Za-z0-9_.-]+(?:\s*\.\s*[A-Za-z0-9_.-]+)*\s*])$""")
    private val stringAssignRegex = Regex("""^([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(?:"([^"]+)"|'([^']+)')\s*$""")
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
            if (escaped) { escaped = false; continue }
            when {
                inDouble -> if (ch == '\\') escaped = true else if (ch == '"') inDouble = false
                inSingle -> if (ch == '\'') inSingle = false
                ch == '"' -> inDouble = true
                ch == '\'' -> inSingle = true
                ch == '#' -> return line.substring(0, i)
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
        parseBlocks(toml).mapNotNull { block -> block.normalizedHeader?.let { it to block.cleanedLines } }

    fun isRequireHeader(normalizedHeader: String?): Boolean =
        normalizedHeader == "[[require]]" || normalizedHeader == "[require]"

    fun isLeanLibHeader(normalizedHeader: String?): Boolean =
        normalizedHeader == "[[lean_lib]]" || normalizedHeader == "[lean_lib]"

    fun isDefaultTargetsLine(rawLine: String): Boolean =
        defaultTargetsRegex.matches(stripLineComment(rawLine).trim())

    private fun stringFields(lines: List<String>): Map<String, String> = buildMap {
        for (rawLine in lines) {
            val m = stringAssignRegex.matchEntire(stripLineComment(rawLine).trim()) ?: continue
            val value = m.groupValues[2].ifBlank { m.groupValues[3] }.trim()
            if (value.isNotEmpty()) putIfAbsent(m.groupValues[1], value)
        }
    }

    fun nameField(lines: List<String>): String? = stringFields(lines)["name"]

    fun pathField(lines: List<String>): String? = stringFields(lines)["path"]

    fun isInternalRequireLines(lines: List<String>): Boolean =
        pathField(lines)?.let(LeanImportsGenerator::isInternalDepPath) == true

    fun isInternalRequireBlock(block: Block): Boolean =
        isRequireHeader(block.normalizedHeader) && isInternalRequireLines(block.rawLines)

    fun externalRequireTables(lakefileToml: String): List<List<String>> =
        parseTables(lakefileToml).mapNotNull { (header, lines) ->
            lines.takeIf { isRequireHeader(header) && !isInternalRequireLines(lines) }
        }

    fun extractExternalDependencies(lakefileToml: String): List<ExternalLakeDependency> =
        externalRequireTables(lakefileToml).mapNotNull { lines ->
            val fields = stringFields(lines)
            val name = fields["name"] ?: return@mapNotNull null
            val git = fields["git"] ?: return@mapNotNull null
            ExternalLakeDependency(name = name, git = git, rev = fields["rev"] ?: "", subDir = fields["subDir"])
        }.sortedBy { it.name.lowercase() }

    fun extractExternalRequireMap(lakefileToml: String): Map<String, Map<String, String>>? = buildMap {
        for (lines in externalRequireTables(lakefileToml)) {
            val fields = stringFields(lines)
            val name = fields["name"]?.lowercase() ?: return null
            put(name, fields)
        }
    }

    fun isExternalEnvSuperset(upstreamLakefile: String, downstreamLakefile: String): Boolean {
        val up = extractExternalRequireMap(upstreamLakefile) ?: return false
        val down = extractExternalRequireMap(downstreamLakefile) ?: return false
        return up.all { (name, fields) -> down[name] == fields }
    }

    fun extractDirectDepSlugs(lakefileToml: String): Set<String> {
        val prefix = "${LeanImportsGenerator.INTERNAL_DEPS_DIR}/"
        return buildSet {
            for ((header, lines) in parseTables(lakefileToml)) {
                if (!isRequireHeader(header)) continue
                val p = pathField(lines)?.removePrefix("./") ?: continue
                if (p.startsWith(prefix)) {
                    val slug = p.removePrefix(prefix).trimEnd('/')
                    if (slug.isNotEmpty() && '/' !in slug) add(slug)
                }
            }
        }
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
                for (line in trimmedBody) appendLine(line.trimEnd())
            }
        }
        return joined.trimEnd() + "\n"
    }
}
