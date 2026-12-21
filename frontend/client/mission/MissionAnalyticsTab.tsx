import { Fragment, useEffect, useState } from "react";
import { Activity, ChevronDown, ChevronRight, ExternalLink, Terminal } from "lucide-react";
import { JOB_STATE_LABELS } from "../domain";
import { clockTime, duration } from "../format";
import { SlidingTabs } from "../FormControls";
import { TimingGanttBar } from "../TimingGanttBar";
import type { QueueMetricsResponse, SlowJobEntry } from "../schema";
import { useSseResource } from "../useSseEvents";
import type { JobDrawerView } from "./JobDetailDrawer";

const METRICS_EVENTS = ["jobs_changed"] as const;

function dominantSlowStage(sj: SlowJobEntry): { label: string; pct: number } | null {
  const parts = [
    { label: "排队等待", val: Math.max(0, sj.waitSec || 0) },
    { label: "编译前准备", val: Math.max(0, sj.prepareSec || 0) },
    { label: "Lake 构建编译", val: Math.max(0, sj.buildSec || 0) },
    { label: "显式公理审计", val: Math.max(0, sj.auditSec || 0) },
  ];
  const sum = parts.reduce((acc, p) => acc + p.val, 0);
  const denom = Math.max(sum, sj.totalSec ?? sj.runSec ?? 0);
  if (denom <= 0) return null;
  parts.sort((a, b) => b.val - a.val);
  if (parts[0].val <= 0) return null;
  return { label: parts[0].label, pct: Math.min(100, Math.round((parts[0].val / denom) * 100)) };
}

export function MissionAnalyticsTab({
  authVersion,
  onOpenJobDrawer,
  onOpenCardDossier,
}: {
  authVersion: number;
  onOpenJobDrawer: (jobId: string, view?: JobDrawerView) => void;
  onOpenCardDossier: (
    cardCode: string,
    projectId?: string,
    opts?: { tab?: "overview" | "sessions" | "code"; highlightJobId?: string; highlightSessionId?: string | null },
  ) => void;
}) {
  const [analyticsHours, setAnalyticsHours] = useState<"1" | "24" | "168">("24");
  const [slowLane, setSlowLane] = useState<"formal" | "ordinary">("formal");
  const [expandedSlowJobId, setExpandedSlowJobId] = useState<string | null>(null);

  const { data: metrics, error: metricsError } = useSseResource<QueueMetricsResponse>({
    url: "/api/queue-metrics",
    events: METRICS_EVENTS,
    authVersion,
    pollMs: 30_000,
    errorMessage: "无法读取耗时与吞吐分析。",
  });

  const win = metrics?.windows[analyticsHours];

  useEffect(() => {
    if (!win) return;
    if (slowLane === "formal" && win.formalSlowJobs.length === 0 && win.ordinarySlowJobs.length > 0) {
      setSlowLane("ordinary");
    } else if (slowLane === "ordinary" && win.ordinarySlowJobs.length === 0 && win.formalSlowJobs.length > 0) {
      setSlowLane("formal");
    }
  }, [win, slowLane]);

  const slowJobsList = win
    ? (slowLane === "formal" ? win.formalSlowJobs : win.ordinarySlowJobs)
    : [];

  const renderSlowJobDetail = (sj: SlowJobEntry) => {
    const bottleneck = dominantSlowStage(sj);
    return (
      <div className="vl-slow-detail-box">
        <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", justifyContent: "space-between", gap: 8 }}>
          <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 8 }}>
            <strong style={{ fontSize: 13 }}>
              作业四段耗时瓶颈拆解 · <code>{sj.id.slice(0, 12)}</code>
            </strong>
            {bottleneck && (
              <span className="vl-badge">
                主要耗时阶段：{bottleneck.label} ({bottleneck.pct}%)
              </span>
            )}
            {sj.retried && <span className="vl-badge">已触发断连重排</span>}
          </div>
          <span className="mono" style={{ fontSize: 11.5, color: "var(--text-3)" }}>
            完成于 {clockTime(sj.finishedAt, true)}
          </span>
        </div>

        <TimingGanttBar
          waitMs={sj.waitSec != null ? sj.waitSec * 1000 : null}
          prepareMs={sj.prepareSec != null ? sj.prepareSec * 1000 : null}
          buildMs={sj.buildSec != null ? sj.buildSec * 1000 : null}
          auditMs={sj.auditSec != null ? sj.auditSec * 1000 : null}
          totalMs={(sj.totalSec ?? sj.runSec) != null ? (sj.totalSec ?? sj.runSec)! * 1000 : null}
        />

        <div className="vl-slow-metrics-grid">
          <div className="dossier-kpi"><span>端到端总耗时</span><strong className="mono">{duration(sj.totalSec ?? sj.runSec)}</strong></div>
          <div className="dossier-kpi"><span>排队等待</span><strong className="mono">{duration(sj.waitSec)}</strong></div>
          <div className="dossier-kpi"><span>节点处理总耗时</span><strong className="mono">{duration(sj.runSec)}</strong></div>
          <div className="dossier-kpi"><span>编译前准备</span><strong className="mono">{duration(sj.prepareSec)}</strong></div>
          <div className="dossier-kpi"><span>Lake 构建耗时</span><strong className="mono">{duration(sj.buildSec)}</strong></div>
          <div className="dossier-kpi"><span>显式公理审计</span><strong className="mono">{duration(sj.auditSec)}</strong></div>
        </div>

        <div className="vl-slow-meta-grid">
          <span>持有者：<strong>{sj.ownerUsername || "—"}</strong></span>
          <span>执行节点：<code className="mono">{sj.workerNodeName || "—"}</code></span>
          <span>目标路径：<code className="mono">{sj.targetPath || "(整库构建与公理审计)"}</code></span>
          <span>调度重试：{sj.retried ? "曾触发断连自动重排" : "无重试"}</span>
          <span>作业 UUID：<code className="mono">{sj.id}</code></span>
        </div>

        <div className="vl-slow-actions">
          <button
            type="button"
            className="vl-btn primary sm"
            onClick={e => {
              e.stopPropagation();
              onOpenJobDrawer(sj.id, "overview");
            }}
          >
            <Terminal size={12} /> 查看作业步骤与日志 ↗
          </button>
          <button
            type="button"
            className="vl-btn sm"
            onClick={e => {
              e.stopPropagation();
              onOpenCardDossier(sj.cardCode, sj.projectId, {
                tab: "sessions",
                highlightJobId: sj.id,
                highlightSessionId: sj.sessionId ?? null,
              });
            }}
          >
            <ExternalLink size={12} /> 打开卡片档案并定位此作业 ↗
          </button>
        </div>
      </div>
    );
  };

  return (
    <div style={{ display: "flex", flexDirection: "column", gap: 18 }}>
      <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", justifyContent: "space-between", gap: 10 }}>
        <span className="mono" style={{ fontSize: 12, color: "var(--text-3)" }}>
          PostgreSQL 全量 PERCENTILE_CONT(0.9) 实时聚合 · {metrics ? `更新于 ${clockTime(metrics.at)}` : "加载中…"}
        </span>
        <SlidingTabs<"1" | "24" | "168">
          variant="seg"
          ariaLabel="耗时分析时间窗口"
          value={analyticsHours}
          onChange={setAnalyticsHours}
          items={[
            { value: "1", label: "1 小时" },
            { value: "24", label: "24 小时" },
            { value: "168", label: "7 天" },
          ]}
        />
      </div>

      {metricsError && <p className="vl-error">{metricsError}</p>}

      <div className="mission-analytics-grid" style={{ display: "grid", gap: 14 }}>
        {([["formal", "正式验收队列 (ACCEPTANCE)", win?.formal], ["ordinary", "普通诊断与预检", win?.ordinary]] as const).map(([key, title, stats]) => (
          <div key={key} className="vl-card" style={{ padding: 20, display: "flex", flexDirection: "column", gap: 14 }}>
            <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between" }}>
              <strong style={{ fontSize: 15 }}>{title}</strong>
              <span className="mono" style={{ fontSize: 12, color: "var(--text-2)" }}>
                {stats ? `${stats.success} / ${stats.total} 通过` : "—"}
              </span>
            </div>
            <div className="dossier-kpis" style={{ gridTemplateColumns: "repeat(2, 1fr)" }}>
              <div className="dossier-kpi">
                <span>等待耗时 (均值 / P90)</span>
                <strong className="mono">{duration(stats?.wait.mean)} / {duration(stats?.wait.p90)}</strong>
              </div>
              <div className="dossier-kpi">
                <span>执行耗时 (均值 / P90)</span>
                <strong className="mono">{duration(stats?.run.mean)} / {duration(stats?.run.p90)}</strong>
              </div>
            </div>
            <TimingGanttBar
              waitMs={stats?.wait.mean != null ? stats.wait.mean * 1000 : null}
              prepareMs={stats?.prepareMean != null ? stats.prepareMean * 1000 : null}
              buildMs={stats?.buildMean != null ? stats.buildMean * 1000 : null}
              auditMs={stats?.auditMean != null ? stats.auditMean * 1000 : null}
              totalMs={
                stats?.wait.mean != null || stats?.run.mean != null
                  ? ((stats?.wait.mean || 0) + (stats?.run.mean || 0)) * 1000
                  : null
              }
            />
          </div>
        ))}
      </div>

      {/* Node Throughput Table (Unified Responsive Table) */}
      <div className="vl-card" style={{ padding: 18 }}>
        <div style={{ display: "flex", alignItems: "center", gap: 8, marginBottom: 12 }}>
          <Activity size={15} />
          <strong>执行节点吞吐统计</strong>
        </div>
        <div className="vl-user-table-wrap vl-resp-table-wrap">
          <table className="vl-user-table vl-resp-table">
            <thead>
              <tr>
                <th>节点名称</th>
                <th>总作业</th>
                <th>通过</th>
                <th>失败</th>
                <th>平均耗时</th>
                <th>P90 耗时</th>
              </tr>
            </thead>
            <tbody>
              {(win?.nodeStats || []).map(ns => (
                <tr key={ns.nodeId || ns.nodeName}>
                  <td className="vl-resp-primary" data-label="节点名称"><code style={{ fontWeight: 600 }}>{ns.nodeName}</code></td>
                  <td className="mono" data-label="总作业">{ns.total}</td>
                  <td className="mono" data-label="通过" style={{ color: "var(--ok-text)" }}>{ns.passed}</td>
                  <td className="mono" data-label="失败" style={{ color: ns.failed > 0 ? "var(--danger-text)" : "var(--text-3)" }}>{ns.failed}</td>
                  <td className="mono" data-label="平均耗时">{duration(ns.avgDurationSec)}</td>
                  <td className="mono" data-label="P90 耗时">{duration(ns.p90DurationSec)}</td>
                </tr>
              ))}
              {(!win || win.nodeStats.length === 0) && (
                <tr className="vl-resp-empty-row"><td colSpan={6} className="muted">该时间窗暂无节点吞吐记录。</td></tr>
              )}
            </tbody>
          </table>
        </div>
      </div>

      {/* Slowest Jobs Bottleneck Diagnostics Table (Unified Responsive Table) */}
      {win && (win.formalSlowJobs.length > 0 || win.ordinarySlowJobs.length > 0) && (
        <div className="vl-card" style={{ padding: 18 }}>
          <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", justifyContent: "space-between", gap: 10, marginBottom: 12 }}>
            <div>
              <strong style={{ display: "block", fontSize: 15 }}>最慢作业瓶颈诊断榜 · Top 12</strong>
              <span style={{ fontSize: 12, color: "var(--text-3)" }}>
                点击任意一项原地展开四段耗时拆解、目标路径与瓶颈定位
              </span>
            </div>
            <SlidingTabs<"formal" | "ordinary">
              variant="seg"
              ariaLabel="慢作业队列通道"
              value={slowLane}
              onChange={setSlowLane}
              items={[
                { value: "formal", label: `正式验收 (${win.formalSlowJobs.length})` },
                { value: "ordinary", label: `诊断预检 (${win.ordinarySlowJobs.length})` },
              ]}
            />
          </div>

          <div className="vl-user-table-wrap vl-resp-table-wrap">
            <table className="vl-user-table vl-resp-table">
              <thead>
                <tr>
                  <th style={{ width: 32 }} aria-label="展开" />
                  <th>任务卡</th>
                  <th>类型</th>
                  <th>状态</th>
                  <th>执行节点</th>
                  <th>排队等待</th>
                  <th>准备 / 构建 / 审计</th>
                  <th>端到端总耗时</th>
                </tr>
              </thead>
              <tbody>
                {slowJobsList.map(sj => {
                  const st = sj.state.toLowerCase();
                  const isExpanded = expandedSlowJobId === sj.id;
                  return (
                    <Fragment key={sj.id}>
                      <tr
                        className={`vl-slow-row ${isExpanded ? "expanded" : ""}`}
                        onClick={() => setExpandedSlowJobId(isExpanded ? null : sj.id)}
                      >
                        <td className="vl-resp-hide-mobile" style={{ color: "var(--text-3)" }}>
                          {isExpanded ? <ChevronDown size={14} /> : <ChevronRight size={14} />}
                        </td>
                        <td className="vl-resp-primary" data-label="任务卡">
                          <code style={{ fontWeight: 600 }}>{sj.projectId}:{sj.cardCode}</code>
                        </td>
                        <td data-label="类型">
                          <span className="vl-badge">{slowLane === "formal" ? "正式验收" : "诊断/预检"}</span>
                        </td>
                        <td data-label="状态">
                          <span className="vl-status-pill">
                            <span className={`vl-dot dot-${st}`} />
                            {JOB_STATE_LABELS[st] || sj.state}
                          </span>
                        </td>
                        <td className="mono" data-label="执行节点">{sj.workerNodeName || "—"}</td>
                        <td className="mono" data-label="排队等待">{duration(sj.waitSec)}</td>
                        <td className="mono" data-label="准备 / 构建 / 审计" style={{ fontSize: 11.5, color: "var(--text-2)" }}>
                          {duration(sj.prepareSec)} / {duration(sj.buildSec)} / {duration(sj.auditSec)}
                        </td>
                        <td className="mono" data-label="端到端总耗时" style={{ fontWeight: 600 }}>
                          {duration(sj.totalSec ?? sj.runSec)}
                        </td>
                      </tr>
                      {isExpanded && (
                        <tr className="vl-slow-detail-row">
                          <td colSpan={8}>{renderSlowJobDetail(sj)}</td>
                        </tr>
                      )}
                    </Fragment>
                  );
                })}
                {slowJobsList.length === 0 && (
                  <tr className="vl-resp-empty-row">
                    <td colSpan={8} className="muted">该通道在所选时间窗内暂无已完成慢作业记录。</td>
                  </tr>
                )}
              </tbody>
            </table>
          </div>
        </div>
      )}
    </div>
  );
}
