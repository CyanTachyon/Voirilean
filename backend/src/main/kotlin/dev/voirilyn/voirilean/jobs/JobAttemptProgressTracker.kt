package dev.voirilyn.voirilean.jobs

import dev.voirilyn.voirilean.dataClass.*
import kotlinx.datetime.Clock
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Tracks live per-attempt multi-step execution progress from structured [JobStepUpdate]s
 * plus incremental `lake build` stdout progress lines.
 */
class JobAttemptProgressTracker {
    data class ActiveStepBrief(
        val label: String,
        val progressCurrent: Long? = null,
        val progressTotal: Long? = null,
        val progressUnit: String? = null,
    )

    private class ActiveAttemptState(
        val kind: JobKind,
        val attempt: Int,
        val steps: MutableList<JobStepRecord>,
        var pendingLine: String = "",
        var activeLakeBuildKey: String? = null,
        val lakeBuiltCounts: MutableMap<String, Long> = mutableMapOf(),
        val lakeBuildCommandKeys: MutableSet<String> = mutableSetOf(),
    )

    private val activeByJob = ConcurrentHashMap<String, ActiveAttemptState>()

    fun onAttemptRunning(
        jobId: String,
        kind: JobKind,
        attempt: Int,
        queueCreatedAtSec: Long? = null,
        nowSec: Long = Clock.System.now().epochSeconds,
    ): List<JobStepRecord> {
        val state = newState(kind, attempt, queueCreatedAtSec ?: nowSec, nowSec)
        activeByJob[jobId] = state
        return synchronized(state) { state.steps.toList() }
    }

    fun onProgress(
        jobId: String,
        kind: JobKind,
        attempt: Int,
        phase: JobPhase,
        logChunk: String = "",
        stepUpdates: List<JobStepUpdate> = emptyList(),
        nowSec: Long = Clock.System.now().epochSeconds,
    ): List<JobStepRecord> {
        val state = activeByJob.compute(jobId) { _, existing ->
            if (existing != null && existing.attempt == attempt && existing.kind == kind) existing
            else newState(kind, attempt, nowSec, nowSec)
        }!!
        return synchronized(state) {
            for (update in stepUpdates) applyStepUpdateLocked(state, update, nowSec)
            if (logChunk.isNotEmpty() && state.activeLakeBuildKey != null) applyLakeChunkLocked(state, logChunk, nowSec)
            state.steps.toList()
        }
    }

    fun getLiveSteps(jobId: String, attempt: Int): List<JobStepRecord>? =
        activeByJob[jobId]?.takeIf { it.attempt == attempt }?.let { st -> synchronized(st) { st.steps.toList() } }

    fun getActiveStepBrief(jobId: String): ActiveStepBrief? {
        val state = activeByJob[jobId] ?: return null
        return synchronized(state) { activeStepBriefFromSteps(state.steps) }
    }

    fun clear(jobId: String) {
        activeByJob.remove(jobId)
    }

    companion object {
        private val LAKE_PROGRESS_RE = Regex("""(?:^|\s)\[(\d+)/(\d+)\]\s+(Built|Running|Replayed|Fetched|Building)\s+(\S+)""")
        private val LAKE_BUILD_STEP_KEYS = setOf("build_lib", "build_targets", "build_lean")
        private val LAKE_BUILD_DEFAULT_DETAILS = setOf("lake build 主库", "lake build Targets", "lake build")
        private const val ALL_CACHED_DETAIL = "全部命中缓存（无需重新编译）"

        fun activeStepBriefFromSteps(steps: List<JobStepRecord>): ActiveStepBrief? {
            val s = steps.lastOrNull { it.status == "running" }
                ?: steps.lastOrNull { it.status != "pending" }
                ?: return null
            return ActiveStepBrief(s.label, s.progressCurrent, s.progressTotal, s.progressUnit)
        }

        private fun pending(key: String, label: String) = JobStepRecord(key = key, label = label, status = "pending")
        private fun elapsedMs(startedAt: Long, nowSec: Long) = ((nowSec - startedAt) * 1000L).coerceAtLeast(0L)
        private fun stepIdx(steps: List<JobStepRecord>, key: String) = steps.indexOfFirst { it.key == key }

        private fun newState(kind: JobKind, attempt: Int, queueCreatedAtSec: Long, nowSec: Long): ActiveAttemptState {
            val steps = defaultStepsForKind(kind, queueCreatedAtSec).toMutableList()
            val qIdx = stepIdx(steps, "queue")
            if (qIdx >= 0) {
                val cur = steps[qIdx]
                steps[qIdx] = cur.copy(
                    status = "passed",
                    finishedAt = cur.finishedAt ?: nowSec,
                    durationMs = cur.durationMs ?: cur.startedAt?.let { elapsedMs(it, nowSec) },
                )
            }
            return ActiveAttemptState(kind = kind, attempt = attempt, steps = steps)
        }

        @JvmStatic
        fun defaultStepsForKind(kind: JobKind, queueStartedAtSec: Long): List<JobStepRecord> {
            val base = listOf(
                JobStepRecord(key = "queue", label = "排队与派发", status = "running", startedAt = queueStartedAtSec),
                pending("sync_source", "同步源码"),
                pending("source_check", "源码安全检查"),
                pending("sync_cache", "同步构建缓存"),
            )
            val tail = when (kind) {
                JobKind.ACCEPTANCE, JobKind.REBUILD -> listOf(
                    pending("build_lib", "编译主库"),
                    pending("build_targets", "编译目标契约"),
                    pending("axiom_audit", "显式公理审计"),
                    pending("publish_cache", "上传中央缓存"),
                )
                JobKind.CHECK -> listOf(
                    pending("build_lib", "编译主库"),
                    pending("build_targets", "编译目标契约"),
                    pending("axiom_audit", "显式公理审计"),
                )
                JobKind.LEAN -> listOf(pending("build_lean", "目标文件编译"))
                JobKind.SPLIT_TYPECHECK, JobKind.TERMINAL_TYPECHECK -> listOf(
                    pending("build_lib", "编译主库"),
                    pending("typecheck_targets", "目标类型检查"),
                )
            }
            return base + tail
        }

        private fun clearActiveLake(state: ActiveAttemptState) {
            state.activeLakeBuildKey = null
            state.pendingLine = ""
        }

        private fun ensurePhase2Step(steps: MutableList<JobStepRecord>): Int {
            stepIdx(steps, "phase2_targets").takeIf { it >= 0 }?.let { return it }
            val insertAt = stepIdx(steps, "publish_cache").takeIf { it >= 0 } ?: steps.size
            steps.add(insertAt, pending("phase2_targets", "暂存目标验证"))
            return insertAt
        }

        private fun completeLakeBuildStep(
            cur: JobStepRecord,
            builtCount: Long,
            ranLakeBuild: Boolean,
            nowSec: Long,
            defaultDetail: String? = null,
            durationOverrideMs: Long? = null,
        ): JobStepRecord {
            val started = cur.startedAt ?: nowSec
            val dur = durationOverrideMs ?: cur.durationMs ?: elapsedMs(started, nowSec)
            val hasBuilt = builtCount > 0L
            return cur.copy(
                status = "passed",
                detail = if (hasBuilt) (cur.detail ?: defaultDetail) else if (ranLakeBuild) ALL_CACHED_DETAIL else (cur.detail ?: defaultDetail),
                progressCurrent = if (hasBuilt) builtCount else null,
                progressTotal = if (hasBuilt) builtCount else null,
                progressUnit = if (hasBuilt) "modules" else null,
                startedAt = started,
                finishedAt = cur.finishedAt ?: nowSec,
                durationMs = dur,
            )
        }

        private fun completeStepAt(state: ActiveAttemptState, idx: Int, nowSec: Long, defaultDetail: String? = null) {
            val steps = state.steps
            val cur = steps.getOrNull(idx) ?: return
            if (cur.status != "pending" && cur.status != "running") return
            if (cur.key == state.activeLakeBuildKey) clearActiveLake(state)
            if (cur.key in LAKE_BUILD_STEP_KEYS && (cur.status == "running" || cur.key in state.lakeBuildCommandKeys)) {
                val builtCount = state.lakeBuiltCounts[cur.key]
                    ?: if (cur.progressUnit == "modules") (cur.progressCurrent ?: 0L) else 0L
                val ranLake = cur.key in state.lakeBuildCommandKeys || cur.detail in LAKE_BUILD_DEFAULT_DETAILS
                steps[idx] = completeLakeBuildStep(cur, builtCount, ranLake, nowSec, defaultDetail)
                return
            }
            val started = cur.startedAt ?: nowSec
            steps[idx] = cur.copy(
                status = "passed",
                detail = cur.detail ?: defaultDetail,
                progressCurrent = cur.progressTotal?.takeIf { it > 0L } ?: cur.progressCurrent,
                startedAt = started,
                finishedAt = nowSec,
                durationMs = cur.durationMs ?: elapsedMs(started, nowSec),
            )
        }

        private fun completeStepsBefore(state: ActiveAttemptState, targetIdx: Int, nowSec: Long) {
            for (i in 0 until targetIdx.coerceAtMost(state.steps.size)) {
                val cur = state.steps[i]
                if (cur.status == "pending" || cur.status == "running") {
                    val defaultDetail = if (cur.key == "sync_source" && cur.detail == null) "已命中本地源码缓存" else null
                    completeStepAt(state, i, nowSec, defaultDetail)
                }
            }
        }

        private fun applyStepUpdateLocked(state: ActiveAttemptState, update: JobStepUpdate, nowSec: Long) {
            val steps = state.steps
            val idx = if (update.key == "phase2_targets") ensurePhase2Step(steps) else stepIdx(steps, update.key)
            if (idx < 0) return
            completeStepsBefore(state, idx, nowSec)
            val cur = steps[idx]
            when (update.status) {
                "running" -> {
                    if (cur.status == "skipped") return
                    if (update.isLakeBuild) {
                        if (state.activeLakeBuildKey != update.key) state.pendingLine = ""
                        state.activeLakeBuildKey = update.key
                        state.lakeBuiltCounts[update.key] = 0L
                        state.lakeBuildCommandKeys.add(update.key)
                    } else if (state.activeLakeBuildKey != null) {
                        clearActiveLake(state)
                    }
                    steps[idx] = cur.copy(
                        status = "running",
                        detail = update.detail ?: cur.detail,
                        progressCurrent = update.progressCurrent ?: cur.progressCurrent,
                        progressTotal = update.progressTotal ?: cur.progressTotal,
                        progressUnit = update.progressUnit ?: cur.progressUnit,
                        startedAt = cur.startedAt ?: nowSec,
                        finishedAt = null,
                        durationMs = null,
                    )
                }
                "passed", "skipped", "failed" -> {
                    if (state.activeLakeBuildKey == update.key) clearActiveLake(state)
                    if (update.status == "passed" && update.isLakeBuild) {
                        val builtCount = state.lakeBuiltCounts[update.key]
                            ?: if (cur.progressUnit == "modules") (cur.progressCurrent ?: 0L) else 0L
                        steps[idx] = completeLakeBuildStep(cur, builtCount, true, nowSec, update.detail, update.durationMs)
                        return
                    }
                    val started = cur.startedAt ?: nowSec
                    val finalTotal = update.progressTotal ?: cur.progressTotal
                    val finalCur = update.progressCurrent
                        ?: if (update.status == "passed") (finalTotal ?: cur.progressCurrent) else cur.progressCurrent
                    val dur = update.durationMs
                        ?: (if (update.status == "passed") cur.durationMs else null)
                        ?: elapsedMs(started, nowSec)
                    steps[idx] = cur.copy(
                        status = update.status,
                        detail = update.detail ?: cur.detail,
                        progressCurrent = finalCur,
                        progressTotal = finalTotal,
                        progressUnit = update.progressUnit ?: cur.progressUnit,
                        startedAt = started,
                        finishedAt = if (update.status == "passed") (cur.finishedAt ?: nowSec) else nowSec,
                        durationMs = dur,
                    )
                }
            }
        }

        private fun applyLakeChunkLocked(state: ActiveAttemptState, logChunk: String, nowSec: Long) {
            val normalized = (state.pendingLine + logChunk).replace("\r\n", "\n").replace('\r', '\n')
            val rawLines = normalized.split('\n')
            state.pendingLine = if (normalized.endsWith('\n')) "" else rawLines.lastOrNull().orEmpty()
            for (i in 0 until (rawLines.size - 1).coerceAtLeast(0)) {
                applyLakeLineLocked(state, rawLines[i].trim(), nowSec)
            }
            if (state.pendingLine.length > 512) {
                applyLakeLineLocked(state, state.pendingLine.trim(), nowSec)
                state.pendingLine = ""
            }
        }

        private fun applyLakeLineLocked(state: ActiveAttemptState, line: String, nowSec: Long) {
            val key = state.activeLakeBuildKey ?: return
            if (line.isEmpty()) return
            val idx = stepIdx(state.steps, key)
            if (idx < 0) return
            LAKE_PROGRESS_RE.find(line)?.let { m ->
                val cur = m.groupValues[1].toLongOrNull() ?: return
                val tot = m.groupValues[2].toLongOrNull() ?: return
                if (tot <= 0L || m.groupValues[3] != "Built") return
                val built = (state.lakeBuiltCounts[key] ?: 0L) + 1L
                state.lakeBuiltCounts[key] = built
                val skipped = (cur - built).coerceAtLeast(0L)
                val mod = m.groupValues[4]
                val detail = if (skipped > 0L) "$mod · 已跳过 ${String.format(Locale.US, "%,d", skipped)} 个缓存" else mod
                val s = state.steps[idx]
                state.steps[idx] = s.copy(
                    status = "running",
                    detail = detail,
                    progressCurrent = built,
                    progressTotal = built + (tot - cur).coerceAtLeast(0L),
                    progressUnit = "modules",
                    startedAt = s.startedAt ?: nowSec,
                )
                return
            }
            if (line == "Build completed successfully.") {
                state.steps[idx] = completeLakeBuildStep(state.steps[idx], state.lakeBuiltCounts[key] ?: 0L, true, nowSec)
                clearActiveLake(state)
            }
        }

        private fun markTerminalStep(out: MutableList<JobStepRecord>, status: String, reason: String?, nowSec: Long, fallbackToPending: Boolean) {
            val idx = out.indexOfLast { it.status == "running" }.takeIf { it >= 0 }
                ?: if (fallbackToPending) out.indexOfFirst { it.status == "pending" } else -1
            if (idx < 0) return
            val s = out[idx]
            val started = s.startedAt ?: nowSec
            out[idx] = s.copy(
                status = status,
                detail = reason?.takeIf { it.isNotBlank() } ?: s.detail,
                startedAt = started,
                finishedAt = nowSec,
                durationMs = s.durationMs ?: elapsedMs(started, nowSec),
            )
        }

        @JvmStatic
        fun finalizeSteps(steps: List<JobStepRecord>, finalState: JobState, failureReason: String?, nowSec: Long): List<JobStepRecord> {
            val out = steps.toMutableList()
            when (finalState) {
                JobState.PASSED -> for (i in out.indices) {
                    val s = out[i]
                    if (s.status == "running") {
                        out[i] = if (s.key in LAKE_BUILD_STEP_KEYS) {
                            val built = if (s.progressUnit == "modules") (s.progressCurrent ?: 0L) else 0L
                            completeLakeBuildStep(s, built, s.detail == null || s.detail in LAKE_BUILD_DEFAULT_DETAILS, nowSec)
                        } else {
                            val started = s.startedAt ?: nowSec
                            s.copy(
                                status = "passed",
                                progressCurrent = s.progressTotal ?: s.progressCurrent,
                                startedAt = started,
                                finishedAt = nowSec,
                                durationMs = s.durationMs ?: elapsedMs(started, nowSec),
                            )
                        }
                    } else if (s.status == "pending") {
                        out[i] = s.copy(status = "skipped")
                    }
                }
                JobState.CANCELLED -> markTerminalStep(out, "cancelled", failureReason, nowSec, fallbackToPending = false)
                JobState.FAILED, JobState.RESOURCE_FAILED -> markTerminalStep(out, "failed", failureReason, nowSec, fallbackToPending = true)
                else -> Unit
            }
            return out
        }

        @JvmStatic
        fun finalizeRequeuedSteps(steps: List<JobStepRecord>, reason: String?, isRebase: Boolean, nowSec: Long): List<JobStepRecord> =
            steps.toMutableList().also { markTerminalStep(it, if (isRebase) "cancelled" else "failed", reason, nowSec, fallbackToPending = true) }
    }
}
