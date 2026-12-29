package dev.voirilyn.voirilean.dataClass

import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

@Serializable
enum class LlmAuthType { API_KEY, OAUTH }

@Serializable
enum class AgentRunStatus {
    QUEUED, STARTING, RUNNING, WAITING, COMPLETED, STOPPED, FAILED;
    fun isActive(): Boolean = this == QUEUED || this == STARTING || this == RUNNING || this == WAITING
}

@Serializable
data class CatalogModelInfo(
    val id: String,
    val name: String,
    val reasoning: Boolean = false,
    val vision: Boolean = false,
    val contextWindow: Int = 128_000,
    val thinkingLevels: List<String> = emptyList(),
)

@Serializable
data class CatalogProviderView(
    val id: String,
    val name: String,
    val baseUrl: String? = null,
    val supportsApiKey: Boolean = true,
    val supportsOAuth: Boolean = false,
    val oauthLabel: String? = null,
    val isSubscription: Boolean = false,
    val defaultModelId: String? = null,
    val models: List<CatalogModelInfo> = emptyList(),
)

data class UserLlmProfileRecord(
    val id: String,
    val userId: UserId,
    val name: String,
    val provider: String,
    val authType: LlmAuthType,
    val baseUrl: String?,
    val userAgent: String? = null,
    val apiKeyEnc: String,
    val keyHint: String,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    fun toView() = UserLlmProfileView(id, name, provider, authType, baseUrl, userAgent, keyHint, createdAt, updatedAt)
}

@Serializable
data class UserLlmProfileView(
    val id: String,
    val name: String,
    val provider: String,
    val authType: LlmAuthType = LlmAuthType.API_KEY,
    val baseUrl: String? = null,
    val userAgent: String? = null,
    val keyHint: String,
    val createdAt: Instant,
    val updatedAt: Instant,
)

@Serializable
data class UpsertLlmProfileRequest(
    val name: String,
    val provider: String,
    val baseUrl: String? = null,
    val userAgent: String? = null,
    val apiKey: String? = null,
)

@Serializable
data class TestLlmProfileRequest(
    val profileId: String? = null,
    val provider: String? = null,
    val baseUrl: String? = null,
    val userAgent: String? = null,
    val model: String? = null,
    val apiKey: String? = null,
)

@Serializable
data class TestLlmProfileResponse(
    val ok: Boolean,
    val latencyMs: Long = 0L,
    val replyPreview: String? = null,
    val error: String? = null,
)

@Serializable
data class StartOAuthFlowRequest(
    val provider: String,
    val profileId: String? = null,
    val name: String? = null,
    val baseUrl: String? = null,
    val userAgent: String? = null,
)

@Serializable
data class SubmitOAuthInputRequest(val value: String)

@Serializable
data class OAuthFlowStatusView(
    val flowId: String,
    val provider: String,
    val status: String,
    val deviceCode: String? = null,
    val verificationUri: String? = null,
    val authUrl: String? = null,
    val instructions: String? = null,
    val promptMessage: String? = null,
    val promptPlaceholder: String? = null,
    val expiresInSeconds: Int? = null,
    val error: String? = null,
    val profile: UserLlmProfileView? = null,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class AgentRunRoundMeta(
    val round: Int,
    val projectId: String? = null,
    val cardCode: String,
    val sessionId: String? = null,
    val workerNodeId: String? = null,
    @EncodeDefault val status: String = "RUNNING",
    @EncodeDefault val startOffset: Long = 0L,
    val endOffset: Long? = null,
    @EncodeDefault val stepCount: Int = 0,
    @EncodeDefault val totalTokens: Long = 0L,
    val startedAt: String? = null,
    val finishedAt: String? = null,
)

@Serializable
data class AgentRunSummary(
    val id: String,
    val userId: UserId,
    val username: String? = null,
    val projectId: ProjectId? = null,
    val profileId: String? = null,
    val profileName: String? = null,
    val model: String? = null,
    val reasoningEffort: String? = null,
    val targetCardCode: String? = null,
    val waitWhenIdle: Boolean = false,
    val autoGiveUpOnFailure: Boolean = true,
    val workerNodeId: WorkerNodeId? = null,
    val workerNodeName: String? = null,
    val sandboxId: String? = null,
    val currentSessionId: SessionId? = null,
    val resumable: Boolean = false,
    val status: AgentRunStatus,
    val cardsCompleted: Int = 0,
    val maxCards: Int = 1,
    val stepCount: Int = 0,
    val maxSteps: Int = 0,
    val promptTokens: Long = 0L,
    val completionTokens: Long = 0L,
    val cachedTokens: Long = 0L,
    val cacheWriteTokens: Long = 0L,
    val contextTokens: Int = 0,
    val contextWindow: Int? = null,
    val maxTotalTokens: Long = 0L,
    val maxDurationMinutes: Int = 360,
    val elapsedMs: Long = 0L,
    val extraInstruction: String? = null,
    val rounds: List<AgentRunRoundMeta> = emptyList(),
    val stopReason: String? = null,
    val startedAt: Instant? = null,
    val finishedAt: Instant? = null,
    val createdAt: Instant,
) {
    fun totalTokens(): Long = promptTokens + completionTokens + cachedTokens + cacheWriteTokens
    fun withinBudget(steps: Int = stepCount, totalTok: Long = totalTokens()): Boolean =
        (maxSteps <= 0 || steps < maxSteps) && (maxTotalTokens <= 0L || totalTok < maxTotalTokens)
    fun remainingDurationMs(now: Instant = Clock.System.now()): Long {
        val budgetMs = maxDurationMinutes.coerceAtLeast(1) * 60_000L
        val segMs = if (status.isActive() && startedAt != null) (now - startedAt).inWholeMilliseconds.coerceAtLeast(0L) else 0L
        return (budgetMs - elapsedMs - segMs).coerceAtLeast(0L)
    }
}

@Serializable
data class AgentRunsPageResponse(
    val runs: Slice<AgentRunSummary>,
    val activeCount: Int = 0,
    val totalCount: Int = 0,
)

@Serializable
data class StartAgentRunRequest(
    val projectId: ProjectId? = null,
    val profileId: String,
    val model: String,
    val reasoningEffort: String? = null,
    val targetCardCode: String? = null,
    val resumeSessionId: String? = null,
    val workerNodeId: String? = null,
    val waitWhenIdle: Boolean = false,
    val autoGiveUpOnFailure: Boolean = true,
    val maxCards: Int? = null,
    val maxSteps: Int? = null,
    val maxTotalTokens: Long? = null,
    val maxDurationMinutes: Int? = null,
    val extraInstruction: String? = null,
)

@Serializable
data class StopAgentRunRequest(val giveUpSession: Boolean = false, val reason: String? = null)

@Serializable
data class ResumeAgentRunRequest(val workerNodeId: String? = null)

@Serializable
data class SteerAgentRunRequest(val message: String)

@Serializable
data class AgentRunEventDto(
    val seq: Long = 0L,
    val ts: Long = 0L,
    val type: String,
    val round: Int? = null,
    val step: Int? = null,
    val text: String? = null,
    val toolName: String? = null,
    val toolArgs: String? = null,
    val toolResult: String? = null,
    val isError: Boolean = false,
    val imageBase64: String? = null,
    val imageMime: String? = null,
    val promptTokens: Long? = null,
    val completionTokens: Long? = null,
    val cachedTokens: Long? = null,
    val cacheWriteTokens: Long? = null,
    val contextTokens: Int? = null,
)

@Serializable
data class AgentRunEventsSlice(
    val runId: String,
    val events: List<AgentRunEventDto>,
    val nextOffset: Long,
    val earliestOffset: Long = 0L,
    val hasMoreEarlier: Boolean = false,
    val eof: Boolean,
)

@Serializable
data class AgentSandboxNodeView(
    val id: String,
    val nodeName: String,
    val backend: String,
    val imageReady: Boolean,
    val configuredSlots: Int,
    val freeSlots: Int,
    val memoryMb: Int = 1536,
    val cpuCores: Double = 1.5,
    val pidsLimit: Int = 256,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class AgentRunStepSseEvent(
    val runId: String,
    val status: AgentRunStatus,
    val stepCount: Int,
    val cardsCompleted: Int,
    val promptTokens: Long,
    val completionTokens: Long,
    val cachedTokens: Long,
    @EncodeDefault val cacheWriteTokens: Long = 0L,
    @EncodeDefault val contextTokens: Int = 0,
    val currentSessionId: String? = null,
    val targetCardCode: String? = null,
    val workerNodeId: String? = null,
    val workerNodeName: String? = null,
    val elapsedMs: Long? = null,
    val startedAt: Instant? = null,
    val stopReason: String? = null,
    val rounds: List<AgentRunRoundMeta>? = null,
    val event: AgentRunEventDto? = null,
)
