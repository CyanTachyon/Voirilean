import { ACTIVE_SESSION_STATES } from "./domain";
import type { SessionSummary } from "./schema";

function currentHolders(task: string, sessions: SessionSummary[]): SessionSummary[] {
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
