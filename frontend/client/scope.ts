import type { ProgressNode, Snapshot } from "./schema";

export type ViewScope = "campaign" | "all";
export type DeliveryKind = "mathematics" | "design" | "maintenance" | "unclassified";

export const isIntegrated = (task: ProgressNode) =>
  task.status === "completed" || task.status === "design";

export function deliveryKind(task: ProgressNode): DeliveryKind {
  if (task.cardKind === "GENESIS" || task.cardKind === "TERMINAL" || task.cardKind === "SPEC" || task.cardKind === "PROOF" || task.cardKind === "MATH") {
    return "mathematics";
  }
  if (task.cardKind === "DESIGN") return "design";
  if (task.cardKind === "MAINTENANCE") return "maintenance";
  if (task.paths.some(path => /\.lean$/.test(path))) return "mathematics";
  return "unclassified";
}

export function projectScope(snapshot: Snapshot | null, _requested: ViewScope = "all") {
  const tasks = (snapshot?.nodes || []).filter(node => node.kind === "task" && node.status !== "archived" && node.status !== "rolled_back");
  const modules = (snapshot?.modules || []).filter(module => !module.path.startsWith("test/"));
  const integratedIds = new Set(tasks.filter(isIntegrated).map(node => node.id));
  const pending = tasks.filter(task => !isIntegrated(task) && ["ready", "blocked", "active", "error", "pending_approval", "needs_human_review"].includes(task.status));
  const held = pending.filter(task => task.status === "active" || task.sessionIds.length > 0);
  const ready = pending
    .filter(task => !task.sessionIds.length && task.status === "ready")
    .sort((a, b) => (b.priority || 0) - (a.priority || 0));
  const dependencyReady = pending.filter(task => task.dependsOn.every(id => integratedIds.has(id)));
  const blocked = pending.filter(task => !task.sessionIds.length && task.status === "blocked");
  const attention = pending.filter(task => !task.sessionIds.length && ["error", "pending_approval", "needs_human_review"].includes(task.status));
  const integrated = tasks.filter(isIntegrated);
  const integratedMathematics = integrated.filter(task => task.status === "completed" && deliveryKind(task) === "mathematics");
  const integratedDesigns = integrated.filter(task => deliveryKind(task) === "design");
  const integratedMaintenance = integrated.filter(task => deliveryKind(task) === "maintenance");
  const planned = tasks.filter(task => !isIntegrated(task) && task.status === "planned");
  const readyByKind = {
    mathematics: ready.filter(task => deliveryKind(task) === "mathematics"),
    design: ready.filter(task => deliveryKind(task) === "design"),
    maintenance: ready.filter(task => deliveryKind(task) === "maintenance"),
    unclassified: ready.filter(task => deliveryKind(task) === "unclassified"),
  };
  return {
    focused: false,
    label: snapshot?.project.slug || "全项目",
    tasks,
    modules,
    pending,
    held,
    ready,
    dependencyReady,
    blocked,
    attention,
    integrated,
    integratedMathematics,
    integratedDesigns,
    integratedMaintenance,
    planned,
    readyByKind,
    declarations: modules.reduce((sum, module) => sum + (module.declarationCount ?? module.declarations.length), 0),
  };
}
