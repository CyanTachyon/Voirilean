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
        val parsed = indexLean(path, sourceProvider()).copy(sourceFingerprint = sha256)
        synchronized(cacheLock) {
            cache[key]?.let { return it }
            cache[key] = parsed
        }
        return parsed
    }

    fun maskLean(source: String): String {
        val out = source.toCharArray()
        var depth = 0
        var inString = false
        var lineComment = false
        fun blank(i: Int) {
            if (source[i] != '\n' && source[i] != '\r') out[i] = ' '
        }
        var i = 0
        while (i < source.length) {
            val pair = if (i + 1 < source.length) source.substring(i, i + 2) else ""
            when {
                lineComment -> {
                    if (source[i] == '\n') lineComment = false else blank(i)
                }
                depth > 0 -> {
                    if (pair == "/-") {
                        blank(i); blank(++i); depth++
                    } else if (pair == "-/") {
                        blank(i); blank(++i); depth--
                    } else blank(i)
                }
                inString -> {
                    blank(i)
                    if (source[i] == '\\' && i + 1 < source.length) blank(++i)
                    else if (source[i] == '"') inString = false
                }
                pair == "/-" -> {
                    blank(i); blank(++i); depth = 1
                }
                pair == "--" -> {
                    blank(i); blank(++i); lineComment = true
                }
                source[i] == '"' -> {
                    inString = true; blank(i)
                }
            }
            i++
        }
        return String(out)
    }

    private val boundaryRegex = Regex("""^\s*(?:@\[[^\]]*\]\s*)*(?:namespace|end|variable|theorem|lemma|def|abbrev|structure|class|inductive|instance)\b""")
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
                if (i > from && ch == '\n' && boundaryRegex.find(masked.substring(i + 1))?.range?.first == 0) {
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
            val lineNum = source.substring(0, from).count { it == '\n' } + 1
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
            val endLine = source.substring(0, end).count { it == '\n' } + 1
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
