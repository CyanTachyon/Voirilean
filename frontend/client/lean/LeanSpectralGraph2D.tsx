import { useCallback, useEffect, useMemo, useRef, useState, type PointerEvent as ReactPointerEvent } from "react";
import { middleTruncate } from "../format";
import { DagZoomControls, SlidingTabs } from "../FormControls";
import { useMediaQuery } from "../hooks";
import type { LeanModule } from "../schema";
import { usePanZoom2D } from "../usePanZoom2D";
import {
  buildModuleImportEdges,
  classifyModuleLayer,
  layerColor,
  LeanLoadingOverlay,
  ModuleInspectorAside,
  sampleImportEdges,
  useModuleImportGraph,
  type ModuleLayer,
} from "./LeanShared";

interface LeanSpectralGraph2DProps {
  projectId: string;
  modules: LeanModule[];
  loading: boolean;
  searchQuery?: string;
  searchMatchedIds: Set<string> | null;
  selectedModId: string | null;
  detailedSelected: LeanModule | null;
  loadingDecls: boolean;
  onSelectModId: (id: string | null) => void;
  onClearSearch?: () => void;
  onOpenReader: (modId: string, line?: number) => void;
  onSwitchTreemap?: () => void;
  onOpenCardDossier: (cardCode: string) => void;
}

export function LeanSpectralGraph2D({
  projectId,
  modules,
  loading,
  searchQuery = "",
  searchMatchedIds,
  selectedModId,
  detailedSelected,
  loadingDecls,
  onSelectModId,
  onClearSearch,
  onOpenReader,
  onSwitchTreemap,
  onOpenCardDossier,
}: LeanSpectralGraph2DProps) {
  const [layerFilter, setLayerFilter] = useState<"all" | ModuleLayer>("all");
  const [hoveredModId, setHoveredModId] = useState<string | null>(null);
  const [hoveredMacroKey, setHoveredMacroKey] = useState<string | null>(null);
  const [forceMacro, setForceMacro] = useState(() => modules.length > 300 && !searchMatchedIds && !selectedModId);
  const [focusedCluster, setFocusedCluster] = useState<{ key: string; label: string; modIds: Set<string> } | null>(null);
  const [matchStepIdx, setMatchStepIdx] = useState(0);
  const [wrapSize, setWrapSize] = useState({ w: 1200, h: 620 });
  const isTouchLike = useMediaQuery("(pointer: coarse), (max-width: 768px)");
  const panZoom = usePanZoom2D({
    enabled: true,
    initialPan: { x: 36, y: 24, scale: 0.9 },
    minScale: 0.12,
    maxScale: 2.4,
  });
  const { wrapRef: spectralWrapRef, pan, setPan, dragRef: drag2DRef } = panZoom;
  useEffect(() => {
    const el = spectralWrapRef.current;
    if (!el) return;
    const sync = () => {
      const r = el.getBoundingClientRect();
      if (r.width > 80 && r.height > 80) setWrapSize({ w: r.width, h: r.height });
    };
    sync();
    if (typeof ResizeObserver === "undefined") return;
    const ro = new ResizeObserver(sync);
    ro.observe(el);
    return () => ro.disconnect();
  }, [spectralWrapRef]);
  const visibleModules = useMemo(
    () => (layerFilter === "all" ? modules : modules.filter(m => classifyModuleLayer(m) === layerFilter)),
    [modules, layerFilter],
  );
  const isHugeLayer = visibleModules.length > 300;
  useEffect(() => {
    setForceMacro(isHugeLayer && !searchMatchedIds && !selectedModId);
    setFocusedCluster(null);
    setHoveredModId(null);
    setHoveredMacroKey(null);
  }, [projectId, layerFilter, isHugeLayer]);
  useEffect(() => {
    if (searchMatchedIds) {
      setForceMacro(false);
      setFocusedCluster(null);
    } else if (isHugeLayer && !focusedCluster && !selectedModId) {
      setForceMacro(true);
    }
    setMatchStepIdx(0);
  }, [searchMatchedIds, isHugeLayer]);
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
  const activeModules = useMemo(
    () => (focusedCluster ? visibleModules.filter(m => focusedCluster.modIds.has(m.id)) : visibleModules),
    [visibleModules, focusedCluster],
  );
  const activeFocusId = hoveredModId || selectedModId;
  const { importEdges, coneIds } = useModuleImportGraph(activeModules, activeFocusId);

  const spectralLayoutResult = useMemo(() => {
    const layers: ModuleLayer[] = ["specs", "impl", "targets", "docs"];
    const byLayer: Record<ModuleLayer, LeanModule[]> = { specs: [], impl: [], targets: [], docs: [] };
    for (const m of activeModules) byLayer[classifyModuleLayer(m)].push(m);
    for (const l of layers) byLayer[l].sort((a, b) => b.declarationCount - a.declarationCount || a.id.localeCompare(b.id));

    const maxRows = Math.max(12, Math.min(26, Math.ceil(Math.sqrt(Math.max(1, activeModules.length)) * 0.9)));
    const subColWidth = 272;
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
    let minX = Infinity, maxX = -Infinity, minY = Infinity, maxY = -Infinity;
    for (const vc of visualCols) {
      const startY = (totalH - vc.list.length * rowHeight) * 0.5;
      vc.list.forEach((mod, i) => {
        const y = startY + i * rowHeight;
        positions.set(mod.id, { mod, layer: vc.layer, x: vc.x, y });
        if (vc.x < minX) minX = vc.x;
        if (vc.x + 236 > maxX) maxX = vc.x + 236;
        if (y < minY) minY = y;
        if (y + 52 > maxY) maxY = y + 52;
      });
    }
    const bounds = positions.size > 0
      ? { minX, maxX, minY, maxY }
      : { minX: 0, maxX: 236, minY: 0, maxY: 52 };
    return { positions, bounds, layerHeaders: layers.map(l => {
      const cols = visualCols.filter(vc => vc.layer === l);
      if (!cols.length) return null;
      return { layer: l, x: cols[0].x, count: byLayer[l].length };
    }).filter((x): x is { layer: ModuleLayer; x: number; count: number } => Boolean(x)) };
  }, [activeModules]);
  const spectralLayout = spectralLayoutResult.positions;
  const spectralBounds = spectralLayoutResult.bounds;
  const spectralHeaders = spectralLayoutResult.layerHeaders;

  const fitBox = useCallback((items: Iterable<{ x: number; y: number }>, preferLegible = false) => {
    const rect = spectralWrapRef.current?.getBoundingClientRect();
    const viewW = rect?.width && rect.width > 120 ? rect.width : 1200;
    const viewH = rect?.height && rect.height > 120 ? rect.height : 620;
    let minX = Infinity, maxX = -Infinity, minY = Infinity, maxY = -Infinity, count = 0;
    for (const item of items) {
      count++;
      if (item.x < minX) minX = item.x;
      if (item.x + 236 > maxX) maxX = item.x + 236;
      if (item.y < minY) minY = item.y;
      if (item.y + 52 > maxY) maxY = item.y + 52;
    }
    if (!count) {
      setPan({ x: 36, y: 24, scale: 0.9 });
      return;
    }
    const graphW = Math.max(240, maxX - minX);
    const graphH = Math.max(120, maxY - minY);
    const fitScale = Math.min(1.05, Math.min((viewW - 64) / graphW, (viewH - 64) / graphH));
    const calcX = (sc: number) =>
      graphW * sc <= viewW - 72 ? (viewW - graphW * sc) * 0.5 - minX * sc : 36 - minX * sc;
    const calcY = (sc: number, preferTop: boolean) =>
      graphH * sc <= viewH - 64
        ? (viewH - graphH * sc) * 0.5 - minY * sc
        : preferTop
          ? 28 - minY * sc
          : viewH * 0.5 - (minY + maxY) * 0.5 * sc;
    if (fitScale >= 0.42) {
      setPan({ scale: fitScale, x: calcX(fitScale), y: calcY(fitScale, false) });
    } else if (preferLegible) {
      const scale = 0.54;
      setPan({ scale, x: calcX(scale), y: calcY(scale, true) });
    } else {
      const scale = Math.max(0.18, fitScale);
      setPan({ scale, x: calcX(scale), y: calcY(scale, false) });
    }
  }, [spectralWrapRef, setPan]);

  const matchedLayoutItems = useMemo(() => {
    if (!searchMatchedIds) return [];
    const out: { mod: LeanModule; x: number; y: number }[] = [];
    for (const id of searchMatchedIds) {
      const item = spectralLayout.get(id);
      if (item) out.push(item);
    }
    return out;
  }, [searchMatchedIds, spectralLayout]);

  const focusMatchItem = useCallback((item: { mod: LeanModule; x: number; y: number }, scale = 0.78) => {
    const rect = spectralWrapRef.current?.getBoundingClientRect();
    const viewW = rect?.width && rect.width > 120 ? rect.width : 1200;
    const viewH = rect?.height && rect.height > 120 ? rect.height : 620;
    let x = viewW * 0.5 - (item.x + 115) * scale;
    let y = viewH * 0.5 - (item.y + 26) * scale;
    const bw = (spectralBounds.maxX - spectralBounds.minX) * scale;
    const bh = (spectralBounds.maxY - spectralBounds.minY) * scale;
    if (bw > viewW - 72) {
      x = Math.max(viewW - 36 - spectralBounds.maxX * scale, Math.min(36 - spectralBounds.minX * scale, x));
    } else {
      x = (viewW - bw) * 0.5 - spectralBounds.minX * scale;
    }
    if (bh > viewH - 64) {
      y = Math.max(viewH - 28 - spectralBounds.maxY * scale, Math.min(44 - spectralBounds.minY * scale, y));
    } else {
      y = (viewH - bh) * 0.5 - spectralBounds.minY * scale;
    }
    setPan({ scale, x, y });
    setHoveredModId(item.mod.id);
  }, [spectralWrapRef, spectralBounds, setPan]);

  const focusMatchedModules = useCallback(() => {
    if (!matchedLayoutItems.length) return;
    if (matchedLayoutItems.length === 1) {
      focusMatchItem(matchedLayoutItems[0]!, 0.84);
      return;
    }
    const target = matchedLayoutItems[matchStepIdx % matchedLayoutItems.length]!;
    focusMatchItem(target, 0.78);
    setMatchStepIdx(i => (i + 1) % matchedLayoutItems.length);
  }, [matchedLayoutItems, focusMatchItem, matchStepIdx]);

  const spectralFitKey = `${projectId}:${layerFilter}:${focusedCluster?.key || ""}:${spectralLayout.size > 0 ? 1 : 0}`;
  useEffect(() => {
    const raf = requestAnimationFrame(() => {
      if (searchMatchedIds && matchedLayoutItems.length > 0) {
        const rect = spectralWrapRef.current?.getBoundingClientRect();
        const viewW = rect?.width && rect.width > 120 ? rect.width : 1200;
        const viewH = rect?.height && rect.height > 120 ? rect.height : 620;
        let minX = Infinity, maxX = -Infinity, minY = Infinity, maxY = -Infinity;
        for (const item of matchedLayoutItems) {
          if (item.x < minX) minX = item.x;
          if (item.x + 230 > maxX) maxX = item.x + 230;
          if (item.y < minY) minY = item.y;
          if (item.y + 52 > maxY) maxY = item.y + 52;
        }
        const fitScale = Math.min(1.05, Math.min((viewW - 64) / Math.max(240, maxX - minX), (viewH - 64) / Math.max(120, maxY - minY)));
        if (fitScale >= 0.48) fitBox(matchedLayoutItems, false);
        else focusMatchItem(matchedLayoutItems[0]!, 0.72);
      } else {
        fitBox(spectralLayout.values(), !focusedCluster);
      }
    });
    return () => cancelAnimationFrame(raf);
  }, [spectralFitKey, focusedCluster, searchMatchedIds, matchedLayoutItems, fitBox, focusMatchItem, spectralWrapRef, spectralLayout]);

  const renderedSpectralEdges = useMemo(() => {
    if (activeFocusId && coneIds) {
      const direct: typeof importEdges = [];
      const indirect: typeof importEdges = [];
      for (const e of importEdges) {
        if (!coneIds.has(e.from) || !coneIds.has(e.to)) continue;
        if (e.from === activeFocusId || e.to === activeFocusId) direct.push(e);
        else indirect.push(e);
      }
      const capIndirect = Math.max(0, 220 - direct.length);
      const sampledIndirect = indirect.length <= capIndirect
        ? indirect
        : sampleImportEdges(indirect, null, capIndirect, capIndirect);
      return [...sampledIndirect, ...direct];
    }
    if (activeModules.length <= 120) {
      return sampleImportEdges(importEdges, null, 160, 140);
    }
    const crossCol = importEdges.filter(e => {
      const a = spectralLayout.get(e.from);
      const b = spectralLayout.get(e.to);
      return Boolean(a && b && Math.abs(a.x - b.x) >= 240);
    });
    return sampleImportEdges(crossCol, null, 90, 90);
  }, [activeFocusId, coneIds, importEdges, activeModules.length, spectralLayout]);

  // Macro namespace cluster LOD for zoomed-out dense graphs (> 120 modules)
  const isPortraitMacro = wrapSize.w < 680;
  const macroClusterData = useMemo(() => {
    if (visibleModules.length <= 120) return null;
    const MACRO_W = isPortraitMacro ? 168 : 224;
    const MACRO_H = isPortraitMacro ? 48 : 56;
    const colStep = isPortraitMacro ? 178 : 256;
    const layerGap = isPortraitMacro ? 26 : 80;
    const rowStep = isPortraitMacro ? 56 : 70;
    const padX = isPortraitMacro ? 12 : 36;
    const startY = 54;
    const maxMacroRows = 6;
    const MAX_CLUSTERS_PER_LAYER = isPortraitMacro ? 4 : 12;

    type RawCluster = {
      key: string;
      label: string;
      layer: ModuleLayer;
      modIds: string[];
      count: number;
      decls: number;
    };

    const modToCluster = new Map<string, string>();
    const map = new Map<string, RawCluster>();
    for (const mod of visibleModules) {
      const id = mod.id;
      const layer = classifyModuleLayer(mod);
      const rawParts = id.replace(/^src\./, "").split(".");
      const withoutProj = rawParts.length >= 2 ? rawParts.slice(1) : rawParts;
      const withoutLayer = withoutProj.length >= 2 && /^(Specs|Impl|Targets)$/i.test(withoutProj[0]!)
        ? withoutProj.slice(1)
        : withoutProj;
      let ns: string;
      if (layer === "targets") {
        if (withoutLayer.length >= 2) {
          ns = withoutLayer[0]!;
        } else {
          const leaf = withoutLayer[0] || rawParts[rawParts.length - 1] || "Targets";
          const segs = leaf.split("_").filter(Boolean);
          ns = segs.length >= 2 ? segs.slice(0, 2).join("_") : "Targets";
        }
      } else {
        ns = withoutLayer.length >= 2 && /^(Full|Core|Base|Basic|Main)$/i.test(withoutLayer[0]!)
          ? withoutLayer.slice(0, 2).join(".")
          : withoutLayer[0] || rawParts[0] || id;
      }
      const key = `${layer}:${ns}`;
      modToCluster.set(id, key);
      let c = map.get(key);
      if (!c) {
        c = { key, label: ns, layer, modIds: [], count: 0, decls: 0 };
        map.set(key, c);
      }
      c.modIds.push(id);
      c.count += 1;
      c.decls += mod.declarationCount;
    }

    const layers: ModuleLayer[] = ["specs", "impl", "targets", "docs"];
    const positioned: (RawCluster & { x: number; y: number; cx: number; cy: number })[] = [];
    const headers: { layer: ModuleLayer; x: number; y: number; count: number }[] = [];
    let cursorX = padX;
    let cursorY = 26;
    let placedLayer = false;
    let maxRowsUsed = 1;

    for (const l of layers) {
      const sorted = [...map.values()]
        .filter(c => c.layer === l)
        .sort((a, b) => b.count - a.count || a.label.localeCompare(b.label));
      if (!sorted.length) continue;
      let list = sorted;
      if (sorted.length > MAX_CLUSTERS_PER_LAYER) {
        const head = sorted.slice(0, MAX_CLUSTERS_PER_LAYER - 1);
        const tail = sorted.slice(MAX_CLUSTERS_PER_LAYER - 1);
        const otherKey = `${l}:__other__`;
        const merged: RawCluster = {
          key: otherKey,
          label: `其他 (${tail.length})`,
          layer: l,
          modIds: [],
          count: 0,
          decls: 0,
        };
        for (const tc of tail) {
          for (const mid of tc.modIds) {
            modToCluster.set(mid, otherKey);
            merged.modIds.push(mid);
          }
          merged.count += tc.count;
          merged.decls += tc.decls;
        }
        list = [...head, merged];
      }
      if (isPortraitMacro) {
        if (placedLayer) cursorY += layerGap;
        placedLayer = true;
        headers.push({ layer: l, x: padX, y: cursorY, count: list.reduce((acc, c) => acc + c.count, 0) });
        cursorY += 16;
        const rows = Math.ceil(list.length / 2);
        list.forEach((c, idx) => {
          const col = idx % 2;
          const row = Math.floor(idx / 2);
          const x = padX + col * colStep;
          const y = cursorY + row * rowStep;
          positioned.push({ ...c, x, y, cx: x + MACRO_W * 0.5, cy: y + MACRO_H * 0.5 });
        });
        cursorY += rows * rowStep;
      } else {
        if (placedLayer) cursorX += layerGap;
        placedLayer = true;
        headers.push({ layer: l, x: cursorX, y: 24, count: list.reduce((acc, c) => acc + c.count, 0) });
        for (let off = 0; off < list.length; off += maxMacroRows) {
          const col = list.slice(off, off + maxMacroRows);
          if (col.length > maxRowsUsed) maxRowsUsed = col.length;
          col.forEach((c, row) => {
            const x = cursorX;
            const y = startY + row * rowStep;
            positioned.push({ ...c, x, y, cx: x + MACRO_W * 0.5, cy: y + MACRO_H * 0.5 });
          });
          cursorX += colStep;
        }
      }
    }

    const clusterByKey = new Map(positioned.map(c => [c.key, c]));
    const allEdges = buildModuleImportEdges(visibleModules);
    const edgeWeights = new Map<string, number>();
    for (const e of allEdges) {
      const a = modToCluster.get(e.from);
      const b = modToCluster.get(e.to);
      if (!a || !b || a === b) continue;
      const ek = `${a}=>${b}`;
      edgeWeights.set(ek, (edgeWeights.get(ek) || 0) + 1);
    }
    const edges = [...edgeWeights.entries()]
      .sort((a, b) => b[1] - a[1])
      .slice(0, isPortraitMacro ? 14 : 36)
      .map(([ek, weight]) => {
        const [from, to] = ek.split("=>");
        return { from: clusterByKey.get(from!)!, to: clusterByKey.get(to!)!, weight };
      })
      .filter(e => Boolean(e.from && e.to));

    const width = isPortraitMacro
      ? padX * 2 + colStep + MACRO_W
      : Math.max(320, cursorX - (colStep - MACRO_W) + padX);
    const height = isPortraitMacro
      ? Math.max(200, cursorY + 12)
      : Math.max(200, startY + maxRowsUsed * rowStep + 24);
    return { clusters: positioned, edges, headers, width, height, cardW: MACRO_W, cardH: MACRO_H, isPortrait: isPortraitMacro };
  }, [visibleModules, isPortraitMacro]);

  const showMacroClusters = Boolean(
    macroClusterData &&
    !focusedCluster &&
    !searchMatchedIds &&
    (forceMacro || (pan.scale < 0.34 && !selectedModId)),
  );
  const hasInspector = Boolean(detailedSelected);
  const prevInspectorRef = useRef(hasInspector);
  useEffect(() => {
    if (prevInspectorRef.current === hasInspector) return;
    prevInspectorRef.current = hasInspector;
    if (showMacroClusters) return;
    const raf = requestAnimationFrame(() => {
      if (detailedSelected) {
        const item = spectralLayout.get(detailedSelected.id);
        if (item) { focusMatchItem(item, pan.scale); return; }
      }
      fitBox(spectralLayout.values(), !focusedCluster);
    });
    return () => cancelAnimationFrame(raf);
  }, [hasInspector, showMacroClusters, detailedSelected, spectralLayout, focusMatchItem, fitBox, focusedCluster, pan.scale]);
  const fitToSpectralGraph = useCallback(() => {
    if (!focusedCluster && macroClusterData && !searchMatchedIds) {
      onSelectModId(null);
      setHoveredModId(null);
      setForceMacro(true);
    }
    fitBox(spectralLayout.values(), false);
  }, [focusedCluster, macroClusterData, searchMatchedIds, onSelectModId, fitBox, spectralLayout]);
  const macroTransform = useMemo(() => {
    if (!showMacroClusters || !macroClusterData) return "";
    const pad = macroClusterData.isPortrait ? 12 : 48;
    const s = Math.min(1.05, Math.max(0.1, Math.min((wrapSize.w - pad) / macroClusterData.width, (wrapSize.h - pad) / macroClusterData.height)));
    const tx = (wrapSize.w - macroClusterData.width * s) * 0.5;
    const ty = (wrapSize.h - macroClusterData.height * s) * 0.5;
    return `translate(${tx}, ${ty}) scale(${s})`;
  }, [showMacroClusters, macroClusterData, wrapSize]);

  const on2DDown = (e: ReactPointerEvent<HTMLDivElement>) => {
    panZoom.onPointerDown(e);
  };

  return (
    <div className={`lean-spectral-grid${detailedSelected ? " has-detail" : ""}`}>
      <div className="vl-dag-shell">
        <div className="vl-dag-toolbar" style={{ justifyContent: "space-between" }}>
          <div className="vl-dag-toolbar-group">
            <SlidingTabs<"all" | ModuleLayer>
              variant="sm"
              className="lean-treemap-tabs"
              ariaLabel="按模块层级筛选"
              value={layerFilter}
              onChange={setLayerFilter}
              items={[
                { value: "all", label: modules.length === 0 && loading ? "全部" : `全部 (${layerCounts.all.toLocaleString()})` },
                { value: "specs", label: <><span className="vl-dot" style={{ background: layerColor("specs") }} />{modules.length === 0 && loading ? "Specs" : `Specs (${layerCounts.specs.toLocaleString()})`}</> },
                { value: "impl", label: <><span className="vl-dot" style={{ background: layerColor("impl") }} />{modules.length === 0 && loading ? "Impl" : `Impl (${layerCounts.impl.toLocaleString()})`}</> },
                { value: "targets", label: <><span className="vl-dot" style={{ background: layerColor("targets") }} />{modules.length === 0 && loading ? "Targets" : `Targets (${layerCounts.targets.toLocaleString()})`}</> },
                ...(hasDocsLayer ? [{ value: "docs" as const, label: <><span className="vl-dot" style={{ background: layerColor("docs") }} />{`Docs (${layerCounts.docs.toLocaleString()})`}</> }] : []),
              ]}
            />
            {searchMatchedIds && (
              <span className="vl-badge tone-info mono" style={{ display: "inline-flex", alignItems: "center", gap: 6 }}>
                <span>
                  {searchQuery.trim() ? `检索 “${searchQuery.trim()}” · ` : ""}匹配 {matchedLayoutItems.length.toLocaleString()} 模块
                </span>
                {onClearSearch && (
                  <button
                    type="button"
                    style={{ border: 0, background: "transparent", color: "inherit", cursor: "pointer", padding: 0, fontWeight: 700, lineHeight: 1 }}
                    aria-label="清除搜索筛选"
                    title="清除搜索筛选"
                    onClick={onClearSearch}
                  >
                    ×
                  </button>
                )}
              </span>
            )}
          </div>
          <div className="vl-dag-toolbar-group">
            {visibleModules.length > 60 && !searchMatchedIds && (
              <span className="muted" style={{ fontSize: 11.5 }}>
                {showMacroClusters
                  ? "点击簇钻取"
                  : isTouchLike
                    ? "点击高亮依赖 · 双指缩放"
                    : activeModules.length > 200
                      ? "悬停/点击模块查看依赖连线 · 拖拽平移 · 点击「适应画布」看全图"
                      : "拖拽平移 · 滚轮缩放 · 点击「适应画布」看全图"}
              </span>
            )}
            {focusedCluster && (
              <>
                <button
                  type="button"
                  className="vl-btn sm primary"
                  onClick={() => {
                    setFocusedCluster(null);
                    setForceMacro(true);
                    onSelectModId(null);
                    setHoveredModId(null);
                  }}
                >
                  ← 返回宏观聚类
                </button>
                <span className="vl-badge tone-info mono">
                  {focusedCluster.label} · {activeModules.length.toLocaleString()} 模块
                </span>
              </>
            )}
            {macroClusterData && !focusedCluster && !searchMatchedIds && (
              <SlidingTabs<"macro" | "micro">
                variant="sm"
                ariaLabel="图谱聚合粒度"
                value={showMacroClusters ? "macro" : "micro"}
                onChange={next => {
                  if (next === "micro") {
                    setForceMacro(false);
                    fitBox(spectralLayout.values(), true);
                  } else {
                    onSelectModId(null);
                    setHoveredModId(null);
                    setForceMacro(true);
                    fitBox(spectralLayout.values(), false);
                  }
                }}
                items={[
                  { value: "macro", label: "宏观聚类" },
                  { value: "micro", label: "微观模块" },
                ]}
              />
            )}
            {searchMatchedIds && matchedLayoutItems.length > 0 && (
              <button type="button" className="vl-btn sm" onClick={focusMatchedModules}>
                {matchedLayoutItems.length > 1
                  ? `聚焦匹配 (${(matchStepIdx % matchedLayoutItems.length) + 1}/${matchedLayoutItems.length})`
                  : "聚焦匹配"}
              </button>
            )}
            {selectedModId && (
              <button type="button" className="vl-btn sm" onClick={() => onSelectModId(null)}>
                清除高亮
              </button>
            )}
            <DagZoomControls
              inline
              fitLabel="适应画布"
              onZoomIn={showMacroClusters ? () => { setForceMacro(false); fitBox(spectralLayout.values(), true); } : panZoom.zoomIn}
              onZoomOut={() => { setForceMacro(false); panZoom.zoomOut(); }}
              onFit={fitToSpectralGraph}
            />
          </div>
        </div>
        {onSwitchTreemap && (
          <div className="lean-spectral-mobile-hint">
            <span>小屏浏览大量模块建议使用「模块分布」视图</span>
            <button type="button" className="vl-btn sm primary" onClick={onSwitchTreemap}>
              切换模块分布 →
            </button>
          </div>
        )}
        <div
          ref={spectralWrapRef}
          className="vl-dag-canvas-wrap"
          onPointerDown={on2DDown}
          onPointerMove={panZoom.onPointerMove}
          onPointerUp={panZoom.onPointerUp}
          onPointerCancel={panZoom.onPointerUp}
          onLostPointerCapture={panZoom.onPointerUp}
        >
          {modules.length === 0 && loading && <LeanLoadingOverlay />}
          {searchMatchedIds && matchedLayoutItems.length === 0 && !loading && (
            <div className="vl-dag-empty-overlay">
              <div className="vl-dag-empty-card vl-glass">
                <div style={{ fontWeight: 500, marginBottom: 4 }}>未找到匹配「{searchQuery.trim()}」的 Lean 模块</div>
                <div className="muted" style={{ fontSize: 12.5, marginBottom: 12 }}>可以更换关键词或清空检索恢复全部模块图谱。</div>
                {onClearSearch && (
                  <button type="button" className="vl-btn sm primary" onClick={onClearSearch}>清空检索</button>
                )}
              </div>
            </div>
          )}
          <svg width="100%" height="100%" role="img" aria-label="Lean 2D 模块依赖图谱">
            {showMacroClusters && macroClusterData ? (
              <g transform={macroTransform}>
                {macroClusterData.headers.map(h => (
                  <g key={h.layer} transform={`translate(${h.x}, ${h.y})`}>
                    <circle cx={6} cy={0} r={4.5} fill={layerColor(h.layer)} />
                    <text x={17} y={4} fill="var(--text-2)" fontSize={macroClusterData.isPortrait ? 12 : 13} fontWeight={600} fontFamily="system-ui,sans-serif">
                      {h.layer === "specs" ? "Specs 规约层" : h.layer === "impl" ? "Impl 实现层" : h.layer === "docs" ? "Docs 笔记草稿" : "Targets 目标层"} ({h.count.toLocaleString()})
                    </text>
                  </g>
                ))}
                {!macroClusterData.isPortrait && macroClusterData.edges.map(e => {
                  const cw = macroClusterData.cardW;
                  const isOut = Boolean(hoveredMacroKey && e.from.key === hoveredMacroKey);
                  const isIn = Boolean(hoveredMacroKey && e.to.key === hoveredMacroKey);
                  const isDirect = isOut || isIn;
                  const spanX = Math.abs(e.to.x - e.from.x);
                  const arcLift = spanX > 300 ? (e.from.cy < macroClusterData.height * 0.5 ? -36 : 36) : 0;
                  let d: string;
                  if (e.from.x + cw <= e.to.x - 10) {
                    const x1 = e.from.x + cw, x2 = e.to.x, mx = (x1 + x2) * 0.5;
                    d = `M ${x1} ${e.from.cy} C ${mx} ${e.from.cy + arcLift}, ${mx} ${e.to.cy + arcLift}, ${x2} ${e.to.cy}`;
                  } else if (e.to.x + cw <= e.from.x - 10) {
                    const x1 = e.from.x, x2 = e.to.x + cw, mx = (x1 + x2) * 0.5;
                    d = `M ${x1} ${e.from.cy} C ${mx} ${e.from.cy + arcLift}, ${mx} ${e.to.cy + arcLift}, ${x2} ${e.to.cy}`;
                  } else {
                    const rx = e.from.x + cw;
                    const arcX = rx + 26;
                    d = `M ${rx} ${e.from.cy} C ${arcX} ${e.from.cy}, ${arcX} ${e.to.cy}, ${rx} ${e.to.cy}`;
                  }
                  const stroke = isOut ? "#10B981" : isIn ? "#3B82F6" : "var(--graph-edge)";
                  const opacity = hoveredMacroKey ? (isDirect ? 0.92 : 0.14) : 0.42;
                  return (
                    <path
                      key={`${e.from.key}->${e.to.key}`}
                      d={d}
                      fill="none"
                      stroke={stroke}
                      strokeWidth={isDirect ? 2 : Math.min(2.2, 1 + Math.log2(e.weight + 1) * 0.35)}
                      vectorEffect="non-scaling-stroke"
                      opacity={opacity}
                    />
                  );
                })}
                {macroClusterData.clusters.map(c => {
                  const macroIncident =
                    !hoveredMacroKey ||
                    c.key === hoveredMacroKey ||
                    macroClusterData.edges.some(
                      e => (e.from.key === hoveredMacroKey && e.to.key === c.key) || (e.to.key === hoveredMacroKey && e.from.key === c.key),
                    );
                  return (
                  <g
                    key={c.key}
                    transform={`translate(${c.x}, ${c.y})`}
                    opacity={macroIncident ? 1 : 0.42}
                    style={{ cursor: "pointer", userSelect: "none" }}
                    onMouseEnter={() => setHoveredMacroKey(c.key)}
                    onMouseLeave={() => setHoveredMacroKey(prev => (prev === c.key ? null : prev))}
                    onClick={() => {
                      setFocusedCluster({ key: c.key, label: c.label, modIds: new Set(c.modIds) });
                      setForceMacro(false);
                      setHoveredMacroKey(null);
                      onSelectModId(null);
                    }}
                  >
                    <title>{`${c.label} · ${c.count} 模块 · ${c.decls.toLocaleString()} 声明（点击放大）`}</title>
                    <rect
                      width={macroClusterData.cardW}
                      height={macroClusterData.cardH}
                      rx={12}
                      fill="var(--surface-2)"
                      stroke={layerColor(c.layer)}
                      strokeWidth={hoveredMacroKey === c.key ? 1.9 : 1.35}
                      vectorEffect="non-scaling-stroke"
                    />
                    <circle cx={14} cy={macroClusterData.isPortrait ? 18 : 20} r={3.8} fill={layerColor(c.layer)} />
                    <text x={24} y={macroClusterData.isPortrait ? 21.5 : 24} fill="var(--text-1)" fontSize={macroClusterData.isPortrait ? 11.5 : 12.5} fontWeight={600} fontFamily="ui-monospace,monospace">
                      {c.label.length > (macroClusterData.isPortrait ? 16 : 22) ? `${c.label.slice(0, macroClusterData.isPortrait ? 15 : 21)}…` : c.label}
                    </text>
                    <text x={14} y={macroClusterData.isPortrait ? 38 : 43} fill="var(--text-2)" fontSize={macroClusterData.isPortrait ? 10.5 : 11.5} fontWeight={500} fontFamily="ui-monospace,monospace">
                      {c.count} 模块 · {c.decls.toLocaleString()} 声明
                    </text>
                  </g>
                  );
                })}
              </g>
            ) : (
            <g transform={`translate(${pan.x}, ${pan.y}) scale(${pan.scale})`}>
              {spectralHeaders.map(h => (
                <g key={h.layer} transform={`translate(${h.x}, 18)`}>
                  <circle cx={6} cy={0} r={4.5} fill={layerColor(h.layer)} />
                  <text x={17} y={4} fill="var(--text-2)" fontSize={13} fontWeight={600} fontFamily="system-ui,sans-serif">
                    {h.layer === "specs" ? "Specs 规约层" : h.layer === "impl" ? "Impl 实现层" : "Targets 目标层"} ({h.count.toLocaleString()})
                  </text>
                </g>
              ))}
              {renderedSpectralEdges.map(e => {
                const a = spectralLayout.get(e.from);
                const b = spectralLayout.get(e.to);
                if (!a || !b) return null;
                const isDirectUp = Boolean(activeFocusId && e.to === activeFocusId);
                const isDirectDown = Boolean(activeFocusId && e.from === activeFocusId);
                const isDirect = isDirectUp || isDirectDown;
                if (!isDirect && activeModules.length > 200) return null;
                const y1 = a.y + 26;
                const y2 = b.y + 26;
                let d: string;
                if (b.x >= a.x + 244) {
                  const x1 = a.x + 236, x2 = b.x, mx = (x1 + x2) * 0.5;
                  d = `M ${x1} ${y1} C ${mx} ${y1}, ${mx} ${y2}, ${x2} ${y2}`;
                } else if (a.x >= b.x + 244) {
                  const x1 = a.x, x2 = b.x + 236, mx = (x1 + x2) * 0.5;
                  d = `M ${x1} ${y1} C ${mx} ${y1}, ${mx} ${y2}, ${x2} ${y2}`;
                } else {
                  const gx = a.x + 236;
                  const arcX = gx + 22;
                  d = `M ${gx} ${y1} C ${arcX} ${y1}, ${arcX} ${y2}, ${gx} ${y2}`;
                }
                const stroke = isDirectUp
                  ? "#3B82F6"
                  : isDirectDown
                    ? "#10B981"
                    : "var(--graph-edge)";
                const opacity = isDirect
                  ? 0.92
                  : activeFocusId
                    ? 0.24
                    : activeModules.length <= 120
                      ? 0.52
                      : 0.12;
                return (
                  <path
                    key={`${e.from}->${e.to}`}
                    d={d}
                    fill="none"
                    stroke={stroke}
                    strokeWidth={isDirect ? 1.85 : activeModules.length <= 120 ? 1.15 : 0.95}
                    vectorEffect="non-scaling-stroke"
                    opacity={opacity}
                  />
                );
              })}

              {[...spectralLayout.values()].map(({ mod, layer, x, y }) => {
                const isSel = selectedModId === mod.id || hoveredModId === mod.id;
                const inCone = !coneIds || coneIds.has(mod.id);
                const inSearch = !searchMatchedIds || searchMatchedIds.has(mod.id);
                const op = inCone && inSearch ? 1 : 0.62;
                const cleanParts = mod.id.replace(/^src\./, "").split(".");
                const leaf = cleanParts[cleanParts.length - 1] || mod.id;
                const subNs = cleanParts.length > 2 ? cleanParts.slice(1, -1).join(".") : cleanParts.slice(0, -1).join(".");
                const nsLabel = subNs ? (subNs.length > 18 ? `${subNs.slice(0, 17)}…` : subNs) : "";
                return (
                  <g
                    key={mod.id}
                    data-mod-id={mod.id}
                    transform={`translate(${x}, ${y})`}
                    opacity={op}
                    style={{ cursor: "pointer", userSelect: "none" }}
                    onMouseEnter={() => setHoveredModId(mod.id)}
                    onMouseLeave={() => setHoveredModId(prev => (prev === mod.id ? null : prev))}
                    onClick={() => {
                      if (!drag2DRef.current.moved) onSelectModId(mod.id);
                    }}
                    onDoubleClick={() => onOpenReader(mod.id)}
                  >
                    <title>{`${mod.id}\n${mod.path}\n${mod.declarationCount} 声明 · ${mod.imports.length} imports`}</title>
                    <rect
                      width={236}
                      height={52}
                      rx={13}
                      fill="var(--surface-2)"
                      stroke={isSel ? "var(--text-1)" : "var(--graph-edge)"}
                      strokeWidth={isSel ? 1.9 : 1.25}
                    />
                    <circle cx={15} cy={pan.scale < 0.62 ? 26 : 19} r={pan.scale < 0.62 ? 4.2 : 3.5} fill={layerColor(layer)} />
                    <text
                      x={26}
                      y={pan.scale < 0.62 ? 30.5 : 22.5}
                      fill="var(--text-1)"
                      fontSize={pan.scale < 0.62 ? 13.5 : 11.5}
                      fontWeight={600}
                      fontFamily="ui-monospace,monospace"
                    >
                      {middleTruncate(leaf, pan.scale < 0.62 ? 21 : 25)}
                    </text>
                    {pan.scale >= 0.62 && (
                      <text x={15} y={40} fill="var(--text-2)" fontSize={11} fontFamily="ui-monospace,monospace">
                        {nsLabel ? `${nsLabel} · ` : ""}{mod.declarationCount} 声明 · {mod.imports.length} imp
                      </text>
                    )}
                  </g>
                );
              })}
            </g>
            )}
          </svg>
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
