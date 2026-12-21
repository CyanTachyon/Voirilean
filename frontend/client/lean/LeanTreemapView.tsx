import type { LeanModule } from "../schema";
import { classifyModuleLayer, layerColor, layerLabel, type ModuleLayer } from "./LeanShared";

interface LeanTreemapViewProps {
  modules: LeanModule[];
  searchMatchedIds: Set<string> | null;
  onOpenReader: (modId: string, line?: number) => void;
}

export function LeanTreemapView({
  modules,
  searchMatchedIds,
  onOpenReader,
}: LeanTreemapViewProps) {
  return (
    <div style={{ display: "flex", flexDirection: "column", gap: 20 }}>
      {(["specs", "impl", "targets"] as ModuleLayer[]).map(layer => {
        const list = modules
          .filter(m => classifyModuleLayer(m) === layer && (!searchMatchedIds || searchMatchedIds.has(m.id)))
          .sort((a, b) => b.declarationCount - a.declarationCount || a.id.localeCompare(b.id));
        if (!list.length) return null;
        return (
          <div key={layer} style={{ display: "flex", flexDirection: "column", gap: 10 }}>
            <div style={{ display: "flex", alignItems: "center", gap: 8 }}>
              <span className="vl-dot lg" style={{ background: layerColor(layer) }} />
              <strong style={{ fontSize: 14 }}>{layerLabel(layer)}</strong>
              <span className="mono" style={{ fontSize: 12, color: "var(--text-3)" }}>({list.length} 模块)</span>
            </div>
            <div className="lean-treemap-grid">
              {list.map(mod => {
                const span2 = mod.declarationCount >= 18;
                return (
                  <button
                    key={mod.id}
                    type="button"
                    className={`lean-treemap-tile${span2 ? " is-wide" : ""}`}
                    onClick={() => onOpenReader(mod.id)}
                  >
                    <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 8 }}>
                      <span className="vl-dot" style={{ background: layerColor(layer) }} />
                      <span className="mono" style={{ fontSize: 11.5, color: "var(--text-3)" }}>
                        {mod.declarationCount} 声明
                      </span>
                    </div>
                    <code style={{ fontSize: 12.5, fontWeight: 600, wordBreak: "break-all" }}>{mod.id}</code>
                    <div style={{ display: "flex", flexWrap: "wrap", gap: 5, minWidth: 0 }}>
                      {mod.taskIds.slice(0, 3).map(tid => (
                        <span key={tid} className="vl-badge">{tid}</span>
                      ))}
                      {mod.taskIds.length === 0 && (
                        <span style={{ fontSize: 11, color: "var(--text-3)", overflowWrap: "anywhere" }}>{mod.path}</span>
                      )}
                    </div>
                  </button>
                );
              })}
            </div>
          </div>
        );
      })}
    </div>
  );
}
