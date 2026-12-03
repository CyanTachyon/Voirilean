package dev.voirilyn.voirilean.source

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.database.Revisions
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.ReentrantLock
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class SourceStore : KoinComponent {
    private val logger = VoirileanLogger.getLogger<SourceStore>()
    private val revisions: Revisions by inject()

    val integrationLock = ReentrantLock()

    val storeDir: File get() = File(dataDir, "source-store")
    val objectsDir: File get() = File(storeDir, "objects")
    val revisionsDir: File get() = File(storeDir, "revisions")
    val currentPointerFile: File get() = File(storeDir, "current.json")
    val mainlineDir: File get() = File(dataDir, "mainline")
    val workspacesDir: File get() = File(dataDir, "workspaces")
    val jobsDir: File get() = File(dataDir, "jobs")
    val runtimeLockFile: File get() = File(dataDir, "runtime.lock")

    private val ignoredDirs = setOf(".git", ".lake", ".voirilean", ".agent-work", "__pycache__", "node_modules", "dist")

    fun runtimeLockSha256(): String? =
        if (runtimeLockFile.isFile) FileUtils.sha256File(runtimeLockFile) else null

    suspend fun ensureInitialized() {
        integrationLock.withLock {
            storeDir.mkdirs()
            objectsDir.mkdirs()
            revisionsDir.mkdirs()
            mainlineDir.mkdirs()
            workspacesDir.mkdirs()
            jobsDir.mkdirs()

            if (!currentPointerFile.exists()) {
                val manifest = ingestDirectory(mainlineDir)
                val revId = RevisionId.random()
                val manifestRel = writeRevisionManifest(revId, manifest)
                val dbLatest = revisions.findLatest()
                val seq = if (dbLatest == null) {
                    revisions.insertRevision(
                        id = revId,
                        parentId = null,
                        cardId = null,
                        sessionId = null,
                        acceptanceId = null,
                        authorUserId = null,
                        treeHash = manifest.treeHash,
                        manifestPath = manifestRel,
                        changedPaths = manifest.files.keys.sorted(),
                        summary = "Initial mainline import",
                    ).seq
                } else {
                    val existingManifest = loadManifest(dbLatest.manifestPath)
                    val ptr = CurrentRevisionPointer(dbLatest.id, dbLatest.seq, existingManifest.treeHash)
                    FileUtils.atomicWriteText(currentPointerFile, dataJson.encodeToString(ptr))
                    materializeTree(existingManifest, mainlineDir)
                    return@withLock
                }
                val ptr = CurrentRevisionPointer(revId, seq, manifest.treeHash)
                FileUtils.atomicWriteText(currentPointerFile, dataJson.encodeToString(ptr))
                logger.info("Initialized SourceStore with revision=${revId} (${manifest.files.size} files)")
            }
        }
    }

    fun currentPointer(): CurrentRevisionPointer {
        if (!currentPointerFile.exists()) error("SourceStore is not initialized")
        return dataJson.decodeFromString(currentPointerFile.readText())
    }

    fun currentManifest(): TreeManifest {
        val ptr = currentPointer()
        val rel = "source-store/revisions/${ptr.revisionId}.json"
        return loadManifest(rel)
    }

    fun revisionManifest(revisionId: RevisionId): TreeManifest =
        loadManifest("source-store/revisions/${revisionId}.json")

    fun loadManifest(relativeToDataDir: String): TreeManifest {
        val file = FileUtils.resolveSafePath(dataDir, relativeToDataDir)
        if (!file.isFile) error("Manifest not found: $relativeToDataDir")
        return dataJson.decodeFromString(file.readText())
    }

    fun writeRevisionManifest(revisionId: RevisionId, manifest: TreeManifest): String {
        val rel = "source-store/revisions/${revisionId}.json"
        val file = File(dataDir, rel)
        FileUtils.atomicWriteText(file, dataJson.encodeToString(manifest))
        return rel
    }

    fun writeJobManifest(relativeToDataDir: String, manifest: TreeManifest) {
        val file = FileUtils.resolveSafePath(dataDir, relativeToDataDir)
        FileUtils.atomicWriteText(file, dataJson.encodeToString(manifest))
    }

    fun blobFile(sha256: String): File {
        require(sha256.length == 64) { "Invalid sha256: $sha256" }
        return File(File(objectsDir, sha256.substring(0, 2)), sha256)
    }

    fun putObjectBytes(bytes: ByteArray): FileEntry {
        val sha = FileUtils.sha256Hex(bytes)
        val dst = blobFile(sha)
        if (!dst.exists()) {
            FileUtils.atomicWriteBytes(dst, bytes)
        }
        return FileEntry(sha256 = sha, size = bytes.size.toLong())
    }

    fun putObjectFile(file: File): FileEntry {
        val bytes = file.readBytes()
        return putObjectBytes(bytes)
    }

    fun readObjectBytes(sha256: String): ByteArray {
        val f = blobFile(sha256)
        if (!f.isFile) error("Object blob missing: $sha256")
        return f.readBytes()
    }

    fun computeTreeHash(files: Map<String, FileEntry>): String {
        val canonical = files.entries
            .sortedBy { it.key }
            .joinToString("\n") { (path, entry) -> "$path:${entry.sha256}:${entry.size}" }
        return FileUtils.sha256Hex(canonical)
    }

    fun buildManifest(files: Map<String, FileEntry>): TreeManifest {
        val sorted = files.toSortedMap()
        return TreeManifest(treeHash = computeTreeHash(sorted), files = sorted)
    }

    fun ingestDirectory(dir: File): TreeManifest {
        val map = sortedMapOf<String, FileEntry>()
        if (dir.exists()) {
            val base = dir.toPath()
            dir.walkTopDown()
                .onEnter { sub ->
                    !Files.isSymbolicLink(sub.toPath()) && sub.name !in ignoredDirs
                }
                .forEach { file ->
                    if (file.isFile && !Files.isSymbolicLink(file.toPath())) {
                        val rel = base.relativize(file.toPath()).toString().replace('\\', '/')
                        if (!rel.startsWith("scratch/")) {
                            map[rel] = putObjectFile(file)
                        }
                    }
                }
        }
        return buildManifest(map)
    }

    fun checkoutRevision(revisionId: RevisionId, targetDir: File) {
        val manifest = revisionManifest(revisionId)
        materializeTree(manifest, targetDir)
    }

    fun materializeTree(manifest: TreeManifest, targetDir: File) {
        if (targetDir.exists()) {
            FileUtils.deleteRecursivelySafe(targetDir)
        }
        targetDir.mkdirs()
        for ((relPath, entry) in manifest.files) {
            val dst = FileUtils.resolveSafePath(targetDir, relPath)
            dst.parentFile?.mkdirs()
            val src = blobFile(entry.sha256)
            if (!src.isFile) error("Missing object blob ${entry.sha256} for $relPath")
            Files.copy(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    fun syncMainline(manifest: TreeManifest) {
        mainlineDir.mkdirs()
        val desired = manifest.files
        val base = mainlineDir.toPath()
        // Delete removed files
        mainlineDir.walkTopDown()
            .onEnter { !Files.isSymbolicLink(it.toPath()) && it.name !in ignoredDirs }
            .filter { it.isFile }
            .forEach { file ->
                val rel = base.relativize(file.toPath()).toString().replace('\\', '/')
                if (rel !in desired) {
                    file.delete()
                }
            }
        // Write added or updated files
        for ((rel, entry) in desired) {
            val dst = FileUtils.resolveSafePath(mainlineDir, rel)
            if (!dst.isFile || FileUtils.sha256File(dst) != entry.sha256) {
                val src = blobFile(entry.sha256)
                dst.parentFile?.mkdirs()
                val tmp = Files.createTempFile(dst.parentFile!!.toPath(), ".sync-", ".tmp")
                try {
                    Files.copy(src.toPath(), tmp, StandardCopyOption.REPLACE_EXISTING)
                    Files.move(tmp, dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    Files.deleteIfExists(tmp)
                }
            }
        }
    }

    suspend fun publishNewRevision(
        expectedParent: RevisionId,
        newManifest: TreeManifest,
        cardId: CardId,
        sessionId: SessionId,
        acceptanceId: AcceptanceId,
        authorUserId: UserId,
        changedPaths: List<String>,
        summary: String,
    ): RevisionRecord {
        val current = currentPointer()
        if (current.revisionId != expectedParent) {
            error("Mainline advanced concurrently (expected=$expectedParent, actual=${current.revisionId})")
        }
        val newRevId = RevisionId.random()
        val manifestRel = writeRevisionManifest(newRevId, newManifest)
        val record = revisions.insertRevision(
            id = newRevId,
            parentId = expectedParent,
            cardId = cardId,
            sessionId = sessionId,
            acceptanceId = acceptanceId,
            authorUserId = authorUserId,
            treeHash = newManifest.treeHash,
            manifestPath = manifestRel,
            changedPaths = changedPaths,
            summary = summary,
        )
        syncMainline(newManifest)
        val ptr = CurrentRevisionPointer(newRevId, record.seq, newManifest.treeHash)
        FileUtils.atomicWriteText(currentPointerFile, dataJson.encodeToString(ptr))
        return record
    }
}
