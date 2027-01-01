import { useCallback, useEffect, useMemo, useRef, useState, type Dispatch, type RefObject, type SetStateAction } from "react";
import {
  ArrowLeft,
  BarChart3,
  Bot,
  ChevronDown,
  ChevronLeft,
  ChevronRight,
  ChevronsUpDown,
  Clock,
  History,
  LayoutGrid,
  List,
  Monitor,
  MoreHorizontal,
  Play,
  Plus,
  Search,
  Server,
  SlidersHorizontal,
  User,
  X,
  XCircle,
} from "lucide-react";
import { fetchAgentRunsPage, fetchOperationsHistory } from "../api";
import {
  canCancelJob as canUserCancelJob,
  CARD_KIND_LABELS,
  isActiveJobState,
  isProjectAdmin,
  JOB_PHASE_PROGRESS,
  jobDisplayStateLabel,
  jobKindShortLabel,
  jobStateLabel,
  jobStateTone,
  LAKE_COMPILE_STEP_LABELS,
  patchJobProgressRow,
} from "../domain";
import {
  clockTime,
  computeProgressPercent,
  durationMs,
  errorMessage,
  finishedJobDurationMs,
  formatDateTime,
  formatProgressPercent,
  matchesQuery,
  middleTruncate,
  middleTruncatePath,
} from "../format";
import { SearchInput, VlCheckbox, VlSelect } from "../FormControls";
import { promptCancelJob, promptForceCloseSession, useDismissibleLayer, useKeyedAction, useMediaQuery, useNowSec } from "../hooks";
import { replaceQueryParams } from "../navigation";
import { toast } from "../ToastHost";
import { InlineMathText } from "../RenderedMathView";
import type {
  ActiveClaimRow,
  AgentRunStepSseEvent,
  AgentRunSummary,
  CardKind,
  JobProgressSseEvent,
  OperationsSnapshot,
  OpsJobRow,
  ProjectSummary,
  ReadyCardRow,
  Slice,
  UserProfile,
} from "../schema";
import { useSseEvents, useSseResource } from "../useSseEvents";
import {
  agentRunElapsedSec,
  agentStatusBadge,
  applyAgentRunStep,
  formatAgentStopReason,
  formatTokens,
  isAgentRunActive,
  roundOutcomeMeta,
  totalRunTokens,
  type ResumeAgentTarget,
} from "./AgentRunDrawer";
import {
  CardKindGlyph,
  CardStatusRing,
  formatCompactElapsed,
  formatModelShort,
  inferModelFamily,
  MODEL_FAMILY_LABELS,
  ModelBrandIcon,
  resolveDispatchCardStatus,
  resolveExecutionBandTone,
  type DispatchCardStatusMeta,
  type ModelFamily,
} from "./DispatchCardIcons";
import "./dispatchCenter.css";
import { DispatchJobsView } from "./DispatchJobsView";
import type { JobDrawerView } from "./JobDetailDrawer";
import { MissionAnalyticsTab } from "./MissionAnalyticsTab";

const OPS_EVENTS = ["jobs_changed", "project_changed", "workers_changed", "agent_runs_changed"] as const;
const HISTORY_EVENTS = ["jobs_changed"] as const;
const AGENT_EVENTS = ["agent_runs_changed"] as const;
const FORMAL_JOB_KINDS = new Set(["ACCEPTANCE", "SPLIT_TYPECHECK", "TERMINAL_TYPECHECK", "REFUTATION_CHECK"]);
const HISTORY_PAGE_SIZE = 50;
const AGENT_PAGE_SIZE = 30;
const LONG_RUN_WARN_SEC = 7200;

interface MissionControlViewProps {
  projects: ProjectSummary[];
  user: UserProfile | null;
  authVersion: number;
  activeJobId?: string | null;
  activeSessionId?: string | null;
  onOpenJobDetail: (jobId: string, view?: JobDrawerView, fallbackJob?: OpsJobRow | null) => void;
  onOpenSessionJobs: (claim: ActiveClaimRow) => void;
  onOpenCardDossier: (
    cardCode: string,
    projectId?: string,
    opts?: { tab?: "overview" | "sessions" | "notes"; highlightJobId?: string; highlightSessionId?: string | null },
  ) => void;
  onOpenAgentRun?: (runId: string) => void;
  onLaunchAgent?: (projectId: string, cardCode?: string | null) => void;
  onResumeSession?: (target: ResumeAgentTarget) => void;
}

type DispatchView = "board" | "jobs" | "history" | "analytics";
type SourceFilter = "all" | "managed" | "external";
type StatusFilter = "all" | "accepting" | "diagnostic" | "queued" | "implementing" | "waiting" | "finished_managed";
type SortBy = "status" | "longest" | "newest";
type HistorySubFilter = "all" | "acceptance" | "typecheck" | "diagnostic";
type HistoryStateFilter = "all" | "succeeded" | "failed" | "cancelled";
type HistoryDominoFilter = "all" | "true" | "false";

const SOURCE_FILTER_LABELS: Record<SourceFilter, string> = {
  all: "全部",
  managed: "仅托管",
  external: "仅外部",
};

const STATUS_FILTER_LABELS: Record<StatusFilter, string> = {
  all: "全部",
  accepting: "验收",
  diagnostic: "诊断",
  queued: "排队",
  implementing: "实现中",
  waiting: "等待领卡",
  finished_managed: "已结束托管",
};

const SORT_LABELS: Record<SortBy, string> = {
  status: "编译/验收优先",
  longest: "运行最久",
  newest: "最新开始",
};

type UnifiedClaimItem = {
  kind: "claim";
  key: string;
  claim: ActiveClaimRow;
  activeJobs: OpsJobRow[];
  activeJob: OpsJobRow | null;
  statusMeta: DispatchCardStatusMeta;
  agentRun: AgentRunSummary | undefined;
  rawModel: string | null;
  modelFamily: ModelFamily;
  providerName: string;
  workerNode: string | null;
  workerNodes: string[];
  isManaged: boolean;
  isAccepting: boolean;
  isCompiling: boolean;
  isQueued: boolean;
  isWaiting: false;
  isFinished: false;
  elapsedSec: number | null;
  sortStartedAt: number;
};

type UnifiedAgentItem = {
  kind: "agent";
  key: string;
  agentRun: AgentRunSummary;
  rawModel: string | null;
  modelFamily: ModelFamily;
  providerName: string;
  workerNode: string | null;
  isManaged: true;
  isAccepting: false;
  isCompiling: false;
  isQueued: false;
  isWaiting: boolean;
  isFinished: boolean;
  elapsedSec: number | null;
  sortStartedAt: number;
};

type UnifiedItem = UnifiedClaimItem | UnifiedAgentItem;

function parseEpochSec(iso?: string | null): number {
  if (!iso) return 0;
  const ms = Date.parse(iso);
  return Number.isFinite(ms) ? Math.floor(ms / 1000) : 0;
}

function formatJobStageBreakdown(j: OpsJobRow): string | undefined {
  const parts = (
    [["等待", j.waitMs], ["准备", j.prepareMs], ["构建", j.buildMs], ["审计", j.auditMs]] as const
  )
    .filter(([, v]) => v != null)
    .map(([label, v]) => `${label} ${durationMs(v)}`);
  return parts.length > 0 ? parts.join(" · ") : undefined;
}

function formatCompactCount(n: number): string {
  return n >= 10000 ? `${(n / 1000).toFixed(1)}k` : n.toLocaleString();
}

function DispatchCardsSkeleton({ label }: { label: string }) {
  return (
    <div className="dc-cards-grid" role="status" aria-label={label}>
      {[1, 2, 3, 4, 5, 6].map(i => (
        <div key={i} className="dc-card" aria-hidden="true">
          <div style={{ display: "flex", justifyContent: "space-between", gap: 8 }}>
            <span className="vl-inline-skel" style={{ width: 78, height: 20, borderRadius: 4 }} />
            <span className="vl-inline-skel" style={{ width: 50 }} />
          </div>
          <span className="vl-inline-skel" style={{ width: "36%", height: 11 }} />
          <span className="vl-inline-skel" style={{ width: "74%", height: 15 }} />
          <div style={{ display: "flex", justifyContent: "space-between", gap: 8, paddingTop: 8, borderTop: "1px solid var(--dc-line)" }}>
            <span className="vl-inline-skel" style={{ width: 84 }} />
            <span className="vl-inline-skel" style={{ width: 68 }} />
          </div>
        </div>
      ))}
    </div>
  );
}

function HistoryLedgerSkeleton({ label }: { label: string }) {
  return (
    <div className="dc-hist-ledger" role="status" aria-label={label}>
      {[1, 2, 3, 4, 5, 6].map(i => (
        <div key={i} className="dc-hist-row" aria-hidden="true">
          <div className="dc-hist-id">
            <div className="dc-hist-top">
              <span className="vl-inline-skel" style={{ width: 62, height: 20, borderRadius: 4 }} />
              <span className="vl-inline-skel" style={{ width: 42, height: 20, borderRadius: 4 }} />
              <span className="vl-inline-skel" style={{ width: "48%", height: 14 }} />
            </div>
            <span className="vl-inline-skel" style={{ width: "66%", height: 11 }} />
          </div>
          <div className="dc-hist-mid">
            <span className="vl-inline-skel" style={{ width: "100%", height: 4, borderRadius: 99 }} />
            <span className="vl-inline-skel" style={{ width: "56%", height: 11, marginTop: 6, display: "block" }} />
          </div>
          <div className="dc-hist-right">
            <span className="vl-inline-skel" style={{ width: 92, height: 13 }} />
            <span className="vl-inline-skel" style={{ width: 124, height: 11 }} />
          </div>
        </div>
      ))}
    </div>
  );
}

function computeActiveCardProgress(j: OpsJobRow): { label: string; pct: number | null; countText?: string; fractionText?: string } {
  const ph = (j.phase || "").toLowerCase();
  const hasCounts =
    j.activeStepProgressTotal != null &&
    j.activeStepProgressTotal > 0 &&
    j.activeStepProgressCurrent != null;
  if (j.activeStepLabel) {
    if (hasCounts) {
      const pct = computeProgressPercent(j.activeStepProgressCurrent!, j.activeStepProgressTotal!);
      const frac = `${j.activeStepProgressCurrent!.toLocaleString()} / ${j.activeStepProgressTotal!.toLocaleString()}`;
      return {
        label: j.activeStepLabel,
        pct,
        countText: `${frac} (${formatProgressPercent(pct)})`,
        fractionText: `${frac} · ${formatProgressPercent(pct)}`,
      };
    }
    if (LAKE_COMPILE_STEP_LABELS.has(j.activeStepLabel)) {
      return { label: j.activeStepLabel, pct: 0, countText: "0%", fractionText: "0%" };
    }
    return { label: j.activeStepLabel, pct: null };
  }
  const fallback = JOB_PHASE_PROGRESS[ph];
  if (fallback) {
    return { label: fallback[1], pct: fallback[0], fractionText: formatProgressPercent(fallback[0]) };
  }
  return { label: jobStateLabel(j.state, j.kind), pct: null };
}

function useInfiniteSlice<T extends { id: string }>({
  enabled,
  scopeKey,
  pageSize,
  events,
  authVersion,
  fetchPage,
  errorFallback,
  onAgentRunStep,
}: {
  enabled: boolean;
  scopeKey: string;
  pageSize: number;
  events: readonly string[];
  authVersion: number;
  fetchPage: (begin: number, count: number, signal: AbortSignal) => Promise<Slice<T>>;
  errorFallback: string;
  onAgentRunStep?: (event: AgentRunStepSseEvent) => void;
}) {
  const [items, setItems] = useState<T[]>([]);
  const [totalSize, setTotalSize] = useState<number | null>(null);
  const [hasMore, setHasMore] = useState(false);
  const [initialLoading, setInitialLoading] = useState(false);
  const [loadingMore, setLoadingMore] = useState(false);
  const [error, setError] = useState("");
  const [loadedScope, setLoadedScope] = useState<string | null>(null);

  const sentinelRef = useRef<HTMLDivElement | null>(null);
  const fetchPageRef = useRef(fetchPage);
  fetchPageRef.current = fetchPage;
  const scopeKeyRef = useRef(scopeKey);
  scopeKeyRef.current = scopeKey;
  const loadedScopeRef = useRef<string | null>(null);
  const nextBeginRef = useRef(0);
  const loadingMoreRef = useRef(false);
  const loadMoreAbortRef = useRef<AbortController | null>(null);

  const refreshFirstPage = useCallback(async (signal: AbortSignal) => {
    const scopeAtStart = scopeKeyRef.current;
    if (loadedScopeRef.current !== scopeAtStart) setInitialLoading(true);
    try {
      const slice = await fetchPageRef.current(0, pageSize, signal);
      if (signal.aborted || scopeKeyRef.current !== scopeAtStart) return;
      const rows = slice.list;
      setItems(prev => {
        if (nextBeginRef.current <= pageSize || prev.length === 0) return rows;
        const firstIds = new Set(rows.map(r => r.id));
        return [...rows, ...prev.filter(r => !firstIds.has(r.id))];
      });
      if (nextBeginRef.current < rows.length) nextBeginRef.current = rows.length;
      setTotalSize(slice.totalSize);
      setHasMore(rows.length > 0 && nextBeginRef.current < slice.totalSize);
      setError("");
      loadedScopeRef.current = scopeAtStart;
      setLoadedScope(scopeAtStart);
    } catch (err) {
      if (!signal.aborted && scopeKeyRef.current === scopeAtStart) {
        setError(errorMessage(err) || errorFallback);
      }
    } finally {
      if (scopeKeyRef.current === scopeAtStart) setInitialLoading(false);
    }
  }, [pageSize, errorFallback]);

  const sse = useSseEvents({
    enabled,
    events,
    authVersion,
    onRefresh: refreshFirstPage,
    onAgentRunStep,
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
      const slice = await fetchPageRef.current(reqBegin, pageSize, ac.signal);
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
        setError(errorMessage(err) || errorFallback);
      }
    } finally {
      if (scopeKeyRef.current === scopeAtStart) {
        loadingMoreRef.current = false;
        setLoadingMore(false);
      }
    }
  }, [enabled, hasMore, pageSize, errorFallback]);

  useEffect(() => {
    if (!enabled || !hasMore || error) return;
    const el = sentinelRef.current;
    if (!el || typeof IntersectionObserver === "undefined") return;
    const observer = new IntersectionObserver(
      entries => {
        if (entries.some(e => e.isIntersecting) && !loadingMoreRef.current) {
          void loadMore();
        }
      },
      { root: null, rootMargin: "280px 0px", threshold: 0 },
    );
    observer.observe(el);
    return () => observer.disconnect();
  }, [enabled, hasMore, error, loadMore, items.length]);

  return {
    items,
    setItems,
    totalSize,
    hasMore,
    initialLoading,
    loadingMore,
    error,
    loaded: loadedScope === scopeKey,
    sentinelRef,
    loadMore,
    retry: () => {
      if (items.length === 0) void sse.refresh(true);
      else void loadMore();
    },
  };
}

function InfiniteListFooter({
  sentinelRef,
  loadedCount,
  totalSize,
  hasMore,
  loadingMore,
  error,
  unit,
  onLoadMore,
  onRetry,
}: {
  sentinelRef: RefObject<HTMLDivElement | null>;
  loadedCount: number;
  totalSize: number | null;
  hasMore: boolean;
  loadingMore: boolean;
  error: string;
  unit: string;
  onLoadMore: () => void;
  onRetry: () => void;
}) {
  if (!hasMore && !loadingMore && !error && loadedCount === 0) return null;
  return (
    <div ref={sentinelRef} className="mission-history-footer mono">
      {error ? (
        <>
          <span style={{ color: "var(--danger-text)" }}>加载失败：{error}</span>
          <button type="button" className="vl-btn sm" onClick={onRetry}>
            重试加载
          </button>
        </>
      ) : loadingMore ? (
        <span>
          正在加载更多{unit}…（已加载 {loadedCount.toLocaleString()}
          {totalSize != null ? ` / ${totalSize.toLocaleString()}` : ""} 条）
        </span>
      ) : hasMore ? (
        <>
          <span>
            已加载 {loadedCount.toLocaleString()}
            {totalSize != null ? ` / ${totalSize.toLocaleString()}` : ""} 条
          </span>
          <button type="button" className="vl-btn sm" onClick={onLoadMore}>
            加载更多
          </button>
        </>
      ) : loadedCount > 0 ? (
        <span>已加载全部 {(totalSize ?? loadedCount).toLocaleString()} 条{unit}</span>
      ) : null}
    </div>
  );
}

export function MissionControlView({
  projects,
  user,
  authVersion,
  activeJobId = null,
  activeSessionId = null,
  onOpenJobDetail,
  onOpenSessionJobs,
  onOpenCardDossier,
  onOpenAgentRun,
  onLaunchAgent,
  onResumeSession,
}: MissionControlViewProps) {
  const initQs = useMemo(() => new URLSearchParams(location.search), []);
  const initialAgentsLink = initQs.get("mfilter") === "agents";

  const [view, setView] = useState<DispatchView>(() => {
    if (initQs.get("mtab") === "analytics") return "analytics";
    if (initQs.get("mfilter") === "history") return "history";
    if (initQs.get("mfilter") === "jobs") return "jobs";
    return "board";
  });
  const [denseCards, setDenseCards] = useState(false);

  // Unified board filter state
  const [projectFilter, setProjectFilter] = useState("");
  const [sourceFilter, setSourceFilter] = useState<SourceFilter>(() => (initialAgentsLink ? "managed" : "all"));
  const [statusFilter, setStatusFilter] = useState<StatusFilter>("all");
  const [providerFilter, setProviderFilter] = useState("");
  const [modelFamilyFilter, setModelFamilyFilter] = useState<ModelFamily | "">("");
  const [workerFilter, setWorkerFilter] = useState("");
  const [sortBy, setSortBy] = useState<SortBy>("status");
  const [onlyMyAgents, setOnlyMyAgents] = useState(false);
  const [includeFinishedManaged, setIncludeFinishedManaged] = useState(initialAgentsLink);
  const [filterPopoverOpen, setFilterPopoverOpen] = useState(false);
  const filterWrapRef = useRef<HTMLDivElement | null>(null);

  // History subview filters
  const [historySub, setHistorySub] = useState<HistorySubFilter>("all");
  const [historyStateFilter, setHistoryStateFilter] = useState<HistoryStateFilter>("all");
  const [historyDominoFilter, setHistoryDominoFilter] = useState<HistoryDominoFilter>("all");
  const [historyFilterOpen, setHistoryFilterOpen] = useState(false);
  const historyFilterWrapRef = useRef<HTMLDivElement | null>(null);

  // Per-card active job flip-deck cursor (for cards with >= 2 concurrent jobs)
  const [cardJobCursor, setCardJobCursor] = useState<Record<string, { idx: number; dir: "next" | "prev"; tick: number }>>({});

  // Independent right-rail READY queue drawer & filter states (1A)
  const [readySearch, setReadySearch] = useState("");
  const [readySearchOpen, setReadySearchOpen] = useState(false);
  const [readyFilterOpen, setReadyFilterOpen] = useState(false);
  const [readyKindFilter, setReadyKindFilter] = useState<CardKind | "">("");
  const [readySort, setReadySort] = useState<"wait" | "newest" | "deps">("wait");
  const [readyExpandedMap, setReadyExpandedMap] = useState<Record<string, boolean>>({});

  const isCompact = useMediaQuery("(max-width: 640px)");
  const [searchQuery, setSearchQuery] = useState(() => initQs.get("q") || "");
  const [debouncedQuery, setDebouncedQuery] = useState(() => (initQs.get("q") || "").trim());

  useEffect(() => {
    const trimmed = searchQuery.trim();
    const timer = window.setTimeout(() => setDebouncedQuery(trimmed), trimmed ? 250 : 0);
    return () => window.clearTimeout(timer);
  }, [searchQuery]);

  useEffect(() => {
    replaceQueryParams({
      mtab: view === "analytics" ? "analytics" : null,
      mfilter:
        view === "history"
          ? "history"
          : view === "jobs"
            ? "jobs"
            : view === "board" && sourceFilter === "managed"
              ? "agents"
              : null,
      q: view !== "analytics" && searchQuery.trim() ? searchQuery.trim() : null,
      ...(view !== "analytics" ? { mwin: null } : {}),
    });
  }, [view, sourceFilter, searchQuery]);

  // Dismiss popover on outside mousedown or Escape (ignoring clicks inside portaled VlSelect popovers)
  useEffect(() => {
    if (!filterPopoverOpen && !historyFilterOpen) return;
    const onMouseDown = (ev: MouseEvent) => {
      const target = ev.target as Element | null;
      if (!target) return;
      if (target.closest(".vl-select-popover")) return;
      if (filterPopoverOpen && !filterWrapRef.current?.contains(target)) {
        setFilterPopoverOpen(false);
      }
      if (historyFilterOpen && !historyFilterWrapRef.current?.contains(target)) {
        setHistoryFilterOpen(false);
      }
    };
    const onKeyDown = (ev: KeyboardEvent) => {
      if (ev.key !== "Escape") return;
      if (document.querySelector(".vl-select-popover")) return;
      setFilterPopoverOpen(false);
      setHistoryFilterOpen(false);
    };
    document.addEventListener("mousedown", onMouseDown);
    document.addEventListener("keydown", onKeyDown);
    return () => {
      document.removeEventListener("mousedown", onMouseDown);
      document.removeEventListener("keydown", onKeyDown);
    };
  }, [filterPopoverOpen, historyFilterOpen]);

  const { busyKey: busyOpsKey, run: runOps } = useKeyedAction();
  const [openMenuKey, setOpenMenuKey] = useState<string | null>(null);
  useDismissibleLayer(Boolean(openMenuKey), () => setOpenMenuKey(null));

  const opsUrl = useMemo(
    () => (projectFilter ? `/api/operations?projectId=${encodeURIComponent(projectFilter)}` : "/api/operations"),
    [projectFilter],
  );

  const handleJobProgress = useCallback(
    (
      ev: JobProgressSseEvent,
      updateOps: (updater: (prev: OperationsSnapshot | undefined) => OperationsSnapshot | undefined) => void,
    ) => {
      updateOps(prev => {
        if (!prev) return prev;
        const idx = prev.activeJobs.findIndex(j => j.id === ev.jobId);
        if (idx < 0) return prev;
        const patched = patchJobProgressRow(prev.activeJobs[idx]!, ev);
        if (!patched) return prev;
        const nextActive = prev.activeJobs.slice();
        nextActive[idx] = patched;
        return { ...prev, activeJobs: nextActive };
      });
    },
    [],
  );

  const { data: ops, error: opsError, refresh: refreshOps } =
    useSseResource<OperationsSnapshot>({
      url: opsUrl,
      events: OPS_EVENTS,
      enabled: view !== "analytics",
      authVersion,
      errorMessage: "无法读取调度中心实时状态。",
      onJobProgress: handleJobProgress,
    });

  const historyScopeKey = `${projectFilter}:${historySub}:${historyStateFilter}:${historyDominoFilter}:${debouncedQuery}:${authVersion}`;
  const historyList = useInfiniteSlice<OpsJobRow>({
    enabled: view === "history",
    scopeKey: historyScopeKey,
    pageSize: HISTORY_PAGE_SIZE,
    events: HISTORY_EVENTS,
    authVersion,
    errorFallback: "加载历史作业失败",
    fetchPage: useCallback(
      (begin, count, signal) =>
        fetchOperationsHistory(
          {
            begin,
            count,
            projectId: projectFilter || undefined,
            lane: historySub,
            state: historyStateFilter,
            domino: historyDominoFilter,
            q: debouncedQuery || undefined,
          },
          signal,
        ),
      [projectFilter, historySub, historyStateFilter, historyDominoFilter, debouncedQuery],
    ),
  });

  const [agentCounts, setAgentCounts] = useState<{ activeCount: number; totalCount: number } | null>(null);
  const agentRunsSetItemsRef = useRef<Dispatch<SetStateAction<AgentRunSummary[]>> | null>(null);

  const handleAgentRunStep = useCallback((ev: AgentRunStepSseEvent) => {
    agentRunsSetItemsRef.current?.(prev => {
      const idx = prev.findIndex(r => r.id === ev.runId);
      if (idx < 0) return prev;
      const next = prev.slice();
      next[idx] = applyAgentRunStep(prev[idx]!, ev);
      return next;
    });
  }, []);

  const showFinishedManaged = includeFinishedManaged || statusFilter === "finished_managed";
  const agentStatusParam = showFinishedManaged ? "all" : "active";
  const agentQueryParam = showFinishedManaged ? debouncedQuery || undefined : undefined;
  const agentScopeKey = `${agentStatusParam}:${showFinishedManaged && onlyMyAgents ? "mine" : "all"}:${agentQueryParam || ""}:${authVersion}`;

  const agentList = useInfiniteSlice<AgentRunSummary>({
    enabled: view === "board",
    scopeKey: agentScopeKey,
    pageSize: AGENT_PAGE_SIZE,
    events: AGENT_EVENTS,
    authVersion,
    errorFallback: "加载托管 Agent 运行记录失败",
    onAgentRunStep: handleAgentRunStep,
    fetchPage: useCallback(
      async (begin, count, signal) => {
        const res = await fetchAgentRunsPage(
          {
            begin,
            count,
            onlyMine: showFinishedManaged ? onlyMyAgents : false,
            status: agentStatusParam,
            sort: "started",
            q: agentQueryParam,
          },
          signal,
        );
        if (!signal.aborted) {
          setAgentCounts({ activeCount: res.activeCount, totalCount: res.totalCount });
        }
        return res.runs;
      },
      [showFinishedManaged, onlyMyAgents, agentStatusParam, agentQueryParam],
    ),
  });
  agentRunsSetItemsRef.current = agentList.setItems;

  const handleOpenCardFromMission = useCallback(
    (
      cardCode: string,
      projectId?: string,
      opts?: { tab?: "overview" | "sessions" | "notes"; highlightJobId?: string; highlightSessionId?: string | null },
    ) => {
      onOpenCardDossier(cardCode, projectId, opts);
    },
    [onOpenCardDossier],
  );

  const activeJobsAll = ops?.activeJobs || [];

  const allJobs = useMemo<OpsJobRow[]>(
    () => [...activeJobsAll, ...historyList.items],
    [activeJobsAll, historyList.items],
  );

  const openJobDrawer = useCallback(
    (jobId: string, drawerView: JobDrawerView = "overview") => {
      const fallback = allJobs.find(j => j.id === jobId) || null;
      onOpenJobDetail(jobId, drawerView, fallback);
    },
    [allJobs, onOpenJobDetail],
  );

  // All active in-flight jobs per session (supports multi-job flip-card deck inside .dc-exec-deck)
  const activeJobsBySession = useMemo(() => {
    const map = new Map<string, OpsJobRow[]>();
    for (const j of activeJobsAll) {
      if (!j.sessionId) continue;
      const list = map.get(j.sessionId);
      if (list) list.push(j);
      else map.set(j.sessionId, [j]);
    }
    const jobPriority = (j: OpsJobRow) => {
      const s = j.state.toLowerCase();
      const queued = s === "queued" || s === "dispatching";
      const formal = FORMAL_JOB_KINDS.has(j.kind.toUpperCase());
      if (!queued && formal) return 0;
      if (!queued) return 1;
      if (formal) return 2;
      return 3;
    };
    for (const list of map.values()) {
      if (list.length > 1) {
        list.sort((a, b) => jobPriority(a) - jobPriority(b) || b.createdAt - a.createdAt || a.id.localeCompare(b.id));
      }
    }
    return map;
  }, [activeJobsAll]);

  const stepCardJob = useCallback((sessionId: string, count: number, nextIdx: number, dir: "next" | "prev") => {
    if (count <= 1) return;
    const wrapped = ((nextIdx % count) + count) % count;
    setCardJobCursor(prev => ({
      ...prev,
      [sessionId]: { idx: wrapped, dir, tick: (prev[sessionId]?.tick ?? 0) + 1 },
    }));
  }, []);

  const agentById = useMemo(() => {
    const map = new Map<string, AgentRunSummary>();
    for (const r of agentList.items) map.set(r.id, r);
    return map;
  }, [agentList.items]);

  const canCancelJob = useCallback(
    (row: OpsJobRow) => canUserCancelJob({ state: row.state, projectId: row.projectId, username: row.ownerUsername }, user),
    [user],
  );

  const handleCancelJob = (row: OpsJobRow) =>
    runOps(`job:${row.id}`, async () => {
      if (!(await promptCancelJob(row.id, `${row.projectId}:${row.cardCode} (${row.kind})`))) return;
      toast.ok(`已取消作业 ${row.id.slice(0, 8)} (${row.projectId}:${row.cardCode})。`);
      await refreshOps(true);
    });

  const handleForceCloseClaim = (claim: ActiveClaimRow) =>
    runOps(`session:${claim.sessionId}`, async () => {
      if (!(await promptForceCloseSession(claim.sessionId, `${claim.projectId}:${claim.cardCode} (${claim.sessionId.slice(0, 8)})`, "管理员在调度中心强制释放"))) return;
      toast.ok(`已强制释放会话 ${claim.sessionId.slice(0, 8)} (${claim.projectId}:${claim.cardCode})。`);
      await refreshOps(true);
    });

  const normalizedQuery = searchQuery.trim().toLowerCase();

  const matchesJobSearch = useCallback(
    (j: OpsJobRow) =>
      matchesQuery(
        normalizedQuery,
        j.id,
        j.projectId,
        j.cardCode,
        j.cardTitle,
        j.kind,
        j.targetPath,
        j.workerNodeName,
        j.ownerUsername,
        j.ownerDisplayName,
        j.agentModel,
      ),
    [normalizedQuery],
  );

  const filteredActiveJobs = useMemo(
    () => activeJobsAll.filter(j => (!projectFilter || j.projectId === projectFilter) && matchesJobSearch(j)),
    [activeJobsAll, projectFilter, matchesJobSearch],
  );

  const claimSessionIds = useMemo(() => {
    const s = new Set<string>();
    for (const c of ops?.claims || []) s.add(c.sessionId);
    return s;
  }, [ops?.claims]);

  // Whisper-thin strip only for jobs not already folded into an active claim card (e.g. REBUILD / autoDomino)
  const systemJobs = useMemo(
    () => filteredActiveJobs.filter(j => !j.sessionId || !claimSessionIds.has(j.sessionId)),
    [filteredActiveJobs, claimSessionIds],
  );

  const serverOffsetSecRef = useRef(0);
  useEffect(() => {
    if (ops?.observedAt) {
      serverOffsetSecRef.current = ops.observedAt - Math.floor(Date.now() / 1000);
    }
  }, [ops?.observedAt]);

  const hasLiveTimers =
    view !== "analytics" &&
    (activeJobsAll.length > 0 ||
      (ops?.claims.length || 0) > 0 ||
      (ops?.readyCards?.length || 0) > 0 ||
      agentList.items.some(r => isAgentRunActive(r.status)));
  const localNowSec = useNowSec(hasLiveTimers);
  const liveNowSec = localNowSec + serverOffsetSecRef.current;

  // Build unified items list (active claims + standalone managed agent runs)
  const unifiedItems = useMemo<UnifiedItem[]>(() => {
    const out: UnifiedItem[] = [];
    for (const c of ops?.claims || []) {
      const activeJobs = activeJobsBySession.get(c.sessionId) || [];
      const activeJob = activeJobs[0] || null;
      const progress = activeJob && isActiveJobState(activeJob.state) ? computeActiveCardProgress(activeJob) : null;
      const statusMeta = resolveDispatchCardStatus(c.state, activeJob, progress);
      const agentRun = c.agentRunId ? agentById.get(c.agentRunId) : undefined;
      const rawModel = c.agentModel || agentRun?.model || null;
      const isQueued = activeJobs.some(j => {
        const s = j.state.toLowerCase();
        return s === "queued" || s === "dispatching";
      });
      const isAccepting = activeJobs.some(j => {
        const s = j.state.toLowerCase();
        return s !== "queued" && s !== "dispatching" && FORMAL_JOB_KINDS.has(j.kind.toUpperCase());
      });
      const isCompiling = activeJobs.some(j => {
        const s = j.state.toLowerCase();
        return s !== "queued" && s !== "dispatching" && !FORMAL_JOB_KINDS.has(j.kind.toUpperCase());
      });
      const nodeSet = new Set<string>();
      for (const j of activeJobs) {
        if (j.workerNodeName) nodeSet.add(j.workerNodeName);
      }
      if (agentRun?.workerNodeName) nodeSet.add(agentRun.workerNodeName);
      const workerNodes = [...nodeSet];
      const elapsedSec =
        typeof c.createdAt === "number" && Number.isFinite(c.createdAt) && c.createdAt > 0
          ? Math.max(0, liveNowSec - c.createdAt)
          : null;
      out.push({
        kind: "claim",
        key: `claim:${c.sessionId}`,
        claim: c,
        activeJobs,
        activeJob,
        statusMeta,
        agentRun,
        rawModel,
        modelFamily: inferModelFamily(rawModel),
        providerName: c.ownerDisplayName || c.ownerUsername,
        workerNode: workerNodes[0] || null,
        workerNodes,
        isManaged: Boolean(c.agentRunId),
        isAccepting,
        isCompiling,
        isQueued,
        isWaiting: false,
        isFinished: false,
        elapsedSec,
        sortStartedAt: c.createdAt || 0,
      });
    }

    for (const r of agentList.items) {
      if (r.currentSessionId && claimSessionIds.has(r.currentSessionId)) continue;
      const active = isAgentRunActive(r.status);
      if (!active && !showFinishedManaged) continue;
      const rawModel = r.model || null;
      out.push({
        kind: "agent",
        key: `agent:${r.id}`,
        agentRun: r,
        rawModel,
        modelFamily: inferModelFamily(rawModel),
        providerName: r.username || "—",
        workerNode: r.workerNodeName || null,
        isManaged: true,
        isAccepting: false,
        isCompiling: false,
        isQueued: false,
        isWaiting: active,
        isFinished: !active,
        elapsedSec: agentRunElapsedSec(r, liveNowSec),
        sortStartedAt: parseEpochSec(r.startedAt || r.createdAt),
      });
    }
    return out;
  }, [ops?.claims, activeJobsBySession, agentById, agentList.items, claimSessionIds, liveNowSec, showFinishedManaged]);

  // Dynamic popover options derived from current unified items
  const providerOptions = useMemo(() => {
    const set = new Set<string>();
    for (const it of unifiedItems) {
      if (it.providerName && it.providerName !== "—") set.add(it.providerName);
    }
    return [
      { value: "", label: "全部提供者" },
      ...[...set].sort((a, b) => a.localeCompare(b)).map(name => ({ value: name, label: name })),
    ];
  }, [unifiedItems]);

  const modelFamilyOptions = useMemo(() => {
    const set = new Set<ModelFamily>();
    for (const it of unifiedItems) set.add(it.modelFamily);
    return [
      { value: "", label: "全部模型" },
      ...[...set]
        .sort((a, b) => MODEL_FAMILY_LABELS[a].localeCompare(MODEL_FAMILY_LABELS[b]))
        .map(fam => ({ value: fam, label: MODEL_FAMILY_LABELS[fam] })),
    ];
  }, [unifiedItems]);

  const workerOptions = useMemo(() => {
    const set = new Set<string>();
    for (const it of unifiedItems) {
      if (it.kind === "claim") {
        for (const n of it.workerNodes) set.add(n);
      } else if (it.workerNode) {
        set.add(it.workerNode);
      }
    }
    return [
      { value: "", label: "全部节点" },
      ...[...set].sort((a, b) => a.localeCompare(b)).map(node => ({ value: node, label: node })),
    ];
  }, [unifiedItems]);

  const filteredUnifiedItems = useMemo(() => {
    const list = unifiedItems.filter(it => {
      if (projectFilter) {
        if (it.kind === "claim" && it.claim.projectId !== projectFilter) return false;
        if (it.kind === "agent" && it.agentRun.projectId && it.agentRun.projectId !== projectFilter) return false;
      }
      if (sourceFilter === "managed" && !it.isManaged) return false;
      if (sourceFilter === "external" && it.isManaged) return false;

      if (statusFilter === "accepting" && !it.isAccepting) return false;
      if (statusFilter === "diagnostic" && !it.isCompiling) return false;
      if (statusFilter === "queued" && !it.isQueued) return false;
      if (statusFilter === "implementing" && !(it.kind === "claim" && it.activeJobs.length === 0)) return false;
      if (statusFilter === "waiting" && !it.isWaiting) return false;
      if (statusFilter === "finished_managed" && !it.isFinished) return false;

      if (providerFilter && it.providerName !== providerFilter) return false;
      if (modelFamilyFilter && it.modelFamily !== modelFamilyFilter) return false;
      if (workerFilter) {
        if (it.kind === "claim" ? !it.workerNodes.includes(workerFilter) : it.workerNode !== workerFilter) return false;
      }

      if (onlyMyAgents && user) {
        if (it.kind === "claim" && it.claim.ownerUserId !== user.id) return false;
        if (it.kind === "agent" && it.agentRun.userId !== user.id) return false;
      }

      if (it.kind === "claim") {
        return matchesQuery(
          normalizedQuery,
          it.claim.projectId,
          it.claim.cardCode,
          it.claim.cardTitle,
          it.claim.ownerUsername,
          it.claim.ownerDisplayName,
          it.claim.sessionId,
          it.rawModel,
          ...it.workerNodes,
          ...it.activeJobs.map(j => j.kind),
        );
      }
      return matchesQuery(
        normalizedQuery,
        it.agentRun.projectId,
        it.agentRun.targetCardCode,
        it.rawModel,
        it.agentRun.username,
        it.workerNode,
        it.agentRun.id,
      );
    });

    const statusRank = (it: UnifiedItem) => {
      if (it.isAccepting) return 0;
      if (it.isCompiling) return 1;
      if (it.isQueued) return 2;
      if (it.kind === "claim") return 3;
      if (it.isWaiting) return 4;
      return 5;
    };

    list.sort((a, b) => {
      if (sortBy === "status") {
        const rd = statusRank(a) - statusRank(b);
        if (rd !== 0) return rd;
        return (b.elapsedSec ?? -1) - (a.elapsedSec ?? -1) || a.key.localeCompare(b.key);
      }
      if (sortBy === "longest") {
        return (b.elapsedSec ?? -1) - (a.elapsedSec ?? -1) || a.key.localeCompare(b.key);
      }
      return b.sortStartedAt - a.sortStartedAt || a.key.localeCompare(b.key);
    });

    return list;
  }, [
    unifiedItems,
    projectFilter,
    sourceFilter,
    statusFilter,
    providerFilter,
    modelFamilyFilter,
    workerFilter,
    onlyMyAgents,
    user,
    normalizedQuery,
    sortBy,
  ]);

  const activeFilterChips = useMemo(() => {
    const chips: { key: string; label: string; onClear: () => void }[] = [];
    if (sourceFilter !== "all") {
      chips.push({ key: "source", label: `来源：${SOURCE_FILTER_LABELS[sourceFilter]}`, onClear: () => setSourceFilter("all") });
    }
    if (statusFilter !== "all") {
      chips.push({ key: "status", label: `状态：${STATUS_FILTER_LABELS[statusFilter]}`, onClear: () => setStatusFilter("all") });
    }
    if (providerFilter) {
      chips.push({ key: "provider", label: `提供者：${providerFilter}`, onClear: () => setProviderFilter("") });
    }
    if (modelFamilyFilter) {
      chips.push({ key: "model", label: `模型：${MODEL_FAMILY_LABELS[modelFamilyFilter]}`, onClear: () => setModelFamilyFilter("") });
    }
    if (workerFilter) {
      chips.push({ key: "worker", label: `节点：${workerFilter}`, onClear: () => setWorkerFilter("") });
    }
    if (onlyMyAgents) {
      chips.push({ key: "mine", label: "仅看我的", onClear: () => setOnlyMyAgents(false) });
    }
    if (includeFinishedManaged) {
      chips.push({ key: "finished", label: "含已结束托管", onClear: () => setIncludeFinishedManaged(false) });
    }
    if (sortBy !== "status") {
      chips.push({ key: "sort", label: `排序：${SORT_LABELS[sortBy]}`, onClear: () => setSortBy("status") });
    }
    return chips;
  }, [sourceFilter, statusFilter, providerFilter, modelFamilyFilter, workerFilter, onlyMyAgents, includeFinishedManaged, sortBy]);

  const resetPopoverFilters = () => {
    setSourceFilter("all");
    setStatusFilter("all");
    setProviderFilter("");
    setModelFamilyFilter("");
    setWorkerFilter("");
    setOnlyMyAgents(false);
    setIncludeFinishedManaged(false);
    setSortBy("status");
  };

  const readyCardsAll = ops?.readyCards || [];
  const normalizedReadyQuery = readySearch.trim().toLowerCase();
  const filteredReadyCards = useMemo(() => {
    const q = normalizedReadyQuery || normalizedQuery;
    const rows = readyCardsAll.filter(
      item =>
        (!projectFilter || item.projectId === projectFilter) &&
        (!readyKindFilter || item.cardKind === readyKindFilter) &&
        matchesQuery(q, item.projectId, item.code, item.title, item.targetPath),
    );
    rows.sort((a, b) => {
      if (readySort === "newest") return (b.updatedAt || 0) - (a.updatedAt || 0) || a.code.localeCompare(b.code);
      if (readySort === "deps") return (a.dependsOnCount || 0) - (b.dependsOnCount || 0) || (a.updatedAt || 0) - (b.updatedAt || 0);
      return (a.updatedAt || 0) - (b.updatedAt || 0) || a.code.localeCompare(b.code);
    });
    return rows;
  }, [readyCardsAll, projectFilter, readyKindFilter, normalizedReadyQuery, normalizedQuery, readySort]);

  const readyGroups = useMemo(() => {
    const order = new Map(projects.map((p, idx) => [p.id, idx]));
    const buckets = new Map<string, ReadyCardRow[]>();
    for (const item of filteredReadyCards) {
      const list = buckets.get(item.projectId);
      if (list) list.push(item);
      else buckets.set(item.projectId, [item]);
    }
    return [...buckets.entries()]
      .sort(([a], [b]) => (order.get(a) ?? 999) - (order.get(b) ?? 999) || a.localeCompare(b))
      .map(([projectId, items]) => ({ projectId, items }));
  }, [filteredReadyCards, projects]);

  const readyHasFilter = Boolean(readyKindFilter || readySort !== "wait" || readySearch.trim());

  const projectFilterOptions = useMemo(
    () => [
      { value: "", label: "全部项目" },
      ...projects.map(p => ({ value: p.id, label: p.id })),
    ],
    [projects],
  );

  const renderClaimCard = (item: UnifiedClaimItem) => {
    const { claim: c, activeJobs, agentRun, rawModel, providerName, elapsedSec } = item;
    const cursor = cardJobCursor[c.sessionId];
    const jobIdx = activeJobs.length > 0 ? Math.min(cursor?.idx ?? 0, activeJobs.length - 1) : 0;
    const displayedJob = activeJobs[jobIdx] || null;
    const activeProgress = displayedJob && isActiveJobState(displayedJob.state) ? computeActiveCardProgress(displayedJob) : null;
    const statusMeta =
      activeJobs.length > 1 && displayedJob
        ? resolveDispatchCardStatus(c.state, displayedJob, activeProgress)
        : item.statusMeta;
    const modelShort = formatModelShort(rawModel, agentRun?.reasoningEffort);
    const activeRound = agentRun?.rounds?.length ? agentRun.rounds[agentRun.rounds.length - 1] : null;
    const roundSuffix = c.agentRunId && activeRound ? ` #${activeRound.round}` : "";
    const jobActiveSec =
      displayedJob && isActiveJobState(displayedJob.state) ? Math.max(0, liveNowSec - displayedJob.createdAt) : null;
    const isQueued = Boolean(
      displayedJob &&
        (displayedJob.state.toLowerCase() === "queued" || displayedJob.state.toLowerCase() === "dispatching"),
    );
    const canResume = Boolean(
      user &&
        user.id === c.ownerUserId &&
        c.state.toLowerCase() === "active" &&
        !c.agentRunId &&
        !activeJobs.some(j => FORMAL_JOB_KINDS.has(j.kind)),
    );
    const canCancelDisplayedJob = displayedJob ? canCancelJob(displayedJob) : false;
    const isAdmin = isProjectAdmin(user, c.projectId);
    const selected = activeSessionId === c.sessionId || (activeJobId != null && activeJobs.some(j => j.id === activeJobId));
    const bandTone = displayedJob ? resolveExecutionBandTone(displayedJob) : "celadon";
    const flipClass =
      activeJobs.length > 1 && cursor?.tick
        ? cursor.dir === "prev"
          ? " is-flip-prev"
          : " is-flip-next"
        : "";
    const pctText = isQueued
      ? "排队中"
      : activeProgress?.fractionText || (statusMeta.pct != null ? formatProgressPercent(statusMeta.pct) : "执行中");

    const rounds = agentRun?.rounds || [];
    const recentDots = rounds.slice(-6);
    const agentElapsed = agentRun ? agentRunElapsedSec(agentRun, liveNowSec) : null;

    const renderExecBand = (job: OpsJobRow, withFlip: boolean) => (
      <button
        key={withFlip && cursor?.tick ? `${job.id}:${cursor.tick}` : job.id}
        type="button"
        className={`dc-exec-band tone-${bandTone}${isQueued ? " is-queued" : ""}${withFlip ? flipClass : ""}`}
        title="点击查看作业阶段与实时日志"
        onClick={e => {
          e.stopPropagation();
          openJobDrawer(job.id, "overview");
        }}
      >
        <div className="dc-eb-r1">
          <span className="dc-eb-stage">
            {activeProgress?.label || jobDisplayStateLabel(job.state, job.kind, job.phase)}
          </span>
          <span className="dc-eb-pct mono">{pctText}</span>
        </div>
        <div className="dc-eb-r2">
          <span className="dc-eb-node mono">
            <Server size={11} />
            <span>{job.workerNodeName || "等待分配节点"}</span>
          </span>
          <span className="dc-eb-time mono">{formatCompactElapsed(jobActiveSec)}</span>
        </div>
        <div className={`dc-eb-bar${!isQueued && statusMeta.pct == null ? " is-indeterminate" : ""}`}>
          <i style={statusMeta.pct != null ? { width: `${statusMeta.pct}%` } : isQueued ? { width: "0%" } : undefined} />
        </div>
      </button>
    );

    return (
      <article
        key={item.key}
        className={`dc-card${selected ? " is-selected" : ""}${openMenuKey === item.key ? " is-menu-open" : ""}`}
      >
        <div className="dc-card-top">
          <div className="dc-card-badges">
            <span className={`dc-status-chip tone-${statusMeta.tone}${statusMeta.ringMode === "queued" ? " is-queued" : ""} mono`}>
              <CardStatusRing mode={statusMeta.ringMode} pct={statusMeta.pct} size={13} />
              <span>{statusMeta.label}</span>
            </span>
            {c.agentRunId && <span className="dc-stamp">托管</span>}
          </div>
          <span
            className={`dc-timer mono${elapsedSec != null && elapsedSec >= LONG_RUN_WARN_SEC ? " is-long" : ""}`}
            title={c.createdAt ? `领取于 ${clockTime(c.createdAt, true)}` : undefined}
          >
            <Clock size={11} />
            <span>{formatCompactElapsed(elapsedSec)}</span>
          </span>
        </div>

        <div className="dc-card-mid">
          <div className="dc-card-eyebrow mono">
            <span className="dc-card-proj">{c.projectId}</span>
          </div>
          <button
            type="button"
            className="vl-card-title-btn vl-stretched-trigger dc-card-code mono"
            onClick={() => handleOpenCardFromMission(c.cardCode, c.projectId)}
          >
            <span className="vl-truncate-text" title={`${c.projectId}:${c.cardCode}`}>
              {middleTruncate(c.cardCode, denseCards ? 26 : 34)}
            </span>
          </button>
          {!denseCards && !displayedJob && (
            <div className="dc-card-desc" title={c.cardTitle}>
              <InlineMathText text={c.cardTitle} />
            </div>
          )}
        </div>

        {c.agentRunId && agentRun && (
          <button
            type="button"
            className="dc-agent-band"
            title="点击打开托管 Agent 实时轨迹与引导"
            onClick={e => {
              e.stopPropagation();
              onOpenAgentRun?.(c.agentRunId!);
            }}
          >
            <div className="dc-ab-r1">
              <div className="dc-ab-stats mono">
                <span>
                  步数 <b>{agentRun.stepCount}/{agentRun.maxSteps <= 0 ? "∞" : agentRun.maxSteps}</b>
                </span>
                <span>
                  Token <b>{formatTokens(totalRunTokens(agentRun))}</b>
                </span>
                <span>
                  完成 <b>{agentRun.cardsCompleted}/{agentRun.maxCards}</b>
                </span>
              </div>
              {rounds.length > 0 && (
                <div className="dc-ab-rounds mono">
                  {recentDots.map(r => {
                    const meta = roundOutcomeMeta(r.status);
                    const isLive = r.status === "RUNNING" && isAgentRunActive(agentRun.status);
                    return (
                      <i
                        key={r.round}
                        className={`dc-ab-dot tone-${meta.tone}${isLive ? " is-live" : ""}`}
                        title={`#${r.round} ${r.cardCode} · ${meta.label}`}
                      />
                    );
                  })}
                  <span>#{rounds[rounds.length - 1]!.round}</span>
                </div>
              )}
            </div>
            {(agentRun.workerNodeName || agentElapsed != null) && (
              <div className="dc-ab-r2">
                <span className="dc-ab-node mono">
                  {agentRun.workerNodeName ? (
                    <>
                      <Monitor size={11} />
                      <span>{agentRun.workerNodeName}</span>
                    </>
                  ) : (
                    <span>托管 Agent</span>
                  )}
                </span>
                <span className="dc-ab-go mono">
                  {agentElapsed != null ? `总计 ${formatCompactElapsed(agentElapsed)}` : "实时轨迹 ↗"}
                </span>
              </div>
            )}
          </button>
        )}

        {displayedJob && activeJobs.length === 1 && renderExecBand(displayedJob, false)}

        {displayedJob && activeJobs.length > 1 && (
          <div className="dc-exec-deck">
            <div className="dc-exec-stage">{renderExecBand(displayedJob, true)}</div>
            <div className="dc-exec-pager" onClick={e => e.stopPropagation()}>
              <div className="dc-exec-dots" role="tablist" aria-label="切换本卡并发作业">
                {activeJobs.map((j, i) => {
                  const jTone = resolveExecutionBandTone(j);
                  return (
                    <button
                      key={j.id}
                      type="button"
                      role="tab"
                      aria-selected={i === jobIdx}
                      aria-label={`作业 ${i + 1}: ${jobKindShortLabel(j.kind)} · ${jobDisplayStateLabel(j.state, j.kind, j.phase)}`}
                      title={`${jobKindShortLabel(j.kind)} · ${jobDisplayStateLabel(j.state, j.kind, j.phase)}`}
                      className={`dc-exec-dot-btn tone-${jTone}${i === jobIdx ? " is-active" : ""}`}
                      onClick={() => {
                        if (i === jobIdx) return;
                        stepCardJob(c.sessionId, activeJobs.length, i, i > jobIdx ? "next" : "prev");
                      }}
                    />
                  );
                })}
              </div>
              <div className="dc-exec-nav mono">
                <button
                  type="button"
                  className="dc-exec-nav-btn"
                  aria-label="上一个作业"
                  onClick={() => stepCardJob(c.sessionId, activeJobs.length, jobIdx - 1, "prev")}
                >
                  <ChevronLeft size={12} />
                </button>
                <span>
                  {jobIdx + 1}/{activeJobs.length}
                </span>
                <button
                  type="button"
                  className="dc-exec-nav-btn"
                  aria-label="下一个作业"
                  onClick={() => stepCardJob(c.sessionId, activeJobs.length, jobIdx + 1, "next")}
                >
                  <ChevronRight size={12} />
                </button>
              </div>
            </div>
          </div>
        )}

        <div className="dc-card-foot">
          <div className="dc-foot-left">
            <span className="dc-meta-item" title={`提供者：${providerName} · 会话 ${c.sessionId.slice(0, 8)}`}>
              <User size={12} />
              <span>{providerName}</span>
            </span>
          </div>

          <div className="dc-foot-right">
            {c.agentRunId ? (
              <button
                type="button"
                className="dc-model-inline mono"
                title={`托管 Agent · ${rawModel || "Agent"}${agentRun?.reasoningEffort ? ` (${agentRun.reasoningEffort})` : ""} · 点击查看实时轨迹`}
                onClick={e => {
                  e.stopPropagation();
                  onOpenAgentRun?.(c.agentRunId!);
                }}
              >
                <ModelBrandIcon model={rawModel} size={12} />
                <span className="dc-model-label">
                  {modelShort}
                  {roundSuffix}
                </span>
              </button>
            ) : rawModel ? (
              <span className="dc-model-inline mono" title={`模型：${rawModel}`}>
                <ModelBrandIcon model={rawModel} size={12} />
                <span className="dc-model-label">{modelShort}</span>
              </span>
            ) : (
              <span className="dc-external-text">外部工作区</span>
            )}

            {canResume && onResumeSession && (
              <button
                type="button"
                className="dc-icon-op"
                aria-label="派托管 Agent 续跑此会话"
                title="派托管 Agent 接管此活跃会话续跑"
                onClick={e => {
                  e.stopPropagation();
                  onResumeSession({ projectId: c.projectId, cardCode: c.cardCode, resumeSessionId: c.sessionId });
                }}
              >
                <Play size={12} />
              </button>
            )}

            {(isAdmin || canCancelDisplayedJob) && (
              <span className="mission-card-menu-wrap" onClick={e => e.stopPropagation()}>
                <button
                  type="button"
                  className="dc-icon-op"
                  aria-haspopup="menu"
                  aria-expanded={openMenuKey === item.key}
                  aria-label="更多操作"
                  title="更多操作"
                  disabled={busyOpsKey === `session:${c.sessionId}` || (displayedJob != null && busyOpsKey === `job:${displayedJob.id}`)}
                  onClick={() => setOpenMenuKey(k => (k === item.key ? null : item.key))}
                >
                  <MoreHorizontal size={13} />
                </button>
                {openMenuKey === item.key && (
                  <div className="mission-card-menu" role="menu">
                    <button
                      type="button"
                      role="menuitem"
                      className="mission-card-menu-item"
                      onClick={() => {
                        setOpenMenuKey(null);
                        onOpenSessionJobs(c);
                      }}
                    >
                      查看全部会话作业
                    </button>
                    {displayedJob && canCancelDisplayedJob && (
                      <button
                        type="button"
                        role="menuitem"
                        className="mission-card-menu-item"
                        disabled={busyOpsKey === `job:${displayedJob.id}`}
                        onClick={() => {
                          setOpenMenuKey(null);
                          void handleCancelJob(displayedJob);
                        }}
                      >
                        取消当前作业{activeJobs.length > 1 ? ` (${jobIdx + 1}/${activeJobs.length})` : ""}
                      </button>
                    )}
                    {isAdmin && (
                      <button
                        type="button"
                        role="menuitem"
                        className="mission-card-menu-item"
                        disabled={busyOpsKey === `session:${c.sessionId}`}
                        onClick={() => {
                          setOpenMenuKey(null);
                          void handleForceCloseClaim(c);
                        }}
                      >
                        强制释放会话
                      </button>
                    )}
                  </div>
                )}
              </span>
            )}
          </div>
        </div>
      </article>
    );
  };

  const renderAgentCard = (item: UnifiedAgentItem) => {
    const { agentRun: run, rawModel, providerName, elapsedSec, isWaiting, isFinished } = item;
    const badge = agentStatusBadge(run.status);
    const isRunning = isAgentRunActive(run.status);
    const rounds = run.rounds || [];
    const recentRounds = [...rounds].reverse().slice(0, denseCards ? 2 : 3);
    const hiddenCount = Math.max(0, rounds.length - recentRounds.length);
    const showReason = Boolean(run.stopReason && !(run.status === "COMPLETED" && run.stopReason === "completed"));
    const statusTone =
      run.status === "FAILED"
        ? "cinnabar"
        : run.status === "COMPLETED"
          ? "jade"
          : isRunning
            ? "celadon"
            : "muted";

    return (
      <article
        key={item.key}
        className={`dc-card${isWaiting ? " is-waiting" : ""}${isFinished ? " is-finished" : ""}`}
      >
        <div className="dc-card-top">
          <div className="dc-card-badges">
            <span className={`dc-status-chip tone-${statusTone} mono`}>
              <CardStatusRing mode={run.status === "WAITING" ? "queued" : "active"} size={13} />
              <span>{badge.label}</span>
            </span>
            <span className="dc-stamp">托管</span>
          </div>
          <span
            className="dc-timer mono"
            title={run.startedAt ? `开始于 ${formatDateTime(run.startedAt)}` : undefined}
          >
            <Clock size={11} />
            <span>{formatCompactElapsed(elapsedSec)}</span>
          </span>
        </div>

        <div className="dc-card-mid">
          <div className="dc-card-eyebrow mono">
            <span className="dc-card-proj">{run.projectId || "全部项目"}</span>
          </div>
          <button
            type="button"
            className="vl-card-title-btn vl-stretched-trigger dc-card-code mono"
            aria-label={`打开托管 Agent：${run.projectId || "全部项目"} · ${run.model || "Agent"}`}
            onClick={() => onOpenAgentRun?.(run.id)}
          >
            <span className="vl-truncate-text" title={run.targetCardCode || (isRunning ? "等待领卡中" : "托管运行记录")}>
              {run.targetCardCode ? middleTruncate(run.targetCardCode, 30) : isRunning ? "等待领卡中" : "托管运行记录"}
            </span>
          </button>
        </div>

        <div className="agent-run-rounds">
          <div className="agent-run-rounds-head">
            <span>
              {run.status === "WAITING"
                ? rounds.length > 0
                  ? `已跑 ${rounds.length} 轮 · 待领下轮`
                  : "排队待领新卡"
                : rounds.length > 0
                  ? `任务轮次 (${rounds.length})`
                  : "运行状态"}
            </span>
            {hiddenCount > 0 && <span className="mono">+{hiddenCount} 更早</span>}
          </div>
          {recentRounds.length > 0 ? (
            <div className="agent-run-round-list">
              {recentRounds.map(r => {
                const meta = roundOutcomeMeta(r.status);
                const cardPid = r.projectId || run.projectId || undefined;
                const label = !run.projectId && r.projectId ? `${r.projectId}/${r.cardCode}` : r.cardCode;
                return (
                  <button
                    key={r.round}
                    type="button"
                    className="agent-run-round-row"
                    title={`#${r.round} ${cardPid ? `${cardPid}/` : ""}${r.cardCode} · ${meta.label}`}
                    onClick={e => {
                      e.stopPropagation();
                      handleOpenCardFromMission(r.cardCode, cardPid);
                    }}
                  >
                    <span className={r.status === "RUNNING" && isRunning ? "vl-dot dot-active" : `agent-round-dot tone-${meta.tone}`} />
                    <span className="agent-run-round-idx mono">#{r.round}</span>
                    <span className="agent-run-round-code mono">{label}</span>
                    <span className={`agent-run-round-state tone-${meta.tone}`}>{meta.label}</span>
                  </button>
                );
              })}
            </div>
          ) : (
            <div className="agent-run-round-empty">
              {run.status === "WAITING" ? "暂无可领卡，有新卡自动续领" : isRunning ? "正在准备沙箱与卡片…" : "未领取卡片"}
            </div>
          )}
        </div>

        {showReason && (
          <div className="dc-agent-reason mono" title={run.stopReason!}>
            {formatAgentStopReason(run.stopReason)}
          </div>
        )}

        <div className="dc-agent-metrics mono">
          <span>
            步数 <b>{run.stepCount}/{run.maxSteps <= 0 ? "∞" : run.maxSteps}</b>
          </span>
          <span>
            Token <b>{formatTokens(totalRunTokens(run))}</b>
          </span>
          <span>
            完成 <b>{run.cardsCompleted}/{run.maxCards}</b>
          </span>
        </div>

        <div className="dc-card-foot">
          <div className="dc-foot-left">
            <span className="dc-meta-item" title={`提供者：${providerName}`}>
              <User size={12} />
              <span>{providerName}</span>
            </span>
            {run.workerNodeName && (
              <span className="dc-meta-item mono" title={`沙箱节点：${run.workerNodeName}`}>
                <Monitor size={11} />
                <span>{run.workerNodeName}</span>
              </span>
            )}
          </div>

          <div className="dc-foot-right">
            <span className="dc-model-inline mono" title={`${rawModel || "—"}${run.reasoningEffort ? ` (${run.reasoningEffort})` : ""}`}>
              <ModelBrandIcon model={rawModel} size={12} />
              <span className="dc-model-label">{formatModelShort(rawModel, run.reasoningEffort)}</span>
            </span>
          </div>
        </div>
      </article>
    );
  };

  const renderHistoryJobRow = (j: OpsJobRow) => {
    const st = j.state.toLowerCase();
    const ph = (j.phase || "").toLowerCase();
    const active = isActiveJobState(st);
    const activeElapsedSec = Math.max(0, liveNowSec - j.createdAt);
    const totalDurMs = active ? null : finishedJobDurationMs(j);
    const stageBreakdown = active ? undefined : formatJobStageBreakdown(j);
    const stateText = jobDisplayStateLabel(st, j.kind, ph);
    const selected = activeJobId === j.id;
    const rawTone = jobStateTone(st);
    const stampTone =
      rawTone === "ok"
        ? "tone-jade"
        : rawTone === "danger"
          ? "tone-cinnabar"
          : rawTone === "info"
            ? "tone-celadon"
            : rawTone === "warn"
              ? "tone-ochre"
              : "tone-muted";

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
    const hasGantt = !active && (sum > 0 || (totalDurMs != null && totalDurMs > 0));
    const ownerLabel = j.ownerDisplayName || j.ownerUsername || "—";

    return (
      <div
        key={j.id}
        className={`dc-hist-row${selected ? " is-selected" : ""}`}
      >
        <div className="dc-hist-id">
          <div className="dc-hist-top">
            <span className={`dc-stamp ${stampTone}`}>
              <i className="dc-stamp-dot" aria-hidden="true" />
              <span>{stateText}</span>
            </span>
            <span className="dc-stamp tone-muted" title={j.kind}>
              {jobKindShortLabel(j.kind)}
            </span>
            {j.autoDomino && <span className="dc-stamp tone-ochre">多米诺</span>}
            {j.attempt > 1 && (
              <span className="dc-stamp tone-ochre mono" title={`已执行第 ${j.attempt} 次尝试`}>
                ×{j.attempt}
              </span>
            )}
            <button
              type="button"
              className="vl-card-title-btn vl-stretched-trigger dc-hist-code mono"
              onClick={() => openJobDrawer(j.id, "overview")}
            >
              <span className="vl-truncate-text" title={`${j.projectId}:${j.cardCode}`}>
                {middleTruncate(j.cardCode, isCompact ? 24 : 34)}
              </span>
            </button>
          </div>
          <div className="dc-hist-sub mono" title={j.targetPath || j.cardTitle}>
            <span className="dc-hist-sub-proj">{j.projectId}</span>
            {(j.targetPath || j.cardTitle) && <span className="dc-hist-sub-sep">·</span>}
            <span className="dc-hist-sub-path">
              {j.targetPath ? middleTruncatePath(j.targetPath, isCompact ? 32 : 54) : <InlineMathText text={j.cardTitle} />}
            </span>
          </div>
        </div>

        <div className="dc-hist-mid">
          {!active && j.failureReason ? (
            <div className="dc-hist-err mono" title={j.failureReason}>
              {j.failureReason}
            </div>
          ) : hasGantt ? (
            <div className="dc-hist-gantt" title={stageBreakdown || undefined}>
              <div className="dc-hg-track" aria-label="四阶段耗时构成">
                {w > 0 && <i className="g-w" style={{ width: pct(w) }} />}
                {p > 0 && <i className="g-p" style={{ width: pct(p) }} />}
                {b > 0 && <i className="g-b" style={{ width: pct(b) }} />}
                {a > 0 && <i className="g-a" style={{ width: pct(a) }} />}
                {overheadMs > 0 && <i className="g-o" style={{ width: pct(overheadMs) }} />}
              </div>
              {metaParts.length > 0 && <div className="dc-hg-meta mono">{metaParts.join(" · ")}</div>}
            </div>
          ) : null}
        </div>

        <div className="dc-hist-right">
          <div className={`dc-hist-timing mono${active ? " is-live" : ""}`}>
            {active ? (
              <>
                <span>{formatCompactElapsed(activeElapsedSec)}</span>
                {canCancelJob(j) && (
                  <button
                    type="button"
                    className="dc-hist-cancel"
                    disabled={busyOpsKey === `job:${j.id}`}
                    onClick={e => {
                      e.stopPropagation();
                      void handleCancelJob(j);
                    }}
                  >
                    <XCircle size={11} /> 取消
                  </button>
                )}
              </>
            ) : (
              <>
                <span title={stageBreakdown}>{durationMs(totalDurMs)}</span>
                {j.finishedAt != null && <span className="dc-hist-clock">{clockTime(j.finishedAt, false)}</span>}
              </>
            )}
          </div>
          <div className="dc-hist-meta">
            <span title={`提供者：${ownerLabel}`}>
              <User size={11} />
              <span>{ownerLabel}</span>
            </span>
            {j.workerNodeName && (
              <span className="mono" title={`算力节点：${j.workerNodeName}`}>
                <Server size={11} />
                <span>{j.workerNodeName}</span>
              </span>
            )}
          </div>
        </div>
      </div>
    );
  };

  const renderReadyRailRow = (item: ReadyCardRow) => {
    const readyWaitSec =
      typeof item.updatedAt === "number" && Number.isFinite(item.updatedAt) && item.updatedAt > 0
        ? Math.max(0, liveNowSec - item.updatedAt)
        : null;
    return (
      <div key={`${item.projectId}:${item.code}`} className="dc-ready-row">
        <div className="dc-ready-row-top">
          <span className="dc-ready-code-wrap">
            <CardKindGlyph kind={item.cardKind} />
            <button
              type="button"
              className="vl-card-title-btn vl-stretched-trigger dc-ready-code mono"
              onClick={() => handleOpenCardFromMission(item.code, item.projectId)}
            >
              <span className="vl-truncate-text" title={`${item.projectId}:${item.code}`}>
                {middleTruncate(item.code, 24)}
              </span>
            </button>
            {item.cardKind !== "PROOF" && (
              <span className="dc-ready-kind">{CARD_KIND_LABELS[item.cardKind] || item.cardKind}</span>
            )}
          </span>
          <span
            className="dc-ready-wait mono"
            title={item.updatedAt ? `就绪于 ${clockTime(item.updatedAt, true)}` : undefined}
          >
            {formatCompactElapsed(readyWaitSec)}
          </span>
        </div>
        <div className="dc-ready-meta">
          <span
            className="dc-ready-title-text"
            title={`${CARD_KIND_LABELS[item.cardKind] || item.cardKind} · ${item.title}`}
          >
            {item.title}
          </span>
          {user && onLaunchAgent && (
            <button
              type="button"
              className="dc-ready-dispatch"
              title="启动托管 Agent 领取此卡片"
              onClick={e => {
                e.stopPropagation();
                onLaunchAgent(item.projectId, item.code);
              }}
            >
              <Bot size={10} /> 派单
            </button>
          )}
        </div>
      </div>
    );
  };

  const scopedActiveJobsCount = activeJobsAll.filter(j => !projectFilter || j.projectId === projectFilter).length;
  const scopedClaimsCount = (ops?.claims || []).filter(c => !projectFilter || c.projectId === projectFilter).length;
  const scopedReadyCount = readyCardsAll.filter(item => !projectFilter || item.projectId === projectFilter).length;
  const scopedActiveAgentCount = agentCounts?.activeCount ?? 0;
  const backendRecentTotal = ops?.finishedJobsCount ?? null;
  const activeFilterCount = activeFilterChips.length;

  return (
    <section className="vl-main-workspace full-bleed dc-workspace" aria-label="调度中心">
      {/* Open Masthead (ComputeGrid-aligned 7px action buttons) */}
      {view !== "analytics" && (
        <header className="dc-masthead">
        <div className="dc-masthead-left">
          <h1>调度中心</h1>
          <div className="dc-view-tabs" role="tablist" aria-label="调度中心主视图">
            <button
              type="button"
              role="tab"
              aria-selected={view === "board"}
              className={`dc-view-tab${view === "board" ? " is-active" : ""}`}
              onClick={() => setView("board")}
            >
              <span>证明卡</span>
              {ops && <span className="dc-view-count mono">{scopedClaimsCount}</span>}
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={view === "jobs"}
              className={`dc-view-tab${view === "jobs" ? " is-active" : ""}`}
              onClick={() => setView("jobs")}
            >
              <span>作业</span>
              {ops && <span className="dc-view-count mono">{scopedActiveJobsCount}</span>}
            </button>
          </div>
          <span className="dc-masthead-stats mono">
            {ops ? (
              <>
                托管 <b>{scopedActiveAgentCount}</b>
                {" · "}在线算力 <b>{ops.onlineWorkers}</b>
              </>
            ) : (
              "加载中…"
            )}
          </span>
        </div>

        <div className="dc-masthead-right">
          <button
            type="button"
            className={`dc-action-btn${view === "history" ? " is-active" : ""}`}
            onClick={() => setView(v => (v === "history" ? "board" : "history"))}
            title="查看历史作业记录"
          >
            <History size={13} />
            <span>历史</span>
            {backendRecentTotal != null && (
              <span className="dc-nav-count mono">{formatCompactCount(backendRecentTotal)}</span>
            )}
          </button>
          <button
            type="button"
            className="dc-action-btn"
            onClick={() => setView("analytics")}
            title="查看耗时与吞吐分析"
          >
            <BarChart3 size={13} />
            <span>耗时分析</span>
          </button>
          {user && onLaunchAgent && (
            <button
              type="button"
              className="vl-btn sm primary dc-cta-btn"
              onClick={() => onLaunchAgent(projectFilter, null)}
            >
              <Plus size={13} />
              <span>启动 Agent</span>
            </button>
          )}
        </div>
        </header>
      )}

      {opsError && view !== "analytics" && <p className="vl-error">{opsError}</p>}
      {ops?.warnings?.length && view !== "analytics" ? (
        <div className="vl-notice">{ops.warnings.join("；")}</div>
      ) : null}

      {/* PRIMARY VIEW: Unified Active + Managed Cards Grid & Right Sticky READY Rail */}
      {view === "board" && (
        <div className="dc-workspace-grid">
          <div className="dc-main-col">
            <div className="dc-filter-strip">
              <div className="dc-filter-left">
                {projects.length > 0 && (
                  <div className="dc-filter-proj">
                    <VlSelect
                      size="sm"
                      ariaLabel="按项目筛选调度中心"
                      value={projectFilter}
                      options={projectFilterOptions}
                      onChange={setProjectFilter}
                    />
                  </div>
                )}
                <SearchInput
                  className="dc-search"
                  iconSize={13}
                  clearable
                  value={searchQuery}
                  onChange={setSearchQuery}
                  placeholder="搜索卡号 / 节点 / 提供者 / 模型…"
                  ariaLabel="搜索调度中心卡片与队列"
                />

                <div className="dc-filter-menu-wrap" ref={filterWrapRef}>
                  <button
                    type="button"
                    className={`dc-filter-trigger${activeFilterCount > 0 || filterPopoverOpen ? " is-active" : ""}`}
                    aria-expanded={filterPopoverOpen}
                    aria-haspopup="dialog"
                    onClick={() => setFilterPopoverOpen(o => !o)}
                  >
                    <SlidersHorizontal size={13} />
                    <span>筛选</span>
                    {activeFilterCount > 0 && <span className="dc-filter-badge mono">{activeFilterCount}</span>}
                    <ChevronDown size={12} />
                  </button>

                  {filterPopoverOpen && (
                    <div className="dc-filter-popover" role="dialog" aria-label="多维筛选条件">
                      <div className="dc-fp-section">
                        <span className="dc-fp-label">来源</span>
                        <div className="dc-fp-pills">
                          {(["all", "managed", "external"] as const).map(src => (
                            <button
                              key={src}
                              type="button"
                              className={`dc-fp-pill${sourceFilter === src ? " is-active" : ""}`}
                              onClick={() => setSourceFilter(src)}
                            >
                              {SOURCE_FILTER_LABELS[src]}
                            </button>
                          ))}
                        </div>
                      </div>

                      <div className="dc-fp-section">
                        <span className="dc-fp-label">状态</span>
                        <div className="dc-fp-pills">
                          {(["all", "accepting", "diagnostic", "queued", "implementing", "waiting", "finished_managed"] as const).map(st => (
                            <button
                              key={st}
                              type="button"
                              className={`dc-fp-pill${statusFilter === st ? " is-active" : ""}`}
                              onClick={() => {
                                setStatusFilter(st);
                                if (st === "finished_managed") setIncludeFinishedManaged(true);
                              }}
                            >
                              {STATUS_FILTER_LABELS[st]}
                            </button>
                          ))}
                        </div>
                      </div>

                      <div className="dc-fp-selects">
                        <div className="dc-fp-field">
                          <span className="dc-fp-label">提供者</span>
                          <VlSelect
                            size="sm"
                            ariaLabel="按提供者筛选"
                            value={providerFilter}
                            options={providerOptions}
                            onChange={setProviderFilter}
                          />
                        </div>
                        <div className="dc-fp-field">
                          <span className="dc-fp-label">模型</span>
                          <VlSelect
                            size="sm"
                            ariaLabel="按模型筛选"
                            value={modelFamilyFilter}
                            options={modelFamilyOptions}
                            onChange={v => setModelFamilyFilter(v as ModelFamily | "")}
                          />
                        </div>
                        <div className="dc-fp-field">
                          <span className="dc-fp-label">算力节点</span>
                          <VlSelect
                            size="sm"
                            ariaLabel="按算力节点筛选"
                            value={workerFilter}
                            options={workerOptions}
                            onChange={setWorkerFilter}
                          />
                        </div>
                        <div className="dc-fp-field">
                          <span className="dc-fp-label">排序方式</span>
                          <VlSelect<SortBy>
                            size="sm"
                            ariaLabel="排序方式"
                            value={sortBy}
                            options={[
                              { value: "status", label: SORT_LABELS.status },
                              { value: "longest", label: SORT_LABELS.longest },
                              { value: "newest", label: SORT_LABELS.newest },
                            ]}
                            onChange={setSortBy}
                          />
                        </div>
                      </div>

                      <div className="dc-fp-foot">
                        <div className="dc-fp-checks">
                          {user && <VlCheckbox checked={onlyMyAgents} onChange={setOnlyMyAgents} label="仅看我的" />}
                          <VlCheckbox
                            checked={includeFinishedManaged}
                            onChange={checked => {
                              setIncludeFinishedManaged(checked);
                              if (!checked && statusFilter === "finished_managed") setStatusFilter("all");
                            }}
                            label="含已结束托管"
                          />
                        </div>
                        {activeFilterCount > 0 && (
                          <button type="button" className="dc-af-clear" onClick={resetPopoverFilters}>
                            重置
                          </button>
                        )}
                      </div>
                    </div>
                  )}
                </div>
              </div>

              <div className="dc-filter-right">
                <div className="dc-density-seg" role="group" aria-label="卡片密度">
                  <button
                    type="button"
                    className={`dc-density-opt${!denseCards ? " is-active" : ""}`}
                    onClick={() => setDenseCards(false)}
                    title="轻盈卡片视图"
                  >
                    <LayoutGrid size={12} />
                    <span>轻盈</span>
                  </button>
                  <button
                    type="button"
                    className={`dc-density-opt${denseCards ? " is-active" : ""}`}
                    onClick={() => setDenseCards(true)}
                    title="紧凑多卡视图"
                  >
                    <List size={12} />
                    <span>紧凑</span>
                  </button>
                </div>
              </div>
            </div>

            {activeFilterChips.length > 0 && (
              <div className="dc-active-filters" aria-label="当前生效筛选">
                {activeFilterChips.map(chip => (
                  <button key={chip.key} type="button" className="dc-af-chip" onClick={chip.onClear} title="移除此筛选">
                    <span>{chip.label}</span>
                    <X size={11} />
                  </button>
                ))}
                <button type="button" className="dc-af-clear" onClick={resetPopoverFilters}>
                  重置全部
                </button>
              </div>
            )}

            {/* Whisper-thin strip ONLY for session-less jobs (REBUILD / autoDomino) */}
            {systemJobs.length > 0 && (
              <div className="dc-sys-jobs" aria-label="系统与无会话作业">
                {systemJobs.map(j => {
                  const st = j.state.toLowerCase();
                  const prog = computeActiveCardProgress(j);
                  const tone = FORMAL_JOB_KINDS.has(j.kind.toUpperCase()) ? "ochre" : "celadon";
                  const elapsed = Math.max(0, liveNowSec - j.createdAt);
                  return (
                    <div key={j.id} className="dc-sys-job-row">
                      <div className="dc-sys-job-main">
                        <span className={`dc-status-chip tone-${st === "queued" ? "muted" : tone} mono`}>
                          <CardStatusRing mode={st === "queued" ? "queued" : prog.pct != null ? "progress" : "active"} pct={prog.pct} size={12} />
                          <span>{j.kind}{j.autoDomino ? " · 多米诺" : ""}</span>
                        </span>
                        <button
                          type="button"
                          className="vl-card-title-btn vl-stretched-trigger mono"
                          style={{ fontSize: 12.5, fontWeight: 600 }}
                          onClick={() => openJobDrawer(j.id, "overview")}
                        >
                          <span className="vl-truncate-text">{j.projectId}:{j.cardCode}</span>
                        </button>
                        <span className="mono" style={{ fontSize: 11.5, color: "var(--dc-muted)" }}>
                          {prog.countText || prog.label}
                        </span>
                      </div>
                      <div className="dc-sys-job-meta mono">
                        {j.workerNodeName && <span>{j.workerNodeName}</span>}
                        <span>{formatCompactElapsed(elapsed)}</span>
                        {canCancelJob(j) && (
                          <button
                            type="button"
                            className="dc-icon-op"
                            aria-label="取消系统作业"
                            title="取消作业"
                            disabled={busyOpsKey === `job:${j.id}`}
                            onClick={e => {
                              e.stopPropagation();
                              void handleCancelJob(j);
                            }}
                          >
                            <XCircle size={13} />
                          </button>
                        )}
                      </div>
                    </div>
                  );
                })}
              </div>
            )}

            {!ops && !opsError ? (
              <DispatchCardsSkeleton label="正在加载调度中心实时状态…" />
            ) : filteredUnifiedItems.length === 0 ? (
              <div className="dc-empty">
                <span>
                  {normalizedQuery || projectFilter || activeFilterCount > 0
                    ? "当前筛选条件下暂无匹配的进行中或托管卡片。"
                    : "当前暂无进行中的任务卡片，可从右侧「可领取」队列直接派单。"}
                </span>
                {activeFilterCount > 0 ? (
                  <button type="button" className="vl-btn sm" onClick={resetPopoverFilters}>
                    清除筛选条件
                  </button>
                ) : user && onLaunchAgent && !normalizedQuery ? (
                  <button type="button" className="vl-btn sm" onClick={() => onLaunchAgent(projectFilter, null)}>
                    <Bot size={13} /> 启动托管 Agent
                  </button>
                ) : null}
              </div>
            ) : (
              <div className={`dc-cards-grid${denseCards ? " is-dense" : ""}`}>
                {filteredUnifiedItems.map(item => (item.kind === "claim" ? renderClaimCard(item) : renderAgentCard(item)))}
              </div>
            )}

            {showFinishedManaged && (
              <InfiniteListFooter
                sentinelRef={agentList.sentinelRef}
                loadedCount={agentList.items.length}
                totalSize={agentList.totalSize}
                hasMore={agentList.hasMore}
                loadingMore={agentList.loadingMore}
                error={agentList.error}
                unit="托管记录"
                onLoadMore={() => void agentList.loadMore()}
                onRetry={agentList.retry}
              />
            )}
          </div>

          {/* Right Sticky READY Queue Rail (1A Project Accordion + Independent Filter) */}
          <aside className="dc-ready-rail" aria-label="可领取任务卡队列">
            <div className="dc-ready-head">
              <span className="dc-ready-title">
                <span>可领取</span>
                <span className="dc-ready-count mono">
                  {ops
                    ? filteredReadyCards.length !== scopedReadyCount
                      ? `${filteredReadyCards.length}/${scopedReadyCount}`
                      : `${scopedReadyCount.toLocaleString()}`
                    : "—"}
                </span>
              </span>
              <div className="dc-ready-head-actions">
                <button
                  type="button"
                  className={`dc-ready-icon-btn${readySearchOpen || readySearch.trim() ? " is-active" : ""}`}
                  aria-label="搜索可领取卡片"
                  title="搜索可领取卡片"
                  onClick={() => setReadySearchOpen(o => !o)}
                >
                  <Search size={13} />
                </button>
                <button
                  type="button"
                  className={`dc-ready-icon-btn${readyFilterOpen || readyKindFilter || readySort !== "wait" ? " is-active" : ""}`}
                  aria-label="筛选可领取卡片"
                  title="按类型与排序筛选"
                  onClick={() => setReadyFilterOpen(o => !o)}
                >
                  <SlidersHorizontal size={13} />
                  {(readyKindFilter || readySort !== "wait") && <i className="dc-ready-dot" aria-hidden="true" />}
                </button>
                {readyGroups.length > 1 && (() => {
                  const allOpen = readyGroups.every((g, idx) =>
                    readyExpandedMap[g.projectId] !== undefined
                      ? readyExpandedMap[g.projectId]
                      : Boolean(projectFilter || readySearch.trim() || filteredReadyCards.length <= 12 || idx === 0),
                  );
                  return (
                    <button
                      type="button"
                      className="dc-ready-icon-btn"
                      aria-label={allOpen ? "全部收起" : "全部展开"}
                      title={allOpen ? "收起全部项目分组" : "展开全部项目分组"}
                      onClick={() => {
                        const next: Record<string, boolean> = {};
                        for (const g of readyGroups) next[g.projectId] = !allOpen;
                        setReadyExpandedMap(next);
                      }}
                    >
                      <ChevronsUpDown size={13} />
                    </button>
                  );
                })()}
              </div>
            </div>

            {(readySearchOpen || readyFilterOpen) && (
              <div className="dc-ready-controls">
                {readySearchOpen && (
                  <SearchInput
                    className="dc-ready-search"
                    iconSize={12}
                    clearable
                    value={readySearch}
                    onChange={setReadySearch}
                    placeholder="过滤可领取卡号 / 标题…"
                    ariaLabel="独立过滤可领取卡片"
                  />
                )}
                {readyFilterOpen && (
                  <>
                    <div className="dc-ready-pills" role="group" aria-label="按卡片类型筛选">
                      {([
                        ["", "全部"],
                        ["PROOF", "证明"],
                        ["SPEC", "规格"],
                        ["MILESTONE", "里程碑"],
                        ["TERMINAL", "终极"],
                        ["MAINTENANCE", "维护"],
                      ] as const).map(([val, label]) => (
                        <button
                          key={val || "all"}
                          type="button"
                          className={`dc-ready-pill${readyKindFilter === val ? " is-active" : ""}`}
                          onClick={() => setReadyKindFilter(val)}
                        >
                          {label}
                        </button>
                      ))}
                    </div>
                    <div className="dc-ready-sort-row">
                      <span>排序</span>
                      <div className="dc-ready-sort-opts">
                        {([
                          ["wait", "等待最久"],
                          ["newest", "最新就绪"],
                          ["deps", "依赖最少"],
                        ] as const).map(([val, label]) => (
                          <button
                            key={val}
                            type="button"
                            className={`dc-ready-sort-btn${readySort === val ? " is-active" : ""}`}
                            onClick={() => setReadySort(val)}
                          >
                            {label}
                          </button>
                        ))}
                      </div>
                    </div>
                  </>
                )}
              </div>
            )}

            {readyHasFilter && (
              <div className="dc-ready-chips" aria-label="可领取生效筛选">
                {readyKindFilter && (
                  <button
                    type="button"
                    className="dc-af-chip"
                    onClick={() => setReadyKindFilter("")}
                    title="移除类型筛选"
                  >
                    <span>类型：{CARD_KIND_LABELS[readyKindFilter] || readyKindFilter}</span>
                    <X size={10} />
                  </button>
                )}
                {readySort !== "wait" && (
                  <button
                    type="button"
                    className="dc-af-chip"
                    onClick={() => setReadySort("wait")}
                    title="恢复等待最久排序"
                  >
                    <span>排序：{readySort === "newest" ? "最新就绪" : "依赖最少"}</span>
                    <X size={10} />
                  </button>
                )}
                {readySearch.trim() && (
                  <button
                    type="button"
                    className="dc-af-chip"
                    onClick={() => setReadySearch("")}
                    title="清空可领取搜索"
                  >
                    <span>词：{readySearch.trim()}</span>
                    <X size={10} />
                  </button>
                )}
              </div>
            )}

            {!ops ? (
              <div className="dc-ready-list">
                {[1, 2, 3, 4].map(i => (
                  <div key={i} className="dc-ready-row" aria-hidden="true">
                    <span className="vl-inline-skel" style={{ width: "62%" }} />
                    <span className="vl-inline-skel" style={{ width: "86%" }} />
                  </div>
                ))}
              </div>
            ) : readyGroups.length === 0 ? (
              <div className="dc-ready-empty">
                {normalizedQuery || projectFilter || readyHasFilter ? "没有匹配的可领取卡片" : "当前暂无可领取（READY）卡片"}
              </div>
            ) : (
              <div className="dc-ready-list">
                {readyGroups.map((group, idx) => {
                  const isOpen =
                    readyExpandedMap[group.projectId] !== undefined
                      ? readyExpandedMap[group.projectId]
                      : readyGroups.length === 1 ||
                        Boolean(projectFilter) ||
                        Boolean(readySearch.trim()) ||
                        filteredReadyCards.length <= 12 ||
                        idx === 0;
                  return (
                    <section key={group.projectId} className="dc-ready-group">
                      <div className="dc-ready-group-head">
                        <button
                          type="button"
                          className="dc-rg-toggle"
                          aria-expanded={isOpen}
                          onClick={() =>
                            setReadyExpandedMap(prev => ({
                              ...prev,
                              [group.projectId]: !isOpen,
                            }))
                          }
                        >
                          <ChevronRight size={12} className={`dc-rg-chev${isOpen ? " is-open" : ""}`} />
                          <span className="dc-rg-name mono" title={group.projectId}>
                            {group.projectId}
                          </span>
                          <span className="dc-rg-count mono">{group.items.length}</span>
                        </button>
                        {user && onLaunchAgent && (
                          <button
                            type="button"
                            className="dc-rg-dispatch"
                            title={`启动托管 Agent 领取 ${group.projectId} 卡片`}
                            onClick={() => onLaunchAgent(group.projectId, null)}
                          >
                            <Bot size={10} /> 派单
                          </button>
                        )}
                      </div>
                      {isOpen && (
                        <div className="dc-ready-group-body">
                          {group.items.map(renderReadyRailRow)}
                        </div>
                      )}
                    </section>
                  );
                })}
              </div>
            )}
          </aside>
        </div>
      )}

      {/* SUBVIEW: Independent Active Jobs Overview (验收 | 诊断与检查) */}
      {view === "jobs" && (
        <DispatchJobsView
          activeJobs={activeJobsAll}
          loading={!ops && !opsError}
          projects={projects}
          projectFilter={projectFilter}
          onProjectFilterChange={setProjectFilter}
          searchQuery={searchQuery}
          onSearchQueryChange={setSearchQuery}
          debouncedQuery={debouncedQuery}
          authVersion={authVersion}
          liveNowSec={liveNowSec}
          activeJobId={activeJobId}
          busyOpsKey={busyOpsKey}
          canCancelJob={canCancelJob}
          onCancelJob={job => { void handleCancelJob(job); }}
          onOpenJobDetail={(jobId, fallback) =>
            onOpenJobDetail(jobId, "overview", fallback ?? allJobs.find(j => j.id === jobId) ?? null)
          }
          onOpenCardDossier={handleOpenCardFromMission}
        />
      )}

      {/* SUBVIEW: History Jobs (1A Hairline Ledger + 2A Single-Row Filter Popover) */}
      {view === "history" && (() => {
        const stateLabels: Record<HistoryStateFilter, string> = {
          all: "全部结果",
          succeeded: "已通过",
          failed: "失败",
          cancelled: "已取消",
        };
        const dominoLabels: Record<HistoryDominoFilter, string> = {
          all: "全部",
          true: "仅多米诺",
          false: "非多米诺",
        };
        const chips: { key: string; label: string; onClear: () => void }[] = [];
        if (historyStateFilter !== "all") {
          chips.push({ key: "hstate", label: `结果：${stateLabels[historyStateFilter]}`, onClear: () => setHistoryStateFilter("all") });
        }
        if (projectFilter) {
          chips.push({ key: "hproj", label: `项目：${projectFilter}`, onClear: () => setProjectFilter("") });
        }
        if (historyDominoFilter !== "all") {
          chips.push({ key: "hdom", label: `多米诺：${dominoLabels[historyDominoFilter]}`, onClear: () => setHistoryDominoFilter("all") });
        }
        const resetHistoryFilters = () => {
          setHistoryStateFilter("all");
          setHistoryDominoFilter("all");
          setProjectFilter("");
        };
        return (
          <div className="dc-hist-view">
            <div className="dc-hist-bar">
              <div className="dc-hist-bar-left">
                <button type="button" className="dc-back-btn" onClick={() => setView("board")}>
                  <ArrowLeft size={13} /> 返回
                </button>
                <h2>历史作业</h2>
                {backendRecentTotal != null && (
                  <span className="dc-nav-count mono">{backendRecentTotal.toLocaleString()}</span>
                )}
                <div className="dc-hist-tabs" role="tablist" aria-label="历史作业分类">
                  {([
                    ["all", "全部"],
                    ["acceptance", "验收"],
                    ["typecheck", "类型检查"],
                    ["diagnostic", "诊断"],
                  ] as const).map(([val, label]) => (
                    <button
                      key={val}
                      type="button"
                      role="tab"
                      aria-selected={historySub === val}
                      className={`dc-hist-tab${historySub === val ? " is-active" : ""}`}
                      onClick={() => setHistorySub(val)}
                    >
                      {label}
                    </button>
                  ))}
                </div>
              </div>

              <div className="dc-hist-bar-right">
                <SearchInput
                  className="dc-search"
                  iconSize={13}
                  clearable
                  value={searchQuery}
                  onChange={setSearchQuery}
                  placeholder="搜索卡号 / 节点 / 持有者…"
                  ariaLabel="搜索历史作业"
                />
                <div className="dc-filter-menu-wrap" ref={historyFilterWrapRef}>
                  <button
                    type="button"
                    className={`dc-filter-trigger${chips.length > 0 || historyFilterOpen ? " is-active" : ""}`}
                    aria-expanded={historyFilterOpen}
                    aria-haspopup="dialog"
                    onClick={() => setHistoryFilterOpen(o => !o)}
                  >
                    <SlidersHorizontal size={13} />
                    <span>筛选</span>
                    {chips.length > 0 && <span className="dc-filter-badge mono">{chips.length}</span>}
                    <ChevronDown size={12} />
                  </button>

                  {historyFilterOpen && (
                    <div className="dc-filter-popover is-right" role="dialog" aria-label="历史作业筛选条件">
                      <div className="dc-fp-section">
                        <span className="dc-fp-label">结果</span>
                        <div className="dc-fp-pills">
                          {(["all", "succeeded", "failed", "cancelled"] as const).map(st => (
                            <button
                              key={st}
                              type="button"
                              className={`dc-fp-pill${historyStateFilter === st ? " is-active" : ""}`}
                              onClick={() => setHistoryStateFilter(st)}
                            >
                              {stateLabels[st]}
                            </button>
                          ))}
                        </div>
                      </div>

                      <div className="dc-fp-section">
                        <span className="dc-fp-label">多米诺自动验收</span>
                        <div className="dc-fp-pills">
                          {(["all", "true", "false"] as const).map(dm => (
                            <button
                              key={dm}
                              type="button"
                              className={`dc-fp-pill${historyDominoFilter === dm ? " is-active" : ""}`}
                              onClick={() => setHistoryDominoFilter(dm)}
                            >
                              {dominoLabels[dm]}
                            </button>
                          ))}
                        </div>
                      </div>

                      {projects.length > 0 && (
                        <div className="dc-fp-field">
                          <span className="dc-fp-label">项目</span>
                          <VlSelect
                            size="sm"
                            ariaLabel="按项目筛选历史作业"
                            value={projectFilter}
                            options={projectFilterOptions}
                            onChange={setProjectFilter}
                          />
                        </div>
                      )}

                      {chips.length > 0 && (
                        <div className="dc-fp-foot">
                          <button type="button" className="dc-af-clear" onClick={resetHistoryFilters}>
                            重置筛选
                          </button>
                        </div>
                      )}
                    </div>
                  )}
                </div>
              </div>
            </div>

            {chips.length > 0 && (
              <div className="dc-active-filters" aria-label="当前生效筛选">
                {chips.map(chip => (
                  <button key={chip.key} type="button" className="dc-af-chip" onClick={chip.onClear} title="移除此筛选">
                    <span>{chip.label}</span>
                    <X size={11} />
                  </button>
                ))}
                <button type="button" className="dc-af-clear" onClick={resetHistoryFilters}>
                  重置全部
                </button>
              </div>
            )}

            {historyList.initialLoading && historyList.items.length === 0 ? (
              <HistoryLedgerSkeleton label="正在加载调度中心历史作业数据…" />
            ) : (
              <>
                {historyList.items.length === 0 ? (
                  !historyList.error && (
                    <div className="dc-empty">
                      <span>当前筛选条件下暂无历史作业记录。</span>
                      {chips.length > 0 && (
                        <button type="button" className="vl-btn sm" onClick={resetHistoryFilters}>
                          清除筛选条件
                        </button>
                      )}
                    </div>
                  )
                ) : (
                  <div className="dc-hist-ledger">{historyList.items.map(renderHistoryJobRow)}</div>
                )}

                <InfiniteListFooter
                  sentinelRef={historyList.sentinelRef}
                  loadedCount={historyList.items.length}
                  totalSize={historyList.totalSize}
                  hasMore={historyList.hasMore}
                  loadingMore={historyList.loadingMore}
                  error={historyList.error}
                  unit="历史作业"
                  onLoadMore={() => void historyList.loadMore()}
                  onRetry={historyList.retry}
                />
              </>
            )}
          </div>
        );
      })()}

      {/* SUBVIEW: Latency & Throughput Analytics */}
      {view === "analytics" && (
        <div className="mission-board">
          <MissionAnalyticsTab
            authVersion={authVersion}
            onBack={() => setView("board")}
            onOpenJobDrawer={openJobDrawer}
            onOpenCardDossier={handleOpenCardFromMission}
          />
        </div>
      )}
    </section>
  );
}
