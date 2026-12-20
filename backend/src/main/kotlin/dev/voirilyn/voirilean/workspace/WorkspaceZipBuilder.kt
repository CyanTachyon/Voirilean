package dev.voirilyn.voirilean.workspace

import dev.voirilyn.voirilean.config.systemConfig
import dev.voirilyn.voirilean.dataClass.AuthUser
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.workDir
import kotlinx.datetime.Clock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@Serializable
private data class WorkspaceCredentials(
    val workspaceVersion: Int,
    val serverUrl: String,
    val userUuid: String,
    val username: String,
    val generatedAt: String,
)

class WorkspaceZipBuilder {
    private val logger = VoirileanLogger.getLogger<WorkspaceZipBuilder>()
    private val json = Json { prettyPrint = true; encodeDefaults = true }
    private val templateInitLock = Any()

    private val embeddedFiles = listOf(
        "AGENTS.md" to "AGENTS.md",
        "CLAUDE.md" to "CLAUDE.md",
        "GEMINI.md" to "GEMINI.md",
        "README.md" to "README.md",
        "gitignore.template" to ".gitignore",
        "scripts/voirilean.py" to "scripts/voirilean.py",
        "scripts/vl.sh" to "scripts/vl.sh",
        "scripts/vl.ps1" to "scripts/vl.ps1",
        "skills/voirilean-workflow/SKILL.md" to "skills/voirilean-workflow/SKILL.md",
        "skills/literature-aligned-planning/SKILL.md" to "skills/literature-aligned-planning/SKILL.md",
        "skills/genesis-formalization/SKILL.md" to "skills/genesis-formalization/SKILL.md",
        "skills/card-splitting-dag/SKILL.md" to "skills/card-splitting-dag/SKILL.md",
        "skills/lean-proof-and-notes/SKILL.md" to "skills/lean-proof-and-notes/SKILL.md",
        "templates/submit-terminal.example.json" to "templates/submit-terminal.example.json",
        "templates/genesis-split-spec.example.json" to "templates/genesis-split-spec.example.json",
        "templates/split.example.json" to "templates/split.example.json",
        "templates/create-card.example.json" to "templates/create-card.example.json",
        "templates/create-maintenance-card.example.json" to "templates/create-maintenance-card.example.json",
    )

    fun resolveTemplateDir(rawDir: String, baseWorkDir: File = workDir): File {
        val trimmed = rawDir.trim()
        require(trimmed.isNotEmpty()) { "system.workspaceTemplateDir must not be blank" }
        val f = File(trimmed)
        return (if (f.isAbsolute) f else File(baseWorkDir, trimmed)).canonicalFile
    }

    /**
     * Ensures [templateDir] exists and is non-empty by populating it with the embedded JAR defaults
     * when missing or empty. Never overwrites an already populated directory.
     */
    fun ensureTemplateDirPopulated(templateDir: File): Boolean = synchronized(templateInitLock) {
        if (templateDir.exists()) {
            check(templateDir.isDirectory) {
                "workspaceTemplateDir exists but is not a directory: ${templateDir.absolutePath}"
            }
            val existing = templateDir.listFiles()
                ?: error("Failed to list workspaceTemplateDir: ${templateDir.absolutePath}")
            if (existing.isNotEmpty()) return@synchronized false
        } else {
            templateDir.mkdirs()
        }

        for ((srcRel, outRel) in embeddedFiles) {
            val bytes = javaClass.getResourceAsStream("/agent-workspace/$srcRel")?.readAllBytes()
                ?: error("Missing embedded agent-workspace resource: $srcRel")
            val outFile = File(templateDir, outRel)
            outFile.parentFile?.mkdirs()
            val tmpFile = File(outFile.parentFile, ".tmp-${outFile.name}-${System.nanoTime()}")
            try {
                tmpFile.writeBytes(bytes)
                Files.move(tmpFile.toPath(), outFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (t: Throwable) {
                runCatching { tmpFile.delete() }
                throw t
            }
            if (outRel == "scripts/vl.sh" || outRel == "scripts/voirilean.py") {
                runCatching { outFile.setExecutable(true, false) }
            }
        }
        logger.info("Initialized default agent workspace template at ${templateDir.absolutePath} (${embeddedFiles.size} files)")
        true
    }

    fun ensureDefaultTemplateInitialized(): File {
        val dir = resolveTemplateDir(systemConfig.workspaceTemplateDir, workDir)
        ensureTemplateDirPopulated(dir)
        return dir
    }

    fun buildZip(user: AuthUser): ByteArray {
        val templateDir = resolveTemplateDir(systemConfig.workspaceTemplateDir, workDir)
        return buildZipForCredentials(
            username = user.username,
            workUuid = user.workUuid,
            publicBaseUrl = systemConfig.publicBaseUrl,
            templateDir = templateDir,
            workspaceVersion = systemConfig.workspaceVersion,
        )
    }

    @JvmOverloads
    fun buildZipForCredentials(
        username: String,
        workUuid: String,
        publicBaseUrl: String,
        templateDir: File,
        workspaceVersion: Int = 1,
    ): ByteArray {
        ensureTemplateDirPopulated(templateDir)

        val baos = ByteArrayOutputStream()
        val creds = WorkspaceCredentials(
            workspaceVersion = workspaceVersion,
            serverUrl = publicBaseUrl.trimEnd('/'),
            userUuid = workUuid,
            username = username,
            generatedAt = Clock.System.now().toString(),
        )
        val credsBytes = (json.encodeToString(creds) + "\n").toByteArray(Charsets.UTF_8)

        val base = templateDir.toPath()
        val files = templateDir.walkTopDown()
            .filter { it.isFile && !it.name.startsWith(".tmp-") }
            .map { file -> base.relativize(file.toPath()).toString().replace('\\', '/') to file }
            .filter { (rel, _) ->
                rel != ".voirilean/credentials.json" &&
                    rel != ".voirilean/managed-files.json" &&
                    rel != ".voirilean/session.json" &&
                    rel != "sessions" &&
                    !rel.startsWith("sessions/") &&
                    rel != "downloads" &&
                    !rel.startsWith("downloads/")
            }
            .sortedBy { (rel, _) -> rel }
            .toList()
        val managedPaths = files.map { (rel, _) -> rel }
        val managedFilesBytes = (json.encodeToString(managedPaths) + "\n").toByteArray(Charsets.UTF_8)

        ZipOutputStream(baos).use { zos ->
            for ((rel, file) in files) {
                writeEntry(zos, rel, file.readBytes())
            }
            writeEntry(zos, ".voirilean/managed-files.json", managedFilesBytes)
            writeEntry(zos, ".voirilean/credentials.json", credsBytes)
        }
        return baos.toByteArray()
    }

    private fun writeEntry(zos: ZipOutputStream, relPath: String, bytes: ByteArray) {
        val entry = ZipEntry(relPath)
        entry.size = bytes.size.toLong()
        zos.putNextEntry(entry)
        zos.write(bytes)
        zos.closeEntry()
    }
}
