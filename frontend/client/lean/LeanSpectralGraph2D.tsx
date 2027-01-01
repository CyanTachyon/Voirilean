import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { middleTruncate } from "../format";
import { DagZoomControls } from "../FormControls";
import { useMediaQuery } from "../hooks";
import {
  bindTouchAndWindowReset,
  clampPinchRatio,
  computeZoomAround,
  createDoubleTapDetector,
  MultiTouchTracker,
  type PanZoom2D,
} from "../pointerGestures";
import type { LeanModule } from "../schema";
import type { ThemeMode } from "../spatial/SpatialSceneAdapter";
import { computeBounds2D } from "../usePanZoom2D";
import {
  buildModuleImportEdges,
  classifyModuleLayer,
  layerColor,
  layerColumnLabel,
  layerWashFill,
  LeanLayerFilterTabs,
  LeanLoadingOverlay,
  ModuleInspectorAside,
  sampleImportEdges,
  useLayerFilterStats,
  useModuleImportGraph,
  type ModuleLayer,
} from "./LeanShared";

interface LeanSpectralGraph2DProps {
  projectId: string;
  theme?: ThemeMode;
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

type Cam = PanZoom2D;
type MicroNode = {
  mod: LeanModule;
  layer: ModuleLayer;
  x: number;
  y: number;
  compactLabel: string;
  fullLabel: string;
  metaLine: string;
  densityRatio: number;
};
type MicroLayoutSnapshot = {
  positions: Map<string, MicroNode>;
  nodesList: MicroNode[];
  bounds: { minX: number; maxX: number; minY: number; maxY: number };
  headers: { layer: ModuleLayer; label: string; countText: string; x: number }[];
  maxDecls: number;
};
type MacroCluster = {
  key: string;
  label: string;
  displayLabelPortrait: string;
  displayLabelDesktop: string;
  metaLine: string;
  densityRatio: number;
  layer: ModuleLayer;
  modIds: string[];
  count: number;
  decls: number;
  x: number;
  y: number;
  cx: number;
  cy: number;
};
type MacroEdge = { from: MacroCluster; to: MacroCluster; weight: number };
type MacroClusterData = {
  clusters: MacroCluster[];
  byKey: Map<string, MacroCluster>;
  incidentByKey: Map<string, Set<string>>;
  edges: MacroEdge[];
  headers: { layer: ModuleLayer; label: string; countText: string; x: number; y: number }[];
  width: number;
  height: number;
  cardW: number;
  cardH: number;
  maxDecls: number;
  isPortrait: boolean;
  modToCluster: Map<string, string>;
};
type EdgeItem = { from: string; to: string };
type MicroAdj = { up: EdgeItem[]; down: EdgeItem[]; neighbors: Set<string> };
type TransitionState = {
  kind: "enter" | "exit";
  start: number; // 0 = stamp on very first rAF frame so zero frames are skipped
  dur: number;
  clusterKey: string | null;
  pivotScreen: { sx: number; sy: number };
  macroCam: Cam;
  microCam: Cam;
  macroSnap: MacroClusterData;
  microSnap: MicroLayoutSnapshot;
  microEdges: EdgeItem[];
  microAdj: Map<string, MicroAdj>;
};

const MICRO_W = 236;
const MICRO_H = 52;
const MIN_SCALE = 0.12;
const MAX_SCALE = 2.4;
const ENTER_DUR_MS = 320;
const EXIT_DUR_MS = 300;
const WHEEL_TAU_MS = 38;
const MONO_FONT = "ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace";
const SANS_FONT = 'system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif';

function easeOutCubic(t: number): number {
  const u = Math.max(0, Math.min(1, t));
  return 1 - (1 - u) * (1 - u) * (1 - u);
}

function smoothstep(a: number, b: number, x: number): number {
  const t = Math.max(0, Math.min(1, (x - a) / Math.max(1e-5, b - a)));
  return t * t * (3 - 2 * t);
}

function parseHexRgb(c: string): [number, number, number] | null {
  const m = /^#([0-9a-f]{6})$/i.exec(c.trim());
  if (!m) return null;
  const n = parseInt(m[1]!, 16);
  return [(n >> 16) & 255, (n >> 8) & 255, n & 255];
}

function hexAlpha(c: string, a: number): string {
  const rgb = parseHexRgb(c);
  return rgb ? `rgba(${rgb[0]},${rgb[1]},${rgb[2]},${a})` : c;
}

function rrect(ctx: CanvasRenderingContext2D, x: number, y: number, w: number, h: number, r: number) {
  const rr = Math.min(r, w * 0.5, h * 0.5);
  ctx.beginPath();
  ctx.moveTo(x + rr, y);
  ctx.arcTo(x + w, y, x + w, y + h, rr);
  ctx.arcTo(x + w, y + h, x, y + h, rr);
  ctx.arcTo(x, y + h, x, y, rr);
  ctx.arcTo(x, y, x + w, y, rr);
  ctx.closePath();
}

function drawZoomAwareArrow(
  ctx: CanvasRenderingContext2D,
  x: number,
  y: number,
  angle: number,
  scale: number,
  color: string,
  alpha: number,
) {
  if (scale < 0.34 || alpha < 0.05) return;
  const fade = smoothstep(0.34, 0.7, scale);
  const sz = Math.min(8, Math.max(5, 6.2 / Math.pow(Math.max(0.35, scale), 0.25)));
  ctx.save();
  ctx.globalAlpha = alpha * fade;
  ctx.translate(x, y);
  ctx.rotate(angle);
  ctx.beginPath();
  ctx.moveTo(0, 0);
  ctx.lineTo(-sz, sz * 0.46);
  ctx.lineTo(-sz * 0.7, 0);
  ctx.lineTo(-sz, -sz * 0.46);
  ctx.closePath();
  ctx.fillStyle = color;
  ctx.fill();
  ctx.restore();
}

function clusterKeyForModule(mod: LeanModule, layer: ModuleLayer): { key: string; ns: string } {
  const rawParts = mod.id.replace(/^src\./, "").split(".");
  const withoutProj = rawParts.length >= 2 ? rawParts.slice(1) : rawParts;
  const withoutLayer =
    withoutProj.length >= 2 && /^(Specs|Impl|Targets)$/i.test(withoutProj[0]!)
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
    ns =
      withoutLayer.length >= 2 && /^(Full|Core|Base|Basic|Main)$/i.test(withoutLayer[0]!)
        ? withoutLayer.slice(0, 2).join(".")
        : withoutLayer[0] || rawParts[0] || mod.id;
  }
  return { key: `${layer}:${ns}`, ns };
}

function computeMicroLayout(activeModules: LeanModule[]): MicroLayoutSnapshot {
  const layers: ModuleLayer[] = ["specs", "impl", "targets", "docs"];
  const byLayer: Record<ModuleLayer, LeanModule[]> = { specs: [], impl: [], targets: [], docs: [] };
  for (const m of activeModules) byLayer[classifyModuleLayer(m)].push(m);
  for (const l of layers) byLayer[l].sort((a, b) => b.declarationCount - a.declarationCount || a.id.localeCompare(b.id));

  const maxRows = Math.max(10, Math.min(26, Math.ceil(Math.sqrt(Math.max(1, activeModules.length)) * 0.9)));
  const subColWidth = 272;
  const layerGap = 96;
  const rowHeight = 68;
  const padX = 56;
  const padY = 56;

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
  const positions = new Map<string, MicroNode>();
  const nodesList: MicroNode[] = [];
  let minX = Infinity, maxX = -Infinity, minY = Infinity, maxY = -Infinity;
  let maxDecls = 1;
  for (const vc of visualCols) {
    for (const mod of vc.list) if (mod.declarationCount > maxDecls) maxDecls = mod.declarationCount;
  }
  for (const vc of visualCols) {
    const startY = (totalH - vc.list.length * rowHeight) * 0.5;
    vc.list.forEach((mod, i) => {
      const y = startY + i * rowHeight;
      const cleanParts = mod.id.replace(/^src\./, "").split(".");
      const leaf = cleanParts[cleanParts.length - 1] || mod.id;
      const subNsRaw = cleanParts.length > 2 ? cleanParts.slice(1, -1).join(".") : cleanParts.slice(0, -1).join(".");
      const subNs = subNsRaw ? (subNsRaw.length > 18 ? `${subNsRaw.slice(0, 17)}…` : subNsRaw) : "";
      const node: MicroNode = {
        mod,
        layer: vc.layer,
        x: vc.x,
        y,
        compactLabel: middleTruncate(leaf, 20),
        fullLabel: middleTruncate(leaf, 25),
        metaLine: `${subNs ? `${subNs} · ` : ""}${mod.declarationCount} 声明 · ${mod.imports.length} imp`,
        densityRatio: Math.max(0.04, Math.min(1, mod.declarationCount / maxDecls)),
      };
      positions.set(mod.id, node);
      nodesList.push(node);
      if (vc.x < minX) minX = vc.x;
      if (vc.x + MICRO_W > maxX) maxX = vc.x + MICRO_W;
      if (y < minY) minY = y;
      if (y + MICRO_H > maxY) maxY = y + MICRO_H;
    });
  }
  const bounds = nodesList.length > 0 ? { minX, maxX, minY, maxY } : { minX: 0, maxX: MICRO_W, minY: 0, maxY: MICRO_H };
  const headers = layers
    .map(l => {
      const cols = visualCols.filter(vc => vc.layer === l);
      return cols.length
        ? { layer: l, label: layerColumnLabel(l), countText: byLayer[l].length.toLocaleString(), x: cols[0].x }
        : null;
    })
    .filter((x): x is { layer: ModuleLayer; label: string; countText: string; x: number } => Boolean(x));
  return { positions, nodesList, bounds, headers, maxDecls };
}

function buildMicroAdjacency(edges: readonly EdgeItem[]): Map<string, MicroAdj> {
  const map = new Map<string, MicroAdj>();
  const get = (id: string) => {
    let a = map.get(id);
    if (!a) {
      a = { up: [], down: [], neighbors: new Set([id]) };
      map.set(id, a);
    }
    return a;
  };
  for (const e of edges) {
    const src = get(e.from);
    const dst = get(e.to);
    src.down.push(e);
    src.neighbors.add(e.to);
    dst.up.push(e);
    dst.neighbors.add(e.from);
  }
  return map;
}

function computeMacroFitCam(data: MacroClusterData, vw: number, vh: number): Cam {
  const pad = data.isPortrait ? 24 : 72;
  const s = Math.min(1.05, Math.max(0.14, Math.min((vw - pad) / data.width, (vh - pad) / data.height)));
  return { scale: s, x: (vw - data.width * s) * 0.5, y: (vh - data.height * s) * 0.5 + (data.isPortrait ? 8 : 6) };
}

function computeMicroFitCam(snap: MicroLayoutSnapshot, vw: number, vh: number, preferLegible = false): Cam {
  const { minX, maxX, minY, maxY } = snap.bounds;
  const graphW = Math.max(MICRO_W, maxX - minX);
  const graphH = Math.max(120, maxY - minY);
  const fitScale = Math.min(1.02, Math.min((vw - 72) / graphW, (vh - 96) / graphH));
  const scale = fitScale >= 0.42 ? fitScale : preferLegible ? 0.56 : Math.max(0.18, fitScale);
  const x = graphW * scale <= vw - 72 ? (vw - graphW * scale) * 0.5 - minX * scale : 36 - minX * scale;
  const y = graphH * scale <= vh - 88
    ? (vh - graphH * scale) * 0.5 - minY * scale + 14
    : preferLegible
      ? 48 - minY * scale
      : vh * 0.5 - (minY + maxY) * 0.5 * scale;
  return { scale, x, y };
}

function traceEdgeCurve(
  ctx: CanvasRenderingContext2D,
  ax: number,
  ay: number,
  aw: number,
  ah: number,
  bx: number,
  by: number,
  bw: number,
  bh: number,
  sameColArc: number,
  arcLift = 0,
): { x2: number; y2: number; cpx2: number; cpy2: number } {
  const y1 = ay + ah * 0.5;
  const y2 = by + bh * 0.5;
  let x1: number, x2: number, cpx1: number, cpx2: number;
  const cpy1 = y1 + arcLift;
  const cpy2 = y2 + arcLift;
  if (bx >= ax + aw + 8) {
    x1 = ax + aw;
    x2 = bx;
    const mx = (x1 + x2) * 0.5;
    cpx1 = mx;
    cpx2 = mx;
  } else if (ax >= bx + bw + 8) {
    x1 = ax;
    x2 = bx + bw;
    const mx = (x1 + x2) * 0.5;
    cpx1 = mx;
    cpx2 = mx;
  } else {
    x1 = ax + aw;
    x2 = x1;
    cpx1 = x1 + sameColArc;
    cpx2 = x1 + sameColArc;
  }
  ctx.moveTo(x1, y1);
  ctx.bezierCurveTo(cpx1, cpy1, cpx2, cpy2, x2, y2);
  return { x2, y2, cpx2, cpy2 };
}

function prefersReducedMotion(): boolean {
  return typeof window !== "undefined" && Boolean(window.matchMedia?.("(prefers-reduced-motion: reduce)").matches);
}

export function LeanSpectralGraph2D({
  projectId,
  theme = "dark",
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
  const [forceMacro, setForceMacro] = useState(() => modules.length > 300 && !searchMatchedIds && !selectedModId);
  const [focusedCluster, setFocusedCluster] = useState<{ key: string; label: string; modIds: Set<string> } | null>(null);
  const [matchStepIdx, setMatchStepIdx] = useState(0);
  const [wrapSize, setWrapSize] = useState({ w: 1200, h: 620 });
  const isTouchLike = useMediaQuery("(pointer: coarse), (max-width: 768px)");

  const wrapRef = useRef<HTMLDivElement | null>(null);
  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  const sizeRef = useRef({ w: 1200, h: 620, dpr: 1 });
  const camRef = useRef<Cam>({ x: 36, y: 24, scale: 0.9 });
  const camAnimRef = useRef<{ from: Cam; to: Cam; start: number; dur: number } | null>(null);
  const wheelTargetRef = useRef<Cam | null>(null);
  const lastFrameTimeRef = useRef(0);
  const transRef = useRef<TransitionState | null>(null);
  const hoveredRef = useRef<{ macroKey: string | null; modId: string | null }>({ macroKey: null, modId: null });
  const rafRef = useRef(0);
  const lastSemanticSwitchRef = useRef(0);
  const prevWidthRef = useRef(0);
  const doubleTapRef = useRef(createDoubleTapDetector(340));

  useEffect(() => {
    const el = wrapRef.current;
    const canvas = canvasRef.current;
    if (!el || !canvas) return;
    const sync = () => {
      const r = el.getBoundingClientRect();
      const w = Math.max(1, Math.round(r.width));
      const h = Math.max(1, Math.round(r.height));
      const dpr = Math.min(2.5, window.devicePixelRatio || 1);
      const prevW = prevWidthRef.current;
      sizeRef.current = { w, h, dpr };
      if (canvas.width !== Math.round(w * dpr) || canvas.height !== Math.round(h * dpr)) {
        canvas.width = Math.round(w * dpr);
        canvas.height = Math.round(h * dpr);
      }
      if (w > 80 && h > 80) {
        if (prevW > 80 && Math.abs(w - prevW) > 120) {
          const delta = (w - prevW) * 0.5;
          const cur = camRef.current;
          wheelTargetRef.current = null;
          camAnimRef.current = {
            from: { ...cur },
            to: { ...cur, x: cur.x + delta },
            start: 0,
            dur: prefersReducedMotion() ? 0 : 220,
          };
        }
        prevWidthRef.current = w;
        setWrapSize(prev => (Math.abs(prev.w - w) > 8 || Math.abs(prev.h - h) > 8 ? { w, h } : prev));
      }
      scheduleDrawRef.current();
    };
    sync();
    const ro = new ResizeObserver(sync);
    ro.observe(el);
    const mo = new MutationObserver(() => scheduleDrawRef.current());
    mo.observe(document.documentElement, { attributes: true, attributeFilter: ["data-theme"] });
    return () => {
      ro.disconnect();
      mo.disconnect();
    };
  }, []);

  const visibleModules = useMemo(
    () => (layerFilter === "all" ? modules : modules.filter(m => classifyModuleLayer(m) === layerFilter)),
    [modules, layerFilter],
  );
  const isHugeLayer = visibleModules.length > 300;
  useEffect(() => {
    setForceMacro(isHugeLayer && !searchMatchedIds && !selectedModId);
    setFocusedCluster(null);
    hoveredRef.current = { macroKey: null, modId: null };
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

  const { hasDocsLayer, layerCounts } = useLayerFilterStats(modules, searchMatchedIds);
  const activeModules = useMemo(
    () => (focusedCluster ? visibleModules.filter(m => focusedCluster.modIds.has(m.id)) : visibleModules),
    [visibleModules, focusedCluster],
  );
  const { importEdges, coneIds } = useModuleImportGraph(activeModules, selectedModId);
  const microAdj = useMemo(() => buildMicroAdjacency(importEdges), [importEdges]);

  // Precompute full micro layout once so L1 ↔ L2 toggle performs zero layout math
  const fullMicroSnap = useMemo(() => computeMicroLayout(visibleModules), [visibleModules]);
  const microSnap = useMemo(
    () => (focusedCluster ? computeMicroLayout(activeModules) : fullMicroSnap),
    [focusedCluster, activeModules, fullMicroSnap],
  );

  const isPortraitMacro = wrapSize.w < 680;
  const macroClusterData = useMemo<MacroClusterData | null>(() => {
    if (visibleModules.length <= 120) return null;
    const MACRO_W = isPortraitMacro ? 168 : 224;
    const MACRO_H = isPortraitMacro ? 50 : 58;
    const colStep = isPortraitMacro ? 178 : 256;
    const layerGap = isPortraitMacro ? 26 : 80;
    const rowStep = isPortraitMacro ? 58 : 72;
    const padX = isPortraitMacro ? 12 : 36;
    const startY = 58;
    const maxMacroRows = 6;
    const MAX_CLUSTERS_PER_LAYER = isPortraitMacro ? 4 : 12;

    type RawCluster = { key: string; label: string; layer: ModuleLayer; modIds: string[]; count: number; decls: number };
    const modToCluster = new Map<string, string>();
    const map = new Map<string, RawCluster>();
    for (const mod of visibleModules) {
      const layer = classifyModuleLayer(mod);
      const { key, ns } = clusterKeyForModule(mod, layer);
      modToCluster.set(mod.id, key);
      let c = map.get(key);
      if (!c) {
        c = { key, label: ns, layer, modIds: [], count: 0, decls: 0 };
        map.set(key, c);
      }
      c.modIds.push(mod.id);
      c.count += 1;
      c.decls += mod.declarationCount;
    }

    const layers: ModuleLayer[] = ["specs", "impl", "targets", "docs"];
    const rawPlaced: (RawCluster & { x: number; y: number; cx: number; cy: number })[] = [];
    const headers: { layer: ModuleLayer; label: string; countText: string; x: number; y: number }[] = [];
    const layerTitle = (l: ModuleLayer) =>
      l === "specs" ? "Specs 规约层" : l === "impl" ? "Impl 实现层" : l === "docs" ? "Docs 笔记草稿" : "Targets 目标层";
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
        headers.push({ layer: l, label: layerTitle(l), countText: list.reduce((acc, c) => acc + c.count, 0).toLocaleString(), x: padX, y: cursorY });
        cursorY += 18;
        const rows = Math.ceil(list.length / 2);
        list.forEach((c, idx) => {
          const x = padX + (idx % 2) * colStep;
          const y = cursorY + Math.floor(idx / 2) * rowStep;
          rawPlaced.push({ ...c, x, y, cx: x + MACRO_W * 0.5, cy: y + MACRO_H * 0.5 });
        });
        cursorY += rows * rowStep;
      } else {
        if (placedLayer) cursorX += layerGap;
        placedLayer = true;
        headers.push({ layer: l, label: layerTitle(l), countText: list.reduce((acc, c) => acc + c.count, 0).toLocaleString(), x: cursorX, y: 26 });
        for (let off = 0; off < list.length; off += maxMacroRows) {
          const col = list.slice(off, off + maxMacroRows);
          if (col.length > maxRowsUsed) maxRowsUsed = col.length;
          col.forEach((c, row) => {
            const x = cursorX;
            const y = startY + row * rowStep;
            rawPlaced.push({ ...c, x, y, cx: x + MACRO_W * 0.5, cy: y + MACRO_H * 0.5 });
          });
          cursorX += colStep;
        }
      }
    }

    const maxDecls = Math.max(1, ...rawPlaced.map(c => c.decls));
    const clusters: MacroCluster[] = rawPlaced.map(c => ({
      ...c,
      displayLabelPortrait: c.label.length > 16 ? `${c.label.slice(0, 15)}…` : c.label,
      displayLabelDesktop: c.label.length > 22 ? `${c.label.slice(0, 21)}…` : c.label,
      metaLine: `${c.count.toLocaleString()} 模块 · ${c.decls.toLocaleString()} 声明`,
      densityRatio: Math.max(0.04, Math.min(1, c.decls / maxDecls)),
    }));
    const byKey = new Map(clusters.map(c => [c.key, c]));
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
      .slice(0, isPortraitMacro ? 12 : 28)
      .map(([ek, weight]) => {
        const [from, to] = ek.split("=>");
        return { from: byKey.get(from!)!, to: byKey.get(to!)!, weight };
      })
      .filter(e => Boolean(e.from && e.to));

    const incidentByKey = new Map<string, Set<string>>();
    for (const c of clusters) incidentByKey.set(c.key, new Set([c.key]));
    for (const e of edges) {
      incidentByKey.get(e.from.key)?.add(e.to.key);
      incidentByKey.get(e.to.key)?.add(e.from.key);
    }

    const width = isPortraitMacro
      ? padX * 2 + colStep + MACRO_W
      : Math.max(320, cursorX - (colStep - MACRO_W) + padX);
    const height = isPortraitMacro
      ? Math.max(200, cursorY + 12)
      : Math.max(200, startY + maxRowsUsed * rowStep + 28);
    return { clusters, byKey, incidentByKey, edges, headers, width, height, cardW: MACRO_W, cardH: MACRO_H, maxDecls, isPortrait: isPortraitMacro, modToCluster };
  }, [visibleModules, isPortraitMacro]);

  const showMacroClusters = Boolean(macroClusterData && !focusedCluster && !searchMatchedIds && forceMacro);

  const renderedMicroEdges = useMemo(() => {
    if (activeModules.length <= 120) return sampleImportEdges(importEdges, null, 180, 150);
    const crossCol = importEdges.filter(e => {
      const a = microSnap.positions.get(e.from);
      const b = microSnap.positions.get(e.to);
      return Boolean(a && b && Math.abs(a.x - b.x) >= 240);
    });
    return sampleImportEdges(crossCol, null, 110, 100);
  }, [importEdges, activeModules.length, microSnap]);

  const matchedLayoutItems = useMemo(() => {
    if (!searchMatchedIds) return [];
    const out: MicroNode[] = [];
    for (const id of searchMatchedIds) {
      const item = microSnap.positions.get(id);
      if (item) out.push(item);
    }
    return out;
  }, [searchMatchedIds, microSnap]);

  const stateRef = useRef({
    theme,
    showMacroClusters,
    macroClusterData,
    fullMicroSnap,
    microSnap,
    renderedMicroEdges,
    microAdj,
    selectedModId,
    searchMatchedIds,
    coneIds,
    focusedCluster,
    visibleModules,
  });
  stateRef.current = {
    theme,
    showMacroClusters,
    macroClusterData,
    fullMicroSnap,
    microSnap,
    renderedMicroEdges,
    microAdj,
    selectedModId,
    searchMatchedIds,
    coneIds,
    focusedCluster,
    visibleModules,
  };

  const drawFrameRef = useRef<() => void>(() => {});
  const scheduleDrawRef = useRef<() => void>(() => {});

  const scheduleDraw = useCallback(() => {
    if (!rafRef.current) rafRef.current = requestAnimationFrame(() => drawFrameRef.current());
  }, []);
  scheduleDrawRef.current = scheduleDraw;

  const animateToCam = useCallback((to: Cam, dur = 280) => {
    wheelTargetRef.current = null;
    const duration = prefersReducedMotion() ? 0 : dur;
    if (duration <= 0) {
      camAnimRef.current = null;
      camRef.current = to;
    } else {
      camAnimRef.current = { from: { ...camRef.current }, to, start: 0, dur: duration };
    }
    scheduleDraw();
  }, [scheduleDraw]);

  const drawMacroLayer = useCallback(
    (
      ctx: CanvasRenderingContext2D,
      data: MacroClusterData,
      cam: Cam,
      layerAlpha: number,
      tTheme: ThemeMode,
      hovKey: string | null,
      scaleMul = 1,
      pivotScreen?: { sx: number; sy: number },
    ) => {
      if (layerAlpha <= 0.015) return;
      const isLight = tTheme === "light";
      const edgeOut = isLight ? "#2F7D6D" : "#4FA893";
      const edgeIn = isLight ? "#4A6B82" : "#7EA6C2";
      const baseEdge = isLight ? "rgba(29,35,43,0.34)" : "rgba(238,241,245,0.28)";
      const hairline = isLight ? "rgba(29,35,43,0.12)" : "rgba(238,241,245,0.11)";
      const trackBg = isLight ? "rgba(29,35,43,0.08)" : "rgba(238,241,245,0.08)";
      const text1 = isLight ? "#1D232B" : "#EEF1F5";
      const text2 = isLight ? "#586270" : "#A6B0BE";
      const text3 = isLight ? "#647080" : "#8D98A8";
      const drawText = layerAlpha >= 0.16 && data.cardH * cam.scale * scaleMul >= 14;
      const incidentSet = hovKey ? data.incidentByKey.get(hovKey) : undefined;

      ctx.save();
      if (pivotScreen && Math.abs(scaleMul - 1) > 0.001) {
        ctx.translate(pivotScreen.sx, pivotScreen.sy);
        ctx.scale(scaleMul, scaleMul);
        ctx.translate(-pivotScreen.sx, -pivotScreen.sy);
      }
      ctx.translate(cam.x, cam.y);
      ctx.scale(cam.scale, cam.scale);

      // Column headers
      ctx.globalAlpha = layerAlpha;
      ctx.lineWidth = 1;
      ctx.strokeStyle = hairline;
      ctx.beginPath();
      for (const h of data.headers) {
        ctx.moveTo(h.x, h.y + 13);
        ctx.lineTo(h.x + data.cardW, h.y + 13);
      }
      ctx.stroke();
      for (const h of data.headers) {
        ctx.fillStyle = layerColor(h.layer, tTheme);
        ctx.beginPath();
        ctx.arc(h.x + 4.5, h.y, 3.5, 0, Math.PI * 2);
        ctx.fill();
      }
      if (drawText) {
        ctx.textBaseline = "middle";
        ctx.font = `600 ${data.isPortrait ? 11.5 : 12.5}px ${SANS_FONT}`;
        ctx.textAlign = "left";
        ctx.fillStyle = text1;
        for (const h of data.headers) ctx.fillText(h.label, h.x + 14, h.y);
        ctx.font = `500 ${data.isPortrait ? 10.5 : 11}px ${MONO_FONT}`;
        ctx.textAlign = "right";
        ctx.fillStyle = text3;
        for (const h of data.headers) ctx.fillText(h.countText, h.x + data.cardW, h.y);
      }

      // Edges: batch resting edges into one single stroke pass
      if (!data.isPortrait) {
        const restingAlpha = layerAlpha * (hovKey ? 0.08 : 0.24);
        if (restingAlpha > 0.02) {
          ctx.globalAlpha = restingAlpha;
          ctx.strokeStyle = baseEdge;
          ctx.lineWidth = 1.05 / Math.max(0.55, Math.min(1.2, cam.scale));
          ctx.beginPath();
          for (const e of data.edges) {
            if (hovKey && (e.from.key === hovKey || e.to.key === hovKey)) continue;
            const arcLift = Math.abs(e.to.x - e.from.x) > 300 ? (e.from.cy < data.height * 0.5 ? -32 : 32) : 0;
            traceEdgeCurve(ctx, e.from.x, e.from.y, data.cardW, data.cardH, e.to.x, e.to.y, data.cardW, data.cardH, 26, arcLift);
          }
          ctx.stroke();
        }
        if (hovKey) {
          const directAlpha = layerAlpha * 0.9;
          ctx.lineWidth = 1.8 / Math.max(0.55, Math.min(1.2, cam.scale));
          for (const e of data.edges) {
            const isOut = e.from.key === hovKey;
            const isIn = e.to.key === hovKey;
            if (!isOut && !isIn) continue;
            const col = isOut ? edgeOut : edgeIn;
            const arcLift = Math.abs(e.to.x - e.from.x) > 300 ? (e.from.cy < data.height * 0.5 ? -32 : 32) : 0;
            ctx.globalAlpha = directAlpha;
            ctx.strokeStyle = col;
            ctx.beginPath();
            const end = traceEdgeCurve(ctx, e.from.x, e.from.y, data.cardW, data.cardH, e.to.x, e.to.y, data.cardW, data.cardH, 26, arcLift);
            ctx.stroke();
            drawZoomAwareArrow(ctx, end.x2, end.y2, Math.atan2(end.y2 - end.cpy2, end.x2 - end.cpx2), cam.scale, col, directAlpha);
          }
        }
      }

      // Macro cards (ZERO shadowBlur, save/restore only for single hovered halo)
      const labelFont = `600 ${data.isPortrait ? 11.5 : 12}px ${MONO_FONT}`;
      const metaFont = `400 ${data.isPortrait ? 10 : 11}px ${MONO_FONT}`;
      const bw = data.cardW - 28;
      ctx.textAlign = "left";
      ctx.textBaseline = "middle";

      for (const c of data.clusters) {
        const isHov = hovKey === c.key;
        const a = layerAlpha * (!incidentSet || incidentSet.has(c.key) ? 1 : 0.34);
        const lc = layerColor(c.layer, tTheme);
        if (isHov) {
          ctx.fillStyle = lc;
          ctx.globalAlpha = a * (isLight ? 0.07 : 0.11);
          rrect(ctx, c.x - 6, c.y - 6, data.cardW + 12, data.cardH + 12, 12);
          ctx.fill();
          ctx.globalAlpha = a * (isLight ? 0.14 : 0.2);
          rrect(ctx, c.x - 3, c.y - 3, data.cardW + 6, data.cardH + 6, 9);
          ctx.fill();
        }
        ctx.globalAlpha = a;
        rrect(ctx, c.x, c.y, data.cardW, data.cardH, 7);
        ctx.fillStyle = layerWashFill(c.layer, tTheme, isHov);
        ctx.fill();
        ctx.strokeStyle = hexAlpha(lc, isHov ? 0.9 : 0.34);
        ctx.lineWidth = isHov ? 1.5 : 1;
        ctx.stroke();

        ctx.fillStyle = lc;
        ctx.beginPath();
        ctx.arc(c.x + 14, c.y + (data.isPortrait ? 17 : 19), 3.3, 0, Math.PI * 2);
        ctx.fill();

        if (drawText) {
          ctx.fillStyle = text1;
          ctx.font = labelFont;
          ctx.fillText(data.isPortrait ? c.displayLabelPortrait : c.displayLabelDesktop, c.x + 24, c.y + (data.isPortrait ? 17.5 : 19.5));
          ctx.fillStyle = text2;
          ctx.font = metaFont;
          ctx.fillText(c.metaLine, c.x + 14, c.y + (data.isPortrait ? 34 : 38));
        }

        ctx.fillStyle = trackBg;
        ctx.fillRect(c.x + 14, c.y + data.cardH - 8, bw, 2);
        ctx.fillStyle = hexAlpha(lc, isHov ? 0.95 : 0.68);
        ctx.fillRect(c.x + 14, c.y + data.cardH - 8, bw * c.densityRatio, 2);
      }
      ctx.restore();
    },
    [],
  );

  const drawMicroLayer = useCallback(
    (
      ctx: CanvasRenderingContext2D,
      snap: MicroLayoutSnapshot,
      edges: EdgeItem[],
      adj: Map<string, MicroAdj>,
      cam: Cam,
      layerAlpha: number,
      edgeAlphaMul: number,
      tTheme: ThemeMode,
      selectedId: string | null,
      hovId: string | null,
      searchIds: Set<string> | null,
      cone: Set<string> | null,
      vw: number,
      vh: number,
      scaleMul = 1,
      pivotScreen?: { sx: number; sy: number },
    ) => {
      if (layerAlpha <= 0.015) return;
      const isLight = tTheme === "light";
      const edgeOut = isLight ? "#2F7D6D" : "#4FA893";
      const edgeIn = isLight ? "#4A6B82" : "#7EA6C2";
      const baseEdge = isLight ? "rgba(29,35,43,0.34)" : "rgba(238,241,245,0.28)";
      const hairline = isLight ? "rgba(29,35,43,0.12)" : "rgba(238,241,245,0.11)";
      const trackBg = isLight ? "rgba(29,35,43,0.08)" : "rgba(238,241,245,0.08)";
      const text1 = isLight ? "#1D232B" : "#EEF1F5";
      const text2 = isLight ? "#586270" : "#A6B0BE";
      const text3 = isLight ? "#647080" : "#8D98A8";
      const activeId = hovId || selectedId;
      const effScale = cam.scale * scaleMul;

      // Effective screen-to-world bounds for frustum culling (ALWAYS enabled, including during transitions!)
      let tx = cam.x;
      let ty = cam.y;
      if (pivotScreen && Math.abs(scaleMul - 1) > 0.001) {
        tx = pivotScreen.sx + (cam.x - pivotScreen.sx) * scaleMul;
        ty = pivotScreen.sy + (cam.y - pivotScreen.sy) * scaleMul;
      }
      const padW = 110 / Math.max(0.12, effScale);
      const vMinX = -tx / effScale - padW;
      const vMaxX = (vw - tx) / effScale + padW;
      const vMinY = -ty / effScale - padW;
      const vMaxY = (vh - ty) / effScale + padW;

      const drawText = layerAlpha >= 0.16 && MICRO_H * effScale >= 12;
      const compact = effScale < 0.62;
      const hovAdj = hovId ? adj.get(hovId) : undefined;
      const activeAdj = activeId ? adj.get(activeId) : undefined;

      ctx.save();
      ctx.translate(tx, ty);
      ctx.scale(effScale, effScale);

      // Column headers
      ctx.globalAlpha = layerAlpha;
      ctx.strokeStyle = hairline;
      ctx.lineWidth = 1;
      ctx.beginPath();
      for (const h of snap.headers) {
        if (h.x + MICRO_W < vMinX || h.x > vMaxX) continue;
        ctx.moveTo(h.x, 31);
        ctx.lineTo(h.x + MICRO_W, 31);
      }
      ctx.stroke();
      for (const h of snap.headers) {
        if (h.x + MICRO_W < vMinX || h.x > vMaxX) continue;
        ctx.fillStyle = layerColor(h.layer, tTheme);
        ctx.beginPath();
        ctx.arc(h.x + 4.5, 18, 3.5, 0, Math.PI * 2);
        ctx.fill();
      }
      if (drawText) {
        ctx.textBaseline = "middle";
        ctx.font = `600 12.5px ${SANS_FONT}`;
        ctx.textAlign = "left";
        ctx.fillStyle = text1;
        for (const h of snap.headers) {
          if (h.x + MICRO_W < vMinX || h.x > vMaxX) continue;
          ctx.fillText(h.label, h.x + 14, 18);
        }
        ctx.font = `500 11px ${MONO_FONT}`;
        ctx.textAlign = "right";
        ctx.fillStyle = text3;
        for (const h of snap.headers) {
          if (h.x + MICRO_W < vMinX || h.x > vMaxX) continue;
          ctx.fillText(h.countText, h.x + MICRO_W, 18);
        }
      }

      // Edges: batch resting edges, then O(deg) incident edges
      if (edgeAlphaMul > 0.02) {
        if (!activeId && snap.nodesList.length <= 200) {
          const restAlpha = layerAlpha * edgeAlphaMul * (snap.nodesList.length <= 120 ? 0.34 : 0.14);
          if (restAlpha > 0.02) {
            ctx.globalAlpha = restAlpha;
            ctx.strokeStyle = baseEdge;
            ctx.lineWidth = 1.0 / Math.max(0.5, Math.min(1.2, effScale));
            ctx.beginPath();
            for (const e of edges) {
              const a = snap.positions.get(e.from);
              const b = snap.positions.get(e.to);
              if (!a || !b) continue;
              const minX = a.x < b.x ? a.x : b.x;
              const maxX = (a.x > b.x ? a.x : b.x) + MICRO_W;
              const minY = a.y < b.y ? a.y : b.y;
              const maxY = (a.y > b.y ? a.y : b.y) + MICRO_H;
              if (maxX < vMinX || minX > vMaxX || maxY < vMinY || minY > vMaxY) continue;
              traceEdgeCurve(ctx, a.x, a.y, MICRO_W, MICRO_H, b.x, b.y, MICRO_W, MICRO_H, 22);
            }
            ctx.stroke();
          }
        }
        if (activeAdj) {
          const dirAlpha = layerAlpha * edgeAlphaMul * 0.92;
          ctx.lineWidth = 1.8 / Math.max(0.5, Math.min(1.2, effScale));
          if (activeAdj.up.length > 0) {
            ctx.globalAlpha = dirAlpha;
            ctx.strokeStyle = edgeIn;
            ctx.beginPath();
            const arrows: { x2: number; y2: number; cpx2: number; cpy2: number }[] = [];
            for (const e of activeAdj.up) {
              const a = snap.positions.get(e.from);
              const b = snap.positions.get(e.to);
              if (!a || !b) continue;
              arrows.push(traceEdgeCurve(ctx, a.x, a.y, MICRO_W, MICRO_H, b.x, b.y, MICRO_W, MICRO_H, 22));
            }
            ctx.stroke();
            for (const ar of arrows) drawZoomAwareArrow(ctx, ar.x2, ar.y2, Math.atan2(ar.y2 - ar.cpy2, ar.x2 - ar.cpx2), effScale, edgeIn, dirAlpha);
          }
          if (activeAdj.down.length > 0) {
            ctx.globalAlpha = dirAlpha;
            ctx.strokeStyle = edgeOut;
            ctx.beginPath();
            const arrows: { x2: number; y2: number; cpx2: number; cpy2: number }[] = [];
            for (const e of activeAdj.down) {
              const a = snap.positions.get(e.from);
              const b = snap.positions.get(e.to);
              if (!a || !b) continue;
              arrows.push(traceEdgeCurve(ctx, a.x, a.y, MICRO_W, MICRO_H, b.x, b.y, MICRO_W, MICRO_H, 22));
            }
            ctx.stroke();
            for (const ar of arrows) drawZoomAwareArrow(ctx, ar.x2, ar.y2, Math.atan2(ar.y2 - ar.cpy2, ar.x2 - ar.cpx2), effScale, edgeOut, dirAlpha);
          }
        }
      }

      // Module cards (ZERO shadowBlur, ZERO per-card save/restore, ALWAYS frustum culled!)
      const titleFont = `600 ${compact ? 13.5 : 11.5}px ${MONO_FONT}`;
      const metaFont = `400 10.5px ${MONO_FONT}`;
      ctx.textAlign = "left";
      ctx.textBaseline = "middle";

      for (const mn of snap.nodesList) {
        if (mn.x + MICRO_W < vMinX || mn.x > vMaxX || mn.y + MICRO_H < vMinY || mn.y > vMaxY) continue;
        const id = mn.mod.id;
        const isSel = selectedId === id || hovId === id;
        const inCone = !cone || cone.has(id);
        const inSearch = !searchIds || searchIds.has(id);
        const inHov = !hovAdj || hovAdj.neighbors.has(id);
        const a = layerAlpha * (isSel ? 1 : inCone && inSearch && inHov ? 1 : 0.36);
        const lc = layerColor(mn.layer, tTheme);

        if (isSel) {
          ctx.fillStyle = lc;
          ctx.globalAlpha = a * (isLight ? 0.075 : 0.11);
          rrect(ctx, mn.x - 6, mn.y - 6, MICRO_W + 12, MICRO_H + 12, 12);
          ctx.fill();
          ctx.globalAlpha = a * (isLight ? 0.15 : 0.21);
          rrect(ctx, mn.x - 3, mn.y - 3, MICRO_W + 6, MICRO_H + 6, 9);
          ctx.fill();
        }
        ctx.globalAlpha = a;
        rrect(ctx, mn.x, mn.y, MICRO_W, MICRO_H, 7);
        ctx.fillStyle = layerWashFill(mn.layer, tTheme, isSel);
        ctx.fill();
        ctx.strokeStyle = hexAlpha(lc, isSel ? 0.92 : 0.34);
        ctx.lineWidth = isSel ? 1.5 : 1;
        ctx.stroke();

        ctx.fillStyle = lc;
        ctx.beginPath();
        ctx.arc(mn.x + 14, mn.y + (compact ? 26 : 18), compact ? 4 : 3.2, 0, Math.PI * 2);
        ctx.fill();

        if (drawText) {
          ctx.fillStyle = text1;
          ctx.font = titleFont;
          ctx.fillText(compact ? mn.compactLabel : mn.fullLabel, mn.x + 25, mn.y + (compact ? 26.5 : 18.5));
          if (!compact) {
            ctx.fillStyle = text2;
            ctx.font = metaFont;
            ctx.fillText(mn.metaLine, mn.x + 14, mn.y + 36);
            ctx.fillStyle = trackBg;
            ctx.fillRect(mn.x + 14, mn.y + 45, 208, 2);
            ctx.fillStyle = hexAlpha(lc, isSel ? 0.92 : 0.62);
            ctx.fillRect(mn.x + 14, mn.y + 45, 208 * mn.densityRatio, 2);
          }
        }
      }
      ctx.restore();
    },
    [],
  );

  const drawFrame = useCallback(() => {
    rafRef.current = 0;
    const ctx = canvasRef.current?.getContext("2d");
    const { w, h, dpr } = sizeRef.current;
    if (!ctx || w <= 0 || h <= 0) return;

    const now = performance.now();
    const dt = lastFrameTimeRef.current > 0 ? Math.min(50, Math.max(4, now - lastFrameTimeRef.current)) : 16.6;
    lastFrameTimeRef.current = now;
    let keepAnimating = false;

    // 1. Frame-rate-independent exponential wheel damping
    const wt = wheelTargetRef.current;
    if (wt) {
      const k = 1 - Math.exp(-dt / WHEEL_TAU_MS);
      const cur = camRef.current;
      const nx = cur.x + (wt.x - cur.x) * k;
      const ny = cur.y + (wt.y - cur.y) * k;
      const ns = cur.scale + (wt.scale - cur.scale) * k;
      if (Math.abs(wt.x - nx) < 0.25 && Math.abs(wt.y - ny) < 0.25 && Math.abs(wt.scale - ns) < 0.0005) {
        camRef.current = wt;
        wheelTargetRef.current = null;
      } else {
        camRef.current = { x: nx, y: ny, scale: ns };
        keepAnimating = true;
      }
    }

    // 2. Discrete easeOutCubic camera animation (stamped on first rAF frame!)
    const camAnim = camAnimRef.current;
    if (camAnim) {
      if (camAnim.start === 0) camAnim.start = now;
      const t = camAnim.dur <= 0 ? 1 : Math.min(1, (now - camAnim.start) / camAnim.dur);
      const e = easeOutCubic(t);
      camRef.current = {
        x: camAnim.from.x + (camAnim.to.x - camAnim.from.x) * e,
        y: camAnim.from.y + (camAnim.to.y - camAnim.from.y) * e,
        scale: camAnim.from.scale + (camAnim.to.scale - camAnim.from.scale) * e,
      };
      if (t >= 1) camAnimRef.current = null;
      else keepAnimating = true;
    }

    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, w, h);

    const st = stateRef.current;
    const trans = transRef.current;

    if (trans) {
      if (trans.start === 0) trans.start = now;
      const rawT = trans.dur <= 0 ? 1 : Math.min(1, (now - trans.start) / trans.dur);
      const e = easeOutCubic(rawT);

      if (trans.kind === "enter") {
        // Pure affine optical cross-zoom: L1 expands out, L2 zooms gently into focus (zero layout thrash!)
        const macroAlpha = Math.pow(1 - e, 1.8);
        const microAlpha = smoothstep(0.08, 0.78, e);
        const edgeFade = smoothstep(0.28, 1.0, e);
        drawMacroLayer(ctx, trans.macroSnap, trans.macroCam, macroAlpha, st.theme, trans.clusterKey, 1 + e * 0.34, trans.pivotScreen);
        drawMicroLayer(
          ctx, trans.microSnap, trans.microEdges, trans.microAdj, trans.microCam,
          microAlpha, edgeFade, st.theme, st.selectedModId, hoveredRef.current.modId,
          st.searchMatchedIds, st.coneIds, w, h, 0.78 + e * 0.22, trans.pivotScreen,
        );
      } else {
        // Pure affine optical zoom-out: L2 pulls back, L1 settles cleanly into frame
        const microAlpha = Math.pow(1 - e, 1.6);
        const edgeFade = Math.max(0, 1 - e * 1.9);
        const macroAlpha = smoothstep(0.12, 0.85, e);
        drawMicroLayer(
          ctx, trans.microSnap, trans.microEdges, trans.microAdj, trans.microCam,
          microAlpha, edgeFade, st.theme, null, null, null, null, w, h, 1 - e * 0.24, trans.pivotScreen,
        );
        drawMacroLayer(ctx, trans.macroSnap, trans.macroCam, macroAlpha, st.theme, null, 1.28 - e * 0.28, trans.pivotScreen);
      }

      if (rawT >= 1) {
        camRef.current = trans.kind === "enter" ? trans.microCam : trans.macroCam;
        transRef.current = null;
      } else {
        keepAnimating = true;
      }
    } else if (st.showMacroClusters && st.macroClusterData) {
      drawMacroLayer(ctx, st.macroClusterData, camRef.current, 1, st.theme, hoveredRef.current.macroKey);
    } else {
      drawMicroLayer(
        ctx, st.microSnap, st.renderedMicroEdges, st.microAdj, camRef.current,
        1, 1, st.theme, st.selectedModId, hoveredRef.current.modId, st.searchMatchedIds, st.coneIds, w, h,
      );
    }

    if (keepAnimating) scheduleDraw();
    else lastFrameTimeRef.current = 0;
  }, [drawMacroLayer, drawMicroLayer, scheduleDraw]);
  drawFrameRef.current = drawFrame;

  const triggerDrillIntoCluster = useCallback(
    (cluster: MacroCluster | null) => {
      const mData = stateRef.current.macroClusterData;
      if (!mData) return;
      const { w, h } = sizeRef.current;
      const macroCam = { ...camRef.current };
      const pivotScreen = cluster
        ? { sx: macroCam.x + cluster.cx * macroCam.scale, sy: macroCam.y + cluster.cy * macroCam.scale }
        : { sx: w * 0.5, sy: h * 0.5 };
      const targetMods = cluster
        ? stateRef.current.visibleModules.filter(m => cluster.modIds.includes(m.id))
        : stateRef.current.visibleModules;
      const targetSnap = cluster ? computeMicroLayout(targetMods) : stateRef.current.fullMicroSnap;
      const targetEdges = cluster && targetMods.length <= 120
        ? sampleImportEdges(buildModuleImportEdges(targetMods), null, 180, 150)
        : stateRef.current.renderedMicroEdges;
      const targetAdj = cluster ? buildMicroAdjacency(targetEdges) : stateRef.current.microAdj;
      const microCam = computeMicroFitCam(targetSnap, w, h, !cluster);
      wheelTargetRef.current = null;
      camAnimRef.current = null;
      camRef.current = microCam;
      transRef.current = {
        kind: "enter",
        start: 0, // stamped cleanly on first rAF frame!
        dur: prefersReducedMotion() ? 0 : ENTER_DUR_MS,
        clusterKey: cluster?.key || null,
        pivotScreen,
        macroCam,
        microCam,
        macroSnap: mData,
        microSnap: targetSnap,
        microEdges: targetEdges,
        microAdj: targetAdj,
      };
      hoveredRef.current = { macroKey: null, modId: null };
      lastSemanticSwitchRef.current = performance.now();
      if (cluster) setFocusedCluster({ key: cluster.key, label: cluster.label, modIds: new Set(cluster.modIds) });
      setForceMacro(false);
      onSelectModId(null);
      scheduleDraw();
    },
    [onSelectModId, scheduleDraw],
  );

  const triggerDrillOutToMacro = useCallback(() => {
    const mData = stateRef.current.macroClusterData;
    if (!mData) return;
    const { w, h } = sizeRef.current;
    const macroCam = computeMacroFitCam(mData, w, h);
    const originCluster = stateRef.current.focusedCluster?.key ? mData.byKey.get(stateRef.current.focusedCluster.key) : undefined;
    const pivotScreen = originCluster
      ? { sx: macroCam.x + originCluster.cx * macroCam.scale, sy: macroCam.y + originCluster.cy * macroCam.scale }
      : { sx: w * 0.5, sy: h * 0.5 };
    wheelTargetRef.current = null;
    camAnimRef.current = null;
    transRef.current = {
      kind: "exit",
      start: 0, // stamped cleanly on first rAF frame!
      dur: prefersReducedMotion() ? 0 : EXIT_DUR_MS,
      clusterKey: stateRef.current.focusedCluster?.key || null,
      pivotScreen,
      macroCam,
      microCam: { ...camRef.current },
      macroSnap: mData,
      microSnap: stateRef.current.microSnap,
      microEdges: stateRef.current.renderedMicroEdges,
      microAdj: stateRef.current.microAdj,
    };
    camRef.current = macroCam;
    hoveredRef.current = { macroKey: null, modId: null };
    lastSemanticSwitchRef.current = performance.now();
    setFocusedCluster(null);
    setForceMacro(true);
    onSelectModId(null);
    scheduleDraw();
  }, [onSelectModId, scheduleDraw]);

  const fitKey = `${projectId}:${layerFilter}:${focusedCluster?.key || ""}:${showMacroClusters ? "M" : "m"}:${wrapSize.w > 680 ? "D" : "P"}`;
  const prevFitKeyRef = useRef("");
  useEffect(() => {
    const isInitial = !prevFitKeyRef.current;
    if (prevFitKeyRef.current === fitKey) return;
    prevFitKeyRef.current = fitKey;
    if (transRef.current) return;
    const { w, h } = sizeRef.current;
    if (showMacroClusters && macroClusterData) {
      animateToCam(computeMacroFitCam(macroClusterData, w, h), isInitial ? 0 : 260);
    } else if (searchMatchedIds && matchedLayoutItems.length > 0) {
      const { minX, maxX, minY, maxY } = computeBounds2D(matchedLayoutItems, MICRO_W, MICRO_H);
      const fitScale = Math.min(1.02, Math.min((w - 72) / Math.max(MICRO_W, maxX - minX), (h - 96) / Math.max(120, maxY - minY)));
      if (fitScale >= 0.48) {
        animateToCam(computeMicroFitCam(computeMicroLayout(matchedLayoutItems.map(i => i.mod)), w, h), isInitial ? 0 : 260);
      } else {
        const it = matchedLayoutItems[0]!;
        animateToCam({ scale: 0.78, x: w * 0.5 - (it.x + MICRO_W * 0.5) * 0.78, y: h * 0.5 - (it.y + MICRO_H * 0.5) * 0.78 }, isInitial ? 0 : 280);
      }
    } else {
      animateToCam(computeMicroFitCam(microSnap, w, h, !focusedCluster), 0);
    }
  }, [fitKey, showMacroClusters, macroClusterData, microSnap, focusedCluster, searchMatchedIds, matchedLayoutItems, animateToCam]);

  useEffect(() => { scheduleDraw(); }, [theme, selectedModId, coneIds, renderedMicroEdges, searchMatchedIds, scheduleDraw]);
  useEffect(() => () => { if (rafRef.current) cancelAnimationFrame(rafRef.current); }, []);

  const hitTest = useCallback((clientX: number, clientY: number): { macro?: MacroCluster; mod?: MicroNode } => {
    const el = wrapRef.current;
    if (!el || transRef.current) return {};
    const r = el.getBoundingClientRect();
    const sx = clientX - r.left, sy = clientY - r.top;
    const cam = camRef.current;
    const wx = (sx - cam.x) / cam.scale, wy = (sy - cam.y) / cam.scale;
    const st = stateRef.current;
    if (st.showMacroClusters && st.macroClusterData) {
      for (let i = st.macroClusterData.clusters.length - 1; i >= 0; i--) {
        const c = st.macroClusterData.clusters[i]!;
        if (wx >= c.x && wx <= c.x + st.macroClusterData.cardW && wy >= c.y && wy <= c.y + st.macroClusterData.cardH) {
          return { macro: c };
        }
      }
      return {};
    }
    const list = st.microSnap.nodesList;
    for (let i = list.length - 1; i >= 0; i--) {
      const m = list[i]!;
      if (wx >= m.x && wx <= m.x + MICRO_W && wy >= m.y && wy <= m.y + MICRO_H) return { mod: m };
    }
    return {};
  }, []);

  useEffect(() => {
    const el = wrapRef.current;
    if (!el) return;
    const tracker = new MultiTouchTracker();
    const drag = { active: false, captured: false, pointerId: -1, sx: 0, sy: 0, px: 0, py: 0, moved: false };
    const clear = () => { tracker.clear(); drag.active = false; drag.captured = false; };

    const onDown = (e: PointerEvent) => {
      if ((e.target as HTMLElement | null)?.closest("button")) return;
      if (e.pointerType === "touch") e.preventDefault();
      camAnimRef.current = null;
      wheelTargetRef.current = null;
      tracker.set(e.pointerId, e.clientX, e.clientY);
      if (tracker.size >= 2) {
        tracker.hadMultiTouch = true; drag.active = false; drag.moved = true; tracker.resetPinchAnchor(); return;
      }
      tracker.hadMultiTouch = false;
      Object.assign(drag, { active: true, captured: false, pointerId: e.pointerId, sx: e.clientX, sy: e.clientY, px: camRef.current.x, py: camRef.current.y, moved: false });
    };
    const onMove = (e: PointerEvent) => {
      if (tracker.has(e.pointerId)) tracker.set(e.pointerId, e.clientX, e.clientY);
      if (tracker.size >= 2) {
        const step = tracker.stepPinch();
        if (step && step.prevDist >= 10 && step.curDist >= 10) {
          camAnimRef.current = null;
          wheelTargetRef.current = null;
          const r = el.getBoundingClientRect();
          camRef.current = computeZoomAround(camRef.current, step.curMidX - r.left, step.curMidY - r.top, clampPinchRatio(step.curDist / step.prevDist), MIN_SCALE, MAX_SCALE, step.mdx, step.mdy);
          scheduleDraw();
        }
        return;
      }
      if (drag.active && drag.pointerId === e.pointerId && !tracker.hadMultiTouch) {
        const dx = e.clientX - drag.sx, dy = e.clientY - drag.sy;
        if (!drag.moved && Math.hypot(dx, dy) <= 4) return;
        if (!drag.captured && e.pointerType !== "touch") {
          try { el.setPointerCapture(e.pointerId); drag.captured = true; } catch { /* ignore */ }
        }
        drag.moved = true;
        camRef.current = { ...camRef.current, x: drag.px + dx, y: drag.py + dy };
        el.style.cursor = "grabbing";
        scheduleDraw();
        return;
      }
      if (e.pointerType !== "touch") {
        const hit = hitTest(e.clientX, e.clientY);
        const nextMacro = hit.macro?.key || null;
        const nextMod = hit.mod?.mod.id || null;
        el.style.cursor = nextMacro || nextMod ? "pointer" : "grab";
        if (hoveredRef.current.macroKey !== nextMacro || hoveredRef.current.modId !== nextMod) {
          hoveredRef.current = { macroKey: nextMacro, modId: nextMod };
          scheduleDraw();
        }
      }
    };
    const onUp = (e: PointerEvent) => {
      const wasDrag = drag.active && drag.pointerId === e.pointerId;
      const moved = drag.moved;
      tracker.delete(e.pointerId);
      if (drag.captured && el.hasPointerCapture(e.pointerId)) {
        try { el.releasePointerCapture(e.pointerId); } catch { /* ignore */ }
      }
      if (tracker.size >= 2) { tracker.resetPinchAnchor(); return; }
      const hadMulti = tracker.hadMultiTouch;
      drag.active = false; drag.captured = false; tracker.prevDist = 0;
      if (tracker.size === 0) tracker.hadMultiTouch = false;
      el.style.cursor = hoveredRef.current.macroKey || hoveredRef.current.modId ? "pointer" : "grab";
      if (wasDrag && !moved && !hadMulti && !(e.target as HTMLElement | null)?.closest("button")) {
        const hit = hitTest(e.clientX, e.clientY);
        if (hit.macro) {
          triggerDrillIntoCluster(hit.macro);
        } else if (hit.mod) {
          if (doubleTapRef.current(hit.mod.mod.id)) onOpenReader(hit.mod.mod.id);
          else onSelectModId(hit.mod.mod.id);
        }
      }
    };
    const onLeave = () => {
      if (hoveredRef.current.macroKey || hoveredRef.current.modId) {
        hoveredRef.current = { macroKey: null, modId: null };
        scheduleDraw();
      }
    };
    const cleanupTouch = bindTouchAndWindowReset(el, {
      blockAuxAndContextMenu: true,
      onWheel: (e: WheelEvent) => {
        e.preventDefault();
        e.stopPropagation();
        if (transRef.current) return;
        camAnimRef.current = null;
        const r = el.getBoundingClientRect();
        const mx = e.clientX - r.left, my = e.clientY - r.top;
        const factor = Math.exp(-Math.max(-180, Math.min(180, e.deltaY)) * 0.0016);
        const base = wheelTargetRef.current || camRef.current;
        const next = computeZoomAround(base, mx, my, factor, MIN_SCALE, MAX_SCALE);

        const now = performance.now();
        const st = stateRef.current;
        if (now - lastSemanticSwitchRef.current > 460 && st.macroClusterData && !st.searchMatchedIds) {
          const macroFit = computeMacroFitCam(st.macroClusterData, sizeRef.current.w, sizeRef.current.h).scale;
          if (st.showMacroClusters && factor > 1 && next.scale > macroFit * 1.72) {
            const hit = hitTest(e.clientX, e.clientY);
            triggerDrillIntoCluster(hit.macro || null);
            return;
          }
          if (!st.showMacroClusters && !st.focusedCluster && factor < 1 && next.scale < 0.22) {
            triggerDrillOutToMacro();
            return;
          }
        }
        wheelTargetRef.current = next;
        if (prefersReducedMotion()) {
          camRef.current = next;
          wheelTargetRef.current = null;
        }
        scheduleDraw();
      },
      onWindowPointerEnd: (e: PointerEvent) => {
        if (!tracker.delete(e.pointerId)) return;
        if (tracker.size >= 2) tracker.resetPinchAnchor();
        else if (tracker.size === 0) clear();
      },
      onReset: clear,
    });

    el.addEventListener("pointerdown", onDown);
    el.addEventListener("pointermove", onMove);
    el.addEventListener("pointerup", onUp);
    el.addEventListener("pointercancel", onUp);
    el.addEventListener("lostpointercapture", onUp);
    el.addEventListener("pointerleave", onLeave);
    return () => {
      cleanupTouch();
      el.removeEventListener("pointerdown", onDown);
      el.removeEventListener("pointermove", onMove);
      el.removeEventListener("pointerup", onUp);
      el.removeEventListener("pointercancel", onUp);
      el.removeEventListener("lostpointercapture", onUp);
      el.removeEventListener("pointerleave", onLeave);
    };
  }, [hitTest, onOpenReader, onSelectModId, scheduleDraw, triggerDrillIntoCluster, triggerDrillOutToMacro]);

  const zoomBy = useCallback((factor: number) => {
    if (showMacroClusters && factor > 1 && macroClusterData) {
      triggerDrillIntoCluster(null);
      return;
    }
    const { w, h } = sizeRef.current;
    const base = wheelTargetRef.current || camAnimRef.current?.to || camRef.current;
    animateToCam(computeZoomAround(base, w * 0.5, h * 0.5, factor, MIN_SCALE, MAX_SCALE), 200);
  }, [animateToCam, macroClusterData, showMacroClusters, triggerDrillIntoCluster]);

  const fitToGraph = useCallback(() => {
    const { w, h } = sizeRef.current;
    if (focusedCluster) {
      animateToCam(computeMicroFitCam(microSnap, w, h, false), 280);
    } else if (macroClusterData && !searchMatchedIds && !showMacroClusters) {
      triggerDrillOutToMacro();
    } else if (showMacroClusters && macroClusterData) {
      animateToCam(computeMacroFitCam(macroClusterData, w, h), 280);
    } else {
      animateToCam(computeMicroFitCam(microSnap, w, h, true), 280);
    }
  }, [animateToCam, focusedCluster, macroClusterData, microSnap, searchMatchedIds, showMacroClusters, triggerDrillOutToMacro]);

  const focusMatchedModules = useCallback(() => {
    if (!matchedLayoutItems.length) return;
    const target = matchedLayoutItems[matchStepIdx % matchedLayoutItems.length]!;
    const { w, h } = sizeRef.current;
    const scale = 0.84;
    animateToCam({ scale, x: w * 0.5 - (target.x + MICRO_W * 0.5) * scale, y: h * 0.5 - (target.y + MICRO_H * 0.5) * scale }, 260);
    onSelectModId(target.mod.id);
    if (matchedLayoutItems.length > 1) setMatchStepIdx(i => (i + 1) % matchedLayoutItems.length);
  }, [animateToCam, matchedLayoutItems, matchStepIdx, onSelectModId]);

  return (
    <div className="la-graph-wrap">
      <div className="la-filter-strip">
        <div className="la-filter-left">
          <LeanLayerFilterTabs
            theme={theme}
            value={layerFilter}
            onChange={setLayerFilter}
            layerCounts={layerCounts}
            hasDocsLayer={hasDocsLayer}
            hideCounts={modules.length === 0 && loading}
          />
          {searchMatchedIds && (
            <span className="la-match-chip mono">
              <span>
                {searchQuery.trim() ? `“${searchQuery.trim()}” · ` : ""}匹配 {matchedLayoutItems.length.toLocaleString()}
              </span>
              {onClearSearch && (
                <button type="button" aria-label="清除搜索筛选" title="清除搜索筛选" onClick={onClearSearch}>
                  ×
                </button>
              )}
            </span>
          )}
        </div>
        <div className="la-filter-right">
          {focusedCluster && (
            <>
              <button type="button" className="la-inline-link" onClick={triggerDrillOutToMacro}>
                ← 返回宏观聚类
              </button>
              <span className="la-match-chip mono">
                {focusedCluster.label} · {activeModules.length.toLocaleString()}
              </span>
            </>
          )}
          {searchMatchedIds && matchedLayoutItems.length > 0 && (
            <button type="button" className="la-inline-link" onClick={focusMatchedModules}>
              {matchedLayoutItems.length > 1
                ? `聚焦匹配 (${(matchStepIdx % matchedLayoutItems.length) + 1}/${matchedLayoutItems.length})`
                : "聚焦匹配"}
            </button>
          )}
          {selectedModId && (
            <button type="button" className="la-inline-link" onClick={() => onSelectModId(null)}>
              清除高亮
            </button>
          )}
          {macroClusterData && !focusedCluster && !searchMatchedIds && (
            <div className="la-seg" role="group" aria-label="图谱聚合粒度">
              <button
                type="button"
                aria-pressed={showMacroClusters}
                className={`la-seg-btn${showMacroClusters ? " is-active" : ""}`}
                onClick={() => { if (!showMacroClusters) triggerDrillOutToMacro(); }}
              >
                宏观聚类
              </button>
              <button
                type="button"
                aria-pressed={!showMacroClusters}
                className={`la-seg-btn${!showMacroClusters ? " is-active" : ""}`}
                onClick={() => { if (showMacroClusters) triggerDrillIntoCluster(null); }}
              >
                微观模块
              </button>
            </div>
          )}
        </div>
      </div>

      {onSwitchTreemap && (
        <div className="la-graph-mobile-hint">
          <span>小屏浏览大量模块建议使用「模块分布」视图</span>
          <button type="button" className="la-inline-link" onClick={onSwitchTreemap}>
            切换模块分布 →
          </button>
        </div>
      )}

      <div className={`la-graph-grid${detailedSelected ? " has-detail" : ""}`}>
        <div className="la-graph-stage">
          <div ref={wrapRef} className="vl-dag-canvas-wrap">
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
            <canvas ref={canvasRef} className="vl-dag-canvas" role="img" aria-label="Lean 2D 模块依赖图谱" />
          </div>
          <DagZoomControls
            fitLabel="适应画布"
            onZoomIn={() => zoomBy(1.35)}
            onZoomOut={() => zoomBy(0.74)}
            onFit={fitToGraph}
          />
        </div>

        {detailedSelected && (
          <ModuleInspectorAside
            module={detailedSelected}
            loadingDecls={loadingDecls}
            variant="spectral"
            theme={theme}
            onClose={() => onSelectModId(null)}
            onOpenReader={onOpenReader}
            onOpenCardDossier={onOpenCardDossier}
          />
        )}
      </div>
    </div>
  );
}
