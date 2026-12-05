import { useEffect, useMemo, useRef, useState } from "react";
import type { ActiveClaimRow, MonitorNode, MonitorPoint, MonitorSnapshot, OpsJobRow } from "./schema";
import { apiFetch, sseEventsUrl } from "./api";
import { clockTime } from "./QueueMetrics";
import { Activity, BarChart3, Cpu, Layers3, Server, Shield, Users } from "lucide-react";

export const pages = [
  { id: "project", title: "项目情况", icon: Layers3 },
  { id: "operations", title: "任务与计算", icon: Activity },
  { id: "people", title: "协作者榜单", icon: Users },
  { id: "servers", title: "服务器监控", icon: Server },
  { id: "performance", title: "性能监控", icon: BarChart3 },
  { id: "workers", title: "计算节点", icon: Cpu },
  { id: "admin", title: "系统管理", icon: Shield },
] as const;
export type Page = typeof pages[number]["id"];
export function currentPage(): Page {
  const id = new URLSearchParams(location.search).get("view");
  return pages.find(page => page.id === id)?.id || "project";
}
export function pageURL(page: Page, params?: Record<string, string>) {
  const qs = new URLSearchParams();
  if (page !== "project") qs.set("view", page);
  if (params) {
    for (const [k, v] of Object.entries(params)) {
      if (v) qs.set(k, v);
    }
  }
  const s = qs.toString();
  return s ? `/?${s}` : "/";
}

const ranges = {
  "1h": ["1 小时", 3600],
  "5h": ["5 小时", 18000],
  "1d": ["1 天", 86400],
  "3d": ["3 天", 259200],
} as const;
type Range = keyof typeof ranges;
type Field = "cpu" | "memory" | "disk";
const fields: readonly (readonly [Field, string])[] = [
  ["cpu", "CPU 使用率"],
  ["memory", "内存使用率"],
  ["disk", "磁盘使用率"],
];
const valid = (v: unknown): v is number => typeof v === "number" && Number.isFinite(v);
const fmtNum = (v: unknown, digits = 1) => valid(v) ? v.toLocaleString("zh-CN", { maximumFractionDigits: digits }) : "—";
function bytes(v: unknown) {
  if (!valid(v)) return "—";
  const units = ["B", "KiB", "MiB", "GiB", "TiB"];
  let val = v;
  let index = 0;
  while (val >= 1024 && index < units.length - 1) {
    val /= 1024;
    index++;
  }
  return fmtNum(val, index ? 1 : 0) + " " + units[index];
}
const fmtPct = (v: unknown) => !valid(v) ? "—" : fmtNum(v, 2) + "%";
const fieldColor: Record<Field, string> = { cpu: "#82d3b2", memory: "#88b9ef", disk: "#ffc478" };
const seriesNames: Record<Field, string> = { cpu: "CPU", memory: "内存", disk: "磁盘" };

function geometry(points: MonitorPoint[], key: Field, start: number, end: number, bucket: number, w: number, h: number) {
  const x = (t: number) => (t - start) / (end - start) * w;
  const y = (v: number) => h * (1 - Math.max(0, Math.min(100, v)) / 100);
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
  return (
    <div className="host-trend">
      <svg
        className="plot-focus"
        viewBox="0 0 461 145"
        tabIndex={0}
        role="img"
        aria-label={seriesNames[field] + "历史折线图，可用左右键查看采样"}
        onPointerMove={e => {
          const m = e.currentTarget.getScreenCTM();
          if (!m) return;
          const pos = new DOMPoint(e.clientX, e.clientY).matrixTransform(m.inverse());
          setCursor(pos.x >= 62 && pos.x <= 452 ? start + (pos.x - 62) / w * (end - start) : null);
        }}
        onPointerLeave={() => setCursor(null)}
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

const jobNames: Record<string, string> = {
  queued: "排队",
  dispatching: "派发中",
  running: "处理中",
  passed: "诊断通过",
  integrated: "已集成",
  failed: "需修正",
  resource_failed: "资源失败",
  cancelled: "已取消",
};

const phaseProgress: Record<string, [number, string]> = {
  queued: [25, "排队等待"],
  syncing: [40, "同步源码"],
  seeding: [52, "恢复暖种子"],
  source_check: [60, "源码检查"],
  compiling: [72, "Lean 编译"],
  full_build: [80, "完整构建"],
  axiom_audit: [92, "公理审计"],
  finished: [100, "已完成"],
};

function JobCard({
  job,
  history = false,
  selected,
  onSelect,
}: {
  job: OpsJobRow;
  history?: boolean;
  selected: string | null;
  onSelect?: (cardCode: string, projectId?: string) => void;
}) {
  const chosen = !!selected && job.id === selected;
  const [pct, phaseLabel] = phaseProgress[job.phase] || [50, jobNames[job.state] || job.state];
  const owner = job.ownerDisplayName || job.ownerUsername || "未记录";
  const label = job.kind === "ACCEPTANCE"
    ? (job.state === "running" ? phaseLabel : `验收 · ${jobNames[job.state] || job.state}`)
    : `${job.kind} · ${jobNames[job.state] || job.state}`;

  return (
    <article className={"compute-card monitor-job" + (chosen ? " chosen" : "")}>
      <header>
        <button type="button" className="task-key" onClick={() => onSelect?.(job.cardCode, job.projectId)}>
          {job.projectId}:{job.cardCode}
        </button>
        <span className="compute-state" data-state={job.state}>{label}</span>
      </header>
      <p className="claim-subject" title={job.cardTitle}>{job.cardTitle}</p>
      <small>持有者 · {owner}</small>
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
          {job.publishedRevisionId && <p>修订 <code>{job.publishedRevisionId}</code></p>}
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
  const stateLabel = claim.state === "review" ? "正式验收排队中" : claim.state === "validation_failed" ? "验收失败待修复" : "实现与证明中";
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

function saveSelection(key: string, value: string) {
  const url = new URL(location.href);
  url.searchParams.set("view", "servers");
  url.searchParams.set(key, value);
  history.replaceState(history.state, "", url.pathname + url.search + url.hash);
}

function metricFoot(key: Field, n: MonitorNode, stale: boolean) {
  if (stale) return "最后在线 " + clockTime(n.lastSeenAt);
  const c = n.capacity;
  if (key === "cpu") return `${fmtNum(c.cpus, 0)} 个逻辑核心 · ${n.busySlots}/${n.configuredSlots} 槽位`;
  if (key === "memory") return bytes(c.memoryTotal - c.memoryAvailable) + " / " + bytes(c.memoryTotal);
  return bytes(c.diskUsed) + " / " + bytes(c.diskTotal);
}

export function ServerMonitor({
  onSelect,
  onNavigate,
}: {
  onSelect?: (cardCode: string, projectId?: string) => void;
  onNavigate?: (page: Page, params?: Record<string, string>) => void;
}) {
  const [range, setRange] = useState<Range>(chooseRange);
  const [selected, setSelected] = useState(() => new URLSearchParams(location.search).get("server") || "");
  const [view, setView] = useState<MonitorSnapshot | null>(null);
  const [failed, setFailed] = useState(false);
  const [busy, setBusy] = useState(false);
  const refresh = useRef<() => void>(() => {});

  useEffect(() => {
    const controller = new AbortController();
    let inflight = false;
    async function load() {
      if (inflight || document.hidden) return;
      inflight = true;
      setBusy(true);
      try {
        const next = await apiFetch<MonitorSnapshot>("/api/monitor?range=" + range, {
          cache: "no-store",
          signal: AbortSignal.any([controller.signal, AbortSignal.timeout(25000)]),
        });
        if (next.range !== range || !Array.isArray(next.nodes)) throw Error("监控记录不完整");
        if (!controller.signal.aborted) {
          setView(next);
          setFailed(false);
        }
      } catch {
        if (!controller.signal.aborted) setFailed(true);
      } finally {
        inflight = false;
        if (!controller.signal.aborted) setBusy(false);
      }
    }
    refresh.current = load;
    void load();
    const es = new EventSource(sseEventsUrl("/api/events"));
    const onEvt = () => { void load(); };
    es.addEventListener("jobs_changed", onEvt);
    es.addEventListener("workers_changed", onEvt);
    const timer = setInterval(load, 15000);
    document.addEventListener("visibilitychange", load);
    return () => {
      controller.abort();
      es.close();
      clearInterval(timer);
      document.removeEventListener("visibilitychange", load);
    };
  }, [range]);

  const now = Date.now() / 1000;
  const stale = (n: MonitorNode) => failed || !n.online || !valid(n.sampledAt) || now - n.sampledAt > 45;
  const shown = view?.range === range ? view : null;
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
              <button key={key} aria-pressed={key === range} onClick={() => { saveSelection("range", key); setRange(key); }}>
                {ranges[key][0]}
              </button>
            ))}
          </div>
          <button className="monitor-action" disabled={busy} onClick={() => refresh.current()}>{busy ? "刷新中" : "刷新"}</button>
        </div>
      </header>
      {failed && <p className="notice" role="status">监控数据暂时无法更新，15 秒后重试。上次取得的历史曲线仍可查看。</p>}
      {shown && (
        <>
          <h2>服务器 <small>{shown.nodes.filter(n => !stale(n)).length} 台在线 / {shown.nodes.filter(n => n.enabled).length} 台已启用</small></h2>
          <div className="host-list">
            {shown.nodes.map(n => {
              const aged = stale(n);
              const v = n.current || {};
              const roleLabel = !n.enabled ? "已停用" : aged ? "无新采样" : n.allowAcceptance ? "在线 · 正式验收" : "在线 · 诊断";
              return (
                <button
                  key={n.id}
                  aria-pressed={n.id === node?.id}
                  className="host-choice"
                  onClick={() => { setSelected(n.id); saveSelection("server", n.id); }}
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
              </div>
              <h2>资源趋势</h2>
              <div className="host-charts">
                {fields.map(([k, title]) => (
                  <article key={k} className="telemetry-block host-chart">
                    <header><h3>{title}</h3><small>{shown.bucket} 秒均值</small></header>
                    <Trend field={k} points={node.history || []} view={shown} />
                  </article>
                ))}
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
                    {node.activeJobs.map(j => <JobCard key={j.id} job={j} selected={selectedJob} onSelect={onSelect} />)}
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
                  {shown.unassignedJobs.map(j => <JobCard key={j.id} job={j} selected={selectedJob} onSelect={onSelect} />)}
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
