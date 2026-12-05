package dev.voirilyn.voirilean.dashboard

import dev.voirilyn.voirilean.dataClass.DeclarationIndexEntry
import dev.voirilyn.voirilean.dataClass.LeanDeclaration
import dev.voirilyn.voirilean.dataClass.LeanModule

class LeanSourceIndexer {
    private val cacheLock = Any()
    private val maxCacheEntries = 512
    private val cache = object : LinkedHashMap<String, LeanModule>(maxCacheEntries, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LeanModule>?): Boolean =
            size > maxCacheEntries
    }

    fun indexLeanCached(path: String, sha256: String, sourceProvider: () -> String): LeanModule {
        val key = "$path:$sha256"
        synchronized(cacheLock) {
            cache[key]?.let { return it }
        }
        val parsed = indexLean(path, sourceProvider()).copy(blobHash = sha256)
        synchronized(cacheLock) {
            cache[key]?.let { return it }
            cache[key] = parsed
        }
        return parsed
    }

    fun maskLean(source: String): String {
        val len = source.length
        val out = source.toCharArray()
        var depth = 0
        var inString = false
        var lineComment = false
        fun blank(idx: Int) {
            if (source[idx] != '\n' && source[idx] != '\r') out[idx] = ' '
        }
        var i = 0
        while (i < len) {
            val c = source[i]
            val next = if (i + 1 < len) source[i + 1] else '\u0000'
            when {
                lineComment -> {
                    if (c == '\n') lineComment = false else blank(i)
                }
                depth > 0 -> {
                    if (c == '/' && next == '-') {
                        blank(i); blank(++i); depth++
                    } else if (c == '-' && next == '/') {
                        blank(i); blank(++i); depth--
                    } else blank(i)
                }
                inString -> {
                    blank(i)
                    if (c == '\\' && i + 1 < len) blank(++i)
                    else if (c == '"') inString = false
                }
                c == '/' && next == '-' -> {
                    blank(i); blank(++i); depth = 1
                }
                c == '-' && next == '-' -> {
                    blank(i); blank(++i); lineComment = true
                }
                c == '"' -> {
                    inString = true; blank(i)
                }
                c == '\'' -> {
                    val prev = if (i > 0) source[i - 1] else ' '
                    val afterIdent = i > 0 && (prev.isLetterOrDigit() || prev == '_' || prev == '\'' || prev == '»')
                    if (!afterIdent) {
                        var charEnd = -1
                        if (i + 2 < len && next != '\\' && next != '\'' && next != '\n' && next != '\r' && source[i + 2] == '\'') {
                            charEnd = i + 3
                        } else if (i + 3 < len && next == '\\') {
                            val maxScan = minOf(len, i + 10)
                            for (j in (i + 3) until maxScan) {
                                val cj = source[j]
                                if (cj == '\n' || cj == '\r') break
                                if (cj == '\'') {
                                    charEnd = j + 1
                                    break
                                }
                            }
                        }
                        if (charEnd > i) {
                            for (k in i until charEnd) blank(k)
                            i = charEnd - 1
                        }
                    }
                }
            }
            i++
        }
        return String(out)
    }

    private val boundaryRegex = Regex("""[ \t]*(?:@\[[^\]]*\]\s*)*(?:namespace|end|variable|theorem|lemma|def|abbrev|structure|class|inductive|instance)\b""")
    private val importRegex = Regex("""^\s*(?:public\s+)?import\s+([\w.]+)""", RegexOption.MULTILINE)
    private val commandRegex = Regex(
        """^[ \t]*(?:@\[[^\]]*\]\s*)*(?:(private|protected|noncomputable|unsafe|partial)\s+)*(namespace|section|end|variable|universe|theorem|lemma|def|abbrev|structure|class|inductive|instance|opaque|constant)\b[ \t]*([^\n]*)""",
        RegexOption.MULTILINE
    )
    private val nameRegex = Regex("""^(«[^»]+»|[\p{L}\p{N}_'.]+)""")

    private fun signatureEnd(masked: String, from: Int): Int {
        var depth = 0
        val limit = minOf(masked.length, from + 4000)
        for (i in from until limit) {
            val ch = masked[i]
            when (ch) {
                '(', '[', '{', '⟨' -> depth++
                ')', ']', '}', '⟩' -> if (depth > 0) depth--
            }
            if (depth == 0) {
                if (i + 1 < masked.length && masked[i] == ':' && masked[i + 1] == '=') return i
                if (masked.startsWith("where", i) && (i == 0 || !masked[i - 1].isLetterOrDigit())) {
                    val after = if (i + 5 < masked.length) masked[i + 5] else ' '
                    if (!after.isLetterOrDigit()) return i
                }
                if (i > from && ch == '\n' && boundaryRegex.matchAt(masked, i + 1) != null) {
                    return i
                }
            }
        }
        return limit
    }

    fun indexLean(path: String, source: String): LeanModule {
        val masked = maskLean(source)
        val imports = importRegex.findAll(masked).map { it.groupValues[1] }.toList()
        val declarations = mutableListOf<LeanDeclaration>()
        data class Scope(val name: String, val before: String, val context: List<String>)
        val scopes = ArrayDeque<Scope>()
        var namespace = ""
        var context = mutableListOf<String>()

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
                val n = tail.trim().split(Regex("\\s+")).firstOrNull().orEmpty()
                scopes.addLast(Scope(n, namespace, context.toList()))
                namespace = if (n.startsWith("_root_.")) n.removePrefix("_root_.") else listOf(namespace, n).filter { it.isNotEmpty() }.joinToString(".")
                continue
            }
            if (kind == "section") {
                val n = tail.trim().split(Regex("\\s+")).firstOrNull().orEmpty()
                scopes.addLast(Scope(n, namespace, context.toList()))
                continue
            }
            if (kind == "end") {
                if (scopes.isNotEmpty()) {
                    val s = scopes.removeLast()
                    namespace = s.before
                    context = s.context.toMutableList()
                }
                continue
            }
            if (kind == "variable" || kind == "universe") {
                val from = match.range.first
                val lineEnd = source.indexOf('\n', from).let { if (it < 0) source.length else it }
                val text = source.substring(from, lineEnd).trim()
                if (text.isNotEmpty()) context.add(text)
                continue
            }

            val from = match.range.first
            val lineNum = lineOf(from)
            val shortName = nameRegex.find(tail.trim())?.value ?: "$kind@$lineNum"
            val kindIdx = match.value.indexOf(kind)
            val end = signatureEnd(masked, from + kindIdx + kind.length)
            var sig = source.substring(from, end).trim()
            if (sig.length > 4000) sig = sig.take(4000) + " …"
            val prefix = source.substring(maxOf(0, from - 8000), from).trimEnd()
            val docStart = prefix.lastIndexOf("/--")
            val docstring = if (docStart >= 0) {
                Regex("""^/--\s*([\s\S]*?)\s*-/$""").find(prefix.substring(docStart))?.groupValues?.get(1)
            } else null
            val fullName = if (shortName.startsWith("_root_.")) shortName.removePrefix("_root_.")
            else listOf(namespace, shortName).filter { it.isNotEmpty() }.joinToString(".")
            val endLine = lineOf(end)
            declarations.add(
                LeanDeclaration(
                    name = fullName,
                    shortName = shortName,
                    kind = kind,
                    signature = sig,
                    line = lineNum,
                    endLine = endLine,
                    `private` = Regex("""(?:^|\s)private\s""").containsMatchIn(match.value),
                    docstring = docstring,
                    context = context.toList(),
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
