import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { createPortal } from "react-dom";
import { Search, X } from "lucide-react";
import { ApiError, apiFetch } from "./api";
import { CARD_KIND_LABELS } from "./domain";
import { compactDateTime, compactDuration, durationMs, errorMessage, fmtShare, formatDateTime, matchesQuery } from "./format";
import { MetricPopover, PaginationBar, SegmentedBar, SortTh, TableSkeletonRows, VlSelect } from "./FormControls";
import { toggleSortState, type SortDir } from "./hooks";
import type { ComputeLeaderboardEntry, ComputeLeaderboardResponse, LeaderboardEntry, LeaderboardResponse, LeaderboardTaskItem, ProjectSummary, Slice, UserProfile } from "./schema";
import { SlideOverDrawer } from "./SlideOverDrawer";
import { useSseResource } from "./useSseEvents";

type LeaderboardTab = "tasks" | "compute";
type TaskSortKey = "rank" | "completed" | "avg" | "total" | "recent";
type ComputeSortKey = "rank" | "total" | "lean" | "sandbox";

interface CompositionSegment { key: string; label: string; value: number; color: string; meta?: string; }

const PAGE_SIZE = 20;
const AUTO_REFRESH_MS = 15_000;
const DELTA_TTL_MS = 2_600;
const LEADERBOARD_EVENTS = ["project_changed"] as const;
const COMPUTE_EVENTS = ["jobs_changed", "workers_changed", "agent_runs_changed"] as const;
const LEADERBOARD_TABS: readonly { value: LeaderboardTab; label: string }[] = [{ value: "tasks", label: "任务贡献" }, { value: "compute", label: "算力贡献" }];

export interface LeaderboardDelta { delta: number; rankUp: number; isNew: boolean; }

const prefersReducedMotion = () =>
  typeof window !== "undefined" && typeof window.matchMedia === "function" && window.matchMedia("(prefers-reduced-motion: reduce)").matches;

export function diffLeaderboardMetrics(
  prev: readonly { userId: number; rank: number; metric: number }[],
  next: readonly { userId: number; rank: number; metric: number }[],
): Record<number, LeaderboardDelta> {
  if (!prev.length) return {};
  const prevMap = new Map(prev.map(r => [r.userId, r]));
  const out: Record<number, LeaderboardDelta> = {};
  for (const row of next) {
    const old = prevMap.get(row.userId);
    if (!old) { out[row.userId] = { delta: row.metric, rankUp: 0, isNew: true }; continue; }
    const delta = Math.max(0, row.metric - old.metric);
    const rankUp = Math.max(0, old.rank - row.rank);
    if (delta > 0 || rankUp > 0) out[row.userId] = { delta, rankUp, isNew: false };
  }
  return out;
}

function useAnimatedNumber(target: number, durationMs = 380): number {
  const [val, setVal] = useState(target);
  const fromRef = useRef(target);
  useEffect(() => {
    const from = fromRef.current;
    if (from === target) return;
    if (prefersReducedMotion()) { fromRef.current = target; setVal(target); return; }
    let raf = 0;
    const start = performance.now();
    const tick = (now: number) => {
      const t = Math.min(1, (now - start) / durationMs);
      setVal(Math.round(from + (target - from) * (1 - (1 - t) ** 3)));
      if (t < 1) raf = requestAnimationFrame(tick);
      else fromRef.current = target;
    };
    raf = requestAnimationFrame(tick);
    return () => { cancelAnimationFrame(raf); fromRef.current = target; };
  }, [target, durationMs]);
  return val;
}

function AnimatedInt({ value }: { value: number }) {
  return <>{useAnimatedNumber(value).toLocaleString()}</>;
}

// Guofeng Mineral Palette aligned with ComputeGridView (--vl-m-* tokens).
const KIND_META: readonly { key: string; label: string; color: string }[] = [
  { key: "PROOF", label: CARD_KIND_LABELS.PROOF, color: "var(--vl-m-jade)" },
  { key: "SPEC", label: CARD_KIND_LABELS.SPEC, color: "var(--vl-m-ochre)" },
  { key: "MILESTONE", label: CARD_KIND_LABELS.MILESTONE, color: "var(--vl-m-celadon)" },
  { key: "MAINTENANCE", label: CARD_KIND_LABELS.MAINTENANCE, color: "var(--vl-m-plum)" },
  { key: "TERMINAL", label: CARD_KIND_LABELS.TERMINAL, color: "var(--vl-m-cinnabar)" },
  { key: "GENESIS", label: CARD_KIND_LABELS.GENESIS, color: "var(--lb-indigo)" },
];
const KIND_COLOR_MAP = new Map(KIND_META.map(k => [k.key, k.color]));
const COMPUTE_META = [{ key: "lean", label: "Lean 编译", color: "var(--vl-m-jade)" }, { key: "sandbox", label: "Agent 沙箱", color: "var(--vl-m-celadon)" }] as const;
const [COMPUTE_LEAN_META, COMPUTE_SANDBOX_META] = COMPUTE_META;

const padRank = (rank: number) => String(rank).padStart(2, "0");

const rankBadgeClass = (rank: number) => `vlm-stamp vlm-mono vl-lb-rank${rank === 1 ? " is-first" : rank === 2 ? " is-second" : rank === 3 ? " is-third" : ""}`;

function buildKindSegments(kindCounts: Record<string, number> | undefined): CompositionSegment[] {
  if (!kindCounts) return [];
  const known = KIND_META.map(m => ({ key: m.key, label: m.label, value: kindCounts[m.key] || 0, color: m.color })).filter(s => s.value > 0);
  const extras = Object.entries(kindCounts)
    .filter(([k, v]) => v > 0 && !KIND_COLOR_MAP.has(k))
    .map(([k, v]) => ({ key: k, label: CARD_KIND_LABELS[k] || k, value: v, color: "var(--vl-m-muted)" }));
  return [...known, ...extras].sort((a, b) => b.value - a.value);
}

function buildComputeSegments(row: ComputeLeaderboardEntry): CompositionSegment[] {
  return [
    { key: COMPUTE_LEAN_META.key, label: COMPUTE_LEAN_META.label, value: row.leanDurationMs, color: COMPUTE_LEAN_META.color, meta: `${row.leanJobCount.toLocaleString()} 次` },
    { key: COMPUTE_SANDBOX_META.key, label: COMPUTE_SANDBOX_META.label, value: row.sandboxDurationMs, color: COMPUTE_SANDBOX_META.color, meta: `${row.sandboxRoundCount.toLocaleString()} 轮` },
  ].filter(s => s.value > 0);
}

interface PopoverPos { left: number; top: number; placement: "above" | "below"; }

function CompositionBar({ segments, total, heading, size = "sm", ariaLabel, formatValue = v => v.toLocaleString(), interactive = true }: { segments: readonly CompositionSegment[]; total: number; heading: string; size?: "sm" | "md"; ariaLabel: string; formatValue?: (value: number) => string; interactive?: boolean; }) {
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
    const placement: "above" | "below" = spaceAbove >= estHeight + 14 || spaceAbove > window.innerHeight - rect.bottom ? "above" : "below";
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
  const a11ySummary = segments.length ? segments.map(s => `${s.label} ${formatValue(s.value)} (${fmtShare(s.value, safeTotal)})`).join("，") : "暂无构成数据";
  return (
    <div
      ref={barRef}
      className={`vl-lb-comp-hit${interactive && segments.length ? " is-hoverable" : ""}`}
      tabIndex={interactive && segments.length ? 0 : undefined}
      aria-label={`${ariaLabel}：${a11ySummary}`}
      onMouseEnter={openPopover}
      onMouseLeave={closePopover}
      onFocus={openPopover}
      onBlur={closePopover}>
      <SegmentedBar segments={segments} total={safeTotal} className={`vl-lb-comp-bar${size === "md" ? " is-md" : ""}`} segmentClassName="vl-lb-comp-seg" ariaHidden />
      {pos &&
        typeof document !== "undefined" &&
        createPortal(
          <MetricPopover
            className={`vl-lb-popover is-${pos.placement}`}
            headClassName="vl-lb-popover-head"
            rowClassName="vl-lb-popover-row"
            swatchClassName="vl-lb-swatch"
            style={{ left: pos.left, top: pos.top }}
            title={heading}
            badge={formatValue(safeTotal)}
            rows={segments.map(s => ({
              key: s.key,
              label: s.label,
              swatch: s.color,
              meta: s.meta,
              value: (
                <span className="vlm-row vlm-gap-sm vl-lb-popover-val">
                  <span>{formatValue(s.value)}</span>
                  <small>{fmtShare(s.value, safeTotal)}</small>
                </span>
              ),
            }))}
          />,
          document.body
        )}
    </div>
  );
}

function ContributorDossierDrawer({ entry, totalCompleted, scopeLabel, taskData, taskPage, taskLoading, taskError, effectiveScope, onPageChange, onClose, onSelectCard }: {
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
      headerLeft={
        entry ? (
          <div className="vlm-stack vlm-gap-xs">
            <div className="vlm-row">
              <span className={rankBadgeClass(entry.rank)}>{padRank(entry.rank)}</span>
              <h2 className="dossier-title vlm-trunc">{entry.displayName || entry.username}</h2>
            </div>
            <div className="vl-lb-drawer-sub vlm-mono">
              @{entry.username} · {scopeLabel}
            </div>
          </div>
        ) : null
      }
      headerExtra={
        entry ? (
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
        ) : null
      }>
      {entry && (
        <>
          <div className="dossier-body vl-lb-drawer-body">
            {segments.length > 0 && (
              <div className="vlm-stack vlm-gap-md vl-lb-drawer-comp">
                <div className="vlm-row-between vlm-row-wrap vl-lb-drawer-head-row">
                  <span>卡型构成</span>
                  <span className="vlm-mono muted">{entry.completedCount.toLocaleString()} 项</span>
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
                <div className="vlm-row-wrap vl-lb-legend">
                  {segments.map(s => (
                    <span key={s.key} className="vlm-row vlm-gap-sm vl-lb-legend-item">
                      <span className="vl-lb-swatch" style={{ background: s.color }} />
                      <span>{s.label}</span>
                      <strong className="vlm-mono">{s.value.toLocaleString()}</strong>
                    </span>
                  ))}
                </div>
              </div>
            )}

            <div className="vlm-row-between vlm-row-wrap vl-lb-drawer-head-row">
              <span>已完成卡片</span>
              <span className="vlm-mono muted">
                {totalItems.toLocaleString()} 项{entry.lastCompletedAt ? ` · 最近 ${compactDateTime(entry.lastCompletedAt)}` : ""}
              </span>
            </div>

            {taskError && (
              <p className="vl-error" role="alert" style={{ margin: 0 }}>{taskError}</p>
            )}

            {taskLoading ? (
              <div className="vl-lb-table-wrap" role="status" aria-label="正在加载协作者任务明细">
                <table className="vlm-table vl-lb-table vl-lb-drawer-table">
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
                    <TableSkeletonRows rows={6} widths={effectiveScope === "all" ? [72, 128, 180, 48, 64, 88] : [136, 200, 48, 64, 88]} />
                  </tbody>
                </table>
              </div>
            ) : taskData && taskData.list.length > 0 ? (
              <div className="vl-lb-table-wrap vl-resp-table-wrap">
                <table className="vlm-table vl-lb-table vl-resp-table vl-lb-drawer-table">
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
                      const dotColor = KIND_COLOR_MAP.get(item.kind) || "var(--vl-m-muted)";
                      return (
                        <tr
                          key={`${item.projectId}:${item.cardCode}`}
                          className="vl-lb-row-clickable"
                          onClick={() => {
                            onClose();
                            onSelectCard(item.cardCode, item.projectId);
                          }}>
                          {effectiveScope === "all" && (
                            <td data-label="项目">
                              <span className="vlm-trunc vlm-mono vl-lb-proj-text" title={item.projectId}>{item.projectId}</span>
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
                              }}>
                              <code>{item.cardCode}</code>
                            </button>
                          </td>
                          <td data-label="标题" title={item.title}>
                            <span className="leaderboard-title-clamp">{item.title}</span>
                          </td>
                          <td data-label="类型">
                            <span className="vlm-row vlm-gap-sm vl-lb-kind-dot-label">
                              <span className="vl-lb-swatch" style={{ background: dotColor }} />
                              <span>{CARD_KIND_LABELS[item.kind] || item.kind}</span>
                            </span>
                          </td>
                          <td data-label="耗时" className="vlm-mono" style={{ whiteSpace: "nowrap" }}>{item.durationMs != null ? compactDuration(item.durationMs < 1000 && item.durationMs > 0 ? 1 : item.durationMs / 1000) : "—"}</td>
                          <td data-label="完成时间">
                            <span className="vl-lb-time vlm-mono" title={formatDateTime(item.completedAt)}>{compactDateTime(item.completedAt)}</span>
                          </td>
                        </tr>
                      );
                    })}
                  </tbody>
                </table>
              </div>
            ) : (
              !taskError && (
                <div className="vlm-empty vl-lb-empty">
                  <p>该范围下暂无已完成卡片。</p>
                </div>
              )
            )}
          </div>
          {totalItems > PAGE_SIZE && (
            <div className="vl-lb-drawer-foot">
              <PaginationBar page={taskPage} totalPages={totalPages} total={totalItems} unit="项" disabled={taskLoading} onPageChange={onPageChange} style={{ width: "100%", marginTop: 0 }} />
            </div>
          )}
        </>
      )}
    </SlideOverDrawer>
  );
}

export function Leaderboard({ projects, user = null, refreshKey, authVersion = 0, onSelect }: { projects: ProjectSummary[]; user?: UserProfile | null; refreshKey: number; authVersion?: number; onSelect: (cardCode: string, projectId?: string) => void; }) {
  const [tab, setTab] = useState<LeaderboardTab>("tasks");
  const [selectedProject, setSelectedProject] = useState<string>("");
  const [searchQuery, setSearchQuery] = useState("");
  const [taskSort, setTaskSort] = useState<{ key: TaskSortKey; dir: SortDir }>({ key: "rank", dir: "asc" });
  const [computeSort, setComputeSort] = useState<{ key: ComputeSortKey; dir: SortDir }>({ key: "rank", dir: "asc" });
  const [selectedUser, setSelectedUser] = useState<LeaderboardEntry | null>(null);
  const [taskPage, setTaskPage] = useState(1);
  const [taskData, setTaskData] = useState<Slice<LeaderboardTaskItem> | null>(null);
  const [taskLoading, setTaskLoading] = useState(false);
  const [taskError, setTaskError] = useState("");
  const effectiveScope: "project" | "all" = selectedProject ? "project" : "all";
  const scopeKey = `${tab}:${tab === "tasks" ? selectedProject : "all"}`;
  const selectUserTasks = (entry: LeaderboardEntry | null) => {
    setSelectedUser(entry);
    setTaskPage(1);
    setTaskData(null);
    setTaskError("");
  };
  useEffect(() => { selectUserTasks(null); }, [selectedProject, tab]);
  const leaderboardUrl = useMemo(() => {
    const qs = new URLSearchParams({ scope: effectiveScope });
    if (effectiveScope === "project" && selectedProject) qs.set("projectId", selectedProject);
    return `/api/leaderboard?${qs}`;
  }, [effectiveScope, selectedProject]);
  const {
    data: rawData,
    dataUrl,
    error: taskListError,
    connection: taskConnection,
    refresh: refreshTasks,
  } = useSseResource<LeaderboardResponse>({
    url: leaderboardUrl,
    events: LEADERBOARD_EVENTS,
    projectId: effectiveScope === "project" ? selectedProject : undefined,
    authVersion,
    enabled: tab === "tasks",
    errorMessage: "查询协作者排行榜失败",
  });
  const data = dataUrl === leaderboardUrl ? rawData : undefined;
  const {
    data: computeData,
    error: computeError,
    connection: computeConnection,
    refresh: refreshCompute,
  } = useSseResource<ComputeLeaderboardResponse>({
    url: "/api/leaderboard/compute",
    events: COMPUTE_EVENTS,
    authVersion,
    enabled: tab === "compute",
    errorMessage: "查询算力贡献排行榜失败",
  });
  const activeError = tab === "tasks" ? taskListError : computeError;
  const activeConnection = tab === "tasks" ? taskConnection : computeConnection;
  const activeHasData = tab === "tasks" ? Boolean(data) : Boolean(computeData);
  const activeRefresh = tab === "tasks" ? refreshTasks : refreshCompute;
  const prevRefreshKeyRef = useRef(refreshKey);
  useEffect(() => { if (prevRefreshKeyRef.current !== refreshKey) { prevRefreshKeyRef.current = refreshKey; void activeRefresh(true); } }, [refreshKey, activeRefresh]);
  useEffect(() => {
    const id = window.setInterval(() => { if (!document.hidden) void activeRefresh(false); }, AUTO_REFRESH_MS);
    return () => window.clearInterval(id);
  }, [activeRefresh]);

  const activeSnapshot = useMemo(() => {
    if (tab === "tasks" && data) {
      return { total: data.totalCompleted, rows: data.entries.map(e => ({ userId: e.userId, rank: e.rank, metric: e.completedCount })) };
    }
    if (tab === "compute" && computeData) {
      return { total: computeData.entries.reduce((s, e) => s + e.totalDurationMs, 0), rows: computeData.entries.map(e => ({ userId: e.userId, rank: e.rank, metric: e.totalDurationMs })) };
    }
    return null;
  }, [tab, data, computeData]);
  const prevSnapshotRef = useRef<{ scope: string; total: number; rows: { userId: number; rank: number; metric: number }[] } | null>(null);
  const fxSeqRef = useRef(0);
  const fxTimerRef = useRef<number | null>(null);
  const tbodyRef = useRef<HTMLTableSectionElement>(null);
  const prevTopsRef = useRef<{ scope: string; tops: Map<string, number> } | null>(null);
  const [liveFx, setLiveFx] = useState<{ seq: number; scope: string; totalDelta: number; rows: Record<number, LeaderboardDelta> }>({ seq: 0, scope: "", totalDelta: 0, rows: {} });
  useEffect(() => {
    if (!activeSnapshot) {
      if (prevSnapshotRef.current && prevSnapshotRef.current.scope !== scopeKey) prevSnapshotRef.current = null;
      return;
    }
    const prev = prevSnapshotRef.current;
    prevSnapshotRef.current = { scope: scopeKey, ...activeSnapshot };
    if (!prev || prev.scope !== scopeKey) {
      setLiveFx(cur => (cur.scope ? { seq: cur.seq, scope: "", totalDelta: 0, rows: {} } : cur));
      return;
    }
    const rows = diffLeaderboardMetrics(prev.rows, activeSnapshot.rows);
    const totalDelta = Math.max(0, activeSnapshot.total - prev.total);
    if (!totalDelta && !Object.keys(rows).length) return;
    const seq = ++fxSeqRef.current;
    setLiveFx({ seq, scope: scopeKey, totalDelta, rows });
    if (fxTimerRef.current != null) window.clearTimeout(fxTimerRef.current);
    fxTimerRef.current = window.setTimeout(() => {
      fxTimerRef.current = null;
      if (fxSeqRef.current === seq) setLiveFx({ seq, scope: "", totalDelta: 0, rows: {} });
    }, DELTA_TTL_MS);
  }, [activeSnapshot, scopeKey]);
  useEffect(() => () => { if (fxTimerRef.current != null) window.clearTimeout(fxTimerRef.current); }, []);
  const scopedFx = liveFx.scope === scopeKey ? liveFx : null;
  useEffect(() => {
    if (!selectedUser) return;
    const targetUser = selectedUser;
    let active = true;
    setTaskLoading(true);
    setTaskError("");
    async function loadTasks() {
      try {
        const qs = new URLSearchParams({ scope: effectiveScope, begin: String((taskPage - 1) * PAGE_SIZE), count: String(PAGE_SIZE) });
        if (effectiveScope === "project" && selectedProject) qs.set("projectId", selectedProject);
        const resp = await apiFetch<Slice<LeaderboardTaskItem>>(`/api/leaderboard/${targetUser.userId}/tasks?${qs}`, { cache: "no-store" });
        if (!active) return;
        setTaskData(resp);
      } catch (cause) {
        if (!active) return;
        if (cause instanceof ApiError && cause.status === 401) setTaskData(null);
        setTaskError(errorMessage(cause) || "加载用户任务明细失败");
      } finally { if (active) setTaskLoading(false); }
    }
    void loadTasks();
    return () => { active = false; };
  }, [selectedUser, taskPage, effectiveScope, selectedProject, refreshKey, authVersion]);
  const normalizedQuery = searchQuery.trim().toLowerCase();
  const taskSummary = useMemo(() => {
    const entries = data?.entries || [];
    const totalCompleted = data?.totalCompleted || 0;
    const timedCount = entries.reduce((s, e) => s + e.timedCount, 0);
    const totalTimedMs = entries.reduce((s, e) => s + e.totalDurationMs, 0);
    const top3Completed = entries.slice(0, 3).reduce((s, e) => s + e.completedCount, 0);
    const myEntry = user ? (entries.find(e => e.userId === user.id) ?? null) : null;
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
      (a, e) => ({ lj: a.lj + e.leanJobCount, ld: a.ld + e.leanDurationMs, sr: a.sr + e.sandboxRoundCount, sd: a.sd + e.sandboxDurationMs, total: a.total + e.totalDurationMs }),
      { lj: 0, ld: 0, sr: 0, sd: 0, total: 0 }
    );
    const myEntry = user ? (entries.find(e => e.userId === user.id) ?? null) : null;
    return { totals, leanPct: totals.total > 0 ? Math.min(100, (totals.ld / totals.total) * 100) : 0, sandboxPct: totals.total > 0 ? Math.min(100, (totals.sd / totals.total) * 100) : 0, myEntry };
  }, [computeData, user]);
  const filteredTaskEntries = useMemo(() => {
    const list = (data?.entries || []).filter(row => matchesQuery(normalizedQuery, row.displayName, row.username));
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
    const list = (computeData?.entries || []).filter(row => matchesQuery(normalizedQuery, row.displayName, row.username));
    const mul = computeSort.dir === "asc" ? 1 : -1;
    return [...list].sort((a, b) => {
      if (computeSort.key === "rank") return (a.rank - b.rank) * mul || b.totalDurationMs - a.totalDurationMs;
      if (computeSort.key === "lean") return (a.leanDurationMs - b.leanDurationMs) * mul || a.rank - b.rank;
      if (computeSort.key === "sandbox") return (a.sandboxDurationMs - b.sandboxDurationMs) * mul || a.rank - b.rank;
      return (a.totalDurationMs - b.totalDurationMs) * mul || a.rank - b.rank;
    });
  }, [computeData, normalizedQuery, computeSort]);
  const toggleTaskSort = (key: TaskSortKey) => setTaskSort(cur => toggleSortState(cur, key, key === "rank" || key === "avg" ? "asc" : "desc"));
  const toggleComputeSort = (key: ComputeSortKey) => setComputeSort(cur => toggleSortState(cur, key, key === "rank" ? "asc" : "desc"));
  const orderKey = tab === "tasks"
    ? filteredTaskEntries.map(r => r.userId).join(",")
    : filteredComputeEntries.map(r => r.userId).join(",");
  useLayoutEffect(() => {
    const tbody = tbodyRef.current;
    if (!tbody) { prevTopsRef.current = null; return; }
    const nextTops = new Map<string, number>();
    const trs = tbody.querySelectorAll<HTMLTableRowElement>("tr[data-uid]");
    trs.forEach(tr => { if (tr.dataset.uid) nextTops.set(tr.dataset.uid, tr.getBoundingClientRect().top); });
    const prev = prevTopsRef.current;
    prevTopsRef.current = { scope: scopeKey, tops: nextTops };
    if (!prev || prev.scope !== scopeKey || prefersReducedMotion()) return;
    trs.forEach(tr => {
      const uid = tr.dataset.uid;
      const oldTop = uid ? prev.tops.get(uid) : undefined;
      if (oldTop == null) return;
      const dy = oldTop - nextTops.get(uid!)!;
      if (Math.abs(dy) <= 1) return;
      tr.style.transition = "none";
      tr.style.transform = `translateY(${dy}px)`;
      requestAnimationFrame(() => {
        tr.style.transition = "transform 400ms cubic-bezier(0.22, 1, 0.36, 1)";
        tr.style.transform = "translateY(0)";
        tr.addEventListener("transitionend", () => { tr.style.transition = ""; tr.style.transform = ""; }, { once: true });
      });
    });
  }, [scopeKey, orderKey]);
  const scopeLabel = effectiveScope === "all" ? "全部项目" : data?.projectTitle ? `${data.projectId} · ${data.projectTitle}` : selectedProject;
  const renderLegendBar = (items: readonly { key: string; label: string; color: string }[]) => (
    <div className="vlm-row-wrap vl-lb-legend-bar">
      <div className="vlm-row-wrap vl-lb-legend">
        {items.map(k => (
          <span key={k.key} className="vlm-row vlm-gap-sm vl-lb-legend-item">
            <span className="vl-lb-swatch" style={{ background: k.color }} />
            <span>{k.label}</span>
          </span>
        ))}
      </div>
    </div>
  );
  const renderSearchEmpty = (targetLabel: string) => (
    <div className="vlm-empty vl-lb-empty is-compact">
      <p>
        未找到匹配「{searchQuery}」的{targetLabel}。
      </p>
      <button type="button" className="vlm-btn vlm-btn-sm" onClick={() => setSearchQuery("")}>清空筛选</button>
    </div>
  );
  return (
    <section className="vlm-page vl-lb-root" aria-label="协作者贡献榜">
      {/* Layer 0: Box-free editorial masthead (mirrors ComputeGridView) */}
      <header className="vlm-row-between vlm-row-wrap vl-lb-masthead">
        <div className="vlm-row-wrap vl-lb-masthead-title">
          <h1>贡献榜</h1>
          <span className="vl-lb-masthead-sub vlm-mono">{tab === "tasks" ? scopeLabel : "全平台算力"}</span>
        </div>
        <span className={`vl-lb-live vlm-mono vlm-shrink-0 is-${activeConnection}`} role="status" aria-live="polite">
          <i aria-hidden="true" />
          {activeConnection === "offline" ? "重连中" : "实时同步"}
        </span>
      </header>

      {/* Layer 0: Open hairline ledger + borderless inline underline controls */}
      <div className="vlm-row-between vlm-row-wrap vl-lb-ledger">
        <div className="vlm-row-wrap vl-lb-ledger-stats">
          {!activeHasData && !activeError ? (
            [0, 1, 2].map(i => (
              <div key={i} className="vlm-stack vl-lb-stat">
                <span className="vl-inline-skel" style={{ width: 54, height: 11 }} />
                <span className="vl-inline-skel" style={{ width: 76, height: 19, marginTop: 2 }} />
              </div>
            ))
          ) : tab === "tasks" && data ? (
            <>
              <div className="vlm-stack vl-lb-stat">
                <span className="vlm-row vlm-gap-sm vl-lb-stat-k">已完成卡片</span>
                <span className="vl-lb-stat-v vlm-mono vl-lb-num-row">
                  <AnimatedInt key={scopeKey} value={taskSummary.totalCompleted} />
                  <span className="vl-lb-stat-unit">项</span>
                  {scopedFx && scopedFx.totalDelta > 0 && (
                    <span key={scopedFx.seq} className="vl-lb-delta">+{scopedFx.totalDelta.toLocaleString()}</span>
                  )}
                </span>
                <span className="vl-lb-stat-bar" aria-hidden="true">
                  <i className="is-jade" style={{ width: `${taskSummary.top3Pct}%` }} />
                </span>
              </div>
              <div className="vlm-stack vl-lb-stat">
                <span className="vlm-row vlm-gap-sm vl-lb-stat-k">
                  上榜人数
                  {data.entries.length >= 3 && <span className="vlm-tone-celadon vl-lb-stat-note vlm-mono">前三 {taskSummary.top3Share}</span>}
                </span>
                <span className="vl-lb-stat-v vlm-mono">
                  {data.entries.length.toLocaleString()}
                  <span className="vl-lb-stat-unit">人</span>
                </span>
              </div>
              <div className="vlm-stack vl-lb-stat">
                <span className="vlm-row vlm-gap-sm vl-lb-stat-k">
                  累计计时
                  {taskSummary.avgAllMs != null && <span className="vlm-tone-celadon vl-lb-stat-note vlm-mono">均 {durationMs(taskSummary.avgAllMs)}</span>}
                </span>
                <span className="vl-lb-stat-v vlm-mono">{taskSummary.timedCount > 0 ? durationMs(taskSummary.totalTimedMs) : "—"}</span>
              </div>
              {taskSummary.myEntry && (
                <button type="button" className="vlm-stack vl-lb-stat vl-lb-stat-btn" onClick={() => selectUserTasks(taskSummary.myEntry)}>
                  <span className="vlm-row vlm-gap-sm vl-lb-stat-k">
                    我的席位
                    <span className="vlm-tone-celadon vl-lb-stat-note vlm-mono">{fmtShare(taskSummary.myEntry.completedCount, taskSummary.totalCompleted)}</span>
                  </span>
                  <span className="vl-lb-stat-v vlm-mono">
                    #{padRank(taskSummary.myEntry.rank)}
                    <span className="vl-lb-stat-unit">{taskSummary.myEntry.completedCount.toLocaleString()} 项</span>
                  </span>
                </button>
              )}
            </>
          ) : computeData ? (
            <>
              <div className="vlm-stack vl-lb-stat">
                <span className="vlm-row vlm-gap-sm vl-lb-stat-k">总算力时长</span>
                <span className="vl-lb-stat-v vlm-mono vl-lb-num-row">
                  {durationMs(computeSummary.totals.total)}
                  <span className="vl-lb-stat-unit">{computeData.entries.length} 人</span>
                  {scopedFx && scopedFx.totalDelta > 0 && (
                    <span key={scopedFx.seq} className="vl-lb-delta">+{durationMs(scopedFx.totalDelta)}</span>
                  )}
                </span>
              </div>
              <div className="vlm-stack vl-lb-stat">
                <span className="vlm-row vlm-gap-sm vl-lb-stat-k">
                  Lean 编译
                  <span className="vlm-tone-celadon vl-lb-stat-note vlm-mono">{fmtShare(computeSummary.totals.ld, computeSummary.totals.total)}</span>
                </span>
                <span className="vl-lb-stat-v vlm-mono">
                  {durationMs(computeSummary.totals.ld)}
                  <span className="vl-lb-stat-unit">{computeSummary.totals.lj.toLocaleString()} 次</span>
                </span>
                <span className="vl-lb-stat-bar" aria-hidden="true">
                  <i className="is-jade" style={{ width: `${computeSummary.leanPct}%` }} />
                </span>
              </div>
              <div className="vlm-stack vl-lb-stat">
                <span className="vlm-row vlm-gap-sm vl-lb-stat-k">
                  Agent 沙箱
                  <span className="vlm-tone-celadon vl-lb-stat-note vlm-mono">{fmtShare(computeSummary.totals.sd, computeSummary.totals.total)}</span>
                </span>
                <span className="vl-lb-stat-v vlm-mono">
                  {durationMs(computeSummary.totals.sd)}
                  <span className="vl-lb-stat-unit">{computeSummary.totals.sr.toLocaleString()} 轮</span>
                </span>
                <span className="vl-lb-stat-bar" aria-hidden="true">
                  <i className="is-celadon" style={{ width: `${computeSummary.sandboxPct}%` }} />
                </span>
              </div>
              {computeSummary.myEntry && (
                <div className="vlm-stack vl-lb-stat">
                  <span className="vlm-row vlm-gap-sm vl-lb-stat-k">
                    我的席位
                    <span className="vlm-tone-celadon vl-lb-stat-note vlm-mono">{fmtShare(computeSummary.myEntry.totalDurationMs, computeSummary.totals.total)}</span>
                  </span>
                  <span className="vl-lb-stat-v vlm-mono">#{padRank(computeSummary.myEntry.rank)}</span>
                </div>
              )}
            </>
          ) : null}
        </div>

        <div className="vlm-row-wrap vl-lb-ledger-controls">
          <div className="vlm-utabs vl-lb-tabs" role="tablist" aria-label="切换贡献榜维度">
            {LEADERBOARD_TABS.map(item => (
              <button
                key={item.value}
                type="button"
                role="tab"
                aria-selected={tab === item.value}
                className={`vlm-utab vl-lb-tab${tab === item.value ? " is-active" : ""}`}
                onClick={() => setTab(item.value)}>
                {item.label}
              </button>
            ))}
          </div>

          {tab === "tasks" && (
            <>
              <span className="vlm-masthead-sep vl-lb-ctrl-sep" aria-hidden="true" />
              <VlSelect
                className="vl-lb-inline-select"
                size="sm"
                ariaLabel="选择统计项目范围"
                value={selectedProject}
                options={[{ value: "", label: "全部项目" }, ...projects.map(p => ({ value: p.id, label: p.id }))]}
                onChange={setSelectedProject}
              />
            </>
          )}

          <span className="vlm-masthead-sep vl-lb-ctrl-sep" aria-hidden="true" />

          <label className="vlm-row vlm-gap-sm vl-lb-inline-search">
            <Search size={13} className="vlm-shrink-0" aria-hidden="true" />
            <input type="text" value={searchQuery} onChange={e => setSearchQuery(e.target.value)} placeholder="筛选协作者…" aria-label="筛选协作者" />
            {searchQuery && (
              <button type="button" className="vlm-btn vlm-btn-ghost vl-lb-search-clear" aria-label="清空筛选" onClick={() => setSearchQuery("")}>
                <X size={12} />
              </button>
            )}
          </label>
        </div>
      </div>

      {activeError && (
        <div className="vl-error vlm-row-between vlm-row-wrap vlm-gap-md" role="alert">
          <span>
            {activeError}
            {activeHasData ? "（保留上次结果）" : ""}
          </span>
          <button type="button" className="vlm-btn vlm-btn-sm" onClick={() => void activeRefresh(true)}>重试</button>
        </div>
      )}

      {!activeHasData ? (
        !activeError && (
          <div className="vl-lb-table-wrap" role="status" aria-label={tab === "tasks" ? "正在加载贡献榜" : "正在加载算力贡献榜"}>
            <table className="vlm-table vl-lb-table">
              <tbody>
                <TableSkeletonRows rows={6} widths={[32, 136, 72, 160, 72, 84, 96]} />
              </tbody>
            </table>
          </div>
        )
      ) : tab === "tasks" && data ? (
        data.entries.length === 0 ? (
          <div className="vlm-empty vl-lb-empty">
            <strong>暂无已归属的完成卡片</strong>
            <p>完成验收并归档首张任务卡后，协作者贡献将在此实时呈列。</p>
          </div>
        ) : (
          <>
            {renderLegendBar(taskSummary.presentKinds)}

            {filteredTaskEntries.length > 0 ? (
              <div className="vl-lb-table-wrap vl-resp-table-wrap">
                <table className="vlm-table vl-lb-table vl-resp-table">
                  <thead>
                    <tr>
                      <SortTh sort={taskSort} col="rank" label="排名" glyphClassName="vl-lb-sort-glyph" onToggle={toggleTaskSort} />
                      <th>协作者</th>
                      <SortTh sort={taskSort} col="completed" label="完成卡" glyphClassName="vl-lb-sort-glyph" onToggle={toggleTaskSort} />
                      <th className="vl-lb-comp-col">卡型构成</th>
                      <SortTh sort={taskSort} col="avg" label="平均耗时" glyphClassName="vl-lb-sort-glyph" onToggle={toggleTaskSort} />
                      <SortTh sort={taskSort} col="total" label="累计耗时" glyphClassName="vl-lb-sort-glyph" onToggle={toggleTaskSort} />
                      <SortTh sort={taskSort} col="recent" label="最近完成" glyphClassName="vl-lb-sort-glyph" onToggle={toggleTaskSort} />
                    </tr>
                  </thead>
                  <tbody ref={tbodyRef}>
                    {filteredTaskEntries.map(row => {
                      const isMe = Boolean(user && row.userId === user.id);
                      const fx = scopedFx?.rows[row.userId];
                      const segs = buildKindSegments(row.kindCounts);
                      return (
                        <tr
                          key={row.userId}
                          data-uid={row.userId}
                          className={`vl-lb-row-clickable${isMe ? " is-me" : ""}${fx ? (fx.isNew ? " vl-lb-row-new" : " vl-lb-row-updated") : ""}`}
                          onClick={() => selectUserTasks(row)}>
                          <td data-label="排名">
                            <span className="vl-lb-rank-wrap">
                              <span className={`${rankBadgeClass(row.rank)}${fx && fx.rankUp > 0 ? " is-bump" : ""}`}>{padRank(row.rank)}</span>
                              {fx && fx.rankUp > 0 && <span key={scopedFx!.seq} className="vl-lb-rank-up">↑{fx.rankUp}</span>}
                              {fx?.isNew && <span key={scopedFx!.seq} className="vl-lb-rank-up">新</span>}
                            </span>
                          </td>
                          <td className="vl-resp-primary" data-label="协作者">
                            <button
                              type="button"
                              className="vl-card-title-btn vl-lb-user-btn"
                              onClick={e => {
                                e.stopPropagation();
                                selectUserTasks(row);
                              }}>
                              <span className="vlm-row vlm-gap-sm vl-lb-user-name">
                                <strong>{row.displayName || row.username}</strong>
                                {isMe && <span className="vlm-stamp vlm-tone-cinnabar vl-lb-me-pill">我</span>}
                              </span>
                              <small className="vlm-mono vl-lb-handle">@{row.username}</small>
                            </button>
                          </td>
                          <td data-label="完成卡">
                            <div className="vlm-stack vl-lb-metric-cell vlm-mono">
                              <span className="vl-lb-num-row">
                                <strong><AnimatedInt key={scopeKey} value={row.completedCount} /></strong>
                                {fx && fx.delta > 0 && <span key={scopedFx!.seq} className="vl-lb-delta">+{fx.delta.toLocaleString()}</span>}
                              </span>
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
                          <td data-label="平均耗时" className="vlm-mono" style={{ whiteSpace: "nowrap" }}>{row.avgDurationMs != null ? durationMs(row.avgDurationMs) : "—"}</td>
                          <td data-label="累计耗时">
                            <div className="vlm-stack vl-lb-metric-cell vlm-mono">
                              <span>{row.timedCount > 0 ? durationMs(row.totalDurationMs) : "—"}</span>
                              {row.timedCount < row.completedCount && (
                                <small>
                                  {row.timedCount}/{row.completedCount} 计时
                                </small>
                              )}
                            </div>
                          </td>
                          <td data-label="最近完成">
                            <span className="vl-lb-time vlm-mono" title={formatDateTime(row.lastCompletedAt)}>{compactDateTime(row.lastCompletedAt)}</span>
                          </td>
                        </tr>
                      );
                    })}
                  </tbody>
                </table>
              </div>
            ) : (
              renderSearchEmpty("协作者")
            )}
          </>
        )
      ) : computeData ? (
        computeData.entries.length === 0 ? (
          <div className="vlm-empty vl-lb-empty">
            <strong>暂无已归属的从属节点算力记录</strong>
            <p>绑定外部算力节点完成 Lean 编译或 Agent 沙箱任务后，将在此实时计入。</p>
          </div>
        ) : (
          <>
            {renderLegendBar(COMPUTE_META)}

            {filteredComputeEntries.length > 0 ? (
              <div className="vl-lb-table-wrap vl-resp-table-wrap">
                <table className="vlm-table vl-lb-table vl-resp-table">
                  <thead>
                    <tr>
                      <SortTh sort={computeSort} col="rank" label="排名" glyphClassName="vl-lb-sort-glyph" onToggle={toggleComputeSort} />
                      <th>协作者</th>
                      <SortTh sort={computeSort} col="lean" label="Lean 编译" glyphClassName="vl-lb-sort-glyph" onToggle={toggleComputeSort} />
                      <SortTh sort={computeSort} col="sandbox" label="Agent 沙箱" glyphClassName="vl-lb-sort-glyph" onToggle={toggleComputeSort} />
                      <th className="vl-lb-comp-col">算力构成</th>
                      <SortTh sort={computeSort} col="total" label="总算力时长" glyphClassName="vl-lb-sort-glyph" onToggle={toggleComputeSort} />
                    </tr>
                  </thead>
                  <tbody ref={tbodyRef}>
                    {filteredComputeEntries.map(row => {
                      const isMe = Boolean(user && row.userId === user.id);
                      const fx = scopedFx?.rows[row.userId];
                      const segs = buildComputeSegments(row);
                      return (
                        <tr
                          key={row.userId}
                          data-uid={row.userId}
                          className={`${isMe ? "is-me" : ""}${fx ? (fx.isNew ? " vl-lb-row-new" : " vl-lb-row-updated") : ""}`.trim() || undefined}>
                          <td data-label="排名">
                            <span className="vl-lb-rank-wrap">
                              <span className={`${rankBadgeClass(row.rank)}${fx && fx.rankUp > 0 ? " is-bump" : ""}`}>{padRank(row.rank)}</span>
                              {fx && fx.rankUp > 0 && <span key={scopedFx!.seq} className="vl-lb-rank-up">↑{fx.rankUp}</span>}
                              {fx?.isNew && <span key={scopedFx!.seq} className="vl-lb-rank-up">新</span>}
                            </span>
                          </td>
                          <td className="vl-resp-primary" data-label="协作者">
                            <div className="vlm-stack vl-lb-user-cell">
                              <span className="vlm-row vlm-gap-sm vl-lb-user-name">
                                <strong>{row.displayName || row.username}</strong>
                                {isMe && <span className="vlm-stamp vlm-tone-cinnabar vl-lb-me-pill">我</span>}
                              </span>
                              <small className="vlm-mono vl-lb-handle">@{row.username}</small>
                            </div>
                          </td>
                          <td data-label="Lean 编译">
                            {row.leanJobCount > 0 ? (
                              <div className="vlm-stack vl-lb-metric-cell vlm-mono">
                                <strong>{durationMs(row.leanDurationMs)}</strong>
                                <small>{row.leanJobCount.toLocaleString()} 次</small>
                              </div>
                            ) : (
                              <span className="muted">—</span>
                            )}
                          </td>
                          <td data-label="Agent 沙箱">
                            {row.sandboxRoundCount > 0 ? (
                              <div className="vlm-stack vl-lb-metric-cell vlm-mono">
                                <strong>{durationMs(row.sandboxDurationMs)}</strong>
                                <small>{row.sandboxRoundCount.toLocaleString()} 轮</small>
                              </div>
                            ) : (
                              <span className="muted">—</span>
                            )}
                          </td>
                          <td data-label="算力构成" className="vl-lb-comp-cell">
                            <CompositionBar segments={segs} total={row.totalDurationMs} heading="算力构成" ariaLabel={`${row.displayName || row.username} 算力构成`} formatValue={durationMs} />
                          </td>
                          <td data-label="总算力时长" className="vlm-mono" style={{ whiteSpace: "nowrap" }}>
                            <span className="vl-lb-num-row">
                              <strong>{durationMs(row.totalDurationMs)}</strong>
                              {scopedFx?.rows[row.userId] && scopedFx.rows[row.userId].delta > 0 && (
                                <span key={scopedFx.seq} className="vl-lb-delta">+{durationMs(scopedFx.rows[row.userId].delta)}</span>
                              )}
                            </span>
                          </td>
                        </tr>
                      );
                    })}
                  </tbody>
                </table>
              </div>
            ) : (
              renderSearchEmpty("节点主")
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
