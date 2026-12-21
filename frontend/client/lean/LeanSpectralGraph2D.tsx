import { useCallback, useEffect, useMemo, type PointerEvent as ReactPointerEvent } from "react";
import { Maximize2, Minus, Plus } from "lucide-react";
import type { LeanModule } from "../schema";
import { usePanZoom2D } from "../usePanZoom2D";
import {
  classifyModuleLayer,
  layerColor,
  ModuleInspectorAside,
  useModuleImportGraph,
  type ModuleLayer,
} from "./LeanShared";

interface LeanSpectralGraph2DProps {
  projectId: string;
  modules: LeanModule[];
  loading: boolean;
  searchMatchedIds: Set<string> | null;
  selectedModId: string | null;
  detailedSelected: LeanModule | null;
  loadingDecls: boolean;
  onSelectModId: (id: string | null) => void;
  onOpenReader: (modId: string, line?: number) => void;
  onOpenCardDossier: (cardCode: string) => void;
}

export function LeanSpectralGraph2D({
  projectId,
  modules,
  loading,
  searchMatchedIds,
  selectedModId,
  detailedSelected,
  loadingDecls,
  onSelectModId,
  onOpenReader,
  onOpenCardDossier,
}: LeanSpectralGraph2DProps) {
  const panZoom = usePanZoom2D({
    enabled: true,
    initialPan: { x: 36, y: 24, scale: 0.9 },
    minScale: 0.12,
    maxScale: 2.4,
  });
  const { wrapRef: spectralWrapRef, pan, setPan, dragRef: drag2DRef } = panZoom;
  const { importEdges, coneIds } = useModuleImportGraph(modules, selectedModId);

  const spectralLayout = useMemo(() => {
    const layers: ModuleLayer[] = ["specs", "impl", "targets"];
    const byLayer: Record<ModuleLayer, LeanModule[]> = { specs: [], impl: [], targets: [] };
    for (const m of modules) byLayer[classifyModuleLayer(m)].push(m);
    for (const l of layers) byLayer[l].sort((a, b) => b.declarationCount - a.declarationCount || a.id.localeCompare(b.id));

    const maxRows = Math.max(12, Math.min(26, Math.ceil(Math.sqrt(Math.max(1, modules.length)) * 0.9)));
    const subColWidth = 264;
    const layerGap = 96;
    const rowHeight = 68;
    const padX = 56;
    const padY = 48;

    const visualCols: { layer: ModuleLayer; list: LeanModule[]; x: number }[] = [];
    let cursorX = padX;
    let placedLayer = false;
    for (const l of layers) {
      const arr = byLayer[l];
      if (!arr.length) continue;
      if (placedLayer) cursorX += layerGap;
      placedLayer = true;
      for (let off = 0; off < arr.length; off += maxRows) {
        visualCols.push({ layer: l, list: arr.slice(off, off + maxRows), x: cursorX });
        cursorX += subColWidth;
      }
    }

    const tallest = Math.max(1, ...visualCols.map(c => c.list.length));
    const totalH = padY * 2 + tallest * rowHeight;
    const positions = new Map<string, { mod: LeanModule; layer: ModuleLayer; x: number; y: number }>();
    for (const vc of visualCols) {
      const startY = (totalH - vc.list.length * rowHeight) * 0.5;
      vc.list.forEach((mod, i) => {
        positions.set(mod.id, { mod, layer: vc.layer, x: vc.x, y: startY + i * rowHeight });
      });
    }
    return positions;
  }, [modules]);

  const fitToSpectralGraph = useCallback(() => {
    const rect = spectralWrapRef.current?.getBoundingClientRect();
    const viewW = rect?.width && rect.width > 120 ? rect.width : 1200;
    const viewH = rect?.height && rect.height > 120 ? rect.height : 620;
    if (!spectralLayout.size) {
      setPan({ x: 36, y: 24, scale: 0.9 });
      return;
    }
    let minX = Infinity;
    let maxX = -Infinity;
    let minY = Infinity;
    let maxY = -Infinity;
    for (const item of spectralLayout.values()) {
      if (item.x < minX) minX = item.x;
      if (item.x + 230 > maxX) maxX = item.x + 230;
      if (item.y < minY) minY = item.y;
      if (item.y + 52 > maxY) maxY = item.y + 52;
    }
    const graphW = Math.max(240, maxX - minX);
    const graphH = Math.max(120, maxY - minY);
    const fitScale = Math.min(1.05, Math.min((viewW - 64) / graphW, (viewH - 64) / graphH));
    if (fitScale >= 0.32) {
      setPan({
        scale: fitScale,
        x: (viewW - graphW * fitScale) * 0.5 - minX * fitScale,
        y: (viewH - graphH * fitScale) * 0.5 - minY * fitScale,
      });
    } else {
      const scale = Math.max(0.2, fitScale);
      const midY = (minY + maxY) * 0.5;
      setPan({
        scale,
        x: 36 - minX * scale,
        y: viewH * 0.5 - midY * scale,
      });
    }
  }, [spectralLayout, spectralWrapRef, setPan]);

  const spectralFitKey = `${projectId}:${spectralLayout.size > 0 ? 1 : 0}`;
  useEffect(() => {
    const raf = requestAnimationFrame(() => fitToSpectralGraph());
    return () => cancelAnimationFrame(raf);
  }, [spectralFitKey, fitToSpectralGraph]);

  const renderedSpectralEdges = useMemo(() => {
    if (coneIds) {
      return importEdges.filter(e => coneIds.has(e.from) && coneIds.has(e.to));
    }
    if (importEdges.length <= 1500) return importEdges;
    const stride = Math.ceil(importEdges.length / 1200);
    return importEdges.filter((_, i) => i % stride === 0);
  }, [importEdges, coneIds]);

  const on2DDown = (e: ReactPointerEvent<HTMLDivElement>) => {
    panZoom.onPointerDown(e);
  };

  return (
    <div className={`lean-spectral-grid${detailedSelected ? " has-detail" : ""}`}>
      <div className="vl-dag-shell">
        <div className="vl-dag-toolbar" style={{ justifyContent: "space-between" }}>
          <span className="mono" style={{ fontSize: 12, color: "var(--text-2)" }}>
            左 → 右：Specs 契约 → Impl 实现 → Targets / Main · 点击模块点亮上下游依赖链
          </span>
          {selectedModId && (
            <button type="button" className="vl-btn sm" onClick={() => onSelectModId(null)}>
              清除高亮
            </button>
          )}
        </div>
        <div
          ref={spectralWrapRef}
          className="vl-dag-canvas-wrap"
          onMouseDown={e => { if (e.button === 1 || e.button === 2) e.preventDefault(); }}
          onPointerDown={on2DDown}
          onPointerMove={panZoom.onPointerMove}
          onPointerUp={panZoom.onPointerUp}
          onPointerCancel={panZoom.onPointerUp}
          onLostPointerCapture={panZoom.onPointerUp}
          onContextMenu={e => e.preventDefault()}
        >
          {modules.length === 0 && loading && (
            <div className="vl-loading" role="status" style={{ position: "absolute", inset: 0, display: "flex", alignItems: "center", justifyContent: "center", pointerEvents: "none" }}>
              正在加载 Lean 模块图谱…
            </div>
          )}
          <svg width="100%" height="100%" role="img" aria-label="Lean 2D 模块依赖图谱">
            <g transform={`translate(${pan.x}, ${pan.y}) scale(${pan.scale})`}>
              {renderedSpectralEdges.map(e => {
                const a = spectralLayout.get(e.from);
                const b = spectralLayout.get(e.to);
                if (!a || !b) return null;
                const hot = Boolean(coneIds && coneIds.has(e.from) && coneIds.has(e.to));
                const dim = Boolean(coneIds && !hot);
                const x1 = a.x + 230, y1 = a.y + 26;
                const x2 = b.x, y2 = b.y + 26;
                const mx = (x1 + x2) * 0.5;
                return (
                  <path
                    key={`${e.from}->${e.to}`}
                    d={`M ${x1} ${y1} C ${mx} ${y1}, ${mx} ${y2}, ${x2} ${y2}`}
                    fill="none"
                    stroke={hot ? "var(--text-1)" : "var(--graph-edge)"}
                    strokeWidth={hot ? 1.8 : 1.1}
                    opacity={dim ? 0.14 : hot ? 0.92 : 0.8}
                  />
                );
              })}

              {[...spectralLayout.values()].map(({ mod, layer, x, y }) => {
                const isSel = selectedModId === mod.id;
                const inCone = !coneIds || coneIds.has(mod.id);
                const inSearch = !searchMatchedIds || searchMatchedIds.has(mod.id);
                const op = inCone && inSearch ? 1 : 0.18;
                return (
                  <g
                    key={mod.id}
                    data-mod-id={mod.id}
                    transform={`translate(${x}, ${y})`}
                    opacity={op}
                    style={{ cursor: "pointer", userSelect: "none" }}
                    onClick={() => {
                      if (!drag2DRef.current.moved) onSelectModId(mod.id);
                    }}
                    onDoubleClick={() => onOpenReader(mod.id)}
                  >
                    <rect
                      width={230}
                      height={52}
                      rx={13}
                      fill="var(--surface-2)"
                      stroke={isSel ? "var(--text-1)" : "var(--border-strong)"}
                      strokeWidth={isSel ? 1.6 : 1}
                    />
                    <circle cx={14} cy={19} r={3.5} fill={layerColor(layer)} />
                    <text x={25} y={23} fill="var(--text-1)" fontSize={11.5} fontWeight={600} fontFamily="ui-monospace,monospace">
                      {mod.id.length > 24 ? `…${mod.id.slice(-23)}` : mod.id}
                    </text>
                    <text x={14} y={40} fill="var(--text-3)" fontSize={10.5} fontFamily="ui-monospace,monospace">
                      {mod.declarationCount} 声明 · {mod.imports.length} imp{mod.taskIds.length ? ` · ${mod.taskIds[0]}` : ""}
                    </text>
                  </g>
                );
              })}
            </g>
          </svg>
          <div className="vl-dag-controls vl-glass">
            <button type="button" className="icon-button" onClick={panZoom.zoomIn} title="放大" aria-label="放大"><Plus size={14} /></button>
            <button type="button" className="icon-button" onClick={panZoom.zoomOut} title="缩小" aria-label="缩小"><Minus size={14} /></button>
            <button type="button" className="icon-button" onClick={fitToSpectralGraph} title="适应画布" aria-label="适应画布"><Maximize2 size={14} /></button>
          </div>
        </div>
      </div>

      {detailedSelected && (
        <ModuleInspectorAside
          module={detailedSelected}
          loadingDecls={loadingDecls}
          variant="spectral"
          onClose={() => onSelectModId(null)}
          onOpenReader={onOpenReader}
          onOpenCardDossier={onOpenCardDossier}
        />
      )}
    </div>
  );
}
