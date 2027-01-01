import {
  forwardRef,
  useCallback,
  useEffect,
  useImperativeHandle,
  useMemo,
  useRef,
  useState,
  type PointerEvent as ReactPointerEvent,
} from "react";
import { Crosshair, Map as MapIcon } from "lucide-react";
import { CARD_KIND_LABELS, CARD_STATUS_META, isDebrisCard } from "../domain";
import { DagZoomControls } from "../FormControls";
import { computeZoomAround, createPanZoom2DController, type PanZoom2D } from "../pointerGestures";
import { computeBounds2D } from "../usePanZoom2D";
import type { NodeStatus } from "../schema";
import {
  CARD_DAG_NODE_H,
  CARD_DAG_NODE_W,
  type DagEdgeLayout,
  type DagLayoutResult,
  type DagNodeLayout,
} from "./cosmosLayout";

export interface CardDagCanvasHandle {
  fitToAll: (animate?: boolean, preferLegible?: boolean) => void;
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

type Cam = PanZoom2D;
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
  softFills: Record<NodeStatus, string>;
  focusFills: Record<NodeStatus, string>;
};

const CALM_STATUSES = new Set<NodeStatus>(["completed", "ready", "blocked", "canceled"]);

const MIN_SCALE = 0.04;
const MAX_SCALE = 2.4;
const HALF_H = CARD_DAG_NODE_H * 0.5;
const GRID_W = 280;
const GRID_H = 120;
const MAX_BULK_BEACONS = 120;
const MONO_FONT = 'ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace';
const SANS_FONT = 'system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif';

function parseHexRgb(c: string): [number, number, number] | null {
  const m = /^#([0-9a-f]{6})$/i.exec(c.trim());
  if (!m) return null;
  const n = parseInt(m[1]!, 16);
  return [(n >> 16) & 255, (n >> 8) & 255, n & 255];
}

function blendHex(base: string, accent: string, t: number): string {
  const b = parseHexRgb(base), a = parseHexRgb(accent);
  if (!b || !a) return base;
  const mix = (i: number) => Math.round(b[i]! + (a[i]! - b[i]!) * t);
  return `rgb(${mix(0)},${mix(1)},${mix(2)})`;
}

function readPalette(el: HTMLElement | null): Palette {
  const isLight = document.documentElement.getAttribute("data-theme") === "light";
  const cs = getComputedStyle(el || document.documentElement);
  const v = (k: string, d: string, l = d) => cs.getPropertyValue(k).trim() || (isLight ? l : d);
  const text1 = v("--text-1", "#EEF1F5", "#1D232B");
  const dots: Record<NodeStatus, string> = {
    completed: v("--dot-completed", "#4FA893", "#2F7D6D"),
    active: v("--dot-active", "#7EA6C2", "#4A6B82"),
    ready: v("--dot-ready", "#EEF1F5", "#434D5A"),
    blocked: isLight ? "#5A6673" : v("--dot-blocked", "#7C8798", "#5A6673"),
    pending_approval: v("--dot-pending", "#DFA55B", "#B87333"),
    needs_human_review: v("--dot-pending", "#DFA55B", "#B87333"),
    error: v("--dot-error", "#D96B5A", "#A63D2F"),
    canceled: isLight ? "#98A2B2" : v("--dot-canceled", "#5A6673", "#98A2B2"),
  };
  const baseBg = isLight ? "#FFFFFF" : "#13161B";
  const softT = isLight ? 0.075 : 0.085;
  const focusT = isLight ? 0.16 : 0.19;
  const softFills = {} as Record<NodeStatus, string>;
  const focusFills = {} as Record<NodeStatus, string>;
  for (const st of Object.keys(dots) as NodeStatus[]) {
    const accent = st === "ready" ? text1 : dots[st];
    softFills[st] = blendHex(baseBg, accent, st === "ready" && !isLight ? 0.055 : softT);
    focusFills[st] = blendHex(baseBg, accent, st === "ready" && !isLight ? 0.11 : focusT);
  }
  return {
    isLight,
    surface2: baseBg,
    surface3: v("--surface-3", "#22262E", "#E3E7ED"),
    borderStrong: isLight ? "rgba(29,35,43,0.22)" : "rgba(238,241,245,0.20)",
    text1,
    text2: isLight ? v("--text-2", "#434D5A") : "#C4CCD8",
    text3: isLight ? v("--text-3", "#586270") : "#98A2B2",
    edge: isLight ? "rgba(29,35,43,0.34)" : "rgba(238,241,245,0.36)",
    upstream: isLight ? "#4A6B82" : "#7EA6C2",
    downstream: isLight ? "#2F7D6D" : "#4FA893",
    dots,
    softFills,
    focusFills,
  };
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

const clipToWidth = (ctx: CanvasRenderingContext2D, s: string, maxW: number) => {
  if (ctx.measureText(s).width <= maxW) return s;
  let lo = 1, hi = s.length;
  while (lo < hi) {
    const mid = (lo + hi + 1) >> 1;
    if (ctx.measureText(`${s.slice(0, mid)}…`).width <= maxW) lo = mid;
    else hi = mid - 1;
  }
  return `${s.slice(0, lo)}…`;
};
const clipMiddleToWidth = (ctx: CanvasRenderingContext2D, s: string, maxW: number) => {
  if (ctx.measureText(s).width <= maxW) return s;
  let lo = 7, hi = s.length - 1;
  while (lo < hi) {
    const mid = (lo + hi + 1) >> 1;
    const tail = Math.max(4, Math.floor(mid * 0.56));
    const head = Math.max(3, mid - tail);
    if (ctx.measureText(`${s.slice(0, head)}…${s.slice(-tail)}`).width <= maxW) lo = mid;
    else hi = mid - 1;
  }
  const tail = Math.max(4, Math.floor(lo * 0.56));
  const head = Math.max(3, lo - tail);
  return `${s.slice(0, head)}…${s.slice(-tail)}`;
};
const clipMiddle = (s: string, max: number) => {
  if (s.length <= max) return s;
  const tail = Math.max(6, Math.floor((max - 1) * 0.56));
  const head = Math.max(4, max - 1 - tail);
  return `${s.slice(0, head)}…${s.slice(-tail)}`;
};

function statusAccent(pal: Palette, status: NodeStatus, fallback = "#71717A") {
  const dot = pal.dots[status] || CARD_STATUS_META[status]?.color || fallback;
  return { dot, accent: status === "ready" ? pal.text1 : dot };
}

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
  const minimapRef = useRef<{ x: number; y: number; w: number; h: number; minX: number; minY: number; ms: number; ox: number; oy: number } | null>(null);
  const [showMinimap, setShowMinimap] = useState(false);
  const showMinimapRef = useRef(false);
  showMinimapRef.current = showMinimap;
  const [minimapApplicable, setMinimapApplicable] = useState(false);
  const minimapApplicableRef = useRef(false);
  const beaconHitsRef = useRef<{ id: string; x: number; y: number; w: number; h: number }[]>([]);

  const graphIndex = useMemo(() => {
    const grid = new Map<string, DagNodeLayout[]>();
    const up = new Map<string, Set<string>>();
    const down = new Map<string, Set<string>>();
    let minX = Infinity, maxX = -Infinity, minY = Infinity, maxY = -Infinity;
    for (const item of layout.nodes) {
      if (item.x < minX) minX = item.x;
      if (item.x + CARD_DAG_NODE_W > maxX) maxX = item.x + CARD_DAG_NODE_W;
      if (item.y - HALF_H < minY) minY = item.y - HALF_H;
      if (item.y + HALF_H > maxY) maxY = item.y + HALF_H;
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
      let eMinX = Math.min(s.x + CARD_DAG_NODE_W, t.x), eMaxX = Math.max(s.x + CARD_DAG_NODE_W, t.x);
      let eMinY = Math.min(s.y, t.y), eMaxY = Math.max(s.y, t.y);
      if (edge.waypoints) {
        for (const wp of edge.waypoints) {
          eMinX = Math.min(eMinX, wp.x);
          eMaxX = Math.max(eMaxX, wp.x + CARD_DAG_NODE_W);
          eMinY = Math.min(eMinY, wp.y);
          eMaxY = Math.max(eMaxY, wp.y);
        }
      }
      edges.push({ edge, s, t, minX: eMinX, minY: eMinY, maxX: eMaxX, maxY: eMaxY });
    }
    const bounds = layout.nodes.length ? { minX, maxX, minY, maxY } : null;
    return { grid, up, down, edges, bounds };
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
        ctx.fillStyle = pal.isLight ? "rgba(29,35,43,0.065)" : "rgba(238,241,245,0.045)";
        for (let gx = ((cam.x % step) + step) % step; gx < w; gx += step) {
          for (let gy = ((cam.y % step) + step) % step; gy < h; gy += step) ctx.fillRect(gx, gy, 1.1, 1.1);
        }
      }
    }

    ctx.save();
    ctx.translate(cam.x, cam.y);
    ctx.scale(scale, scale);

    // 1. Frustum-culled batched edges
    const invS = 1 / Math.max(0.55, Math.min(1, scale));
    const arrowSz = Math.min(8.5, 6.5 * invS);
    const bgE: IndexedEdge[] = [], debrisE: IndexedEdge[] = [], fltE: IndexedEdge[] = [], upE: IndexedEdge[] = [], dnE: IndexedEdge[] = [];
    for (const ie of cur.graphIndex.edges) {
      if (ie.maxX < vMinX || ie.minX > vMaxX || ie.maxY < vMinY || ie.minY > vMaxY) continue;
      if (focusId && ie.edge.target === focusId) upE.push(ie);
      else if (focusId && ie.edge.source === focusId) dnE.push(ie);
      else if (cur.filterActive && !hov && (cur.matchedIds.has(ie.edge.source) || cur.matchedIds.has(ie.edge.target))) fltE.push(ie);
      else if (!hov && !cur.filterActive && (isDebrisCard(ie.s.node) || isDebrisCard(ie.t.node))) debrisE.push(ie);
      else bgE.push(ie);
    }
    const bgAlpha = hov
      ? 0.14
      : cur.filterActive
        ? (cur.filterMode === "full" ? 0.16 : 0.28)
        : (pal.isLight ? 0.30 : 0.40);
    strokeEdgeBatch(ctx, debrisE, pal.edge, pal.isLight ? 0.14 : 0.20, 0.95 * invS, 0);
    strokeEdgeBatch(ctx, bgE, pal.edge, bgAlpha, 1.0 * invS, scale >= 0.40 && bgAlpha >= 0.14 ? arrowSz : 0);
    strokeEdgeBatch(ctx, fltE, pal.text2, cur.filterMode === "subgraph" ? 0.56 : 0.50, 1.25 * invS, scale >= 0.36 || (cur.filterMode === "subgraph" && fltE.length <= 80) ? arrowSz : 0);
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
      const baseAlpha = hov
        ? (isHov || isUp || isDn ? 1 : isMatch ? 0.68 : cur.filterActive && cur.filterMode === "full" ? (pal.isLight ? 0.38 : 0.24) : (pal.isLight ? 0.42 : 0.26))
        : cur.filterActive
          ? (isMatch
            ? 1
            : cur.filterMode === "subgraph"
              ? 0.72
              : pal.isLight
                ? (cur.contextIds.has(id) ? 0.60 : 0.44)
                : (cur.contextIds.has(id) ? 0.44 : 0.28))
          : 1;
      const isDeemphasized = isDebrisCard(node);
      const isSpotlight = !isDeemphasized && (isMatch || isFoc || !CALM_STATUSES.has(node.status));
      const alpha = !hov && !isMatch && isDeemphasized ? baseAlpha * (pal.isLight ? 0.80 : 0.76) : baseAlpha;
      const { dot, accent } = statusAccent(pal, node.status);

      const isTinted = !isHov && !isDeemphasized && (isMatch || !cur.filterActive);

      ctx.save();
      ctx.globalAlpha = alpha;
      // Soft CatNote-inspired double-ring halo on hover / focused match
      if (isHov || isFoc) {
        const haloColor = isHov ? pal.text1 : accent;
        ctx.save();
        ctx.globalAlpha = alpha * (pal.isLight ? 0.065 : 0.10);
        ctx.fillStyle = haloColor;
        rrect(ctx, x - 7, top - 7, CARD_DAG_NODE_W + 14, CARD_DAG_NODE_H + 14, 13);
        ctx.fill();
        ctx.globalAlpha = alpha * (pal.isLight ? 0.13 : 0.19);
        rrect(ctx, x - 3.5, top - 3.5, CARD_DAG_NODE_W + 7, CARD_DAG_NODE_H + 7, 10);
        ctx.fill();
        ctx.restore();
      }
      rrect(ctx, x, top, CARD_DAG_NODE_W, CARD_DAG_NODE_H, 7);
      ctx.fillStyle = isHov
        ? pal.surface3
        : isTinted
          ? (isSpotlight ? pal.focusFills[node.status] : pal.softFills[node.status])
          : isDeemphasized && pal.isLight
            ? "#F0F2F5"
            : pal.surface2;
      ctx.fill();
      if (isDeemphasized) ctx.setLineDash([4, 3]);
      ctx.strokeStyle = isHov
        ? pal.text1
        : isFoc || isMatch
          ? accent
          : isUp
            ? pal.upstream
            : isDn
              ? pal.downstream
              : isSpotlight
                ? hexAlpha(dot, pal.isLight ? 0.78 : 0.72)
                : isTinted
                  ? hexAlpha(dot, pal.isLight ? 0.34 : 0.32)
                  : isDeemphasized
                    ? (pal.isLight ? "rgba(88, 98, 112, 0.38)" : "rgba(152, 162, 178, 0.36)")
                    : pal.borderStrong;
      ctx.lineWidth = isFoc ? 1.9 : isHov ? 1.65 : isMatch ? 1.55 : isUp || isDn ? 1.5 : (scale < 0.48 ? Math.min(2.6, 1.25 / Math.max(0.2, scale)) : isSpotlight ? 1.25 : 1.0);
      ctx.stroke();
      if (isDeemphasized) ctx.setLineDash([]);

      ctx.textBaseline = "middle";
      if (scale < 0.48) {
        const dotR = Math.min(15, Math.max(6, 2.6 / Math.max(0.14, scale)));
        ctx.beginPath();
        ctx.arc(x + 22, y, dotR, 0, Math.PI * 2);
        if (node.status === "blocked") {
          ctx.strokeStyle = pal.text2;
          ctx.lineWidth = Math.max(1.8, dotR * 0.28);
          ctx.stroke();
        } else {
          ctx.fillStyle = isDeemphasized ? hexAlpha(dot, 0.55) : dot;
          ctx.fill();
        }
        ctx.fillStyle = isDeemphasized && pal.isLight && !isHov && !isMatch ? pal.text2 : pal.text1;
        ctx.font = `600 17px ${MONO_FONT}`;
        ctx.textAlign = "left";
        ctx.fillText(clipMiddle(id, 20), x + 32 + dotR, y + 0.5, CARD_DAG_NODE_W - 44 - dotR);
        ctx.restore();
        return;
      }
      const kindText = CARD_KIND_LABELS[node.cardKind] || node.cardKind;
      ctx.beginPath();
      ctx.arc(x + 15, top + 21, 3.6, 0, Math.PI * 2);
      if (node.status === "blocked") {
        ctx.strokeStyle = pal.text2;
        ctx.lineWidth = 1.5;
        ctx.stroke();
      } else {
        ctx.fillStyle = isDeemphasized ? hexAlpha(dot, 0.55) : dot;
        ctx.fill();
      }
      ctx.fillStyle = pal.text3;
      ctx.font = `500 10px ${MONO_FONT}`;
      ctx.textAlign = "right";
      const kindW = ctx.measureText(kindText).width;
      ctx.fillText(kindText, x + CARD_DAG_NODE_W - 12, top + 21);
      ctx.fillStyle = isDeemphasized && pal.isLight && !isHov && !isMatch ? pal.text2 : pal.text1;
      ctx.font = `600 12px ${MONO_FONT}`;
      ctx.textAlign = "left";
      ctx.fillText(clipMiddleToWidth(ctx, id, Math.max(88, CARD_DAG_NODE_W - 44 - kindW)), x + 26, top + 21);
      ctx.fillStyle = pal.isLight && (isTinted || isFoc || isHov) ? "#1D232B" : pal.text2;
      ctx.font = `400 11.5px ${SANS_FONT}`;
      ctx.textAlign = "left";
      ctx.fillText(clipToWidth(ctx, node.title, CARD_DAG_NODE_W - 28), x + 14, top + 44);
      ctx.restore();
    };
    for (const n of dimNodes) drawNode(n);
    for (const n of topNodes) drawNode(n);
    ctx.restore();

    // 3. Zoom-invariant screen-space beacons & labels in full-graph filter mode
    beaconHitsRef.current = [];
    if (cur.filterActive && cur.filterMode === "full" && scale < 0.55 && cur.matchedIds.size > 0) {
      const rawIds: string[] =
        cur.matchedIds.size <= MAX_BULK_BEACONS
          ? [...cur.matchedIds]
          : cur.focusedMatchId && cur.matchedIds.has(cur.focusedMatchId)
            ? [cur.focusedMatchId]
            : [];
      const beaconIds = cur.focusedMatchId && rawIds.includes(cur.focusedMatchId)
        ? [cur.focusedMatchId, ...rawIds.filter(id => id !== cur.focusedMatchId)]
        : rawIds;
      const placed: { x: number; y: number; w: number; h: number }[] = [];
      const showLabels = cur.matchedIds.size <= 30;
      const MAX_PILLS = 6;
      const nodeRects = beaconIds.map(bid => {
        const it = cur.layout.byId.get(bid);
        if (!it) return null;
        const ncx = cam.x + (it.x + CARD_DAG_NODE_W * 0.5) * scale;
        const ncy = cam.y + it.y * scale;
        const nw = Math.max(18, CARD_DAG_NODE_W * scale);
        const nh = Math.max(14, CARD_DAG_NODE_H * scale);
        return { id: bid, x: ncx - nw * 0.5, y: ncy - nh * 0.5, w: nw, h: nh };
      }).filter((x): x is { id: string; x: number; y: number; w: number; h: number } => Boolean(x));
      ctx.save();
      ctx.font = `600 11px ${MONO_FONT}`;
      ctx.textBaseline = "middle";
      ctx.textAlign = "center";
      for (const id of beaconIds) {
        const item = cur.layout.byId.get(id);
        if (!item) continue;
        const sx = cam.x + (item.x + CARD_DAG_NODE_W * 0.5) * scale, sy = cam.y + item.y * scale;
        if (sx < -40 || sx > w + 40 || sy < -40 || sy > h + 40) continue;
        const isFoc = cur.focusedMatchId === id || hov === id;
        const { accent } = statusAccent(pal, item.node.status, "#7EA6C2");
        if (scale >= 0.22) {
          const rw = CARD_DAG_NODE_W * scale + (isFoc ? 10 : 7);
          const rh = CARD_DAG_NODE_H * scale + (isFoc ? 10 : 7);
          rrect(ctx, sx - rw * 0.5, sy - rh * 0.5, rw, rh, Math.min(12, Math.max(5, 14 * scale + 3)));
          ctx.lineWidth = isFoc ? 2.4 : 1.7;
          ctx.strokeStyle = hexAlpha(accent, isFoc ? 0.96 : 0.78);
          ctx.stroke();
        } else {
          ctx.beginPath();
          ctx.arc(sx, sy, isFoc ? 13 : 9, 0, Math.PI * 2);
          ctx.lineWidth = isFoc ? 2.2 : 1.5;
          ctx.strokeStyle = hexAlpha(accent, isFoc ? 0.95 : 0.78);
          ctx.stroke();
        }
        if (showLabels && (isFoc || placed.length < MAX_PILLS)) {
          const text = clipMiddle(id, 16), tw = ctx.measureText(text).width + 14, th = 20;
          const halfNodeH = scale >= 0.22 ? CARD_DAG_NODE_H * scale * 0.5 + 8 : (isFoc ? 18 : 14);
          const halfNodeW = scale >= 0.22 ? CARD_DAG_NODE_W * scale * 0.5 + 8 : (isFoc ? 18 : 14);
          const cands: [number, number][] = [
            [sx - tw * 0.5, sy - halfNodeH - th],
            [sx - tw * 0.5, sy + halfNodeH],
            [sx + halfNodeW, sy - th * 0.5],
          ];
          let chosen: [number, number] | null = null;
          for (const [rawLx, rawLy] of cands) {
            const lx = Math.max(8, Math.min(Math.max(8, w - tw - 56), rawLx));
            const ly = Math.max(8, Math.min(Math.max(8, h - th - 54), rawLy));
            const hitsPlaced = placed.some(b => lx < b.x + b.w + 6 && lx + tw + 6 > b.x && ly < b.y + b.h + 5 && ly + th + 5 > b.y);
            const hitsNode = nodeRects.some(b => b.id !== id && lx < b.x + b.w + 4 && lx + tw + 4 > b.x && ly < b.y + b.h + 4 && ly + th + 4 > b.y);
            if (!hitsPlaced && (!hitsNode || isFoc)) { chosen = [lx, ly]; break; }
          }
          if (chosen) {
            const [lx, ly] = chosen;
            placed.push({ x: lx, y: ly, w: tw, h: th });
            beaconHitsRef.current.push({ id, x: lx, y: ly, w: tw, h: th });
            rrect(ctx, lx, ly, tw, th, 999);
            ctx.fillStyle = pal.isLight ? "rgba(255,255,255,0.96)" : "rgba(18,20,24,0.94)";
            ctx.fill();
            ctx.lineWidth = isFoc ? 1.5 : 1;
            ctx.strokeStyle = accent;
            ctx.stroke();
            ctx.fillStyle = pal.text1;
            ctx.fillText(text, lx + tw * 0.5, ly + th * 0.5 + 0.5);
          }
        }
      }
      ctx.restore();
    }

    // 4. Interactive Canvas Minimap for large graphs when zoomed into a sub-region
    const bounds = cur.graphIndex.bounds;
    let eligible = false;
    if (bounds && cur.layout.nodes.length > 40 && w >= 420 && h >= 280) {
      const gw = Math.max(1, bounds.maxX - bounds.minX);
      const gh = Math.max(1, bounds.maxY - bounds.minY);
      eligible = !(w / scale >= gw * 0.95 && h / scale >= gh * 0.95);
    }
    if (eligible !== minimapApplicableRef.current) {
      minimapApplicableRef.current = eligible;
      setMinimapApplicable(eligible);
    }
    if (eligible && showMinimapRef.current && bounds) {
      const gw = Math.max(1, bounds.maxX - bounds.minX);
      const gh = Math.max(1, bounds.maxY - bounds.minY);
      const mw = 168, mh = 104, pad = 8;
      const mx = 12, my = h - mh - 12;
      const ms = Math.min((mw - pad * 2) / gw, (mh - pad * 2) / gh);
      const ox = mx + (mw - gw * ms) * 0.5;
      const oy = my + (mh - gh * ms) * 0.5;
      minimapRef.current = { x: mx, y: my, w: mw, h: mh, minX: bounds.minX, minY: bounds.minY, ms, ox, oy };
      ctx.save();
      rrect(ctx, mx, my, mw, mh, 8);
      ctx.shadowColor = pal.isLight ? "rgba(29,35,43,0.10)" : "rgba(0,0,0,0.42)";
      ctx.shadowBlur = 12;
      ctx.fillStyle = pal.isLight ? "rgba(255,255,255,0.96)" : "rgba(18,20,24,0.96)";
      ctx.fill();
      ctx.shadowBlur = 0;
      ctx.shadowColor = "transparent";
      ctx.lineWidth = 1;
      ctx.strokeStyle = pal.borderStrong;
      ctx.stroke();
      ctx.clip();
      for (const n of cur.layout.nodes) {
        const nx = ox + (n.x - bounds.minX) * ms;
        const ny = oy + (n.y - HALF_H - bounds.minY) * ms;
        const nw = Math.max(2, CARD_DAG_NODE_W * ms);
        const nh = Math.max(1.5, CARD_DAG_NODE_H * ms);
        ctx.fillStyle = pal.dots[n.node.status] || pal.text3;
        ctx.globalAlpha = cur.filterActive && !cur.matchedIds.has(n.node.id) ? 0.22 : 0.78;
        ctx.fillRect(nx, ny, nw, nh);
      }
      const vx = ox + (-cam.x / scale - bounds.minX) * ms;
      const vy = oy + (-cam.y / scale - bounds.minY) * ms;
      const vw = (w / scale) * ms;
      const vh = (h / scale) * ms;
      ctx.globalAlpha = 1;
      ctx.fillStyle = pal.isLight ? "rgba(29,35,43,0.08)" : "rgba(238,241,245,0.10)";
      ctx.fillRect(vx, vy, vw, vh);
      ctx.lineWidth = 1.25;
      ctx.strokeStyle = pal.text1;
      ctx.strokeRect(vx, vy, vw, vh);
      ctx.restore();
    } else {
      minimapRef.current = null;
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
    animateTo(computeZoomAround(prev, mx, my, factor, MIN_SCALE, MAX_SCALE, dx, dy), animate, 150);
  }, [animateTo]);

  const getView = () => {
    const r = wrapRef.current?.getBoundingClientRect();
    return { w: r?.width && r.width > 120 ? r.width : sizeRef.current.w || 1200, h: r?.height && r.height > 120 ? r.height : sizeRef.current.h || 620 };
  };

  const fitNodes = useCallback((items: DagNodeLayout[], animate = false, maxFitScale = 1.05, preferLegible = false) => {
    const { w, h } = getView();
    if (!items.length) return animateTo({ x: 32, y: 24, scale: 0.9 }, animate);
    const { minX, maxX, minY, maxY } = computeBounds2D(items, CARD_DAG_NODE_W, CARD_DAG_NODE_H, true);
    const gw = Math.max(CARD_DAG_NODE_W, maxX - minX), gh = Math.max(CARD_DAG_NODE_H, maxY - minY);
    const padX = Math.min(48, Math.max(20, w * 0.04));
    const padTop = Math.min(36, Math.max(18, h * 0.04));
    const padBot = Math.min(72, Math.max(52, h * 0.1));
    const uw = Math.max(120, w - padX * 2), uh = Math.max(120, h - padTop - padBot);
    const scale = Math.max(MIN_SCALE, Math.min(MAX_SCALE, Math.min(maxFitScale, uw / gw, uh / gh)));
    if (preferLegible && items.length > 80 && scale < 0.36) {
      const anchor =
        items.find(n => n.node.cardKind === "TERMINAL") ||
        items.find(n => n.node.cardKind === "GENESIS") ||
        items.find(n => n.node.status === "active" || n.node.status === "ready") ||
        items[0]!;
      const legibleScale = 0.56;
      animateTo({
        scale: legibleScale,
        x: w * 0.5 - (anchor.x + CARD_DAG_NODE_W * 0.5) * legibleScale,
        y: h * 0.48 - anchor.y * legibleScale,
      }, animate);
      return;
    }
    const x = gw * scale <= uw ? padX + (uw - gw * scale) * 0.5 - minX * scale : padX - minX * scale;
    const y = gh * scale <= uh ? padTop + (uh - gh * scale) * 0.5 - minY * scale : padTop - minY * scale;
    animateTo({ scale, x, y }, animate);
  }, [animateTo]);

  const fitToAll = useCallback((animate = false, preferLegible = false) => fitNodes(propsRef.current.layout.nodes, animate, 1.05, preferLegible), [fitNodes]);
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
  const zoomIn = useCallback(() => { const { w, h } = getView(); zoomAround(w * 0.5, h * 0.5, 1.35, 0, 0, true); }, [zoomAround]);
  const zoomOut = useCallback(() => { const { w, h } = getView(); zoomAround(w * 0.5, h * 0.5, 0.74, 0, 0, true); }, [zoomAround]);

  useImperativeHandle(ref, () => ({ fitToAll, fitToIds, flyToCard, zoomIn, zoomOut }), [fitToAll, fitToIds, flyToCard, zoomIn, zoomOut]);

  const hitTest = useCallback((clientX: number, clientY: number): DagNodeLayout | null => {
    const el = wrapRef.current;
    if (!el) return null;
    const rect = el.getBoundingClientRect(), sx = clientX - rect.left, sy = clientY - rect.top;
    const cam = camRef.current, cur = propsRef.current;
    if (cur.filterActive && cur.filterMode === "full" && cam.scale < 0.55 && cur.matchedIds.size > 0) {
      const pills = beaconHitsRef.current;
      for (let i = pills.length - 1; i >= 0; i--) {
        const bh = pills[i]!;
        if (sx >= bh.x - 3 && sx <= bh.x + bh.w + 3 && sy >= bh.y - 3 && sy <= bh.y + bh.h + 3) {
          const found = cur.layout.byId.get(bh.id);
          if (found) return found;
        }
      }
      const beaconIds: Iterable<string> =
        cur.matchedIds.size <= MAX_BULK_BEACONS
          ? cur.matchedIds
          : cur.focusedMatchId && cur.matchedIds.has(cur.focusedMatchId)
            ? [cur.focusedMatchId]
            : [];
      const halfW = Math.max(22, CARD_DAG_NODE_W * cam.scale * 0.5 + 8);
      const halfH = Math.max(22, CARD_DAG_NODE_H * cam.scale * 0.5 + 8);
      let best: DagNodeLayout | null = null, bestD2 = Infinity;
      for (const id of beaconIds) {
        const it = cur.layout.byId.get(id);
        if (!it) continue;
        const bx = cam.x + (it.x + CARD_DAG_NODE_W * 0.5) * cam.scale;
        const by = cam.y + it.y * cam.scale;
        if (Math.abs(sx - bx) <= halfW && Math.abs(sy - by) <= halfH) {
          const d2 = (sx - bx) ** 2 + (sy - by) ** 2;
          if (d2 < bestD2) { bestD2 = d2; best = it; }
        }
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
    const pad = Math.min(10, 6 / Math.max(0.25, cam.scale));
    for (let i = bucket.length - 1; i >= 0; i--) {
      const n = bucket[i]!;
      if (wx >= n.x - pad && wx <= n.x + CARD_DAG_NODE_W + pad && wy >= n.y - HALF_H - pad && wy <= n.y + HALF_H + pad) return n;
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

  const ctrl = useMemo(
    () =>
      createPanZoom2DController({
        minScale: MIN_SCALE,
        maxScale: MAX_SCALE,
        getPan: () => camRef.current,
        setPan: next => { camRef.current = next; scheduleDraw(); },
        onCancelAnim: () => { animRef.current = null; },
        onDragMove: () => { if (wrapRef.current) wrapRef.current.style.cursor = "grabbing"; },
        onHoverMove: (e: PointerEvent) => {
          const nextId = hitTest(e.clientX, e.clientY)?.node.id || null;
          if (wrapRef.current) wrapRef.current.style.cursor = nextId ? "pointer" : "grab";
          if (nextId !== hoveredRef.current) {
            hoveredRef.current = nextId;
            propsRef.current.onHoverChange?.(nextId);
            scheduleDraw();
          }
        },
        onClick: (e: PointerEvent) => {
          const hit = hitTest(e.clientX, e.clientY);
          if (hit) propsRef.current.onOpenDossier(hit.node.id);
        },
        onDragEnd: () => {
          if (wrapRef.current) wrapRef.current.style.cursor = hoveredRef.current ? "pointer" : "grab";
        },
      }),
    [hitTest, scheduleDraw],
  );

  useEffect(() => (wrapRef.current ? ctrl.bind(wrapRef.current) : undefined), [ctrl]);

  useEffect(() => {
    if (hoveredRef.current && !layout.byId.has(hoveredRef.current)) {
      hoveredRef.current = null;
      propsRef.current.onHoverChange?.(null);
    }
    scheduleDraw();
  }, [layout, filterActive, filterMode, matchedIds, contextIds, focusedMatchId, showMinimap, scheduleDraw]);

  useEffect(() => () => { if (rafRef.current) cancelAnimationFrame(rafRef.current); }, []);

  const onPointerDown = (e: ReactPointerEvent<HTMLDivElement>) => {
    const mm = minimapRef.current;
    const el = wrapRef.current;
    if (mm && el && e.button === 0) {
      const r = el.getBoundingClientRect();
      const sx = e.clientX - r.left;
      const sy = e.clientY - r.top;
      if (sx >= mm.x && sx <= mm.x + mm.w && sy >= mm.y && sy <= mm.y + mm.h) {
        e.stopPropagation();
        const wx = mm.minX + (sx - mm.ox) / mm.ms;
        const wy = mm.minY + (sy - mm.oy) / mm.ms;
        const { w, h } = getView();
        const s = camRef.current.scale;
        animateTo({ scale: s, x: w * 0.5 - wx * s, y: h * 0.5 - wy * s }, true, 180);
        return;
      }
    }
    ctrl.pointerDown(e);
  };

  const onPointerMove = (e: ReactPointerEvent<HTMLDivElement>) => ctrl.pointerMove(e);
  const onPointerUp = (e: ReactPointerEvent<HTMLDivElement>) => ctrl.pointerUp(e);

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
      onPointerDown={onPointerDown}
      onPointerMove={onPointerMove}
      onPointerUp={onPointerUp}
      onPointerCancel={onPointerUp}
      onLostPointerCapture={onPointerUp}
      onPointerLeave={onPointerLeave}
    >
      <canvas ref={canvasRef} className="vl-dag-canvas" role="img" aria-label="2D 卡片依赖拓扑图" />
      <DagZoomControls
        onZoomIn={zoomIn}
        onZoomOut={zoomOut}
        onFit={() => fitToAll(true)}
        extra={(() => {
          const minimapNeeded = layout.nodes.length > 40;
          return (
            <>
              {minimapApplicable && (minimapNeeded || (filterActive && filterMode === "subgraph")) && (
                <button
                  type="button"
                  className={`icon-button${showMinimap && minimapNeeded ? " is-active" : ""}`}
                  disabled={!minimapNeeded}
                  aria-pressed={minimapNeeded ? showMinimap : false}
                  title={!minimapNeeded ? "子图节点较少，无需缩略导航图" : showMinimap ? "隐藏缩略导航图" : "显示缩略导航图"}
                  aria-label={!minimapNeeded ? "子图模式下无需缩略导航图" : showMinimap ? "隐藏缩略导航图" : "显示缩略导航图"}
                  onClick={() => { if (minimapNeeded) setShowMinimap(v => !v); }}
                >
                  <MapIcon size={14} style={{ opacity: showMinimap && minimapNeeded ? 1 : 0.82 }} />
                </button>
              )}
              {filterActive && filterMode === "full" && matchedIds.size > 0 ? (
                <button type="button" className="icon-button" onClick={() => fitToIds(matchedIds, true)} title="聚焦匹配卡片" aria-label="聚焦匹配卡片">
                  <Crosshair size={14} />
                </button>
              ) : null}
            </>
          );
        })()}
      />
    </div>
  );
});
