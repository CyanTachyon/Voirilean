import { Fragment, useMemo } from "react";
import { Code2, X } from "lucide-react";
import { parseHexRgb } from "../mathCore";
import type { LeanModule } from "../schema";
import type { ThemeMode } from "../spatial/SpatialSceneAdapter";

export function renderBreakableIdent(text: string) {
  if (!text.includes("_") && !text.includes(".")) return text;
  const parts = text.split(/([_.])/);
  return parts.map((part, idx) => (
    <Fragment key={idx}>
      {part}
      {(part === "_" || part === ".") && <wbr />}
    </Fragment>
  ));
}

function renderBreakablePath(text: string) {
  if (!text.includes("/") && (text.match(/\./g)?.length ?? 0) <= 1) return text;
  const parts = text.split(/([./])/);
  return parts.map((part, idx) => {
    const canBreak =
      part === "/" ||
      (part === "." && !/^(lean|tex|md|json|toml|lake|txt)$/i.test(parts[idx + 1] || ""));
    return (
      <Fragment key={idx}>
        {part}
        {canBreak && <wbr />}
      </Fragment>
    );
  });
}

export type ModuleLayer = "specs" | "impl" | "targets" | "docs";

export function classifyModuleLayer(mod: LeanModule): ModuleLayer {
  if (mod.path.startsWith("docs/")) return "docs";
  if (/^src\/[^/]+\/Specs\//.test(mod.path)) return "specs";
  if (mod.path.startsWith("src/Targets/") || /^src\/[^/]+\.lean$/.test(mod.path) || mod.path.startsWith("test/")) {
    return "targets";
  }
  return "impl";
}

export function layerColor(layer: ModuleLayer, theme: ThemeMode = "dark"): string {
  if (theme === "light") {
    if (layer === "specs") return "#B87333";
    if (layer === "targets") return "#2F7D6D";
    if (layer === "docs") return "#586270";
    return "#4A6B82";
  }
  if (layer === "specs") return "#DFA55B";
  if (layer === "targets") return "#4FA893";
  if (layer === "docs") return "#8D98A8";
  return "#7EA6C2";
}

export function layerRgb(layer: ModuleLayer, theme: ThemeMode = "dark"): [number, number, number] {
  const rgb = parseHexRgb(layerColor(layer, theme))!;
  return [rgb[0] / 255, rgb[1] / 255, rgb[2] / 255];
}

export function layerLabel(layer: ModuleLayer): string {
  if (layer === "specs") return "Specs 契约基石";
  if (layer === "targets") return "Targets / Main 终极汇编";
  if (layer === "docs") return "Docs 笔记草稿";
  return "Impl 证明实现";
}

export function layerColumnLabel(layer: ModuleLayer): string {
  if (layer === "specs") return "Specs 规约层";
  if (layer === "impl") return "Impl 实现层";
  if (layer === "docs") return "Docs 笔记草稿";
  return "Targets 目标层";
}

export function useLayerFilterStats(modules: readonly LeanModule[], searchMatchedIds: Set<string> | null) {
  const hasDocsLayer = useMemo(() => modules.some(m => classifyModuleLayer(m) === "docs"), [modules]);
  const layerCounts = useMemo(() => {
    const c = { all: 0, specs: 0, impl: 0, targets: 0, docs: 0 };
    for (const m of modules) {
      if (searchMatchedIds && !searchMatchedIds.has(m.id)) continue;
      c.all += 1;
      c[classifyModuleLayer(m)] += 1;
    }
    return c;
  }, [modules, searchMatchedIds]);
  return { hasDocsLayer, layerCounts };
}

export function extractModuleShortName(modId: string): string {
  const parts = modId.replace(/^src\./, "").split(".").filter(Boolean);
  return parts[parts.length - 1] || modId;
}

export function LeanLayerFilterTabs({ value, onChange, layerCounts, hasDocsLayer, hideCounts = false, theme = "dark" }: {
  value: "all" | ModuleLayer;
  onChange: (next: "all" | ModuleLayer) => void;
  layerCounts: { all: number; specs: number; impl: number; targets: number; docs: number };
  hasDocsLayer: boolean;
  hideCounts?: boolean;
  theme?: ThemeMode;
}) {
  const items: { value: "all" | ModuleLayer; name: string; dot?: string }[] = [
    { value: "all", name: "全部" },
    { value: "specs", name: "Specs", dot: layerColor("specs", theme) },
    { value: "impl", name: "Impl", dot: layerColor("impl", theme) },
    { value: "targets", name: "Targets", dot: layerColor("targets", theme) },
    ...(hasDocsLayer ? [{ value: "docs" as const, name: "Docs", dot: layerColor("docs", theme) }] : []),
  ];
  return (
    <div className="vlm-utabs la-utabs" role="tablist" aria-label="按模块层级筛选">
      {items.map(item => {
        const active = value === item.value;
        return (
          <button
            key={item.value}
            type="button"
            role="tab"
            aria-selected={active}
            className={`vlm-utab la-utab${active ? " is-active" : ""}`}
            onClick={() => onChange(item.value)}
          >
            {item.dot && <span className="vl-dot" style={{ background: item.dot }} aria-hidden="true" />}
            <span>{item.name}</span>
            {!hideCounts && (
              <span className="vlm-num la-utab-count mono">{layerCounts[item.value].toLocaleString()}</span>
            )}
          </button>
        );
      })}
    </div>
  );
}

interface ModuleImportEdge { from: string; to: string; }

export function buildModuleImportEdges(modules: readonly LeanModule[]): ModuleImportEdge[] {
  const byCanonical = new Map<string, string>();
  for (const m of modules) {
    byCanonical.set(m.id, m.id);
    const stripped = m.id.replace(/^src\./, "");
    if (stripped !== m.id && !byCanonical.has(stripped)) {
      byCanonical.set(stripped, m.id);
    }
  }
  const out: ModuleImportEdge[] = [];
  for (const m of modules) {
    for (const imp of m.imports) {
      const resolved = byCanonical.get(imp) || byCanonical.get(imp.replace(/^src\./, ""));
      if (resolved && resolved !== m.id) {
        out.push({ from: resolved, to: m.id });
      }
    }
  }
  return out;
}

export function analyzeLeanImportGraph(
  modules: readonly LeanModule[],
  rawImportEdges?: ReadonlyArray<{ from: string; to: string }>,
) {
  const sortedMods = [...modules].sort((a, b) => a.id.localeCompare(b.id));
  const n = sortedMods.length;
  const indexById = new Map<string, number>();
  sortedMods.forEach((m, i) => indexById.set(m.id, i));
  const rawEdges = rawImportEdges ?? buildModuleImportEdges(sortedMods);
  const edgeKeys = new Set<string>();
  const edgePairs: Array<{ from: number; to: number }> = [];
  const upstreamCount = new Int32Array(n);
  const downstreamCount = new Int32Array(n);
  const outAdj: number[][] = Array.from({ length: n }, () => []);
  for (const e of rawEdges) {
    const fi = indexById.get(e.from);
    const ti = indexById.get(e.to);
    if (fi === undefined || ti === undefined || fi === ti) continue;
    const key = `${fi}->${ti}`;
    if (edgeKeys.has(key)) continue;
    edgeKeys.add(key);
    edgePairs.push({ from: fi, to: ti });
    upstreamCount[ti] += 1;
    downstreamCount[fi] += 1;
    outAdj[fi]!.push(ti);
  }
  const inDeg = Int32Array.from(upstreamCount);
  const topoDepth = new Int32Array(n);
  const queue: number[] = [];
  for (let i = 0; i < n; i++) { if (inDeg[i] === 0) queue.push(i); }
  let head = 0;
  let maxDepth = 0;
  while (head < queue.length) {
    const u = queue[head++]!;
    const du = topoDepth[u]!;
    if (du > maxDepth) maxDepth = du;
    for (const v of outAdj[u]!) {
      if (du + 1 > topoDepth[v]!) topoDepth[v] = du + 1;
      inDeg[v] -= 1;
      if (inDeg[v] === 0) queue.push(v);
    }
  }
  if (head < n) {
    const cycleDepth = maxDepth + 1;
    for (let i = 0; i < n; i++) { if (inDeg[i] > 0) topoDepth[i] = cycleDepth; }
    maxDepth = cycleDepth;
  }
  return { sortedMods, indexById, edgePairs, upstreamCount, downstreamCount, topoDepth, maxDepth };
}

const DECL_KIND_SHORT: Record<string, string> = {
  theorem: "thm",
  lemma: "lem",
  def: "def",
  abbrev: "abb",
  structure: "str",
  class: "cls",
  inductive: "ind",
  instance: "ins",
  axiom: "ax",
  opaque: "opq",
  example: "ex",
};

function DeclarationOutlineList({
  module,
  loading,
  limit,
  onSelectLine,
}: {
  module: LeanModule | null;
  loading?: boolean;
  limit?: number;
  onSelectLine: (line: number) => void;
}) {
  if (loading) {
    return (
      <div style={{ display: "flex", flexDirection: "column", gap: 8, padding: "4px 0" }} role="status" aria-label="正在索引声明">
        <span className="vl-skel-bar" style={{ width: "72%" }} />
        <span className="vl-skel-bar" style={{ width: "58%" }} />
        <span className="vl-skel-bar" style={{ width: "84%" }} />
      </div>
    );
  }
  const items: { name: string; shortName: string; line: number; kind?: string; signature?: string }[] = module
    ? (module.declarations.length > 0
      ? module.declarations
      : module.declarationIndex.map(d => ({ name: d.name, shortName: d.name, line: d.line })))
    : [];
  const sliced = limit != null ? items.slice(0, limit) : items;
  return (
    <>
      {sliced.map(d => (
        <button
          key={`${d.name}:${d.line}`}
          type="button"
          className="vlm-btn vlm-btn-ghost vl-decl-item"
          title={d.signature || `${d.kind ? `${d.kind} ` : ""}${d.name}`}
          onClick={() => onSelectLine(d.line)}
        >
          <span style={{ display: "inline-flex", alignItems: "flex-start", gap: 6, flex: 1, minWidth: 0 }}>
            {d.kind && (
              <span className="vl-decl-kind mono" title={d.kind}>
                {DECL_KIND_SHORT[d.kind] || d.kind}
              </span>
            )}
            <span className="vl-decl-name mono">{renderBreakableIdent(d.shortName || d.name)}</span>
          </span>
          <span className="mono vl-decl-line">L{d.line}</span>
        </button>
      ))}
    </>
  );
}

export function ModuleInspectorAside({
  module,
  loadingDecls,
  variant,
  theme = "dark",
  topoMeta,
  onClose,
  onOpenReader,
  onOpenCardDossier,
}: {
  module: LeanModule;
  loadingDecls: boolean;
  variant: "hud" | "spectral";
  theme?: ThemeMode;
  topoMeta?: {
    topoDepth: number;
    upstreamCount: number;
    downstreamCount: number;
    externalImportCount: number;
  };
  onClose: () => void;
  onOpenReader: (modId: string, line?: number) => void;
  onOpenCardDossier: (cardCode: string) => void;
}) {
  const isHud = variant === "hud";
  const layer = classifyModuleLayer(module);
  return (
    <aside className={isHud ? "lean-3d-hud vl-glass" : "vlm-stack la-inspector-aside"} aria-label={isHud ? "模块声明大纲" : "模块声明详情"}>
      <div className="lean-panel-head" style={{ minWidth: 0 }}>
        <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 8 }}>
          <div style={{ display: "inline-flex", alignItems: "center", gap: 6, flexWrap: "wrap" }}>
            <span className="vlm-stamp">
              <span className="vl-dot" style={{ background: layerColor(layer, theme) }} />
              {layerLabel(layer)}
            </span>
            {topoMeta && (
              <span className="vlm-stamp vlm-mono">D{topoMeta.topoDepth}</span>
            )}
          </div>
          <button type="button" className="icon-button" onClick={onClose} aria-label="关闭">
            <X size={14} />
          </button>
        </div>
        <code style={{ fontSize: 13, fontWeight: 600, overflowWrap: "break-word", wordBreak: "normal" }}>
          {renderBreakablePath(module.id)}
        </code>
        {isHud && (
          <div className="mono" style={{ fontSize: 11.5, color: "var(--text-2)", overflowWrap: "break-word", wordBreak: "normal" }}>
            {renderBreakablePath(module.path)} · {module.declarationCount} 条声明
            {topoMeta
              ? ` · ↑${topoMeta.upstreamCount} ↓${topoMeta.downstreamCount}${topoMeta.externalImportCount > 0 ? ` · 外依 ${topoMeta.externalImportCount}` : ""}`
              : ` · ${module.imports.length} 个 import`}
          </div>
        )}
        <button type="button" className="vlm-btn vlm-btn-cta" style={{ marginTop: 2 }} onClick={() => onOpenReader(module.id)}>
          <Code2 size={13} /> 打开源码文件
        </button>
        {module.taskIds.length > 0 && (
          <div style={{ display: "flex", flexWrap: "wrap", gap: 6 }}>
            {module.taskIds.map(tid => (
              <button key={tid} type="button" className="vlm-btn vlm-btn-sm" onClick={() => onOpenCardDossier(tid)}>
                卡片 {tid} ↗
              </button>
            ))}
          </div>
        )}
      </div>
      <div className="lean-panel-body">
        <span className="eyebrow">
          {loadingDecls ? "声明大纲" : `声明大纲 (${module.declarationCount})`}
        </span>
        <DeclarationOutlineList module={module} loading={loadingDecls} limit={isHud ? 18 : undefined} onSelectLine={line => onOpenReader(module.id, line)} />
      </div>
    </aside>
  );
}

export function LeanLoadingOverlay({
  dark = false,
  label = "正在加载 Lean 模块图谱…",
}: {
  dark?: boolean;
  label?: string;
}) {
  return (
    <div className={`lean-loading-overlay${dark ? " is-dark cosmos-hud-dark" : ""}`}>
      <div className="lean-loading-core" role="status" aria-label={label}>
        <svg className="lean-loading-orbit" viewBox="0 0 44 44" fill="none" aria-hidden="true">
          <circle className="lean-orbit-track" cx="22" cy="22" r="17" strokeWidth="1" />
          <g className="lean-orbit-outer">
            <circle cx="22" cy="22" r="17" strokeWidth="1.4" strokeLinecap="round" strokeDasharray="34 73" />
          </g>
          <g className="lean-orbit-inner">
            <circle cx="22" cy="22" r="11" strokeWidth="1.25" strokeLinecap="round" strokeDasharray="22 48" />
          </g>
          <circle className="lean-orbit-dot" cx="22" cy="22" r="2.2" />
        </svg>
        <span className="lean-loading-label">{label}</span>
      </div>
    </div>
  );
}
