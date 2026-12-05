import { useCallback, useState } from "react";
import { PerformanceDetails } from "./PerformanceDetails";
import { apiFetch } from "./api";
import { JOB_PHASE_LABELS } from "./domain";
import { clockTime, duration } from "./format";
import type { Page } from "./navigation";
import type { OpsJobRow, QueueMetricsResponse } from "./schema";
import { useSseEvents } from "./useSseEvents";

const QUEUE_EVENTS = ["jobs_changed"] as const;

export function useQueueMetrics(authVersion = 0) {
  const [value, setValue] = useState<QueueMetricsResponse>();
  const [error, setError] = useState("");

  const onRefresh = useCallback(async (signal: AbortSignal) => {
    try {
      const next = await apiFetch<QueueMetricsResponse>("/api/queue-metrics", {
        cache: "no-store",
        signal: AbortSignal.any([signal, AbortSignal.timeout(20_000)]),
      });
      if (!next.windows || !Number.isFinite(next.at)) throw Error();
      if (!signal.aborted) {
        setValue(next);
        setError("");
      }
    } catch {
      if (!signal.aborted) setError("暂时无法更新队列观测，正在重试。");
    }
  }, []);

  useSseEvents({
    events: QUEUE_EVENTS,
    authVersion,
    pollMs: 30_000,
    onRefresh,
  });

  return { value, error };
}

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
                  {longest.phase ? ` · ${JOB_PHASE_LABELS[longest.phase] || longest.phase}` : ""}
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
  authVersion = 0,
  onSelect,
  onNavigate,
}: {
  authVersion?: number;
  onSelect?: (cardCode: string, projectId?: string) => void;
  onNavigate?: (page: Page) => void;
}) {
  const { value, error } = useQueueMetrics(authVersion);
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
