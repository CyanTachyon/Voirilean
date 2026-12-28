import { useCallback, useEffect, useMemo, useRef, useState, type FormEvent, type PointerEvent as ReactPointerEvent } from "react";
import {
  Cpu,
  Download,
  DownloadCloud,
  Eye,
  EyeOff,
  Monitor,
  RefreshCw,
  Settings2,
  Trash2,
  User,
} from "lucide-react";
import { ApiError, apiFetch } from "../api";
import { confirmDialog } from "../DialogHost";
import { toast } from "../ToastHost";
import { JOB_PHASE_LABELS } from "../domain";
import { clockTime, errorMessage, formatBytes } from "../format";
import { SkeletonLines, SlidingTabs, VlCheckbox, VlSelect } from "../FormControls";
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
import { useSseEvents } from "../useSseEvents";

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
const compactSpan = (sec: number): string => {
  const s = Math.max(60, Math.round(sec));
  const h = Math.floor(s / 3600);
  const m = Math.floor((s % 3600) / 60);
  return h > 0 ? (m > 0 ? `${h}h ${m}m` : `${h}h`) : `${Math.max(1, m)}m`;
};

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
  subLabel,
  points,
  primaryKey,
  secondaryKey,
  primaryColor,
  secondaryColor,
  ymax,
  start,
  end,
  bucket,
  formatVal,
}: {
  title: string;
  valueLabel: string;
  subLabel?: string;
  points: MonitorPoint[];
  primaryKey: "cpu" | "memory" | "disk" | "rx";
  secondaryKey?: "tx";
  primaryColor: string;
  secondaryColor?: string;
  ymax: number;
  start: number;
  end: number;
  bucket: number;
  formatVal: (v: number | null | undefined) => string;
}) {
  const [hoverPt, setHoverPt] = useState<MonitorPoint | null>(null);
  const w = 240;
  const h = 54;
  const plotTop = 3;
  const plotBottom = 51;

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

  return (
    <div className="grid-metric-card">
      <div className="grid-metric-head">
        <span style={{ color: "var(--text-3)" }}>{title}</span>
        <span className="mono" style={{ fontWeight: 600, fontSize: secondaryKey ? 11 : 12, whiteSpace: "nowrap" }}>
          {hoverPt
            ? secondaryKey
              ? `↓${formatVal(hoverPt[primaryKey])} ↑${formatVal(hoverPt[secondaryKey])}`
              : formatVal(hoverPt[primaryKey])
            : valueLabel}
        </span>
      </div>

      <div className={`grid-metric-plot${hasData ? "" : " is-empty"}`}>
        {hasData && (
          <div className="grid-metric-yaxis mono" aria-hidden="true">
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
            <text x={w * 0.5} y={h * 0.5 + 3} textAnchor="middle" fill="var(--text-3)" fontSize={10} style={{ pointerEvents: "none" }}>
              暂无采样数据
            </text>
          ) : (
            <>
              <line x1={0} y1={plotTop} x2={w} y2={plotTop} stroke="var(--border)" strokeDasharray="2 3" strokeWidth={0.65} />
              <line x1={0} y1={midY} x2={w} y2={midY} stroke="var(--border)" strokeDasharray="3 3" strokeWidth={0.75} />
              <line x1={0} y1={plotBottom} x2={w} y2={plotBottom} stroke="var(--border)" strokeWidth={0.75} />
              {p1.area && <path d={p1.area} fill={primaryColor} opacity={0.11} />}
              {p1.line && <path d={p1.line} fill="none" stroke={primaryColor} strokeWidth={1.75} vectorEffect="non-scaling-stroke" />}
              {p2?.line && (
                <path
                  d={p2.line}
                  fill="none"
                  stroke={secondaryColor || "var(--chart-tx)"}
                  strokeWidth={1.5}
                  strokeDasharray="4 3"
                  vectorEffect="non-scaling-stroke"
                />
              )}
              {hoverX != null && (
                <line x1={hoverX} y1={plotTop} x2={hoverX} y2={plotBottom} stroke="var(--text-2)" strokeWidth={1} strokeDasharray="2 2" />
              )}
            </>
          )}
        </svg>
      </div>

      <div className="mono" style={{ fontSize: 10.5, color: "var(--text-3)", display: "flex", flexWrap: "wrap", justifyContent: "space-between", gap: "2px 8px" }}>
        <span style={{ whiteSpace: "nowrap" }}>
          {hoverPt
            ? clockTime(hoverPt.t, false)
            : autoFitted && sampledSpanSec
              ? `${subLabel ? `${subLabel} · ` : ""}近 ${compactSpan(sampledSpanSec)} 采样`
              : subLabel || "实时采样"}
        </span>
        {secondaryKey ? (
          <span style={{ whiteSpace: "nowrap" }} title={`采样区间 ${clockTime(effStart, false)}–${clockTime(effEnd, false)}`}>实线 RX · 虚线 TX</span>
        ) : (
          <span style={{ whiteSpace: "nowrap" }} title={`可用采样 ${clockTime(effStart, false)}–${clockTime(effEnd, false)}`}>
            {clockTime(effStart, false)}–{clockTime(effEnd, false)}
          </span>
        )}
      </div>
    </div>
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
  const [busyId, setBusyId] = useState<string | null>(null);

  const [monitor, setMonitor] = useState<MonitorSnapshot | undefined>();
  const [monitorError, setMonitorError] = useState("");

  const monitorUrl = useMemo(() => {
    const qs = new URLSearchParams({ range });
    if (projectFilter) qs.set("projectId", projectFilter);
    return `/api/monitor?${qs}`;
  }, [range, projectFilter]);

  const fetchGridData = useCallback(async (signal: AbortSignal) => {
    const reqSignal = AbortSignal.any([signal, AbortSignal.timeout(25_000)]);
    try {
      const data = await apiFetch<MonitorSnapshot>(monitorUrl, { cache: "no-store", signal: reqSignal });
      if (signal.aborted) return;
      setMonitor(data);
      setMonitorError("");
    } catch (err) {
      if (signal.aborted) return;
      if (err instanceof ApiError && err.status === 401) setMonitor(undefined);
      setMonitorError(errorMessage(err) || "无法加载算力网遥测数据。");
    }
  }, [monitorUrl]);

  const { refresh: refreshGrid } = useSseEvents({
    events: GRID_EVENTS,
    authVersion,
    sseDebounceMs: 1500,
    onRefresh: fetchGridData,
  });

  // Telemetry heartbeats are not pushed via SSE; refresh monitoring curves every 15s while visible.
  useEffect(() => {
    const timer = window.setInterval(() => {
      if (!document.hidden) void refreshGrid(false);
    }, 15_000);
    return () => window.clearInterval(timer);
  }, [refreshGrid]);

  const prevMonitorUrlRef = useRef(monitorUrl);
  useEffect(() => {
    if (prevMonitorUrlRef.current !== monitorUrl) {
      prevMonitorUrlRef.current = monitorUrl;
      void refreshGrid(true);
    }
  }, [monitorUrl, refreshGrid]);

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
  ): Promise<boolean> => {
    setBusyId(id);
    try {
      await work();
      if (opts?.successMsg) toast.ok(opts.successMsg);
      await refreshGrid(true);
      return true;
    } catch (err) {
      const msg = errorMessage(err);
      if (opts?.onError) opts.onError(msg);
      else toast.error(msg);
      return false;
    } finally {
      setBusyId(null);
    }
  };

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
  const isLoopbackIp = (ip: string) => ip === "localhost" || ip === "::1" || ip.startsWith("127.");
  const maskIp = (ip: string) => {
    if (isLoopbackIp(ip)) return ip;
    const v4 = ip.split(".");
    if (v4.length === 4) return `${v4[0]}.•••.•••.${v4[3]}`;
    return ip.length > 8 ? `${ip.slice(0, 4)}•••${ip.slice(-4)}` : "•••";
  };

  return (
    <section className="vl-main-workspace" aria-label="算力网监控与节点控制">
      <div className="vl-subview-header">
        <div className="vl-subview-title" style={{ minWidth: 0 }}>
          <div
            className="eyebrow"
            style={{ overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap", maxWidth: "100%" }}
          >
            {!monitor && !monitorError ? (
              "算力集群 · 正在加载节点状态…"
            ) : (
              <>
                算力集群 · 在线 {onlineCount} / 共 {displayNodes.length} 台 · Lean 编译槽 {leanBusyTotal}/{leanSlotsTotal} · Agent 沙箱 {sandboxBusyTotal}/{sandboxSlotsTotal}
                {offlineCount > 0 ? ` · ${offlineCount} 台离线` : ""}
                {monitor && (monitor.queuedAcceptanceCount > 0 || monitor.queuedDiagnosticCount > 0)
                  ? ` · 排队 ${monitor.queuedAcceptanceCount}/${monitor.queuedDiagnosticCount}`
                  : ""}
              </>
            )}
          </div>
          <h1>算力网</h1>
        </div>

        <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: "8px 10px" }}>
          <SlidingTabs<MonitorRange>
            variant="seg"
            role="group"
            ariaLabel="监控采样时间窗"
            value={range}
            onChange={setRange}
            items={(["1h", "6h", "24h", "3d"] as const).map(r => ({
              value: r,
              label: RANGE_META[r].label,
            }))}
          />

          {user && projects.length > 0 && (
            <VlSelect
              size="sm"
              ariaLabel="按项目对照节点工具链环境"
              value={projectFilter}
              options={[
                { value: "", label: "工具链对照：全部" },
                ...projects.map(p => ({ value: p.id, label: `工具链：${p.id}` })),
              ]}
              onChange={setProjectFilter}
            />
          )}

          <div style={{ display: "inline-flex", alignItems: "center", gap: 8, flexWrap: "nowrap" }}>
            {user && (
              <VlCheckbox checked={onlyMine} onChange={setOnlyMine} label="仅我的节点" />
            )}

            {user && (
              <button
                type="button"
                className="vl-btn sm primary"
                title="前往个人中心「算力节点」页签配置并下载一键部署包"
                onClick={onOpenWorkerBundle}
              >
                <Download size={13} /> 下载节点 →
              </button>
            )}

            <button
              type="button"
              className="icon-button"
              onClick={() => void refreshGrid(true)}
              title="立即刷新"
              aria-label="立即刷新"
            >
              <RefreshCw size={15} />
            </button>
          </div>
        </div>
      </div>

      {monitorError && (
        <div className="vl-error" style={{ marginBottom: 14, display: "flex", alignItems: "center", justifyContent: "space-between", gap: 10, flexWrap: "wrap" }}>
          <span>{monitorError}</span>
          <button type="button" className="vl-btn sm" onClick={() => void refreshGrid(true)}>
            <RefreshCw size={12} /> 重试
          </button>
        </div>
      )}

      {!monitor ? (
        <div className="grid-node-list" role="status" aria-label="正在加载算力集群遥测">
          {[1, 2].map(i => (
            <div key={i} className="vl-card" style={{ padding: 20, display: "flex", flexDirection: "column", gap: 14 }}>
              <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 12 }}>
                <span className="vl-inline-skel" style={{ width: 180, height: 16 }} />
                <span className="vl-inline-skel" style={{ width: 92, height: 24 }} />
              </div>
              <div className="grid-metrics-4">
                {[1, 2, 3, 4].map(k => (
                  <SkeletonLines key={k} className="grid-metric-card" widths={[[64, 12], ["100%", 52]]} />
                ))}
              </div>
            </div>
          ))}
        </div>
      ) : displayNodes.length === 0 ? (
        <div className="vl-loading">{onlyMine ? "暂无归属于您的算力节点。" : "暂无已注册算力节点。"}</div>
      ) : (
        <div className="grid-node-list">
          {displayNodes.map((node: MonitorNode) => {
            const isManaging = managingNodeId === node.id;
            const idleSlots = Math.max(0, node.configuredSlots - node.activeJobs.length);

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
            const netSub = node.networkTotals
              ? `${RANGE_META[range].label} 累计 ↓${formatBytes(node.networkTotals.rxBytes, true)} ↑${formatBytes(node.networkTotals.txBytes, true)}`
              : "等待网络采样";

            const statusDot = node.online ? "dot-online" : "dot-offline";
            const leanActive = isLeanEnabled(node);
            const roleParts = [
              ...(node.enabled ? [node.allowDiagnostic && "Lean 诊断", node.trusted && node.allowTypecheck && "拆卡预检", node.trusted && node.allowAcceptance && "正式验收"] : []),
              node.allowAgentSandbox && "Agent 沙箱",
            ].filter(Boolean);
            const roleLabels = roleParts.length > 0 ? roleParts.join(" / ") : "仅挂机";

            return (
              <article key={node.id} className="grid-node-card">
                {/* Node Header */}
                <div style={{ display: "flex", flexWrap: "wrap", alignItems: "flex-start", justifyContent: "space-between", gap: 12 }}>
                  <div style={{ display: "flex", flexDirection: "column", gap: 5, minWidth: 0 }}>
                    <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 8 }}>
                      <span className={`vl-dot lg ${statusDot}`} title={node.online ? "节点在线" : "节点离线"} />
                      <strong style={{ fontSize: 15.5, letterSpacing: "-0.015em" }}>{node.label || node.nodeName}</strong>
                      {node.label && node.label !== node.nodeName && (
                        <code style={{ fontSize: 12, color: "var(--text-3)" }}>{node.nodeName}</code>
                      )}
                      {node.isBuiltinCentral && <span className="vl-badge">中央内置</span>}
                      {node.trusted && !node.isBuiltinCentral && <span className="vl-badge tone-ok">受信任</span>}
                      {projectFilter && (
                        <span className="vl-status-pill">
                          <span className={`vl-dot ${node.runtimeMatched ? "dot-completed" : "dot-pending"}`} />
                          {node.runtimeMatched ? "目标项目就绪" : "缺少项目工具链"}
                        </span>
                      )}
                    </div>
                    <div className="mono" style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: "4px 10px", fontSize: 12, color: "var(--text-3)" }}>
                      <span>角色：{roleLabels}</span>
                      {node.osPlatform && (
                        <span style={{ whiteSpace: "nowrap" }} title="操作系统与架构">
                          <Monitor size={12} style={{ verticalAlign: -2, marginRight: 4 }} />
                          {node.osPlatform}
                        </span>
                      )}
                      {!node.isBuiltinCentral && (node.ownerDisplayName || node.ownerUsername) && (
                        <span
                          style={{ whiteSpace: "nowrap" }}
                          title={
                            node.ownerUsername
                              ? `所属用户：${node.ownerDisplayName || node.ownerUsername} (@${node.ownerUsername})`
                              : "所属用户"
                          }
                        >
                          <User size={12} style={{ verticalAlign: -2, marginRight: 3 }} />
                          {node.ownerDisplayName || node.ownerUsername}
                        </span>
                      )}
                      <span style={{ whiteSpace: "nowrap" }}>
                        <Cpu size={12} style={{ verticalAlign: -2, marginRight: 4 }} />
                        {node.capacity.cpus || "—"} 核
                      </span>
                      {node.ip && (
                        isLoopbackIp(node.ip) ? (
                          <span className="mono" style={{ color: "var(--text-3)", fontSize: 12, whiteSpace: "nowrap", flexShrink: 0 }} title="本地回环地址">
                            {node.ip}
                          </span>
                        ) : (
                          <button
                            type="button"
                            className="vl-link-btn mono"
                            style={{ display: "inline-flex", alignItems: "center", gap: 4, textDecoration: "none", color: "var(--text-3)", fontSize: 12, whiteSpace: "nowrap", flexShrink: 0 }}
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
                    <div style={{ display: "flex", alignItems: "center", gap: 6 }}>
                      <button
                        type="button"
                        className="vl-btn sm"
                        disabled={busyId === node.id || !node.online}
                        onClick={() => void provisionWorker(node)}
                        title="触发 Lean 工具链与 Mathlib 缓存预热"
                      >
                        <DownloadCloud size={13} /> 同步环境
                      </button>
                      <button
                        type="button"
                        className={`vl-btn sm ${isManaging ? "primary" : ""}`}
                        onClick={() => openConfigModal(node)}
                      >
                        <Settings2 size={13} /> 节点配置
                      </button>
                      {!node.online && !node.isBuiltinCentral && node.canEditSlots && (
                        <button
                          type="button"
                          className="icon-button"
                          disabled={busyId === node.id}
                          onClick={() => void removeWorker(node)}
                          title="删除离线节点"
                        >
                          <Trash2 size={14} />
                        </button>
                      )}
                    </div>
                  )}
                </div>

                {/* Toolchain Ready / Failed Badges */}
                {(node.readyEnvs.length > 0 || node.preparingEnvs.length > 0 || Object.keys(node.failedEnvs).length > 0) && (
                  <div style={{ display: "flex", flexWrap: "wrap", gap: 6 }}>
                    {node.readyEnvs.map(env => (
                      <span key={env} className="vl-badge">
                        <span className="vl-dot dot-completed" />
                        {node.envVersions[env] || env.slice(0, 10)}
                      </span>
                    ))}
                    {node.preparingEnvs.map(env => (
                      <span key={env} className="vl-badge">
                        <span className="vl-dot dot-pending" />
                        预热中 {node.envVersions[env] || env.slice(0, 8)}
                      </span>
                    ))}
                    {Object.entries(node.failedEnvs).map(([env, reason]) => (
                      <span key={env} className="vl-badge" title={reason} style={{ color: "var(--danger-text)", borderColor: "var(--danger-border)" }}>
                        <span className="vl-dot dot-error" />
                        失败 {node.envVersions[env] || env.slice(0, 8)}
                      </span>
                    ))}
                  </div>
                )}

                {/* Concurrency slot capsules: Lean compile slots & Agent sandbox containers */}
                <div className="slot-matrix-stack">
                  <div className="slot-matrix" aria-label={`${node.nodeName} Lean 编译并发槽位`}>
                    <span
                      className="slot-matrix-label mono"
                      title="Lean 编译与正式验收并发槽位（独立于云电脑沙箱槽位）"
                    >
                      Lean 编译槽
                    </span>
                    {node.activeJobs.map(job => {
                      const dotCls = job.kind === "ACCEPTANCE" ? "dot-pending" : "dot-active";
                      const phaseText = JOB_PHASE_LABELS[job.phase] || job.phase;
                      const kindShort =
                        job.kind === "ACCEPTANCE"
                          ? "验收"
                          : job.kind === "REBUILD"
                            ? "重建"
                            : job.kind === "SPLIT_TYPECHECK"
                              ? "拆卡"
                              : job.kind === "TERMINAL_TYPECHECK"
                                ? "终检"
                                : job.kind === "REFUTATION_CHECK"
                                  ? "证伪"
                                  : "诊断";
                      const jobLabel = job.cardCode ? `${job.projectId}:${job.cardCode}` : job.id.slice(0, 8);
                      return (
                        <button
                          key={job.id}
                          type="button"
                          className="slot-capsule busy"
                          title={`${jobLabel} · ${job.kind} (${phaseText}) · 点击查看步骤详情与日志`}
                          onClick={() => onOpenJobDetail(job.id)}
                        >
                          <span className={`vl-dot ${dotCls}`} />
                          <span>{kindShort}</span>
                          <span className="slot-capsule-name">{jobLabel}</span>
                        </button>
                      );
                    })}
                    {!node.online && node.activeJobs.length === 0 ? (
                      <span className="slot-capsule" title="节点已离线">
                        <span className="vl-dot dot-offline" />
                        <span>离线</span>
                      </span>
                    ) : !leanActive && node.activeJobs.length === 0 ? (
                      <span className="slot-capsule" title="当前节点未启用 Lean 编译调度">
                        <span className="vl-dot dot-blocked" style={{ opacity: 0.42 }} />
                        <span>未启用</span>
                      </span>
                    ) : idleSlots > 0 ? (
                      <span
                        className="slot-capsule"
                        title={`${idleSlots} 个空闲 Lean 编译槽位`}
                      >
                        <span className="vl-dot dot-blocked" style={{ opacity: 0.42 }} />
                        <span>{idleSlots > 1 ? `空闲 ×${idleSlots}` : "空闲"}</span>
                      </span>
                    ) : null}
                  </div>

                  {(() => {
                    const activeSandboxes = node.sandbox?.activeSandboxIds ?? [];
                    const sandboxIdleSlots = Math.max(0, node.agentSandboxSlots - activeSandboxes.length);
                    const hasDocker = node.sandbox?.backend === "DOCKER";
                    const quotaTip = `单容器配额：${node.agentSandboxMemoryMb} MiB / ${node.agentSandboxCpuCores} 核 / ${node.agentSandboxPidsLimit} pids`;
                    return (
                      <div className="slot-matrix" aria-label={`${node.nodeName} Agent 沙箱容器并发槽位`}>
                        <span
                          className="slot-matrix-label mono"
                          title={`托管 Agent 云电脑沙箱并发槽位 · ${quotaTip}`}
                        >
                          Agent 沙箱容器
                        </span>
                        {!node.online && activeSandboxes.length === 0 ? (
                          <span className="slot-capsule" title="节点已离线">
                            <span className="vl-dot dot-offline" />
                            <span>离线</span>
                          </span>
                        ) : !node.allowAgentSandbox ? (
                          <span
                            className="slot-capsule"
                            title={hasDocker ? "节点已安装 Docker，可在节点配置中一键开启云电脑沙箱" : "未启用托管 Agent 云电脑沙箱，且本节点未检测到可用 Docker"}
                          >
                            <span className="vl-dot dot-blocked" style={{ opacity: 0.42 }} />
                            <span>{hasDocker ? "未启用 · Docker 可用" : "未启用 · 无 Docker"}</span>
                          </span>
                        ) : !hasDocker ? (
                          <span
                            className="slot-capsule"
                            style={{ color: "var(--danger-text)", borderColor: "var(--danger-border)" }}
                            title="已开启云电脑沙箱，但本节点未检测到可用 Docker"
                          >
                            <span className="vl-dot dot-error" />
                            <span>无可用 Docker</span>
                          </span>
                        ) : (
                          <>
                            {activeSandboxes.map(sid => (
                              <span
                                key={sid}
                                className="slot-capsule busy"
                                title={`运行中的 Agent 沙箱容器 ${sid} · ${quotaTip}`}
                              >
                                <span className="vl-dot dot-active" />
                                <span>运行中</span>
                                <span className="slot-capsule-name">{sid.slice(0, 12)}</span>
                              </span>
                            ))}
                            {!node.sandbox?.imageReady && (
                              <span className="slot-capsule" title="正在构建托管 Agent 云电脑沙箱镜像">
                                <span className="vl-dot dot-pending" />
                                <span>镜像构建中</span>
                              </span>
                            )}
                            {sandboxIdleSlots > 0 && (
                              <span
                                className="slot-capsule"
                                title={`${sandboxIdleSlots} 个空闲 Agent 沙箱容器槽位 · ${quotaTip}`}
                              >
                                <span className="vl-dot dot-blocked" style={{ opacity: 0.42 }} />
                                <span>{sandboxIdleSlots > 1 ? `空闲 ×${sandboxIdleSlots}` : "空闲"}</span>
                              </span>
                            )}
                          </>
                        )}
                      </div>
                    );
                  })()}
                </div>

                {/* 4-Dimension Independent Telemetry Curves: CPU / Memory / Disk / Network RX+TX */}
                <div className="grid-metrics-4">
                  {([
                    ["CPU", "cpu", "#3B82F6", `${node.capacity.cpus || "—"} 逻辑核`],
                    ["内存", "memory", "#F59E0B", memDetail],
                    ["磁盘", "disk", "#10B981", diskDetail],
                  ] as const).map(([title, key, color, sub]) => (
                    <MetricCurveCard
                      key={key}
                      title={title}
                      valueLabel={isNum(node.current[key]) ? `${node.current[key]!.toFixed(1)}%` : "—"}
                      subLabel={sub}
                      points={node.history}
                      primaryKey={key}
                      primaryColor={color}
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
                    primaryColor="#3B82F6"
                    secondaryColor="var(--chart-tx)"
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
            <button type="button" className="vl-btn" onClick={closeConfigModal} disabled={busyId === managingNode.id}>取消</button>
            <button type="submit" form="node-config-form" className="vl-btn primary" disabled={busyId === managingNode.id || !isDraftDirty}>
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
