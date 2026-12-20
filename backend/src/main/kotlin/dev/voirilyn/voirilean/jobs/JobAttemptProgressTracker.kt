package dev.voirilyn.voirilean.jobs

import dev.voirilyn.voirilean.dashboard.OperationsQueryService
import dev.voirilyn.voirilean.dataClass.*
import kotlinx.datetime.Clock
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Tracks live per-attempt multi-step execution progress for active jobs and reconstructs
 * structured attempt/step timelines from job logs for historical pre-upgrade jobs.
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
        var phase2Started: Boolean = false,
        var targetCheckCount: Long = 0L,
        var activeBuildKey: String? = null,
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
        val baseSteps = defaultStepsForKind(kind, queueCreatedAtSec ?: nowSec).toMutableList()
        markQueuePassed(baseSteps, nowSec)
        val state = ActiveAttemptState(
            kind = kind,
            attempt = attempt,
            steps = baseSteps,
        )
        activeByJob[jobId] = state
        return synchronized(state) { state.steps.toList() }
    }

    fun onProgressChunk(
        jobId: String,
        kind: JobKind,
        attempt: Int,
        phase: JobPhase,
        logChunk: String,
        nowSec: Long = Clock.System.now().epochSeconds,
    ): List<JobStepRecord> {
        val state = activeByJob.compute(jobId) { _, existing ->
            if (existing != null && existing.attempt == attempt && existing.kind == kind) {
                existing
            } else {
                val init = defaultStepsForKind(kind, nowSec).toMutableList()
                markQueuePassed(init, nowSec)
                ActiveAttemptState(kind = kind, attempt = attempt, steps = init)
            }
        }!!
        return synchronized(state) {
            applyChunkLocked(state, phase, logChunk, nowSec)
            state.steps.toList()
        }
    }

    fun getLiveSteps(jobId: String, attempt: Int): List<JobStepRecord>? {
        val state = activeByJob[jobId] ?: return null
        if (state.attempt != attempt) return null
        return synchronized(state) { state.steps.toList() }
    }

    fun getActiveStepBrief(jobId: String): ActiveStepBrief? {
        val state = activeByJob[jobId] ?: return null
        return synchronized(state) {
            val running = state.steps.lastOrNull { it.status == "running" }
                ?: state.steps.lastOrNull { it.status != "pending" }
                ?: return@synchronized null
            ActiveStepBrief(
                label = running.label,
                progressCurrent = running.progressCurrent,
                progressTotal = running.progressTotal,
                progressUnit = running.progressUnit,
            )
        }
    }

    fun clear(jobId: String) {
        activeByJob.remove(jobId)
    }

    companion object {
        private val FETCH_START_RE = Regex("""\[Voirilean\] Fetching (\d+) missing blob""")
        private val SOURCE_SYNC_RE = Regex("""\[Voirilean\] Source blob sync: (\d+)/(\d+) blob""")
        private val PREPARE_DEPS_RE = Regex("""\[Voirilean\] Preparing (\d+) upstream project dependency""")
        private val SEED_RESTORED_TRUE_RE = Regex("""\[Voirilean\] Build seed restored: true \(([^)]+)\)""")
        private val SEED_MATCHED_RE = Regex("""matched=(\d+)/(\d+)""")
        private val CACHE_PULL_PROGRESS_RE = Regex("""\[Voirilean\] Artifact cache sync progress: batch (\d+)/(\d+) \((\d+)/(\d+) blobs,\s*([^)]+)\)""")
        private val CACHE_PULL_DONE_RE = Regex("""\[Voirilean\] Incremental artifact sync: applied (\d+) module""")
        private val LAKE_CMD_BUILD_TARGETS_RE = Regex("""^\+\s+\S*lake\s+build\s+Targets\b""")
        private val LAKE_CMD_BUILD_RE = Regex("""^\+\s+\S*lake\s+build\b""")
        private val LAKE_CMD_AXIOM_RE = Regex("""^\+\s+\S*lake\s+env\s+lean\b.*VoirileanAxiomAudit\.lean""")
        private val LAKE_CMD_ENV_LEAN_RE = Regex("""^\+\s+\S*lake\s+env\s+lean\b""")
        private val LAKE_CMD_LEAN_RE = Regex("""^\+\s+\S*lake\s+lean\b""")
        private val LAKE_PROGRESS_RE = Regex("""(?:^|\s)\[(\d+)/(\d+)\]\s+(Built|Running|Replayed|Fetched|Building)\s+(\S+)""")
        private val LAKE_BUILD_STEP_KEYS = setOf("build_lib", "build_targets", "build_lean")
        private val LAKE_BUILD_DEFAULT_DETAILS = setOf("lake build 主库", "lake build Targets", "lake build")
        private const val ALL_CACHED_DETAIL = "全部命中缓存（无需重新编译）"
        private val AXIOM_PASSED_RE = Regex("""Axiom audit passed:\s*(\d+)\s*declarations?\.?""")
        private val PHASE2_START_RE = Regex("""\[Voirilean\] Phase 2: Typechecking (\d+) staged target""")
        private val UPLOAD_START_RE = Regex("""\[Voirilean\] Uploading verified build cache:\s*(\d+)\s*new blob\(s\)\s*\(([^,]+),\s*(\d+)\s*already cached on central\)\s*in\s*(\d+)\s*gzip batch""")
        private val UPLOAD_ALL_CACHED_RE = Regex("""\[Voirilean\] All (\d+) changed artifact blob\(s\) already cached on central""")
        private val UPLOAD_PROGRESS_RE = Regex("""\[Voirilean\] Artifact upload progress: batch (\d+)/(\d+) \((\d+)/(\d+) blobs,\s*([^)]+)\)""")
        private val UPLOAD_DONE_RE = Regex("""\[Voirilean\] Published verified build cache delta:\s*(.+)""")
        private val UPLOAD_SKIPPED_RE = Regex("""\[Voirilean\] Warning: skipped verified artifact upload \((.+)\)""")
        private val ATTEMPT_BANNER_RE = Regex("""^========== Attempt #(\d+)\s*·\s*worker=([^\s(]+)(?:\s*\(slot #(\d+)\))?\s*==========$""")
        private val SERVICE_RUNTIME_RE = Regex("""Service runtime:\s*(.+)""")
        private const val MAX_RECONSTRUCT_LOG_BYTES: Long = 8L * 1024L * 1024L

        @JvmStatic
        fun defaultStepsForKind(kind: JobKind, queueStartedAtSec: Long): List<JobStepRecord> {
            val base = mutableListOf(
                JobStepRecord(key = "queue", label = "排队与派发", status = "running", startedAt = queueStartedAtSec),
                JobStepRecord(key = "sync_source", label = "同步源码", status = "pending"),
                JobStepRecord(key = "source_check", label = "源码安全检查", status = "pending"),
                JobStepRecord(key = "sync_cache", label = "同步构建缓存", status = "pending"),
            )
            when (kind) {
                JobKind.ACCEPTANCE, JobKind.REBUILD -> {
                    base.add(JobStepRecord(key = "build_lib", label = "编译主库", status = "pending"))
                    base.add(JobStepRecord(key = "build_targets", label = "编译目标契约", status = "pending"))
                    base.add(JobStepRecord(key = "axiom_audit", label = "显式公理审计", status = "pending"))
                    base.add(JobStepRecord(key = "publish_cache", label = "上传中央缓存", status = "pending"))
                }
                JobKind.CHECK -> {
                    base.add(JobStepRecord(key = "build_lib", label = "编译主库", status = "pending"))
                    base.add(JobStepRecord(key = "build_targets", label = "编译目标契约", status = "pending"))
                    base.add(JobStepRecord(key = "axiom_audit", label = "显式公理审计", status = "pending"))
                }
                JobKind.LEAN -> {
                    base.add(JobStepRecord(key = "build_lean", label = "目标文件编译", status = "pending"))
                }
                JobKind.SPLIT_TYPECHECK, JobKind.TERMINAL_TYPECHECK -> {
                    base.add(JobStepRecord(key = "build_lib", label = "编译主库", status = "pending"))
                    base.add(JobStepRecord(key = "typecheck_targets", label = "目标类型检查", status = "pending"))
                }
            }
            return base
        }

        private fun markQueuePassed(steps: MutableList<JobStepRecord>, nowSec: Long) {
            val idx = steps.indexOfFirst { it.key == "queue" }
            if (idx >= 0) {
                val cur = steps[idx]
                val dur = cur.startedAt?.let { ((nowSec - it) * 1000L).coerceAtLeast(0L) }
                steps[idx] = cur.copy(
                    status = "passed",
                    finishedAt = cur.finishedAt ?: nowSec,
                    durationMs = cur.durationMs ?: dur,
                )
            }
        }

        private fun stepIdx(steps: List<JobStepRecord>, key: String): Int =
            steps.indexOfFirst { it.key == key }

        private fun formatLakeBuildDetail(moduleName: String, skippedCached: Long): String =
            if (skippedCached > 0L) {
                "$moduleName · 已跳过 ${String.format(Locale.US, "%,d", skippedCached)} 个缓存"
            } else {
                moduleName
            }

        private fun resolveLakeBuildStepKey(state: ActiveAttemptState, steps: List<JobStepRecord>): String? {
            if (state.phase2Started) return "phase2_targets"
            state.activeBuildKey?.let { return it }
            val targetsIdx = stepIdx(steps, "build_targets")
            if (targetsIdx >= 0 && steps[targetsIdx].status == "running") return "build_targets"
            val libIdx = stepIdx(steps, "build_lib")
            if (libIdx >= 0 && steps[libIdx].status != "passed" && steps[libIdx].status != "skipped") return "build_lib"
            if (targetsIdx >= 0 && steps[targetsIdx].status != "passed" && steps[targetsIdx].status != "skipped") return "build_targets"
            val leanIdx = stepIdx(steps, "build_lean")
            if (leanIdx >= 0 && steps[leanIdx].status != "passed" && steps[leanIdx].status != "skipped") return "build_lean"
            return null
        }

        private fun completeStepAt(
            state: ActiveAttemptState,
            idx: Int,
            nowSec: Long,
            defaultDetail: String? = null,
            forceLakeBuild: Boolean = false,
        ) {
            val steps = state.steps
            if (idx !in steps.indices) return
            val cur = steps[idx]
            if (cur.status == "passed" || cur.status == "skipped" || cur.status == "failed" || cur.status == "cancelled") return
            val started = cur.startedAt ?: nowSec
            val dur = cur.durationMs ?: ((nowSec - started) * 1000L).coerceAtLeast(0L)
            if (cur.key in LAKE_BUILD_STEP_KEYS && (cur.status == "running" || forceLakeBuild)) {
                val builtCount = state.lakeBuiltCounts[cur.key]
                    ?: if (cur.progressUnit == "modules") (cur.progressCurrent ?: 0L) else 0L
                val ranLakeBuild = forceLakeBuild ||
                    cur.key in state.lakeBuildCommandKeys ||
                    cur.detail in LAKE_BUILD_DEFAULT_DETAILS
                if (builtCount > 0L) {
                    steps[idx] = cur.copy(
                        status = "passed",
                        detail = cur.detail ?: defaultDetail,
                        progressCurrent = builtCount,
                        progressTotal = builtCount,
                        progressUnit = "modules",
                        startedAt = started,
                        finishedAt = nowSec,
                        durationMs = dur,
                    )
                } else {
                    steps[idx] = cur.copy(
                        status = "passed",
                        detail = if (ranLakeBuild) ALL_CACHED_DETAIL else (cur.detail ?: defaultDetail),
                        progressCurrent = null,
                        progressTotal = null,
                        progressUnit = null,
                        startedAt = started,
                        finishedAt = nowSec,
                        durationMs = dur,
                    )
                }
                return
            }
            val finalCur = if (cur.progressTotal != null && cur.progressTotal > 0L) cur.progressTotal else cur.progressCurrent
            steps[idx] = cur.copy(
                status = "passed",
                detail = cur.detail ?: defaultDetail,
                progressCurrent = finalCur,
                startedAt = started,
                finishedAt = nowSec,
                durationMs = dur,
            )
        }

        private fun completeStepsBefore(state: ActiveAttemptState, targetIdx: Int, nowSec: Long) {
            val steps = state.steps
            for (i in 0 until targetIdx.coerceAtMost(steps.size)) {
                val cur = steps[i]
                if (cur.status == "pending" || cur.status == "running") {
                    val defaultDetail = when {
                        cur.key == "sync_source" && cur.detail == null -> "已命中本地源码缓存"
                        else -> null
                    }
                    completeStepAt(state, i, nowSec, defaultDetail)
                }
            }
        }

        private fun activateStep(
            state: ActiveAttemptState,
            key: String,
            nowSec: Long,
            detail: String? = null,
            progressCurrent: Long? = null,
            progressTotal: Long? = null,
            progressUnit: String? = null,
            keepSkipped: Boolean = false,
        ) {
            val steps = state.steps
            val idx = stepIdx(steps, key)
            if (idx < 0) return
            completeStepsBefore(state, idx, nowSec)
            val cur = steps[idx]
            if (keepSkipped && cur.status == "skipped") return
            steps[idx] = cur.copy(
                status = "running",
                detail = detail ?: cur.detail,
                progressCurrent = progressCurrent ?: cur.progressCurrent,
                progressTotal = progressTotal ?: cur.progressTotal,
                progressUnit = progressUnit ?: cur.progressUnit,
                startedAt = cur.startedAt ?: nowSec,
            )
        }

        private fun ensurePhase2Step(steps: MutableList<JobStepRecord>): Int {
            val existing = stepIdx(steps, "phase2_targets")
            if (existing >= 0) return existing
            val publishIdx = stepIdx(steps, "publish_cache")
            val insertAt = if (publishIdx >= 0) publishIdx else steps.size
            steps.add(insertAt, JobStepRecord(key = "phase2_targets", label = "暂存目标验证", status = "pending"))
            return insertAt
        }

        private fun applyChunkLocked(
            state: ActiveAttemptState,
            phase: JobPhase,
            logChunk: String,
            nowSec: Long,
        ) {
            val steps = state.steps
            val combined = state.pendingLine + logChunk
            val normalized = combined.replace("\r\n", "\n").replace('\r', '\n')
            val endsWithNewline = normalized.endsWith('\n')
            val rawLines = normalized.split('\n')
            val completeCount = if (endsWithNewline) rawLines.size - 1 else (rawLines.size - 1).coerceAtLeast(0)
            state.pendingLine = if (endsWithNewline) "" else rawLines.lastOrNull().orEmpty()

            for (i in 0 until completeCount) {
                applyLineLocked(state, rawLines[i].trim(), nowSec)
            }
            if (state.pendingLine.isNotEmpty() && state.pendingLine.length > 512) {
                applyLineLocked(state, state.pendingLine.trim(), nowSec)
                state.pendingLine = ""
            }
            applyPhaseFallback(state, phase, nowSec)
        }

        private fun applyLineLocked(state: ActiveAttemptState, line: String, nowSec: Long) {
            if (line.isEmpty()) return
            val steps = state.steps

            FETCH_START_RE.find(line)?.let { m ->
                val total = m.groupValues[1].toLongOrNull()
                activateStep(
                    state, "sync_source", nowSec,
                    detail = "拉取缺失源码 Blob",
                    progressCurrent = 0L,
                    progressTotal = total,
                    progressUnit = "blobs",
                )
                return
            }
            SOURCE_SYNC_RE.find(line)?.let { m ->
                val cur = m.groupValues[1].toLongOrNull()
                val tot = m.groupValues[2].toLongOrNull()
                activateStep(
                    state, "sync_source", nowSec,
                    detail = "拉取缺失源码 Blob",
                    progressCurrent = cur,
                    progressTotal = tot,
                    progressUnit = "blobs",
                )
                return
            }
            if (line.contains("[Voirilean] Running source checks")) {
                activateStep(state, "source_check", nowSec, detail = "词法与安全白名单检查")
                return
            }
            PREPARE_DEPS_RE.find(line)?.let { m ->
                activateStep(state, "sync_cache", nowSec, detail = "准备 ${m.groupValues[1]} 个上游项目依赖")
                return
            }
            if (line.contains("[Voirilean] Checking warm build seed")) {
                activateStep(state, "sync_cache", nowSec, detail = "检查本地构建种子", keepSkipped = true)
                return
            }
            if (line.contains("[Voirilean] Clean rebuild requested")) {
                val idx = stepIdx(steps, "sync_cache")
                if (idx >= 0) {
                    completeStepsBefore(state, idx, nowSec)
                    steps[idx] = steps[idx].copy(
                        status = "skipped",
                        detail = "强制全量重编，跳过缓存",
                        startedAt = nowSec,
                        finishedAt = nowSec,
                        durationMs = 0L,
                    )
                }
                return
            }
            SEED_RESTORED_TRUE_RE.find(line)?.let { m ->
                val rawInfo = m.groupValues[1]
                val matchNums = SEED_MATCHED_RE.find(rawInfo)
                val cur = matchNums?.groupValues?.get(1)?.toLongOrNull()
                val tot = matchNums?.groupValues?.get(2)?.toLongOrNull()
                activateStep(
                    state, "sync_cache", nowSec,
                    detail = "本地种子命中 ($rawInfo)",
                    progressCurrent = cur,
                    progressTotal = tot,
                    progressUnit = if (tot != null) "modules" else null,
                )
                return
            }
            if (line.contains("[Voirilean] Build seed restored: false")) {
                activateStep(state, "sync_cache", nowSec, detail = "未命中本地种子", keepSkipped = true)
                return
            }
            CACHE_PULL_PROGRESS_RE.find(line)?.let { m ->
                val cur = m.groupValues[3].toLongOrNull()
                val tot = m.groupValues[4].toLongOrNull()
                activateStep(
                    state, "sync_cache", nowSec,
                    detail = "拉取中央缓存第 ${m.groupValues[1]}/${m.groupValues[2]} 批 · ${m.groupValues[5]}",
                    progressCurrent = cur,
                    progressTotal = tot,
                    progressUnit = "blobs",
                )
                return
            }
            CACHE_PULL_DONE_RE.find(line)?.let { m ->
                val idx = stepIdx(steps, "sync_cache")
                if (idx >= 0) {
                    completeStepsBefore(state, idx, nowSec)
                    val cur = steps[idx]
                    val started = cur.startedAt ?: nowSec
                    steps[idx] = cur.copy(
                        status = "passed",
                        detail = "已从中枢回放 ${m.groupValues[1]} 个模块",
                        progressCurrent = cur.progressTotal ?: cur.progressCurrent,
                        startedAt = started,
                        finishedAt = nowSec,
                        durationMs = ((nowSec - started) * 1000L).coerceAtLeast(0L),
                    )
                }
                return
            }
            PHASE2_START_RE.find(line)?.let { m ->
                state.phase2Started = true
                state.targetCheckCount = 0L
                state.activeBuildKey = "phase2_targets"
                val total = m.groupValues[1].toLongOrNull()
                ensurePhase2Step(steps)
                activateStep(
                    state, "phase2_targets", nowSec,
                    detail = "校验 ${m.groupValues[1]} 个暂存目标",
                    progressCurrent = 0L,
                    progressTotal = total,
                    progressUnit = "files",
                )
                return
            }
            if (LAKE_CMD_AXIOM_RE.containsMatchIn(line)) {
                state.activeBuildKey = null
                activateStep(state, "axiom_audit", nowSec, detail = "运行 VoirileanAxiomAudit.lean")
                return
            }
            if (!state.phase2Started && LAKE_CMD_BUILD_TARGETS_RE.containsMatchIn(line)) {
                state.activeBuildKey = "build_targets"
                state.lakeBuiltCounts["build_targets"] = 0L
                state.lakeBuildCommandKeys.add("build_targets")
                activateStep(state, "build_targets", nowSec, detail = "lake build Targets")
                return
            }
            if (LAKE_CMD_BUILD_RE.containsMatchIn(line)) {
                if (state.phase2Started) {
                    state.activeBuildKey = "phase2_targets"
                    activateStep(state, "phase2_targets", nowSec)
                } else if (state.kind == JobKind.LEAN) {
                    state.activeBuildKey = "build_lean"
                    state.lakeBuiltCounts["build_lean"] = 0L
                    state.lakeBuildCommandKeys.add("build_lean")
                    activateStep(state, "build_lean", nowSec, detail = "lake build")
                } else {
                    state.activeBuildKey = "build_lib"
                    state.lakeBuiltCounts["build_lib"] = 0L
                    state.lakeBuildCommandKeys.add("build_lib")
                    activateStep(state, "build_lib", nowSec, detail = "lake build 主库")
                }
                return
            }
            if (LAKE_CMD_ENV_LEAN_RE.containsMatchIn(line)) {
                val targetFile = line.substringAfterLast(' ').removeSuffix("]")
                when {
                    state.phase2Started -> {
                        state.targetCheckCount++
                        state.activeBuildKey = "phase2_targets"
                        activateStep(
                            state, "phase2_targets", nowSec,
                            detail = targetFile,
                            progressCurrent = state.targetCheckCount,
                        )
                    }
                    state.kind.isTypecheck() -> {
                        state.targetCheckCount++
                        state.activeBuildKey = "typecheck_targets"
                        activateStep(
                            state, "typecheck_targets", nowSec,
                            detail = targetFile,
                            progressCurrent = state.targetCheckCount,
                            progressUnit = "files",
                        )
                    }
                    state.kind == JobKind.LEAN -> {
                        state.activeBuildKey = "build_lean"
                        activateStep(state, "build_lean", nowSec, detail = targetFile)
                    }
                    else -> {
                        state.activeBuildKey = "build_targets"
                        activateStep(state, "build_targets", nowSec, detail = targetFile)
                    }
                }
                return
            }
            if (LAKE_CMD_LEAN_RE.containsMatchIn(line)) {
                state.activeBuildKey = "build_lean"
                state.lakeBuiltCounts["build_lean"] = 0L
                activateStep(state, "build_lean", nowSec, detail = "lake lean")
                return
            }
            LAKE_PROGRESS_RE.find(line)?.let { m ->
                if (state.phase2Started) return
                val cur = m.groupValues[1].toLongOrNull() ?: return
                val tot = m.groupValues[2].toLongOrNull() ?: return
                if (tot <= 0L) return
                val action = m.groupValues[3]
                val mod = m.groupValues[4]
                val key = resolveLakeBuildStepKey(state, steps) ?: return
                if (key !in LAKE_BUILD_STEP_KEYS) return
                if (action == "Built") {
                    val built = (state.lakeBuiltCounts[key] ?: 0L) + 1L
                    state.lakeBuiltCounts[key] = built
                    val remaining = (tot - cur).coerceAtLeast(0L)
                    val realTotal = built + remaining
                    val skippedCached = (cur - built).coerceAtLeast(0L)
                    activateStep(
                        state, key, nowSec,
                        detail = formatLakeBuildDetail(mod, skippedCached),
                        progressCurrent = built,
                        progressTotal = realTotal,
                        progressUnit = "modules",
                    )
                } else {
                    // Replayed / Fetched / Building / Running do NOT increment builtCount
                    // and never expose cached raw cur/tot progress bars.
                    val idx = stepIdx(steps, key)
                    if (idx >= 0 && steps[idx].status == "pending") {
                        activateStep(state, key, nowSec)
                    }
                }
                return
            }
            if (line == "Build completed successfully.") {
                if (state.phase2Started) return
                val key = state.activeBuildKey ?: steps.lastOrNull { it.status == "running" }?.key
                if (key != null && key in LAKE_BUILD_STEP_KEYS) {
                    completeStepAt(state, stepIdx(steps, key), nowSec, forceLakeBuild = true)
                }
                return
            }
            AXIOM_PASSED_RE.find(line)?.let { m ->
                val idx = stepIdx(steps, "axiom_audit")
                if (idx >= 0) {
                    completeStepsBefore(state, idx, nowSec)
                    val cur = steps[idx]
                    val started = cur.startedAt ?: nowSec
                    steps[idx] = cur.copy(
                        status = "passed",
                        detail = "通过 · ${m.groupValues[1]} 条声明",
                        startedAt = started,
                        finishedAt = nowSec,
                        durationMs = ((nowSec - started) * 1000L).coerceAtLeast(0L),
                    )
                }
                return
            }
            UPLOAD_START_RE.find(line)?.let { m ->
                state.activeBuildKey = null
                val totalBlobs = m.groupValues[1].toLongOrNull()
                val rawSize = m.groupValues[2]
                val reused = m.groupValues[3]
                val batches = m.groupValues[4]
                activateStep(
                    state, "publish_cache", nowSec,
                    detail = "$rawSize · 复用中枢 $reused 个 Blob · 共 $batches 批",
                    progressCurrent = 0L,
                    progressTotal = totalBlobs,
                    progressUnit = "blobs",
                )
                return
            }
            UPLOAD_ALL_CACHED_RE.find(line)?.let { m ->
                state.activeBuildKey = null
                val idx = stepIdx(steps, "publish_cache")
                if (idx >= 0) {
                    completeStepsBefore(state, idx, nowSec)
                    val cur = steps[idx]
                    val started = cur.startedAt ?: nowSec
                    steps[idx] = cur.copy(
                        status = "passed",
                        detail = "全部 ${m.groupValues[1]} 个 Blob 已命中中枢缓存",
                        startedAt = started,
                        finishedAt = nowSec,
                        durationMs = ((nowSec - started) * 1000L).coerceAtLeast(0L),
                    )
                }
                return
            }
            UPLOAD_PROGRESS_RE.find(line)?.let { m ->
                state.activeBuildKey = null
                val cur = m.groupValues[3].toLongOrNull()
                val tot = m.groupValues[4].toLongOrNull()
                activateStep(
                    state, "publish_cache", nowSec,
                    detail = "第 ${m.groupValues[1]}/${m.groupValues[2]} 批 · ${m.groupValues[5]}",
                    progressCurrent = cur,
                    progressTotal = tot,
                    progressUnit = "blobs",
                )
                return
            }
            UPLOAD_DONE_RE.find(line)?.let { m ->
                state.activeBuildKey = null
                val idx = stepIdx(steps, "publish_cache")
                if (idx >= 0) {
                    completeStepsBefore(state, idx, nowSec)
                    val cur = steps[idx]
                    val started = cur.startedAt ?: nowSec
                    steps[idx] = cur.copy(
                        status = "passed",
                        detail = m.groupValues[1].trim(),
                        progressCurrent = cur.progressTotal ?: cur.progressCurrent,
                        startedAt = started,
                        finishedAt = nowSec,
                        durationMs = ((nowSec - started) * 1000L).coerceAtLeast(0L),
                    )
                }
                return
            }
            UPLOAD_SKIPPED_RE.find(line)?.let { m ->
                state.activeBuildKey = null
                val idx = stepIdx(steps, "publish_cache")
                if (idx >= 0) {
                    completeStepsBefore(state, idx, nowSec)
                    steps[idx] = steps[idx].copy(
                        status = "skipped",
                        detail = "跳过上传: ${m.groupValues[1]}",
                        startedAt = steps[idx].startedAt ?: nowSec,
                        finishedAt = nowSec,
                        durationMs = 0L,
                    )
                }
                return
            }
            SERVICE_RUNTIME_RE.find(line)?.let { m ->
                val parsedMs = parseSystemdDurationMs(m.groupValues[1].trim())
                if (parsedMs != null) {
                    val lastDoneIdx = steps.indexOfLast { it.status == "passed" && it.key != "queue" }
                    if (lastDoneIdx >= 0 && (steps[lastDoneIdx].durationMs ?: 0L) == 0L) {
                        steps[lastDoneIdx] = steps[lastDoneIdx].copy(durationMs = parsedMs)
                    }
                }
            }
        }

        private fun applyPhaseFallback(state: ActiveAttemptState, phase: JobPhase, nowSec: Long) {
            val steps = state.steps
            val fallbackKey = when (phase) {
                JobPhase.SYNCING -> "sync_source"
                JobPhase.SOURCE_CHECK -> "source_check"
                JobPhase.SEEDING -> "sync_cache"
                JobPhase.FULL_BUILD -> if (stepIdx(steps, "build_lib") >= 0) "build_lib" else "build_lean"
                JobPhase.COMPILING -> when {
                    state.phase2Started -> "phase2_targets"
                    state.kind.isTypecheck() -> "typecheck_targets"
                    state.kind == JobKind.LEAN -> "build_lean"
                    else -> "build_targets"
                }
                JobPhase.AXIOM_AUDIT -> {
                    val pubIdx = stepIdx(steps, "publish_cache")
                    if (pubIdx >= 0 && steps[pubIdx].status != "pending") return
                    "axiom_audit"
                }
                else -> return
            }
            val idx = stepIdx(steps, fallbackKey)
            if (idx < 0) return
            val hasLaterActive = steps.drop(idx + 1).any { it.status != "pending" }
            if (hasLaterActive) return
            if (steps[idx].status == "pending") {
                activateStep(state, fallbackKey, nowSec, keepSkipped = true)
            }
        }

        private fun parseSystemdDurationMs(raw: String): Long? {
            var totalMs = 0.0
            var matched = false
            Regex("""(\d+(?:\.\d+)?)\s*(h|min|ms|s)""").findAll(raw).forEach { m ->
                val v = m.groupValues[1].toDoubleOrNull() ?: return@forEach
                matched = true
                totalMs += when (m.groupValues[2]) {
                    "h" -> v * 3_600_000.0
                    "min" -> v * 60_000.0
                    "s" -> v * 1_000.0
                    "ms" -> v
                    else -> 0.0
                }
            }
            return if (matched) totalMs.toLong().coerceAtLeast(0L) else null
        }

        @JvmStatic
        fun finalizeSteps(
            steps: List<JobStepRecord>,
            finalState: JobState,
            failureReason: String?,
            nowSec: Long,
        ): List<JobStepRecord> {
            val out = steps.toMutableList()
            when (finalState) {
                JobState.PASSED -> {
                    for (i in out.indices) {
                        val s = out[i]
                        when (s.status) {
                            "running" -> {
                                val started = s.startedAt ?: nowSec
                                val dur = s.durationMs ?: ((nowSec - started) * 1000L).coerceAtLeast(0L)
                                if (s.key in LAKE_BUILD_STEP_KEYS) {
                                    val builtCount = if (s.progressUnit == "modules") (s.progressCurrent ?: 0L) else 0L
                                    if (builtCount > 0L) {
                                        out[i] = s.copy(
                                            status = "passed",
                                            progressCurrent = builtCount,
                                            progressTotal = builtCount,
                                            progressUnit = "modules",
                                            startedAt = started,
                                            finishedAt = nowSec,
                                            durationMs = dur,
                                        )
                                    } else {
                                        val wasLakeBuild = s.detail == null || s.detail in LAKE_BUILD_DEFAULT_DETAILS
                                        out[i] = s.copy(
                                            status = "passed",
                                            detail = if (wasLakeBuild) ALL_CACHED_DETAIL else s.detail,
                                            progressCurrent = null,
                                            progressTotal = null,
                                            progressUnit = null,
                                            startedAt = started,
                                            finishedAt = nowSec,
                                            durationMs = dur,
                                        )
                                    }
                                } else {
                                    out[i] = s.copy(
                                        status = "passed",
                                        progressCurrent = s.progressTotal ?: s.progressCurrent,
                                        startedAt = started,
                                        finishedAt = nowSec,
                                        durationMs = dur,
                                    )
                                }
                            }
                            "pending" -> {
                                out[i] = s.copy(status = "skipped")
                            }
                        }
                    }
                }
                JobState.CANCELLED -> {
                    val runningIdx = out.indexOfLast { it.status == "running" }
                    if (runningIdx >= 0) {
                        val s = out[runningIdx]
                        val started = s.startedAt ?: nowSec
                        out[runningIdx] = s.copy(
                            status = "cancelled",
                            detail = failureReason?.takeIf { it.isNotBlank() } ?: s.detail,
                            startedAt = started,
                            finishedAt = nowSec,
                            durationMs = s.durationMs ?: ((nowSec - started) * 1000L).coerceAtLeast(0L),
                        )
                    }
                }
                JobState.FAILED, JobState.RESOURCE_FAILED -> {
                    val targetIdx = out.indexOfLast { it.status == "running" }
                        .takeIf { it >= 0 }
                        ?: out.indexOfFirst { it.status == "pending" }
                    if (targetIdx >= 0) {
                        val s = out[targetIdx]
                        val started = s.startedAt ?: nowSec
                        out[targetIdx] = s.copy(
                            status = "failed",
                            detail = failureReason?.takeIf { it.isNotBlank() } ?: s.detail,
                            startedAt = started,
                            finishedAt = nowSec,
                            durationMs = s.durationMs ?: ((nowSec - started) * 1000L).coerceAtLeast(0L),
                        )
                    }
                }
                else -> Unit
            }
            return out
        }

        @JvmStatic
        fun finalizeRequeuedSteps(
            steps: List<JobStepRecord>,
            reason: String?,
            isRebase: Boolean,
            nowSec: Long,
        ): List<JobStepRecord> {
            val out = steps.toMutableList()
            val targetIdx = out.indexOfLast { it.status == "running" }
                .takeIf { it >= 0 }
                ?: out.indexOfFirst { it.status == "pending" }
            if (targetIdx >= 0) {
                val s = out[targetIdx]
                val started = s.startedAt ?: nowSec
                out[targetIdx] = s.copy(
                    status = if (isRebase) "cancelled" else "failed",
                    detail = reason?.takeIf { it.isNotBlank() } ?: s.detail,
                    startedAt = started,
                    finishedAt = nowSec,
                    durationMs = s.durationMs ?: ((nowSec - started) * 1000L).coerceAtLeast(0L),
                )
            }
            return out
        }

        /**
         * Fallback reconstruction for legacy/pre-upgrade jobs whose `attempt_history_json` is empty.
         * Replays the persisted job log file (splitting attempt slices when multiple attempts exist)
         * through the exact same step parser so historical and currently in-flight pre-upgrade jobs
         * still display rich per-attempt step timelines.
         */
        @JvmStatic
        fun reconstructFromLogAndSummary(
            summary: JobSummary,
            workerNodeName: String?,
            logFile: File?,
        ): List<JobAttemptRecord> {
            val nowSec = Clock.System.now().epochSeconds
            val createdSec = summary.createdAt.epochSeconds
            val startedSec = summary.startedAt?.epochSeconds
            val finishedSec = summary.finishedAt?.epochSeconds
            val rawText: String
            val baseOffset: Long
            if (logFile != null && logFile.isFile && logFile.length() > 0L) {
                val len = logFile.length()
                if (len <= MAX_RECONSTRUCT_LOG_BYTES) {
                    baseOffset = 0L
                    rawText = runCatching { logFile.readText(Charsets.UTF_8) }.getOrDefault("")
                } else {
                    baseOffset = len - MAX_RECONSTRUCT_LOG_BYTES
                    rawText = runCatching {
                        RandomAccessFile(logFile, "r").use { raf ->
                            raf.seek(baseOffset)
                            val buf = ByteArray(MAX_RECONSTRUCT_LOG_BYTES.toInt())
                            raf.readFully(buf)
                            String(buf, Charsets.UTF_8)
                        }
                    }.getOrDefault("")
                }
            } else {
                baseOffset = 0L
                rawText = ""
            }

            data class LogSlice(
                val attemptNo: Int,
                val workerName: String?,
                val slotIndex: Int?,
                val startOffset: Long,
                val endOffset: Long,
                val text: String,
            )

            val slices = mutableListOf<LogSlice>()
            if (rawText.isNotEmpty()) {
                val lines = rawText.split('\n')
                val starts = mutableListOf<Triple<Int, Long, Triple<Int?, String?, Int?>>>()
                var byteCursor = baseOffset
                var seenSourceCheckInCurrent = false
                for (i in lines.indices) {
                    val line = lines[i]
                    val trimmed = line.trim()
                    val banner = ATTEMPT_BANNER_RE.matchEntire(trimmed)
                    if (banner != null) {
                        starts.add(
                            Triple(
                                i,
                                byteCursor,
                                Triple(
                                    banner.groupValues[1].toIntOrNull(),
                                    banner.groupValues[2].takeIf { it.isNotBlank() },
                                    banner.groupValues[3].toIntOrNull()?.minus(1),
                                ),
                            )
                        )
                        seenSourceCheckInCurrent = false
                    } else if (
                        summary.attempt > 1 &&
                        seenSourceCheckInCurrent &&
                        (trimmed.startsWith("[Voirilean] Fetching ") || trimmed.startsWith("[Voirilean] Running source checks"))
                    ) {
                        starts.add(Triple(i, byteCursor, Triple(null, null, null)))
                        seenSourceCheckInCurrent = trimmed.startsWith("[Voirilean] Running source checks")
                    } else if (trimmed.startsWith("[Voirilean] Running source checks")) {
                        seenSourceCheckInCurrent = true
                    }
                    byteCursor += line.toByteArray(Charsets.UTF_8).size + 1L
                }
                val totalBytes = baseOffset + rawText.toByteArray(Charsets.UTF_8).size.toLong()
                if (starts.isEmpty()) {
                    slices.add(LogSlice(summary.attempt.coerceAtLeast(1), workerNodeName, summary.slotIndex, baseOffset, totalBytes, rawText))
                } else {
                    if (starts.first().first > 0) {
                        starts.add(0, Triple(0, baseOffset, Triple(1, null, null)))
                    }
                    for (idx in starts.indices) {
                        val (lineStart, byteStart, meta) = starts[idx]
                        val lineEnd = if (idx + 1 < starts.size) starts[idx + 1].first else lines.size
                        val byteEnd = if (idx + 1 < starts.size) starts[idx + 1].second else totalBytes
                        val attemptNo = meta.first ?: (idx + 1)
                        val isLatest = idx == starts.lastIndex
                        slices.add(
                            LogSlice(
                                attemptNo = attemptNo,
                                workerName = meta.second ?: if (isLatest) workerNodeName else null,
                                slotIndex = meta.third ?: if (isLatest) summary.slotIndex else null,
                                startOffset = byteStart,
                                endOffset = byteEnd,
                                text = lines.subList(lineStart, lineEnd).joinToString("\n") + "\n",
                            )
                        )
                    }
                }
            }

            if (slices.isEmpty()) {
                val initSteps = defaultStepsForKind(summary.kind, createdSec).toMutableList()
                if (summary.state != JobState.QUEUED && summary.state != JobState.DISPATCHING) {
                    markQueuePassed(initSteps, startedSec ?: createdSec)
                    val st = ActiveAttemptState(summary.kind, summary.attempt, initSteps)
                    applyPhaseFallback(st, summary.phase, startedSec ?: createdSec)
                }
                val finalSteps = if (summary.state.isTerminal()) {
                    finalizeSteps(initSteps, summary.state, summary.failureReason, finishedSec ?: nowSec)
                } else {
                    initSteps
                }
                return listOf(
                    JobAttemptRecord(
                        attempt = summary.attempt.coerceAtLeast(1),
                        rebaseAttempt = summary.rebaseAttempt,
                        state = OperationsQueryService.mapJobState(summary),
                        phase = summary.phase.name.lowercase(),
                        workerNodeId = summary.workerNodeId?.value,
                        workerNodeName = workerNodeName,
                        slotIndex = summary.slotIndex,
                        buildSeedUsed = summary.buildSeedUsed,
                        exitCode = summary.exitCode,
                        failureReason = summary.failureReason,
                        logStartOffset = 0L,
                        logEndOffset = null,
                        createdAt = createdSec,
                        startedAt = startedSec,
                        finishedAt = finishedSec,
                        durationMs = summary.durationMs,
                        prepareMs = summary.prepareMs,
                        buildMs = summary.buildMs,
                        auditMs = summary.auditMs,
                        steps = finalSteps,
                    )
                )
            }

            val out = mutableListOf<JobAttemptRecord>()
            for ((idx, slice) in slices.withIndex()) {
                val isLatest = idx == slices.lastIndex
                val attemptNo = if (isLatest) maxOf(slice.attemptNo, summary.attempt) else slice.attemptNo
                val initSteps = defaultStepsForKind(summary.kind, if (isLatest) (startedSec ?: createdSec) else createdSec).toMutableList()
                markQueuePassed(initSteps, if (isLatest) (startedSec ?: createdSec) else createdSec)
                val stateObj = ActiveAttemptState(summary.kind, attemptNo, initSteps)
                val stepTs = if (isLatest) (finishedSec ?: nowSec) else createdSec
                applyChunkLocked(stateObj, if (isLatest) summary.phase else JobPhase.FINISHED, slice.text, stepTs)
                val finalSteps = when {
                    !isLatest -> finalizeRequeuedSteps(stateObj.steps, summary.failureReason, isRebase = false, nowSec = stepTs)
                    summary.state.isTerminal() -> finalizeSteps(stateObj.steps, summary.state, summary.failureReason, finishedSec ?: nowSec)
                    else -> stateObj.steps.toList()
                }
                out.add(
                    JobAttemptRecord(
                        attempt = attemptNo,
                        rebaseAttempt = if (isLatest) summary.rebaseAttempt else 0,
                        state = if (isLatest) OperationsQueryService.mapJobState(summary) else "requeued",
                        phase = if (isLatest) summary.phase.name.lowercase() else "finished",
                        workerNodeId = if (isLatest) summary.workerNodeId?.value else null,
                        workerNodeName = slice.workerName,
                        slotIndex = slice.slotIndex,
                        buildSeedUsed = if (isLatest) summary.buildSeedUsed else false,
                        exitCode = if (isLatest) summary.exitCode else null,
                        failureReason = if (isLatest) summary.failureReason else summary.failureReason,
                        logStartOffset = slice.startOffset,
                        logEndOffset = if (isLatest && !summary.state.isTerminal()) null else slice.endOffset,
                        createdAt = if (idx == 0) createdSec else (startedSec ?: createdSec),
                        startedAt = if (isLatest) startedSec else null,
                        finishedAt = if (isLatest) finishedSec else null,
                        durationMs = if (isLatest) summary.durationMs else null,
                        prepareMs = if (isLatest) summary.prepareMs else null,
                        buildMs = if (isLatest) summary.buildMs else null,
                        auditMs = if (isLatest) summary.auditMs else null,
                        steps = finalSteps,
                    )
                )
            }
            return out.sortedByDescending { it.attempt }
        }
    }
}
