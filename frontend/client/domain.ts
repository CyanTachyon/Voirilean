import type { NodeStatus, ProjectSummary } from "./schema";

export const PROJECT_STATUS_ORDER: Record<ProjectSummary["status"], number> = {
  ACTIVE: 0,
  COMPLETED: 1,
  ARCHIVED: 2,
};

export const PROJECT_STATUS_LABELS: Record<string, string> = {
  ACTIVE: "进行中",
  COMPLETED: "已完成",
  ARCHIVED: "已归档",
};

export function compareProjects(
  a: Pick<ProjectSummary, "status" | "createdAt" | "id">,
  b: Pick<ProjectSummary, "status" | "createdAt" | "id">,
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
  return a.id.localeCompare(b.id);
}

export const CARD_STATUS_META: Record<NodeStatus, { label: string; graphLabel: string; color: string }> = {
  completed: { label: "已完成", graphLabel: "已完成", color: "#10B981" },
  active: { label: "进行中", graphLabel: "进行中", color: "#3B82F6" },
  ready: { label: "就绪", graphLabel: "就绪", color: "#D4D4D8" },
  blocked: { label: "待依赖", graphLabel: "待依赖", color: "#71717A" },
  pending_approval: { label: "待审批", graphLabel: "待审批", color: "#F59E0B" },
  needs_human_review: { label: "需复核", graphLabel: "需复核", color: "#F59E0B" },
  error: { label: "命题错误", graphLabel: "错误", color: "#EF4444" },
  canceled: { label: "已取消", graphLabel: "已取消", color: "#52525B" },
};

export const CARD_STATUS_NAMES: Record<string, string> = Object.fromEntries(
  Object.entries(CARD_STATUS_META).map(([k, v]) => [k, v.label]),
);

export const CARD_KIND_LABELS: Record<string, string> = {
  PROOF: "证明", SPEC: "规格", MILESTONE: "里程碑", TERMINAL: "终极", GENESIS: "创始", MAINTENANCE: "维护",
};

export const JOB_STATE_LABELS: Record<string, string> = {
  queued: "排队", dispatching: "派发中", running: "处理中", passed: "已通过",
  failed: "失败", resource_failed: "资源失败", cancelled: "已取消",
};

export function jobStateLabel(state: string, kind?: string | null): string {
  const s = state.toLowerCase();
  if (s === "passed") {
    if (!kind) return "已通过";
    return kind.toUpperCase() === "ACCEPTANCE" ? "已集成" : "诊断通过";
  }
  return JOB_STATE_LABELS[s] || state;
}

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
export const ACTIVE_JOB_STATES = new Set(["queued", "dispatching", "running"]);

export function isActiveJobState(state: string): boolean {
  return ACTIVE_JOB_STATES.has(state.toLowerCase());
}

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
  MILESTONE_ROLLED_BACK: "里程碑回退",
  TERMINAL_ROLLED_BACK: "终极卡退回",
  TERMINAL_INVALID_THRESHOLD: "终极卡达报错阈值",
  TARGET_REPAIRED: "目标契约已修复",
  OUTGOING_ALL_VOIDED: "下游出边全作废",
};

export type BadgeTone = "danger" | "warn" | "ok" | "info" | "violet" | "muted" | "neutral";

export function badgeToneClass(tone: BadgeTone): string {
  return tone === "neutral" ? "vl-badge" : `vl-badge tone-${tone}`;
}

const DANGER_REASONS = new Set([
  "INVALID_STATEMENT",
  "ADMIN_MARK_ERROR",
  "SPLIT_ROLLED_BACK",
  "MILESTONE_ROLLED_BACK",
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

export function projectStatusTone(status: string): BadgeTone {
  switch (status.toUpperCase()) {
    case "ACTIVE":
      return "info";
    case "COMPLETED":
      return "ok";
    case "ARCHIVED":
      return "muted";
    default:
      return "neutral";
  }
}

export function jobStateTone(state: string): BadgeTone {
  switch (state.toLowerCase()) {
    case "passed":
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

export function isProjectAdmin(
  user: { permission: string; adminProjectIds: string[] } | null | undefined,
  projectId: string | null | undefined,
): boolean {
  if (!user) return false;
  if (user.permission === "ADMIN") return true;
  return Boolean(projectId && user.adminProjectIds.includes(projectId));
}

export function sessionStatusTone(
  state: string,
  activeJobKind?: string | null,
  activeJobState?: string | null,
): BadgeTone {
  const s = state.toLowerCase();
  const k = (activeJobKind || "").toUpperCase();
  const js = (activeJobState || "").toLowerCase();
  if ((s === "active" || s === "review") && k) {
    if (js === "queued") return "warn";
    if (k === "ACCEPTANCE") return "ok";
    return "violet";
  }
  if (s === "review") return "ok";
  if (s === "active") return "info";
  return sessionStateTone(s);
}

export function sessionStatusLabel(
  state: string,
  activeJobKind?: string | null,
  activeJobState?: string | null,
): string {
  const s = state.toLowerCase();
  const k = (activeJobKind || "").toUpperCase();
  const js = (activeJobState || "").toLowerCase();
  if ((s === "active" || s === "review") && k) {
    const prefix =
      k === "ACCEPTANCE"
        ? "验收"
        : k === "SPLIT_TYPECHECK"
          ? "拆卡检查"
          : k === "TERMINAL_TYPECHECK"
            ? "终极预检"
            : k === "REBUILD"
              ? "重建"
              : "诊断";
    if (js === "queued") return `${prefix}排队中`;
    if (js === "dispatching") return `${prefix}派发中`;
    return k === "ACCEPTANCE" ? "正式验收中" : `${prefix}中`;
  }
  return SESSION_STATE_LABELS[s] || state;
}

export function buildCacheBadgeMeta(
  bc:
    | {
        activeRebuildJobId?: string | null;
        activeRebuildPhase?: string | null;
        activeRebuildState?: string | null;
        upToDate?: boolean;
        cached?: boolean;
        cachedModules?: number;
        totalModules?: number;
      }
    | null
    | undefined,
): { label: string; tone: BadgeTone; rebuildLabel: string | null } {
  if (bc?.activeRebuildJobId) {
    const key = (bc.activeRebuildPhase || bc.activeRebuildState || "QUEUED").toLowerCase();
    const rebuildLabel = JOB_PHASE_LABELS[key] || JOB_STATE_LABELS[key] || key;
    return { label: `预热中 · ${rebuildLabel}`, tone: "info", rebuildLabel };
  }
  const modLabel =
    (bc?.totalModules ?? 0) > 0
      ? `${(bc?.cachedModules ?? 0).toLocaleString()}/${bc!.totalModules!.toLocaleString()}`
      : `${(bc?.cachedModules ?? 0).toLocaleString()} .olean`;
  if (bc?.upToDate) {
    return { label: `缓存就绪 (${modLabel})`, tone: "ok", rebuildLabel: null };
  }
  if (bc?.cached) {
    return { label: `缓存过期 (${modLabel})`, tone: "warn", rebuildLabel: null };
  }
  return { label: "未预热缓存", tone: "muted", rebuildLabel: null };
}
