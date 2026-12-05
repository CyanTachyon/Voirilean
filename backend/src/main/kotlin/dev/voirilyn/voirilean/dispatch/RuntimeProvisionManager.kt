package dev.voirilyn.voirilean.dispatch

import dev.voirilyn.voirilean.config.runtimeConfig
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.Projects
import dev.voirilyn.voirilean.database.WorkerNodes
import dev.voirilyn.voirilean.database.WorkerRuntimes
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.source.SourceStore
import kotlinx.datetime.Clock

class RuntimeProvisionManager(
    private val projects: Projects,
    private val workerNodes: WorkerNodes,
    private val workerRuntimes: WorkerRuntimes,
    private val workerRegistry: WorkerRegistry,
    private val sourceStore: SourceStore,
) {
    private val logger = VoirileanLogger.getLogger<RuntimeProvisionManager>()

    suspend fun collectActiveRuntimeSpecs(): List<RuntimeSourceSpec> {
        return projects.listAll()
            .filter { it.status == ProjectStatus.ACTIVE || it.status == ProjectStatus.INITIALIZING }
            .distinctBy { it.runtimeLockSha256 }
            .mapNotNull { p ->
                if (!sourceStore.hasProjectMainline(p.id)) null
                else runCatching { sourceStore.buildRuntimeSourceSpec(p.id) }.getOrNull()
            }
    }

    suspend fun provisionMissingForNode(nodeId: WorkerNodeId) {
        if (!runtimeConfig.autoProvision) return
        val live = workerRegistry.getLive(nodeId) ?: return
        if (!live.enabled) return
        val specs = collectActiveRuntimeSpecs()
        for (spec in specs) {
            if (spec.runtimeLockSha256 in live.readyLocks) continue
            if (spec.runtimeLockSha256 in live.preparingLocks) continue
            if (live.failedLocks.containsKey(spec.runtimeLockSha256)) continue
            val diskFree = live.lastMetrics?.diskFreeBytes
            if (diskFree != null && diskFree < runtimeConfig.minFreeDiskBytesForProvision) {
                logger.warning("Skipping auto-provision on ${live.record.nodeName}: low disk (${diskFree} bytes)")
                continue
            }
            logger.info("Dispatching CentralPrepareRuntime to ${live.record.nodeName} for lock=${spec.runtimeLockSha256.take(12)} (${spec.leanToolchain})")
            workerRegistry.markRuntimePreparing(nodeId, spec.runtimeLockSha256, spec.leanToolchain)
            val sent = workerRegistry.sendFrame(
                nodeId,
                WorkerFrame.CentralPrepareRuntime(ts = Clock.System.now(), spec = spec)
            )
            if (!sent) {
                live.preparingLocks.remove(spec.runtimeLockSha256)
            }
        }
    }

    suspend fun broadcastSpec(spec: RuntimeSourceSpec, forceNodeId: WorkerNodeId? = null) {
        val targets = if (forceNodeId != null) {
            listOfNotNull(workerRegistry.getLive(forceNodeId))
        } else {
            workerRegistry.listLive().filter { it.enabled }
        }
        for (live in targets) {
            if (spec.runtimeLockSha256 in live.readyLocks) continue
            workerRegistry.sendFrame(
                live.record.id,
                WorkerFrame.CentralPrepareRuntime(ts = Clock.System.now(), spec = spec)
            )
        }
    }

    suspend fun handleWorkerRuntimeFrame(node: WorkerNodeRecord, frame: WorkerFrame) {
        when (frame) {
            is WorkerFrame.WorkerRuntimeProgress -> {
                val live = workerRegistry.getLive(node.id)
                val alreadyPreparing = live?.preparingLocks?.contains(frame.runtimeLockSha256) == true
                workerRegistry.markRuntimePreparing(node.id, frame.runtimeLockSha256, frame.leanToolchain)
                if (!alreadyPreparing) {
                    workerRuntimes.upsertState(node.id, frame.runtimeLockSha256, frame.leanToolchain, "PREPARING")
                }
                logger.info("[${node.nodeName}] runtime ${frame.runtimeLockSha256.take(12)} (${frame.stage}): ${frame.message}")
            }
            is WorkerFrame.WorkerRuntimeReady -> {
                workerRuntimes.upsertState(node.id, frame.runtimeLockSha256, frame.leanToolchain, "READY", null)
                workerRegistry.markRuntimeReady(node.id, frame.runtimeLockSha256, frame.leanToolchain)
                val live = workerRegistry.getLive(node.id)
                if (live != null) {
                    workerNodes.updateRuntimeReport(
                        node.id,
                        live.readyLocks.toList(),
                        live.preparingLocks.toList(),
                        live.failedLocks.toMap(),
                        live.lockVersions.toMap(),
                    )
                }
                logger.info("[${node.nodeName}] runtime READY: ${frame.runtimeLockSha256.take(12)} (${frame.leanToolchain})")
            }
            is WorkerFrame.WorkerRuntimeFailed -> {
                workerRuntimes.upsertState(node.id, frame.runtimeLockSha256, frame.leanToolchain, "FAILED", frame.reason)
                workerRegistry.markRuntimeFailed(node.id, frame.runtimeLockSha256, frame.leanToolchain, frame.reason)
                val live = workerRegistry.getLive(node.id)
                if (live != null) {
                    workerNodes.updateRuntimeReport(
                        node.id,
                        live.readyLocks.toList(),
                        live.preparingLocks.toList(),
                        live.failedLocks.toMap(),
                        live.lockVersions.toMap(),
                    )
                }
                logger.warning("[${node.nodeName}] runtime FAILED (${frame.runtimeLockSha256.take(12)}): ${frame.reason}")
            }
            else -> Unit
        }
    }
}
