import type { NodeStatus, ProjectSummary } from "./schema";

const PROJECT_STATUS_ORDER: Record<ProjectSummary["status"], number> = { ACTIVE: 0, COMPLETED: 1, ARCHIVED: 2 };

export const PROJECT_STATUS_LABELS: Record<string, string> = { ACTIVE: "进行中", COMPLETED: "已完成", ARCHIVED: "已归档" };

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

export const CARD_STATUS_META: Record<NodeStatus, { label: string; color: string }> = {
  completed: { label: "已完成", color: "#4FA893" },
  active: { label: "进行中", color: "#7EA6C2" },
  ready: { label: "就绪", color: "#C4CCD8" },
  blocked: { label: "待依赖", color: "#7C8798" },
  pending_approval: { label: "待审批", color: "#DFA55B" },
  needs_human_review: { label: "需复核", color: "#DFA55B" },
  error: { label: "命题错误", color: "#D96B5A" },
  canceled: { label: "已取消", color: "#5A6673" },
};

export const CARD_STATUS_NAMES: Record<string, string> = Object.fromEntries(Object.entries(CARD_STATUS_META).map(([k, v]) => [k, v.label]));

export function isVoidedCard(status: string): boolean {
  return status === "error" || status === "canceled";
}

export function isDebrisCard(n: { status: string; splitRolledBack?: boolean | null }): boolean {
  return n.status === "canceled" || (n.status === "error" && Boolean(n.splitRolledBack));
}

export function selectFrontierNodes<T extends { id: string; status: string; priority: number }>(
  nodes: readonly T[] | undefined,
  limit = 12,
  includeReady = true,
): { active: T[]; ready: T[]; combined: T[] } {
  if (!nodes?.length) return { active: [], ready: [], combined: [] };
  const byPriority = (a: T, b: T) => b.priority - a.priority || a.id.localeCompare(b.id);
  const active = nodes.filter(n => n.status === "active").sort(byPriority);
  const readyLimit = includeReady ? Math.max(0, limit - active.length) : 0;
  const ready = readyLimit > 0 ? nodes.filter(n => n.status === "ready").sort(byPriority).slice(0, readyLimit) : [];
  return { active, ready, combined: [...active.slice(0, limit), ...ready] };
}

export function isCardPendingReview(status: string): boolean {
  return status === "pending_approval" || status === "needs_human_review";
}

export function canRepairCardTarget(card: { status: string; targetPath?: string | null }): boolean {
  return !isVoidedCard(card.status) && Boolean(card.targetPath);
}

export function canRollbackTerminalToGenesis(card: { kind?: string; cardKind?: string; status: string }): boolean {
  return (card.kind ?? card.cardKind) === "TERMINAL" && !isVoidedCard(card.status) && !isCardPendingReview(card.status);
}

export const CARD_KIND_LABELS: Record<string, string> = { PROOF: "证明", SPEC: "规格", MILESTONE: "里程碑", TERMINAL: "终极", GENESIS: "创始", MAINTENANCE: "维护" };

const JOB_KIND_SHORT_LABELS: Record<string, string> = {
  ACCEPTANCE: "验收", REBUILD: "重建", SPLIT_TYPECHECK: "拆卡",
  TERMINAL_TYPECHECK: "终检", REFUTATION_CHECK: "证伪", CHECK: "诊断", LEAN: "诊断",
};

export function jobKindShortLabel(kind: string): string {
  return JOB_KIND_SHORT_LABELS[kind.toUpperCase()] || "诊断";
}

export const ACCEPTANCE_JOB_KINDS = new Set(["ACCEPTANCE", "TERMINAL_TYPECHECK"]);
export const SPLIT_JOB_KINDS = new Set(["SPLIT_TYPECHECK", "REFUTATION_CHECK"]);
export const FORMAL_JOB_KINDS = new Set([...ACCEPTANCE_JOB_KINDS, ...SPLIT_JOB_KINDS]);

export type JobHistoryLane = "acceptance" | "typecheck" | "diagnostic";

/** Maps a job kind to the canonical backend `/api/operations/history` lane. */
export function jobHistoryLane(kind: string): JobHistoryLane {
  const k = kind.toUpperCase();
  if (k === "ACCEPTANCE" || k === "REBUILD") return "acceptance";
  if (k === "SPLIT_TYPECHECK" || k === "TERMINAL_TYPECHECK" || k === "REFUTATION_CHECK") return "typecheck";
  return "diagnostic";
}

export const LAKE_COMPILE_STEP_KEYS = new Set(["build_lib", "phase2_targets", "build_lean"]);
export const LAKE_COMPILE_STEP_LABELS = new Set(["编译主库与目标契约", "编译主库", "暂存目标验证", "目标文件编译"]);

const JOB_STATE_LABELS: Record<string, string> = {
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

export const JOB_PHASE_LABELS: Record<string, string> = Object.fromEntries(Object.entries(JOB_PHASE_PROGRESS).map(([k, [, label]]) => [k, label]));

const ACTIVE_JOB_STATES = new Set(["queued", "dispatching", "running"]);

export function isActiveJobState(state: string): boolean {
  return ACTIVE_JOB_STATES.has(state.toLowerCase());
}

export function isQueuedJobState(state: string): boolean {
  const s = state.toLowerCase();
  return s === "queued" || s === "dispatching";
}

export function jobDisplayStateLabel(state: string, kind?: string | null, phase?: string | null): string {
  const ph = (phase || "").toLowerCase();
  if (isActiveJobState(state) && ph && JOB_PHASE_LABELS[ph]) return JOB_PHASE_LABELS[ph];
  return jobStateLabel(state, kind);
}

export function canCancelJob(
  job: { state: string; projectId: string; username?: string | null },
  user: { permission: string; adminProjectIds: string[]; username?: string | null } | null | undefined,
): boolean {
  if (!user || !isActiveJobState(job.state)) return false;
  if (isProjectAdmin(user, job.projectId)) return true;
  return Boolean(job.username && user.username && job.username === user.username);
}

interface JobProgressFields {
  phase?: string | null;
  attempt?: number | null;
  activeStepLabel?: string | null;
  activeStepProgressCurrent?: number | null;
  activeStepProgressTotal?: number | null;
  activeStepProgressUnit?: string | null;
  activeStepStartedAt?: number | null;
}

export function patchJobProgressRow<T extends JobProgressFields>(
  cur: T,
  ev: JobProgressFields & { phase: string; attempt: number },
): T | null {
  const nextLabel = ev.activeStepLabel ?? null;
  const nextCur = ev.activeStepProgressCurrent ?? null;
  const nextTot = ev.activeStepProgressTotal ?? null;
  const nextUnit = ev.activeStepProgressUnit ?? null;
  const nextStartedAt =
    ev.activeStepStartedAt ??
    (cur.activeStepLabel === nextLabel && cur.phase === ev.phase ? (cur.activeStepStartedAt ?? null) : null);
  if (
    cur.phase === ev.phase &&
    cur.attempt === ev.attempt &&
    cur.activeStepLabel === nextLabel &&
    cur.activeStepProgressCurrent === nextCur &&
    cur.activeStepProgressTotal === nextTot &&
    cur.activeStepProgressUnit === nextUnit &&
    cur.activeStepStartedAt === nextStartedAt
  ) return null;
  return {
    ...cur,
    phase: ev.phase,
    attempt: ev.attempt,
    activeStepLabel: nextLabel,
    activeStepProgressCurrent: nextCur,
    activeStepProgressTotal: nextTot,
    activeStepProgressUnit: nextUnit,
    activeStepStartedAt: nextStartedAt,
  };
}

const SESSION_STATE_LABELS: Record<string, string> = { active: "实现中", completed: "已完成", aborted: "已中止" };

export const FEEDBACK_KIND_LABELS: Record<string, string> = { INVALID_STATEMENT: "命题错误", GIVE_UP: "放弃反馈", ROLLBACK_NOTICE: "回退通知", HUMAN_NOTE: "人工备注" };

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

type BadgeTone = "danger" | "warn" | "ok" | "info" | "violet" | "muted" | "neutral";

const TONE_MINERAL_CLASS: Record<BadgeTone, string> = {
  neutral: "",
  ok: "vlm-tone-jade",
  info: "vlm-tone-celadon",
  warn: "vlm-tone-ochre",
  danger: "vlm-tone-cinnabar",
  violet: "vlm-tone-plum",
  muted: "vlm-tone-muted",
};

export function badgeToneClass(tone: BadgeTone): string {
  const m = TONE_MINERAL_CLASS[tone];
  return m ? `vlm-stamp ${m}` : "vlm-stamp";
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

const SESSION_STATE_TONES: Record<string, BadgeTone> = { completed: "ok", active: "info", aborted: "muted" };
const PROJECT_STATUS_TONES: Record<string, BadgeTone> = { ACTIVE: "info", COMPLETED: "ok", ARCHIVED: "muted" };
const JOB_STATE_TONES: Record<string, BadgeTone> = {
  passed: "ok", failed: "danger", resource_failed: "danger",
  running: "info", dispatching: "info", queued: "warn", cancelled: "muted",
};

export function sessionStateTone(state: string): BadgeTone {
  return SESSION_STATE_TONES[state.toLowerCase()] ?? "neutral";
}

export function projectStatusTone(status: string): BadgeTone {
  return PROJECT_STATUS_TONES[status.toUpperCase()] ?? "neutral";
}

export function jobStateTone(state: string): BadgeTone {
  return JOB_STATE_TONES[state.toLowerCase()] ?? "neutral";
}

export function badgeToneToMineral(tone: string): "vlm-tone-jade" | "vlm-tone-cinnabar" | "vlm-tone-celadon" | "vlm-tone-ochre" | "vlm-tone-muted" {
  switch (tone) {
    case "ok": return "vlm-tone-jade";
    case "danger": return "vlm-tone-cinnabar";
    case "info": return "vlm-tone-celadon";
    case "warn": return "vlm-tone-ochre";
    default: return "vlm-tone-muted";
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
  if (s === "active" && k) {
    if (js === "queued") return "warn";
    if (k === "ACCEPTANCE") return "ok";
    return "violet";
  }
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
  if (s === "active" && k) {
    const prefix = jobKindShortLabel(k);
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
