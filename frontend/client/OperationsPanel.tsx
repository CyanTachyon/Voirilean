import { useState } from "react";
import { ChevronRight, Clock3, UserRound, XCircle } from "lucide-react";
import { apiFetch } from "./api";
import { isProjectAdmin, JOB_PHASE_LABELS, JOB_STATE_LABELS, SESSION_STATE_LABELS } from "./domain";
import { clockTime, duration } from "./format";
import { VlSelect } from "./FormControls";
import type { Page } from "./navigation";
import type { OperationsSnapshot, OpsJobRow, ProjectSummary, UserProfile } from "./schema";
import { useSseResource } from "./useSseEvents";

const OPS_EVENTS = ["jobs_changed", "project_changed", "workers_changed"] as const;

type Props = {
  projects: ProjectSummary[];
  user?: UserProfile | null;
  authVersion?: number;
  onSelect: (cardCode: string, projectId?: string) => void;
  onNavigate?: (page: Page, params?: Record<string, string>) => void;
};

function queuedPositions(rows: OpsJobRow[] = []) {
  const positions = new Map<string, number>();
  for (const row of rows) if (row.state === "queued") positions.set(row.id, positions.size + 1);
  return positions;
}

function ClaimBadge({ kind, state, position }: { kind: "验收" | "诊断"; state: string; position?: number }) {
  const label = state === "queued" && position ? `排队 #${position}` : JOB_STATE_LABELS[state] || state;
  return <span className="compute-state" data-state={state}>{kind} · {label}</span>;
}

function RequestRows({
  rows, formal, history = false, onSelect, onNavigate, at, positions, canCancel, busyJobId, onCancel,
}: {
  positions?: Map<string, number>;
  rows: OpsJobRow[];
  formal: boolean;
  history?: boolean;
  onSelect: Props["onSelect"];
  onNavigate?: Props["onNavigate"];
  at: number;
  canCancel?: (row: OpsJobRow) => boolean;
  busyJobId?: string | null;
  onCancel?: (row: OpsJobRow) => void;
}) {
  return (
    <div className="request-list">
      {rows.map(row => {
        const position = positions?.get(row.id);
        const stateLabel = position ? `排队 #${position}` : JOB_STATE_LABELS[row.state] || row.state;
        const label = row.state === "running" && row.phase ? (JOB_PHASE_LABELS[row.phase] || row.phase) : stateLabel;
        const elapsed = row.startedAt != null ? duration((row.finishedAt ?? at) - row.startedAt) : duration(at - row.createdAt);
        const context = row.targetPath || (formal ? `正式验收 · ${row.cardTitle}` : `${row.kind} · ${row.cardTitle}`);
        const timing = history ? "结束" : row.startedAt != null ? "已处理" : "已等待";
        const owner = row.ownerDisplayName || row.ownerUsername || "未记录";
        const showCancel = !history && !!onCancel && !!canCancel?.(row) &&
          (row.state === "queued" || row.state === "dispatching" || row.state === "running");
        return (
          <article className="compute-card" key={row.id}>
            <header>
              <button className="task-key" onClick={() => onSelect(row.cardCode, row.projectId)}>{row.projectId}:{row.cardCode}</button>
              <span className="compute-state" data-state={row.state}>{label}</span>
            </header>
            <p className="compute-subject" title={context} dir="auto">{context}</p>
            <div className="compute-meta">
              <span title={`持有者 · ${owner}`}><UserRound size={13} aria-hidden="true" /><span className="sr-only">持有者 </span>{owner}</span>
              <span title={timing}><Clock3 size={13} aria-hidden="true" />{timing} {history ? clockTime(row.finishedAt) : elapsed}</span>
              {showCancel && (
                <button
                  type="button"
                  className="vl-btn danger-inline"
                  disabled={busyJobId === row.id}
                  onClick={() => onCancel(row)}
                >
                  <XCircle size={12} /> {busyJobId === row.id ? "取消中…" : "取消作业"}
                </button>
              )}
            </div>
            <details className="request-detail">
              <summary>详情</summary>
              <div>
                <p>作业 <code>{row.id}</code> · {row.kind}</p>
                <p>入队 {clockTime(row.createdAt)} · 开始 {clockTime(row.startedAt)} · 结束 {clockTime(row.finishedAt)}</p>
                <p>第 {row.attempt} 次尝试{row.rebaseAttempt > 0 ? ` · 自动重验 #${row.rebaseAttempt}` : ""}{row.buildSeedUsed ? " · 命中暖种子" : ""}</p>
                {row.publishedRevisionSeq != null && <p>集成修订 <code>Rev #{row.publishedRevisionSeq}</code></p>}
                {row.exitCode != null && <p>退出码 {row.exitCode}</p>}
                {row.workerNodeName && row.workerNodeId && (
                  <button type="button" className="vl-link-btn" onClick={() => onNavigate?.("servers", { server: row.workerNodeId!, job: row.id })}>
                    {row.workerNodeName}{row.slotIndex != null ? ` · 槽 ${row.slotIndex}` : ""} ↗
                  </button>
                )}
                {row.failureReason && <p>{row.failureReason}</p>}
                {row.logExcerpt && <pre>{row.logExcerpt.slice(-600)}</pre>}
              </div>
            </details>
          </article>
        );
      })}
    </div>
  );
}

function History({ title, rows, formal, at, onSelect, onNavigate }: {
  title: string; rows?: OpsJobRow[]; formal: boolean; at: number;
  onSelect: Props["onSelect"]; onNavigate?: Props["onNavigate"];
}) {
  const [open, setOpen] = useState(false);
  const [limit, setLimit] = useState(8);
  return (
    <section className="request-history">
      <button className="operations-history-toggle" aria-expanded={open} onClick={() => setOpen(!open)}>
        <ChevronRight size={15} />{title}<span>{rows?.length ?? "—"}</span>
      </button>
      {open && (
        <div className="operations-history">
          {rows?.length ? (
            <>
              <RequestRows rows={rows.slice(0, limit)} formal={formal} history at={at} onSelect={onSelect} onNavigate={onNavigate} />
              {rows.length > limit && <button className="more-rows" onClick={() => setLimit(limit + 24)}>显示更多</button>}
            </>
          ) : (
            <p>{rows ? "暂无结束记录。" : "正在读取历史记录…"}</p>
          )}
        </div>
      )}
    </section>
  );
}

export function OperationsPanel({ projects, user, authVersion = 0, onSelect, onNavigate }: Props) {
  const [claimProject, setClaimProject] = useState("");
  const [notice, setNotice] = useState("");
  const [busySession, setBusySession] = useState<string | null>(null);
  const [busyJob, setBusyJob] = useState<string | null>(null);

  const { data: value, error, setError, refresh } = useSseResource<OperationsSnapshot>({
    url: "/api/operations",
    events: OPS_EVENTS,
    authVersion,
    pollMs: 30_000,
    timeoutMs: 30_000,
    errorMessage: "调度与运行详情暂时无法更新。",
  });

  const canCancelJob = (row: OpsJobRow) =>
    isProjectAdmin(user, row.projectId) || (!!user && !!row.ownerUsername && row.ownerUsername === user.username);

  const cancelJob = async (row: OpsJobRow) => {
    const label = `${row.projectId}:${row.cardCode} (${row.kind} / ${row.id.slice(0, 8)})`;
    const extraHint = row.kind === "ACCEPTANCE"
      ? "取消后会话将从验收状态退回 ACTIVE（保留已有修改），可继续编辑或重新提交。"
      : "这将立即终止该编译/诊断作业并释放计算槽位，保留当前会话与已有修改。";
    const reason = window.prompt(
      `确定取消进行中的作业 ${label} 吗？\n${extraHint}\n\n请输入取消原因：`,
      "在任务与计算页面手动取消",
    );
    if (reason === null) return;
    setBusyJob(row.id);
    setError("");
    setNotice("");
    try {
      await apiFetch(`/api/jobs/${encodeURIComponent(row.id)}/cancel`, {
        method: "POST",
        body: JSON.stringify({ reason: reason.trim() || "在任务与计算页面手动取消" }),
      });
      setNotice(`已取消作业 ${row.id.slice(0, 8)}（${row.projectId}:${row.cardCode} · ${row.kind}）。`);
      await refresh(true);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusyJob(null);
    }
  };

  const forceGiveUpSession = async (sessionId: string, label: string) => {
    const reason = window.prompt(
      `确定强制 Giveup 会话（${label} / ${sessionId.slice(0, 8)}）吗？\n这将取消该会话的所有在途作业、清理暂存修改并把卡片退回可领取状态。\n\n请输入释放原因：`,
      "管理员在任务与计算页面强制释放",
    );
    if (reason === null) return;
    setBusySession(sessionId);
    setError("");
    setNotice("");
    try {
      await apiFetch(`/api/admin/sessions/${encodeURIComponent(sessionId)}/force_close`, {
        method: "POST",
        body: JSON.stringify({ reason: reason.trim() || "管理员强制 Giveup" }),
      });
      setNotice(`已强制 Giveup 会话 ${sessionId.slice(0, 8)}（${label}）并释放卡片。`);
      await refresh(true);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusySession(null);
    }
  };

  const formalActive = value?.formalActive || [];
  const formalRecent = value?.formalRecent || [];
  const ordActive = value?.ordinaryActive || [];
  const ordRecent = value?.ordinaryRecent || [];
  const allClaims = value?.claims || [];
  const claims = claimProject ? allClaims.filter(c => c.projectId === claimProject) : allClaims;
  const atSec = value?.observedAt || Math.floor(Date.now() / 1000);
  const positions = { formal: queuedPositions(formalActive), ordinary: queuedPositions(ordActive) };

  return (
    <section className="page-sheet queue-page">
      <header className="page-heading">
        <h1>任务与计算</h1>
        <span className="measure-time">{value ? "观测于 " + clockTime(atSec) : "正在读取计算状态…"}</span>
      </header>
      {error && <p role="status" className="notice">{error}</p>}
      {notice && <p role="status" className="vl-success">{notice}</p>}
      {value?.warnings?.length ? <div className="notice" role="status">{value.warnings.join("；")}</div> : null}
      <div className="queue-policy">
        <span>Voirilean 动态算力集群</span>
        {value && <span>在线节点 {value.onlineWorkers} · 总可用槽位 {value.totalSlots}</span>}
        {onNavigate && (
          <button type="button" className="vl-link-btn" onClick={() => onNavigate("workers")}>管理计算节点与槽位 ↗</button>
        )}
      </div>

      {([["formal", "正式验收队列", formalActive], ["ordinary", "普通诊断与拆卡预检", ordActive]] as const).map(([key, title, rows]) => (
        <section key={key} className="queue-section">
          <header>
            <h2>{title}</h2>
            <span>{value ? rows.length + " 个当前请求" : "读取中"}</span>
          </header>
          {rows.length ? (
            <RequestRows
              rows={rows}
              positions={positions[key]}
              formal={key === "formal"}
              onSelect={onSelect}
              onNavigate={onNavigate}
              at={atSec}
              canCancel={canCancelJob}
              busyJobId={busyJob}
              onCancel={row => void cancelJob(row)}
            />
          ) : (
            <p className="operations-empty">{value ? "当前没有运行或排队的请求。" : "正在读取计算状态…"}</p>
          )}
        </section>
      ))}

      <section className="queue-section">
        <header className="claim-section-header">
          <div style={{ display: "flex", alignItems: "baseline", gap: 12 }}>
            <h2>领取中的任务</h2>
            <span>{value ? `${claims.length} 张` : "—"}</span>
          </div>
          <VlSelect
            size="sm"
            ariaLabel="筛选领取中任务所属项目"
            value={claimProject}
            options={[{ value: "", label: "全部项目" }, ...projects.map(p => ({ value: p.id, label: `${p.slug} · ${p.title}` }))]}
            onChange={setClaimProject}
          />
        </header>
        <div className="claim-grid">
          {claims.map(c => {
            const finishes = formalActive.filter(r => r.sessionId === c.sessionId).map(r => ({ id: r.id, state: r.state, position: positions.formal.get(r.id) }));
            const diagnostics = ordActive.filter(r => r.sessionId === c.sessionId);
            const owner = c.ownerDisplayName || c.ownerUsername || "未记录";
            const cardLabel = claimProject ? c.cardCode : `${c.projectId}:${c.cardCode}`;
            return (
              <article className="compute-card claim-card" key={c.sessionId}>
                <header>
                  <button className="task-key" onClick={() => onSelect(c.cardCode, c.projectId)}>{cardLabel}</button>
                  <div className="claim-states">
                    {finishes.map(row => <ClaimBadge key={row.id} kind="验收" state={row.state} position={row.position} />)}
                    {diagnostics.map(row => <ClaimBadge key={row.id} kind="诊断" state={row.state} />)}
                    {!finishes.length && !diagnostics.length && (
                      <span className="compute-state" data-state="claimed">{SESSION_STATE_LABELS[c.state] || "实现与证明中"}</span>
                    )}
                  </div>
                </header>
                <p className="claim-subject" title={c.cardTitle}>{c.cardTitle}</p>
                <div className="compute-meta">
                  <span title={`持有者 · ${owner} (@${c.ownerUsername})`}><UserRound size={13} aria-hidden="true" /><span className="sr-only">持有者 </span>{owner}</span>
                  {isProjectAdmin(user, c.projectId) && (
                    <button
                      type="button"
                      className="vl-btn danger-inline"
                      disabled={busySession === c.sessionId}
                      onClick={() => void forceGiveUpSession(c.sessionId, `${c.projectId}:${c.cardCode}`)}
                    >
                      <XCircle size={12} /> {busySession === c.sessionId ? "释放中…" : "强制 Giveup"}
                    </button>
                  )}
                </div>
              </article>
            );
          })}
          {!claims.length && (
            <p>{value ? (claimProject ? `项目 ${claimProject} 当前没有领取中的任务。` : "当前没有领取中的任务。") : "正在读取任务领取状态…"}</p>
          )}
        </div>
      </section>

      <History title="最近结束的诊断" rows={value ? ordRecent : undefined} formal={false} at={atSec} onSelect={onSelect} onNavigate={onNavigate} />
      <History title="最近结束的正式验收" rows={value ? formalRecent : undefined} formal at={atSec} onSelect={onSelect} onNavigate={onNavigate} />
    </section>
  );
}
