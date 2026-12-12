import { Activity, BarChart3, Cpu, Layers3, Server, Shield, Users } from "lucide-react";

export const pages = [
  { id: "project", title: "项目情况", shortTitle: "项目", icon: Layers3 },
  { id: "operations", title: "任务与计算", shortTitle: "任务", icon: Activity },
  { id: "people", title: "协作者榜单", shortTitle: "榜单", icon: Users },
  { id: "servers", title: "服务器监控", shortTitle: "监控", icon: Server },
  { id: "performance", title: "性能监控", shortTitle: "性能", icon: BarChart3 },
  { id: "workers", title: "计算节点", shortTitle: "节点", icon: Cpu },
  { id: "admin", title: "系统管理", shortTitle: "管理", icon: Shield },
] as const;

export type Page = (typeof pages)[number]["id"];

export const MOBILE_PRIMARY_PAGE_IDS: readonly Page[] = [
  "project",
  "operations",
  "people",
  "servers",
];

export function currentPage(): Page {
  const id = new URLSearchParams(location.search).get("view");
  return pages.find(page => page.id === id)?.id || "project";
}

export function pageURL(page: Page, params?: Record<string, string | undefined>): string {
  const qs = new URLSearchParams();
  if (page !== "project") qs.set("view", page);
  if (params) {
    for (const [k, v] of Object.entries(params)) {
      if (v) qs.set(k, v);
    }
  }
  const s = qs.toString();
  return s ? `/?${s}` : "/";
}

export function parseInitialLocation(): { projectId: string; task?: string } {
  const qs = new URLSearchParams(location.search);
  const rawProject = qs.get("projectId")?.trim() || "";
  const rawTask = qs.get("task")?.trim() || "";
  if (!rawTask) return { projectId: rawProject };
  const colon = rawTask.indexOf(":");
  if (colon > 0) {
    return { projectId: rawProject || rawTask.slice(0, colon), task: rawTask.slice(colon + 1) };
  }
  return { projectId: rawProject, task: rawTask };
}

export function replaceQueryParams(updates: Record<string, string | null | undefined>) {
  const url = new URL(location.href);
  for (const [k, v] of Object.entries(updates)) {
    if (v) url.searchParams.set(k, v);
    else url.searchParams.delete(k);
  }
  const next = url.pathname + url.search + url.hash;
  if (next !== location.pathname + location.search + location.hash) {
    history.replaceState(history.state, "", next);
  }
}
