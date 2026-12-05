import { PerformanceDetails } from "./PerformanceDetails";
import { useEffect, useState } from "react";
import { apiFetch, sseEventsUrl } from "./api";
import type { OpsJobRow, QueueMetricsResponse } from "./schema";
import type { Page } from "./DashboardPages";

export function useQueueMetrics() {
  const [value, setValue] = useState<QueueMetricsResponse>();
  const [error, setError] = useState("");
  useEffect(() => {
    let live = true;
    let inflight = false;
    const controller = new AbortController();
    async function load() {
      if (inflight || document.hidden) return;
      inflight = true;
      try {
        const next = await apiFetch<QueueMetricsResponse>("/api/queue-metrics", {
          cache: "no-store",
          signal: AbortSignal.any([controller.signal, AbortSignal.timeout(20000)]),
        });
        if (!next.windows || !Number.isFinite(next.at)) throw Error();
        if (live) {
          setValue(next);
          setError("");
        }
      } catch {
        if (live) setError("暂时无法更新队列观测，正在重试。");
      } finally {
        inflight = false;
      }
    }
    void load();
    const es = new EventSource(sseEventsUrl("/api/events"));
    const onEvt = () => { void load(); };
    es.addEventListener("jobs_changed", onEvt);
    const timer = setInterval(load, 30000);
    document.addEventListener("visibilitychange", load);
    return () => {
      live = false;
      controller.abort();
      es.close();
      clearInterval(timer);
      document.removeEventListener("visibilitychange", load);
    };
  }, []);
  return { value, error };
}

export function duration(seconds: number | null | undefined) {
  if (seconds == null || !Number.isFinite(seconds) || seconds < 0) return "—";
  const n = Math.round(seconds);
  if (n < 60) return n + " 秒";
  if (n < 3600) return Math.floor(n / 60) + " 分 " + (n % 60) + " 秒";
  return Math.floor(n / 3600) + " 小时 " + Math.floor((n % 3600) / 60) + " 分";
}

export const clockTime = (epoch: number | null | undefined) =>
  epoch == null
    ? "—"
    : new Date(epoch * 1000).toLocaleString("zh-CN", {
        month: "2-digit",
        day: "2-digit",
        hour: "2-digit",
        minute: "2-digit",
        second: "2-digit",
        hour12: false,
      });

const phaseLabels: Record<string, string> = {
  queued: "排队等待",
  syncing: "同步源码",
  source_check: "源码安全检查",
  seeding: "恢复构建种子",
  compiling: "编译检查",
  full_build: "完整构建",
  axiom_audit: "显式公理审计",
  finished: "已完成",
};

function LiveQueues({
  value,
  onNavigate,
}: {
  value?: QueueMetricsResponse;
  onNavigate?: (page: Page) => void;
}) {
  const lanes: readonly [string, OpsJobRow[] | undefined][] = [
    ["正式验收", value?.formalActive],
    ["普通诊断与拆卡预检", value?.ordinaryActive],
  ];
  return (
    <section aria-label="当前积压">
      <h2>当前积压</h2>
      <div className="perf-live">
        {lanes.map(([title, rows]) => {
          if (!rows || !value) return <article key={title}><h3>{title}</h3><p>正在读取队列…</p></article>;
          const waiting = rows.filter(r => r.state === "queued");
          const active = rows.filter(r => r.state === "running" || r.state === "dispatching");
          const pending = waiting[0];
          const longest = active.filter(r => r.startedAt != null).sort((a, b) => a.startedAt! - b.startedAt!)[0];
          return (
            <article key={title}>
              <h3>{title}</h3>
              <p>{active.length} 个处理中 · {waiting.length} 个排队</p>
              {pending && (
                <small>
                  等待最久 · {pending.projectId}:{pending.cardCode} · {duration(value.at - pending.createdAt)}
                </small>
              )}
              {longest && (
                <small>
                  处理最久 · {longest.projectId}:{longest.cardCode} · {duration(value.at - longest.startedAt!)}
                  {longest.phase ? ` · ${phaseLabels[longest.phase] || longest.phase}` : ""}
                </small>
              )}
              {rows.length > 0 && onNavigate && (
                <p>
                  <button type="button" className="vl-link-btn" onClick={() => onNavigate("operations")}>
                    查看当前请求 ↗
                  </button>
                </p>
              )}
            </article>
          );
        })}
      </div>
    </section>
  );
}

export function QueueMetrics({
  onSelect,
  onNavigate,
}: {
  onSelect?: (cardCode: string, projectId?: string) => void;
  onNavigate?: (page: Page) => void;
}) {
  const { value, error } = useQueueMetrics();
  const [hours, setHours] = useState("24");
  const periods = [["1", "1 小时"], ["24", "24 小时"], ["168", "7 天"]] as const;
  const win = value?.windows[hours];
  const rows = [
    ["ordinary", "普通诊断与预检", win?.ordinary],
    ["formal", "正式验收", win?.formal],
  ] as const;

  return (
    <section className="page-sheet performance">
      <header className="page-heading">
        <h1>性能监控</h1>
        <div className="segment" role="group" aria-label="统计时间范围">
          {periods.map(([id, label]) => (
            <button key={id} aria-pressed={hours === id} onClick={() => setHours(id)}>{label}</button>
          ))}
        </div>
      </header>
      <p className="measure-time">{value ? "实时 PostgreSQL 聚合统计 · 更新于 " + clockTime(value.at) : "正在读取队列观测…"}</p>
      {error && <p role="status" className="notice">{error}</p>}
      <h2>队列耗时</h2>
      <div className="performance-grid">
        {rows.map(([key, title, stats]) => (
          <section key={key} className="performance-block">
            <h3>{title}</h3>
            <dl>
              {([["wait", "等待时间"], ["run", "处理时间"]] as const).map(([field, name]) => (
                <div key={field}>
                  <dt>{name}</dt>
                  <dd><strong>{duration(stats?.[field].mean)}</strong><span>平均</span></dd>
                  <dd><b>{duration(stats?.[field].p90)}</b><span>P90</span></dd>
                  <dd className="sample-count">{stats ? stats[field].n : "—"} 个有效样本</dd>
                </div>
              ))}
            </dl>
            <p>{stats ? `结束 ${stats.total} 个请求，其中${key === "formal" ? "集成" : "通过"} ${stats.success} 个` : "正在读取…"}</p>
          </section>
        ))}
      </div>
      <LiveQueues value={value} onNavigate={onNavigate} />
      <PerformanceDetails
        at={value?.at}
        windowData={win}
        format={duration}
        onSelect={onSelect}
      />
      <details className="method" open>
        <summary>统计口径</summary>
        <p>所有窗口均值与 P90 均由 PostgreSQL `PERCENTILE_CONT(0.9)` 直接在数据库全量聚合计算，不受内存条数截断影响。等待从入队算到实际开始，处理从实际开始算到结束。</p>
      </details>
    </section>
  );
}
