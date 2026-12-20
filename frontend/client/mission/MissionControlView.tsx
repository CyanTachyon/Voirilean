import { Fragment, useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  Activity,
  BarChart3,
  ChevronDown,
  ChevronRight,
  Copy,
  Download,
  ExternalLink,
  Filter,
  Maximize2,
  Minimize2,
  Pin,
  PinOff,
  Search,
  Terminal,
  X,
  XCircle,
} from "lucide-react";
import { apiFetch, fetchPanelJobLog, fetchPanelSessionDetail } from "../api";
import { copyTextToClipboard, triggerBlobDownload } from "../browser";
import { promptDialog } from "../DialogHost";
import { TimingGanttBar } from "../dossier/CardDossierDrawer";
import {
  CARD_KIND_LABELS,
  isProjectAdmin,
  JOB_PHASE_LABELS,
  JOB_STATE_LABELS,
  SESSION_STATE_LABELS,
} from "../domain";
import { clockTime, duration, durationMs, liveDuration } from "../format";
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

const OPS_EVENTS = ["jobs_changed", "project_changed", "workers_changed"] as const;
const READY_EVENTS = ["project_changed"] as const;
const METRICS_EVENTS = ["jobs_changed"] as const;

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
type ListFilter = "live_focus" | "ready" | "claims" | "running" | "history";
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

function classifyLogLine(line: string): "err" | "warn" | "ok" | "normal" {
  const low = line.toLowerCase();
  if (low.includes("error:") || low.includes("uncaught") || low.includes("failed") || low.includes("violation")) {
    return "err";
  }
  if (low.includes("warning:") || low.includes("[warn]")) return "warn";
  if (low.includes("✔") || low.includes("build completed") || low.includes("audit passed")) return "ok";
  return "normal";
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
  const [selectedJobId, setSelectedJobId] = useState<string | null>(initialJobId || null);
  const [selectedClaimSessionId, setSelectedClaimSessionId] = useState<string | null>(null);
  const [claimLookupLoading, setClaimLookupLoading] = useState(false);
  const [terminalFull, setTerminalFull] = useState(false);
  const userPickedRef = useRef(Boolean(initialJobId));

  // Full-width streaming log state
  const [logText, setLogText] = useState("");
  const [logEof, setLogEof] = useState(false);
  const [logState, setLogState] = useState("");
  const [logPhase, setLogPhase] = useState("");
  const [logLoading, setLogLoading] = useState(false);
  const [logError, setLogError] = useState("");
  const [logSearch, setLogSearch] = useState("");
  const [onlyErrors, setOnlyErrors] = useState(false);
  const [autoFollow, setAutoFollow] = useState(true);
  const [copiedLog, setCopiedLog] = useState(false);

  const [busyJobId, setBusyJobId] = useState<string | null>(null);
  const [busySessionId, setBusySessionId] = useState<string | null>(null);
  const [notice, setNotice] = useState("");
  const [readyCards, setReadyCards] = useState<ReadyCardEntry[]>([]);
  const [readyLoading, setReadyLoading] = useState(false);
  const [analyticsHours, setAnalyticsHours] = useState<"1" | "24" | "168">("24");
  const [slowLane, setSlowLane] = useState<"formal" | "ordinary">("formal");
  const [expandedSlowJobId, setExpandedSlowJobId] = useState<string | null>(null);
  const [selectedSlowJobFallback, setSelectedSlowJobFallback] = useState<{
    entry: SlowJobEntry;
    lane: "formal" | "ordinary";
  } | null>(null);

  const logPreRef = useRef<HTMLPreElement | null>(null);
  const nextOffsetRef = useRef(0);

  const { data: ops, error: opsError, setError: setOpsError, refresh: refreshOps } =
    useSseResource<OperationsSnapshot>({
      url: "/api/operations",
      events: OPS_EVENTS,
      authVersion,
      pollMs: 15_000,
      errorMessage: "无法读取运行台实时作业状态。",
    });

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

  useEffect(() => {
    if (initialJobId) {
      userPickedRef.current = true;
      setTab("live");
      setSelectedClaimSessionId(null);
      setSelectedJobId(initialJobId);
      onConsumeInitialJob?.();
    }
  }, [initialJobId, onConsumeInitialJob]);

  const activeJobsAll = useMemo<OpsJobRow[]>(() => {
    if (!ops) return [];
    const seen = new Set<string>();
    const list: OpsJobRow[] = [];
    for (const row of [...ops.formalActive, ...ops.ordinaryActive]) {
      if (!seen.has(row.id)) {
        seen.add(row.id);
        list.push(row);
      }
    }
    return list;
  }, [ops]);

  const recentJobsAll = useMemo<OpsJobRow[]>(() => {
    if (!ops) return [];
    const seen = new Set<string>(activeJobsAll.map(j => j.id));
    const list: OpsJobRow[] = [];
    for (const row of [...ops.formalRecent, ...ops.ordinaryRecent]) {
      if (!seen.has(row.id)) {
        seen.add(row.id);
        list.push(row);
      }
    }
    list.sort(
      (a, b) =>
        (b.finishedAt ?? b.createdAt) - (a.finishedAt ?? a.createdAt) ||
        b.createdAt - a.createdAt,
    );
    return list;
  }, [ops, activeJobsAll]);

  const allJobs = useMemo<OpsJobRow[]>(
    () => [...activeJobsAll, ...recentJobsAll],
    [activeJobsAll, recentJobsAll],
  );

  // Smart auto-selection: always prefer active in-flight jobs first; promote newly started active jobs unless user manually pinned a job/claim
  useEffect(() => {
    if (selectedClaimSessionId) return;
    if (!selectedJobId) {
      const first = activeJobsAll[0] || recentJobsAll[0];
      if (first) setSelectedJobId(first.id);
      return;
    }
    if (!userPickedRef.current && activeJobsAll.length > 0) {
      const cur = allJobs.find(j => j.id === selectedJobId);
      if (!cur || !isActiveJob(cur.state)) {
        setSelectedJobId(activeJobsAll[0].id);
      }
    }
  }, [selectedJobId, selectedClaimSessionId, activeJobsAll, recentJobsAll, allJobs]);

  const selectedJob = useMemo(
    () => allJobs.find(j => j.id === selectedJobId) || null,
    [allJobs, selectedJobId],
  );

  const selectedClaim = useMemo(
    () => (ops?.claims || []).find(c => c.sessionId === selectedClaimSessionId) || null,
    [ops?.claims, selectedClaimSessionId],
  );

  // Latest known job per session (for enriching claimed task cards and 1-click claim inspection)
  const latestJobBySession = useMemo(() => {
    const map = new Map<string, OpsJobRow>();
    for (const j of allJobs) {
      const prev = map.get(j.sessionId);
      if (!prev || (isActiveJob(j.state) && !isActiveJob(prev.state)) || j.createdAt > prev.createdAt) {
        map.set(j.sessionId, j);
      }
    }
    return map;
  }, [allJobs]);

  const handleSelectClaim = useCallback(
    async (claim: ActiveClaimRow) => {
      userPickedRef.current = true;
      setSelectedClaimSessionId(claim.sessionId);
      const known = latestJobBySession.get(claim.sessionId);
      if (known) {
        setSelectedJobId(known.id);
        return;
      }
      setClaimLookupLoading(true);
      try {
        const detail = await fetchPanelSessionDetail(claim.sessionId);
        const latest = detail.jobs[detail.jobs.length - 1];
        if (latest) {
          setSelectedJobId(latest.id);
        } else {
          setSelectedJobId(null);
        }
      } catch {
        setSelectedJobId(null);
      } finally {
        setClaimLookupLoading(false);
      }
    },
    [latestJobBySession],
  );

  // Incremental un-truncated streaming log tailing via GET /api/jobs/{id}/log?offset=&limit=65536
  useEffect(() => {
    if (tab !== "live" || !selectedJobId) return;
    let cancelled = false;
    let timer: number | undefined;
    nextOffsetRef.current = 0;
    setLogText("");
    setLogEof(false);
    setLogError("");
    setLogLoading(true);
    setLogState("");
    setLogPhase("");

    const pump = async (initial: boolean) => {
      try {
        let safety = 0;
        while (!cancelled && safety < 24) {
          safety++;
          const slice = await fetchPanelJobLog(selectedJobId, nextOffsetRef.current, 65536);
          if (cancelled) return;
          setLogState(slice.state.toLowerCase());
          setLogPhase((slice.phase || "").toLowerCase());
          if (slice.content) {
            setLogText(prev => (nextOffsetRef.current === 0 ? slice.content : prev + slice.content));
          }
          const advanced = slice.nextOffset > nextOffsetRef.current;
          nextOffsetRef.current = slice.nextOffset;
          setLogEof(slice.eof);
          if (initial) setLogLoading(false);
          if (slice.eof || !advanced) break;
        }
      } catch (err) {
        if (!cancelled) {
          setLogLoading(false);
          setLogError(err instanceof Error ? err.message : String(err));
        }
        return;
      }
      if (!cancelled) {
        setLogLoading(false);
        timer = window.setTimeout(() => void pump(false), 1600);
      }
    };

    void pump(true);
    return () => {
      cancelled = true;
      if (timer != null) window.clearTimeout(timer);
    };
  }, [tab, selectedJobId]);

  useEffect(() => {
    if (autoFollow && logPreRef.current) {
      logPreRef.current.scrollTop = logPreRef.current.scrollHeight;
    }
  }, [logText, autoFollow]);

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

  const filteredActiveJobs = useMemo(
    () => activeJobsAll.filter(j => !projectFilter || j.projectId === projectFilter),
    [activeJobsAll, projectFilter],
  );

  const filteredRecentJobs = useMemo(() => {
    return recentJobsAll.filter(j => {
      if (projectFilter && j.projectId !== projectFilter) return false;
      if (historySub === "formal") return j.kind === "ACCEPTANCE";
      if (historySub === "ordinary") return j.kind !== "ACCEPTANCE";
      return true;
    });
  }, [recentJobsAll, projectFilter, historySub]);

  const filteredClaims = useMemo(() => {
    return (ops?.claims || []).filter(c => !projectFilter || c.projectId === projectFilter);
  }, [ops?.claims, projectFilter]);

  const filteredReadyCards = useMemo(() => {
    return readyCards.filter(item => !projectFilter || item.projectId === projectFilter);
  }, [readyCards, projectFilter]);

  const renderedLogLines = useMemo(() => {
    if (!logText) return [];
    const q = logSearch.trim().toLowerCase();
    const lines = logText.split("\n");
    const out: { idx: number; text: string; kind: "err" | "warn" | "ok" | "normal" }[] = [];
    for (let i = 0; i < lines.length; i++) {
      const text = lines[i];
      const kind = classifyLogLine(text);
      if (onlyErrors && kind !== "err" && kind !== "warn") continue;
      if (q && !text.toLowerCase().includes(q)) continue;
      out.push({ idx: i, text, kind });
    }
    return out;
  }, [logText, logSearch, onlyErrors]);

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

  const liveNowSec = Math.floor((nowMs + serverOffsetMsRef.current) / 1000);
  const activeCount = (ops?.formalActive.length || 0) + (ops?.ordinaryActive.length || 0);
  const win = metrics?.windows[analyticsHours];

  useEffect(() => {
    if (!win) return;
    if (slowLane === "formal" && win.formalSlowJobs.length === 0 && win.ordinarySlowJobs.length > 0) {
      setSlowLane("ordinary");
    } else if (slowLane === "ordinary" && win.ordinarySlowJobs.length === 0 && win.formalSlowJobs.length > 0) {
      setSlowLane("formal");
    }
  }, [win, slowLane]);

  const activeSlowFallback =
    !selectedJob && selectedSlowJobFallback && selectedSlowJobFallback.entry.id === selectedJobId
      ? selectedSlowJobFallback
      : null;
  const activeTerminalState = (
    selectedJob?.state ||
    activeSlowFallback?.entry.state ||
    logState ||
    "queued"
  ).toLowerCase();
  const activeTerminalPhase = (selectedJob?.phase || logPhase || "").toLowerCase();
  const slowJobsList = win
    ? slowLane === "formal"
      ? win.formalSlowJobs
      : win.ordinarySlowJobs
    : [];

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
              userPickedRef.current = true;
              setSelectedClaimSessionId(null);
              setSelectedSlowJobFallback({ entry: sj, lane: slowLane });
              setSelectedJobId(sj.id);
              setTab("live");
            }}
          >
            <Terminal size={12} /> 在全宽终端查看完整日志 ↗
          </button>
          <button
            type="button"
            className="vl-btn sm"
            onClick={e => {
              e.stopPropagation();
              onOpenCardDossier(sj.cardCode, sj.projectId, {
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

      {/* SUB-TAB 1: Master-Detail Full-Width Streaming Terminal (Live-First Design!) */}
      {tab === "live" && (
        <div className={`mission-split ${terminalFull ? "terminal-full" : ""}`}>
          {!terminalFull && (
            <div className="mission-list-pane">
              <div style={{ padding: "8px 10px", borderBottom: "1px solid var(--border)" }}>
                <SlidingTabs<ListFilter>
                  variant="sm"
                  ariaLabel="作业与任务列表筛选"
                  value={listFilter}
                  onChange={setListFilter}
                  items={[
                    { value: "live_focus", label: `进行中 (${filteredActiveJobs.length + filteredClaims.length})` },
                    { value: "ready", label: `可领取 (${filteredReadyCards.length})` },
                    { value: "claims", label: `领取中 (${filteredClaims.length})` },
                    { value: "running", label: `运行 (${filteredActiveJobs.length})` },
                    { value: "history", label: `历史 (${recentJobsAll.filter(j => !projectFilter || j.projectId === projectFilter).length})` },
                  ]}
                />
              </div>

              {projects.length > 0 && (
                <div style={{ padding: "6px 10px", borderBottom: "1px solid var(--border)", display: "flex", alignItems: "center", gap: 8 }}>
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
                </div>
              )}

              {listFilter === "history" && (
                <div style={{ padding: "6px 10px", borderBottom: "1px solid var(--border)", background: "var(--surface-2)" }}>
                  <SlidingTabs<HistorySubFilter>
                    variant="sm"
                    ariaLabel="历史作业分类"
                    value={historySub}
                    onChange={setHistorySub}
                    items={[
                      { value: "all", label: "全部历史" },
                      { value: "formal", label: "正式验收" },
                      { value: "ordinary", label: "诊断与预检" },
                    ]}
                  />
                </div>
              )}

              <div className="mission-list-scroll">
                {(() => {
                  const renderJobRow = (j: OpsJobRow) => {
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
                    return (
                      <div
                        key={j.id}
                        role="button"
                        tabIndex={0}
                        className={`mission-row ${selectedJobId === j.id ? "selected" : ""}`}
                        onClick={() => {
                          userPickedRef.current = true;
                          setSelectedClaimSessionId(null);
                          setSelectedJobId(j.id);
                        }}
                        onKeyDown={e => {
                          if (e.key === "Enter" || e.key === " ") {
                            e.preventDefault();
                            userPickedRef.current = true;
                            setSelectedClaimSessionId(null);
                            setSelectedJobId(j.id);
                          }
                        }}
                      >
                        <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 8 }}>
                          <div style={{ display: "flex", alignItems: "center", gap: 7, minWidth: 0 }}>
                            <span className={`vl-dot dot-${st}`} />
                            <code style={{ fontSize: 12.5, fontWeight: 600, overflow: "hidden", textOverflow: "ellipsis" }}>
                              {j.projectId}:{j.cardCode}
                            </code>
                            <span className="vl-badge">{j.kind}</span>
                          </div>
                          <span className="mono" style={{ fontSize: 11.5, color: "var(--text-2)", flexShrink: 0 }}>
                            {stateText}
                          </span>
                        </div>
                        <div style={{ fontSize: 12, color: "var(--text-2)", overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" }}>
                          {j.targetPath || j.cardTitle}
                        </div>
                        <div className="mono" style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 6, fontSize: 11, color: "var(--text-3)" }}>
                          <span style={{ overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" }}>
                            {j.ownerDisplayName || j.ownerUsername || "—"}
                            {j.workerNodeName ? ` · ${j.workerNodeName}${j.slotIndex != null ? ` #${j.slotIndex + 1}` : ""}` : ""}
                          </span>
                          <div style={{ display: "inline-flex", alignItems: "center", gap: 6, flexShrink: 0 }}>
                            {active ? (
                              <span
                                className="mission-elapsed is-live"
                                title={
                                  activeRunSec != null
                                    ? `总耗时 ${liveDuration(activeElapsedSec)}（排队 ${liveDuration(activeWaitSec)} · 执行 ${liveDuration(activeRunSec)}）`
                                    : `已排队 ${liveDuration(activeWaitSec)}`
                                }
                              >
                                已耗时 {liveDuration(activeElapsedSec)}
                              </span>
                            ) : (
                              <>
                                <span className="mission-elapsed" title={stageBreakdown}>
                                  耗时 {durationMs(totalDurMs)}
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
                      </div>
                    );
                  };

                  const renderClaimRow = (c: ActiveClaimRow) => {
                    const cState = c.state.toLowerCase();
                    const sessJob = latestJobBySession.get(c.sessionId);
                    const isSelected = selectedClaimSessionId === c.sessionId;
                    const claimElapsedSec =
                      typeof c.createdAt === "number" && Number.isFinite(c.createdAt) && c.createdAt > 0
                        ? Math.max(0, liveNowSec - c.createdAt)
                        : null;
                    return (
                      <div
                        key={c.sessionId}
                        role="button"
                        tabIndex={0}
                        className={`mission-row ${isSelected ? "selected" : ""}`}
                        onClick={() => void handleSelectClaim(c)}
                        onKeyDown={e => {
                          if (e.key === "Enter" || e.key === " ") {
                            e.preventDefault();
                            void handleSelectClaim(c);
                          }
                        }}
                      >
                        <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 8 }}>
                          <div style={{ display: "flex", alignItems: "center", gap: 7, minWidth: 0 }}>
                            <span className={`vl-dot dot-${cState}`} />
                            <code style={{ fontSize: 12.5, fontWeight: 600, overflow: "hidden", textOverflow: "ellipsis" }}>
                              {c.projectId}:{c.cardCode}
                            </code>
                          </div>
                          <div style={{ display: "inline-flex", alignItems: "center", gap: 6, flexShrink: 0 }}>
                            <span
                              className="mono mission-elapsed is-live"
                              title={c.createdAt ? `领取于 ${clockTime(c.createdAt, true)}` : undefined}
                            >
                              已耗时 {liveDuration(claimElapsedSec)}
                            </span>
                            <span className="vl-status-pill" style={{ height: 22, fontSize: 11 }}>
                              {SESSION_STATE_LABELS[cState] || c.state}
                            </span>
                          </div>
                        </div>
                        <div style={{ fontSize: 12, color: "var(--text-2)", overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" }}>
                          {c.cardTitle}
                        </div>
                        <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 6, fontSize: 11.5, color: "var(--text-3)" }}>
                          <span className="mono" style={{ overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" }}>
                            {c.ownerDisplayName || c.ownerUsername}
                            {sessJob
                              ? ` · ${isActiveJob(sessJob.state) ? "编译中" : "最近"} ${sessJob.kind}`
                              : ` · ${c.sessionId.slice(0, 8)}`}
                          </span>
                          <div style={{ display: "inline-flex", alignItems: "center", gap: 5, flexShrink: 0 }}>
                            <button
                              type="button"
                              className="vl-btn sm"
                              style={{ height: 22, padding: "0 7px", fontSize: 11 }}
                              onClick={e => {
                                e.stopPropagation();
                                onOpenCardDossier(c.cardCode, c.projectId, { tab: "sessions" });
                              }}
                            >
                              档案 ↗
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
                      </div>
                    );
                  };

                  if (listFilter === "live_focus") {
                    return (
                      <>
                        <div className="mission-group-title">
                          <span className={`vl-dot ${filteredActiveJobs.length > 0 ? "dot-running" : "dot-idle"}`} />
                          <span>运行与排队中诊断 / 验收</span>
                          <span className="mono">{filteredActiveJobs.length}</span>
                        </div>
                        {filteredActiveJobs.length === 0 ? (
                          <div className="mission-empty-inline">当前无排队或运行中的编译 / 验收作业</div>
                        ) : (
                          filteredActiveJobs.map(renderJobRow)
                        )}

                        <div className="mission-group-title" style={{ marginTop: 6 }}>
                          <span className={`vl-dot ${filteredClaims.length > 0 ? "dot-active" : "dot-idle"}`} />
                          <span>领取中任务会话</span>
                          <span className="mono">{filteredClaims.length}</span>
                        </div>
                        {filteredClaims.length === 0 ? (
                          <div className="mission-empty-inline">当前无 Agent 领取中的活跃卡片</div>
                        ) : (
                          filteredClaims.map(renderClaimRow)
                        )}
                      </>
                    );
                  }

                  if (listFilter === "ready") {
                    if (readyLoading && filteredReadyCards.length === 0) {
                      return <div className="vl-loading">正在加载可领取卡片…</div>;
                    }
                    return filteredReadyCards.length === 0 ? (
                      <div className="vl-loading">当前没有可领取（READY）的任务卡。</div>
                    ) : (
                      filteredReadyCards.map(item => {
                        const readyWaitSec =
                          typeof item.card.updatedAt === "number" &&
                          Number.isFinite(item.card.updatedAt) &&
                          item.card.updatedAt > 0
                            ? Math.max(0, liveNowSec - item.card.updatedAt)
                            : null;
                        return (
                          <div
                            key={`${item.projectId}:${item.card.code}`}
                            role="button"
                            tabIndex={0}
                            className="mission-row"
                            onClick={() => onOpenCardDossier(item.card.code, item.projectId)}
                            onKeyDown={e => {
                              if (e.key === "Enter" || e.key === " ") {
                                e.preventDefault();
                                onOpenCardDossier(item.card.code, item.projectId);
                              }
                            }}
                          >
                            <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 8 }}>
                              <div style={{ display: "flex", alignItems: "center", gap: 7, minWidth: 0 }}>
                                <span className="vl-dot dot-ready" />
                                <code style={{ fontSize: 12.5, fontWeight: 600, overflow: "hidden", textOverflow: "ellipsis" }}>
                                  {item.projectSlug}:{item.card.code}
                                </code>
                                <span className="vl-badge">{CARD_KIND_LABELS[item.card.cardKind] || item.card.cardKind}</span>
                              </div>
                              <div style={{ display: "inline-flex", alignItems: "center", gap: 6, flexShrink: 0 }}>
                                <span
                                  className="mono mission-elapsed is-live"
                                  title={item.card.updatedAt ? `就绪于 ${clockTime(item.card.updatedAt, true)}` : undefined}
                                >
                                  已等待 {liveDuration(readyWaitSec)}
                                </span>
                                <span className="vl-status-pill" style={{ height: 22, fontSize: 11 }}>
                                  可领取
                                </span>
                              </div>
                            </div>
                            <div style={{ fontSize: 12, color: "var(--text-2)", overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" }}>
                              {item.card.title}
                            </div>
                            <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 6, fontSize: 11.5, color: "var(--text-3)" }}>
                              <span className="mono" style={{ overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" }}>
                                {item.card.targetPath || item.card.ownedPaths[0] || `前置依赖 ${item.card.dependsOn.length} 项`}
                              </span>
                              <button
                                type="button"
                                className="vl-btn sm"
                                style={{ height: 22, padding: "0 7px", fontSize: 11, flexShrink: 0 }}
                                onClick={e => {
                                  e.stopPropagation();
                                  onOpenCardDossier(item.card.code, item.projectId);
                                }}
                              >
                                档案 ↗
                              </button>
                            </div>
                          </div>
                        );
                      })
                    );
                  }

                  if (listFilter === "claims") {
                    return filteredClaims.length === 0 ? (
                      <div className="vl-loading">当前没有活跃领取会话。</div>
                    ) : (
                      filteredClaims.map(renderClaimRow)
                    );
                  }

                  if (listFilter === "running") {
                    return filteredActiveJobs.length === 0 ? (
                      <div className="vl-loading">当前没有运行或排队中的诊断 / 验收作业。</div>
                    ) : (
                      filteredActiveJobs.map(renderJobRow)
                    );
                  }

                  return filteredRecentJobs.length === 0 ? (
                    <div className="vl-loading">当前筛选条件下暂无历史作业记录。</div>
                  ) : (
                    filteredRecentJobs.map(renderJobRow)
                  );
                })()}
              </div>
            </div>
          )}

          {/* Full-Width Un-Truncated Streaming Log Console */}
          <div className="mission-terminal">
            <div className="mission-terminal-head">
              <div className="mission-term-head-row">
                <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 8, flex: 1, minWidth: 0 }}>
                  {selectedJob ? (
                    <>
                      <span className="mission-term-title-group">
                        <span className={`vl-dot lg dot-${activeTerminalState}`} />
                        <button
                          type="button"
                          className="vl-link-btn mono"
                          style={{ fontSize: 14, fontWeight: 600, minWidth: 0, overflowWrap: "anywhere", textAlign: "left" }}
                          onClick={() => onOpenCardDossier(selectedJob.cardCode, selectedJob.projectId, { tab: "sessions", highlightJobId: selectedJob.id })}
                        >
                          {selectedJob.projectId}:{selectedJob.cardCode} <ExternalLink size={12} style={{ flexShrink: 0 }} />
                        </button>
                      </span>
                      <span className="vl-badge">{selectedJob.kind}</span>
                      <span className="vl-badge">
                        {activeTerminalState === "running"
                          ? JOB_PHASE_LABELS[activeTerminalPhase] || selectedJob.phase
                          : JOB_STATE_LABELS[activeTerminalState] || selectedJob.state}
                      </span>
                      {!isActiveJob(selectedJob.state) && activeJobsAll.length === 0 && (
                        <span className="vl-badge">历史作业回放</span>
                      )}
                      {isActiveJob(selectedJob.state) && (
                        <span className="mono mission-elapsed is-live">
                          已耗时 {liveDuration(Math.max(0, liveNowSec - selectedJob.createdAt))}
                        </span>
                      )}
                      {selectedJob.workerNodeName && (
                        <span className="mono" style={{ fontSize: 12, color: "var(--text-2)" }}>
                          {selectedJob.workerNodeName}
                          {selectedJob.slotIndex != null ? ` · slot #${selectedJob.slotIndex + 1}` : ""}
                        </span>
                      )}
                    </>
                  ) : activeSlowFallback ? (
                    <>
                      <span className="mission-term-title-group">
                        <span className={`vl-dot lg dot-${activeTerminalState}`} />
                        <button
                          type="button"
                          className="vl-link-btn mono"
                          style={{ fontSize: 14, fontWeight: 600, minWidth: 0, overflowWrap: "anywhere", textAlign: "left" }}
                          onClick={() =>
                            onOpenCardDossier(activeSlowFallback.entry.cardCode, activeSlowFallback.entry.projectId, {
                              tab: "sessions",
                              highlightJobId: activeSlowFallback.entry.id,
                            })
                          }
                        >
                          {activeSlowFallback.entry.projectId}:{activeSlowFallback.entry.cardCode} <ExternalLink size={12} style={{ flexShrink: 0 }} />
                        </button>
                      </span>
                      <span className="vl-badge">
                        {activeSlowFallback.lane === "formal" ? "ACCEPTANCE" : "DIAGNOSTIC"}
                      </span>
                      <span className="vl-badge">
                        {JOB_STATE_LABELS[activeTerminalState] || activeSlowFallback.entry.state}
                      </span>
                      {activeSlowFallback.entry.workerNodeName && (
                        <span className="mono" style={{ fontSize: 12, color: "var(--text-2)" }}>
                          {activeSlowFallback.entry.workerNodeName}
                        </span>
                      )}
                    </>
                  ) : selectedClaim ? (
                    <>
                      <span className="mission-term-title-group">
                        <span className={`vl-dot lg dot-${selectedClaim.state.toLowerCase()}`} />
                        <button
                          type="button"
                          className="vl-link-btn mono"
                          style={{ fontSize: 14, fontWeight: 600, minWidth: 0, overflowWrap: "anywhere", textAlign: "left" }}
                          onClick={() => onOpenCardDossier(selectedClaim.cardCode, selectedClaim.projectId, { tab: "sessions" })}
                        >
                          {selectedClaim.projectId}:{selectedClaim.cardCode} <ExternalLink size={12} style={{ flexShrink: 0 }} />
                        </button>
                      </span>
                      <span className="vl-badge">
                        {SESSION_STATE_LABELS[selectedClaim.state.toLowerCase()] || selectedClaim.state}
                      </span>
                      <span className="mono mission-elapsed is-live">
                        已耗时 {liveDuration(
                          typeof selectedClaim.createdAt === "number" &&
                            Number.isFinite(selectedClaim.createdAt) &&
                            selectedClaim.createdAt > 0
                            ? Math.max(0, liveNowSec - selectedClaim.createdAt)
                            : null,
                        )}
                      </span>
                      <span className="mono" style={{ fontSize: 12, color: "var(--text-2)" }}>
                        持有者 {selectedClaim.ownerDisplayName || selectedClaim.ownerUsername} · 会话 {selectedClaim.sessionId.slice(0, 8)}
                      </span>
                    </>
                  ) : selectedJobId ? (
                    <span className="mission-term-title-group">
                      <span className="vl-dot lg dot-idle" />
                      <code style={{ fontSize: 13.5 }}>作业 {selectedJobId}</code>
                    </span>
                  ) : (
                    <span className="mission-term-title-group">
                      <span className="vl-dot lg dot-idle" />
                      <span className="muted">选择左侧进行中的作业或领取中会话查看实时日志</span>
                    </span>
                  )}
                </div>

                <div style={{ display: "flex", alignItems: "center", gap: 6, flexShrink: 0 }}>
                  {selectedJob && canCancelJob(selectedJob) && (
                    <button
                      type="button"
                      className="vl-btn sm danger"
                      disabled={busyJobId === selectedJob.id}
                      onClick={() => void handleCancelJob(selectedJob)}
                    >
                      <XCircle size={13} /> {busyJobId === selectedJob.id ? "取消中…" : "取消作业"}
                    </button>
                  )}
                  <button
                    type="button"
                    className="icon-button mission-term-max-btn"
                    onClick={() => setTerminalFull(v => !v)}
                    title={terminalFull ? "退出全宽终端" : "全宽最大化终端"}
                    aria-label={terminalFull ? "退出全宽终端" : "全宽最大化终端"}
                  >
                    {terminalFull ? <Minimize2 size={15} /> : <Maximize2 size={15} />}
                  </button>
                </div>
              </div>

              {selectedJob ? (
                <TimingGanttBar
                  waitMs={
                    selectedJob.waitMs ??
                    (isActiveJob(selectedJob.state)
                      ? Math.max(0, (selectedJob.startedAt ?? liveNowSec) - selectedJob.createdAt) * 1000
                      : null)
                  }
                  prepareMs={selectedJob.prepareMs}
                  buildMs={selectedJob.buildMs}
                  auditMs={selectedJob.auditMs}
                  totalMs={
                    isActiveJob(selectedJob.state)
                      ? Math.max(0, liveNowSec - selectedJob.createdAt) * 1000
                      : finishedJobDurationMs(selectedJob)
                  }
                />
              ) : activeSlowFallback ? (
                <TimingGanttBar
                  waitMs={activeSlowFallback.entry.waitSec != null ? activeSlowFallback.entry.waitSec * 1000 : null}
                  prepareMs={activeSlowFallback.entry.prepareSec != null ? activeSlowFallback.entry.prepareSec * 1000 : null}
                  buildMs={activeSlowFallback.entry.buildSec != null ? activeSlowFallback.entry.buildSec * 1000 : null}
                  auditMs={activeSlowFallback.entry.auditSec != null ? activeSlowFallback.entry.auditSec * 1000 : null}
                  totalMs={
                    (activeSlowFallback.entry.totalSec ?? activeSlowFallback.entry.runSec) != null
                      ? (activeSlowFallback.entry.totalSec ?? activeSlowFallback.entry.runSec)! * 1000
                      : null
                  }
                />
              ) : null}
            </div>

            <div className="mission-terminal-toolbar">
              <div className="mission-terminal-toolbar-left">
                <div className="vl-search-wrap mission-log-search">
                  <Search size={13} className="vl-search-icon" aria-hidden="true" />
                  <input
                    className="vl-input sm"
                    value={logSearch}
                    onChange={e => setLogSearch(e.target.value)}
                    placeholder="过滤日志关键词…"
                    aria-label="过滤日志关键词"
                  />
                  {logSearch && (
                    <button
                      type="button"
                      className="icon-button"
                      style={{ position: "absolute", right: 2, top: "50%", transform: "translateY(-50%)", width: 24, height: 24 }}
                      onClick={() => setLogSearch("")}
                      aria-label="清空日志搜索"
                      title="清空搜索"
                    >
                      <X size={12} />
                    </button>
                  )}
                </div>
                <button
                  type="button"
                  className={`vl-btn sm ${onlyErrors ? "primary" : ""}`}
                  onClick={() => setOnlyErrors(v => !v)}
                >
                  <Filter size={12} /> 仅告警/错误
                </button>
              </div>

              <div className="mission-terminal-toolbar-right">
                <span className="mono mission-log-status">
                  {logEof ? "EOF" : selectedJobId ? "流式追尾中" : ""}
                  {logPhase ? ` · ${JOB_PHASE_LABELS[logPhase] || logPhase}` : ""}
                </span>
                <button
                  type="button"
                  className={`vl-btn sm ${autoFollow ? "primary" : ""}`}
                  onClick={() => setAutoFollow(v => !v)}
                  title="自动滚动到底部"
                >
                  {autoFollow ? <Pin size={12} /> : <PinOff size={12} />} 追尾
                </button>
                <button
                  type="button"
                  className="vl-btn sm"
                  disabled={!logText}
                  onClick={async () => {
                    await copyTextToClipboard(logText);
                    setCopiedLog(true);
                    window.setTimeout(() => setCopiedLog(false), 1600);
                  }}
                >
                  <Copy size={12} /> {copiedLog ? "已复制" : "复制"}
                </button>
                <button
                  type="button"
                  className="vl-btn sm"
                  disabled={!logText || !selectedJobId}
                  onClick={() => {
                    triggerBlobDownload(
                      new Blob([logText], { type: "text/plain;charset=utf-8" }),
                      `voirilean-job-${selectedJobId!.slice(0, 8)}.log`,
                    );
                  }}
                >
                  <Download size={12} /> .log
                </button>
              </div>
            </div>

            <pre ref={logPreRef} className="mission-terminal-pre">
              {claimLookupLoading ? (
                <span className="muted">正在查询该领取会话的最近编译作业…</span>
              ) : logError ? (
                <span className="log-line-err">读取日志失败：{logError}</span>
              ) : logLoading && !logText ? (
                <span className="muted">正在从服务端流式拉取完整作业日志…</span>
              ) : !selectedJobId ? (
                selectedClaim ? (
                  <span className="muted">
                    {`${selectedClaim.ownerDisplayName || selectedClaim.ownerUsername} 已领取 ${selectedClaim.projectId}:${selectedClaim.cardCode}（${selectedClaim.cardTitle}），会话 ${selectedClaim.sessionId.slice(0, 8)} 当前正在本地推导或拆卡，尚未提交首次编译诊断作业。`}
                  </span>
                ) : (
                  <span className="muted">当前无进行中的编译作业；可点击左侧「领取中任务」或切至「历史」查看近期日志。</span>
                )
              ) : renderedLogLines.length === 0 ? (
                <span className="muted">{logText ? "没有匹配当前过滤条件的日志行。" : "作业尚无输出日志，正在等待执行节点回传…"}</span>
              ) : (
                renderedLogLines.map(item => (
                  <span
                    key={item.idx}
                    className={
                      item.kind === "err"
                        ? "log-line-err"
                        : item.kind === "warn"
                          ? "log-line-warn"
                          : item.kind === "ok"
                            ? "log-line-ok"
                            : undefined
                    }
                  >
                    {item.text}
                    {"\n"}
                  </span>
                ))
              )}
            </pre>
          </div>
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

          {/* Slowest Jobs Bottleneck Diagnostics Table (Inline Expandable!) */}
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
    </section>
  );
}
