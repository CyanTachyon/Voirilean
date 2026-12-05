import type { ProgressNode, Snapshot } from "./schema";

export const isIntegrated = (task: ProgressNode) =>
  task.status === "completed" || task.status === "design";

export function projectScope(snapshot: Snapshot | null) {
  const tasks = (snapshot?.nodes || []).filter(node => node.status !== "archived" && node.status !== "rolled_back");
  const modules = (snapshot?.modules || []).filter(module => !module.path.startsWith("test/"));
  const pending = tasks.filter(
    task => !isIntegrated(task) && ["ready", "blocked", "active", "error", "pending_approval", "needs_human_review"].includes(task.status),
  );
  const held = pending.filter(task => task.status === "active" || task.sessionIds.length > 0);
  const ready = pending
    .filter(task => !task.sessionIds.length && task.status === "ready")
    .sort((a, b) => (b.priority || 0) - (a.priority || 0));
  const blocked = pending.filter(task => !task.sessionIds.length && task.status === "blocked");
  const attention = pending.filter(
    task => !task.sessionIds.length && ["error", "pending_approval", "needs_human_review"].includes(task.status),
  );
  const integrated = tasks.filter(isIntegrated);
  return {
    tasks,
    modules,
    pending,
    held,
    ready,
    blocked,
    attention,
    integrated,
    declarations: modules.reduce((sum, module) => sum + (module.declarationCount ?? module.declarations.length), 0),
  };
}
