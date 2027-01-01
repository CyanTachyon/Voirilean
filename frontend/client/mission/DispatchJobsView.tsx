import { useCallback, useMemo, useState } from "react";
import { Clock, FileText, XCircle } from "lucide-react";
import { fetchOperationsHistory } from "../api";
import {
  ACCEPTANCE_JOB_KINDS,
  isActiveJobState,
  isQueuedJobState,
  jobDisplayStateLabel,
  jobHistoryLane,
  jobKindShortLabel,
  jobStateMineralTone,
  SPLIT_JOB_KINDS,
  type JobHistoryLane,
} from "../domain";
import {
  clockTime,
  durationMs,
  finishedJobDurationMs,
  formatProgressPercent,
  matchesQuery,
} from "../format";
import { SearchInput, VlSelect } from "../FormControls";
import { useInfiniteSseSlice } from "../hooks";
import type { OpsJobRow, ProjectSummary } from "../schema";
import {
  computeJobStageProgress,
  computeJobTimingSegments,
  formatCompactElapsed,
  JobStageBar,
  resolveExecutionBandTone,
} from "./DispatchCardIcons";
import "./dispatchJobs.css";

const HISTORY_EVENTS = ["jobs_changed"] as const;
const COLUMN_HISTORY_PAGE_SIZE = 20;

type QuickFilter = "all" | "running" | "queued" | "history" | "domino";
type HistoryResultFilter = "all" | "succeeded" | "failed" | "cancelled";
type RightColumnLane = "typecheck" | "diagnostic";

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

function jobTypeStampTone(kind: string): "ochre" | "plum" | "sage" | "celadon" {
  const k = kind.toUpperCase();
  if (ACCEPTANCE_JOB_KINDS.has(k)) return "ochre";
  if (SPLIT_JOB_KINDS.has(k)) return "plum";
  if (k === "REBUILD") return "sage";
  return "celadon";
}

function sortColumnJobs(rows: OpsJobRow[]): OpsJobRow[] {
  return [...rows].sort((a, b) => {
    const qa = isQueuedJobState(a.state) ? 1 : 0;
    const qb = isQueuedJobState(b.state) ? 1 : 0;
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
  lane: JobHistoryLane;
  projectId: string;
  stateFilter: HistoryResultFilter;
  domino: "all" | "true";
  q: string;
  authVersion: number;
}) {
  const fetchPage = useCallback(
    (begin: number, count: number, signal: AbortSignal) =>
      fetchOperationsHistory(
        {
          begin,
          count,
          projectId: projectId || undefined,
          lane,
          state: stateFilter,
          domino,
          q: q || undefined,
        },
        signal,
      ),
    [lane, projectId, stateFilter, domino, q],
  );
  return useInfiniteSseSlice<OpsJobRow>({
    enabled,
    scopeKey: `${lane}:${projectId}:${stateFilter}:${domino}:${q}:${authVersion}`,
    pageSize: COLUMN_HISTORY_PAGE_SIZE,
    events: HISTORY_EVENTS,
    authVersion,
    fetchPage,
    errorFallback: "加载历史作业失败",
  });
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
  const [rightLane, setRightLane] = useState<RightColumnLane>("typecheck");

  const showActive = quickFilter !== "history";
  const showHistory = quickFilter === "all" || quickFilter === "history" || quickFilter === "domino";
  const historyStateParam: HistoryResultFilter = quickFilter === "history" ? resultFilter : "all";
  const historyDominoParam: "all" | "true" = quickFilter === "domino" ? "true" : "all";

  const acceptanceHistory = useColumnJobHistory({
    enabled: showHistory,
    lane: "acceptance",
    projectId: projectFilter,
    stateFilter: historyStateParam,
    domino: historyDominoParam,
    q: debouncedQuery,
    authVersion,
  });

  const typecheckHistory = useColumnJobHistory({
    enabled: showHistory && rightLane === "typecheck",
    lane: "typecheck",
    projectId: projectFilter,
    stateFilter: historyStateParam,
    domino: historyDominoParam,
    q: debouncedQuery,
    authVersion,
  });

  const diagnosticHistory = useColumnJobHistory({
    enabled: showHistory && rightLane === "diagnostic",
    lane: "diagnostic",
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

  const { acceptanceJobs, typecheckJobs, diagnosticJobs } = useMemo(() => {
    if (!showActive) {
      return {
        acceptanceJobs: [] as OpsJobRow[],
        typecheckJobs: [] as OpsJobRow[],
        diagnosticJobs: [] as OpsJobRow[],
      };
    }
    const filtered = activeJobs.filter(j => {
      if (projectFilter && j.projectId !== projectFilter) return false;
      const queued = isQueuedJobState(j.state);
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
    const tc: OpsJobRow[] = [];
    const diag: OpsJobRow[] = [];
    for (const j of filtered) {
      const lane = jobHistoryLane(j.kind);
      if (lane === "acceptance") acc.push(j);
      else if (lane === "typecheck") tc.push(j);
      else diag.push(j);
    }
    return {
      acceptanceJobs: sortColumnJobs(acc),
      typecheckJobs: sortColumnJobs(tc),
      diagnosticJobs: sortColumnJobs(diag),
    };
  }, [activeJobs, projectFilter, quickFilter, normalizedQuery, showActive]);

  const renderActiveJobCard = (j: OpsJobRow) => {
    const queued = isQueuedJobState(j.state);
    const active = isActiveJobState(j.state);
    const stage = computeJobStageProgress(j, { handleQueued: true });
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
    const resTone = jobStateMineralTone(st);
    const stateText = jobDisplayStateLabel(st, j.kind, ph);
    const totalDurMs = finishedJobDurationMs(j);
    const timing = computeJobTimingSegments(j, totalDurMs);
    const metaTitle = [
      timing.metaParts.length > 0 ? timing.metaParts.join(" · ") : null,
      j.workerNodeName ? `节点：${j.workerNodeName}` : null,
    ]
      .filter(Boolean)
      .join(" · ");
    const canOpenCard = Boolean(j.cardCode && j.kind.toUpperCase() !== "REBUILD");
    const selected = activeJobId === j.id;
    const isFail = st === "failed" || st === "resource_failed";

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
          ) : timing.metaParts.length > 0 ? (
            <span className="dj-fin-meta mono" title={metaTitle || undefined}>
              {timing.metaParts.join(" · ")}
            </span>
          ) : null}
        </div>

        <JobStageBar
          timing={timing}
          className="dj-bar is-segmented"
          isFail={isFail}
          showSegmentTitles
        />
      </article>
    );
  };

  const renderColumn = (
    title: string,
    badgeTone: "ochre" | "celadon",
    activeRows: OpsJobRow[],
    history: ReturnType<typeof useColumnJobHistory>,
    emptyText: string,
    headOverride?: React.ReactNode,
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
          {headOverride ?? (
            <>
              <span className="dj-col-title">{title}</span>
              <span className={`dj-count tone-${badgeTone} mono`}>{headCount.toLocaleString()}</span>
            </>
          )}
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
          acceptanceHistory,
          quickFilter === "history" ? "暂无验收历史作业" : "暂无验收作业",
        )}
        {(() => {
          const isTypecheck = rightLane === "typecheck";
          const rightActive = isTypecheck ? typecheckJobs : diagnosticJobs;
          const rightHistory = isTypecheck ? typecheckHistory : diagnosticHistory;
          const rightTitle = isTypecheck ? "类型检查" : "诊断";
          const tcCount = quickFilter === "history" ? typecheckHistory.totalSize : typecheckJobs.length;
          const diagCount = quickFilter === "history" ? diagnosticHistory.totalSize : diagnosticJobs.length;
          return renderColumn(
            rightTitle,
            "celadon",
            rightActive,
            rightHistory,
            quickFilter === "history" ? `暂无${rightTitle}历史作业` : `暂无${rightTitle}作业`,
            <div className="dj-lane-switch" role="tablist" aria-label="右侧作业轨道切换">
              <button
                type="button"
                role="tab"
                aria-selected={isTypecheck}
                className={`dj-lane-tab${isTypecheck ? " is-active" : ""}`}
                onClick={() => setRightLane("typecheck")}
              >
                <span>类型检查</span>
                {tcCount != null && <span className="dj-lane-cnt mono">{tcCount.toLocaleString()}</span>}
              </button>
              <button
                type="button"
                role="tab"
                aria-selected={!isTypecheck}
                className={`dj-lane-tab${!isTypecheck ? " is-active" : ""}`}
                onClick={() => setRightLane("diagnostic")}
              >
                <span>诊断</span>
                {diagCount != null && <span className="dj-lane-cnt mono">{diagCount.toLocaleString()}</span>}
              </button>
            </div>,
          );
        })()}
      </div>
    </div>
  );
}
