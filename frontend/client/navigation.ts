import { Activity, BarChart3, Cpu, Orbit, Shield, Users } from "lucide-react";

export const domains = [
  { id: "cosmos", title: "宇宙", shortTitle: "宇宙", icon: Orbit },
  { id: "mission", title: "运行台", shortTitle: "运行台", icon: Activity },
  { id: "grid", title: "算力网", shortTitle: "算力网", icon: Cpu },
  { id: "people", title: "荣誉榜", shortTitle: "荣誉榜", icon: Users },
  { id: "stats", title: "统计", shortTitle: "统计", icon: BarChart3 },
  { id: "governance", title: "治理", shortTitle: "治理", icon: Shield },
] as const;

export type DomainId = (typeof domains)[number]["id"];
export type ViewId = DomainId | "account";
export type AccountTab = "profile" | "workspace" | "worker" | "mcp" | "agent";
export type ProjectSubview = "cards" | "lean" | "overview" | "docs";
export type CardViewMode = "cosmos" | "dag" | "table";
export type LeanViewMode = "constellation" | "spectral" | "treemap";

const ACCOUNT_TABS: readonly AccountTab[] = ["profile", "workspace", "worker", "mcp", "agent"];

export interface ParsedLocation {
  view: ViewId;
  accountTab: AccountTab;
  projectId: string;
  sub: ProjectSubview;
  cardMode: CardViewMode;
  leanMode: LeanViewMode;
  card?: string;
  job?: string;
  doc?: string;
  line?: number;
}

export function parseAccountTab(raw: string | null | undefined): AccountTab {
  const trimmed = raw?.trim();
  return ACCOUNT_TABS.find(t => t === trimmed) || "profile";
}

export function currentView(search = location.search): ViewId {
  const raw = new URLSearchParams(search).get("view")?.trim();
  if (raw === "account") return "account";
  return domains.find(d => d.id === raw)?.id || "cosmos";
}

export function parseInitialLocation(search = location.search): ParsedLocation {
  const qs = new URLSearchParams(search);
  const view = currentView(search);
  const accountTab = parseAccountTab(qs.get("tab"));
  const projectId = (qs.get("projectId") || qs.get("project"))?.trim() || "";
  const rawSub = qs.get("sub")?.trim();
  const doc = qs.get("doc")?.trim() || undefined;
  const sub: ProjectSubview =
    rawSub === "lean" || rawSub === "overview" || rawSub === "docs"
      ? rawSub
      : doc
        ? "docs"
        : "cards";
  const rawCardMode = (qs.get("cardMode") || qs.get("mode"))?.trim();
  const cardMode: CardViewMode =
    rawCardMode === "dag" || rawCardMode === "2d" || rawCardMode === "topology" ? "dag" : rawCardMode === "table" ? "table" : "cosmos";
  const rawLeanMode = qs.get("leanMode")?.trim();
  const leanMode: LeanViewMode =
    rawLeanMode === "spectral" || rawLeanMode === "treemap"
      ? rawLeanMode
      : "constellation";
  const card = qs.get("card")?.trim() || undefined;
  const job = qs.get("job")?.trim() || undefined;
  const rawLine = Number.parseInt(qs.get("line") || "", 10);
  const line = Number.isFinite(rawLine) && rawLine > 0 ? rawLine : undefined;
  return { view, accountTab, projectId, sub, cardMode, leanMode, card, job, doc, line };
}

export function viewURL(view: ViewId, params?: Record<string, string | undefined>): string {
  const qs = new URLSearchParams();
  if (view !== "cosmos") qs.set("view", view);
  if (params) {
    for (const [k, v] of Object.entries(params)) {
      if (v) qs.set(k, v);
    }
  }
  const s = qs.toString();
  return s ? `/?${s}` : "/";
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
