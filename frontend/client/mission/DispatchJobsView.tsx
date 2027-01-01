import { useMemo, useState } from "react";
import { Clock, FileText, History, XCircle } from "lucide-react";
import {
  ACCEPTANCE_JOB_KINDS,
  isActiveJobState,
  isQueuedJobState,
  jobHistoryLane,
  jobKindShortLabel,
  SPLIT_JOB_KINDS,
} from "../domain";
import { formatProgressPercent, matchesQuery } from "../format";
import { SearchInput, VlSelect } from "../FormControls";
import type { OpsJobRow, ProjectSummary } from "../schema";
import {
  computeJobStageProgress,
  formatCompactElapsed,
  resolveExecutionBandTone,
  vlmToneClass,
} from "./DispatchCardIcons";
import "./dispatchJobs.css";

type QuickFilter = "all" | "running" | "queued" | "domino";

export interface DispatchJobsViewProps {
  activeJobs: OpsJobRow[];
  loading: boolean;
  projects: ProjectSummary[];
  projectFilter: string;
  onProjectFilterChange: (value: string) => void;
  searchQuery: string;
  onSearchQueryChange: (value: string) => void;
  liveNowSec: number;
  activeJobId: string | null;
  busyOpsKey: string | null;
  canCancelJob: (job: OpsJobRow) => boolean;
  onCancelJob: (job: OpsJobRow) => void;
  onOpenJobDetail: (jobId: string, fallbackJob?: OpsJobRow | null) => void;
  onOpenCardDossier: (cardCode: string, projectId?: string) => void;
  onOpenHistory?: () => void;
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

function JobsColumnSkeleton() {
  return (
    <div className="vlm-stack dj-col-list" aria-hidden="true">
      {[1, 2, 3].map(i => (
        <div key={i} className="vlm-card vlm-stack vlm-gap-sm dj-card">
          <div className="vlm-row-between">
            <span className="vl-inline-skel" style={{ width: "48%", height: 14 }} />
            <span className="vl-inline-skel" style={{ width: 46, height: 12 }} />
          </div>
          <span className="vl-inline-skel" style={{ width: "74%", height: 15 }} />
          <div className="vlm-row-between">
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
  liveNowSec,
  activeJobId,
  busyOpsKey,
  canCancelJob,
  onCancelJob,
  onOpenJobDetail,
  onOpenCardDossier,
  onOpenHistory,
}: DispatchJobsViewProps) {
  const [quickFilter, setQuickFilter] = useState<QuickFilter>("all");

  const projectOptions = useMemo(
    () => [
      { value: "", label: "全部项目" },
      ...projects.map(p => ({ value: p.id, label: p.id })),
    ],
    [projects],
  );

  const normalizedQuery = searchQuery.trim().toLowerCase();

  const { acceptanceJobs, otherJobs } = useMemo(() => {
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
    const oth: OpsJobRow[] = [];
    for (const j of filtered) {
      if (jobHistoryLane(j.kind) === "acceptance") acc.push(j);
      else oth.push(j);
    }
    return {
      acceptanceJobs: sortColumnJobs(acc),
      otherJobs: sortColumnJobs(oth),
    };
  }, [activeJobs, projectFilter, quickFilter, normalizedQuery]);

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
        className={`vlm-card vlm-stack vlm-gap-sm dj-card ${vlmToneClass(tone)}${queued ? " is-queued" : ""}${selected ? " is-selected" : ""}`}
      >
        <div className="vlm-row-between">
          <div className="vlm-row vlm-gap-xs">
            <span className="vlm-trunc vlm-mono dj-proj" title={j.projectId}>
              {j.projectId}
            </span>
            <span className={`vlm-stamp dj-stamp ${vlmToneClass(typeTone)}`} title={j.kind}>
              {jobKindShortLabel(j.kind)}
            </span>
            {j.autoDomino && <span className="vlm-stamp dj-stamp vlm-tone-ochre">多米诺</span>}
            {j.attempt > 1 && (
              <span className="vlm-stamp dj-stamp vlm-tone-ochre vlm-mono" title={`第 ${j.attempt} 次尝试`}>
                ×{j.attempt}
              </span>
            )}
          </div>

          <div className="vlm-row vlm-gap-sm vlm-shrink-0">
            {(canOpenCard || allowCancel) && (
              <span className="vlm-row vlm-gap-xs dj-hover-ops" onClick={e => e.stopPropagation()}>
                {canOpenCard && (
                  <button
                    type="button"
                    className="vlm-btn vlm-btn-ghost dj-op-btn"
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
                    className="vlm-btn vlm-btn-ghost dj-op-btn is-danger"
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
            <span className="vlm-row vlm-gap-xs vlm-mono vlm-shrink-0 dj-total" title={`作业总耗时 ${formatCompactElapsed(totalSec)}`}>
              <Clock size={11} />
              <span>{formatCompactElapsed(totalSec)}</span>
            </span>
          </div>
        </div>

        <button
          type="button"
          className="vl-card-title-btn vl-stretched-trigger dj-code vlm-mono"
          onClick={() => onOpenJobDetail(j.id, j)}
        >
          <span title={`${j.projectId}:${j.cardCode || j.kind}`}>{j.cardCode || j.kind}</span>
        </button>

        <div className="vlm-row-between">
          <span className="vlm-stamp dj-stage-pill" title={stageTitle}>
            <span className="vlm-trunc">{stage.label}</span>
            <i className="dj-stage-sep" aria-hidden="true" />
            <span className="vlm-mono vlm-shrink-0 dj-stage-time">{formatCompactElapsed(stageSec)}</span>
          </span>
          {stage.pct != null && (
            <span className="vlm-mono vlm-shrink-0 dj-pct" title={stage.countText || undefined}>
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

  const renderColumn = (
    title: string,
    badgeTone: "ochre" | "celadon",
    activeRows: OpsJobRow[],
    emptyText: string,
  ) => (
    <section className="vlm-stack vlm-gap-md dj-col" aria-label={`${title}作业`}>
      <div className="vlm-row dj-col-head">
        <span className="dj-col-title">{title}</span>
        <span className={`vlm-stamp vlm-mono dj-count ${vlmToneClass(badgeTone)}`}>{activeRows.length.toLocaleString()}</span>
      </div>

      {loading ? (
        <JobsColumnSkeleton />
      ) : activeRows.length === 0 ? (
        <div className="vlm-empty vlm-stack vlm-gap-sm dj-empty">
          <span>{emptyText}</span>
          {onOpenHistory && (
            <button type="button" className="vlm-btn vlm-btn-sm vlm-btn-ghost" onClick={onOpenHistory}>
              <History size={12} />
              <span>查看历史台账</span>
            </button>
          )}
        </div>
      ) : (
        <div className="vlm-stack dj-col-list">{activeRows.map(renderActiveJobCard)}</div>
      )}
    </section>
  );

  return (
    <div className="vlm-stack vlm-gap-lg">
      <div className="vlm-row-wrap vlm-row-between dj-filters">
        <div className="vlm-row dj-filter-left">
          {projects.length > 0 && (
            <div className="vlm-shrink-0 dj-filter-proj">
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

        <div className="vlm-utabs vlm-shrink-0" role="tablist" aria-label="作业状态筛选">
          {([
            ["all", "全部"],
            ["running", "运行"],
            ["queued", "排队"],
            ["domino", "多米诺"],
          ] as const).map(([val, label]) => (
            <button
              key={val}
              type="button"
              role="tab"
              aria-selected={quickFilter === val}
              className={`vlm-utab${quickFilter === val ? " is-active" : ""}`}
              onClick={() => setQuickFilter(val)}
            >
              {label}
            </button>
          ))}
        </div>
      </div>

      <div className="dj-grid">
        {renderColumn("验收", "ochre", acceptanceJobs, "暂无进行中的验收作业")}
        {renderColumn("诊断与检查", "celadon", otherJobs, "暂无进行中的诊断与检查作业")}
      </div>
    </div>
  );
}
