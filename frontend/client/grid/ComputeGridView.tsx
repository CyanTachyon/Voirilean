import { useEffect, useMemo, useRef, useState, type CSSProperties, type FormEvent, type PointerEvent as ReactPointerEvent } from "react";
import {
  ArrowUpRight,
  ChevronDown,
  Cpu,
  DownloadCloud,
  Eye,
  EyeOff,
  Monitor,
  RefreshCw,
  Settings2,
  Trash2,
  User,
} from "lucide-react";
import { apiFetch } from "../api";
import { confirmDialog } from "../DialogHost";
import { JOB_PHASE_LABELS, jobKindShortLabel } from "../domain";
import { clockTime, compactSpan, formatBytes, formatSandboxMemMb } from "../format";
import { SkeletonLines, VlCheckbox, VlSelect } from "../FormControls";
import { useKeyedAction, usePopoverDismiss } from "../hooks";
import { Modal } from "../Modal";
import { replaceQueryParams } from "../navigation";
import type {
  MonitorNode,
  MonitorPoint,
  MonitorSnapshot,
  ProjectSummary,
  UserProfile,
  WorkerCapacityConfig,
} from "../schema";
import { useSseResource } from "../useSseEvents";
import "./computeGrid.css";

const GRID_EVENTS = ["jobs_changed", "workers_changed"] as const;

type MonitorRange = "1h" | "6h" | "24h" | "3d";
const RANGE_META: Record<MonitorRange, { label: string; seconds: number }> = {
  "1h": { label: "1 小时", seconds: 3600 },
  "6h": { label: "6 小时", seconds: 6 * 3600 },
  "24h": { label: "24 小时", seconds: 86400 },
  "3d": { label: "3 天", seconds: 3 * 86400 },
};

interface ComputeGridViewProps {
  projects: ProjectSummary[];
  user: UserProfile | null;
  authVersion: number;
  onOpenJobDetail: (jobId: string) => void;
  onOpenWorkerBundle: () => void;
}

const isNum = (v: unknown): v is number => typeof v === "number" && Number.isFinite(v);

function formatLeanEnvTag(raw: string): string {
  const idx = raw.lastIndexOf(":");
  if (idx > 0 && idx < raw.length - 1) return raw.slice(idx + 1);
  return raw;
}

function LeanEnvControl({
  nodeName,
  readyEnvs,
  preparingEnvs,
  failedEnvs,
  envVersions,
}: {
  nodeName: string;
  readyEnvs: string[];
  preparingEnvs: string[];
  failedEnvs: Record<string, string>;
  envVersions: Record<string, string>;
}) {
  const [open, setOpen] = useState(false);
  const rootRef = useRef<HTMLDivElement | null>(null);
  usePopoverDismiss(open, rootRef, () => setOpen(false));

  const failedEntries = Object.entries(failedEnvs);
  const total = readyEnvs.length + preparingEnvs.length + failedEntries.length;
  if (total === 0) return null;

  const tone = failedEntries.length > 0 ? "cinnabar" : preparingEnvs.length > 0 ? "ochre" : "jade";
  const summaryParts: string[] = [];
  if (readyEnvs.length > 0 && preparingEnvs.length === 0 && failedEntries.length === 0) {
    summaryParts.push(`${readyEnvs.length} 个环境`);
  } else {
    if (readyEnvs.length > 0) summaryParts.push(`${readyEnvs.length} 就绪`);
    if (preparingEnvs.length > 0) summaryParts.push(`${preparingEnvs.length} 预热`);
    if (failedEntries.length > 0) summaryParts.push(`${failedEntries.length} 失败`);
  }
  const summaryText = summaryParts.join(" · ");

  const items: Array<{ key: string; status: "ready" | "preparing" | "failed"; label: string; full: string; reason?: string }> = [
    ...failedEntries.map(([env, reason]) => {
      const full = envVersions[env] || env;
      return { key: `f-${env}`, status: "failed" as const, label: formatLeanEnvTag(full), full, reason };
    }),
    ...preparingEnvs.map(env => {
      const full = envVersions[env] || env;
      return { key: `p-${env}`, status: "preparing" as const, label: formatLeanEnvTag(full), full };
    }),
    ...readyEnvs.map(env => {
      const full = envVersions[env] || env;
      return { key: `r-${env}`, status: "ready" as const, label: formatLeanEnvTag(full), full };
    }),
  ];

  const statusMeta = {
    ready: { text: "已就绪", toneClass: "vlm-tone-jade" },
    preparing: { text: "预热中", toneClass: "vlm-tone-ochre" },
    failed: { text: "失败", toneClass: "vlm-tone-cinnabar" },
  };

  return (
    <div ref={rootRef} className="grid-env-ctrl">
      <button
        type="button"
        className={`vlm-row grid-env-trigger${open ? " is-open" : ""}`}
        aria-expanded={open}
        aria-haspopup="true"
        aria-label={`查看 ${nodeName} 已配置的 ${total} 个 Lean 编译环境`}
        title={items.map(item => `${item.full}（${statusMeta[item.status].text}）`).join("\n")}
        onClick={() => setOpen(v => !v)}
      >
        <i className={`vlm-dot grid-env-dot is-${tone}`} aria-hidden="true" />
        <span className="vlm-num">{summaryText}</span>
        <ChevronDown size={12} className="grid-env-chev" aria-hidden="true" />
      </button>

      {open && (
        <div className="vlm-popover grid-env-popover" role="region" aria-label={`${nodeName} Lean 编译环境列表`}>
          <div className="vlm-row-between grid-env-pop-head">
            <span>Lean 编译环境</span>
            <span className="vlm-num">{total}</span>
          </div>
          <ul className="grid-env-pop-list">
            {items.map(item => {
              const meta = statusMeta[item.status];
              return (
                <li key={item.key} className="grid-env-pop-item">
                  <div className="vlm-row-between grid-env-pop-row">
                    <span className={`vlm-row vlm-mono grid-env-pop-ver ${meta.toneClass}`}>
                      <i className="vlm-dot" aria-hidden="true" />
                      <strong>{item.label}</strong>
                    </span>
                    <span className={`grid-env-pop-state ${meta.toneClass}`}>{meta.text}</span>
                  </div>
                  {item.full !== item.label && (
                    <div className="vlm-mono grid-env-pop-full" title={item.full}>{item.full}</div>
                  )}
                  {item.reason && (
                    <div className="grid-env-pop-reason">{item.reason}</div>
                  )}
                </li>
              );
            })}
          </ul>
        </div>
      )}
    </div>
  );
}

function buildPolyline(
  points: MonitorPoint[],
  key: "cpu" | "memory" | "disk" | "rx" | "tx",
  start: number,
  end: number,
  bucket: number,
  w: number,
  plotTop: number,
  plotBottom: number,
  ymax: number,
): { line: string; area: string } {
  const safeMax = Math.max(1e-3, ymax);
  const span = Math.max(1, end - start);
  const plotH = Math.max(1, plotBottom - plotTop);
  const xOf = (t: number) => ((t - start) / span) * w;
  const yOf = (v: number) => plotBottom - (Math.max(0, Math.min(safeMax, v)) / safeMax) * plotH;

  let line = "";
  let area = "";
  let prevT: number | null = null;
  let segStartX = 0;
  let segEndX = 0;
  let segOpen = false;

  const closeArea = () => {
    if (segOpen) {
      area += ` L ${segEndX.toFixed(1)},${plotBottom} L ${segStartX.toFixed(1)},${plotBottom} Z`;
      segOpen = false;
    }
  };

  for (const p of points) {
    const v = p[key];
    if (p.t == null || p.t < start || p.t > end || !isNum(v)) {
      closeArea();
      prevT = null;
      continue;
    }
    const px = xOf(p.t);
    const py = yOf(v);
    const connected = prevT !== null && p.t - prevT <= bucket * 2.2;
    if (!connected) {
      closeArea();
      line += ` M ${px.toFixed(1)},${py.toFixed(1)}`;
      area += ` M ${px.toFixed(1)},${py.toFixed(1)}`;
      segStartX = px;
      segOpen = true;
    } else {
      line += ` L ${px.toFixed(1)},${py.toFixed(1)}`;
      area += ` L ${px.toFixed(1)},${py.toFixed(1)}`;
    }
    segEndX = px;
    prevT = p.t;
  }
  closeArea();
  return { line: line.trim(), area: area.trim() };
}

function MetricCurveCard({
  title,
  valueLabel,
  currentValue,
  subLabel,
  points,
  primaryKey,
  secondaryKey,
  primaryColor,
  secondaryColor,
  hotThreshold,
  ymax,
  start,
  end,
  bucket,
  formatVal,
}: {
  title: string;
  valueLabel: string;
  currentValue?: number | null;
  subLabel?: string;
  points: MonitorPoint[];
  primaryKey: "cpu" | "memory" | "disk" | "rx";
  secondaryKey?: "tx";
  primaryColor: string;
  secondaryColor?: string;
  hotThreshold?: number;
  ymax: number;
  start: number;
  end: number;
  bucket: number;
  formatVal: (v: number | null | undefined) => string;
}) {
  const [hoverPt, setHoverPt] = useState<MonitorPoint | null>(null);
  const w = 240;
  const h = 52;
  const plotTop = 3;
  const plotBottom = 49;

  const { effStart, effEnd, sampledSpanSec, autoFitted } = useMemo(() => {
    const valid = points.filter(
      (p): p is MonitorPoint & { t: number } =>
        p.t != null &&
        p.t >= start &&
        p.t <= end &&
        (isNum(p[primaryKey]) || (secondaryKey ? isNum(p[secondaryKey]) : false)),
    );
    const reqSpan = Math.max(1, end - start);
    if (valid.length >= 2) {
      let minT = valid[0]!.t;
      let maxT = valid[0]!.t;
      for (const p of valid) {
        if (p.t < minT) minT = p.t;
        if (p.t > maxT) maxT = p.t;
      }
      const dataSpan = maxT - minT;
      if (dataSpan > 0 && dataSpan < reqSpan * 0.35) {
        const pad = Math.max(30, dataSpan * 0.04);
        return {
          effStart: Math.max(start, minT - pad),
          effEnd: Math.min(end, maxT + pad),
          sampledSpanSec: Math.max(60, Math.round(dataSpan)),
          autoFitted: true,
        };
      }
    }
    return { effStart: start, effEnd: end, sampledSpanSec: null as number | null, autoFitted: false };
  }, [points, primaryKey, secondaryKey, start, end]);

  const p1 = useMemo(
    () => buildPolyline(points, primaryKey, effStart, effEnd, bucket, w, plotTop, plotBottom, ymax),
    [points, primaryKey, effStart, effEnd, bucket, w, plotTop, plotBottom, ymax],
  );
  const p2 = useMemo(
    () => (secondaryKey ? buildPolyline(points, secondaryKey, effStart, effEnd, bucket, w, plotTop, plotBottom, ymax) : null),
    [points, secondaryKey, effStart, effEnd, bucket, w, plotTop, plotBottom, ymax],
  );

  const onMove = (e: ReactPointerEvent<SVGSVGElement>) => {
    const timed = points.filter((p): p is MonitorPoint & { t: number } => p.t != null && p.t >= effStart && p.t <= effEnd);
    if (!timed.length) return;
    const rect = e.currentTarget.getBoundingClientRect();
    const frac = Math.max(0, Math.min(1, (e.clientX - rect.left) / Math.max(1, rect.width)));
    const targetT = effStart + frac * (effEnd - effStart);
    let best = timed[0];
    let bestDiff = Math.abs(timed[0].t - targetT);
    for (const pt of timed) {
      const d = Math.abs(pt.t - targetT);
      if (d < bestDiff) {
        bestDiff = d;
        best = pt;
      }
    }
    setHoverPt(bestDiff <= bucket * 2.5 ? best : null);
  };

  const hoverX = hoverPt?.t != null ? ((hoverPt.t - effStart) / Math.max(1, effEnd - effStart)) * w : null;
  const hasData = Boolean(p1.line || p2?.line);
  const maxLabel = !secondaryKey && ymax === 100 ? "100%" : formatVal(ymax);
  const midY = (plotTop + plotBottom) * 0.5;
  const shownVal = hoverPt ? hoverPt[primaryKey] : currentValue;
  const isHot = Boolean(hotThreshold != null && !secondaryKey && isNum(shownVal) && shownVal >= hotThreshold);

  return (
    <div
      className="vlm-stack grid-tele-col"
      title={`采样区间 ${clockTime(effStart, false)}–${clockTime(effEnd, false)}`}
    >
      <div className="vlm-row-between grid-tele-head">
        <span className="grid-tele-label">{title}</span>
        <span className={`vlm-mono vlm-trunc grid-tele-val${secondaryKey ? " is-net" : ""}${isHot ? " is-hot" : ""}`}>
          {hoverPt
            ? secondaryKey
              ? `↓${formatVal(hoverPt[primaryKey])} ↑${formatVal(hoverPt[secondaryKey])}`
              : formatVal(hoverPt[primaryKey])
            : valueLabel}
        </span>
      </div>

      <div className={`grid-metric-plot${hasData ? "" : " is-empty"}`}>
        {hasData && (
          <div className="grid-metric-yaxis vlm-mono" aria-hidden="true">
            <span>{maxLabel}</span>
            <span>0</span>
          </div>
        )}
        <svg
          className="grid-metric-svg"
          viewBox={`0 0 ${w} ${h}`}
          preserveAspectRatio="none"
          onPointerMove={onMove}
          onPointerLeave={() => setHoverPt(null)}
          role="img"
          aria-label={`${title} 实时曲线`}
        >
          {!hasData ? (
            <text x={w * 0.5} y={h * 0.5 + 3} textAnchor="middle" fill="var(--grid-muted)" fontSize={10} style={{ pointerEvents: "none" }}>
              暂无采样数据
            </text>
          ) : (
            <>
              <line x1={0} y1={plotTop} x2={w} y2={plotTop} stroke="var(--grid-line)" strokeDasharray="2 3" strokeWidth={0.75} />
              <line x1={0} y1={midY} x2={w} y2={midY} stroke="var(--grid-line)" strokeDasharray="3 3" strokeWidth={0.75} />
              <line x1={0} y1={plotBottom} x2={w} y2={plotBottom} stroke="var(--grid-line-strong)" strokeWidth={0.85} />
              {p1.area && <path d={p1.area} fill={primaryColor} opacity={0.10} />}
              {p1.line && <path d={p1.line} fill="none" stroke={primaryColor} strokeWidth={1.7} vectorEffect="non-scaling-stroke" />}
              {p2?.line && (
                <path
                  d={p2.line}
                  fill="none"
                  stroke={secondaryColor || "var(--grid-tx)"}
                  strokeWidth={1.4}
                  strokeDasharray="4 3"
                  vectorEffect="non-scaling-stroke"
                />
              )}
              {hoverX != null && (
                <line x1={hoverX} y1={plotTop} x2={hoverX} y2={plotBottom} stroke="var(--grid-ink-2)" strokeWidth={1} strokeDasharray="2 2" />
              )}
            </>
          )}
        </svg>
      </div>

      <div className="vlm-row-wrap vlm-row-between vlm-mono grid-tele-foot">
        <span>{hoverPt ? clockTime(hoverPt.t, false) : subLabel || "实时采样"}</span>
        {hoverPt ? (
          subLabel ? <span>{subLabel}</span> : null
        ) : secondaryKey ? (
          <span>实线 RX · 虚线 TX</span>
        ) : autoFitted && sampledSpanSec ? (
          <span>近 {compactSpan(sampledSpanSec)} 采样</span>
        ) : null}
      </div>
    </div>
  );
}

function SlotTicks({
  busy,
  total,
  tone,
  ochreCount = 0,
}: {
  busy: number;
  total: number;
  tone: "cel" | "jade";
  ochreCount?: number;
}) {
  if (total <= 0) return null;
  const maxTicks = 12;
  const tickCount = Math.min(total, maxTicks);
  const scale = total > maxTicks ? maxTicks / total : 1;
  const filledTotal = Math.min(tickCount, total > maxTicks ? Math.round(busy * scale) : busy);
  const ochreTicks = tone === "cel" ? Math.min(filledTotal, total > maxTicks ? Math.round(ochreCount * scale) : ochreCount) : 0;
  return (
    <span className="vlm-row grid-ticks" aria-hidden="true">
      {Array.from({ length: tickCount }, (_, i) => {
        const cls =
          i < ochreTicks
            ? " is-busy-ochre"
            : i < filledTotal
              ? tone === "cel"
                ? " is-busy-cel"
                : " is-busy-jade"
              : "";
        return <i key={i} className={`grid-tick${cls}`} />;
      })}
    </span>
  );
}

type CapacityDraft = Record<keyof WorkerCapacityConfig, string>;

type NodeConfigDraft = {
  configuredSlots: string;
  enabled: boolean;
  trusted: boolean;
  allowDiagnostic: boolean;
  allowTypecheck: boolean;
  allowAcceptance: boolean;
  preferRemoteForDiagnostic: boolean;
  allowAgentSandbox: boolean;
  agentSandboxSlots: string;
  agentSandboxMemoryMb: string;
  agentSandboxCpuCores: string;
  agentSandboxPidsLimit: string;
  capacity: CapacityDraft;
};

const MIB = 1024 * 1024;
const GIB = 1024 * MIB;

const CAPACITY_FIELDS: readonly {
  key: keyof WorkerCapacityConfig;
  label: string;
  unit: number;
  min: number;
  max?: number;
  int: boolean;
  err: string;
}[] = [
  { key: "memoryFraction", label: "内存分配比例 (0–1)", unit: 1, min: 0.01, max: 1, int: false, err: "内存分配比例必须在 (0, 1] 之间" },
  { key: "hostMemoryFloorBytes", label: "宿主机最低保留内存 (MiB)", unit: MIB, min: 0, int: false, err: "宿主机最低保留内存不能小于 0" },
  { key: "maxCpuCores", label: "单作业最大 CPU 核数 (0=不限)", unit: 1, min: 0, int: true, err: "单作业最大 CPU 核数必须为 >= 0 的整数" },
  { key: "maxJobSeconds", label: "单作业本地最长秒数", unit: 1, min: 1, int: true, err: "单作业本地最长秒数必须为 >= 1 的整数" },
  { key: "diagnosticCacheMaxBytes", label: "诊断暖缓存上限 (GiB)", unit: GIB, min: 0, int: false, err: "诊断暖缓存上限不能小于 0" },
  { key: "verifiedSeedMaxBytes", label: "验收种子上限 (GiB)", unit: GIB, min: 0, int: false, err: "验收种子上限不能小于 0" },
  { key: "blobCacheMaxBytes", label: "本地 Blob 缓存上限 (GiB)", unit: GIB, min: 0, int: false, err: "本地 Blob 缓存上限不能小于 0" },
  { key: "dependencyCacheMaxBytes", label: "项目依赖缓存上限 (GiB)", unit: GIB, min: 0, int: false, err: "项目依赖缓存上限不能小于 0" },
  { key: "remoteCacheSyncMinGapModules", label: "远程产物同步缺口阈值 K (0=关闭)", unit: 1, min: 0, int: true, err: "远程产物同步缺口阈值必须为 >= 0 的整数" },
];

const formatCapacityDraft = (cfg: WorkerCapacityConfig): CapacityDraft => {
  const out = {} as CapacityDraft;
  for (const f of CAPACITY_FIELDS) {
    const raw = cfg[f.key];
    out[f.key] = f.unit === 1 ? String(raw) : String(+(raw / f.unit).toFixed(2));
  }
  return out;
};

const SANDBOX_NUM_FIELDS = [
  { key: "agentSandboxSlots", label: "并发沙箱槽位 (1–32)", min: 1, max: 32, int: true, err: "并发沙箱槽位必须为 1–32 的整数" },
  { key: "agentSandboxMemoryMb", label: "单容器内存上限 (MiB)", min: 256, max: 32768, int: true, err: "单容器内存上限必须为 256–32768 MiB 的整数" },
  { key: "agentSandboxCpuCores", label: "单容器 CPU 上限 (核)", min: 0.25, max: 32, int: false, err: "单容器 CPU 上限必须在 0.25–32 核之间" },
  { key: "agentSandboxPidsLimit", label: "单容器进程上限 (pids)", min: 64, max: 4096, int: true, err: "单容器进程上限必须为 64–4096 的整数" },
] as const;

export function ComputeGridView({
  projects,
  user,
  authVersion,
  onOpenJobDetail,
  onOpenWorkerBundle,
}: ComputeGridViewProps) {
  const [range, setRange] = useState<MonitorRange>("1h");
  const [projectFilter, setProjectFilter] = useState("");
  const [onlyMine, setOnlyMine] = useState(() => new URLSearchParams(location.search).get("mine") === "1");
  const [showIps, setShowIps] = useState(false);

  useEffect(() => {
    replaceQueryParams({ mine: onlyMine ? "1" : null });
  }, [onlyMine]);
  const [managingNodeId, setManagingNodeId] = useState<string | null>(null);
  const [draft, setDraft] = useState<NodeConfigDraft | null>(null);
  const [modalError, setModalError] = useState("");
  const { busyKey: busyId, run: runKeyedWorker } = useKeyedAction();

  const monitorUrl = useMemo(() => {
    const qs = new URLSearchParams({ range });
    if (projectFilter) qs.set("projectId", projectFilter);
    return `/api/monitor?${qs}`;
  }, [range, projectFilter]);

  const { data: monitor, error: monitorError, refresh: refreshGrid } = useSseResource<MonitorSnapshot>({
    url: monitorUrl,
    events: GRID_EVENTS,
    authVersion,
    sseDebounceMs: 1500,
    errorMessage: "无法加载算力网遥测数据。",
  });

  // Telemetry heartbeats are not pushed via SSE; refresh monitoring curves every 15s while visible.
  useEffect(() => {
    const timer = window.setInterval(() => {
      if (!document.hidden) void refreshGrid(false);
    }, 15_000);
    return () => window.clearInterval(timer);
  }, [refreshGrid]);

  const isLeanEnabled = (n: MonitorNode) =>
    n.enabled && (n.allowDiagnostic || (n.trusted && (n.allowTypecheck || n.allowAcceptance)));
  const isSandboxReady = (n: MonitorNode) => n.allowAgentSandbox && n.sandbox?.backend === "DOCKER";

  const displayNodes = useMemo(() => {
    const monNodes = monitor?.nodes || [];
    const filtered = onlyMine && user
      ? monNodes.filter(n => !n.isBuiltinCentral && n.ownerUsername === user.username)
      : monNodes;
    const rank = (n: MonitorNode) =>
      n.online && (isLeanEnabled(n) || isSandboxReady(n)) ? 0
        : n.online ? 1 : 2;
    return [...filtered].sort(
      (a, b) => Number(b.isBuiltinCentral) - Number(a.isBuiltinCentral) || rank(a) - rank(b) || a.nodeName.localeCompare(b.nodeName),
    );
  }, [monitor?.nodes, onlyMine, user]);

  const managingNode = useMemo(
    () => (managingNodeId ? (monitor?.nodes || []).find(n => n.id === managingNodeId) || null : null),
    [managingNodeId, monitor?.nodes],
  );

  const openConfigModal = (node: MonitorNode) => {
    setManagingNodeId(node.id);
    setModalError("");
    setDraft({
      configuredSlots: String(node.configuredSlots),
      enabled: node.enabled,
      trusted: node.trusted,
      allowDiagnostic: node.allowDiagnostic,
      allowTypecheck: node.allowTypecheck,
      allowAcceptance: node.allowAcceptance,
      preferRemoteForDiagnostic: node.preferRemoteForDiagnostic,
      allowAgentSandbox: node.allowAgentSandbox,
      agentSandboxSlots: String(node.agentSandboxSlots),
      agentSandboxMemoryMb: String(node.agentSandboxMemoryMb),
      agentSandboxCpuCores: String(node.agentSandboxCpuCores),
      agentSandboxPidsLimit: String(node.agentSandboxPidsLimit),
      capacity: formatCapacityDraft(node.capacityConfig),
    });
  };

  const closeConfigModal = () => {
    if (managingNode && busyId === managingNode.id) return;
    setManagingNodeId(null);
    setDraft(null);
    setModalError("");
  };

  const runWorkerAction = async (
    id: string,
    work: () => Promise<unknown>,
    opts?: { successMsg?: string; onError?: (msg: string) => void },
  ): Promise<boolean> => (await runKeyedWorker(id, async () => { await work(); return true; }, { ...opts, after: () => refreshGrid(true) })) === true;

  const handleSaveNodeConfig = async (e: FormEvent) => {
    e.preventDefault();
    if (!managingNode || !draft) return;
    setModalError("");
    const patch: Record<string, unknown> = {};
    if (managingNode.canEditSlots && (draft.enabled || !managingNode.canEditRoles)) {
      const slots = Number(draft.configuredSlots.trim());
      if (!Number.isInteger(slots) || slots < 1) {
        setModalError("Lean 作业并发槽位必须为 >= 1 的整数");
        return;
      }
      patch.configuredSlots = slots;
    }
    if (managingNode.canEditSlots) {
      const cap = {} as WorkerCapacityConfig;
      for (const f of CAPACITY_FIELDS) {
        const v = Number(draft.capacity[f.key].trim());
        const bad =
          !Number.isFinite(v) ||
          (f.int && !Number.isInteger(v)) ||
          (f.key === "memoryFraction" ? v <= 0 || v > 1 : v < f.min || (f.max != null && v > f.max));
        if (bad) {
          setModalError(f.err);
          return;
        }
        cap[f.key] = f.unit === 1 ? v : Math.round(v * f.unit);
      }
      patch.capacity = cap;
    }
    if (managingNode.canEditRoles) {
      patch.enabled = draft.enabled;
      patch.trusted = draft.trusted;
      patch.allowDiagnostic = draft.allowDiagnostic;
      patch.allowTypecheck = draft.trusted && draft.allowTypecheck;
      patch.allowAcceptance = draft.trusted && draft.allowAcceptance;
      if (managingNode.isBuiltinCentral) patch.preferRemoteForDiagnostic = draft.preferRemoteForDiagnostic;
      patch.allowAgentSandbox = draft.allowAgentSandbox;
      if (draft.allowAgentSandbox) {
        for (const f of SANDBOX_NUM_FIELDS) {
          const v = Number(draft[f.key].trim());
          if ((f.int ? !Number.isInteger(v) : !Number.isFinite(v)) || v < f.min || v > f.max) {
            setModalError(f.err);
            return;
          }
          patch[f.key] = v;
        }
      }
    }
    const ok = await runWorkerAction(
      managingNode.id,
      () => apiFetch(`/api/workers/${encodeURIComponent(managingNode.id)}`, { method: "PATCH", body: JSON.stringify(patch) }),
      {
        successMsg: `已保存节点 ${managingNode.nodeName} 的配置。`,
        onError: msg => setModalError(msg),
      },
    );
    if (ok) {
      setManagingNodeId(null);
      setDraft(null);
    }
  };

  const provisionWorker = async (w: MonitorNode) => {
    const ok = await confirmDialog({
      title: "确认预热工具链环境",
      message: `将向节点 ${w.nodeName} 下发 Lean 工具链与共享缓存预热供给指令${projectFilter ? `（针对项目 ${projectFilter}）` : ""}，是否继续？`,
      confirmLabel: "下发预热指令",
    });
    if (!ok) return;
    await runWorkerAction(
      w.id,
      () =>
        apiFetch(`/api/workers/${encodeURIComponent(w.id)}/provision`, {
          method: "POST",
          body: JSON.stringify({ projectId: projectFilter || null }),
        }),
      { successMsg: `已向节点 ${w.nodeName} 下发工具链预热供给指令。` },
    );
  };

  const removeWorker = async (w: MonitorNode) => {
    const ok = await confirmDialog({
      title: "删除离线算力节点",
      message: `确定删除离线节点 ${w.nodeName} 吗？`,
      confirmLabel: "确认删除",
      danger: true,
    });
    if (!ok) return;
    await runWorkerAction(
      w.id,
      () => apiFetch(`/api/workers/${encodeURIComponent(w.id)}`, { method: "DELETE" }),
      { successMsg: `已删除节点 ${w.nodeName}。` },
    );
  };

  const origCapDraft = useMemo(
    () => (managingNode ? formatCapacityDraft(managingNode.capacityConfig) : null),
    [managingNode],
  );
  const isDraftDirty = Boolean(
    managingNode &&
      draft &&
      (draft.configuredSlots !== String(managingNode.configuredSlots) ||
        draft.enabled !== managingNode.enabled ||
        draft.trusted !== managingNode.trusted ||
        draft.allowDiagnostic !== managingNode.allowDiagnostic ||
        draft.allowTypecheck !== managingNode.allowTypecheck ||
        draft.allowAcceptance !== managingNode.allowAcceptance ||
        (managingNode.isBuiltinCentral && draft.preferRemoteForDiagnostic !== managingNode.preferRemoteForDiagnostic) ||
        draft.allowAgentSandbox !== managingNode.allowAgentSandbox ||
        (draft.allowAgentSandbox &&
          (draft.agentSandboxSlots !== String(managingNode.agentSandboxSlots) ||
            draft.agentSandboxMemoryMb !== String(managingNode.agentSandboxMemoryMb) ||
            draft.agentSandboxCpuCores !== String(managingNode.agentSandboxCpuCores) ||
            draft.agentSandboxPidsLimit !== String(managingNode.agentSandboxPidsLimit))) ||
        (origCapDraft && CAPACITY_FIELDS.some(f => draft.capacity[f.key] !== origCapDraft[f.key]))),
  );

  const nowSec = monitor?.now || Math.floor(Date.now() / 1000);
  const startSec = nowSec - RANGE_META[range].seconds;
  const bucketSec = monitor?.bucket || 30;
  const onlineCount = displayNodes.filter(n => n.online).length;
  const offlineCount = displayNodes.length - onlineCount;
  const leanBusyTotal = displayNodes.reduce((s, n) => s + n.activeJobs.length, 0);
  const leanSlotsTotal = displayNodes
    .filter(n => n.online && isLeanEnabled(n))
    .reduce((s, n) => s + n.configuredSlots, 0);
  const sandboxBusyTotal = displayNodes.reduce((s, n) => s + (n.sandbox?.activeSandboxIds.length ?? 0), 0);
  const sandboxSlotsTotal = displayNodes
    .filter(n => n.online && isSandboxReady(n))
    .reduce((s, n) => s + n.agentSandboxSlots, 0);
  const onlinePct = displayNodes.length > 0 ? Math.min(100, (onlineCount / displayNodes.length) * 100) : 0;
  const leanPct = leanSlotsTotal > 0 ? Math.min(100, (leanBusyTotal / leanSlotsTotal) * 100) : 0;
  const sandboxPct = sandboxSlotsTotal > 0 ? Math.min(100, (sandboxBusyTotal / sandboxSlotsTotal) * 100) : 0;
  const hasQueued = Boolean(monitor && (monitor.queuedAcceptanceCount > 0 || monitor.queuedDiagnosticCount > 0));
  const isLoopbackIp = (ip: string) => ip === "localhost" || ip === "::1" || ip.startsWith("127.");
  const maskIp = (ip: string) => {
    if (isLoopbackIp(ip)) return ip;
    const v4 = ip.split(".");
    if (v4.length === 4) return `${v4[0]}.•••.•••.${v4[3]}`;
    return ip.length > 8 ? `${ip.slice(0, 4)}•••${ip.slice(-4)}` : "•••";
  };

  return (
    <section className="vl-main-workspace vlm-page grid-workspace" aria-label="算力网监控与节点控制">
      {/* Layer 0: Box-free Editorial Masthead */}
      <header className="vlm-row-wrap vlm-row-between grid-masthead">
        <div className="vlm-row-wrap grid-masthead-title">
          <h1 className="vlm-masthead-title">算力网</h1>
          <span className="grid-masthead-sub vlm-mono">
            {!monitor && !monitorError
              ? "COMPUTE GRID · 正在加载节点状态…"
              : `COMPUTE GRID · 采样 ${clockTime(startSec, false)}–${clockTime(nowSec, false)}`}
          </span>
        </div>

        <div className="vlm-row vlm-shrink-0">
          {user && (
            <button
              type="button"
              className="vlm-btn vlm-btn-cta grid-cta-btn"
              title="前往个人中心「算力节点」页签配置并下载一键部署包"
              onClick={onOpenWorkerBundle}
            >
              下载节点 →
            </button>
          )}
          <button
            type="button"
            className="vlm-btn vlm-btn-icon grid-refresh-btn"
            onClick={() => void refreshGrid(true)}
            title="立即刷新"
            aria-label="立即刷新"
          >
            <RefreshCw size={15} />
          </button>
        </div>
      </header>

      {/* Layer 0: Open Hairline Cluster Ledger & Borderless Inline Controls */}
      <div className="vlm-row-wrap vlm-row-between grid-ledger">
        <div className="vlm-row-wrap grid-ledger-stats">
          {!monitor && !monitorError ? (
            [0, 1, 2].map(i => (
              <div key={i} className="vlm-stack grid-stat-item">
                <span className="vl-inline-skel" style={{ width: 56, height: 11 }} />
                <span className="vl-inline-skel" style={{ width: 74, height: 19, marginTop: 2 }} />
              </div>
            ))
          ) : (
            <>
              <div className="vlm-stack grid-stat-item">
                <span className="vlm-row vlm-gap-sm grid-stat-k">
                  在线节点
                  {offlineCount > 0 && <span className="grid-stat-warn vlm-mono">{offlineCount} 离线</span>}
                </span>
                <span className="vlm-kpi-val vlm-mono grid-stat-v">
                  {onlineCount}
                  <span className="grid-stat-unit">/ {displayNodes.length} 台</span>
                </span>
                <span className="grid-stat-bar" aria-hidden="true">
                  <i className="is-jade" style={{ width: `${onlinePct}%` }} />
                </span>
              </div>

              <div className="vlm-stack grid-stat-item">
                <span className="vlm-row vlm-gap-sm grid-stat-k">
                  Lean 编译槽
                  {hasQueued && monitor && (
                    <span
                      className="vlm-stamp vlm-tone-ochre vlm-mono grid-stamp"
                      title={`当前排队：正式验收 ${monitor.queuedAcceptanceCount} / 普通诊断 ${monitor.queuedDiagnosticCount}`}
                    >
                      排队 {monitor.queuedAcceptanceCount}/{monitor.queuedDiagnosticCount}
                    </span>
                  )}
                </span>
                <span className="vlm-kpi-val vlm-mono grid-stat-v">
                  {leanBusyTotal}
                  <span className="grid-stat-unit">/ {leanSlotsTotal} 槽</span>
                </span>
                <span className="grid-stat-bar" aria-hidden="true">
                  <i className="is-celadon" style={{ width: `${leanPct}%` }} />
                </span>
              </div>

              <div className="vlm-stack grid-stat-item">
                <span className="vlm-row vlm-gap-sm grid-stat-k">Agent 沙箱</span>
                <span className="vlm-kpi-val vlm-mono grid-stat-v">
                  {sandboxBusyTotal}
                  <span className="grid-stat-unit">/ {sandboxSlotsTotal} 槽</span>
                </span>
                <span className="grid-stat-bar" aria-hidden="true">
                  <i className="is-jade" style={{ width: `${sandboxPct}%` }} />
                </span>
              </div>
            </>
          )}
        </div>

        <div className="vlm-row-wrap grid-ledger-controls">
          {user && projects.length > 0 && (
            <>
              <VlSelect
                className="grid-inline-select"
                size="sm"
                ariaLabel="按项目对照节点工具链环境"
                value={projectFilter}
                options={[
                  { value: "", label: "工具链对照：全部" },
                  ...projects.map(p => ({ value: p.id, label: `工具链：${p.id}` })),
                ]}
                onChange={setProjectFilter}
              />
              <span className="vlm-masthead-sep grid-ctrl-sep" aria-hidden="true" />
            </>
          )}

          {user && (
            <>
              <VlCheckbox checked={onlyMine} onChange={setOnlyMine} label="仅我的节点" />
              <span className="vlm-masthead-sep grid-ctrl-sep" aria-hidden="true" />
            </>
          )}

          <div className="vlm-utabs grid-range-tabs" role="group" aria-label="监控采样时间窗">
            {(["1h", "6h", "24h", "3d"] as const).map(r => (
              <button
                key={r}
                type="button"
                className={`vlm-utab vlm-mono grid-range-tab${range === r ? " is-active" : ""}`}
                aria-pressed={range === r}
                onClick={() => setRange(r)}
              >
                {RANGE_META[r].label}
              </button>
            ))}
          </div>
        </div>
      </div>

      {monitorError && (
        <div className="vl-error" style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 10, flexWrap: "wrap" }}>
          <span>{monitorError}</span>
          <button type="button" className="vlm-btn vlm-btn-sm" onClick={() => void refreshGrid(true)}>
            <RefreshCw size={12} /> 重试
          </button>
        </div>
      )}

      {/* Layer 1: Single-Layer Hairline-Divided Node Panels */}
      {!monitor ? (
        <div className="vlm-stack grid-node-list" role="status" aria-label="正在加载算力集群遥测">
          {[1, 2].map(i => (
            <div key={i} className="vlm-card vlm-stack grid-node-card">
              <div className="vlm-row-wrap vlm-row-between grid-node-head">
                <SkeletonLines widths={[[180, 16], [280, 11]]} gap={8} />
                <span className="vl-inline-skel" style={{ width: 168, height: 28 }} />
              </div>
              <div className="grid-lanes">
                <SkeletonLines className="vlm-stack grid-lane" widths={[[130, 12], ["64%", 16]]} gap={8} />
                <SkeletonLines className="vlm-stack grid-lane" widths={[[130, 12], ["58%", 16]]} gap={8} />
              </div>
              <div className="grid-tele-grid">
                {[1, 2, 3, 4].map(k => (
                  <SkeletonLines key={k} className="vlm-stack grid-tele-col" widths={[[72, 12], ["100%", 48], [96, 10]]} gap={7} />
                ))}
              </div>
            </div>
          ))}
        </div>
      ) : displayNodes.length === 0 ? (
        <div className="vl-loading">{onlyMine ? "暂无归属于您的算力节点。" : "暂无已注册算力节点。"}</div>
      ) : (
        <div className="vlm-stack grid-node-list">
          {displayNodes.map((node: MonitorNode) => {
            const isManaging = managingNodeId === node.id;
            const idleSlots = Math.max(0, node.configuredSlots - node.activeJobs.length);
            const acceptCount = node.activeJobs.filter(j => j.kind === "ACCEPTANCE").length;

            const memUsed = Math.max(0, node.capacity.memoryTotal - node.capacity.memoryAvailable);
            const memDetail =
              node.capacity.memoryTotal > 0
                ? `${formatBytes(memUsed, true)} / ${formatBytes(node.capacity.memoryTotal, true)}`
                : "—";
            const diskDetail =
              node.capacity.diskTotal > 0
                ? `${formatBytes(node.capacity.diskUsed, true)} / ${formatBytes(node.capacity.diskTotal, true)}`
                : "—";
            const netMax = Math.max(
              1024 * 64,
              ...node.history.flatMap(p => [isNum(p.rx) ? p.rx : 0, isNum(p.tx) ? p.tx : 0]),
            );
            const netLabel =
              isNum(node.current.rx) || isNum(node.current.tx)
                ? `↓${formatBytes(node.current.rx ?? 0, true)}/s ↑${formatBytes(node.current.tx ?? 0, true)}/s`
                : "—";
            const netSub = !node.online
              ? "节点离线 · 最后历史采样"
              : node.networkTotals
                ? `${RANGE_META[range].label}累计 ↓${formatBytes(node.networkTotals.rxBytes, true)} ↑${formatBytes(node.networkTotals.txBytes, true)}`
                : "等待网络采样";

            const leanActive = isLeanEnabled(node);
            const activeSandboxes = node.sandbox?.activeSandboxIds ?? [];
            const sandboxIdleSlots = Math.max(0, node.agentSandboxSlots - activeSandboxes.length);
            const hasDocker = node.sandbox?.backend === "DOCKER";
            const quotaTip = `单容器配额：${formatSandboxMemMb(node.agentSandboxMemoryMb)} / ${node.agentSandboxCpuCores} 核 / ${node.agentSandboxPidsLimit} pids`;

            const roleParts = [
              ...(node.enabled ? [node.allowDiagnostic && "Lean 诊断", node.trusted && node.allowTypecheck && "拆卡预检", node.trusted && node.allowAcceptance && "正式验收"] : []),
              node.allowAgentSandbox && "Agent 沙箱",
            ].filter(Boolean);
            const roleLabels = roleParts.length > 0 ? roleParts.join(" / ") : "仅挂机";

            const hasEnvs =
              node.readyEnvs.length > 0 ||
              node.preparingEnvs.length > 0 ||
              Object.keys(node.failedEnvs).length > 0;

            const leanDisabled = !leanActive && node.activeJobs.length === 0;
            const sandboxDisabled = !node.allowAgentSandbox && activeSandboxes.length === 0;
            const showLanes = !leanDisabled || !sandboxDisabled;

            return (
              <article
                key={node.id}
                className={`vlm-card vlm-stack grid-node-card${!node.online ? " is-offline" : ""}`}
              >
                {/* Band 1: Node Identity & Actions */}
                <div className="vlm-row-wrap vlm-row-between grid-node-head">
                  <div className="vlm-stack grid-node-identity">
                    <div className="vlm-row-wrap">
                      <span
                        className={`vlm-dot grid-status-dot ${node.online ? "vlm-tone-jade" : "vlm-tone-cinnabar"}`}
                        title={node.online ? "节点在线" : "节点离线"}
                      />
                      <strong className="grid-node-name">{node.label || node.nodeName}</strong>
                      {node.label && node.label !== node.nodeName && (
                        <code className="grid-node-raw vlm-mono">{node.nodeName}</code>
                      )}
                      {node.isBuiltinCentral && <span className="vlm-stamp vlm-tone-muted grid-stamp">中央内置</span>}
                      {node.trusted && !node.isBuiltinCentral && <span className="vlm-stamp vlm-tone-jade grid-stamp">受信任</span>}
                      {projectFilter && (
                        <span className={`vlm-stamp grid-stamp ${node.runtimeMatched ? "vlm-tone-jade" : "vlm-tone-ochre"}`}>
                          {node.runtimeMatched ? "目标项目就绪" : "缺少项目工具链"}
                        </span>
                      )}
                    </div>

                    <div className="vlm-row-wrap vlm-mono grid-node-meta">
                      <span className="grid-node-roles">角色：{roleLabels}</span>
                      {node.osPlatform && (
                        <span className="vlm-row vlm-gap-xs grid-meta-item" title="操作系统与架构">
                          <Monitor size={12} />
                          {node.osPlatform}
                        </span>
                      )}
                      {!node.isBuiltinCentral && (node.ownerDisplayName || node.ownerUsername) && (
                        <span
                          className="vlm-row vlm-gap-xs grid-meta-item"
                          title={
                            node.ownerUsername
                              ? `所属用户：${node.ownerDisplayName || node.ownerUsername} (@${node.ownerUsername})`
                              : "所属用户"
                          }
                        >
                          <User size={12} />
                          {node.ownerDisplayName || node.ownerUsername}
                        </span>
                      )}
                      <span className="vlm-row vlm-gap-xs grid-meta-item">
                        <Cpu size={12} />
                        {node.capacity.cpus || "—"} 核
                      </span>
                      {node.ip && (
                        isLoopbackIp(node.ip) ? (
                          <span className="vlm-row vlm-gap-xs grid-meta-item" title="本地回环地址">
                            {node.ip}
                          </span>
                        ) : (
                          <button
                            type="button"
                            className="vlm-row vlm-gap-xs vlm-mono grid-ip-btn"
                            onClick={() => setShowIps(v => !v)}
                            title={showIps ? "点击隐藏节点 IP" : "点击显示完整节点 IP"}
                          >
                            <span>{showIps ? node.ip : maskIp(node.ip)}</span>
                            {showIps ? <EyeOff size={11} /> : <Eye size={11} />}
                          </button>
                        )
                      )}
                    </div>
                  </div>

                  {(node.canEditSlots || node.canEditRoles) && (
                    <div className="vlm-row vlm-gap-sm vlm-shrink-0">
                      <button
                        type="button"
                        className="vlm-btn grid-action-btn"
                        disabled={busyId === node.id || !node.online}
                        onClick={() => void provisionWorker(node)}
                        title="触发 Lean 工具链与 Mathlib 缓存预热"
                      >
                        <DownloadCloud size={13} /> 同步环境
                      </button>
                      <button
                        type="button"
                        className={`vlm-btn grid-action-btn${isManaging ? " is-active" : ""}`}
                        onClick={() => openConfigModal(node)}
                      >
                        <Settings2 size={13} /> 节点配置
                      </button>
                      {!node.online && !node.isBuiltinCentral && node.canEditSlots && (
                        <button
                          type="button"
                          className="vlm-btn vlm-btn-icon is-danger grid-action-btn"
                          disabled={busyId === node.id}
                          onClick={() => void removeWorker(node)}
                          title="删除离线节点"
                          aria-label="删除离线节点"
                        >
                          <Trash2 size={14} />
                        </button>
                      )}
                    </div>
                  )}
                </div>

                {/* Band 2: Chip-Free Hairline Scheduling Lanes (hide row when both disabled; blank cell when one disabled) */}
                {showLanes && (
                  <div className="grid-lanes">
                    {leanDisabled ? (
                      <div className="vlm-stack grid-lane is-empty" aria-hidden="true" />
                    ) : (
                      <div className="vlm-stack grid-lane" aria-label={`${node.nodeName} Lean 编译并发槽位`}>
                        <div className="vlm-row-wrap vlm-row-between grid-lane-top">
                          <div className="vlm-row-wrap grid-lane-heading">
                            <span
                              className="grid-lane-title"
                              title="Lean 编译与正式验收并发槽位（独立于云电脑沙箱槽位）"
                            >
                              Lean 编译槽
                            </span>
                            {hasEnvs && (
                              <LeanEnvControl
                                nodeName={node.nodeName}
                                readyEnvs={node.readyEnvs}
                                preparingEnvs={node.preparingEnvs}
                                failedEnvs={node.failedEnvs}
                                envVersions={node.envVersions}
                              />
                            )}
                          </div>

                          <div className="vlm-row vlm-shrink-0 vlm-mono grid-lane-stat">
                            {!node.online ? (
                              <span className="is-offline">离线</span>
                            ) : (
                              <>
                                <SlotTicks
                                  busy={node.activeJobs.length}
                                  total={node.configuredSlots}
                                  tone="cel"
                                  ochreCount={acceptCount}
                                />
                                <span>{node.activeJobs.length}/{node.configuredSlots}</span>
                              </>
                            )}
                          </div>
                        </div>

                        <div className="vlm-stack vlm-gap-sm">
                          {node.activeJobs.map((job, jobIdx) => {
                            const phaseKey = job.phase.toLowerCase();
                            const phaseText = JOB_PHASE_LABELS[phaseKey] || job.phase;
                            const kindShort = jobKindShortLabel(job.kind);
                            const jobLabel = job.cardCode ? `${job.projectId}:${job.cardCode}` : job.id.slice(0, 8);
                            return (
                              <button
                                key={job.id}
                                type="button"
                                className={`vlm-row-between grid-job-row${job.kind === "ACCEPTANCE" ? " is-ochre" : ""}`}
                                style={jobIdx > 0 ? ({ "--grid-surge-delay": `${jobIdx * -0.65}s` } as CSSProperties) : undefined}
                                title={`${jobLabel} · ${job.kind} (${phaseText}) · 点击查看步骤详情与日志`}
                                onClick={() => onOpenJobDetail(job.id)}
                              >
                                <span className="vlm-row grid-job-main">
                                  <span className="grid-job-kind">{kindShort}</span>
                                  <span className="vlm-trunc vlm-mono grid-job-code">{jobLabel}</span>
                                </span>
                                <span className="vlm-row vlm-shrink-0 grid-job-go">
                                  <span>{phaseText}</span>
                                  <ArrowUpRight size={12} />
                                </span>
                              </button>
                            );
                          })}

                          {!node.online && node.activeJobs.length === 0 ? (
                            <div className="vlm-row-wrap vlm-row-between grid-lane-note">
                              <span className="is-offline">节点离线，暂停编译派发</span>
                            </div>
                          ) : idleSlots > 0 ? (
                            <div className="vlm-row-wrap vlm-row-between grid-lane-note">
                              <span title={`${idleSlots} 个空闲 Lean 编译槽位`}>
                                {node.activeJobs.length > 0 ? `余 ${idleSlots} 槽空闲待命` : `${idleSlots} 个编译槽全部空闲`}
                              </span>
                            </div>
                          ) : null}
                        </div>
                      </div>
                    )}

                    {sandboxDisabled ? (
                      <div className="vlm-stack grid-lane is-empty" aria-hidden="true" />
                    ) : (
                      <div className="vlm-stack grid-lane" aria-label={`${node.nodeName} Agent 沙箱容器并发槽位`}>
                        <div className="vlm-row-wrap vlm-row-between grid-lane-top">
                          <div className="vlm-row-wrap grid-lane-heading">
                            <span
                              className="grid-lane-title"
                              title={`托管 Agent 云电脑沙箱并发槽位 · ${quotaTip}`}
                            >
                              Agent 沙箱容器
                            </span>
                            {hasDocker && (
                              <span className="grid-lane-spec vlm-mono" title={quotaTip}>
                                {formatSandboxMemMb(node.agentSandboxMemoryMb)} · {node.agentSandboxCpuCores} 核
                              </span>
                            )}
                          </div>

                          <div className="vlm-row vlm-shrink-0 vlm-mono grid-lane-stat">
                            {!node.online ? (
                              <span className="is-offline">离线</span>
                            ) : !hasDocker ? (
                              <span className="is-fail">无可用 Docker</span>
                            ) : (
                              <>
                                <SlotTicks
                                  busy={activeSandboxes.length}
                                  total={node.agentSandboxSlots}
                                  tone="jade"
                                />
                                <span>{activeSandboxes.length}/{node.agentSandboxSlots}</span>
                              </>
                            )}
                          </div>
                        </div>

                        <div className="vlm-stack vlm-gap-sm">
                          {!node.online && activeSandboxes.length === 0 ? (
                            <div className="vlm-row-wrap vlm-row-between grid-lane-note">
                              <span className="is-offline">节点离线</span>
                            </div>
                          ) : !hasDocker ? (
                            <div className="vlm-row-wrap vlm-row-between grid-lane-note">
                              <span className="is-fail">已开启沙箱，但未检测到可用 Docker</span>
                            </div>
                          ) : (
                            <>
                              {activeSandboxes.map((sid, sbIdx) => (
                                <div
                                  key={sid}
                                  className="vlm-row-between grid-job-row is-sandbox"
                                  style={sbIdx > 0 ? ({ "--grid-surge-delay": `${sbIdx * -0.65}s` } as CSSProperties) : undefined}
                                  title={`运行中的 Agent 沙箱容器 ${sid} · ${quotaTip}`}
                                >
                                  <span className="vlm-row grid-job-main">
                                    <span className="grid-job-kind">运行中</span>
                                    <span className="vlm-trunc vlm-mono grid-job-code">{sid.slice(0, 12)}</span>
                                  </span>
                                  <span className="vlm-row vlm-shrink-0 vlm-mono grid-job-go">{formatSandboxMemMb(node.agentSandboxMemoryMb)}</span>
                                </div>
                              ))}
                              {!node.sandbox?.imageReady && (
                                <div className="vlm-row-wrap vlm-row-between grid-lane-note is-prep">正在构建云电脑沙箱镜像…</div>
                              )}
                              {sandboxIdleSlots > 0 && (
                                <div className="vlm-row-wrap vlm-row-between grid-lane-note">
                                  <span title={`${sandboxIdleSlots} 个空闲 Agent 沙箱容器槽位 · ${quotaTip}`}>
                                    {activeSandboxes.length > 0
                                      ? `余 ${sandboxIdleSlots} 个沙箱槽空闲`
                                      : `${sandboxIdleSlots} 个沙箱槽全部空闲`}
                                  </span>
                                </div>
                              )}
                            </>
                          )}
                        </div>
                      </div>
                    )}
                  </div>
                )}

                {/* Band 3: Direct 4-Column Hairline Telemetry Ledger */}
                <div className="grid-tele-grid">
                  {([
                    ["CPU", "cpu", "var(--grid-celadon)", `${node.capacity.cpus || "—"} 逻辑核`],
                    ["内存", "memory", "var(--grid-ochre)", memDetail],
                    ["磁盘", "disk", "var(--grid-jade)", diskDetail],
                  ] as const).map(([title, key, color, sub]) => (
                    <MetricCurveCard
                      key={key}
                      title={title}
                      valueLabel={isNum(node.current[key]) ? `${node.current[key]!.toFixed(1)}%` : "—"}
                      currentValue={node.current[key]}
                      subLabel={sub}
                      points={node.history}
                      primaryKey={key}
                      primaryColor={color}
                      hotThreshold={85}
                      ymax={100}
                      start={startSec}
                      end={nowSec}
                      bucket={bucketSec}
                      formatVal={v => (isNum(v) ? `${v.toFixed(1)}%` : "—")}
                    />
                  ))}
                  <MetricCurveCard
                    title="网络收发"
                    valueLabel={netLabel}
                    subLabel={netSub}
                    points={node.history}
                    primaryKey="rx"
                    secondaryKey="tx"
                    primaryColor="var(--grid-celadon)"
                    secondaryColor="var(--grid-tx)"
                    ymax={netMax}
                    start={startSec}
                    end={nowSec}
                    bucket={bucketSec}
                    formatVal={v => (isNum(v) ? `${formatBytes(v, true)}/s` : "—")}
                  />
                </div>
              </article>
            );
          })}
        </div>
      )}

      <Modal
        open={Boolean(managingNode && draft)}
        wide
        title={managingNode ? `节点配置 · ${managingNode.nodeName}` : "节点配置"}
        ariaLabel="节点配置"
        onClose={closeConfigModal}
        footer={managingNode && draft ? (
          <>
            <button type="button" className="vlm-btn" onClick={closeConfigModal} disabled={busyId === managingNode.id}>取消</button>
            <button type="submit" form="node-config-form" className="vlm-btn vlm-btn-cta" disabled={busyId === managingNode.id || !isDraftDirty}>
              {busyId === managingNode.id ? "保存中…" : "保存配置"}
            </button>
          </>
        ) : undefined}
      >
        {managingNode && draft && (
          <form id="node-config-form" className="vl-form" onSubmit={handleSaveNodeConfig}>
            <div className="vl-dep-box">
              <div className="vl-dep-head">
                <VlCheckbox
                  checked={draft.enabled}
                  disabled={!managingNode.canEditRoles || busyId === managingNode.id}
                  onChange={v => setDraft(d => (d ? { ...d, enabled: v } : d))}
                  label="启用 Lean 编译调度"
                />
                <span className="muted mono" style={{ fontSize: 12 }}>
                  {managingNode.capacity.cpus || "—"} 核 · {managingNode.osPlatform || "未知系统"}
                </span>
              </div>
              {(draft.enabled || !managingNode.canEditRoles) && (
                <>
                  <label>
                    <span>Lean 作业并发槽位</span>
                    <input
                      type="number"
                      min={1}
                      disabled={!managingNode.canEditSlots || busyId === managingNode.id}
                      value={draft.configuredSlots}
                      onChange={e => setDraft(d => (d ? { ...d, configuredSlots: e.target.value } : d))}
                    />
                    <span className="vl-dep-hint">并发 Lean 诊断与验收作业数上限（单槽内存按总内存均分）。</span>
                  </label>
                  <div style={{ display: "flex", flexDirection: "column", gap: 8, marginTop: 4 }}>
                    {([
                      ["trusted", "受信任节点（允许授权拆卡预检与正式验收）", false],
                      ["allowDiagnostic", "承担 Lean 诊断任务 (LEAN / CHECK)", false],
                      ["allowTypecheck", "承担拆卡、终检与证伪预检 (SPLIT / TERMINAL / REFUTATION)", true],
                      ["allowAcceptance", "承担正式验收与全量重编译 (ACCEPTANCE / REBUILD)", true],
                      ...(managingNode.isBuiltinCentral ? [["preferRemoteForDiagnostic", "普通诊断优先派发至远程算力节点", false] as const] : []),
                    ] as const).map(([key, label, needTrust]) => (
                      <VlCheckbox key={key} checked={draft[key]} disabled={!managingNode.canEditRoles || busyId === managingNode.id || (needTrust && !draft.trusted)} onChange={v => setDraft(d => (d ? { ...d, [key]: v, ...(key === "trusted" && !v ? { allowTypecheck: false, allowAcceptance: false } : {}) } : d))} label={label} />
                    ))}
                  </div>
                </>
              )}
            </div>

            {managingNode.canEditRoles && (
              <div className="vl-dep-box">
                <div className="vl-dep-head">
                  <VlCheckbox checked={draft.allowAgentSandbox} disabled={busyId === managingNode.id} onChange={v => setDraft(d => (d ? { ...d, allowAgentSandbox: v } : d))} label="启用托管 Agent 云电脑沙箱 (Docker)" />
                  {managingNode.sandbox?.backend === "DOCKER" ? (
                    <span className={`vl-badge ${managingNode.sandbox.imageReady ? "tone-ok" : "tone-warn"}`}>{managingNode.sandbox.imageReady ? "Docker 就绪" : "镜像构建中"}</span>
                  ) : <span className="vl-badge tone-danger">未检测到 Docker</span>}
                </div>
                {draft.allowAgentSandbox && (
                  <>
                    {[SANDBOX_NUM_FIELDS.slice(0, 2), SANDBOX_NUM_FIELDS.slice(2, 4)].map((pair, idx) => (
                      <div key={idx} className="vl-stat-row">
                        {pair.map(f => (
                          <label key={f.key}>
                            <span>{f.label}</span>
                            <input type="number" min={f.min} max={f.max} step={f.int ? 1 : "any"} disabled={busyId === managingNode.id} value={draft[f.key]} onChange={e => setDraft(d => (d ? { ...d, [f.key]: e.target.value } : d))} />
                          </label>
                        ))}
                      </div>
                    ))}
                    <p className="vl-dep-hint" style={{ margin: 0 }}>保存后配置即时下发至节点，后续新建的云电脑沙箱容器立即按新配额生效。</p>
                  </>
                )}
              </div>
            )}

            {managingNode.canEditSlots && (
              <div className="vl-dep-box">
                <div className="vl-dep-head">
                  <strong>算力配额与本地缓存</strong>
                  <span className="muted mono" style={{ fontSize: 12 }}>数据库集中管理 · 离线可配</span>
                </div>
                {Array.from({ length: Math.ceil(CAPACITY_FIELDS.length / 2) }, (_, idx) => CAPACITY_FIELDS.slice(idx * 2, idx * 2 + 2)).map((pair, idx) => (
                  <div key={idx} className="vl-stat-row">
                    {pair.map(f => (
                      <label key={f.key}>
                        <span>{f.label}</span>
                        <input
                          type="number"
                          min={f.min}
                          max={f.max}
                          step={f.int ? 1 : "any"}
                          disabled={busyId === managingNode.id}
                          value={draft.capacity[f.key]}
                          onChange={e =>
                            setDraft(d => (d ? { ...d, capacity: { ...d.capacity, [f.key]: e.target.value } } : d))
                          }
                        />
                      </label>
                    ))}
                  </div>
                ))}
                <p className="vl-dep-hint" style={{ margin: 0 }}>保存后即时下发至在线节点（离线节点在下次重连时自动生效），立即作用于后续作业与本地缓存淘汰。</p>
              </div>
            )}

            {modalError && <p className="vl-error" role="alert">{modalError}</p>}
          </form>
        )}
      </Modal>
    </section>
  );
}
