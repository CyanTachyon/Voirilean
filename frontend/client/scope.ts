import type { ProgressNode, Snapshot } from "./schema";

export type ViewScope = "campaign" | "all";
export type DeliveryKind = "mathematics" | "design" | "maintenance" | "unclassified";

// Preserve the indexer's distinction between integration history and coverage.
// A historical partial contract still supplies only its actual integrated API.
export const isIntegrated = (task: ProgressNode) => task.evidence.includes("任务登记表已集成");

export function deliveryKind(task: ProgressNode): DeliveryKind {
  if (task.cardKind === "PROOF" || task.cardKind === "MATH") return "mathematics";
  if (task.cardKind === "DESIGN") return "design";
  if (task.cardKind === "MAINTENANCE") return "maintenance";
  if (task.id.startsWith("P00")) return "maintenance";
  if (task.evidence.includes("设计或基础设施交付；不计数学证明")) return "design";
  if (task.paths.some(path => /\.lean$/.test(path))) return "mathematics";
  return "unclassified";
}

export function taskInScope(task: string | undefined, taskIds?: ReadonlySet<string>) {
  return !taskIds || (task !== undefined && taskIds.has(task));
}

/** Read-only display scope; this never changes campaign selection or budgets. */
export function projectScope(snapshot: Snapshot | null, requested: ViewScope) {
  const campaign = snapshot?.campaign;
  const focused = !!campaign && requested === "campaign";
  const campaignTaskIds = new Set(campaign?.taskIds || []);
  const campaignPhaseIds = new Set(campaign?.phaseIds || []);
  const tasks = (snapshot?.nodes || []).filter(node => node.kind === "task" && (!focused || campaignTaskIds.has(node.id)));
  const milestones = (snapshot?.nodes || []).filter(node => node.kind === "milestone" && (!focused || campaignPhaseIds.has(node.id)));
  const ownedModules = new Set(tasks.flatMap(task => task.modules));
  const modules = (snapshot?.modules || []).filter(module => !module.path.startsWith("DeformationQuantizationTest/") &&
    (!focused || module.taskIds.some(id => campaignTaskIds.has(id)) || ownedModules.has(module.id)));
  const integratedIds = new Set((snapshot?.nodes || []).filter(node => node.kind === "task" && isIntegrated(node)).map(node => node.id));
  // Only registered unfinished cards have these statuses. Unregistered roadmap
  // and horizon entries remain planned, separately visible below.
  const pending = tasks.filter(task => !isIntegrated(task) && !task.evidence.includes("deferred_horizon") && ["ready", "blocked", "active", "error"].includes(task.status));
  const held = pending.filter(task => task.sessionIds.length > 0);
  const campaignOrder = new Map((campaign?.taskIds || []).map((id, index) => [id, index]));
  const ready = pending.filter(task => !task.sessionIds.length && task.status === "ready")
    .sort((a, b) => (b.priority || 0) - (a.priority || 0) || (focused
      ? (campaignOrder.get(a.id) ?? 0) - (campaignOrder.get(b.id) ?? 0) : 0));
  const dependencyReady = pending.filter(task => task.dependsOn.every(id => integratedIds.has(id)));
  const blocked = pending.filter(task => !task.sessionIds.length && task.status === "blocked");
  const attention = pending.filter(task => !task.sessionIds.length && task.status === "error");
  const integrated = tasks.filter(isIntegrated);
  const integratedMathematics = integrated.filter(task => task.status === "completed" && deliveryKind(task) === "mathematics");
  const integratedDesigns = integrated.filter(task => deliveryKind(task) === "design");
  const integratedMaintenance = integrated.filter(task => deliveryKind(task) === "maintenance");
  const partial = integrated.filter(task => task.status === "partial");
  const planned = tasks.filter(task => !isIntegrated(task) && task.status === "planned");
  const horizon = planned.filter(task => task.evidence.includes("deferred_horizon"));
  const plannedOther = planned.filter(task => !task.evidence.includes("deferred_horizon"));
  const readyByKind = {
    mathematics: ready.filter(task => deliveryKind(task) === "mathematics"),
    design: ready.filter(task => deliveryKind(task) === "design"),
    maintenance: ready.filter(task => deliveryKind(task) === "maintenance"),
    unclassified: ready.filter(task => deliveryKind(task) === "unclassified"),
  };
  return { focused, label: focused ? `${campaign!.id} 攻坚` : "全项目", campaignTaskIds, campaignPhaseIds,
    tasks, milestones, modules, pending, held, ready, dependencyReady, blocked, attention,
    integrated, integratedMathematics, integratedDesigns, integratedMaintenance, partial, planned, horizon, plannedOther,
    readyByKind, declarations: modules.reduce((sum, module) => sum + (module.declarationCount ?? module.declarations.length), 0) };
}
