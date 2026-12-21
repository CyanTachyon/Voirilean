import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  Check,
  ChevronDown,
  ChevronRight,
  Copy,
  Download,
  ExternalLink,
  Filter,
  ListChecks,
  Loader2,
  Maximize2,
  Minimize2,
  Pin,
  PinOff,
  Search,
  SkipForward,
  Slash,
  Terminal,
  X,
  XCircle,
} from "lucide-react";
import { apiFetch, fetchPanelJobDetail, fetchPanelJobLog } from "../api";
import { acquireBodyScrollLock, copyTextToClipboard, triggerBlobDownload } from "../browser";
import { promptDialog } from "../DialogHost";
import { TimingGanttBar } from "../dossier/CardDossierDrawer";
import {
  badgeToneClass,
  isProjectAdmin,
  JOB_PHASE_LABELS,
  JOB_STATE_LABELS,
  jobStateTone,
} from "../domain";
import { clockTime, computeProgressPercent, durationMs, formatProgressPercent, liveDuration } from "../format";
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
  onOpenCardDossier: (
    cardCode: string,
    projectId: string,
    opts?: { tab?: "overview" | "sessions" | "code"; highlightJobId?: string },
  ) => void;
  onJobMutated?: () => void;
}

const JOB_EVENTS = ["jobs_changed"] as const;

function isActiveState(state: string): boolean {
  const s = state.toLowerCase();
  return s === "queued" || s === "dispatching" || s === "running";
}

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
  onOpenCardDossier,
  onJobMutated,
}: JobDetailDrawerProps) {
  const [maximized, setMaximized] = useState(false);
  const [view, setView] = useState<JobDrawerView>(initialView);
  const [detail, setDetail] = useState<PanelJobDetailResponse | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState("");
  const [busyCancel, setBusyCancel] = useState(false);
  const [copiedId, setCopiedId] = useState(false);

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
  const [copiedLog, setCopiedLog] = useState(false);

  const logPreRef = useRef<HTMLPreElement | null>(null);
  const nextOffsetRef = useRef(0);
  const loadedJobIdRef = useRef<string | null>(null);
  const prevJobIdRef = useRef<string | null>(null);

  const [nowMs, setNowMs] = useState(() => Date.now());
  const liveNowSec = Math.floor(nowMs / 1000);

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

  // Body scroll lock & Escape to close
  useEffect(() => {
    if (!jobId) return;
    const release = acquireBodyScrollLock();
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") onClose();
    };
    window.addEventListener("keydown", onKey);
    return () => {
      release();
      window.removeEventListener("keydown", onKey);
    };
  }, [jobId, onClose]);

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

  const effectiveState = (detail?.state || fallbackJob?.state || "queued").toLowerCase();
  const effectivePhase = (detail?.phase || fallbackJob?.phase || logPhase || "").toLowerCase();
  const jobIsActive = isActiveState(effectiveState);
  const jobIsActiveRef = useRef(jobIsActive);
  jobIsActiveRef.current = jobIsActive;

  const { refresh: refreshDetail } = useSseEvents({
    enabled: Boolean(jobId),
    path: "/api/events",
    events: JOB_EVENTS,
    authVersion,
    pollMs: jobIsActive ? 2000 : 0,
    onRefresh: async signal => {
      const isFirstForJob = loadedJobIdRef.current !== jobId;
      await loadDetail(signal, !isFirstForJob);
      if (!signal.aborted) loadedJobIdRef.current = jobId;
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

  // Live 1s ticking clock when job is active
  useEffect(() => {
    if (!jobId || !jobIsActive) return;
    setNowMs(Date.now());
    const timer = window.setInterval(() => setNowMs(Date.now()), 1000);
    return () => window.clearInterval(timer);
  }, [jobId, jobIsActive]);

  // Attempts sorted newest-first (defensive sort in addition to backend ordering)
  const attempts = useMemo<JobAttemptRecord[]>(() => {
    const raw = detail?.attempts || [];
    return [...raw].sort((a, b) => b.attempt - a.attempt);
  }, [detail?.attempts]);

  // Default expand rule: newest active attempt expanded, others collapsed; if terminal, newest attempt expanded
  useEffect(() => {
    if (!jobId || attempts.length === 0) return;
    const activeAtt = attempts.find(a => isActiveState(a.state));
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

  // Incremental streaming log tailing ONLY while view === "log"
  useEffect(() => {
    if (!jobId || view !== "log") return;
    let cancelled = false;
    let timer: number | undefined;
    nextOffsetRef.current = Math.max(0, logStartOffset);
    setLogText("");
    setLogEof(false);
    setLogError("");
    setLogLoading(true);

    const pump = async (initial: boolean) => {
      let hitEof = false;
      try {
        let safety = 0;
        while (!cancelled && safety < 24) {
          safety++;
          const remainingCap =
            logEndOffsetCap != null ? Math.max(0, logEndOffsetCap - nextOffsetRef.current) : 65536;
          if (logEndOffsetCap != null && remainingCap <= 0) {
            setLogEof(true);
            hitEof = true;
            break;
          }
          const fetchLim = Math.min(65536, remainingCap);
          const slice = await fetchPanelJobLog(jobId, nextOffsetRef.current, fetchLim);
          if (cancelled) return;
          setLogPhase((slice.phase || "").toLowerCase());
          if (slice.content) {
            setLogText(prev => (nextOffsetRef.current === Math.max(0, logStartOffset) ? slice.content : prev + slice.content));
          }
          const advanced = slice.nextOffset > nextOffsetRef.current;
          nextOffsetRef.current = slice.nextOffset;
          const reachedCap = logEndOffsetCap != null && nextOffsetRef.current >= logEndOffsetCap;
          hitEof = slice.eof;
          setLogEof(slice.eof || reachedCap);
          if (initial) setLogLoading(false);
          if (slice.eof || reachedCap || !advanced) break;
        }
      } catch (err) {
        if (!cancelled) {
          setLogLoading(false);
          setLogError(err instanceof Error ? err.message : String(err));
        }
        return;
      }
      if (!cancelled) {
        setLogLoading(false);
        const reachedCap = logEndOffsetCap != null && nextOffsetRef.current >= logEndOffsetCap;
        if (!reachedCap && (jobIsActiveRef.current || !hitEof)) {
          timer = window.setTimeout(() => void pump(false), 1600);
        }
      }
    };

    void pump(true);
    return () => {
      cancelled = true;
      if (timer != null) window.clearTimeout(timer);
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

  const projectId = detail?.projectId || fallbackJob?.projectId || "";
  const projectSlug = detail?.projectSlug || projectId;
  const cardCode = detail?.cardCode || fallbackJob?.cardCode || "";
  const cardTitle = detail?.cardTitle || fallbackJob?.cardTitle || "";
  const kind = detail?.kind || fallbackJob?.kind || "CHECK";
  const ownerDisplay =
    detail?.ownerDisplayName ||
    detail?.ownerUsername ||
    fallbackJob?.ownerDisplayName ||
    fallbackJob?.ownerUsername ||
    "—";
  const ownerUsername = detail?.ownerUsername || fallbackJob?.ownerUsername || null;
  const workerNodeName = detail?.workerNodeName || fallbackJob?.workerNodeName || null;
  const slotIndex = detail?.slotIndex ?? fallbackJob?.slotIndex ?? null;
  const attemptCount = detail?.attempt ?? fallbackJob?.attempt ?? 1;
  const rebaseCount = detail?.rebaseAttempt ?? fallbackJob?.rebaseAttempt ?? 0;
  const createdAt = detail?.createdAt ?? fallbackJob?.createdAt ?? 0;
  const startedAt = detail?.startedAt ?? fallbackJob?.startedAt ?? null;
  const finishedAt = detail?.finishedAt ?? fallbackJob?.finishedAt ?? null;
  const waitMs =
    detail?.waitMs ??
    fallbackJob?.waitMs ??
    (createdAt > 0
      ? Math.max(0, ((startedAt ?? (jobIsActive ? liveNowSec : createdAt)) - createdAt) * 1000)
      : null);
  const prepareMs = detail?.prepareMs ?? fallbackJob?.prepareMs ?? null;
  const buildMs = detail?.buildMs ?? fallbackJob?.buildMs ?? null;
  const auditMs = detail?.auditMs ?? fallbackJob?.auditMs ?? null;
  const durationValMs = detail?.durationMs ?? fallbackJob?.durationMs ?? null;
  const failureReason = detail?.failureReason || fallbackJob?.failureReason || null;
  const buildSeedUsed = detail?.buildSeedUsed ?? fallbackJob?.buildSeedUsed ?? false;
  const targetPaths = detail?.targetPaths?.length
    ? detail.targetPaths
    : fallbackJob?.targetPath
      ? [fallbackJob.targetPath]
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
      setAutoFollow(isActiveState(att.state));
    }
    setView("log");
  };

  const handleCancel = async () => {
    const reason = await promptDialog({
      title: "取消进行中作业",
      message: `确定取消进行中的作业 ${projectSlug}:${cardCode} (${kind}) 吗？\n请输入取消原因：`,
      defaultValue: "在运行台手动取消",
      confirmLabel: "确认取消作业",
      danger: true,
    });
    if (reason === null) return;
    setBusyCancel(true);
    setError("");
    try {
      await apiFetch(`/api/jobs/${encodeURIComponent(jobId)}/cancel`, {
        method: "POST",
        body: JSON.stringify({ reason: reason.trim() || "在运行台手动取消" }),
      });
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
      ? JOB_PHASE_LABELS[effectivePhase] || detail?.phase || "处理中"
      : JOB_STATE_LABELS[effectiveState] || effectiveState;

  return (
    <div
      className="dossier-backdrop"
      role="dialog"
      aria-modal="true"
      aria-label={`作业详情 ${jobId.slice(0, 8)}`}
      onMouseDown={e => {
        if (e.target === e.currentTarget) onClose();
      }}
    >
      <aside className={`dossier-panel job-detail-panel ${maximized ? "maximized" : ""}`}>
        {/* Sticky Drawer Header */}
        <header className="dossier-head">
          <div className="dossier-head-top">
            <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 8, minWidth: 0, flex: 1 }}>
              <span className={`vl-dot lg dot-${effectiveState}`} />
              {isCardBacked ? (
                <button
                  type="button"
                  className="vl-link-btn mono"
                  style={{ fontSize: 15, fontWeight: 700, textAlign: "left" }}
                  onClick={() => {
                    onClose();
                    onOpenCardDossier(cardCode, projectId, { tab: "sessions", highlightJobId: jobId });
                  }}
                >
                  {projectSlug}:{cardCode} <ExternalLink size={12} style={{ flexShrink: 0 }} />
                </button>
              ) : (
                <code style={{ fontSize: 15, fontWeight: 700 }}>
                  {projectSlug}:{cardCode || "JOB"}
                </code>
              )}
              <span className="vl-badge">{kind}</span>
              <span className={badgeToneClass(jobStateTone(effectiveState))}>{stateBadgeText}</span>
              <button
                type="button"
                className="vl-badge mono"
                style={{ cursor: "pointer" }}
                title="点击复制完整作业 UUID"
                onClick={async () => {
                  await copyTextToClipboard(jobId);
                  setCopiedId(true);
                  window.setTimeout(() => setCopiedId(false), 1500);
                }}
              >
                {copiedId ? "已复制 UUID" : jobId.slice(0, 8)}
              </button>
            </div>

            <div style={{ display: "flex", alignItems: "center", gap: 6, flexShrink: 0 }}>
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
              <button
                type="button"
                className="icon-button dossier-max-btn"
                onClick={() => setMaximized(v => !v)}
                title={maximized ? "还原侧栏宽度" : "全屏展开"}
                aria-label={maximized ? "还原侧栏宽度" : "全屏展开"}
              >
                {maximized ? <Minimize2 size={15} /> : <Maximize2 size={15} />}
              </button>
              <button
                type="button"
                className="icon-button"
                onClick={onClose}
                title="关闭侧栏 (Esc)"
                aria-label="关闭侧栏"
              >
                <X size={16} />
              </button>
            </div>
          </div>

          <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", justifyContent: "space-between", gap: 8 }}>
            <div style={{ fontSize: 12.5, color: "var(--text-2)", minWidth: 0, overflowWrap: "anywhere" }}>
              {targetPaths[0] || cardTitle || "作业执行详情"}
              {targetPaths.length > 1 ? ` 等 ${targetPaths.length} 个目标` : ""}
            </div>
            <div className="mono" style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 8, fontSize: 11.5, color: "var(--text-3)" }}>
              {detail?.targetMainlineRevisionSeq != null && <span>基准 Rev #{detail.targetMainlineRevisionSeq}</span>}
              {detail?.publishedRevisionSeq != null && <span>产出 Rev #{detail.publishedRevisionSeq}</span>}
              {buildSeedUsed && <span className="vl-badge tone-ok">命中本地构建种子</span>}
            </div>
          </div>
        </header>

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
                  {detail?.exitCode != null && <span>Exit {detail.exitCode}</span>}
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
                    const attActive = isActiveState(att.state);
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
                                const pct = hasDeterminate
                                  ? computeProgressPercent(step.progressCurrent!, step.progressTotal!)
                                  : null;
                                const showIndeterminate = !hasDeterminate && step.status === "running";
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
                                          {hasDeterminate && (
                                            <span className="job-step-count">
                                              {step.progressCurrent!.toLocaleString()} / {step.progressTotal!.toLocaleString()}
                                              {unitLabel ? ` ${unitLabel}` : ""}
                                              {pct != null ? ` · ${formatProgressPercent(pct)}` : ""}
                                            </span>
                                          )}
                                          {stepDur && <span className="job-step-dur">{stepDur}</span>}
                                        </div>
                                      </div>

                                      {step.detail && (
                                        <div className="job-step-detail mono" title={step.detail}>
                                          {step.detail}
                                        </div>
                                      )}

                                      {(hasDeterminate || showIndeterminate) && (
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
                <button
                  type="button"
                  className="vl-btn sm"
                  disabled={!logText}
                  onClick={async () => {
                    await copyTextToClipboard(logText);
                    setCopiedLog(true);
                    window.setTimeout(() => setCopiedLog(false), 1600);
                  }}
                >
                  <Copy size={12} /> {copiedLog ? "已复制" : "复制"}
                </button>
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
      </aside>
    </div>
  );
}
