package dev.voirilyn.voirilean.dispatch

import dev.voirilyn.voirilean.config.runtimeConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.Projects
import dev.voirilyn.voirilean.database.WorkerNodes
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.source.SourceStore
import kotlinx.datetime.Clock

class RuntimeProvisionManager(
    private val projects: Projects,
    private val workerNodes: WorkerNodes,
    private val workerRegistry: WorkerRegistry,
    private val sourceStore: SourceStore,
    private val snapshotService: PanelSnapshotService,
) {
    private val logger = VoirileanLogger.getLogger<RuntimeProvisionManager>()

    suspend fun collectActiveRuntimeSpecs(): List<RuntimeSourceSpec> {
        return projects.listAll()
            .filter { it.status == ProjectStatus.ACTIVE || it.status == ProjectStatus.INITIALIZING }
            .distinctBy { it.runtimeEnvHash }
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
            if (spec.runtimeEnvHash in live.readyEnvs) continue
            if (spec.runtimeEnvHash in live.preparingEnvs) continue
            if (live.failedEnvs.containsKey(spec.runtimeEnvHash)) continue
            val diskFree = live.lastMetrics?.diskFreeBytes
            if (diskFree != null && diskFree < runtimeConfig.minFreeDiskBytesForProvision) {
                logger.warning("Skipping auto-provision on ${live.record.nodeName}: low disk ($diskFree bytes)")
                continue
            }
            logger.info("Dispatching CentralPrepareRuntime to ${live.record.nodeName} for env=${spec.runtimeEnvHash.take(12)} (${spec.leanToolchain})")
            workerRegistry.markRuntimePreparing(nodeId, spec.runtimeEnvHash, spec.leanToolchain)
            val sent = workerRegistry.sendFrame(
                nodeId,
                WorkerFrame.CentralPrepareRuntime(ts = Clock.System.now(), spec = spec)
            )
            if (!sent) {
                live.preparingEnvs.remove(spec.runtimeEnvHash)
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
            if (spec.runtimeEnvHash in live.readyEnvs) continue
            workerRegistry.sendFrame(
                live.record.id,
                WorkerFrame.CentralPrepareRuntime(ts = Clock.System.now(), spec = spec)
            )
        }
    }

    suspend fun handleWorkerRuntimeFrame(node: WorkerNodeRecord, frame: WorkerFrame) {
        when (frame) {
            is WorkerFrame.WorkerRuntimeProgress -> {
                workerRegistry.markRuntimePreparing(node.id, frame.runtimeEnvHash, frame.leanToolchain)
                logger.info("[${node.nodeName}] runtime ${frame.runtimeEnvHash.take(12)} (${frame.stage}): ${frame.message}")
            }
            is WorkerFrame.WorkerRuntimeReady -> {
                workerRegistry.markRuntimeReady(node.id, frame.runtimeEnvHash, frame.leanToolchain)
                val live = workerRegistry.getLive(node.id)
                if (live != null) {
                    workerNodes.updateRuntimeReport(
                        node.id,
                        live.readyEnvs.toList(),
                        live.preparingEnvs.toList(),
                        live.failedEnvs.toMap(),
                        live.envVersions.toMap(),
                    )
                }
                snapshotService.notifyWorkersChanged()
                logger.info("[${node.nodeName}] runtime READY: ${frame.runtimeEnvHash.take(12)} (${frame.leanToolchain})")
            }
            is WorkerFrame.WorkerRuntimeFailed -> {
                workerRegistry.markRuntimeFailed(node.id, frame.runtimeEnvHash, frame.leanToolchain, frame.reason)
                val live = workerRegistry.getLive(node.id)
                if (live != null) {
                    workerNodes.updateRuntimeReport(
                        node.id,
                        live.readyEnvs.toList(),
                        live.preparingEnvs.toList(),
                        live.failedEnvs.toMap(),
                        live.envVersions.toMap(),
                    )
                }
                snapshotService.notifyWorkersChanged()
                logger.warning("[${node.nodeName}] runtime FAILED (${frame.runtimeEnvHash.take(12)}): ${frame.reason}")
            }
            else -> Unit
        }
    }
}
