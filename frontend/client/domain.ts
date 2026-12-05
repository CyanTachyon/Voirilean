import type { NodeStatus } from "./schema";

export const CARD_STATUS_META: Record<NodeStatus, { label: string; graphLabel: string; color: string }> = {
  completed: { label: "已集成", graphLabel: "已完成", color: "#62dca1" },
  active: { label: "已领取", graphLabel: "已领取", color: "#efbd63" },
  ready: { label: "依赖就绪", graphLabel: "依赖就绪", color: "#8cabdf" },
  blocked: { label: "等待依赖", graphLabel: "待依赖", color: "#728395" },
  planned: { label: "规划中", graphLabel: "规划中", color: "#637789" },
  design: { label: "设计完成", graphLabel: "已设计", color: "#63c6c9" },
  error: { label: "需处理", graphLabel: "需处理", color: "#ee7b87" },
  pending_approval: { label: "待审批", graphLabel: "待审批", color: "#f3b758" },
  needs_human_review: { label: "需人工复核", graphLabel: "需人工复核", color: "#ee7b87" },
  rolled_back: { label: "已回退", graphLabel: "已回退", color: "#8a6c7a" },
  archived: { label: "已归档", graphLabel: "已归档", color: "#566471" },
};

export const CARD_STATUS_NAMES: Record<string, string> = Object.fromEntries(
  Object.entries(CARD_STATUS_META).map(([k, v]) => [k, v.label]),
);

export const CARD_KIND_LABELS: Record<string, string> = {
  PROOF: "证明",
  SPEC: "规格",
  TERMINAL: "终极",
  GENESIS: "创始",
  MATH: "数学",
  DESIGN: "设计",
  MAINTENANCE: "维护",
};

export const GROUP_NAMES: Record<string, string> = {
  ROOT: "元卡片",
  S: "公共规格",
  G: "通用证明",
  T: "终极目标",
};

export const JOB_STATE_LABELS: Record<string, string> = {
  queued: "排队",
  dispatching: "派发中",
  running: "处理中",
  passed: "诊断通过",
  integrated: "已集成",
  failed: "失败",
  resource_failed: "资源失败",
  cancelled: "已取消",
};

export const JOB_PHASE_LABELS: Record<string, string> = {
  queued: "排队等待",
  syncing: "同步源码",
  seeding: "恢复构建种子",
  source_check: "源码安全检查",
  compiling: "编译检查",
  full_build: "完整构建",
  axiom_audit: "显式公理审计",
  finished: "已完成",
};

export const JOB_PHASE_PROGRESS: Record<string, [number, string]> = {
  queued: [25, "排队等待"],
  syncing: [40, "同步源码"],
  seeding: [52, "恢复暖种子"],
  source_check: [60, "源码安全检查"],
  compiling: [72, "Lean 编译"],
  full_build: [80, "完整构建"],
  axiom_audit: [92, "公理审计"],
  finished: [100, "已完成"],
};

export const ACTIVE_SESSION_STATES = new Set(["active", "review", "validation_failed"]);

export const SESSION_STATE_LABELS: Record<string, string> = {
  active: "实现中",
  review: "正式验收中",
  validation_failed: "验收失败待修复",
};
