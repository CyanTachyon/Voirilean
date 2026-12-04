import { useCallback, useEffect, useState } from "react";
import { ChevronRight, Clock3, UserRound, XCircle } from "lucide-react";
import type { OperationsSnapshot, OpsQueueRow } from "./schema";
import { apiFetch, type ProjectSummary, type UserProfile } from "./api";
import { clockTime, duration } from "./QueueMetrics";
import { VlSelect } from "./FormControls";

type Props = {
  projects: ProjectSummary[];
  user?: UserProfile | null;
  onSelect: (cardCode: string, projectId?: string) => void;
};

const states: Record<string, string> = {
  queued: "排队",
  preparing: "登记中",
  launching: "启动中",
  running: "处理中",
  attention: "待核对",
  passed: "诊断通过",
  failed: "失败",
  cancelled: "已取消",
  resource_failed: "资源失败",
  stale: "版本已变",
  integrated: "已集成",
  conflict: "合并冲突",
};

const claimStateLabels: Record<string, string> = {
  active: "实现中",
  review: "正式验收中",
  validation_failed: "验收失败待修复",
  conflict: "合并冲突待处理",
};

export function OperationsPanel({ projects, user, onSelect }: Props) {
  const [value, setValue] = useState<OperationsSnapshot>();
  const [claimProject, setClaimProject] = useState<string>("");
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [busySession, setBusySession] = useState<string | null>(null);

  const loadOperations = useCallback(async (signal?: AbortSignal) => {
    try {
      const next = await apiFetch<OperationsSnapshot>("/api/operations", {
        cache: "no-store",
        signal: signal ? AbortSignal.any([signal, AbortSignal.timeout(45000)]) : AbortSignal.timeout(45000),
      });
      if (!signal?.aborted) {
        setValue(next);
        setError("");
      }
    } catch {
      if (!signal?.aborted) setError("调度策略和运行详情暂时无法更新。");
    }
  }, []);

  useEffect(() => {
    const controller = new AbortController();
    let pending = false;
    async function load() {
      if (pending) return;
      pending = true;
      try {
        await loadOperations(controller.signal);
      } finally {
        pending = false;
      }
    }
    void load();
    const t = setInterval(load, 15000);
    return () => {
      controller.abort();
      clearInterval(t);
    };
  }, [loadOperations]);

  const forceGiveUpSession = async (sessionId: string, label: string) => {
    const reason = window.prompt(
      `确定强制 Giveup 会话（${label} / ${sessionId.slice(0, 8)}）吗？\n这将取消该会话的所有在途诊断/验收作业、清理工作区并把卡片退回可领取状态。\n\n请输入释放原因：`,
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
      await loadOperations();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusySession(null);
    }
  };

  return (
    <OperationsView
      projects={projects}
      user={user}
      onSelect={onSelect}
      value={value}
      claimProject={claimProject}
      onChangeClaimProject={setClaimProject}
      error={error}
      notice={notice}
      busySession={busySession}
      onForceGiveUp={user?.permission === "ADMIN" ? forceGiveUpSession : undefined}
    />
  );
}

function queuedPositions(rows: OpsQueueRow[] = []) {
  const positions = new Map<string, number>();
  for (const row of rows) {
    if (row.state === "queued") positions.set(row.id, positions.size + 1);
  }
  return positions;
}

function ClaimBadge({ kind, state, position }: { kind: "验收" | "诊断"; state: string; position?: number }) {
  const label = state === "queued" && position ? "排队 " + position : states[state] || state;
  return <span className="compute-state" data-state={state}>{kind}{label}</span>;
}

function RequestRows({
  rows,
  formal,
  history = false,
  onSelect,
  value,
  at,
  positions,
}: {
  positions?: Map<string, number>;
  rows: OpsQueueRow[];
  formal: boolean;
  history?: boolean;
  onSelect: Props["onSelect"];
  value?: OperationsSnapshot;
  at: number;
}) {
  return (
    <div className="request-list">
      {rows.map(row => {
        const detail = formal ? value?.sessions.find(s => s.finish_job === row.id && s.finish_state === row.state) : undefined;
        const diag = formal ? undefined : value?.jobs.find(j => j.id === row.id && j.state === row.state);
        const position = positions?.get(row.id);
        const state = position ? "排队 " + position : states[row.state] || row.state;
        const label = row.state === "running" && detail ? detail.phase_label : state;
        const elapsed = row.start != null
          ? duration((row.end ?? at) - row.start)
          : (row.enter ?? row.submitted) != null
            ? duration(at - (row.enter ?? row.submitted)!)
            : "—";
        const context = row.path || (formal && row.state === "queued" ? "正式验收" : detail?.phase_label) || (formal ? "正式验收" : "普通诊断");
        const timing = history ? "结束" : row.start != null ? "已处理" : "已等待";
        const cardLabel = row.projectId && row.cardCode ? `${row.projectId}:${row.cardCode}` : (row.task || "任务未记录");
        const jumpCode = row.cardCode || row.task || "";

        return (
          <article className="compute-card" key={row.id}>
            <header>
              <button
                className="task-key"
                disabled={!jumpCode}
                onClick={() => jumpCode && onSelect(jumpCode, row.projectId || undefined)}
              >{cardLabel}</button>
              <span className="compute-state" data-state={row.state}>{label}</span>
            </header>
            <p className="compute-subject" title={context} dir="auto">{context}</p>
            <div className="compute-meta">
              <span title={"持有者 · " + (row.owner || "未记录")}>
                <UserRound size={13} aria-hidden="true" />
                <span className="sr-only">持有者 </span>
                {row.owner || "未记录"}
              </span>
              <span title={timing}>
                <Clock3 size={13} aria-hidden="true" />
                {timing} {history ? clockTime(row.end) : elapsed}
              </span>
            </div>
            <details className="request-detail">
              <summary>详情</summary>
              <div>
                <p>请求 <code>{row.id}</code></p>
                <p>入队 {clockTime(row.enter ?? row.submitted)} · 开始 {clockTime(row.start)} · 结束 {clockTime(row.end)}</p>
                {row.commit && <p>集成提交 <code>{row.commit}</code></p>}
                {row.source && <p>冻结源码 <code>{row.source}</code></p>}
                {row.exit != null && <p>退出码 {row.exit}</p>}
                {row.node && (
                  <a href={"/?view=servers&server=" + encodeURIComponent(row.node) + "&job=" + row.id}>
                    {row.node}{row.slot != null ? " · 槽 " + row.slot : ""} ↗
                  </a>
                )}
                {detail?.progress_line && <pre>{detail.progress_line}</pre>}
                {(diag?.next_action || detail?.next_action) && <p>{diag?.next_action || detail?.next_action}</p>}
                {detail?.validation_log && (
                  <p>
                    验证日志 <code>{detail.validation_log}</code>
                    {detail.validation_updated_at && " · " + new Date(detail.validation_updated_at).toLocaleTimeString("zh-CN")}
                  </p>
                )}
                {diag && <p>尝试 {(diag.attempt || 0) + 1}{diag.worker?.reason && " · " + diag.worker.reason}</p>}
              </div>
            </details>
          </article>
        );
      })}
    </div>
  );
}

function History({
  title,
  rows,
  formal,
  ...props
}: {
  title: string;
  rows?: OpsQueueRow[];
  formal: boolean;
  value?: OperationsSnapshot;
  at: number;
  onSelect: Props["onSelect"];
}) {
  const [open, setOpen] = useState(false);
  const [limit, setLimit] = useState(8);
  return (
    <section className="request-history">
      <button className="operations-history-toggle" aria-expanded={open} onClick={() => setOpen(!open)}>
        <ChevronRight size={15} />
        {title}
        <span>{rows?.length ?? "—"}</span>
      </button>
      {open && (
        <div className="operations-history">
          {rows?.length ? (
            <>
              <RequestRows rows={rows.slice(0, limit)} formal={formal} history {...props} />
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

export function OperationsView({
  projects,
  value,
  claimProject,
  onChangeClaimProject,
  error,
  notice,
  busySession,
  onSelect,
  onForceGiveUp,
}: Props & {
  value?: OperationsSnapshot;
  claimProject: string;
  onChangeClaimProject: (projectId: string) => void;
  error?: string;
  notice?: string;
  busySession?: string | null;
  onForceGiveUp?: (sessionId: string, label: string) => Promise<void>;
}) {
  const formalActive = value?.formal_active || [];
  const formalRecent = value?.formal_recent || [];
  const ordActive = value?.ordinary_active || [];
  const ordRecent = value?.ordinary_recent || [];
  const allClaims = value?.claims || [];
  const claims = claimProject ? allClaims.filter(c => c.projectId === claimProject) : allClaims;
  const atSec = value?.at || Math.floor(Date.now() / 1000);

  const positions = {
    formal: queuedPositions(formalActive),
    ordinary: queuedPositions(ordActive),
  };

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
        {value?.policy.label || "读取调度策略…"}
        {value && <span>总可用槽位 {value.policy.helper_slots}</span>}
        <a href="/?view=workers">管理计算节点与槽位 ↗</a>
      </div>

      {([
        ["formal", "中央验收", formalActive] as const,
        ["ordinary", "普通队列", ordActive] as const,
      ]).map(([key, title, rows]) => (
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
              value={value}
              onSelect={onSelect}
              at={atSec}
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
            options={[
              { value: "", label: "全部项目" },
              ...projects.map(p => ({ value: p.id, label: `${p.slug} · ${p.title}` })),
            ]}
            onChange={onChangeClaimProject}
          />
        </header>
        <div className="claim-grid">
          {claims.map(c => {
            const progress = value?.sessions.find(s => s.id === c.sessionId);
            const finishes = formalActive
              .filter(r => r.session === c.sessionId)
              .map(r => ({ id: r.id, state: r.state, position: positions.formal.get(r.id) }));
            const diagnostics = ordActive.filter(r => r.session === c.sessionId);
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
                      <span className="compute-state" data-state="claimed">
                        {claimStateLabels[c.state] || progress?.phase_label || "实现与证明中"}
                      </span>
                    )}
                  </div>
                </header>
                <p className="claim-subject" title={c.cardTitle}>{c.cardTitle}</p>
                <div className="compute-meta">
                  <span title={`持有者 · ${owner} (@${c.ownerUsername})`}>
                    <UserRound size={13} aria-hidden="true" />
                    <span className="sr-only">持有者 </span>
                    {owner}
                  </span>
                  {onForceGiveUp && (
                    <button
                      type="button"
                      className="vl-btn danger-inline"
                      disabled={busySession === c.sessionId}
                      onClick={() => void onForceGiveUp(c.sessionId, `${c.projectId}:${c.cardCode}`)}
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

      <History title="最近结束的诊断" rows={value ? ordRecent : undefined} formal={false} value={value} at={atSec} onSelect={onSelect} />
      <History title="最近结束的中央验收" rows={value ? formalRecent : undefined} formal value={value} at={atSec} onSelect={onSelect} />
    </section>
  );
}
