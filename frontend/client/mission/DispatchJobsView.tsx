import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { Clock, FileText, XCircle } from "lucide-react";
import { fetchOperationsHistory } from "../api";
import {
  isActiveJobState,
  JOB_PHASE_PROGRESS,
  jobDisplayStateLabel,
  jobKindShortLabel,
  jobStateLabel,
  jobStateTone,
  LAKE_COMPILE_STEP_LABELS,
} from "../domain";
import {
  clockTime,
  computeProgressPercent,
  durationMs,
  errorMessage,
  finishedJobDurationMs,
  formatProgressPercent,
  matchesQuery,
} from "../format";
import { SearchInput, VlSelect } from "../FormControls";
import type { OpsJobRow, ProjectSummary } from "../schema";
import { useSseEvents } from "../useSseEvents";
import { formatCompactElapsed, resolveExecutionBandTone } from "./DispatchCardIcons";
import "./dispatchJobs.css";

const ACCEPTANCE_KINDS = new Set(["ACCEPTANCE", "TERMINAL_TYPECHECK"]);
const SPLIT_KINDS = new Set(["SPLIT_TYPECHECK", "REFUTATION_CHECK"]);
const HISTORY_EVENTS = ["jobs_changed"] as const;
const COLUMN_HISTORY_PAGE_SIZE = 20;

type QuickFilter = "all" | "running" | "queued" | "history" | "domino";
type HistoryResultFilter = "all" | "succeeded" | "failed" | "cancelled";

export interface DispatchJobsViewProps {
  activeJobs: OpsJobRow[];
  loading: boolean;
  projects: ProjectSummary[];
  projectFilter: string;
  onProjectFilterChange: (value: string) => void;
  searchQuery: string;
  onSearchQueryChange: (value: string) => void;
  debouncedQuery: string;
  authVersion: number;
  liveNowSec: number;
  activeJobId: string | null;
  busyOpsKey: string | null;
  canCancelJob: (job: OpsJobRow) => boolean;
  onCancelJob: (job: OpsJobRow) => void;
  onOpenJobDetail: (jobId: string, fallbackJob?: OpsJobRow | null) => void;
  onOpenCardDossier: (cardCode: string, projectId?: string) => void;
}

function isQueuedState(state: string): boolean {
  const s = state.toLowerCase();
  return s === "queued" || s === "dispatching";
}

function jobTypeStampTone(kind: string): "ochre" | "plum" | "sage" | "celadon" {
  const k = kind.toUpperCase();
  if (ACCEPTANCE_KINDS.has(k)) return "ochre";
  if (SPLIT_KINDS.has(k)) return "plum";
  if (k === "REBUILD") return "sage";
  return "celadon";
}

function resultToneClass(state: string): "tone-jade" | "tone-cinnabar" | "tone-celadon" | "tone-ochre" | "tone-muted" {
  const raw = jobStateTone(state);
  if (raw === "ok") return "tone-jade";
  if (raw === "danger") return "tone-cinnabar";
  if (raw === "info") return "tone-celadon";
  if (raw === "warn") return "tone-ochre";
  return "tone-muted";
}

function computeJobStage(j: OpsJobRow): { label: string; pct: number | null; countText?: string } {
  if (isQueuedState(j.state)) {
    return { label: "排队中", pct: null };
  }
  const hasCounts =
    j.activeStepProgressTotal != null &&
    j.activeStepProgressTotal > 0 &&
    j.activeStepProgressCurrent != null;
  if (j.activeStepLabel) {
    if (hasCounts) {
      const pct = computeProgressPercent(j.activeStepProgressCurrent!, j.activeStepProgressTotal!);
      return {
        label: j.activeStepLabel,
        pct,
        countText: `${j.activeStepProgressCurrent!.toLocaleString()} / ${j.activeStepProgressTotal!.toLocaleString()}`,
      };
    }
    if (LAKE_COMPILE_STEP_LABELS.has(j.activeStepLabel)) {
      return { label: j.activeStepLabel, pct: 0 };
    }
    return { label: j.activeStepLabel, pct: null };
  }
  const ph = (j.phase || "").toLowerCase();
  const fallback = JOB_PHASE_PROGRESS[ph];
  if (fallback) {
    return { label: fallback[1], pct: fallback[0] };
  }
  const display = jobDisplayStateLabel(j.state, j.kind, j.phase);
  return { label: display || jobStateLabel(j.state, j.kind), pct: null };
}

function sortColumnJobs(rows: OpsJobRow[]): OpsJobRow[] {
  return [...rows].sort((a, b) => {
    const qa = isQueuedState(a.state) ? 1 : 0;
    const qb = isQueuedState(b.state) ? 1 : 0;
    if (qa !== qb) return qa - qb;
    return a.createdAt - b.createdAt || a.id.localeCompare(b.id);
  });
}

function useColumnJobHistory({
  enabled,
  lane,
  projectId,
  stateFilter,
  domino,
  q,
  authVersion,
}: {
  enabled: boolean;
  lane: "formal" | "other";
  projectId: string;
  stateFilter: HistoryResultFilter;
  domino: "all" | "true";
  q: string;
  authVersion: number;
}) {
  const scopeKey = `${lane}:${projectId}:${stateFilter}:${domino}:${q}:${authVersion}`;
  const [items, setItems] = useState<OpsJobRow[]>([]);
  const [totalSize, setTotalSize] = useState<number | null>(null);
  const [hasMore, setHasMore] = useState(false);
  const [initialLoading, setInitialLoading] = useState(false);
  const [loadingMore, setLoadingMore] = useState(false);
  const [error, setError] = useState("");

  const scopeKeyRef = useRef(scopeKey);
  scopeKeyRef.current = scopeKey;
  const loadedScopeRef = useRef<string | null>(null);
  const nextBeginRef = useRef(0);
  const loadingMoreRef = useRef(false);
  const loadMoreAbortRef = useRef<AbortController | null>(null);

  const refreshFirstPage = useCallback(
    async (signal: AbortSignal) => {
      const scopeAtStart = scopeKeyRef.current;
      if (loadedScopeRef.current !== scopeAtStart) setInitialLoading(true);
      try {
        const slice = await fetchOperationsHistory(
          {
            begin: 0,
            count: COLUMN_HISTORY_PAGE_SIZE,
            projectId: projectId || undefined,
            lane,
            state: stateFilter,
            domino,
            q: q || undefined,
          },
          signal,
        );
        if (signal.aborted || scopeKeyRef.current !== scopeAtStart) return;
        const rows = slice.list;
        setItems(prev => {
          if (nextBeginRef.current <= COLUMN_HISTORY_PAGE_SIZE || prev.length === 0) return rows;
          const firstIds = new Set(rows.map(r => r.id));
          return [...rows, ...prev.filter(r => !firstIds.has(r.id))];
        });
        if (nextBeginRef.current < rows.length) nextBeginRef.current = rows.length;
        setTotalSize(slice.totalSize);
        setHasMore(rows.length > 0 && nextBeginRef.current < slice.totalSize);
        setError("");
        loadedScopeRef.current = scopeAtStart;
      } catch (err) {
        if (!signal.aborted && scopeKeyRef.current === scopeAtStart) {
          setError(errorMessage(err) || "加载历史作业失败");
        }
      } finally {
        if (scopeKeyRef.current === scopeAtStart) setInitialLoading(false);
      }
    },
    [lane, projectId, stateFilter, domino, q],
  );

  const sse = useSseEvents({
    enabled,
    events: HISTORY_EVENTS,
    authVersion,
    onRefresh: refreshFirstPage,
  });

  const prevScopeRef = useRef(scopeKey);
  useEffect(() => {
    if (prevScopeRef.current === scopeKey) return;
    prevScopeRef.current = scopeKey;
    loadMoreAbortRef.current?.abort();
    loadMoreAbortRef.current = null;
    loadingMoreRef.current = false;
    nextBeginRef.current = 0;
    setItems([]);
    setTotalSize(null);
    setHasMore(false);
    setLoadingMore(false);
    setError("");
    if (enabled) void sse.refresh(true);
  }, [scopeKey, enabled, sse.refresh]);

  useEffect(() => () => { loadMoreAbortRef.current?.abort(); }, []);

  const loadMore = useCallback(async () => {
    if (!enabled || loadingMoreRef.current || !hasMore) return;
    const scopeAtStart = scopeKeyRef.current;
    const reqBegin = nextBeginRef.current;
    loadMoreAbortRef.current?.abort();
    const ac = new AbortController();
    loadMoreAbortRef.current = ac;
    loadingMoreRef.current = true;
    setLoadingMore(true);
    setError("");
    try {
      const slice = await fetchOperationsHistory(
        {
          begin: reqBegin,
          count: COLUMN_HISTORY_PAGE_SIZE,
          projectId: projectId || undefined,
          lane,
          state: stateFilter,
          domino,
          q: q || undefined,
        },
        ac.signal,
      );
      if (ac.signal.aborted || scopeKeyRef.current !== scopeAtStart) return;
      const rows = slice.list;
      setItems(prev => {
        if (rows.length === 0) return prev;
        const seen = new Set(prev.map(r => r.id));
        const merged = [...prev];
        for (const r of rows) {
          if (!seen.has(r.id)) {
            seen.add(r.id);
            merged.push(r);
          }
        }
        return merged;
      });
      const nextBegin = slice.begin + rows.length;
      nextBeginRef.current = nextBegin;
      setTotalSize(slice.totalSize);
      setHasMore(rows.length > 0 && nextBegin < slice.totalSize);
    } catch (err) {
      if (!ac.signal.aborted && scopeKeyRef.current === scopeAtStart) {
        setError(errorMessage(err) || "加载更多历史作业失败");
      }
    } finally {
      if (scopeKeyRef.current === scopeAtStart) {
        loadingMoreRef.current = false;
        setLoadingMore(false);
      }
    }
  }, [enabled, hasMore, projectId, lane, stateFilter, domino, q]);

  return {
    items,
    totalSize,
    hasMore,
    initialLoading,
    loadingMore,
    error,
    loadMore,
    retry: () => {
      if (items.length === 0) void sse.refresh(true);
      else void loadMore();
    },
  };
}

function JobsColumnSkeleton() {
  return (
    <div className="dj-col-list" aria-hidden="true">
      {[1, 2, 3].map(i => (
        <div key={i} className="dj-card">
          <div className="dj-r1">
            <span className="vl-inline-skel" style={{ width: "48%", height: 14 }} />
            <span className="vl-inline-skel" style={{ width: 46, height: 12 }} />
          </div>
          <span className="vl-inline-skel" style={{ width: "74%", height: 15 }} />
          <div className="dj-r3">
            <span className="vl-inline-skel" style={{ width: 102, height: 20, borderRadius: 4 }} />
            <span className="vl-inline-skel" style={{ width: 32, height: 12 }} />
          </div>
          <span className="vl-inline-skel" style={{ width: "100%", height: 2.5 }} />
        </div>
      ))}
    </div>
  );
}

export function DispatchJobsView({
  activeJobs,
  loading,
  projects,
  projectFilter,
  onProjectFilterChange,
  searchQuery,
  onSearchQueryChange,
  debouncedQuery,
  authVersion,
  liveNowSec,
  activeJobId,
  busyOpsKey,
  canCancelJob,
  onCancelJob,
  onOpenJobDetail,
  onOpenCardDossier,
}: DispatchJobsViewProps) {
  const [quickFilter, setQuickFilter] = useState<QuickFilter>("all");
  const [resultFilter, setResultFilter] = useState<HistoryResultFilter>("all");

  const showActive = quickFilter !== "history";
  const showHistory = quickFilter === "all" || quickFilter === "history" || quickFilter === "domino";
  const historyStateParam: HistoryResultFilter = quickFilter === "history" ? resultFilter : "all";
  const historyDominoParam: "all" | "true" = quickFilter === "domino" ? "true" : "all";

  const formalHistory = useColumnJobHistory({
    enabled: showHistory,
    lane: "formal",
    projectId: projectFilter,
    stateFilter: historyStateParam,
    domino: historyDominoParam,
    q: debouncedQuery,
    authVersion,
  });

  const otherHistory = useColumnJobHistory({
    enabled: showHistory,
    lane: "other",
    projectId: projectFilter,
    stateFilter: historyStateParam,
    domino: historyDominoParam,
    q: debouncedQuery,
    authVersion,
  });

  const projectOptions = useMemo(
    () => [
      { value: "", label: "全部项目" },
      ...projects.map(p => ({ value: p.id, label: p.id })),
    ],
    [projects],
  );

  const normalizedQuery = searchQuery.trim().toLowerCase();

  const { acceptanceJobs, otherJobs } = useMemo(() => {
    if (!showActive) return { acceptanceJobs: [] as OpsJobRow[], otherJobs: [] as OpsJobRow[] };
    const filtered = activeJobs.filter(j => {
      if (projectFilter && j.projectId !== projectFilter) return false;
      const queued = isQueuedState(j.state);
      if (quickFilter === "running" && queued) return false;
      if (quickFilter === "queued" && !queued) return false;
      if (quickFilter === "domino" && !j.autoDomino) return false;
      return matchesQuery(
        normalizedQuery,
        j.cardCode,
        j.cardTitle,
        j.projectId,
        j.kind,
        jobKindShortLabel(j.kind),
        j.workerNodeName,
        j.ownerUsername,
        j.ownerDisplayName,
        j.activeStepLabel,
      );
    });

    const acc: OpsJobRow[] = [];
    const oth: OpsJobRow[] = [];
    for (const j of filtered) {
      if (ACCEPTANCE_KINDS.has(j.kind.toUpperCase())) acc.push(j);
      else oth.push(j);
    }
    return {
      acceptanceJobs: sortColumnJobs(acc),
      otherJobs: sortColumnJobs(oth),
    };
  }, [activeJobs, projectFilter, quickFilter, normalizedQuery, showActive]);

  const renderActiveJobCard = (j: OpsJobRow) => {
    const queued = isQueuedState(j.state);
    const active = isActiveJobState(j.state);
    const stage = computeJobStage(j);
    const tone = resolveExecutionBandTone(j);
    const typeTone = jobTypeStampTone(j.kind);
    const totalSec = Math.max(0, liveNowSec - j.createdAt);
    const stageStart = queued ? j.createdAt : (j.activeStepStartedAt ?? j.startedAt ?? j.createdAt);
    const stageSec = Math.max(0, liveNowSec - stageStart);
    const hasExactStageStart = queued || j.activeStepStartedAt != null;
    const isIndeterminate = active && !queued && stage.pct == null;
    const canOpenCard = Boolean(j.cardCode && j.kind.toUpperCase() !== "REBUILD");
    const allowCancel = canCancelJob(j);
    const selected = activeJobId === j.id;
    const stageTitle = [
      `阶段：${stage.label}`,
      stage.countText ? `进度：${stage.countText}` : null,
      j.workerNodeName ? `节点：${j.workerNodeName}` : null,
      hasExactStageStart
        ? `当前阶段已耗时 ${formatCompactElapsed(stageSec)}`
        : `未收到步骤开始时间戳，暂以${j.startedAt != null ? "作业启动" : "入队"}时间起算`,
    ]
      .filter(Boolean)
      .join(" · ");

    return (
      <article
        key={j.id}
        className={`dj-card tone-${tone}${queued ? " is-queued" : ""}${selected ? " is-selected" : ""}`}
      >
        <div className="dj-r1">
          <div className="dj-r1-l">
            <span className="dj-proj mono" title={j.projectId}>
              {j.projectId}
            </span>
            <span className={`dj-stamp tone-${typeTone}`} title={j.kind}>
              {jobKindShortLabel(j.kind)}
            </span>
            {j.autoDomino && <span className="dj-stamp tone-ochre">多米诺</span>}
            {j.attempt > 1 && (
              <span className="dj-stamp tone-ochre mono" title={`第 ${j.attempt} 次尝试`}>
                ×{j.attempt}
              </span>
            )}
          </div>

          <div className="dj-r1-r">
            {(canOpenCard || allowCancel) && (
              <span className="dj-hover-ops" onClick={e => e.stopPropagation()}>
                {canOpenCard && (
                  <button
                    type="button"
                    className="dj-op-btn"
                    aria-label="打开卡片档案"
                    title="打开卡片档案"
                    onClick={() => onOpenCardDossier(j.cardCode, j.projectId)}
                  >
                    <FileText size={12} />
                  </button>
                )}
                {allowCancel && (
                  <button
                    type="button"
                    className="dj-op-btn is-danger"
                    aria-label="取消作业"
                    title="取消作业"
                    disabled={busyOpsKey === `job:${j.id}`}
                    onClick={() => onCancelJob(j)}
                  >
                    <XCircle size={12} />
                  </button>
                )}
              </span>
            )}
            <span className="dj-total mono" title={`作业总耗时 ${formatCompactElapsed(totalSec)}`}>
              <Clock size={11} />
              <span>{formatCompactElapsed(totalSec)}</span>
            </span>
          </div>
        </div>

        <button
          type="button"
          className="vl-card-title-btn vl-stretched-trigger dj-code mono"
          onClick={() => onOpenJobDetail(j.id, j)}
        >
          <span title={`${j.projectId}:${j.cardCode || j.kind}`}>{j.cardCode || j.kind}</span>
        </button>

        <div className="dj-r3">
          <span className="dj-stage-pill" title={stageTitle}>
            <span className="dj-stage-label">{stage.label}</span>
            <i className="dj-stage-sep" aria-hidden="true" />
            <span className="dj-stage-time mono">{formatCompactElapsed(stageSec)}</span>
          </span>
          {stage.pct != null && (
            <span className="dj-pct mono" title={stage.countText || undefined}>
              {formatProgressPercent(stage.pct)}
            </span>
          )}
        </div>

        <div className={`dj-bar${isIndeterminate ? " is-indeterminate" : ""}`}>
          <i
            style={
              queued
                ? { width: "0%" }
                : stage.pct != null
                  ? { width: `${Math.max(0, Math.min(100, stage.pct))}%` }
                  : undefined
            }
          />
        </div>
      </article>
    );
  };

  const renderFinishedJobCard = (j: OpsJobRow) => {
    const st = j.state.toLowerCase();
    const ph = (j.phase || "").toLowerCase();
    const typeTone = jobTypeStampTone(j.kind);
    const resTone = resultToneClass(st);
    const stateText = jobDisplayStateLabel(st, j.kind, ph);
    const totalDurMs = finishedJobDurationMs(j);
    const w = Math.max(0, j.waitMs || 0);
    const p = Math.max(0, j.prepareMs || 0);
    const b = Math.max(0, j.buildMs || 0);
    const a = Math.max(0, j.auditMs || 0);
    const sum = w + p + b + a;
    const overheadMs = totalDurMs != null && totalDurMs > sum + 200 ? totalDurMs - sum : 0;
    const denom = Math.max(1, sum, totalDurMs || 0);
    const pct = (v: number) => `${((v / denom) * 100).toFixed(2)}%`;
    const metaParts: string[] = [];
    if (w > 0) metaParts.push(`等待 ${durationMs(w)}`);
    if (p > 0) metaParts.push(`准备 ${durationMs(p)}`);
    if (b > 0) metaParts.push(`构建 ${durationMs(b)}`);
    if (a > 0) metaParts.push(`审计 ${durationMs(a)}`);
    const metaTitle = [
      metaParts.length > 0 ? metaParts.join(" · ") : null,
      j.workerNodeName ? `节点：${j.workerNodeName}` : null,
    ]
      .filter(Boolean)
      .join(" · ");
    const canOpenCard = Boolean(j.cardCode && j.kind.toUpperCase() !== "REBUILD");
    const selected = activeJobId === j.id;
    const isFail = st === "failed" || st === "resource_failed";
    const hasTiming = sum > 0 || overheadMs > 0;

    return (
      <article
        key={j.id}
        className={`dj-card is-finished${selected ? " is-selected" : ""}`}
      >
        <div className="dj-r1">
          <div className="dj-r1-l">
            <span className="dj-proj mono" title={j.projectId}>
              {j.projectId}
            </span>
            <span className={`dj-stamp tone-${typeTone}`} title={j.kind}>
              {jobKindShortLabel(j.kind)}
            </span>
            {j.autoDomino && <span className="dj-stamp tone-ochre">多米诺</span>}
            {j.attempt > 1 && (
              <span className="dj-stamp tone-ochre mono" title={`第 ${j.attempt} 次尝试`}>
                ×{j.attempt}
              </span>
            )}
          </div>

          <div className="dj-r1-r">
            {canOpenCard && (
              <span className="dj-hover-ops" onClick={e => e.stopPropagation()}>
                <button
                  type="button"
                  className="dj-op-btn"
                  aria-label="打开卡片档案"
                  title="打开卡片档案"
                  onClick={() => onOpenCardDossier(j.cardCode, j.projectId)}
                >
                  <FileText size={12} />
                </button>
              </span>
            )}
            <span className="dj-total mono" title={metaTitle || undefined}>
              <Clock size={11} />
              <span>{durationMs(totalDurMs)}</span>
              {j.finishedAt != null && <span className="dj-clock">· {clockTime(j.finishedAt, false)}</span>}
            </span>
          </div>
        </div>

        <button
          type="button"
          className="vl-card-title-btn vl-stretched-trigger dj-code mono"
          onClick={() => onOpenJobDetail(j.id, j)}
        >
          <span title={`${j.projectId}:${j.cardCode || j.kind}`}>{j.cardCode || j.kind}</span>
        </button>

        <div className="dj-r3">
          <span className={`dj-result-pill ${resTone}`}>
            <i className="dj-res-dot" aria-hidden="true" />
            <span>{stateText}</span>
          </span>
          {j.failureReason ? (
            <span className="dj-err-inline mono" title={j.failureReason}>
              {j.failureReason}
            </span>
          ) : metaParts.length > 0 ? (
            <span className="dj-fin-meta mono" title={metaTitle || undefined}>
              {metaParts.join(" · ")}
            </span>
          ) : null}
        </div>

        <div className="dj-bar is-segmented" aria-label="四阶段耗时构成">
          {hasTiming ? (
            <>
              {w > 0 && <i className="g-w" style={{ width: pct(w) }} title={`等待 ${durationMs(w)}`} />}
              {p > 0 && <i className="g-p" style={{ width: pct(p) }} title={`准备 ${durationMs(p)}`} />}
              {b > 0 && <i className="g-b" style={{ width: pct(b) }} title={`构建 ${durationMs(b)}`} />}
              {a > 0 && <i className="g-a" style={{ width: pct(a) }} title={`审计 ${durationMs(a)}`} />}
              {overheadMs > 0 && <i className="g-o" style={{ width: pct(overheadMs) }} title={`间隙 ${durationMs(overheadMs)}`} />}
            </>
          ) : isFail ? (
            <i className="g-fail" style={{ width: "100%" }} />
          ) : null}
        </div>
      </article>
    );
  };

  const renderColumn = (
    title: string,
    badgeTone: "ochre" | "celadon",
    activeRows: OpsJobRow[],
    history: ReturnType<typeof useColumnJobHistory>,
    emptyText: string,
  ) => {
    const showDivider =
      showActive &&
      showHistory &&
      activeRows.length > 0 &&
      (history.items.length > 0 || history.initialLoading || Boolean(history.error));
    const headCount = quickFilter === "history" ? (history.totalSize ?? history.items.length) : activeRows.length;
    const isCompletelyEmpty =
      (!showActive || activeRows.length === 0) &&
      (!showHistory || (!history.initialLoading && !history.error && history.items.length === 0));

    return (
      <section className="dj-col" aria-label={`${title}作业`}>
        <div className="dj-col-head">
          <span className="dj-col-title">{title}</span>
          <span className={`dj-count tone-${badgeTone} mono`}>{headCount.toLocaleString()}</span>
          {showHistory && quickFilter !== "history" && history.totalSize != null && (
            <span className="dj-col-hist-cnt mono">历史 {history.totalSize.toLocaleString()}</span>
          )}
        </div>

        {(showActive && loading) || (quickFilter === "history" && history.initialLoading && history.items.length === 0) ? (
          <JobsColumnSkeleton />
        ) : isCompletelyEmpty ? (
          <div className="dj-empty">{emptyText}</div>
        ) : (
          <div className="dj-col-list">
            {showActive && activeRows.map(renderActiveJobCard)}

            {showDivider && <div className="dj-divider">已结束</div>}

            {showHistory && (
              <>
                {history.initialLoading && history.items.length === 0 && <JobsColumnSkeleton />}
                {history.items.map(renderFinishedJobCard)}
                {(history.hasMore || history.loadingMore || history.error) && (
                  <div className="dj-col-more mono">
                    {history.error ? (
                      <>
                        <span className="dj-err-inline">{history.error}</span>
                        <button type="button" className="dj-more-btn" onClick={history.retry}>
                          重试
                        </button>
                      </>
                    ) : (
                      <>
                        <span>
                          已显 {history.items.length.toLocaleString()}
                          {history.totalSize != null ? ` / ${history.totalSize.toLocaleString()}` : ""}
                        </span>
                        <button
                          type="button"
                          className="dj-more-btn"
                          disabled={history.loadingMore}
                          onClick={() => void history.loadMore()}
                        >
                          {history.loadingMore ? "加载中…" : `加载更多${title}历史`}
                        </button>
                      </>
                    )}
                  </div>
                )}
              </>
            )}
          </div>
        )}
      </section>
    );
  };

  return (
    <div className="dj-view">
      <div className="dj-filters">
        <div className="dj-filter-left">
          {projects.length > 0 && (
            <div className="dj-filter-proj">
              <VlSelect
                size="sm"
                ariaLabel="按项目筛选作业"
                value={projectFilter}
                options={projectOptions}
                onChange={onProjectFilterChange}
              />
            </div>
          )}
          <SearchInput
            className="dj-search"
            iconSize={13}
            clearable
            value={searchQuery}
            onChange={onSearchQueryChange}
            placeholder="搜索卡号 / 节点 / 类型…"
            ariaLabel="搜索作业视图"
          />
        </div>

        <div className="dj-utabs" role="tablist" aria-label="作业状态筛选">
          {([
            ["all", "全部"],
            ["running", "运行"],
            ["queued", "排队"],
            ["history", "历史"],
            ["domino", "多米诺"],
          ] as const).map(([val, label]) => (
            <button
              key={val}
              type="button"
              role="tab"
              aria-selected={quickFilter === val}
              className={`dj-utab${quickFilter === val ? " is-active" : ""}`}
              onClick={() => setQuickFilter(val)}
            >
              {label}
            </button>
          ))}
        </div>
      </div>

      {quickFilter === "history" && (
        <div className="dj-state-row" role="group" aria-label="历史结果筛选">
          {([
            ["all", "全部结果"],
            ["succeeded", "已通过"],
            ["failed", "失败"],
            ["cancelled", "已取消"],
          ] as const).map(([val, label]) => (
            <button
              key={val}
              type="button"
              className={`dj-state-pill${resultFilter === val ? " is-active" : ""}`}
              onClick={() => setResultFilter(val)}
            >
              {label}
            </button>
          ))}
        </div>
      )}

      <div className="dj-grid">
        {renderColumn(
          "验收",
          "ochre",
          acceptanceJobs,
          formalHistory,
          quickFilter === "history" ? "暂无验收历史作业" : "暂无验收作业",
        )}
        {renderColumn(
          "诊断与检查",
          "celadon",
          otherJobs,
          otherHistory,
          quickFilter === "history" ? "暂无诊断与检查历史作业" : "暂无诊断与检查作业",
        )}
      </div>
    </div>
  );
}
