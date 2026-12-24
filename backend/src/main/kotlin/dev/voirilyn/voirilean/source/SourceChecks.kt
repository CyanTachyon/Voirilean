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
    private val moduleSpecsOrImplRegex = Regex("""^src/[^/]+/(?:Specs|Impl)/.*\.lean$""")
    private val leanImportLineRegex = Regex("""^\s*(?:public\s+)?import\s+(.+)$""")
    private val whitespaceRegex = Regex("""\s+""")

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

        fun isIdentPrev(idx: Int, includeGuillemet: Boolean = true): Boolean {
            if (idx <= 0) return false
            val prev = source[idx - 1]
            return prev.isLetterOrDigit() || prev == '_' || prev == '\'' || (includeGuillemet && prev == '»')
        }

        fun emitMask(ch: Char) {
            out.append(when {
                ch == '\n' -> '\n'
                ch.isWhitespace() -> ' '
                else -> strMark
            })
        }

        while (i < source.length) {
            val c = source[i]
            val next = if (i + 1 < source.length) source[i + 1] else '\u0000'

            when {
                inLineComment -> {
                    if (c == '\n') { inLineComment = false; out.append('\n') } else out.append(' ')
                    i++
                }
                blockDepth > 0 -> when {
                    c == '/' && next == '-' -> { blockDepth++; out.append("  "); i += 2 }
                    c == '-' && next == '/' -> { blockDepth--; out.append("  "); i += 2 }
                    c == '\n' -> { out.append('\n'); i++ }
                    else -> { out.append(' '); i++ }
                }
                inGuillemet -> {
                    when {
                        c == '»' -> { inGuillemet = false; out.append(strMark) }
                        c.isLetterOrDigit() || c == '_' -> out.append(c)
                        else -> emitMask(c)
                    }
                    i++
                }
                inRawString -> {
                    if (c == '"' && i + rawStringHashes < source.length && (1..rawStringHashes).all { source[i + it] == '#' }) {
                        inRawString = false
                        repeat(1 + rawStringHashes) { out.append(strMark) }
                        i += 1 + rawStringHashes
                    } else {
                        emitMask(c)
                        i++
                    }
                }
                inString -> when {
                    c == '\\' && i + 1 < source.length -> {
                        if (source[i + 1] == '\n') out.append(" \n") else { out.append(strMark); out.append(strMark) }
                        i += 2
                    }
                    inInterpolatedString && c == '{' -> {
                        interpBraceStack.addLast(0)
                        inString = false; inInterpolatedString = false
                        out.append('{'); i++
                    }
                    c == '"' -> { inString = false; inInterpolatedString = false; out.append(strMark); i++ }
                    else -> { emitMask(c); i++ }
                }
                c == '-' && next == '-' -> { inLineComment = true; out.append("  "); i += 2 }
                c == '/' && next == '-' -> { blockDepth = 1; out.append("  "); i += 2 }
                c == '«' -> { inGuillemet = true; out.append(strMark); i++ }
                c == 'r' && !isIdentPrev(i) -> {
                    var k = i + 1
                    while (k < source.length && source[k] == '#') k++
                    if (k < source.length && source[k] == '"') {
                        rawStringHashes = k - (i + 1)
                        inRawString = true
                        repeat(k - i + 1) { out.append(strMark) }
                        i = k + 1
                    } else {
                        out.append(c); i++
                    }
                }
                (c == 's' || c == 'm' || c == 'f') && next == '!' && i + 2 < source.length && source[i + 2] == '"' && !isIdentPrev(i, includeGuillemet = false) -> {
                    inString = true; inInterpolatedString = true
                    repeat(3) { out.append(strMark) }
                    i += 3
                }
                c == '"' -> { inString = true; inInterpolatedString = false; out.append(strMark); i++ }
                c == '{' && interpBraceStack.isNotEmpty() -> {
                    interpBraceStack[interpBraceStack.lastIndex] = interpBraceStack.last() + 1
                    out.append('{'); i++
                }
                c == '}' && interpBraceStack.isNotEmpty() -> {
                    val depth = interpBraceStack.last()
                    if (depth > 0) interpBraceStack[interpBraceStack.lastIndex] = depth - 1
                    else { interpBraceStack.removeLast(); inString = true; inInterpolatedString = true }
                    out.append('}'); i++
                }
                c == '\'' && !isIdentPrev(i) -> {
                    var charLitEnd = -1
                    if (i + 2 < source.length && source[i + 1] !in "\\'\n\r" && source[i + 2] == '\'') {
                        charLitEnd = i + 3
                    } else if (i + 3 < source.length && source[i + 1] == '\\') {
                        for (j in (i + 3) until minOf(source.length, i + 10)) {
                            val cj = source[j]
                            if (cj == '\n' || cj == '\r') break
                            if (cj == '\'') { charLitEnd = j + 1; break }
                        }
                    }
                    if (charLitEnd > i) { repeat(charLitEnd - i) { out.append(strMark) }; i = charLitEnd }
                    else { out.append(c); i++ }
                }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }

    private inline fun forEachImportedModule(strippedLines: List<String>, action: (lineIdx: Int, module: String) -> Unit) {
        for (idx in strippedLines.indices) {
            val match = leanImportLineRegex.matchEntire(strippedLines[idx]) ?: continue
            for (mod in match.groupValues[1].trim().split(whitespaceRegex)) {
                if (mod.isNotEmpty()) action(idx, mod)
            }
        }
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
            if (!relPath.endsWith(".lean") || relPath == "test/Test/AxiomAudit.lean" || relPath.startsWith(".lake/")) continue
            leanTexts[relPath] = inlineTexts[relPath] ?: sourceStore.readObjectBytes(entry.sha256).toString(Charsets.UTF_8)
        }
        return scanTexts(leanTexts, forbiddenTokens, exemptPaths)
    }

    fun findForbiddenTargetImports(
        normPath: String,
        rawLines: List<String>,
        strippedLines: List<String>,
    ): List<SourceViolation> {
        if (!moduleSpecsOrImplRegex.matches(normPath)) return emptyList()
        val out = mutableListOf<SourceViolation>()
        forEachImportedModule(strippedLines) { idx, mod ->
            if (mod == "Targets" || mod.startsWith("Targets.")) {
                out.add(SourceViolation(normPath, idx + 1, "import Targets", rawLines.getOrElse(idx) { "" }.trim().take(160)))
            }
        }
        return out
    }

    /**
     * Scans Lean source texts for any `import <moduleRoot>` or `import <moduleRoot>.*` statement
     * (after stripping Lean comments and string literals).
     */
    fun findImportsOfModuleRoot(leanTexts: Map<String, String>, moduleRoot: String): List<Pair<String, Int>> {
        val prefix = "$moduleRoot."
        val hits = mutableListOf<Pair<String, Int>>()
        for ((relPath, raw) in leanTexts.toSortedMap()) {
            val norm = FileUtils.normalizeRelativePath(relPath)
            val seenLines = hashSetOf<Int>()
            forEachImportedModule(stripLeanCommentsAndStrings(raw).split('\n')) { idx, mod ->
                if ((mod == moduleRoot || mod.startsWith(prefix)) && seenLines.add(idx)) {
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
            val rawLines = raw.split('\n')
            val strippedLines = stripLeanCommentsAndStrings(raw).split('\n')

            // Reverse-import ban (Specs/Impl importing Targets) is ALWAYS enforced, even on exemptPaths (stubs)!
            val targetImportViolations = findForbiddenTargetImports(norm, rawLines, strippedLines)
            violations.addAll(targetImportViolations)

            // Target files are NEVER exempt from sorry/axiom checks
            if (!norm.startsWith("src/Targets/") && norm in normalizedExempt) {
                if (targetImportViolations.isNotEmpty()) checkedFiles++
                continue
            }
            checkedFiles++

            for (idx in strippedLines.indices) {
                val cleanLine = strippedLines[idx]
                for ((token, regex) in tokenRegexes) {
                    if (regex.containsMatchIn(cleanLine)) {
                        violations.add(SourceViolation(norm, idx + 1, token, rawLines.getOrElse(idx) { "" }.trim().take(160)))
                    }
                }
            }
        }
        return SourceCheckResult(passed = violations.isEmpty(), checkedFiles = checkedFiles, violations = violations)
    }
}
