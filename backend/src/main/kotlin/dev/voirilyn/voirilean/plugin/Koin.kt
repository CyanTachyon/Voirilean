@file:Suppress("PackageDirectoryMismatch")

package dev.voirilyn.voirilean.plugin.koin

import dev.voirilyn.voirilean.agent.AgentRunService
import dev.voirilyn.voirilean.agent.AgentSidecarClient
import dev.voirilyn.voirilean.dashboard.LeaderboardService
import dev.voirilyn.voirilean.dashboard.LeanSourceIndexer
import dev.voirilyn.voirilean.dashboard.OperationsQueryService
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dashboard.ProjectCodeStatsService
import dev.voirilyn.voirilean.dashboard.QueueMetricsService
import dev.voirilyn.voirilean.dashboard.UsageStatsService
import dev.voirilyn.voirilean.dispatch.CentralLocalExecutor
import dev.voirilyn.voirilean.dispatch.JobDispatcher
import dev.voirilyn.voirilean.dispatch.TelemetryStore
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.jobs.CardService
import dev.voirilyn.voirilean.jobs.CardSplitService
import dev.voirilyn.voirilean.jobs.JobAttemptProgressTracker
import dev.voirilyn.voirilean.jobs.JobService
import dev.voirilyn.voirilean.jobs.ProjectDependencyService
import dev.voirilyn.voirilean.jobs.ProjectService
import dev.voirilyn.voirilean.jobs.SessionLifecycleService
import dev.voirilyn.voirilean.mail.EmailService
import dev.voirilyn.voirilean.mcp.McpService
import dev.voirilyn.voirilean.source.GitMirrorService
import dev.voirilyn.voirilean.source.ProjectDocsService
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.source.WorkspaceManager
import dev.voirilyn.voirilean.storage.BuildArtifactStore
import dev.voirilyn.voirilean.storage.JobLogStore
import dev.voirilyn.voirilean.storage.StorageJanitor
import dev.voirilyn.voirilean.worker.AgentSandboxManager
import dev.voirilyn.voirilean.worker.BlobCache
import dev.voirilyn.voirilean.worker.BuildSeedCache
import dev.voirilyn.voirilean.worker.CgroupGuard
import dev.voirilyn.voirilean.worker.LeanExecutor
import dev.voirilyn.voirilean.worker.ProjectDependencyCache
import dev.voirilyn.voirilean.worker.SystemSampler
import dev.voirilyn.voirilean.worker.ToolchainManager
import dev.voirilyn.voirilean.worker.WorkerEngine
import dev.voirilyn.voirilean.worker.WorkerWsClient
import dev.voirilyn.voirilean.workspace.WorkerBundleService
import dev.voirilyn.voirilean.workspace.WorkspaceZipBuilder
import io.ktor.server.application.*
import org.koin.core.context.startKoin
import org.koin.dsl.bind
import org.koin.dsl.module
import org.koin.ktor.plugin.Koin
import org.koin.logger.slf4jLogger

fun Application.installCentralKoin() = install(Koin) {
    slf4jLogger()
    modules(module {
        single { this@installCentralKoin } bind Application::class
        single { SourceStore(get(), get()) }
        single { GitMirrorService(get(), get(), get()) }
        single { JobLogStore() }
        single { BuildArtifactStore() }
        single { JobAttemptProgressTracker() }
        single { WorkerRegistry() }
        single { TelemetryStore() }
        single { LeanSourceIndexer() }
        single { ProjectCodeStatsService(get(), get()) }
        single { PanelSnapshotService(get(), get(), get(), get(), get(), get(), get(), get()) }
        single { ProjectDependencyService(get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get()) }
        single { WorkspaceManager(get(), get(), get(), get(), get(), get()) }
        single { ProjectDocsService(get(), get(), get(), get(), get(), get()) }
        single { OperationsQueryService(get(), get(), get(), get(), get(), get(), get(), get(), get()) }
        single { QueueMetricsService(get(), get(), get()) }
        single { LeaderboardService(get(), get(), get(), get(), get(), get()) }
        single { UsageStatsService(get(), get(), get(), get(), get(), get(), get(), get()) }
        single { ProjectService(get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get()) }
        single { CardSplitService(get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get()) }
        single { JobService(get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get()) }
        single { SessionLifecycleService(get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get()) }
        single { CardService(get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get()) }
        single { JobDispatcher(get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get()) }
        single { BlobCache(fallbackReader = { sha -> runCatching { get<SourceStore>().readObjectBytes(sha) }.getOrNull() }) }
        single { BuildSeedCache() }
        single { ProjectDependencyCache() }
        single { CgroupGuard() }
        single { SystemSampler() }
        single { ToolchainManager() }
        single {
            val artifactStore = get<BuildArtifactStore>()
            LeanExecutor(
                blobCache = get(),
                buildSeedCache = get(),
                toolchainManager = get(),
                artifactBlobCache = BlobCache(
                    fallbackReader = { sha -> artifactStore.readBlobOrNull(sha) },
                    fallbackHas = { sha -> artifactStore.hasBlob(sha) },
                ),
                projectDependencyCache = get(),
            )
        }
        single { AgentSandboxManager() }
        single { WorkerEngine(get(), get(), get(), get(), get(), get()) }
        single { CentralLocalExecutor(get(), get(), get(), get(), get(), get(), get(), agentRunServiceProvider = { get() }) }
        single { WorkspaceZipBuilder() }
        single { AgentSidecarClient() }
        single { AgentRunService(get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get()) }
        single { McpService(get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get()) }
        single { EmailService(get()) }
        single { WorkerBundleService(onStateChanged = { get<PanelSnapshotService>().notifyWorkersChanged() }) }
        single { StorageJanitor(get(), get(), get(), get(), get(), get(), get(), get(), get()) }
    })
}

fun startWorkerKoin() = startKoin {
    modules(module {
        single { BlobCache() }
        single { BuildSeedCache() }
        single { ProjectDependencyCache() }
        single { CgroupGuard() }
        single { SystemSampler() }
        single { ToolchainManager() }
        single { LeanExecutor(get(), get(), get(), projectDependencyCache = get()) }
        single { AgentSandboxManager() }
        single { WorkerEngine(get(), get(), get(), get(), get(), get()) }
        single { WorkerWsClient(get(), get(), get()) }
    })
}
