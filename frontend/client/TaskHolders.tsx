import type { SessionSummary } from "./schema";

const held = new Set(["claimed", "review", "conflict", "validation_failed", "retained", "setup_failed"]);
const states: Record<string, string> = { claimed: "实现中", review: "正式验收流程",
  conflict: "冲突待处理", validation_failed: "验收失败待修复",
  retained: "保留领取", setup_failed: "工作区准备失败" };

export function currentHolders(task: string, sessions: SessionSummary[]): SessionSummary[] {
  return sessions.filter(session => session.task === task && held.has(session.state))
    .sort((a, b) => a.id.localeCompare(b.id));
}

function identity(session: SessionSummary) {
  return session.author?.name?.trim() || "未记录 Git 身份";
}

export function HolderNames({ task, sessions }: { task: string; sessions: SessionSummary[] }) {
  const holders = currentHolders(task, sessions);
  return holders.length ? <small className="holder-inline" title={holders.map(s =>
    s.author?.email ? identity(s) + " <" + s.author.email + ">" : identity(s)).join("；")}>
    持有者：{holders.map(identity).join("、")}
  </small> : null;
}

export function TaskHolders({ task, sessions }: { task: string; sessions: SessionSummary[] }) {
  const holders = currentHolders(task, sessions);
  return <section className="task-holders" aria-label="当前任务持有者">
    <h3>当前持有者 · Git Author</h3>
    {!holders.length ? <p className="muted small">当前无人持有；历史作者不表示仍持有此卡。</p>
      : holders.map(session => <div className="holder-card" key={session.id}>
        <strong>{identity(session)}</strong>
        {session.author?.email && <code className="holder-email">{session.author.email}</code>}
        <div className="holder-meta"><span>{states[session.state] || session.state}</span>
          <code title={session.id}>会话 {session.id.slice(0, 12)}</code></div>
      </div>)}
    <p className="muted small">身份取自领取时冻结的 Git Author；服务器集成 Committer 另计。只读展示，不提供代领或释放操作。</p>
  </section>;
}
