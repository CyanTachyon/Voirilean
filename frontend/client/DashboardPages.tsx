import { useMemo, useState, type PointerEvent as ReactPointerEvent } from "react";
import { XCircle } from "lucide-react";
import { apiFetch } from "./api";
import type { ActiveClaimRow, MonitorNode, MonitorPoint, MonitorSnapshot, OpsJobRow, UserProfile } from "./schema";
import { JOB_PHASE_PROGRESS, JOB_STATE_LABELS } from "./domain";
import { clockTime, formatBytes } from "./format";
import { replaceQueryParams, type Page } from "./navigation";
import { useSseResource } from "./useSseEvents";

const MONITOR_EVENTS = ["jobs_changed", "workers_changed"] as const;

const ranges = {
  "1h": ["1 小时", 3600],
  "5h": ["5 小时", 18000],
  "1d": ["1 天", 86400],
  "3d": ["3 天", 259200],
} as const;
type Range = keyof typeof ranges;
type Field = "cpu" | "memory" | "disk";
type SeriesKey = Field | "rx" | "tx";
const fields: readonly (readonly [Field, string])[] = [
  ["cpu", "CPU 使用率"],
  ["memory", "内存使用率"],
  ["disk", "磁盘使用率"],
];
const valid = (v: unknown): v is number => typeof v === "number" && Number.isFinite(v);
const fmtNum = (v: unknown, digits = 1) => valid(v) ? v.toLocaleString("zh-CN", { maximumFractionDigits: digits }) : "—";
const fmtPct = (v: unknown) => !valid(v) ? "—" : fmtNum(v, 2) + "%";
const fmtRate = (v: unknown) => valid(v) ? `${formatBytes(v, true)}/s` : "—";
const fieldColor: Record<SeriesKey, string> = {
  cpu: "#82d3b2",
  memory: "#88b9ef",
  disk: "#ffc478",
  rx: "#78b4ff",
  tx: "#4ad295",
};
const seriesNames: Record<Field, string> = { cpu: "CPU", memory: "内存", disk: "磁盘" };

function geometry(
  points: MonitorPoint[],
  key: SeriesKey,
  start: number,
  end: number,
  bucket: number,
  w: number,
  h: number,
  ymax = 100,
) {
  const safeMax = ymax > 0 ? ymax : 1;
  const x = (t: number) => (t - start) / (end - start) * w;
  const y = (v: number) => h * (1 - Math.max(0, Math.min(safeMax, v)) / safeMax);
  let path = "";
  let previous: number | null = null;
  const isolated: { t: number; v: number }[] = [];
  let lone: { t: number; v: number } | null = null;
  let length = 0;
  for (const p of points) {
    const v = p[key];
    if (p.t < start || p.t > end || !valid(v)) {
      if (length === 1 && lone) isolated.push(lone);
      previous = null;
      length = 0;
      continue;
    }
    const connected = previous !== null && p.t - previous <= bucket * 1.6;
    if (!connected) {
      if (length === 1 && lone) isolated.push(lone);
      length = 0;
      lone = { t: p.t, v };
    }
    path += (connected ? "L" : "M") + x(p.t).toFixed(1) + "," + y(v).toFixed(1);
    previous = p.t;
    length++;
  }
  if (length === 1 && lone) isolated.push(lone);
  const stroke = fieldColor[key];
  return (
    <g stroke={stroke}>
      <path d={path} fill="none" strokeWidth={1.8} vectorEffect="non-scaling-stroke" />
      {isolated.map(p => <circle key={p.t} cx={x(p.t)} cy={y(p.v)} r={1.9} fill={stroke} />)}
    </g>
  );
}

function Trend({ points, field, view, mini = false }: { points: MonitorPoint[]; field: Field; view: MonitorSnapshot; mini?: boolean }) {
  const [cursor, setCursor] = useState<number | null>(null);
  const end = view.now;
  const start = end - ranges[view.range][1];
  const w = mini ? 220 : 390;
  const h = mini ? 28 : 105;
  const series = useMemo(() => geometry(points, field, start, end, view.bucket, w, h), [points, field, start, end, view.bucket, w, h]);
  if (mini) return <svg className="host-spark" viewBox="0 0 220 28" preserveAspectRatio="none" aria-hidden="true">{series}</svg>;
  const item = cursor != null && points.length ? points.reduce((a, b) => Math.abs(a.t - cursor) < Math.abs(b.t - cursor) ? a : b) : undefined;
  const chosen = item && cursor != null && Math.abs(item.t - cursor) <= view.bucket * 1.6 ? item : undefined;
  const timeLabel = (t: number) => new Date(t * 1000).toLocaleString("zh-CN", { ...(ranges[view.range][1] >= 86400 ? { day: "2-digit" as const } : {}), hour: "2-digit", minute: "2-digit", hour12: false });
  const ticks = [0, 0.5, 1];
  const updateCursorFromPointer = (e: ReactPointerEvent<SVGSVGElement>) => {
    const m = e.currentTarget.getScreenCTM();
    if (!m) return;
    const pos = new DOMPoint(e.clientX, e.clientY).matrixTransform(m.inverse());
    setCursor(pos.x >= 62 && pos.x <= 452 ? start + (pos.x - 62) / w * (end - start) : null);
  };
  return (
    <div className="host-trend">
      <svg
        className="plot-focus"
        viewBox="0 0 461 145"
        tabIndex={0}
        role="img"
        aria-label={seriesNames[field] + "历史折线图，可点击或用左右键查看采样"}
        onPointerMove={e => { if (e.pointerType === "mouse") updateCursorFromPointer(e); }}
        onPointerDown={updateCursorFromPointer}
        onPointerLeave={e => { if (e.pointerType === "mouse") setCursor(null); }}
        onBlur={() => setCursor(null)}
        onFocus={() => setCursor(points.at(-1)?.t ?? null)}
        onKeyDown={e => {
          if (e.key === "ArrowLeft" || e.key === "ArrowRight") {
            e.preventDefault();
            setCursor(Math.max(start, Math.min(end, (chosen?.t ?? cursor ?? end) + (e.key === "ArrowLeft" ? -1 : 1) * view.bucket)));
          }
        }}
      >
        <g transform="translate(62 10)">
          {ticks.map(f => (
            <g key={f}>
              <line x1={0} x2={w} y1={h * f} y2={h * f} />
              <text x={-7} y={h * f + 4} textAnchor="end">{fmtPct(100 * (1 - f))}</text>
            </g>
          ))}
          {series}
          {ticks.map(f => <text key={f} x={w * f} y={h + 20} textAnchor={f === 0 ? "start" : f === 1 ? "end" : "middle"}>{timeLabel(start + (end - start) * f)}</text>)}
          {chosen && <line className="crosshair" x1={(chosen.t - start) / (end - start) * w} x2={(chosen.t - start) / (end - start) * w} y1={0} y2={h} />}
        </g>
      </svg>
      <div className="trend-readout">
        {chosen
          ? <>{clockTime(chosen.t)} · {seriesNames[field]} {fmtPct(chosen[field])}</>
          : <span style={{ color: fieldColor[field] }}>{seriesNames[field]}</span>}
        {!points.some(p => valid(p[field])) && " · 等待采样"}
      </div>
    </div>
  );
}

function NetworkTrend({ points, view, mini = false }: { points: MonitorPoint[]; view: MonitorSnapshot; mini?: boolean }) {
  const [cursor, setCursor] = useState<number | null>(null);
  const end = view.now;
  const start = end - ranges[view.range][1];
  const w = mini ? 220 : 390;
  const h = mini ? 28 : 105;
  const ymax = useMemo(() => {
    let peak = 0;
    for (const p of points) {
      if (p.t < start || p.t > end) continue;
      if (valid(p.rx) && p.rx > peak) peak = p.rx;
      if (valid(p.tx) && p.tx > peak) peak = p.tx;
    }
    return Math.max(1024, peak * 1.12);
  }, [points, start, end]);
  const rxSeries = useMemo(() => geometry(points, "rx", start, end, view.bucket, w, h, ymax), [points, start, end, view.bucket, w, h, ymax]);
  const txSeries = useMemo(() => geometry(points, "tx", start, end, view.bucket, w, h, ymax), [points, start, end, view.bucket, w, h, ymax]);
  if (mini) {
    return (
      <svg className="host-spark" viewBox="0 0 220 28" preserveAspectRatio="none" aria-hidden="true">
        {rxSeries}
        {txSeries}
      </svg>
    );
  }
  const item = cursor != null && points.length ? points.reduce((a, b) => Math.abs(a.t - cursor) < Math.abs(b.t - cursor) ? a : b) : undefined;
  const chosen = item && cursor != null && Math.abs(item.t - cursor) <= view.bucket * 1.6 ? item : undefined;
  const timeLabel = (t: number) => new Date(t * 1000).toLocaleString("zh-CN", { ...(ranges[view.range][1] >= 86400 ? { day: "2-digit" as const } : {}), hour: "2-digit", minute: "2-digit", hour12: false });
  const ticks = [0, 0.5, 1];
  const hasAny = points.some(p => valid(p.rx) || valid(p.tx));
  const updateCursorFromPointer = (e: ReactPointerEvent<SVGSVGElement>) => {
    const m = e.currentTarget.getScreenCTM();
    if (!m) return;
    const pos = new DOMPoint(e.clientX, e.clientY).matrixTransform(m.inverse());
    setCursor(pos.x >= 62 && pos.x <= 452 ? start + (pos.x - 62) / w * (end - start) : null);
  };
  return (
    <div className="host-trend">
      <svg
        className="plot-focus"
        viewBox="0 0 461 145"
        tabIndex={0}
        role="img"
        aria-label="网络流量历史折线图，可点击或用左右键查看采样"
        onPointerMove={e => { if (e.pointerType === "mouse") updateCursorFromPointer(e); }}
        onPointerDown={updateCursorFromPointer}
        onPointerLeave={e => { if (e.pointerType === "mouse") setCursor(null); }}
        onBlur={() => setCursor(null)}
        onFocus={() => setCursor(points.at(-1)?.t ?? null)}
        onKeyDown={e => {
          if (e.key === "ArrowLeft" || e.key === "ArrowRight") {
            e.preventDefault();
            setCursor(Math.max(start, Math.min(end, (chosen?.t ?? cursor ?? end) + (e.key === "ArrowLeft" ? -1 : 1) * view.bucket)));
          }
        }}
      >
        <g transform="translate(62 10)">
          {ticks.map(f => (
            <g key={f}>
              <line x1={0} x2={w} y1={h * f} y2={h * f} />
              <text x={-7} y={h * f + 4} textAnchor="end">{fmtRate(ymax * (1 - f))}</text>
            </g>
          ))}
          {rxSeries}
          {txSeries}
          {ticks.map(f => <text key={f} x={w * f} y={h + 20} textAnchor={f === 0 ? "start" : f === 1 ? "end" : "middle"}>{timeLabel(start + (end - start) * f)}</text>)}
          {chosen && <line className="crosshair" x1={(chosen.t - start) / (end - start) * w} x2={(chosen.t - start) / (end - start) * w} y1={0} y2={h} />}
        </g>
      </svg>
      <div className="trend-readout">
        {chosen ? (
          <>
            {clockTime(chosen.t)} ·{" "}
            <span style={{ color: fieldColor.rx }}>↓ 入站 {fmtRate(chosen.rx)}</span> ·{" "}
            <span style={{ color: fieldColor.tx }}>↑ 出站 {fmtRate(chosen.tx)}</span>
          </>
        ) : (
          <span className="trend-legend">
            <span style={{ color: fieldColor.rx }}>↓ 入站</span>
            <span style={{ color: fieldColor.tx }}>↑ 出站</span>
          </span>
        )}
        {!hasAny && " · 等待流量采样"}
      </div>
    </div>
  );
}

function NetworkTotalsStrip({ node, range }: { node: MonitorNode; range: Range }) {
  const totals = node.networkTotals;
  const available = Boolean(totals && valid(totals.totalBytes));
  const partial = Boolean(totals && totals.coveredSeconds < totals.periodSeconds * 0.85);
  const coveredText = totals
    ? totals.coveredSeconds >= 3600
      ? `${(totals.coveredSeconds / 3600).toFixed(1)} 小时`
      : `${Math.max(1, Math.floor(totals.coveredSeconds / 60))} 分钟`
    : "";
  return (
    <div className="network-totals">
      <div className="network-totals-head">
        <span>所选 {ranges[range][0]} 累计</span>
        <small>{!available ? "等待流量采样" : partial ? `已覆盖 ${coveredText} · 采样累计` : "采样累计"}</small>
      </div>
      <div className="network-totals-grid">
        <span><small>合计</small><strong>{available ? formatBytes(totals!.totalBytes, true) : "—"}</strong></span>
        <span><small>↓ 入站</small><strong>{available ? formatBytes(totals!.rxBytes, true) : "—"}</strong></span>
        <span><small>↑ 出站</small><strong>{available ? formatBytes(totals!.txBytes, true) : "—"}</strong></span>
      </div>
    </div>
  );
}

function JobCard({
  job,
  history = false,
  selected,
  onSelect,
  canCancel,
  busyJobId,
  onCancel,
}: {
  job: OpsJobRow;
  history?: boolean;
  selected: string | null;
  onSelect?: (cardCode: string, projectId?: string) => void;
  canCancel?: (job: OpsJobRow) => boolean;
  busyJobId?: string | null;
  onCancel?: (job: OpsJobRow) => void;
}) {
  const chosen = !!selected && job.id === selected;
  const [pct, phaseLabel] = JOB_PHASE_PROGRESS[job.phase] || [50, JOB_STATE_LABELS[job.state] || job.state];
  const owner = job.ownerDisplayName || job.ownerUsername || "未记录";
  const label = job.kind === "ACCEPTANCE"
    ? (job.state === "running" ? phaseLabel : `验收 · ${JOB_STATE_LABELS[job.state] || job.state}`)
    : `${job.kind} · ${JOB_STATE_LABELS[job.state] || job.state}`;
  const showCancel = !history && !!onCancel && !!canCancel?.(job) &&
    (job.state === "queued" || job.state === "dispatching" || job.state === "running");

  return (
    <article className={"compute-card monitor-job" + (chosen ? " chosen" : "")}>
      <header>
        <button type="button" className="task-key" onClick={() => onSelect?.(job.cardCode, job.projectId)}>
          {job.projectId}:{job.cardCode}
        </button>
        <span className="compute-state" data-state={job.state}>{label}</span>
      </header>
      <p className="claim-subject" title={job.cardTitle}>{job.cardTitle}</p>
      <div className="compute-meta">
        <small>持有者 · {owner}</small>
        {showCancel && (
          <button
            type="button"
            className="vl-btn danger-inline"
            disabled={busyJobId === job.id}
            onClick={() => onCancel(job)}
          >
            <XCircle size={12} /> {busyJobId === job.id ? "取消中…" : "取消作业"}
          </button>
        )}
      </div>
      {!history && (
        <div className="stage-progress">
          <div><span>{phaseLabel}</span><span>约 {pct}%</span></div>
          <progress max={100} value={pct} aria-label="按流程阶段估算的进度" />
        </div>
      )}
      {job.targetPath && <p className="compute-subject" title={job.targetPath}>{job.targetPath}</p>}
      <details className="request-detail" open={chosen || undefined}>
        <summary>任务详情</summary>
        <div>
          <p>作业 <code>{job.id}</code></p>
          <p>
            尝试 #{job.attempt}
            {job.slotIndex != null ? ` · 槽位 ${job.slotIndex}` : ""}
            {job.exitCode != null ? ` · 退出码 ${job.exitCode}` : ""}
          </p>
          {job.publishedRevisionSeq != null && <p>修订 <code>Rev #{job.publishedRevisionSeq}</code></p>}
          {job.failureReason && <p>{job.failureReason}</p>}
          {job.logExcerpt && <pre>{job.logExcerpt.slice(-400)}</pre>}
        </div>
      </details>
    </article>
  );
}

function ClaimOnlyCard({
  claim,
  onSelect,
}: {
  claim: ActiveClaimRow;
  onSelect?: (cardCode: string, projectId?: string) => void;
}) {
  const stateLabel = claim.state === "review" ? "正式验收排队中" : "实现与证明中";
  return (
    <article className="compute-card monitor-job">
      <header>
        <button type="button" className="task-key" onClick={() => onSelect?.(claim.cardCode, claim.projectId)}>
          {claim.projectId}:{claim.cardCode}
        </button>
        <span className="compute-state" data-state={claim.state}>{stateLabel}</span>
      </header>
      <p className="claim-subject" title={claim.cardTitle}>{claim.cardTitle}</p>
      <small>持有者 · {claim.ownerDisplayName || claim.ownerUsername}</small>
    </article>
  );
}

function chooseRange(): Range {
  const r = new URLSearchParams(location.search).get("range");
  return r && Object.hasOwn(ranges, r) ? (r as Range) : "1h";
}

function metricFoot(key: Field, n: MonitorNode, stale: boolean) {
  if (stale) return "最后在线 " + clockTime(n.lastSeenAt);
  const c = n.capacity;
  if (key === "cpu") return `${fmtNum(c.cpus, 0)} 个逻辑核心 · ${n.busySlots}/${n.configuredSlots} 槽位`;
  if (key === "memory") return `${formatBytes(c.memoryTotal - c.memoryAvailable, true)} / ${formatBytes(c.memoryTotal, true)}`;
  return `${formatBytes(c.diskUsed, true)} / ${formatBytes(c.diskTotal, true)}`;
}

export function ServerMonitor({
  user,
  authVersion = 0,
  onSelect,
  onNavigate,
}: {
  user?: UserProfile | null;
  authVersion?: number;
  onSelect?: (cardCode: string, projectId?: string) => void;
  onNavigate?: (page: Page, params?: Record<string, string>) => void;
}) {
  const [range, setRange] = useState<Range>(chooseRange);
  const [selected, setSelected] = useState(() => new URLSearchParams(location.search).get("server") || "");
  const [busyJob, setBusyJob] = useState<string | null>(null);
  const [actionNotice, setActionNotice] = useState("");
  const [actionError, setActionError] = useState("");
  const { data: view, error, busy, refresh } = useSseResource<MonitorSnapshot>({
    url: "/api/monitor?range=" + range,
    events: MONITOR_EVENTS,
    authVersion,
    pollMs: 15_000,
    errorMessage: "监控数据暂时无法更新，15 秒后重试。上次取得的历史曲线仍可查看。",
    validate: next => next.range === range && Array.isArray(next.nodes),
  });
  const failed = Boolean(error);

  const isAdmin = user?.permission === "ADMIN";
  const canCancelJob = (job: OpsJobRow) => isAdmin || (!!user && !!job.ownerUsername && job.ownerUsername === user.username);
  const cancelJob = async (job: OpsJobRow) => {
    const label = `${job.projectId}:${job.cardCode} (${job.kind} / ${job.id.slice(0, 8)})`;
    const extraHint = job.kind === "ACCEPTANCE"
      ? "取消后会话将从验收状态退回 ACTIVE（保留已有修改），可继续编辑或重新提交。"
      : "这将立即终止该编译/诊断作业并释放计算槽位，保留当前会话与已有修改。";
    const reason = window.prompt(
      `确定取消进行中的作业 ${label} 吗？\n${extraHint}\n\n请输入取消原因：`,
      "在服务器监控页面手动取消",
    );
    if (reason === null) return;
    setBusyJob(job.id);
    setActionError("");
    setActionNotice("");
    try {
      await apiFetch(`/api/jobs/${encodeURIComponent(job.id)}/cancel`, {
        method: "POST",
        body: JSON.stringify({ reason: reason.trim() || "在服务器监控页面手动取消" }),
      });
      setActionNotice(`已取消作业 ${job.id.slice(0, 8)}（${job.projectId}:${job.cardCode} · ${job.kind}）。`);
      await refresh(true);
    } catch (err) {
      setActionError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusyJob(null);
    }
  };

  const shown = view ?? null;
  const serverNow = shown?.now ?? Math.floor(Date.now() / 1000);
  const stale = (n: MonitorNode) => failed || !n.online || !valid(n.lastSeenAt) || serverNow - (n.lastSeenAt as number) > 45;
  const node = shown?.nodes.find(n => n.id === selected)
    || shown?.nodes.find(n => n.isBuiltinCentral)
    || shown?.nodes[0];
  const selectedJob = new URLSearchParams(location.search).get("job");

  return (
    <section className="page-sheet server-page">
      <header className="page-heading">
        <div>
          <h1>服务器监控</h1>
          <p className="measure-time">{shown ? clockTime(shown.now) + " 更新 · 实时事件 + 15 秒遥测" : "正在读取监控记录…"}</p>
        </div>
        <div className="server-controls">
          <div className="segment" role="group" aria-label="历史时间范围">
            {(Object.keys(ranges) as Range[]).map(key => (
              <button key={key} aria-pressed={key === range} onClick={() => { replaceQueryParams({ view: "servers", range: key }); setRange(key); }}>
                {ranges[key][0]}
              </button>
            ))}
          </div>
          <button className="monitor-action" disabled={busy} onClick={() => void refresh(true)}>{busy ? "刷新中" : "刷新"}</button>
        </div>
      </header>
      {failed && <p className="notice" role="status">{error || "监控数据暂时无法更新，15 秒后重试。"}</p>}
      {actionError && <p className="notice" role="status">{actionError}</p>}
      {actionNotice && <p className="vl-success" role="status">{actionNotice}</p>}
      {shown && (
        <>
          <h2>服务器 <small>{shown.nodes.filter(n => !stale(n)).length} 台在线 / {shown.nodes.filter(n => n.enabled).length} 台已启用</small></h2>
          <div className="host-list">
            {shown.nodes.map(n => {
              const aged = stale(n);
              const v = n.current || {};
              const roleLabel = !n.enabled
                ? "已停用"
                : aged
                  ? "无新采样"
                  : n.allowAcceptance && n.allowDiagnostic
                    ? "在线 · 验收+诊断"
                    : n.allowAcceptance
                      ? "在线 · 正式验收"
                      : n.allowDiagnostic
                        ? "在线 · 诊断"
                        : "在线 · 待命";
              return (
                <button
                  key={n.id}
                  aria-pressed={n.id === node?.id}
                  className="host-choice"
                  onClick={() => { setSelected(n.id); replaceQueryParams({ view: "servers", server: n.id, job: null }); }}
                >
                  <span className="host-title">
                    <strong>{n.label}</strong>
                    <span className="compute-state" data-state={!n.enabled ? "disabled" : aged ? "offline" : "online"}>{roleLabel}</span>
                  </span>
                  <small>{n.ip || (n.isBuiltinCentral ? "内置中央" : "远程节点")}{n.ip && n.isBuiltinCentral ? " · 内置中央" : ""}</small>
                  <span className="host-mini">
                    {fields.map(([k, title]) => (
                      <span key={k}>
                        <small>{title.replace("使用率", "")}</small>
                        <strong>{fmtPct(aged ? null : v[k])}</strong>
                      </span>
                    ))}
                    <span title={aged ? undefined : `入站 ${fmtRate(v.rx)} / 出站 ${fmtRate(v.tx)}`}>
                      <small>网络 ↑↓</small>
                      <strong>{fmtRate(!aged && valid(v.rx) && valid(v.tx) ? v.rx + v.tx : null)}</strong>
                    </span>
                  </span>
                  <small>
                    在途作业 {n.activeJobs.length} 个 · 槽位 {n.busySlots}/{n.configuredSlots}
                  </small>
                </button>
              );
            })}
          </div>
          {node && (
            <>
              <h2>{node.label}</h2>
              <p className="measure-time host-address">
                {[node.ip, node.hostname, node.nodeName].filter((x, i, a) => x && a.indexOf(x) === i).join(" · ")}
              </p>
              <div className="host-metrics">
                {fields.map(([k, title]) => (
                  <article className="telemetry-block host-kpi" key={k}>
                    <small>{title}</small>
                    <strong>{fmtPct(stale(node) ? null : node.current?.[k])}</strong>
                    <small>{metricFoot(k, node, stale(node))}</small>
                    <Trend mini field={k} points={node.history || []} view={shown} />
                  </article>
                ))}
                <article className="telemetry-block host-kpi">
                  <small>网络流量</small>
                  <strong>
                    {fmtRate(
                      !stale(node) && valid(node.current?.rx) && valid(node.current?.tx)
                        ? (node.current.rx as number) + (node.current.tx as number)
                        : null,
                    )}
                  </strong>
                  <small>
                    {stale(node)
                      ? "最后在线 " + clockTime(node.lastSeenAt)
                      : `↓ ${fmtRate(node.current?.rx)} · ↑ ${fmtRate(node.current?.tx)}`}
                  </small>
                  <NetworkTrend mini points={node.history || []} view={shown} />
                </article>
              </div>
              <h2>资源趋势</h2>
              <div className="host-charts">
                {fields.map(([k, title]) => (
                  <article key={k} className="telemetry-block host-chart">
                    <header><h3>{title}</h3><small>{shown.bucket} 秒均值</small></header>
                    <Trend field={k} points={node.history || []} view={shown} />
                  </article>
                ))}
                <article className="telemetry-block host-chart">
                  <header><h3>网络流量</h3><small>{shown.bucket} 秒均值</small></header>
                  <NetworkTotalsStrip node={node} range={range} />
                  <NetworkTrend points={node.history || []} view={shown} />
                </article>
              </div>

              <div className="host-policy">
                <strong>Voirilean 动态算力集群</strong>
                <span>总槽位 {shown.totalSlots} · 验收排队 {shown.queuedAcceptanceCount} · 诊断排队 {shown.queuedDiagnosticCount}</span>
                {onNavigate && (
                  <button type="button" className="vl-link-btn" onClick={() => onNavigate("operations")}>
                    查看调度与队列 ↗
                  </button>
                )}
              </div>

              <section>
                <h2>此节点正在执行的作业 ({node.activeJobs.length})</h2>
                {node.activeJobs.length > 0 ? (
                  <div className="server-jobs">
                    {node.activeJobs.map(j => (
                      <JobCard
                        key={j.id}
                        job={j}
                        selected={selectedJob}
                        onSelect={onSelect}
                        canCancel={canCancelJob}
                        busyJobId={busyJob}
                        onCancel={job => void cancelJob(job)}
                      />
                    ))}
                  </div>
                ) : (
                  <p className="measure-time">当前没有分配给此节点的在途作业。</p>
                )}
              </section>

              {node.recentJobs.length > 0 && (
                <details className="host-fold" open={node.recentJobs.some(j => j.id === selectedJob) || undefined}>
                  <summary>此节点最近完成作业 · {node.recentJobs.length}</summary>
                  <div className="server-jobs">
                    {node.recentJobs.map(j => <JobCard key={j.id} job={j} history selected={selectedJob} onSelect={onSelect} />)}
                  </div>
                </details>
              )}

              <details className="host-fold">
                <summary>待派发作业与未占用算力的活跃会话（{shown.unassignedJobs.length + shown.idleClaims.length}）</summary>
                <div className="server-jobs">
                  {shown.unassignedJobs.map(j => (
                    <JobCard
                      key={j.id}
                      job={j}
                      selected={selectedJob}
                      onSelect={onSelect}
                      canCancel={canCancelJob}
                      busyJobId={busyJob}
                      onCancel={job => void cancelJob(job)}
                    />
                  ))}
                  {shown.idleClaims.map(c => <ClaimOnlyCard key={c.sessionId} claim={c} onSelect={onSelect} />)}
                </div>
                {!shown.unassignedJobs.length && !shown.idleClaims.length && (
                  <p className="measure-time">当前没有未分配节点的作业或空闲会话。</p>
                )}
              </details>
            </>
          )}
          {!shown.nodes.length && <p className="measure-time">尚无服务器记录。</p>}
        </>
      )}
    </section>
  );
}
