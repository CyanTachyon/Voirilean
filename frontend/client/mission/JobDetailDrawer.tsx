import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  ArrowLeft,
  Check,
  ChevronDown,
  ChevronRight,
  Download,
  ExternalLink,
  Filter,
  ListChecks,
  Loader2,
  Pin,
  PinOff,
  Search,
  SkipForward,
  Slash,
  Terminal,
  X,
  XCircle,
} from "lucide-react";
import { fetchPanelJobDetail, fetchPanelJobLog } from "../api";
import { triggerBlobDownload } from "../browser";
import { CopyButton } from "../CodeViewer";
import {
  badgeToneClass,
  isActiveJobState,
  isProjectAdmin,
  JOB_PHASE_LABELS,
  JOB_STATE_LABELS,
  jobStateTone,
} from "../domain";
import { clockTime, computeProgressPercent, durationMs, formatProgressPercent, liveDuration } from "../format";
import { promptCancelJob, useNowSec } from "../hooks";
import { SlideOverDrawer } from "../SlideOverDrawer";
import { TimingGanttBar } from "../TimingGanttBar";
import type {
  JobAttemptRecord,
  JobStepRecord,
  OpsJobRow,
  PanelJobDetailResponse,
  UserProfile,
} from "../schema";
import { useSseEvents } from "../useSseEvents";

export type JobDrawerView = "overview" | "log";

interface JobDetailDrawerProps {
  jobId: string | null;
  initialView?: JobDrawerView;
  fallbackJob?: OpsJobRow | null;
  user: UserProfile | null;
  authVersion: number;
  onClose: () => void;
  onBackToSession?: () => void;
  onOpenCardDossier: (
    cardCode: string,
    projectId: string,
    opts?: { tab?: "overview" | "sessions" | "code"; highlightJobId?: string; highlightSessionId?: string | null },
  ) => void;
  onJobMutated?: () => void;
}

const JOB_EVENTS = ["jobs_changed"] as const;
const LAKE_COMPILE_STEP_KEYS = new Set(["build_lib", "build_targets", "build_lean"]);

function attemptStateLabel(state: string): string {
  const s = state.toLowerCase();
  if (s === "requeued") return "已重排";
  return JOB_STATE_LABELS[s] || state;
}

function attemptStateToneClass(state: string): string {
  const s = state.toLowerCase();
  if (s === "requeued") return badgeToneClass("warn");
  return badgeToneClass(jobStateTone(s));
}

function classifyLogLine(line: string): "err" | "warn" | "ok" | "normal" {
  const low = line.toLowerCase();
  if (low.includes("error:") || low.includes("uncaught") || low.includes("failed") || low.includes("violation")) {
    return "err";
  }
  if (low.includes("warning:") || low.includes("[warn]")) return "warn";
  if (low.includes("✔") || low.includes("build completed") || low.includes("audit passed")) return "ok";
  return "normal";
}

function formatProgressUnit(unit?: string | null): string {
  switch (unit) {
    case "modules":
      return "模块";
    case "blobs":
      return "Blob";
    case "batches":
      return "批";
    case "files":
      return "文件";
    default:
      return unit || "";
  }
}

function computeStepDurationLabel(step: JobStepRecord, liveNowSec: number): string | null {
  if (step.durationMs != null && step.status !== "running") {
    return durationMs(step.durationMs);
  }
  if (step.status === "running" && step.startedAt != null) {
    return liveDuration(Math.max(0, liveNowSec - step.startedAt));
  }
  if (step.startedAt != null && step.finishedAt != null) {
    return durationMs(Math.max(0, (step.finishedAt - step.startedAt) * 1000));
  }
  return null;
}

function StepStatusIcon({ status }: { status: string }) {
  switch (status) {
    case "passed":
      return <Check size={12} strokeWidth={2.6} />;
    case "running":
      return <Loader2 size={12} className="vl-spin" />;
    case "failed":
      return <X size={12} strokeWidth={2.6} />;
    case "cancelled":
      return <Slash size={11} strokeWidth={2.4} />;
    case "skipped":
      return <SkipForward size={11} strokeWidth={2.2} />;
    default:
      return <span className="job-step-dot-pending" />;
  }
}

export function JobDetailDrawer({
  jobId,
  initialView = "overview",
  fallbackJob,
  user,
  authVersion,
  onClose,
  onBackToSession,
  onOpenCardDossier,
  onJobMutated,
}: JobDetailDrawerProps) {
  const [view, setView] = useState<JobDrawerView>(initialView);
  const [detail, setDetail] = useState<PanelJobDetailResponse | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState("");
  const [busyCancel, setBusyCancel] = useState(false);

  // Per-attempt expand state; reset when jobId changes; auto-expands active attempt
  const [expandedAttempts, setExpandedAttempts] = useState<Record<number, boolean>>({});
  const initializedAttemptKeyRef = useRef<string>("");

  // Log viewer state (only streams when view === "log")
  const [logAttemptScope, setLogAttemptScope] = useState<number | null>(null);
  const [logStartOffset, setLogStartOffset] = useState<number>(0);
  const [logEndOffsetCap, setLogEndOffsetCap] = useState<number | null>(null);
  const [logText, setLogText] = useState("");
  const [logEof, setLogEof] = useState(false);
  const [logPhase, setLogPhase] = useState("");
  const [logLoading, setLogLoading] = useState(false);
  const [logError, setLogError] = useState("");
  const [logSearch, setLogSearch] = useState("");
  const [onlyErrors, setOnlyErrors] = useState(false);
  const [autoFollow, setAutoFollow] = useState(true);

  const logPreRef = useRef<HTMLPreElement | null>(null);
  const nextOffsetRef = useRef(0);
  const loadedJobIdRef = useRef<string | null>(null);
  const prevJobIdRef = useRef<string | null>(null);
  const viewRef = useRef<JobDrawerView>(view);
  viewRef.current = view;
  const pumpLogRef = useRef<(() => void) | null>(null);

  // Sync view when jobId / initialView changes
  useEffect(() => {
    if (!jobId) {
      setDetail(null);
      setError("");
      setExpandedAttempts({});
      initializedAttemptKeyRef.current = "";
      return;
    }
    setView(initialView);
    setLogAttemptScope(null);
    setLogStartOffset(0);
    setLogEndOffsetCap(null);
    setLogSearch("");
    setOnlyErrors(false);
    setAutoFollow(true);
    setExpandedAttempts({});
    initializedAttemptKeyRef.current = "";
  }, [jobId, initialView]);

  // Fetch job detail (GET /api/jobs/{id}/detail)
  const loadDetail = useCallback(
    async (signal?: AbortSignal, silent = false) => {
      if (!jobId) return;
      if (!silent) setLoading(true);
      setError("");
      try {
        const res = await fetchPanelJobDetail(jobId, signal);
        if (!signal?.aborted) setDetail(res);
      } catch (err) {
        if (!signal?.aborted) setError(err instanceof Error ? err.message : String(err));
      } finally {
        if (!signal?.aborted && !silent) setLoading(false);
      }
    },
    [jobId],
  );

  const effectiveState = (detail?.job.state || fallbackJob?.state || "queued").toLowerCase();
  const effectivePhase = (detail?.job.phase || fallbackJob?.phase || logPhase || "").toLowerCase();
  const jobIsActive = isActiveJobState(effectiveState);
  const jobIsActiveRef = useRef(jobIsActive);
  jobIsActiveRef.current = jobIsActive;

  const liveNowSec = useNowSec(Boolean(jobId && jobIsActive));

  const { refresh: refreshDetail } = useSseEvents({
    enabled: Boolean(jobId),
    events: JOB_EVENTS,
    authVersion,
    onRefresh: async signal => {
      const isFirstForJob = loadedJobIdRef.current !== jobId;
      await loadDetail(signal, !isFirstForJob);
      if (!signal.aborted) {
        loadedJobIdRef.current = jobId;
        if (viewRef.current === "log") {
          pumpLogRef.current?.();
        }
      }
    },
    onJobProgress: ev => {
      if (!jobId || ev.jobId !== jobId) return;
      setLogPhase(ev.phase.toLowerCase());
      setDetail(prev => {
        if (!prev || prev.job.id !== ev.jobId) return prev;
        const nextJob: OpsJobRow = {
          ...prev.job,
          attempt: ev.attempt,
          phase: ev.phase,
          activeStepLabel: ev.activeStepLabel ?? null,
          activeStepProgressCurrent: ev.activeStepProgressCurrent ?? null,
          activeStepProgressTotal: ev.activeStepProgressTotal ?? null,
          activeStepProgressUnit: ev.activeStepProgressUnit ?? null,
        };
        let found = false;
        const nextAttempts = prev.attempts.map(att => {
          if (att.attempt !== ev.attempt) return att;
          found = true;
          return {
            ...att,
            phase: ev.phase,
            steps: ev.steps.length > 0 ? ev.steps : att.steps,
          };
        });
        return {
          ...prev,
          job: nextJob,
          attempts: found ? nextAttempts : prev.attempts,
        };
      });
      if (ev.hasNewLog && viewRef.current === "log") {
        pumpLogRef.current?.();
      }
    },
  });

  useEffect(() => {
    if (!jobId) {
      loadedJobIdRef.current = null;
      prevJobIdRef.current = null;
      return;
    }
    if (prevJobIdRef.current != null && prevJobIdRef.current !== jobId) {
      void refreshDetail(true);
    }
    prevJobIdRef.current = jobId;
  }, [jobId, refreshDetail]);

  const attempts = detail?.attempts || [];

  // Default expand rule: newest active attempt expanded, others collapsed; if terminal, newest attempt expanded
  useEffect(() => {
    if (!jobId || attempts.length === 0) return;
    const activeAtt = attempts.find(a => isActiveJobState(a.state));
    const defaultTarget = activeAtt ? activeAtt.attempt : attempts[0].attempt;
    const key = `${jobId}:${activeAtt ? `active:${activeAtt.attempt}` : `term:${attempts[0].attempt}`}`;
    if (initializedAttemptKeyRef.current !== key) {
      initializedAttemptKeyRef.current = key;
      const next: Record<number, boolean> = {};
      for (const a of attempts) {
        next[a.attempt] = a.attempt === defaultTarget;
      }
      setExpandedAttempts(next);
    }
  }, [jobId, attempts]);

  // Pure SSE-driven incremental log tailing ONLY while view === "log" (zero polling timers)
  useEffect(() => {
    if (!jobId || view !== "log") {
      pumpLogRef.current = null;
      return;
    }
    let cancelled = false;
    let running = false;
    let again = false;
    const baseStart = Math.max(0, logStartOffset);
    nextOffsetRef.current = baseStart;
    setLogText("");
    setLogEof(false);
    setLogError("");
    setLogLoading(true);

    const pump = async (initial: boolean) => {
      if (cancelled) return;
      if (running) {
        again = true;
        return;
      }
      running = true;
      try {
        let safety = 0;
        while (!cancelled && safety < 24) {
          safety++;
          const remainingCap =
            logEndOffsetCap != null ? Math.max(0, logEndOffsetCap - nextOffsetRef.current) : 65536;
          if (logEndOffsetCap != null && remainingCap <= 0) {
            setLogEof(true);
            break;
          }
          const fetchLim = Math.min(65536, remainingCap);
          const slice = await fetchPanelJobLog(jobId, nextOffsetRef.current, fetchLim);
          if (cancelled) return;
          setLogPhase((slice.phase || "").toLowerCase());
          if (slice.content) {
            setLogText(prev => prev + slice.content);
          }
          const advanced = slice.nextOffset > nextOffsetRef.current;
          nextOffsetRef.current = slice.nextOffset;
          const reachedCap = logEndOffsetCap != null && nextOffsetRef.current >= logEndOffsetCap;
          setLogEof(slice.eof || reachedCap);
          if (initial) setLogLoading(false);
          if (slice.eof || reachedCap || !advanced) break;
        }
      } catch (err) {
        if (!cancelled) {
          setLogLoading(false);
          setLogError(err instanceof Error ? err.message : String(err));
        }
      } finally {
        running = false;
        if (!cancelled) {
          setLogLoading(false);
          if (again) {
            again = false;
            void pump(false);
          }
        }
      }
    };

    pumpLogRef.current = () => {
      void pump(false);
    };
    void pump(true);
    return () => {
      cancelled = true;
      pumpLogRef.current = null;
    };
  }, [jobId, view, logStartOffset, logEndOffsetCap]);

  useEffect(() => {
    if (view === "log" && autoFollow && logPreRef.current) {
      logPreRef.current.scrollTop = logPreRef.current.scrollHeight;
    }
  }, [view, logText, autoFollow]);

  const renderedLogLines = useMemo(() => {
    if (!logText) return [];
    const q = logSearch.trim().toLowerCase();
    const lines = logText.split("\n");
    const out: { idx: number; text: string; kind: "err" | "warn" | "ok" | "normal" }[] = [];
    for (let i = 0; i < lines.length; i++) {
      const text = lines[i];
      const kind = classifyLogLine(text);
      if (onlyErrors && kind !== "err" && kind !== "warn") continue;
      if (q && !text.toLowerCase().includes(q)) continue;
      out.push({ idx: i, text, kind });
    }
    return out;
  }, [logText, logSearch, onlyErrors]);

  if (!jobId) return null;

  const job = detail?.job ?? fallbackJob;
  const projectId = job?.projectId || "";
  const cardCode = job?.cardCode || "";
  const cardTitle = job?.cardTitle || "";
  const kind = job?.kind || "CHECK";
  const ownerDisplay = job?.ownerDisplayName || job?.ownerUsername || "—";
  const ownerUsername = job?.ownerUsername || null;
  const workerNodeName = job?.workerNodeName || null;
  const slotIndex = job?.slotIndex ?? null;
  const attemptCount = job?.attempt ?? 1;
  const rebaseCount = job?.rebaseAttempt ?? 0;
  const createdAt = job?.createdAt ?? 0;
  const startedAt = job?.startedAt ?? null;
  const finishedAt = job?.finishedAt ?? null;
  const waitMs =
    job?.waitMs ??
    (createdAt > 0
      ? Math.max(0, ((startedAt ?? (jobIsActive ? liveNowSec : createdAt)) - createdAt) * 1000)
      : null);
  const prepareMs = job?.prepareMs ?? null;
  const buildMs = job?.buildMs ?? null;
  const auditMs = job?.auditMs ?? null;
  const durationValMs = job?.durationMs ?? null;
  const failureReason = job?.failureReason || null;
  const buildSeedUsed = job?.buildSeedUsed ?? false;
  const targetPaths = detail?.targetPaths?.length
    ? detail.targetPaths
    : job?.targetPath
      ? [job.targetPath]
      : [];

  const totalElapsedMs = jobIsActive
    ? createdAt > 0
      ? Math.max(0, liveNowSec - createdAt) * 1000
      : null
    : waitMs != null && durationValMs != null
      ? waitMs + durationValMs
      : finishedAt != null && createdAt > 0
        ? Math.max(0, (finishedAt - createdAt) * 1000)
        : durationValMs;

  const canCancel =
    jobIsActive &&
    Boolean(projectId) &&
    (isProjectAdmin(user, projectId) ||
      (Boolean(user) && Boolean(ownerUsername) && ownerUsername === user?.username));

  const isCardBacked = kind !== "REBUILD" && Boolean(cardCode) && cardCode !== "REBUILD" && Boolean(projectId);

  const openLogForAttempt = (att: JobAttemptRecord | null) => {
    if (!att) {
      setLogAttemptScope(null);
      setLogStartOffset(0);
      setLogEndOffsetCap(null);
      setAutoFollow(true);
    } else {
      setLogAttemptScope(att.attempt);
      setLogStartOffset(Math.max(0, att.logStartOffset || 0));
      setLogEndOffsetCap(att.logEndOffset != null && att.logEndOffset > (att.logStartOffset || 0) ? att.logEndOffset : null);
      setAutoFollow(isActiveJobState(att.state));
    }
    setView("log");
  };

  const handleCancel = async () => {
    setBusyCancel(true);
    setError("");
    try {
      const done = await promptCancelJob(jobId, `${projectId}:${cardCode} (${kind})`);
      if (!done) return;
      await loadDetail(undefined, true);
      onJobMutated?.();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusyCancel(false);
    }
  };

  const stateBadgeText =
    effectiveState === "running"
      ? JOB_PHASE_LABELS[effectivePhase] || job?.phase || "处理中"
      : JOB_STATE_LABELS[effectiveState] || effectiveState;

  return (
    <SlideOverDrawer
      open
      ariaLabel={`作业详情 ${jobId.slice(0, 8)}`}
      panelClassName="job-detail-panel"
      onClose={onClose}
      headerLeft={(
        <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 8, minWidth: 0, flex: 1 }}>
          <span className={`vl-dot lg dot-${effectiveState}`} />
          {isCardBacked ? (
            <button
              type="button"
              className="vl-link-btn mono"
              style={{ fontSize: 15, fontWeight: 700, textAlign: "left" }}
              onClick={() => {
                onClose();
                onOpenCardDossier(cardCode, projectId, {
                  tab: "sessions",
                  highlightJobId: jobId,
                  highlightSessionId: job?.sessionId ?? null,
                });
              }}
            >
              {projectId}:{cardCode} <ExternalLink size={12} style={{ flexShrink: 0 }} />
            </button>
          ) : (
            <code style={{ fontSize: 15, fontWeight: 700 }}>
              {projectId}:{cardCode || "JOB"}
            </code>
          )}
          <span className="vl-badge">{kind}</span>
          <span className={badgeToneClass(jobStateTone(effectiveState))}>{stateBadgeText}</span>
          <CopyButton
            text={jobId}
            label={jobId.slice(0, 8)}
            copiedLabel="已复制 UUID"
            className="vl-badge mono"
            showIcon={false}
          />
        </div>
      )}
      headerActions={(
        <>
          {onBackToSession && (
            <button
              type="button"
              className="vl-btn sm"
              onClick={onBackToSession}
            >
              <ArrowLeft size={13} /> 会话作业
            </button>
          )}
          {view === "overview" ? (
            <button
              type="button"
              className="vl-btn primary sm"
              onClick={() => openLogForAttempt(null)}
            >
              <Terminal size={13} /> 查看日志
            </button>
          ) : (
            <button
              type="button"
              className="vl-btn sm"
              onClick={() => setView("overview")}
            >
              <ListChecks size={13} /> 返回步骤
            </button>
          )}
          {canCancel && (
            <button
              type="button"
              className="vl-btn sm danger"
              disabled={busyCancel}
              onClick={() => void handleCancel()}
            >
              <XCircle size={13} /> {busyCancel ? "取消中…" : "取消"}
            </button>
          )}
        </>
      )}
      headerExtra={(
        <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", justifyContent: "space-between", gap: 8 }}>
          <div style={{ fontSize: 12.5, color: "var(--text-2)", minWidth: 0, overflowWrap: "anywhere" }}>
            {targetPaths[0] || cardTitle || "作业执行详情"}
            {targetPaths.length > 1 ? ` 等 ${targetPaths.length} 个目标` : ""}
          </div>
          <div className="mono" style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 8, fontSize: 11.5, color: "var(--text-3)" }}>
            {detail?.targetMainlineRevisionSeq != null && <span>基准 Rev #{detail.targetMainlineRevisionSeq}</span>}
            {job?.publishedRevisionSeq != null && <span>产出 Rev #{job.publishedRevisionSeq}</span>}
            {buildSeedUsed && <span className="vl-badge tone-ok">命中本地构建种子</span>}
          </div>
        </div>
      )}
    >

        {/* VIEW 1: Basic Info + Newest-First Collapsible Attempts + Vertical Multi-Step Stepper */}
        {view === "overview" && (
          <div className="dossier-body">
            {error && <p className="vl-error" style={{ margin: 0 }}>{error}</p>}

            {/* Top Basic Info KPIs */}
            <div className="dossier-kpis">
              <div className="dossier-kpi">
                <span>{jobIsActive ? "已运行时长" : "端到端总耗时"}</span>
                <strong className="mono">
                  {jobIsActive
                    ? liveDuration(createdAt > 0 ? Math.max(0, liveNowSec - createdAt) : null)
                    : durationMs(totalElapsedMs)}
                </strong>
              </div>
              <div className="dossier-kpi">
                <span>尝试次数</span>
                <strong className="mono">
                  第 {attemptCount} 次
                  {rebaseCount > 0 ? ` · Rebase ${rebaseCount}` : ""}
                </strong>
              </div>
              <div className="dossier-kpi">
                <span>执行节点</span>
                <strong className="mono" style={{ fontSize: 13, overflowWrap: "anywhere" }}>
                  {workerNodeName
                    ? `${workerNodeName}${slotIndex != null ? ` #${slotIndex + 1}` : ""}`
                    : jobIsActive
                      ? "排队等待分配"
                      : "—"}
                </strong>
              </div>
              <div className="dossier-kpi">
                <span>发起人</span>
                <strong style={{ fontSize: 13, overflowWrap: "anywhere" }}>{ownerDisplay}</strong>
              </div>
            </div>

            {/* 4-Stage Timing Breakdown Bar */}
            {(waitMs != null || prepareMs != null || buildMs != null || auditMs != null) && (
              <div className="job-meta-card">
                <TimingGanttBar
                  waitMs={waitMs}
                  prepareMs={prepareMs}
                  buildMs={buildMs}
                  auditMs={auditMs}
                  totalMs={totalElapsedMs}
                />
                <div className="job-meta-timestamps mono">
                  {createdAt > 0 && <span>入队 {clockTime(createdAt, true)}</span>}
                  {startedAt != null && <span>开始 {clockTime(startedAt, true)}</span>}
                  {finishedAt != null && <span>结束 {clockTime(finishedAt, true)}</span>}
                  {job?.exitCode != null && <span>Exit {job.exitCode}</span>}
                </div>
              </div>
            )}

            {/* Failure / Cancellation Banner */}
            {failureReason && !jobIsActive && (
              <div className="job-failure-banner">
                <strong>{effectiveState === "cancelled" ? "取消原因" : "失败原因"}</strong>
                <div className="mono" style={{ fontSize: 12, marginTop: 4, whiteSpace: "pre-wrap", wordBreak: "break-word" }}>
                  {failureReason}
                </div>
              </div>
            )}

            {/* Collapsible Attempt Cards (Newest First) */}
            <div className="job-attempts-section">
              <div className="job-attempts-section-head">
                <strong>执行尝试（最新在最上）</strong>
                <span className="mono" style={{ fontSize: 11.5, color: "var(--text-3)" }}>
                  共 {attempts.length || attemptCount} 次尝试
                </span>
              </div>

              {loading && attempts.length === 0 ? (
                <div className="vl-loading">正在加载各次尝试与步骤进度…</div>
              ) : attempts.length === 0 ? (
                <div className="mission-empty-inline">暂无详细尝试步骤记录，可点击右上角「查看日志」查看原始输出。</div>
              ) : (
                <div className="job-attempt-list">
                  {attempts.map(att => {
                    const isOpen = Boolean(expandedAttempts[att.attempt]);
                    const attActive = isActiveJobState(att.state);
                    const attElapsedSec =
                      attActive && (att.startedAt || att.createdAt)
                        ? Math.max(0, liveNowSec - (att.startedAt || att.createdAt))
                        : null;
                    const attDurationText = attActive
                      ? liveDuration(attElapsedSec)
                      : att.durationMs != null
                        ? durationMs(att.durationMs)
                        : att.startedAt != null && att.finishedAt != null
                          ? durationMs(Math.max(0, (att.finishedAt - att.startedAt) * 1000))
                          : null;

                    return (
                      <section
                        key={att.attempt}
                        className={`job-attempt-card ${attActive ? "is-active" : ""} ${isOpen ? "is-open" : ""}`}
                      >
                        <div
                          role="button"
                          tabIndex={0}
                          className="job-attempt-head"
                          aria-expanded={isOpen}
                          onClick={() =>
                            setExpandedAttempts(prev => ({
                              ...prev,
                              [att.attempt]: !prev[att.attempt],
                            }))
                          }
                          onKeyDown={e => {
                            if (e.key === "Enter" || e.key === " ") {
                              e.preventDefault();
                              setExpandedAttempts(prev => ({
                                ...prev,
                                [att.attempt]: !prev[att.attempt],
                              }));
                            }
                          }}
                        >
                          <div className="job-attempt-head-main">
                            <div className="job-attempt-head-top">
                              <span className="job-attempt-chevron">
                                {isOpen ? <ChevronDown size={15} /> : <ChevronRight size={15} />}
                              </span>
                              <strong className="mono" style={{ fontSize: 13 }}>
                                第 #{att.attempt} 次尝试
                              </strong>
                              {attActive && <span className="vl-badge tone-info">进行中</span>}
                              {att.rebaseAttempt > 0 && (
                                <span className="vl-badge tone-warn">Rebase #{att.rebaseAttempt}</span>
                              )}
                              <span className={attemptStateToneClass(att.state)}>
                                {attemptStateLabel(att.state)}
                              </span>
                              {att.workerNodeName && (
                                <span className="mono job-attempt-worker">
                                  {att.workerNodeName}
                                  {att.slotIndex != null ? ` #${att.slotIndex + 1}` : ""}
                                </span>
                              )}
                            </div>

                            <div className="job-attempt-head-sub mono">
                              {att.startedAt != null ? (
                                <span>开始 {clockTime(att.startedAt, true)}</span>
                              ) : att.createdAt > 0 ? (
                                <span>入队 {clockTime(att.createdAt, true)}</span>
                              ) : null}
                              {attDurationText && <span>· 耗时 {attDurationText}</span>}
                              {att.buildSeedUsed && <span>· 命中种子</span>}
                              {!isOpen && att.failureReason && (
                                <span className="job-attempt-reason-preview" title={att.failureReason}>
                                  · {att.failureReason}
                                </span>
                              )}
                            </div>
                          </div>

                          <button
                            type="button"
                            className="vl-btn sm"
                            style={{ height: 26, padding: "0 9px", fontSize: 11.5, flexShrink: 0 }}
                            title={`查看第 #${att.attempt} 次尝试日志`}
                            onClick={e => {
                              e.stopPropagation();
                              openLogForAttempt(att);
                            }}
                          >
                            <Terminal size={12} /> 日志
                          </button>
                        </div>

                        {isOpen && (
                          <div className="job-attempt-body">
                            <div className="job-stepper">
                              {att.steps.map((step, idx) => {
                                const isLast = idx === att.steps.length - 1;
                                const stepDur = computeStepDurationLabel(step, liveNowSec);
                                const hasDeterminate =
                                  step.progressTotal != null &&
                                  step.progressTotal > 0 &&
                                  step.progressCurrent != null;
                                const isLakeCompileZero =
                                  !hasDeterminate &&
                                  step.status === "running" &&
                                  LAKE_COMPILE_STEP_KEYS.has(step.key);
                                const pct = hasDeterminate
                                  ? computeProgressPercent(step.progressCurrent!, step.progressTotal!)
                                  : isLakeCompileZero
                                    ? 0
                                    : null;
                                const showIndeterminate =
                                  !hasDeterminate && !isLakeCompileZero && step.status === "running";
                                const unitLabel = formatProgressUnit(step.progressUnit);

                                return (
                                  <div
                                    key={`${att.attempt}-${step.key}`}
                                    className={`job-step-row is-${step.status}`}
                                  >
                                    <div className="job-step-rail-col">
                                      <span className={`job-step-node is-${step.status}`}>
                                        <StepStatusIcon status={step.status} />
                                      </span>
                                      {!isLast && <span className={`job-step-rail is-${step.status}`} />}
                                    </div>

                                    <div className="job-step-content">
                                      <div className="job-step-top">
                                        <span className="job-step-label">
                                          <span className="job-step-index mono">{idx + 1}.</span>
                                          {step.label}
                                        </span>
                                        <div className="job-step-right mono">
                                          {hasDeterminate ? (
                                            <span className="job-step-count">
                                              {step.progressCurrent!.toLocaleString()} / {step.progressTotal!.toLocaleString()}
                                              {unitLabel ? ` ${unitLabel}` : ""}
                                              {pct != null ? ` · ${formatProgressPercent(pct)}` : ""}
                                            </span>
                                          ) : isLakeCompileZero ? (
                                            <span className="job-step-count">0%</span>
                                          ) : null}
                                          {stepDur && <span className="job-step-dur">{stepDur}</span>}
                                        </div>
                                      </div>

                                      {step.detail && (
                                        <div className="job-step-detail mono" title={step.detail}>
                                          {step.detail}
                                        </div>
                                      )}

                                      {(hasDeterminate || isLakeCompileZero || showIndeterminate) && (
                                        <div
                                          className="job-step-progress-track"
                                          role="progressbar"
                                          aria-valuenow={pct ?? undefined}
                                          aria-valuemin={0}
                                          aria-valuemax={100}
                                        >
                                          <div
                                            className={`job-step-progress-fill is-${step.status} ${
                                              showIndeterminate ? "is-indeterminate" : ""
                                            }`}
                                            style={pct != null ? { width: `${pct}%` } : undefined}
                                          />
                                        </div>
                                      )}
                                    </div>
                                  </div>
                                );
                              })}
                            </div>

                            {att.failureReason && (
                              <div className="job-attempt-failure mono">
                                {att.failureReason}
                              </div>
                            )}
                          </div>
                        )}
                      </section>
                    );
                  })}
                </div>
              )}
            </div>
          </div>
        )}

        {/* VIEW 2: Full Streaming Log Terminal inside Drawer */}
        {view === "log" && (
          <div className="job-drawer-terminal">
            {attempts.length > 1 && (
              <div className="job-log-attempt-bar">
                <span className="mono" style={{ fontSize: 11, color: "var(--text-3)" }}>日志范围：</span>
                <button
                  type="button"
                  className={`vl-btn sm ${logAttemptScope === null ? "primary" : ""}`}
                  style={{ height: 24, padding: "0 9px", fontSize: 11 }}
                  onClick={() => openLogForAttempt(null)}
                >
                  全部日志
                </button>
                {attempts.map(att => (
                  <button
                    key={att.attempt}
                    type="button"
                    className={`vl-btn sm ${logAttemptScope === att.attempt ? "primary" : ""}`}
                    style={{ height: 24, padding: "0 9px", fontSize: 11 }}
                    onClick={() => openLogForAttempt(att)}
                  >
                    第 #{att.attempt} 次
                    {att.workerNodeName ? ` (${att.workerNodeName})` : ""}
                  </button>
                ))}
              </div>
            )}

            <div className="mission-terminal-toolbar">
              <div className="mission-terminal-toolbar-left">
                <div className="vl-search-wrap mission-log-search">
                  <Search size={13} className="vl-search-icon" aria-hidden="true" />
                  <input
                    className="vl-input sm"
                    value={logSearch}
                    onChange={e => setLogSearch(e.target.value)}
                    placeholder="过滤日志关键词…"
                    aria-label="过滤日志关键词"
                  />
                  {logSearch && (
                    <button
                      type="button"
                      className="icon-button"
                      style={{ position: "absolute", right: 2, top: "50%", transform: "translateY(-50%)", width: 24, height: 24 }}
                      onClick={() => setLogSearch("")}
                      aria-label="清空日志搜索"
                    >
                      <X size={12} />
                    </button>
                  )}
                </div>
                <button
                  type="button"
                  className={`vl-btn sm ${onlyErrors ? "primary" : ""}`}
                  onClick={() => setOnlyErrors(v => !v)}
                >
                  <Filter size={12} /> 仅告警/错误
                </button>
              </div>

              <div className="mission-terminal-toolbar-right">
                <span className="mono mission-log-status">
                  {logEof ? "EOF" : "流式追尾中"}
                  {effectivePhase ? ` · ${JOB_PHASE_LABELS[effectivePhase] || effectivePhase}` : ""}
                </span>
                <button
                  type="button"
                  className={`vl-btn sm ${autoFollow ? "primary" : ""}`}
                  onClick={() => setAutoFollow(v => !v)}
                  title="自动滚动到底部"
                >
                  {autoFollow ? <Pin size={12} /> : <PinOff size={12} />} 追尾
                </button>
                <CopyButton text={logText} className="vl-btn sm" iconSize={12} disabled={!logText} />
                <button
                  type="button"
                  className="vl-btn sm"
                  disabled={!logText}
                  onClick={() => {
                    triggerBlobDownload(
                      new Blob([logText], { type: "text/plain;charset=utf-8" }),
                      `voirilean-job-${jobId.slice(0, 8)}${logAttemptScope != null ? `-attempt${logAttemptScope}` : ""}.log`,
                    );
                  }}
                >
                  <Download size={12} /> .log
                </button>
              </div>
            </div>

            <pre ref={logPreRef} className="mission-terminal-pre">
              {logError ? (
                <span className="log-line-err">读取日志失败：{logError}</span>
              ) : logLoading && !logText ? (
                <span className="muted">正在从服务端流式拉取完整作业日志…</span>
              ) : renderedLogLines.length === 0 ? (
                <span className="muted">
                  {logText ? "没有匹配当前过滤条件的日志行。" : "作业尚无输出日志，正在等待执行节点回传…"}
                </span>
              ) : (
                renderedLogLines.map(item => (
                  <span
                    key={item.idx}
                    className={
                      item.kind === "err"
                        ? "log-line-err"
                        : item.kind === "warn"
                          ? "log-line-warn"
                          : item.kind === "ok"
                            ? "log-line-ok"
                            : undefined
                    }
                  >
                    {item.text}
                    {"\n"}
                  </span>
                ))
              )}
            </pre>
          </div>
        )}
    </SlideOverDrawer>
  );
}
