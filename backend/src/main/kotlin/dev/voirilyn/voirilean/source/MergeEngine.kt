package dev.voirilyn.voirilean.source

import dev.voirilyn.voirilean.dataClass.FileEntry
import dev.voirilyn.voirilean.dataClass.TreeManifest

class MergeEngine {
    sealed interface MergeResult {
        data class Merged(
            val manifest: TreeManifest,
            val changedFiles: List<String>,
        ) : MergeResult

        data class Conflict(
            val conflictFiles: List<String>,
            val reason: String,
        ) : MergeResult
    }

    fun threeWayMerge(
        base: TreeManifest,
        workspace: TreeManifest,
        mainline: TreeManifest,
        sourceStore: SourceStore,
        generatedPaths: Set<String> = emptySet(),
        excludedPrefixes: List<String> = emptyList(),
    ): MergeResult {
        val baseFiles = base.files
        val workFiles = workspace.files
        val mainFiles = mainline.files

        val deltaPaths = (baseFiles.keys + workFiles.keys)
            .distinct()
            .filter { p ->
                p !in generatedPaths &&
                    excludedPrefixes.none { p.startsWith(it) } &&
                    baseFiles[p]?.sha256 != workFiles[p]?.sha256
            }
            .sorted()

        val result = mainFiles.toMutableMap()
        val conflicts = mutableListOf<String>()

        for (path in deltaPaths) {
            val b = baseFiles[path]
            val w = workFiles[path]
            val m = mainFiles[path]

            when {
                m?.sha256 == b?.sha256 -> {
                    if (w == null) result.remove(path) else result[path] = w
                }
                m?.sha256 == w?.sha256 -> {
                    // Mainline already matches workspace identically
                }
                else -> {
                    conflicts.add(path)
                }
            }
        }

        if (conflicts.isNotEmpty()) {
            return MergeResult.Conflict(
                conflictFiles = conflicts,
                reason = "主线与当前会话修改了相同的路径: ${conflicts.joinToString(", ")}",
            )
        }

        return MergeResult.Merged(
            manifest = sourceStore.buildManifest(result),
            changedFiles = deltaPaths,
        )
    }
}
