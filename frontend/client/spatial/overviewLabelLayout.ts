import { clamp, lerp, smoothstep } from "../mathCore";

export interface OverviewDepthItem {
  id: string;
  depth: number;
  priority: number;
  isHot: boolean;
  inViewport: boolean;
}

export interface RankedOverviewDepth<T extends OverviewDepthItem> {
  item: T;
  depthT: number;
  depthFade: number;
}

export function rankOverviewByDepth<T extends OverviewDepthItem>(
  items: readonly T[],
  prevVisibleIds?: ReadonlySet<string>,
): { ranked: RankedOverviewDepth<T>[]; inViewCount: number; hasAnyHot: boolean } {
  const inView = items.filter(it => it.inViewport);
  const inViewCount = inView.length;
  const pool = inViewCount > 0 ? inView : items;
  let minDepth = Infinity, maxDepth = -Infinity;
  for (const it of pool) {
    if (it.depth < minDepth) minDepth = it.depth;
    if (it.depth > maxDepth) maxDepth = it.depth;
  }
  const depthSpan = maxDepth - minDepth;
  const hasAnyHot = items.some(it => it.isHot);
  const scored = items.map(item => {
    const depthT = depthSpan > 1e-5 ? clamp((item.depth - minDepth) / depthSpan, 0, 1) : 0;
    const wasVisible = prevVisibleIds?.has(item.id) ?? false;
    const depthFade = item.isHot || inViewCount <= 3 ? 1 : lerp(1, 0.72, smoothstep(0.15, 0.95, depthT));
    const effectiveDepth = depthT - (wasVisible ? 0.03 : 0);
    return { item, depthT, depthFade, effectiveDepth };
  });
  scored.sort((a, b) => {
    if (a.item.isHot !== b.item.isHot) return a.item.isHot ? -1 : 1;
    if (a.effectiveDepth !== b.effectiveDepth) return a.effectiveDepth - b.effectiveDepth;
    if (a.item.priority !== b.item.priority) return b.item.priority - a.item.priority;
    return a.item.id.localeCompare(b.item.id);
  });
  return {
    ranked: scored.map(({ item, depthT, depthFade }) => ({ item, depthT, depthFade })),
    inViewCount,
    hasAnyHot,
  };
}

export interface OverviewLabelCandidate {
  id: string;
  x: number;
  y: number;
  depth: number;
  priority: number;
  width: number;
  height: number;
  isHot: boolean;
}

export interface OverviewLabelPlacement {
  id: string;
  x: number;
  y: number;
  visible: boolean;
  isHot: boolean;
  depthFade: number;
  dimmed: boolean;
}

export function placeOverviewLabels(
  candidates: readonly OverviewLabelCandidate[],
  opts: { width: number; height: number; prevVisibleIds?: ReadonlySet<string>; portrait?: boolean },
): OverviewLabelPlacement[] {
  const { width, height, prevVisibleIds, portrait = false } = opts;
  const mobile = width <= 640;
  const padX = mobile ? 14 : 24;
  const padY = mobile ? 12 : 18;
  const items = candidates.map(c => ({
    ...c,
    inViewport: c.x >= -24 && c.x <= width + 24 && c.y >= 36 && c.y <= height - 48,
  }));
  const { ranked, hasAnyHot } = rankOverviewByDepth(items, prevVisibleIds);
  const placed: { l: number; r: number; t: number; b: number }[] = [];
  const out = new Map<string, OverviewLabelPlacement>();
  const gutter = mobile ? 24 : 12;
  const topBound = 74;
  const bottomMargin = mobile ? 112 : 96;

  for (const { item, depthFade } of ranked) {
    if (!item.inViewport) {
      out.set(item.id, { id: item.id, x: item.x, y: item.y, visible: false, isHot: false, depthFade: 0, dimmed: false });
      continue;
    }
    const halfW = item.width / 2;
    const halfH = item.height / 2;
    const side = Math.sign(item.x - width / 2);
    const inset = portrait && candidates.length > 1
      ? Math.min(gutter + 12, Math.max(0, halfW + gutter - Math.abs(item.x - width / 2)))
      : 0;
    const minX = halfW + 10, maxX = Math.max(minX, width - halfW - 10);
    const minY = topBound + halfH, maxY = Math.max(minY, height - bottomMargin - halfH);
    const cx = clamp(item.x + side * inset, minX, maxX);
    const cy = clamp(mobile ? item.y - Math.max(0, halfH - 10) : item.y, minY, maxY);
    const box = { l: cx - halfW, r: cx + halfW, t: cy - halfH, b: cy + halfH };
    const collides = placed.some(b => box.l < b.r + padX && box.r + padX > b.l && box.t < b.b + padY && box.b + padY > b.t);
    if (!collides || item.isHot) {
      placed.push(box);
      out.set(item.id, {
        id: item.id,
        x: cx,
        y: cy,
        visible: true,
        isHot: item.isHot,
        depthFade,
        dimmed: hasAnyHot && !item.isHot,
      });
    } else {
      out.set(item.id, { id: item.id, x: item.x, y: item.y, visible: false, isHot: false, depthFade: 0, dimmed: false });
    }
  }
  return candidates.map(c => out.get(c.id)!);
}
