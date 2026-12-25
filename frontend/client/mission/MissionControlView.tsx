import { useCallback, useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { BarChart3, Bot, Terminal } from "lucide-react";
import { apiFetch, fetchOperationsPage } from "../api";
import {
  badgeToneClass,
  CARD_KIND_LABELS,
  isActiveJobState,
  isProjectAdmin,
  JOB_PHASE_LABELS,
  JOB_PHASE_PROGRESS,
  JOB_STATE_LABELS,
  jobStateTone,
  sessionStatusLabel,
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
} from "../format";
import { SearchInput, SlidingTabs, VlCheckbox, VlSelect } from "../FormControls";
import { clickableProps, promptCancelJob, promptForceCloseSession, useNowSec } from "../hooks";
import { TimingGanttBar } from "../TimingGanttBar";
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
import { agentRunElapsedSec, agentStatusBadge, applyAgentRunStep, formatTokens, isAgentRunActive, roundOutcomeMeta, totalRunTokens, type ResumeAgentTarget } from "./AgentRunDrawer";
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
    opts?: { tab?: "overview" | "sessions" | "code"; highlightJobId?: string; highlightSessionId?: string | null },
  ) => void;
  onOpenAgentRun?: (runId: string) => void;
  onLaunchAgent?: (projectId: string, cardCode?: string | null) => void;
  onResumeSession?: (target: ResumeAgentTarget) => void;
}

type MissionTab = "live" | "analytics";
type ListFilter = "live_focus" | "ready" | "agents" | "history";
type HistorySubFilter = "all" | "formal" | "ordinary";

function formatJobStageBreakdown(j: OpsJobRow): string | undefined {
  const parts = (
    [["等待", j.waitMs], ["准备", j.prepareMs], ["构建", j.buildMs], ["审计", j.auditMs]] as const
  )
    .filter(([, v]) => v != null)
    .map(([label, v]) => `${label} ${durationMs(v)}`);
  return parts.length > 0 ? parts.join(" · ") : undefined;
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
  return { label: JOB_STATE_LABELS[j.state.toLowerCase()] || j.state, pct: null };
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
  const [tab, setTab] = useState<MissionTab>("live");
  const [listFilter, setListFilter] = useState<ListFilter>("live_focus");
  const [historySub, setHistorySub] = useState<HistorySubFilter>("all");
  const [projectFilter, setProjectFilter] = useState("");
  const [onlyMyAgents, setOnlyMyAgents] = useState(false);
  const [searchQuery, setSearchQuery] = useState("");

  const [busyJobId, setBusyJobId] = useState<string | null>(null);
  const [busySessionId, setBusySessionId] = useState<string | null>(null);
  const [notice, setNotice] = useState("");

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
      opts?: { tab?: "overview" | "sessions" | "code"; highlightJobId?: string; highlightSessionId?: string | null },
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

  // Latest known job per session (for enriching claimed task cards and 1-click job inspection)
  const latestJobBySession = useMemo(() => {
    const map = new Map<string, OpsJobRow>();
    for (const j of allJobs) {
      if (!j.sessionId) continue;
      const prev = map.get(j.sessionId);
      if (!prev) {
        map.set(j.sessionId, j);
        continue;
      }
      const curActive = isActiveJobState(j.state);
      const prevActive = isActiveJobState(prev.state);
      if ((curActive && !prevActive) || (curActive === prevActive && j.createdAt > prev.createdAt)) {
        map.set(j.sessionId, j);
      }
    }
    return map;
  }, [allJobs]);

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
      recentJobsAll.filter(
        j =>
          (!projectFilter || j.projectId === projectFilter) &&
          (historySub !== "formal" || j.kind === "ACCEPTANCE") &&
          (historySub !== "ordinary" || j.kind !== "ACCEPTANCE") &&
          matchesJobSearch(j),
      ),
    [recentJobsAll, projectFilter, historySub, matchesJobSearch],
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

  const liveNowSec = localNowSec + serverOffsetSecRef.current;
  const activeCount = activeJobsAll.length;

  const renderAgentBadge = (runId?: string | null, model?: string | null) =>
    runId ? (
      <button
        type="button"
        className="vl-btn sm"
        style={{ height: 20, padding: "0 6px", fontSize: 11, maxWidth: 140 }}
        title={`内置托管 Agent (${model || "Agent"}) · 点击查看实时轨迹`}
        onClick={e => {
          e.stopPropagation();
          onOpenAgentRun?.(runId);
        }}
      >
        <Bot size={11} style={{ flexShrink: 0 }} />
        <span className="mono" style={{ overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" }}>
          {model || "Agent"}
        </span>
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
        : JOB_STATE_LABELS[st] || j.state;
    const progress = active ? computeActiveCardProgress(j) : null;
    const selected = activeJobId === j.id;

    return (
      <article
        key={j.id}
        className={`mission-card mission-card-job ${active ? "is-active" : ""} ${selected ? "selected" : ""}`}
        {...clickableProps(() => openJobDrawer(j.id, "overview"))}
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
            {active && renderAgentBadge(j.agentRunId, j.agentModel)}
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
            {j.workerNodeName ? ` · ${j.workerNodeName}` : ""}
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
    const activeSessJob = sessJob && isActiveJobState(sessJob.state) ? sessJob : null;
    const claimStatusLabel = sessionStatusLabel(cState, activeSessJob?.kind);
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
        {...clickableProps(() => handleOpenCardFromMission(c.cardCode, c.projectId))}
      >
        <div className="mission-card-head">
          <div className="mission-card-id-group">
            <span className={`vl-dot dot-${cState}`} />
            <code className="mission-card-code">{c.projectId}:{c.cardCode}</code>
            {renderAgentBadge(c.agentRunId, c.agentModel)}
          </div>
          <div style={{ display: "inline-flex", alignItems: "center", gap: 6, flexShrink: 0 }}>
            <span
              className="mono mission-elapsed is-live"
              title={c.createdAt ? `领取于 ${clockTime(c.createdAt, true)}` : undefined}
            >
              {liveDuration(claimElapsedSec)}
            </span>
            <span className="vl-status-pill" style={{ height: 22, fontSize: 11 }}>
              {claimStatusLabel}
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
              ? ` · ${isActiveJobState(sessJob.state) ? "编译中" : "最近"} ${sessJob.kind}`
              : ` · ${c.sessionId.slice(0, 8)}`}
          </span>
          <div className="mission-card-actions">
            {canResume && onResumeSession && (
              <button
                type="button"
                className="vl-btn sm primary"
                style={{ height: 22, padding: "0 7px", fontSize: 11 }}
                title="派内置 Agent 接管此活跃会话续跑"
                onClick={e => {
                  e.stopPropagation();
                  onResumeSession({ projectId: c.projectId, cardCode: c.cardCode, resumeSessionId: c.sessionId });
                }}
              >
                <Bot size={11} /> 续跑
              </button>
            )}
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

  const renderReadyCard = (item: ReadyCardRow) => {
    const readyWaitSec =
      typeof item.updatedAt === "number" && Number.isFinite(item.updatedAt) && item.updatedAt > 0
        ? Math.max(0, liveNowSec - item.updatedAt)
        : null;
    return (
      <article
        key={`${item.projectId}:${item.code}`}
        className="mission-card mission-card-ready"
        {...clickableProps(() => handleOpenCardFromMission(item.code, item.projectId))}
      >
        <div className="mission-card-head">
          <div className="mission-card-id-group">
            <span className="vl-dot dot-ready" />
            <code className="mission-card-code">{item.projectId}:{item.code}</code>
            <span className="vl-badge">{CARD_KIND_LABELS[item.cardKind] || item.cardKind}</span>
          </div>
          <div style={{ display: "inline-flex", alignItems: "center", gap: 6, flexShrink: 0 }}>
            <span
              className="mono mission-elapsed is-live"
              title={item.updatedAt ? `就绪于 ${clockTime(item.updatedAt, true)}` : undefined}
            >
              等 {liveDuration(readyWaitSec)}
            </span>
            <span className="vl-status-pill" style={{ height: 22, fontSize: 11 }}>
              可领取
            </span>
          </div>
        </div>

        <div className="mission-card-title" title={item.title}>
          {item.title}
        </div>

        <div className="mission-card-foot mono">
          <span className="mission-card-owner">
            {item.targetPath || item.ownedPaths[0] || `前置依赖 ${item.dependsOnCount} 项`}
          </span>
          <span style={{ fontSize: 11, color: "var(--text-3)", flexShrink: 0 }}>
            点击查看档案 →
          </span>
        </div>
      </article>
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
                  { value: "ready", label: `可领取 (${filteredReadyCards.length})` },
                  { value: "agents", label: `托管 Agent (${agentRuns.filter(r => isAgentRunActive(r.status) && (!onlyMyAgents || !user || r.userId === user.id)).length})` },
                  { value: "history", label: `历史 (${historyTabCountText})` },
                ]}
              />

              {listFilter === "agents" && user && onLaunchAgent && (
                <button
                  type="button"
                  className="vl-btn sm primary"
                  onClick={() => onLaunchAgent("", null)}
                >
                  <Bot size={13} /> 启动连续托管
                </button>
              )}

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
              {listFilter === "agents" ? (
                user && <VlCheckbox checked={onlyMyAgents} onChange={setOnlyMyAgents} label="仅看我的" />
              ) : projects.length > 0 ? (
                <VlSelect
                  size="sm"
                  ariaLabel="按项目筛选运行台作业"
                  value={projectFilter}
                  options={[
                    { value: "", label: "全部项目" },
                    ...projects.map(p => ({ value: p.id, label: `${p.id} · ${p.title}` })),
                  ]}
                  onChange={setProjectFilter}
                />
              ) : null}
              <SearchInput
                className="mission-board-search"
                iconSize={13}
                clearable
                value={searchQuery}
                onChange={setSearchQuery}
                placeholder="搜索卡号、节点、持有者…"
                ariaLabel="搜索运行台卡片与作业"
              />
            </div>
          </div>

          {listFilter === "live_focus" && (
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
          )}

          {listFilter === "ready" && (
            !ops ? (
              <div className="vl-loading">正在加载可领取卡片…</div>
            ) : filteredReadyCards.length === 0 ? (
              <div className="mission-empty-inline">当前没有可领取（READY）的任务卡。</div>
            ) : (
              <div className="mission-card-grid">{filteredReadyCards.map(renderReadyCard)}</div>
            )
          )}

          {listFilter === "agents" && (() => {
            const filteredAgentRuns = agentRuns.filter(run =>
              (!onlyMyAgents || !user || run.userId === user.id) &&
              matchesQuery(
                normalizedQuery,
                run.projectId || "全部项目",
                run.username,
                run.targetCardCode,
                ...(run.rounds || []).flatMap(r => [r.cardCode, r.projectId]),
                run.model, run.workerNodeName, run.status, run.stopReason,
              ),
            );
            return agentRunsLoading && agentRuns.length === 0 ? (
              <div className="vl-loading">正在加载内置 Agent 运行记录…</div>
            ) : filteredAgentRuns.length === 0 ? (
              <div className="mission-empty-inline">
                {agentRuns.length === 0
                  ? "暂无内置托管 Agent 运行记录。点击上方「启动连续托管」或打开任意 READY 卡片档案派单。"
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
                      {...clickableProps(() => onOpenAgentRun?.(run.id))}
                    >
                      <div className="mission-card-head">
                        <div className="mission-card-id-group">
                          <Bot size={14} style={{ flexShrink: 0, color: "var(--text-2)" }} />
                          <strong className="agent-run-scope" title={run.projectId || "全部项目"}>{run.projectId || "全部项目"}</strong>
                          <span className="vl-badge">{run.mode === "AUTO_LOOP" ? "连续托管" : "单卡"}</span>
                        </div>
                        <div style={{ display: "inline-flex", alignItems: "center", gap: 6, flexShrink: 0 }}>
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
                              ? (rounds.length > 0 ? `等待新卡 · 已跑 ${rounds.length} 轮` : "等待新卡")
                              : rounds.length > 0 ? `任务轮次 (${rounds.length})` : "关联卡片"}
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

                      <div className="agent-run-metrics mono">
                        <div><span>步数</span><strong>{run.stepCount}/{run.maxSteps <= 0 ? "∞" : run.maxSteps}</strong></div>
                        <div><span>Token</span><strong>{formatTokens(totalRunTokens(run))}</strong></div>
                        <div><span>完成</span><strong>{run.cardsCompleted}/{run.maxCards}</strong></div>
                      </div>

                      {showReason && (
                        <div className={`agent-run-reason mono${run.status === "FAILED" ? " is-error" : ""}`} title={run.stopReason!}>
                          {run.stopReason}
                        </div>
                      )}

                      <div className="mission-card-foot mono">
                        <span className="mission-card-owner" title={`${run.model || "—"} · ${run.workerNodeName || "—"}`}>
                          {run.model || "—"}{run.reasoningEffort ? ` (${run.reasoningEffort})` : ""}
                          {run.workerNodeName ? ` · ${run.workerNodeName}` : ""}
                        </span>
                        <span style={{ flexShrink: 0, color: isMine ? "var(--text-2)" : "var(--text-3)" }}>
                          {run.username ? `@${run.username}` : "—"}
                        </span>
                      </div>
                    </article>
                  );
                })}
              </div>
            );
          })()}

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
        <MissionAnalyticsTab
          authVersion={authVersion}
          onOpenJobDrawer={openJobDrawer}
          onOpenCardDossier={handleOpenCardFromMission}
        />
      )}
    </section>
  );
}
