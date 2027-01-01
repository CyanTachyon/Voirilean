import { useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { ChevronLeft, ChevronRight, Columns2, LayoutGrid, RefreshCw, SlidersHorizontal, User as UserIcon, X } from "lucide-react";
import { CARD_KIND_LABELS, PROJECT_STATUS_LABELS } from "../domain";
import { durationMs, fmtShare, formatTokens } from "../format";
import { VlSelect } from "../FormControls";
import { sortAriaValue, sortGlyph, toggleSortState, usePopoverDismiss, type SortDir } from "../hooks";
import { replaceQueryParams } from "../navigation";
import type { ProjectSummary, TokenUsage, UsageGranularity, UsageStatsResponse, UserProfile } from "../schema";
import { useSseResource } from "../useSseEvents";
import "./statsView.css";

interface StatsViewProps { projects: ProjectSummary[]; user: UserProfile | null; authVersion: number; }
interface ChartSeries { key: string; label: string; color: string; }
interface ChartDatum { ts: number; values: Record<string, number>; total: number; }
interface DeltaBadge { text: string; cls: "vlm-tone-jade" | "vlm-tone-cinnabar" | "vlm-tone-muted"; }
interface PopRow { label: string; value: ReactNode; swatch?: string; }

const STATS_EVENTS = ["project_changed", "jobs_changed", "agent_runs_changed"] as const;

// Shared mineral palette (--vl-m-*)
const MODEL_PALETTE = [
  "var(--vl-m-celadon)",
  "var(--vl-m-jade)",
  "var(--vl-m-ochre)",
  "var(--vl-m-tx)",
  "var(--vl-m-cinnabar)",
  "var(--st-mist)",
] as const;

const RANGE_OPTIONS: Record<UsageGranularity, readonly { value: string; label: string }[]> = {
  hour: [{ value: "24h", label: "24小时" }, { value: "72h", label: "72小时" }, { value: "7d", label: "7天" }],
  day: [{ value: "14d", label: "14天" }, { value: "30d", label: "30天" }, { value: "90d", label: "90天" }],
  week: [{ value: "12w", label: "12周" }, { value: "26w", label: "26周" }, { value: "52w", label: "52周" }],
};

const CARD_KIND_SERIES: readonly ChartSeries[] = [
  { key: "PROOF", label: CARD_KIND_LABELS.PROOF, color: "var(--vl-m-jade)" },
  { key: "MILESTONE", label: CARD_KIND_LABELS.MILESTONE, color: "var(--vl-m-celadon)" },
  { key: "SPEC", label: CARD_KIND_LABELS.SPEC, color: "var(--vl-m-ochre)" },
  { key: "MAINTENANCE", label: CARD_KIND_LABELS.MAINTENANCE, color: "var(--vl-m-tx)" },
  { key: "TERMINAL", label: CARD_KIND_LABELS.TERMINAL, color: "var(--vl-m-cinnabar)" },
  { key: "GENESIS", label: CARD_KIND_LABELS.GENESIS, color: "var(--st-mist)" },
];

const TOKEN_TYPE_SERIES: readonly ChartSeries[] = [
  { key: "cached", label: "缓存读取", color: "var(--vl-m-jade)" },
  { key: "prompt", label: "未缓存输入", color: "var(--vl-m-celadon)" },
  { key: "cacheWrite", label: "缓存写入", color: "var(--vl-m-ochre)" },
  { key: "completion", label: "输出生成", color: "var(--vl-m-tx)" },
];

const pad2 = (n: number) => String(n).padStart(2, "0");
const tokTotal = (t: TokenUsage) => t.prompt + t.cached + t.cacheWrite + t.completion;
const cacheHitRate = (t: TokenUsage) => {
  const denom = t.prompt + t.cached + t.cacheWrite;
  return denom > 0 ? (t.cached / denom) * 100 : null;
};
const niceMax = (raw: number, minStep = 0) => {
  if (raw <= 0) return Math.max(4, minStep * 4);
  const stepRaw = Math.max(raw / 4, minStep);
  const exp = 10 ** Math.floor(Math.log10(stepRaw));
  const f = stepRaw / exp;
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
  const f = new Date(from * 1000);
  const t = new Date(Math.max(from, to - 1) * 1000);
  return gran === "hour"
    ? `${fmtMd(f)} ${pad2(f.getHours())}:00 ~ ${fmtMd(t)} ${pad2(t.getHours())}:59`
    : `${fmtMd(f)} ~ ${fmtMd(t)}`;
};
const deltaPct = (cur: number, prev: number): DeltaBadge => {
  if (cur === 0 && prev === 0) return { text: "0%", cls: "vlm-tone-muted" };
  if (prev === 0) return { text: "新增", cls: "vlm-tone-jade" };
  const p = ((cur - prev) / prev) * 100;
  if (Math.abs(p) < 0.5) return { text: "持平", cls: "vlm-tone-muted" };
  return {
    text: `${p > 0 ? "+" : "−"}${Math.abs(p) >= 100 ? Math.round(Math.abs(p)) : Math.abs(p).toFixed(1)}%`,
    cls: p > 0 ? "vlm-tone-jade" : "vlm-tone-cinnabar",
  };
};
const deltaPp = (cur: number | null, prev: number | null): DeltaBadge | null => {
  if (cur == null || prev == null) return null;
  const d = cur - prev;
  return Math.abs(d) < 0.1
    ? { text: "持平", cls: "vlm-tone-muted" }
    : { text: `${d > 0 ? "+" : "−"}${Math.abs(d).toFixed(1)}pp`, cls: d > 0 ? "vlm-tone-jade" : "vlm-tone-cinnabar" };
};

function SharpBar({
  segments,
  total,
  size = "md",
  title,
}: {
  segments: readonly { key: string; value: number; color: string; label?: string }[];
  total: number;
  size?: "thin" | "mini" | "md";
  title?: string;
}) {
  const denom = total > 0 ? total : segments.reduce((a, s) => a + s.value, 0);
  return (
    <span
      className={`st-sharp-bar${size === "thin" ? " is-thin" : size === "mini" ? " is-mini" : ""}`}
      title={title}
      aria-hidden={title ? undefined : true}
    >
      {denom > 0 && segments.map(s => (s.value > 0 ? (
        <span
          key={s.key}
          style={{ width: `${(s.value / denom) * 100}%`, background: s.color }}
        />
      ) : null))}
    </span>
  );
}

function MetricPopover({
  id,
  title,
  badge,
  bar,
  rows,
  foot,
}: {
  id?: string;
  title: string;
  badge?: string;
  bar?: ReactNode;
  rows: readonly PopRow[];
  foot?: string;
}) {
  return (
    <div id={id} className="vlm-popover vlm-stack st-metric-pop" role="tooltip">
      <div className="vlm-row-between st-mpop-head">
        <strong>{title}</strong>
        {badge && <span className="vlm-mono">{badge}</span>}
      </div>
      {bar}
      <div className="vlm-stack vlm-gap-xs">
        {rows.map(r => (
          <div key={r.label} className="vlm-row-between st-mpop-row">
            <span className="vlm-row vlm-gap-sm vlm-trunc">
              {r.swatch && <span className="st-swatch" style={{ background: r.swatch }} />}
              <span>{r.label}</span>
            </span>
            <strong className="vlm-mono">{r.value}</strong>
          </div>
        ))}
      </div>
      {foot && <div className="vlm-row-wrap vlm-mono st-mpop-foot">{foot}</div>}
    </div>
  );
}

function tokenRows(t: TokenUsage, includeRate = false): PopRow[] {
  const total = tokTotal(t);
  const rows: PopRow[] = TOKEN_TYPE_SERIES.map(s => {
    const val = t[s.key as keyof TokenUsage];
    return {
      label: s.label,
      swatch: s.color,
      value: `${formatTokens(val)} · ${fmtShare(val, total)}`,
    };
  });
  if (includeRate) {
    const rate = cacheHitRate(t);
    rows.push({ label: "缓存命中率", value: rate != null ? `${rate.toFixed(1)}%` : "—" });
  }
  return rows;
}

function tokenBarSegments(t: TokenUsage) {
  return TOKEN_TYPE_SERIES.map(s => ({
    key: s.key,
    label: s.label,
    value: t[s.key as keyof TokenUsage],
    color: s.color,
  }));
}

function StackedBarChart({
  data,
  series,
  granularity,
  valueFormat,
  minStep = 0,
  compact = false,
  emptyText = "当前窗口暂无数据",
}: {
  data: readonly ChartDatum[];
  series: readonly ChartSeries[];
  granularity: UsageGranularity;
  valueFormat: (v: number) => string;
  minStep?: number;
  compact?: boolean;
  emptyText?: string;
}) {
  const [hoverIdx, setHoverIdx] = useState<number | null>(null);
  const [hoverSeries, setHoverSeries] = useState<string | null>(null);
  const [hidden, setHidden] = useState<Record<string, boolean>>({});
  const wrapRef = useRef<HTMLDivElement>(null);
  const [wrapW, setWrapW] = useState(880);

  useEffect(() => {
    const el = wrapRef.current;
    if (!el) return;
    const measure = () => {
      const next = Math.round(el.getBoundingClientRect().width);
      if (next > 0) setWrapW(next);
    };
    measure();
    if (typeof ResizeObserver === "undefined") return;
    const ro = new ResizeObserver(measure);
    ro.observe(el);
    return () => ro.disconnect();
  }, []);

  // Prune stale hidden keys & reset hover index when series keys change
  const seriesKeySig = useMemo(() => series.map(s => s.key).join("\0"), [series]);
  useEffect(() => {
    setHoverIdx(null);
    setHidden(prev => {
      const valid = new Set(series.map(s => s.key));
      const next: Record<string, boolean> = {};
      for (const k of Object.keys(prev)) {
        if (prev[k] && valid.has(k)) next[k] = true;
      }
      return series.every(s => next[s.key]) ? {} : next;
    });
  }, [seriesKeySig]);

  const visibleSeries = useMemo(
    () => series.filter(s => !hidden[s.key]),
    [series, hidden],
  );
  const effectiveData = useMemo(() => data.map(d => {
    const total = visibleSeries.reduce((acc, s) => acc + (d.values[s.key] || 0), 0);
    return { ...d, total };
  }), [data, visibleSeries]);

  const W = Math.max(320, wrapW);
  const H = compact ? 224 : (wrapW < 540 ? 228 : 352);
  const padL = 44;
  const padR = 6;
  const padT = 12;
  const padB = 26;
  const plotW = W - padL - padR;
  const plotH = H - padT - padB;

  const maxTotal = useMemo(() => Math.max(0, ...effectiveData.map(d => d.total)), [effectiveData]);
  const yMax = niceMax(maxTotal, minStep);
  const n = effectiveData.length;
  const slotW = n > 0 ? plotW / n : plotW;
  const barW = Math.max(4, Math.min(36, slotW * 0.56));
  const multiDay = granularity === "hour" && n > 24;
  const maxTicks = wrapW < 500 ? 4 : (multiDay ? 5 : 7);
  const tickEvery = n <= maxTicks ? 1 : Math.ceil((n - 1) / (maxTicks - 1));
  const hovered = hoverIdx != null && hoverIdx < n ? effectiveData[hoverIdx] : null;
  const hovPctX = hoverIdx != null && n > 0 ? ((padL + (hoverIdx + 0.5) * slotW) / W) * 100 : 0;

  const toggleSeries = (key: string) => {
    setHidden(prev => {
      const next = { ...prev, [key]: !prev[key] };
      // Prevent hiding every single series
      if (series.every(s => next[s.key])) return prev;
      return next;
    });
  };

  return (
    <div ref={wrapRef} className="st-chart-wrap" onMouseLeave={() => setHoverIdx(null)}>
      <svg
        className={`st-chart-svg${compact ? " is-compact" : ""}`}
        viewBox={`0 0 ${W} ${H}`}
        style={{ height: H }}
        role="img"
        aria-label="统计趋势柱状图"
      >
        {[0, 0.25, 0.5, 0.75, 1].map((f, idx) => {
          const y = padT + plotH * (1 - f);
          return (
            <g key={idx}>
              <line
                x1={padL}
                x2={W - padR}
                y1={y}
                y2={y}
                stroke="var(--vl-m-line)"
                strokeOpacity={idx === 0 ? 1 : 0.65}
                strokeWidth={1}
              />
              <text
                x={padL - 8}
                y={y + 3.5}
                textAnchor="end"
                fill="var(--vl-m-muted)"
                fontSize={10.5}
                className="mono"
              >
                {valueFormat(yMax * f)}
              </text>
            </g>
          );
        })}

        {hoverIdx != null && hoverIdx < n && (
          <>
            <rect
              x={padL + hoverIdx * slotW}
              y={padT}
              width={slotW}
              height={plotH}
              rx={0}
              ry={0}
              fill="var(--vl-m-wash)"
            />
            <line
              x1={padL + (hoverIdx + 0.5) * slotW}
              x2={padL + (hoverIdx + 0.5) * slotW}
              y1={padT}
              y2={padT + plotH}
              stroke="var(--vl-m-line-strong)"
              strokeWidth={1}
              strokeDasharray="2 3"
            />
          </>
        )}

        {effectiveData.map((d, i) => {
          const cx = padL + (i + 0.5) * slotW;
          const bx = cx - barW * 0.5;
          const isHov = hoverIdx === i;
          const activeSegs = visibleSeries.filter(s => (d.values[s.key] || 0) > 0);
          let accH = 0;

          return (
            <g key={d.ts}>
              {activeSegs.map((s, si) => {
                const v = d.values[s.key] || 0;
                const rawH = (v / yMax) * plotH;
                const segGap = si > 0 && rawH > 2.5 ? 1 : 0;
                const segH = Math.max(1.2, rawH - segGap);
                const y = Math.max(padT, padT + plotH - accH - rawH + segGap);
                accH += rawH;
                const dimmedByBar = hoverIdx != null && !isHov;
                const dimmedBySeries = hoverSeries != null && hoverSeries !== s.key;
                const opacity = dimmedBySeries ? 0.22 : dimmedByBar ? 0.42 : isHov ? 1 : 0.88;
                return (
                  <rect
                    key={s.key}
                    x={bx}
                    y={y}
                    width={barW}
                    height={Math.min(segH, padT + plotH - y)}
                    rx={0}
                    ry={0}
                    fill={s.color}
                    fillOpacity={opacity}
                  />
                );
              })}

              {(n - 1 - i) % tickEvery === 0 && (
                <text
                  x={cx}
                  y={H - 7}
                  textAnchor={i === 0 ? "start" : i === n - 1 ? "end" : "middle"}
                  fill={isHov ? "var(--vl-m-ink)" : "var(--vl-m-muted)"}
                  fontSize={10.5}
                  className="mono"
                >
                  {fmtTick(d.ts, granularity, multiDay)}
                </text>
              )}

              <rect
                x={padL + i * slotW}
                y={padT}
                width={slotW}
                height={plotH + padB}
                fill="transparent"
                style={{ cursor: "crosshair" }}
                onMouseEnter={() => setHoverIdx(i)}
                onClick={() => setHoverIdx(p => (p === i ? null : i))}
              />
            </g>
          );
        })}

        {maxTotal === 0 && (
          <text
            x={padL + plotW * 0.5}
            y={padT + plotH * 0.5}
            textAnchor="middle"
            fill="var(--vl-m-muted)"
            fontSize={12}
          >
            {emptyText}
          </text>
        )}
      </svg>

      {hovered && (
        <div
          className="vlm-popover st-tooltip"
          style={
            hovPctX > 58
              ? { right: `calc(${100 - hovPctX}% + 12px)`, left: "auto" }
              : { left: `calc(${hovPctX}% + 12px)`, right: "auto" }
          }
        >
          <div className="vlm-row-between vlm-mono st-tooltip-head">
            <span>{fmtBucketFull(hovered.ts, granularity)}</span>
            <strong>{valueFormat(hovered.total)}</strong>
          </div>
          {visibleSeries.map(s => {
            const v = hovered.values[s.key] || 0;
            return v > 0 ? (
              <div key={s.key} className="vlm-row-between st-tooltip-row">
                <span className="vlm-row vlm-gap-sm vlm-trunc">
                  <span className="st-swatch" style={{ background: s.color }} />
                  <span>{s.label}</span>
                </span>
                <strong className="vlm-mono">{valueFormat(v)}</strong>
              </div>
            ) : null;
          })}
          {hovered.total === 0 && (
            <div className="vlm-row-between st-tooltip-row">
              <span>无记录</span>
            </div>
          )}
        </div>
      )}

      <div className="vlm-row-wrap st-legend" role="group" aria-label="图例筛选">
        {series.map(s => {
          const isHidden = Boolean(hidden[s.key]);
          const isDim = hoverSeries != null && hoverSeries !== s.key;
          return (
            <button
              key={s.key}
              type="button"
              className={`st-legend-btn${isHidden ? " is-hidden" : ""}${isDim ? " is-dim" : ""}`}
              aria-pressed={!isHidden}
              title={isHidden ? "点击显示该序列" : "点击隐藏该序列"}
              onMouseEnter={() => setHoverSeries(s.key)}
              onMouseLeave={() => setHoverSeries(null)}
              onClick={() => toggleSeries(s.key)}
            >
              <span className="st-swatch" style={{ background: s.color }} />
              <span>{s.label}</span>
            </button>
          );
        })}
      </div>
    </div>
  );
}

function StatsSortTh({
  sort,
  col,
  label,
  defaultDir = "desc",
  onToggle,
}: {
  sort: { key: string; dir: SortDir };
  col: string;
  label: string;
  defaultDir?: SortDir;
  onToggle: (col: string, defaultDir: SortDir) => void;
}) {
  const active = sort.key === col;
  return (
    <th aria-sort={sortAriaValue(active, sort.dir)}>
      <button
        type="button"
        className={`vlm-th-sort${active ? " is-active" : ""}`}
        onClick={() => onToggle(col, defaultDir)}
      >
        <span>{label}</span>
        <span>{sortGlyph(active, sort.dir)}</span>
      </button>
    </th>
  );
}

export function StatsView({ projects, user, authVersion }: StatsViewProps) {
  const initQs = useMemo(() => new URLSearchParams(location.search), []);
  const tzOffset = useMemo(() => -new Date().getTimezoneOffset(), []);
  const [granularity, setGranularity] = useState<UsageGranularity>(() => {
    const g = initQs.get("gran");
    return g === "hour" || g === "week" ? g : "day";
  });
  const [range, setRange] = useState(() => {
    const g = initQs.get("gran");
    const gran: UsageGranularity = g === "hour" || g === "week" ? g : "day";
    const r = initQs.get("range") || "";
    return RANGE_OPTIONS[gran].some(o => o.value === r) ? r : RANGE_OPTIONS[gran][0]!.value;
  });
  const [endAt, setEndAt] = useState<number | null>(() => {
    const v = Number(initQs.get("endAt"));
    return Number.isFinite(v) && v > 0 ? Math.floor(v) : null;
  });
  const [userId, setUserId] = useState(() => initQs.get("userId") || "");
  const [model, setModel] = useState(() => initQs.get("model") || "");
  const [projectId, setProjectId] = useState(() => initQs.get("sproj") || "");
  const [focusChart, setFocusChart] = useState<"token" | "output">("token");
  const [dualView, setDualView] = useState(false);
  const [outputMode, setOutputMode] = useState<"kind" | "domino" | "jobs">("kind");
  const [tokenMode, setTokenMode] = useState<"type" | "model">("type");
  const [tab, setTab] = useState<"model" | "user" | "project">("model");
  const [tableScope, setTableScope] = useState<"window" | "all">(() => (initQs.get("tscope") === "all" ? "all" : "window"));
  const [sort, setSort] = useState<{ key: string; dir: "asc" | "desc" }>({ key: "total", dir: "desc" });
  const [filterOpen, setFilterOpen] = useState(false);
  const filterWrapRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    replaceQueryParams({
      gran: granularity === "day" ? null : granularity,
      range: range === RANGE_OPTIONS[granularity][0]!.value ? null : range,
      endAt: endAt != null ? String(endAt) : null,
      userId: userId || null,
      model: model || null,
      sproj: projectId || null,
      tscope: tableScope === "all" ? "all" : null,
    });
  }, [granularity, range, endAt, userId, model, projectId, tableScope]);

  usePopoverDismiss(filterOpen, filterWrapRef, () => setFilterOpen(false));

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
    url: statsUrl,
    events: STATS_EVENTS,
    authVersion,
    sseDebounceMs: 3000,
    errorMessage: "无法加载统计数据。",
  });

  const shiftWindow = (dir: -1 | 1) => {
    if (!data) return;
    const span = data.window.to - data.window.from;
    if (dir < 0) setEndAt(data.window.from);
    else if (data.window.isLatest) setEndAt(null);
    else setEndAt(data.window.to + span);
  };

  const userOptions = useMemo(() => {
    const list = [{ value: "", label: "全部用户" }];
    if (user) list.push({ value: String(user.id), label: `仅看我的 (${user.displayName || user.username})` });
    for (const u of data?.availableUsers || []) {
      if (user && u.id === user.id) continue;
      list.push({ value: String(u.id), label: u.displayName === u.username ? u.username : `${u.displayName} (@${u.username})` });
    }
    return list;
  }, [data?.availableUsers, user]);
  const modelOptions = useMemo(
    () => [{ value: "", label: "全部模型" }, ...(data?.availableModels || []).map(m => ({ value: m, label: m }))],
    [data?.availableModels],
  );
  const projectOptions = useMemo(
    () => [{ value: "", label: "全部项目" }, ...projects.map(p => ({ value: p.id, label: `${p.id} · ${p.title}${p.status === "ARCHIVED" ? " (已归档)" : ""}` }))],
    [projects],
  );

  const activeFilters = useMemo(() => {
    const chips: { key: "user" | "model" | "project"; label: string; clear: () => void }[] = [];
    if (userId) {
      const found = data?.availableUsers.find(u => String(u.id) === userId);
      const name = user && String(user.id) === userId ? "我" : (found?.displayName || found?.username || `#${userId}`);
      chips.push({ key: "user", label: `用户: ${name}`, clear: () => setUserId("") });
    }
    if (model) chips.push({ key: "model", label: `模型: ${model}`, clear: () => setModel("") });
    if (projectId) {
      const proj = projects.find(p => p.id === projectId);
      chips.push({ key: "project", label: `项目: ${proj?.title || projectId}`, clear: () => setProjectId("") });
    }
    return chips;
  }, [userId, model, projectId, data?.availableUsers, user, projects]);

  const outputSeries: readonly ChartSeries[] = outputMode === "domino"
    ? [{ key: "regular", label: "常规通过", color: "var(--vl-m-jade)" }, { key: "domino", label: "自动多米诺", color: "var(--vl-m-celadon)" }]
    : outputMode === "jobs"
      ? [{ key: "passed", label: "作业通过", color: "var(--vl-m-jade)" }, { key: "failed", label: "作业失败", color: "var(--vl-m-cinnabar)" }]
      : CARD_KIND_SERIES;
  const outputData = useMemo<ChartDatum[]>(() => (data?.buckets || []).map(b =>
    outputMode === "domino"
      ? { ts: b.bucketStart, values: { regular: Math.max(0, b.cardsCompleted - b.cardsDomino), domino: b.cardsDomino }, total: b.cardsCompleted }
      : outputMode === "jobs"
        ? { ts: b.bucketStart, values: { passed: b.jobsPassed, failed: b.jobsFailed }, total: b.jobsPassed + b.jobsFailed }
        : { ts: b.bucketStart, values: b.cardsByKind, total: b.cardsCompleted },
  ), [data?.buckets, outputMode]);

  const tokenModelSeries = useMemo<ChartSeries[]>(() => {
    const list = (data?.topModels || []).map((m, i) => ({
      key: m,
      label: m,
      color: MODEL_PALETTE[i % (MODEL_PALETTE.length - 1)]!,
    }));
    if ((data?.buckets || []).some(b => (b.tokensByModel["其他"] || 0) > 0)) {
      list.push({ key: "其他", label: "其他", color: MODEL_PALETTE[MODEL_PALETTE.length - 1]! });
    }
    return list;
  }, [data?.topModels, data?.buckets]);

  const tokenData = useMemo<ChartDatum[]>(() => (data?.buckets || []).map(b => ({
    ts: b.bucketStart,
    values: tokenMode === "model"
      ? b.tokensByModel
      : { prompt: b.tokens.prompt, cached: b.tokens.cached, cacheWrite: b.tokens.cacheWrite, completion: b.tokens.completion },
    total: tokTotal(b.tokens),
  })), [data?.buckets, tokenMode]);

  const ov = data?.overview;
  const sum = data?.summary;
  const prev = data?.prevSummary;
  const ovTok = ov ? tokTotal(ov.tokens) : 0;
  const ovCache = ov ? cacheHitRate(ov.tokens) : null;
  const sumTok = sum ? tokTotal(sum.tokens) : 0;
  const prevTok = prev ? tokTotal(prev.tokens) : 0;
  const winCache = sum ? cacheHitRate(sum.tokens) : null;
  const prevCache = prev ? cacheHitRate(prev.tokens) : null;
  const winJobs = sum ? sum.jobsPassed + sum.jobsFailed + sum.jobsCancelled : 0;
  const winPassRate = sum && sum.jobsPassed + sum.jobsFailed > 0
    ? Math.round((sum.jobsPassed / (sum.jobsPassed + sum.jobsFailed)) * 100)
    : null;
  const winBuiltinCards = sum ? Math.max(0, sum.cardsCompleted - sum.cardsExternal) : 0;
  const modelTokSum = useMemo(
    () => (data?.byModel || []).reduce((a, m) => a + tokTotal(m.tokens), 0),
    [data?.byModel],
  );
  const topRailModels = useMemo(
    () => [...(data?.byModel || [])]
      .sort((a, b) => tokTotal(b.tokens) - tokTotal(a.tokens))
      .slice(0, 4),
    [data?.byModel],
  );
  const windowKindRows = useMemo(() => {
    if (!sum) return [];
    return CARD_KIND_SERIES
      .map(s => ({ key: s.key, label: s.label, color: s.color, value: sum.cardsByKind[s.key] || 0 }))
      .filter(r => r.value > 0)
      .sort((a, b) => b.value - a.value);
  }, [sum]);
  const railKindRows = useMemo(() => {
    if (windowKindRows.length <= 4) return windowKindRows;
    const head = windowKindRows.slice(0, 3);
    const otherVal = windowKindRows.slice(3).reduce((acc, r) => acc + r.value, 0);
    return [...head, { key: "OTHER", label: "其他", color: "var(--st-mist)", value: otherVal }];
  }, [windowKindRows]);

  const switchTab = (next: "model" | "user" | "project") => {
    setTab(next);
    setSort({ key: next === "model" ? "total" : "cards", dir: "desc" });
  };
  const sortList = <T,>(items: readonly T[], getters: Record<string, (x: T) => number | string | null>, fallback: string): T[] => {
    const fn = getters[sort.key] ?? getters[fallback]!;
    const mul = sort.dir === "desc" ? -1 : 1;
    return [...items].sort((a, b) => {
      const va = fn(a);
      const vb = fn(b);
      if (va == null || vb == null) return va == null && vb == null ? 0 : va == null ? 1 : -1;
      return typeof va === "string" && typeof vb === "string" ? va.localeCompare(vb) * mul : ((va as number) - (vb as number)) * mul;
    });
  };
  const sortedModels = useMemo(() => sortList(data?.byModel || [], {
    name: m => m.model,
    cards: m => m.cardsCompleted,
    total: m => tokTotal(m.tokens),
    cache: m => cacheHitRate(m.tokens),
    steps: m => m.stepCount,
    avg: m => (m.cardsCompleted > 0 && tokTotal(m.tokens) > 0 ? tokTotal(m.tokens) / m.cardsCompleted : null),
  }, "total"), [data?.byModel, sort]);
  const sortedUsers = useMemo(() => sortList(data?.byUser || [], {
    name: u => u.displayName || u.username,
    cards: u => u.cardsCompleted,
    tokens: u => u.totalTokens,
    steps: u => u.stepCount,
    jobs: u => u.jobsPassed,
  }, "cards"), [data?.byUser, sort]);
  const sortedProjects = useMemo(() => sortList(data?.byProject || [], {
    name: p => p.projectTitle || p.projectId,
    status: p => p.projectStatus,
    cards: p => p.cardsCompleted,
    tokens: p => p.totalTokens,
    lines: p => p.leanCodeLines,
  }, "cards"), [data?.byProject, sort]);

  const handleToggleSort = (col: string, defaultDir: SortDir) =>
    setSort(s => toggleSortState(s, col, defaultDir));

  const renderChartBlock = (kind: "token" | "output", compact: boolean, showSwitcher: boolean) => {
    const isToken = kind === "token";
    const chartProps = isToken
      ? {
          chartKey: `tok-${tokenMode}`,
          data: tokenData,
          series: tokenMode === "type" ? TOKEN_TYPE_SERIES : tokenModelSeries,
          valueFormat: formatTokens,
          emptyText: "当前窗口暂无 Token 记录",
        }
      : {
          chartKey: `out-${outputMode}`,
          data: outputData,
          series: outputSeries,
          minStep: 1,
          valueFormat: (v: number) => (v >= 1000 ? `${(v / 1000).toFixed(1)}k` : String(Math.round(v))),
        };
    return (
      <div className="st-chart-pair">
        <div className="vlm-row-wrap vlm-row-between st-chart-head">
          <div className="vlm-row st-chart-head-left">
            {showSwitcher ? (
              <div className="vlm-utabs" role="tablist" aria-label="切换趋势主图">
                <button type="button" role="tab" aria-selected={focusChart === "token"} className={`vlm-utab${focusChart === "token" ? " is-active" : ""}`} onClick={() => setFocusChart("token")}>
                  Token 消耗趋势
                </button>
                <button type="button" role="tab" aria-selected={focusChart === "output"} className={`vlm-utab${focusChart === "output" ? " is-active" : ""}`} onClick={() => setFocusChart("output")}>
                  产出与作业趋势
                </button>
              </div>
            ) : (
              <h3 className="st-chart-title">{isToken ? "Token 消耗趋势" : "产出与作业趋势"}</h3>
            )}
          </div>
          <div className="vlm-row-wrap">
            {isToken ? (
              <div className="vlm-seg" role="group" aria-label="Token 图展示维度">
                <button type="button" className={`vlm-seg-btn st-mode-btn${tokenMode === "type" ? " is-active" : ""}`} onClick={() => setTokenMode("type")}>按构成</button>
                <button type="button" className={`vlm-seg-btn st-mode-btn${tokenMode === "model" ? " is-active" : ""}`} onClick={() => setTokenMode("model")}>按模型 Top 5</button>
              </div>
            ) : (
              <div className="vlm-seg" role="group" aria-label="产出图展示维度">
                <button type="button" className={`vlm-seg-btn st-mode-btn${outputMode === "kind" ? " is-active" : ""}`} onClick={() => setOutputMode("kind")}>按卡型</button>
                <button type="button" className={`vlm-seg-btn st-mode-btn${outputMode === "domino" ? " is-active" : ""}`} onClick={() => setOutputMode("domino")}>常规/多米诺</button>
                <button type="button" className={`vlm-seg-btn st-mode-btn${outputMode === "jobs" ? " is-active" : ""}`} onClick={() => setOutputMode("jobs")}>Lean 作业</button>
              </div>
            )}
            {showSwitcher ? (
              <button type="button" className="vlm-btn vlm-btn-sm" onClick={() => setDualView(true)} title="同时展开两张趋势图">
                <Columns2 size={12} /> 双图
              </button>
            ) : !isToken ? (
              <button type="button" className="vlm-btn vlm-btn-sm" onClick={() => setDualView(false)} title="切回单图与构成快照侧栏">
                <LayoutGrid size={12} /> 单图
              </button>
            ) : null}
          </div>
        </div>
        <StackedBarChart
          key={chartProps.chartKey}
          data={chartProps.data}
          series={chartProps.series}
          granularity={data!.window.granularity}
          minStep={chartProps.minStep}
          valueFormat={chartProps.valueFormat}
          compact={compact}
          emptyText={chartProps.emptyText}
        />
      </div>
    );
  };

  return (
    <section className="vlm-page st-workspace" aria-label="全平台数据统计与 AI 用量看板">
      <header className="vlm-row-wrap vlm-row-between st-masthead">
        <div className="vlm-row-wrap st-masthead-title">
          <h1 className="vlm-masthead-title">数据统计</h1>
          <span className="st-masthead-sub vlm-mono">USAGE ANALYTICS · 全平台累计与时段观测</span>
        </div>

        <div className="vlm-row vlm-shrink-0">
          <div className="st-filter-anchor" ref={filterWrapRef}>
            <button
              type="button"
              className={`vlm-btn vlm-btn-icon st-icon-btn${filterOpen || activeFilters.length > 0 ? " is-active" : ""}`}
              aria-label="筛选条件"
              aria-expanded={filterOpen}
              title="筛选用户、模型与项目"
              onClick={() => setFilterOpen(v => !v)}
            >
              <SlidersHorizontal size={15} />
              {activeFilters.length > 0 && <span className="st-icon-count vlm-mono">{activeFilters.length}</span>}
            </button>

            {filterOpen && (
              <div className="vlm-popover is-right vlm-stack st-filter-popover" role="dialog" aria-label="筛选统计范围">
                <div className="vlm-row-between st-pop-head">
                  <strong>筛选条件</strong>
                  {activeFilters.length > 0 && (
                    <button
                      type="button"
                      className="st-pop-reset"
                      onClick={() => { setUserId(""); setModel(""); setProjectId(""); }}
                    >
                      重置全部
                    </button>
                  )}
                </div>
                <div className="vlm-stack st-pop-field">
                  <label>用户</label>
                  <VlSelect size="sm" searchable searchPlaceholder="搜索用户…" ariaLabel="按用户筛选统计" value={userId} options={userOptions} onChange={setUserId} />
                </div>
                <div className="vlm-stack st-pop-field">
                  <label>模型</label>
                  <VlSelect size="sm" searchable searchPlaceholder="搜索模型…" ariaLabel="按模型筛选统计" value={model} options={modelOptions} onChange={setModel} />
                </div>
                <div className="vlm-stack st-pop-field">
                  <label>项目</label>
                  <VlSelect size="sm" ariaLabel="按项目筛选统计" value={projectId} options={projectOptions} onChange={setProjectId} />
                </div>
                {model && <p className="st-pop-hint">按模型筛选仅统计内置托管 Agent 产出。</p>}
              </div>
            )}
          </div>

          <button
            type="button"
            className="vlm-btn vlm-btn-icon st-icon-btn"
            aria-label="立即刷新"
            title="立即刷新"
            disabled={busy}
            onClick={() => void refresh(true)}
          >
            <RefreshCw size={15} className={busy ? "st-spin" : undefined} />
          </button>
        </div>
      </header>

      {error && !data && (
        <div className="vlm-row-between st-error-bar" role="alert">
          <span>{error}</span>
          <button type="button" className="vl-btn sm" onClick={() => void refresh(true)}>重试加载</button>
        </div>
      )}

      {!data && !error ? (
        <div className="vlm-kpi-strip st-skel-row" role="status" aria-label="正在加载统计数据">
          {[1, 2, 3, 4].map(i => (
            <div key={i} className="vlm-stack">
              <span className="vl-inline-skel" style={{ width: 64, height: 11 }} />
              <span className="vl-inline-skel" style={{ width: 108, height: 22 }} />
            </div>
          ))}
        </div>
      ) : ov && sum && prev && (
        <>
          {/* Layer 0: All-Time Platform Hairline Ledger (Zero Cards, Zero Total Card Count) */}
          <section aria-label="全平台累计底账">
            <div className="vlm-kpi-strip st-ledger-4">
              <div className="vlm-stack st-metric-cell" tabIndex={0} role="group" aria-label="Lean 净代码资产" aria-describedby="st-pop-ov-code">
                <span className="vlm-row-between st-metric-k">
                  <span>Lean 净代码</span>
                  <span className="st-metric-hint vlm-mono">{ov.code.leanFiles.toLocaleString()} 文件</span>
                </span>
                <div className="vlm-kpi-val vlm-mono st-metric-v">
                  {ov.code.leanCodeLines.toLocaleString()}
                  <span className="st-metric-unit">行</span>
                </div>
                <MetricPopover
                  id="st-pop-ov-code"
                  title="Lean 代码资产"
                  badge="含归档"
                  rows={[
                    { label: "代码总行数", value: ov.code.leanTotalLines.toLocaleString() },
                    { label: "Lean 文件", value: ov.code.leanFiles.toLocaleString() },
                    { label: "形式化定理", value: ov.code.theorems.toLocaleString() },
                    { label: "定义与引理", value: ov.code.definitions.toLocaleString() },
                    ...(ov.code.noteFiles > 0 ? [{ label: "数学笔记", value: `${ov.code.noteFiles} 篇` }] : []),
                  ]}
                />
              </div>

              <div className="vlm-stack st-metric-cell" tabIndex={0} role="group" aria-label="累计通过卡片" aria-describedby="st-pop-ov-cards">
                <span className="vlm-row-between st-metric-k">
                  <span>累计通过卡片</span>
                  <span className="st-metric-hint vlm-mono">{ov.projectsTotal} 项目</span>
                </span>
                <div className="vlm-kpi-val vlm-mono st-metric-v">
                  {ov.cardsCompleted.toLocaleString()}
                  <span className="st-metric-unit">张</span>
                </div>
                <MetricPopover
                  id="st-pop-ov-cards"
                  title="任务与项目概况"
                  badge="动态增长"
                  rows={[
                    { label: "活跃中卡片", value: ov.cardsActive.toLocaleString() },
                    { label: "就绪待领卡", value: ov.cardsReady.toLocaleString() },
                    { label: "进行中项目", value: ov.projectsActive.toLocaleString() },
                    { label: "已完工项目", value: ov.projectsCompleted.toLocaleString() },
                    { label: "已归档项目", value: ov.projectsArchived.toLocaleString() },
                  ]}
                />
              </div>

              <div className="vlm-stack st-metric-cell" tabIndex={0} role="group" aria-label="累计 AI Token" aria-describedby="st-pop-ov-tok">
                <span className="vlm-row-between st-metric-k">
                  <span>累计 AI Token</span>
                  <span className="st-metric-hint vlm-mono">{ovCache != null ? `缓 ${ovCache.toFixed(1)}%` : "内置托管"}</span>
                </span>
                <div className="vlm-kpi-val vlm-mono st-metric-v">{formatTokens(ovTok)}</div>
                <MetricPopover
                  id="st-pop-ov-tok"
                  title="累计 Token 构成"
                  badge="内置托管"
                  bar={<SharpBar size="mini" segments={tokenBarSegments(ov.tokens)} total={ovTok} />}
                  rows={tokenRows(ov.tokens, true)}
                  foot={`精确 ${ovTok.toLocaleString()} · ${ov.totalAgentRuns.toLocaleString()} Run · ${ov.totalSteps.toLocaleString()} 步`}
                />
              </div>

              <div className="vlm-stack st-metric-cell is-align-right" tabIndex={0} role="group" aria-label="累计编译算力" aria-describedby="st-pop-ov-jobs">
                <span className="vlm-row-between st-metric-k">
                  <span>累计编译算力</span>
                  <span className="st-metric-hint vlm-mono">{ov.activeContributors} 人</span>
                </span>
                <div className="vlm-kpi-val vlm-mono st-metric-v">
                  {ov.totalJobsFinished.toLocaleString()}
                  <span className="st-metric-unit">次</span>
                </div>
                <MetricPopover
                  id="st-pop-ov-jobs"
                  title="全平台编译算力"
                  badge="历史累计"
                  rows={[
                    { label: "已完成作业", value: `${ov.totalJobsFinished.toLocaleString()} 次` },
                    { label: "累计编译耗时", value: durationMs(ov.totalJobDurationMs) },
                    { label: "完卡协作者", value: `${ov.activeContributors} 人` },
                  ]}
                />
              </div>
            </div>
          </section>

          {/* Time-Window Chapter */}
          <section className="vlm-stack st-window-section" aria-label="时段趋势与分布">
            <div className="vlm-row-wrap vlm-row-between st-window-bar">
              <div className="vlm-row-wrap st-window-left">
                <h2 className="st-chapter-title">时段趋势</h2>
                <div className="st-window-pager" role="group" aria-label="时间窗口翻页">
                  <button
                    type="button"
                    className="st-pager-btn"
                    aria-label="上一时间窗口"
                    title="上一时间窗口"
                    onClick={() => shiftWindow(-1)}
                  >
                    <ChevronLeft size={13} />
                  </button>
                  <span className="st-pager-span vlm-mono">{fmtWindow(data.window.from, data.window.to, data.window.granularity)}</span>
                  <button
                    type="button"
                    className="st-pager-btn"
                    aria-label="下一时间窗口"
                    title="下一时间窗口"
                    disabled={data.window.isLatest}
                    onClick={() => shiftWindow(1)}
                  >
                    <ChevronRight size={13} />
                  </button>
                  {!data.window.isLatest && (
                    <button
                      type="button"
                      className="st-pager-latest"
                      onClick={() => setEndAt(null)}
                    >
                      最新
                    </button>
                  )}
                </div>
                {activeFilters.length > 0 && (
                  <div className="vlm-row-wrap vlm-gap-sm">
                    {activeFilters.map(f => (
                      <button key={f.key} type="button" className="vlm-stamp vlm-tone-celadon vlm-mono st-af-chip" onClick={f.clear} title="点击移除筛选">
                        <span>{f.label}</span>
                        <X size={11} />
                      </button>
                    ))}
                    {activeFilters.length >= 2 && (
                      <button type="button" className="st-af-clear" onClick={() => { setUserId(""); setModel(""); setProjectId(""); }}>
                        清空
                      </button>
                    )}
                  </div>
                )}
              </div>

              <div className="vlm-row-wrap vlm-shrink-0 st-window-right">
                <div className="vlm-seg" role="group" aria-label="统计时间粒度">
                  {(["hour", "day", "week"] as const).map(g => (
                    <button
                      key={g}
                      type="button"
                      className={`vlm-seg-btn st-gran-btn${granularity === g ? " is-active" : ""}`}
                      aria-pressed={granularity === g}
                      onClick={() => { setGranularity(g); setRange(RANGE_OPTIONS[g][0]!.value); setEndAt(null); }}
                    >
                      {g === "hour" ? "时" : g === "day" ? "日" : "周"}
                    </button>
                  ))}
                </div>
                <span className="vlm-masthead-sep" aria-hidden="true" />
                <div className="vlm-utabs" role="group" aria-label="统计时间跨度">
                  {RANGE_OPTIONS[granularity].map(o => (
                    <button
                      key={o.value}
                      type="button"
                      className={`vlm-utab vlm-mono${range === o.value ? " is-active" : ""}`}
                      aria-pressed={range === o.value}
                      onClick={() => { setRange(o.value); setEndAt(null); }}
                    >
                      {o.label}
                    </button>
                  ))}
                </div>
              </div>
            </div>

            {/* 5-Column Hairline Window KPI Strip (Clickable to focus chart + Hover Popovers) */}
            <div className="vlm-kpi-strip st-kpi-5">
              {(() => {
                const d = deltaPct(sum.cardsCompleted, prev.cardsCompleted);
                const focused = !dualView && focusChart === "output" && outputMode !== "jobs";
                return (
                  <div className={`vlm-stack st-metric-cell${focused ? " is-focused" : ""}`}>
                    <button
                      type="button"
                      className="vlm-stack st-metric-trigger"
                      aria-describedby="st-pop-win-cards"
                      onClick={() => { setFocusChart("output"); if (outputMode === "jobs") setOutputMode("kind"); }}
                    >
                      <span className="vlm-row-between st-metric-k">
                        <span>通过卡片</span>
                        <span className={`st-metric-delta vlm-mono ${d.cls}`}>{d.text}</span>
                      </span>
                      <div className="vlm-kpi-val vlm-mono st-metric-v">{sum.cardsCompleted.toLocaleString()}</div>
                    </button>
                    <MetricPopover
                      id="st-pop-win-cards"
                      title="窗口通过卡片明细"
                      rows={[
                        { label: "常规通过", value: Math.max(0, sum.cardsCompleted - sum.cardsDomino).toLocaleString() },
                        { label: "自动多米诺", value: sum.cardsDomino.toLocaleString() },
                        { label: "外部 CLI / MCP", value: sum.cardsExternal.toLocaleString() },
                        ...(sum.splitsApplied > 0 ? [{ label: "拆卡应用", value: sum.splitsApplied.toLocaleString() }] : []),
                        ...(sum.refutationsPassed > 0 ? [{ label: "证伪通过", value: sum.refutationsPassed.toLocaleString() }] : []),
                      ]}
                      foot={windowKindRows.length > 0 ? windowKindRows.map(r => `${r.label} ${r.value}`).join(" · ") : undefined}
                    />
                  </div>
                );
              })()}

              {(() => {
                const d = deltaPct(sumTok, prevTok);
                const focused = !dualView && focusChart === "token";
                return (
                  <div className={`vlm-stack st-metric-cell${focused ? " is-focused" : ""}`}>
                    <button type="button" className="vlm-stack st-metric-trigger" aria-describedby="st-pop-win-tok" onClick={() => setFocusChart("token")}>
                      <span className="vlm-row-between st-metric-k">
                        <span>窗口 Token</span>
                        <span className={`st-metric-delta vlm-mono ${d.cls}`}>{d.text}</span>
                      </span>
                      <div className="vlm-kpi-val vlm-mono st-metric-v">{formatTokens(sumTok)}</div>
                    </button>
                    <MetricPopover
                      id="st-pop-win-tok"
                      title="窗口 Token 构成"
                      bar={<SharpBar size="mini" segments={tokenBarSegments(sum.tokens)} total={sumTok} />}
                      rows={tokenRows(sum.tokens)}
                      foot={`精确 ${sumTok.toLocaleString()}`}
                    />
                  </div>
                );
              })()}

              {(() => {
                const d = deltaPp(winCache, prevCache);
                return (
                  <div className="vlm-stack st-metric-cell">
                    <button type="button" className="vlm-stack st-metric-trigger" aria-describedby="st-pop-win-cache" onClick={() => { setFocusChart("token"); setTokenMode("type"); }}>
                      <span className="vlm-row-between st-metric-k">
                        <span>缓存命中率</span>
                        {d && <span className={`st-metric-delta vlm-mono ${d.cls}`}>{d.text}</span>}
                      </span>
                      <div className="vlm-kpi-val vlm-mono st-metric-v">{winCache != null ? `${winCache.toFixed(1)}%` : "—"}</div>
                    </button>
                    <MetricPopover
                      id="st-pop-win-cache"
                      title="缓存效率明细"
                      rows={[
                        { label: "缓存读取", swatch: "var(--vl-m-jade)", value: formatTokens(sum.tokens.cached) },
                        { label: "未缓存输入", swatch: "var(--vl-m-celadon)", value: formatTokens(sum.tokens.prompt) },
                        { label: "缓存写入", swatch: "var(--vl-m-ochre)", value: formatTokens(sum.tokens.cacheWrite) },
                        { label: "命中率基数", value: formatTokens(sum.tokens.prompt + sum.tokens.cached + sum.tokens.cacheWrite) },
                      ]}
                    />
                  </div>
                );
              })()}

              {(() => {
                const d = deltaPct(sum.stepCount, prev.stepCount);
                return (
                  <div className="vlm-stack st-metric-cell is-align-right">
                    <button type="button" className="vlm-stack st-metric-trigger" aria-describedby="st-pop-win-steps" onClick={() => setFocusChart("token")}>
                      <span className="vlm-row-between st-metric-k">
                        <span>LLM 步数</span>
                        <span className={`st-metric-delta vlm-mono ${d.cls}`}>{d.text}</span>
                      </span>
                      <div className="vlm-kpi-val vlm-mono st-metric-v">{sum.stepCount.toLocaleString()}</div>
                    </button>
                    <MetricPopover
                      id="st-pop-win-steps"
                      title="推理步数与单卡效率"
                      rows={[
                        { label: "总推理步数", value: sum.stepCount.toLocaleString() },
                        { label: "内置通过卡", value: winBuiltinCards.toLocaleString() },
                        { label: "单卡均耗(内置)", value: winBuiltinCards > 0 && sumTok > 0 ? formatTokens(sumTok / winBuiltinCards) : "—" },
                      ]}
                    />
                  </div>
                );
              })()}

              {(() => {
                const d = deltaPct(winJobs, prev.jobsPassed + prev.jobsFailed + prev.jobsCancelled);
                const focused = !dualView && focusChart === "output" && outputMode === "jobs";
                return (
                  <div className={`vlm-stack st-metric-cell is-align-right${focused ? " is-focused" : ""}`}>
                    <button type="button" className="vlm-stack st-metric-trigger" aria-describedby="st-pop-win-jobs" onClick={() => { setFocusChart("output"); setOutputMode("jobs"); }}>
                      <span className="vlm-row-between st-metric-k">
                        <span>Lean 作业</span>
                        <span className={`st-metric-delta vlm-mono ${d.cls}`}>{d.text}</span>
                      </span>
                      <div className="vlm-kpi-val vlm-mono st-metric-v">
                        {sum.jobsPassed.toLocaleString()}
                        <span className="st-metric-unit">/ {winJobs.toLocaleString()}</span>
                      </div>
                    </button>
                    <MetricPopover
                      id="st-pop-win-jobs"
                      title="窗口 Lean 作业明细"
                      badge={winPassRate != null ? `通过率 ${winPassRate}%` : "无终态"}
                      rows={[
                        { label: "通过作业", swatch: "var(--vl-m-jade)", value: sum.jobsPassed.toLocaleString() },
                        { label: "失败作业", swatch: "var(--vl-m-cinnabar)", value: sum.jobsFailed.toLocaleString() },
                        { label: "取消作业", swatch: "var(--st-mist)", value: sum.jobsCancelled.toLocaleString() },
                        { label: "窗口累计耗时", value: durationMs(sum.jobDurationMs) },
                      ]}
                    />
                  </div>
                );
              })()}
            </div>

            {/* Asymmetric Focal Chart + Right Composition Rail */}
            <div className={`st-stage${dualView ? " is-dual" : ""}`}>
              <div className="vlm-stack st-chart-col">
                {dualView ? (
                  <>
                    {renderChartBlock("token", true, false)}
                    {renderChartBlock("output", true, false)}
                  </>
                ) : (
                  renderChartBlock(focusChart, false, true)
                )}
              </div>

              {!dualView && (
                <aside className="vlm-stack vlm-gap-lg st-rail" aria-label="本窗构成快照">
                  <div className="vlm-stack st-rail-block">
                    <div className="vlm-row-between st-rail-head">
                      <span>本窗 Token 构成</span>
                      <span className="vlm-num">{formatTokens(sumTok)}</span>
                    </div>
                    <SharpBar segments={tokenBarSegments(sum.tokens)} total={sumTok} />
                    <div className="vlm-stack vlm-gap-xs">
                      {TOKEN_TYPE_SERIES.map(s => {
                        const v = sum.tokens[s.key as keyof TokenUsage];
                        return (
                          <div key={s.key} className="vlm-row-between st-rail-row">
                            <span className="vlm-row vlm-gap-sm vlm-trunc">
                              <span className="st-swatch" style={{ background: s.color }} />
                              <span>{s.label}</span>
                            </span>
                            <span className="vlm-row vlm-shrink-0 vlm-mono st-rail-val">
                              {formatTokens(v)}
                              <em>{fmtShare(v, sumTok)}</em>
                            </span>
                          </div>
                        );
                      })}
                    </div>
                  </div>

                  <div className="vlm-stack st-rail-block">
                    <div className="vlm-row-between st-rail-head">
                      <span>产出构成</span>
                      <span className="vlm-num">{sum.cardsCompleted.toLocaleString()} 张</span>
                    </div>
                    {railKindRows.length > 0 ? (
                      <>
                        <SharpBar segments={railKindRows} total={sum.cardsCompleted} />
                        <div className="vlm-stack vlm-gap-xs">
                          {railKindRows.map(r => (
                            <div key={r.key} className="vlm-row-between st-rail-row">
                              <span className="vlm-row vlm-gap-sm vlm-trunc">
                                <span className="st-swatch" style={{ background: r.color }} />
                                <span>{r.label}</span>
                              </span>
                              <span className="vlm-row vlm-shrink-0 vlm-mono st-rail-val">
                                {r.value.toLocaleString()}
                                <em>{fmtShare(r.value, sum.cardsCompleted)}</em>
                              </span>
                            </div>
                          ))}
                        </div>
                      </>
                    ) : (
                      <p className="st-rail-empty">当前窗口暂无通过卡片。</p>
                    )}
                  </div>

                  <div className="vlm-stack st-rail-block">
                    <div className="vlm-row-between st-rail-head">
                      <span>活跃模型占比</span>
                    </div>
                    {topRailModels.length > 0 ? (
                      <div className="vlm-stack vlm-gap-xs">
                        {topRailModels.map((m, idx) => {
                          const tot = tokTotal(m.tokens);
                          const share = modelTokSum > 0 ? (tot / modelTokSum) * 100 : 0;
                          const sel = model === m.model;
                          return (
                            <button
                              key={m.model}
                              type="button"
                              className={`vlm-stack st-rail-model-btn${sel ? " is-selected" : ""}`}
                              onClick={() => setModel(sel ? "" : m.model)}
                            >
                              <span className="vlm-row-between vlm-mono st-rail-model-top">
                                <code className="vlm-trunc" title={m.model}>{m.model}</code>
                                <span>{share.toFixed(1)}%</span>
                              </span>
                              <SharpBar
                                size="mini"
                                segments={[{ key: m.model, value: tot, color: MODEL_PALETTE[idx % (MODEL_PALETTE.length - 1)]! }]}
                                total={modelTokSum}
                              />
                            </button>
                          );
                        })}
                      </div>
                    ) : (
                      <p className="st-rail-empty">暂无内置模型记录。</p>
                    )}
                  </div>
                </aside>
              )}
            </div>
          </section>

          {/* Open Hairline Breakdown Ledger */}
          <section className="vlm-stack vlm-gap-md st-ledger-section" aria-label="统计明细分组台账">
            <div className="vlm-row-wrap vlm-row-between st-ledger-head">
              <div className="vlm-utabs" role="tablist" aria-label="统计明细分组维度">
                {([
                  ["model", "按模型", data.byModel.length],
                  ["user", "按用户", data.byUser.length],
                  ["project", "按项目", data.byProject.length],
                ] as const).map(([key, label, count]) => (
                  <button
                    key={key}
                    type="button"
                    role="tab"
                    aria-selected={tab === key}
                    className={`vlm-utab${tab === key ? " is-active" : ""}`}
                    onClick={() => switchTab(key)}
                  >
                    <span>{label}</span>
                    <span className="st-utab-count vlm-mono">{count}</span>
                  </button>
                ))}
              </div>

              <div className="vlm-row-wrap st-ledger-head-right">
                {tab === "model" && tableScope === "window" && !model && sum.cardsExternal > 0 && (
                  <span className="st-ledger-note vlm-mono">另有 {sum.cardsExternal} 张来自外部 CLI/MCP</span>
                )}
                <div className="vlm-seg" role="group" aria-label="明细表统计口径">
                  <button type="button" className={`vlm-seg-btn st-gran-btn${tableScope === "window" ? " is-active" : ""}`} onClick={() => setTableScope("window")}>当前窗口</button>
                  <button type="button" className={`vlm-seg-btn st-gran-btn${tableScope === "all" ? " is-active" : ""}`} onClick={() => setTableScope("all")}>全部历史</button>
                </div>
              </div>
            </div>

            <div className="st-table-wrap">
              <table className="vlm-table st-table">
                <thead>
                  {tab === "model" ? (
                    <tr>
                      <StatsSortTh sort={sort} col="name" label="模型" defaultDir="asc" onToggle={handleToggleSort} />
                      <StatsSortTh sort={sort} col="cards" label="通过卡数" onToggle={handleToggleSort} />
                      <StatsSortTh sort={sort} col="total" label="总 Token" onToggle={handleToggleSort} />
                      <th>Token 构成</th>
                      <StatsSortTh sort={sort} col="cache" label="缓存率" onToggle={handleToggleSort} />
                      <StatsSortTh sort={sort} col="steps" label="步数" onToggle={handleToggleSort} />
                      <StatsSortTh sort={sort} col="avg" label="单卡均耗" onToggle={handleToggleSort} />
                      <th>占比</th>
                    </tr>
                  ) : tab === "user" ? (
                    <tr>
                      <StatsSortTh sort={sort} col="name" label="协作者" defaultDir="asc" onToggle={handleToggleSort} />
                      <StatsSortTh sort={sort} col="cards" label="通过卡数" onToggle={handleToggleSort} />
                      <StatsSortTh sort={sort} col="tokens" label={tableScope === "all" ? "累计 Token" : "窗口 Token"} onToggle={handleToggleSort} />
                      <StatsSortTh sort={sort} col="steps" label="LLM 步数" onToggle={handleToggleSort} />
                      <StatsSortTh sort={sort} col="jobs" label="作业通过" onToggle={handleToggleSort} />
                    </tr>
                  ) : (
                    <tr>
                      <StatsSortTh sort={sort} col="name" label="项目" defaultDir="asc" onToggle={handleToggleSort} />
                      <StatsSortTh sort={sort} col="status" label="状态" defaultDir="asc" onToggle={handleToggleSort} />
                      <StatsSortTh sort={sort} col="cards" label="通过卡数" onToggle={handleToggleSort} />
                      <StatsSortTh sort={sort} col="tokens" label={tableScope === "all" ? "累计 Token" : "窗口 Token"} onToggle={handleToggleSort} />
                      <StatsSortTh sort={sort} col="lines" label="Lean 净代码行" onToggle={handleToggleSort} />
                    </tr>
                  )}
                </thead>
                <tbody>
                  {tab === "model" && (sortedModels.length ? sortedModels.map(m => {
                    const tot = tokTotal(m.tokens);
                    const rate = cacheHitRate(m.tokens);
                    const share = modelTokSum > 0 ? Math.round((tot / modelTokSum) * 1000) / 10 : 0;
                    const sel = model === m.model;
                    const compTip = `缓读 ${formatTokens(m.tokens.cached)} · 未缓存输入 ${formatTokens(m.tokens.prompt)} · 缓写 ${formatTokens(m.tokens.cacheWrite)} · 输出 ${formatTokens(m.tokens.completion)}`;
                    return (
                      <tr
                        key={m.model}
                        tabIndex={0}
                        className={sel ? "is-selected" : undefined}
                        onClick={() => setModel(sel ? "" : m.model)}
                        onKeyDown={e => { if (e.key === "Enter" || e.key === " ") { e.preventDefault(); setModel(sel ? "" : m.model); } }}
                      >
                        <td><code style={{ color: "var(--vl-m-ink)", fontWeight: 600 }}>{m.model}</code></td>
                        <td className="vlm-mono">{m.cardsCompleted.toLocaleString()}</td>
                        <td className="vlm-mono" title={tot.toLocaleString()} style={{ color: "var(--vl-m-ink)", fontWeight: 600 }}>{formatTokens(tot)}</td>
                        <td>
                          <span className="vlm-stack vlm-gap-xs st-cell-comp">
                            <SharpBar segments={tokenBarSegments(m.tokens)} total={tot} title={compTip} />
                          </span>
                        </td>
                        <td className="vlm-mono">{rate != null ? `${rate.toFixed(1)}%` : "—"}</td>
                        <td className="vlm-mono">{m.stepCount.toLocaleString()}</td>
                        <td className="vlm-mono">{m.cardsCompleted > 0 && tot > 0 ? formatTokens(tot / m.cardsCompleted) : "—"}</td>
                        <td>
                          <span className="vlm-row vlm-mono st-cell-share">
                            <SharpBar size="thin" segments={[{ key: m.model, value: share, color: "var(--vl-m-celadon)" }]} total={100} />
                            <span>{share.toFixed(1)}%</span>
                          </span>
                        </td>
                      </tr>
                    );
                  }) : (
                    <tr className="is-empty"><td colSpan={8} style={{ textAlign: "center", padding: 28, color: "var(--vl-m-muted)" }}>暂无内置模型统计记录。</td></tr>
                  ))}

                  {tab === "user" && (sortedUsers.length ? sortedUsers.map(u => {
                    const sel = userId === String(u.userId);
                    return (
                      <tr
                        key={u.userId}
                        tabIndex={0}
                        className={sel ? "is-selected" : undefined}
                        onClick={() => setUserId(sel ? "" : String(u.userId))}
                        onKeyDown={e => { if (e.key === "Enter" || e.key === " ") { e.preventDefault(); setUserId(sel ? "" : String(u.userId)); } }}
                      >
                        <td>
                          <span className="vlm-row st-cell-primary">
                            <UserIcon size={13} style={{ color: "var(--vl-m-muted)" }} />
                            <span>{u.displayName}</span>
                            {u.displayName !== u.username && <span className="vlm-mono" style={{ fontSize: 11.5, color: "var(--vl-m-muted)", fontWeight: 400 }}>@{u.username}</span>}
                          </span>
                        </td>
                        <td className="vlm-mono" style={{ color: "var(--vl-m-ink)", fontWeight: 600 }}>{u.cardsCompleted.toLocaleString()}</td>
                        <td className="vlm-mono" title={u.totalTokens.toLocaleString()}>{formatTokens(u.totalTokens)}</td>
                        <td className="vlm-mono">{u.stepCount.toLocaleString()}</td>
                        <td className="vlm-mono">{u.jobsPassed.toLocaleString()}</td>
                      </tr>
                    );
                  }) : (
                    <tr className="is-empty"><td colSpan={5} style={{ textAlign: "center", padding: 28, color: "var(--vl-m-muted)" }}>暂无用户产出或用量记录。</td></tr>
                  ))}

                  {tab === "project" && (sortedProjects.length ? sortedProjects.map(p => {
                    const sel = projectId === p.projectId;
                    const stTone = p.projectStatus === "COMPLETED" ? "vlm-tone-jade" : p.projectStatus === "ARCHIVED" ? "vlm-tone-muted" : "vlm-tone-celadon";
                    return (
                      <tr
                        key={p.projectId}
                        tabIndex={0}
                        className={sel ? "is-selected" : undefined}
                        onClick={() => setProjectId(sel ? "" : p.projectId)}
                        onKeyDown={e => { if (e.key === "Enter" || e.key === " ") { e.preventDefault(); setProjectId(sel ? "" : p.projectId); } }}
                      >
                        <td>
                          <span className="vlm-row st-cell-primary">
                            <span>{p.projectTitle}</span>
                            <code className="vlm-mono" style={{ fontSize: 11.5, color: "var(--vl-m-muted)", fontWeight: 400 }}>{p.projectId}</code>
                          </span>
                        </td>
                        <td>
                          <span className={`vlm-row vlm-gap-xs st-status-tag ${stTone}`}>
                            <i className="vlm-dot" aria-hidden="true" />
                            <span>{PROJECT_STATUS_LABELS[p.projectStatus] || p.projectStatus}</span>
                          </span>
                        </td>
                        <td className="vlm-mono" style={{ color: "var(--vl-m-ink)", fontWeight: 600 }}>{p.cardsCompleted.toLocaleString()}</td>
                        <td className="vlm-mono" title={p.totalTokens.toLocaleString()}>{formatTokens(p.totalTokens)}</td>
                        <td className="vlm-mono">{p.leanCodeLines.toLocaleString()}</td>
                      </tr>
                    );
                  }) : (
                    <tr className="is-empty"><td colSpan={5} style={{ textAlign: "center", padding: 28, color: "var(--vl-m-muted)" }}>暂无项目产出或用量记录。</td></tr>
                  ))}
                </tbody>
              </table>
            </div>
          </section>
        </>
      )}
    </section>
  );
}
