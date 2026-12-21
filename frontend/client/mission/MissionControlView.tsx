import { Fragment, useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  Activity,
  BarChart3,
  ChevronDown,
  ChevronRight,
  ExternalLink,
  Search,
  Terminal,
  X,
} from "lucide-react";
import { apiFetch, fetchOperationsPage } from "../api";
import { promptDialog } from "../DialogHost";
import { TimingGanttBar } from "../dossier/CardDossierDrawer";
import {
  badgeToneClass,
  CARD_KIND_LABELS,
  isProjectAdmin,
  JOB_PHASE_LABELS,
  JOB_PHASE_PROGRESS,
  JOB_STATE_LABELS,
  jobStateTone,
  SESSION_STATE_LABELS,
} from "../domain";
import { clockTime, computeProgressPercent, duration, durationMs, formatProgressPercent, liveDuration } from "../format";
import { SlidingTabs, VlSelect } from "../FormControls";
import type {
  ActiveClaimRow,
  OperationsSnapshot,
  OpsJobRow,
  ProjectCardItem,
  ProjectSummary,
  QueueMetricsResponse,
  SlowJobEntry,
  UserProfile,
} from "../schema";
import { useSseEvents, useSseResource } from "../useSseEvents";
import { JobDetailDrawer, type JobDrawerView } from "./JobDetailDrawer";

const OPS_EVENTS = ["jobs_changed", "project_changed", "workers_changed"] as const;
const READY_EVENTS = ["project_changed"] as const;
const METRICS_EVENTS = ["jobs_changed"] as const;
const HISTORY_PAGE_SIZE = 50;
const MAX_AUTO_FILL_PAGES = 8;

interface MissionControlViewProps {
  projects: ProjectSummary[];
  user: UserProfile | null;
  authVersion: number;
  initialJobId?: string | null;
  onConsumeInitialJob?: () => void;
  onOpenCardDossier: (
    cardCode: string,
    projectId?: string,
    opts?: { tab?: "overview" | "sessions" | "code"; highlightJobId?: string },
  ) => void;
}

type MissionTab = "live" | "analytics";
type ListFilter = "live_focus" | "running" | "claims" | "ready" | "history";
type HistorySubFilter = "all" | "formal" | "ordinary";

interface ReadyCardEntry {
  projectId: string;
  projectSlug: string;
  card: ProjectCardItem;
}

function isActiveJob(state: string): boolean {
  const s = state.toLowerCase();
  return s === "queued" || s === "dispatching" || s === "running";
}

function finishedJobDurationMs(j: OpsJobRow): number | null {
  if (j.waitMs != null && j.durationMs != null) return Math.max(0, j.waitMs + j.durationMs);
  if (j.finishedAt != null) return Math.max(0, (j.finishedAt - j.createdAt) * 1000);
  if (j.durationMs != null) return Math.max(0, j.durationMs);
  return null;
}

function formatJobStageBreakdown(j: OpsJobRow): string | undefined {
  const parts: string[] = [];
  if (j.waitMs != null) parts.push(`等待 ${durationMs(j.waitMs)}`);
  if (j.prepareMs != null) parts.push(`准备 ${durationMs(j.prepareMs)}`);
  if (j.buildMs != null) parts.push(`构建 ${durationMs(j.buildMs)}`);
  if (j.auditMs != null) parts.push(`审计 ${durationMs(j.auditMs)}`);
  return parts.length > 0 ? parts.join(" · ") : undefined;
}

function dominantSlowStage(sj: SlowJobEntry): { label: string; pct: number } | null {
  const parts = [
    { label: "排队等待", val: Math.max(0, sj.waitSec || 0) },
    { label: "编译前准备", val: Math.max(0, sj.prepareSec || 0) },
    { label: "Lake 构建编译", val: Math.max(0, sj.buildSec || 0) },
    { label: "显式公理审计", val: Math.max(0, sj.auditSec || 0) },
  ];
  const sum = parts.reduce((acc, p) => acc + p.val, 0);
  const denom = Math.max(sum, sj.totalSec ?? sj.runSec ?? 0);
  if (denom <= 0) return null;
  parts.sort((a, b) => b.val - a.val);
  if (parts[0].val <= 0) return null;
  return { label: parts[0].label, pct: Math.min(100, Math.round((parts[0].val / denom) * 100)) };
}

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
    return { label: j.activeStepLabel, pct: null };
  }
  const fallback = JOB_PHASE_PROGRESS[ph];
  if (fallback) {
    return { label: fallback[1], pct: fallback[0] };
  }
  return { label: JOB_STATE_LABELS[j.state.toLowerCase()] || j.state, pct: null };
}

export function MissionControlView({
  projects,
  user,
  authVersion,
  initialJobId,
  onConsumeInitialJob,
  onOpenCardDossier,
}: MissionControlViewProps) {
  const [tab, setTab] = useState<MissionTab>("live");
  const [listFilter, setListFilter] = useState<ListFilter>("live_focus");
  const [historySub, setHistorySub] = useState<HistorySubFilter>("all");
  const [projectFilter, setProjectFilter] = useState("");
  const [searchQuery, setSearchQuery] = useState("");

  // Right-side JobDetailDrawer state
  const [inspectedJobId, setInspectedJobId] = useState<string | null>(initialJobId || null);
  const [inspectedJobView, setInspectedJobView] = useState<JobDrawerView>(initialJobId ? "log" : "overview");

  const [busyJobId, setBusyJobId] = useState<string | null>(null);
  const [busySessionId, setBusySessionId] = useState<string | null>(null);
  const [notice, setNotice] = useState("");
  const [readyCards, setReadyCards] = useState<ReadyCardEntry[]>([]);
  const [readyLoading, setReadyLoading] = useState(false);
  const [analyticsHours, setAnalyticsHours] = useState<"1" | "24" | "168">("24");
  const [slowLane, setSlowLane] = useState<"formal" | "ordinary">("formal");
  const [expandedSlowJobId, setExpandedSlowJobId] = useState<string | null>(null);

  const opsUrl = useMemo(() => {
    const qs = new URLSearchParams({ count: String(HISTORY_PAGE_SIZE) });
    if (projectFilter) qs.set("projectId", projectFilter);
    return `/api/operations?${qs.toString()}`;
  }, [projectFilter]);

  const { data: ops, dataUrl: opsDataUrl, error: opsError, setError: setOpsError, refresh: refreshOps } =
    useSseResource<OperationsSnapshot>({
      url: opsUrl,
      events: OPS_EVENTS,
      authVersion,
      pollMs: 15_000,
      errorMessage: "无法读取运行台实时作业状态。",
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

  const { data: metrics, error: metricsError } = useSseResource<QueueMetricsResponse>({
    url: "/api/queue-metrics",
    events: METRICS_EVENTS,
    enabled: tab === "analytics",
    authVersion,
    pollMs: 30_000,
    errorMessage: "无法读取耗时与吞吐分析。",
  });

  const activeProjectsForReady = useMemo(
    () => projects.filter(p => p.status !== "ARCHIVED"),
    [projects],
  );
  const readyProjectsRef = useRef(activeProjectsForReady);
  readyProjectsRef.current = activeProjectsForReady;
  const readyProjectsKey = useMemo(
    () => activeProjectsForReady.map(p => `${p.id}:${p.headRevisionSeq}`).join(","),
    [activeProjectsForReady],
  );

  const loadReadyCards = useCallback(async (signal: AbortSignal) => {
    const list = readyProjectsRef.current;
    if (!list.length) {
      setReadyCards([]);
      return;
    }
    setReadyLoading(true);
    try {
      const collected: ReadyCardEntry[] = [];
      for (const proj of list) {
        if (signal.aborted) return;
        try {
          const cards = await apiFetch<ProjectCardItem[]>(
            `/api/projects/${encodeURIComponent(proj.id)}/cards?status=READY`,
            { cache: "no-store", signal },
          );
          if (signal.aborted) return;
          for (const card of cards || []) {
            if (card.status === "ready") {
              collected.push({ projectId: proj.id, projectSlug: proj.slug || proj.id, card });
            }
          }
        } catch {
          // ignore individual project failure so other projects' ready cards still load
        }
      }
      if (!signal.aborted) {
        collected.sort(
          (a, b) => a.projectSlug.localeCompare(b.projectSlug) || a.card.code.localeCompare(b.card.code),
        );
        setReadyCards(collected);
      }
    } finally {
      if (!signal.aborted) setReadyLoading(false);
    }
  }, [readyProjectsKey]);

  const { refresh: refreshReadyCards } = useSseEvents({
    enabled: tab === "live" && activeProjectsForReady.length > 0,
    path: "/api/events",
    events: READY_EVENTS,
    authVersion,
    pollMs: 30_000,
    pollOnlyWhenOffline: true,
    onRefresh: loadReadyCards,
  });

  const prevReadyProjectsKeyRef = useRef(readyProjectsKey);
  useEffect(() => {
    if (prevReadyProjectsKeyRef.current !== readyProjectsKey) {
      prevReadyProjectsKeyRef.current = readyProjectsKey;
      if (tab === "live" && activeProjectsForReady.length > 0) {
        void refreshReadyCards(true);
      }
    }
  }, [readyProjectsKey, tab, activeProjectsForReady.length, refreshReadyCards]);

  // Open JobDetailDrawer directly on log view when navigated via openJobLog(jobId) / ?job=...
  useEffect(() => {
    if (initialJobId) {
      setTab("live");
      setInspectedJobView("log");
      setInspectedJobId(initialJobId);
      onConsumeInitialJob?.();
    }
  }, [initialJobId, onConsumeInitialJob]);

  const openJobDrawer = useCallback((jobId: string, view: JobDrawerView = "overview") => {
    setInspectedJobView(view);
    setInspectedJobId(jobId);
  }, []);

  const handleOpenCardFromMission = useCallback(
    (
      cardCode: string,
      projectId?: string,
      opts?: { tab?: "overview" | "sessions" | "code"; highlightJobId?: string },
    ) => {
      setInspectedJobId(null);
      onOpenCardDossier(cardCode, projectId, opts);
    },
    [onOpenCardDossier],
  );

  const opsMatchesScope = Boolean(ops && opsDataUrl === opsUrl);

  const activeJobsAll = useMemo<OpsJobRow[]>(() => {
    if (!ops) return [];
    const seen = new Set<string>();
    const list: OpsJobRow[] = [];
    for (const row of ops.activeJobs) {
      if (!seen.has(row.id)) {
        seen.add(row.id);
        list.push(row);
      }
    }
    return list;
  }, [ops]);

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

  const inspectedFallbackJob = useMemo(
    () => (inspectedJobId ? allJobs.find(j => j.id === inspectedJobId) || null : null),
    [allJobs, inspectedJobId],
  );

  // Latest known job per session (for enriching claimed task cards and 1-click job inspection)
  const latestJobBySession = useMemo(() => {
    const map = new Map<string, OpsJobRow>();
    for (const j of allJobs) {
      if (!j.sessionId) continue;
      const prev = map.get(j.sessionId);
      if (!prev || (isActiveJob(j.state) && !isActiveJob(prev.state)) || j.createdAt > prev.createdAt) {
        map.set(j.sessionId, j);
      }
    }
    return map;
  }, [allJobs]);

  const canCancelJob = useCallback(
    (row: OpsJobRow) =>
      isActiveJob(row.state) &&
      (isProjectAdmin(user, row.projectId) ||
        (Boolean(user) && Boolean(row.ownerUsername) && row.ownerUsername === user?.username)),
    [user],
  );

  const handleCancelJob = async (row: OpsJobRow) => {
    const reason = await promptDialog({
      title: "取消进行中作业",
      message: `确定取消进行中的作业 ${row.projectId}:${row.cardCode} (${row.kind}) 吗？\n请输入取消原因：`,
      defaultValue: "在运行台手动取消",
      confirmLabel: "确认取消作业",
      danger: true,
    });
    if (reason === null) return;
    setBusyJobId(row.id);
    setOpsError("");
    setNotice("");
    try {
      await apiFetch(`/api/jobs/${encodeURIComponent(row.id)}/cancel`, {
        method: "POST",
        body: JSON.stringify({ reason: reason.trim() || "在运行台手动取消" }),
      });
      setNotice(`已取消作业 ${row.id.slice(0, 8)} (${row.projectId}:${row.cardCode})。`);
      await refreshOps(true);
    } catch (err) {
      setOpsError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusyJobId(null);
    }
  };

  const handleForceCloseClaim = async (claim: ActiveClaimRow) => {
    const reason = await promptDialog({
      title: "强制释放领取会话",
      message: `确定强制释放会话 ${claim.projectId}:${claim.cardCode} (${claim.sessionId.slice(0, 8)}) 吗？请输入原因：`,
      defaultValue: "管理员在运行台强制释放",
      confirmLabel: "确认释放",
      danger: true,
    });
    if (reason === null) return;
    setBusySessionId(claim.sessionId);
    setOpsError("");
    setNotice("");
    try {
      await apiFetch(`/api/admin/sessions/${encodeURIComponent(claim.sessionId)}/force_close`, {
        method: "POST",
        body: JSON.stringify({ reason: reason.trim() || "管理员强制释放" }),
      });
      setNotice(`已强制释放会话 ${claim.sessionId.slice(0, 8)} (${claim.projectId}:${claim.cardCode})。`);
      await refreshOps(true);
    } catch (err) {
      setOpsError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusySessionId(null);
    }
  };

  const normalizedQuery = searchQuery.trim().toLowerCase();

  const matchesJobSearch = useCallback(
    (j: OpsJobRow) => {
      if (!normalizedQuery) return true;
      return (
        j.id.toLowerCase().includes(normalizedQuery) ||
        j.projectId.toLowerCase().includes(normalizedQuery) ||
        j.cardCode.toLowerCase().includes(normalizedQuery) ||
        j.cardTitle.toLowerCase().includes(normalizedQuery) ||
        j.kind.toLowerCase().includes(normalizedQuery) ||
        (j.targetPath || "").toLowerCase().includes(normalizedQuery) ||
        (j.workerNodeName || "").toLowerCase().includes(normalizedQuery) ||
        (j.ownerUsername || "").toLowerCase().includes(normalizedQuery) ||
        (j.ownerDisplayName || "").toLowerCase().includes(normalizedQuery)
      );
    },
    [normalizedQuery],
  );

  const filteredActiveJobs = useMemo(
    () => activeJobsAll.filter(j => (!projectFilter || j.projectId === projectFilter) && matchesJobSearch(j)),
    [activeJobsAll, projectFilter, matchesJobSearch],
  );

  const filteredRecentJobs = useMemo(() => {
    return recentJobsAll.filter(j => {
      if (projectFilter && j.projectId !== projectFilter) return false;
      if (historySub === "formal" && j.kind !== "ACCEPTANCE") return false;
      if (historySub === "ordinary" && j.kind === "ACCEPTANCE") return false;
      return matchesJobSearch(j);
    });
  }, [recentJobsAll, projectFilter, historySub, matchesJobSearch]);

  const filteredClaims = useMemo(() => {
    return (ops?.claims || []).filter(c => {
      if (projectFilter && c.projectId !== projectFilter) return false;
      if (!normalizedQuery) return true;
      return (
        c.projectId.toLowerCase().includes(normalizedQuery) ||
        c.cardCode.toLowerCase().includes(normalizedQuery) ||
        c.cardTitle.toLowerCase().includes(normalizedQuery) ||
        c.ownerUsername.toLowerCase().includes(normalizedQuery) ||
        c.ownerDisplayName.toLowerCase().includes(normalizedQuery) ||
        c.sessionId.toLowerCase().includes(normalizedQuery)
      );
    });
  }, [ops?.claims, projectFilter, normalizedQuery]);

  const filteredReadyCards = useMemo(() => {
    return readyCards.filter(item => {
      if (projectFilter && item.projectId !== projectFilter) return false;
      if (!normalizedQuery) return true;
      return (
        item.projectSlug.toLowerCase().includes(normalizedQuery) ||
        item.card.code.toLowerCase().includes(normalizedQuery) ||
        item.card.title.toLowerCase().includes(normalizedQuery) ||
        (item.card.targetPath || "").toLowerCase().includes(normalizedQuery)
      );
    });
  }, [readyCards, projectFilter, normalizedQuery]);

  const [nowMs, setNowMs] = useState(() => Date.now());
  const serverOffsetMsRef = useRef(0);

  useEffect(() => {
    if (ops?.observedAt) {
      serverOffsetMsRef.current = ops.observedAt * 1000 - Date.now();
      setNowMs(Date.now());
    }
  }, [ops?.observedAt]);

  const hasLiveTimers =
    tab === "live" &&
    (activeJobsAll.length > 0 ||
      (ops?.claims.length || 0) > 0 ||
      (listFilter === "ready" && readyCards.length > 0));

  useEffect(() => {
    if (!hasLiveTimers) return;
    setNowMs(Date.now());
    const timer = window.setInterval(() => setNowMs(Date.now()), 1000);
    return () => window.clearInterval(timer);
  }, [hasLiveTimers]);

  // Reset auto-fill streak when filter/search/tab changes or on manual window scroll
  useEffect(() => {
    autoFillStreakRef.current = 0;
  }, [listFilter, historySub, projectFilter, normalizedQuery]);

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

  const liveNowSec = Math.floor((nowMs + serverOffsetMsRef.current) / 1000);
  const activeCount = activeJobsAll.length;
  const win = metrics?.windows[analyticsHours];

  useEffect(() => {
    if (!win) return;
    if (slowLane === "formal" && win.formalSlowJobs.length === 0 && win.ordinarySlowJobs.length > 0) {
      setSlowLane("ordinary");
    } else if (slowLane === "ordinary" && win.ordinarySlowJobs.length === 0 && win.formalSlowJobs.length > 0) {
      setSlowLane("formal");
    }
  }, [win, slowLane]);

  const slowJobsList = win
    ? slowLane === "formal"
      ? win.formalSlowJobs
      : win.ordinarySlowJobs
    : [];

  const renderJobCard = (j: OpsJobRow) => {
    const st = j.state.toLowerCase();
    const ph = (j.phase || "").toLowerCase();
    const active = isActiveJob(st);
    const activeElapsedSec = Math.max(0, liveNowSec - j.createdAt);
    const activeWaitSec = j.startedAt != null ? Math.max(0, j.startedAt - j.createdAt) : activeElapsedSec;
    const activeRunSec = j.startedAt != null ? Math.max(0, liveNowSec - j.startedAt) : null;
    const totalDurMs = active ? null : finishedJobDurationMs(j);
    const stageBreakdown = active ? undefined : formatJobStageBreakdown(j);
    const stateText =
      st === "running"
        ? JOB_PHASE_LABELS[ph] || j.phase
        : JOB_STATE_LABELS[st] || j.state;
    const progress = active ? computeActiveCardProgress(j) : null;
    const selected = inspectedJobId === j.id;

    return (
      <article
        key={j.id}
        role="button"
        tabIndex={0}
        className={`mission-card mission-card-job ${active ? "is-active" : ""} ${selected ? "selected" : ""}`}
        onClick={() => openJobDrawer(j.id, "overview")}
        onKeyDown={e => {
          if (e.key === "Enter" || e.key === " ") {
            e.preventDefault();
            openJobDrawer(j.id, "overview");
          }
        }}
      >
        <div className="mission-card-head">
          <div className="mission-card-id-group">
            <span className={`vl-dot dot-${st}`} />
            <code className="mission-card-code">{j.projectId}:{j.cardCode}</code>
            <span className="vl-badge">{j.kind}</span>
            {j.attempt > 1 && (
              <span className="vl-badge tone-warn mono" title={`已执行第 ${j.attempt} 次尝试`}>
                ×{j.attempt}
              </span>
            )}
          </div>
          <span className={badgeToneClass(jobStateTone(st))} style={{ flexShrink: 0 }}>
            {stateText}
          </span>
        </div>

        <div className="mission-card-title" title={j.targetPath || j.cardTitle}>
          {j.targetPath || j.cardTitle}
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
            />
          </div>
        ) : null}

        <div className="mission-card-foot mono">
          <span className="mission-card-owner">
            {j.ownerDisplayName || j.ownerUsername || "—"}
            {j.workerNodeName ? ` · ${j.workerNodeName}${j.slotIndex != null ? ` #${j.slotIndex + 1}` : ""}` : ""}
          </span>
          <div className="mission-card-actions">
            {active ? (
              <span
                className="mission-elapsed is-live"
                title={
                  activeRunSec != null
                    ? `总耗时 ${liveDuration(activeElapsedSec)}（排队 ${liveDuration(activeWaitSec)} · 执行 ${liveDuration(activeRunSec)}）`
                    : `已排队 ${liveDuration(activeWaitSec)}`
                }
              >
                {liveDuration(activeElapsedSec)}
              </span>
            ) : (
              <>
                <span className="mission-elapsed" title={stageBreakdown}>
                  {durationMs(totalDurMs)}
                </span>
                {j.finishedAt != null && <span>· {clockTime(j.finishedAt, false)}</span>}
              </>
            )}
            {active && canCancelJob(j) && (
              <button
                type="button"
                className="vl-btn sm danger"
                style={{ height: 22, padding: "0 7px", fontSize: 11 }}
                disabled={busyJobId === j.id}
                onClick={e => {
                  e.stopPropagation();
                  void handleCancelJob(j);
                }}
              >
                取消
              </button>
            )}
          </div>
        </div>
      </article>
    );
  };

  const renderClaimCard = (c: ActiveClaimRow) => {
    const cState = c.state.toLowerCase();
    const sessJob = latestJobBySession.get(c.sessionId);
    const claimElapsedSec =
      typeof c.createdAt === "number" && Number.isFinite(c.createdAt) && c.createdAt > 0
        ? Math.max(0, liveNowSec - c.createdAt)
        : null;
    return (
      <article
        key={c.sessionId}
        role="button"
        tabIndex={0}
        className="mission-card mission-card-claim"
        onClick={() => handleOpenCardFromMission(c.cardCode, c.projectId)}
        onKeyDown={e => {
          if (e.key === "Enter" || e.key === " ") {
            e.preventDefault();
            handleOpenCardFromMission(c.cardCode, c.projectId);
          }
        }}
      >
        <div className="mission-card-head">
          <div className="mission-card-id-group">
            <span className={`vl-dot dot-${cState}`} />
            <code className="mission-card-code">{c.projectId}:{c.cardCode}</code>
          </div>
          <div style={{ display: "inline-flex", alignItems: "center", gap: 6, flexShrink: 0 }}>
            <span
              className="mono mission-elapsed is-live"
              title={c.createdAt ? `领取于 ${clockTime(c.createdAt, true)}` : undefined}
            >
              {liveDuration(claimElapsedSec)}
            </span>
            <span className="vl-status-pill" style={{ height: 22, fontSize: 11 }}>
              {SESSION_STATE_LABELS[cState] || c.state}
            </span>
          </div>
        </div>

        <div className="mission-card-title" title={c.cardTitle}>
          {c.cardTitle}
        </div>

        <div className="mission-card-foot mono">
          <span className="mission-card-owner">
            {c.ownerDisplayName || c.ownerUsername}
            {sessJob
              ? ` · ${isActiveJob(sessJob.state) ? "编译中" : "最近"} ${sessJob.kind}`
              : ` · ${c.sessionId.slice(0, 8)}`}
          </span>
          <div className="mission-card-actions">
            {sessJob && (
              <button
                type="button"
                className="vl-btn sm"
                style={{ height: 22, padding: "0 7px", fontSize: 11 }}
                onClick={e => {
                  e.stopPropagation();
                  openJobDrawer(sessJob.id, "overview");
                }}
              >
                <Terminal size={11} /> 作业
              </button>
            )}
            {isProjectAdmin(user, c.projectId) && (
              <button
                type="button"
                className="vl-btn sm danger"
                style={{ height: 22, padding: "0 7px", fontSize: 11 }}
                disabled={busySessionId === c.sessionId}
                onClick={e => {
                  e.stopPropagation();
                  void handleForceCloseClaim(c);
                }}
              >
                释放
              </button>
            )}
          </div>
        </div>
      </article>
    );
  };

  const renderReadyCard = (item: ReadyCardEntry) => {
    const readyWaitSec =
      typeof item.card.updatedAt === "number" &&
      Number.isFinite(item.card.updatedAt) &&
      item.card.updatedAt > 0
        ? Math.max(0, liveNowSec - item.card.updatedAt)
        : null;
    return (
      <article
        key={`${item.projectId}:${item.card.code}`}
        role="button"
        tabIndex={0}
        className="mission-card mission-card-ready"
        onClick={() => handleOpenCardFromMission(item.card.code, item.projectId)}
        onKeyDown={e => {
          if (e.key === "Enter" || e.key === " ") {
            e.preventDefault();
            handleOpenCardFromMission(item.card.code, item.projectId);
          }
        }}
      >
        <div className="mission-card-head">
          <div className="mission-card-id-group">
            <span className="vl-dot dot-ready" />
            <code className="mission-card-code">{item.projectSlug}:{item.card.code}</code>
            <span className="vl-badge">{CARD_KIND_LABELS[item.card.cardKind] || item.card.cardKind}</span>
          </div>
          <div style={{ display: "inline-flex", alignItems: "center", gap: 6, flexShrink: 0 }}>
            <span
              className="mono mission-elapsed is-live"
              title={item.card.updatedAt ? `就绪于 ${clockTime(item.card.updatedAt, true)}` : undefined}
            >
              等 {liveDuration(readyWaitSec)}
            </span>
            <span className="vl-status-pill" style={{ height: 22, fontSize: 11 }}>
              可领取
            </span>
          </div>
        </div>

        <div className="mission-card-title" title={item.card.title}>
          {item.card.title}
        </div>

        <div className="mission-card-foot mono">
          <span className="mission-card-owner">
            {item.card.targetPath || item.card.ownedPaths[0] || `前置依赖 ${item.card.dependsOn.length} 项`}
          </span>
          <span style={{ fontSize: 11, color: "var(--text-3)", flexShrink: 0 }}>
            点击查看档案 →
          </span>
        </div>
      </article>
    );
  };

  const renderSlowJobDetail = (sj: SlowJobEntry) => {
    const bottleneck = dominantSlowStage(sj);
    return (
      <div className="vl-slow-detail-box">
        <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", justifyContent: "space-between", gap: 8 }}>
          <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 8 }}>
            <strong style={{ fontSize: 13 }}>
              作业四段耗时瓶颈拆解 · <code>{sj.id.slice(0, 12)}</code>
            </strong>
            {bottleneck && (
              <span className="vl-badge">
                主要耗时阶段：{bottleneck.label} ({bottleneck.pct}%)
              </span>
            )}
            {sj.retried && <span className="vl-badge">已触发断连重排</span>}
          </div>
          <span className="mono" style={{ fontSize: 11.5, color: "var(--text-3)" }}>
            完成于 {clockTime(sj.finishedAt, true)}
          </span>
        </div>

        <TimingGanttBar
          waitMs={sj.waitSec != null ? sj.waitSec * 1000 : null}
          prepareMs={sj.prepareSec != null ? sj.prepareSec * 1000 : null}
          buildMs={sj.buildSec != null ? sj.buildSec * 1000 : null}
          auditMs={sj.auditSec != null ? sj.auditSec * 1000 : null}
          totalMs={
            (sj.totalSec ?? sj.runSec) != null
              ? (sj.totalSec ?? sj.runSec)! * 1000
              : null
          }
        />

        <div className="vl-slow-metrics-grid">
          <div className="dossier-kpi">
            <span>端到端总耗时</span>
            <strong className="mono">{duration(sj.totalSec ?? sj.runSec)}</strong>
          </div>
          <div className="dossier-kpi">
            <span>排队等待</span>
            <strong className="mono">{duration(sj.waitSec)}</strong>
          </div>
          <div className="dossier-kpi">
            <span>节点处理总耗时</span>
            <strong className="mono">{duration(sj.runSec)}</strong>
          </div>
          <div className="dossier-kpi">
            <span>编译前准备</span>
            <strong className="mono">{duration(sj.prepareSec)}</strong>
          </div>
          <div className="dossier-kpi">
            <span>Lake 构建耗时</span>
            <strong className="mono">{duration(sj.buildSec)}</strong>
          </div>
          <div className="dossier-kpi">
            <span>显式公理审计</span>
            <strong className="mono">{duration(sj.auditSec)}</strong>
          </div>
        </div>

        <div className="vl-slow-meta-grid">
          <span>持有者：<strong>{sj.ownerUsername || "—"}</strong></span>
          <span>执行节点：<code className="mono">{sj.workerNodeName || "—"}</code></span>
          <span>目标路径：<code className="mono">{sj.targetPath || "(整库构建与公理审计)"}</code></span>
          <span>调度重试：{sj.retried ? "曾触发断连自动重排" : "无重试"}</span>
          <span>作业 UUID：<code className="mono">{sj.id}</code></span>
        </div>

        <div className="vl-slow-actions">
          <button
            type="button"
            className="vl-btn primary sm"
            onClick={e => {
              e.stopPropagation();
              openJobDrawer(sj.id, "overview");
            }}
          >
            <Terminal size={12} /> 查看作业步骤与日志 ↗
          </button>
          <button
            type="button"
            className="vl-btn sm"
            onClick={e => {
              e.stopPropagation();
              handleOpenCardFromMission(sj.cardCode, sj.projectId, {
                tab: "sessions",
                highlightJobId: sj.id,
              });
            }}
          >
            <ExternalLink size={12} /> 打开卡片档案并定位此作业 ↗
          </button>
        </div>
      </div>
    );
  };

  const totalHistoryFiltered = recentJobsAll.filter(
    j => (!projectFilter || j.projectId === projectFilter) && matchesJobSearch(j),
  ).length;
  const historyTabCountText =
    !normalizedQuery && backendRecentTotal != null
      ? String(backendRecentTotal)
      : `${totalHistoryFiltered}${effectiveHasMore ? "+" : ""}`;

  return (
    <section className="vl-main-workspace full-bleed" aria-label="运行台">
      <div className="vl-subview-header">
        <div className="vl-subview-title">
          <div className="eyebrow">
            MISSION CONTROL · {ops ? `在线节点 ${ops.onlineWorkers} · 总槽位 ${ops.totalSlots} · 进行中 ${activeCount}` : "连接中"}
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
                  { value: "live_focus", label: `进行中 (${filteredActiveJobs.length + filteredClaims.length})` },
                  { value: "running", label: `运行 (${filteredActiveJobs.length})` },
                  { value: "claims", label: `领取中 (${filteredClaims.length})` },
                  { value: "ready", label: `可领取 (${filteredReadyCards.length})` },
                  { value: "history", label: `历史 (${historyTabCountText})` },
                ]}
              />

              {listFilter === "history" && (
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
              )}
            </div>

            <div className="mission-board-toolbar-right">
              {projects.length > 0 && (
                <VlSelect
                  size="sm"
                  ariaLabel="按项目筛选运行台作业"
                  value={projectFilter}
                  options={[
                    { value: "", label: "全部项目" },
                    ...projects.map(p => ({ value: p.id, label: `${p.slug} · ${p.title}` })),
                  ]}
                  onChange={setProjectFilter}
                />
              )}
              <div className="vl-search-wrap mission-board-search">
                <Search size={13} className="vl-search-icon" aria-hidden="true" />
                <input
                  className="vl-input sm"
                  value={searchQuery}
                  onChange={e => setSearchQuery(e.target.value)}
                  placeholder="搜索卡号、节点、持有者…"
                  aria-label="搜索运行台卡片与作业"
                />
                {searchQuery && (
                  <button
                    type="button"
                    className="icon-button"
                    style={{ position: "absolute", right: 2, top: "50%", transform: "translateY(-50%)", width: 24, height: 24 }}
                    onClick={() => setSearchQuery("")}
                    aria-label="清空搜索"
                  >
                    <X size={12} />
                  </button>
                )}
              </div>
            </div>
          </div>

          {listFilter === "live_focus" && (
            <div className="mission-board-sections">
              <section className="mission-board-section">
                <div className="mission-section-head">
                  <span className={`vl-dot ${filteredActiveJobs.length > 0 ? "dot-running" : "dot-idle"}`} />
                  <h2>运行与排队中作业</h2>
                  <span className="vl-badge mono">{filteredActiveJobs.length}</span>
                  <span className="mission-section-hint">点击任意作业卡片在右侧查看多步骤尝试进度与实时日志</span>
                </div>
                {filteredActiveJobs.length === 0 ? (
                  <div className="mission-empty-inline">当前无排队或运行中的编译 / 验收 / 重编译作业</div>
                ) : (
                  <div className="mission-card-grid">
                    {filteredActiveJobs.map(renderJobCard)}
                  </div>
                )}
              </section>

              <section className="mission-board-section">
                <div className="mission-section-head">
                  <span className={`vl-dot ${filteredClaims.length > 0 ? "dot-active" : "dot-idle"}`} />
                  <h2>领取中任务卡片</h2>
                  <span className="vl-badge mono">{filteredClaims.length}</span>
                  <span className="mission-section-hint">点击任意卡片在右侧打开卡片档案</span>
                </div>
                {filteredClaims.length === 0 ? (
                  <div className="mission-empty-inline">当前无 Agent 领取中的活跃卡片</div>
                ) : (
                  <div className="mission-card-grid">
                    {filteredClaims.map(renderClaimCard)}
                  </div>
                )}
              </section>
            </div>
          )}

          {listFilter === "running" && (
            filteredActiveJobs.length === 0 ? (
              <div className="mission-empty-inline">当前没有运行或排队中的诊断 / 验收 / 重编译作业。</div>
            ) : (
              <div className="mission-card-grid">{filteredActiveJobs.map(renderJobCard)}</div>
            )
          )}

          {listFilter === "claims" && (
            filteredClaims.length === 0 ? (
              <div className="mission-empty-inline">当前没有活跃领取会话。</div>
            ) : (
              <div className="mission-card-grid">{filteredClaims.map(renderClaimCard)}</div>
            )
          )}

          {listFilter === "ready" && (
            readyLoading && filteredReadyCards.length === 0 ? (
              <div className="vl-loading">正在加载可领取卡片…</div>
            ) : filteredReadyCards.length === 0 ? (
              <div className="mission-empty-inline">当前没有可领取（READY）的任务卡。</div>
            ) : (
              <div className="mission-card-grid">{filteredReadyCards.map(renderReadyCard)}</div>
            )
          )}

          {listFilter === "history" && (
            <>
              {filteredRecentJobs.length === 0 ? (
                <div className="mission-empty-inline">
                  {historyLoadingMore || (ops && !opsMatchesScope)
                    ? "正在加载历史作业记录…"
                    : effectiveHasMore
                      ? `已加载的 ${recentJobsAll.length} 条记录中暂无匹配项，可继续向下滚动或点击下方按钮加载更早历史。`
                      : "当前筛选条件下暂无历史作业记录。"}
                </div>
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
                    <span>正在加载更多历史作业…（已加载 {recentJobsAll.length}{backendRecentTotal != null ? ` / ${backendRecentTotal}` : ""} 条）</span>
                  ) : effectiveHasMore ? (
                    <>
                      <span>
                        已加载 {recentJobsAll.length}
                        {backendRecentTotal != null ? ` / ${backendRecentTotal}` : ""} 条 · 滚动到底部自动加载更多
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
                    <span>已加载全部 {backendRecentTotal ?? recentJobsAll.length} 条历史作业</span>
                  ) : null}
                </div>
              )}
            </>
          )}
        </div>
      )}

      {/* SUB-TAB 2: Latency & Throughput Analytics (/api/queue-metrics) */}
      {tab === "analytics" && (
        <div style={{ display: "flex", flexDirection: "column", gap: 18 }}>
          <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", justifyContent: "space-between", gap: 10 }}>
            <span className="mono" style={{ fontSize: 12, color: "var(--text-3)" }}>
              PostgreSQL 全量 PERCENTILE_CONT(0.9) 实时聚合 · {metrics ? `更新于 ${clockTime(metrics.at)}` : "加载中…"}
            </span>
            <SlidingTabs<"1" | "24" | "168">
              variant="seg"
              ariaLabel="耗时分析时间窗口"
              value={analyticsHours}
              onChange={setAnalyticsHours}
              items={[
                { value: "1", label: "1 小时" },
                { value: "24", label: "24 小时" },
                { value: "168", label: "7 天" },
              ]}
            />
          </div>

          {metricsError && <p className="vl-error">{metricsError}</p>}

          <div className="mission-analytics-grid" style={{ display: "grid", gap: 14 }}>
            {([["formal", "正式验收队列 (ACCEPTANCE)", win?.formal], ["ordinary", "普通诊断与预检", win?.ordinary]] as const).map(([key, title, stats]) => (
              <div key={key} className="vl-card" style={{ padding: 20, display: "flex", flexDirection: "column", gap: 14 }}>
                <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between" }}>
                  <strong style={{ fontSize: 15 }}>{title}</strong>
                  <span className="mono" style={{ fontSize: 12, color: "var(--text-2)" }}>
                    {stats ? `${stats.success} / ${stats.total} 通过` : "—"}
                  </span>
                </div>
                <div className="dossier-kpis" style={{ gridTemplateColumns: "repeat(2, 1fr)" }}>
                  <div className="dossier-kpi">
                    <span>等待耗时 (均值 / P90)</span>
                    <strong className="mono">{duration(stats?.wait.mean)} / {duration(stats?.wait.p90)}</strong>
                  </div>
                  <div className="dossier-kpi">
                    <span>执行耗时 (均值 / P90)</span>
                    <strong className="mono">{duration(stats?.run.mean)} / {duration(stats?.run.p90)}</strong>
                  </div>
                </div>
                <TimingGanttBar
                  waitMs={stats?.wait.mean != null ? stats.wait.mean * 1000 : null}
                  prepareMs={stats?.prepareMean != null ? stats.prepareMean * 1000 : null}
                  buildMs={stats?.buildMean != null ? stats.buildMean * 1000 : null}
                  auditMs={stats?.auditMean != null ? stats.auditMean * 1000 : null}
                  totalMs={
                    stats?.wait.mean != null || stats?.run.mean != null
                      ? ((stats?.wait.mean || 0) + (stats?.run.mean || 0)) * 1000
                      : null
                  }
                />
              </div>
            ))}
          </div>

          {/* Node Throughput Table */}
          <div className="vl-card" style={{ padding: 18 }}>
            <div style={{ display: "flex", alignItems: "center", gap: 8, marginBottom: 12 }}>
              <Activity size={15} />
              <strong>执行节点吞吐统计</strong>
            </div>
            <div className="vl-user-table-wrap">
              <table className="vl-user-table">
                <thead>
                  <tr>
                    <th>节点名称</th>
                    <th>总作业</th>
                    <th>通过</th>
                    <th>失败</th>
                    <th>平均耗时</th>
                    <th>P90 耗时</th>
                  </tr>
                </thead>
                <tbody>
                  {(win?.nodeStats || []).map(ns => (
                    <tr key={ns.nodeId || ns.nodeName}>
                      <td><code style={{ fontWeight: 600 }}>{ns.nodeName}</code></td>
                      <td className="mono">{ns.total}</td>
                      <td className="mono" style={{ color: "var(--ok-text)" }}>{ns.passed}</td>
                      <td className="mono" style={{ color: ns.failed > 0 ? "var(--danger-text)" : "var(--text-3)" }}>{ns.failed}</td>
                      <td className="mono">{duration(ns.avgDurationSec)}</td>
                      <td className="mono">{duration(ns.p90DurationSec)}</td>
                    </tr>
                  ))}
                  {(!win || win.nodeStats.length === 0) && (
                    <tr><td colSpan={6} className="muted">该时间窗暂无节点吞吐记录。</td></tr>
                  )}
                </tbody>
              </table>
            </div>
            <div className="vl-mobile-card-list">
              {(win?.nodeStats || []).map(ns => (
                <article key={ns.nodeId || ns.nodeName} className="vl-mobile-item-card">
                  <div className="vl-mobile-item-head">
                    <code style={{ fontWeight: 600, fontSize: 13.5, overflowWrap: "anywhere" }}>{ns.nodeName}</code>
                    <span className="vl-badge mono">总作业 {ns.total}</span>
                  </div>
                  <div className="dossier-kpis" style={{ gridTemplateColumns: "repeat(2, minmax(0, 1fr))" }}>
                    <div className="dossier-kpi">
                      <span>通过 / 失败</span>
                      <strong className="mono">
                        <span style={{ color: "var(--ok-text)" }}>{ns.passed}</span>
                        {" / "}
                        <span style={{ color: ns.failed > 0 ? "var(--danger-text)" : "var(--text-3)" }}>{ns.failed}</span>
                      </strong>
                    </div>
                    <div className="dossier-kpi">
                      <span>平均 / P90 耗时</span>
                      <strong className="mono">{duration(ns.avgDurationSec)} / {duration(ns.p90DurationSec)}</strong>
                    </div>
                  </div>
                </article>
              ))}
              {(!win || win.nodeStats.length === 0) && (
                <p className="muted" style={{ margin: 0, fontSize: 13 }}>该时间窗暂无节点吞吐记录。</p>
              )}
            </div>
          </div>

          {/* Slowest Jobs Bottleneck Diagnostics Table */}
          {win && (win.formalSlowJobs.length > 0 || win.ordinarySlowJobs.length > 0) && (
            <div className="vl-card" style={{ padding: 18 }}>
              <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", justifyContent: "space-between", gap: 10, marginBottom: 12 }}>
                <div>
                  <strong style={{ display: "block", fontSize: 15 }}>最慢作业瓶颈诊断榜 · Top 12</strong>
                  <span style={{ fontSize: 12, color: "var(--text-3)" }}>
                    点击任意一项原地展开四段耗时拆解、目标路径与瓶颈定位
                  </span>
                </div>
                <SlidingTabs<"formal" | "ordinary">
                  variant="seg"
                  ariaLabel="慢作业队列通道"
                  value={slowLane}
                  onChange={setSlowLane}
                  items={[
                    { value: "formal", label: `正式验收 (${win.formalSlowJobs.length})` },
                    { value: "ordinary", label: `诊断预检 (${win.ordinarySlowJobs.length})` },
                  ]}
                />
              </div>

              <div className="vl-user-table-wrap">
                <table className="vl-user-table">
                  <thead>
                    <tr>
                      <th style={{ width: 32 }} aria-label="展开" />
                      <th>任务卡</th>
                      <th>类型</th>
                      <th>状态</th>
                      <th>执行节点</th>
                      <th>排队等待</th>
                      <th>准备 / 构建 / 审计</th>
                      <th>端到端总耗时</th>
                    </tr>
                  </thead>
                  <tbody>
                    {slowJobsList.map(sj => {
                      const st = sj.state.toLowerCase();
                      const isExpanded = expandedSlowJobId === sj.id;
                      return (
                        <Fragment key={sj.id}>
                          <tr
                            className={`vl-slow-row ${isExpanded ? "expanded" : ""}`}
                            onClick={() => setExpandedSlowJobId(isExpanded ? null : sj.id)}
                          >
                            <td style={{ color: "var(--text-3)" }}>
                              {isExpanded ? <ChevronDown size={14} /> : <ChevronRight size={14} />}
                            </td>
                            <td>
                              <code style={{ fontWeight: 600 }}>
                                {sj.projectId}:{sj.cardCode}
                              </code>
                            </td>
                            <td>
                              <span className="vl-badge">
                                {slowLane === "formal" ? "正式验收" : "诊断/预检"}
                              </span>
                            </td>
                            <td>
                              <span className="vl-status-pill">
                                <span className={`vl-dot dot-${st}`} />
                                {JOB_STATE_LABELS[st] || sj.state}
                              </span>
                            </td>
                            <td className="mono">{sj.workerNodeName || "—"}</td>
                            <td className="mono">{duration(sj.waitSec)}</td>
                            <td className="mono" style={{ fontSize: 11.5, color: "var(--text-2)" }}>
                              {duration(sj.prepareSec)} / {duration(sj.buildSec)} / {duration(sj.auditSec)}
                            </td>
                            <td className="mono" style={{ fontWeight: 600 }}>
                              {duration(sj.totalSec ?? sj.runSec)}
                            </td>
                          </tr>
                          {isExpanded && (
                            <tr className="vl-slow-detail-row">
                              <td colSpan={8}>
                                {renderSlowJobDetail(sj)}
                              </td>
                            </tr>
                          )}
                        </Fragment>
                      );
                    })}
                    {slowJobsList.length === 0 && (
                      <tr>
                        <td colSpan={8} className="muted">该通道在所选时间窗内暂无已完成慢作业记录。</td>
                      </tr>
                    )}
                  </tbody>
                </table>
              </div>

              <div className="vl-mobile-card-list">
                {slowJobsList.map(sj => {
                  const st = sj.state.toLowerCase();
                  const isExpanded = expandedSlowJobId === sj.id;
                  return (
                    <article key={sj.id} className="vl-mobile-item-card" style={{ padding: 0, overflow: "hidden" }}>
                      <button
                        type="button"
                        className="session-card-head"
                        aria-expanded={isExpanded}
                        onClick={() => setExpandedSlowJobId(isExpanded ? null : sj.id)}
                      >
                        <div style={{ display: "flex", flexDirection: "column", gap: 6, flex: 1, minWidth: 0 }}>
                          <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 8 }}>
                            <span style={{ display: "inline-flex", alignItems: "center", gap: 6, minWidth: 0 }}>
                              {isExpanded ? <ChevronDown size={14} style={{ flexShrink: 0 }} /> : <ChevronRight size={14} style={{ flexShrink: 0 }} />}
                              <code style={{ fontWeight: 600, fontSize: 13, overflowWrap: "anywhere" }}>
                                {sj.projectId}:{sj.cardCode}
                              </code>
                            </span>
                            <strong className="mono" style={{ fontSize: 13, flexShrink: 0 }}>
                              {duration(sj.totalSec ?? sj.runSec)}
                            </strong>
                          </div>
                          <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 6, fontSize: 11.5, color: "var(--text-2)" }}>
                            <span className="vl-status-pill" style={{ height: 22, fontSize: 11 }}>
                              <span className={`vl-dot dot-${st}`} />
                              {JOB_STATE_LABELS[st] || sj.state}
                            </span>
                            <span className="mono">{sj.workerNodeName || "—"}</span>
                            <span className="mono" style={{ color: "var(--text-3)" }}>
                              等 {duration(sj.waitSec)} · 构 {duration(sj.buildSec)}
                            </span>
                          </div>
                        </div>
                      </button>
                      {isExpanded && renderSlowJobDetail(sj)}
                    </article>
                  );
                })}
                {slowJobsList.length === 0 && (
                  <p className="muted" style={{ margin: 0, fontSize: 13 }}>该通道在所选时间窗内暂无已完成慢作业记录。</p>
                )}
              </div>
            </div>
          )}
        </div>
      )}

      {/* Right-Side Job Detail & Streaming Log Drawer */}
      <JobDetailDrawer
        jobId={inspectedJobId}
        initialView={inspectedJobView}
        fallbackJob={inspectedFallbackJob}
        user={user}
        authVersion={authVersion}
        onClose={() => setInspectedJobId(null)}
        onOpenCardDossier={(code, pid, opts) => handleOpenCardFromMission(code, pid, opts)}
        onJobMutated={() => void refreshOps(true)}
      />
    </section>
  );
}
