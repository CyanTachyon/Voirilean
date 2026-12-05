import { ACTIVE_SESSION_STATES, SESSION_STATE_LABELS } from "./domain";
import { formatDateTime } from "./format";
import type { SessionSummary } from "./schema";

export function currentHolders(task: string, sessions: SessionSummary[]): SessionSummary[] {
  return sessions
    .filter(session => session.task === task && ACTIVE_SESSION_STATES.has(session.state.toLowerCase()))
    .sort((a, b) => a.id.localeCompare(b.id));
}

function holderName(session: SessionSummary): string {
  return session.displayName?.trim()
    || session.username?.trim()
    || "在线协作者";
}

function holderSub(session: SessionSummary): string | null {
  const parts: string[] = [];
  if (session.username) parts.push(`@${session.username}`);
  if (session.email) parts.push(session.email);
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
                <span>{SESSION_STATE_LABELS[stateKey] || session.state}</span>
                <code title={session.id}>会话 {session.id.slice(0, 12)}</code>
              </div>
              {session.expiresAt && (
                <div className="holder-meta">
                  <span>到期时间</span>
                  <span>{formatDateTime(session.expiresAt)}</span>
                </div>
              )}
            </div>
          );
        })
      )}
    </section>
  );
}
