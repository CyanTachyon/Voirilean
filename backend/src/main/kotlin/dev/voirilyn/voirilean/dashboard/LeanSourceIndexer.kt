package dev.voirilyn.voirilean.dashboard

import dev.voirilyn.voirilean.dataClass.DeclarationIndexEntry
import dev.voirilyn.voirilean.dataClass.LeanDeclaration
import dev.voirilyn.voirilean.dataClass.LeanModule
import dev.voirilyn.voirilean.source.SourceChecks
import dev.voirilyn.voirilean.utils.LruCache

class LeanSourceIndexer {
    data class CompactLeanDecl(
        val name: String,
        val kind: String,
        val signature: String,
        val line: Int,
    ) {
        val shortName: String get() = name.substringAfterLast('.')
    }

    data class CompactLeanModule(
        val id: String,
        val path: String,
        val blobHash: String,
        val imports: List<String>,
        val declarations: List<CompactLeanDecl>,
    )

    // Full 4000-char signature cache for single-module inspection; compact 320-char cache sized to hold all active projects
    private val cache = LruCache<String, LeanModule>(maxEntries = 512, initialCapacity = 512)
    private val compactCache = LruCache<String, CompactLeanModule>(maxEntries = 12_000, initialCapacity = 2048)

    fun indexLeanCached(path: String, sha256: String, sourceProvider: () -> String): LeanModule =
        cache.getOrPut("$path:$sha256") {
            indexLean(path, sourceProvider(), maxSigLen = 4000).copy(blobHash = sha256)
        }

    fun indexCompactCached(path: String, sha256: String, sourceProvider: () -> String): CompactLeanModule =
        compactCache.getOrPut("$path:$sha256") {
            val full = cache["$path:$sha256"] ?: indexLean(path, sourceProvider(), maxSigLen = 320)
            CompactLeanModule(
                id = full.id,
                path = full.path,
                blobHash = sha256,
                imports = full.imports,
                declarations = full.declarations.map { d ->
                    CompactLeanDecl(d.name, d.kind, if (d.signature.length > 320) d.signature.take(320) else d.signature, d.line)
                },
            )
        }

    private val boundaryRegex = Regex("""[ \t]*(?:@\[[^\]]*\]\s*)*(?:namespace|end|variable|theorem|lemma|def|abbrev|structure|class|inductive|instance)\b""")
    private val importRegex = Regex("""^\s*(?:public\s+)?import\s+([\w.]+)""", RegexOption.MULTILINE)
    private val commandRegex = Regex(
        """^[ \t]*(?:@\[[^\]]*\]\s*)*(?:(private|protected|noncomputable|unsafe|partial)\s+)*(namespace|section|end|theorem|lemma|def|abbrev|structure|class|inductive|instance|opaque|constant)\b[ \t]*([^\n]*)""",
        RegexOption.MULTILINE
    )
    private val nameRegex = Regex("""^([\p{L}\p{N}_'.]+)""")
    private val whitespaceRegex = Regex("\\s+")

    private fun isIdentChar(c: Char): Boolean = c.isLetterOrDigit() || c == '_' || c == '\''

    private fun signatureEnd(masked: String, from: Int, maxScan: Int): Int {
        var depth = 0
        val limit = minOf(masked.length, from + maxScan)
        for (i in from until limit) {
            val ch = masked[i]
            when (ch) {
                '(', '[', '{', '⟨' -> depth++
                ')', ']', '}', '⟩' -> if (depth > 0) depth--
            }
            if (depth == 0) {
                if (i + 1 < masked.length && masked[i] == ':' && masked[i + 1] == '=') return i
                if (masked.startsWith("where", i) && (i == 0 || !isIdentChar(masked[i - 1]))) {
                    val after = if (i + 5 < masked.length) masked[i + 5] else ' '
                    if (!isIdentChar(after)) return i
                }
                if (i > from && ch == '\n' && boundaryRegex.matchAt(masked, i + 1) != null) {
                    return i
                }
            }
        }
        return limit
    }

    fun indexLean(path: String, source: String, maxSigLen: Int = 4000): LeanModule {
        val masked = SourceChecks.stripLeanCommentsAndStrings(source)
        val imports = importRegex.findAll(masked).map { it.groupValues[1] }.toList()
        val declarations = mutableListOf<LeanDeclaration>()
        val scopes = ArrayDeque<String>()
        var namespace = ""

        // Precompute newline offsets once for O(log L) line number lookup instead of O(N) substring count per declaration
        val lineStarts = mutableListOf(0)
        for (idx in source.indices) {
            if (source[idx] == '\n') lineStarts.add(idx + 1)
        }
        fun lineOf(offset: Int): Int {
            val pos = lineStarts.binarySearch(offset)
            return if (pos >= 0) pos + 1 else (-pos - 1)
        }

        for (match in commandRegex.findAll(masked)) {
            val kind = match.groupValues[2]
            val tail = match.groupValues[3]
            if (kind == "namespace") {
                val n = tail.trim().split(whitespaceRegex).firstOrNull().orEmpty()
                scopes.addLast(namespace)
                namespace = if (n.startsWith("_root_.")) n.removePrefix("_root_.") else listOf(namespace, n).filter { it.isNotEmpty() }.joinToString(".")
                continue
            }
            if (kind == "section") {
                scopes.addLast(namespace)
                continue
            }
            if (kind == "end") {
                if (scopes.isNotEmpty()) namespace = scopes.removeLast()
                continue
            }

            val from = match.range.first
            val lineNum = lineOf(from)
            val shortName = nameRegex.find(tail.trim())?.value ?: "$kind@$lineNum"
            val kindEnd = match.groups[2]?.range?.last?.plus(1) ?: (from + match.value.indexOf(kind) + kind.length)
            val end = signatureEnd(masked, kindEnd, maxSigLen + 64)
            var sig = source.substring(from, end).trim()
            if (sig.length > maxSigLen) sig = if (maxSigLen >= 4000) sig.take(maxSigLen) + " …" else sig.take(maxSigLen)
            val fullName = if (shortName.startsWith("_root_.")) shortName.removePrefix("_root_.")
            else listOf(namespace, shortName).filter { it.isNotEmpty() }.joinToString(".")
            declarations.add(
                LeanDeclaration(
                    name = fullName,
                    shortName = shortName,
                    kind = kind,
                    signature = sig,
                    line = lineNum,
                )
            )
        }

        val moduleId = path.removeSuffix(".lean").replace('/', '.')
        return LeanModule(
            id = moduleId,
            path = path,
            imports = imports,
            declarations = declarations,
            taskIds = emptyList(),
            declarationCount = declarations.size,
            declarationIndex = declarations.map { DeclarationIndexEntry(it.name, it.line) },
        )
    }
}
