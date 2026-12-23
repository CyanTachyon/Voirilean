import {
  forwardRef,
  useCallback,
  useEffect,
  useImperativeHandle,
  useMemo,
  useRef,
  type PointerEvent as ReactPointerEvent,
} from "react";
import { Crosshair, Maximize2, Minus, Plus } from "lucide-react";
import { CARD_KIND_LABELS, CARD_STATUS_META } from "../domain";
import { bindTouchAndWindowReset, clampPinchRatio, MultiTouchTracker } from "../pointerGestures";
import type { NodeStatus } from "../schema";
import {
  CARD_DAG_NODE_H,
  CARD_DAG_NODE_W,
  type DagEdgeLayout,
  type DagLayoutResult,
  type DagNodeLayout,
} from "./cosmosLayout";

export interface CardDagCanvasHandle {
  fitToAll: (animate?: boolean) => void;
  fitToIds: (ids: Set<string>, animate?: boolean) => void;
  flyToCard: (id: string, animate?: boolean) => void;
  zoomIn: () => void;
  zoomOut: () => void;
}

export interface CardDagCanvasProps {
  layout: DagLayoutResult;
  filterActive: boolean;
  filterMode: "subgraph" | "full";
  matchedIds: Set<string>;
  contextIds: Set<string>;
  focusedMatchId: string | null;
  onHoverChange?: (cardId: string | null) => void;
  onOpenDossier: (cardCode: string) => void;
}

type Cam = { x: number; y: number; scale: number };
type IndexedEdge = { edge: DagEdgeLayout; s: DagNodeLayout; t: DagNodeLayout; minX: number; minY: number; maxX: number; maxY: number };
type Palette = {
  isLight: boolean;
  surface2: string;
  surface3: string;
  borderStrong: string;
  text1: string;
  text2: string;
  text3: string;
  edge: string;
  upstream: string;
  downstream: string;
  dots: Record<NodeStatus, string>;
};

const MIN_SCALE = 0.08;
const MAX_SCALE = 2.4;
const HALF_H = CARD_DAG_NODE_H * 0.5;
const GRID_W = 280;
const GRID_H = 120;
const MONO_FONT = 'ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace';
const SANS_FONT = 'system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif';

function readPalette(el: HTMLElement | null): Palette {
  const isLight = document.documentElement.getAttribute("data-theme") === "light";
  const cs = getComputedStyle(el || document.documentElement);
  const v = (k: string, d: string, l = d) => cs.getPropertyValue(k).trim() || (isLight ? l : d);
  return {
    isLight,
    surface2: v("--surface-2", "#18181B", "#F4F4F5"),
    surface3: v("--surface-3", "#222226", "#E4E4E7"),
    borderStrong: v("--border-strong", "rgba(255,255,255,0.17)", "rgba(9,9,11,0.18)"),
    text1: v("--text-1", "#FAFAFA", "#09090B"),
    text2: v("--text-2", "#A1A1AA", "#52525B"),
    text3: v("--text-3", "#71717A"),
    edge: v("--graph-edge", "rgba(255,255,255,0.28)", "rgba(9,9,11,0.28)"),
    upstream: isLight ? "#2563EB" : "#60A5FA",
    downstream: isLight ? "#059669" : "#34D399",
    dots: {
      completed: v("--dot-completed", "#10B981", "#059669"),
      active: v("--dot-active", "#3B82F6", "#2563EB"),
      ready: v("--dot-ready", "#E4E4E7", "#3F3F46"),
      blocked: v("--dot-blocked", "#71717A", "#A1A1AA"),
      pending_approval: v("--dot-pending", "#F59E0B", "#D97706"),
      needs_human_review: v("--dot-pending", "#F59E0B", "#D97706"),
      error: v("--dot-error", "#EF4444", "#DC2626"),
      canceled: v("--dot-canceled", "#52525B", "#A1A1AA"),
    },
  };
}

function hexAlpha(c: string, a: number): string {
  const m = /^#([0-9a-f]{6})$/i.exec(c.trim());
  if (!m) return c;
  const n = parseInt(m[1]!, 16);
  return `rgba(${(n >> 16) & 255},${(n >> 8) & 255},${n & 255},${a})`;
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

function strokeEdgeBatch(
  ctx: CanvasRenderingContext2D,
  list: IndexedEdge[],
  color: string,
  alpha: number,
  lineW: number,
  arrowSz: number,
) {
  if (!list.length) return;
  ctx.save();
  ctx.globalAlpha = alpha;
  ctx.strokeStyle = color;
  ctx.lineWidth = lineW;
  ctx.beginPath();
  for (const ie of list) {
    const x1 = ie.s.x + CARD_DAG_NODE_W, y1 = ie.s.y, x2 = ie.t.x, y2 = ie.t.y;
    const wps = ie.edge.waypoints;
    ctx.moveTo(x1, y1);
    if (wps?.length) {
      let cx = x1, cy = y1;
      for (const wp of wps) {
        const mx = (cx + wp.x) * 0.5;
        ctx.bezierCurveTo(mx, cy, mx, wp.y, wp.x, wp.y);
        ctx.lineTo(wp.x + CARD_DAG_NODE_W, wp.y);
        cx = wp.x + CARD_DAG_NODE_W;
        cy = wp.y;
      }
      const mx = (cx + x2) * 0.5;
      ctx.bezierCurveTo(mx, cy, mx, y2, x2, y2);
    } else if (x2 > x1 - 4) {
      const mx = (x1 + x2) * 0.5;
      ctx.bezierCurveTo(mx, y1, mx, y2, x2, y2);
    } else {
      const arcY = Math.min(y1, y2) - 56;
      ctx.bezierCurveTo(x1 + 52, arcY, x2 - 52, arcY, x2, y2);
    }
  }
  ctx.stroke();
  if (arrowSz > 0) {
    ctx.fillStyle = color;
    ctx.beginPath();
    for (const ie of list) {
      const x = ie.t.x, y = ie.t.y;
      ctx.moveTo(x, y);
      ctx.lineTo(x - arrowSz, y - arrowSz * 0.46);
      ctx.lineTo(x - arrowSz, y + arrowSz * 0.46);
      ctx.closePath();
    }
    ctx.fill();
  }
  ctx.restore();
}

const clip = (s: string, max: number) => (s.length > max ? `${s.slice(0, max - 1)}…` : s);

export const CardDagCanvas = forwardRef<CardDagCanvasHandle, CardDagCanvasProps>(function CardDagCanvas(props, ref) {
  const { layout, filterActive, filterMode, matchedIds, contextIds, focusedMatchId } = props;
  const wrapRef = useRef<HTMLDivElement | null>(null);
  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  const camRef = useRef<Cam>({ x: 32, y: 24, scale: 0.88 });
  const animRef = useRef<{ from: Cam; to: Cam; start: number; dur: number } | null>(null);
  const sizeRef = useRef({ w: 1200, h: 620, dpr: 1 });
  const paletteRef = useRef<Palette | null>(null);
  const hoveredRef = useRef<string | null>(null);
  const rafRef = useRef(0);
  const trackerRef = useRef(new MultiTouchTracker());
  const dragRef = useRef({ active: false, captured: false, pointerId: -1, sx: 0, sy: 0, px: 0, py: 0, moved: false });

  const graphIndex = useMemo(() => {
    const grid = new Map<string, DagNodeLayout[]>();
    const up = new Map<string, Set<string>>();
    const down = new Map<string, Set<string>>();
    for (const item of layout.nodes) {
      for (let cx = Math.floor(item.x / GRID_W); cx <= Math.floor((item.x + CARD_DAG_NODE_W) / GRID_W); cx++) {
        for (let cy = Math.floor((item.y - HALF_H) / GRID_H); cy <= Math.floor((item.y + HALF_H) / GRID_H); cy++) {
          const k = `${cx},${cy}`;
          let bucket = grid.get(k);
          if (!bucket) grid.set(k, (bucket = []));
          bucket.push(item);
        }
      }
    }
    const edges: IndexedEdge[] = [];
    for (const edge of layout.edges) {
      const s = layout.byId.get(edge.source), t = layout.byId.get(edge.target);
      if (!s || !t) continue;
      (up.get(edge.target) || up.set(edge.target, new Set()).get(edge.target)!).add(edge.source);
      (down.get(edge.source) || down.set(edge.source, new Set()).get(edge.source)!).add(edge.target);
      let minX = Math.min(s.x + CARD_DAG_NODE_W, t.x), maxX = Math.max(s.x + CARD_DAG_NODE_W, t.x);
      let minY = Math.min(s.y, t.y), maxY = Math.max(s.y, t.y);
      if (edge.waypoints) {
        for (const wp of edge.waypoints) {
          minX = Math.min(minX, wp.x);
          maxX = Math.max(maxX, wp.x + CARD_DAG_NODE_W);
          minY = Math.min(minY, wp.y);
          maxY = Math.max(maxY, wp.y);
        }
      }
      edges.push({ edge, s, t, minX, minY, maxX, maxY });
    }
    return { grid, up, down, edges };
  }, [layout]);

  const propsRef = useRef({ ...props, graphIndex });
  propsRef.current = { ...props, graphIndex };

  const drawFrame = useCallback(() => {
    rafRef.current = 0;
    const ctx = canvasRef.current?.getContext("2d");
    const { w, h, dpr } = sizeRef.current;
    if (!ctx || w <= 0 || h <= 0) return;

    const anim = animRef.current;
    if (anim) {
      const t = anim.dur <= 0 ? 1 : Math.max(0, Math.min(1, (performance.now() - anim.start) / anim.dur));
      const e = 1 - Math.pow(1 - t, 3);
      camRef.current = {
        x: anim.from.x + (anim.to.x - anim.from.x) * e,
        y: anim.from.y + (anim.to.y - anim.from.y) * e,
        scale: anim.from.scale + (anim.to.scale - anim.from.scale) * e,
      };
      if (t >= 1) animRef.current = null;
      else rafRef.current = requestAnimationFrame(drawFrame);
    }

    const pal = paletteRef.current || (paletteRef.current = readPalette(wrapRef.current));
    const cam = camRef.current;
    const scale = cam.scale;
    const cur = propsRef.current;
    const hov = hoveredRef.current;
    const focusId = hov || (cur.filterActive && cur.focusedMatchId && cur.layout.byId.has(cur.focusedMatchId) ? cur.focusedMatchId : null);
    const hovUp = hov ? cur.graphIndex.up.get(hov) : undefined;
    const hovDown = hov ? cur.graphIndex.down.get(hov) : undefined;

    const padW = 80 / Math.max(0.1, scale);
    const vMinX = -cam.x / scale - padW, vMaxX = (w - cam.x) / scale + padW;
    const vMinY = -cam.y / scale - padW, vMaxY = (h - cam.y) / scale + padW;

    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, w, h);

    if (scale >= 0.45) {
      const step = 36 * scale;
      if (step >= 16) {
        ctx.fillStyle = pal.isLight ? "rgba(9,9,11,0.055)" : "rgba(255,255,255,0.045)";
        for (let gx = ((cam.x % step) + step) % step; gx < w; gx += step) {
          for (let gy = ((cam.y % step) + step) % step; gy < h; gy += step) ctx.fillRect(gx, gy, 1.2, 1.2);
        }
      }
    }

    ctx.save();
    ctx.translate(cam.x, cam.y);
    ctx.scale(scale, scale);

    // 1. Frustum-culled batched edges
    const invS = 1 / Math.max(0.55, Math.min(1, scale));
    const arrowSz = Math.min(8.5, 6.5 * invS);
    const bgE: IndexedEdge[] = [], fltE: IndexedEdge[] = [], upE: IndexedEdge[] = [], dnE: IndexedEdge[] = [];
    for (const ie of cur.graphIndex.edges) {
      if (ie.maxX < vMinX || ie.minX > vMaxX || ie.maxY < vMinY || ie.minY > vMaxY) continue;
      if (focusId && ie.edge.target === focusId) upE.push(ie);
      else if (focusId && ie.edge.source === focusId) dnE.push(ie);
      else if (cur.filterActive && !hov && (cur.matchedIds.has(ie.edge.source) || cur.matchedIds.has(ie.edge.target))) fltE.push(ie);
      else bgE.push(ie);
    }
    const bgAlpha = hov ? 0.07 : cur.filterActive ? (cur.filterMode === "full" ? 0.045 : 0.2) : 0.34;
    strokeEdgeBatch(ctx, bgE, pal.edge, bgAlpha, 1.15 * invS, scale >= 0.36 && bgAlpha >= 0.12 ? arrowSz : 0);
    strokeEdgeBatch(ctx, fltE, pal.text2, cur.filterMode === "subgraph" ? 0.62 : 0.56, 1.35 * invS, scale >= 0.36 || cur.filterMode === "subgraph" ? arrowSz : 0);
    strokeEdgeBatch(ctx, upE, pal.upstream, 0.94, 2.0 / Math.max(0.5, Math.min(1, scale)), arrowSz * 1.15);
    strokeEdgeBatch(ctx, dnE, pal.downstream, 0.94, 2.0 / Math.max(0.5, Math.min(1, scale)), arrowSz * 1.15);

    // 2. Frustum-culled nodes (dimmed behind prominent)
    const dimNodes: DagNodeLayout[] = [], topNodes: DagNodeLayout[] = [];
    for (const item of cur.layout.nodes) {
      if (item.x + CARD_DAG_NODE_W < vMinX || item.x > vMaxX || item.y + HALF_H < vMinY || item.y - HALF_H > vMaxY) continue;
      const id = item.node.id;
      if (id === hov || id === cur.focusedMatchId || hovUp?.has(id) || hovDown?.has(id) || (cur.filterActive && cur.matchedIds.has(id)) || (!cur.filterActive && !hov)) {
        topNodes.push(item);
      } else dimNodes.push(item);
    }

    const drawNode = (item: DagNodeLayout) => {
      const { node, x, y } = item;
      const top = y - HALF_H, id = node.id;
      const isHov = hov === id, isFoc = cur.filterActive && cur.focusedMatchId === id;
      const isMatch = cur.filterActive && cur.matchedIds.has(id);
      const isUp = Boolean(hovUp?.has(id)), isDn = Boolean(hovDown?.has(id));
      const alpha = hov
        ? (isHov || isUp || isDn ? 1 : isMatch ? 0.55 : cur.filterActive && cur.filterMode === "full" ? 0.08 : 0.18)
        : cur.filterActive
          ? (isMatch ? 1 : cur.filterMode === "subgraph" ? 0.62 : cur.contextIds.has(id) ? 0.26 : 0.09)
          : 1;
      const dot = pal.dots[node.status] || CARD_STATUS_META[node.status]?.color || "#71717A";
      const accent = node.status === "ready" || node.status === "blocked" ? pal.text1 : dot;

      ctx.save();
      ctx.globalAlpha = alpha;
      if (isHov || isFoc || isMatch) {
        ctx.shadowColor = hexAlpha(isHov ? pal.text1 : accent, pal.isLight ? (isMatch && !isHov && !isFoc ? 0.22 : 0.28) : (isMatch && !isHov && !isFoc ? 0.34 : 0.42));
        ctx.shadowBlur = isHov || isFoc ? 16 : 10;
      }
      rrect(ctx, x, top, CARD_DAG_NODE_W, CARD_DAG_NODE_H, 14);
      ctx.fillStyle = isHov ? pal.surface3 : pal.surface2;
      ctx.fill();
      ctx.shadowBlur = 0;
      if (isMatch) {
        ctx.fillStyle = hexAlpha(accent, pal.isLight ? 0.08 : 0.11);
        ctx.fill();
      }
      if (node.status === "canceled") ctx.setLineDash([4, 3]);
      ctx.strokeStyle = isHov ? pal.text1 : isFoc || isMatch ? accent : isUp ? pal.upstream : isDn ? pal.downstream : pal.borderStrong;
      ctx.lineWidth = isFoc ? 2.4 : isHov ? 1.9 : isMatch ? 1.85 : isUp || isDn ? 1.65 : 1;
      ctx.stroke();
      if (node.status === "canceled") ctx.setLineDash([]);

      ctx.textBaseline = "middle";
      if (scale < 0.48) {
        ctx.fillStyle = dot;
        ctx.beginPath();
        ctx.arc(x + 20, y, 5.5, 0, Math.PI * 2);
        ctx.fill();
        ctx.fillStyle = pal.text1;
        ctx.font = `600 17px ${MONO_FONT}`;
        ctx.textAlign = "left";
        ctx.fillText(clip(id, 14), x + 34, y + 0.5, CARD_DAG_NODE_W - 46);
        ctx.restore();
        return;
      }
      ctx.fillStyle = dot;
      ctx.beginPath();
      ctx.arc(x + 15, top + 21, 3.6, 0, Math.PI * 2);
      ctx.fill();
      ctx.fillStyle = pal.text1;
      ctx.font = `600 12px ${MONO_FONT}`;
      ctx.textAlign = "left";
      ctx.fillText(clip(id, 16), x + 26, top + 21);
      ctx.fillStyle = pal.text3;
      ctx.font = `500 10px ${MONO_FONT}`;
      ctx.textAlign = "right";
      ctx.fillText(CARD_KIND_LABELS[node.cardKind] || node.cardKind, x + CARD_DAG_NODE_W - 12, top + 21);
      ctx.fillStyle = pal.text2;
      ctx.font = `400 11.5px ${SANS_FONT}`;
      ctx.textAlign = "left";
      ctx.fillText(clip(node.title, 15), x + 14, top + 44);
      ctx.restore();
    };
    for (const n of dimNodes) drawNode(n);
    for (const n of topNodes) drawNode(n);
    ctx.restore();

    // 3. Zoom-invariant screen-space beacons & labels in full-graph filter mode
    if (cur.filterActive && cur.filterMode === "full" && scale < 0.55 && cur.matchedIds.size > 0) {
      const placed: { x: number; y: number; w: number; h: number }[] = [];
      const showLabels = cur.matchedIds.size <= 30;
      ctx.save();
      ctx.font = `600 11px ${MONO_FONT}`;
      ctx.textBaseline = "middle";
      ctx.textAlign = "center";
      for (const id of cur.matchedIds) {
        const item = cur.layout.byId.get(id);
        if (!item) continue;
        const sx = cam.x + (item.x + CARD_DAG_NODE_W * 0.5) * scale, sy = cam.y + item.y * scale;
        if (sx < -40 || sx > w + 40 || sy < -40 || sy > h + 40) continue;
        const isFoc = cur.focusedMatchId === id || hov === id;
        const dot = pal.dots[item.node.status] || CARD_STATUS_META[item.node.status]?.color || "#3B82F6";
        const accent = item.node.status === "ready" || item.node.status === "blocked" ? pal.text1 : dot;
        ctx.beginPath();
        ctx.arc(sx, sy, isFoc ? 17 : 13, 0, Math.PI * 2);
        ctx.fillStyle = hexAlpha(accent, isFoc ? 0.28 : 0.18);
        ctx.fill();
        ctx.lineWidth = isFoc ? 2 : 1.3;
        ctx.strokeStyle = hexAlpha(accent, isFoc ? 0.95 : 0.72);
        ctx.stroke();
        ctx.beginPath();
        ctx.arc(sx, sy, isFoc ? 5.5 : 4.2, 0, Math.PI * 2);
        ctx.fillStyle = accent;
        ctx.fill();
        if (showLabels) {
          const text = clip(id, 14), tw = ctx.measureText(text).width + 14, th = 20;
          const lx = sx - tw * 0.5, ly = sy - (isFoc ? 36 : 31);
          if (isFoc || !placed.some(b => lx < b.x + b.w + 4 && lx + tw + 4 > b.x && ly < b.y + b.h + 3 && ly + th + 3 > b.y)) {
            placed.push({ x: lx, y: ly, w: tw, h: th });
            rrect(ctx, lx, ly, tw, th, 999);
            ctx.fillStyle = pal.isLight ? "rgba(255,255,255,0.94)" : "rgba(17,17,19,0.92)";
            ctx.fill();
            ctx.lineWidth = isFoc ? 1.5 : 1;
            ctx.strokeStyle = accent;
            ctx.stroke();
            ctx.fillStyle = pal.text1;
            ctx.fillText(text, sx, ly + th * 0.5 + 0.5);
          }
        }
      }
      ctx.restore();
    }
  }, []);

  const scheduleDraw = useCallback(() => {
    if (!rafRef.current) rafRef.current = requestAnimationFrame(drawFrame);
  }, [drawFrame]);

  const animateTo = useCallback((to: Cam, animate = true, dur = 260) => {
    if (!animate) {
      animRef.current = null;
      camRef.current = to;
    } else {
      animRef.current = { from: { ...camRef.current }, to, start: performance.now(), dur };
    }
    scheduleDraw();
  }, [scheduleDraw]);

  const zoomAround = useCallback((mx: number, my: number, factor: number, dx = 0, dy = 0, animate = false) => {
    const prev = animate && animRef.current ? animRef.current.to : camRef.current;
    const nextScale = Math.max(MIN_SCALE, Math.min(MAX_SCALE, prev.scale * factor));
    const ratio = nextScale / prev.scale;
    animateTo({ scale: nextScale, x: mx - (mx - (prev.x + dx)) * ratio, y: my - (my - (prev.y + dy)) * ratio }, animate, 150);
  }, [animateTo]);

  const getView = () => {
    const r = wrapRef.current?.getBoundingClientRect();
    return { w: r?.width && r.width > 120 ? r.width : sizeRef.current.w || 1200, h: r?.height && r.height > 120 ? r.height : sizeRef.current.h || 620 };
  };

  const fitNodes = useCallback((items: DagNodeLayout[], animate = false, maxFitScale = 1.05) => {
    const { w, h } = getView();
    if (!items.length) return animateTo({ x: 32, y: 24, scale: 0.9 }, animate);
    let minX = Infinity, maxX = -Infinity, minY = Infinity, maxY = -Infinity;
    for (const n of items) {
      if (n.x < minX) minX = n.x;
      if (n.x + CARD_DAG_NODE_W > maxX) maxX = n.x + CARD_DAG_NODE_W;
      if (n.y - HALF_H < minY) minY = n.y - HALF_H;
      if (n.y + HALF_H > maxY) maxY = n.y + HALF_H;
    }
    const gw = Math.max(CARD_DAG_NODE_W, maxX - minX), gh = Math.max(CARD_DAG_NODE_H, maxY - minY);
    const padX = Math.min(56, Math.max(24, w * 0.05));
    const padTop = Math.min(44, Math.max(20, h * 0.06));
    const padBot = Math.min(116, Math.max(64, h * 0.19));
    const uw = Math.max(120, w - padX * 2), uh = Math.max(120, h - padTop - padBot);
    const scale = Math.max(MIN_SCALE, Math.min(MAX_SCALE, Math.min(maxFitScale, uw / gw, uh / gh)));
    animateTo({ scale, x: padX + (uw - gw * scale) * 0.5 - minX * scale, y: padTop + (uh - gh * scale) * 0.5 - minY * scale }, animate);
  }, [animateTo]);

  const fitToAll = useCallback((animate = false) => fitNodes(propsRef.current.layout.nodes, animate, 1.05), [fitNodes]);
  const fitToIds = useCallback((ids: Set<string>, animate = true) => {
    const items = [...ids].map(id => propsRef.current.layout.byId.get(id)).filter((x): x is DagNodeLayout => Boolean(x));
    fitNodes(items.length ? items : propsRef.current.layout.nodes, animate, items.length <= 2 ? 1.0 : 1.05);
  }, [fitNodes]);
  const flyToCard = useCallback((id: string, animate = true) => {
    const item = propsRef.current.layout.byId.get(id);
    if (!item) return;
    const { w, h } = getView();
    const s = camRef.current.scale < 0.72 ? 0.96 : Math.min(1.18, Math.max(0.88, camRef.current.scale));
    const cy = Math.max(80, (h - Math.min(96, h * 0.15)) * 0.5);
    animateTo({ scale: s, x: w * 0.5 - (item.x + CARD_DAG_NODE_W * 0.5) * s, y: cy - item.y * s }, animate, 280);
  }, [animateTo]);
  const zoomIn = useCallback(() => { const { w, h } = getView(); zoomAround(w * 0.5, h * 0.5, 1.25, 0, 0, true); }, [zoomAround]);
  const zoomOut = useCallback(() => { const { w, h } = getView(); zoomAround(w * 0.5, h * 0.5, 0.8, 0, 0, true); }, [zoomAround]);

  useImperativeHandle(ref, () => ({ fitToAll, fitToIds, flyToCard, zoomIn, zoomOut }), [fitToAll, fitToIds, flyToCard, zoomIn, zoomOut]);

  const hitTest = useCallback((clientX: number, clientY: number): DagNodeLayout | null => {
    const el = wrapRef.current;
    if (!el) return null;
    const rect = el.getBoundingClientRect(), sx = clientX - rect.left, sy = clientY - rect.top;
    const cam = camRef.current, cur = propsRef.current;
    if (cur.filterActive && cur.filterMode === "full" && cam.scale < 0.55 && cur.matchedIds.size > 0) {
      let best: DagNodeLayout | null = null, bestD2 = 484;
      for (const id of cur.matchedIds) {
        const it = cur.layout.byId.get(id);
        if (!it) continue;
        const d2 = (sx - (cam.x + (it.x + CARD_DAG_NODE_W * 0.5) * cam.scale)) ** 2 + (sy - (cam.y + it.y * cam.scale)) ** 2;
        if (d2 <= bestD2) { bestD2 = d2; best = it; }
      }
      if (best) return best;
    }
    const wx = (sx - cam.x) / cam.scale, wy = (sy - cam.y) / cam.scale;
    const bucket = cur.graphIndex.grid.get(`${Math.floor(wx / GRID_W)},${Math.floor(wy / GRID_H)}`);
    if (!bucket) return null;
    for (let i = bucket.length - 1; i >= 0; i--) {
      const n = bucket[i]!;
      if (wx >= n.x && wx <= n.x + CARD_DAG_NODE_W && wy >= n.y - HALF_H && wy <= n.y + HALF_H) return n;
    }
    return null;
  }, []);

  useEffect(() => {
    const el = wrapRef.current, canvas = canvasRef.current;
    if (!el || !canvas) return;
    const sync = () => {
      const r = el.getBoundingClientRect(), w = Math.max(1, Math.round(r.width)), h = Math.max(1, Math.round(r.height));
      const dpr = Math.min(2.5, window.devicePixelRatio || 1);
      sizeRef.current = { w, h, dpr };
      if (canvas.width !== Math.round(w * dpr) || canvas.height !== Math.round(h * dpr)) {
        canvas.width = Math.round(w * dpr);
        canvas.height = Math.round(h * dpr);
      }
      paletteRef.current = readPalette(el);
      scheduleDraw();
    };
    sync();
    const ro = new ResizeObserver(sync);
    ro.observe(el);
    const mo = new MutationObserver(() => { paletteRef.current = readPalette(el); scheduleDraw(); });
    mo.observe(document.documentElement, { attributes: true, attributeFilter: ["data-theme"] });
    return () => { ro.disconnect(); mo.disconnect(); };
  }, [scheduleDraw]);

  useEffect(() => {
    const el = wrapRef.current;
    if (!el) return;
    const tracker = trackerRef.current;
    const clear = () => { tracker.clear(); dragRef.current.active = false; dragRef.current.captured = false; };
    return bindTouchAndWindowReset(el, {
      onWheel: (e: WheelEvent) => {
        e.preventDefault();
        e.stopPropagation();
        const r = el.getBoundingClientRect();
        zoomAround(e.clientX - r.left, e.clientY - r.top, Math.exp(-Math.max(-180, Math.min(180, e.deltaY)) * 0.0014));
      },
      onWindowPointerEnd: (e: PointerEvent) => {
        if (!tracker.delete(e.pointerId)) return;
        if (tracker.size >= 2) tracker.resetPinchAnchor();
        else if (tracker.size === 0) clear();
      },
      onReset: clear,
    });
  }, [zoomAround]);

  useEffect(() => {
    if (hoveredRef.current && !layout.byId.has(hoveredRef.current)) {
      hoveredRef.current = null;
      propsRef.current.onHoverChange?.(null);
    }
    scheduleDraw();
  }, [layout, filterActive, filterMode, matchedIds, contextIds, focusedMatchId, scheduleDraw]);

  useEffect(() => () => { if (rafRef.current) cancelAnimationFrame(rafRef.current); }, []);

  const onPointerDown = (e: ReactPointerEvent<HTMLDivElement>) => {
    if ((e.target as HTMLElement).closest("button")) return;
    if (e.pointerType === "touch") e.preventDefault();
    animRef.current = null;
    const tr = trackerRef.current;
    tr.set(e.pointerId, e.clientX, e.clientY);
    if (tr.size >= 2) {
      tr.hadMultiTouch = true;
      dragRef.current.active = false;
      dragRef.current.moved = true;
      tr.resetPinchAnchor();
      return;
    }
    tr.hadMultiTouch = false;
    dragRef.current = { active: true, captured: false, pointerId: e.pointerId, sx: e.clientX, sy: e.clientY, px: camRef.current.x, py: camRef.current.y, moved: false };
  };

  const onPointerMove = (e: ReactPointerEvent<HTMLDivElement>) => {
    const tr = trackerRef.current;
    if (tr.has(e.pointerId)) tr.set(e.pointerId, e.clientX, e.clientY);
    if (tr.size >= 2) {
      const step = tr.stepPinch();
      if (step && step.prevDist >= 10 && step.curDist >= 10) {
        const r = e.currentTarget.getBoundingClientRect();
        zoomAround(step.curMidX - r.left, step.curMidY - r.top, clampPinchRatio(step.curDist / step.prevDist), step.mdx, step.mdy);
      }
      return;
    }
    if (dragRef.current.active && dragRef.current.pointerId === e.pointerId && !tr.hadMultiTouch) {
      const dx = e.clientX - dragRef.current.sx, dy = e.clientY - dragRef.current.sy;
      if (!dragRef.current.moved && Math.hypot(dx, dy) <= 4) return;
      if (!dragRef.current.captured && e.pointerType !== "touch") {
        try { e.currentTarget.setPointerCapture(e.pointerId); dragRef.current.captured = true; } catch { /* ignore */ }
      }
      dragRef.current.moved = true;
      camRef.current = { ...camRef.current, x: dragRef.current.px + dx, y: dragRef.current.py + dy };
      if (wrapRef.current) wrapRef.current.style.cursor = "grabbing";
      scheduleDraw();
      return;
    }
    if (e.pointerType !== "touch") {
      const nextId = hitTest(e.clientX, e.clientY)?.node.id || null;
      if (wrapRef.current) wrapRef.current.style.cursor = nextId ? "pointer" : "grab";
      if (nextId !== hoveredRef.current) {
        hoveredRef.current = nextId;
        propsRef.current.onHoverChange?.(nextId);
        scheduleDraw();
      }
    }
  };

  const onPointerUp = (e: ReactPointerEvent<HTMLDivElement>) => {
    const wasDrag = dragRef.current.active && dragRef.current.pointerId === e.pointerId;
    const moved = dragRef.current.moved;
    const tr = trackerRef.current;
    tr.delete(e.pointerId);
    if (dragRef.current.captured && e.currentTarget.hasPointerCapture(e.pointerId)) {
      try { e.currentTarget.releasePointerCapture(e.pointerId); } catch { /* ignore */ }
    }
    if (tr.size >= 2) { tr.resetPinchAnchor(); return; }
    const hadMulti = tr.hadMultiTouch;
    dragRef.current.active = false;
    dragRef.current.captured = false;
    tr.prevDist = 0;
    if (tr.size === 0) tr.hadMultiTouch = false;
    if (wasDrag && !moved && !hadMulti && !(e.target as HTMLElement).closest("button")) {
      const hit = hitTest(e.clientX, e.clientY);
      if (hit) propsRef.current.onOpenDossier(hit.node.id);
    }
    if (wrapRef.current) wrapRef.current.style.cursor = hoveredRef.current ? "pointer" : "grab";
  };

  const onPointerLeave = () => {
    if (hoveredRef.current) {
      hoveredRef.current = null;
      propsRef.current.onHoverChange?.(null);
      scheduleDraw();
    }
  };

  return (
    <div
      ref={wrapRef}
      className="vl-dag-canvas-wrap"
      onMouseDown={e => { if (e.button === 1 || e.button === 2) e.preventDefault(); }}
      onPointerDown={onPointerDown}
      onPointerMove={onPointerMove}
      onPointerUp={onPointerUp}
      onPointerCancel={onPointerUp}
      onLostPointerCapture={onPointerUp}
      onPointerLeave={onPointerLeave}
      onContextMenu={e => e.preventDefault()}
    >
      <canvas ref={canvasRef} className="vl-dag-canvas" role="img" aria-label="2D 卡片依赖拓扑图" />
      <div className="vl-dag-controls vl-glass">
        {filterActive && filterMode === "full" && matchedIds.size > 0 && (
          <button type="button" className="icon-button" onClick={() => fitToIds(matchedIds, true)} title="聚焦匹配卡片" aria-label="聚焦匹配卡片">
            <Crosshair size={14} />
          </button>
        )}
        <button type="button" className="icon-button" onClick={zoomIn} title="放大" aria-label="放大"><Plus size={14} /></button>
        <button type="button" className="icon-button" onClick={zoomOut} title="缩小" aria-label="缩小"><Minus size={14} /></button>
        <button type="button" className="icon-button" onClick={() => fitToAll(true)} title="适应画布" aria-label="适应画布"><Maximize2 size={14} /></button>
      </div>
    </div>
  );
});
