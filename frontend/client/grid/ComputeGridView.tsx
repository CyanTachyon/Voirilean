import { useCallback, useEffect, useMemo, useRef, useState, type PointerEvent as ReactPointerEvent } from "react";
import {
  Cpu,
  Download,
  DownloadCloud,
  RefreshCw,
  Settings2,
  Trash2,
} from "lucide-react";
import { ApiError, apiFetch } from "../api";
import { confirmDialog } from "../DialogHost";
import { JOB_PHASE_LABELS } from "../domain";
import { clockTime, formatBytes } from "../format";
import { SlidingTabs, VlCheckbox, VlSelect } from "../FormControls";
import type {
  MonitorNode,
  MonitorPoint,
  MonitorSnapshot,
  OpsJobRow,
  ProjectSummary,
  UserProfile,
  WorkerNodeView,
} from "../schema";
import { useSseEvents } from "../useSseEvents";

const GRID_EVENTS = ["jobs_changed", "workers_changed"] as const;

type MonitorRange = "1h" | "6h" | "24h" | "3d";
const RANGE_META: Record<MonitorRange, { label: string; seconds: number }> = {
  "1h": { label: "1h", seconds: 3600 },
  "6h": { label: "6h", seconds: 6 * 3600 },
  "24h": { label: "24h", seconds: 86400 },
  "3d": { label: "3d", seconds: 3 * 86400 },
};

interface ComputeGridViewProps {
  projects: ProjectSummary[];
  user: UserProfile | null;
  authVersion: number;
  onOpenJobLog: (jobId: string) => void;
  onOpenWorkerBundle: () => void;
}

const isNum = (v: unknown): v is number => typeof v === "number" && Number.isFinite(v);

function buildPolyline(
  points: MonitorPoint[],
  key: "cpu" | "memory" | "disk" | "rx" | "tx",
  start: number,
  end: number,
  bucket: number,
  w: number,
  h: number,
  ymax: number,
): { line: string; area: string } {
  const safeMax = Math.max(1e-3, ymax);
  const span = Math.max(1, end - start);
  const xOf = (t: number) => ((t - start) / span) * w;
  const yOf = (v: number) => h - (Math.max(0, Math.min(safeMax, v)) / safeMax) * (h - 6) - 3;

  let line = "";
  let area = "";
  let prevT: number | null = null;
  let segStartX = 0;
  let segEndX = 0;
  let segOpen = false;

  const closeArea = () => {
    if (segOpen) {
      area += ` L ${segEndX.toFixed(1)},${h} L ${segStartX.toFixed(1)},${h} Z`;
      segOpen = false;
    }
  };

  for (const p of points) {
    const v = p[key];
    if (p.t < start || p.t > end || !isNum(v)) {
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

  const p1 = useMemo(
    () => buildPolyline(points, primaryKey, start, end, bucket, w, h, ymax),
    [points, primaryKey, start, end, bucket, ymax],
  );
  const p2 = useMemo(
    () => (secondaryKey ? buildPolyline(points, secondaryKey, start, end, bucket, w, h, ymax) : null),
    [points, secondaryKey, start, end, bucket, ymax],
  );

  const onMove = (e: ReactPointerEvent<SVGSVGElement>) => {
    if (!points.length) return;
    const rect = e.currentTarget.getBoundingClientRect();
    const frac = Math.max(0, Math.min(1, (e.clientX - rect.left) / Math.max(1, rect.width)));
    const targetT = start + frac * (end - start);
    let best = points[0];
    let bestDiff = Math.abs(points[0].t - targetT);
    for (const pt of points) {
      const d = Math.abs(pt.t - targetT);
      if (d < bestDiff) {
        bestDiff = d;
        best = pt;
      }
    }
    setHoverPt(bestDiff <= bucket * 2.5 ? best : null);
  };

  const hoverX = hoverPt ? ((hoverPt.t - start) / Math.max(1, end - start)) * w : null;

  return (
    <div className="grid-metric-card">
      <div className="grid-metric-head">
        <span style={{ color: "var(--text-3)" }}>{title}</span>
        <span className="mono" style={{ fontWeight: 600, fontSize: 12 }}>
          {hoverPt
            ? secondaryKey
              ? `↓${formatVal(hoverPt[primaryKey])} ↑${formatVal(hoverPt[secondaryKey])}`
              : formatVal(hoverPt[primaryKey])
            : valueLabel}
        </span>
      </div>

      <svg
        className="grid-metric-svg"
        viewBox={`0 0 ${w} ${h}`}
        preserveAspectRatio="none"
        onPointerMove={onMove}
        onPointerLeave={() => setHoverPt(null)}
        role="img"
        aria-label={`${title} 实时曲线`}
      >
        <line x1={0} y1={h * 0.5} x2={w} y2={h * 0.5} stroke="var(--border)" strokeDasharray="3 3" strokeWidth={0.75} />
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
          <line x1={hoverX} y1={0} x2={hoverX} y2={h} stroke="var(--text-2)" strokeWidth={1} strokeDasharray="2 2" />
        )}
      </svg>

      <div className="mono" style={{ fontSize: 10.5, color: "var(--text-3)", display: "flex", justifyContent: "space-between", gap: 6 }}>
        <span>{hoverPt ? clockTime(hoverPt.t, false) : subLabel || "实时采样"}</span>
        {secondaryKey && <span>实线 RX · 虚线 TX</span>}
      </div>
    </div>
  );
}

export function ComputeGridView({
  projects,
  user,
  authVersion,
  onOpenJobLog,
  onOpenWorkerBundle,
}: ComputeGridViewProps) {
  const [range, setRange] = useState<MonitorRange>("1h");
  const [projectFilter, setProjectFilter] = useState("");
  const [onlyMine, setOnlyMine] = useState(false);
  const [managingNodeId, setManagingNodeId] = useState<string | null>(null);
  const [slotDrafts, setSlotDrafts] = useState<Record<string, string>>({});
  const [busyId, setBusyId] = useState<string | null>(null);
  const [notice, setNotice] = useState("");
  const [actionError, setActionError] = useState("");
  const focusedSlotRef = useRef<string | null>(null);

  const [monitor, setMonitor] = useState<MonitorSnapshot | undefined>();
  const [monitorError, setMonitorError] = useState("");
  const [rawWorkerViews, setRawWorkerViews] = useState<WorkerNodeView[] | undefined>();
  const [workersDataUrl, setWorkersDataUrl] = useState("");

  const monitorUrl = `/api/monitor?range=${range}`;
  const workersUrl = useMemo(() => {
    const qs = new URLSearchParams({ scope: onlyMine ? "mine" : "all" });
    if (projectFilter) qs.set("projectId", projectFilter);
    return `/api/workers?${qs}`;
  }, [onlyMine, projectFilter]);

  const hasUser = Boolean(user);
  const fetchGridData = useCallback(async (signal: AbortSignal) => {
    const reqSignal = AbortSignal.any([signal, AbortSignal.timeout(25_000)]);
    const [monRes, wrkRes] = await Promise.all([
      apiFetch<MonitorSnapshot>(monitorUrl, { cache: "no-store", signal: reqSignal })
        .then(data => ({ ok: true as const, data }))
        .catch(err => ({ ok: false as const, err })),
      hasUser
        ? apiFetch<WorkerNodeView[]>(workersUrl, { cache: "no-store", signal: reqSignal })
            .then(data => ({ ok: true as const, data }))
            .catch(err => ({ ok: false as const, err }))
        : Promise.resolve(null),
    ]);
    if (signal.aborted) return;
    if (monRes.ok) {
      setMonitor(monRes.data);
      setMonitorError("");
    } else {
      if (monRes.err instanceof ApiError && monRes.err.status === 401) setMonitor(undefined);
      setMonitorError(monRes.err instanceof Error && monRes.err.message ? monRes.err.message : "无法加载算力网遥测数据。");
    }
    if (wrkRes) {
      if (wrkRes.ok) {
        setRawWorkerViews(wrkRes.data);
        setWorkersDataUrl(workersUrl);
      } else if (wrkRes.err instanceof ApiError && wrkRes.err.status === 401) {
        setRawWorkerViews(undefined);
        setWorkersDataUrl("");
      }
    } else {
      setRawWorkerViews(undefined);
      setWorkersDataUrl("");
    }
  }, [monitorUrl, workersUrl, hasUser]);

  const { refresh: refreshGrid } = useSseEvents({
    events: GRID_EVENTS,
    authVersion,
    onRefresh: fetchGridData,
  });

  // Telemetry heartbeats are not pushed via SSE; refresh monitoring curves every 15s while visible.
  useEffect(() => {
    const timer = window.setInterval(() => {
      if (!document.hidden) void refreshGrid(false);
    }, 15_000);
    return () => window.clearInterval(timer);
  }, [refreshGrid]);

  const queryKey = `${monitorUrl}|${hasUser ? workersUrl : ""}`;
  const prevQueryKeyRef = useRef(queryKey);
  useEffect(() => {
    if (prevQueryKeyRef.current !== queryKey) {
      prevQueryKeyRef.current = queryKey;
      void refreshGrid(true);
    }
  }, [queryKey, refreshGrid]);

  const workersSynced = !hasUser || workersDataUrl === workersUrl;
  const workerViews = workersSynced ? rawWorkerViews : undefined;

  useEffect(() => {
    if (!workerViews) return;
    setSlotDrafts(prev => {
      const next: Record<string, string> = {};
      for (const w of workerViews) {
        next[w.id] =
          focusedSlotRef.current === w.id && prev[w.id] !== undefined
            ? prev[w.id]
            : String(w.configuredSlots);
      }
      return next;
    });
  }, [workerViews]);

  const workerById = useMemo(
    () => new Map((workerViews || rawWorkerViews || []).map(w => [w.id, w])),
    [workerViews, rawWorkerViews],
  );

  const displayNodes = useMemo(() => {
    const monNodes = monitor?.nodes || [];
    if (onlyMine && user) {
      if (workerViews) {
        const mineIds = new Set(workerViews.map(w => w.id));
        return monNodes.filter(n => mineIds.has(n.id));
      }
      if (rawWorkerViews) {
        const mineIds = new Set(
          rawWorkerViews.filter(w => w.ownerUsername === user.username).map(w => w.id),
        );
        return monNodes.filter(n => mineIds.has(n.id));
      }
      return [];
    }
    return monNodes;
  }, [monitor?.nodes, onlyMine, user, workerViews, rawWorkerViews]);

  const updateSlots = async (w: WorkerNodeView, nextSlots: number) => {
    setBusyId(w.id);
    setActionError("");
    setNotice("");
    try {
      await apiFetch(`/api/workers/${encodeURIComponent(w.id)}/slots`, {
        method: "PATCH",
        body: JSON.stringify({ configuredSlots: nextSlots }),
      });
      setNotice(`已更新 ${w.nodeName} 槽位数为 ${nextSlots}。`);
      await refreshGrid(true);
    } catch (err) {
      setActionError(err instanceof Error ? err.message : String(err));
      setSlotDrafts(prev => ({ ...prev, [w.id]: String(w.configuredSlots) }));
    } finally {
      setBusyId(null);
    }
  };

  const updateRoles = async (
    w: WorkerNodeView,
    patch: { allowDiagnostic?: boolean; allowAcceptance?: boolean; preferRemoteForDiagnostic?: boolean; enabled?: boolean },
  ) => {
    setBusyId(w.id);
    setActionError("");
    try {
      await apiFetch(`/api/workers/${encodeURIComponent(w.id)}/roles`, {
        method: "PATCH",
        body: JSON.stringify(patch),
      });
      await refreshGrid(true);
    } catch (err) {
      setActionError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusyId(null);
    }
  };

  const provisionWorker = async (w: WorkerNodeView) => {
    setBusyId(w.id);
    setActionError("");
    setNotice("");
    try {
      await apiFetch(`/api/workers/${encodeURIComponent(w.id)}/provision`, {
        method: "POST",
        body: JSON.stringify({ projectId: projectFilter || null }),
      });
      setNotice(`已向节点 ${w.nodeName} 下发工具链预热供给指令。`);
      await refreshGrid(true);
    } catch (err) {
      setActionError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusyId(null);
    }
  };

  const removeWorker = async (w: WorkerNodeView) => {
    const ok = await confirmDialog({
      title: "删除离线算力节点",
      message: `确定删除离线节点 ${w.nodeName} 吗？`,
      confirmLabel: "确认删除",
      danger: true,
    });
    if (!ok) return;
    setBusyId(w.id);
    setActionError("");
    try {
      await apiFetch(`/api/workers/${encodeURIComponent(w.id)}`, { method: "DELETE" });
      setNotice(`已删除节点 ${w.nodeName}。`);
      await refreshGrid(true);
    } catch (err) {
      setActionError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusyId(null);
    }
  };

  const nowSec = monitor?.now || Math.floor(Date.now() / 1000);
  const startSec = nowSec - RANGE_META[range].seconds;
  const bucketSec = monitor?.bucket || 30;
  const onlineCount = displayNodes.filter(n => n.online).length;
  const busySlotsTotal = displayNodes.reduce((s, n) => s + n.busySlots, 0);

  return (
    <section className="vl-main-workspace" aria-label="算力网监控与节点控制">
      <div className="vl-subview-header">
        <div className="vl-subview-title" style={{ minWidth: 0 }}>
          <div
            className="eyebrow"
            style={{ overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap", maxWidth: "100%" }}
          >
            COMPUTE GRID · 在线 {onlineCount}/{displayNodes.length} · 槽位 {busySlotsTotal}/{monitor?.totalSlots ?? 0}
            {monitor && (monitor.queuedAcceptanceCount > 0 || monitor.queuedDiagnosticCount > 0)
              ? ` · 排队 ${monitor.queuedAcceptanceCount}/${monitor.queuedDiagnosticCount}`
              : ""}
          </div>
          <h1>算力网</h1>
        </div>

        <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 8 }}>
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

          {user && (
            <VlCheckbox checked={onlyMine} onChange={setOnlyMine} label="仅我的节点" />
          )}

          {user && (
            <button type="button" className="vl-btn sm primary" onClick={onOpenWorkerBundle}>
              <Download size={13} /> 下载算力节点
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

      {monitorError && <p className="vl-error" style={{ marginBottom: 14 }}>{monitorError}</p>}
      {actionError && <p className="vl-error" style={{ marginBottom: 14 }}>{actionError}</p>}
      {notice && <p className="vl-success" style={{ marginBottom: 14 }}>{notice}</p>}

      {!monitor || (onlyMine && user && !workersSynced && !rawWorkerViews) ? (
        <div className="vl-loading">正在连接算力集群遥测…</div>
      ) : displayNodes.length === 0 ? (
        <div className="vl-loading">{onlyMine ? "暂无归属于您的算力节点。" : "暂无已注册算力节点。"}</div>
      ) : (
        <div className="grid-node-list">
          {displayNodes.map((node: MonitorNode) => {
            const wView = workerById.get(node.id);
            const isManaging = managingNodeId === node.id;

            // Map active jobs onto slot indices (0 .. configuredSlots - 1)
            const jobBySlot = new Map<number, OpsJobRow>();
            const unindexed: OpsJobRow[] = [];
            for (const j of node.activeJobs) {
              if (j.slotIndex != null && j.slotIndex >= 0 && j.slotIndex < node.configuredSlots && !jobBySlot.has(j.slotIndex)) {
                jobBySlot.set(j.slotIndex, j);
              } else {
                unindexed.push(j);
              }
            }
            for (let s = 0; s < node.configuredSlots && unindexed.length > 0; s++) {
              if (!jobBySlot.has(s)) jobBySlot.set(s, unindexed.shift()!);
            }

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

            const statusDot = !node.online ? "dot-offline" : !node.enabled ? "dot-pending" : "dot-online";

            return (
              <article key={node.id} className="grid-node-card">
                {/* Node Header */}
                <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", justifyContent: "space-between", gap: 12 }}>
                  <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 8 }}>
                    <span className={`vl-dot lg ${statusDot}`} />
                    <strong style={{ fontSize: 15.5, letterSpacing: "-0.015em" }}>{node.label || node.nodeName}</strong>
                    {node.label && node.label !== node.nodeName && (
                      <code style={{ fontSize: 12, color: "var(--text-3)" }}>{node.nodeName}</code>
                    )}
                    {node.isBuiltinCentral && <span className="vl-badge">中央内置</span>}
                    {node.allowAcceptance && <span className="vl-badge">正式验收</span>}
                    {node.allowDiagnostic && <span className="vl-badge">诊断</span>}
                    {!node.enabled && <span className="vl-badge">已停用</span>}
                    {wView && projectFilter && (
                      <span className="vl-status-pill">
                        <span className={`vl-dot ${wView.runtimeMatched ? "dot-completed" : "dot-pending"}`} />
                        {wView.runtimeMatched ? "目标项目就绪" : "缺少项目工具链"}
                      </span>
                    )}
                    <span className="mono" style={{ fontSize: 12, color: "var(--text-3)" }}>
                      <Cpu size={12} style={{ verticalAlign: -2, marginRight: 4 }} />
                      {node.capacity.cpus || wView?.cpuCores || "—"} 核
                      {node.ip ? ` · ${node.ip}` : ""}
                    </span>
                  </div>

                  {wView && (wView.canEditSlots || wView.canEditRoles) && (
                    <div style={{ display: "flex", alignItems: "center", gap: 6 }}>
                      <button
                        type="button"
                        className="vl-btn sm"
                        disabled={busyId === wView.id || !wView.online}
                        onClick={() => void provisionWorker(wView)}
                        title="触发 Lean 工具链与 Mathlib 缓存预热"
                      >
                        <DownloadCloud size={13} /> 供给环境
                      </button>
                      <button
                        type="button"
                        className={`vl-btn sm ${isManaging ? "primary" : ""}`}
                        onClick={() => setManagingNodeId(isManaging ? null : node.id)}
                      >
                        <Settings2 size={13} /> 节点配置
                      </button>
                      {!wView.online && !wView.isBuiltinCentral && wView.canEditSlots && (
                        <button
                          type="button"
                          className="icon-button"
                          disabled={busyId === wView.id}
                          onClick={() => void removeWorker(wView)}
                          title="删除离线节点"
                        >
                          <Trash2 size={14} />
                        </button>
                      )}
                    </div>
                  )}
                </div>

                {/* Toolchain Ready / Failed Badges */}
                {wView && (wView.readyEnvs.length > 0 || wView.preparingEnvs.length > 0 || Object.keys(wView.failedEnvs).length > 0) && (
                  <div style={{ display: "flex", flexWrap: "wrap", gap: 6 }}>
                    {wView.readyEnvs.map(env => (
                      <span key={env} className="vl-badge">
                        <span className="vl-dot dot-completed" />
                        {wView.envVersions[env] || env.slice(0, 10)}
                      </span>
                    ))}
                    {wView.preparingEnvs.map(env => (
                      <span key={env} className="vl-badge">
                        <span className="vl-dot dot-pending" />
                        预热中 {wView.envVersions[env] || env.slice(0, 8)}
                      </span>
                    ))}
                    {Object.entries(wView.failedEnvs).map(([env, reason]) => (
                      <span key={env} className="vl-badge" title={reason} style={{ color: "var(--danger-text)", borderColor: "var(--danger-border)" }}>
                        <span className="vl-dot dot-error" />
                        失败 {wView.envVersions[env] || env.slice(0, 8)}
                      </span>
                    ))}
                  </div>
                )}

                {/* Expandable Inline Slot & Role Controls */}
                {isManaging && wView && (
                  <div
                    style={{
                      padding: 14,
                      borderRadius: 16,
                      background: "var(--surface-2)",
                      border: "1px solid var(--border)",
                      display: "flex",
                      flexWrap: "wrap",
                      alignItems: "center",
                      justifyContent: "space-between",
                      gap: 14,
                    }}
                  >
                    <label style={{ display: "inline-flex", alignItems: "center", gap: 8, fontSize: 12.5 }}>
                      <span className="muted">并发槽位 (1–{wView.hardwareMaxSlots})</span>
                      <input
                        type="number"
                        className="vl-input sm grid-slot-input mono"
                        min={1}
                        max={wView.hardwareMaxSlots}
                        disabled={!wView.canEditSlots || busyId === wView.id}
                        value={slotDrafts[wView.id] ?? String(wView.configuredSlots)}
                        onFocus={() => { focusedSlotRef.current = wView.id; }}
                        onChange={e => setSlotDrafts(prev => ({ ...prev, [wView.id]: e.target.value }))}
                        onBlur={() => {
                          focusedSlotRef.current = null;
                          const val = Number((slotDrafts[wView.id] || "").trim());
                          if (Number.isInteger(val) && val >= 1 && val <= wView.hardwareMaxSlots && val !== wView.configuredSlots) {
                            void updateSlots(wView, val);
                          } else {
                            setSlotDrafts(prev => ({ ...prev, [wView.id]: String(wView.configuredSlots) }));
                          }
                        }}
                        onKeyDown={e => { if (e.key === "Enter") e.currentTarget.blur(); }}
                      />
                    </label>

                    <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 14 }}>
                      <VlCheckbox
                        checked={wView.allowDiagnostic}
                        disabled={!wView.canEditRoles || busyId === wView.id}
                        onChange={v => void updateRoles(wView, { allowDiagnostic: v })}
                        label="负责诊断"
                      />
                      <VlCheckbox
                        checked={wView.allowAcceptance}
                        disabled={!wView.canEditRoles || busyId === wView.id}
                        onChange={v => void updateRoles(wView, { allowAcceptance: v })}
                        label="负责正式验收"
                      />
                      <VlCheckbox
                        checked={wView.enabled}
                        disabled={!wView.canEditRoles || busyId === wView.id}
                        onChange={v => void updateRoles(wView, { enabled: v })}
                        label="启用调度"
                      />
                      {wView.isBuiltinCentral && (
                        <VlCheckbox
                          checked={wView.preferRemoteForDiagnostic}
                          disabled={!wView.canEditRoles || busyId === wView.id}
                          onChange={v => void updateRoles(wView, { preferRemoteForDiagnostic: v })}
                          label="普通诊断优先远程"
                        />
                      )}
                    </div>
                  </div>
                )}

                {/* UNIFORM FIXED-WIDTH [● slot #N] CAPSULES (Zero card codes / Zero "空闲" text!) */}
                <div className="slot-matrix" aria-label={`${node.nodeName} 槽位矩阵`}>
                  {Array.from({ length: Math.max(1, node.configuredSlots) }, (_, idx) => {
                    const job = jobBySlot.get(idx);
                    const slotLabel = `slot #${idx + 1}`;
                    if (job) {
                      const dotCls = job.kind === "ACCEPTANCE" ? "dot-pending" : "dot-active";
                      const phaseText = JOB_PHASE_LABELS[job.phase] || job.phase;
                      return (
                        <button
                          key={idx}
                          type="button"
                          className="slot-capsule busy"
                          title={`${job.projectId}:${job.cardCode} · ${job.kind} (${phaseText}) · 点击查看全宽日志`}
                          onClick={() => onOpenJobLog(job.id)}
                        >
                          <span className={`vl-dot ${dotCls}`} />
                          <span>{slotLabel}</span>
                        </button>
                      );
                    }
                    return (
                      <span key={idx} className="slot-capsule" title={`${slotLabel} · 空闲`}>
                        <span className="vl-dot dot-blocked" style={{ opacity: 0.42 }} />
                        <span>{slotLabel}</span>
                      </span>
                    );
                  })}
                </div>

                {/* 4-Dimension Independent Telemetry Curves: CPU / Memory / Disk / Network RX+TX */}
                <div className="grid-metrics-4">
                  <MetricCurveCard
                    title="CPU"
                    valueLabel={isNum(node.current.cpu) ? `${node.current.cpu.toFixed(1)}%` : "—"}
                    subLabel={`${node.capacity.cpus || "—"} 逻辑核`}
                    points={node.history}
                    primaryKey="cpu"
                    primaryColor="#3B82F6"
                    ymax={100}
                    start={startSec}
                    end={nowSec}
                    bucket={bucketSec}
                    formatVal={v => (isNum(v) ? `${v.toFixed(1)}%` : "—")}
                  />
                  <MetricCurveCard
                    title="内存"
                    valueLabel={isNum(node.current.memory) ? `${node.current.memory.toFixed(1)}%` : "—"}
                    subLabel={memDetail}
                    points={node.history}
                    primaryKey="memory"
                    primaryColor="#F59E0B"
                    ymax={100}
                    start={startSec}
                    end={nowSec}
                    bucket={bucketSec}
                    formatVal={v => (isNum(v) ? `${v.toFixed(1)}%` : "—")}
                  />
                  <MetricCurveCard
                    title="磁盘"
                    valueLabel={isNum(node.current.disk) ? `${node.current.disk.toFixed(1)}%` : "—"}
                    subLabel={diskDetail}
                    points={node.history}
                    primaryKey="disk"
                    primaryColor="#10B981"
                    ymax={100}
                    start={startSec}
                    end={nowSec}
                    bucket={bucketSec}
                    formatVal={v => (isNum(v) ? `${v.toFixed(1)}%` : "—")}
                  />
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
    </section>
  );
}
