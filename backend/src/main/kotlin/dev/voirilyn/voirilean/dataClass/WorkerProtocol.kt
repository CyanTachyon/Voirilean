package dev.voirilyn.voirilean.dataClass

import kotlinx.datetime.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.nio.ByteBuffer

@Serializable
sealed interface WorkerFrame {
    val ts: Instant

    @Serializable
    data class HardwareProfile(
        val cpuCores: Int,
        val memoryTotalBytes: Long,
        val diskTotalBytes: Long,
        val recommendedSlots: Int,
        val hardwareMaxSlots: Int,
    )

    @Serializable
    data class RunningJobBrief(
        val jobId: String,
        val slotIndex: Int,
        val phase: JobPhase,
    )

    @Serializable
    data class TelemetryMetrics(
        val cpuPercent: Double,
        val memoryUsedBytes: Long,
        val memoryTotalBytes: Long,
        val diskUsedBytes: Long,
        val diskFreeBytes: Long,
        val diskTotalBytes: Long,
        val rxBytesPerSec: Double,
        val txBytesPerSec: Double,
    )

    @Serializable
    @SerialName("worker.hello")
    data class WorkerHello(
        override val ts: Instant,
        val protocolVersion: Int,
        val machineId: String,
        val nodeName: String,
        val hostname: String,
        val readyLocks: List<String> = emptyList(),
        val preparingLocks: List<String> = emptyList(),
        val failedLocks: Map<String, String> = emptyMap(),
        val lockVersions: Map<String, String> = emptyMap(),
        val sandboxed: Boolean,
        val hardware: HardwareProfile,
        val runningJobs: List<RunningJobBrief> = emptyList(),
    ) : WorkerFrame

    @Serializable
    @SerialName("central.welcome")
    data class CentralWelcome(
        override val ts: Instant,
        val nodeId: String,
        val requiredLocks: List<RuntimeSourceSpec> = emptyList(),
        val enabled: Boolean,
        val configuredSlots: Int,
        val allowDiagnostic: Boolean,
        val allowAcceptance: Boolean,
        val heartbeatIntervalSeconds: Long,
        val blobChunkBytes: Int,
    ) : WorkerFrame

    @Serializable
    @SerialName("central.config_update")
    data class CentralConfigUpdate(
        override val ts: Instant,
        val enabled: Boolean,
        val configuredSlots: Int,
        val allowDiagnostic: Boolean,
        val allowAcceptance: Boolean,
    ) : WorkerFrame

    @Serializable
    @SerialName("worker.heartbeat")
    data class WorkerHeartbeat(
        override val ts: Instant,
        val metrics: TelemetryMetrics,
        val busySlots: List<Int>,
        val freeSlots: List<Int>,
        val runningJobIds: List<String>,
        val readyLocks: List<String> = emptyList(),
        val preparingLocks: List<String> = emptyList(),
        val failedLocks: Map<String, String> = emptyMap(),
        val lockVersions: Map<String, String> = emptyMap(),
    ) : WorkerFrame

    @Serializable
    @SerialName("central.prepare_runtime")
    data class CentralPrepareRuntime(
        override val ts: Instant,
        val spec: RuntimeSourceSpec,
    ) : WorkerFrame

    @Serializable
    @SerialName("worker.runtime_progress")
    data class WorkerRuntimeProgress(
        override val ts: Instant,
        val runtimeLockSha256: String,
        val leanToolchain: String,
        val stage: String,
        val message: String,
    ) : WorkerFrame

    @Serializable
    @SerialName("worker.runtime_ready")
    data class WorkerRuntimeReady(
        override val ts: Instant,
        val runtimeLockSha256: String,
        val leanToolchain: String,
    ) : WorkerFrame

    @Serializable
    @SerialName("worker.runtime_failed")
    data class WorkerRuntimeFailed(
        override val ts: Instant,
        val runtimeLockSha256: String,
        val leanToolchain: String,
        val reason: String,
    ) : WorkerFrame

    @Serializable
    @SerialName("central.job_assign")
    data class CentralJobAssign(
        override val ts: Instant,
        val jobId: String,
        val category: JobCategory,
        val kind: String,
        val projectId: ProjectId,
        val targetPath: String? = null,
        val checkTargetOnly: Boolean = false,
        val allowSorryPaths: List<String> = emptyList(),
        val sourceTreeHash: String,
        val runtimeLockSha256: String,
        val leanToolchain: String,
        val allowedAxioms: List<String>,
        val forbiddenTokens: List<String>,
        val maxSeconds: Long,
        val manifest: Map<String, FileEntry>,
    ) : WorkerFrame

    @Serializable
    @SerialName("worker.job_accepted")
    data class WorkerJobAccepted(
        override val ts: Instant,
        val jobId: String,
        val slotIndex: Int,
        val memoryBudgetBytes: Long,
        val threads: Int,
        val missingBlobs: List<String>,
    ) : WorkerFrame

    @Serializable
    @SerialName("worker.job_rejected")
    data class WorkerJobRejected(
        override val ts: Instant,
        val jobId: String,
        val retryable: Boolean,
        val reason: String,
    ) : WorkerFrame

    @Serializable
    @SerialName("central.blobs_complete")
    data class CentralBlobsComplete(
        override val ts: Instant,
        val jobId: String,
        val sentCount: Int,
    ) : WorkerFrame

    @Serializable
    @SerialName("worker.job_progress")
    data class WorkerJobProgress(
        override val ts: Instant,
        val jobId: String,
        val phase: JobPhase,
        val logOffset: Long,
        val logChunk: String,
    ) : WorkerFrame

    @Serializable
    @SerialName("worker.job_result")
    data class WorkerJobResult(
        override val ts: Instant,
        val jobId: String,
        val category: JobCategory,
        val state: String,
        val exitCode: Int?,
        val sourceTreeHash: String,
        val runtimeLockSha256: String?,
        val auditPassed: Boolean,
        val auditedDeclarations: Int,
        val buildSeedUsed: Boolean,
        val oomKilled: Boolean,
        val retryable: Boolean,
        val durationMs: Long,
        val reason: String?,
        val prepareMs: Long? = null,
        val buildMs: Long? = null,
        val auditMs: Long? = null,
    ) : WorkerFrame

    @Serializable
    @SerialName("central.job_cancel")
    data class CentralJobCancel(
        override val ts: Instant,
        val jobId: String,
        val reason: String,
    ) : WorkerFrame

    @Serializable
    @SerialName("worker.cancel_ack")
    data class WorkerCancelAck(
        override val ts: Instant,
        val jobId: String,
        val state: String,
    ) : WorkerFrame
}

@Serializable
data class RuntimeSourceSpec(
    val runtimeLockSha256: String,
    val leanToolchain: String,
    val lakefileToml: String,
    val lakeManifestJson: String? = null,
)

@Serializable
enum class JobCategory {
    DIAGNOSTIC,
    ACCEPTANCE,
}

object BlobBinaryCodec {
    private val MAGIC = byteArrayOf('V'.code.toByte(), 'L'.code.toByte(), 'B'.code.toByte(), 'L'.code.toByte())
    const val HEADER_BYTES = 52

    data class DecodedChunk(
        val sha256Bytes: ByteArray,
        val totalSize: Long,
        val offset: Long,
        val payload: ByteArray,
    )

    fun encode(sha256Bytes: ByteArray, totalSize: Long, offset: Long, payload: ByteArray, length: Int = payload.size): ByteArray {
        require(sha256Bytes.size == 32) { "SHA-256 digest must be 32 bytes" }
        val buf = ByteBuffer.allocate(HEADER_BYTES + length)
        buf.put(MAGIC)
        buf.put(sha256Bytes)
        buf.putLong(totalSize)
        buf.putLong(offset)
        buf.put(payload, 0, length)
        return buf.array()
    }

    fun decode(bytes: ByteArray): DecodedChunk {
        require(bytes.size >= HEADER_BYTES) { "Blob frame too small" }
        for (i in 0..3) {
            require(bytes[i] == MAGIC[i]) { "Invalid blob frame magic" }
        }
        val buf = ByteBuffer.wrap(bytes)
        buf.position(4)
        val digest = ByteArray(32)
        buf.get(digest)
        val totalSize = buf.getLong()
        val offset = buf.getLong()
        val payload = ByteArray(bytes.size - HEADER_BYTES)
        buf.get(payload)
        return DecodedChunk(digest, totalSize, offset, payload)
    }
}
