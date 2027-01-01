import { useEffect, useMemo, useState } from "react";
import {
  ArrowDown,
  ArrowLeft,
  ArrowUp,
  ArrowUpDown,
  ChevronDown,
  ChevronRight,
  ExternalLink,
  HelpCircle,
  RefreshCw,
  Terminal,
  X,
} from "lucide-react";
import { jobStateLabel } from "../domain";
import { clockTime, clockTimeMs, compactDuration, middleTruncate } from "../format";
import { replaceQueryParams } from "../navigation";
import type {
  NodeThroughputStats,
  QueueMetricsResponse,
  QueueWindowSummary,
  SlowJobEntry,
} from "../schema";
import { useSseResource } from "../useSseEvents";
import type { JobDrawerView } from "./JobDetailDrawer";
import "./missionAnalytics.css";

const METRICS_EVENTS = ["jobs_changed"] as const;
const EMPTY_NODES: NodeThroughputStats[] = [];
const WINDOW_OPTIONS = [
  { value: "1", label: "1小时", hours: 1 },
  { value: "24", label: "24小时", hours: 24 },
  { value: "168", label: "7天", hours: 168 },
] as const;

type WindowKey = (typeof WINDOW_OPTIONS)[number]["value"];
type ScaleMode = "shared" | "normalized";
type NodeSortKey = "total" | "passRate" | "avg" | "p90";
type StageKey = "wait" | "prep" | "build" | "audit";

interface QueueDerived {
  key: "formal" | "ordinary";
  title: string;
  stats: QueueWindowSummary | undefined;
  passRate: number | null;
  waitSec: number;
  prepSec: number;
  buildSec: number;
  auditSec: number;
  e2eMeanSec: number | null;
  stageSumSec: number;
  waitSharePct: number | null;
}

function formatPct(value: number | null | undefined, digits = 1): string {
  if (value == null || !Number.isFinite(value)) return "—";
  return `${value.toFixed(digits)}%`;
}

function formatRatePerHour(total: number, hours: number): string {
  if (hours <= 0 || total <= 0) return "0/时";
  const rate = total / hours;
  return rate >= 100 ? `${Math.round(rate).toLocaleString()}/时` : `${rate.toFixed(1)}/时`;
}

function computeQueueDerived(
  key: "formal" | "ordinary",
  title: string,
  stats: QueueWindowSummary | undefined,
): QueueDerived {
  const waitSec = Math.max(0, stats?.wait.mean ?? 0);
  const prepSec = Math.max(0, stats?.prepareMean ?? 0);
  const buildSec = Math.max(0, stats?.buildMean ?? 0);
  const auditSec = Math.max(0, stats?.auditMean ?? 0);
  const stageSumSec = waitSec + prepSec + buildSec + auditSec;
  const e2eMeanSec =
    stats && (stats.wait.mean != null || stats.run.mean != null)
      ? Math.max(0, (stats.wait.mean ?? 0) + (stats.run.mean ?? 0))
      : null;
  const denom = e2eMeanSec && e2eMeanSec > 0 ? e2eMeanSec : stageSumSec;
  const passRate = stats && stats.total > 0 ? (stats.success / stats.total) * 100 : null;
  const waitSharePct = denom > 0 && waitSec > 0 ? Math.min(100, (waitSec / denom) * 100) : null;
  return { key, title, stats, passRate, waitSec, prepSec, buildSec, auditSec, e2eMeanSec, stageSumSec, waitSharePct };
}

function dominantSlowStage(sj: SlowJobEntry): { key: StageKey; label: string; pct: number } | null {
  const parts: Array<{ key: StageKey; label: string; sec: number }> = [
    { key: "wait", label: "等待", sec: Math.max(0, sj.waitSec ?? 0) },
    { key: "prep", label: "准备", sec: Math.max(0, sj.prepareSec ?? 0) },
    { key: "build", label: "构建", sec: Math.max(0, sj.buildSec ?? 0) },
    { key: "audit", label: "审计", sec: Math.max(0, sj.auditSec ?? 0) },
  ];
  const sum = parts.reduce((acc, p) => acc + p.sec, 0);
  const denom = Math.max(sum, sj.totalSec ?? sj.runSec ?? 0);
  if (denom <= 0) return null;
  parts.sort((a, b) => b.sec - a.sec);
  if (parts[0].sec <= 0) return null;
  return {
    key: parts[0].key,
    label: parts[0].label,
    pct: Math.min(100, Math.round((parts[0].sec / denom) * 100)),
  };
}

function nodePassRate(ns: NodeThroughputStats): number | null {
  return ns.total > 0 ? (ns.passed / ns.total) * 100 : null;
}

function FourStageBar({
  waitSec,
  prepSec,
  buildSec,
  auditSec,
  totalSec,
  scaleMaxSec,
  className = "ma-stage-track",
}: {
  waitSec: number;
  prepSec: number;
  buildSec: number;
  auditSec: number;
  totalSec: number;
  scaleMaxSec: number;
  className?: string;
}) {
  const sum = waitSec + prepSec + buildSec + auditSec;
  const denom = Math.max(1e-6, sum, totalSec);
  const gapSec = totalSec > sum + 0.5 ? totalSec - sum : 0;
  const fillWidth = scaleMaxSec > 0 ? Math.max(sum > 0 || totalSec > 0 ? 4 : 0, Math.min(100, (denom / scaleMaxSec) * 100)) : 0;
  const segPct = (v: number) => `${((Math.max(0, v) / denom) * 100).toFixed(2)}%`;

  return (
    <div className={className} aria-hidden="true">
      {fillWidth > 0 && (
        <div className="ma-stage-fill" style={{ width: `${fillWidth.toFixed(2)}%` }}>
          {waitSec > 0 && <span className="ma-seg-wait" style={{ width: segPct(waitSec) }} title={`等待 ${compactDuration(waitSec)}`} />}
          {prepSec > 0 && <span className="ma-seg-prep" style={{ width: segPct(prepSec) }} title={`准备 ${compactDuration(prepSec)}`} />}
          {buildSec > 0 && <span className="ma-seg-build" style={{ width: segPct(buildSec) }} title={`构建 ${compactDuration(buildSec)}`} />}
          {auditSec > 0 && <span className="ma-seg-audit" style={{ width: segPct(auditSec) }} title={`审计 ${compactDuration(auditSec)}`} />}
          {gapSec > 0 && <span className="ma-seg-gap" style={{ width: segPct(gapSec) }} title={`间隙 ${compactDuration(gapSec)}`} />}
        </div>
      )}
    </div>
  );
}

function SortIcon({ active, dir }: { active: boolean; dir: "asc" | "desc" }) {
  if (!active) return <ArrowUpDown size={11} style={{ opacity: 0.45 }} />;
  return dir === "desc" ? <ArrowDown size={11} /> : <ArrowUp size={11} />;
}

export function MissionAnalyticsTab({
  authVersion,
  onBack,
  onOpenJobDrawer,
  onOpenCardDossier,
}: {
  authVersion: number;
  onBack?: () => void;
  onOpenJobDrawer: (jobId: string, view?: JobDrawerView) => void;
  onOpenCardDossier: (
    cardCode: string,
    projectId?: string,
    opts?: { tab?: "overview" | "sessions" | "notes"; highlightJobId?: string; highlightSessionId?: string | null },
  ) => void;
}) {
  const [analyticsHours, setAnalyticsHours] = useState<WindowKey>(() => {
    const w = new URLSearchParams(location.search).get("mwin");
    return w === "1" || w === "168" ? w : "24";
  });
  const [scaleMode, setScaleMode] = useState<ScaleMode>("shared");
  const [nodeSort, setNodeSort] = useState<{ key: NodeSortKey; dir: "asc" | "desc" }>({
    key: "total",
    dir: "desc",
  });
  const [selectedNodeName, setSelectedNodeName] = useState<string | null>(null);
  const [slowLane, setSlowLane] = useState<"formal" | "ordinary">("formal");
  const [expandedSlowJobId, setExpandedSlowJobId] = useState<string | null>(null);

  useEffect(() => {
    replaceQueryParams({ mwin: analyticsHours === "24" ? null : analyticsHours });
  }, [analyticsHours]);

  const { data: metrics, error: metricsError, busy: metricsBusy, refresh: refreshMetrics } = useSseResource<QueueMetricsResponse>({
    url: "/api/queue-metrics",
    events: METRICS_EVENTS,
    authVersion,
    sseDebounceMs: 2000,
    errorMessage: "无法读取耗时与吞吐分析。",
  });

  const win = metrics?.windows[analyticsHours];
  const windowHoursNum = Number(analyticsHours);
  const windowShortLabel = analyticsHours === "1" ? "1h" : analyticsHours === "168" ? "7d" : "24h";
  const isLoading = !metrics && !metricsError;

  useEffect(() => {
    if (!win) return;
    if (slowLane === "formal" && win.formalSlowJobs.length === 0 && win.ordinarySlowJobs.length > 0) {
      setSlowLane("ordinary");
    } else if (slowLane === "ordinary" && win.ordinarySlowJobs.length === 0 && win.formalSlowJobs.length > 0) {
      setSlowLane("formal");
    }
    if (selectedNodeName && !win.nodeStats.some(ns => ns.nodeName === selectedNodeName)) {
      setSelectedNodeName(null);
    }
  }, [win, slowLane, selectedNodeName]);

  const formalQ = useMemo(() => computeQueueDerived("formal", "正式验收", win?.formal), [win?.formal]);
  const ordinaryQ = useMemo(() => computeQueueDerived("ordinary", "诊断预检", win?.ordinary), [win?.ordinary]);
  const queues = [formalQ, ordinaryQ];

  const queueBarScaleMax = useMemo(
    () => Math.max(1, ...queues.map(q => Math.max(q.e2eMeanSec ?? 0, q.stageSumSec))),
    [formalQ, ordinaryQ],
  );

  const nodeStats = win?.nodeStats ?? EMPTY_NODES;
  const totalNodeJobs = useMemo(() => nodeStats.reduce((sum, n) => sum + n.total, 0), [nodeStats]);
  const maxNodeJobs = useMemo(() => Math.max(1, ...nodeStats.map(n => n.total)), [nodeStats]);

  const validP90Nodes = useMemo(
    () => nodeStats.filter(n => n.p90DurationSec != null && Number.isFinite(n.p90DurationSec) && n.p90DurationSec > 0),
    [nodeStats],
  );
  const slowestP90Node = useMemo(() => {
    if (!validP90Nodes.length) return null;
    return [...validP90Nodes].sort((a, b) => b.p90DurationSec! - a.p90DurationSec!)[0]!;
  }, [validP90Nodes]);
  const fastestP90Node = useMemo(() => {
    if (!validP90Nodes.length) return null;
    return [...validP90Nodes].sort((a, b) => a.p90DurationSec! - b.p90DurationSec!)[0]!;
  }, [validP90Nodes]);
  const medianNodeP90 = useMemo(() => {
    if (!validP90Nodes.length) return null;
    const sorted = validP90Nodes.map(n => n.p90DurationSec!).sort((a, b) => a - b);
    const mid = Math.floor(sorted.length / 2);
    return sorted.length % 2 === 1 ? sorted[mid]! : (sorted[mid - 1]! + sorted[mid]!) / 2;
  }, [validP90Nodes]);

  const sortedNodes = useMemo(() => {
    const val = (n: NodeThroughputStats): number | null => {
      switch (nodeSort.key) {
        case "total": return n.total;
        case "passRate": return nodePassRate(n);
        case "avg": return n.avgDurationSec ?? null;
        case "p90": return n.p90DurationSec ?? null;
      }
    };
    return [...nodeStats].sort((a, b) => {
      const av = val(a);
      const bv = val(b);
      if (av == null && bv == null) return b.total - a.total;
      if (av == null) return 1;
      if (bv == null) return -1;
      return nodeSort.dir === "desc" ? bv - av : av - bv;
    });
  }, [nodeStats, nodeSort]);

  const toggleNodeSort = (key: NodeSortKey) => {
    setNodeSort(prev =>
      prev.key === key
        ? { key, dir: prev.dir === "desc" ? "asc" : "desc" }
        : { key, dir: "desc" },
    );
  };

  const cycleLatencySort = () => {
    setNodeSort(prev => {
      if (prev.key === "p90" && prev.dir === "desc") return { key: "p90", dir: "asc" };
      if (prev.key === "p90" && prev.dir === "asc") return { key: "avg", dir: "desc" };
      if (prev.key === "avg" && prev.dir === "desc") return { key: "avg", dir: "asc" };
      return { key: "p90", dir: "desc" };
    });
  };

  const totalThroughput = (win?.formal.total ?? 0) + (win?.ordinary.total ?? 0);
  const totalPassed = (win?.formal.success ?? 0) + (win?.ordinary.success ?? 0);
  const overallPassRate = totalThroughput > 0 ? (totalPassed / totalThroughput) * 100 : null;
  const formalRatio =
    ordinaryQ.e2eMeanSec != null && formalQ.e2eMeanSec != null && ordinaryQ.e2eMeanSec > 0
      ? (formalQ.e2eMeanSec / ordinaryQ.e2eMeanSec).toFixed(1)
      : null;

  const slowJobsBase = useMemo(() => {
    if (!win) return [];
    const raw = slowLane === "formal" ? win.formalSlowJobs : win.ordinarySlowJobs;
    return [...raw].sort((a, b) => (b.totalSec ?? b.runSec ?? 0) - (a.totalSec ?? a.runSec ?? 0));
  }, [win, slowLane]);

  const slowJobsFiltered = useMemo(() => {
    if (!selectedNodeName) return slowJobsBase;
    return slowJobsBase.filter(sj => (sj.workerNodeName || "未记录节点") === selectedNodeName);
  }, [slowJobsBase, selectedNodeName]);

  const maxSlowSec = useMemo(
    () =>
      Math.max(
        1,
        ...slowJobsBase.map(sj => {
          const sum = (sj.waitSec ?? 0) + (sj.prepareSec ?? 0) + (sj.buildSec ?? 0) + (sj.auditSec ?? 0);
          return Math.max(sum, sj.totalSec ?? sj.runSec ?? 0);
        }),
      ),
    [slowJobsBase],
  );

  const hasAnySlowJobs = Boolean(win && (win.formalSlowJobs.length > 0 || win.ordinarySlowJobs.length > 0));
  const liveDotClass = `vlm-dot ${isLoading ? "vlm-tone-ochre" : metricsError ? "vlm-tone-cinnabar" : "vlm-tone-jade"}`;
  const stageToneClass = (k: StageKey) =>
    k === "prep" ? "vlm-tone-ochre" : k === "build" ? "vlm-tone-celadon" : k === "audit" ? "vlm-tone-jade" : "vlm-tone-muted";

  return (
    <div className="vlm-page vlm-num ma-workspace">
      {/* Layer 0: Single Calm Editorial Masthead */}
      <header className="vlm-row-wrap vlm-row-between ma-masthead">
        <div className="vlm-row vlm-gap-md ma-masthead-left">
          {onBack && (
            <button type="button" className="vlm-btn" onClick={onBack}>
              <ArrowLeft size={13} /> 返回
            </button>
          )}
          <h2 className="ma-title">耗时与吞吐分析</h2>
          <span className="vlm-row vlm-gap-sm vlm-mono ma-live-meta ma-live-meta-desktop">
            <span className={liveDotClass} aria-hidden="true" />
            {metrics ? <span>更新于 {clockTimeMs(metrics.at * 1000)}</span> : metricsError ? <span>加载失败</span> : <span>加载中…</span>}
          </span>
        </div>

        <div className="vlm-row vlm-gap-md vlm-shrink-0 ma-masthead-right">
          <div className="vlm-utabs" role="tablist" aria-label="耗时分析时间窗口">
            {WINDOW_OPTIONS.map(opt => (
              <button
                key={opt.value}
                type="button"
                role="tab"
                aria-selected={analyticsHours === opt.value}
                className={`vlm-utab${analyticsHours === opt.value ? " is-active" : ""}`}
                onClick={() => setAnalyticsHours(opt.value)}
              >
                {opt.label}
              </button>
            ))}
          </div>

          <div className="vlm-row vlm-gap-sm ma-actions-group">
            <span className="vlm-row vlm-gap-sm vlm-mono ma-live-meta ma-live-meta-mobile">
              <span className={liveDotClass} aria-hidden="true" />
              {metrics ? clockTimeMs(metrics.at * 1000) : metricsError ? "失败" : "…"}
            </span>
            <div className="ma-info-anchor">
              <button type="button" className="vlm-btn vlm-btn-icon ma-icon-btn" aria-label="统计口径说明">
                <HelpCircle size={14} />
              </button>
              <div className="vlm-popover vlm-stack vlm-gap-sm ma-pop is-right" role="tooltip">
                <div className="vlm-row-between ma-pop-head">
                  <strong>统计口径说明</strong>
                  <span className="vlm-mono">{windowShortLabel}</span>
                </div>
                <p className="ma-pop-note" style={{ borderTop: "none", paddingTop: 0 }}>
                  各分阶段仅统计抵达该阶段的样本均值，故阶段之和可能略高于包含早退/快速失败作业的端到端均值。
                </p>
                <p className="ma-pop-note">长尾慢作业会拉高均值，极端样本下均值可能高于 P90。</p>
              </div>
            </div>
            <button
              type="button"
              className="vlm-btn vlm-btn-icon ma-icon-btn"
              aria-label="刷新指标"
              title="刷新指标"
              disabled={metricsBusy}
              onClick={() => void refreshMetrics(true)}
            >
              <RefreshCw size={14} className={metricsBusy ? "ma-spin" : undefined} />
            </button>
          </div>
        </div>
      </header>

      {metricsError && (
        <div className="vlm-row-wrap vlm-row-between vlm-tone-cinnabar ma-error-bar">
          <span>{metricsError}</span>
          <button type="button" className="vl-btn sm" onClick={() => void refreshMetrics(true)}>
            <RefreshCw size={12} /> 重试
          </button>
        </div>
      )}

      {/* Layer 1: Calm 3-Line KPI Strip */}
      <section className="vlm-kpi-strip ma-pulse-4" aria-label="核心摘要指标">
        <div className="vlm-stack vlm-gap-xs ma-pulse-cell" tabIndex={0}>
          <span className="vlm-kpi-label">{windowShortLabel} 总吞吐</span>
          <span className="vlm-kpi-val vlm-mono ma-pulse-v">
            {isLoading ? <span className="vlm-skel ma-skel is-lg" style={{ width: 80 }} /> : totalThroughput.toLocaleString()}
          </span>
          <span className="vlm-trunc vlm-mono ma-pulse-sub">
            {isLoading ? "…" : `${formatRatePerHour(totalThroughput, windowHoursNum)} · 正式 ${(win?.formal.total ?? 0).toLocaleString()}`}
          </span>
          <div className="vlm-popover vlm-stack vlm-gap-sm ma-pop">
            <div className="vlm-row-between ma-pop-head">
              <strong>吞吐构成</strong>
              <span className="vlm-mono">总通过 {formatPct(overallPassRate)}</span>
            </div>
            <div className="vlm-stack vlm-gap-xs vlm-mono">
              <div className="vlm-row-between ma-pop-row"><span>正式验收</span><strong>{win ? win.formal.total.toLocaleString() : "—"}</strong></div>
              <div className="vlm-row-between ma-pop-row"><span>诊断预检</span><strong>{win ? win.ordinary.total.toLocaleString() : "—"}</strong></div>
            </div>
          </div>
        </div>

        <div className="vlm-stack vlm-gap-xs ma-pulse-cell" tabIndex={0}>
          <span className="vlm-kpi-label">正式验收通过率</span>
          <span
            className={`vlm-kpi-val vlm-mono ma-pulse-v${
              formalQ.passRate == null ? "" : formalQ.passRate >= 80 ? " is-jade" : formalQ.passRate >= 60 ? " is-ochre" : " is-cinnabar"
            }`}
          >
            {isLoading ? <span className="vlm-skel ma-skel is-lg" style={{ width: 72 }} /> : formatPct(formalQ.passRate)}
          </span>
          <span className="vlm-trunc vlm-mono ma-pulse-sub">
            {isLoading || !win ? "…" : `${win.formal.success.toLocaleString()} / ${win.formal.total.toLocaleString()} 通过`}
          </span>
          <div className="vlm-popover vlm-stack vlm-gap-sm ma-pop">
            <div className="vlm-row-between ma-pop-head">
              <strong>通道通过率</strong>
              <span className="vlm-mono">{windowShortLabel}</span>
            </div>
            <div className="vlm-stack vlm-gap-xs vlm-mono">
              <div className="vlm-row-between ma-pop-row"><span>正式验收</span><strong>{formatPct(formalQ.passRate)}</strong></div>
              <div className="vlm-row-between ma-pop-row"><span>诊断预检</span><strong>{formatPct(ordinaryQ.passRate)}</strong></div>
            </div>
          </div>
        </div>

        <div className="vlm-stack vlm-gap-xs ma-pulse-cell" tabIndex={0}>
          <span className="vlm-kpi-label">正式端到端均值</span>
          <span className="vlm-kpi-val vlm-mono ma-pulse-v">
            {isLoading ? <span className="vlm-skel ma-skel is-lg" style={{ width: 88 }} /> : compactDuration(formalQ.e2eMeanSec)}
          </span>
          <span className="vlm-trunc vlm-mono ma-pulse-sub">
            {isLoading ? "…" : (
              <>
                <span className={formalQ.waitSharePct != null && formalQ.waitSharePct >= 50 ? "is-ochre" : undefined}>
                  {formalQ.waitSharePct != null ? `等待占 ${Math.round(formalQ.waitSharePct)}%` : "暂无等待"}
                </span>
                {formalRatio ? ` · 预检 ${formalRatio}×` : ""}
              </>
            )}
          </span>
          <div className="vlm-popover vlm-stack vlm-gap-sm ma-pop">
            <div className="vlm-row-between ma-pop-head">
              <strong>正式均值 / P90</strong>
              <span className="vlm-mono">{win ? `n=${win.formal.total.toLocaleString()}` : "—"}</span>
            </div>
            <div className="vlm-stack vlm-gap-xs vlm-mono">
              <div className="vlm-row-between ma-pop-row"><span>排队等待</span><strong>{compactDuration(win?.formal.wait.mean)} / {compactDuration(win?.formal.wait.p90)}</strong></div>
              <div className="vlm-row-between ma-pop-row"><span>节点执行</span><strong>{compactDuration(win?.formal.run.mean)} / {compactDuration(win?.formal.run.p90)}</strong></div>
            </div>
          </div>
        </div>

        <div className="vlm-stack vlm-gap-xs ma-pulse-cell" tabIndex={0}>
          <span className="vlm-kpi-label">最慢节点 P90</span>
          <span className="vlm-kpi-val vlm-mono ma-pulse-v">
            {isLoading ? <span className="vlm-skel ma-skel is-lg" style={{ width: 88 }} /> : compactDuration(slowestP90Node?.p90DurationSec)}
          </span>
          <span className="vlm-trunc vlm-mono ma-pulse-sub">
            {isLoading || !slowestP90Node
              ? "…"
              : `${slowestP90Node.nodeName}${fastestP90Node && fastestP90Node !== slowestP90Node ? ` · 最快 ${compactDuration(fastestP90Node.p90DurationSec)}` : ""}`}
          </span>
          <div className="vlm-popover vlm-stack vlm-gap-sm ma-pop is-right">
            <div className="vlm-row-between ma-pop-head">
              <strong>节点极值</strong>
              <span className="vlm-mono">{validP90Nodes.length} 个计时节点</span>
            </div>
            <div className="vlm-stack vlm-gap-xs vlm-mono">
              <div className="vlm-row-between ma-pop-row"><span>最慢 ({slowestP90Node?.nodeName ?? "—"})</span><strong>{compactDuration(slowestP90Node?.p90DurationSec)}</strong></div>
              <div className="vlm-row-between ma-pop-row"><span>最快 ({fastestP90Node?.nodeName ?? "—"})</span><strong>{compactDuration(fastestP90Node?.p90DurationSec)}</strong></div>
            </div>
          </div>
        </div>
      </section>

      {/* Layer 2: Calm Asymmetric Mid Stage */}
      <section className="ma-mid-stage">
        {/* Left: Clean Dual Queue Anatomy */}
        <div className="vlm-stack vlm-gap-lg">
          <div className="vlm-row-wrap vlm-row-between ma-sec-head">
            <h3 className="ma-sec-title">队列耗时构成</h3>
            <div className="vlm-seg" role="group" aria-label="双队列耗时对比标尺">
              <button
                type="button"
                className={`vlm-seg-btn${scaleMode === "shared" ? " is-active" : ""}`}
                onClick={() => setScaleMode("shared")}
              >
                同尺对比
              </button>
              <button
                type="button"
                className={`vlm-seg-btn${scaleMode === "normalized" ? " is-active" : ""}`}
                onClick={() => setScaleMode("normalized")}
              >
                满宽占比
              </button>
            </div>
          </div>

          <div className="vlm-stack" style={{ gap: 0 }}>
            {queues.map(q => {
              const barTotal = Math.max(q.e2eMeanSec ?? 0, q.stageSumSec);
              const trackScale = scaleMode === "shared" ? queueBarScaleMax : Math.max(1e-6, barTotal);
              return (
                <div key={q.key} className="vlm-stack vlm-gap-md ma-queue-band">
                  <div className="vlm-row-between ma-queue-top">
                    <div className="vlm-row ma-queue-name-row">
                      <span className="ma-queue-name">{q.title}</span>
                      {!isLoading && q.stats && (
                        <span
                          className={`vlm-mono ma-queue-rate ${
                            q.passRate == null ? "is-muted" : q.key === "formal" && q.passRate < 80 ? "is-ochre" : q.key === "ordinary" ? "is-muted" : "is-jade"
                          }`}
                        >
                          {formatPct(q.passRate)}
                        </span>
                      )}
                    </div>
                    <span className="vlm-mono ma-queue-e2e">{isLoading ? "…" : compactDuration(q.e2eMeanSec)}</span>
                  </div>

                  {isLoading ? (
                    <span className="vlm-skel ma-skel" style={{ width: "100%", height: 8 }} />
                  ) : (
                    <FourStageBar
                      waitSec={q.waitSec}
                      prepSec={q.prepSec}
                      buildSec={q.buildSec}
                      auditSec={q.auditSec}
                      totalSec={barTotal}
                      scaleMaxSec={trackScale}
                    />
                  )}

                  {!isLoading && (
                    <div className="vlm-stack vlm-gap-xs vlm-mono ma-queue-readout">
                      <div className="vlm-row-wrap ma-queue-primary">
                        <span>等待 {compactDuration(q.stats?.wait.mean)} <em>(P90 {compactDuration(q.stats?.wait.p90)})</em></span>
                        <span>执行 {compactDuration(q.stats?.run.mean)} <em>(P90 {compactDuration(q.stats?.run.p90)})</em></span>
                      </div>
                      <span className="ma-queue-secondary">
                        准备 {compactDuration(q.prepSec > 0 ? q.prepSec : q.stats ? 0 : null)}
                        {" · "}构建 {compactDuration(q.buildSec > 0 ? q.buildSec : q.stats ? 0 : null)}
                        {" · "}审计 {compactDuration(q.auditSec > 0 ? q.auditSec : q.stats ? 0 : null)}
                      </span>
                    </div>
                  )}
                </div>
              );
            })}
          </div>

          <div className="vlm-row-wrap vlm-row-between ma-legend-row">
            <div className="vlm-row-wrap ma-legend-group">
              <span className="vlm-row vlm-gap-xs vlm-shrink-0"><i className="ma-swatch ma-seg-wait" />等待</span>
              <span className="vlm-row vlm-gap-xs vlm-shrink-0"><i className="ma-swatch ma-seg-prep" />准备</span>
              <span className="vlm-row vlm-gap-xs vlm-shrink-0"><i className="ma-swatch ma-seg-build" />构建</span>
              <span className="vlm-row vlm-gap-xs vlm-shrink-0"><i className="ma-swatch ma-seg-audit" />审计</span>
            </div>
            <span className="vlm-mono">{scaleMode === "shared" ? `满轴 ${compactDuration(queueBarScaleMax)}` : "各队列 100%"}</span>
          </div>
        </div>

        {/* Right: Single-Rhythm Node Throughput Matrix */}
        <div className="vlm-stack vlm-gap-lg ma-nodes">
          <div className="vlm-row-wrap vlm-row-between ma-sec-head">
            <div className="vlm-row-wrap ma-sec-title-wrap">
              <h3 className="ma-sec-title">执行节点</h3>
              <span className="ma-sec-hint">点行筛选慢榜</span>
            </div>
            {selectedNodeName && (
              <button
                type="button"
                className="vlm-btn vlm-btn-sm is-active ma-filter-chip"
                onClick={() => setSelectedNodeName(null)}
              >
                <span>{selectedNodeName}</span>
                <X size={11} />
              </button>
            )}
          </div>

          <div>
            <div className="ma-node-head">
              <span>节点</span>
              <button
                type="button"
                className={`vlm-th-sort${nodeSort.key === "total" ? " is-active" : ""}`}
                onClick={() => toggleNodeSort("total")}
              >
                <span>负载</span>
                <SortIcon active={nodeSort.key === "total"} dir={nodeSort.dir} />
              </button>
              <button
                type="button"
                className={`vlm-th-sort ma-sort-right ma-node-rate-head${nodeSort.key === "passRate" ? " is-active" : ""}`}
                onClick={() => toggleNodeSort("passRate")}
              >
                <span>通过</span>
                <SortIcon active={nodeSort.key === "passRate"} dir={nodeSort.dir} />
              </button>
              <button
                type="button"
                className={`vlm-th-sort ma-sort-right${nodeSort.key === "p90" || nodeSort.key === "avg" ? " is-active" : ""}`}
                title="点击依次切换：P90 降序 → P90 升序 → 均值降序 → 均值升序"
                onClick={cycleLatencySort}
              >
                <span>{nodeSort.key === "avg" ? "均值* / P90" : nodeSort.key === "p90" ? "均值 / P90*" : "均值 / P90"}</span>
                <SortIcon active={nodeSort.key === "p90" || nodeSort.key === "avg"} dir={nodeSort.dir} />
              </button>
            </div>

            <div className="vlm-stack" style={{ gap: 0 }}>
              {isLoading ? (
                [0, 1, 2, 3].map(i => (
                  <div key={i} className="ma-node-row" style={{ cursor: "default" }}>
                    <span className="vlm-skel ma-skel" style={{ width: 92 }} />
                    <span className="vlm-skel ma-skel" style={{ width: "86%" }} />
                    <span className="vlm-skel ma-skel ma-node-rate-col" style={{ width: 38, marginLeft: "auto" }} />
                    <span className="vlm-skel ma-skel" style={{ width: 78, marginLeft: "auto" }} />
                  </div>
                ))
              ) : sortedNodes.length === 0 ? (
                <div className="vlm-empty ma-empty-box">该时间窗暂无节点记录。</div>
              ) : (
                sortedNodes.map(ns => {
                  const sharePct = totalNodeJobs > 0 ? (ns.total / totalNodeJobs) * 100 : 0;
                  const loadPct = ns.total > 0 ? Math.max(4, (ns.total / maxNodeJobs) * 100) : 0;
                  const passInBar = ns.total > 0 ? (ns.passed / ns.total) * 100 : 0;
                  const pr = nodePassRate(ns);
                  const isSlowOutlier =
                    medianNodeP90 != null &&
                    ns.p90DurationSec != null &&
                    ns.p90DurationSec >= medianNodeP90 * 1.8 &&
                    ns.total >= 5;
                  const isPicked = selectedNodeName === ns.nodeName;
                  return (
                    <button
                      key={ns.nodeId || ns.nodeName}
                      type="button"
                      className={`ma-node-row${isPicked ? " is-picked" : ""}${ns.nodeId == null ? " is-unknown" : ""}`}
                      aria-pressed={isPicked}
                      title={`${ns.nodeName} · 通过 ${ns.passed.toLocaleString()} / 失败 ${ns.failed.toLocaleString()}（点击筛选慢榜）`}
                      onClick={() => setSelectedNodeName(isPicked ? null : ns.nodeName)}
                    >
                      <div className="vlm-stack" style={{ gap: 2 }}>
                        <code className="vlm-trunc ma-node-name">{ns.nodeName}</code>
                        <span className="vlm-mono ma-node-share">
                          {ns.total.toLocaleString()} · {formatPct(sharePct, 0)}
                        </span>
                      </div>

                      <div className="ma-load-track" aria-hidden="true">
                        <div className="ma-load-fill" style={{ width: `${loadPct.toFixed(2)}%` }}>
                          <span className="ma-load-pass" style={{ width: `${passInBar.toFixed(2)}%` }} />
                          <span className="ma-load-fail" style={{ width: `${(100 - passInBar).toFixed(2)}%` }} />
                        </div>
                      </div>

                      <span className={`vlm-mono ma-node-rate-col${pr == null ? " is-muted" : ""}`}>
                        {formatPct(pr, 1)}
                      </span>

                      <span className={`vlm-mono ma-node-lat-col${isSlowOutlier ? " is-slow" : ""}`}>
                        {compactDuration(ns.avgDurationSec)}<em>/</em>{compactDuration(ns.p90DurationSec)}
                      </span>
                    </button>
                  );
                })
              )}
            </div>
          </div>

          <div className="vlm-row-wrap vlm-row-between ma-node-foot">
            <span>绿=通过 · 红=失败</span>
          </div>
        </div>
      </section>

      {/* Layer 3: Full-Width Slow Jobs Bottleneck Waterfall */}
      {(hasAnySlowJobs || isLoading) && (
        <section className="vlm-stack vlm-gap-md ma-waterfall" aria-label="最慢作业瓶颈瀑布">
          <div className="vlm-row-wrap vlm-row-between ma-sec-head">
            <div className="vlm-row-wrap ma-sec-title-wrap">
              <h3 className="ma-sec-title">最慢作业 · Top 12</h3>
              <span className="ma-sec-hint vlm-mono">上限 {compactDuration(maxSlowSec)}</span>
            </div>

            <div className="vlm-row-wrap vlm-gap-lg">
              {selectedNodeName && (
                <button
                  type="button"
                  className="vlm-btn vlm-btn-sm is-active ma-filter-chip"
                  onClick={() => setSelectedNodeName(null)}
                >
                  <span>节点：{selectedNodeName}</span>
                  <X size={11} />
                </button>
              )}
              {win && (
                <div className="vlm-utabs" role="tablist" aria-label="慢作业队列通道">
                  <button
                    type="button"
                    role="tab"
                    aria-selected={slowLane === "formal"}
                    className={`vlm-utab${slowLane === "formal" ? " is-active" : ""}`}
                    onClick={() => setSlowLane("formal")}
                  >
                    正式验收 <span className="ma-utab-count vlm-mono">{win.formalSlowJobs.length}</span>
                  </button>
                  <button
                    type="button"
                    role="tab"
                    aria-selected={slowLane === "ordinary"}
                    className={`vlm-utab${slowLane === "ordinary" ? " is-active" : ""}`}
                    onClick={() => setSlowLane("ordinary")}
                  >
                    诊断预检 <span className="ma-utab-count vlm-mono">{win.ordinarySlowJobs.length}</span>
                  </button>
                </div>
              )}
            </div>
          </div>

          <div className="vlm-stack ma-wf-list">
            {isLoading ? (
              [0, 1, 2].map(i => (
                <div key={i} className="ma-wf-row" style={{ cursor: "default" }}>
                  <span />
                  <span className="vlm-skel ma-skel" style={{ width: 150 }} />
                  <span className="vlm-skel ma-skel" style={{ width: 72 }} />
                  <span className="vlm-skel ma-skel" style={{ width: "92%" }} />
                  <span className="vlm-skel ma-skel" style={{ width: 64, justifySelf: "end" }} />
                  <span className="vlm-skel ma-skel" style={{ width: 58, justifySelf: "end" }} />
                </div>
              ))
            ) : slowJobsFiltered.length === 0 ? (
              <div className="vlm-empty ma-empty-box">
                <span>
                  {selectedNodeName
                    ? `节点 ${selectedNodeName} 在当前通道 Top 12 中无记录。`
                    : "该通道暂无已完成慢作业记录。"}
                </span>
                {selectedNodeName && (
                  <button type="button" className="vl-btn sm" onClick={() => setSelectedNodeName(null)}>
                    清除筛选
                  </button>
                )}
              </div>
            ) : (
              slowJobsFiltered.map(sj => {
                const st = sj.state.toLowerCase();
                const isExpanded = expandedSlowJobId === sj.id;
                const bottleneck = dominantSlowStage(sj);
                const totalSec = sj.totalSec ?? sj.runSec ?? 0;
                const detailScale = Math.max(
                  1,
                  totalSec,
                  (sj.waitSec ?? 0) + (sj.prepareSec ?? 0) + (sj.buildSec ?? 0) + (sj.auditSec ?? 0),
                );
                return (
                  <div key={sj.id} className="ma-wf-item">
                    <button
                      type="button"
                      className={`ma-wf-row${isExpanded ? " is-expanded" : ""}`}
                      aria-expanded={isExpanded}
                      onClick={() => setExpandedSlowJobId(isExpanded ? null : sj.id)}
                    >
                      <span className="ma-wf-chevron" aria-hidden="true">
                        {isExpanded ? <ChevronDown size={14} /> : <ChevronRight size={14} />}
                      </span>

                      <span className="vlm-row vlm-gap-sm" title={`${sj.projectId}:${sj.cardCode}`}>
                        <span className="vlm-stamp vlm-mono ma-wf-proj">{sj.projectId}</span>
                        <code className="vlm-trunc ma-wf-code">{middleTruncate(sj.cardCode, 28)}</code>
                        <span className="vlm-row vlm-gap-xs vlm-shrink-0 ma-wf-state">
                          <span className={`vl-dot dot-${st}`} />
                          {jobStateLabel(st, slowLane === "formal" ? "ACCEPTANCE" : "LEAN")}
                        </span>
                      </span>

                      <code className="vlm-trunc ma-wf-node" title={sj.workerNodeName || undefined}>
                        {sj.workerNodeName || "未记录节点"}
                      </code>

                      <div className="ma-wf-bar-wrap">
                        <FourStageBar
                          className="ma-wf-track"
                          waitSec={Math.max(0, sj.waitSec ?? 0)}
                          prepSec={Math.max(0, sj.prepareSec ?? 0)}
                          buildSec={Math.max(0, sj.buildSec ?? 0)}
                          auditSec={Math.max(0, sj.auditSec ?? 0)}
                          totalSec={totalSec}
                          scaleMaxSec={maxSlowSec}
                        />
                      </div>

                      {bottleneck ? (
                        <span className={`vlm-stamp vlm-mono ma-wf-bottleneck ${stageToneClass(bottleneck.key)}`}>
                          {bottleneck.label} {bottleneck.pct}%
                        </span>
                      ) : (
                        <span className="vlm-trunc ma-wf-node" style={{ textAlign: "right" }}>—</span>
                      )}

                      <span className="vlm-mono ma-wf-dur">{compactDuration(sj.totalSec ?? sj.runSec)}</span>
                    </button>

                    {isExpanded && (
                      <div className="vlm-stack vlm-gap-md ma-wf-detail">
                        <div className="vlm-row-wrap vlm-row-between">
                          <div className="vlm-row-wrap ma-wf-detail-title">
                            <strong>四段耗时瓶颈拆解</strong>
                            <code className="vlm-mono" style={{ color: "var(--ma-muted)" }}>{sj.id.slice(0, 12)}</code>
                            {bottleneck && (
                              <span className={`vlm-stamp vlm-mono ma-wf-bottleneck ${stageToneClass(bottleneck.key)}`}>
                                主瓶颈：{bottleneck.label} {bottleneck.pct}%
                              </span>
                            )}
                            {sj.retried && <span className="vlm-stamp ma-wf-proj">已断连重排</span>}
                          </div>
                          <span className="vlm-mono ma-wf-detail-time">
                            完成于 {clockTime(sj.finishedAt, true)}
                          </span>
                        </div>

                        <FourStageBar
                          waitSec={Math.max(0, sj.waitSec ?? 0)}
                          prepSec={Math.max(0, sj.prepareSec ?? 0)}
                          buildSec={Math.max(0, sj.buildSec ?? 0)}
                          auditSec={Math.max(0, sj.auditSec ?? 0)}
                          totalSec={totalSec}
                          scaleMaxSec={detailScale}
                        />

                        <div className="vlm-kpi-strip vlm-mono ma-wf-kpis">
                          {([
                            ["端到端总耗时", sj.totalSec ?? sj.runSec],
                            ["排队等待", sj.waitSec],
                            ["节点处理耗时", sj.runSec],
                            ["编译前准备", sj.prepareSec],
                            ["Lake 构建耗时", sj.buildSec],
                            ["显式公理审计", sj.auditSec],
                          ] as const).map(([label, val]) => (
                            <div key={label} className="ma-wf-kpi">
                              <span>{label}</span>
                              <strong>{compactDuration(val)}</strong>
                            </div>
                          ))}
                        </div>

                        <div className="vlm-row-wrap ma-wf-meta">
                          <span>持有者：<strong>{sj.ownerUsername || "—"}</strong></span>
                          <span>执行节点：<code className="vlm-mono">{sj.workerNodeName || "—"}</code></span>
                          <span>目标路径：<code className="vlm-mono">{sj.targetPath || "(整库构建与公理审计)"}</code></span>
                          <span>重试：{sj.retried ? "曾触发断连自动重排" : "无重试"}</span>
                          <span>作业 UUID：<code className="vlm-mono">{sj.id}</code></span>
                        </div>

                        <div className="vlm-row-wrap">
                          <button
                            type="button"
                            className="vl-btn primary sm"
                            onClick={() => onOpenJobDrawer(sj.id, "overview")}
                          >
                            <Terminal size={12} /> 查看作业步骤与日志 ↗
                          </button>
                          <button
                            type="button"
                            className="vl-btn sm"
                            onClick={() =>
                              onOpenCardDossier(sj.cardCode, sj.projectId, {
                                tab: "sessions",
                                highlightJobId: sj.id,
                                highlightSessionId: sj.sessionId ?? null,
                              })
                            }
                          >
                            <ExternalLink size={12} /> 打开卡片档案并定位此作业 ↗
                          </button>
                        </div>
                      </div>
                    )}
                  </div>
                );
              })
            )}
          </div>
        </section>
      )}
    </div>
  );
}
