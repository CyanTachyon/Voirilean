import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { ExternalLink, ListChecks } from "lucide-react";
import { fetchPanelSessionDetail } from "../api";
import { CopyButton } from "../CodeViewer";
import {
  ACTIVE_SESSION_STATES,
  badgeToneClass,
  isActiveJobState,
  JOB_PHASE_LABELS,
  jobStateLabel,
  jobStateTone,
  sessionStatusLabel,
  sessionStatusTone,
} from "../domain";
import { clockTime, durationMs, errorMessage, finishedJobDurationMs, formatDateTime, liveDuration } from "../format";
import { useNowSec } from "../hooks";
import { renderBreakableIdent } from "../lean/LeanShared";
import type { ActiveClaimRow, OpsJobRow, PanelSessionDetailResponse } from "../schema";
import { SlideOverDrawer } from "../SlideOverDrawer";
import { TimingGanttBar } from "../TimingGanttBar";
import { useSseEvents } from "../useSseEvents";

const SESSION_EVENTS = ["jobs_changed", "project_changed"] as const;

export interface SessionJobListProps {
  jobs: OpsJobRow[];
  highlightJobId?: string | null;
  clickableRow?: boolean;
  onOpenJobDetail: (jobId: string) => void;
}

export function SessionJobList({
  jobs,
  highlightJobId = null,
  clickableRow = false,
  onOpenJobDetail,
}: SessionJobListProps) {
  const sortedJobs = useMemo(
    () =>
      [...jobs].sort(
        (a, b) => (b.createdAt - a.createdAt) || b.id.localeCompare(a.id),
      ),
    [jobs],
  );
  const maxJobMs = useMemo(() => {
    if (sortedJobs.length <= 1) return null;
    let max = 0;
    for (const j of sortedJobs) {
      const sum = Math.max(0, j.waitMs || 0) + Math.max(0, j.prepareMs || 0) + Math.max(0, j.buildMs || 0) + Math.max(0, j.auditMs || 0);
      const dur = Math.max(sum, finishedJobDurationMs(j) || 0);
      if (dur > max) max = dur;
    }
    return max > 0 ? max : null;
  }, [sortedJobs]);

  return (
    <>
      {maxJobMs != null && (
        <div className="mono" style={{ fontSize: 11, color: "var(--text-3)", marginBottom: 4 }}>
          耗时条统一按本会话最长作业（{durationMs(maxJobMs)}）等比缩放
        </div>
      )}
      {sortedJobs.map(j => {
        const jState = j.state.toLowerCase();
        const jPhase = (j.phase || "").toLowerCase();
        const isHighlighted = Boolean(highlightJobId && j.id === highlightJobId);
        const className = `session-job-row${clickableRow ? " clickable" : ""}${isHighlighted ? " highlighted" : ""}`;

        return (
          <div
            key={j.id}
            id={`dossier-job-${j.id}`}
            className={className}
          >
            <div className="session-job-row-head">
              <div style={{ display: "flex", flexDirection: "column", gap: 4, minWidth: 0, flex: 1 }}>
                <div className="session-job-row-main">
                  <span className={`vl-dot dot-${jState}`} />
                  <strong className="mono" style={{ fontSize: 12.5 }}>{j.kind}</strong>
                  <span className={badgeToneClass(jobStateTone(jState))}>
                    {jState === "running"
                      ? JOB_PHASE_LABELS[jPhase] || j.phase
                      : jobStateLabel(jState, j.kind)}
                  </span>
                  {j.buildSeedUsed && <span className="vl-badge tone-info">暖种子</span>}
                  {j.publishedRevisionSeq != null && <span className="vl-badge tone-ok">Rev #{j.publishedRevisionSeq}</span>}
                  {isHighlighted && <span className="vl-badge tone-warn">当前定位作业</span>}
                </div>
                <div className="session-job-row-meta mono">
                  {j.exitCode != null && (
                    <span style={{ color: j.exitCode !== 0 ? "var(--danger-text)" : undefined }}>
                      exit {j.exitCode}
                    </span>
                  )}
                  <span>{clockTime(j.createdAt)}</span>
                  {j.workerNodeName && <span>{j.workerNodeName}</span>}
                </div>
              </div>

              <button
                type="button"
                className={`vl-btn sm${clickableRow ? " vl-stretched-trigger" : ""}`}
                style={{ flexShrink: 0 }}
                onClick={() => onOpenJobDetail(j.id)}
              >
                <ListChecks size={12} /> 详细信息
              </button>
            </div>

            <TimingGanttBar
              waitMs={j.waitMs}
              prepareMs={j.prepareMs}
              buildMs={j.buildMs}
              auditMs={j.auditMs}
              totalMs={finishedJobDurationMs(j)}
              scaleMaxMs={maxJobMs}
            />
          </div>
        );
      })}
    </>
  );
}

export interface SessionJobsDrawerProps {
  sessionId: string | null;
  fallbackClaim?: ActiveClaimRow | null;
  authVersion: number;
  maximized?: boolean;
  onToggleMaximized?: () => void;
  onClose: () => void;
  onOpenJobDetail: (jobId: string) => void;
  onOpenCardDossier: (
    cardCode: string,
    projectId: string,
    opts?: { tab?: "overview" | "sessions" | "notes"; highlightSessionId?: string | null },
  ) => void;
}

export function SessionJobsDrawer({
  sessionId,
  fallbackClaim = null,
  authVersion,
  maximized,
  onToggleMaximized,
  onClose,
  onOpenJobDetail,
  onOpenCardDossier,
}: SessionJobsDrawerProps) {
  const [detail, setDetail] = useState<PanelSessionDetailResponse | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState("");

  const sessState = (detail?.state || fallbackClaim?.state || "active").toLowerCase();
  const isActiveSession = Boolean(sessionId && ACTIVE_SESSION_STATES.has(sessState));
  const liveNowSec = useNowSec(isActiveSession);

  const loadSession = useCallback(
    async (signal: AbortSignal) => {
      if (!sessionId) return;
      try {
        const res = await fetchPanelSessionDetail(sessionId, signal);
        if (!signal.aborted) {
          setDetail(res);
          setError("");
        }
      } catch (err) {
        if (!signal.aborted) {
          setError(errorMessage(err));
        }
      } finally {
        if (!signal.aborted) setLoading(false);
      }
    },
    [sessionId],
  );

  const prevSessionIdRef = useRef<string | null>(null);
  const { refresh } = useSseEvents({
    enabled: Boolean(sessionId),
    events: SESSION_EVENTS,
    authVersion,
    onRefresh: async signal => {
      await loadSession(signal);
    },
    onJobProgress: ev => {
      setDetail(prev => {
        if (!prev) return prev;
        const idx = prev.jobs.findIndex(j => j.id === ev.jobId);
        if (idx < 0) return prev;
        const cur = prev.jobs[idx];
        if (cur.phase === ev.phase && cur.attempt === ev.attempt) return prev;
        const nextJobs = prev.jobs.slice();
        nextJobs[idx] = { ...cur, phase: ev.phase, attempt: ev.attempt };
        return { ...prev, jobs: nextJobs };
      });
    },
  });

  useEffect(() => {
    setDetail(null);
    setError("");
    if (sessionId) {
      setLoading(true);
      if (prevSessionIdRef.current != null && prevSessionIdRef.current !== sessionId) {
        void refresh(true);
      }
    } else {
      setLoading(false);
    }
    prevSessionIdRef.current = sessionId;
  }, [sessionId, refresh]);

  const jobs = detail?.jobs || [];
  const activeJobs = useMemo(() => jobs.filter(j => isActiveJobState(j.state)), [jobs]);
  const statusLabel = sessionStatusLabel(sessState, activeJobs[0]?.kind, activeJobs[0]?.state);

  const projectId = detail?.projectId || fallbackClaim?.projectId || "";
  const cardCode = detail?.cardCode || fallbackClaim?.cardCode || "";
  const cardTitle = detail?.cardTitle || fallbackClaim?.cardTitle || "";
  const ownerDisplay =
    detail?.displayName ||
    detail?.username ||
    fallbackClaim?.ownerDisplayName ||
    fallbackClaim?.ownerUsername ||
    "—";

  const createdAtSec = detail?.createdAt && Number.isFinite(Date.parse(detail.createdAt))
    ? Math.floor(Date.parse(detail.createdAt) / 1000)
    : fallbackClaim?.createdAt && Number.isFinite(fallbackClaim.createdAt)
      ? fallbackClaim.createdAt
      : null;

  const createdAtFullLabel = detail?.createdAt
    ? formatDateTime(detail.createdAt)
    : createdAtSec != null
      ? formatDateTime(new Date(createdAtSec * 1000).toISOString())
      : "—";
  const createdAtCompact = createdAtSec != null ? clockTime(createdAtSec, true) : createdAtFullLabel;

  const durationText = isActiveSession
    ? liveDuration(createdAtSec != null ? Math.max(0, liveNowSec - createdAtSec) : null)
    : durationMs(detail?.durationMs);

  return (
    <SlideOverDrawer
      open={Boolean(sessionId)}
      ariaLabel="本次会话作业列表"
      maximized={maximized}
      onToggleMaximized={onToggleMaximized}
      onClose={onClose}
      headerLeft={(
        <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 8, minWidth: 0, maxWidth: "100%" }}>
          {projectId && cardCode ? (
            <button
              type="button"
              className="vl-link-btn mono"
              style={{ fontSize: 14, fontWeight: 700, textAlign: "left", textDecoration: "none", minWidth: 0, maxWidth: "100%", overflowWrap: "break-word", wordBreak: "normal" }}
              title="查看该任务卡完整档案"
              onClick={() => {
                onOpenCardDossier(cardCode, projectId, {
                  tab: "sessions",
                  highlightSessionId: sessionId,
                });
              }}
            >
              <span style={{ minWidth: 0 }}>{projectId}:<wbr />{renderBreakableIdent(cardCode)}</span> <ExternalLink size={12} style={{ flexShrink: 0 }} />
            </button>
          ) : (
            <code style={{ fontSize: 15, fontWeight: 700 }}>本次会话作业</code>
          )}
          <span className={badgeToneClass(sessionStatusTone(sessState, activeJobs[0]?.kind, activeJobs[0]?.state))}>{statusLabel}</span>
          {sessionId && (
            <CopyButton
              text={sessionId}
              label={sessionId.slice(0, 8)}
              copiedLabel="已复制会话 ID"
              className="vl-badge mono"
              showIcon={false}
            />
          )}
        </div>
      )}
      headerActions={
        projectId && cardCode ? (
          <button
            type="button"
            className="vl-btn sm"
            onClick={() => {
              onOpenCardDossier(cardCode, projectId, {
                tab: "overview",
                highlightSessionId: sessionId,
              });
            }}
          >
            <ExternalLink size={12} /> 卡片档案
          </button>
        ) : undefined
      }
      headerExtra={(
        <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", justifyContent: "space-between", gap: 8 }}>
          <div style={{ fontSize: 12.5, color: "var(--text-2)", minWidth: 0, overflowWrap: "anywhere" }}>
            {cardTitle || "会话全部编译与验收作业"}
          </div>
          <div className="mono" style={{ fontSize: 11.5, color: "var(--text-3)" }} title={createdAtFullLabel}>
            创建 {createdAtCompact}
          </div>
        </div>
      )}
    >
      <div className="dossier-body">
        {error && <p className="vl-error" style={{ margin: 0 }}>{error}</p>}

        <div className="dossier-kpis">
          <div className="dossier-kpi">
            <span>会话持有者</span>
            <strong style={{ fontSize: 13.5, overflowWrap: "anywhere" }}>{ownerDisplay}</strong>
          </div>
          <div className="dossier-kpi">
            <span>{isActiveSession ? "已工作时长" : "会话耗时"}</span>
            <strong className="mono">{durationText}</strong>
          </div>
          <div className="dossier-kpi">
            <span>本次作业数</span>
            <strong className="mono">
              {loading && !detail ? <span className="vl-inline-skel" aria-label="加载中" /> : `${jobs.length} 次`}
              {activeJobs.length > 0 ? ` · ${activeJobs.length} 进行中` : ""}
            </strong>
          </div>
          <div className="dossier-kpi">
            <span>领取时间</span>
            <strong className="mono" style={{ fontSize: 12.5 }} title={createdAtFullLabel}>{createdAtCompact}</strong>
          </div>
        </div>

        {detail?.failureReason && (
          <div className="job-failure-banner">
            <strong>会话异常 / 退出说明</strong>
            <div className="mono" style={{ fontSize: 12, marginTop: 4, whiteSpace: "pre-wrap", wordBreak: "break-word" }}>
              {detail.failureReason}
            </div>
          </div>
        )}

        <div className="job-attempts-section">
          <div className="job-attempts-section-head">
            <strong>本次会话全部作业（最新在最上）</strong>
            <span className="mono" style={{ fontSize: 11.5, color: "var(--text-3)" }}>
              点击任意作业查看步骤详情与日志
            </span>
          </div>

          {loading && !detail ? (
            <div className="vl-loading">正在加载本次会话的全部作业…</div>
          ) : jobs.length === 0 ? (
            <div className="mission-empty-inline">
              本次会话尚未提交任何编译或验收作业（提交后将自动实时刷新）。
            </div>
          ) : (
            <div style={{ display: "flex", flexDirection: "column", gap: 10 }}>
              <SessionJobList
                jobs={jobs}
                clickableRow
                onOpenJobDetail={onOpenJobDetail}
              />
            </div>
          )}
        </div>
      </div>
    </SlideOverDrawer>
  );
}
