import { useCallback, useEffect, useMemo, useRef, useState, type FormEvent, type PointerEvent as ReactPointerEvent } from "react";
import {
  Cpu,
  Download,
  DownloadCloud,
  Monitor,
  RefreshCw,
  Settings2,
  Trash2,
  User,
} from "lucide-react";
import { ApiError, apiFetch } from "../api";
import { confirmDialog } from "../DialogHost";
import { JOB_PHASE_LABELS } from "../domain";
import { clockTime, errorMessage, formatBytes } from "../format";
import { SlidingTabs, VlCheckbox, VlSelect } from "../FormControls";
import { Modal } from "../Modal";
import type {
  MonitorNode,
  MonitorPoint,
  MonitorSnapshot,
  ProjectSummary,
  UserProfile,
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
  onOpenJobDetail: (jobId: string) => void;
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

  const p1 = useMemo(
    () => buildPolyline(points, primaryKey, start, end, bucket, w, h, ymax),
    [points, primaryKey, start, end, bucket, ymax],
  );
  const p2 = useMemo(
    () => (secondaryKey ? buildPolyline(points, secondaryKey, start, end, bucket, w, h, ymax) : null),
    [points, secondaryKey, start, end, bucket, ymax],
  );

  const onMove = (e: ReactPointerEvent<SVGSVGElement>) => {
    const timed = points.filter((p): p is MonitorPoint & { t: number } => p.t != null);
    if (!timed.length) return;
    const rect = e.currentTarget.getBoundingClientRect();
    const frac = Math.max(0, Math.min(1, (e.clientX - rect.left) / Math.max(1, rect.width)));
    const targetT = start + frac * (end - start);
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

  const hoverX = hoverPt?.t != null ? ((hoverPt.t - start) / Math.max(1, end - start)) * w : null;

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

type NodeConfigDraft = {
  configuredSlots: string;
  enabled: boolean;
  allowDiagnostic: boolean;
  allowAcceptance: boolean;
  preferRemoteForDiagnostic: boolean;
  allowAgentSandbox: boolean;
  agentSandboxSlots: string;
  agentSandboxMemoryMb: string;
  agentSandboxCpuCores: string;
  agentSandboxPidsLimit: string;
};

const SANDBOX_NUM_FIELDS = [
  { key: "agentSandboxSlots", label: "并发沙箱槽位 (1–32)", min: 1, max: 32, step: 1, int: true, err: "并发沙箱槽位必须为 1–32 的整数" },
  { key: "agentSandboxMemoryMb", label: "单容器内存上限 (MiB)", min: 256, max: 32768, step: 128, int: true, err: "单容器内存上限必须为 256–32768 MiB 的整数" },
  { key: "agentSandboxCpuCores", label: "单容器 CPU 上限 (核)", min: 0.25, max: 32, step: 0.25, int: false, err: "单容器 CPU 上限必须在 0.25–32 核之间" },
  { key: "agentSandboxPidsLimit", label: "单容器进程上限 (pids)", min: 64, max: 4096, step: 32, int: true, err: "单容器进程上限必须为 64–4096 的整数" },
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
  const [onlyMine, setOnlyMine] = useState(false);
  const [managingNodeId, setManagingNodeId] = useState<string | null>(null);
  const [draft, setDraft] = useState<NodeConfigDraft | null>(null);
  const [modalError, setModalError] = useState("");
  const [busyId, setBusyId] = useState<string | null>(null);
  const [notice, setNotice] = useState("");
  const [actionError, setActionError] = useState("");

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

  const displayNodes = useMemo(() => {
    const monNodes = monitor?.nodes || [];
    if (onlyMine && user) {
      return monNodes.filter(n => !n.isBuiltinCentral && n.ownerUsername === user.username);
    }
    return monNodes;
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
      allowDiagnostic: node.allowDiagnostic,
      allowAcceptance: node.allowAcceptance,
      preferRemoteForDiagnostic: node.preferRemoteForDiagnostic,
      allowAgentSandbox: node.allowAgentSandbox,
      agentSandboxSlots: String(node.agentSandboxSlots),
      agentSandboxMemoryMb: String(node.agentSandboxMemoryMb),
      agentSandboxCpuCores: String(node.agentSandboxCpuCores),
      agentSandboxPidsLimit: String(node.agentSandboxPidsLimit),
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
    setActionError("");
    if (opts?.successMsg !== undefined) setNotice("");
    try {
      await work();
      if (opts?.successMsg) setNotice(opts.successMsg);
      await refreshGrid(true);
      return true;
    } catch (err) {
      const msg = errorMessage(err);
      if (opts?.onError) opts.onError(msg);
      else setActionError(msg);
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
    if (managingNode.canEditSlots) {
      const slots = Number(draft.configuredSlots.trim());
      if (!Number.isInteger(slots) || slots < 1 || slots > managingNode.hardwareMaxSlots) {
        setModalError(`Lean 作业并发槽位必须为 1–${managingNode.hardwareMaxSlots} 的整数`);
        return;
      }
      patch.configuredSlots = slots;
    }
    if (managingNode.canEditRoles) {
      patch.enabled = draft.enabled;
      patch.allowDiagnostic = draft.allowDiagnostic;
      patch.allowAcceptance = draft.allowAcceptance;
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

  const provisionWorker = (w: MonitorNode) =>
    runWorkerAction(
      w.id,
      () =>
        apiFetch(`/api/workers/${encodeURIComponent(w.id)}/provision`, {
          method: "POST",
          body: JSON.stringify({ projectId: projectFilter || null }),
        }),
      { successMsg: `已向节点 ${w.nodeName} 下发工具链预热供给指令。` },
    );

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

      {!monitor ? (
        <div className="vl-loading">正在连接算力集群遥测…</div>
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
                    {projectFilter && (
                      <span className="vl-status-pill">
                        <span className={`vl-dot ${node.runtimeMatched ? "dot-completed" : "dot-pending"}`} />
                        {node.runtimeMatched ? "目标项目就绪" : "缺少项目工具链"}
                      </span>
                    )}
                    {node.osPlatform && (
                      <span className="mono" style={{ fontSize: 12, color: "var(--text-3)" }} title="操作系统与架构">
                        <Monitor size={12} style={{ verticalAlign: -2, marginRight: 4 }} />
                        {node.osPlatform}
                      </span>
                    )}
                    {!node.isBuiltinCentral && (node.ownerDisplayName || node.ownerUsername) && (
                      <span
                        style={{ fontSize: 12, color: "var(--text-3)" }}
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
                    <span className="mono" style={{ fontSize: 12, color: "var(--text-3)" }}>
                      <Cpu size={12} style={{ verticalAlign: -2, marginRight: 4 }} />
                      {node.capacity.cpus || "—"} 核
                      {node.ip ? ` · ${node.ip}` : ""}
                    </span>
                    {node.allowAgentSandbox ? (
                      node.sandbox?.backend === "DOCKER" ? (
                        <span
                          className={`vl-badge ${node.sandbox.imageReady ? "tone-ok" : "tone-warn"}`}
                          title={`内置 Agent 云电脑沙箱 · 单容器配额：${node.agentSandboxMemoryMb} MiB / ${node.agentSandboxCpuCores} 核 / ${node.agentSandboxPidsLimit} pids`}
                        >
                          云电脑沙箱 {node.sandbox.activeSandboxIds.length}/{node.agentSandboxSlots} 槽
                          {!node.sandbox.imageReady ? " · 镜像构建中" : ""}
                        </span>
                      ) : (
                        <span className="vl-badge tone-danger" title="已开启云电脑沙箱，但本节点未检测到可用 Docker">云电脑沙箱（无 Docker）</span>
                      )
                    ) : node.sandbox?.backend === "DOCKER" ? (
                      <span className="vl-badge tone-muted" title="节点已安装 Docker，可在节点配置中一键开启云电脑沙箱">Docker 可用（未启沙箱）</span>
                    ) : null}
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
                        <DownloadCloud size={13} /> 供给环境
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

                {/* Concurrency slot capsules: active jobs with kind + card code, collapsed idle count */}
                <div className="slot-matrix" aria-label={`${node.nodeName} 并发槽位`}>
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
                  {idleSlots > 0 && (
                    <span
                      className="slot-capsule"
                      title={`${idleSlots} 个空闲并发槽`}
                    >
                      <span className="vl-dot dot-blocked" style={{ opacity: 0.42 }} />
                      <span>{idleSlots > 1 ? `空闲 ×${idleSlots}` : "空闲"}</span>
                    </span>
                  )}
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
        title={managingNode ? `节点配置 · ${managingNode.nodeName}` : "节点配置"}
        ariaLabel="节点配置"
        onClose={closeConfigModal}
      >
        {managingNode && draft && (
          <form className="vl-form" onSubmit={handleSaveNodeConfig}>
            <div className="vl-dep-box">
              <div className="vl-dep-head">
                <strong>Lean 计算与调度</strong>
                <span className="muted mono" style={{ fontSize: 12 }}>
                  {managingNode.capacity.cpus || "—"} 核 · {managingNode.osPlatform || "未知系统"}
                </span>
              </div>
              <label>
                <span>Lean 作业并发槽位 (1–{managingNode.hardwareMaxSlots})</span>
                <input
                  type="number"
                  min={1}
                  max={managingNode.hardwareMaxSlots}
                  disabled={!managingNode.canEditSlots || busyId === managingNode.id}
                  value={draft.configuredSlots}
                  onChange={e => setDraft(d => (d ? { ...d, configuredSlots: e.target.value } : d))}
                />
                <span className="vl-dep-hint">同时执行的 Lean 诊断与正式验收作业数上限（单槽内存按总内存静态均分）。</span>
              </label>
              <div style={{ display: "flex", flexDirection: "column", gap: 8, marginTop: 4 }}>
                {([
                  ["enabled", "启用节点调度"],
                  ["allowDiagnostic", "承担 Lean 诊断任务 (LEAN / CHECK)"],
                  ["allowAcceptance", "承担正式验收、拆卡与终检（受信任节点）"],
                  ...(managingNode.isBuiltinCentral ? [["preferRemoteForDiagnostic", "普通诊断优先派发至远程算力节点"] as const] : []),
                ] as const).map(([key, label]) => (
                  <VlCheckbox key={key} checked={draft[key]} disabled={!managingNode.canEditRoles || busyId === managingNode.id} onChange={v => setDraft(d => (d ? { ...d, [key]: v } : d))} label={label} />
                ))}
              </div>
            </div>

            {managingNode.canEditRoles && (
              <div className="vl-dep-box">
                <div className="vl-dep-head">
                  <VlCheckbox checked={draft.allowAgentSandbox} disabled={busyId === managingNode.id} onChange={v => setDraft(d => (d ? { ...d, allowAgentSandbox: v } : d))} label="启用内置 Agent 云电脑沙箱 (Docker)" />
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
                            <input type="number" min={f.min} max={f.max} step={f.step} disabled={busyId === managingNode.id} value={draft[f.key]} onChange={e => setDraft(d => (d ? { ...d, [f.key]: e.target.value } : d))} />
                          </label>
                        ))}
                      </div>
                    ))}
                    <p className="vl-dep-hint" style={{ margin: 0 }}>保存后配置即时下发至节点，后续新建的云电脑沙箱容器立即按新配额生效。</p>
                  </>
                )}
              </div>
            )}

            {modalError && <p className="vl-error" role="alert">{modalError}</p>}
            <div className="vl-form-actions">
              <button type="button" className="vl-btn" onClick={closeConfigModal} disabled={busyId === managingNode.id}>取消</button>
              <button type="submit" className="vl-btn primary" disabled={busyId === managingNode.id}>
                {busyId === managingNode.id ? "保存中…" : "保存配置"}
              </button>
            </div>
          </form>
        )}
      </Modal>
    </section>
  );
}
