package dev.voirilyn.voirilean.route

import dev.voirilyn.voirilean.config.ConfigLoader
import dev.voirilyn.voirilean.config.systemConfig
import dev.voirilyn.voirilean.utils.HttpStatus
import dev.voirilyn.voirilean.utils.respond
import dev.voirilyn.voirilean.workDir
import io.ktor.http.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import java.io.File

fun resolveFrontendRootDir(rawDir: String, baseWorkDir: File): File? {
    val raw = rawDir.trim()
    if (raw.isEmpty()) return null
    val f = File(raw).let { if (it.isAbsolute) it else File(baseWorkDir, raw) }
    val canonical = f.canonicalFile
    val workCanonicalPath = baseWorkDir.canonicalFile.toPath()
    val canonicalPath = canonical.toPath()
    // Reject frontendDir pointing to workDir itself or any ancestor of workDir (e.g. ".." or "/").
    if (workCanonicalPath.startsWith(canonicalPath)) return null
    return if (canonical.isDirectory) canonical else null
}

fun Route.staticRoutes() {
    fun resolveFrontendDir(): File? = resolveFrontendRootDir(systemConfig.frontendDir, workDir)

    get("{...}") {
        val rawPath = call.request.local.uri.substringBefore('?')
        val rootPrefix = ConfigLoader.central.ktor.deployment.rootPath.trim().trimEnd('/')
        val path = if (rootPrefix.isNotEmpty() && (rawPath == rootPrefix || rawPath.startsWith("$rootPrefix/"))) {
            rawPath.removePrefix(rootPrefix)
        } else {
            rawPath
        }
        val cleanRel = path.trimStart('/')
        if (
            cleanRel == "api" || cleanRel.startsWith("api/") ||
            cleanRel == "work" || cleanRel.startsWith("work/") ||
            cleanRel == "ws/worker" || cleanRel.startsWith("ws/worker/") ||
            cleanRel == "mcp" || cleanRel.startsWith("mcp/") ||
            cleanRel == "oauth" || cleanRel.startsWith("oauth/") ||
            cleanRel == ".well-known" || cleanRel.startsWith(".well-known/")
        ) {
            call.respond(HttpStatus.NotFound)
            return@get
        }
        val root = resolveFrontendDir()
        if (root == null) {
            call.respond(HttpStatus.OK, mapOf("message" to "Voirilean 中央服务器已启动（未配置前端 dist 目录）"))
            return@get
        }
        val rootPath = root.canonicalFile.toPath()
        val candidate = if (cleanRel.isEmpty()) File(root, "index.html") else File(root, cleanRel)
        val candidateCanonical = candidate.canonicalFile
        val isSpaFallback: Boolean
        val target = if (candidate.isFile && candidateCanonical.toPath().startsWith(rootPath)) {
            isSpaFallback = cleanRel.isEmpty() || cleanRel == "index.html"
            candidateCanonical
        } else if (!cleanRel.contains('.')) {
            isSpaFallback = true
            File(root, "index.html").canonicalFile
        } else {
            call.respond(HttpStatus.NotFound)
            return@get
        }
        if (!target.isFile || !target.toPath().startsWith(rootPath)) {
            call.respond(HttpStatus.NotFound)
            return@get
        }
        val canonicalRel = rootPath.relativize(target.toPath()).toString().replace('\\', '/')
        val isImmutableHashed = !isSpaFallback && (
            canonicalRel.startsWith("chunks/") ||
                canonicalRel.startsWith("assets/")
            )
        call.response.header(
            HttpHeaders.CacheControl,
            if (isImmutableHashed) "public, max-age=31536000, immutable" else "no-cache"
        )
        call.respondFile(target)
    }
}
