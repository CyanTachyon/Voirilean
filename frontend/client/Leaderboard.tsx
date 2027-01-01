import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { createPortal } from "react-dom";
import { Info, RefreshCw, Search, X } from "lucide-react";
import { ApiError, apiFetch } from "./api";
import { CARD_KIND_LABELS } from "./domain";
import {
  compactDateTime,
  durationMs,
  errorMessage,
  formatDateTime,
  matchesQuery,
  middleTruncate,
} from "./format";
import {
  PaginationBar,
  SkeletonLines,
  TableSkeletonRows,
  VlSelect,
} from "./FormControls";
import type {
  ComputeLeaderboardEntry,
  ComputeLeaderboardResponse,
  LeaderboardEntry,
  LeaderboardResponse,
  LeaderboardTaskItem,
  ProjectSummary,
  Slice,
  UserProfile,
} from "./schema";
import { SlideOverDrawer } from "./SlideOverDrawer";
import type { ThemeMode } from "./spatial/SpatialSceneAdapter";
import { useSseResource } from "./useSseEvents";

type LeaderboardTab = "tasks" | "compute";
type TaskSortKey = "rank" | "completed" | "avg" | "total" | "recent";
type ComputeSortKey = "rank" | "total" | "lean" | "sandbox";
type SortDir = "asc" | "desc";

interface CompositionSegment {
  key: string;
  label: string;
  value: number;
  color: string;
  meta?: string;
}

const PAGE_SIZE = 20;
const LEADERBOARD_EVENTS = ["project_changed"] as const;
const COMPUTE_EVENTS = ["jobs_changed", "workers_changed"] as const;
const LEADERBOARD_TABS: readonly { value: LeaderboardTab; label: string }[] = [
  { value: "tasks", label: "任务贡献" },
  { value: "compute", label: "算力贡献" },
];

// Guofeng Mineral Palette aligned with ComputeGridView (computeGrid.css).
const KIND_META: readonly { key: string; label: string; color: string }[] = [
  { key: "PROOF", label: CARD_KIND_LABELS.PROOF, color: "var(--lb-jade)" },
  { key: "SPEC", label: CARD_KIND_LABELS.SPEC, color: "var(--lb-ochre)" },
  { key: "MILESTONE", label: CARD_KIND_LABELS.MILESTONE, color: "var(--lb-celadon)" },
  { key: "MAINTENANCE", label: CARD_KIND_LABELS.MAINTENANCE, color: "var(--lb-plum)" },
  { key: "TERMINAL", label: CARD_KIND_LABELS.TERMINAL, color: "var(--lb-cinnabar)" },
  { key: "GENESIS", label: CARD_KIND_LABELS.GENESIS, color: "var(--lb-indigo)" },
];
const KIND_COLOR_MAP = new Map(KIND_META.map(k => [k.key, k.color]));
const COMPUTE_META = [
  { key: "lean", label: "Lean 编译", color: "var(--lb-jade)" },
  { key: "sandbox", label: "Agent 沙箱", color: "var(--lb-celadon)" },
] as const;
const [COMPUTE_LEAN_META, COMPUTE_SANDBOX_META] = COMPUTE_META;

const fmtShare = (part: number, total: number): string => {
  if (total <= 0 || part <= 0) return "0.0%";
  const pct = (part / total) * 100;
  return pct >= 100 ? "100%" : `${pct < 0.1 ? "<0.1" : pct.toFixed(1)}%`;
};

const padRank = (rank: number) => String(rank).padStart(2, "0");

const rankBadgeClass = (rank: number) =>
  `vl-lb-rank mono${rank === 1 ? " is-first" : rank === 2 ? " is-second" : rank === 3 ? " is-third" : ""}`;

function buildKindSegments(kindCounts: Record<string, number> | undefined): CompositionSegment[] {
  if (!kindCounts) return [];
  const known = KIND_META
    .map(m => ({ key: m.key, label: m.label, value: kindCounts[m.key] || 0, color: m.color }))
    .filter(s => s.value > 0);
  const extras = Object.entries(kindCounts)
    .filter(([k, v]) => v > 0 && !KIND_COLOR_MAP.has(k))
    .map(([k, v]) => ({ key: k, label: CARD_KIND_LABELS[k] || k, value: v, color: "var(--lb-muted)" }));
  return [...known, ...extras].sort((a, b) => b.value - a.value);
}

function buildComputeSegments(row: ComputeLeaderboardEntry): CompositionSegment[] {
  return [
    {
      key: COMPUTE_LEAN_META.key,
      label: COMPUTE_LEAN_META.label,
      value: row.leanDurationMs,
      color: COMPUTE_LEAN_META.color,
      meta: `${row.leanJobCount.toLocaleString()} 次`,
    },
    {
      key: COMPUTE_SANDBOX_META.key,
      label: COMPUTE_SANDBOX_META.label,
      value: row.sandboxDurationMs,
      color: COMPUTE_SANDBOX_META.color,
      meta: `${row.sandboxRoundCount.toLocaleString()} 轮`,
    },
  ].filter(s => s.value > 0);
}

interface PopoverPos {
  left: number;
  top: number;
  placement: "above" | "below";
}

function CompositionBar({
  segments,
  total,
  heading,
  size = "sm",
  ariaLabel,
  formatValue = v => v.toLocaleString(),
  interactive = true,
}: {
  segments: readonly CompositionSegment[];
  total: number;
  heading: string;
  size?: "sm" | "md";
  ariaLabel: string;
  formatValue?: (value: number) => string;
  interactive?: boolean;
}) {
  const barRef = useRef<HTMLDivElement>(null);
  const [pos, setPos] = useState<PopoverPos | null>(null);
  const safeTotal = total > 0 ? total : segments.reduce((s, x) => s + x.value, 0);

  const openPopover = useCallback(() => {
    if (!interactive || !segments.length) return;
    const el = barRef.current;
    if (!el) return;
    const rect = el.getBoundingClientRect();
    const estWidth = 228;
    const estHeight = 46 + segments.length * 24;
    const spaceAbove = rect.top;
    const placement: "above" | "below" = spaceAbove >= estHeight + 14 || spaceAbove > window.innerHeight - rect.bottom
      ? "above"
      : "below";
    const centerX = rect.left + rect.width / 2;
    const left = Math.max(12 + estWidth / 2, Math.min(window.innerWidth - 12 - estWidth / 2, centerX));
    const top = placement === "above" ? rect.top - 8 : rect.bottom + 8;
    setPos({ left, top, placement });
  }, [interactive, segments.length]);

  const closePopover = useCallback(() => setPos(null), []);

  useEffect(() => {
    if (!pos) return;
    const dismiss = () => setPos(null);
    window.addEventListener("scroll", dismiss, { passive: true, capture: true });
    window.addEventListener("resize", dismiss);
    return () => {
      window.removeEventListener("scroll", dismiss, true);
      window.removeEventListener("resize", dismiss);
    };
  }, [pos]);

  const a11ySummary = segments.length
    ? segments.map(s => `${s.label} ${formatValue(s.value)} (${fmtShare(s.value, safeTotal)})`).join("，")
    : "暂无构成数据";

  return (
    <div
      ref={barRef}
      className={`vl-lb-comp-hit${interactive && segments.length ? " is-hoverable" : ""}`}
      tabIndex={interactive && segments.length ? 0 : undefined}
      aria-label={`${ariaLabel}：${a11ySummary}`}
      onMouseEnter={openPopover}
      onMouseLeave={closePopover}
      onFocus={openPopover}
      onBlur={closePopover}
    >
      <div className={`vl-lb-comp-bar${size === "md" ? " is-md" : ""}`}>
        {safeTotal > 0 && segments.map(s => (
          <span
            key={s.key}
            className="vl-lb-comp-seg"
            style={{ width: `${(s.value / safeTotal) * 100}%`, background: s.color }}
          />
        ))}
      </div>
      {pos && typeof document !== "undefined" && createPortal(
        <div
          className={`vl-lb-popover is-${pos.placement}`}
          style={{ left: pos.left, top: pos.top }}
          role="tooltip"
        >
          <div className="vl-lb-popover-head">
            <span>{heading}</span>
            <strong className="mono">{formatValue(safeTotal)}</strong>
          </div>
          <div className="vl-lb-popover-list">
            {segments.map(s => (
              <div key={s.key} className="vl-lb-popover-row">
                <span className="vl-lb-popover-label">
                  <span className="vl-lb-swatch" style={{ background: s.color }} />
                  <span>{s.label}</span>
                  {s.meta && <small className="mono">{s.meta}</small>}
                </span>
                <span className="vl-lb-popover-val mono">
                  <strong>{formatValue(s.value)}</strong>
                  <small>{fmtShare(s.value, safeTotal)}</small>
                </span>
              </div>
            ))}
          </div>
        </div>,
        document.body,
      )}
    </div>
  );
}

function ContributorDossierDrawer({
  entry,
  totalCompleted,
  scopeLabel,
  taskData,
  taskPage,
  taskLoading,
  taskError,
  effectiveScope,
  onPageChange,
  onClose,
  onSelectCard,
}: {
  entry: LeaderboardEntry | null;
  totalCompleted: number;
  scopeLabel: string;
  taskData: Slice<LeaderboardTaskItem> | null;
  taskPage: number;
  taskLoading: boolean;
  taskError: string;
  effectiveScope: "project" | "all";
  onPageChange: (nextPage: number) => void;
  onClose: () => void;
  onSelectCard: (cardCode: string, projectId?: string) => void;
}) {
  const segments = useMemo(() => buildKindSegments(entry?.kindCounts), [entry]);
  const totalItems = taskData?.totalSize ?? entry?.completedCount ?? 0;
  const totalPages = Math.max(1, Math.ceil(totalItems / PAGE_SIZE));

  return (
    <SlideOverDrawer
      open={Boolean(entry)}
      ariaLabel="协作者贡献档案"
      panelClassName="vl-lb-drawer"
      onClose={onClose}
      headerLeft={entry ? (
        <div className="vl-lb-drawer-title">
          <div className="vl-lb-drawer-ident">
            <span className={rankBadgeClass(entry.rank)}>{padRank(entry.rank)}</span>
            <h2 className="dossier-title">{entry.displayName || entry.username}</h2>
          </div>
          <div className="vl-lb-drawer-sub mono">
            @{entry.username} · {scopeLabel}
          </div>
        </div>
      ) : null}
      headerExtra={entry ? (
        <div className="dossier-kpis">
          <div className="dossier-kpi">
            <span>完成卡片</span>
            <strong className="mono">{entry.completedCount.toLocaleString()} 项</strong>
          </div>
          <div className="dossier-kpi">
            <span>范围占比</span>
            <strong className="mono">{fmtShare(entry.completedCount, totalCompleted)}</strong>
          </div>
          <div className="dossier-kpi">
            <span>平均耗时</span>
            <strong className="mono">{entry.avgDurationMs != null ? durationMs(entry.avgDurationMs) : "—"}</strong>
          </div>
          <div className="dossier-kpi">
            <span>累计耗时</span>
            <strong className="mono" title={entry.timedCount < entry.completedCount ? `${entry.timedCount} / ${entry.completedCount} 项计时` : undefined}>
              {entry.timedCount > 0 ? durationMs(entry.totalDurationMs) : "—"}
            </strong>
          </div>
        </div>
      ) : null}
    >
      {entry && (
        <>
          <div className="dossier-body vl-lb-drawer-body">
            {segments.length > 0 && (
              <div className="vl-lb-drawer-comp">
                <div className="vl-lb-drawer-comp-head">
                  <span>卡型构成</span>
                  <span className="mono muted">{entry.completedCount.toLocaleString()} 项</span>
                </div>
                <CompositionBar
                  segments={segments}
                  total={entry.completedCount}
                  heading="卡型构成"
                  size="md"
                  interactive={false}
                  ariaLabel={`${entry.displayName || entry.username} 卡型构成`}
                  formatValue={v => `${v.toLocaleString()} 项`}
                />
                <div className="vl-lb-legend">
                  {segments.map(s => (
                    <span key={s.key} className="vl-lb-legend-item">
                      <span className="vl-lb-swatch" style={{ background: s.color }} />
                      <span>{s.label}</span>
                      <strong className="mono">{s.value.toLocaleString()}</strong>
                    </span>
                  ))}
                </div>
              </div>
            )}

            <div className="vl-lb-drawer-section-head">
              <span>已完成卡片</span>
              <span className="mono muted">
                {totalItems.toLocaleString()} 项
                {entry.lastCompletedAt ? ` · 最近 ${compactDateTime(entry.lastCompletedAt)}` : ""}
              </span>
            </div>

            {taskError && <p className="vl-error" role="alert" style={{ margin: 0 }}>{taskError}</p>}

            {taskLoading ? (
              <div className="vl-lb-table-wrap" role="status" aria-label="正在加载协作者任务明细">
                <table className="vl-lb-table vl-lb-drawer-table">
                  <thead>
                    <tr>
                      {effectiveScope === "all" && <th>项目</th>}
                      <th>卡片</th>
                      <th>标题</th>
                      <th>类型</th>
                      <th>耗时</th>
                      <th>完成时间</th>
                    </tr>
                  </thead>
                  <tbody>
                    <TableSkeletonRows
                      rows={6}
                      widths={effectiveScope === "all" ? [72, 128, 180, 48, 64, 88] : [136, 200, 48, 64, 88]}
                    />
                  </tbody>
                </table>
              </div>
            ) : taskData && taskData.list.length > 0 ? (
              <div className="vl-lb-table-wrap vl-resp-table-wrap">
                <table className="vl-lb-table vl-resp-table vl-lb-drawer-table">
                  <thead>
                    <tr>
                      {effectiveScope === "all" && <th style={{ width: 128 }}>项目</th>}
                      <th style={{ width: "24%" }}>卡片</th>
                      <th>标题</th>
                      <th style={{ width: 68 }}>类型</th>
                      <th style={{ width: 92 }}>耗时</th>
                      <th style={{ width: 118 }}>完成时间</th>
                    </tr>
                  </thead>
                  <tbody>
                    {taskData.list.map(item => {
                      const dotColor = KIND_COLOR_MAP.get(item.kind) || "var(--lb-muted)";
                      return (
                        <tr
                          key={`${item.projectId}:${item.cardCode}`}
                          className="vl-lb-row-clickable"
                          onClick={() => {
                            onClose();
                            onSelectCard(item.cardCode, item.projectId);
                          }}
                        >
                          {effectiveScope === "all" && (
                            <td data-label="项目">
                              <span className="vl-lb-proj-text mono" title={item.projectId}>{item.projectId}</span>
                            </td>
                          )}
                          <td className="vl-resp-primary" data-label="卡片" title={item.cardCode}>
                            <button
                              type="button"
                              className="vl-lb-card-link"
                              title={item.cardCode}
                              onClick={e => {
                                e.stopPropagation();
                                onClose();
                                onSelectCard(item.cardCode, item.projectId);
                              }}
                            >
                              <code>{middleTruncate(item.cardCode, 28)}</code>
                            </button>
                          </td>
                          <td data-label="标题" title={item.title}>
                            <span className="leaderboard-title-clamp">{item.title}</span>
                          </td>
                          <td data-label="类型">
                            <span className="vl-lb-kind-dot-label">
                              <span className="vl-lb-swatch" style={{ background: dotColor }} />
                              <span>{CARD_KIND_LABELS[item.kind] || item.kind}</span>
                            </span>
                          </td>
                          <td data-label="耗时" className="mono" style={{ whiteSpace: "nowrap" }}>
                            {item.durationMs != null ? durationMs(item.durationMs) : "—"}
                          </td>
                          <td data-label="完成时间">
                            <span className="vl-lb-time mono" title={formatDateTime(item.completedAt)}>
                              {compactDateTime(item.completedAt)}
                            </span>
                          </td>
                        </tr>
                      );
                    })}
                  </tbody>
                </table>
              </div>
            ) : (
              !taskError && (
                <div className="vl-lb-empty">
                  <p>该范围下暂无已完成卡片。</p>
                </div>
              )
            )}
          </div>
          {totalItems > PAGE_SIZE && (
            <div className="vl-lb-drawer-foot">
              <PaginationBar
                page={taskPage}
                totalPages={totalPages}
                total={totalItems}
                unit="项"
                disabled={taskLoading}
                onPageChange={onPageChange}
                style={{ width: "100%", marginTop: 0 }}
              />
            </div>
          )}
        </>
      )}
    </SlideOverDrawer>
  );
}

export function Leaderboard({
  projects,
  user = null,
  refreshKey,
  authVersion = 0,
  onSelect,
}: {
  projects: ProjectSummary[];
  user?: UserProfile | null;
  theme?: ThemeMode;
  refreshKey: number;
  authVersion?: number;
  onSelect: (cardCode: string, projectId?: string) => void;
}) {
  const [tab, setTab] = useState<LeaderboardTab>("tasks");
  const [selectedProject, setSelectedProject] = useState<string>("");
  const [searchQuery, setSearchQuery] = useState("");
  const [taskSort, setTaskSort] = useState<{ key: TaskSortKey; dir: SortDir }>({ key: "rank", dir: "asc" });
  const [computeSort, setComputeSort] = useState<{ key: ComputeSortKey; dir: SortDir }>({ key: "rank", dir: "asc" });
  const [showNote, setShowNote] = useState(false);

  const [selectedUser, setSelectedUser] = useState<LeaderboardEntry | null>(null);
  const [taskPage, setTaskPage] = useState(1);
  const [taskData, setTaskData] = useState<Slice<LeaderboardTaskItem> | null>(null);
  const [taskLoading, setTaskLoading] = useState(false);
  const [taskError, setTaskError] = useState("");

  const effectiveScope: "project" | "all" = selectedProject ? "project" : "all";

  const selectUserTasks = (entry: LeaderboardEntry | null) => {
    setSelectedUser(entry);
    setTaskPage(1);
    setTaskData(null);
    setTaskError("");
  };

  useEffect(() => {
    selectUserTasks(null);
  }, [selectedProject, tab]);

  const leaderboardUrl = useMemo(() => {
    const qs = new URLSearchParams({ scope: effectiveScope });
    if (effectiveScope === "project" && selectedProject) qs.set("projectId", selectedProject);
    return `/api/leaderboard?${qs}`;
  }, [effectiveScope, selectedProject]);

  const {
    data: rawData,
    dataUrl,
    error: taskListError,
    busy: taskListLoading,
    refresh: refreshTasks,
  } = useSseResource<LeaderboardResponse>({
    url: leaderboardUrl,
    events: LEADERBOARD_EVENTS,
    authVersion,
    enabled: tab === "tasks",
    errorMessage: "查询协作者排行榜失败",
  });
  const data = dataUrl === leaderboardUrl ? rawData : undefined;

  const {
    data: computeData,
    error: computeError,
    busy: computeLoading,
    refresh: refreshCompute,
  } = useSseResource<ComputeLeaderboardResponse>({
    url: "/api/leaderboard/compute",
    events: COMPUTE_EVENTS,
    authVersion,
    enabled: tab === "compute",
    errorMessage: "查询算力贡献排行榜失败",
  });

  const activeError = tab === "tasks" ? taskListError : computeError;
  const activeLoading = tab === "tasks" ? taskListLoading : computeLoading;
  const activeHasData = tab === "tasks" ? Boolean(data) : Boolean(computeData);
  const activeRefresh = tab === "tasks" ? refreshTasks : refreshCompute;

  const prevRefreshKeyRef = useRef(refreshKey);
  useEffect(() => {
    if (prevRefreshKeyRef.current !== refreshKey) {
      prevRefreshKeyRef.current = refreshKey;
      void activeRefresh(true);
    }
  }, [refreshKey, activeRefresh]);

  useEffect(() => {
    if (!selectedUser) return;
    const targetUser = selectedUser;
    let active = true;
    setTaskLoading(true);
    setTaskError("");
    async function loadTasks() {
      try {
        const qs = new URLSearchParams({
          scope: effectiveScope,
          begin: String((taskPage - 1) * PAGE_SIZE),
          count: String(PAGE_SIZE),
        });
        if (effectiveScope === "project" && selectedProject) qs.set("projectId", selectedProject);
        const resp = await apiFetch<Slice<LeaderboardTaskItem>>(
          `/api/leaderboard/${targetUser.userId}/tasks?${qs}`,
          { cache: "no-store" },
        );
        if (!active) return;
        setTaskData(resp);
      } catch (cause) {
        if (!active) return;
        if (cause instanceof ApiError && cause.status === 401) setTaskData(null);
        setTaskError(errorMessage(cause) || "加载用户任务明细失败");
      } finally {
        if (active) setTaskLoading(false);
      }
    }
    void loadTasks();
    return () => { active = false; };
  }, [selectedUser, taskPage, effectiveScope, selectedProject, refreshKey, authVersion]);

  const normalizedQuery = searchQuery.trim().toLowerCase();
  const isSearching = normalizedQuery.length > 0;

  const taskSummary = useMemo(() => {
    const entries = data?.entries || [];
    const totalCompleted = data?.totalCompleted || 0;
    const timedCount = entries.reduce((s, e) => s + e.timedCount, 0);
    const totalTimedMs = entries.reduce((s, e) => s + e.totalDurationMs, 0);
    const top3Completed = entries.slice(0, 3).reduce((s, e) => s + e.completedCount, 0);
    const myEntry = user ? entries.find(e => e.userId === user.id) ?? null : null;
    const presentKinds = KIND_META.filter(m => entries.some(e => (e.kindCounts?.[m.key] || 0) > 0));
    return {
      totalCompleted,
      timedCount,
      totalTimedMs,
      avgAllMs: timedCount > 0 ? totalTimedMs / timedCount : null,
      top3Pct: totalCompleted > 0 ? Math.min(100, (top3Completed / totalCompleted) * 100) : 0,
      top3Share: fmtShare(top3Completed, totalCompleted),
      myEntry,
      presentKinds,
    };
  }, [data, user]);

  const computeSummary = useMemo(() => {
    const entries = computeData?.entries || [];
    const totals = entries.reduce(
      (a, e) => ({
        lj: a.lj + e.leanJobCount,
        ld: a.ld + e.leanDurationMs,
        sr: a.sr + e.sandboxRoundCount,
        sd: a.sd + e.sandboxDurationMs,
        total: a.total + e.totalDurationMs,
      }),
      { lj: 0, ld: 0, sr: 0, sd: 0, total: 0 },
    );
    const myEntry = user ? entries.find(e => e.userId === user.id) ?? null : null;
    return {
      totals,
      leanPct: totals.total > 0 ? Math.min(100, (totals.ld / totals.total) * 100) : 0,
      sandboxPct: totals.total > 0 ? Math.min(100, (totals.sd / totals.total) * 100) : 0,
      myEntry,
    };
  }, [computeData, user]);

  const filteredTaskEntries = useMemo(() => {
    const list = (data?.entries || []).filter(row =>
      matchesQuery(normalizedQuery, row.displayName, row.username),
    );
    const mul = taskSort.dir === "asc" ? 1 : -1;
    return [...list].sort((a, b) => {
      if (taskSort.key === "rank") return (a.rank - b.rank) * mul || b.completedCount - a.completedCount;
      if (taskSort.key === "completed") return (a.completedCount - b.completedCount) * mul || a.rank - b.rank;
      if (taskSort.key === "avg") {
        const av = a.avgDurationMs, bv = b.avgDurationMs;
        if (av == null || bv == null) return av == null && bv == null ? 0 : av == null ? 1 : -1;
        return (av - bv) * mul || a.rank - b.rank;
      }
      if (taskSort.key === "total") return (a.totalDurationMs - b.totalDurationMs) * mul || a.rank - b.rank;
      const at = a.lastCompletedAt ? Date.parse(a.lastCompletedAt) : 0;
      const bt = b.lastCompletedAt ? Date.parse(b.lastCompletedAt) : 0;
      return (at - bt) * mul || a.rank - b.rank;
    });
  }, [data, normalizedQuery, taskSort]);

  const filteredComputeEntries = useMemo(() => {
    const list = (computeData?.entries || []).filter(row =>
      matchesQuery(normalizedQuery, row.displayName, row.username),
    );
    const mul = computeSort.dir === "asc" ? 1 : -1;
    return [...list].sort((a, b) => {
      if (computeSort.key === "rank") return (a.rank - b.rank) * mul || b.totalDurationMs - a.totalDurationMs;
      if (computeSort.key === "lean") return (a.leanDurationMs - b.leanDurationMs) * mul || a.rank - b.rank;
      if (computeSort.key === "sandbox") return (a.sandboxDurationMs - b.sandboxDurationMs) * mul || a.rank - b.rank;
      return (a.totalDurationMs - b.totalDurationMs) * mul || a.rank - b.rank;
    });
  }, [computeData, normalizedQuery, computeSort]);

  const toggleTaskSort = (key: TaskSortKey) => {
    const defaultDir: SortDir = key === "rank" || key === "avg" ? "asc" : "desc";
    setTaskSort(cur => (cur.key === key ? { key, dir: cur.dir === "desc" ? "asc" : "desc" } : { key, dir: defaultDir }));
  };
  const toggleComputeSort = (key: ComputeSortKey) => {
    const defaultDir: SortDir = key === "rank" ? "asc" : "desc";
    setComputeSort(cur => (cur.key === key ? { key, dir: cur.dir === "desc" ? "asc" : "desc" } : { key, dir: defaultDir }));
  };

  const renderSortTh = <K extends string>(
    sortState: { key: K; dir: SortDir },
    col: K,
    label: string,
    onToggle: (key: K) => void,
  ) => (
    <th aria-sort={sortState.key === col ? (sortState.dir === "asc" ? "ascending" : "descending") : "none"}>
      <button type="button" className="vl-th-sort-btn" onClick={() => onToggle(col)}>
        <span>{label}</span>
        <span className="vl-lb-sort-glyph">{sortState.key === col ? (sortState.dir === "asc" ? "↑" : "↓") : "↕"}</span>
      </button>
    </th>
  );

  const scopeLabel = effectiveScope === "all"
    ? "全部项目"
    : (data?.projectTitle ? `${data.projectId} · ${data.projectTitle}` : selectedProject);
  const topTaskPodium = !isSearching && data ? data.entries.slice(0, 3) : [];
  const topComputePodium = !isSearching && computeData ? computeData.entries.slice(0, 3) : [];

  return (
    <section className="vl-lb-root" aria-label="协作者贡献榜">
      {/* Layer 0: Box-free editorial masthead (mirrors ComputeGridView) */}
      <header className="vl-lb-masthead">
        <div className="vl-lb-masthead-title">
          <h1>贡献榜</h1>
          <span className="vl-lb-masthead-sub mono">
            {tab === "tasks" ? scopeLabel : "全平台算力"}
          </span>
        </div>
        <div className="vl-lb-masthead-actions">
          <button
            type="button"
            className={`vl-lb-icon-btn${showNote ? " is-active" : ""}`}
            aria-expanded={showNote}
            aria-label="统计口径"
            title="统计口径"
            onClick={() => setShowNote(v => !v)}
          >
            <Info size={15} />
          </button>
          <button
            type="button"
            className="vl-lb-icon-btn"
            aria-label="立即刷新"
            title="立即刷新"
            disabled={activeLoading}
            onClick={() => void activeRefresh(true)}
          >
            <RefreshCw size={15} className={activeLoading ? "vl-spin" : undefined} />
          </button>
        </div>
      </header>

      {showNote && (
        <p className="vl-lb-note-line">
          {tab === "tasks"
            ? "实时汇总已验收完成的任务卡并归属于完成验收会话的协作者；耗时自领取会话创建起算至验收完成。"
            : "实时汇总协作者名下从属节点（含历史已删除节点）已结束的 Lean 作业与已闭合 Agent 沙箱轮次时长，不含内置中央节点。"}
        </p>
      )}

      {/* Layer 0: Open hairline ledger + borderless inline underline controls */}
      <div className="vl-lb-ledger">
        <div className="vl-lb-ledger-stats">
          {!activeHasData && !activeError ? (
            [0, 1, 2].map(i => (
              <div key={i} className="vl-lb-stat">
                <span className="vl-inline-skel" style={{ width: 54, height: 11 }} />
                <span className="vl-inline-skel" style={{ width: 76, height: 19, marginTop: 2 }} />
              </div>
            ))
          ) : tab === "tasks" && data ? (
            <>
              <div className="vl-lb-stat">
                <span className="vl-lb-stat-k">已完成卡片</span>
                <span className="vl-lb-stat-v mono">
                  {taskSummary.totalCompleted.toLocaleString()}
                  <span className="vl-lb-stat-unit">项</span>
                </span>
                <span className="vl-lb-stat-bar" aria-hidden="true">
                  <i className="is-jade" style={{ width: `${taskSummary.top3Pct}%` }} />
                </span>
              </div>
              <div className="vl-lb-stat">
                <span className="vl-lb-stat-k">
                  上榜人数
                  {data.entries.length >= 3 && <span className="vl-lb-stat-note mono">前三 {taskSummary.top3Share}</span>}
                </span>
                <span className="vl-lb-stat-v mono">
                  {data.entries.length.toLocaleString()}
                  <span className="vl-lb-stat-unit">人</span>
                </span>
              </div>
              <div className="vl-lb-stat">
                <span className="vl-lb-stat-k">
                  累计计时
                  {taskSummary.avgAllMs != null && (
                    <span className="vl-lb-stat-note mono">均 {durationMs(taskSummary.avgAllMs)}</span>
                  )}
                </span>
                <span className="vl-lb-stat-v mono">
                  {taskSummary.timedCount > 0 ? durationMs(taskSummary.totalTimedMs) : "—"}
                </span>
              </div>
              {taskSummary.myEntry && (
                <button
                  type="button"
                  className="vl-lb-stat vl-lb-stat-btn"
                  onClick={() => selectUserTasks(taskSummary.myEntry)}
                >
                  <span className="vl-lb-stat-k">
                    我的席位
                    <span className="vl-lb-stat-note mono">{fmtShare(taskSummary.myEntry.completedCount, taskSummary.totalCompleted)}</span>
                  </span>
                  <span className="vl-lb-stat-v mono">
                    #{padRank(taskSummary.myEntry.rank)}
                    <span className="vl-lb-stat-unit">{taskSummary.myEntry.completedCount.toLocaleString()} 项</span>
                  </span>
                </button>
              )}
            </>
          ) : computeData ? (
            <>
              <div className="vl-lb-stat">
                <span className="vl-lb-stat-k">总算力时长</span>
                <span className="vl-lb-stat-v mono">
                  {durationMs(computeSummary.totals.total)}
                  <span className="vl-lb-stat-unit">{computeData.entries.length} 人</span>
                </span>
              </div>
              <div className="vl-lb-stat">
                <span className="vl-lb-stat-k">
                  Lean 编译
                  <span className="vl-lb-stat-note mono">{fmtShare(computeSummary.totals.ld, computeSummary.totals.total)}</span>
                </span>
                <span className="vl-lb-stat-v mono">
                  {durationMs(computeSummary.totals.ld)}
                  <span className="vl-lb-stat-unit">{computeSummary.totals.lj.toLocaleString()} 次</span>
                </span>
                <span className="vl-lb-stat-bar" aria-hidden="true">
                  <i className="is-jade" style={{ width: `${computeSummary.leanPct}%` }} />
                </span>
              </div>
              <div className="vl-lb-stat">
                <span className="vl-lb-stat-k">
                  Agent 沙箱
                  <span className="vl-lb-stat-note mono">{fmtShare(computeSummary.totals.sd, computeSummary.totals.total)}</span>
                </span>
                <span className="vl-lb-stat-v mono">
                  {durationMs(computeSummary.totals.sd)}
                  <span className="vl-lb-stat-unit">{computeSummary.totals.sr.toLocaleString()} 轮</span>
                </span>
                <span className="vl-lb-stat-bar" aria-hidden="true">
                  <i className="is-celadon" style={{ width: `${computeSummary.sandboxPct}%` }} />
                </span>
              </div>
              {computeSummary.myEntry && (
                <div className="vl-lb-stat">
                  <span className="vl-lb-stat-k">
                    我的席位
                    <span className="vl-lb-stat-note mono">{fmtShare(computeSummary.myEntry.totalDurationMs, computeSummary.totals.total)}</span>
                  </span>
                  <span className="vl-lb-stat-v mono">#{padRank(computeSummary.myEntry.rank)}</span>
                </div>
              )}
            </>
          ) : null}
        </div>

        <div className="vl-lb-ledger-controls">
          <div className="vl-lb-tabs" role="tablist" aria-label="切换贡献榜维度">
            {LEADERBOARD_TABS.map(item => (
              <button
                key={item.value}
                type="button"
                role="tab"
                aria-selected={tab === item.value}
                className={`vl-lb-tab${tab === item.value ? " is-active" : ""}`}
                onClick={() => setTab(item.value)}
              >
                {item.label}
              </button>
            ))}
          </div>

          {tab === "tasks" && (
            <>
              <span className="vl-lb-ctrl-sep" aria-hidden="true" />
              <VlSelect
                className="vl-lb-inline-select"
                size="sm"
                ariaLabel="选择统计项目范围"
                value={selectedProject}
                options={[
                  { value: "", label: "全部项目" },
                  ...projects.map(p => ({ value: p.id, label: p.id })),
                ]}
                onChange={setSelectedProject}
              />
            </>
          )}

          <span className="vl-lb-ctrl-sep" aria-hidden="true" />

          <label className="vl-lb-inline-search">
            <Search size={13} className="vl-lb-search-icon" aria-hidden="true" />
            <input
              type="text"
              value={searchQuery}
              onChange={e => setSearchQuery(e.target.value)}
              placeholder="筛选协作者…"
              aria-label="筛选协作者"
            />
            {searchQuery && (
              <button
                type="button"
                className="vl-lb-search-clear"
                aria-label="清空筛选"
                onClick={() => setSearchQuery("")}
              >
                <X size={12} />
              </button>
            )}
          </label>
        </div>
      </div>

      {activeError && (
        <div className="vl-error vl-lb-alert" role="alert">
          <span>{activeError}{activeHasData ? "（保留上次结果）" : ""}</span>
          <button type="button" className="vl-btn sm" onClick={() => void activeRefresh(true)}>重试</button>
        </div>
      )}

      {!activeHasData ? (
        !activeError && (
          <div className="vl-lb-skeleton-stack" role="status" aria-label={tab === "tasks" ? "正在加载贡献榜" : "正在加载算力贡献榜"}>
            <div className="vl-lb-podium" data-count={3}>
              {[1, 2, 3].map(i => (
                <SkeletonLines key={i} className="vl-lb-podium-card" gap={10} widths={[38, "54%", 112, "100%"]} />
              ))}
            </div>
            <div className="vl-lb-table-wrap">
              <table className="vl-lb-table">
                <tbody>
                  <TableSkeletonRows rows={5} widths={[32, 136, 72, 160, 72, 84, 96]} />
                </tbody>
              </table>
            </div>
          </div>
        )
      ) : tab === "tasks" && data ? (
        data.entries.length === 0 ? (
          <div className="vl-lb-empty">
            <strong>暂无已归属的完成卡片</strong>
            <p>完成验收并归档首张任务卡后，协作者贡献将在此实时呈列。</p>
          </div>
        ) : (
          <>
            {topTaskPodium.length > 0 && (
              <div className="vl-lb-podium" data-count={topTaskPodium.length}>
                {topTaskPodium.map(row => {
                  const isMe = Boolean(user && row.userId === user.id);
                  const segs = buildKindSegments(row.kindCounts);
                  return (
                    <div
                      key={row.userId}
                      role="button"
                      tabIndex={0}
                      className={`vl-lb-podium-card is-clickable${row.rank === 1 ? " is-lead" : ""}${isMe ? " is-me" : ""}`}
                      onClick={() => selectUserTasks(row)}
                      onKeyDown={e => {
                        if (e.key === "Enter" || e.key === " ") {
                          e.preventDefault();
                          selectUserTasks(row);
                        }
                      }}
                    >
                      <div className="vl-lb-podium-top">
                        <span className="vl-lb-podium-badges">
                          <span className={rankBadgeClass(row.rank)}>{padRank(row.rank)}</span>
                          {isMe && <span className="vl-lb-me-pill">我</span>}
                        </span>
                        <span className="vl-lb-podium-share mono">{fmtShare(row.completedCount, taskSummary.totalCompleted)}</span>
                      </div>
                      <div className="vl-lb-podium-ident">
                        <strong className="vl-lb-podium-name">{row.displayName || row.username}</strong>
                        <span className="vl-lb-podium-handle mono">@{row.username}</span>
                      </div>
                      <div className="vl-lb-podium-metric">
                        <strong className="mono">{row.completedCount.toLocaleString()}</strong>
                        <span>项</span>
                        <span className="vl-lb-podium-avg mono">均耗 {row.avgDurationMs != null ? durationMs(row.avgDurationMs) : "—"}</span>
                      </div>
                      <CompositionBar
                        segments={segs}
                        total={row.completedCount}
                        heading="卡型构成"
                        ariaLabel={`${row.displayName || row.username} 卡型构成`}
                        formatValue={v => `${v.toLocaleString()} 项`}
                      />
                    </div>
                  );
                })}
              </div>
            )}

            <div className="vl-lb-legend-bar">
              <div className="vl-lb-legend">
                {taskSummary.presentKinds.map(k => (
                  <span key={k.key} className="vl-lb-legend-item">
                    <span className="vl-lb-swatch" style={{ background: k.color }} />
                    <span>{k.label}</span>
                  </span>
                ))}
              </div>
            </div>

            {filteredTaskEntries.length > 0 ? (
              <div className="vl-lb-table-wrap vl-resp-table-wrap">
                <table className="vl-lb-table vl-resp-table">
                  <thead>
                    <tr>
                      {renderSortTh(taskSort, "rank", "排名", toggleTaskSort)}
                      <th>协作者</th>
                      {renderSortTh(taskSort, "completed", "完成卡", toggleTaskSort)}
                      <th className="vl-lb-comp-col">卡型构成</th>
                      {renderSortTh(taskSort, "avg", "平均耗时", toggleTaskSort)}
                      {renderSortTh(taskSort, "total", "累计耗时", toggleTaskSort)}
                      {renderSortTh(taskSort, "recent", "最近完成", toggleTaskSort)}
                    </tr>
                  </thead>
                  <tbody>
                    {filteredTaskEntries.map(row => {
                      const isMe = Boolean(user && row.userId === user.id);
                      const segs = buildKindSegments(row.kindCounts);
                      return (
                        <tr
                          key={row.userId}
                          className={`vl-lb-row-clickable${isMe ? " is-me" : ""}`}
                          onClick={() => selectUserTasks(row)}
                        >
                          <td data-label="排名">
                            <span className={rankBadgeClass(row.rank)}>{padRank(row.rank)}</span>
                          </td>
                          <td className="vl-resp-primary" data-label="协作者">
                            <button
                              type="button"
                              className="vl-card-title-btn vl-lb-user-btn"
                              onClick={e => {
                                e.stopPropagation();
                                selectUserTasks(row);
                              }}
                            >
                              <span className="vl-lb-user-name">
                                <strong>{row.displayName || row.username}</strong>
                                {isMe && <span className="vl-lb-me-pill">我</span>}
                              </span>
                              <small className="mono vl-lb-handle">@{row.username}</small>
                            </button>
                          </td>
                          <td data-label="完成卡">
                            <div className="vl-lb-metric-cell mono">
                              <strong>{row.completedCount.toLocaleString()}</strong>
                              <small>{fmtShare(row.completedCount, taskSummary.totalCompleted)}</small>
                            </div>
                          </td>
                          <td data-label="卡型构成" className="vl-lb-comp-cell">
                            <CompositionBar
                              segments={segs}
                              total={row.completedCount}
                              heading="卡型构成"
                              ariaLabel={`${row.displayName || row.username} 卡型构成`}
                              formatValue={v => `${v.toLocaleString()} 项`}
                            />
                          </td>
                          <td data-label="平均耗时" className="mono" style={{ whiteSpace: "nowrap" }}>
                            {row.avgDurationMs != null ? durationMs(row.avgDurationMs) : "—"}
                          </td>
                          <td data-label="累计耗时">
                            <div className="vl-lb-metric-cell mono">
                              <span>{row.timedCount > 0 ? durationMs(row.totalDurationMs) : "—"}</span>
                              {row.timedCount < row.completedCount && (
                                <small>{row.timedCount}/{row.completedCount} 计时</small>
                              )}
                            </div>
                          </td>
                          <td data-label="最近完成">
                            <span className="vl-lb-time mono" title={formatDateTime(row.lastCompletedAt)}>
                              {compactDateTime(row.lastCompletedAt)}
                            </span>
                          </td>
                        </tr>
                      );
                    })}
                  </tbody>
                </table>
              </div>
            ) : (
              <div className="vl-lb-empty is-compact">
                <p>未找到匹配「{searchQuery}」的协作者。</p>
                <button type="button" className="vl-btn sm" onClick={() => setSearchQuery("")}>清空筛选</button>
              </div>
            )}
          </>
        )
      ) : computeData ? (
        computeData.entries.length === 0 ? (
          <div className="vl-lb-empty">
            <strong>暂无已归属的从属节点算力记录</strong>
            <p>绑定外部算力节点完成 Lean 编译或 Agent 沙箱任务后，将在此实时计入。</p>
          </div>
        ) : (
          <>
            {topComputePodium.length > 0 && (
              <div className="vl-lb-podium" data-count={topComputePodium.length}>
                {topComputePodium.map(row => {
                  const isMe = Boolean(user && row.userId === user.id);
                  const segs = buildComputeSegments(row);
                  return (
                    <article
                      key={row.userId}
                      className={`vl-lb-podium-card${row.rank === 1 ? " is-lead" : ""}${isMe ? " is-me" : ""}`}
                    >
                      <div className="vl-lb-podium-top">
                        <span className="vl-lb-podium-badges">
                          <span className={rankBadgeClass(row.rank)}>{padRank(row.rank)}</span>
                          {isMe && <span className="vl-lb-me-pill">我</span>}
                        </span>
                        <span className="vl-lb-podium-share mono">{fmtShare(row.totalDurationMs, computeSummary.totals.total)}</span>
                      </div>
                      <div className="vl-lb-podium-ident">
                        <strong className="vl-lb-podium-name">{row.displayName || row.username}</strong>
                        <span className="vl-lb-podium-handle mono">@{row.username}</span>
                      </div>
                      <div className="vl-lb-podium-metric is-duration">
                        <strong className="mono">{durationMs(row.totalDurationMs)}</strong>
                      </div>
                      <CompositionBar
                        segments={segs}
                        total={row.totalDurationMs}
                        heading="算力构成"
                        ariaLabel={`${row.displayName || row.username} 算力构成`}
                        formatValue={durationMs}
                      />
                    </article>
                  );
                })}
              </div>
            )}

            <div className="vl-lb-legend-bar">
              <div className="vl-lb-legend">
                {COMPUTE_META.map(k => (
                  <span key={k.key} className="vl-lb-legend-item">
                    <span className="vl-lb-swatch" style={{ background: k.color }} />
                    <span>{k.label}</span>
                  </span>
                ))}
              </div>
            </div>

            {filteredComputeEntries.length > 0 ? (
              <div className="vl-lb-table-wrap vl-resp-table-wrap">
                <table className="vl-lb-table vl-resp-table">
                  <thead>
                    <tr>
                      {renderSortTh(computeSort, "rank", "排名", toggleComputeSort)}
                      <th>协作者</th>
                      {renderSortTh(computeSort, "lean", "Lean 编译", toggleComputeSort)}
                      {renderSortTh(computeSort, "sandbox", "Agent 沙箱", toggleComputeSort)}
                      <th className="vl-lb-comp-col">算力构成</th>
                      {renderSortTh(computeSort, "total", "总算力时长", toggleComputeSort)}
                    </tr>
                  </thead>
                  <tbody>
                    {filteredComputeEntries.map(row => {
                      const isMe = Boolean(user && row.userId === user.id);
                      const segs = buildComputeSegments(row);
                      return (
                        <tr key={row.userId} className={isMe ? "is-me" : undefined}>
                          <td data-label="排名">
                            <span className={rankBadgeClass(row.rank)}>{padRank(row.rank)}</span>
                          </td>
                          <td className="vl-resp-primary" data-label="协作者">
                            <div className="vl-lb-user-cell">
                              <span className="vl-lb-user-name">
                                <strong>{row.displayName || row.username}</strong>
                                {isMe && <span className="vl-lb-me-pill">我</span>}
                              </span>
                              <small className="mono vl-lb-handle">@{row.username}</small>
                            </div>
                          </td>
                          <td data-label="Lean 编译">
                            {row.leanJobCount > 0 ? (
                              <div className="vl-lb-metric-cell mono">
                                <strong>{durationMs(row.leanDurationMs)}</strong>
                                <small>{row.leanJobCount.toLocaleString()} 次</small>
                              </div>
                            ) : <span className="muted">—</span>}
                          </td>
                          <td data-label="Agent 沙箱">
                            {row.sandboxRoundCount > 0 ? (
                              <div className="vl-lb-metric-cell mono">
                                <strong>{durationMs(row.sandboxDurationMs)}</strong>
                                <small>{row.sandboxRoundCount.toLocaleString()} 轮</small>
                              </div>
                            ) : <span className="muted">—</span>}
                          </td>
                          <td data-label="算力构成" className="vl-lb-comp-cell">
                            <CompositionBar
                              segments={segs}
                              total={row.totalDurationMs}
                              heading="算力构成"
                              ariaLabel={`${row.displayName || row.username} 算力构成`}
                              formatValue={durationMs}
                            />
                          </td>
                          <td data-label="总算力时长" className="mono" style={{ whiteSpace: "nowrap" }}>
                            <strong>{durationMs(row.totalDurationMs)}</strong>
                          </td>
                        </tr>
                      );
                    })}
                  </tbody>
                </table>
              </div>
            ) : (
              <div className="vl-lb-empty is-compact">
                <p>未找到匹配「{searchQuery}」的节点主。</p>
                <button type="button" className="vl-btn sm" onClick={() => setSearchQuery("")}>清空筛选</button>
              </div>
            )}
          </>
        )
      ) : null}

      <ContributorDossierDrawer
        entry={selectedUser}
        totalCompleted={taskSummary.totalCompleted}
        scopeLabel={effectiveScope === "all" ? "全平台范围" : `项目 ${data?.projectId || selectedProject}`}
        taskData={taskData}
        taskPage={taskPage}
        taskLoading={taskLoading}
        taskError={taskError}
        effectiveScope={effectiveScope}
        onPageChange={setTaskPage}
        onClose={() => setSelectedUser(null)}
        onSelectCard={onSelect}
      />
    </section>
  );
}
