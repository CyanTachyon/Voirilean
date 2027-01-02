import { clamp, easeSpatialFlight, lerp, lerpLog, shortestAngleTarget, smoothstep } from "../mathCore";

export type Vec3Tuple = [number, number, number];

export interface TopoZoomThresholds { minSpan: number; baseFocusSpan: number; preBakeSpan: number; enterSpan: number; exitSpan: number; overviewSpan: number; maxSpan: number; }

export interface TopoProjectedProjectAnchor { projectId: string; x: number; y: number; hitR: number; aim: Vec3Tuple; }

interface TopoProjectedSpringAnchor { x: number; y: number; visible: boolean; }

export type TopoZoomLatch = { kind: "spring" } | { kind: "project"; projectId: string };

type TopoResolvedAnchor = { kind: "spring"; aim: Vec3Tuple } | { kind: "project"; projectId: string; aim: Vec3Tuple };

export interface TopoFlight {
  startMs: number;
  durationMs: number;
  landingTransition: boolean;
  fromAzimuth: number;
  toAzimuth: number;
  fromElevation: number;
  toElevation: number;
  fromSpan: number;
  toSpan: number;
  midSpanBoost: number;
  fromTarget: Vec3Tuple;
  toTarget: Vec3Tuple;
}

interface TopoFlightPose { azimuth: number; elevation: number; span: number; target: Vec3Tuple; ease: number; done: boolean; }

export interface SavedTopographyView { scope: "universe" | "project"; projectId: string; azimuth: number; elevation: number; span: number; target: Vec3Tuple; selected?: string; }

export const ZOOM_LATCH_WINDOW_MS = 450;

export function computeMarkerWorldScale(pixelWorld: number, minPx: number, maxPx: number, baseWorld: number): number {
  const safePx = Math.max(1e-6, pixelWorld);
  return clamp(baseWorld, minPx * safePx, maxPx * safePx);
}

/**
 * Growth-invariant mountain-core orbit pivot anchored strictly inside the
 * mountain mass (never shifted by valley mouth, skirts, or outer markers).
 */
export function computeMountainCorePivot(
  centre: { x: number; z: number },
  summit: { x: number; z: number },
  baseFullHeight: number,
  summitFullHeight: number,
): Vec3Tuple {
  return [summit.x * 0.72 + centre.x * 0.28, baseFullHeight * 0.55 + summitFullHeight * 0.22, summit.z * 0.72 + centre.z * 0.28];
}

/**
 * Smoothly raises interior samples of an arc to clear terrain floor heights
 * while keeping both endpoints strictly pinned and avoiding near-endpoint spikes.
 */
export function smoothClearanceArc(ys: readonly number[], floorYs: readonly number[], iterations = 24): number[] {
  const n = ys.length;
  const out = ys.slice();
  if (n <= 2) return out;
  for (let i = 1; i < n - 1; i++) out[i] = Math.max(out[i], floorYs[i]);
  const next = out.slice();
  for (let iter = 0; iter < iterations; iter++) {
    for (let i = 1; i < n - 1; i++) {
      next[i] = Math.max(floorYs[i], 0.25 * out[i - 1] + 0.5 * out[i] + 0.25 * out[i + 1]);
    }
    for (let i = 1; i < n - 1; i++) out[i] = next[i];
  }
  return out;
}

export function computeZoomThresholds(overviewSpan: number, focusSpan: number, projectCount: number): TopoZoomThresholds {
  const baseFocusSpan = Math.max(2.0, focusSpan);
  const single = projectCount <= 1;
  const safeOverview = Math.max(overviewSpan, baseFocusSpan * (single ? 1.4 : 1.32));
  const gap = safeOverview - baseFocusSpan;
  let enterSpan = baseFocusSpan + gap * (single ? 0.32 : 0.34);
  let exitSpan = Math.max(enterSpan * 1.14, baseFocusSpan + gap * (single ? 0.64 : 0.56));
  const exitCap = safeOverview * 0.9;
  if (exitSpan > exitCap) exitSpan = exitCap;
  if ((exitSpan - enterSpan) / enterSpan < 0.12) enterSpan = Math.max(baseFocusSpan * 1.02, exitSpan / 1.14);
  // Ensure strict ordering even under extreme aspect ratios.
  if (enterSpan <= baseFocusSpan) enterSpan = baseFocusSpan * 1.02;
  if (exitSpan <= enterSpan * 1.12) exitSpan = Math.min(safeOverview * 0.94, enterSpan * 1.14);
  const preBakeSpan = Math.min(safeOverview * 0.98, Math.max(exitSpan * 1.04, baseFocusSpan + gap * 0.78));
  return { minSpan: baseFocusSpan / 7.5, baseFocusSpan, preBakeSpan: Math.max(exitSpan + 0.001, preBakeSpan), enterSpan, exitSpan, overviewSpan: safeOverview, maxSpan: safeOverview * 1.55 };
}

/**
 * Option 1A detail-layer fade:
 * Across [enterSpan, exitSpan] while zooming out in project scope, uFocusMix
 * eases smoothly from 1.0 down to 0.42 for the focused mountain's high-resolution
 * detail mesh while surrounding mountains, spring, rivers, and canopies stay visible.
 */
export function computeMistFocusMix(scope: "universe" | "project", span: number, thresholds: TopoZoomThresholds, focusReady: boolean): number {
  if (!focusReady || scope === "universe") return 0;
  if (span <= thresholds.enterSpan) return 1;
  if (span >= thresholds.exitSpan) return 0.42;
  return 1 - 0.58 * smoothstep(thresholds.enterSpan, thresholds.exitSpan, span);
}

export function computeUniverseLabelAlpha(scope: "universe" | "project", span: number, focusMix: number, thresholds: TopoZoomThresholds): number {
  if (scope === "project") return 0;
  const spanAlpha = smoothstep(thresholds.enterSpan * 1.02, thresholds.exitSpan, span);
  const mistMask = 1 - smoothstep(0.12, 0.55, focusMix);
  return spanAlpha * mistMask;
}

export interface ResolveZoomAnchorOptions { focusedProjectId?: string | null; preferredProjectId?: string | null; }

export function resolveZoomAnchor(
  pointerX: number,
  pointerY: number,
  projects: readonly TopoProjectedProjectAnchor[],
  spring: TopoProjectedSpringAnchor,
  springAim: Vec3Tuple,
  latch: TopoZoomLatch | null,
  latchedAtMs: number,
  nowMs: number,
  latchWindowMs = ZOOM_LATCH_WINDOW_MS,
  opts?: ResolveZoomAnchorOptions,
): TopoResolvedAnchor {
  // 1. Explicit mountain label hover always locks directly to that mountain.
  if (opts?.preferredProjectId) {
    const preferred = projects.find(p => p.projectId === opts.preferredProjectId);
    if (preferred) return { kind: "project", projectId: preferred.projectId, aim: preferred.aim };
  }
  // 2. Project scope: allow hovering another visible mountain to override the current anchor.
  if (opts?.focusedProjectId) {
    const focused = projects.find(p => p.projectId === opts.focusedProjectId);
    const focusedDist = focused ? Math.hypot(pointerX - focused.x, pointerY - focused.y) : Infinity;
    let overrideProj: TopoProjectedProjectAnchor | null = null;
    let overrideDist = Infinity;
    for (const p of projects) {
      if (p.projectId === opts.focusedProjectId) continue;
      const d = Math.hypot(pointerX - p.x, pointerY - p.y);
      if (d <= Math.max(p.hitR, 88) && d < focusedDist && d < overrideDist) {
        overrideDist = d;
        overrideProj = p;
      }
    }
    if (overrideProj) return { kind: "project", projectId: overrideProj.projectId, aim: overrideProj.aim };
    if (focused) return { kind: "project", projectId: focused.projectId, aim: focused.aim };
  }
  // 3. Universe scope: direct mountain capture beats the central spring.
  let directProj: TopoProjectedProjectAnchor | null = null;
  let directProjDist = Infinity;
  for (const p of projects) {
    const d = Math.hypot(pointerX - p.x, pointerY - p.y);
    if (d <= Math.max(p.hitR * 1.35, 110) && d < directProjDist) {
      directProjDist = d;
      directProj = p;
    }
  }
  if (directProj) return { kind: "project", projectId: directProj.projectId, aim: directProj.aim };
  const springDist = spring.visible ? Math.hypot(pointerX - spring.x, pointerY - spring.y) : Infinity;
  if (spring.visible && springDist <= 88) return { kind: "spring", aim: springAim };
  // 4. Active latch within the hold window.
  if (latch && nowMs - latchedAtMs <= latchWindowMs) {
    if (latch.kind === "spring") return { kind: "spring", aim: springAim };
    const found = projects.find(p => p.projectId === latch.projectId);
    if (found) return { kind: "project", projectId: found.projectId, aim: found.aim };
  }
  // 5. Nearest visible mountain anchor (spring only when no mountains exist).
  let nearestProj: TopoProjectedProjectAnchor | null = null;
  let nearestDist = Infinity;
  for (const p of projects) {
    const d = Math.hypot(pointerX - p.x, pointerY - p.y);
    if (d < nearestDist) {
      nearestDist = d;
      nearestProj = p;
    }
  }
  if (nearestProj) return { kind: "project", projectId: nearestProj.projectId, aim: nearestProj.aim };
  return { kind: "spring", aim: springAim };
}

export function stepPivotTarget(
  current: Vec3Tuple,
  goal: Vec3Tuple,
  dt: number,
  reducedMotion: boolean,
  rate = 9.5,
  epsilon = 0.015,
): { target: Vec3Tuple; dx: number; dy: number; dz: number; done: boolean } {
  const rx = goal[0] - current[0];
  const ry = goal[1] - current[1];
  const rz = goal[2] - current[2];
  if (reducedMotion || Math.hypot(rx, ry, rz) <= epsilon) {
    return { target: [goal[0], goal[1], goal[2]], dx: rx, dy: ry, dz: rz, done: true };
  }
  const alpha = 1 - Math.exp(-rate * Math.max(0, dt));
  const dx = rx * alpha;
  const dy = ry * alpha;
  const dz = rz * alpha;
  const target: Vec3Tuple = [current[0] + dx, current[1] + dy, current[2] + dz];
  const done = Math.hypot(goal[0] - target[0], goal[1] - target[1], goal[2] - target[2]) <= epsilon;
  return done
    ? { target: [goal[0], goal[1], goal[2]], dx: rx, dy: ry, dz: rz, done: true }
    : { target, dx, dy, dz, done: false };
}

export function createFlight(opts: Omit<TopoFlight, "landingTransition" | "midSpanBoost"> & { landingTransition?: boolean; midSpanBoost?: number }): TopoFlight {
  return {
    startMs: opts.startMs,
    durationMs: Math.max(1, opts.durationMs),
    landingTransition: Boolean(opts.landingTransition),
    fromAzimuth: opts.fromAzimuth,
    toAzimuth: shortestAngleTarget(opts.fromAzimuth, opts.toAzimuth),
    fromElevation: opts.fromElevation,
    toElevation: opts.toElevation,
    fromSpan: Math.max(0.05, opts.fromSpan),
    toSpan: Math.max(0.05, opts.toSpan),
    midSpanBoost: opts.midSpanBoost ?? 0,
    fromTarget: [...opts.fromTarget],
    toTarget: [...opts.toTarget],
  };
}

export function evaluateFlight(flight: TopoFlight, nowMs: number, reducedMotion: boolean): TopoFlightPose {
  const u = reducedMotion ? 1 : clamp((nowMs - flight.startMs) / flight.durationMs, 0, 1);
  const ease = reducedMotion ? 1 : easeSpatialFlight(u, flight.landingTransition);
  const done = u >= 1;
  if (done) return { azimuth: flight.toAzimuth, elevation: flight.toElevation, span: flight.toSpan, target: [...flight.toTarget], ease: 1, done: true };
  const logSpan = lerpLog(flight.fromSpan, flight.toSpan, ease) + flight.midSpanBoost * Math.sin(Math.PI * u);
  return {
    azimuth: lerp(flight.fromAzimuth, flight.toAzimuth, ease),
    elevation: lerp(flight.fromElevation, flight.toElevation, ease),
    span: Math.exp(logSpan),
    target: [lerp(flight.fromTarget[0], flight.toTarget[0], ease), lerp(flight.fromTarget[1], flight.toTarget[1], ease), lerp(flight.fromTarget[2], flight.toTarget[2], ease)],
    ease,
    done: false,
  };
}

export interface PreviewRect { left: number; top: number; right: number; bottom: number; width: number; height: number; }
export interface SafeEllipse { cx: number; cy: number; rx: number; ry: number; visible: boolean; }

export function computeCompassSafeEllipse(cx: number, cy: number, rx: number, ry: number, width: number, height: number, _previewRect?: PreviewRect | null): SafeEllipse {
  const mobile = width <= 640;
  const left = mobile ? 16 : 82, right = width - (mobile ? 16 : 48);
  const top = 80, bottom = height - (mobile ? 136 : 94);
  if (right - left < 80 || bottom - top < 80 || rx <= 0 || ry <= 0) return { cx, cy, rx: 0, ry: 0, visible: false };
  const scale = Math.min(1, (right - left) / (2 * rx), (bottom - top) / (2 * ry));
  rx *= scale;
  ry *= scale;
  return { cx: clamp(cx, left + rx, right - rx), cy: clamp(cy, top + ry, bottom - ry), rx, ry, visible: true };
}

export function computeCompassRingAlpha(scope: "universe" | "project", focusMix: number, zoomScale: number): number {
  return scope === "project" ? smoothstep(0.35, 0.92, focusMix) * (1 - smoothstep(1.80, 2.10, zoomScale)) : 0;
}

export function computeNeighborMistFade(scope: "universe" | "project", focusMix: number, zoomScale: number): number {
  return scope === "project" ? 0.68 * smoothstep(0.35, 0.95, focusMix) * (1 - smoothstep(1.9, 2.4, zoomScale)) : 0;
}
