import { useState } from "react";
import "./performance-details.css";
import type { NodeThroughputStats, QueueMetricsWindow, QueueWindowSummary, SlowJobEntry } from "./schema";

type Lane = "formal" | "ordinary";
type Format = (n: number | null | undefined) => string;

const outcomes: Record<string, string> = {
  integrated: "已集成",
  passed: "诊断通过",
  failed: "失败",
  resource_failed: "资源失败",
  cancelled: "已取消",
};

const stamp = (v: number) =>
  new Date(v * 1000).toLocaleString("zh-CN", {
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    hour12: false,
  });

function PhaseSummary({ data, format }: { data: QueueWindowSummary; format: Format }) {
  const prep = data.prepareMean ?? null;
  const build = data.buildMean ?? null;
  const audit = data.auditMean ?? null;
  const hasStages = prep != null || build != null || audit != null;
  const phases = [
    { key: "prepare", label: "编译前准备", desc: "工作区物化与种子恢复", value: prep },
    { key: "build", label: "Lake 完整构建", desc: "Main 与 Targets 编译", value: build },
    { key: "audit", label: "显式公理审计", desc: "AxiomAudit 核验", value: audit },
  ];
  const total = phases.reduce((acc, p) => acc + (p.value ?? 0), 0);

  return (
    <section className="perf-section" aria-label="正式验收阶段">
      <div className="perf-heading">
        <h2>正式验收阶段均值</h2>
        <small>基于窗口内 {data.total} 个已完成验收作业的实测阶段计时</small>
      </div>
      {hasStages ? (
        <>
          {total > 0 && (
            <div className="phase-strip" aria-hidden="true">
              {phases.map(p => <i key={p.key} data-phase={p.key} style={{ flexGrow: p.value ?? 0 }} />)}
            </div>
          )}
          <div className="table-scroll">
            <table className="queue-table phase-table">
              <thead><tr><th>阶段</th><th>平均耗时</th></tr></thead>
              <tbody>
                {phases.map(p => (
                  <tr key={p.key}>
                    <th><i data-phase={p.key} /> {p.label}<small>{p.desc}</small></th>
                    <td>{format(p.value)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </>
      ) : (
        <p className="measure-time">本窗口暂无带分阶段实测计时的正式验收记录。</p>
      )}
    </section>
  );
}

function JobDetails({
  job,
  formal,
  format,
  onSelect,
}: {
  job: SlowJobEntry;
  formal: boolean;
  format: Format;
  onSelect?: (cardCode: string, projectId?: string) => void;
}) {
  return (
    <div className="perf-job-detail">
      <p>
        <strong>{job.projectId}:{job.cardCode}</strong> · {job.ownerUsername || "持有者未记录"} · {outcomes[job.state] || job.state} · {stamp(job.finishedAt)} 结束
      </p>
      <dl>
        <div><dt>端到端</dt><dd>{format(job.totalSec)}</dd></div>
        <div><dt>排队等待</dt><dd>{format(job.waitSec)}</dd></div>
        <div><dt>处理总耗时</dt><dd>{format(job.runSec)}</dd></div>
        {formal && (
          <>
            <div><dt>编译前准备</dt><dd>{format(job.prepareSec)}</dd></div>
            <div><dt>构建耗时</dt><dd>{format(job.buildSec)}</dd></div>
            <div><dt>公理审计</dt><dd>{format(job.auditSec)}</dd></div>
          </>
        )}
      </dl>
      {job.retried && <p>该作业发生过自动重试。</p>}
      {job.targetPath && <p>目标路径：<code>{job.targetPath}</code></p>}
      <p>
        作业 <code>{job.id}</code>
        {onSelect && (
          <>
            {" · "}
            <button type="button" className="vl-link-btn" onClick={() => onSelect(job.cardCode, job.projectId)}>
              查看任务 ↗
            </button>
          </>
        )}
      </p>
    </div>
  );
}

function NodeTable({ nodes, format }: { nodes: NodeThroughputStats[]; format: Format }) {
  return (
    <section className="perf-section">
      <div className="perf-heading">
        <h2>执行节点吞吐统计</h2>
        <small>按 PostgreSQL 记录的实际执行节点聚合</small>
      </div>
      {nodes.length ? (
        <div className="table-scroll">
          <table className="queue-table">
            <thead>
              <tr><th>执行节点</th><th>总作业</th><th>通过</th><th>失败</th><th>平均耗时</th><th>P90 耗时</th></tr>
            </thead>
            <tbody>
              {nodes.map(n => (
                <tr key={n.nodeId || n.nodeName}>
                  <th>{n.nodeName}</th>
                  <td>{n.total}</td>
                  <td>{n.passed}</td>
                  <td>{n.failed}</td>
                  <td>{format(n.avgDurationSec)}</td>
                  <td>{format(n.p90DurationSec)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      ) : (
        <p className="measure-time">这个窗口还没有结束的作业记录。</p>
      )}
    </section>
  );
}

export function PerformanceDetails({
  at,
  windowData,
  format,
  onSelect,
}: {
  at?: number;
  windowData?: QueueMetricsWindow;
  format: Format;
  onSelect?: (cardCode: string, projectId?: string) => void;
}) {
  const [lane, setLane] = useState<Lane>("formal");
  const [opened, setOpened] = useState<string | null>(null);

  if (!windowData) {
    return <p className="measure-time" role="status">正在读取验收阶段与慢作业榜单…</p>;
  }

  const jobs = lane === "formal" ? windowData.formalSlowJobs : windowData.ordinarySlowJobs;

  return (
    <div className="perf-details">
      <PhaseSummary data={windowData.formal} format={format} />
      <section className="perf-section" id="slow-requests">
        <div className="perf-heading">
          <h2>慢作业 Top 12</h2>
          <div className="perf-controls">
            <div className="segment" role="group" aria-label="慢作业队列">
              {(["formal", "ordinary"] as const).map(k => (
                <button
                  key={k}
                  aria-pressed={lane === k}
                  onClick={() => { setLane(k); setOpened(null); }}
                >
                  {k === "formal" ? "正式验收" : "普通诊断与预检"}
                </button>
              ))}
            </div>
          </div>
        </div>
        <p className="perf-note">按执行时长降序展示窗口内最慢的 12 条已完成作业{at ? ` · 更新于 ${stamp(at)}` : ""}。</p>
        {jobs.length ? (
          <div className="table-scroll">
            <table className="queue-table perf-ranking">
              <thead>
                <tr>
                  <th>任务 / 详情</th>
                  <th>处理耗时</th>
                  <th>排队 / 端到端</th>
                  <th>{lane === "formal" ? "结果" : "执行节点"}</th>
                  <th>结束时间</th>
                </tr>
              </thead>
              <tbody>
                {jobs.map(job => {
                  const open = opened === job.id;
                  return (
                    <>
                      <tr key={job.id}>
                        <th>
                          <button
                            className="perf-task"
                            aria-expanded={open}
                            onClick={() => setOpened(open ? null : job.id)}
                          >
                            {open ? "▾" : "▸"} {job.projectId}:{job.cardCode}
                          </button>
                        </th>
                        <td className="rank-time">{format(job.runSec)}</td>
                        <td>{format(job.waitSec)} / {format(job.totalSec)}</td>
                        <td>{lane === "formal" ? (outcomes[job.state] || job.state) : (job.workerNodeName || "未记录")}</td>
                        <td>{stamp(job.finishedAt)}</td>
                      </tr>
                      {open && (
                        <tr key={`${job.id}-detail`}>
                          <td colSpan={5}><JobDetails job={job} formal={lane === "formal"} format={format} onSelect={onSelect} /></td>
                        </tr>
                      )}
                    </>
                  );
                })}
              </tbody>
            </table>
          </div>
        ) : (
          <p className="measure-time">当前窗口与队列暂无已结束作业。</p>
        )}
      </section>
      <NodeTable nodes={windowData.nodeStats} format={format} />
    </div>
  );
}
