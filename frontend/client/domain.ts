import type { NodeStatus } from "./schema";

export const CARD_STATUS_META: Record<NodeStatus, { label: string; graphLabel: string; color: string }> = {
  completed: { label: "已集成", graphLabel: "已完成", color: "#62dca1" },
  active: { label: "已领取", graphLabel: "已领取", color: "#efbd63" },
  ready: { label: "依赖就绪", graphLabel: "依赖就绪", color: "#8cabdf" },
  blocked: { label: "等待依赖", graphLabel: "待依赖", color: "#728395" },
  pending_approval: { label: "待审批", graphLabel: "待审批", color: "#f3b758" },
  needs_human_review: { label: "需人工复核", graphLabel: "需人工复核", color: "#ee7b87" },
  error: { label: "命题错误", graphLabel: "错误", color: "#e56b73" },
  canceled: { label: "已取消", graphLabel: "已取消", color: "#7f8490" },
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
  active: "实现中", review: "正式验收中",
};
