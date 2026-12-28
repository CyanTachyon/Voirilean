import { Fragment, useMemo } from "react";
import { Code2, X } from "lucide-react";
import { SkeletonLines, SlidingTabs } from "../FormControls";
import type { LeanModule } from "../schema";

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

export function layerColor(layer: ModuleLayer): string {
  if (layer === "specs") return "#F59E0B";
  if (layer === "targets") return "#10B981";
  if (layer === "docs") return "#94A3B8";
  return "#3B82F6";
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

export function LeanLayerFilterTabs({
  value,
  onChange,
  layerCounts,
  hasDocsLayer,
  hideCounts = false,
}: {
  value: "all" | ModuleLayer;
  onChange: (next: "all" | ModuleLayer) => void;
  layerCounts: { all: number; specs: number; impl: number; targets: number; docs: number };
  hasDocsLayer: boolean;
  hideCounts?: boolean;
}) {
  const fmt = (name: string, n: number) => (hideCounts ? name : `${name} (${n.toLocaleString()})`);
  return (
    <SlidingTabs<"all" | ModuleLayer>
      variant="sm"
      className="lean-treemap-tabs"
      ariaLabel="按模块层级筛选"
      value={value}
      onChange={onChange}
      items={[
        { value: "all", label: fmt("全部", layerCounts.all) },
        { value: "specs", label: <><span className="vl-dot" style={{ background: layerColor("specs") }} />{fmt("Specs", layerCounts.specs)}</> },
        { value: "impl", label: <><span className="vl-dot" style={{ background: layerColor("impl") }} />{fmt("Impl", layerCounts.impl)}</> },
        { value: "targets", label: <><span className="vl-dot" style={{ background: layerColor("targets") }} />{fmt("Targets", layerCounts.targets)}</> },
        ...(hasDocsLayer ? [{ value: "docs" as const, label: <><span className="vl-dot" style={{ background: layerColor("docs") }} />{fmt("Docs", layerCounts.docs)}</> }] : []),
      ]}
    />
  );
}

interface ModuleImportEdge {
  from: string;
  to: string;
}

export const LAYER_GEOMETRY: Record<ModuleLayer, { y: number; baseR: number; planeR: number; ringColor: string }> = {
  specs: { y: -130, baseR: 150, planeR: 175, ringColor: "rgba(245, 158, 11, 0.14)" },
  impl: { y: 0, baseR: 195, planeR: 225, ringColor: "rgba(59, 130, 246, 0.12)" },
  targets: { y: 145, baseR: 95, planeR: 115, ringColor: "rgba(16, 185, 129, 0.14)" },
  docs: { y: -215, baseR: 115, planeR: 135, ringColor: "rgba(148, 163, 184, 0.12)" },
};

export function sampleImportEdges(
  edges: readonly ModuleImportEdge[],
  coneIds: Set<string> | null,
  maxUnselected: number,
  targetUnselected = Math.round(maxUnselected * 0.8),
): ModuleImportEdge[] {
  if (coneIds) return edges.filter(e => coneIds.has(e.from) && coneIds.has(e.to));
  if (edges.length <= maxUnselected) return [...edges];
  const stride = Math.ceil(edges.length / targetUnselected);
  return edges.filter((_, i) => i % stride === 0);
}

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

export function useModuleImportGraph(modules: readonly LeanModule[], selectedModId: string | null) {
  const importEdges = useMemo<ModuleImportEdge[]>(() => buildModuleImportEdges(modules), [modules]);

  const coneIds = useMemo(() => {
    if (!selectedModId) return null;
    const up = new Map<string, string[]>();
    const down = new Map<string, string[]>();
    for (const e of importEdges) {
      const u = up.get(e.to) || [];
      u.push(e.from);
      up.set(e.to, u);
      const d = down.get(e.from) || [];
      d.push(e.to);
      down.set(e.from, d);
    }
    const set = new Set<string>([selectedModId]);
    const walk = (start: string, adj: Map<string, string[]>) => {
      const q = [start];
      while (q.length) {
        const cur = q.shift()!;
        for (const nxt of adj.get(cur) || []) {
          if (!set.has(nxt)) {
            set.add(nxt);
            q.push(nxt);
          }
        }
      }
    };
    walk(selectedModId, up);
    walk(selectedModId, down);
    return set;
  }, [selectedModId, importEdges]);

  return { importEdges, coneIds };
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
          className="vl-btn ghost sm vl-decl-item"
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
  onClose,
  onOpenReader,
  onOpenCardDossier,
}: {
  module: LeanModule;
  loadingDecls: boolean;
  variant: "hud" | "spectral";
  onClose: () => void;
  onOpenReader: (modId: string, line?: number) => void;
  onOpenCardDossier: (cardCode: string) => void;
}) {
  const isHud = variant === "hud";
  return (
    <aside
      className={isHud ? "lean-3d-hud vl-glass cosmos-hud-dark" : "vl-card lean-spectral-aside"}
      aria-label={isHud ? "模块声明大纲" : "模块声明详情"}
    >
      <div className="lean-panel-head" style={{ minWidth: 0 }}>
        <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 8 }}>
          <span className="vl-badge">{layerLabel(classifyModuleLayer(module))}</span>
          <button type="button" className="icon-button" onClick={onClose} aria-label="关闭">
            <X size={14} />
          </button>
        </div>
        <code style={{ fontSize: 13, fontWeight: 600, overflowWrap: "break-word", wordBreak: "normal" }}>
          {renderBreakablePath(module.id)}
        </code>
        {isHud && (
          <div className="mono" style={{ fontSize: 11.5, color: "var(--text-2)", overflowWrap: "break-word", wordBreak: "normal" }}>
            {renderBreakablePath(module.path)} · {module.declarationCount} 条声明 · {module.imports.length} 个 import
          </div>
        )}
        <button
          type="button"
          className="vl-btn primary sm"
          onClick={() => onOpenReader(module.id)}
        >
          <Code2 size={13} /> 打开源码文件
        </button>
        {module.taskIds.length > 0 && (
          <div style={{ display: "flex", flexWrap: "wrap", gap: 6 }}>
            {module.taskIds.map(tid => (
              <button key={tid} type="button" className="vl-btn sm" onClick={() => onOpenCardDossier(tid)}>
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
        <DeclarationOutlineList
          module={module}
          loading={loadingDecls}
          limit={isHud ? 18 : undefined}
          onSelectLine={line => onOpenReader(module.id, line)}
        />
      </div>
    </aside>
  );
}

export function LeanLoadingOverlay({ dark = false }: { dark?: boolean }) {
  return (
    <div style={{ position: "absolute", inset: 0, display: "flex", alignItems: "center", justifyContent: "center", pointerEvents: "none" }}>
      <div
        className={dark ? "vl-glass cosmos-hud-dark" : "vl-glass"}
        role="status"
        aria-label="正在加载 Lean 模块图谱"
        style={{ width: 248, padding: "14px 16px", borderRadius: 16, display: "flex", flexDirection: "column", gap: 8 }}
      >
        <SkeletonLines widths={[["62%", 12], ["92%", 10], ["78%", 10]]} gap={8} />
        <span className="mono" style={{ fontSize: 11.5, color: "var(--text-2)", marginTop: 2 }}>
          正在加载 Lean 模块图谱…
        </span>
      </div>
    </div>
  );
}
