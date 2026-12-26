import { useCallback, useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { BarChart3, Bot, MoreHorizontal, Terminal } from "lucide-react";
import { apiFetch, fetchOperationsPage } from "../api";
import {
  badgeToneClass,
  CARD_KIND_LABELS,
  isActiveJobState,
  isProjectAdmin,
  JOB_PHASE_LABELS,
  JOB_PHASE_PROGRESS,
  jobStateLabel,
  jobStateTone,
  sessionStatusLabel,
  sessionStatusTone,
} from "../domain";
import {
  clockTime,
  computeProgressPercent,
  durationMs,
  errorMessage,
  finishedJobDurationMs,
  formatProgressPercent,
  liveDuration,
  matchesQuery,
  middleTruncatePath,
} from "../format";
import { SearchInput, SlidingTabs, VlCheckbox, VlSelect } from "../FormControls";
import { promptCancelJob, promptForceCloseSession, useMediaQuery, useNowSec } from "../hooks";
import { replaceQueryParams } from "../navigation";
import { TimingGanttBar } from "../TimingGanttBar";
import { InlineMathText } from "../RenderedMathView";
import type {
  ActiveClaimRow,
  AgentRunStepSseEvent,
  AgentRunSummary,
  JobProgressSseEvent,
  OperationsSnapshot,
  OpsJobRow,
  ProjectSummary,
  ReadyCardRow,
  UserProfile,
} from "../schema";
import { useSseEvents, useSseResource } from "../useSseEvents";
import { agentRunElapsedSec, agentStatusBadge, applyAgentRunStep, formatAgentStopReason, formatTokens, isAgentRunActive, roundOutcomeMeta, totalRunTokens, type ResumeAgentTarget } from "./AgentRunDrawer";
import type { JobDrawerView } from "./JobDetailDrawer";
import { MissionAnalyticsTab } from "./MissionAnalyticsTab";

const OPS_EVENTS = ["jobs_changed", "project_changed", "workers_changed", "agent_runs_changed"] as const;
const AGENT_EVENTS = ["agent_runs_changed"] as const;
const FORMAL_JOB_KINDS = new Set(["ACCEPTANCE", "SPLIT_TYPECHECK", "TERMINAL_TYPECHECK"]);
const HISTORY_PAGE_SIZE = 50;
const MAX_AUTO_FILL_PAGES = 8;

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

type MissionTab = "live" | "analytics";
type ListFilter = "live_focus" | "ready" | "agents" | "history";
type HistorySubFilter = "all" | "formal" | "ordinary";
type HistoryStateFilter = "all" | "succeeded" | "failed" | "cancelled";

function formatJobStageBreakdown(j: OpsJobRow): string | undefined {
  const parts = (
    [["等待", j.waitMs], ["准备", j.prepareMs], ["构建", j.buildMs], ["审计", j.auditMs]] as const
  )
    .filter(([, v]) => v != null)
    .map(([label, v]) => `${label} ${durationMs(v)}`);
  return parts.length > 0 ? parts.join(" · ") : undefined;
}

function MissionCardsSkeleton({ label }: { label: string }) {
  return (
    <div className="mission-card-grid" role="status" aria-label={label}>
      {[1, 2, 3].map(i => (
        <div key={i} className="mission-card" aria-hidden="true">
          <div style={{ display: "flex", justifyContent: "space-between", gap: 8 }}>
            <span className="vl-inline-skel" style={{ width: 112 }} />
            <span className="vl-inline-skel" style={{ width: 56 }} />
          </div>
          <span className="vl-inline-skel" style={{ width: "68%", height: 15 }} />
          <span className="vl-inline-skel" style={{ width: "88%" }} />
          <div style={{ display: "flex", justifyContent: "space-between", gap: 8, marginTop: 4 }}>
            <span className="vl-inline-skel" style={{ width: 96 }} />
            <span className="vl-inline-skel" style={{ width: 64 }} />
          </div>
        </div>
      ))}
    </div>
  );
}

function MissionGridSection({
  dotClass,
  title,
  count,
  hint,
  emptyText,
  children,
}: {
  dotClass: string;
  title: string;
  count: number;
  hint: string;
  emptyText: string;
  children: ReactNode;
}) {
  return (
    <section className="mission-board-section">
      <div className="mission-section-head">
        <span className={`vl-dot ${dotClass}`} />
        <h2>{title}</h2>
        <span className="vl-badge mono">{count}</span>
        <span className="mission-section-hint">{hint}</span>
      </div>
      {count === 0 ? (
        <div className="mission-empty-inline">{emptyText}</div>
      ) : (
        <div className="mission-card-grid">{children}</div>
      )}
    </section>
  );
}

const LAKE_COMPILE_STEP_LABELS = new Set(["编译主库", "编译目标契约", "目标文件编译"]);

function computeActiveCardProgress(j: OpsJobRow): { label: string; pct: number | null; countText?: string } {
  const ph = (j.phase || "").toLowerCase();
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
        countText: `${j.activeStepProgressCurrent!.toLocaleString()} / ${j.activeStepProgressTotal!.toLocaleString()} (${formatProgressPercent(pct)})`,
      };
    }
    if (LAKE_COMPILE_STEP_LABELS.has(j.activeStepLabel)) {
      return { label: j.activeStepLabel, pct: 0, countText: "0%" };
    }
    return { label: j.activeStepLabel, pct: null };
  }
  const fallback = JOB_PHASE_PROGRESS[ph];
  if (fallback) {
    return { label: fallback[1], pct: fallback[0] };
  }
  return { label: jobStateLabel(j.state, j.kind), pct: null };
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
  const [tab, setTab] = useState<MissionTab>(initQs.get("mtab") === "analytics" ? "analytics" : "live");
  const [listFilter, setListFilter] = useState<ListFilter>(() => {
    const f = initQs.get("mfilter");
    return f === "ready" || f === "agents" || f === "history" ? f : "live_focus";
  });
  const [historySub, setHistorySub] = useState<HistorySubFilter>("all");
  const [historyStateFilter, setHistoryStateFilter] = useState<HistoryStateFilter>("all");
  const [projectFilter, setProjectFilter] = useState("");
  const [onlyMyAgents, setOnlyMyAgents] = useState(false);
  const [onlyActiveAgents, setOnlyActiveAgents] = useState(true);
  const isCompact = useMediaQuery("(max-width: 640px)");
  const initialHasQuery = useMemo(() => Boolean(initQs.get("q")?.trim()), [initQs]);
  const autoTabCheckedRef = useRef(false);
  const [searchQuery, setSearchQuery] = useState(() => initQs.get("q") || "");

  useEffect(() => {
    replaceQueryParams({
      mtab: tab === "live" ? null : tab,
      mfilter: tab === "live" && listFilter !== "live_focus" ? listFilter : null,
      q: tab === "live" && searchQuery.trim() ? searchQuery.trim() : null,
      ...(tab !== "analytics" ? { mwin: null } : {}),
    });
  }, [tab, listFilter, searchQuery]);

  const [busyJobId, setBusyJobId] = useState<string | null>(null);
  const [busySessionId, setBusySessionId] = useState<string | null>(null);
  const [openMenuKey, setOpenMenuKey] = useState<string | null>(null);
  const [notice, setNotice] = useState("");

  useEffect(() => {
    if (!openMenuKey) return;
    const onDocClick = () => setOpenMenuKey(null);
    const onKey = (e: KeyboardEvent) => { if (e.key === "Escape") { e.preventDefault(); e.stopPropagation(); setOpenMenuKey(null); } };
    document.addEventListener("click", onDocClick);
    window.addEventListener("keydown", onKey, true);
    return () => {
      document.removeEventListener("click", onDocClick);
      window.removeEventListener("keydown", onKey, true);
    };
  }, [openMenuKey]);

  const opsUrl = useMemo(() => {
    const qs = new URLSearchParams({ count: String(HISTORY_PAGE_SIZE) });
    if (projectFilter) qs.set("projectId", projectFilter);
    return `/api/operations?${qs.toString()}`;
  }, [projectFilter]);

  const handleJobProgress = useCallback(
    (
      ev: JobProgressSseEvent,
      updateOps: (updater: (prev: OperationsSnapshot | undefined) => OperationsSnapshot | undefined) => void,
    ) => {
      updateOps(prev => {
        if (!prev) return prev;
        const idx = prev.activeJobs.findIndex(j => j.id === ev.jobId);
        if (idx < 0) return prev;
        const cur = prev.activeJobs[idx];
        const nextLabel = ev.activeStepLabel ?? null;
        const nextCur = ev.activeStepProgressCurrent ?? null;
        const nextTot = ev.activeStepProgressTotal ?? null;
        const nextUnit = ev.activeStepProgressUnit ?? null;
        if (
          cur.phase === ev.phase &&
          cur.attempt === ev.attempt &&
          cur.activeStepLabel === nextLabel &&
          cur.activeStepProgressCurrent === nextCur &&
          cur.activeStepProgressTotal === nextTot &&
          cur.activeStepProgressUnit === nextUnit
        ) {
          return prev;
        }
        const nextActive = prev.activeJobs.slice();
        nextActive[idx] = {
          ...cur,
          attempt: ev.attempt,
          phase: ev.phase,
          activeStepLabel: nextLabel,
          activeStepProgressCurrent: nextCur,
          activeStepProgressTotal: nextTot,
          activeStepProgressUnit: nextUnit,
        };
        return { ...prev, activeJobs: nextActive };
      });
    },
    [],
  );

  const { data: ops, dataUrl: opsDataUrl, error: opsError, setError: setOpsError, refresh: refreshOps } =
    useSseResource<OperationsSnapshot>({
      url: opsUrl,
      events: OPS_EVENTS,
      enabled: tab === "live",
      authVersion,
      errorMessage: "无法读取运行台实时作业状态。",
      onJobProgress: handleJobProgress,
    });

  // Infinite-scroll pagination state for history pages beyond page 1 (begin >= 50)
  const [extraHistoryJobs, setExtraHistoryJobs] = useState<OpsJobRow[]>([]);
  const [historyNextBegin, setHistoryNextBegin] = useState<number | null>(null);
  const [historyHasMoreOverride, setHistoryHasMoreOverride] = useState<boolean | null>(null);
  const [historyTotalOverride, setHistoryTotalOverride] = useState<number | null>(null);
  const [historyLoadingMore, setHistoryLoadingMore] = useState(false);
  const [historyLoadError, setHistoryLoadError] = useState("");
  const historySentinelRef = useRef<HTMLDivElement | null>(null);
  const historyAbortRef = useRef<AbortController | null>(null);
  const historyLoadingRef = useRef(false);
  const autoFillStreakRef = useRef(0);
  const historyScopeKey = `${projectFilter}:${authVersion}`;
  const historyScopeKeyRef = useRef(historyScopeKey);
  historyScopeKeyRef.current = historyScopeKey;

  useEffect(() => {
    historyAbortRef.current?.abort();
    historyAbortRef.current = null;
    historyLoadingRef.current = false;
    autoFillStreakRef.current = 0;
    setExtraHistoryJobs([]);
    setHistoryNextBegin(null);
    setHistoryHasMoreOverride(null);
    setHistoryTotalOverride(null);
    setHistoryLoadingMore(false);
    setHistoryLoadError("");
  }, [historyScopeKey]);

  useEffect(() => {
    return () => {
      historyAbortRef.current?.abort();
    };
  }, []);

  const [agentRuns, setAgentRuns] = useState<AgentRunSummary[]>([]);
  const [agentRunsLoading, setAgentRunsLoading] = useState(false);

  const loadAgentRuns = useCallback(async (signal?: AbortSignal) => {
    setAgentRunsLoading(true);
    try {
      const list = await apiFetch<AgentRunSummary[]>("/api/agent/runs?limit=50", { signal });
      if (!signal?.aborted) setAgentRuns(list || []);
    } catch {
      if (!signal?.aborted) setAgentRuns([]);
    } finally {
      if (!signal?.aborted) setAgentRunsLoading(false);
    }
  }, []);

  const handleAgentRunStep = useCallback((ev: AgentRunStepSseEvent) => {
    setAgentRuns(prev => {
      const idx = prev.findIndex(r => r.id === ev.runId);
      if (idx < 0) return prev;
      const next = prev.slice();
      next[idx] = applyAgentRunStep(prev[idx]!, ev);
      return next;
    });
  }, []);

  useSseEvents({
    enabled: tab === "live",
    events: AGENT_EVENTS,
    authVersion,
    onRefresh: async signal => { await loadAgentRuns(signal); },
    onAgentRunStep: handleAgentRunStep,
  });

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

  const opsMatchesScope = Boolean(ops && opsDataUrl === opsUrl);

  const activeJobsAll = ops?.activeJobs || [];

  const page1RecentSlice = ops && opsMatchesScope ? ops.recentJobs : null;
  const page1RecentJobs = page1RecentSlice ? page1RecentSlice.list : [];

  const recentJobsAll = useMemo<OpsJobRow[]>(() => {
    const seen = new Set<string>(activeJobsAll.map(j => j.id));
    const list: OpsJobRow[] = [];
    for (const row of [...page1RecentJobs, ...extraHistoryJobs]) {
      if (!seen.has(row.id)) {
        seen.add(row.id);
        list.push(row);
      }
    }
    list.sort(
      (a, b) =>
        (b.finishedAt ?? b.createdAt) - (a.finishedAt ?? a.createdAt) ||
        b.createdAt - a.createdAt ||
        b.id.localeCompare(a.id),
    );
    return list;
  }, [page1RecentJobs, extraHistoryJobs, activeJobsAll]);

  const effectiveHasMore =
    opsMatchesScope &&
    (historyHasMoreOverride !== null
      ? historyHasMoreOverride
      : Boolean(page1RecentSlice && page1RecentSlice.begin + page1RecentSlice.list.length < page1RecentSlice.totalSize));
  const effectiveNextBegin =
    historyNextBegin !== null
      ? historyNextBegin
      : page1RecentSlice
        ? page1RecentSlice.begin + page1RecentSlice.list.length
        : 0;
  const backendRecentTotal =
    historyTotalOverride ?? (page1RecentSlice ? page1RecentSlice.totalSize : null);

  const loadMoreHistory = useCallback(
    async (manual = false) => {
      if (historyLoadingRef.current || !effectiveHasMore || !opsMatchesScope) return;
      if (manual) autoFillStreakRef.current = 0;
      const scopeAtStart = historyScopeKeyRef.current;
      const requestBegin = effectiveNextBegin;
      historyAbortRef.current?.abort();
      const ac = new AbortController();
      historyAbortRef.current = ac;
      historyLoadingRef.current = true;
      setHistoryLoadingMore(true);
      setHistoryLoadError("");
      try {
        const res = await fetchOperationsPage(
          {
            begin: requestBegin,
            count: HISTORY_PAGE_SIZE,
            projectId: projectFilter || undefined,
          },
          ac.signal,
        );
        if (ac.signal.aborted || historyScopeKeyRef.current !== scopeAtStart) return;
        const slice = res.recentJobs;
        const rows = slice.list;
        setExtraHistoryJobs(prev => {
          if (rows.length === 0) return prev;
          const seen = new Set(prev.map(j => j.id));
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
        setHistoryNextBegin(nextBegin);
        setHistoryHasMoreOverride(rows.length > 0 && nextBegin < slice.totalSize);
        setHistoryTotalOverride(slice.totalSize);
      } catch (err) {
        if (!ac.signal.aborted && historyScopeKeyRef.current === scopeAtStart) {
          setHistoryLoadError(err instanceof Error ? err.message : "加载更多历史作业失败");
        }
      } finally {
        if (historyScopeKeyRef.current === scopeAtStart) {
          historyLoadingRef.current = false;
          setHistoryLoadingMore(false);
        }
      }
    },
    [effectiveHasMore, opsMatchesScope, effectiveNextBegin, projectFilter],
  );

  const allJobs = useMemo<OpsJobRow[]>(
    () => [...activeJobsAll, ...recentJobsAll],
    [activeJobsAll, recentJobsAll],
  );

  const openJobDrawer = useCallback(
    (jobId: string, view: JobDrawerView = "overview") => {
      const fallback = allJobs.find(j => j.id === jobId) || null;
      onOpenJobDetail(jobId, view, fallback);
    },
    [allJobs, onOpenJobDetail],
  );

  // Active in-flight job per session (for reflecting live diagnostic/acceptance status on claimed cards)
  const activeJobBySession = useMemo(() => {
    const map = new Map<string, OpsJobRow>();
    for (const j of activeJobsAll) {
      if (!j.sessionId) continue;
      const prev = map.get(j.sessionId);
      if (!prev || j.createdAt > prev.createdAt) {
        map.set(j.sessionId, j);
      }
    }
    return map;
  }, [activeJobsAll]);

  const canCancelJob = useCallback(
    (row: OpsJobRow) =>
      isActiveJobState(row.state) &&
      (isProjectAdmin(user, row.projectId) ||
        (Boolean(user) && Boolean(row.ownerUsername) && row.ownerUsername === user?.username)),
    [user],
  );

  const runOpsAction = async (
    setBusy: (v: string | null) => void,
    id: string,
    work: () => Promise<boolean>,
    successMsg: string,
  ) => {
    setBusy(id);
    setOpsError("");
    setNotice("");
    try {
      if (!(await work())) return;
      setNotice(successMsg);
      await refreshOps(true);
    } catch (err) {
      setOpsError(errorMessage(err));
    } finally {
      setBusy(null);
    }
  };

  const handleCancelJob = (row: OpsJobRow) =>
    runOpsAction(
      setBusyJobId,
      row.id,
      () => promptCancelJob(row.id, `${row.projectId}:${row.cardCode} (${row.kind})`),
      `已取消作业 ${row.id.slice(0, 8)} (${row.projectId}:${row.cardCode})。`,
    );

  const handleForceCloseClaim = (claim: ActiveClaimRow) =>
    runOpsAction(
      setBusySessionId,
      claim.sessionId,
      () =>
        promptForceCloseSession(
          claim.sessionId,
          `${claim.projectId}:${claim.cardCode} (${claim.sessionId.slice(0, 8)})`,
          "管理员在运行台强制释放",
        ),
      `已强制释放会话 ${claim.sessionId.slice(0, 8)} (${claim.projectId}:${claim.cardCode})。`,
    );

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

  const filteredRecentJobs = useMemo(
    () =>
      recentJobsAll.filter(j => {
        const st = j.state.toLowerCase();
        const matchesState =
          historyStateFilter === "all" ||
          (historyStateFilter === "succeeded" && st === "passed") ||
          (historyStateFilter === "failed" && (st === "failed" || st === "resource_failed")) ||
          (historyStateFilter === "cancelled" && st === "cancelled");
        return (
          (!projectFilter || j.projectId === projectFilter) &&
          (historySub !== "formal" || j.kind === "ACCEPTANCE") &&
          (historySub !== "ordinary" || j.kind !== "ACCEPTANCE") &&
          matchesState &&
          matchesJobSearch(j)
        );
      }),
    [recentJobsAll, projectFilter, historySub, historyStateFilter, matchesJobSearch],
  );

  const filteredClaims = useMemo(
    () =>
      (ops?.claims || [])
        .filter(
          c =>
            (!projectFilter || c.projectId === projectFilter) &&
            matchesQuery(
              normalizedQuery,
              c.projectId,
              c.cardCode,
              c.cardTitle,
              c.ownerUsername,
              c.ownerDisplayName,
              c.sessionId,
              c.agentModel,
            ),
        )
        .sort((a, b) => a.createdAt - b.createdAt || a.sessionId.localeCompare(b.sessionId)),
    [ops?.claims, projectFilter, normalizedQuery],
  );

  const readyCardsAll = ops?.readyCards || [];
  const filteredReadyCards = useMemo(
    () =>
      readyCardsAll.filter(
        item =>
          (!projectFilter || item.projectId === projectFilter) &&
          matchesQuery(normalizedQuery, item.projectId, item.code, item.title, item.targetPath),
      ),
    [readyCardsAll, projectFilter, normalizedQuery],
  );

  const projectFilterOptions = useMemo(
    () => [
      { value: "", label: "全部项目" },
      ...projects.map(p => ({ value: p.id, label: `${p.id} · ${p.title}` })),
    ],
    [projects],
  );

  const serverOffsetSecRef = useRef(0);
  useEffect(() => {
    if (ops?.observedAt) {
      serverOffsetSecRef.current = ops.observedAt - Math.floor(Date.now() / 1000);
    }
  }, [ops?.observedAt]);

  const hasLiveTimers =
    tab === "live" &&
    (activeJobsAll.length > 0 ||
      (ops?.claims.length || 0) > 0 ||
      (listFilter === "ready" && readyCardsAll.length > 0) ||
      (listFilter === "agents" && agentRuns.some(r => isAgentRunActive(r.status))));
  const localNowSec = useNowSec(hasLiveTimers);

  // Reset auto-fill streak when filter/search/tab changes or on manual window scroll
  useEffect(() => {
    autoFillStreakRef.current = 0;
  }, [listFilter, historySub, historyStateFilter, projectFilter, normalizedQuery]);

  useEffect(() => {
    if (tab !== "live" || listFilter !== "history") return;
    const onScroll = () => {
      autoFillStreakRef.current = 0;
    };
    window.addEventListener("scroll", onScroll, { passive: true });
    return () => window.removeEventListener("scroll", onScroll);
  }, [tab, listFilter]);

  // Auto-load next history page when bottom sentinel enters viewport
  useEffect(() => {
    if (tab !== "live" || listFilter !== "history" || !effectiveHasMore || historyLoadError) return;
    const el = historySentinelRef.current;
    if (!el || typeof IntersectionObserver === "undefined") return;
    const observer = new IntersectionObserver(
      entries => {
        if (entries.some(e => e.isIntersecting) && !historyLoadingRef.current) {
          void loadMoreHistory(false);
        }
      },
      { root: null, rootMargin: "280px 0px", threshold: 0 },
    );
    observer.observe(el);
    return () => observer.disconnect();
  }, [tab, listFilter, effectiveHasMore, historyLoadError, loadMoreHistory]);

  // If frontend lane/keyword filtering leaves the sentinel still inside the viewport after a page loads,
  // auto-continue up to MAX_AUTO_FILL_PAGES batches so filtered views don't stall.
  useEffect(() => {
    if (
      tab !== "live" ||
      listFilter !== "history" ||
      !effectiveHasMore ||
      historyLoadingMore ||
      historyLoadError
    ) {
      return;
    }
    const el = historySentinelRef.current;
    if (!el) return;
    const rect = el.getBoundingClientRect();
    if (rect.top <= window.innerHeight + 260 && autoFillStreakRef.current < MAX_AUTO_FILL_PAGES) {
      autoFillStreakRef.current += 1;
      void loadMoreHistory(false);
    }
  }, [
    tab,
    listFilter,
    effectiveHasMore,
    historyLoadingMore,
    historyLoadError,
    filteredRecentJobs.length,
    recentJobsAll.length,
    loadMoreHistory,
  ]);

  const liveNowSec = localNowSec + serverOffsetSecRef.current;
  const activeCount = activeJobsAll.length;

  // When deep-linked with a search query (e.g. AccountView "我的活跃会话") and live_focus has 0 matches,
  // auto-switch to "托管 Agent" if matching agent runs exist so the user lands directly on live sessions.
  useEffect(() => {
    if (autoTabCheckedRef.current || !initialHasQuery || listFilter !== "live_focus" || !ops || agentRunsLoading) return;
    autoTabCheckedRef.current = true;
    if (filteredActiveJobs.length > 0 || filteredClaims.length > 0) return;
    const hasMatchingAgents = agentRuns.some(run =>
      matchesQuery(
        normalizedQuery,
        run.projectId || "全部项目",
        run.username,
        run.targetCardCode,
        ...(run.rounds || []).flatMap(r => [r.cardCode, r.projectId]),
        run.model,
        run.workerNodeName,
      ),
    );
    if (hasMatchingAgents) setListFilter("agents");
  }, [initialHasQuery, listFilter, ops, agentRunsLoading, filteredActiveJobs.length, filteredClaims.length, agentRuns, normalizedQuery]);

  const renderAgentBadge = (runId?: string | null, model?: string | null) =>
    runId ? (
      <button
        type="button"
        className="icon-button mission-card-more-btn"
        aria-label={`查看内置托管 Agent (${model || "Agent"})`}
        title={`内置托管 Agent (${model || "Agent"}) · 点击查看实时轨迹`}
        onClick={e => {
          e.stopPropagation();
          onOpenAgentRun?.(runId);
        }}
      >
        <Bot size={13} />
      </button>
    ) : null;

  const renderJobCard = (j: OpsJobRow) => {
    const st = j.state.toLowerCase();
    const ph = (j.phase || "").toLowerCase();
    const active = isActiveJobState(st);
    const activeElapsedSec = Math.max(0, liveNowSec - j.createdAt);
    const activeWaitSec = j.startedAt != null ? Math.max(0, j.startedAt - j.createdAt) : activeElapsedSec;
    const activeRunSec = j.startedAt != null ? Math.max(0, liveNowSec - j.startedAt) : null;
    const totalDurMs = active ? null : finishedJobDurationMs(j);
    const stageBreakdown = active ? undefined : formatJobStageBreakdown(j);
    const stateText =
      st === "running"
        ? JOB_PHASE_LABELS[ph] || j.phase
        : jobStateLabel(st, j.kind);
    const progress = active ? computeActiveCardProgress(j) : null;
    const selected = activeJobId === j.id;

    return (
      <article
        key={j.id}
        className={`mission-card mission-card-job ${active ? "is-active" : ""} ${selected ? "selected" : ""}`}
      >
        <div className="mission-card-head">
          <div className="mission-card-meta-group">
            <span className={`vl-dot dot-${st}`} />
            <span className="mission-card-proj mono">{j.projectId}</span>
            <span className="vl-badge">{j.kind}</span>
            {j.attempt > 1 && (
              <span className="vl-badge tone-warn mono" title={`已执行第 ${j.attempt} 次尝试`}>
                ×{j.attempt}
              </span>
            )}
          </div>
          <div style={{ display: "inline-flex", alignItems: "center", gap: 6, flexShrink: 0, marginLeft: "auto", whiteSpace: "nowrap" }}>
            {active && (
              <span
                className="mono mission-elapsed is-live"
                title={
                  activeRunSec != null
                    ? `总耗时 ${liveDuration(activeElapsedSec)}（排队 ${liveDuration(activeWaitSec)} · 执行 ${liveDuration(activeRunSec)}）`
                    : `已排队 ${liveDuration(activeWaitSec)}`
                }
              >
                {liveDuration(activeElapsedSec)}
              </span>
            )}
            <span className={badgeToneClass(jobStateTone(st))} style={{ flexShrink: 0 }}>
              {stateText}
            </span>
          </div>
        </div>

        <button
          type="button"
          className="vl-card-title-btn vl-stretched-trigger mission-card-code mono"
          onClick={() => openJobDrawer(j.id, "overview")}
        >
          <span className="vl-truncate-text" title={`${j.projectId}:${j.cardCode}`}>{j.cardCode}</span>
        </button>

        <div className="mission-card-title" title={j.targetPath || j.cardTitle}>
          {j.targetPath ? (
            <span className="mission-card-path mono">{middleTruncatePath(j.targetPath, isCompact ? 34 : 52)}</span>
          ) : (
            <InlineMathText text={j.cardTitle} />
          )}
        </div>

        {active && progress ? (
          <div className="mission-card-progress">
            <div className="mission-card-progress-meta mono">
              <span>{progress.label}</span>
              {progress.countText && <span>{progress.countText}</span>}
            </div>
            <div className="job-step-progress-track">
              <div
                className={`job-step-progress-fill is-running ${progress.pct == null ? "is-indeterminate" : ""}`}
                style={progress.pct != null ? { width: `${progress.pct}%` } : undefined}
              />
            </div>
          </div>
        ) : !active && j.failureReason ? (
          <div className="mission-card-reason mono" title={j.failureReason}>
            {j.failureReason}
          </div>
        ) : !active && (j.waitMs != null || j.buildMs != null) ? (
          <div className="mission-card-gantt">
            <TimingGanttBar
              waitMs={j.waitMs}
              prepareMs={j.prepareMs}
              buildMs={j.buildMs}
              auditMs={j.auditMs}
              totalMs={totalDurMs}
              hideTotal
            />
          </div>
        ) : null}

        <div className="mission-card-foot mono">
          <span className="mission-card-owner" title={`${j.ownerDisplayName || j.ownerUsername || "—"}${j.workerNodeName ? ` · ${j.workerNodeName}` : ""}`}>
            {j.ownerDisplayName || j.ownerUsername || "—"}
            {j.workerNodeName ? ` · ${j.workerNodeName}` : ""}
          </span>
          <div className="mission-card-actions">
            {!active && (
              <>
                <span className="mission-elapsed" title={stageBreakdown}>
                  {durationMs(totalDurMs)}
                </span>
                {j.finishedAt != null && <span>· {clockTime(j.finishedAt, false)}</span>}
              </>
            )}
            {active && renderAgentBadge(j.agentRunId, j.agentModel)}
            {active && canCancelJob(j) && (
              <span className="mission-card-menu-wrap" onClick={e => e.stopPropagation()}>
                <button
                  type="button"
                  className="icon-button mission-card-more-btn"
                  aria-haspopup="menu"
                  aria-expanded={openMenuKey === `job:${j.id}`}
                  aria-label="更多作业操作"
                  title="更多操作（含二次确认）"
                  disabled={busyJobId === j.id}
                  onClick={() => setOpenMenuKey(k => (k === `job:${j.id}` ? null : `job:${j.id}`))}
                >
                  <MoreHorizontal size={14} />
                </button>
                {openMenuKey === `job:${j.id}` && (
                  <div className="mission-card-menu" role="menu">
                    <button
                      type="button"
                      role="menuitem"
                      className="mission-card-menu-item"
                      disabled={busyJobId === j.id}
                      onClick={() => {
                        setOpenMenuKey(null);
                        void handleCancelJob(j);
                      }}
                    >
                      取消作业
                    </button>
                  </div>
                )}
              </span>
            )}
          </div>
        </div>
      </article>
    );
  };

  const renderClaimCard = (c: ActiveClaimRow) => {
    const cState = c.state.toLowerCase();
    const activeSessJob = activeJobBySession.get(c.sessionId) || null;
    const claimStatusLabel = sessionStatusLabel(cState, activeSessJob?.kind, activeSessJob?.state);
    const claimElapsedSec =
      typeof c.createdAt === "number" && Number.isFinite(c.createdAt) && c.createdAt > 0
        ? Math.max(0, liveNowSec - c.createdAt)
        : null;
    const canResume = Boolean(
      user &&
        user.id === c.ownerUserId &&
        cState === "active" &&
        !c.agentRunId &&
        !(activeSessJob && FORMAL_JOB_KINDS.has(activeSessJob.kind)),
    );
    return (
      <article
        key={c.sessionId}
        className={`mission-card mission-card-claim${activeSessionId === c.sessionId ? " selected" : ""}`}
      >
        <div className="mission-card-head">
          <div className="mission-card-meta-group">
            <span className={`vl-dot dot-${cState}`} />
            <span className="mission-card-proj mono">{c.projectId}</span>
          </div>
          <div style={{ display: "inline-flex", alignItems: "center", gap: 6, flexShrink: 0, marginLeft: "auto", whiteSpace: "nowrap" }}>
            <span
              className="mono mission-elapsed is-live"
              title={c.createdAt ? `领取于 ${clockTime(c.createdAt, true)}` : undefined}
            >
              {liveDuration(claimElapsedSec)}
            </span>
            <span
              className={badgeToneClass(sessionStatusTone(cState, activeSessJob?.kind, activeSessJob?.state))}
              style={{ flexShrink: 0 }}
            >
              {claimStatusLabel}
            </span>
          </div>
        </div>

        <button
          type="button"
          className="vl-card-title-btn vl-stretched-trigger mission-card-code mono"
          onClick={() => handleOpenCardFromMission(c.cardCode, c.projectId)}
        >
          <span className="vl-truncate-text" title={`${c.projectId}:${c.cardCode}`}>{c.cardCode}</span>
        </button>

        <div className="mission-card-title" title={c.cardTitle}>
          <InlineMathText text={c.cardTitle} />
        </div>

        <div className="mission-card-foot mono">
          <span className="mission-card-owner" title={`会话 ${c.sessionId}`}>
            {c.ownerDisplayName || c.ownerUsername}
          </span>
          <div className="mission-card-actions">
            {canResume && onResumeSession && (
              <button
                type="button"
                className="vl-btn sm primary"
                style={{ height: 22, padding: "0 7px", fontSize: 11 }}
                title="派托管 Agent 接管此活跃会话续跑"
                onClick={e => {
                  e.stopPropagation();
                  onResumeSession({ projectId: c.projectId, cardCode: c.cardCode, resumeSessionId: c.sessionId });
                }}
              >
                <Bot size={11} /> 续跑
              </button>
            )}
            {renderAgentBadge(c.agentRunId, c.agentModel)}
            <button
              type="button"
              className="vl-btn sm"
              style={{ height: 22, padding: "0 7px", fontSize: 11 }}
              onClick={e => {
                e.stopPropagation();
                onOpenSessionJobs(c);
              }}
            >
              <Terminal size={11} /> 作业
            </button>
            {isProjectAdmin(user, c.projectId) && (
              <span className="mission-card-menu-wrap" onClick={e => e.stopPropagation()}>
                <button
                  type="button"
                  className="icon-button mission-card-more-btn"
                  aria-haspopup="menu"
                  aria-expanded={openMenuKey === `claim:${c.sessionId}`}
                  aria-label="更多会话操作"
                  title="更多操作（含二次确认）"
                  disabled={busySessionId === c.sessionId}
                  onClick={() => setOpenMenuKey(k => (k === `claim:${c.sessionId}` ? null : `claim:${c.sessionId}`))}
                >
                  <MoreHorizontal size={14} />
                </button>
                {openMenuKey === `claim:${c.sessionId}` && (
                  <div className="mission-card-menu" role="menu">
                    <button
                      type="button"
                      role="menuitem"
                      className="mission-card-menu-item"
                      disabled={busySessionId === c.sessionId}
                      onClick={() => {
                        setOpenMenuKey(null);
                        void handleForceCloseClaim(c);
                      }}
                    >
                      强制释放会话
                    </button>
                  </div>
                )}
              </span>
            )}
          </div>
        </div>
      </article>
    );
  };

  const renderReadyCard = (item: ReadyCardRow) => {
    const readyWaitSec =
      typeof item.updatedAt === "number" && Number.isFinite(item.updatedAt) && item.updatedAt > 0
        ? Math.max(0, liveNowSec - item.updatedAt)
        : null;
    return (
      <article
        key={`${item.projectId}:${item.code}`}
        className="mission-card mission-card-ready"
      >
        <div className="mission-card-head">
          <div className="mission-card-meta-group">
            <span className="vl-dot dot-ready" />
            <span className="mission-card-proj mono">{item.projectId}</span>
            <span className="vl-badge">{CARD_KIND_LABELS[item.cardKind] || item.cardKind}</span>
          </div>
          <div style={{ display: "inline-flex", alignItems: "center", gap: 6, flexShrink: 0, marginLeft: "auto", whiteSpace: "nowrap" }}>
            <span
              className="mono mission-elapsed is-live"
              title={item.updatedAt ? `就绪于 ${clockTime(item.updatedAt, true)}` : undefined}
            >
              已等 {liveDuration(readyWaitSec)}
            </span>
            <span className="vl-status-pill" style={{ height: 22, fontSize: 11 }}>
              可领取
            </span>
          </div>
        </div>

        <button
          type="button"
          className="vl-card-title-btn vl-stretched-trigger mission-card-code mono"
          onClick={() => handleOpenCardFromMission(item.code, item.projectId)}
        >
          <span className="vl-truncate-text" title={`${item.projectId}:${item.code}`}>{item.code}</span>
        </button>

        <div className="mission-card-title" title={item.title}>
          <InlineMathText text={item.title} />
        </div>

        <div className="mission-card-foot mono">
          <span className="mission-card-owner" title={item.targetPath || item.ownedPaths[0] || undefined}>
            {item.targetPath ? middleTruncatePath(item.targetPath) : item.ownedPaths[0] ? middleTruncatePath(item.ownedPaths[0]) : `前置依赖 ${item.dependsOnCount} 项`}
          </span>
          <span style={{ fontSize: 11, color: "var(--text-3)", flexShrink: 0 }}>
            档案 →
          </span>
        </div>
      </article>
    );
  };

  const scopedActiveCount = activeJobsAll.filter(j => !projectFilter || j.projectId === projectFilter).length;
  const scopedClaimsCount = (ops?.claims || []).filter(c => !projectFilter || c.projectId === projectFilter).length;
  const scopedReadyCount = readyCardsAll.filter(item => !projectFilter || item.projectId === projectFilter).length;
  const scopedAgentTotal = agentRuns.filter(r => !onlyMyAgents || !user || r.userId === user.id).length;
  const scopedActiveAgentCount = agentRuns.filter(
    r => isAgentRunActive(r.status) && (!onlyMyAgents || !user || r.userId === user.id),
  ).length;
  const totalHistoryFiltered = recentJobsAll.filter(
    j => (!projectFilter || j.projectId === projectFilter) && matchesJobSearch(j),
  ).length;
  const historyTabCountText =
    backendRecentTotal != null
      ? backendRecentTotal.toLocaleString()
      : `${totalHistoryFiltered.toLocaleString()}${effectiveHasMore ? "+" : ""}`;
  const compactHistoryTabCountText =
    backendRecentTotal != null && backendRecentTotal >= 10000
      ? `${(backendRecentTotal / 1000).toFixed(1)}k`
      : historyTabCountText;

  return (
    <section className="vl-main-workspace full-bleed" aria-label="运行台">
      <div className="vl-subview-header">
        <div className="vl-subview-title">
          <div className="eyebrow">
            运行监控 · {ops ? `在线启用节点 ${ops.onlineWorkers} · 活跃作业 ${activeCount} · 领取中 ${ops.claims.length}` : "加载中…"}
          </div>
          <h1>运行台</h1>
        </div>

        <SlidingTabs<MissionTab>
          variant="seg"
          ariaLabel="运行台视图切换"
          value={tab}
          onChange={setTab}
          items={[
            { value: "live", label: <><Terminal size={13} /> 实时作业与终端</> },
            { value: "analytics", label: <><BarChart3 size={13} /> 耗时与吞吐分析</> },
          ]}
        />
      </div>

      {opsError && <p className="vl-error" style={{ marginBottom: 12 }}>{opsError}</p>}
      {notice && <p className="vl-success" style={{ marginBottom: 12 }}>{notice}</p>}
      {ops?.warnings?.length ? (
        <div className="vl-notice" style={{ marginBottom: 12 }}>{ops.warnings.join("；")}</div>
      ) : null}

      {/* SUB-TAB 1: Full-Width Card Board + Slide-over Drawers */}
      {tab === "live" && (
        <div className="mission-board">
          <div className="mission-board-toolbar">
            <div className="mission-board-toolbar-left">
              <SlidingTabs<ListFilter>
                variant="sm"
                ariaLabel="作业与任务列表筛选"
                value={listFilter}
                onChange={setListFilter}
                items={[
                  {
                    value: "live_focus",
                    title: ops ? `运行/排队作业 ${scopedActiveCount} · 领取中会话 ${scopedClaimsCount}` : undefined,
                    label: ops
                      ? (isCompact ? `进行中 (${scopedActiveCount}/${scopedClaimsCount})` : `进行中 (${scopedActiveCount} 作业 / ${scopedClaimsCount} 会话)`)
                      : "进行中",
                  },
                  { value: "ready", label: ops ? `可领取 (${scopedReadyCount.toLocaleString()})` : "可领取" },
                  {
                    value: "agents",
                    title: `托管 Agent（${scopedActiveAgentCount.toLocaleString()} 活跃 / 共 ${scopedAgentTotal.toLocaleString()} 条）`,
                    label: !agentRunsLoading || agentRuns.length > 0
                      ? isCompact
                        ? `托管 Agent (${(scopedActiveAgentCount > 0 ? scopedActiveAgentCount : scopedAgentTotal).toLocaleString()})`
                        : scopedActiveAgentCount > 0
                          ? `托管 Agent (${scopedActiveAgentCount.toLocaleString()} 活跃)`
                          : `托管 Agent (${scopedAgentTotal.toLocaleString()})`
                      : "托管 Agent",
                  },
                  {
                    value: "history",
                    title: ops ? `全量历史作业 ${historyTabCountText} 条` : undefined,
                    label: ops ? `历史 (${isCompact ? compactHistoryTabCountText : historyTabCountText})` : "历史",
                  },
                ]}
              />
            </div>

            <div className="mission-board-toolbar-right">
              {listFilter !== "history" && listFilter !== "agents" && projects.length > 0 && (
                <VlSelect
                  size="sm"
                  ariaLabel="按项目筛选运行台作业"
                  value={projectFilter}
                  options={projectFilterOptions}
                  onChange={setProjectFilter}
                />
              )}
              <SearchInput
                className="mission-board-search"
                iconSize={13}
                clearable
                value={searchQuery}
                onChange={setSearchQuery}
                placeholder="搜索卡号 / 节点 / 持有者…"
                ariaLabel="搜索运行台卡片与作业"
              />
              {listFilter === "agents" && user && onLaunchAgent && (
                <button
                  type="button"
                  className="vl-btn sm primary"
                  onClick={() => onLaunchAgent("", null)}
                >
                  <Bot size={13} /> 启动托管 Agent
                </button>
              )}
            </div>

            {listFilter === "agents" && (
              <div className="mission-board-subrow">
                <SlidingTabs<"active" | "all">
                  variant="sm"
                  ariaLabel="托管 Agent 状态筛选"
                  value={onlyActiveAgents ? "active" : "all"}
                  onChange={v => setOnlyActiveAgents(v === "active")}
                  items={[
                    { value: "active", label: `仅活跃 (${scopedActiveAgentCount.toLocaleString()})` },
                    { value: "all", label: `全部 (${scopedAgentTotal.toLocaleString()})` },
                  ]}
                />
                {user && <VlCheckbox checked={onlyMyAgents} onChange={setOnlyMyAgents} label="仅看我的" />}
              </div>
            )}

            {listFilter === "history" && (
              <div className="mission-board-subrow">
                <SlidingTabs<HistorySubFilter>
                  variant="sm"
                  ariaLabel="历史作业分类"
                  value={historySub}
                  onChange={setHistorySub}
                  items={[
                    { value: "all", label: "全部" },
                    { value: "formal", label: "正式验收" },
                    { value: "ordinary", label: "诊断预检" },
                  ]}
                />
                <VlSelect<HistoryStateFilter>
                  size="sm"
                  ariaLabel="按作业结果筛选"
                  value={historyStateFilter}
                  options={[
                    { value: "all", label: "全部结果" },
                    { value: "succeeded", label: "已通过" },
                    { value: "failed", label: "失败" },
                    { value: "cancelled", label: "已取消" },
                  ]}
                  onChange={setHistoryStateFilter}
                />
                {projects.length > 0 && (
                  <VlSelect
                    size="sm"
                    ariaLabel="按项目筛选历史作业"
                    value={projectFilter}
                    options={projectFilterOptions}
                    onChange={setProjectFilter}
                  />
                )}
              </div>
            )}
          </div>

          {listFilter === "live_focus" && (
            !ops && !opsError ? (
              <MissionCardsSkeleton label="正在加载运行台实时作业数据…" />
            ) : (
            <div className="mission-board-sections">
              <MissionGridSection
                dotClass={filteredActiveJobs.length > 0 ? "dot-running" : "dot-idle"}
                title="运行与排队中作业"
                count={filteredActiveJobs.length}
                hint="点击任意作业卡片在右侧查看多步骤尝试进度与实时日志"
                emptyText="当前无排队或运行中的编译 / 验收 / 重编译作业"
              >
                {filteredActiveJobs.map(renderJobCard)}
              </MissionGridSection>
              <MissionGridSection
                dotClass={filteredClaims.length > 0 ? "dot-active" : "dot-idle"}
                title="领取中任务卡片"
                count={filteredClaims.length}
                hint="点击任意卡片在右侧打开卡片档案"
                emptyText="当前无 Agent 领取中的活跃卡片"
              >
                {filteredClaims.map(renderClaimCard)}
              </MissionGridSection>
            </div>
            )
          )}

          {listFilter === "ready" && (
            !ops ? (
              <MissionCardsSkeleton label="正在加载可领取卡片…" />
            ) : filteredReadyCards.length === 0 ? (
              <div className="mission-empty-inline">当前没有可领取（READY）的任务卡。</div>
            ) : (
              <div className="mission-card-grid">{filteredReadyCards.map(renderReadyCard)}</div>
            )
          )}

          {listFilter === "agents" && (() => {
            const scopedRuns = agentRuns.filter(run => !onlyMyAgents || !user || run.userId === user.id);
            const filteredAgentRuns = scopedRuns
              .filter(run =>
                (!onlyActiveAgents || isAgentRunActive(run.status)) &&
                matchesQuery(
                  normalizedQuery,
                  run.projectId || "全部项目",
                  run.username,
                  run.targetCardCode,
                  ...(run.rounds || []).flatMap(r => [r.cardCode, r.projectId]),
                  run.model, run.workerNodeName, run.status, run.stopReason,
                ),
              )
              .sort((a, b) => Number(isAgentRunActive(b.status)) - Number(isAgentRunActive(a.status)));
            return agentRunsLoading && agentRuns.length === 0 ? (
              <MissionCardsSkeleton label="正在加载托管 Agent 运行记录…" />
            ) : (
              <div className="mission-board-section">
                {filteredAgentRuns.length === 0 ? (
                  <div className="mission-empty-inline">
                    {agentRuns.length === 0
                      ? "暂无内置托管 Agent 运行记录。点击上方「启动托管 Agent」或打开任意 READY 卡片档案派单。"
                      : onlyActiveAgents && scopedAgentTotal > 0 && !normalizedQuery
                        ? "当前暂无运行中的托管 Agent，可切换「全部」查看历史记录。"
                        : "当前筛选条件下暂无匹配的托管 Agent 运行记录。"}
                  </div>
                ) : (
                  <div className="mission-card-grid">
                    {filteredAgentRuns.map(run => {
                  const badge = agentStatusBadge(run.status);
                  const isRunning = isAgentRunActive(run.status);
                  const isMine = Boolean(user && run.userId === user.id);
                  const elapsedSec = agentRunElapsedSec(run, liveNowSec);
                  const rounds = run.rounds || [];
                  const recentRounds = [...rounds].reverse().slice(0, 3);
                  const hiddenCount = Math.max(0, rounds.length - recentRounds.length);
                  const showReason = Boolean(run.stopReason && !(run.status === "COMPLETED" && run.stopReason === "completed"));
                  return (
                    <article
                      key={run.id}
                      className="mission-card agent-run-card"
                    >
                      <div className="mission-card-head">
                        <div className="mission-card-id-group">
                          <Bot size={14} style={{ flexShrink: 0, color: "var(--text-2)" }} />
                          <button
                            type="button"
                            className="vl-card-title-btn vl-stretched-trigger agent-run-scope"
                            aria-label={`打开托管 Agent：${run.projectId || "全部项目"} · ${run.model || "Agent"}${run.targetCardCode ? ` · ${run.targetCardCode}` : ""}`}
                            onClick={() => onOpenAgentRun?.(run.id)}
                          >
                            <span className="vl-truncate-text" title={run.projectId || "全部项目"}>{run.projectId || "全部项目"}</span>
                          </button>
                          <span className="vl-badge">{run.mode === "AUTO_LOOP" ? "连续托管" : "单卡"}</span>
                        </div>
                        <div style={{ display: "inline-flex", alignItems: "center", gap: 6, flexShrink: 0, marginLeft: "auto", whiteSpace: "nowrap" }}>
                          {elapsedSec != null && (
                            <span
                              className={`mono mission-elapsed${isRunning ? " is-live" : ""}`}
                              title={run.startedAt ? `开始于 ${new Date(run.startedAt).toLocaleString()}` : undefined}
                            >
                              {liveDuration(elapsedSec)}
                            </span>
                          )}
                          <span className={badge.cls}>{badge.label}</span>
                        </div>
                      </div>

                      <div className="agent-run-rounds">
                        <div className="agent-run-rounds-head">
                          <span>
                            {run.status === "WAITING"
                              ? (rounds.length > 0 ? `已跑 ${rounds.length} 轮 · 待领下轮` : "排队待领新卡")
                              : rounds.length > 0
                                ? `任务轮次 (${rounds.length})`
                                : "关联卡片"}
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
                                  onClick={e => { e.stopPropagation(); handleOpenCardFromMission(r.cardCode, cardPid); }}
                                >
                                  <span className={r.status === "RUNNING" && isRunning ? "vl-dot dot-active" : `agent-round-dot tone-${meta.tone}`} />
                                  <span className="agent-run-round-idx mono">#{r.round}</span>
                                  <span className="agent-run-round-code mono">{label}</span>
                                  <span className={`agent-run-round-state tone-${meta.tone}`}>{meta.label}</span>
                                </button>
                              );
                            })}
                          </div>
                        ) : run.targetCardCode ? (
                          <button
                            type="button"
                            className="agent-run-round-row"
                            title={run.targetCardCode}
                            onClick={e => { e.stopPropagation(); handleOpenCardFromMission(run.targetCardCode!, run.projectId || undefined); }}
                          >
                            <span className={isRunning && run.currentSessionId ? "vl-dot dot-active" : "agent-round-dot"} />
                            <span className="agent-run-round-code mono">{run.targetCardCode}</span>
                          </button>
                        ) : (
                          <div className="agent-run-round-empty">
                            {run.status === "WAITING" ? "暂无可领卡，有新卡自动续领" : isRunning ? "正在准备沙箱与卡片…" : "未领取卡片"}
                          </div>
                        )}
                      </div>

                      {showReason && (
                        <div className={`agent-run-reason mono${run.status === "FAILED" ? " is-error" : ""}`} title={run.stopReason!}>
                          {formatAgentStopReason(run.stopReason)}
                        </div>
                      )}

                      <div className="agent-run-bottom">
                        <div className="agent-run-metrics mono">
                          <div><span>步数</span><strong>{run.stepCount}/{run.maxSteps <= 0 ? "∞" : run.maxSteps}</strong></div>
                          <div><span>Token</span><strong>{formatTokens(totalRunTokens(run))}</strong></div>
                          <div><span>目标完成</span><strong>{run.cardsCompleted}/{run.maxCards}</strong></div>
                        </div>

                        <div className="mission-card-foot mono">
                          <span className="mission-card-owner" title={`${run.model || "—"}${run.reasoningEffort ? ` (${run.reasoningEffort})` : ""}`}>
                            {run.model || "—"}{run.reasoningEffort ? ` (${run.reasoningEffort})` : ""}
                          </span>
                          <div className="mission-card-actions">
                            {run.workerNodeName && (
                              <span style={{ color: "var(--text-3)" }} title={`沙箱节点 ${run.workerNodeName}`}>
                                {run.workerNodeName}
                              </span>
                            )}
                            <span style={{ color: isMine ? "var(--text-2)" : "var(--text-3)" }}>
                              {run.username ? `@${run.username}` : "—"}
                            </span>
                          </div>
                        </div>
                      </div>
                    </article>
                  );
                })}
                  </div>
                )}
              </div>
            );
          })()}

          {listFilter === "history" && (
            !ops && !opsError ? (
              <MissionCardsSkeleton label="正在加载运行台历史作业数据…" />
            ) : (
            <div className="mission-board-section">
              {filteredRecentJobs.length === 0 ? (
                !historyLoadingMore && (
                  <div className="mission-empty-inline">
                    {ops && !opsMatchesScope
                      ? "正在加载历史作业记录…"
                      : effectiveHasMore
                        ? `已加载的 ${recentJobsAll.length.toLocaleString()} 条记录中暂无匹配项，可继续向下滚动或点击下方按钮加载更早历史。`
                        : "当前筛选条件下暂无历史作业记录。"}
                  </div>
                )
              ) : (
                <div className="mission-card-grid">{filteredRecentJobs.map(renderJobCard)}</div>
              )}

              {(effectiveHasMore || historyLoadingMore || historyLoadError || recentJobsAll.length > 0) && (
                <div ref={historySentinelRef} className="mission-history-footer mono">
                  {historyLoadError ? (
                    <>
                      <span style={{ color: "var(--danger-text)" }}>加载失败：{historyLoadError}</span>
                      <button
                        type="button"
                        className="vl-btn sm"
                        onClick={() => void loadMoreHistory(true)}
                      >
                        重试加载
                      </button>
                    </>
                  ) : historyLoadingMore ? (
                    <span>正在加载更多历史作业…（已加载 {recentJobsAll.length.toLocaleString()}{backendRecentTotal != null ? ` / ${backendRecentTotal.toLocaleString()}` : ""} 条）</span>
                  ) : effectiveHasMore ? (
                    <>
                      <span>
                        已加载 {recentJobsAll.length.toLocaleString()}
                        {backendRecentTotal != null ? ` / ${backendRecentTotal.toLocaleString()}` : ""} 条 · 滚动到底部自动加载更多
                      </span>
                      <button
                        type="button"
                        className="vl-btn sm"
                        onClick={() => void loadMoreHistory(true)}
                      >
                        加载更多
                      </button>
                    </>
                  ) : recentJobsAll.length > 0 ? (
                    <span>已加载全部 {(backendRecentTotal ?? recentJobsAll.length).toLocaleString()} 条历史作业</span>
                  ) : null}
                </div>
              )}
            </div>
            )
          )}
        </div>
      )}

      {/* SUB-TAB 2: Latency & Throughput Analytics (/api/queue-metrics) */}
      {tab === "analytics" && (
        <MissionAnalyticsTab
          authVersion={authVersion}
          onOpenJobDrawer={openJobDrawer}
          onOpenCardDossier={handleOpenCardFromMission}
        />
      )}
    </section>
  );
}
