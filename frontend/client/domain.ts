import type { CardFeedbackView, NodeStatus, PanelCardSessionItem, ProjectSummary } from "./schema";

export const PROJECT_STATUS_ORDER: Record<ProjectSummary["status"], number> = {
  ACTIVE: 0,
  COMPLETED: 1,
  ARCHIVED: 2,
};

export function compareProjects(
  a: Pick<ProjectSummary, "status" | "createdAt" | "id" | "slug">,
  b: Pick<ProjectSummary, "status" | "createdAt" | "id" | "slug">,
): number {
  const sa = PROJECT_STATUS_ORDER[a.status] ?? 99;
  const sb = PROJECT_STATUS_ORDER[b.status] ?? 99;
  if (sa !== sb) return sa - sb;
  const ta = a.createdAt ? Date.parse(a.createdAt) : Number.NaN;
  const tb = b.createdAt ? Date.parse(b.createdAt) : Number.NaN;
  const aValid = Number.isFinite(ta);
  const bValid = Number.isFinite(tb);
  if (aValid && bValid && ta !== tb) return ta - tb;
  if (aValid !== bValid) return aValid ? -1 : 1;
  return (a.slug || a.id).localeCompare(b.slug || b.id);
}

export const CARD_STATUS_META: Record<NodeStatus, { label: string; graphLabel: string; color: string }> = {
  completed: { label: "已完成", graphLabel: "已完成", color: "#10B981" },
  active: { label: "进行中", graphLabel: "进行中", color: "#3B82F6" },
  ready: { label: "依赖就绪", graphLabel: "就绪", color: "#D4D4D8" },
  blocked: { label: "等待依赖", graphLabel: "待依赖", color: "#71717A" },
  pending_approval: { label: "待审批", graphLabel: "待审批", color: "#F59E0B" },
  needs_human_review: { label: "需复核", graphLabel: "需复核", color: "#F59E0B" },
  error: { label: "命题错误", graphLabel: "错误", color: "#EF4444" },
  canceled: { label: "已取消", graphLabel: "已取消", color: "#52525B" },
};

export const CARD_STATUS_NAMES: Record<string, string> = Object.fromEntries(
  Object.entries(CARD_STATUS_META).map(([k, v]) => [k, v.label]),
);

export const CARD_KIND_LABELS: Record<string, string> = {
  PROOF: "证明", SPEC: "规格", TERMINAL: "终极", GENESIS: "创始", MAINTENANCE: "维护",
};

export const GROUP_NAMES: Record<string, string> = {
  ROOT: "元卡片", S: "公共规格", M: "维护修复", G: "通用证明", T: "终极目标",
};

export function deriveCardGroup(cardKind: string, code: string): string {
  if (cardKind === "GENESIS" || cardKind === "TERMINAL") return "ROOT";
  if (cardKind === "SPEC") return "S";
  if (cardKind === "MAINTENANCE") return "M";
  return code.slice(0, 1).toUpperCase() || "G";
}

export const JOB_STATE_LABELS: Record<string, string> = {
  queued: "排队", dispatching: "派发中", running: "处理中", passed: "诊断通过",
  integrated: "已集成", failed: "失败", resource_failed: "资源失败", cancelled: "已取消",
};

export const JOB_PHASE_PROGRESS: Record<string, [number, string]> = {
  queued: [8, "排队等待"],
  syncing: [22, "同步源码"],
  source_check: [38, "源码安全检查"],
  seeding: [50, "恢复构建种子"],
  full_build: [68, "完整构建"],
  compiling: [82, "编译检查"],
  axiom_audit: [93, "显式公理审计"],
  finished: [100, "已完成"],
};

export const JOB_PHASE_LABELS: Record<string, string> = Object.fromEntries(
  Object.entries(JOB_PHASE_PROGRESS).map(([k, [, label]]) => [k, label]),
);

export const ACTIVE_SESSION_STATES = new Set(["active", "review"]);

export const SESSION_STATE_LABELS: Record<string, string> = {
  active: "实现中",
  review: "正式验收中",
  completed: "已完成",
  given_up: "已放弃",
  timed_out: "已超时",
  rolled_back: "已回滚",
};

export const FEEDBACK_KIND_LABELS: Record<string, string> = {
  INVALID_STATEMENT: "命题错误",
  GIVE_UP: "放弃反馈",
  ROLLBACK_NOTICE: "回退通知",
  HUMAN_NOTE: "人工备注",
};

export const GIVE_UP_REASON_LABELS: Record<string, string> = {
  INVALID_STATEMENT: "命题错误",
  TOO_HARD: "难度过高",
  OTHER: "其他原因",
  ADMIN_MARK_ERROR: "管理员标记 ERROR",
  ADMIN_MARK_CANCELED: "管理员标记 CANCELED",
  ADMIN_REOPEN: "管理员重新开放",
  APPROVED: "审批通过",
  SPLIT_ROLLED_BACK: "拆卡错误终结",
  TERMINAL_ROLLED_BACK: "终极卡退回",
  TERMINAL_INVALID_THRESHOLD: "终极卡达报错阈值",
  TARGET_REPAIRED: "目标契约已修复",
  OUTGOING_ALL_VOIDED: "下游出边全作废",
};

export type BadgeTone = "danger" | "warn" | "ok" | "info" | "muted" | "neutral";

export function badgeToneClass(tone: BadgeTone): string {
  return tone === "neutral" ? "vl-badge" : `vl-badge tone-${tone}`;
}

const DANGER_REASONS = new Set([
  "INVALID_STATEMENT",
  "ADMIN_MARK_ERROR",
  "SPLIT_ROLLED_BACK",
  "TERMINAL_ROLLED_BACK",
  "TERMINAL_INVALID_THRESHOLD",
  "OUTGOING_ALL_VOIDED",
]);

export function feedbackReasonTone(reason: string): BadgeTone {
  const key = reason.toUpperCase();
  if (DANGER_REASONS.has(key)) return "danger";
  if (key === "TOO_HARD") return "warn";
  if (key === "APPROVED" || key === "TARGET_REPAIRED") return "ok";
  if (key === "ADMIN_REOPEN") return "info";
  if (key === "ADMIN_MARK_CANCELED" || key === "OTHER") return "muted";
  return "neutral";
}

export function feedbackKindTone(kind: string, reason?: string | null): BadgeTone {
  const k = kind.toUpperCase();
  const r = reason ? reason.toUpperCase() : "";
  if (k === "INVALID_STATEMENT") return "danger";
  if (k === "ROLLBACK_NOTICE") {
    return r && feedbackReasonTone(r) === "danger" ? "danger" : "warn";
  }
  if (k === "GIVE_UP") {
    if (r === "INVALID_STATEMENT") return "danger";
    if (r === "TOO_HARD") return "warn";
    return "muted";
  }
  if (k === "HUMAN_NOTE") {
    if (r === "APPROVED" || r === "TARGET_REPAIRED") return "ok";
    return "info";
  }
  return "neutral";
}

export function sessionStateTone(state: string): BadgeTone {
  switch (state.toLowerCase()) {
    case "completed":
      return "ok";
    case "active":
    case "review":
      return "info";
    case "rolled_back":
      return "danger";
    case "timed_out":
      return "warn";
    case "given_up":
      return "muted";
    default:
      return "neutral";
  }
}

export function jobStateTone(state: string): BadgeTone {
  switch (state.toLowerCase()) {
    case "passed":
    case "integrated":
      return "ok";
    case "failed":
    case "resource_failed":
      return "danger";
    case "running":
    case "dispatching":
      return "info";
    case "queued":
      return "warn";
    case "cancelled":
      return "muted";
    default:
      return "neutral";
  }
}

/**
 * Deterministic 1-to-1 matcher linking each `given_up` session to its originating
 * `INVALID_STATEMENT` or `GIVE_UP` feedback entry so session rows can explicitly
 * surface error causes (e.g. 命题错误 / 难度过高) instead of only "已放弃".
 */
export function matchSessionsToFeedbacks(
  sessions: readonly PanelCardSessionItem[],
  feedbacks: readonly CardFeedbackView[],
): Map<string, CardFeedbackView> {
  const out = new Map<string, CardFeedbackView>();
  const candidates = feedbacks.filter(
    fb => fb.kind === "INVALID_STATEMENT" || fb.kind === "GIVE_UP",
  );
  if (candidates.length === 0) return out;

  const usedIds = new Set<string>();
  for (const s of sessions) {
    if (s.state.toLowerCase() !== "given_up") continue;
    const reason = (s.failureReason || "").trim();
    if (!reason) continue;

    const sessTs = Date.parse(s.endedAt || s.createdAt);
    let best: CardFeedbackView | null = null;
    let bestScore = -1;
    let bestDt = Number.POSITIVE_INFINITY;

    for (const fb of candidates) {
      if (usedIds.has(fb.id)) continue;
      const msg = fb.message.trim();
      let score = -1;
      if (msg === reason) score = 1000;
      else if (msg.startsWith(`${reason}\nEvidence:`)) score = 800;
      else if (msg.startsWith(reason)) score = 500;
      if (score < 0) continue;

      if (fb.byUsername && s.username && fb.byUsername === s.username) {
        score += 200;
      }
      const fbTs = Date.parse(fb.createdAt);
      const dt =
        Number.isFinite(sessTs) && Number.isFinite(fbTs)
          ? Math.abs(fbTs - sessTs)
          : Number.POSITIVE_INFINITY;
      if (dt <= 120_000) score += 100;

      if (score > bestScore || (score === bestScore && dt < bestDt)) {
        best = fb;
        bestScore = score;
        bestDt = dt;
      }
    }

    if (best) {
      usedIds.add(best.id);
      out.set(s.id, best);
    }
  }
  return out;
}

export function isProjectAdmin(
  user: { permission: string; adminProjectIds: string[] } | null | undefined,
  projectId: string | null | undefined,
): boolean {
  if (!user) return false;
  if (user.permission === "ADMIN") return true;
  return Boolean(projectId && user.adminProjectIds.includes(projectId));
}
