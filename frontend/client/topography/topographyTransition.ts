import { clamp, lerp, smoothstep } from "../math";

export type Vec3Tuple = [number, number, number];

export interface TopoZoomThresholds {
  minSpan: number;
  baseFocusSpan: number;
  preBakeSpan: number;
  enterSpan: number;
  exitSpan: number;
  overviewSpan: number;
  maxSpan: number;
}

export interface TopoProjectedProjectAnchor {
  projectId: string;
  x: number;
  y: number;
  hitR: number;
  aim: Vec3Tuple;
}

interface TopoProjectedSpringAnchor {
  x: number;
  y: number;
  visible: boolean;
}

export type TopoZoomLatch =
  | { kind: "spring" }
  | { kind: "project"; projectId: string };

type TopoResolvedAnchor =
  | { kind: "spring"; aim: Vec3Tuple }
  | { kind: "project"; projectId: string; aim: Vec3Tuple };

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

interface TopoFlightPose {
  azimuth: number;
  elevation: number;
  span: number;
  target: Vec3Tuple;
  ease: number;
  done: boolean;
}

export interface SavedTopographyView {
  scope: "universe" | "project";
  projectId: string;
  azimuth: number;
  elevation: number;
  span: number;
  target: Vec3Tuple;
  selected?: string;
}

export const ZOOM_LATCH_WINDOW_MS = 450;

export function computeMarkerWorldScale(
  pixelWorld: number,
  minPx: number,
  maxPx: number,
  baseWorld: number,
): number {
  const safePx = Math.max(1e-6, pixelWorld);
  return clamp(baseWorld, minPx * safePx, maxPx * safePx);
}

/**
 * Orthographic zero-jump pivot re-anchor:
 * Given a surface intersection point lying on the current camera optical axis NDC (0,0),
 * move both target and camera along the view direction so the orbit pivot lands on
 * the surface while every projected screen coordinate remains unchanged.
 */
export function computeOrthographicReanchor(
  cameraPos: Vec3Tuple,
  target: Vec3Tuple,
  surfaceHit: Vec3Tuple,
  orbitDistance: number,
): { target: Vec3Tuple; cameraPos: Vec3Tuple } {
  const fx = target[0] - cameraPos[0];
  const fy = target[1] - cameraPos[1];
  const fz = target[2] - cameraPos[2];
  const len = Math.hypot(fx, fy, fz) || 1;
  const dx = fx / len;
  const dy = fy / len;
  const dz = fz / len;
  return {
    target: [surfaceHit[0], surfaceHit[1], surfaceHit[2]],
    cameraPos: [
      surfaceHit[0] - dx * orbitDistance,
      surfaceHit[1] - dy * orbitDistance,
      surfaceHit[2] - dz * orbitDistance,
    ],
  };
}

function shortestAzimuthTarget(fromAzimuth: number, rawToAzimuth: number): number {
  return fromAzimuth + Math.atan2(Math.sin(rawToAzimuth - fromAzimuth), Math.cos(rawToAzimuth - fromAzimuth));
}

export function computeZoomThresholds(
  overviewSpan: number,
  focusSpan: number,
  projectCount: number,
): TopoZoomThresholds {
  const baseFocusSpan = Math.max(2.0, focusSpan);
  const single = projectCount <= 1;
  const safeOverview = Math.max(overviewSpan, baseFocusSpan * (single ? 1.40 : 1.32));
  const gap = safeOverview - baseFocusSpan;

  let enterSpan = baseFocusSpan + gap * (single ? 0.32 : 0.34);
  let exitSpan = Math.max(enterSpan * 1.14, baseFocusSpan + gap * (single ? 0.64 : 0.56));
  const exitCap = safeOverview * 0.90;
  if (exitSpan > exitCap) {
    exitSpan = exitCap;
  }
  if ((exitSpan - enterSpan) / enterSpan < 0.12) {
    enterSpan = Math.max(baseFocusSpan * 1.02, exitSpan / 1.14);
  }
  // Ensure strict ordering even under extreme aspect ratios.
  if (enterSpan <= baseFocusSpan) enterSpan = baseFocusSpan * 1.02;
  if (exitSpan <= enterSpan * 1.12) exitSpan = Math.min(safeOverview * 0.94, enterSpan * 1.14);

  const preBakeSpan = Math.min(
    safeOverview * 0.98,
    Math.max(exitSpan * 1.04, baseFocusSpan + gap * 0.78),
  );
  return {
    minSpan: baseFocusSpan / 7.5,
    baseFocusSpan,
    preBakeSpan: Math.max(exitSpan + 0.001, preBakeSpan),
    enterSpan,
    exitSpan,
    overviewSpan: safeOverview,
    maxSpan: safeOverview * 1.55,
  };
}

/**
 * Option 1A detail-layer fade:
 * Across [enterSpan, exitSpan] while zooming out in project scope, uFocusMix
 * eases smoothly from 1.0 down to 0.42 for the focused mountain's high-resolution
 * detail mesh while surrounding mountains, spring, rivers, and canopies stay visible.
 */
export function computeMistFocusMix(
  scope: "universe" | "project",
  span: number,
  thresholds: TopoZoomThresholds,
  focusReady: boolean,
): number {
  if (!focusReady || scope === "universe") return 0;
  if (span <= thresholds.enterSpan) return 1;
  if (span >= thresholds.exitSpan) return 0.42;
  return 1 - 0.58 * smoothstep(thresholds.enterSpan, thresholds.exitSpan, span);
}

export function computeUniverseLabelAlpha(
  scope: "universe" | "project",
  span: number,
  focusMix: number,
  thresholds: TopoZoomThresholds,
): number {
  if (scope === "project") return 0;
  const spanAlpha = smoothstep(thresholds.enterSpan * 1.02, thresholds.exitSpan, span);
  const mistMask = 1 - smoothstep(0.12, 0.55, focusMix);
  return spanAlpha * mistMask;
}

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
): TopoResolvedAnchor {
  // 1. Direct capture under pointer.
  let directProj: TopoProjectedProjectAnchor | null = null;
  let directProjDist = Infinity;
  for (const p of projects) {
    const d = Math.hypot(pointerX - p.x, pointerY - p.y);
    const radius = Math.max(p.hitR * 1.3, 96);
    if (d <= radius && d < directProjDist) {
      directProjDist = d;
      directProj = p;
    }
  }
  const springDist = spring.visible ? Math.hypot(pointerX - spring.x, pointerY - spring.y) : Infinity;
  if (directProj && directProjDist <= springDist) {
    return { kind: "project", projectId: directProj.projectId, aim: directProj.aim };
  }
  if (spring.visible && springDist <= 96) {
    return { kind: "spring", aim: springAim };
  }
  if (directProj) {
    return { kind: "project", projectId: directProj.projectId, aim: directProj.aim };
  }

  // 2. Active latch within the 450ms hold window.
  if (latch && nowMs - latchedAtMs <= latchWindowMs) {
    if (latch.kind === "spring") {
      return { kind: "spring", aim: springAim };
    }
    const found = projects.find(p => p.projectId === latch.projectId);
    if (found) {
      return { kind: "project", projectId: found.projectId, aim: found.aim };
    }
  }

  // 3. Nearest visible mountain anchor (or spring if closer).
  let nearestProj: TopoProjectedProjectAnchor | null = null;
  let nearestDist = Infinity;
  for (const p of projects) {
    const d = Math.hypot(pointerX - p.x, pointerY - p.y);
    if (d < nearestDist) {
      nearestDist = d;
      nearestProj = p;
    }
  }
  if (nearestProj && nearestDist <= springDist) {
    return { kind: "project", projectId: nearestProj.projectId, aim: nearestProj.aim };
  }
  return { kind: "spring", aim: springAim };
}

export function createFlight(opts: {
  startMs: number;
  durationMs: number;
  landingTransition?: boolean;
  fromAzimuth: number;
  toAzimuth: number;
  fromElevation: number;
  toElevation: number;
  fromSpan: number;
  toSpan: number;
  midSpanBoost?: number;
  fromTarget: Vec3Tuple;
  toTarget: Vec3Tuple;
}): TopoFlight {
  return {
    startMs: opts.startMs,
    durationMs: Math.max(1, opts.durationMs),
    landingTransition: Boolean(opts.landingTransition),
    fromAzimuth: opts.fromAzimuth,
    toAzimuth: shortestAzimuthTarget(opts.fromAzimuth, opts.toAzimuth),
    fromElevation: opts.fromElevation,
    toElevation: opts.toElevation,
    fromSpan: Math.max(0.05, opts.fromSpan),
    toSpan: Math.max(0.05, opts.toSpan),
    midSpanBoost: opts.midSpanBoost ?? 0,
    fromTarget: [...opts.fromTarget],
    toTarget: [...opts.toTarget],
  };
}

export function evaluateFlight(
  flight: TopoFlight,
  nowMs: number,
  reducedMotion: boolean,
): TopoFlightPose {
  const u = reducedMotion ? 1 : clamp((nowMs - flight.startMs) / flight.durationMs, 0, 1);
  const ease = reducedMotion
    ? 1
    : flight.landingTransition
      ? 1 - Math.pow(1 - u, 5)
      : u < 0.5
        ? 16 * u * u * u * u * u
        : 1 - Math.pow(-2 * u + 2, 5) / 2;
  const done = u >= 1;
  if (done) {
    return {
      azimuth: flight.toAzimuth,
      elevation: flight.toElevation,
      span: flight.toSpan,
      target: [...flight.toTarget],
      ease: 1,
      done: true,
    };
  }
  const logSpan =
    lerp(Math.log(flight.fromSpan), Math.log(flight.toSpan), ease) +
    flight.midSpanBoost * Math.sin(Math.PI * u);
  return {
    azimuth: lerp(flight.fromAzimuth, flight.toAzimuth, ease),
    elevation: lerp(flight.fromElevation, flight.toElevation, ease),
    span: Math.exp(logSpan),
    target: [
      lerp(flight.fromTarget[0], flight.toTarget[0], ease),
      lerp(flight.fromTarget[1], flight.toTarget[1], ease),
      lerp(flight.fromTarget[2], flight.toTarget[2], ease),
    ],
    ease,
    done: false,
  };
}
