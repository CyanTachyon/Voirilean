import { useMemo } from "react";
import { Code2, X } from "lucide-react";
import type { LeanModule } from "../schema";

export type ModuleLayer = "specs" | "impl" | "targets";

export function classifyModuleLayer(mod: LeanModule): ModuleLayer {
  if (/^src\/[^/]+\/Specs\//.test(mod.path)) return "specs";
  if (mod.path.startsWith("src/Targets/") || /^src\/[^/]+\.lean$/.test(mod.path) || mod.path.startsWith("test/")) {
    return "targets";
  }
  return "impl";
}

export function layerColor(layer: ModuleLayer): string {
  if (layer === "specs") return "#F59E0B";
  if (layer === "targets") return "#10B981";
  return "#3B82F6";
}

export function layerLabel(layer: ModuleLayer): string {
  if (layer === "specs") return "Specs 契约基石";
  if (layer === "targets") return "Targets / Main 终极汇编";
  return "Impl 证明实现";
}

export interface ModuleImportEdge {
  from: string;
  to: string;
}

export const LAYER_GEOMETRY: Record<ModuleLayer, { y: number; baseR: number; planeR: number; ringColor: string }> = {
  specs: { y: -130, baseR: 150, planeR: 175, ringColor: "rgba(245, 158, 11, 0.14)" },
  impl: { y: 0, baseR: 195, planeR: 225, ringColor: "rgba(59, 130, 246, 0.12)" },
  targets: { y: 145, baseR: 95, planeR: 115, ringColor: "rgba(16, 185, 129, 0.14)" },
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

export function useModuleImportGraph(modules: readonly LeanModule[], selectedModId: string | null) {
  const importEdges = useMemo<ModuleImportEdge[]>(() => {
    const modIdSet = new Set(modules.map(m => m.id));
    const out: ModuleImportEdge[] = [];
    for (const m of modules) {
      for (const imp of m.imports) {
        if (modIdSet.has(imp) && imp !== m.id) {
          out.push({ from: imp, to: m.id });
        }
      }
    }
    return out;
  }, [modules]);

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

export function DeclarationOutlineList({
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
  if (loading) return <span className="muted" style={{ fontSize: 12 }}>正在索引声明…</span>;
  const items = module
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
          className="vl-btn ghost sm"
          style={{ justifyContent: "space-between", width: "100%", borderRadius: 10 }}
          onClick={() => onSelectLine(d.line)}
        >
          <span className="mono" style={{ overflow: "hidden", textOverflow: "ellipsis" }}>{d.shortName || d.name}</span>
          <span className="mono" style={{ color: "var(--text-3)", fontSize: 11 }}>L{d.line}</span>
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
      <div className="lean-panel-head">
        <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 8 }}>
          <span className="vl-badge">{layerLabel(classifyModuleLayer(module))}</span>
          <button type="button" className="icon-button" onClick={onClose} aria-label="关闭">
            <X size={14} />
          </button>
        </div>
        <code style={{ fontSize: 13, fontWeight: 600, wordBreak: "break-all" }}>{module.id}</code>
        {isHud && (
          <div className="mono" style={{ fontSize: 11.5, color: "var(--text-2)" }}>
            {module.path} · {module.declarationCount} 条声明 · {module.imports.length} 个 import
          </div>
        )}
        <button
          type="button"
          className="vl-btn primary sm"
          onClick={() => onOpenReader(module.id)}
        >
          <Code2 size={13} /> {isHud ? "打开双栏对照阅读" : "进入双栏对照阅读"}
        </button>
        {module.taskIds.length > 0 && (
          <div style={{ display: "flex", flexWrap: "wrap", gap: 6 }}>
            {module.taskIds.map(tid => (
              <button key={tid} type="button" className="vl-btn sm" onClick={() => onOpenCardDossier(tid)}>
                {isHud ? `卡片 ${tid} ↗` : `关联卡片 ${tid} ↗`}
              </button>
            ))}
          </div>
        )}
      </div>
      <div className="lean-panel-body">
        <span className="eyebrow">{isHud ? "声明大纲" : `声明列表 (${module.declarationCount})`}</span>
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
