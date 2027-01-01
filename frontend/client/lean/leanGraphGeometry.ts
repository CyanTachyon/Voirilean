import { smoothstep } from "../math";

export interface Point2D {
  x: number;
  y: number;
}

export interface BundledCurve {
  cp1: Point2D;
  cp2: Point2D;
  mid: Point2D;
}

export interface LabelCandidate {
  id: string;
  text: string;
  x: number;
  y: number;
  font: string;
  fontSize: number;
  color: string;
  priority: number;
  align?: CanvasTextAlign;
  baseline?: CanvasTextBaseline;
  skipObstacles?: boolean;
}

export interface PlacedLabel extends LabelCandidate {
  width: number;
  height: number;
}

export function evalCubicBezier(
  x0: number,
  y0: number,
  x1: number,
  y1: number,
  x2: number,
  y2: number,
  x3: number,
  y3: number,
  t: number,
): Point2D {
  const u = 1 - t;
  const tt = t * t;
  const uu = u * u;
  const uuu = uu * u;
  const ttt = tt * t;
  return {
    x: uuu * x0 + 3 * uu * t * x1 + 3 * u * tt * x2 + ttt * x3,
    y: uuu * y0 + 3 * uu * t * y1 + 3 * u * tt * y2 + ttt * y3,
  };
}

export function evalCubicTangentAngle(
  x0: number,
  y0: number,
  x1: number,
  y1: number,
  x2: number,
  y2: number,
  x3: number,
  y3: number,
  t: number,
): number {
  const u = 1 - t;
  const dx = 3 * u * u * (x1 - x0) + 6 * u * t * (x2 - x1) + 3 * t * t * (x3 - x2);
  const dy = 3 * u * u * (y1 - y0) + 6 * u * t * (y2 - y1) + 3 * t * t * (y3 - y2);
  return Math.atan2(dy, dx);
}

/**
 * Computes cubic Bézier control points for hierarchical edge bundling.
 * Cross-cluster edges bend smoothly toward their cluster centroids and midpoint;
 * intra-cluster edges use a subtle normal bow.
 */
export function computeBundledCurve(
  sx: number,
  sy: number,
  tx: number,
  ty: number,
  sCentroid: Point2D | null,
  tCentroid: Point2D | null,
  bundlingBeta: number,
  curveSign = 1,
): BundledCurve {
  const dx = tx - sx;
  const dy = ty - sy;
  const dist = Math.hypot(dx, dy) || 1;
  const nx = -dy / dist;
  const ny = dx / dist;

  const sameCluster =
    !sCentroid ||
    !tCentroid ||
    (Math.abs(sCentroid.x - tCentroid.x) < 1 && Math.abs(sCentroid.y - tCentroid.y) < 1);

  if (sameCluster || bundlingBeta <= 0.02) {
    const bow = Math.min(24, dist * 0.14) * curveSign;
    const cp1 = { x: sx + dx * 0.33 + nx * bow, y: sy + dy * 0.33 + ny * bow };
    const cp2 = { x: sx + dx * 0.67 + nx * bow, y: sy + dy * 0.67 + ny * bow };
    return {
      cp1,
      cp2,
      mid: evalCubicBezier(sx, sy, cp1.x, cp1.y, cp2.x, cp2.y, tx, ty, 0.5),
    };
  }

  const mx = (sCentroid.x + tCentroid.x) * 0.5;
  const my = (sCentroid.y + tCentroid.y) * 0.5;
  const p1BaseX = sx + dx * 0.33;
  const p1BaseY = sy + dy * 0.33;
  const p2BaseX = sx + dx * 0.67;
  const p2BaseY = sy + dy * 0.67;

  const pull1X = sCentroid.x * 0.45 + mx * 0.55;
  const pull1Y = sCentroid.y * 0.45 + my * 0.55;
  const pull2X = tCentroid.x * 0.45 + mx * 0.55;
  const pull2Y = tCentroid.y * 0.45 + my * 0.55;

  const slightSpread = Math.min(10, dist * 0.03) * curveSign;
  const cp1 = {
    x: p1BaseX + (pull1X - p1BaseX) * bundlingBeta + nx * slightSpread,
    y: p1BaseY + (pull1Y - p1BaseY) * bundlingBeta + ny * slightSpread,
  };
  const cp2 = {
    x: p2BaseX + (pull2X - p2BaseX) * bundlingBeta + nx * slightSpread,
    y: p2BaseY + (pull2Y - p2BaseY) * bundlingBeta + ny * slightSpread,
  };

  return {
    cp1,
    cp2,
    mid: evalCubicBezier(sx, sy, cp1.x, cp1.y, cp2.x, cp2.y, tx, ty, 0.5),
  };
}

/**
 * O(1) amortized 2D Spatial Hash Grid for node/super-node/territory hit-testing.
 */
export class SpatialHashGrid<T extends { x: number; y: number; r: number }> {
  private readonly cellSize: number;
  private readonly cells = new Map<string, T[]>();

  constructor(cellSize = 56) {
    this.cellSize = Math.max(8, cellSize);
  }

  clear(): void {
    this.cells.clear();
  }

  insert(item: T): void {
    const minCx = Math.floor((item.x - item.r) / this.cellSize);
    const maxCx = Math.floor((item.x + item.r) / this.cellSize);
    const minCy = Math.floor((item.y - item.r) / this.cellSize);
    const maxCy = Math.floor((item.y + item.r) / this.cellSize);
    for (let cx = minCx; cx <= maxCx; cx++) {
      for (let cy = minCy; cy <= maxCy; cy++) {
        const key = `${cx}:${cy}`;
        let list = this.cells.get(key);
        if (!list) {
          list = [];
          this.cells.set(key, list);
        }
        list.push(item);
      }
    }
  }

  queryPoint(x: number, y: number, extraRadius = 0): T | null {
    const minCx = Math.floor((x - extraRadius) / this.cellSize);
    const maxCx = Math.floor((x + extraRadius) / this.cellSize);
    const minCy = Math.floor((y - extraRadius) / this.cellSize);
    const maxCy = Math.floor((y + extraRadius) / this.cellSize);

    let best: T | null = null;
    let bestDistSq = Infinity;
    const seen = new Set<T>();

    for (let cx = minCx; cx <= maxCx; cx++) {
      for (let cy = minCy; cy <= maxCy; cy++) {
        const list = this.cells.get(`${cx}:${cy}`);
        if (!list) continue;
        for (const item of list) {
          if (seen.has(item)) continue;
          seen.add(item);
          const hitR = item.r + extraRadius;
          const dx = item.x - x;
          const dy = item.y - y;
          const dSq = dx * dx + dy * dy;
          if (dSq <= hitR * hitR && dSq < bestDistSq) {
            bestDistSq = dSq;
            best = item;
          }
        }
      }
    }
    return best;
  }
}

export function estimateLabelWidth(
  text: string,
  fontSize: number,
  measureFn?: (t: string) => number,
): number {
  if (measureFn) return measureFn(text);
  let units = 0;
  for (let i = 0; i < text.length; i++) {
    units += text.charCodeAt(i) > 0x2e7f ? 1.02 : 0.58;
  }
  return units * fontSize;
}

interface Box2D {
  left: number;
  top: number;
  right: number;
  bottom: number;
}

/**
 * Strictly non-overlapping screen-space label placement sorted by descending priority.
 */
export function placeLabelsCollisionFree(
  candidates: LabelCandidate[],
  options?: {
    maxLabels?: number;
    padding?: number;
    measureText?: (text: string, font: string) => number;
    viewport?: { width: number; height: number };
    obstacles?: Array<{ x: number; y: number; r: number }>;
  },
): PlacedLabel[] {
  const maxLabels = options?.maxLabels ?? 120;
  const padding = options?.padding ?? 4;
  const vp = options?.viewport;
  const sorted = [...candidates].sort((a, b) => b.priority - a.priority);
  const placed: PlacedLabel[] = [];
  const boxes: Box2D[] = [];
  const obs = options?.obstacles ?? [];

  for (const c of sorted) {
    if (placed.length >= maxLabels) break;
    const width = options?.measureText
      ? options.measureText(c.text, c.font)
      : estimateLabelWidth(c.text, c.fontSize);
    const height = c.fontSize * 1.25;

    let left = c.x - width * 0.5;
    if (c.align === "left" || c.align === "start") left = c.x;
    else if (c.align === "right" || c.align === "end") left = c.x - width;

    let top = c.y - height * 0.5;
    if (c.baseline === "top" || c.baseline === "hanging") top = c.y;
    else if (c.baseline === "bottom" || c.baseline === "alphabetic") top = c.y - height;

    const right = left + width;
    const bottom = top + height;

    if (vp && (right < 0 || left > vp.width || bottom < 0 || top > vp.height)) continue;

    let collides = false;
    for (let i = 0; i < boxes.length; i++) {
      const b = boxes[i]!;
      if (
        left - padding < b.right &&
        right + padding > b.left &&
        top - padding < b.bottom &&
        bottom + padding > b.top
      ) {
        collides = true;
        break;
      }
    }
    if (collides) continue;

    // Also avoid covering circular super-node discs unless explicitly exempt
    let coversDisc = false;
    if (obs.length > 0 && !c.skipObstacles) {
      for (let i = 0; i < obs.length; i++) {
        const o = obs[i]!;
        const cx = Math.max(left, Math.min(o.x, right));
        const cy = Math.max(top, Math.min(o.y, bottom));
        const dx = cx - o.x;
        const dy = cy - o.y;
        if (dx * dx + dy * dy < o.r * o.r) {
          coversDisc = true;
          break;
        }
      }
    }
    if (coversDisc) continue;

    boxes.push({ left, top, right, bottom });
    placed.push({ ...c, width, height });
  }
  return placed;
}

export function drawZoomAwareArrow(
  ctx: CanvasRenderingContext2D,
  x: number,
  y: number,
  angle: number,
  scale: number,
  color: string,
  alpha: number,
  baseSize = 6.5,
): void {
  if (scale < 0.42 || alpha < 0.05) return;
  const fade = smoothstep(0.42, 0.72, scale);
  const sz = Math.min(baseSize * 1.15, Math.max(4.6, baseSize / Math.pow(Math.max(0.42, scale), 0.28)));
  ctx.save();
  ctx.globalAlpha = alpha * fade;
  ctx.translate(x, y);
  ctx.rotate(angle);
  ctx.beginPath();
  ctx.moveTo(0, 0);
  ctx.lineTo(-sz, sz * 0.45);
  ctx.lineTo(-sz * 0.72, 0);
  ctx.lineTo(-sz, -sz * 0.45);
  ctx.closePath();
  ctx.fillStyle = color;
  ctx.fill();
  ctx.restore();
}
