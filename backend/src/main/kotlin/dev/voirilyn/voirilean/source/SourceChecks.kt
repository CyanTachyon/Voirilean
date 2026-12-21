package dev.voirilyn.voirilean.source

import dev.voirilyn.voirilean.dataClass.FileEntry
import dev.voirilyn.voirilean.utils.FileUtils

data class SourceViolation(
    val path: String,
    val line: Int,
    val token: String,
    val excerpt: String,
)

data class SourceCheckResult(
    val passed: Boolean,
    val checkedFiles: Int,
    val violations: List<SourceViolation>,
)

object SourceChecks {

    @JvmOverloads
    fun stripLeanCommentsAndStrings(
        source: String,
        preserveStringPlaceholders: Boolean = false,
    ): String {
        val out = StringBuilder(source.length)
        val strMark = if (preserveStringPlaceholders) '_' else ' '
        var i = 0
        var blockDepth = 0
        var inLineComment = false
        var inString = false
        var inInterpolatedString = false
        var inRawString = false
        var rawStringHashes = 0
        var inGuillemet = false
        val interpBraceStack = ArrayDeque<Int>()

        while (i < source.length) {
            val c = source[i]
            val next = if (i + 1 < source.length) source[i + 1] else '\u0000'

            when {
                inLineComment -> {
                    if (c == '\n') {
                        inLineComment = false
                        out.append('\n')
                    } else {
                        out.append(' ')
                    }
                    i++
                }
                blockDepth > 0 -> {
                    when {
                        c == '/' && next == '-' -> {
                            blockDepth++
                            out.append("  ")
                            i += 2
                        }
                        c == '-' && next == '/' -> {
                            blockDepth--
                            out.append("  ")
                            i += 2
                        }
                        c == '\n' -> {
                            out.append('\n')
                            i++
                        }
                        else -> {
                            out.append(' ')
                            i++
                        }
                    }
                }
                inGuillemet -> {
                    when {
                        c == '»' -> {
                            inGuillemet = false
                            out.append(strMark)
                        }
                        c == '\n' -> out.append('\n')
                        c.isLetterOrDigit() || c == '_' -> out.append(c)
                        else -> out.append(if (c.isWhitespace()) ' ' else strMark)
                    }
                    i++
                }
                inRawString -> {
                    if (c == '"') {
                        var matches = true
                        if (i + rawStringHashes < source.length) {
                            for (h in 1..rawStringHashes) {
                                if (source[i + h] != '#') {
                                    matches = false
                                    break
                                }
                            }
                        } else {
                            matches = false
                        }
                        if (matches) {
                            inRawString = false
                            repeat(1 + rawStringHashes) { out.append(strMark) }
                            i += 1 + rawStringHashes
                        } else {
                            out.append(strMark)
                            i++
                        }
                    } else if (c == '\n') {
                        out.append('\n')
                        i++
                    } else {
                        out.append(if (c.isWhitespace()) ' ' else strMark)
                        i++
                    }
                }
                inString -> {
                    when {
                        c == '\\' && i + 1 < source.length -> {
                            if (source[i + 1] == '\n') {
                                out.append(' ')
                                out.append('\n')
                            } else {
                                out.append(strMark)
                                out.append(strMark)
                            }
                            i += 2
                        }
                        inInterpolatedString && c == '{' -> {
                            interpBraceStack.addLast(0)
                            inString = false
                            inInterpolatedString = false
                            out.append('{')
                            i++
                        }
                        c == '"' -> {
                            inString = false
                            inInterpolatedString = false
                            out.append(strMark)
                            i++
                        }
                        c == '\n' -> {
                            out.append('\n')
                            i++
                        }
                        else -> {
                            out.append(if (c.isWhitespace()) ' ' else strMark)
                            i++
                        }
                    }
                }
                c == '-' && next == '-' -> {
                    inLineComment = true
                    out.append("  ")
                    i += 2
                }
                c == '/' && next == '-' -> {
                    blockDepth = 1
                    out.append("  ")
                    i += 2
                }
                c == '«' -> {
                    inGuillemet = true
                    out.append(strMark)
                    i++
                }
                c == 'r' && (i == 0 || !(source[i - 1].isLetterOrDigit() || source[i - 1] == '_' || source[i - 1] == '\'' || source[i - 1] == '»')) && run {
                    var k = i + 1
                    while (k < source.length && source[k] == '#') k++
                    k < source.length && source[k] == '"'
                } -> {
                    var k = i + 1
                    while (k < source.length && source[k] == '#') k++
                    rawStringHashes = k - (i + 1)
                    inRawString = true
                    repeat(k - i + 1) { out.append(strMark) }
                    i = k + 1
                }
                (c == 's' || c == 'm' || c == 'f') && next == '!' && i + 2 < source.length && source[i + 2] == '"' &&
                    (i == 0 || !(source[i - 1].isLetterOrDigit() || source[i - 1] == '_' || source[i - 1] == '\'')) -> {
                    inString = true
                    inInterpolatedString = true
                    repeat(3) { out.append(strMark) }
                    i += 3
                }
                c == '"' -> {
                    inString = true
                    inInterpolatedString = false
                    out.append(strMark)
                    i++
                }
                c == '{' && interpBraceStack.isNotEmpty() -> {
                    interpBraceStack[interpBraceStack.lastIndex] = interpBraceStack.last() + 1
                    out.append('{')
                    i++
                }
                c == '}' && interpBraceStack.isNotEmpty() -> {
                    val depth = interpBraceStack.last()
                    if (depth > 0) {
                        interpBraceStack[interpBraceStack.lastIndex] = depth - 1
                    } else {
                        interpBraceStack.removeLast()
                        inString = true
                        inInterpolatedString = true
                    }
                    out.append('}')
                    i++
                }
                c == '\'' -> {
                    val prev = if (i > 0) source[i - 1] else ' '
                    val afterIdent = i > 0 && (prev.isLetterOrDigit() || prev == '_' || prev == '\'' || prev == '»')
                    var charLitEnd = -1
                    if (!afterIdent) {
                        if (i + 2 < source.length &&
                            source[i + 1] != '\\' &&
                            source[i + 1] != '\'' &&
                            source[i + 1] != '\n' &&
                            source[i + 1] != '\r' &&
                            source[i + 2] == '\''
                        ) {
                            charLitEnd = i + 3
                        } else if (i + 3 < source.length && source[i + 1] == '\\') {
                            val maxScan = minOf(source.length, i + 10)
                            for (j in (i + 3) until maxScan) {
                                val cj = source[j]
                                if (cj == '\n' || cj == '\r') break
                                if (cj == '\'') {
                                    charLitEnd = j + 1
                                    break
                                }
                            }
                        }
                    }
                    if (charLitEnd > i) {
                        repeat(charLitEnd - i) { out.append(strMark) }
                        i = charLitEnd
                    } else {
                        out.append(c)
                        i++
                    }
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    fun scanManifest(
        files: Map<String, FileEntry>,
        sourceStore: SourceStore,
        forbiddenTokens: List<String>,
        exemptPaths: Set<String> = emptySet(),
        inlineTexts: Map<String, String> = emptyMap(),
    ): SourceCheckResult {
        val leanTexts = linkedMapOf<String, String>()
        for ((relPath, entry) in files) {
            if (!relPath.endsWith(".lean")) continue
            if (relPath == "test/Test/AxiomAudit.lean") continue
            if (relPath.startsWith(".lake/")) continue
            val text = inlineTexts[relPath] ?: sourceStore.readObjectBytes(entry.sha256).toString(Charsets.UTF_8)
            leanTexts[relPath] = text
        }
        return scanTexts(leanTexts, forbiddenTokens, exemptPaths)
    }

    private val moduleSpecsOrImplRegex = Regex("""^src/[^/]+/(?:Specs|Impl)/.*\.lean$""")
    private val leanImportLineRegex = Regex("""^\s*(?:public\s+)?import\s+(.+)$""")

    fun findForbiddenTargetImports(
        normPath: String,
        rawLines: List<String>,
        strippedLines: List<String>,
    ): List<SourceViolation> {
        if (!moduleSpecsOrImplRegex.matches(normPath)) return emptyList()
        val out = mutableListOf<SourceViolation>()
        for (idx in strippedLines.indices) {
            val match = leanImportLineRegex.matchEntire(strippedLines[idx]) ?: continue
            val importedModules = match.groupValues[1].trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            for (mod in importedModules) {
                if (mod == "Targets" || mod.startsWith("Targets.")) {
                    out.add(
                        SourceViolation(
                            path = normPath,
                            line = idx + 1,
                            token = "import Targets",
                            excerpt = rawLines.getOrElse(idx) { "" }.trim().take(160),
                        )
                    )
                }
            }
        }
        return out
    }

    /**
     * Scans Lean source texts for any `import <moduleRoot>` or `import <moduleRoot>.*` statement
     * (after stripping Lean comments and string literals).
     */
    fun findImportsOfModuleRoot(
        leanTexts: Map<String, String>,
        moduleRoot: String,
    ): List<Pair<String, Int>> {
        val prefix = "$moduleRoot."
        val hits = mutableListOf<Pair<String, Int>>()
        for ((relPath, raw) in leanTexts.toSortedMap()) {
            val norm = FileUtils.normalizeRelativePath(relPath)
            val strippedLines = stripLeanCommentsAndStrings(raw).split('\n')
            for (idx in strippedLines.indices) {
                val match = leanImportLineRegex.matchEntire(strippedLines[idx]) ?: continue
                val importedModules = match.groupValues[1].trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                if (importedModules.any { it == moduleRoot || it.startsWith(prefix) }) {
                    hits.add(norm to (idx + 1))
                }
            }
        }
        return hits
    }

    fun scanTexts(
        leanTexts: Map<String, String>,
        forbiddenTokens: List<String>,
        exemptPaths: Set<String> = emptySet(),
    ): SourceCheckResult {
        val violations = mutableListOf<SourceViolation>()
        val normalizedExempt = exemptPaths.map { FileUtils.normalizeRelativePath(it) }.toSet()
        val tokenRegexes = forbiddenTokens.map { token ->
            token to Regex("""(?<![\p{L}\p{N}_'])${Regex.escape(token)}(?![\p{L}\p{N}_'])""")
        }

        var checkedFiles = 0
        for ((relPath, raw) in leanTexts.toSortedMap()) {
            val norm = FileUtils.normalizeRelativePath(relPath)
            val stripped = stripLeanCommentsAndStrings(raw)
            val rawLines = raw.split('\n')
            val strippedLines = stripped.split('\n')

            // Reverse-import ban (Specs/Impl importing Targets) is ALWAYS enforced, even on exemptPaths (stubs)!
            val targetImportViolations = findForbiddenTargetImports(norm, rawLines, strippedLines)
            if (targetImportViolations.isNotEmpty()) {
                violations.addAll(targetImportViolations)
            }

            // Target files are NEVER exempt from sorry/axiom checks
            val isTarget = norm.startsWith("src/Targets/")
            if (!isTarget && norm in normalizedExempt) {
                if (targetImportViolations.isNotEmpty()) checkedFiles++
                continue
            }
            checkedFiles++

            for (idx in strippedLines.indices) {
                val cleanLine = strippedLines[idx]
                for ((token, regex) in tokenRegexes) {
                    if (regex.containsMatchIn(cleanLine)) {
                        violations.add(
                            SourceViolation(
                                path = norm,
                                line = idx + 1,
                                token = token,
                                excerpt = rawLines.getOrElse(idx) { "" }.trim().take(160),
                            )
                        )
                    }
                }
            }
        }
        return SourceCheckResult(
            passed = violations.isEmpty(),
            checkedFiles = checkedFiles,
            violations = violations,
        )
    }
}
