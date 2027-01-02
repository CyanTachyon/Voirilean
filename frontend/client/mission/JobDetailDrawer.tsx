import { useEffect, useMemo, useRef, useState } from "react";
import {
  ArrowLeft,
  Check,
  Download,
  ExternalLink,
  Filter,
  Loader2,
  Pin,
  PinOff,
  SkipForward,
  Slash,
  Terminal,
  X,
  XCircle,
} from "lucide-react";
import { fetchPanelJobLog } from "../api";
import { triggerBlobDownload } from "../browser";
import { CopyButton } from "../CodeViewer";
import {
  canCancelJob,
  isActiveJobState,
  JOB_PHASE_LABELS,
  jobDisplayStateLabel,
  jobStateLabel,
  LAKE_COMPILE_STEP_KEYS,
  patchJobProgressRow,
} from "../domain";
import {
  appendCappedText,
  clockTime,
  computeProgressPercent,
  durationMs,
  errorMessage,
  finishedJobDurationMs,
  formatProgressPercent,
  liveDuration,
} from "../format";
import { SearchInput } from "../FormControls";
import { promptCancelJob, useKeyedAction, useNowSec } from "../hooks";
import { renderBreakableIdent } from "../lean/LeanShared";
import { SlideOverDrawer } from "../SlideOverDrawer";
import { TimingGanttBar } from "../TimingGanttBar";
import type {
  JobAttemptRecord,
  JobStepRecord,
  OpsJobRow,
  PanelJobDetailResponse,
  UserProfile,
} from "../schema";
import { useSseResource } from "../useSseEvents";
import "./jobDetail.css";

export type JobDrawerView = "overview" | "log";

interface JobDetailDrawerProps {
  jobId: string | null;
  initialView?: JobDrawerView;
  fallbackJob?: OpsJobRow | null;
  user: UserProfile | null;
  authVersion: number;
  maximized?: boolean;
  onToggleMaximized?: () => void;
  onClose: () => void;
  onBackToSession?: () => void;
  onBackToCard?: () => void;
  onOpenCardDossier: (
    cardCode: string,
    projectId: string,
    opts?: { tab?: "overview" | "sessions" | "notes"; highlightJobId?: string; highlightSessionId?: string | null },
  ) => void;
  onJobMutated?: () => void;
}

const JOB_EVENTS = ["jobs_changed"] as const;

function renderBreakablePath(dir: string) {
  const parts = dir.split("/");
  return parts.map((part, i) => (
    <span key={i}>
      {part}
      {i < parts.length - 1 && (
        <>
          /<wbr />
        </>
      )}
    </span>
  ));
}

function formatTimeRangeCompact(startedAt?: number | null, finishedAt?: number | null, createdAt?: number): string {
  if (startedAt != null && finishedAt != null) {
    const startStr = clockTime(startedAt, true);
    const endStr = clockTime(finishedAt, true);
    const [sDate] = startStr.split(" ");
    const [eDate, eTime] = endStr.split(" ");
    if (sDate && eDate && sDate === eDate && eTime) {
      return `${startStr} → ${eTime}`;
    }
    return `${startStr} → ${endStr}`;
  }
  if (startedAt != null) return `${clockTime(startedAt, true)} 起`;
  if (createdAt && createdAt > 0) return `入队 ${clockTime(createdAt, true)}`;
  return "—";
}

function attemptStateLabel(state: string, kind?: string | null): string {
  const s = state.toLowerCase();
  if (s === "requeued") return "已重排";
  return jobStateLabel(s, kind);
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

function formatStepDetail(detail: string): string {
  const m = /pool=([a-zA-Z0-9_-]+),\s*matched=(\d+)\/(\d+)\s*modules/i.exec(detail);
  if (m) {
    const poolLabel = m[1] === "verified" ? "本地验收种子" : m[1] === "diagnostic" ? "本地诊断种子" : m[1];
    return `已匹配 ${poolLabel} ${Number(m[2]).toLocaleString()} / ${Number(m[3]).toLocaleString()} 模块`;
  }
  return detail;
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

function splitPathParts(fullPath: string): { dir: string; file: string } {
  const idx = fullPath.lastIndexOf("/");
  if (idx < 0) return { dir: "", file: fullPath };
  return { dir: fullPath.slice(0, idx + 1), file: fullPath.slice(idx + 1) };
}

function StepStatusIcon({ status }: { status: string }) {
  switch (status) {
    case "passed":
      return <Check size={11} strokeWidth={2.5} />;
    case "running":
      return <Loader2 size={11} className="vl-spin" />;
    case "failed":
      return <X size={11} strokeWidth={2.5} />;
    case "cancelled":
      return <Slash size={10} strokeWidth={2.2} />;
    case "skipped":
      return <SkipForward size={10} strokeWidth={2} />;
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
  maximized,
  onToggleMaximized,
  onClose,
  onBackToSession,
  onBackToCard,
  onOpenCardDossier,
  onJobMutated,
}: JobDetailDrawerProps) {
  const [view, setView] = useState<JobDrawerView>(initialView);
  const { busyKey: busyCancelKey, run: runCancel } = useKeyedAction();
  const busyCancel = busyCancelKey !== null;

  // Selected attempt number (defaults to active attempt, or newest attempt when terminal)
  const [selectedAttemptNo, setSelectedAttemptNo] = useState<number | null>(null);
  const initializedAttemptKeyRef = useRef<string>("");

  // Log viewer state (only streams when view === "log")
  const [logAttemptScope, setLogAttemptScope] = useState<number | null>(null);
  const [logStartOffset, setLogStartOffset] = useState<number>(0);
  const [logEndOffsetCap, setLogEndOffsetCap] = useState<number | null>(null);
  const [logText, setLogText] = useState("");
  const [logEof, setLogEof] = useState(false);
  const [logExpired, setLogExpired] = useState(false);
  const [logTruncated, setLogTruncated] = useState(false);
  const [logPhase, setLogPhase] = useState("");
  const [logLoading, setLogLoading] = useState(false);
  const [logError, setLogError] = useState("");
  const [logSearch, setLogSearch] = useState("");
  const [onlyErrors, setOnlyErrors] = useState(false);
  const [autoFollow, setAutoFollow] = useState(true);

  const logPreRef = useRef<HTMLPreElement | null>(null);
  const nextOffsetRef = useRef(0);
  const viewRef = useRef<JobDrawerView>(view);
  viewRef.current = view;
  const pumpLogRef = useRef<(() => void) | null>(null);

  const detailUrl = jobId ? `/api/jobs/${encodeURIComponent(jobId)}/detail` : "";
  const {
    data: rawDetail,
    dataUrl,
    error,
    setError,
    busy: loading,
    refresh: refreshDetail,
  } = useSseResource<PanelJobDetailResponse>({
    url: detailUrl,
    events: JOB_EVENTS,
    enabled: Boolean(jobId),
    authVersion,
    onLoaded: () => { if (viewRef.current === "log") pumpLogRef.current?.(); },
    onJobProgress: (ev, setDetail) => {
      if (!jobId || ev.jobId !== jobId) return;
      setLogPhase(ev.phase.toLowerCase());
      setDetail(prev => {
        if (!prev || prev.job.id !== ev.jobId) return prev;
        const nextJob = patchJobProgressRow(prev.job, ev) ?? prev.job;
        let found = false;
        const nextAttempts = prev.attempts.map(att => {
          if (att.attempt !== ev.attempt) return att;
          found = true;
          return { ...att, phase: ev.phase, steps: ev.steps.length > 0 ? ev.steps : att.steps };
        });
        return { ...prev, job: nextJob, attempts: found ? nextAttempts : prev.attempts };
      });
      if (ev.hasNewLog && viewRef.current === "log") pumpLogRef.current?.();
    },
  });
  const detail = dataUrl === detailUrl ? rawDetail ?? null : null;

  // Sync view when jobId / initialView changes
  useEffect(() => {
    setSelectedAttemptNo(null);
    initializedAttemptKeyRef.current = "";
    if (!jobId) {
      setError("");
      setLogText("");
      setLogError("");
      setLogEof(false);
      setLogExpired(false);
      setLogTruncated(false);
      setLogPhase("");
      nextOffsetRef.current = 0;
      return;
    }
    setView(initialView);
    setLogAttemptScope(null);
    setLogStartOffset(0);
    setLogEndOffsetCap(null);
    setLogSearch("");
    setOnlyErrors(false);
    setAutoFollow(true);
  }, [jobId, initialView, setError]);

  const effectiveState = (detail?.job.state || fallbackJob?.state || "queued").toLowerCase();
  const effectivePhase = (detail?.job.phase || fallbackJob?.phase || logPhase || "").toLowerCase();
  const jobIsActive = isActiveJobState(effectiveState);

  const liveNowSec = useNowSec(Boolean(jobId && jobIsActive));

  const attempts = detail?.attempts || [];

  // Default selection: active attempt if any, else newest attempt
  useEffect(() => {
    if (!jobId || attempts.length === 0) return;
    const activeAtt = attempts.find(a => isActiveJobState(a.state));
    const defaultTarget = activeAtt ? activeAtt.attempt : attempts[0]!.attempt;
    const key = `${jobId}:${activeAtt ? `active:${activeAtt.attempt}` : `term:${attempts[0]!.attempt}`}`;
    if (initializedAttemptKeyRef.current !== key) {
      initializedAttemptKeyRef.current = key;
      setSelectedAttemptNo(defaultTarget);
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
    const ac = new AbortController();
    const baseStart = Math.max(0, logStartOffset);
    nextOffsetRef.current = baseStart;
    setLogText("");
    setLogEof(false);
    setLogExpired(false);
    setLogTruncated(false);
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
          const slice = await fetchPanelJobLog(jobId, nextOffsetRef.current, fetchLim, ac.signal);
          if (cancelled || ac.signal.aborted) return;
          setLogPhase((slice.phase || "").toLowerCase());
          if (slice.expired) setLogExpired(true);
          if (slice.content) {
            let didTruncate = false;
            setLogText(prev => {
              const next = appendCappedText(prev, slice.content);
              didTruncate = next.truncated;
              return next.text;
            });
            if (didTruncate) setLogTruncated(true);
          }
          const advanced = slice.nextOffset > nextOffsetRef.current;
          nextOffsetRef.current = slice.nextOffset;
          const reachedCap = logEndOffsetCap != null && nextOffsetRef.current >= logEndOffsetCap;
          setLogEof(slice.eof || reachedCap);
          if (initial) setLogLoading(false);
          if (slice.eof || reachedCap || !advanced) break;
        }
      } catch (err) {
        if (!cancelled && !ac.signal.aborted) {
          setLogLoading(false);
          setLogError(errorMessage(err));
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
      ac.abort();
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
      const text = lines[i]!;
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
  const kind = job?.kind || "CHECK";
  const createdAt = job?.createdAt ?? 0;
  const waitMs =
    job?.waitMs ??
    (createdAt > 0
      ? Math.max(0, ((job?.startedAt ?? (jobIsActive ? liveNowSec : createdAt)) - createdAt) * 1000)
      : null);
  const targetPaths = detail?.targetPaths?.length ? detail.targetPaths : job?.targetPath ? [job.targetPath] : [];
  const totalElapsedMs = jobIsActive
    ? createdAt > 0
      ? Math.max(0, liveNowSec - createdAt) * 1000
      : null
    : job
      ? finishedJobDurationMs({ ...job, waitMs })
      : null;

  const activeSteps = jobIsActive ? (attempts.find(a => isActiveJobState(a.state)) || attempts[0])?.steps || [] : [];
  const stepElapsedMs = (step: JobStepRecord) =>
    step.durationMs != null && step.status !== "running"
      ? Math.max(0, step.durationMs)
      : step.status === "running" && step.startedAt != null
        ? Math.max(0, (liveNowSec - step.startedAt) * 1000)
        : 0;
  const sumSteps = (pred: (s: JobStepRecord) => boolean) => {
    let total = 0;
    let matched = false;
    for (const s of activeSteps) {
      if (pred(s) && (s.status === "passed" || s.status === "running" || s.status === "failed")) {
        matched = true;
        total += stepElapsedMs(s);
      }
    }
    return matched ? total : null;
  };
  const livePrepareMs = job?.prepareMs ?? (jobIsActive ? sumSteps(s => !LAKE_COMPILE_STEP_KEYS.has(s.key) && s.key !== "axiom_audit") : null);
  const liveAuditMs = job?.auditMs ?? (jobIsActive ? sumSteps(s => s.key === "axiom_audit") : null);
  const liveBuildMs =
    job?.buildMs ??
    (jobIsActive
      ? (sumSteps(s => LAKE_COMPILE_STEP_KEYS.has(s.key)) ??
        ((effectivePhase === "compiling" || effectivePhase === "full_build") && job?.startedAt != null
          ? Math.max(0, (liveNowSec - job.startedAt) * 1000 - (livePrepareMs || 0))
          : null))
      : null);

  const canCancel = Boolean(projectId) && canCancelJob({ state: effectiveState, projectId, username: job?.ownerUsername }, user);
  const isCardBacked = kind !== "REBUILD" && Boolean(cardCode) && cardCode !== "REBUILD" && Boolean(projectId);

  const openLogForAttempt = (att: JobAttemptRecord | null) => {
    setLogAttemptScope(att ? att.attempt : null);
    setLogStartOffset(att ? Math.max(0, att.logStartOffset || 0) : 0);
    setLogEndOffsetCap(
      att && att.logEndOffset != null && att.logEndOffset > (att.logStartOffset || 0) ? att.logEndOffset : null,
    );
    setAutoFollow(att ? isActiveJobState(att.state) : true);
    setView("log");
  };

  const handleCancel = () =>
    runCancel(
      jobId,
      async () => {
        setError("");
        if (!(await promptCancelJob(jobId, `${projectId}:${cardCode} (${kind})`))) return;
        await refreshDetail(true);
        onJobMutated?.();
      },
      { onError: setError },
    );

  const stateText = jobDisplayStateLabel(effectiveState, job?.kind, effectivePhase);
  const stateTone =
    effectiveState === "passed"
      ? " is-jade"
      : effectiveState === "running" || effectiveState === "dispatching"
        ? " is-celadon"
        : effectiveState === "queued"
          ? " is-ochre"
          : effectiveState === "failed" || effectiveState === "resource_failed"
            ? " is-cinnabar"
            : "";
  const primaryPath = targetPaths[0] || "";
  const splitPath = primaryPath ? splitPathParts(primaryPath) : null;
  const activeAttempt =
    (selectedAttemptNo != null ? attempts.find(a => a.attempt === selectedAttemptNo) : null) ||
    attempts[0] ||
    null;

  const activeAttemptActive = activeAttempt ? isActiveJobState(activeAttempt.state) : false;
  const activeAttemptDuration = activeAttempt
    ? activeAttemptActive && (activeAttempt.startedAt || activeAttempt.createdAt)
      ? liveDuration(Math.max(0, liveNowSec - (activeAttempt.startedAt || activeAttempt.createdAt)))
      : activeAttempt.durationMs != null
        ? durationMs(activeAttempt.durationMs)
        : activeAttempt.startedAt != null && activeAttempt.finishedAt != null
          ? durationMs(Math.max(0, (activeAttempt.finishedAt - activeAttempt.startedAt) * 1000))
          : null
    : null;

  return (
    <SlideOverDrawer
      open
      ariaLabel={`作业详情 ${jobId.slice(0, 8)}`}
      panelClassName="job-detail-panel jd-drawer"
      maximized={maximized}
      onToggleMaximized={onToggleMaximized}
      onClose={onClose}
      onEscape={onBackToCard || onBackToSession || onClose}
      headerLeft={(
        <div className="vlm-row-wrap vlm-gap-sm jd-top-meta">
          <span className={`vlm-row vlm-gap-sm jd-state${stateTone}`}>
            <span className={`vl-dot dot-${effectiveState}`} />
            {stateText}
          </span>
          <span className="jd-meta-sep" aria-hidden="true">·</span>
          <span className="jd-meta-kind vlm-mono">{kind}</span>
          {job?.autoDomino && (
            <>
              <span className="jd-meta-sep" aria-hidden="true">·</span>
              <span className="vl-badge tone-violet">多米诺</span>
            </>
          )}
          <span className="jd-meta-sep" aria-hidden="true">·</span>
          <CopyButton
            text={jobId}
            label={jobId.slice(0, 8)}
            copiedLabel="已复制 UUID"
            className="vlm-btn vlm-btn-sm vlm-btn-ghost vlm-mono jd-copy-id"
            showIcon={false}
          />
        </div>
      )}
      headerActions={(
        <div className="vlm-drawer-actions">
          {onBackToSession ? (
            <button type="button" className="vlm-btn" onClick={onBackToSession}>
              <ArrowLeft size={13} /> 会话作业
            </button>
          ) : onBackToCard ? (
            <button type="button" className="vlm-btn" onClick={onBackToCard}>
              <ArrowLeft size={13} /> 返回卡片
            </button>
          ) : null}
          {canCancel && (
            <button
              type="button"
              className="vlm-btn is-danger"
              disabled={busyCancel}
              onClick={() => void handleCancel()}
            >
              <XCircle size={13} /> {busyCancel ? "取消中…" : "取消"}
            </button>
          )}
        </div>
      )}
      headerExtra={(
        <>
          <div className="vlm-row-wrap vlm-row-between">
            {isCardBacked ? (
              <button
                type="button"
                className="jd-card-link vlm-mono"
                onClick={() => {
                  onClose();
                  onOpenCardDossier(cardCode, projectId, {
                    tab: "sessions",
                    highlightJobId: jobId,
                    highlightSessionId: job?.sessionId ?? null,
                  });
                }}
              >
                <span style={{ minWidth: 0 }}>{projectId}:<wbr />{renderBreakableIdent(cardCode)}</span>
                <ExternalLink size={13} style={{ flexShrink: 0, opacity: 0.65 }} />
              </button>
            ) : (
              <h2 className="jd-card-static vlm-mono">
                {projectId}:{cardCode || "JOB"}
              </h2>
            )}
          </div>

          <div className="vlm-row-wrap vlm-row-between jd-path-row">
            <span className="vlm-mono" style={{ minWidth: 0 }} title={targetPaths[0] || undefined}>
              {splitPath ? (
                <>
                  {renderBreakablePath(splitPath.dir)}
                  <strong className="jd-path-file">{splitPath.file}</strong>
                  {targetPaths.length > 1 ? ` 等 ${targetPaths.length} 个目标` : ""}
                </>
              ) : (
                job?.cardTitle || "作业执行详情"
              )}
            </span>
            {job?.publishedRevisionSeq != null && (
              <span className="vlm-mono vlm-tone-jade vlm-shrink-0" style={{ fontSize: 11.5, fontWeight: 500 }}>产出 Rev #{job.publishedRevisionSeq}</span>
            )}
          </div>

          <nav className="vlm-drawer-tabs jd-tabs" role="tablist" aria-label="作业详情页签">
            <button
              type="button"
              role="tab"
              aria-selected={view === "overview"}
              className={`vlm-drawer-tab${view === "overview" ? " is-active" : ""}`}
              onClick={() => setView("overview")}
            >
              执行步骤
              {attempts.length > 1 && <span className="vlm-drawer-tab-count vlm-mono">{attempts.length}</span>}
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={view === "log"}
              className={`vlm-drawer-tab${view === "log" ? " is-active" : ""}`}
              onClick={() => openLogForAttempt(null)}
            >
              查看日志
            </button>
          </nav>
        </>
      )}
    >
      {/* VIEW 1: Hairline Timing Hero + De-Boxed Vertical Multi-Step Stepper */}
      {view === "overview" && (
        <div className="dossier-body jd-body">
          {error && <p className="vl-error" style={{ margin: "0 0 14px" }}>{error}</p>}

          <div className="vlm-stack vlm-gap-md jd-timing-hero">
            <div className="jd-timing-top">
              <div className="jd-duration-main vlm-mono">
                {jobIsActive
                  ? liveDuration(createdAt > 0 ? Math.max(0, liveNowSec - createdAt) : null)
                  : durationMs(totalElapsedMs)}
                <small>{jobIsActive ? "已运行" : "总耗时"}</small>
              </div>
            </div>

            {(waitMs != null || livePrepareMs != null || liveBuildMs != null || liveAuditMs != null) && (
              <TimingGanttBar
                waitMs={waitMs}
                prepareMs={livePrepareMs}
                buildMs={liveBuildMs}
                auditMs={liveAuditMs}
                totalMs={totalElapsedMs}
                hideTotal
              />
            )}

            <div className="jd-meta-grid">
              <div className="vlm-stack jd-meta-cell">
                <span className="jd-meta-label">执行节点</span>
                <span
                  className="vlm-mono vlm-trunc jd-meta-val"
                  title={job?.workerNodeName || undefined}
                >
                  {job?.workerNodeName || (jobIsActive ? "排队等待分配" : "—")}
                </span>
              </div>
              <div className="vlm-stack jd-meta-cell">
                <span className="jd-meta-label">发起人</span>
                <span
                  className="vlm-trunc jd-meta-val"
                  title={job?.ownerDisplayName || job?.ownerUsername || undefined}
                >
                  {job?.ownerDisplayName || job?.ownerUsername || "—"}
                </span>
              </div>
              <div className="vlm-stack jd-meta-cell">
                <span className="jd-meta-label">尝试与退出</span>
                <span className="vlm-row vlm-gap-sm jd-meta-val">
                  <span className="vlm-mono">第 {job?.attempt ?? 1} 次</span>
                  {job?.exitCode != null && (
                    <span className={`vlm-stamp vlm-mono ${job.exitCode === 0 ? "vlm-tone-jade" : "vlm-tone-cinnabar"}`}>
                      Exit {job.exitCode}
                    </span>
                  )}
                </span>
              </div>
              <div className="vlm-stack jd-meta-cell">
                <span className="jd-meta-label">执行时段</span>
                <span
                  className="vlm-mono vlm-trunc jd-meta-val"
                  title={[
                    createdAt > 0 ? `入队 ${clockTime(createdAt, true)}` : null,
                    job?.startedAt != null ? `开始 ${clockTime(job.startedAt, true)}` : null,
                    job?.finishedAt != null ? `结束 ${clockTime(job.finishedAt, true)}` : null,
                  ].filter(Boolean).join("\n") || undefined}
                >
                  {formatTimeRangeCompact(job?.startedAt, job?.finishedAt, createdAt)}
                </span>
              </div>
            </div>
          </div>

          {job?.failureReason && !jobIsActive && (
            <div className="jd-failure-notice">
              <strong>{effectiveState === "cancelled" ? "取消原因" : "失败原因"}</strong>
              <div className="jd-failure-text vlm-mono">{job.failureReason}</div>
            </div>
          )}

          <div className="vlm-stack vlm-gap-lg jd-attempts">
            <div className="vlm-row-wrap vlm-row-between">
              <div className="vlm-row-wrap">
                {attempts.length > 1 ? (
                  <div className="vlm-row-wrap vlm-gap-sm" role="group" aria-label="切换执行尝试">
                    {attempts.map(att => {
                      const isSel = activeAttempt?.attempt === att.attempt;
                      return (
                        <button
                          key={att.attempt}
                          type="button"
                          className={`vlm-btn vlm-btn-sm vlm-mono jd-att-tab${isSel ? " is-active" : ""}`}
                          onClick={() => setSelectedAttemptNo(att.attempt)}
                        >
                          <span className={`vl-dot dot-${att.state.toLowerCase()}`} />
                          第 {att.attempt} 次 · {attemptStateLabel(att.state, job?.kind)}
                        </button>
                      );
                    })}
                  </div>
                ) : (
                  <span className="jd-section-label">
                    执行步骤{activeAttempt ? ` · 第 ${activeAttempt.attempt} 次` : ""}
                  </span>
                )}
              </div>

              {activeAttempt && (
                <div className="vlm-row-wrap vlm-mono jd-att-meta">
                  {activeAttempt.startedAt != null ? (
                    <span>开始 {clockTime(activeAttempt.startedAt, true)}</span>
                  ) : activeAttempt.createdAt > 0 ? (
                    <span>入队 {clockTime(activeAttempt.createdAt, true)}</span>
                  ) : null}
                  {activeAttemptDuration && <span>耗时 {activeAttemptDuration}</span>}
                  {attempts.length > 1 && (
                    <button
                      type="button"
                      className="vlm-drawer-tool-btn"
                      title={`查看第 ${activeAttempt.attempt} 次尝试日志`}
                      onClick={() => openLogForAttempt(activeAttempt)}
                    >
                      <Terminal size={12} /> 本次日志
                    </button>
                  )}
                </div>
              )}
            </div>

            {loading && attempts.length === 0 ? (
              <div className="vl-loading">正在加载各次尝试与步骤进度…</div>
            ) : !activeAttempt ? (
              <div className="mission-empty-inline">暂无详细尝试步骤记录，可切至「查看日志」查看原始输出。</div>
            ) : (
              <>
                <div className="job-stepper">
                  {activeAttempt.steps.map((step, idx) => {
                    const isLast = idx === activeAttempt.steps.length - 1;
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
                    const showProgressBar =
                      step.status === "running" && (hasDeterminate || isLakeCompileZero || showIndeterminate);
                    const unitLabel = formatProgressUnit(step.progressUnit);

                    return (
                      <div
                        key={`${activeAttempt.attempt}-${step.key}`}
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
                                  {pct != null && step.status === "running" ? ` · ${formatProgressPercent(pct)}` : ""}
                                </span>
                              ) : isLakeCompileZero ? (
                                <span className="job-step-count">0%</span>
                              ) : null}
                              {(hasDeterminate || isLakeCompileZero) && stepDur && (
                                <span style={{ opacity: 0.45 }}>·</span>
                              )}
                              {stepDur && <span className="job-step-dur">{stepDur}</span>}
                            </div>
                          </div>

                          {step.detail && (
                            <div className="job-step-detail mono" title={step.detail}>
                              {formatStepDetail(step.detail)}
                            </div>
                          )}

                          {showProgressBar && (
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

                {activeAttempt.failureReason &&
                  (!job?.failureReason ||
                    (attempts.length > 1 && activeAttempt.failureReason.trim() !== job.failureReason.trim())) && (
                  <div className="jd-failure-notice">
                    <strong>第 {activeAttempt.attempt} 次尝试失败</strong>
                    <div className="jd-failure-text vlm-mono">{activeAttempt.failureReason}</div>
                  </div>
                )}
              </>
            )}
          </div>
        </div>
      )}

      {/* VIEW 2: Full Streaming Log Terminal inside Drawer */}
      {view === "log" && (
        <div className="job-drawer-terminal">
          {attempts.length > 1 && (
            <div className="vlm-row-wrap vlm-gap-sm jd-log-scope">
              <span className="vlm-eyebrow vlm-mono" style={{ marginRight: 2 }}>日志范围</span>
              <button
                type="button"
                className={`vlm-drawer-tool-btn${logAttemptScope === null ? " is-active" : ""}`}
                onClick={() => openLogForAttempt(null)}
              >
                全部日志
              </button>
              {attempts.map(att => (
                <button
                  key={att.attempt}
                  type="button"
                  className={`vlm-drawer-tool-btn${logAttemptScope === att.attempt ? " is-active" : ""}`}
                  onClick={() => openLogForAttempt(att)}
                >
                  第 {att.attempt} 次{att.workerNodeName ? ` (${att.workerNodeName})` : ""}
                </button>
              ))}
            </div>
          )}

          <div className="vlm-row-wrap vlm-row-between jd-log-toolbar">
            <div className="mission-terminal-toolbar-left">
              <SearchInput
                className="mission-log-search"
                iconSize={13}
                clearable
                value={logSearch}
                onChange={setLogSearch}
                placeholder="过滤日志关键词…"
                ariaLabel="过滤日志关键词"
              />
              <button
                type="button"
                className={`vlm-drawer-tool-btn${onlyErrors ? " is-active" : ""}`}
                onClick={() => setOnlyErrors(v => !v)}
              >
                <Filter size={12} /> 仅告警/错误
              </button>
            </div>

            <div className="mission-terminal-toolbar-right">
              <span className="mono mission-log-status">
                {logTruncated ? "仅保留最新 1.5M 字符 · " : ""}
                {logEof ? "EOF" : "流式追尾中"}
                {effectivePhase ? ` · ${JOB_PHASE_LABELS[effectivePhase] || effectivePhase}` : ""}
              </span>
              <button
                type="button"
                className={`vlm-drawer-tool-btn${autoFollow && (jobIsActive || !logEof) ? " is-active" : ""}`}
                disabled={!jobIsActive && logEof}
                onClick={() => setAutoFollow(v => !v)}
                title={!jobIsActive && logEof ? "日志已结束，无需实时追尾" : "自动滚动到底部"}
              >
                {autoFollow && (jobIsActive || !logEof) ? <Pin size={12} /> : <PinOff size={12} />} 追尾
              </button>
              <CopyButton text={logText} className="vlm-drawer-tool-btn" iconSize={12} disabled={!logText} />
              <button
                type="button"
                className="vlm-drawer-tool-btn"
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
                {logText
                  ? "没有匹配当前过滤条件的日志行。"
                  : logExpired
                    ? "该作业日志已过期清理。"
                    : logEof
                      ? "该作业未产生输出日志。"
                      : "作业尚无输出日志，正在等待执行节点回传…"}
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
