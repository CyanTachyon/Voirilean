import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { DagZoomControls } from "../FormControls";
import { easeOutCubic, hexAlpha, prefersReducedMotion, smoothstep } from "../math";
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
import {
  collectDirtyHierarchyIds,
  computeLeanAtlasLayout,
  getLeanAtomicRadius,
  projectLeanAtlasCut,
  recomputeDynamicLeanBounds,
  resolveLeanHierarchyCollisions,
  type HierarchyBound,
  type LeanAtlasEdge,
  type LeanAtlasNode,
  type LeanHierarchyNode,
} from "./leanAtlasLayout";
import {
  computeBundledCurve,
  evalCubicBezier,
  evalCubicTangentAngle,
  drawZoomAwareArrow,
  placeLabelsCollisionFree,
  SpatialHashGrid,
  type LabelCandidate,
  type Point2D,
} from "./leanGraphGeometry";
import {
  buildModuleImportEdges,
  classifyModuleLayer,
  layerColor,
  LeanLayerFilterTabs,
  LeanLoadingOverlay,
  ModuleInspectorAside,
  useLayerFilterStats,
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
type AtlasLodMode = "auto" | "expanded" | "collapsed";

interface HitTarget {
  kind: "atomic" | "super" | "territory";
  id: string;
  x: number;
  y: number;
  r: number;
}

type DragSession =
  | { kind: "atomic"; id: string; startWorld: Point2D; origPos: Point2D }
  | {
      kind: "hierarchy";
      id: string;
      descendantIds: string[];
      startWorld: Point2D;
      initialPositions: Map<string, Point2D>;
    };

interface SpringNeighbor {
  restX: number;
  restY: number;
  curX: number;
  curY: number;
  vx: number;
  vy: number;
  targetX: number;
  targetY: number;
}

interface FlungMomentum {
  kind: "atomic" | "hierarchy";
  id: string;
  descendantIds?: string[];
  vx: number;
  vy: number;
}

const MIN_SCALE = 0.14;
const MAX_SCALE = 3.2;
const WHEEL_TAU_MS = 38;
const LOD_FADE_MS = 200;
const PAN_DECAY_TAU_MS = 145;
const FLING_DECAY_TAU_MS = 145;
const SPRING_STIFFNESS_DRAG = 0.00055;
const SPRING_STIFFNESS_SETTLE = 0.00038;
const SPRING_DAMP_TAU_MS = 122;
const DEPTH_EXPAND_PX: Record<number, number> = { 1: 54, 2: 80 };
const MONO_FONT = "ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace";
const SANS_FONT = 'system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif';

function atlasPalette(theme: ThemeMode) {
  const isLight = theme === "light";
  return {
    isLight,
    nodeStroke: isLight ? "#F6F7F9" : "#0C0D10",
    edgeIn: isLight ? "#4A6B82" : "#7EA6C2",
    edgeOut: isLight ? "#2F7D6D" : "#4FA893",
    edgeBase: isLight ? "rgba(29,35,43,0.28)" : "rgba(238,241,245,0.24)",
    edgeDim: isLight ? "rgba(29,35,43,0.08)" : "rgba(238,241,245,0.07)",
    labelText: isLight ? "#1D232B" : "#EEF1F5",
    labelMuted: isLight ? "#647080" : "#8D98A8",
    labelHalo: isLight ? "rgba(246,247,249,0.92)" : "rgba(12,13,16,0.88)",
    terrFillAlpha: isLight ? 0.045 : 0.052,
    terrStrokeAlpha: isLight ? 0.28 : 0.26,
    searchRing: isLight ? "#2F7D6D" : "#4FA893",
  };
}

function superNodeRadius(h: LeanHierarchyNode): number {
  const base = h.kind === "layer" ? 18 : 14;
  return Math.min(36, Math.max(16, base + Math.sqrt(Math.max(1, h.moduleCount)) * 3.1));
}

function superNodeScreenRadius(h: LeanHierarchyNode, scale: number): number {
  if (h.kind === "layer") {
    return Math.max(18, Math.min(34, superNodeRadius(h) * Math.max(0.55, Math.min(1.0, scale * 1.15))));
  }
  return Math.max(11, Math.min(20, (10 + Math.sqrt(Math.max(1, h.moduleCount)) * 1.65) * Math.max(0.75, Math.min(1.1, scale * 1.35))));
}

function computeBoundsFitCam(
  minX: number,
  maxX: number,
  minY: number,
  maxY: number,
  vw: number,
  vh: number,
  pad = 48,
  maxScale = 1.65,
): Cam {
  const bw = Math.max(120, maxX - minX);
  const bh = Math.max(120, maxY - minY);
  const scale = Math.max(MIN_SCALE, Math.min(maxScale, Math.min((vw - pad * 2) / bw, (vh - pad * 2) / bh)));
  const cx = (minX + maxX) * 0.5;
  const cy = (minY + maxY) * 0.5;
  return { scale, x: vw * 0.5 - cx * scale, y: vh * 0.5 - cy * scale };
}

function drawTextWithHalo(
  ctx: CanvasRenderingContext2D,
  text: string,
  x: number,
  y: number,
  color: string,
  halo: string,
  strokeW = 3,
): void {
  ctx.lineJoin = "round";
  ctx.lineWidth = strokeW;
  ctx.strokeStyle = halo;
  ctx.strokeText(text, x, y);
  ctx.fillStyle = color;
  ctx.fillText(text, x, y);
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
  const [lodMode, setLodMode] = useState<AtlasLodMode>("auto");
  const [drillRootId, setDrillRootId] = useState<string>("h:root");
  const [selectedHierarchyId, setSelectedHierarchyId] = useState<string | null>(null);
  const [hasDragged, setHasDragged] = useState(false);
  const [matchStepIdx, setMatchStepIdx] = useState(0);

  const wrapRef = useRef<HTMLDivElement | null>(null);
  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  const sizeRef = useRef({ w: 1200, h: 620, dpr: 1 });
  const camRef = useRef<Cam>({ x: 0, y: 0, scale: 1 });
  const camAnimRef = useRef<{ from: Cam; to: Cam; start: number; dur: number } | null>(null);
  const wheelTargetRef = useRef<Cam | null>(null);
  const lastFrameTimeRef = useRef(0);
  const rafRef = useRef(0);
  const prevWidthRef = useRef(0);

  // Live drag offsets, Obsidian momentum physics & dynamic bounds (zero React re-render during drag)
  const draggedOffsetsRef = useRef<Map<string, Point2D>>(new Map());
  const liveBoundsRef = useRef<Record<string, HierarchyBound>>({});
  const hasDraggedRef = useRef(false);
  const panInertiaRef = useRef<{ vx: number; vy: number } | null>(null);
  const nodeMomentumRef = useRef<{
    draggingAtomicId: string | null;
    flung: FlungMomentum | null;
    springs: Map<string, SpringNeighbor>;
  }>({ draggingAtomicId: null, flung: null, springs: new Map() });

  // Semantic LOD fade-in timestamps for smooth expand/collapse transitions
  const prevFrontierRef = useRef<Set<string>>(new Set());
  const lodFadeRef = useRef<Map<string, number>>(new Map());

  // Label measurement cache (avoids redundant ctx.measureText every pan/zoom frame)
  const labelWidthCacheRef = useRef<Map<string, number>>(new Map());
  // Hit-test structures rebuilt every frame
  const hitGridRef = useRef(new SpatialHashGrid<HitTarget>(56));
  const territoryHitsRef = useRef<HitTarget[]>([]);
  const hoveredRef = useRef<HitTarget | null>(null);
  const doubleTapRef = useRef(createDoubleTapDetector(340));

  const visibleModules = useMemo(
    () => (layerFilter === "all" ? modules : modules.filter((m) => classifyModuleLayer(m) === layerFilter)),
    [modules, layerFilter],
  );
  const { hasDocsLayer, layerCounts } = useLayerFilterStats(modules, searchMatchedIds);

  const layout = useMemo(() => {
    const rawEdges = buildModuleImportEdges(visibleModules);
    return computeLeanAtlasLayout(visibleModules, rawEdges, 1200, 800);
  }, [visibleModules]);

  // Adjacency index for O(deg) unbundling & directional highlight
  const adj = useMemo(() => {
    const up = new Map<string, LeanAtlasEdge[]>();
    const down = new Map<string, LeanAtlasEdge[]>();
    const neighbors = new Map<string, Set<string>>();
    const ensure = (id: string) => {
      if (!up.has(id)) up.set(id, []);
      if (!down.has(id)) down.set(id, []);
      if (!neighbors.has(id)) neighbors.set(id, new Set([id]));
    };
    for (const n of layout.nodes) ensure(n.id);
    for (const e of layout.edges) {
      ensure(e.from);
      ensure(e.to);
      down.get(e.from)!.push(e);
      up.get(e.to)!.push(e);
      neighbors.get(e.from)!.add(e.to);
      neighbors.get(e.to)!.add(e.from);
    }
    return { up, down, neighbors };
  }, [layout]);

  // Full transitive dependency cone when a module is selected
  const coneIds = useMemo(() => {
    if (!selectedModId || !layout.nodeById.has(selectedModId)) return null;
    const set = new Set<string>([selectedModId]);
    const walk = (start: string, edgeMap: Map<string, LeanAtlasEdge[]>, key: "from" | "to") => {
      const q = [start];
      let head = 0;
      while (head < q.length) {
        const cur = q[head++]!;
        for (const e of edgeMap.get(cur) || []) {
          const nxt = e[key];
          if (!set.has(nxt)) {
            set.add(nxt);
            q.push(nxt);
          }
        }
      }
    };
    walk(selectedModId, adj.up, "from");
    walk(selectedModId, adj.down, "to");
    return set;
  }, [selectedModId, layout, adj]);

  const matchedIdsList = useMemo(() => {
    if (!searchMatchedIds) return [];
    const out: string[] = [];
    for (const n of layout.nodes) {
      if (searchMatchedIds.has(n.id)) out.push(n.id);
    }
    return out;
  }, [searchMatchedIds, layout]);

  const drillTrail = useMemo(() => {
    const trail: LeanHierarchyNode[] = [];
    let cur: LeanHierarchyNode | undefined = layout.hierarchy[drillRootId];
    while (cur) {
      trail.unshift(cur);
      cur = cur.parentId ? layout.hierarchy[cur.parentId] : undefined;
    }
    return trail;
  }, [layout, drillRootId]);

  const stateRef = useRef({
    theme,
    layout,
    adj,
    lodMode,
    drillRootId,
    selectedModId,
    selectedHierarchyId,
    searchMatchedIds,
    coneIds,
  });
  stateRef.current = {
    theme,
    layout,
    adj,
    lodMode,
    drillRootId,
    selectedModId,
    selectedHierarchyId,
    searchMatchedIds,
    coneIds,
  };

  const drawFrameRef = useRef<() => void>(() => {});
  const scheduleDraw = useCallback(() => {
    if (!rafRef.current) rafRef.current = requestAnimationFrame(() => drawFrameRef.current());
  }, []);

  const animateToCam = useCallback(
    (to: Cam, dur = 260) => {
      wheelTargetRef.current = null;
      panInertiaRef.current = null;
      const duration = prefersReducedMotion() ? 0 : dur;
      if (duration <= 0) {
        camAnimRef.current = null;
        camRef.current = to;
      } else {
        camAnimRef.current = { from: { ...camRef.current }, to, start: 0, dur: duration };
      }
      scheduleDraw();
    },
    [scheduleDraw],
  );

  const getAtomicPos = useCallback((id: string): Point2D | undefined => {
    return draggedOffsetsRef.current.get(id) ?? stateRef.current.layout.nodePositions[id];
  }, []);

  const resetLayoutOffsets = useCallback(() => {
    draggedOffsetsRef.current.clear();
    panInertiaRef.current = null;
    nodeMomentumRef.current.draggingAtomicId = null;
    nodeMomentumRef.current.flung = null;
    nodeMomentumRef.current.springs.clear();
    liveBoundsRef.current = { ...stateRef.current.layout.hierarchyBounds };
    hasDraggedRef.current = false;
    setHasDragged(false);
    scheduleDraw();
  }, [scheduleDraw]);

  // Reset drag offsets & drill when layout identity changes
  useEffect(() => {
    draggedOffsetsRef.current.clear();
    panInertiaRef.current = null;
    nodeMomentumRef.current.draggingAtomicId = null;
    nodeMomentumRef.current.flung = null;
    nodeMomentumRef.current.springs.clear();
    liveBoundsRef.current = { ...layout.hierarchyBounds };
    hasDraggedRef.current = false;
    setHasDragged(false);
    prevFrontierRef.current = new Set();
    lodFadeRef.current.clear();
    hoveredRef.current = null;
    if (!layout.hierarchy[drillRootId]) setDrillRootId(layout.rootId);
    if (selectedHierarchyId && !layout.hierarchy[selectedHierarchyId]) setSelectedHierarchyId(null);
    scheduleDraw();
  }, [layout, scheduleDraw]);

  useEffect(() => {
    setDrillRootId("h:root");
    setSelectedHierarchyId(null);
    setMatchStepIdx(0);
  }, [projectId, layerFilter]);

  useEffect(() => {
    setMatchStepIdx(0);
  }, [searchMatchedIds]);

  const computeFitCamForHierarchy = useCallback(
    (hid: string): Cam => {
      const { w, h } = sizeRef.current;
      const st = stateRef.current;
      const liveB = liveBoundsRef.current[hid] ?? st.layout.hierarchyBounds[hid];
      if (hid !== st.layout.rootId && liveB) {
        const pad = 28;
        return computeBoundsFitCam(
          liveB.x - liveB.radius - pad,
          liveB.x + liveB.radius + pad,
          liveB.y - liveB.radius - pad,
          liveB.y + liveB.radius + pad,
          w,
          h,
          44,
          2.0,
        );
      }
      const b = st.layout.bounds;
      return computeBoundsFitCam(b.minX, b.maxX, b.minY, b.maxY, w, h, 46, 1.45);
    },
    [],
  );

  // Fit viewport when project/filter/drill changes
  const prevFitKeyRef = useRef("");
  const fitKey = `${projectId}:${layerFilter}:${layout.nodes.length}`;
  useEffect(() => {
    const isInitial = !prevFitKeyRef.current;
    if (prevFitKeyRef.current === fitKey) return;
    prevFitKeyRef.current = fitKey;
    animateToCam(computeFitCamForHierarchy(layout.rootId), isInitial ? 0 : 260);
  }, [fitKey, layout.rootId, animateToCam, computeFitCamForHierarchy]);

  const prevDrillRef = useRef(drillRootId);
  useEffect(() => {
    if (prevDrillRef.current === drillRootId) return;
    prevDrillRef.current = drillRootId;
    animateToCam(computeFitCamForHierarchy(drillRootId), 280);
  }, [drillRootId, animateToCam, computeFitCamForHierarchy]);

  // Keep focused module centered inside visible left canvas when inspector opens/closes
  const prevSelRef = useRef<string | null>(null);
  useEffect(() => {
    if (prevSelRef.current === selectedModId) return;
    prevSelRef.current = selectedModId;
    if (selectedModId && layout.nodeById.has(selectedModId)) {
      const p = getAtomicPos(selectedModId);
      if (p) {
        const { w, h } = sizeRef.current;
        const cur = camRef.current;
        const sx = p.x * cur.scale + cur.x;
        const sy = p.y * cur.scale + cur.y;
        const margin = 80;
        if (sx < margin || sx > w - margin || sy < margin || sy > h - margin) {
          animateToCam(
            {
              scale: cur.scale,
              x: w * 0.5 - p.x * cur.scale,
              y: h * 0.5 - p.y * cur.scale,
            },
            260,
          );
        }
      }
    }
    scheduleDraw();
  }, [selectedModId, layout, getAtomicPos, animateToCam, scheduleDraw]);

  // ResizeObserver synced with DPR & smooth right-inset recentering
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
      if (w > 80 && h > 80 && prevW > 80 && Math.abs(w - prevW) > 100) {
        const delta = (w - prevW) * 0.5;
        const cur = camRef.current;
        animateToCam({ ...cur, x: cur.x + delta }, 220);
      }
      if (w > 80 && h > 80) prevWidthRef.current = w;
      scheduleDraw();
    };
    sync();
    const ro = new ResizeObserver(sync);
    ro.observe(el);
    return () => ro.disconnect();
  }, [animateToCam, scheduleDraw]);

  const drawFrame = useCallback(() => {
    rafRef.current = 0;
    const ctx = canvasRef.current?.getContext("2d");
    const { w, h, dpr } = sizeRef.current;
    if (!ctx || w <= 0 || h <= 0) return;

    const now = performance.now();
    const dt = lastFrameTimeRef.current > 0 ? Math.min(50, Math.max(4, now - lastFrameTimeRef.current)) : 16.6;
    lastFrameTimeRef.current = now;
    let keepAnimating = false;

    // 1. Exponential wheel damping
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

    // 2. Discrete easeOutCubic camera fly animation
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

    // 2b. Canvas pan inertia (Obsidian-style glide after releasing empty-canvas pan)
    const inertia = panInertiaRef.current;
    if (inertia && !camAnim) {
      camRef.current = {
        ...camRef.current,
        x: camRef.current.x + inertia.vx * dt,
        y: camRef.current.y + inertia.vy * dt,
      };
      const decay = Math.exp(-dt / PAN_DECAY_TAU_MS);
      inertia.vx *= decay;
      inertia.vy *= decay;
      if (Math.hypot(inertia.vx, inertia.vy) < 0.015) {
        panInertiaRef.current = null;
      } else {
        keepAnimating = true;
      }
    }

    const st = stateRef.current;
    const { layout: lay, adj: adjacency } = st;

    // 2c. Node / hierarchy release fling momentum + elastic neighbor springs
    const mom = nodeMomentumRef.current;
    const dirtyPhysicsIds: string[] = [];
    let physicsActiveHid: string | undefined;
    if (mom.flung) {
      const fl = mom.flung;
      const dx = fl.vx * dt;
      const dy = fl.vy * dt;
      if (fl.kind === "atomic") {
        const curP = draggedOffsetsRef.current.get(fl.id) ?? lay.nodePositions[fl.id];
        if (curP) {
          draggedOffsetsRef.current.set(fl.id, { x: curP.x + dx, y: curP.y + dy });
          dirtyPhysicsIds.push(fl.id);
          physicsActiveHid = lay.nodeById.get(fl.id)?.hierarchyNodeId;
        }
      } else if (fl.descendantIds && fl.descendantIds.length > 0) {
        for (const mid of fl.descendantIds) {
          const curP = draggedOffsetsRef.current.get(mid) ?? lay.nodePositions[mid];
          if (curP) {
            draggedOffsetsRef.current.set(mid, { x: curP.x + dx, y: curP.y + dy });
          }
        }
        dirtyPhysicsIds.push(...fl.descendantIds);
        physicsActiveHid = fl.id;
      }
      const decay = Math.exp(-dt / FLING_DECAY_TAU_MS);
      fl.vx *= decay;
      fl.vy *= decay;
      if (Math.hypot(fl.vx, fl.vy) < 0.012) {
        mom.flung = null;
      } else {
        keepAnimating = true;
      }
    }

    if (mom.springs.size > 0) {
      const isDragging = mom.draggingAtomicId !== null;
      const stiffness = isDragging ? SPRING_STIFFNESS_DRAG : SPRING_STIFFNESS_SETTLE;
      const damping = Math.exp(-dt / SPRING_DAMP_TAU_MS);
      for (const [nid, sp] of mom.springs) {
        const tx = isDragging ? sp.targetX : sp.restX;
        const ty = isDragging ? sp.targetY : sp.restY;
        const ax = (tx - sp.curX) * stiffness;
        const ay = (ty - sp.curY) * stiffness;
        sp.vx = (sp.vx + ax * dt) * damping;
        sp.vy = (sp.vy + ay * dt) * damping;
        sp.curX += sp.vx * dt;
        sp.curY += sp.vy * dt;
        const dist = Math.hypot(tx - sp.curX, ty - sp.curY);
        const spd = Math.hypot(sp.vx, sp.vy);
        if (!isDragging && spd < 0.012 && dist < 0.35) {
          draggedOffsetsRef.current.set(nid, { x: sp.restX, y: sp.restY });
          mom.springs.delete(nid);
        } else {
          draggedOffsetsRef.current.set(nid, { x: sp.curX, y: sp.curY });
          keepAnimating = true;
        }
        dirtyPhysicsIds.push(nid);
      }
    }

    if (dirtyPhysicsIds.length > 0) {
      const dirtySet = collectDirtyHierarchyIds(lay.hierarchy, dirtyPhysicsIds, lay.nodeById);
      liveBoundsRef.current = recomputeDynamicLeanBounds(
        lay.hierarchy, lay.rootId, lay.nodeById, getAtomicPos, liveBoundsRef.current, dirtySet,
      );
      if (physicsActiveHid && mom.flung) {
        const colRes = resolveLeanHierarchyCollisions(
          lay.hierarchy, lay.rootId, physicsActiveHid, lay.nodeById, getAtomicPos, liveBoundsRef.current,
        );
        for (const [mid, p] of colRes.displacedAtomics) draggedOffsetsRef.current.set(mid, p);
        liveBoundsRef.current = colRes.hierarchyBounds;
      }
    }
    const pal = atlasPalette(st.theme);
    const cam = camRef.current;
    const reduced = prefersReducedMotion();

    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, w, h);

    if (lay.nodes.length === 0) {
      lastFrameTimeRef.current = 0;
      return;
    }

    // Resolve semantic zoom expanded set anchored to static bounds (zero drag flicker)
    const expanded = new Set<string>([lay.rootId]);
    const forced = new Set<string>([lay.rootId]);
    let curDrill: string | null = st.drillRootId;
    while (curDrill && lay.hierarchy[curDrill]) {
      forced.add(curDrill);
      curDrill = lay.hierarchy[curDrill]!.parentId;
    }
    const walkExpand = (hid: string) => {
      const node = lay.hierarchy[hid];
      if (!node) return;
      if (hid !== lay.rootId) {
        let shouldExpand = false;
        if (forced.has(hid)) shouldExpand = true;
        else if (st.lodMode === "expanded") shouldExpand = true;
        else if (st.lodMode === "collapsed") shouldExpand = false;
        else {
          const sb = lay.hierarchyBounds[hid];
          const screenR = (sb?.radius ?? 60) * cam.scale;
          const threshold = DEPTH_EXPAND_PX[node.depth] ?? 100;
          shouldExpand = screenR >= threshold;
        }
        if (!shouldExpand) return;
        expanded.add(hid);
      }
      for (const cid of node.childNodeIds) walkExpand(cid);
    };
    walkExpand(lay.rootId);

    // Keep selected module's ancestor chain visible when selected
    if (st.selectedModId && lay.nodeById.has(st.selectedModId)) {
      let ph: string | null | undefined = lay.nodeById.get(st.selectedModId)!.hierarchyNodeId;
      while (ph && lay.hierarchy[ph]) {
        expanded.add(ph);
        ph = lay.hierarchy[ph]!.parentId;
      }
    }

    const cut = projectLeanAtlasCut(lay.hierarchy, expanded, lay.edges, lay.rootId, lay.nodeById);
    const liveBounds = liveBoundsRef.current;

    // Smooth fade-in tracking for newly revealed frontier items
    const nextFrontier = new Set<string>([...cut.visibleAtomicIds, ...cut.visibleSuperNodeIds, ...expanded]);
    const prevFrontier = prevFrontierRef.current;
    const fadeMap = lodFadeRef.current;
    for (const id of nextFrontier) {
      if (!prevFrontier.has(id) && prevFrontier.size > 0 && !reduced) {
        fadeMap.set(id, now);
      }
    }
    prevFrontierRef.current = nextFrontier;
    const itemAlpha = (id: string): number => {
      if (reduced) return 1;
      const start = fadeMap.get(id);
      if (start === undefined) return 1;
      const p = (now - start) / LOD_FADE_MS;
      if (p >= 1) {
        fadeMap.delete(id);
        return 1;
      }
      keepAnimating = true;
      return easeOutCubic(Math.max(0, p));
    };

    // Map frontier IDs to world position & parent cluster centroid for true hierarchical bundling
    const frontierPos = new Map<string, Point2D>();
    const frontierCentroid = new Map<string, Point2D>();
    for (const sid of cut.visibleSuperNodeIds) {
      const b = liveBounds[sid] ?? lay.hierarchyBounds[sid];
      const hn = lay.hierarchy[sid];
      if (b) {
        frontierPos.set(sid, { x: b.x, y: b.y });
        if (hn && hn.kind === "namespace" && hn.parentId) {
          const pb = liveBounds[hn.parentId] ?? lay.hierarchyBounds[hn.parentId];
          frontierCentroid.set(sid, pb ? { x: pb.x, y: pb.y } : { x: b.x, y: b.y });
        } else {
          frontierCentroid.set(sid, { x: b.x, y: b.y });
        }
      }
    }
    for (const mid of cut.visibleAtomicIds) {
      const p = draggedOffsetsRef.current.get(mid) ?? lay.nodePositions[mid];
      const n = lay.nodeById.get(mid);
      if (p) frontierPos.set(mid, p);
      if (n) {
        const cb = liveBounds[n.hierarchyNodeId] ?? lay.hierarchyBounds[n.hierarchyNodeId];
        if (cb) frontierCentroid.set(mid, { x: cb.x, y: cb.y });
      }
    }
    const layerCentroid = (layer: ModuleLayer): Point2D | null => {
      const b = liveBounds[`h:layer:${layer}`] ?? lay.hierarchyBounds[`h:layer:${layer}`];
      return b ? { x: b.x, y: b.y } : null;
    };

    const hov = hoveredRef.current;
    const focusAtomicId = hov?.kind === "atomic" ? hov.id : st.selectedModId;
    const focusFrontierId =
      hov?.kind === "atomic" || hov?.kind === "super"
        ? hov.id
        : st.selectedModId ?? st.selectedHierarchyId;
    const focusNeighbors = new Set<string>();
    if (focusFrontierId) {
      focusNeighbors.add(focusFrontierId);
      for (const e of cut.visibleAtomicEdges) {
        if (e.from === focusFrontierId) focusNeighbors.add(e.to);
        if (e.to === focusFrontierId) focusNeighbors.add(e.from);
      }
      for (const ae of cut.aggregatedEdges) {
        if (ae.source === focusFrontierId) focusNeighbors.add(ae.target);
        if (ae.target === focusFrontierId) focusNeighbors.add(ae.source);
      }
    }

    const hasSearch = st.searchMatchedIds !== null;
    const searchSet = st.searchMatchedIds;
    const searchFrontierSet = searchSet
      ? new Set([...searchSet].map((id) => cut.atomicToFrontierId[id]).filter(Boolean))
      : null;

    const drillDescSet =
      st.drillRootId !== lay.rootId && lay.hierarchy[st.drillRootId]
        ? new Set(lay.hierarchy[st.drillRootId]!.descendantIds)
        : null;

    const grid = hitGridRef.current;
    grid.clear();
    const territoryHits: HitTarget[] = [];

    const padW = 140 / Math.max(0.14, cam.scale);
    const vMinX = -cam.x / cam.scale - padW;
    const vMaxX = (w - cam.x) / cam.scale + padW;
    const vMinY = -cam.y / cam.scale - padW;
    const vMaxY = (h - cam.y) / cam.scale + padW;
    const inView = (x: number, y: number, r = 0) => x + r >= vMinX && x - r <= vMaxX && y + r >= vMinY && y - r <= vMaxY;

    const labelCandidates: LabelCandidate[] = [];
    const placedObstacles: Array<{ x: number; y: number; r: number }> = [];

    ctx.save();
    ctx.translate(cam.x, cam.y);
    ctx.scale(cam.scale, cam.scale);

    // 1. Expanded Hierarchy Territory Containers
    for (const hid of expanded) {
      if (hid === lay.rootId) continue;
      const hn = lay.hierarchy[hid];
      const b = liveBounds[hid] ?? lay.hierarchyBounds[hid];
      if (!hn || !b || !inView(b.x, b.y, b.radius)) continue;

      const fade = itemAlpha(hid);
      const col = hn.layer === "all" ? pal.edgeIn : layerColor(hn.layer, st.theme);
      const isSel = st.selectedHierarchyId === hid || st.drillRootId === hid;
      const isHov = hov?.kind === "territory" && hov.id === hid;
      const outOfDrill = drillDescSet !== null && !hn.descendantIds.some((id) => drillDescSet.has(id));
      const noSearchHit = hasSearch && searchSet !== null && !hn.descendantIds.some((id) => searchSet.has(id));
      const dimMul = outOfDrill || noSearchHit ? 0.3 : 1;

      ctx.save();
      ctx.beginPath();
      ctx.arc(b.x, b.y, b.radius, 0, Math.PI * 2);
      ctx.fillStyle = col;
      // In default fit view, keep layer containers calm while giving namespace clusters crisp halo
      ctx.globalAlpha = fade * (hn.kind === "layer" ? pal.terrFillAlpha * 0.55 : pal.terrFillAlpha) * dimMul;
      ctx.fill();

      ctx.strokeStyle = col;
      ctx.globalAlpha = fade * (isSel || isHov ? 0.74 : pal.terrStrokeAlpha * 0.85) * dimMul;
      ctx.lineWidth = (isSel || isHov ? 1.9 : hn.kind === "layer" ? 1.45 : 1.05) / cam.scale;
      if (hn.kind === "namespace") ctx.setLineDash([5 / cam.scale, 4 / cam.scale]);
      ctx.stroke();
      ctx.restore();

      const yLabelWorld = b.y - b.radius + (hn.depth === 1 ? 8 : 11) / cam.scale;
      territoryHits.push({
        kind: "territory",
        id: hid,
        x: b.x,
        y: yLabelWorld + 6 / cam.scale,
        r: Math.max(22 / cam.scale, Math.min(54 / cam.scale, b.radius * 0.36)),
      });

      const fs = hn.depth === 1 ? 12.5 : 11;
      labelCandidates.push({
        id: `terr:${hid}`,
        text: `${hn.label} (${hn.moduleCount})`,
        x: b.x * cam.scale + cam.x,
        y: yLabelWorld * cam.scale + cam.y,
        font: `600 ${fs}px ${SANS_FONT}`,
        fontSize: fs,
        color: dimMul < 1 ? pal.labelMuted : pal.labelText,
        priority: (hn.depth === 1 ? 620 : 480) + (isSel || isHov ? 140 : 0),
        align: "center",
        baseline: "top",
        skipObstacles: true,
      });
    }
    territoryHitsRef.current = territoryHits;

    // 2. Aggregated Super-Edges across collapsed frontier (balanced per layer-pair quota, zero midpoint numbers)
    let ambientSuperList = cut.aggregatedEdges;
    if (!focusFrontierId && !hasSearch && cut.aggregatedEdges.length > 48) {
      const buckets = new Map<string, typeof cut.aggregatedEdges>();
      for (const ae of cut.aggregatedEdges) {
        const sL = lay.hierarchy[ae.source]?.layer ?? lay.nodeById.get(ae.source)?.layer ?? "impl";
        const tL = lay.hierarchy[ae.target]?.layer ?? lay.nodeById.get(ae.target)?.layer ?? "impl";
        const key = `${sL}->${tL}`;
        let list = buckets.get(key);
        if (!list) {
          list = [];
          buckets.set(key, list);
        }
        list.push(ae);
      }
      const picked: typeof cut.aggregatedEdges = [];
      const leftovers: typeof cut.aggregatedEdges = [];
      for (const list of buckets.values()) {
        list.sort((a, b) => b.edgeCount - a.edgeCount);
        picked.push(...list.slice(0, 12));
        leftovers.push(...list.slice(12));
      }
      if (picked.length < 48 && leftovers.length > 0) {
        leftovers.sort((a, b) => b.edgeCount - a.edgeCount);
        picked.push(...leftovers.slice(0, 48 - picked.length));
      }
      ambientSuperList = picked.slice(0, 48);
    }
    const superEdgesToDraw = focusFrontierId || hasSearch ? cut.aggregatedEdges : ambientSuperList;
    for (const ae of superEdgesToDraw) {
      const ps = frontierPos.get(ae.source);
      const pt = frontierPos.get(ae.target);
      if (!ps || !pt) continue;
      if (!inView(ps.x, ps.y, 40) && !inView(pt.x, pt.y, 40)) continue;

      const isFocused = focusFrontierId !== null && (ae.source === focusFrontierId || ae.target === focusFrontierId);
      const isOut = focusFrontierId !== null && ae.source === focusFrontierId;
      const isSearchEdge = hasSearch && searchFrontierSet !== null && (searchFrontierSet.has(ae.source) || searchFrontierSet.has(ae.target));

      const curve = computeBundledCurve(
        ps.x, ps.y, pt.x, pt.y,
        frontierCentroid.get(ae.source) ?? null,
        frontierCentroid.get(ae.target) ?? null,
        isFocused ? 0.24 : 0.72,
        ae.source < ae.target ? 1 : -1,
      );
      const color = isFocused ? (isOut ? pal.edgeOut : pal.edgeIn) : layerColor(ae.dominantLayer, st.theme);
      const baseLineW = Math.min(2.2, 0.8 + Math.sqrt(ae.edgeCount) * 0.36);
      const lineW = (isFocused ? Math.max(1.8, baseLineW) : baseLineW) / cam.scale;
      const alpha = isFocused
        ? 0.92
        : focusFrontierId || (hasSearch && !isSearchEdge)
          ? 0.05
          : Math.min(0.24, 0.08 + Math.sqrt(ae.edgeCount) * 0.025);

      ctx.save();
      ctx.beginPath();
      ctx.moveTo(ps.x, ps.y);
      ctx.bezierCurveTo(curve.cp1.x, curve.cp1.y, curve.cp2.x, curve.cp2.y, pt.x, pt.y);
      ctx.strokeStyle = color;
      ctx.globalAlpha = alpha;
      ctx.lineWidth = lineW;
      ctx.stroke();

      if (isFocused) {
        const tgtSuper = lay.hierarchy[ae.target];
        const tgtR = tgtSuper ? superNodeScreenRadius(tgtSuper, cam.scale) / cam.scale : 10;
        const dist = Math.hypot(pt.x - ps.x, pt.y - ps.y) || 1;
        const tArrow = Math.max(0.55, 1 - (tgtR + 4 / cam.scale) / dist);
        const apt = evalCubicBezier(ps.x, ps.y, curve.cp1.x, curve.cp1.y, curve.cp2.x, curve.cp2.y, pt.x, pt.y, tArrow);
        const aang = evalCubicTangentAngle(ps.x, ps.y, curve.cp1.x, curve.cp1.y, curve.cp2.x, curve.cp2.y, pt.x, pt.y, tArrow);
        drawZoomAwareArrow(ctx, apt.x, apt.y, aang, cam.scale, color, 0.94, 7);
      }
      ctx.restore();
    }

    // 3. Atomic Bundled Edges (unbundle smoothly when a node is hovered/selected)
    const cullAmbient = cut.visibleAtomicEdges.length > 260;
    const ambientStride = cullAmbient ? Math.ceil(cut.visibleAtomicEdges.length / 220) : 1;
    const coneSet = st.coneIds;

      // Pass 3a: Ambient resting edges (uniformly sampled on huge views so cross-layer edges stay crisp & fast)
    if (!focusAtomicId) {
      ctx.save();
      for (let i = 0; i < cut.visibleAtomicEdges.length; i++) {
        const e = cut.visibleAtomicEdges[i]!;
        const isSearchEdge = hasSearch && searchSet !== null && (searchSet.has(e.from) || searchSet.has(e.to));
        if (cullAmbient && !isSearchEdge && i % ambientStride !== 0) continue;

        const ps = frontierPos.get(e.from);
        const pt = frontierPos.get(e.to);
        if (!ps || !pt) continue;
        if (!inView(ps.x, ps.y, 40) && !inView(pt.x, pt.y, 40)) continue;

        const sn = e.crossLayer ? lay.nodeById.get(e.from) : undefined;
        const tn = e.crossLayer ? lay.nodeById.get(e.to) : undefined;
        const cS = sn ? (layerCentroid(sn.layer) ?? frontierCentroid.get(e.from) ?? null) : (frontierCentroid.get(e.from) ?? null);
        const cT = tn ? (layerCentroid(tn.layer) ?? frontierCentroid.get(e.to) ?? null) : (frontierCentroid.get(e.to) ?? null);
        const curve = computeBundledCurve(
          ps.x, ps.y, pt.x, pt.y,
          cS,
          cT,
          e.crossLayer ? 0.72 : 0.6,
          e.from < e.to ? 1 : -1,
        );
        ctx.beginPath();
        ctx.moveTo(ps.x, ps.y);
        ctx.bezierCurveTo(curve.cp1.x, curve.cp1.y, curve.cp2.x, curve.cp2.y, pt.x, pt.y);

        if (hasSearch && !isSearchEdge) {
          ctx.strokeStyle = pal.edgeDim;
          ctx.globalAlpha = 0.5;
          ctx.lineWidth = 0.65 / cam.scale;
        } else if (sn && tn) {
          const grad = ctx.createLinearGradient(ps.x, ps.y, pt.x, pt.y);
          grad.addColorStop(0, layerColor(sn.layer, st.theme));
          grad.addColorStop(1, layerColor(tn.layer, st.theme));
          ctx.strokeStyle = grad;
          ctx.globalAlpha = isSearchEdge ? 0.5 : cullAmbient ? 0.11 : 0.24;
          ctx.lineWidth = (isSearchEdge ? 1.2 : 0.85) / cam.scale;
        } else {
          ctx.strokeStyle = pal.edgeBase;
          ctx.globalAlpha = isSearchEdge ? 0.5 : cullAmbient ? 0.15 : 0.28;
          ctx.lineWidth = 0.8 / cam.scale;
        }
        ctx.stroke();
      }
      ctx.restore();
    } else {
      // Pass 3b: Faint context edges + vivid unbundled upstream (霜青) / downstream (碧玉) arcs
      ctx.save();
      ctx.strokeStyle = pal.edgeDim;
      ctx.lineWidth = 0.65 / cam.scale;
      ctx.beginPath();
      for (let i = 0; i < cut.visibleAtomicEdges.length; i += Math.max(1, ambientStride)) {
        const e = cut.visibleAtomicEdges[i]!;
        if (e.from === focusAtomicId || e.to === focusAtomicId) continue;
        if (st.selectedModId === focusAtomicId && coneSet && coneSet.has(e.from) && coneSet.has(e.to)) continue;
        const ps = frontierPos.get(e.from);
        const pt = frontierPos.get(e.to);
        if (!ps || !pt || (!inView(ps.x, ps.y, 40) && !inView(pt.x, pt.y, 40))) continue;
        const curve = computeBundledCurve(
          ps.x, ps.y, pt.x, pt.y,
          frontierCentroid.get(e.from) ?? null,
          frontierCentroid.get(e.to) ?? null,
          0.58,
          e.from < e.to ? 1 : -1,
        );
        ctx.moveTo(ps.x, ps.y);
        ctx.bezierCurveTo(curve.cp1.x, curve.cp1.y, curve.cp2.x, curve.cp2.y, pt.x, pt.y);
      }
      ctx.stroke();
      ctx.restore();

      // Transitive cone soft glow (if selected node has indirect edges)
      if (coneSet && st.selectedModId === focusAtomicId) {
        ctx.save();
        for (const e of cut.visibleAtomicEdges) {
          if (e.from === focusAtomicId || e.to === focusAtomicId) continue;
          if (!coneSet.has(e.from) || !coneSet.has(e.to)) continue;
          const ps = frontierPos.get(e.from);
          const pt = frontierPos.get(e.to);
          if (!ps || !pt) continue;
          const curve = computeBundledCurve(
            ps.x, ps.y, pt.x, pt.y,
            frontierCentroid.get(e.from) ?? null,
            frontierCentroid.get(e.to) ?? null,
            0.32,
            e.from < e.to ? 1 : -1,
          );
          ctx.beginPath();
          ctx.moveTo(ps.x, ps.y);
          ctx.bezierCurveTo(curve.cp1.x, curve.cp1.y, curve.cp2.x, curve.cp2.y, pt.x, pt.y);
          ctx.strokeStyle = pal.edgeBase;
          ctx.globalAlpha = 0.42;
          ctx.lineWidth = 1.1 / cam.scale;
          ctx.stroke();
        }
        ctx.restore();
      }

      // Direct unbundled incident edges
      const directEdges = [
        ...(adjacency.up.get(focusAtomicId) || []).map((e) => ({ e, color: pal.edgeIn })),
        ...(adjacency.down.get(focusAtomicId) || []).map((e) => ({ e, color: pal.edgeOut })),
      ];
      ctx.save();
      for (const { e, color } of directEdges) {
        const fs = cut.atomicToFrontierId[e.from];
        const ft = cut.atomicToFrontierId[e.to];
        if (!fs || !ft || fs !== e.from || ft !== e.to) continue;
        const ps = frontierPos.get(fs);
        const pt = frontierPos.get(ft);
        if (!ps || !pt) continue;

        const curve = computeBundledCurve(
          ps.x, ps.y, pt.x, pt.y,
          frontierCentroid.get(fs) ?? null,
          frontierCentroid.get(ft) ?? null,
          0.18,
          e.from < e.to ? 1 : -1,
        );
        ctx.beginPath();
        ctx.moveTo(ps.x, ps.y);
        ctx.bezierCurveTo(curve.cp1.x, curve.cp1.y, curve.cp2.x, curve.cp2.y, pt.x, pt.y);
        ctx.strokeStyle = color;
        ctx.globalAlpha = 0.92;
        ctx.lineWidth = 1.85 / cam.scale;
        ctx.stroke();

        const targetNode = lay.nodeById.get(e.to);
        const tr = targetNode ? getLeanAtomicRadius(targetNode) + 3 : 8;
        const dist = Math.hypot(pt.x - ps.x, pt.y - ps.y) || 1;
        const tArrow = Math.max(0.55, 1 - tr / dist);
        const apt = evalCubicBezier(ps.x, ps.y, curve.cp1.x, curve.cp1.y, curve.cp2.x, curve.cp2.y, pt.x, pt.y, tArrow);
        const aang = evalCubicTangentAngle(ps.x, ps.y, curve.cp1.x, curve.cp1.y, curve.cp2.x, curve.cp2.y, pt.x, pt.y, tArrow);
        drawZoomAwareArrow(ctx, apt.x, apt.y, aang, cam.scale, color, 0.96, 6.2);
      }
      ctx.restore();
    }

    // 4. Collapsed Super-Nodes
    for (const sid of cut.visibleSuperNodeIds) {
      const hn = lay.hierarchy[sid];
      const pos = frontierPos.get(sid);
      if (!hn || !pos || !inView(pos.x, pos.y, 48)) continue;

      const fade = itemAlpha(sid);
      const r = superNodeScreenRadius(hn, cam.scale) / cam.scale;
      const sx = pos.x * cam.scale + cam.x;
      const sy = pos.y * cam.scale + cam.y;
      const rScreen = r * cam.scale;
      const col = hn.layer === "all" ? pal.edgeIn : layerColor(hn.layer, st.theme);
      const isSel = st.selectedHierarchyId === sid;
      const isHov = hov?.kind === "super" && hov.id === sid;
      const isSearchMatch = Boolean(hasSearch && searchFrontierSet?.has(sid));
      const outOfDrill = drillDescSet !== null && !hn.descendantIds.some((id) => drillDescSet.has(id));
      const dimmed =
        outOfDrill ||
        (hasSearch
          ? !isSearchMatch
          : focusFrontierId !== null && !focusNeighbors.has(sid));

      ctx.save();
      // Outer planetary halo
      ctx.beginPath();
      ctx.arc(pos.x, pos.y, r + (isSel || isHov || isSearchMatch ? 8 : 5) / cam.scale, 0, Math.PI * 2);
      ctx.fillStyle = isSearchMatch ? pal.searchRing : col;
      ctx.globalAlpha = fade * (dimmed ? 0.05 : isSearchMatch ? 0.28 : isSel || isHov ? 0.26 : 0.14);
      ctx.fill();

      // Core disc
      ctx.globalAlpha = fade * (dimmed ? 0.24 : 0.94);
      ctx.beginPath();
      ctx.arc(pos.x, pos.y, r, 0, Math.PI * 2);
      ctx.fillStyle = col;
      ctx.fill();
      ctx.strokeStyle = isSearchMatch ? pal.searchRing : pal.nodeStroke;
      ctx.lineWidth = (isSel || isHov || isSearchMatch ? 2.4 : 1.6) / cam.scale;
      ctx.stroke();

      // Cohesion progress arc (screen-space crisp stroke)
      if (hn.cohesion > 0.05 && !dimmed) {
        ctx.beginPath();
        ctx.arc(pos.x, pos.y, r + 3 / cam.scale, -Math.PI * 0.5, -Math.PI * 0.5 + Math.PI * 2 * hn.cohesion);
        ctx.strokeStyle = hexAlpha(col, 0.85);
        ctx.lineWidth = 1.6 / cam.scale;
        ctx.stroke();
      }

      // Module count inside disc (screen-space crisp sizing)
      ctx.globalAlpha = fade * (dimmed ? 0.45 : 1);
      ctx.font = `700 ${Math.max(9.5, Math.min(12, rScreen * 0.62)) / cam.scale}px ${MONO_FONT}`;
      ctx.textAlign = "center";
      ctx.textBaseline = "middle";
      ctx.fillStyle = pal.nodeStroke;
      ctx.fillText(String(hn.moduleCount), pos.x, pos.y + 0.5 / cam.scale);
      ctx.restore();

      placedObstacles.push({ x: sx, y: sy, r: rScreen + 1 });
      grid.insert({ kind: "super", id: sid, x: pos.x, y: pos.y, r: r + 5 / cam.scale });

      labelCandidates.push({
        id: `super:${sid}`,
        text: hn.label,
        x: sx,
        y: sy + rScreen + 4,
        font: `600 12px ${SANS_FONT}`,
        fontSize: 12,
        color: dimmed ? pal.labelMuted : pal.labelText,
        priority: isSel || isHov ? 960 : isSearchMatch ? 920 : 600 + hn.moduleCount,
        align: "center",
        baseline: "top",
        skipObstacles: true,
      });
    }

    // 5. Atomic Module Discs
    const activeNeighbors = focusAtomicId ? adjacency.neighbors.get(focusAtomicId) : null;
    for (const mid of cut.visibleAtomicIds) {
      const n: LeanAtlasNode | undefined = lay.nodeById.get(mid);
      const pos = frontierPos.get(mid);
      if (!n || !pos || !inView(pos.x, pos.y, 24)) continue;

      const fade = itemAlpha(mid);
      const r = getLeanAtomicRadius(n);
      const col = layerColor(n.layer, st.theme);
      const isSel = st.selectedModId === mid;
      const isHov = hov?.kind === "atomic" && hov.id === mid;
      const isSearchMatch = Boolean(hasSearch && searchSet?.has(mid));
      const isBridge = n.bridgeScore >= 0.35;
      const outOfDrill = drillDescSet !== null && !drillDescSet.has(mid);
      const inFocusChain =
        !focusAtomicId ||
        Boolean(activeNeighbors?.has(mid)) ||
        Boolean(st.selectedModId === focusAtomicId && coneSet?.has(mid));
      const dimmed = outOfDrill || (hasSearch ? !isSearchMatch : !inFocusChain);

      ctx.save();
      if (isSel || isHov || isSearchMatch || (!dimmed && n.importance > 0.65)) {
        ctx.beginPath();
        ctx.arc(pos.x, pos.y, r + (isSel || isHov || isSearchMatch ? 5.5 : 3.2) / cam.scale, 0, Math.PI * 2);
        ctx.fillStyle = isSearchMatch ? pal.searchRing : col;
        ctx.globalAlpha = fade * (dimmed ? 0.05 : isSearchMatch ? 0.32 : isSel || isHov ? 0.3 : 0.16);
        ctx.fill();
      }

      ctx.globalAlpha = fade * (dimmed ? 0.2 : 1);
      ctx.beginPath();
      ctx.arc(pos.x, pos.y, r, 0, Math.PI * 2);
      ctx.fillStyle = col;
      ctx.fill();

      ctx.strokeStyle = isSearchMatch || isSel ? pal.searchRing : pal.nodeStroke;
      ctx.lineWidth = (isSel || isHov || isSearchMatch ? 2.1 : 1.25) / cam.scale;
      ctx.stroke();

      // Subtle outer ring on cross-namespace bridge hubs
      if (isBridge && !dimmed) {
        ctx.beginPath();
        ctx.arc(pos.x, pos.y, r + 2.4 / cam.scale, 0, Math.PI * 2);
        ctx.strokeStyle = col;
        ctx.globalAlpha = fade * 0.55;
        ctx.lineWidth = 0.85 / cam.scale;
        ctx.stroke();
      }
      ctx.restore();

      grid.insert({ kind: "atomic", id: mid, x: pos.x, y: pos.y, r: Math.max(r + 4 / cam.scale, 8 / cam.scale) });

      const fs = isSel || isHov ? 11.8 : 10.5;
      const sx = pos.x * cam.scale + cam.x;
      const sy = pos.y * cam.scale + cam.y;
      const showAtomLabel = isSel || isHov || isSearchMatch || cam.scale >= 0.72 || (n.importance >= 0.7 && cam.scale >= 0.36);
      if (showAtomLabel) {
        labelCandidates.push({
          id: `atom:${mid}`,
          text: n.shortName,
          x: sx,
          y: sy + Math.max(5, r * cam.scale) + 3.5,
          font: `${isSel || isHov ? 600 : 500} ${fs}px ${MONO_FONT}`,
          fontSize: fs,
          color: dimmed ? pal.labelMuted : pal.labelText,
          priority: isSel || isHov ? 1000 : isSearchMatch ? 940 : inFocusChain && focusAtomicId ? 760 : 200 + n.importance * 220,
          align: "center",
          baseline: "top",
        });
      }
    }

    ctx.restore();

    // 6. Strictly Collision-Free Screen-Space Labels (cached measureText + avoiding super-node discs)
    const widthCache = labelWidthCacheRef.current;
    const placed = placeLabelsCollisionFree(labelCandidates, {
      maxLabels: 96,
      padding: 5,
      viewport: { width: w, height: h },
      obstacles: placedObstacles,
      measureText: (text, font) => {
        const key = `${font}|${text}`;
        let mw = widthCache.get(key);
        if (mw === undefined) {
          ctx.font = font;
          mw = ctx.measureText(text).width;
          if (widthCache.size >= 1024) widthCache.clear();
          widthCache.set(key, mw);
        }
        return mw;
      },
    });
    ctx.save();
    for (const lbl of placed) {
      ctx.font = lbl.font;
      ctx.textAlign = lbl.align ?? "center";
      ctx.textBaseline = lbl.baseline ?? "top";
      drawTextWithHalo(ctx, lbl.text, lbl.x, lbl.y, lbl.color, pal.labelHalo, 3.2);
    }
    ctx.restore();

    if (keepAnimating) scheduleDraw();
    else lastFrameTimeRef.current = 0;
  }, [scheduleDraw]);
  drawFrameRef.current = drawFrame;

  useEffect(() => {
    scheduleDraw();
  }, [theme, lodMode, drillRootId, selectedModId, selectedHierarchyId, searchMatchedIds, coneIds, scheduleDraw]);

  useEffect(() => () => {
    if (rafRef.current) cancelAnimationFrame(rafRef.current);
  }, []);

    // Escape steps up drill level or clears selection (respecting modal/palette Escape)
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key !== "Escape" || e.defaultPrevented) return;
      const tag = (e.target as HTMLElement | null)?.tagName;
      if (tag === "INPUT" || tag === "TEXTAREA") return;
      if (selectedModId) {
        onSelectModId(null);
      } else if (selectedHierarchyId) {
        setSelectedHierarchyId(null);
      } else if (drillRootId !== layout.rootId) {
        const parentId = layout.hierarchy[drillRootId]?.parentId || layout.rootId;
        setDrillRootId(parentId);
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [selectedModId, selectedHierarchyId, drillRootId, layout, onSelectModId]);

  const hitTest = useCallback((clientX: number, clientY: number): HitTarget | null => {
    const el = wrapRef.current;
    if (!el) return null;
    const r = el.getBoundingClientRect();
    const cam = camRef.current;
    const wx = (clientX - r.left - cam.x) / cam.scale;
    const wy = (clientY - r.top - cam.y) / cam.scale;

    const nodeHit = hitGridRef.current.queryPoint(wx, wy, 4 / Math.max(0.2, cam.scale));
    if (nodeHit) return nodeHit;

    // Fallback to expanded territory headers
    const list = territoryHitsRef.current;
    for (let i = list.length - 1; i >= 0; i--) {
      const t = list[i]!;
      const dx = wx - t.x;
      const dy = wy - t.y;
      if (dx * dx + dy * dy <= t.r * t.r) return t;
    }
    return null;
  }, []);

  // Pointer & Wheel gestures (KEEP `onDown` free of eager `setPointerCapture` per rendering.ts guard!)
  useEffect(() => {
    const el = wrapRef.current;
    if (!el) return;
    const tracker = new MultiTouchTracker();
    let dragSession: DragSession | null = null;
    let pendingWorld: Point2D | null = null;
    let dragRaf = 0;
    const vel = { lx: 0, ly: 0, lt: 0, vx: 0, vy: 0, lwx: 0, lwy: 0, wvx: 0, wvy: 0 };
    const drag = { active: false, captured: false, pointerId: -1, sx: 0, sy: 0, px: 0, py: 0, moved: false };
    const clear = () => {
      tracker.clear();
      drag.active = false;
      drag.captured = false;
      dragSession = null;
      nodeMomentumRef.current.draggingAtomicId = null;
      pendingWorld = null;
      if (dragRaf) {
        cancelAnimationFrame(dragRaf);
        dragRaf = 0;
      }
    };

    const applyPendingDrag = () => {
      dragRaf = 0;
      const wPos = pendingWorld;
      pendingWorld = null;
      if (!wPos || !dragSession) return;
      const st = stateRef.current;
      const lay = st.layout;

      let activeHid: string | undefined;
      let dirtyIds: string[];
      if (dragSession.kind === "atomic") {
        draggedOffsetsRef.current.set(dragSession.id, wPos);
        const dragDx = wPos.x - dragSession.origPos.x;
        const dragDy = wPos.y - dragSession.origPos.y;
        for (const sp of nodeMomentumRef.current.springs.values()) {
          sp.targetX = sp.restX + dragDx * 0.22;
          sp.targetY = sp.restY + dragDy * 0.22;
        }
        activeHid = lay.nodeById.get(dragSession.id)?.hierarchyNodeId;
        dirtyIds = [dragSession.id];
      } else {
        const ddx = wPos.x - dragSession.startWorld.x;
        const ddy = wPos.y - dragSession.startWorld.y;
        for (const [mid, init] of dragSession.initialPositions) {
          draggedOffsetsRef.current.set(mid, { x: init.x + ddx, y: init.y + ddy });
        }
        activeHid = dragSession.id;
        dirtyIds = dragSession.descendantIds;
      }

      const dirty = collectDirtyHierarchyIds(lay.hierarchy, dirtyIds, lay.nodeById);
      liveBoundsRef.current = recomputeDynamicLeanBounds(
        lay.hierarchy, lay.rootId, lay.nodeById, getAtomicPos, liveBoundsRef.current, dirty,
      );
      if (activeHid) {
        const colRes = resolveLeanHierarchyCollisions(
          lay.hierarchy, lay.rootId, activeHid, lay.nodeById, getAtomicPos, liveBoundsRef.current,
        );
        for (const [mid, p] of colRes.displacedAtomics) draggedOffsetsRef.current.set(mid, p);
        liveBoundsRef.current = colRes.hierarchyBounds;
      }
      if (!hasDraggedRef.current) {
        hasDraggedRef.current = true;
        setHasDragged(true);
      }
      scheduleDraw();
    };

    const onDown = (e: PointerEvent) => {
      if ((e.target as HTMLElement | null)?.closest("button")) return;
      if (e.pointerType === "touch") e.preventDefault();
      camAnimRef.current = null;
      wheelTargetRef.current = null;
      panInertiaRef.current = null;
      nodeMomentumRef.current.flung = null;
      nodeMomentumRef.current.draggingAtomicId = null;
      tracker.set(e.pointerId, e.clientX, e.clientY);
      if (tracker.size >= 2) {
        tracker.hadMultiTouch = true;
        drag.active = false;
        drag.moved = true;
        dragSession = null;
        tracker.resetPinchAnchor();
        return;
      }
      tracker.hadMultiTouch = false;
      const hit = hitTest(e.clientX, e.clientY);
      const r = el.getBoundingClientRect();
      const cam = camRef.current;
      const startWorld = { x: (e.clientX - r.left - cam.x) / cam.scale, y: (e.clientY - r.top - cam.y) / cam.scale };

      dragSession = null;
      if (hit?.kind === "atomic") {
        const origPos = getAtomicPos(hit.id) ?? startWorld;
        dragSession = { kind: "atomic", id: hit.id, startWorld, origPos: { x: origPos.x, y: origPos.y } };
      } else if (hit?.kind === "super" || hit?.kind === "territory") {
        const hn = stateRef.current.layout.hierarchy[hit.id];
        if (hn && hn.descendantIds.length > 0) {
          const initialPositions = new Map<string, Point2D>();
          for (const mid of hn.descendantIds) {
            const p = getAtomicPos(mid);
            if (p) initialPositions.set(mid, { x: p.x, y: p.y });
          }
          dragSession = {
            kind: "hierarchy",
            id: hit.id,
            descendantIds: hn.descendantIds,
            startWorld,
            initialPositions,
          };
        }
      }

      const now = performance.now();
      Object.assign(vel, { lx: e.clientX, ly: e.clientY, lt: now, vx: 0, vy: 0, lwx: startWorld.x, lwy: startWorld.y, wvx: 0, wvy: 0 });
      Object.assign(drag, {
        active: true,
        captured: false,
        pointerId: e.pointerId,
        sx: e.clientX,
        sy: e.clientY,
        px: cam.x,
        py: cam.y,
        moved: false,
      });
    };

    const onMove = (e: PointerEvent) => {
      if (tracker.has(e.pointerId)) tracker.set(e.pointerId, e.clientX, e.clientY);
      if (tracker.size >= 2) {
        const step = tracker.stepPinch();
        if (step && step.prevDist >= 10 && step.curDist >= 10) {
          camAnimRef.current = null;
          wheelTargetRef.current = null;
          panInertiaRef.current = null;
          const r = el.getBoundingClientRect();
          camRef.current = computeZoomAround(
            camRef.current,
            step.curMidX - r.left,
            step.curMidY - r.top,
            clampPinchRatio(step.curDist / step.prevDist),
            MIN_SCALE,
            MAX_SCALE,
            step.mdx,
            step.mdy,
          );
          scheduleDraw();
        }
        return;
      }

      if (drag.active && drag.pointerId === e.pointerId && !tracker.hadMultiTouch) {
        const dx = e.clientX - drag.sx;
        const dy = e.clientY - drag.sy;
        if (!drag.moved && Math.hypot(dx, dy) <= 4) return;
        if (!drag.captured && e.pointerType !== "touch") {
          try {
            el.setPointerCapture(e.pointerId);
            drag.captured = true;
          } catch {
            /* ignore */
          }
        }
        const now = performance.now();
        const dtMs = now - vel.lt;
        if (dtMs > 80) {
          vel.vx = 0;
          vel.vy = 0;
          vel.wvx = 0;
          vel.wvy = 0;
        } else if (dtMs >= 2) {
          vel.vx = 0.4 * ((e.clientX - vel.lx) / dtMs) + 0.6 * vel.vx;
          vel.vy = 0.4 * ((e.clientY - vel.ly) / dtMs) + 0.6 * vel.vy;
        }

        // Snapshot 1-hop connected atomic neighbors for Obsidian elastic tug on drag start
        if (!drag.moved && dragSession?.kind === "atomic" && !prefersReducedMotion()) {
          const mom = nodeMomentumRef.current;
          mom.draggingAtomicId = dragSession.id;
          mom.springs.clear();
          const nbs = stateRef.current.adj.neighbors.get(dragSession.id);
          if (nbs) {
            let count = 0;
            for (const nid of nbs) {
              if (nid === dragSession.id) continue;
              const np = getAtomicPos(nid);
              if (!np) continue;
              mom.springs.set(nid, {
                restX: np.x,
                restY: np.y,
                curX: np.x,
                curY: np.y,
                targetX: np.x,
                targetY: np.y,
                vx: 0,
                vy: 0,
              });
              if (++count >= 24) break;
            }
          }
        }

        drag.moved = true;
        el.style.cursor = "grabbing";
        if (dragSession) {
          const r = el.getBoundingClientRect();
          const cam = camRef.current;
          const wx = (e.clientX - r.left - cam.x) / cam.scale;
          const wy = (e.clientY - r.top - cam.y) / cam.scale;
          if (dtMs >= 2 && dtMs <= 80) {
            vel.wvx = 0.4 * ((wx - vel.lwx) / dtMs) + 0.6 * vel.wvx;
            vel.wvy = 0.4 * ((wy - vel.lwy) / dtMs) + 0.6 * vel.wvy;
          }
          vel.lwx = wx;
          vel.lwy = wy;
          pendingWorld = { x: wx, y: wy };
          if (!dragRaf) dragRaf = requestAnimationFrame(applyPendingDrag);
        } else {
          camRef.current = { ...camRef.current, x: drag.px + dx, y: drag.py + dy };
          scheduleDraw();
        }
        vel.lx = e.clientX;
        vel.ly = e.clientY;
        vel.lt = now;
        return;
      }

      if (e.pointerType !== "touch") {
        const hit = hitTest(e.clientX, e.clientY);
        el.style.cursor = hit ? "pointer" : "grab";
        const prev = hoveredRef.current;
        if (prev?.id !== hit?.id || prev?.kind !== hit?.kind) {
          hoveredRef.current = hit;
          scheduleDraw();
        }
      }
    };

    const onUp = (e: PointerEvent) => {
      const wasDrag = drag.active && drag.pointerId === e.pointerId;
      const moved = drag.moved;
      const finishedSession = dragSession;
      if (pendingWorld) applyPendingDrag();
      tracker.delete(e.pointerId);
      if (drag.captured && el.hasPointerCapture(e.pointerId)) {
        try {
          el.releasePointerCapture(e.pointerId);
        } catch {
          /* ignore */
        }
      }
      if (tracker.size >= 2) {
        tracker.resetPinchAnchor();
        return;
      }
      const hadMulti = tracker.hadMultiTouch;
      const dtSinceMove = performance.now() - vel.lt;
      drag.active = false;
      drag.captured = false;
      dragSession = null;
      nodeMomentumRef.current.draggingAtomicId = null;
      tracker.prevDist = 0;
      if (tracker.size === 0) tracker.hadMultiTouch = false;

      if (wasDrag && moved && !hadMulti && !prefersReducedMotion() && dtSinceMove < 90) {
        if (finishedSession) {
          const speed = Math.hypot(vel.wvx, vel.wvy);
          if (speed > 0.04) {
            const clampScale = speed > 1.6 ? 1.6 / speed : 1;
            nodeMomentumRef.current.flung = {
              kind: finishedSession.kind,
              id: finishedSession.id,
              descendantIds: finishedSession.kind === "hierarchy" ? finishedSession.descendantIds : undefined,
              vx: vel.wvx * clampScale,
              vy: vel.wvy * clampScale,
            };
          }
          scheduleDraw();
        } else {
          const speed = Math.hypot(vel.vx, vel.vy);
          if (speed > 0.08) {
            const clampScale = speed > 2.4 ? 2.4 / speed : 1;
            panInertiaRef.current = { vx: vel.vx * clampScale, vy: vel.vy * clampScale };
            scheduleDraw();
          }
        }
      } else if (wasDrag && moved && nodeMomentumRef.current.springs.size > 0) {
        scheduleDraw();
      }

      if (wasDrag && !moved && !hadMulti && !(e.target as HTMLElement | null)?.closest("button")) {
        const hit = hitTest(e.clientX, e.clientY);
        if (!hit) {
          setSelectedHierarchyId(null);
          onSelectModId(null);
        } else if (hit.kind === "atomic") {
          setSelectedHierarchyId(null);
          if (doubleTapRef.current(hit.id)) onOpenReader(hit.id);
          else onSelectModId(hit.id);
        } else {
          if (doubleTapRef.current(`${hit.kind}:${hit.id}`)) {
            setDrillRootId(hit.id);
            setSelectedHierarchyId(hit.id);
          } else {
            onSelectModId(null);
            setSelectedHierarchyId((prev) => (prev === hit.id ? null : hit.id));
          }
        }
      }
      el.style.cursor = hoveredRef.current ? "pointer" : "grab";
    };

    const onLeave = () => {
      if (hoveredRef.current) {
        hoveredRef.current = null;
        scheduleDraw();
      }
    };

    const cleanupTouch = bindTouchAndWindowReset(el, {
      blockAuxAndContextMenu: true,
      onWheel: (e: WheelEvent) => {
        e.preventDefault();
        e.stopPropagation();
        camAnimRef.current = null;
        panInertiaRef.current = null;
        const r = el.getBoundingClientRect();
        const mx = e.clientX - r.left;
        const my = e.clientY - r.top;
        const factor = Math.exp(-Math.max(-180, Math.min(180, e.deltaY)) * 0.0016);
        const base = wheelTargetRef.current || camRef.current;
        const next = computeZoomAround(base, mx, my, factor, MIN_SCALE, MAX_SCALE);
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
      if (dragRaf) cancelAnimationFrame(dragRaf);
    };
  }, [getAtomicPos, hitTest, onOpenReader, onSelectModId, scheduleDraw]);

  const zoomBy = useCallback(
    (factor: number) => {
      const { w, h } = sizeRef.current;
      const base = wheelTargetRef.current || camAnimRef.current?.to || camRef.current;
      animateToCam(computeZoomAround(base, w * 0.5, h * 0.5, factor, MIN_SCALE, MAX_SCALE), 200);
    },
    [animateToCam],
  );

  const fitToGraph = useCallback(() => {
    animateToCam(computeFitCamForHierarchy(drillRootId), 280);
  }, [animateToCam, computeFitCamForHierarchy, drillRootId]);

  const focusMatchedModule = useCallback(() => {
    if (!matchedIdsList.length) return;
    const targetId = matchedIdsList[matchStepIdx % matchedIdsList.length]!;
    const p = getAtomicPos(targetId);
    if (p) {
      const { w, h } = sizeRef.current;
      const targetScale = Math.max(1.05, Math.min(1.6, camRef.current.scale));
      animateToCam(
        { scale: targetScale, x: w * 0.5 - p.x * targetScale, y: h * 0.5 - p.y * targetScale },
        280,
      );
    }
    onSelectModId(targetId);
    if (matchedIdsList.length > 1) setMatchStepIdx((i) => (i + 1) % matchedIdsList.length);
  }, [animateToCam, getAtomicPos, matchedIdsList, matchStepIdx, onSelectModId]);

  return (
    <div className="vlm-stack la-graph-wrap">
      <div className="vlm-row-wrap vlm-row-between la-filter-strip">
        <div className="vlm-row-wrap la-filter-group">
          <LeanLayerFilterTabs
            theme={theme}
            value={layerFilter}
            onChange={setLayerFilter}
            layerCounts={layerCounts}
            hasDocsLayer={hasDocsLayer}
            hideCounts={loading}
          />
          {drillRootId !== layout.rootId && drillTrail.length > 1 && (
            <nav className="la-drill-crumb" aria-label="超图钻取层级">
              {drillTrail.map((item, idx) => (
                <span key={item.id} className="la-drill-crumb-item">
                  {idx > 0 && <span className="la-drill-crumb-sep" aria-hidden="true">/</span>}
                  <button
                    type="button"
                    className={`vlm-btn vlm-btn-ghost la-drill-crumb-btn${idx === drillTrail.length - 1 ? " is-active" : ""}`}
                    onClick={() => {
                      setDrillRootId(item.id);
                      setSelectedHierarchyId(item.id === layout.rootId ? null : item.id);
                    }}
                  >
                    {item.label}
                  </button>
                </span>
              ))}
            </nav>
          )}
          {searchMatchedIds && (
            <span className="vlm-stamp vlm-tone-celadon la-match-chip mono">
              <span>
                {searchQuery.trim() ? `“${searchQuery.trim()}” · ` : ""}匹配 {matchedIdsList.length.toLocaleString()}
              </span>
              {onClearSearch && (
                <button type="button" aria-label="清除搜索筛选" title="清除搜索筛选" onClick={onClearSearch}>
                  ×
                </button>
              )}
            </span>
          )}
        </div>

        <div className="vlm-row-wrap la-filter-group">
          {hasDragged && (
            <button type="button" className="vlm-btn vlm-btn-sm vlm-btn-ghost vlm-tone-celadon la-inline-link" onClick={resetLayoutOffsets}>
              重置布局
            </button>
          )}
          {searchMatchedIds && matchedIdsList.length > 0 && (
            <button type="button" className="vlm-btn vlm-btn-sm vlm-btn-ghost vlm-tone-celadon la-inline-link" onClick={focusMatchedModule}>
              {matchedIdsList.length > 1
                ? `聚焦匹配 (${(matchStepIdx % matchedIdsList.length) + 1}/${matchedIdsList.length})`
                : "聚焦匹配"}
            </button>
          )}
          {(selectedModId || selectedHierarchyId) && (
            <button
              type="button"
              className="vlm-btn vlm-btn-sm vlm-btn-ghost vlm-tone-celadon la-inline-link"
              onClick={() => {
                onSelectModId(null);
                setSelectedHierarchyId(null);
              }}
            >
              清除高亮
            </button>
          )}
          <div className="vlm-seg la-seg" role="group" aria-label="超图展开层级">
            {([
              ["auto", "自动缩放"],
              ["expanded", "全展开"],
              ["collapsed", "全折叠"],
            ] as const).map(([val, label]) => (
              <button
                key={val}
                type="button"
                aria-pressed={lodMode === val}
                className={`vlm-seg-btn la-seg-btn${lodMode === val ? " is-active" : ""}`}
                onClick={() => setLodMode(val)}
              >
                {label}
              </button>
            ))}
          </div>
        </div>
      </div>

      {onSwitchTreemap && (
        <div className="vlm-row-between la-graph-mobile-hint">
          <span>小屏浏览大量模块建议使用「模块分布」视图</span>
          <button type="button" className="vlm-btn vlm-btn-sm vlm-btn-ghost vlm-tone-celadon la-inline-link" onClick={onSwitchTreemap}>
            切换模块分布 →
          </button>
        </div>
      )}

      <div className={`la-graph-grid${detailedSelected ? " has-detail" : ""}`}>
        <div className="la-graph-stage">
          <div ref={wrapRef} className="vl-dag-canvas-wrap">
            {loading && <LeanLoadingOverlay />}
            {searchMatchedIds && matchedIdsList.length === 0 && !loading && (
              <div className="vl-dag-empty-overlay">
                <div className="vl-dag-empty-card vl-glass">
                  <div style={{ fontWeight: 500, marginBottom: 4 }}>未找到匹配「{searchQuery.trim()}」的 Lean 模块</div>
                  <div className="muted" style={{ fontSize: 12.5, marginBottom: 12 }}>可以更换关键词或清空检索恢复全部模块图谱。</div>
                  {onClearSearch && (
                    <button type="button" className="vlm-btn vlm-btn-cta vlm-btn-sm" onClick={onClearSearch}>清空检索</button>
                  )}
                </div>
              </div>
            )}
            <canvas ref={canvasRef} className="vl-dag-canvas" role="img" aria-label="Lean 2D 超图模块依赖图谱" />
            <div className="la-atlas-legend vl-glass" aria-hidden="true">
              <span><i style={{ background: layerColor("impl", theme) }} />→ 上游依赖</span>
              <span><i style={{ background: layerColor("targets", theme) }} />→ 下游引用</span>
              <span className="la-atlas-hint">双击领地钻入 · 拖拽调整位置</span>
            </div>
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
