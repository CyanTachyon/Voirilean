import { Activity, Cpu, Orbit, Shield, Users } from "lucide-react";

export const domains = [
  { id: "cosmos", title: "宇宙", shortTitle: "宇宙", icon: Orbit },
  { id: "mission", title: "运行台", shortTitle: "运行台", icon: Activity },
  { id: "grid", title: "算力网", shortTitle: "算力网", icon: Cpu },
  { id: "people", title: "荣誉榜", shortTitle: "荣誉榜", icon: Users },
  { id: "governance", title: "治理", shortTitle: "治理", icon: Shield },
] as const;

export type DomainId = (typeof domains)[number]["id"];
export type ProjectSubview = "cards" | "lean" | "files" | "overview";
export type CardViewMode = "cosmos" | "dag" | "table";
export type LeanViewMode = "constellation" | "spectral" | "treemap" | "reader";

export interface ParsedLocation {
  domain: DomainId;
  projectId: string;
  sub: ProjectSubview;
  cardMode: CardViewMode;
  leanMode: LeanViewMode;
  card?: string;
  job?: string;
  doc?: string;
  line?: number;
  node?: string;
}

export function currentDomain(): DomainId {
  const raw = new URLSearchParams(location.search).get("view");
  return domains.find(d => d.id === raw)?.id || "cosmos";
}

export function parseInitialLocation(): ParsedLocation {
  const qs = new URLSearchParams(location.search);
  const domain = currentDomain();
  const projectId = qs.get("projectId")?.trim() || "";
  const rawSub = qs.get("sub")?.trim();
  const sub: ProjectSubview =
    rawSub === "lean" || rawSub === "files" || rawSub === "overview" ? rawSub : "cards";
  const rawCardMode = qs.get("cardMode")?.trim();
  const cardMode: CardViewMode =
    rawCardMode === "dag" || rawCardMode === "table" ? rawCardMode : "cosmos";
  const rawLeanMode = qs.get("leanMode")?.trim();
  const leanMode: LeanViewMode =
    rawLeanMode === "spectral" || rawLeanMode === "treemap" || rawLeanMode === "reader"
      ? rawLeanMode
      : "constellation";
  const card = qs.get("card")?.trim() || undefined;
  const job = qs.get("job")?.trim() || undefined;
  const doc = qs.get("doc")?.trim() || undefined;
  const rawLine = Number.parseInt(qs.get("line") || "", 10);
  const line = Number.isFinite(rawLine) && rawLine > 0 ? rawLine : undefined;
  const node = qs.get("node")?.trim() || undefined;
  return { domain, projectId, sub, cardMode, leanMode, card, job, doc, line, node };
}

export function domainURL(domain: DomainId, params?: Record<string, string | undefined>): string {
  const qs = new URLSearchParams();
  if (domain !== "cosmos") qs.set("view", domain);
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
