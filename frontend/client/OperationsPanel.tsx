import { useCallback, useEffect, useState } from "react";
import { ChevronRight, Clock3, UserRound, XCircle } from "lucide-react";
import type { OperationsSnapshot, OpsJobRow } from "./schema";
import { apiFetch, sseEventsUrl, type ProjectSummary, type UserProfile } from "./api";
import { clockTime, duration } from "./QueueMetrics";
import { VlSelect } from "./FormControls";
import type { Page } from "./DashboardPages";

type Props = {
  projects: ProjectSummary[];
  user?: UserProfile | null;
  onSelect: (cardCode: string, projectId?: string) => void;
  onNavigate?: (page: Page, params?: Record<string, string>) => void;
};

const states: Record<string, string> = {
  queued: "排队",
  dispatching: "派发中",
  running: "处理中",
  passed: "诊断通过",
  failed: "失败",
  cancelled: "已取消",
  resource_failed: "资源失败",
  integrated: "已集成",
};

const phaseLabels: Record<string, string> = {
  queued: "排队等待",
  syncing: "同步源码",
  seeding: "恢复构建种子",
  source_check: "源码安全检查",
  compiling: "编译检查",
  full_build: "完整构建",
  axiom_audit: "显式公理审计",
  finished: "已完成",
};

const claimStateLabels: Record<string, string> = {
  active: "实现中",
  review: "正式验收中",
  validation_failed: "验收失败待修复",
};

export function OperationsPanel({ projects, user, onSelect, onNavigate }: Props) {
  const [value, setValue] = useState<OperationsSnapshot>();
  const [claimProject, setClaimProject] = useState<string>("");
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [busySession, setBusySession] = useState<string | null>(null);

  const loadOperations = useCallback(async (signal?: AbortSignal) => {
    try {
      const next = await apiFetch<OperationsSnapshot>("/api/operations", {
        cache: "no-store",
        signal: signal ? AbortSignal.any([signal, AbortSignal.timeout(30000)]) : AbortSignal.timeout(30000),
      });
      if (!signal?.aborted) {
        setValue(next);
        setError("");
      }
    } catch {
      if (!signal?.aborted) setError("调度与运行详情暂时无法更新。");
    }
  }, []);

  useEffect(() => {
    const controller = new AbortController();
    let pending = false;
    async function load() {
      if (pending || document.hidden) return;
      pending = true;
      try {
        await loadOperations(controller.signal);
      } finally {
        pending = false;
      }
    }
    void load();
    const es = new EventSource(sseEventsUrl("/api/events"));
    const onEvent = () => { void load(); };
    es.addEventListener("jobs_changed", onEvent);
    es.addEventListener("project_changed", onEvent);
    es.addEventListener("workers_changed", onEvent);
    const t = setInterval(load, 30000);
    document.addEventListener("visibilitychange", load);
    return () => {
      controller.abort();
      es.close();
      clearInterval(t);
      document.removeEventListener("visibilitychange", load);
    };
  }, [loadOperations]);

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
      onNavigate={onNavigate}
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

function queuedPositions(rows: OpsJobRow[] = []) {
  const positions = new Map<string, number>();
  // Backend guarantees FIFO (createdAt ASC) ordering
  for (const row of rows) {
    if (row.state === "queued") positions.set(row.id, positions.size + 1);
  }
  return positions;
}

function ClaimBadge({ kind, state, position }: { kind: "验收" | "诊断"; state: string; position?: number }) {
  const label = state === "queued" && position ? `排队 #${position}` : states[state] || state;
  return <span className="compute-state" data-state={state}>{kind} · {label}</span>;
}

function RequestRows({
  rows,
  formal,
  history = false,
  onSelect,
  onNavigate,
  at,
  positions,
}: {
  positions?: Map<string, number>;
  rows: OpsJobRow[];
  formal: boolean;
  history?: boolean;
  onSelect: Props["onSelect"];
  onNavigate?: Props["onNavigate"];
  at: number;
}) {
  return (
    <div className="request-list">
      {rows.map(row => {
        const position = positions?.get(row.id);
        const stateLabel = position ? `排队 #${position}` : states[row.state] || row.state;
        const label = row.state === "running" && row.phase ? (phaseLabels[row.phase] || row.phase) : stateLabel;
        const elapsed = row.startedAt != null
          ? duration((row.finishedAt ?? at) - row.startedAt)
          : duration(at - row.createdAt);
        const context = row.targetPath || (formal ? `正式验收 · ${row.cardTitle}` : `${row.kind} · ${row.cardTitle}`);
        const timing = history ? "结束" : row.startedAt != null ? "已处理" : "已等待";
        const cardLabel = `${row.projectId}:${row.cardCode}`;
        const owner = row.ownerDisplayName || row.ownerUsername || "未记录";

        return (
          <article className="compute-card" key={row.id}>
            <header>
              <button
                className="task-key"
                onClick={() => onSelect(row.cardCode, row.projectId)}
              >{cardLabel}</button>
              <span className="compute-state" data-state={row.state}>{label}</span>
            </header>
            <p className="compute-subject" title={context} dir="auto">{context}</p>
            <div className="compute-meta">
              <span title={`持有者 · ${owner}`}>
                <UserRound size={13} aria-hidden="true" />
                <span className="sr-only">持有者 </span>
                {owner}
              </span>
              <span title={timing}>
                <Clock3 size={13} aria-hidden="true" />
                {timing} {history ? clockTime(row.finishedAt) : elapsed}
              </span>
            </div>
            <details className="request-detail">
              <summary>详情</summary>
              <div>
                <p>作业 <code>{row.id}</code> · {row.kind}</p>
                <p>入队 {clockTime(row.createdAt)} · 开始 {clockTime(row.startedAt)} · 结束 {clockTime(row.finishedAt)}</p>
                <p>
                  第 {row.attempt} 次尝试
                  {row.rebaseAttempt > 1 ? ` · 自动重验 #${row.rebaseAttempt}` : ""}
                  {row.buildSeedUsed ? " · 命中暖种子" : ""}
                </p>
                {row.publishedRevisionId && <p>集成修订 <code>{row.publishedRevisionId}</code></p>}
                {row.exitCode != null && <p>退出码 {row.exitCode}</p>}
                {row.workerNodeName && row.workerNodeId && (
                  <button
                    type="button"
                    className="vl-link-btn"
                    onClick={() => onNavigate?.("servers", { server: row.workerNodeId!, job: row.id })}
                  >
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

function History({
  title,
  rows,
  formal,
  at,
  onSelect,
  onNavigate,
}: {
  title: string;
  rows?: OpsJobRow[];
  formal: boolean;
  at: number;
  onSelect: Props["onSelect"];
  onNavigate?: Props["onNavigate"];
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

export function OperationsView({
  projects,
  value,
  claimProject,
  onChangeClaimProject,
  error,
  notice,
  busySession,
  onSelect,
  onNavigate,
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
  const formalActive = value?.formalActive || [];
  const formalRecent = value?.formalRecent || [];
  const ordActive = value?.ordinaryActive || [];
  const ordRecent = value?.ordinaryRecent || [];
  const allClaims = value?.claims || [];
  const claims = claimProject ? allClaims.filter(c => c.projectId === claimProject) : allClaims;
  const atSec = value?.observedAt || Math.floor(Date.now() / 1000);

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
        <span>Voirilean 动态算力集群</span>
        {value && <span>在线节点 {value.onlineWorkers} · 总可用槽位 {value.totalSlots}</span>}
        {onNavigate && (
          <button type="button" className="vl-link-btn" onClick={() => onNavigate("workers")}>
            管理计算节点与槽位 ↗
          </button>
        )}
      </div>

      {([
        ["formal", "正式验收队列", formalActive] as const,
        ["ordinary", "普通诊断与拆卡预检", ordActive] as const,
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
              onSelect={onSelect}
              onNavigate={onNavigate}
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
            const finishes = formalActive
              .filter(r => r.sessionId === c.sessionId)
              .map(r => ({ id: r.id, state: r.state, position: positions.formal.get(r.id) }));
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
                      <span className="compute-state" data-state="claimed">
                        {claimStateLabels[c.state] || "实现与证明中"}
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

      <History title="最近结束的诊断" rows={value ? ordRecent : undefined} formal={false} at={atSec} onSelect={onSelect} onNavigate={onNavigate} />
      <History title="最近结束的正式验收" rows={value ? formalRecent : undefined} formal at={atSec} onSelect={onSelect} onNavigate={onNavigate} />
    </section>
  );
}
