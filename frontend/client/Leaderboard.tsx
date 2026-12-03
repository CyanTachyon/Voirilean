import { useEffect, useMemo, useState } from "react";
import { apiFetch } from "./api";

export type Contribution = {
  task: string; commit: string; author: { name: string; email: string };
  session?: string; createdAt?: string; updatedAt?: string;
};
export type ContributionReport = {
  version: 1; head: string; generatedAt: string; completed: string[]; contributions: Contribution[];
};

const revOrSha = /^[A-Za-z0-9_-]{8,128}$/;
function isReport(value: unknown): value is ContributionReport {
  if (!value || typeof value !== "object") return false;
  const report = value as Partial<ContributionReport>;
  return report.version === 1 && typeof report.head === "string" && revOrSha.test(report.head)
    && typeof report.generatedAt === "string" && Number.isFinite(Date.parse(report.generatedAt))
    && Array.isArray(report.completed) && report.completed.every(id => typeof id === "string" && id.length > 0)
    && Array.isArray(report.contributions) && report.contributions.every(row =>
      row && typeof row.task === "string" && typeof row.commit === "string" && revOrSha.test(row.commit)
      && row.author && typeof row.author.name === "string" && typeof row.author.email === "string"
      && [row.session, row.createdAt, row.updatedAt].every(field => field === undefined || field === null || typeof field === "string"));
}

type Entry = { key: string; name: string; email: string; count: number; durationMs: number; timed: number; tasks: string[] };

export function leaderboard({ completed, contributions }: ContributionReport) {
  const integrated = new Set(completed);
  const credited = new Set<string>();
  const people = new Map<string, Entry>();
  let anonymous = 0;
  for (const contribution of contributions) {
    const { task, commit, author, session, createdAt, updatedAt } = contribution;
    if (!commit || !integrated.has(task) || credited.has(task)) continue;
    credited.add(task);
    const email = author?.email?.trim() || "";
    const name = author?.name?.trim() || "";
    if (!name && !email) { anonymous++; continue; }

    const key = (email || name).toLowerCase();
    let row = people.get(key);
    if (!row) {
      row = { key, name: name || email, email, count: 0, durationMs: 0, timed: 0, tasks: [] };
      people.set(key, row);
    }
    row.count++;
    row.tasks.push(task);
    if (session && createdAt && updatedAt) {
      const start = Date.parse(createdAt), end = Date.parse(updatedAt);
      if (Number.isFinite(start) && Number.isFinite(end) && end >= start) {
        row.durationMs += end - start;
        row.timed++;
      }
    }
  }
  return { people: [...people.values()], anonymous, missing: integrated.size - credited.size, total: integrated.size };
}
export function formatDuration(ms: number): string {
  const minutes = Math.round(ms / 60000);
  if (minutes < 60) return `${minutes} 分钟`;
  const hours = Math.floor(minutes / 60), rest = minutes % 60;
  if (hours < 24) return `${hours} 小时 ${rest} 分钟`;
  return `${Math.floor(hours / 24)} 天 ${hours % 24} 小时`;
}
export function Leaderboard({ head, refreshKey, onSelect }: {
  head?: string; refreshKey: number; onSelect: (id: string) => void;
}) {
  const [report, setReport] = useState<ContributionReport | null>(null);
  const [error, setError] = useState("");
  const [retry, setRetry] = useState(0);
  useEffect(() => {
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout> | undefined;
    const reloadSoon = () => { timer = setTimeout(() => setRetry(n => n + 1), 30000); };
    async function load() {
      try {
        const data: unknown = await apiFetch<ContributionReport>("/api/leaderboard", { cache: "no-store", signal: controller.signal });
        if (!isReport(data)) throw new Error("贡献记录格式不完整");
        if (controller.signal.aborted) return;
        setError("");
        setReport(data);
        if (head && data.head !== head) reloadSoon();
      } catch (cause) {
        if (controller.signal.aborted) return;
        setError(cause instanceof Error ? cause.message : "读取贡献记录失败");
        reloadSoon();
      }
    }
    void load();
    return () => { controller.abort(); clearTimeout(timer); };
  }, [head, refreshKey, retry]);

  const data = useMemo(() => report ? leaderboard(report) : null, [report]);
  const rows = [...(data?.people || [])].sort((a, b) => b.count - a.count || a.name.localeCompare(b.name, "zh-CN") || a.key.localeCompare(b.key));
  return <section className="leaderboard" aria-label="协作者榜单">
    <div className="leaderboard-heading"><div><div className="eyebrow">CONTRIBUTORS · ALL PROJECTS</div><h1>协作者榜单</h1><p>按正式集成的任务数量排名，历时仅供参考。</p></div>
      <div className="leaderboard-sort">按完成任务数量排序</div></div>
    <div className="leaderboard-note">全项目正式集成的数学、设计和维护任务，每项计一次，按集成提交的 Git 作者邮箱归属。历时从领取算到已集成会话的最后更新时间，包含排队和验收。平均与累计历时只统计能与提交核对起止时间的任务。</div>
    {error && <p className="notice error-notice" role="alert">{error}。{report ? "当前显示上次读取的榜单。" : "榜单暂不可用。"} <button onClick={() => setRetry(n => n + 1)}>重试</button></p>}
    {report && head && report.head !== head && <p className="notice" role="status">榜单版本 {report.head.slice(0, 10)} 与面板版本 {head.slice(0, 10)} 不同，稍后会自动更新。</p>}
    {!report || !data ? !error && <p className="leaderboard-empty" role="status">正在读取 Git 贡献记录…</p> : <><div className="leaderboard-meta">已登记集成 {data.total} 项 · 无匹配集成提交 {data.missing} 项 · Git 作者信息不全 {data.anonymous} 项 · 榜单生成于 <time dateTime={report.generatedAt}>{new Date(report.generatedAt).toLocaleString("zh-CN", { hour12: false })}</time></div>
      {rows.length ? <div className="leaderboard-table-wrap"><table className="leaderboard-table"><thead><tr><th>排名</th><th>协作者</th><th>完成任务</th><th>平均历时</th><th>累计历时</th><th>历时覆盖</th></tr></thead><tbody>{rows.map((row, index) => <tr key={row.key}><td><span className={`leaderboard-rank ${index < 3 ? "top" : ""}`}>{String(rows.findIndex(item => item.count === row.count) + 1).padStart(2,"0")}</span></td><td><strong>{row.name}</strong><small>{row.email}</small></td><td><strong>{row.count}</strong> 项</td><td>{row.timed ? formatDuration(row.durationMs / row.timed) : "—"}</td><td>{row.timed ? formatDuration(row.durationMs) : "—"}</td><td>{row.timed} / {row.count} 项<details><summary>查看任务</summary><div className="leaderboard-tasks">{row.tasks.sort().map(id => <button key={id} onClick={() => onSelect(id)}>{id}</button>)}</div></details></td></tr>)}</tbody></table></div> : <p className="leaderboard-empty">暂无可归属的已集成任务。</p>}</>}
  </section>;
}
