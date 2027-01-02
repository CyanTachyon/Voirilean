export const TAU = Math.PI * 2;
export const GOLDEN_ANGLE = Math.PI * (3 - Math.sqrt(5));
export const MONO_FONT = "ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace";
export const SANS_FONT = 'system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif';

export function clamp(x: number, min: number, max: number): number {
  return Math.max(min, Math.min(max, x));
}

export function lerp(a: number, b: number, t: number): number {
  return a + (b - a) * t;
}

export function smoothstep(edge0: number, edge1: number, x: number): number {
  if (edge1 <= edge0) return x >= edge1 ? 1 : 0;
  const t = clamp((x - edge0) / (edge1 - edge0), 0, 1);
  return t * t * (3 - 2 * t);
}

export function prefersReducedMotion(): boolean {
  return (typeof window !== "undefined" && typeof window.matchMedia === "function" && window.matchMedia("(prefers-reduced-motion: reduce)").matches);
}

export function easeOutCubic(t: number): number {
  const u = clamp(t, 0, 1);
  return 1 - (1 - u) * (1 - u) * (1 - u);
}

export function shortestAngleTarget(from: number, rawTo: number): number {
  return from + Math.atan2(Math.sin(rawTo - from), Math.cos(rawTo - from));
}

export function easeSpatialFlight(u: number, landing?: boolean): number {
  return landing
    ? 1 - Math.pow(1 - u, 5)
    : u < 0.5
      ? 16 * u * u * u * u * u
      : 1 - Math.pow(-2 * u + 2, 5) / 2;
}

export function lerpLog(from: number, to: number, t: number): number {
  return lerp(Math.log(from), Math.log(to), t);
}

export function wheelZoomFactor(e: Pick<WheelEvent, "deltaY" | "ctrlKey">): number {
  return Math.exp(clamp(e.deltaY, -240, 240) * (e.ctrlKey ? 0.0052 : 0.00115));
}

export function parseHexRgb(c: string): [number, number, number] | null {
  const m = /^#([0-9a-f]{6})$/i.exec(c.trim());
  if (!m) return null;
  const n = parseInt(m[1]!, 16);
  return [(n >> 16) & 255, (n >> 8) & 255, n & 255];
}

export function hexAlpha(c: string, a: number): string {
  const rgb = parseHexRgb(c);
  return rgb ? `rgba(${rgb[0]},${rgb[1]},${rgb[2]},${a})` : c;
}

export function rrect(ctx: CanvasRenderingContext2D, x: number, y: number, w: number, h: number, r: number): void {
  const rr = Math.min(r, w * 0.5, h * 0.5);
  ctx.beginPath();
  ctx.moveTo(x + rr, y);
  ctx.arcTo(x + w, y, x + w, y + h, rr);
  ctx.arcTo(x + w, y + h, x, y + h, rr);
  ctx.arcTo(x, y + h, x, y, rr);
  ctx.arcTo(x, y, x + w, y, rr);
  ctx.closePath();
}
