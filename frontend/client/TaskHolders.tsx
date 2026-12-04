import type { SessionSummary } from "./schema";

const activeSessionStates = new Set(["active", "review", "validation_failed", "conflict"]);
const sessionStateLabels: Record<string, string> = {
  active: "实现中",
  review: "正式验收中",
  validation_failed: "验收失败待修复",
  conflict: "合并冲突待处理",
};

export function currentHolders(task: string, sessions: SessionSummary[]): SessionSummary[] {
  return sessions
    .filter(session => session.task === task && activeSessionStates.has(session.state.toLowerCase()))
    .sort((a, b) => a.id.localeCompare(b.id));
}

function holderName(session: SessionSummary): string {
  return session.displayName?.trim()
    || session.author?.name?.trim()
    || session.username?.trim()
    || "在线协作者";
}

function holderSub(session: SessionSummary): string | null {
  const parts: string[] = [];
  if (session.username) parts.push(`@${session.username}`);
  if (session.author?.email) parts.push(session.author.email);
  return parts.length ? parts.join(" · ") : null;
}

export function HolderNames({ task, sessions }: { task: string; sessions: SessionSummary[] }) {
  const holders = currentHolders(task, sessions);
  return holders.length ? (
    <small
      className="holder-inline"
      title={holders.map(s => holderSub(s) ? `${holderName(s)} (${holderSub(s)})` : holderName(s)).join("；")}
    >
      持有者：{holders.map(holderName).join("、")}
    </small>
  ) : null;
}

export function TaskHolders({ task, sessions }: { task: string; sessions: SessionSummary[] }) {
  const holders = currentHolders(task, sessions);
  return (
    <section className="task-holders" aria-label="当前会话持有者">
      <h3>当前持有会话</h3>
      {!holders.length ? (
        <p className="muted small">当前无活跃会话持有该任务卡。</p>
      ) : (
        holders.map(session => {
          const sub = holderSub(session);
          const stateKey = session.state.toLowerCase();
          return (
            <div className="holder-card" key={session.id}>
              <strong>{holderName(session)}</strong>
              {sub && <code className="holder-email">{sub}</code>}
              <div className="holder-meta">
                <span>{sessionStateLabels[stateKey] || session.state}</span>
                <code title={session.id}>会话 {session.id.slice(0, 12)}</code>
              </div>
              {session.expiresAt && (
                <div className="holder-meta">
                  <span>到期时间</span>
                  <span>{new Date(session.expiresAt).toLocaleString("zh-CN", { hour12: false })}</span>
                </div>
              )}
            </div>
          );
        })
      )}
    </section>
  );
}
