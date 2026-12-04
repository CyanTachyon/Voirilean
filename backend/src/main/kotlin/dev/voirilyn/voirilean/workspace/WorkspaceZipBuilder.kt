package dev.voirilyn.voirilean.workspace

import dev.voirilyn.voirilean.config.systemConfig
import dev.voirilyn.voirilean.dataClass.AuthUser
import kotlinx.datetime.Clock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@Serializable
private data class WorkspaceCredentials(
    val protocolVersion: Int,
    val serverUrl: String,
    val userUuid: String,
    val username: String,
    val generatedAt: String,
)

class WorkspaceZipBuilder {
    private val json = Json { prettyPrint = true; encodeDefaults = true }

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
        "skills/genesis-formalization/SKILL.md" to "skills/genesis-formalization/SKILL.md",
        "skills/card-splitting-dag/SKILL.md" to "skills/card-splitting-dag/SKILL.md",
        "skills/lean-proof-and-notes/SKILL.md" to "skills/lean-proof-and-notes/SKILL.md",
        "templates/submit-terminal.example.json" to "templates/submit-terminal.example.json",
        "templates/genesis-split-spec.example.json" to "templates/genesis-split-spec.example.json",
        "templates/split.example.json" to "templates/split.example.json",
        "templates/create-card.example.json" to "templates/create-card.example.json",
    )

    fun buildZip(user: AuthUser): ByteArray {
        val baos = ByteArrayOutputStream()
        val creds = WorkspaceCredentials(
            protocolVersion = 1,
            serverUrl = systemConfig.publicBaseUrl.trimEnd('/'),
            userUuid = user.workUuid,
            username = user.username,
            generatedAt = Clock.System.now().toString(),
        )
        val credsBytes = (json.encodeToString(creds) + "\n").toByteArray(Charsets.UTF_8)

        ZipOutputStream(baos).use { zos ->
            val overrideDir = systemConfig.workspaceTemplateDir?.let { File(it) }?.takeIf { it.isDirectory }
            if (overrideDir != null) {
                val base = overrideDir.toPath()
                overrideDir.walkTopDown().filter { it.isFile }.forEach { file ->
                    val rel = base.relativize(file.toPath()).toString().replace('\\', '/')
                    if (rel == ".voirilean/credentials.json") return@forEach
                    val outRel = if (rel == "gitignore.template") ".gitignore" else rel
                    writeEntry(zos, outRel, file.readBytes())
                }
            } else {
                for ((srcRel, zipRel) in embeddedFiles) {
                    val bytes = javaClass.getResourceAsStream("/agent-workspace/$srcRel")?.readAllBytes()
                        ?: error("Missing embedded agent-workspace resource: $srcRel")
                    writeEntry(zos, zipRel, bytes)
                }
            }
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
