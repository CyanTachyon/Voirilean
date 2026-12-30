import { useEffect, useMemo, useState, type ReactNode } from "react";
import { BarChart3, ChevronLeft, ChevronRight, Code2, Cpu, FolderKanban, RefreshCw, RotateCcw, Sparkles, User as UserIcon } from "lucide-react";
import { CARD_KIND_LABELS, PROJECT_STATUS_LABELS } from "../domain";
import { computeProgressIntPercent, durationMs, formatTokens } from "../format";
import { SkeletonLines, SlidingTabs, VlSelect } from "../FormControls";
import { replaceQueryParams } from "../navigation";
import type { ProjectSummary, TokenUsage, UsageGranularity, UsageStatsResponse, UserProfile } from "../schema";
import { useSseResource } from "../useSseEvents";

interface StatsViewProps { projects: ProjectSummary[]; user: UserProfile | null; authVersion: number; }
interface ChartSeries { key: string; label: string; color: string; }
interface ChartDatum { ts: number; values: Record<string, number>; total: number; }
interface DeltaBadge { text: string; cls: "up" | "down" | "flat"; }

const STATS_EVENTS = ["project_changed", "jobs_changed", "agent_runs_changed"] as const;
const MODEL_PALETTE = ["#3B82F6", "#10B981", "#F59E0B", "#8B5CF6", "#06B6D4", "#71717A"] as const;
const RANGE_OPTIONS: Record<UsageGranularity, readonly { value: string; label: string }[]> = {
  hour: [{ value: "24h", label: "24 小时" }, { value: "72h", label: "72 小时" }, { value: "7d", label: "7 天" }],
  day: [{ value: "14d", label: "14 天" }, { value: "30d", label: "30 天" }, { value: "90d", label: "90 天" }],
  week: [{ value: "12w", label: "12 周" }, { value: "26w", label: "26 周" }, { value: "52w", label: "52 周" }],
};
const CARD_KIND_SERIES: readonly ChartSeries[] = [
  { key: "PROOF", label: CARD_KIND_LABELS.PROOF, color: "#10B981" },
  { key: "MILESTONE", label: CARD_KIND_LABELS.MILESTONE, color: "#3B82F6" },
  { key: "SPEC", label: CARD_KIND_LABELS.SPEC, color: "#F59E0B" },
  { key: "MAINTENANCE", label: CARD_KIND_LABELS.MAINTENANCE, color: "#8B5CF6" },
  { key: "TERMINAL", label: CARD_KIND_LABELS.TERMINAL, color: "#F43F5E" },
  { key: "GENESIS", label: CARD_KIND_LABELS.GENESIS, color: "#06B6D4" },
];
const TOKEN_TYPE_SERIES: readonly ChartSeries[] = [
  { key: "prompt", label: "输入 (未缓存)", color: "#3B82F6" },
  { key: "cached", label: "缓存读取", color: "#10B981" },
  { key: "cacheWrite", label: "缓存写入", color: "#F59E0B" },
  { key: "completion", label: "输出生成", color: "#8B5CF6" },
];

const pad2 = (n: number) => String(n).padStart(2, "0");
const tokTotal = (t: TokenUsage) => t.prompt + t.cached + t.cacheWrite + t.completion;
const cacheHitRate = (t: TokenUsage) => { const d = t.prompt + t.cached + t.cacheWrite; return d > 0 ? (t.cached / d) * 100 : null; };
const niceMax = (raw: number, minStep = 0) => {
  if (raw <= 0) return Math.max(4, minStep * 4);
  const stepRaw = Math.max(raw / 4, minStep), exp = 10 ** Math.floor(Math.log10(stepRaw)), f = stepRaw / exp;
  let step = ([1, 1.25, 1.5, 2, 2.5, 3, 4, 5, 6, 7.5, 8, 10].find(v => f <= v) ?? 10) * exp;
  if (minStep >= 1 && step < 10) step = Math.ceil(step);
  return step * 4;
};
const fmtMd = (d: Date) => `${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
const fmtYmd = (d: Date) => `${d.getFullYear()}-${fmtMd(d)}`;
const fmtTick = (sec: number, gran: UsageGranularity, multiDay: boolean) => {
  const d = new Date(sec * 1000);
  return gran === "hour" ? (multiDay ? `${fmtMd(d)} ${pad2(d.getHours())}:00` : `${pad2(d.getHours())}:00`) : fmtMd(d);
};
const fmtBucketFull = (sec: number, gran: UsageGranularity) => {
  const d = new Date(sec * 1000);
  if (gran === "hour") return `${fmtYmd(d)} ${pad2(d.getHours())}:00`;
  if (gran === "week") return `${fmtYmd(d)} ~ ${fmtMd(new Date((sec + 6 * 86_400) * 1000))}`;
  return fmtYmd(d);
};
const fmtWindow = (from: number, to: number, gran: UsageGranularity) => {
  const f = new Date(from * 1000), t = new Date(Math.max(from, to - 1) * 1000);
  return gran === "hour" ? `${fmtMd(f)} ${pad2(f.getHours())}:00 ~ ${fmtMd(t)} ${pad2(t.getHours())}:59` : `${fmtYmd(f)} ~ ${fmtYmd(t)}`;
};
const deltaPct = (cur: number, prev: number): DeltaBadge => {
  if (cur === 0 && prev === 0) return { text: "0%", cls: "flat" };
  if (prev === 0) return { text: "新增", cls: "up" };
  const p = ((cur - prev) / prev) * 100;
  if (Math.abs(p) < 0.5) return { text: "持平", cls: "flat" };
  return { text: `${p > 0 ? "↑" : "↓"} ${Math.abs(p) >= 100 ? Math.round(Math.abs(p)) : Math.abs(p).toFixed(1)}%`, cls: p > 0 ? "up" : "down" };
};
const deltaPp = (cur: number | null, prev: number | null): DeltaBadge | null => {
  if (cur == null || prev == null) return null;
  const d = cur - prev;
  return Math.abs(d) < 0.1 ? { text: "持平", cls: "flat" } : { text: `${d > 0 ? "↑" : "↓"} ${Math.abs(d).toFixed(1)}pp`, cls: d > 0 ? "up" : "down" };
};

function StackedBarChart({ data, series, granularity, valueFormat, minStep = 0, emptyText = "当前窗口暂无数据" }: {
  data: readonly ChartDatum[]; series: readonly ChartSeries[]; granularity: UsageGranularity; valueFormat: (v: number) => string; minStep?: number; emptyText?: string;
}) {
  const [hoverIdx, setHoverIdx] = useState<number | null>(null);
  const W = 560, H = 224, padL = 48, padR = 12, padT = 14, padB = 28, plotW = W - padL - padR, plotH = H - padT - padB;
  const maxTotal = useMemo(() => Math.max(0, ...data.map(d => d.total)), [data]);
  const yMax = niceMax(maxTotal, minStep), n = data.length, slotW = n > 0 ? plotW / n : plotW;
  const barW = Math.max(2, Math.min(26, slotW * 0.68));
  const multiDay = granularity === "hour" && n > 24, maxTicks = multiDay ? 4 : 6;
  const tickEvery = n <= maxTicks + 1 ? 1 : Math.ceil((n - 1) / maxTicks);
  const hovered = hoverIdx != null && hoverIdx < n ? data[hoverIdx] : null;
  return (
    <div className="vl-stats-chart-wrap" onMouseLeave={() => setHoverIdx(null)}>
      <svg className="vl-stats-chart-svg" viewBox={`0 0 ${W} ${H}`} role="img" aria-label="统计趋势柱状图">
        {[0, 0.25, 0.5, 0.75, 1].map((f, idx) => {
          const y = padT + plotH * (1 - f);
          return (
            <g key={idx}>
              <line x1={padL} x2={W - padR} y1={y} y2={y} stroke="var(--border)" strokeDasharray={idx ? "3 3" : undefined} strokeWidth={1} />
              <text x={padL - 8} y={y + 3.5} textAnchor="end" fill="var(--text-3)" fontSize={10} className="mono">{valueFormat(yMax * f)}</text>
            </g>
          );
        })}
        {data.map((d, i) => {
          const cx = padL + (i + 0.5) * slotW, bx = cx - barW * 0.5, isHov = hoverIdx === i;
          let accH = 0;
          return (
            <g key={d.ts}>
              {isHov && <rect x={padL + i * slotW} y={padT} width={slotW} height={plotH} fill="var(--soft-hover)" rx={3} />}
              {series.map(s => {
                const v = d.values[s.key] || 0;
                if (v <= 0) return null;
                const segH = Math.max(1.5, (v / yMax) * plotH), y = Math.max(padT, padT + plotH - accH - segH);
                accH += segH;
                return <rect key={s.key} x={bx} y={y} width={barW} height={Math.min(segH, padT + plotH - y)} fill={s.color} fillOpacity={hoverIdx == null || isHov ? 0.92 : 0.45} rx={barW >= 6 ? 1.5 : 0.5} />;
              })}
              {((i % tickEvery === 0 && (i === n - 1 || n - 1 - i >= tickEvery * 0.65)) || i === n - 1) && (
                <text x={cx} y={H - 8} textAnchor={i === 0 ? "start" : i === n - 1 ? "end" : "middle"} fill="var(--text-3)" fontSize={10} className="mono">
                  {fmtTick(d.ts, granularity, multiDay)}
                </text>
              )}
              <rect x={padL + i * slotW} y={padT} width={slotW} height={plotH + padB} fill="transparent" style={{ cursor: "crosshair" }}
                onMouseEnter={() => setHoverIdx(i)} onClick={() => setHoverIdx(p => (p === i ? null : i))} />
            </g>
          );
        })}
        {maxTotal === 0 && <text x={padL + plotW * 0.5} y={padT + plotH * 0.5} textAnchor="middle" fill="var(--text-3)" fontSize={12}>{emptyText}</text>}
      </svg>
      {hovered && (
        <div className="vl-stats-tooltip" style={hoverIdx! >= n * 0.56 ? { left: 10, right: "auto" } : { right: 10, left: "auto" }}>
          <div className="vl-stats-tooltip-head mono"><span>{fmtBucketFull(hovered.ts, granularity)}</span><strong>{valueFormat(hovered.total)}</strong></div>
          {series.map(s => {
            const v = hovered.values[s.key] || 0;
            return v > 0 ? (
              <div key={s.key} className="vl-stats-tooltip-row">
                <span className="vl-stats-legend-item"><span className="vl-stats-swatch" style={{ background: s.color }} />{s.label}</span>
                <strong className="mono">{valueFormat(v)}</strong>
              </div>
            ) : null;
          })}
          {hovered.total === 0 && <div className="vl-stats-tooltip-row"><span>无记录</span></div>}
        </div>
      )}
      <div className="vl-stats-legend">
        {series.map(s => <span key={s.key} className="vl-stats-legend-item"><span className="vl-stats-swatch" style={{ background: s.color }} />{s.label}</span>)}
      </div>
    </div>
  );
}

export function StatsView({ projects, user, authVersion }: StatsViewProps) {
  const initQs = useMemo(() => new URLSearchParams(location.search), []);
  const tzOffset = useMemo(() => -new Date().getTimezoneOffset(), []);
  const [granularity, setGranularity] = useState<UsageGranularity>(() => { const g = initQs.get("gran"); return g === "hour" || g === "week" ? g : "day"; });
  const [range, setRange] = useState(() => {
    const g = initQs.get("gran"), gran: UsageGranularity = g === "hour" || g === "week" ? g : "day", r = initQs.get("range") || "";
    return RANGE_OPTIONS[gran].some(o => o.value === r) ? r : RANGE_OPTIONS[gran][0]!.value;
  });
  const [endAt, setEndAt] = useState<number | null>(() => { const v = Number(initQs.get("endAt")); return Number.isFinite(v) && v > 0 ? Math.floor(v) : null; });
  const [userId, setUserId] = useState(() => initQs.get("userId") || "");
  const [model, setModel] = useState(() => initQs.get("model") || "");
  const [projectId, setProjectId] = useState(() => initQs.get("sproj") || "");
  const [outputMode, setOutputMode] = useState<"kind" | "domino" | "jobs">("kind");
  const [tokenMode, setTokenMode] = useState<"type" | "model">("type");
  const [tab, setTab] = useState<"model" | "user" | "project">("model");
  const [tableScope, setTableScope] = useState<"window" | "all">(() => (initQs.get("tscope") === "all" ? "all" : "window"));
  const [sort, setSort] = useState<{ key: string; dir: "asc" | "desc" }>({ key: "total", dir: "desc" });

  useEffect(() => {
    replaceQueryParams({
      gran: granularity === "day" ? null : granularity,
      range: range === RANGE_OPTIONS[granularity][0]!.value ? null : range,
      endAt: endAt != null ? String(endAt) : null,
      userId: userId || null, model: model || null, sproj: projectId || null,
      tscope: tableScope === "all" ? "all" : null,
    });
  }, [granularity, range, endAt, userId, model, projectId, tableScope]);

  const statsUrl = useMemo(() => {
    const qs = new URLSearchParams({ granularity, range, tzOffset: String(tzOffset) });
    if (endAt != null) qs.set("endAt", String(endAt));
    if (userId) qs.set("userId", userId);
    if (model) qs.set("model", model);
    if (projectId) qs.set("projectId", projectId);
    if (tableScope === "all") qs.set("tableScope", "all");
    return `/api/stats/usage?${qs}`;
  }, [granularity, range, tzOffset, endAt, userId, model, projectId, tableScope]);

  const { data, error, busy, refresh } = useSseResource<UsageStatsResponse>({
    url: statsUrl, events: STATS_EVENTS, authVersion, sseDebounceMs: 3000, errorMessage: "无法加载统计数据。",
  });

  const userOptions = useMemo(() => {
    const list = [{ value: "", label: "全部用户" }];
    if (user) list.push({ value: String(user.id), label: `仅看我的 (${user.displayName || user.username})` });
    for (const u of data?.availableUsers || []) {
      if (user && u.id === user.id) continue;
      list.push({ value: String(u.id), label: u.displayName === u.username ? u.username : `${u.displayName} (@${u.username})` });
    }
    return list;
  }, [data?.availableUsers, user]);
  const modelOptions = useMemo(() => [{ value: "", label: "全部模型" }, ...(data?.availableModels || []).map(m => ({ value: m, label: m }))], [data?.availableModels]);
  const projectOptions = useMemo(() => [{ value: "", label: "全部项目" }, ...projects.map(p => ({ value: p.id, label: `${p.id} · ${p.title}${p.status === "ARCHIVED" ? " (已归档)" : ""}` }))], [projects]);

  const shiftWindow = (dir: -1 | 1) => {
    if (!data) return;
    const span = data.window.to - data.window.from;
    if (dir < 0) setEndAt(data.window.from);
    else setEndAt(data.window.to + span >= data.generatedAt ? null : data.window.to + span);
  };

  const outputSeries: readonly ChartSeries[] = outputMode === "domino"
    ? [{ key: "regular", label: "常规通过", color: "#10B981" }, { key: "domino", label: "自动多米诺", color: "#8B5CF6" }]
    : outputMode === "jobs"
      ? [{ key: "passed", label: "作业通过", color: "#10B981" }, { key: "failed", label: "作业失败", color: "#EF4444" }]
      : CARD_KIND_SERIES;
  const outputData = useMemo<ChartDatum[]>(() => (data?.buckets || []).map(b =>
    outputMode === "domino" ? { ts: b.bucketStart, values: { regular: Math.max(0, b.cardsCompleted - b.cardsDomino), domino: b.cardsDomino }, total: b.cardsCompleted }
      : outputMode === "jobs" ? { ts: b.bucketStart, values: { passed: b.jobsPassed, failed: b.jobsFailed }, total: b.jobsPassed + b.jobsFailed }
        : { ts: b.bucketStart, values: b.cardsByKind, total: b.cardsCompleted },
  ), [data?.buckets, outputMode]);

  const tokenModelSeries = useMemo<ChartSeries[]>(() => {
    const list = (data?.topModels || []).map((m, i) => ({ key: m, label: m, color: MODEL_PALETTE[i % (MODEL_PALETTE.length - 1)]! }));
    if ((data?.buckets || []).some(b => (b.tokensByModel["其他"] || 0) > 0)) list.push({ key: "其他", label: "其他", color: MODEL_PALETTE[MODEL_PALETTE.length - 1]! });
    return list;
  }, [data?.topModels, data?.buckets]);
  const tokenData = useMemo<ChartDatum[]>(() => (data?.buckets || []).map(b => ({
    ts: b.bucketStart,
    values: tokenMode === "model" ? b.tokensByModel : { prompt: b.tokens.prompt, cached: b.tokens.cached, cacheWrite: b.tokens.cacheWrite, completion: b.tokens.completion },
    total: tokTotal(b.tokens),
  })), [data?.buckets, tokenMode]);

  const ov = data?.overview, sum = data?.summary, prev = data?.prevSummary;
  const ovCardPct = ov ? computeProgressIntPercent(ov.cardsCompleted, ov.cardsTotal) : 0;
  const ovTok = ov ? tokTotal(ov.tokens) : 0, ovCache = ov ? cacheHitRate(ov.tokens) : null;
  const sumTok = sum ? tokTotal(sum.tokens) : 0, prevTok = prev ? tokTotal(prev.tokens) : 0;
  const winCache = sum ? cacheHitRate(sum.tokens) : null, prevCache = prev ? cacheHitRate(prev.tokens) : null;
  const winJobs = sum ? sum.jobsPassed + sum.jobsFailed + sum.jobsCancelled : 0;
  const winPassRate = sum && sum.jobsPassed + sum.jobsFailed > 0 ? Math.round((sum.jobsPassed / (sum.jobsPassed + sum.jobsFailed)) * 100) : null;
  const winBuiltinCards = sum ? Math.max(0, sum.cardsCompleted - sum.cardsExternal) : 0;
  const modelTokSum = useMemo(() => (data?.byModel || []).reduce((a, m) => a + tokTotal(m.tokens), 0), [data?.byModel]);
  const switchTab = (next: "model" | "user" | "project") => { setTab(next); setSort({ key: next === "model" ? "total" : "cards", dir: "desc" }); };
  const sortList = <T,>(items: readonly T[], getters: Record<string, (x: T) => number | string | null>, fallback: string): T[] => {
    const fn = getters[sort.key] ?? getters[fallback]!, mul = sort.dir === "desc" ? -1 : 1;
    return [...items].sort((a, b) => {
      const va = fn(a), vb = fn(b);
      if (va == null || vb == null) return va == null && vb == null ? 0 : va == null ? 1 : -1;
      return typeof va === "string" && typeof vb === "string" ? va.localeCompare(vb) * mul : ((va as number) - (vb as number)) * mul;
    });
  };
  const sortedModels = useMemo(() => sortList(data?.byModel || [], {
    name: m => m.model, cards: m => m.cardsCompleted, total: m => tokTotal(m.tokens),
    cache: m => cacheHitRate(m.tokens), steps: m => m.stepCount, avg: m => (m.cardsCompleted > 0 && tokTotal(m.tokens) > 0 ? tokTotal(m.tokens) / m.cardsCompleted : null),
  }, "total"), [data?.byModel, sort]);
  const sortedUsers = useMemo(() => sortList(data?.byUser || [], {
    name: u => u.displayName || u.username, cards: u => u.cardsCompleted, tokens: u => u.totalTokens, steps: u => u.stepCount, jobs: u => u.jobsPassed,
  }, "cards"), [data?.byUser, sort]);
  const sortedProjects = useMemo(() => sortList(data?.byProject || [], {
    name: p => p.projectTitle || p.projectId, status: p => p.projectStatus, cards: p => p.cardsCompleted, tokens: p => p.totalTokens, lines: p => p.leanCodeLines,
  }, "cards"), [data?.byProject, sort]);
  const SortTh = ({ col, label, defaultDir = "desc" }: { col: string; label: string; defaultDir?: "asc" | "desc" }) => (
    <th aria-sort={sort.key === col ? (sort.dir === "asc" ? "ascending" : "descending") : "none"}>
      <button type="button" className="vl-th-sort-btn" onClick={() => setSort(s => (s.key === col ? { key: col, dir: s.dir === "desc" ? "asc" : "desc" } : { key: col, dir: defaultDir }))}>
        {label} <span className="muted">{sort.key === col ? (sort.dir === "asc" ? "↑" : "↓") : "↕"}</span>
      </button>
    </th>
  );

  const kpis: { label: string; delta: DeltaBadge | null; val: ReactNode; title?: string; sub: string }[] = sum && prev ? [
    { label: "通过卡片", delta: deltaPct(sum.cardsCompleted, prev.cardsCompleted), val: sum.cardsCompleted.toLocaleString(), sub: `多米诺 ${sum.cardsDomino} · 外部 ${sum.cardsExternal}${sum.splitsApplied || sum.refutationsPassed ? ` · 拆卡 ${sum.splitsApplied} / 证伪 ${sum.refutationsPassed}` : ""}` },
    { label: "窗口 Token", delta: deltaPct(sumTok, prevTok), val: formatTokens(sumTok), title: sumTok.toLocaleString(), sub: `入 ${formatTokens(sum.tokens.prompt)} · 缓读 ${formatTokens(sum.tokens.cached)} · 出 ${formatTokens(sum.tokens.completion)}` },
    { label: "缓存命中率", delta: deltaPp(winCache, prevCache), val: winCache != null ? `${winCache.toFixed(1)}%` : "—", sub: `缓写 ${formatTokens(sum.tokens.cacheWrite)}` },
    { label: "LLM 步数", delta: deltaPct(sum.stepCount, prev.stepCount), val: sum.stepCount.toLocaleString(), sub: `单卡均耗 ${winBuiltinCards > 0 && sumTok > 0 ? formatTokens(sumTok / winBuiltinCards) : "—"}` },
    { label: "Lean 作业", delta: deltaPct(winJobs, prev.jobsPassed + prev.jobsFailed + prev.jobsCancelled), val: <>{sum.jobsPassed.toLocaleString()} <span className="vl-stats-unit">/ {winJobs.toLocaleString()}</span></>, sub: `${winPassRate != null ? `通过率 ${winPassRate}%` : "无终态"} · 耗时 ${durationMs(sum.jobDurationMs)}` },
  ] : [];

  return (
    <section className="vl-stats-root" aria-label="全平台数据统计与 AI 用量看板">
      <div className="vl-subview-header">
        <div className="vl-subview-title">
          <div className="eyebrow">DATA ANALYTICS · 平台产出与 AI 用量</div>
          <h1>数据统计</h1>
        </div>
        <button type="button" className="vl-btn sm" disabled={busy} onClick={() => void refresh(true)}><RefreshCw size={13} /> 刷新</button>
      </div>

      {error && !data && (
        <div className="vl-card-box" role="alert">
          <p className="vl-error" style={{ margin: "0 0 10px" }}>{error}</p>
          <button type="button" className="vl-btn sm" onClick={() => void refresh(true)}>重试加载</button>
        </div>
      )}

      {!data && !error ? (
        <div className="vl-stats-grid-4" role="status" aria-label="正在加载统计数据">
          {[1, 2, 3, 4].map(i => <SkeletonLines key={i} className="vl-stats-card" gap={10} widths={[90, [140, 24], "82%"]} />)}
        </div>
      ) : ov && sum && (
        <>
          <div className="vl-stats-grid-4">
            <article className="vl-stats-card">
              <div className="vl-stats-between vl-stats-head"><span className="vl-stats-head-label"><Code2 size={14} /> Lean 代码资产</span><span>全平台含归档</span></div>
              <div className="vl-stats-val mono">{ov.code.leanCodeLines.toLocaleString()} <span className="vl-stats-unit">净行</span></div>
              <div className="vl-stats-sub mono">
                <span>总行 <strong>{ov.code.leanTotalLines.toLocaleString()}</strong></span>
                <span>文件 <strong>{ov.code.leanFiles.toLocaleString()}</strong></span>
                <span>定理 <strong>{ov.code.theorems.toLocaleString()}</strong></span>
                <span>定义 <strong>{ov.code.definitions.toLocaleString()}</strong></span>
                {ov.code.noteFiles > 0 && <span>笔记 <strong>{ov.code.noteFiles}</strong> 篇</span>}
              </div>
            </article>
            <article className="vl-stats-card">
              <div className="vl-stats-between vl-stats-head"><span className="vl-stats-head-label"><FolderKanban size={14} /> 项目与任务卡</span><span className="mono">{ovCardPct}%</span></div>
              <div className="vl-stats-val mono">{ov.cardsCompleted.toLocaleString()} <span className="vl-stats-unit">/ {ov.cardsTotal.toLocaleString()} 卡</span></div>
              <div className="vl-stats-bar-track"><div className="vl-stats-bar-fill" style={{ width: `${ovCardPct}%` }} /></div>
              <div className="vl-stats-sub mono">
                <span>项目 <strong>{ov.projectsTotal}</strong>（进行 {ov.projectsActive} · 完工 {ov.projectsCompleted} · 归档 {ov.projectsArchived}）</span>
                <span>活跃 <strong>{ov.cardsActive}</strong> · 就绪 <strong>{ov.cardsReady}</strong></span>
              </div>
            </article>
            <article className="vl-stats-card">
              <div className="vl-stats-between vl-stats-head"><span className="vl-stats-head-label"><Sparkles size={14} /> 累计 AI Token</span><span>{ovCache != null ? `缓存 ${ovCache.toFixed(1)}%` : "内置托管"}</span></div>
              <div className="vl-stats-val mono" title={ovTok.toLocaleString()}>{formatTokens(ovTok)}</div>
              <div className="vl-stats-sub mono">
                <span>入 <strong>{formatTokens(ov.tokens.prompt)}</strong></span><span>缓读 <strong>{formatTokens(ov.tokens.cached)}</strong></span>
                <span>缓写 <strong>{formatTokens(ov.tokens.cacheWrite)}</strong></span><span>出 <strong>{formatTokens(ov.tokens.completion)}</strong></span>
                <span>Run <strong>{ov.totalAgentRuns.toLocaleString()}</strong> · 步 <strong>{ov.totalSteps.toLocaleString()}</strong></span>
              </div>
            </article>
            <article className="vl-stats-card">
              <div className="vl-stats-between vl-stats-head"><span className="vl-stats-head-label"><Cpu size={14} /> 累计编译算力</span><span>全平台作业</span></div>
              <div className="vl-stats-val mono">{ov.totalJobsFinished.toLocaleString()} <span className="vl-stats-unit">次</span></div>
              <div className="vl-stats-sub mono"><span>累计耗时 <strong>{durationMs(ov.totalJobDurationMs)}</strong></span><span>完卡协作者 <strong>{ov.activeContributors}</strong> 人</span></div>
            </article>
          </div>

          <div className="vl-stats-card vl-stats-toolbar">
            <div className="vl-stats-row">
              <VlSelect size="sm" searchable searchPlaceholder="搜索用户…" ariaLabel="按用户筛选统计" value={userId} options={userOptions} onChange={setUserId} />
              <VlSelect size="sm" searchable searchPlaceholder="搜索模型…" ariaLabel="按模型筛选统计" value={model} options={modelOptions} onChange={setModel} />
              <VlSelect size="sm" ariaLabel="按项目筛选统计" value={projectId} options={projectOptions} onChange={setProjectId} />
              {model && <span className="vl-badge tone-info">仅统计内置 Agent</span>}
              {(userId || model || projectId) && <button type="button" className="vl-btn sm" onClick={() => { setUserId(""); setModel(""); setProjectId(""); }}><RotateCcw size={12} /> 清空筛选</button>}
            </div>
            <div className="vl-stats-row">
              <SlidingTabs<UsageGranularity> variant="sm" ariaLabel="统计时间粒度" value={granularity}
                onChange={g => { setGranularity(g); setRange(RANGE_OPTIONS[g][0]!.value); setEndAt(null); }}
                items={[{ value: "hour", label: "每小时" }, { value: "day", label: "每天" }, { value: "week", label: "每周" }]} />
              <SlidingTabs variant="sm" ariaLabel="统计时间跨度" value={range} onChange={r => { setRange(r); setEndAt(null); }}
                items={RANGE_OPTIONS[granularity].map(o => ({ value: o.value, label: o.label }))} />
              <div className="vl-stats-row">
                <button type="button" className="vl-btn sm" aria-label="上一时间窗口" onClick={() => shiftWindow(-1)}><ChevronLeft size={14} /></button>
                <span className="vl-stats-head mono" style={{ padding: "0 4px", whiteSpace: "nowrap" }}>{fmtWindow(data.window.from, data.window.to, data.window.granularity)}</span>
                <button type="button" className="vl-btn sm" aria-label="下一时间窗口" disabled={data.window.isLatest} onClick={() => shiftWindow(1)}><ChevronRight size={14} /></button>
                {!data.window.isLatest && <button type="button" className="vl-btn sm" onClick={() => setEndAt(null)}>最新</button>}
              </div>
            </div>
          </div>

          <div className="vl-stats-grid-5">
            {kpis.map(k => (
              <article key={k.label} className="vl-stats-card compact">
                <div className="vl-stats-between vl-stats-head"><span>{k.label}</span>{k.delta && <span className={`vl-stats-delta mono ${k.delta.cls}`}>{k.delta.text}</span>}</div>
                <div className="vl-stats-val mono" title={k.title}>{k.val}</div>
                <div className="vl-stats-sub mono">{k.sub}</div>
              </article>
            ))}
          </div>

          <div className="vl-stats-grid-2">
            <article className="vl-stats-card">
              <div className="vl-stats-between">
                <div className="vl-stats-chart-title">
                  <h2><BarChart3 size={14} /> 通过卡数与作业趋势</h2>
                  <span>按{granularity === "hour" ? "小时" : granularity === "week" ? "周（周一对齐）" : "自然日"}汇总</span>
                </div>
                <SlidingTabs<"kind" | "domino" | "jobs"> variant="sm" ariaLabel="产出图展示维度" value={outputMode} onChange={setOutputMode}
                  items={[{ value: "kind", label: "按卡型" }, { value: "domino", label: "常规 / 多米诺" }, { value: "jobs", label: "Lean 作业" }]} />
              </div>
              <StackedBarChart data={outputData} series={outputSeries} granularity={data.window.granularity} minStep={1} valueFormat={v => v >= 1000 ? `${(v / 1000).toFixed(1)}k` : String(Math.round(v))} />
            </article>
            <article className="vl-stats-card">
              <div className="vl-stats-between">
                <div className="vl-stats-chart-title">
                  <h2><Sparkles size={14} /> Token 消耗趋势</h2>
                  <span>内置托管 Agent 按小时实时累加</span>
                </div>
                <SlidingTabs<"type" | "model"> variant="sm" ariaLabel="Token 图展示维度" value={tokenMode} onChange={setTokenMode}
                  items={[{ value: "type", label: "按构成" }, { value: "model", label: "按模型 Top 5" }]} />
              </div>
              <StackedBarChart data={tokenData} series={tokenMode === "type" ? TOKEN_TYPE_SERIES : tokenModelSeries} granularity={data.window.granularity} valueFormat={formatTokens} emptyText="当前窗口暂无小时级 Token 记录" />
            </article>
          </div>

          <div className="vl-stats-between">
            <div className="vl-stats-row">
              <SlidingTabs<"model" | "user" | "project"> variant="sm" ariaLabel="统计明细分组维度" value={tab} onChange={switchTab}
                items={[{ value: "model", label: `按模型 (${data.byModel.length})` }, { value: "user", label: `按用户 (${data.byUser.length})` }, { value: "project", label: `按项目 (${data.byProject.length})` }]} />
              <SlidingTabs<"window" | "all"> variant="sm" ariaLabel="明细表统计口径" value={tableScope} onChange={setTableScope}
                items={[{ value: "window", label: "当前窗口" }, { value: "all", label: "全部历史" }]} />
            </div>
            <span className="vl-stats-head">
              点击表头可排序，点击任意行可联动筛选。
              {tab === "model" && tableScope === "all" && <>（Token 与步数含全部历史运行；通过卡数仅计已记录模型归属的内置卡片）</>}
              {tab === "model" && tableScope === "window" && !model && sum.cardsExternal > 0 && <>（另有 <strong>{sum.cardsExternal}</strong> 张通过卡来自外部 CLI / MCP，无模型归属）</>}
            </span>
          </div>
          <div className="vl-user-table-wrap vl-resp-table-wrap">
            <table className="vl-user-table vl-resp-table">
              <thead>
                {tab === "model" ? (
                  <tr>
                    <SortTh col="name" label="模型" defaultDir="asc" /><SortTh col="cards" label="通过卡数" /><SortTh col="total" label="总 Token" />
                    <th>输入 / 缓读 / 缓写 / 输出</th><SortTh col="cache" label="缓存率" /><SortTh col="steps" label="步数" /><SortTh col="avg" label="单卡均耗" /><SortTh col="total" label="Token 占比" />
                  </tr>
                ) : tab === "user" ? (
                  <tr>
                    <SortTh col="name" label="协作者" defaultDir="asc" /><SortTh col="cards" label="通过卡数" /><SortTh col="tokens" label={tableScope === "all" ? "累计 Token" : "窗口 Token"} /><SortTh col="steps" label="LLM 步数" /><SortTh col="jobs" label="作业通过" />
                  </tr>
                ) : (
                  <tr>
                    <SortTh col="name" label="项目" defaultDir="asc" /><SortTh col="status" label="状态" defaultDir="asc" /><SortTh col="cards" label="通过卡数" /><SortTh col="tokens" label={tableScope === "all" ? "累计 Token" : "窗口 Token"} /><SortTh col="lines" label="Lean 净代码行" />
                  </tr>
                )}
              </thead>
              <tbody>
                {tab === "model" && (sortedModels.length ? sortedModels.map(m => {
                  const tot = tokTotal(m.tokens), rate = cacheHitRate(m.tokens), share = modelTokSum > 0 ? Math.round((tot / modelTokSum) * 1000) / 10 : 0, sel = model === m.model;
                  return (
                    <tr key={m.model} className={`vl-stats-row-click${sel ? " is-selected" : ""}`} onClick={() => setModel(sel ? "" : m.model)}>
                      <td data-label="模型" className="vl-resp-primary"><code style={{ fontWeight: 600 }}>{m.model}</code></td>
                      <td data-label="通过卡数" className="mono">{m.cardsCompleted.toLocaleString()}</td>
                      <td data-label="总 Token" className="mono" title={tot.toLocaleString()}><strong>{formatTokens(tot)}</strong></td>
                      <td data-label="构成" className="mono muted" style={{ fontSize: 12 }}>{formatTokens(m.tokens.prompt)} / {formatTokens(m.tokens.cached)} / {formatTokens(m.tokens.cacheWrite)} / {formatTokens(m.tokens.completion)}</td>
                      <td data-label="缓存率" className="mono">{rate != null ? `${rate.toFixed(1)}%` : "—"}</td>
                      <td data-label="步数" className="mono">{m.stepCount.toLocaleString()}</td>
                      <td data-label="单卡均耗" className="mono">{m.cardsCompleted > 0 && tot > 0 ? formatTokens(tot / m.cardsCompleted) : "—"}</td>
                      <td data-label="占比"><span className="vl-stats-share mono"><span className="vl-stats-bar-track"><span className="vl-stats-bar-fill" style={{ width: `${Math.min(100, share)}%` }} /></span><span>{share.toFixed(1)}%</span></span></td>
                    </tr>
                  );
                }) : <tr className="vl-resp-empty-row"><td colSpan={8} className="muted" style={{ textAlign: "center", padding: 28 }}>暂无内置模型统计记录。</td></tr>)}
                {tab === "user" && (sortedUsers.length ? sortedUsers.map(u => {
                  const sel = userId === String(u.userId);
                  return (
                    <tr key={u.userId} className={`vl-stats-row-click${sel ? " is-selected" : ""}`} onClick={() => setUserId(sel ? "" : String(u.userId))}>
                      <td data-label="协作者" className="vl-resp-primary"><span className="vl-stats-head-label"><UserIcon size={13} className="muted" /><strong>{u.displayName}</strong>{u.displayName !== u.username && <span className="muted mono" style={{ fontSize: 11.5 }}>@{u.username}</span>}</span></td>
                      <td data-label="通过卡数" className="mono"><strong>{u.cardsCompleted.toLocaleString()}</strong></td>
                      <td data-label="Token" className="mono" title={u.totalTokens.toLocaleString()}>{formatTokens(u.totalTokens)}</td>
                      <td data-label="LLM 步数" className="mono">{u.stepCount.toLocaleString()}</td>
                      <td data-label="作业通过" className="mono">{u.jobsPassed.toLocaleString()}</td>
                    </tr>
                  );
                }) : <tr className="vl-resp-empty-row"><td colSpan={5} className="muted" style={{ textAlign: "center", padding: 28 }}>暂无用户产出或用量记录。</td></tr>)}
                {tab === "project" && (sortedProjects.length ? sortedProjects.map(p => {
                  const sel = projectId === p.projectId;
                  return (
                    <tr key={p.projectId} className={`vl-stats-row-click${sel ? " is-selected" : ""}`} onClick={() => setProjectId(sel ? "" : p.projectId)}>
                      <td data-label="项目" className="vl-resp-primary"><strong>{p.projectTitle}</strong> <code className="muted" style={{ fontSize: 11.5 }}>{p.projectId}</code></td>
                      <td data-label="状态"><span className={`vl-badge${p.projectStatus === "COMPLETED" ? " tone-ok" : p.projectStatus === "ARCHIVED" ? " tone-muted" : " tone-info"}`}>{PROJECT_STATUS_LABELS[p.projectStatus] || p.projectStatus}</span></td>
                      <td data-label="通过卡数" className="mono"><strong>{p.cardsCompleted.toLocaleString()}</strong></td>
                      <td data-label="Token" className="mono" title={p.totalTokens.toLocaleString()}>{formatTokens(p.totalTokens)}</td>
                      <td data-label="Lean 净代码行" className="mono">{p.leanCodeLines.toLocaleString()}</td>
                    </tr>
                  );
                }) : <tr className="vl-resp-empty-row"><td colSpan={5} className="muted" style={{ textAlign: "center", padding: 28 }}>暂无项目产出或用量记录。</td></tr>)}
              </tbody>
            </table>
          </div>
        </>
      )}
    </section>
  );
}
