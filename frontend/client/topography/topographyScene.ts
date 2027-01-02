import * as THREE from "three";
import { OrbitControls } from "three/examples/jsm/controls/OrbitControls.js";
import { MONO_FONT, shortestAngleTarget, TAU, wheelZoomFactor } from "../mathCore";
import { clampPinchRatio, MultiTouchTracker } from "../pointerGestures";
import type { SpatialSceneProps } from "../spatial/SpatialSceneAdapter";
import { disposeObjectTree, disposeWebGLRenderer, srgbColor } from "../spatial/threeUtils";
import type { ProgressNode } from "../schema";
import { focusView, type TopoLayoutResult, type TopoProjectLayout, type TopoRidge, type TopoStreamRoute, type XZ } from "./topographyLayout";
import { computeCompassRingAlpha, computeCompassSafeEllipse, computeNeighborMistFade, type PreviewRect, computeMarkerWorldScale, computeMistFocusMix, computeUniverseLabelAlpha, computeZoomThresholds, createFlight, evaluateFlight, resolveZoomAnchor, smoothClearanceArc, stepPivotTarget, ZOOM_LATCH_WINDOW_MS, type SavedTopographyView, type TopoFlight, type TopoProjectedProjectAnchor, type TopoZoomLatch, type TopoZoomThresholds, type Vec3Tuple } from "./topographyTransition";

const { clamp, lerp, smoothstep, degToRad } = THREE.MathUtils;
const GRID = 512, FOCUS_GRID = 768, MAX_LABELS = 16, MAX_GROUND_MARKS = 32;
const V3 = THREE.Vector3, V2 = THREE.Vector2, V4 = THREE.Vector4;

function createFocusedPlaneGeometry(segments: number) {
  const geom = new THREE.PlaneGeometry(1, 1, segments, segments).rotateX(-Math.PI / 2);
  const pos = geom.getAttribute("position") as THREE.BufferAttribute;
  // Monotonic cubic warp raises central mountain vertex density ~2.08x with identical bounds.
  const warp = (u: number) => {
    const a = u * 2;
    return 0.5 * (0.48 * a + 0.52 * a * a * a);
  };
  for (let i = 0; i < pos.count; i++) {
    pos.setX(i, warp(pos.getX(i)));
    pos.setZ(i, warp(pos.getZ(i)));
  }
  pos.needsUpdate = true;
  return geom;
}
const curve = (route: TopoStreamRoute) => {
  const [a, b, c, d] = route.points.map(p => new V2(p.x, p.z));
  return new THREE.CubicBezierCurve(a, b, c, d);
};

function createDataTex(
  width: number,
  height: number,
  format: THREE.PixelFormat,
  type: THREE.TextureDataType,
  internalFormat: THREE.PixelFormatGPU,
  filter: THREE.MagnificationTextureFilter & THREE.MinificationTextureFilter,
  data: Float32Array | Uint8Array,
) {
  const texture = new THREE.DataTexture(data, width, height, format, type);
  texture.internalFormat = internalFormat;
  texture.minFilter = texture.magFilter = filter;
  texture.wrapS = texture.wrapT = THREE.ClampToEdgeWrapping;
  texture.unpackAlignment = 1;
  texture.needsUpdate = true;
  return texture;
}

const floatMap = (width: number, height: number, data?: Float32Array) =>
  createDataTex(width, height, THREE.RGBAFormat, THREE.FloatType, "RGBA32F", THREE.NearestFilter, data ?? new Float32Array(width * height * 4));

const maturityMap = (size: number, data?: Uint8Array) =>
  createDataTex(size, size, THREE.RedFormat, THREE.UnsignedByteType, "R8", THREE.LinearFilter, data ?? new Uint8Array(size * size));

interface BakeProject extends Pick<TopoProjectLayout, "ridges" | "summit" | "summitCrownRadius" | "summitMaturity"> {
  knolls: (XZ & { radius: number; height: number; completion: number })[];
  leafSites: (XZ & { radius: number; height: number })[];
}

interface BakeInput { projects: BakeProject[]; size: number; step: number; cx: number; cz: number; focus: boolean; cache?: { shapes: Float32Array; relax: Float32Array }; }
interface Relief { data: Float32Array; maturity: Uint8Array }

// Keep the numerical kernel self-contained. The first layout needs synchronous bounds,
// while live updates run the same computation in a worker without blocking pointer input.
function bakeMacro({ projects, size, step, cx, cz, focus, cache }: BakeInput, full?: Float32Array): Relief {
  const h = new Float32Array(size * size * 4), maturity = new Uint8Array(size * size);
  full?.fill(0);
  const clamp = (x: number, min: number, max: number) => Math.max(min, Math.min(max, x));
  const lerp = (x: number, y: number, t: number) => (1 - t) * x + t * y;
  const smoothstep = (x: number, min: number, max: number) => {
    if (x <= min) return 0;
    if (x >= max) return 1;
    const t = (x - min) / (max - min);
    return t * t * (3 - 2 * t);
  };
  const mid = (size - 1) / 2;
  const grid = (n: number) => clamp(Math.round(n / step + mid), 0, size - 1);
  function stamp(p: XZ, radius: number, visit: (index: number, x: number, z: number) => void) {
    const x = p.x - cx, z = p.z - cz;
    const l = grid(x - radius), r = grid(x + radius), t = grid(z - radius), b = grid(z + radius);
    for (let j = t; j <= b; j++) { for (let i = l; i <= r; i++) visit((j * size + i) * 4, (i - mid) * step - x, (j - mid) * step - z); }
  }
  function sample(p: XZ, values: Float32Array, stride: number) {
    const u = clamp((p.x - cx) / step + mid, 0, size - 1), v = clamp((p.z - cz) / step + mid, 0, size - 1);
    const i = Math.min(Math.floor(u), size - 2), j = Math.min(Math.floor(v), size - 2);
    const a = (j * size + i) * stride, b = a + size * stride;
    return lerp(lerp(values[a], values[a + stride], u - i), lerp(values[b], values[b + stride], u - i), v - j);
  }
  const peaks = new Float32Array(size * size);
  // Reserve the mature silhouette for framing and cell coverage throughout growth.
  const fullPeaks = full ? new Float32Array(size * size) : undefined;
  let cursor = 0;
  if (cache && !full) {
    for (let i = 0; i < cache.relax.length; i++) h[i * 4 + 3] = cache.relax[i];
  }
  for (let pIdx = 0; pIdx < projects.length; pIdx++) {
    const project = projects[pIdx];
    const writeFull = Boolean(full && fullPeaks && (!focus || pIdx === 0));
    const base = project.ridges[0];
    let radius = base.length * 3.7;
    for (const ridge of project.ridges) {
      const c = Math.cos(ridge.angle), s = Math.sin(ridge.angle);
      const exponent = lerp(0.84, 0.72, clamp(ridge.scaleFactor, 0, 1));
      const reach = ridge.length * 3.25;
      const widthLimit = ridge.width * 3.25 + 0.245;
      radius = Math.max(radius, reach + Math.max(Math.abs(ridge.x - base.x), Math.abs(ridge.z - base.z)));
      function shapeAt(i: number, x: number, z: number) {
        const u = x * c + z * s, v = z * c - x * s;
        if (Math.abs(v) > widthLimit) return 0;
        const a = u + 0.19 * Math.sin(2.3 * v) + 0.045 * Math.sin(5 * v + 1.7 * u);
        const b = v + 0.19 * Math.sin(1.9 * u) + 0.055 * Math.sin(4.7 * u - 2 * v);
        const d2 = (a / ridge.length) ** 2 + (b / ridge.width) ** 2;
        if (d2 > 10.56) return 0;
        if (ridge.isSubPeak && ridge.scaleFactor < 0.72) h[i + 3] = Math.max(h[i + 3], (1 - smoothstep(d2, 0.16, 2)) * (1 - ridge.scaleFactor * 0.6));
        const warp = Math.sin(2.85 * u + 1.4 * v) * Math.sin(3.1 * v - u) + 0.28 * Math.sin(8 * a + 5 * b);
        // Match the Float32 shape cache even on a cold or synchronous bake.
        return Math.fround(Math.exp(-Math.pow(d2, exponent) * (1.38 + 0.155 * warp)));
      }
      const x = ridge.x - cx, z = ridge.z - cz, shapes = cache?.shapes;
      const left = grid(x - reach), right = grid(x + reach), bottom = grid(z + reach);
      for (let row = grid(z - reach); row <= bottom; row++) {
        for (let col = left; col <= right; col++, cursor++) {
          const cell = row * size + col, i = cell * 4;
          const cached = shapes && cursor < shapes.length;
          const shape = cached && !full ? shapes[cursor] : shapeAt(i, (col - mid) * step - x, (row - mid) * step - z);
          if (!shape) continue;
          if (cached && full) shapes[cursor] = shape;
          const y = ridge.height * shape;
          if (ridge === base) h[i] += y;
          else peaks[cell] += y * y * y;
          if (writeFull) {
            const max = ridge.fullHeight * shape;
            if (ridge === base) full![cell] += max;
            else fullPeaks![cell] += max * max * max;
          }
          // Use the relief and shade channels as scratch space until the final pass.
          h[i + 1] += y;
          h[i + 2] += y * ridge.maturity;
        }
      }
    }
    stamp(base, radius, i => {
      h[i] += Math.cbrt(peaks[i / 4]);
      peaks[i / 4] = 0;
      if (writeFull) {
        full![i / 4] += Math.cbrt(fullPeaks![i / 4]);
        fullPeaks![i / 4] = 0;
      }
    });
    const { summit, summitCrownRadius: crown } = project;
    const crest = sample(summit, h, 4);
    const fullCrest = full ? sample(summit, full, 1) : 0;
    const dome = crown * 0.86;
    stamp(summit, dome + 0.36, (i, x, z) => {
      const r = Math.hypot(x, z);
      const edge = smoothstep(r, dome, dome + 0.36);
      h[i] = lerp(crest - 0.30 * r * r, h[i], edge);
      h[i + 2] = lerp(project.summitMaturity * h[i + 1], h[i + 2], edge);
      if (writeFull) full![i / 4] = lerp(fullCrest - 0.30 * r * r, full![i / 4], edge);
    });
  }
  for (let k = 0; k < h.length; k += 4) {
    if (full && cache) cache.relax[k / 4] = h[k + 3];
    const mat = h[k + 1] ? h[k + 2] / h[k + 1] : 0;
    maturity[k / 4] = Math.round(clamp(mat, 0, 1) * 255);
    h[k + 1] = h[k + 2] = 0;
  }
  // March toward the NW light over a comparable world distance at either resolution.
  const stride = Math.max(1, Math.round(0.065 / step)), row = size * 4;
  for (let j = 1; j < size - 1; j++) {
    for (let i = 1; i < size - 1; i++) {
      const k = j * row + i * 4;
      if (h[k] < 0.012) continue;
      const curvature = Math.abs(4 * h[k] - h[k - 4] - h[k + 4] - h[k - row] - h[k + row]) / step;
      h[k + 3] = Math.max(h[k + 3], smoothstep(curvature, 0.22, 0.78));
      const limit = Math.min(48, i / stride, (size - 1 - j) / stride);
      let shade = 0;
      for (let n = 1; n <= limit; n++) {
        const slope = (h[k + (row - 4) * stride * n] - h[k]) / (n * stride * step * Math.SQRT2);
        shade = Math.max(shade, smoothstep(slope, 0.15, 0.92) * (1 - n / 52));
        if (shade >= 1 - (n + 1) / 52) break;
      }
      h[k + 2] = shade;
    }
  }
  if (focus) {
    const project = projects[0];
    const terrace = (p: XZ, radius: number, height: number, completion?: number) => {
      stamp(p, radius * 1.8, (k, x, z) => {
        const d2 = (x * x + z * z) / (radius * radius);
        const falloff = Math.exp(-d2 * d2);
        h[k + 1] += height * falloff;
        if (completion !== undefined) maturity[k / 4] = Math.round(lerp(maturity[k / 4], completion * 255, 0.42 * falloff));
      });
    };
    for (const k of project.knolls) terrace(k, k.radius * 1.18, k.height, k.completion);
    for (const c of project.leafSites) terrace(c, c.radius * 1.35, c.height);
    for (let k = 0; k < h.length; k += 4) { h[k + 1] = 0.28 * Math.tanh(h[k + 1] / 0.28); }
  }
  return { data: h, maturity };
}

interface FocusCellCard { id: string; x: number; z: number; tier: 0 | 1 | 2 | 3; tier1Id: string | null; tier2Id: string | null; weight: number; statusCode: number; }

interface FocusBakeInput { macro: BakeInput; cx: number; cz: number; size: number; step: number; focusGrid: number; cards: FocusCellCard[]; }

interface FocusBakePayload {
  cx: number;
  cz: number;
  size: number;
  step: number;
  top: number;
  data: Float32Array;
  maturity: Uint8Array;
  full: Float32Array;
  ids: Float32Array;
  edges: Float32Array;
  focusCardGrid: Uint16Array;
}

// Pure, DOM- and Three.js-free focus bake kernel so interactive project switches
// run off the main thread in a Web Worker with transferable TypedArray buffers.
function bakeFocusPayload(input: FocusBakeInput, macroFn: (b: BakeInput, f?: Float32Array) => Relief): FocusBakePayload {
  const { macro, cx, cz, size, step, focusGrid: n, cards } = input;
  const clamp = (x: number, min: number, max: number) => Math.max(min, Math.min(max, x));
  const mid = (n - 1) / 2;
  const warp = (x: number, z: number, out: [number, number]) => {
    const f = (2 * Math.PI * 2.8) / size;
    x += size * 0.036 * Math.sin(f * z + 0.43);
    z += size * 0.032 * Math.sin(f * x - 0.72);
    const a = 0.8 * x + 0.6 * z, b = 0.8 * z - 0.6 * x;
    const u = a + size * 0.011 * Math.sin(2.3 * f * b + 1.2);
    const v = b + size * 0.010 * Math.sin(2.3 * f * u - 0.4);
    out[0] = 0.8 * u - 0.6 * v;
    out[1] = 0.6 * u + 0.8 * v;
  };
  const full = new Float32Array(n * n);
  const { data, maturity } = macroFn(macro, full);
  let top = 0;
  for (let i = 0; i < full.length; i++) {
    const h = Math.max(full[i], data[i * 4]) + 0.28;
    if (h > top) top = h;
  }
  const texel = (x: number, z: number) => {
    const grid = (v: number) => clamp(Math.round(v / step + mid), 0, n - 1);
    return grid(z - cz) * n + grid(x - cx);
  };
  const leaf = new Uint16Array(n * n);
  const ids = new Float32Array(n * n * 4);
  const edges = new Float32Array(n * n * 4);
  const tier1 = new Uint16Array(leaf.length);
  const tier2 = new Uint16Array(leaf.length);
  const count = cards.length;
  const buckets = clamp(Math.ceil(Math.sqrt(count)), 4, 64);
  const pitch = (size * 1.2) / buckets;
  const start = -size * 0.6;
  const bucket = (x: number) => clamp(Math.floor((x - start) / pitch), 0, buckets - 1);
  const head = new Int32Array(buckets * buckets).fill(-1);
  const next = new Int32Array(count);
  const sx = new Float32Array(count);
  const sz = new Float32Array(count);
  const cost = new Float32Array(count);
  const branches = new Uint16Array(count);
  const fans = new Uint16Array(count);
  const cardIndex = new Map<string, number>();
  cards.forEach((c, i) => cardIndex.set(c.id, i + 1));
  const q: [number, number] = [0, 0];
  cards.forEach((c, i) => {
    warp(c.x - cx, c.z - cz, q);
    sx[i] = q[0];
    sz[i] = q[1];
    cost[i] = 1 / (0.82 + 0.18 * clamp(c.weight, 0, 1)) ** 2;
    branches[i] = cardIndex.get(c.tier1Id ?? c.id)!;
    fans[i] = cardIndex.get(c.tier2Id ?? c.tier1Id ?? c.id)!;
    const b = bucket(q[1]) * buckets + bucket(q[0]);
    next[i] = head[b];
    head[b] = i;
  });
  const nearest = (limit: number) => {
    const bx = bucket(q[0]), bz = bucket(q[1]);
    const dx = q[0] - start - bx * pitch, dz = q[1] - start - bz * pitch;
    let margin = Math.min(dx, dz, pitch - dx, pitch - dz);
    let best = limit, winner = -1;
    for (let r = 0; r < buckets; r++, margin += pitch) {
      const left = Math.max(0, bx - r), right = Math.min(buckets - 1, bx + r);
      for (let row = Math.max(0, bz - r); row <= Math.min(buckets - 1, bz + r); row++) {
        const inside = Math.abs(row - bz) < r;
        for (let col = left; col <= right; col++) {
          if (inside && Math.abs(col - bx) < r) continue;
          for (let s = head[row * buckets + col]; s >= 0; s = next[s]) {
            const d = ((q[0] - sx[s]) ** 2 + (q[1] - sz[s]) ** 2) * cost[s];
            if (d < best) { best = d; winner = s; }
          }
        }
      }
      if (margin * margin >= best) break;
    }
    return winner;
  };
  for (let j = 0; j < n && count; j++) {
    const z = j * step - size / 2;
    for (let i = 0; i < n; i++) {
      const x = i * step - size / 2, k = j * n + i;
      warp(x, z, q);
      const winner = nearest(full[k] < 0.04 ? 0.54 ** 2 : Infinity);
      if (winner < 0) continue;
      tier1[k] = branches[winner];
      tier2[k] = fans[winner];
      leaf[k] = winner + 1;
    }
  }
  cards.forEach((c, i) => {
    const k = texel(c.x, c.z);
    tier1[k] = branches[i];
    tier2[k] = fans[i];
    leaf[k] = i + 1;
  });
  for (let k = 0; k < leaf.length; k++) {
    const a = k * 4;
    ids[a] = tier1[k];
    ids[a + 1] = tier2[k];
    ids[a + 2] = leaf[k];
    ids[a + 3] = leaf[k] ? cards[leaf[k] - 1].statusCode : 0;
  }
  const grids = [tier1, tier2, leaf];
  for (let channel = 0; channel < 3; channel++) {
    const grid = grids[channel];
    for (let k = 0; k < grid.length; k++) {
      const id = grid[k], col = k % n, row = (k - col) / n;
      const boundary = id && (
        (col < n - 1 && grid[k + 1] && grid[k + 1] !== id) ||
        (col && grid[k - 1] && grid[k - 1] !== id) ||
        (row < n - 1 && grid[k + n] && grid[k + n] !== id) ||
        (row > 0 && grid[k - n] && grid[k - n] !== id)
      );
      edges[k * 4 + channel] = boundary ? step / 2 : 1;
    }
    const diag = step * Math.SQRT2;
    for (const dir of [1, -1]) {
      const stride = dir * 4, row = stride * n;
      for (let j = 1; j < n - 1; j++) {
        for (let i = 1; i < n - 1; i++) {
          const k = j * n + i, a = (dir === 1 ? k : grid.length - 1 - k) * 4 + channel;
          edges[a] = Math.min(edges[a], edges[a - stride] + step, edges[a - row] + step, edges[a - row + stride] + diag, edges[a - row - stride] + diag);
        }
      }
    }
  }
  return { cx, cz, size, step, top, data, maturity, full, ids, edges, focusCardGrid: leaf };
}

function createBlobWorker(source: string) {
  const url = URL.createObjectURL(new Blob([source], { type: "text/javascript" }));
  try { return new Worker(url); } finally { URL.revokeObjectURL(url); }
}

function focusWorker() {
  return createBlobWorker(`const bakeMacro = ${bakeMacro};
  const bakeFocusPayload = ${bakeFocusPayload};
  onmessage = ({data: {seq, key, input}}) => {
    const payload = bakeFocusPayload(input, bakeMacro);
    postMessage({seq, key, payload}, [
      payload.data.buffer, payload.maturity.buffer, payload.full.buffer,
      payload.ids.buffer, payload.edges.buffer, payload.focusCardGrid.buffer,
    ]);
  }`);
}

function toBakeProject(project: TopoProjectLayout, focus: boolean): BakeProject {
  return {
    ridges: focus ? project.ridges : project.ridges.filter(r => r.macroVisible),
    summit: project.summit,
    summitCrownRadius: project.summitCrownRadius,
    summitMaturity: project.summitMaturity,
    knolls: focus ? project.knolls.map(({ x, z, radius, height, completion }) => ({ x, z, radius, height, completion })) : [],
    leafSites: focus ? project.cards.filter(c => c.tier === 3).map(({ x, z, knollRadius, knollHeight }) =>
      ({ x, z, radius: knollRadius, height: knollHeight })) : [],
  };
}

function focusBakeProjects(project: TopoProjectLayout, allProjects: readonly TopoProjectLayout[]): TopoProjectLayout[] {
  const { cx, cz, size } = project.focusBox;
  const boxHalf = size * 0.5;
  const intersects = (p: XZ, radius: number) =>
    Math.abs(p.x - cx) <= boxHalf + radius && Math.abs(p.z - cz) <= boxHalf + radius;
  const neighbors = allProjects.filter(other => {
    if (other === project) return false;
    const base = other.ridges[0];
    return other.ridges.some(r => r.macroVisible && intersects(r, r.length * 3.25))
      || (base && intersects(base, base.length * 3.7))
      || intersects(other.summit, other.summitCrownRadius * 0.86 + 0.36);
  });
  return [project, ...neighbors];
}

function buildFocusInput(project: TopoProjectLayout, allProjects: readonly TopoProjectLayout[]): FocusBakeInput {
  const { cx, cz, size } = project.focusBox;
  const step = size / (FOCUS_GRID - 1);
  const macro: BakeInput = {
    size: FOCUS_GRID, step, cx, cz, focus: true,
    projects: focusBakeProjects(project, allProjects).map((p, i) => toBakeProject(p, i === 0)),
  };
  const cards: FocusCellCard[] = project.cards.map(c => ({ id: c.id, x: c.x, z: c.z, tier: c.tier, tier1Id: c.tier1Id, tier2Id: c.tier2Id, weight: c.weight, statusCode: c.statusCode }));
  return { macro, cx, cz, size, step, focusGrid: FOCUS_GRID, cards };
}

function growthWorker() {
  return createBlobWorker(`const caches = [];
  const bake = ${bakeMacro};
  onmessage = ({data: {seq, inputs}}) => {
    const fields = inputs.map((input, i) => {
      if (!input) return;
      if (input.cache) caches[i] = input.cache;
      return bake({...input, cache: caches[i]});
    });
    postMessage({seq, fields}, fields.flatMap(f => f ? [f.data.buffer, f.maturity.buffer] : []));
  }`);
}

// Both meshes and CPU picking address the same texel centres, including the outer row.
class HeightField {
  readonly texture: THREE.DataTexture;
  data: Float32Array;
  readonly maturityTex: THREE.DataTexture;
  maturity: Uint8Array;
  full: Float32Array;
  private cache?: BakeInput["cache"];
  prevTexture?: THREE.DataTexture;
  prevMaturityTex?: THREE.DataTexture;
  cx = 0;
  cz = 0;
  step = 1;
  constructor(
    readonly size: number,
    readonly growth = { value: 1 },
    initial?: { data: Float32Array; maturity: Uint8Array; full: Float32Array },
  ) {
    this.texture = floatMap(size, size, initial?.data);
    this.data = this.texture.image.data as Float32Array;
    this.maturityTex = maturityMap(size, initial?.maturity);
    this.maturity = this.maturityTex.image.data as Uint8Array;
    this.full = initial?.full ?? new Float32Array(size * size);
  }
  capture() {
    const prev = this.prevTexture ??= floatMap(this.size, this.size);
    const ink = this.prevMaturityTex ??= maturityMap(this.size);
    const height = prev.image.data as Float32Array, maturity = ink.image.data as Uint8Array;
    const mix = this.growth.value;
    if (mix >= 0.999) {
      height.set(this.data);
      maturity.set(this.maturity);
    } else {
      // A second update can arrive while the previous rise is still visible.
      for (let i = 0; i < height.length; i++) height[i] = lerp(height[i], this.data[i], mix);
      for (let i = 0; i < maturity.length; i++) maturity[i] = Math.round(lerp(maturity[i], this.maturity[i], mix));
    }
    prev.needsUpdate = ink.needsUpdate = true;
  }
  dispose() {
    this.texture.dispose();
    this.maturityTex.dispose();
    this.prevTexture?.dispose();
    this.prevMaturityTex?.dispose();
  }
  sample(x: number, z: number, relief = 0, mix = this.growth.value, full = false) {
    const { size, step, data } = this, mid = (size - 1) / 2;
    const u = clamp((x - this.cx) / step + mid, 0, size - 1);
    const v = clamp((z - this.cz) / step + mid, 0, size - 1);
    const i = Math.min(Math.floor(u), size - 2), j = Math.min(Math.floor(v), size - 2);
    const a = (j * size + i) * 4, b = a + size * 4;
    const prev = mix < 0.999 ? this.prevTexture?.image.data : undefined;
    const at = (k: number) => {
      if (full) return this.full[k / 4];
      const h = data[k] + relief * data[k + 1];
      return prev ? lerp(prev[k] + relief * prev[k + 1], h, mix) : h;
    };
    return lerp(lerp(at(a), at(a + 4), u - i), lerp(at(b), at(b + 4), u - i), v - j);
  }
  bakeStructure(projects: TopoProjectLayout[], focus: boolean) {
    // Stamp order is invariant until the next structural bake. Bound the cache even for dense graphs.
    let count = 0;
    for (const project of projects) { for (const r of project.ridges) { if (focus || r.macroVisible) count += Math.min(this.size, Math.ceil(6.5 * r.length / this.step) + 1) ** 2; } }
    this.cache = { shapes: new Float32Array(Math.min(count, focus ? 4 << 20 : 2 << 20)), relax: new Float32Array(this.full.length) };
    this.apply(bakeMacro(this.input(projects, focus), this.full));
  }
  input(projects: TopoProjectLayout[], focus: boolean, transfer?: Transferable[]): BakeInput {
    const { size, step, cx, cz } = this;
    const cache = this.cache;
    if (cache && transfer) {
      transfer.push(cache.shapes.buffer, cache.relax.buffer);
      this.cache = undefined;
    }
    const fields = projects.map((p, i) => toBakeProject(p, focus && i === 0));
    return { size, step, cx, cz, projects: fields, focus, cache };
  }
  apply({ data, maturity }: Relief) {
    this.data.set(data);
    this.maturity.set(maturity);
    this.texture.needsUpdate = this.maturityTex.needsUpdate = true;
  }
}

class FocusField extends HeightField {
  readonly ids: THREE.DataTexture;
  readonly edges: THREE.DataTexture;
  focusCardGrid: Uint16Array;
  private statuses: number[] = [];
  readonly cardIndex = new Map<string, number>();
  readonly box = new THREE.Box3();
  boxSize = 1;
  appliedKey = "";
  uploadStage: 0 | 1 | 2 = 0;
  constructor(terrain: Terrain, project: TopoProjectLayout, payload: FocusBakePayload, key: string) {
    super(FOCUS_GRID, terrain.growth, { data: payload.data, maturity: payload.maturity, full: payload.full });
    this.ids = floatMap(FOCUS_GRID, FOCUS_GRID, payload.ids);
    this.edges = floatMap(FOCUS_GRID, FOCUS_GRID, payload.edges);
    this.focusCardGrid = payload.focusCardGrid;
    this.cx = payload.cx;
    this.cz = payload.cz;
    this.step = payload.step;
    this.boxSize = payload.size;
    this.appliedKey = key;
    this.cardIndex.clear();
    project.cards.forEach((c, i) => this.cardIndex.set(c.id, i + 1));
    this.statuses = project.cards.map(c => c.statusCode);
    this.box.min.set(payload.cx - payload.size / 2, -0.01, payload.cz - payload.size / 2);
    this.box.max.set(payload.cx + payload.size / 2, payload.top + 0.01, payload.cz + payload.size / 2);
    this.syncIdsStatus();
  }
  private syncIdsStatus() {
    const ids = this.ids.image.data as Float32Array;
    let statusDirty = false;
    for (let i = 0; i < this.focusCardGrid.length; i++) {
      const idx = this.focusCardGrid[i];
      if (!idx) continue;
      const code = this.statuses[idx - 1];
      if (ids[i * 4 + 3] !== code) {
        ids[i * 4 + 3] = code;
        statusDirty = true;
      }
    }
    if (statusDirty) this.ids.needsUpdate = true;
  }
  containsXZ(x: number, z: number): boolean {
    const half = this.boxSize * 0.5;
    return Math.abs(x - this.cx) <= half && Math.abs(z - this.cz) <= half;
  }
  // Spread 5x RGBA32F/R8 uploads across 2 frames so first entry into a large project stays hitch-free.
  uploadStep(renderer: THREE.WebGLRenderer): boolean {
    if (this.uploadStage === 0) {
      this.texture.needsUpdate = this.maturityTex.needsUpdate = true;
      renderer.initTexture(this.texture);
      renderer.initTexture(this.maturityTex);
      this.uploadStage = 1;
      return false;
    }
    if (this.uploadStage === 1) {
      this.ids.needsUpdate = this.edges.needsUpdate = true;
      renderer.initTexture(this.ids);
      renderer.initTexture(this.edges);
      this.uploadStage = 2;
      return true;
    }
    return true;
  }
  syncStatus({ cards }: TopoProjectLayout) {
    if (!cards.some((c, i) => this.statuses[i] !== c.statusCode)) return;
    this.statuses = cards.map(c => c.statusCode);
    this.syncIdsStatus();
  }
  private texel(x: number, z: number) {
    const mid = (FOCUS_GRID - 1) / 2;
    const grid = (v: number) => clamp(Math.round(v / this.step + mid), 0, FOCUS_GRID - 1);
    return grid(z - this.cz) * FOCUS_GRID + grid(x - this.cx);
  }
  cardAt(p: XZ) { return this.focusCardGrid[this.texel(p.x, p.z)]; }
  // Match the continuous height field used by the bicubic surface shader and center-dense mesh.
  private meshHeight(x: number, z: number, relief: number) { return this.sample(x, z, relief); }
  intersect(ray: THREE.Ray, relief: number, hit: THREE.Vector3) {
    if (!ray.intersectBox(this.box, hit)) return false;
    // Slab intersection can land a few ULPs beyond a side face.
    this.box.clampPoint(hit, hit);
    const { x, y, z } = hit, d = ray.direction;
    const stride = 0.5 * this.step;
    const limit = (this.box.min.y - y) / d.y;
    for (let t = 0; t <= limit + stride; t += stride) {
      const px = x + d.x * t, pz = z + d.z * t;
      if (px < this.box.min.x || px > this.box.max.x || pz < this.box.min.z || pz > this.box.max.z) break;
      if (y + d.y * t > this.meshHeight(px, pz, relief)) continue;
      if (t === 0) return false;
      let lo = t - stride, hi = t;
      for (let b = 0; b < 12; b++) {
        const m = (lo + hi) / 2;
        if (y + d.y * m > this.meshHeight(x + d.x * m, z + d.z * m, relief)) lo = m;
        else hi = m;
      }
      hit.set(x, y, z).addScaledVector(d, hi);
      return true;
    }
    return false;
  }
  dispose() {
    super.dispose();
    this.ids.dispose();
    this.edges.dispose();
  }
}

class Terrain extends HeightField {
  focus?: FocusField;
  readonly uniforms = {
    uTerrainTex: { value: this.texture }, uFocusHeightTex: { value: this.texture },
    uMaturityTex: { value: this.maturityTex }, uFocusMaturityTex: { value: this.maturityTex },
    uPrevTerrainTex: { value: this.texture }, uPrevFocusHeightTex: { value: this.texture },
    uPrevMaturityTex: { value: this.maturityTex }, uPrevFocusMaturityTex: { value: this.maturityTex },
    uGrowthMix: this.growth,
    uFocusCellIdTex: { value: this.texture }, uFocusCellEdgeTex: { value: this.texture },
    uFocusBox: { value: new V3(0, 0, 1) }, uReliefMix: { value: 0 }, uZoomScale: { value: 1 },
    uCursorXZ: { value: new V2() }, uCursorActive: { value: 0 }, uLensRadius: { value: 1 },
    uFocusRing: { value: new V4(0, 0, 0, 0) },
    uFocusRingColor: { value: new THREE.Color(0x2e4f6a) },
    uNeighborFade: { value: 0 }, uGlowCount: { value: 0 },
    uGlowPos: { value: Array.from({ length: 16 }, () => new V4(0, 0, 0, 0)) },
    uGlowMeta: { value: Array.from({ length: 16 }, () => new V4(0, 0, 0, 0)) },
    uStep: { value: 1 }, uTime: { value: 0 }, uDpr: { value: 1 },
    uFocusMix: { value: 0 }, uSpringFade: { value: 1 }, uSlot: { value: -1 },
    uLabels: { value: Array.from({ length: MAX_LABELS }, () => new V2(-500, -500)) },
    uLabelCount: { value: 0 }, uInteracting: { value: 0 },
    uMarkCount: { value: 0 },
    uMarkPos: { value: Array.from({ length: MAX_GROUND_MARKS }, () => new V4(0, 0, 0, 0)) },
    uMarkMeta: { value: Array.from({ length: MAX_GROUND_MARKS }, () => new V4(0, 0, 0, 0)) },
    uZoomFactor: { value: 0 }, uPixelWorld: { value: 0 }, uViewport: { value: new V2() },
  };
  constructor() { super(GRID); }
  captureGrowth(focused: boolean) {
    this.capture();
    const u = this.uniforms;
    u.uPrevTerrainTex.value = this.prevTexture!;
    u.uPrevMaturityTex.value = this.prevMaturityTex!;
    if (focused && this.focus) {
      this.focus.capture();
      u.uPrevFocusHeightTex.value = this.focus.prevTexture!;
      u.uPrevFocusMaturityTex.value = this.focus.prevMaturityTex!;
    }
  }
  bindFocus(f: FocusField) {
    this.focus = f;
    const u = this.uniforms;
    u.uFocusBox.value.set(f.cx, f.cz, f.boxSize);
    u.uFocusHeightTex.value = f.texture;
    u.uFocusMaturityTex.value = f.maturityTex;
    u.uFocusCellIdTex.value = f.ids;
    u.uFocusCellEdgeTex.value = f.edges;
    u.uPrevFocusHeightTex.value = f.prevTexture ?? f.texture;
    u.uPrevFocusMaturityTex.value = f.prevMaturityTex ?? f.maturityTex;
  }
  baseHeight(p: XZ, mix = this.uniforms.uFocusMix.value, full = false) {
    const growth = full ? 1 : this.growth.value;
    if (!this.focus || mix <= 0 || !this.focus.containsXZ(p.x, p.z)) return this.sample(p.x, p.z, 0, growth, full);
    if (!full) {
      const fe = Math.max(Math.abs(p.x - this.focus.cx), Math.abs(p.z - this.focus.cz)) / this.focus.boxSize;
      const m = mix * (1 - smoothstep(fe, 0.39, 0.49));
      if (m <= 0.001) return this.sample(p.x, p.z, 0, growth, false);
      const local = this.focus.sample(p.x, p.z, this.uniforms.uReliefMix.value, growth, false);
      return m >= 0.999 ? local : lerp(this.sample(p.x, p.z, 0, growth, false), local, m);
    }
    const local = this.focus.sample(p.x, p.z, this.uniforms.uReliefMix.value, growth, full);
    return mix === 1 ? local : lerp(this.sample(p.x, p.z, 0, growth, full), local, mix);
  }
  height(p: XZ, mix = this.uniforms.uFocusMix.value) { return this.baseHeight(p, mix); }
  // The first visible contour is at 0.14. Include the skirt below it and the suspended canopy.
  bounds(projects: TopoProjectLayout[], yaw: number, elevation: number, channel: 0 | 1) {
    const c = Math.cos(yaw), s = Math.sin(yaw), sin = Math.sin(elevation), cos = Math.cos(elevation);
    const grid = channel === 1 ? this.focus! : this;
    const { step, size, full, cx, cz } = grid, mid = (size - 1) / 2;
    const height = (p: XZ) => this.baseHeight(p, channel, true);
    let left = Infinity, right = -Infinity, low = Infinity, high = -Infinity;
    function include(x: number, y: number, z: number, pad: number) {
      const u = x * c - z * s;
      const v = y * cos - (x * s + z * c) * sin;
      left = Math.min(left, u - pad);
      right = Math.max(right, u + pad);
      low = Math.min(low, v - pad);
      high = Math.max(high, v + pad);
    }
    for (let j = 0; j < size; j++) { for (let i = 0; i < size; i++) { const y = full[j * size + i]; if (y >= 0.12) include(cx + (i - mid) * step, y, cz + (j - mid) * step, step); } }
    for (const p of projects) {
      include(p.entry.x, height(p.entry), p.entry.z, 0.24);
      include(p.summit.x, height(p.summit) + p.terminalHoverHeight * CANOPY_BRIM + 0.16, p.summit.z, 0.34);
      for (const m of p.milestones) include(m.x, height(m) + INCOMPLETE_LIFT, m.z, 0.10);
      for (const site of [...p.pins, ...p.specs]) { include(site.x, height(site), site.z, 0.16); }
    }
    return { left, right, low, high };
  }
}

const sampling = /* glsl */ `
  uniform vec3 uFocusBox;
  uniform float uGrowthMix;
  vec2 focusGrid(vec2 p) {
    return ((p-uFocusBox.xy)/uFocusBox.z+0.5)*${FOCUS_GRID - 1}.;
  }
  // RGBA32F linear filtering is optional in WebGL2. Interpolate explicitly on both paths.
  vec4 bilinear(sampler2D tex, vec2 grid) {
    ivec2 last=textureSize(tex,0)-1;
    vec2 g=clamp(grid,vec2(0.),vec2(last));
    ivec2 a=ivec2(floor(g)), b=min(a+1,last);
    vec2 f=fract(g);
    return mix(mix(texelFetch(tex,a,0),texelFetch(tex,ivec2(b.x,a.y),0),f.x),
               mix(texelFetch(tex,ivec2(a.x,b.y),0),texelFetch(tex,b,0),f.x),f.y);
  }
  vec4 crWeights(float t) {
    float t2=t*t, t3=t2*t;
    return 0.5*vec4(-t+2.0*t2-t3, 2.0-5.0*t2+3.0*t3, t+4.0*t2-3.0*t3, -t2+t3);
  }
  vec4 crDeriv(float t) {
    float t2=t*t;
    return 0.5*vec4(-1.0+4.0*t-3.0*t2, -10.0*t+9.0*t2, 1.0+8.0*t-9.0*t2, -2.0*t+3.0*t2);
  }
  // 4x4 Catmull-Rom bicubic surface evaluation yielding C1 height and exact analytic gradient.
  vec3 bicubicField(sampler2D tex, vec2 grid, float reliefMix, float stepWorld) {
    ivec2 last=textureSize(tex,0)-1;
    vec2 g=clamp(grid,vec2(0.0),vec2(last));
    ivec2 base=ivec2(floor(g));
    vec2 f=g-vec2(base);
    vec4 wx=crWeights(f.x), dwx=crDeriv(f.x);
    vec4 wy=crWeights(f.y), dwy=crDeriv(f.y);
    vec4 rowVal=vec4(0.0), rowDx=vec4(0.0);
    for (int j=0; j<4; j++) {
      int y=clamp(base.y+j-1,0,last.y);
      vec4 s0=texelFetch(tex,ivec2(clamp(base.x-1,0,last.x),y),0);
      vec4 s1=texelFetch(tex,ivec2(clamp(base.x,0,last.x),y),0);
      vec4 s2=texelFetch(tex,ivec2(clamp(base.x+1,0,last.x),y),0);
      vec4 s3=texelFetch(tex,ivec2(clamp(base.x+2,0,last.x),y),0);
      vec4 vals=vec4(s0.r+reliefMix*s0.g, s1.r+reliefMix*s1.g, s2.r+reliefMix*s2.g, s3.r+reliefMix*s3.g);
      rowVal[j]=dot(wx,vals);
      rowDx[j]=dot(dwx,vals);
    }
    return vec3(max(0.0,dot(wy,rowVal)), dot(wy,rowDx)/stepWorld, dot(dwy,rowVal)/stepWorld);
  }
`;

const field = sampling + /* glsl */ `
  uniform sampler2D uTerrainTex, uFocusHeightTex, uPrevTerrainTex, uPrevFocusHeightTex;
  uniform float uTime, uStep, uFocusMix, uReliefMix, uSpringFade, uSlot, uZoomFactor, uPixelWorld;
  uniform vec2 uViewport;
  float visibility(float slot) { return 1.0; }
  vec4 growingField(sampler2D tex,sampler2D prev,vec2 grid) {
    vec4 h=bilinear(tex,grid);
    if(uGrowthMix<.999) h=mix(bilinear(prev,grid),h,uGrowthMix);
    return h;
  }
  vec4 overview(vec2 p) { return growingField(uTerrainTex,uPrevTerrainTex,p/uStep+255.5); }
  vec4 localField(vec2 p) { return growingField(uFocusHeightTex,uPrevFocusHeightTex,focusGrid(p)); }
  float localHeight(vec2 p) {
    vec2 h=localField(p).rg;
    return h.r+uReliefMix*h.g;
  }
  float terrainHeight(vec2 p) {
    if(uFocusMix<=0.) return overview(p).r;
    vec2 fe=abs(p-uFocusBox.xy)/uFocusBox.z;
    float m=uFocusMix*(1.-smoothstep(.39,.49,max(fe.x,fe.y)));
    if(m<=0.001) return overview(p).r;
    if(m>=0.999) return localHeight(p);
    return mix(overview(p).r,localHeight(p),m);
  }
`;

const porcelain = /* glsl */ `
  uniform sampler2D uFocusCellIdTex,uFocusCellEdgeTex;
  uniform vec4 uFocusRing;
  uniform vec3 uFocusRingColor;
  uniform int uGlowCount;
  uniform vec4 uGlowPos[16];
  uniform vec4 uGlowMeta[16];
  uniform vec2 uCursorXZ;
  uniform float uCursorActive,uLensRadius,uInteracting;

  float strata(vec2 g,vec3 weights) {
    vec3 edge=bilinear(uFocusCellEdgeTex,g).rgb;
    vec3 bevel=weights*(1.-smoothstep(vec3(0.),vec3(.09),edge));
    return max(bevel.r,max(bevel.g,bevel.b));
  }
  float bevelNormal(inout vec3 n,vec2 g,float relief) {
    float uStrataMix=smoothstep(1.55,3.60,uZoomScale);
    if(uStrataMix<=0. || uInteracting>.5) return 0.;
    vec3 weights=vec3(1.,.8*smoothstep(1.9,3.,uZoomScale),.62*smoothstep(2.6,4.,uZoomScale));
    // Central differences of the recessed paper face, in world units.
    float stepWorld=uFocusBox.z/${FOCUS_GRID - 1}.;
    vec2 d=vec2(max(1.,.024/stepWorld),0.);
    vec2 grad=vec2(strata(g+d,weights)-strata(g-d,weights),
                   strata(g+d.yx,weights)-strata(g-d.yx,weights));
    grad*=.09/(3.*d.x*stepWorld);
    vec2 tilt=grad/max(1.,length(grad))*uStrataMix*relief;
    n=normalize(n+vec3(tilt.x,0.,tilt.y)*.022);
    return dot(tilt,vec2(-.74,.67));
  }

  void glaze(inout vec3 color,inout vec3 ink,vec3 celadon,float relief) {
    vec2 g=focusGrid(vXZ);
    float lens=uCursorActive*(1.-smoothstep(.16,1.,length(vXZ-uCursorXZ)/uLensRadius));
    ivec2 idPos=clamp(ivec2(floor(g+.5)),ivec2(0),textureSize(uFocusCellIdTex,0)-1);
    float status=texelFetch(uFocusCellIdTex,idPos,0).a;
    if(uZoomScale>1.9 || uCursorActive>0.) {
      vec3 weights=smoothstep(vec3(1.9,2.45,3.3),vec3(2.75,3.6,4.9),vec3(uZoomScale));
      float groove=strata(g,mix(vec3(.032,.022,.015)*weights,vec3(.09,.07,.05),lens));
      if(status==1.) color=mix(color,vec3(62.,90.,114.)/255.,.03*lens);
      if(status==2.) color=mix(color,celadon,.02*lens);
      if(status==3.) color=mix(color,vec3(51.,65.,85.)/255.,.02*lens);
      if(status==4.) {
        float errStrength=max(lens*.11,smoothstep(2.,3.2,uZoomScale)*.085);
        float errFeather=smoothstep(0.,.085,bilinear(uFocusCellEdgeTex,g).b);
        color=mix(color,vec3(166.,61.,47.)/255.,errStrength*errFeather*relief);
      }
      vec3 seam=mix(celadon,vec3(154.,52.,18.)/255.,status==4. ? lens : 0.);
      color=mix(color,seam,groove*relief);
    }
    for(int i=0;i<16;i++) {
      if(i>=uGlowCount) break;
      vec4 pos=uGlowPos[i];
      vec4 meta=uGlowMeta[i];
      vec2 d=(vXZ-pos.xy)/max(pos.z,0.001);
      float r2=dot(d,d);
      float falloff=pos.w>.5 ? (.56*exp(-r2*1.85)+.44*exp(-r2*5.4)) : exp(-r2*2.35);
      float wash=falloff*meta.a*relief;
      color=mix(color,meta.rgb,wash);
      ink=mix(ink,meta.rgb,min(pos.w>.5 ? .68 : .34, wash*(pos.w>.5 ? 1.55 : 1.1)));
    }
  }
`;

function stone(terrain: Terrain, focus = false) {
  return new THREE.ShaderMaterial({
    uniforms: terrain.uniforms, defines: { MAX_LABELS, MAX_GROUND_MARKS, FOCUS: focus ? 1 : 0 },
    transparent: focus,
    depthTest: true,
    depthWrite: true,
    polygonOffset: focus,
    polygonOffsetFactor: focus ? -2 : 0,
    polygonOffsetUnits: focus ? -2 : 0,
    vertexShader: field + `
      varying vec2 vXZ;
      varying vec3 vN;
      varying float vHeight,vShade,vContourRelax,vDepth,vRidge;
      void main() {
        #if FOCUS
          vXZ=uFocusBox.xy+position.xz*uFocusBox.z;
          vec4 h=localField(vXZ);
          vHeight=h.r+uReliefMix*h.g;
          vec2 d=vec2(uFocusBox.z/${FOCUS_GRID - 1}.,0.);
          vec2 l=localField(vXZ-d).rg,r=localField(vXZ+d).rg;
          vec2 t=localField(vXZ-d.yx).rg,b=localField(vXZ+d.yx).rg;
          vec4 macro=vec4(l.x,r.x,t.x,b.x);
          vec4 sides=macro+uReliefMix*vec4(l.y,r.y,t.y,b.y);
          vec4 eye=modelViewMatrix*vec4(position.x,vHeight+0.0025*uFocusMix,position.z,1.);
        #else
          vXZ=position.xz*(511.*uStep);
          vec4 h=overview(vXZ);
          vHeight=h.r;
          vec2 d=vec2(uStep,0.);
          vec4 macro=vec4(overview(vXZ-d).r,overview(vXZ+d).r,overview(vXZ-d.yx).r,overview(vXZ+d.yx).r);
          vec4 sides=macro;
          float fSink=0.;
          if(uFocusMix>0.002) {
            vec2 fe=abs(vXZ-uFocusBox.xy)/uFocusBox.z;
            float fMask=1.-smoothstep(.39,.48,max(fe.x,fe.y));
            if(fMask>0.001) {
              fSink=0.015*uFocusMix*fMask*smoothstep(.004,.04,localHeight(vXZ));
            }
          }
          vec4 eye=modelViewMatrix*vec4(position.x,vHeight-fSink,position.z,1.);
        #endif
        vN=normalize(vec3(sides.x-sides.y,2.*d.x,sides.z-sides.w));
        float crest=(4.*h.r-dot(macro,vec4(1.)))/(d.x*d.x);
        vRidge=smoothstep(1.5,6.,crest);
        vShade=h.b;
        vContourRelax=h.a;
        vDepth=-eye.z;
        gl_Position=projectionMatrix*eye;
      }
    `,
    fragmentShader: sampling + `
      uniform sampler2D uTerrainTex,uFocusHeightTex,uPrevTerrainTex,uPrevFocusHeightTex;
      uniform float uTime,uDpr,uStep,uSpringFade,uZoomFactor,uFocusMix,uZoomScale,uReliefMix;
      uniform sampler2D uMaturityTex,uPrevMaturityTex,uFocusMaturityTex,uPrevFocusMaturityTex;
      uniform vec2 uLabels[MAX_LABELS],uViewport;
      uniform int uLabelCount,uMarkCount;
      uniform float uNeighborFade;
      uniform vec4 uMarkPos[MAX_GROUND_MARKS];
      uniform vec4 uMarkMeta[MAX_GROUND_MARKS];
      varying vec2 vXZ;
      varying vec3 vN;
      varying float vHeight,vShade,vContourRelax,vDepth,vRidge;
      #if FOCUS
        ${porcelain}
      #endif
      float contour(float level,float footprint,float width) {
        float px=abs(fract(level+0.5)-0.5)/footprint;
        return 1.-smoothstep(0.,width*uDpr+0.35,px);
      }
      void main() {
        // Compute bicubic height and C1 gradient per pixel so contours stay smooth at any zoom.
        float h=vHeight;
        vec3 n=normalize(vN);
        if(vHeight>=0.002) {
          #if FOCUS
            float stepWorld=uFocusBox.z/${FOCUS_GRID - 1}.;
            vec2 fg=focusGrid(vXZ);
            vec3 surf=bicubicField(uFocusHeightTex,fg,uReliefMix,stepWorld);
            if(uGrowthMix<.999) surf=mix(bicubicField(uPrevFocusHeightTex,fg,uReliefMix,stepWorld),surf,uGrowthMix);
          #else
            vec2 og=vXZ/uStep+255.5;
            vec3 surf=bicubicField(uTerrainTex,og,0.0,uStep);
            if(uGrowthMix<.999) surf=mix(bicubicField(uPrevTerrainTex,og,0.0,uStep),surf,uGrowthMix);
          #endif
          h=surf.x;
          n=normalize(vec3(-surf.y,1.0,-surf.z));
        }
        float minorFootprint=max(fwidth(h/0.14),1e-4);
        float majorFootprint=max(fwidth(h/0.42),1e-4);
        float relief=smoothstep(.065,.18,h);
        #if FOCUS
          float bevel=bevelNormal(n,focusGrid(vXZ),relief);
          vec2 uv=(focusGrid(vXZ)+.5)/${FOCUS_GRID}.;
          float mat=texture2D(uFocusMaturityTex,uv).r;
          if(uGrowthMix<.999) mat=mix(texture2D(uPrevFocusMaturityTex,uv).r,mat,uGrowthMix);
        #else
          vec2 uv=vXZ/(uStep*${GRID}.)+.5;
          float mat=texture2D(uMaturityTex,uv).r;
          if(uGrowthMix<.999) mat=mix(texture2D(uPrevMaturityTex,uv).r,mat,uGrowthMix);
        #endif
        float sun=dot(n,normalize(vec3(-0.6,0.72,0.55)));
        vec3 mist=vec3(246.,247.,249.)/255., ink=vec3(29.,35.,43.)/255.;
        vec3 celadon=vec3(90.,118.,140.)/255.;
        vec3 paper=mix(vec3(232.,236.,241.)/255.,mist,n.y);
        vec3 shade=(sun-0.605)*vec3(.24,.211,.19)-(1.-n.y)*vec3(.085,.07,.045)-vShade*vec3(.125,.11,.09);
        vec3 raw=paper+shade*(1.-.55*vContourRelax)*mix(.74,1.,mat);
        vec3 shoulder=vec3(244.,245.,247.)/255.;
        vec3 color=raw-.5*(raw-shoulder+sqrt((raw-shoulder)*(raw-shoulder)+.0007));
        color=mix(mist,color,smoothstep(.005,.12,h));
        color=mix(color,celadon,.07*relief*vRidge*mix(.24,1.,mat));
        #if FOCUS
          color+=vec3(.022)*max(bevel,0.);
          color=mix(color,celadon,.024*max(-bevel,0.));
          glaze(color,ink,celadon,relief);
        #else
          float r=length(vXZ);
          float ripple=abs(fract(r/.75-uTime*.095+.5)-.5);
          float crest=1.-smoothstep(0.,max(.04,fwidth(r)*1.8),ripple);
          float fade=smoothstep(.12,.4,r)*(1.-smoothstep(.65,2.1,r));
          color=mix(color,celadon,uSpringFade*.20*crest*fade);
          color=mix(color,vec3(1.),uSpringFade*exp(-r*r*5.5));
          relief*=smoothstep(.45,1.44,r);
          for(int i=0;i<MAX_LABELS;i++){
            if(i>=uLabelCount) break;
            vec2 delta=(gl_FragCoord.xy/uDpr-uLabels[i])/(uViewport.x<=640. ? vec2(72.,22.) : vec2(68.,20.));
            relief*=smoothstep(.74,1.28,length(delta));
          }
        #endif
        // Only the small white centres interrupt the contour ink.
        float seatCalm=1.0;
        float slopeScale=1.0/max(0.55,n.y);
        float fwXZ=max(length(fwidth(vXZ))*slopeScale,0.0020);
        for(int i=0;i<MAX_GROUND_MARKS;i++){
          if(i>=uMarkCount) break;
          vec4 mp=uMarkPos[i];
          float rad=mp.z,kind=mp.w;
          if(kind<4.5 && (kind<1.5 || kind>3.5)){
            float d=length(vXZ-mp.xy)*slopeScale;
            if(d<rad*0.42) seatCalm=min(seatCalm,smoothstep(rad*0.24,rad*0.42,d));
          }
        }
        float minorFade=(1.-smoothstep(0.13,0.27,minorFootprint))*(1.-0.58*vContourRelax);
        float majorFade=1.-smoothstep(0.22,0.42,majorFootprint);
        float steep=max(vContourRelax,smoothstep(.1,.36,minorFootprint));
        float thin=mix(1.0,0.74,steep);
        float zoomThin=mix(1.0,0.64,uZoomFactor);
        float minor=contour(h/0.14,minorFootprint,.54*thin*zoomThin)*minorFade*mix(.46,1.,mat)*seatCalm;
        float major=contour(h/0.42,majorFootprint,1.0*thin*zoomThin)*majorFade*mix(.54,1.,mat)*seatCalm;
        #if FOCUS
          float minorZoomFade=mix(1.,0.58,smoothstep(1.8,4.5,uZoomScale));
          color=mix(color,vec3(138.,148.,163.)/255.,minor*relief*.82*minorZoomFade*mix(1.,.42,uZoomFactor));
        #else
          color=mix(color,vec3(138.,148.,163.)/255.,minor*relief*.88*mix(1.,.42,uZoomFactor));
        #endif
        color=mix(color,ink,major*relief*.86*mix(1.,.66,uZoomFactor));
        // Inlay the rings on the same surface as the contours.
        for(int i=0;i<MAX_GROUND_MARKS;i++){
          if(i>=uMarkCount) break;
          vec4 mp=uMarkPos[i];
          float rad=mp.z,kind=mp.w;
          float d=length(vXZ-mp.xy)*slopeScale;
          if(d>rad+1.05*fwXZ) continue;
          vec3 pigment=uMarkMeta[i].rgb;
          bool pending=kind==2.0;
          float width=(pending ? 0.95 : 1.05)*fwXZ;
          float ring=1.0-smoothstep(0.0,width,abs(d-rad));
          color=mix(color,pigment,ring*uMarkMeta[i].a);
          float aa=0.5*fwXZ;
          if(kind==1.0 || kind==4.0){
            float halo=1.0-smoothstep(rad*0.34-aa,rad*0.34+aa,d);
            float dotMask=1.0-smoothstep(rad*0.22-aa,rad*0.22+aa,d);
            color=mix(mix(color,vec3(1.0),halo),pigment,dotMask);
          } else if(!pending){
            bool pin=kind>4.5;
            float s=d/max(0.001,rad*(pin ? 0.28 : 0.26));
            float shadow=exp(-s*s)*0.14;
            float root=rad*(pin ? 0.14 : 0.13);
            float dotMask=1.0-smoothstep(root-aa,root+aa,d);
            color=mix(color,ink,shadow);
            color=mix(color,pigment,dotMask*(pin ? 0.82 : 0.78));
          }
        }
        #if FOCUS
          if(uFocusRing.w>0.01) {
            float fd=length(vXZ-uFocusRing.xy)*slopeScale;
            float fr=uFocusRing.z;
            float r1=1.0-smoothstep(0.0,1.15*fwXZ,abs(fd-fr));
            float r2=1.0-smoothstep(0.0,0.95*fwXZ,abs(fd-fr*1.52));
            float innerFill=(1.0-smoothstep(fr*0.82,fr,fd))*0.06;
            color=mix(color,uFocusRingColor,clamp(r1*0.82+r2*0.30+innerFill,0.0,1.0)*uFocusRing.w);
          }
        #endif
        float fog=1.-exp(-pow(clamp(vDepth,0.,24.)*.022,2.));
        #if FOCUS
          vec2 edge=abs(vXZ-uFocusBox.xy)/uFocusBox.z;
          float boxMask=1.-smoothstep(.39,.50,max(edge.x,edge.y));
          float footMask=smoothstep(.004,.055,h);
          float alpha=uFocusMix*boxMask*footMask;
          if(alpha<0.04) discard;
          gl_FragColor=vec4(mix(color,mist,fog),alpha);
        #else
          vec2 fe=abs(vXZ-uFocusBox.xy)/uFocusBox.z;
          float fBox=1.-smoothstep(.39,.49,max(fe.x,fe.y));
          if(uNeighborFade>0.002) color=mix(color,mist,uNeighborFade*(1.-fBox));
          if(uFocusMix>0.96) {
            if(fBox>0.92) {
              vec2 fg=focusGrid(vXZ);
              vec2 fhRg=bilinear(uFocusHeightTex,fg).rg;
              if(uGrowthMix<.999) fhRg=mix(bilinear(uPrevFocusHeightTex,fg).rg,fhRg,uGrowthMix);
              float fFoot=smoothstep(.015,.065,fhRg.r+uReliefMix*fhRg.g);
              if(fBox*fFoot>0.92) discard;
            }
          }
          float rim=smoothstep(.39,.5,max(abs(vXZ.x),abs(vXZ.y))/(511.*uStep));
          gl_FragColor=vec4(mix(color,mist,mix(fog,1.,rim)),1.);
        #endif
      }
    `,
  });
}

function buildHairlineRoutes(projects: TopoProjectLayout[], terrain: Terrain, group: THREE.Group) {
  if (!projects.length) return;
  const positions: number[] = [], uv: number[] = [], directions: number[] = [], indices: number[] = [];
  for (const project of projects) {
    const path = curve(project.routes[0]);
    for (let i = 0; i <= 96; i++) {
      const t = i / 96, p = path.getPointAt(t), d = path.getTangentAt(t);
      const k = positions.length / 3;
      for (const side of [-1, 1]) {
        positions.push(p.x, 0, p.y);
        directions.push(d.x, d.y, project.slot);
        uv.push(t, side);
      }
      if (i) indices.push(k - 2, k - 1, k, k, k - 1, k + 1);
    }
  }
  const geometry = new THREE.BufferGeometry();
  geometry.setAttribute("position", new THREE.Float32BufferAttribute(positions, 3));
  geometry.setAttribute("uv", new THREE.Float32BufferAttribute(uv, 2));
  geometry.setAttribute("aDirection", new THREE.Float32BufferAttribute(directions, 3));
  geometry.setIndex(indices);
  const silk = new THREE.ShaderMaterial({
    uniforms: terrain.uniforms, transparent: true, depthWrite: false, side: THREE.DoubleSide, forceSinglePass: true,
    vertexShader: field + `
      attribute vec3 aDirection;
      centroid varying vec3 vThread;
      void main() {
        vThread=vec3(uv,aDirection.z);
        vec2 p=position.xz;
        vec4 center=projectionMatrix*modelViewMatrix*vec4(p.x,overview(p).r+.018,p.y,1.);
        vec2 along=(projectionMatrix*modelViewMatrix*vec4(aDirection.x,0.,aDirection.y,0.)).xy*uViewport;
        vec2 across=vec2(-along.y,along.x)/max(length(along),1e-5);
        float taper=pow(max(0.,sin(3.14159265*uv.x)),.4);
        float halfWidth=max(.016/uPixelWorld,.65)*taper;
        center.xy+=across*halfWidth*uv.y*2./uViewport;
        gl_Position=center;
      }
    `,
    fragmentShader: `
      uniform float uTime,uSpringFade;
      centroid varying vec3 vThread;
      void main() {
        float t=vThread.x, across=vThread.y;
        float edge=exp(-across*across*3.);
        float wave=.5+.5*cos(6.283185*(t-uTime*.108+vThread.z*.37));
        float pulse=pow(wave,8.);
        float fade=smoothstep(0.,.14,t)*(1.-smoothstep(.8,1.,t));
        vec3 color=mix(vec3(90.,118.,140.),vec3(169.,192.,206.),pulse)/255.;
        gl_FragColor=vec4(color,(.34+.14*pulse)*edge*fade*uSpringFade);
      }
    `,
  });
  const mesh = new THREE.Mesh(geometry, silk);
  mesh.renderOrder = 1;
  group.add(mesh);
  return mesh;
}

const porcelainMatte = { transparent: true, depthWrite: false, side: THREE.DoubleSide, forceSinglePass: true, toneMapped: false, fog: false };
const screenRibbon = /* glsl */ `
  attribute vec3 aTangent;
  uniform vec2 uViewport;
  uniform float uDpr;
  centroid varying vec2 vStrip;
  varying float vCoverage;
  void strokeAt(vec3 pos, float width) {
    vec4 center=projectionMatrix*modelViewMatrix*vec4(pos,1.);
    vec2 along=(projectionMatrix*modelViewMatrix*vec4(aTangent,0.)).xy*uViewport;
    vec2 normal2D=vec2(-along.y,along.x)/max(length(along),1.e-6);
    // Gaussian half maximum is at |across| = 0.416. Preserve coverage below a device pixel.
    float extent=max(1./uDpr,1.2*width);
    vCoverage=1.2*width/extent;
    vStrip=uv;
    center.xy+=normal2D*extent*uv.y*2.*center.w/uViewport;
    gl_Position=center;
  }
  void stroke(float width) { strokeAt(position, width); }
`;
const ribbonEdge = /* glsl */ `
  centroid varying vec2 vStrip;
  varying float vCoverage;
  float feather() {
    float across=vStrip.y;
    return exp(-across*across*4.0)*vCoverage;
  }
`;

// Closed contours share their first vertex pair across the seam, including its centred tangent.
function ribbonGeometry(points: THREE.Vector3[], closed: boolean, dynamic = false) {
  const n = points.length, segments = closed ? n : n - 1;
  const geometry = new THREE.BufferGeometry();
  const position = new THREE.BufferAttribute(new Float32Array(n * 6), 3);
  const tangent = new THREE.BufferAttribute(new Float32Array(n * 6), 3);
  if (dynamic) {
    position.setUsage(THREE.DynamicDrawUsage);
    tangent.setUsage(THREE.DynamicDrawUsage);
  }
  const uv: number[] = [], indices: number[] = [];
  for (let i = 0; i < n; i++) {
    uv.push(i / segments, -1, i / segments, 1);
    if (i === segments) break;
    const a = i * 2, b = ((i + 1) % n) * 2;
    indices.push(a, a + 1, b, b, a + 1, b + 1);
  }
  geometry.setIndex(indices);
  geometry.setAttribute("position", position);
  geometry.setAttribute("aTangent", tangent);
  geometry.setAttribute("uv", new THREE.Float32BufferAttribute(uv, 2));
  const direction = new V3();
  function update() {
    for (let i = 0; i < n; i++) {
      const p = points[i], prev = points[i - 1] ?? (closed ? points[n - 1] : p);
      direction.subVectors(points[i + 1] ?? (closed ? points[0] : p), prev);
      for (let j = 2 * i; j <= 2 * i + 1; j++) {
        position.setXYZ(j, p.x, p.y, p.z);
        tangent.setXYZ(j, direction.x, direction.y, direction.z);
      }
    }
    position.needsUpdate = tangent.needsUpdate = true;
  }
  update();
  return { geometry, update };
}

const CANOPY_BRIM = 0.96, CANOPY_MID = 0.78;
const INCOMPLETE_LIFT = 0.022;
const canopyRadius = (u: number) => 0.032 + Math.pow(u, 0.72) * 0.215;
const canopyTiers = (p: TopoProjectLayout) => p.terminalState === "completed" ? 9 : p.summitMaturity <= 0.15 ? 4 : 7;

function circlePoint(radius: number, y: number, theta: number) { return new V3(radius * Math.cos(theta), y, radius * Math.sin(theta)); }

function circleLoop(radius: number, y: number) { return Array.from({ length: 96 }, (_, i) => circlePoint(radius, y, i * Math.PI / 48)); }

function hairline(terrain: Terrain, opacity: { value: number }, geometry: THREE.BufferGeometry,
  color: number, width: number, alpha: number, order: number, edgeFade: boolean | number = false) {
  const { uViewport, uDpr } = terrain.uniforms;
  const fadeSpan = typeof edgeFade === "number" ? edgeFade : edgeFade ? 0.26 : 0;
  const mesh = new THREE.Mesh(geometry, new THREE.ShaderMaterial({
    ...porcelainMatte,
    uniforms: { uViewport, uDpr, uOpacity: opacity, uWidth: { value: width }, uAlpha: { value: alpha },
      uColor: { value: srgbColor(color) }, uEdgeFade: { value: fadeSpan } },
    vertexShader: screenRibbon + `
      uniform float uWidth;
      void main() { stroke(uWidth); }
    `,
    fragmentShader: ribbonEdge + `
      uniform vec3 uColor;
      uniform float uAlpha, uOpacity, uEdgeFade;
      void main() {
        float fade = uEdgeFade > 0.001
          ? smoothstep(0., uEdgeFade, vStrip.x) * (1. - smoothstep(1. - uEdgeFade, 1., vStrip.x))
          : 1.;
        gl_FragColor = vec4(uColor, uOpacity * uAlpha * fade * feather());
      }
    `,
  }));
  mesh.renderOrder = order;
  return mesh;
}

function mistWafer(points: THREE.Vector3[], opacity: { value: number }, alpha: number, order: number) {
  const geometry = new THREE.BufferGeometry().setFromPoints([new V3(0, points[0].y, 0), ...points]);
  const indices: number[] = [];
  for (let i = 0; i < points.length; i++) indices.push(0, i + 1, (i + 1) % points.length + 1);
  geometry.setIndex(indices);
  const wafer = new THREE.Mesh(geometry, new THREE.ShaderMaterial({
    ...porcelainMatte, uniforms: { uOpacity: opacity, uAlpha: { value: alpha } },
    vertexShader: `
      varying float vRadius;
      void main() {
        vRadius=gl_VertexID==0 ? 0. : 1.;
        gl_Position=projectionMatrix*modelViewMatrix*vec4(position,1.);
      }
    `,
    fragmentShader: `
      varying float vRadius;
      uniform float uOpacity,uAlpha;
      void main() {
        float mist=1.-smoothstep(.80,1.,vRadius);
        vec3 glaze=mix(vec3(244.,247.,250.),vec3(252.,253.,254.),vRadius)/255.;
        gl_FragColor=vec4(glaze,uOpacity*uAlpha*mist);
      }
    `,
  }));
  wafer.renderOrder = order;
  return wafer;
}

type CardSite = TopoProjectLayout["cards"][number];
const roleColors = { focus: 0x3b5d78, ancestor: 0x4a6b82, upstream: 0x4a6b82, downstream: 0x2f7d6d };
type Role = keyof typeof roleColors;
interface Relation { card: CardSite; role: Role; hop: number; }

function cardRelations(project: TopoProjectLayout, field: FocusField, focus: CardSite) {
  const result: Relation[] = [{ card: focus, role: "focus", hop: 0 }];
  const seen = new Set([focus.id]);
  const lookup = (id: string) => project.cards[(field.cardIndex.get(id) ?? 0) - 1];
  let parent = focus.parentId;
  for (let hop = 1; parent && hop <= 16 && !seen.has(parent); hop++) {
    const card = lookup(parent);
    if (!card) break;
    result.push({ card, role: "ancestor", hop });
    seen.add(parent);
    parent = card.parentId;
  }
  for (const role of ["upstream", "downstream"] as const) {
    const candidates = [];
    for (const { source, target } of project.crossDeps) {
      const id = role === "upstream" ? target === focus.id && source : source === focus.id && target;
      if (!id || seen.has(id)) continue;
      const card = lookup(id);
      if (!card) continue;
      const { status, cardKind } = card.node;
      const priority = status === "active" || status === "error" || status === "blocked" || (status === "ready" && project.frontierIds.has(id));
      candidates.push({ card, rank: priority ? 2 : cardKind === "MILESTONE" ? 1 : 0, distance: Math.hypot(card.x - focus.x, card.z - focus.z) });
      seen.add(id);
    }
    candidates.sort((a, b) => b.rank - a.rank || a.distance - b.distance);
    for (const { card } of candidates.slice(0, 10)) result.push({ card, role, hop: 1 });
  }
  return result;
}

function createRelay(terrain: Terrain, chain: Relation[]) {
  const path = new THREE.CatmullRomCurve3(chain.map(({ card }) => new V3(card.x, 0, card.z)));
  const points = path.getPoints((chain.length - 1) * 64);
  const floor = points.map(p => terrain.height(p, 1) + 0.016);
  const heights = smoothClearanceArc(floor, floor, 10);
  points.forEach((p, i) => { p.y = heights[i]; });
  const { uViewport, uDpr, uTime, uFocusMix } = terrain.uniforms;
  const mesh = new THREE.Mesh(ribbonGeometry(points, false).geometry, new THREE.ShaderMaterial({
    ...porcelainMatte, uniforms: { uViewport, uDpr, uTime, uFocusMix },
    vertexShader: screenRibbon + `void main() { stroke(2.4); }`,
    fragmentShader: ribbonEdge + `
      uniform float uTime,uFocusMix;
      void main() {
        float head=fract(uTime*.34)*1.14;
        float t=head-vStrip.x;
        float trail=smoothstep(-.012,0.,t)*(1.-smoothstep(0.,.14,t));
        float core=exp(-vStrip.y*vStrip.y*85.);
        float drop=exp(-t*t*6400.-vStrip.y*vStrip.y*12.);
        float fade=smoothstep(0.,.035,min(vStrip.x,1.-vStrip.x))*uFocusMix;
        float alpha=fade*min(.52,trail*(.22*feather()+.46*core)+.45*drop);
        gl_FragColor=vec4(mix(vec3(.24,.37,.48),vec3(.56,.68,.77),min(1.,core*.45+drop*.7)),alpha);
      }
    `,
  }));
  mesh.renderOrder = 3;
  return mesh;
}

interface PinSharedGeo { stemGeo?: THREE.BufferGeometry; headGeo?: THREE.BufferGeometry; }

function createSurveyPin(
  terrain: Terrain,
  group: THREE.Group,
  type: "active",
  phase: number,
  shared: PinSharedGeo,
): SurveyPin {
  const stemGeo = shared.stemGeo ??= ribbonGeometry([new V3(0, 0, 0), new V3(0, 1, 0)], false).geometry;
  const headGeo = shared.headGeo ??= new THREE.PlaneGeometry(1, 1);
  const opacity = { value: 1 };
  const colorHex = 0xb87333;
  const holder = new THREE.Group();
  const stem = hairline(terrain, opacity, stemGeo, colorHex, 0.95, 0.78, 3);
  const { uTime } = terrain.uniforms;
  const headMat = new THREE.ShaderMaterial({
    transparent: true,
    depthTest: true,
    depthWrite: false,
    toneMapped: false,
    fog: false,
    uniforms: { uOpacity: opacity, uColor: { value: srgbColor(colorHex) }, uTime, uPhase: { value: phase } },
    vertexShader: `
      varying vec2 vUv;
      void main() {
        vUv = uv;
        vec4 mvCenter = modelViewMatrix * vec4(0., 0., 0., 1.);
        float scale = length(modelMatrix[0].xyz);
        mvCenter.xy += position.xy * scale;
        gl_Position = projectionMatrix * mvCenter;
      }
    `,
    fragmentShader: `
      uniform float uOpacity, uTime, uPhase;
      uniform vec3 uColor;
      varying vec2 vUv;
      void main() {
        vec2 p = (vUv - 0.5) * 2.0;
        float manhattan = abs(p.x) + abs(p.y);
        float circle = length(p);
        float breath = uTime > 0. ? 0.5 + 0.5 * sin(uTime * 1.745 + uPhase * 6.283185) : 0.5;
        float halo = (1.0 - smoothstep(0.32, 0.96, circle)) * (0.14 + 0.12 * breath);
        float aa = max(fwidth(manhattan), 0.04);
        float coreFill = 1.0 - smoothstep(0.30 - aa, 0.30 + aa, manhattan);
        float rimMask = (1.0 - smoothstep(0.44 - aa, 0.44 + aa, manhattan)) * (1.0 - coreFill);
        vec3 col = mix(uColor, vec3(1.0), rimMask * 0.96);
        float alpha = clamp(halo + coreFill * 0.98 + rimMask * 0.92, 0.0, 1.0) * uOpacity;
        if (alpha < 0.01) discard;
        gl_FragColor = vec4(col, alpha);
      }
    `,
  });
  const head = new THREE.Mesh(headGeo, headMat);
  head.renderOrder = 4;
  holder.add(stem, head);
  group.add(holder);
  return { type, group: holder, stem, head, opacity, headY: 0.08, radius: 0.03 };
}

function buildMonumentSystem(projects: TopoProjectLayout[], terrain: Terrain, group: THREE.Group, targets: Target[],
  shared: PinSharedGeo) {
  const uAnchor = 0.78;
  for (const project of projects) {
    const { summit, slot, terminalHoverHeight } = project;
    const canopy = new THREE.Group(), opacity = { value: 1 }, canopyBreath = { value: 0 };
    const tiers = canopyTiers(project), finished = tiers === 9, faint = tiers === 4;
    const yTip = terminalHoverHeight * 0.56, yBrim = terminalHoverHeight * CANOPY_BRIM;
    // Put a real rim at the common arrival height at every maturity.
    const anchorTier = Math.round(uAnchor * (tiers - 1));
    for (let i = 0; i < tiers; i++) {
      const u = i <= anchorTier ? uAnchor * i / anchorTier
        : lerp(uAnchor, 1, (i - anchorTier) / (tiers - 1 - anchorTier));
      const points = circleLoop(canopyRadius(u), lerp(yTip, yBrim, u));
      const index = (i + 1) % 3 === 0 || i === tiers - 1;
      const color = faint ? 0x7c8fa1 : finished ? (index ? 0x2b3440 : 0x496278) : (index ? 0x496278 : 0x5e7b93);
      const alpha = faint ? lerp(0.20, 0.32, u) : finished ? (index ? 0.66 : 0.26) : (index ? 0.52 : 0.22);
      const width = faint ? 0.62 : finished ? (index ? 0.98 : 0.58) : (index ? 0.92 : 0.56);
      const mist = faint ? lerp(0.14, 0.24, u) : finished ? lerp(0.30, 0.52, u) : lerp(0.22, 0.40, u);
      const order = 4 + i * 2;
      canopy.add(mistWafer(points, opacity, mist, order), hairline(terrain, opacity, ribbonGeometry(points, true).geometry, color, width, alpha, order + 1));
    }
    const axis = ribbonGeometry([new V3(), new V3(0, 1, 0)], false).geometry;
    const plumb = hairline(terrain, opacity, axis, 0x7c8fa1, 0.64, 0.24, 2, true);
    group.add(canopy, plumb);
    targets.push({ project, site: summit, node: project.terminalNode, monument: {
      body: canopy, opacity, canopy: { plumb, yTip, breath: canopyBreath }, anchorY: terminalHoverHeight * CANOPY_MID, topY: yBrim, radius: 0.24,
    } });
    for (const [index, m] of project.milestones.entries()) {
      const peak = new THREE.Group();
      const isActive = m.active && !m.completed;
      const pulse = (index * 0.61803398875 + slot * 0.37) % 1;
      const marker = isActive ? createSurveyPin(terrain, group, "active", pulse, shared) : undefined;
      const monument: Monument = { body: peak, opacity: { value: 0 },
        milestoneState: m.completed ? "completed" : m.blocked ? "blocked" : isActive ? "active" : "pending",
        anchorY: 0.004, topY: 0.004, radius: 0.048 };
      group.add(peak);
      targets.push({ project, site: m, node: m.node, monument, marker });
    }
  }
}

function statusPins(project: TopoProjectLayout) { return project.pins.filter(({ node }) => node.id !== project.terminalNode?.id && !project.milestones.some(m => m.id === node.id)); }

function buildEntryRings(projects: TopoProjectLayout[], terrain: Terrain, group: THREE.Group) {
  const positions: number[] = [], opacity: number[] = [];
  for (const p of projects) {
    if (!p.landmarks.some(l => l.node.cardKind === "GENESIS")) continue;
    for (const [radius, alpha] of [[0.125, 0.40], [0.175, 0.22]]) {
      const loop = circleLoop(radius, 0);
      for (const [i, point] of loop.entries()) { for (const v of [point, loop[(i + 1) % loop.length]]) { positions.push(p.entry.x + v.x, p.slot, p.entry.z + v.z); opacity.push(alpha); } }
    }
  }
  if (!positions.length) return;
  const geometry = new THREE.BufferGeometry();
  geometry.setAttribute("position", new THREE.Float32BufferAttribute(positions, 3));
  geometry.setAttribute("aOpacity", new THREE.Float32BufferAttribute(opacity, 1));
  const rings = new THREE.LineSegments(geometry, new THREE.ShaderMaterial({
    uniforms: terrain.uniforms, transparent: true, depthWrite: false,
    vertexShader: field + `
      attribute float aOpacity;
      varying float vAlpha;
      void main() {
        vAlpha=aOpacity*visibility(position.y)*mix(1.,.68,uZoomFactor);
        gl_Position=projectionMatrix*modelViewMatrix*vec4(position.x,terrainHeight(position.xz)+.022,position.z,1.);
      }
    `,
    fragmentShader: `varying float vAlpha; void main(){gl_FragColor=vec4(vec3(90.,118.,140.)/255.,vAlpha);}`,
  }));
  rings.frustumCulled = false;
  rings.renderOrder = 3;
  group.add(rings);
}

interface SurveyPin {
  type: "active";
  group: THREE.Group;
  stem: THREE.Mesh;
  head: THREE.Mesh;
  opacity: { value: number };
  headY: number;
  radius: number;
}
interface Monument {
  body: THREE.Group;
  milestoneState?: "completed" | "active" | "blocked" | "pending";
  opacity: { value: number };
  anchorY: number;
  topY: number;
  radius: number;
  canopy?: { plumb: THREE.Mesh; yTip: number; breath: { value: number } };
}
interface Target { project: TopoProjectLayout; site: XZ; node?: ProgressNode; marker?: SurveyPin; zenith?: THREE.Mesh; monument?: Monument; }
export interface PinProjection { node: ProgressNode; kind: "terminal" | "active" | "blocked" | "milestone" | "card"; x: number; y: number; baseY: number; gap: number; }
export interface OverviewLabelProjection { id: string; x: number; y: number; depth: number; priority: number; }
interface Projection {
  select: (node: ProgressNode | undefined) => void;
  pinPills: (points: PinProjection[], width: number, height: number) => void;
  moving: (moving: boolean) => void;
  scale: (zoom: number) => void;
  labels: (items: OverviewLabelProjection[], alpha: number, hoveredProjectId: string | null) => Array<{ x: number; y: number }>;
  hover: (node: ProgressNode | undefined, x: number, y: number, dot?: { x: number; y: number; radius: number }) => void;
}

function disposeTree(root: THREE.Object3D) {
  disposeObjectTree(root, { clearChildren: true });
}

function surveyMarks(projects: TopoProjectLayout[], terrain: Terrain, group: THREE.Group,
  shared: PinSharedGeo) {
  const targets: Target[] = [];
  if (!projects.length) return targets;
  const bead = new THREE.CircleGeometry(1, 32).rotateX(-Math.PI / 2);
  for (const project of projects) {
    const zenith = new THREE.Mesh(bead, new THREE.MeshBasicMaterial({ color: 0x2b3440, transparent: true, depthWrite: false, toneMapped: false, fog: false }));
    zenith.renderOrder = 3;
    group.add(zenith);
    targets.push({ project, site: project.centre }, { project, site: project.summit, zenith });
    for (const site of project.landmarks) targets.push({ project, site, node: site.node });
    for (const [i, site] of statusPins(project).entries()) {
      const phase = (i * 0.61803398875 + project.slot * 0.31) % 1;
      const marker = createSurveyPin(terrain, group, site.type, phase, shared);
      targets.push({ project, site, marker, node: site.node });
    }
  }
  return targets;
}

const ridgeStructure = ({ height, maturity, ...shape }: TopoRidge) => shape;
const ridgeRelief = (r: TopoRidge) => [r.height, r.maturity];

export class TopographySceneController {
  private readonly renderer = new THREE.WebGLRenderer({ antialias: true, alpha: false, powerPreference: "default" });
  private readonly canvas = this.renderer.domElement;
  private readonly camera = new THREE.OrthographicCamera(-1, 1, 1, -1, -80, 240);
  private readonly scene = new THREE.Scene();
  private readonly controls = new OrbitControls(this.camera, this.canvas);
  private readonly terrain = new Terrain();
  private readonly terrainGeoHigh = new THREE.PlaneGeometry(1, 1, GRID - 1, GRID - 1).rotateX(-Math.PI / 2);
  private readonly focusGeo = createFocusedPlaneGeometry(384);
  private readonly ground = new THREE.Mesh(this.terrainGeoHigh, stone(this.terrain));
  private readonly focusGround = new THREE.Mesh(this.focusGeo, stone(this.terrain, true));
  private labelsHidden = false;
  private readonly pillNdc = new V2();
  private readonly overlay = new THREE.Group();
  private readonly retired = new THREE.Group();
  private readonly survey = document.createElement("canvas");
  private readonly ctx = this.survey.getContext("2d")!;
  private previewBox: PreviewRect | null = null;
  private compassTicks: { cardId: string; x: number; y: number; radius: number }[] = [];
  private hoveredTickId: string | null = null;
  private ringAlpha = 0;
  private bearings: Relation[] = [];
  private pillBounds: Pick<PreviewRect, "left" | "right" | "top" | "bottom">[] = [];
  private tickTap?: { id: string; x: number; y: number; time: number };
  private relations: Relation[] = [];
  private relayMesh?: THREE.Mesh;
  private emittedNode?: ProgressNode;
  private readonly motion = window.matchMedia("(prefers-reduced-motion: reduce)");
  private readonly events = new AbortController();
  private readonly observer = new ResizeObserver(() => this.resize());
  private readonly raycaster = new THREE.Raycaster();
  private readonly sphere = new THREE.Sphere();
  private readonly projected = new V3();
  private readonly point = new V3();
  private width = 1;
  private height = 1;
  private span = 12.4;
  private baseFocusSpan = 6;
  private relayRelief = 0;
  private pillsDirty = true;
  private moving = false;
  private interacting = false;
  private settleTimer?: number;
  private labeled = new Set<string>();
  private cursor = new V2();
  private readonly localRay = new THREE.Ray();
  private readonly surfaceHit = new V3();
  private flight: TopoFlight | null = null;
  private dirty = true;
  private reportedScope: "universe" | "project" = "universe";
  private reportedProjectId = "";
  private hasUserExplored = false;
  private viewRestored = false;
  private frame = 0;
  private lastTime = 0;
  private props!: SpatialSceneProps;
  private layout!: TopoLayoutResult;
  private growthStart = 0;
  private worker?: Worker | null;
  private fWorker?: Worker | null;
  private growthSeq = 0;
  private growthJob?: { seq: number; reliefKey: string; focusKey?: string };
  private focusBakeSeq = 0;
  private focusBakeInFlightKey = "";
  private focusReadyProjectId: string | null = null;
  private focusPool = new Map<string, FocusField>();
  private uploadingFocus: { field: FocusField; project: TopoProjectLayout; keys: { structKey: string; reliefKey: string; cacheKey: string }; } | null = null;
  private zoomLatch: TopoZoomLatch | null = null;
  private zoomLatchedAt = 0;
  private pivotLock: { projectId: string; aim: Vec3Tuple } | null = null;
  private readonly lastTarget = new V3();
  private readonly pinchTracker = new MultiTouchTracker();
  private poseCacheKey = "";
  private cachedOverviewPose: { aim: Vec3Tuple; azimuth: number; elevation: number; span: number } | null = null;
  private cachedProjectPoses = new Map<string, { aim: Vec3Tuple; azimuth: number; elevation: number; span: number; baseFocusSpan: number }>();
  private structureKey = "";
  private reliefKey = "";
  private focusStructureKey = "";
  private focusKey = "";
  private overlayKey = "";
  private threads?: THREE.Mesh;
  private focused?: TopoProjectLayout;
  private targets: Target[] = [];
  private hovered?: Target;
  private selected?: string;
  private pendingCard?: string;
  private relationKey?: string;
  private command?: number;
  private down?: { x: number; y: number; id: number; dragged: boolean };
  private lastOverviewLabelAlpha = 1;
  private readonly zoomRay = new THREE.Raycaster();
  private readonly zoomNdc = new V2(0, 0);
  constructor(private host: HTMLElement, private projection: Projection) {
    this.canvas.className = "vl-topo-canvas";
    this.renderer.toneMapping = THREE.ACESFilmicToneMapping;
    this.renderer.outputColorSpace = THREE.SRGBColorSpace;
    this.scene.background = new THREE.Color(0xf6f7f9);
    this.scene.fog = new THREE.FogExp2(0xf6f7f9, 0.022);
    // Keep real 3D depth testing so neighboring mountains occlude accurately without clearDepth().
    this.ground.frustumCulled = false;
    this.ground.renderOrder = -2;
    this.focusGround.frustumCulled = false;
    this.focusGround.renderOrder = -1;
    this.scene.add(this.ground, this.focusGround, this.overlay);
    Object.assign(this.controls, {
      minPolarAngle: degToRad(12), maxPolarAngle: degToRad(73), enableDamping: false,
      rotateSpeed: 0.68, enableZoom: false,
      screenSpacePanning: false,
      touches: { ONE: THREE.TOUCH.ROTATE, TWO: THREE.TOUCH.PAN },
    });
    this.controls.addEventListener("start", this.interrupt);
    this.controls.addEventListener("change", this.cameraChanged);
    this.controls.addEventListener("end", this.release);
    const options = { signal: this.events.signal };
    this.canvas.addEventListener("wheel", this.onWheel, { passive: false, signal: this.events.signal });
    this.canvas.addEventListener("pointerdown", this.pointerDown, options);
    this.canvas.addEventListener("pointermove", this.pointerMove, options);
    this.canvas.addEventListener("pointerup", this.pointerUp, options);
    this.canvas.addEventListener("dblclick", this.doubleClick, options);
    this.canvas.addEventListener("pointercancel", this.cancel, options);
    this.canvas.addEventListener("pointerleave", this.clearHover, options);
    window.addEventListener("resize", this.resize, options);
    document.addEventListener("visibilitychange", this.onVisibilityChange, options);
    this.survey.className = "vl-topo-survey";
    host.append(this.canvas, this.survey);
    this.observer.observe(host);
    this.resize();
  }
  private pageHidden = typeof document !== "undefined" && document.hidden;
  private active = true;
  private suspended = false;
  private pendingResize = false;
  private lastInteractionTs = performance.now();
  private lastDrawTs = 0;
  private syncLoopState() {
    if (this.events.signal.aborted) return;
    if (this.pageHidden || this.suspended || !this.active) {
      if (this.frame) {
        cancelAnimationFrame(this.frame);
        this.frame = 0;
      }
    } else {
      this.lastTime = 0;
      this.lastInteractionTs = performance.now();
      this.dirty = true;
      if (!this.frame) this.frame = requestAnimationFrame(this.draw);
    }
  }
  public setSuspended(next: boolean) {
    if (this.suspended === next) return;
    this.suspended = next;
    this.syncLoopState();
  }
  private onVisibilityChange = () => {
    if (this.events.signal.aborted) return;
    this.pageHidden = document.hidden;
    this.syncLoopState();
  };
  invalidate = () => {
    this.dirty = true;
    this.lastInteractionTs = performance.now();
  };
  private isFocusReady(projectId?: string): boolean {
    const pid = projectId ?? this.focused?.project.id;
    return Boolean(pid && this.terrain.focus && this.focusReadyProjectId === pid);
  }
  private focusCacheLimit(): number { return this.width >= 768 ? 2 : 1; }
  private computeFocusKeys(p: TopoProjectLayout, allProjects = this.layout?.projects ?? [p]) {
    const neighbors = focusBakeProjects(p, allProjects).slice(1);
    const structKey = JSON.stringify([
      p.project.id, p.focusBox, p.ridges.map(ridgeStructure), p.cards.map(c => [c.id, c.x, c.z, c.weight, c.tier, c.tier1Id, c.tier2Id, c.knollRadius]),
      neighbors.map(n => [n.project.id, n.summitCrownRadius, n.ridges.filter(r => r.macroVisible).map(ridgeStructure)]),
    ]);
    const reliefKey = JSON.stringify([
      p.ridges.map(ridgeRelief), p.knolls.map(k => k.completion), p.cards.map(c => c.knollHeight),
      neighbors.map(n => n.ridges.filter(r => r.macroVisible).map(ridgeRelief)),
    ]);
    return { structKey, reliefKey, cacheKey: `${structKey}|${reliefKey}` };
  }
  private putFocusPool(cacheKey: string, field: FocusField) {
    this.focusPool.delete(cacheKey);
    this.focusPool.set(cacheKey, field);
    const limit = this.focusCacheLimit();
    while (this.focusPool.size > limit) {
      let evictedKey: string | undefined;
      for (const [k, f] of this.focusPool) {
        // Protect the just-inserted entry, currently bound GPU field, and in-flight uploader.
        if (k !== cacheKey && f !== this.terrain.focus && f !== this.uploadingFocus?.field) {
          evictedKey = k;
          break;
        }
      }
      if (!evictedKey) break;
      const evicted = this.focusPool.get(evictedKey);
      this.focusPool.delete(evictedKey);
      evicted?.dispose();
    }
  }
  private invalidatePoseCache() {
    this.poseCacheKey = "";
    this.cachedOverviewPose = null;
    this.cachedProjectPoses.clear();
  }
  private ensurePoseCache() {
    const key = [this.width, this.height, this.props?.landingActive ? 1 : 0, this.structureKey, this.reliefKey, this.focusReadyProjectId ?? "", this.focusKey].join("|");
    if (key === this.poseCacheKey) return;
    this.poseCacheKey = key;
    this.cachedOverviewPose = null;
    this.cachedProjectPoses.clear();
  }
  private bindReadyFocus(project: TopoProjectLayout, field: FocusField, keys: { structKey: string; reliefKey: string; cacheKey: string }) {
    this.terrain.bindFocus(field);
    field.syncStatus(project);
    this.focusGround.position.set(field.cx, 0, field.cz);
    this.focusGround.scale.set(field.boxSize, 1, field.boxSize);
    this.focusStructureKey = keys.structKey;
    this.focusKey = keys.reliefKey;
    this.focusReadyProjectId = project.project.id;
    this.terrain.uniforms.uSlot.value = project.slot;
    this.invalidatePoseCache();
    this.pillsDirty = true;
    this.relationKey = undefined;
    this.invalidate();
  }
  private finishFocusBake(seq: number, key: string, targetProjectId: string, payload: FocusBakePayload) {
    if (this.focusBakeInFlightKey === key) this.focusBakeInFlightKey = "";
    if (seq !== this.focusBakeSeq) return;
    const active = this.focused;
    const latched = this.zoomLatch?.kind === "project" && this.zoomLatch.projectId === targetProjectId;
    if (!active && !latched) return;
    const applyProject = active?.project.id === targetProjectId
      ? active
      : this.layout?.projects.find(p => p.project.id === targetProjectId);
    if (!applyProject) return;
    const curKeys = this.computeFocusKeys(applyProject);
    // Drop stale worker output if progress/structure changed while baking.
    if (curKeys.cacheKey !== key) {
      this.ensureFocusBaked(applyProject, false);
      return;
    }
    const existing = this.focusPool.get(key);
    if (existing) {
      this.putFocusPool(key, existing);
      if (existing.uploadStage === 2 && this.canSwapFocusNow(targetProjectId)) this.bindReadyFocus(applyProject, existing, curKeys);
      return;
    }
    // Zero-copy attach Worker buffers; upload textures across 2 frames in draw().
    if (this.uploadingFocus && this.uploadingFocus.field !== this.terrain.focus && !this.hasPoolField(this.uploadingFocus.field)) this.uploadingFocus.field.dispose();
    const field = new FocusField(this.terrain, applyProject, payload, key);
    this.uploadingFocus = { field, project: applyProject, keys: curKeys };
    this.invalidate();
  }
  private hasPoolField(field: FocusField): boolean {
    for (const f of this.focusPool.values()) if (f === field) return true;
    return false;
  }
  private canSwapFocusNow(targetProjectId: string): boolean { return !this.focusReadyProjectId || this.focusReadyProjectId === targetProjectId || this.terrain.uniforms.uFocusMix.value <= 0.15; }
  private advanceFocusUpload() {
    const job = this.uploadingFocus;
    if (!job) return;
    const done = job.field.uploadStep(this.renderer);
    if (!done) {
      this.invalidate();
      return;
    }
    this.uploadingFocus = null;
    this.putFocusPool(job.keys.cacheKey, job.field);
    const active = this.focused;
    if (active && active.project.id === job.project.project.id && this.canSwapFocusNow(job.project.project.id)) {
      const curKeys = this.computeFocusKeys(active);
      if (curKeys.cacheKey === job.keys.cacheKey) {
        this.bindReadyFocus(active, job.field, curKeys);
      } else {
        this.ensureFocusBaked(active, false);
      }
    }
  }
  private focusBakeMeta = new Map<number, string>();
  private ensureFocusBaked(project: TopoProjectLayout, sync: boolean) {
    const keys = this.computeFocusKeys(project);
    const u = this.terrain.uniforms;
    // Already bound to GPU for this exact project & relief.
    if (this.terrain.focus && this.terrain.focus.appliedKey === keys.cacheKey && this.terrain.focus.uploadStage === 2) {
      this.focusReadyProjectId = project.project.id;
      u.uSlot.value = project.slot;
      return;
    }
    if (this.uploadingFocus?.keys.cacheKey === keys.cacheKey) return;
    const pooled = this.focusPool.get(keys.cacheKey);
    if (pooled && pooled.uploadStage === 2) {
      this.putFocusPool(keys.cacheKey, pooled);
      if (sync || this.canSwapFocusNow(project.project.id)) this.bindReadyFocus(project, pooled, keys);
      return;
    }
    if (sync) {
      const payload = bakeFocusPayload(buildFocusInput(project, this.layout?.projects ?? [project]), bakeMacro);
      const field = new FocusField(this.terrain, project, payload, keys.cacheKey);
      field.uploadStep(this.renderer);
      field.uploadStep(this.renderer);
      this.putFocusPool(keys.cacheKey, field);
      this.bindReadyFocus(project, field, keys);
      return;
    }
    if (this.focusBakeInFlightKey === keys.cacheKey) return;
    const seq = ++this.focusBakeSeq;
    const targetProjectId = project.project.id;
    this.focusBakeInFlightKey = keys.cacheKey;
    this.focusBakeMeta.set(seq, targetProjectId);
    const runSyncFallback = () => {
      this.focusBakeMeta.delete(seq);
      if (this.focusBakeInFlightKey === keys.cacheKey) this.focusBakeInFlightKey = "";
      if (seq !== this.focusBakeSeq) return;
      this.finishFocusBake(seq, keys.cacheKey, targetProjectId, bakeFocusPayload(buildFocusInput(project, this.layout?.projects ?? [project]), bakeMacro));
    };
    if (this.fWorker === null) return runSyncFallback();
    try {
      if (!this.fWorker) {
        const worker = focusWorker();
        worker.onerror = ev => {
          ev.preventDefault();
          this.fWorker?.terminate();
          this.fWorker = null;
          this.focusBakeMeta.clear();
          this.focusBakeInFlightKey = "";
          if (this.focused) this.ensureFocusBaked(this.focused, false);
        };
        worker.onmessageerror = () => {
          this.fWorker?.terminate();
          this.fWorker = null;
          this.focusBakeMeta.clear();
          this.focusBakeInFlightKey = "";
          if (this.focused) this.ensureFocusBaked(this.focused, false);
        };
        worker.onmessage = ({ data }: MessageEvent<{ seq: number; key: string; payload: FocusBakePayload }>) => {
          const pid = this.focusBakeMeta.get(data.seq);
          this.focusBakeMeta.delete(data.seq);
          if (!pid) return;
          this.finishFocusBake(data.seq, data.key, pid, data.payload);
        };
        this.fWorker = worker;
      }
      this.fWorker.postMessage({ seq, key: keys.cacheKey, input: buildFocusInput(project, this.layout?.projects ?? [project]) });
    } catch {
      this.fWorker = null;
      runSyncFallback();
    }
  }
  private tryCommitPendingFocus() {
    const target = this.focused;
    if (!target || this.focusReadyProjectId === target.project.id) return;
    if (this.terrain.uniforms.uFocusMix.value > 0.15) return;
    const keys = this.computeFocusKeys(target);
    const pooled = this.focusPool.get(keys.cacheKey);
    if (pooled && pooled.uploadStage === 2) {
      this.putFocusPool(keys.cacheKey, pooled);
      this.bindReadyFocus(target, pooled, keys);
    }
  }
  private orbitDistance(): number { return Math.max(19, (this.layout?.terrainSize ?? 36) * 0.5); }
  private currentSpherical() {
    const off = this.point.subVectors(this.camera.position, this.controls.target);
    const r = Math.max(0.01, off.length());
    return {
      azimuth: Math.atan2(off.x, off.z),
      elevation: clamp(Math.asin(clamp(off.y / r, -0.99, 0.99)), degToRad(17), degToRad(78)),
      target: [this.controls.target.x, this.controls.target.y, this.controls.target.z] as Vec3Tuple,
    };
  }
  private shiftTargetAndCamera(dx: number, dy: number, dz: number) {
    this.controls.target.x += dx;
    this.controls.target.y += dy;
    this.controls.target.z += dz;
    this.camera.position.x += dx;
    this.camera.position.y += dy;
    this.camera.position.z += dz;
    this.lastTarget.copy(this.controls.target);
  }
  private switchFocusedProject(target: TopoProjectLayout) {
    if (this.focused?.project.id === target.project.id && this.reportedScope === "project") return;
    this.reportedScope = "project";
    this.reportedProjectId = target.project.id;
    this.focused = target;
    this.baseFocusSpan = this.computeProjectPose(target).baseFocusSpan;
    this.selected = undefined;
    this.emitSelection();
    this.pendingCard = undefined;
    this.clearHover();
    this.pillsDirty = true;
    this.ensureFocusBaked(target, false);
    if (target.project.id !== this.props.activeProjectId) this.props.onSelectProject(target.project.id);
    this.props.onScopeChange("project", null);
  }
  private applyPose(azimuth: number, elevation: number, span: number, target: Vec3Tuple) {
    const dist = this.orbitDistance();
    this.span = span;
    this.controls.target.set(target[0], target[1], target[2]);
    this.lastTarget.copy(this.controls.target);
    this.camera.position.set(target[0] + Math.sin(azimuth) * Math.cos(elevation) * dist, target[1] + Math.sin(elevation) * dist, target[2] + Math.cos(azimuth) * Math.cos(elevation) * dist);
    this.camera.zoom = 1;
  }
  private computeProjectPose(p: TopoProjectLayout, selectedCardId?: string) {
    this.ensurePoseCache();
    let base = this.cachedProjectPoses.get(p.project.id);
    if (!base) {
      const aspect = this.width / Math.max(1, this.height);
      const elevation = Math.atan2(9.8, 16.4);
      const ready = this.isFocusReady(p.project.id);
      // Avoid reading another project's FocusField bounds before this mountain is baked.
      const v = focusView(p.centre, p.ridges, [p.entry, p.summit, ...p.landmarks, ...p.pins, ...p.specs], aspect, ready ? yaw => this.terrain.bounds([p], yaw, elevation, 1) : undefined);
      base = { aim: [v.aimX, v.aimY, v.aimZ] as Vec3Tuple, azimuth: v.azimuth, elevation, span: v.span, baseFocusSpan: v.span };
      this.cachedProjectPoses.set(p.project.id, base);
    }
    if (selectedCardId) {
      const site = p.cardSites.get(selectedCardId);
      if (site) {
        const ready = this.isFocusReady(p.project.id);
        return { ...base, aim: [site.x, this.terrain.height(site, ready ? 1 : 0) + 0.25, site.z] as Vec3Tuple, span: base.baseFocusSpan * 0.6 };
      }
    }
    return base;
  }
  private computeOverviewPose() {
    this.ensurePoseCache();
    if (this.cachedOverviewPose) return this.cachedOverviewPose;
    const aspect = this.width / Math.max(1, this.height);
    const portrait = aspect < 0.85;
    if (!this.layout?.projects.length) {
      const empty = { aim: [0, 0, 0] as Vec3Tuple, azimuth: 0, elevation: Math.atan2(9.8, 16.4), span: 12.4 };
      this.cachedOverviewPose = empty;
      return empty;
    }
    const landing = this.props.landingActive;
    const yaw = landing ? 0.08 : 0;
    const elevation = degToRad(31);
    const c = Math.cos(yaw), s = Math.sin(yaw);
    const [width, height, cx, cy] = landing
      ? portrait ? [0.84, 0.41, 0.5, 0.315] : [0.56, 0.70, 0.66, 0.48]
      : portrait ? [0.82, 0.63, 0.5, 0.465] : [0.86, 0.67, 0.5, 0.475];
    const { left, right, low, high } = this.terrain.bounds(this.layout.projects, yaw, elevation, 0);
    let span = Math.max((right - left) / (aspect * width), (high - low) / height);
    if (!landing && this.layout.projects.length === 1) {
      const solo = this.computeProjectPose(this.layout.projects[0]);
      span = Math.max(span, solo.baseFocusSpan * 1.42);
    }
    const u = (left + right) / 2 + (0.5 - cx) * span * aspect;
    const v = (low + high) / 2 + (cy - 0.5) * span;
    const aimVec = new V3(u * c, 0, -u * s).addScaledVector(new V3(-s * Math.sin(elevation), Math.cos(elevation), -c * Math.sin(elevation)), v);
    const pose = { aim: [aimVec.x, aimVec.y, aimVec.z] as Vec3Tuple, azimuth: yaw, elevation, span };
    this.cachedOverviewPose = pose;
    return pose;
  }
  private crossProjectBoost(targetSpan: number): number { return Math.min(0.85, Math.max(0.32, Math.log(Math.max(1.5, this.computeOverviewPose().span / targetSpan)) * 0.45)); }
  private currentThresholds(candidateProject?: TopoProjectLayout): TopoZoomThresholds {
    const overview = this.computeOverviewPose();
    const targetProject = candidateProject ?? this.focused ?? this.layout?.projects[0];
    const focusSpan = targetProject ? this.computeProjectPose(targetProject).baseFocusSpan : this.baseFocusSpan;
    return computeZoomThresholds(overview.span, focusSpan, this.layout?.projects.length ?? 0);
  }
  private startFlight(opts: { toAzimuth: number; toElevation: number; toSpan: number; toTarget: Vec3Tuple; durationMs: number; midSpanBoost?: number; landingTransition?: boolean; }) {
    const cur = this.currentSpherical();
    this.flight = createFlight({
      startMs: performance.now(),
      durationMs: opts.durationMs,
      landingTransition: opts.landingTransition,
      fromAzimuth: cur.azimuth,
      toAzimuth: opts.toAzimuth,
      fromElevation: cur.elevation,
      toElevation: opts.toElevation,
      fromSpan: this.span,
      toSpan: opts.toSpan,
      midSpanBoost: opts.midSpanBoost,
      fromTarget: cur.target,
      toTarget: opts.toTarget,
    });
    this.pillsDirty = true;
    this.invalidate();
  }
  private projectOverviewAnchors(): { projects: TopoProjectedProjectAnchor[]; spring: { x: number; y: number; visible: boolean } } {
    const projects: TopoProjectedProjectAnchor[] = [];
    const uPx = this.terrain.uniforms.uPixelWorld.value || this.span / Math.max(1, this.height);
    for (const p of this.layout?.projects ?? []) {
      const y = this.terrain.baseHeight(p.summit, 0);
      const q = this.projected.set(p.summit.x, y, p.summit.z).project(this.camera);
      const x = (q.x + 1) * this.width / 2;
      const py = (1 - q.y) * this.height / 2;
      const hitR = clamp((p.basinRadius * 0.9) / Math.max(1e-4, uPx), 44, 240);
      const pose = this.computeProjectPose(p);
      projects.push({ projectId: p.project.id, x, y: py, hitR, aim: pose.aim });
    }
    const sp = this.projected.set(0, 0, 0).project(this.camera);
    const spring = { x: (sp.x + 1) * this.width / 2, y: (1 - sp.y) * this.height / 2, visible: sp.x >= -1.2 && sp.x <= 1.2 && sp.y >= -1.2 && sp.y <= 1.2 };
    return { projects, spring };
  }
  private applyContinuousZoom(factor: number, clientX: number, clientY: number, preferredProjectId?: string | null) {
    if (this.props.landingActive || !this.layout?.projects.length) return;
    this.hasUserExplored = true;
    if (this.flight) {
      this.flight = null;
    }
    const now = performance.now();
    const rect = this.canvas.getBoundingClientRect();
    const px = clientX - rect.left;
    const py = clientY - rect.top;
    let candidate: TopoProjectLayout | undefined = preferredProjectId
      ? this.layout.projects.find(p => p.project.id === preferredProjectId)
      : this.focused;
    if (!candidate && this.zoomLatch?.kind === "project") candidate = this.layout.projects.find(p => p.project.id === (this.zoomLatch as { kind: "project"; projectId: string }).projectId);
    const thresholds = this.currentThresholds(candidate);
    const prevSpan = this.span;
    const nextSpan = clamp(prevSpan * factor, thresholds.minSpan, thresholds.maxSpan);
    if (Math.abs(nextSpan - prevSpan) < 1e-5) return;
    const shiftToward = (tx: number, ty: number, tz: number, gain: number) => {
      this.shiftTargetAndCamera((tx - this.controls.target.x) * gain, (ty - this.controls.target.y) * gain, (tz - this.controls.target.z) * gain);
    };
    if (nextSpan < prevSpan) {
      const { projects, spring } = this.projectOverviewAnchors();
      const resolved = resolveZoomAnchor(px, py, projects, spring, [0, 0, 0], this.zoomLatch, this.zoomLatchedAt, now, ZOOM_LATCH_WINDOW_MS, {
        focusedProjectId: this.reportedScope === "project" ? this.focused?.project.id ?? null : null,
        preferredProjectId,
      });
      if (resolved.kind === "project" && (this.reportedScope === "universe" || resolved.projectId !== this.focused?.project.id)) {
        const target = this.layout.projects.find(p => p.project.id === resolved.projectId);
        this.zoomLatch = { kind: "project", projectId: resolved.projectId };
        this.zoomLatchedAt = now;
        this.pivotLock = { projectId: resolved.projectId, aim: resolved.aim };
        const gain = Math.min(0.58, (1 - nextSpan / prevSpan) * 2.6);
        shiftToward(resolved.aim[0], resolved.aim[1], resolved.aim[2], gain);
        if (target) {
          if (this.reportedScope === "project") this.switchFocusedProject(target);
          else if (nextSpan <= thresholds.preBakeSpan) this.ensureFocusBaked(target, false);
        }
      } else if (resolved.kind === "project" && this.focused) {
        this.zoomLatch = null;
        const coreAim = this.computeProjectPose(this.focused).aim;
        const nextZoomScale = this.baseFocusSpan / Math.max(0.01, nextSpan);
        if (nextZoomScale < 2.2) {
          this.pivotLock = { projectId: this.focused.project.id, aim: coreAim };
          if (nextZoomScale < 1.8) {
            const gain = Math.min(0.26, (1 - nextSpan / prevSpan) * 1.3);
            shiftToward(coreAim[0], coreAim[1], coreAim[2], gain);
          }
        } else {
          this.pivotLock = null;
          const b = this.focused.focusBox;
          const ready = this.isFocusReady(this.focused.project.id);
          this.zoomNdc.set(px * 2 / rect.width - 1, 1 - py * 2 / rect.height);
          this.zoomRay.setFromCamera(this.zoomNdc, this.camera);
          let tx = this.controls.target.x;
          let ty = this.controls.target.y;
          let tz = this.controls.target.z;
          let gotHit = false;
          if (ready && this.terrain.focus) {
            this.localRay.copy(this.zoomRay.ray);
            if (this.terrain.focus.intersect(this.localRay, this.terrain.uniforms.uReliefMix.value, this.surfaceHit)) {
              tx = clamp(this.surfaceHit.x, b.cx - b.size * 0.48, b.cx + b.size * 0.48);
              tz = clamp(this.surfaceHit.z, b.cz - b.size * 0.48, b.cz + b.size * 0.48);
              ty = this.surfaceHit.y;
              gotHit = true;
            }
          }
          if (!gotHit && this.terrain.uniforms.uCursorActive.value > 0.5) {
            const u = this.terrain.uniforms;
            tx = clamp(u.uCursorXZ.value.x, b.cx - b.size * 0.48, b.cx + b.size * 0.48);
            tz = clamp(u.uCursorXZ.value.y, b.cz - b.size * 0.48, b.cz + b.size * 0.48);
            ty = this.terrain.height({ x: tx, z: tz }, ready ? 1 : 0);
            gotHit = true;
          }
          if (gotHit) {
            const gain = Math.min(0.18, (1 - nextSpan / prevSpan) * 0.75);
            shiftToward(tx, ty, tz, gain);
          }
        }
      } else {
        this.zoomLatch = { kind: "spring" };
        this.zoomLatchedAt = now;
        this.pivotLock = null;
        const gain = Math.min(0.46, (1 - nextSpan / prevSpan) * 1.8);
        shiftToward(resolved.aim[0], resolved.aim[1], resolved.aim[2], gain);
      }
    } else {
      this.zoomLatch = null;
      this.pivotLock = null;
      if (this.reportedScope === "project" && this.focused) {
        const coreAim = this.computeProjectPose(this.focused).aim;
        const gain = Math.min(0.28, (1 - prevSpan / nextSpan) * 1.4);
        shiftToward(coreAim[0], coreAim[1], coreAim[2], gain);
      } else if (this.reportedScope === "universe" && nextSpan > thresholds.exitSpan) {
        const overview = this.computeOverviewPose();
        const gain = Math.min(0.18, (1 - prevSpan / nextSpan) * 0.9);
        shiftToward(overview.aim[0], overview.aim[1], overview.aim[2], gain);
      }
    }
    this.span = nextSpan;
    this.syncContinuousScope();
    if (!this.moving && this.focused) {
      this.moving = true;
      this.projection.moving(true);
    }
    this.scheduleRestore();
    this.pillsDirty = true;
    this.invalidate();
  }
  private syncContinuousScope() {
    if (this.props.landingActive || this.flight || !this.layout?.projects.length) return;
    if (this.reportedScope === "project") {
      const thresholds = this.currentThresholds(this.focused);
      if (this.span > thresholds.exitSpan) {
        this.reportedScope = "universe";
        this.focused = undefined;
        this.pivotLock = null;
        this.selected = undefined;
        this.emitSelection();
        this.pendingCard = undefined;
        this.clearHover();
        this.pillsDirty = true;
        this.props.onScopeChange("universe", null);
      }
      return;
    }
    // In universe scope, prefer pivot-locked or latched project before falling back to nearest summit in XZ.
    let target: TopoProjectLayout | undefined;
    if (this.pivotLock) target = this.layout.projects.find(p => p.project.id === this.pivotLock!.projectId);
    if (!target && this.zoomLatch?.kind === "project") target = this.layout.projects.find(p => p.project.id === (this.zoomLatch as { kind: "project"; projectId: string }).projectId);
    if (!target) {
      let bestDist = Infinity;
      for (const p of this.layout.projects) {
        const d = Math.hypot(p.summit.x - this.controls.target.x, p.summit.z - this.controls.target.z);
        if (d < bestDist) {
          bestDist = d;
          target = p;
        }
      }
    }
    if (!target) return;
    const thresholds = this.currentThresholds(target);
    if (this.span < thresholds.enterSpan) this.switchFocusedProject(target);
  }
  handleWheel(e: WheelEvent, preferredProjectId?: string | null) {
    if (this.props.landingActive) return;
    e.preventDefault();
    const factor = wheelZoomFactor(e);
    this.applyContinuousZoom(factor, e.clientX, e.clientY, preferredProjectId);
  }
  private onWheel = (e: WheelEvent) => {
    this.lastInteractionTs = performance.now();
    this.handleWheel(e);
  };
  flyToProject(projectId: string) {
    const target = this.layout?.projects.find(p => p.project.id === projectId);
    if (!target || this.props.landingActive) return;
    const prevProjectId = this.reportedScope === "project" ? this.reportedProjectId : "";
    const crossProject = Boolean(prevProjectId && prevProjectId !== projectId);
    this.hasUserExplored = true;
    this.zoomLatch = null;
    this.pivotLock = null;
    this.clearHover();
    this.selected = undefined;
    this.emitSelection();
    this.pendingCard = undefined;
    this.reportedScope = "project";
    this.reportedProjectId = projectId;
    this.focused = target;
    const pose = this.computeProjectPose(target);
    this.baseFocusSpan = pose.baseFocusSpan;
    this.ensureFocusBaked(target, false);
    const midSpanBoost = crossProject ? this.crossProjectBoost(pose.span) : 0;
    this.startFlight({ toAzimuth: pose.azimuth, toElevation: pose.elevation, toSpan: pose.span, toTarget: pose.aim, durationMs: crossProject ? 880 : 780, midSpanBoost });
    if (projectId !== this.props.activeProjectId) this.props.onSelectProject(projectId);
    this.props.onScopeChange("project", null);
  }
  flyToUniverse() {
    if (this.props.landingActive) return;
    this.hasUserExplored = true;
    this.zoomLatch = null;
    this.pivotLock = null;
    this.clearHover();
    this.selected = undefined;
    this.emitSelection();
    this.pendingCard = undefined;
    this.reportedScope = "universe";
    this.focused = undefined;
    const overview = this.computeOverviewPose();
    this.startFlight({ toAzimuth: overview.azimuth, toElevation: overview.elevation, toSpan: overview.span, toTarget: overview.aim, durationMs: 780 });
    this.props.onScopeChange("universe", null);
  }
  clearSelection() {
    this.selected = undefined;
    this.emitSelection();
    this.pendingCard = undefined;
    this.clearHover();
    this.pillsDirty = true;
    this.relationKey = undefined;
    this.invalidate();
  }
  exportView(): SavedTopographyView | null {
    if (!this.layout || this.props.landingActive) return null;
    if (this.flight) {
      return {
        scope: this.reportedScope,
        projectId: this.reportedProjectId || this.props.activeProjectId,
        azimuth: this.flight.toAzimuth,
        elevation: this.flight.toElevation,
        span: this.flight.toSpan,
        target: [...this.flight.toTarget],
        selected: this.selected,
      };
    }
    const cur = this.currentSpherical();
    return {
      scope: this.reportedScope,
      projectId: this.reportedProjectId || this.props.activeProjectId,
      azimuth: cur.azimuth,
      elevation: cur.elevation,
      span: this.span,
      target: cur.target,
      selected: this.selected,
    };
  }
  restoreView(saved: SavedTopographyView) {
    this.reportedScope = saved.scope;
    this.reportedProjectId = saved.projectId;
    this.selected = saved.selected;
    this.emitSelection();
    this.hasUserExplored = true;
    this.viewRestored = true;
    this.flight = null;
    this.pivotLock = null;
    this.zoomLatch = null;
    this.applyPose(saved.azimuth, saved.elevation, saved.span, saved.target);
    this.controls.update();
    this.pillsDirty = true;
    this.invalidate();
  }
  private updateRelief(reliefKey: string, focusKey?: string) {
    const pending = this.growthJob;
    if (pending && pending.reliefKey === reliefKey && pending.focusKey === focusKey) return;
    this.growthJob = undefined;
    const macro = reliefKey !== this.reliefKey;
    const local = this.isFocusReady() && focusKey !== this.focusKey;
    if (!macro && !local) return;
    const seq = ++this.growthSeq;
    this.growthJob = { seq, reliefKey, focusKey };
    const apply = (overview?: Relief, focus?: Relief) => {
      this.growthJob = undefined;
      if (!this.motion.matches) this.terrain.captureGrowth(this.isFocusReady() || this.terrain.uniforms.uFocusMix.value > 0);
      if (overview) this.terrain.apply(overview);
      if (focus && this.terrain.focus) this.terrain.focus.apply(focus);
      this.reliefKey = reliefKey;
      if (focusKey && focus) this.focusKey = focusKey;
      this.growthStart = performance.now();
      this.terrain.growth.value = this.motion.matches ? 1 : 0;
      this.invalidatePoseCache();
      this.pillsDirty = true;
      this.relationKey = undefined;
      this.invalidate();
    };
    // Transferred shape buffers may be detached. Rebuild inputs from the current layout.
    const bakeSync = () => apply(macro ? bakeMacro(this.terrain.input(this.layout.projects, false)) : undefined, local ? bakeMacro(this.terrain.focus!.input(focusBakeProjects(this.focused!, this.layout.projects), true)) : undefined);
    if (this.worker === null) return bakeSync();
    const fallback = () => {
      this.worker?.terminate();
      this.worker = null;
      if (this.growthJob?.seq === seq) bakeSync();
    };
    try {
      const worker = this.worker ??= growthWorker();
      worker.onerror = event => { event.preventDefault(); fallback(); };
      worker.onmessageerror = fallback;
      worker.onmessage = ({ data }: MessageEvent<{ seq: number; fields: [Relief?, Relief?] }>) => { if (this.growthJob?.seq === data.seq) apply(...data.fields); };
      const transfer: Transferable[] = [];
      const inputs = [macro && this.terrain.input(this.layout.projects, false, transfer), local && this.terrain.focus!.input(focusBakeProjects(this.focused!, this.layout.projects), true, transfer)];
      worker.postMessage({ seq, inputs }, transfer);
    } catch { fallback(); }
  }
  update(props: SpatialSceneProps, layout: TopoLayoutResult) {
    const nextActive = props.active !== false;
    const waking = !this.active && nextActive;
    this.active = nextActive;
    if (!nextActive) {
      this.syncLoopState();
      return;
    }
    if (waking && this.pendingResize) {
      this.pendingResize = false;
      this.resize();
    }
    const first = !this.layout;
    const prevProps = this.props;
    const cmd = props.cameraCmd && props.cameraCmd.seq !== this.command ? props.cameraCmd : undefined;
    const landingChanged = !first && props.landingActive !== prevProps.landingActive;
    const matchesSelfReported =
      !first &&
      !cmd &&
      !landingChanged &&
      props.scope === this.reportedScope &&
      (props.scope === "universe" || props.activeProjectId === this.reportedProjectId);
    const scopeChanged = first || landingChanged || (!matchesSelfReported && (
      props.scope !== prevProps.scope || props.activeProjectId !== prevProps.activeProjectId
    ));
    const oldId = this.focused?.project.id;
    const crossProjectSwitch = !first && !props.landingActive && Boolean(oldId && props.scope === "project" && props.activeProjectId !== oldId);
    this.props = props;
    this.controls.enabled = !props.landingActive;
    if (cmd || scopeChanged) {
      this.pendingCard = cmd?.kind === "card" && cmd.cardCode ? cmd.cardCode : undefined;
      if (!first || !this.viewRestored) this.selected = this.pendingCard;
    }
    if (!(first && this.viewRestored) && scopeChanged) {
      this.reportedScope = props.scope;
      this.reportedProjectId = props.activeProjectId;
    }
    if (cmd) {
      const nextProjectView = cmd.kind !== "universe";
      this.reportedScope = nextProjectView ? "project" : "universe";
      if (nextProjectView) this.reportedProjectId = props.activeProjectId;
    }
    this.invalidate();
    this.focused = !props.landingActive && this.reportedScope === "project"
      ? layout.projects.find(p => p.project.id === (this.reportedProjectId || props.activeProjectId))
      : undefined;
    const focusChanged = oldId !== this.focused?.project.id;
    let resolvedPendingCard = false;
    if (this.pendingCard && this.focused?.cardSites.has(this.pendingCard)) {
      this.selected = this.pendingCard;
      this.pendingCard = undefined;
      resolvedPendingCard = true;
    }
    const u = this.terrain.uniforms;
    const layoutChanged = layout !== this.layout;
    const focused = this.focused;
    let structureChanged = false;
    if (layoutChanged || focusChanged) {
      this.layout = layout;
      this.labelsHidden = false;
      const macro = layout.projects.map(p => p.ridges.filter(r => r.macroVisible));
      const structureKey = JSON.stringify([layout.terrainSize, layout.projects.map((p, i) => [p.project.id, p.summitCrownRadius, macro[i].map(ridgeStructure)])]);
      const reliefKey = JSON.stringify(macro.map(ridges => ridges.map(ridgeRelief)));
      const focusKeys = focused ? this.computeFocusKeys(focused) : undefined;
      const macroChanged = structureKey !== this.structureKey;
      const focusChangedShape = Boolean(focused && focusKeys && focusKeys.structKey !== this.focusStructureKey);
      structureChanged = macroChanged || focusChangedShape;
      const progressOnlyChanged = !structureChanged && !scopeChanged && !focusChanged;
      if (progressOnlyChanged) this.updateRelief(reliefKey, focusKeys?.reliefKey);
      else {
        this.growthJob = undefined;
        u.uGrowthMix.value = 1;
      }
      const overlayKey = JSON.stringify(layout.projects.map(p => [
        p.project.id, p.slot, p.terminalState, canopyTiers(p), p.terminalHoverHeight, p.entry, p.summit, p.routes[0].points,
        p.milestones.map(m => [m.id, m.x, m.z, m.completed, m.active, m.blocked]),
        p.landmarks.map(l => [l.node.id, l.node.cardKind, l.x, l.z]),
        p.pins.map(pin => [pin.node.id, pin.type, pin.x, pin.z]),
      ]));
      const overlayChanged = macroChanged || overlayKey !== this.overlayKey;
      if (!progressOnlyChanged && (macroChanged || reliefKey !== this.reliefKey)) {
        this.structureKey = structureKey;
        this.reliefKey = reliefKey;
        this.terrain.step = u.uStep.value = layout.terrainSize / (GRID - 1);
        this.ground.scale.set(layout.terrainSize, 1, layout.terrainSize);
        this.terrain.bakeStructure(layout.projects, false);
      }
      if (overlayChanged) {
        // Keep the current shader programs referenced until their replacements have drawn.
        for (const child of [...this.overlay.children]) this.retired.add(child);
        const pinShared: PinSharedGeo = {};
        this.threads = buildHairlineRoutes(layout.projects, this.terrain, this.overlay);
        buildEntryRings(layout.projects, this.terrain, this.overlay);
        this.targets = surveyMarks(layout.projects, this.terrain, this.overlay, pinShared);
        buildMonumentSystem(layout.projects, this.terrain, this.overlay, this.targets, pinShared);
        this.overlayKey = overlayKey;
      } else {
        for (const t of this.targets) {
          t.project = layout.projects[t.project.slot];
          if (!t.node) continue;
          t.node = t.project.cards.find(c => c.id === t.node!.id)!.node;
        }
      }
      if (focused && focusKeys) {
        if (progressOnlyChanged) {
          if (this.isFocusReady(focused.project.id)) this.terrain.focus!.syncStatus(focused);
          else this.ensureFocusBaked(focused, false);
        } else {
          // Always bake the 768^2 focus field asynchronously in the worker so cold entry never freezes the main thread.
          this.ensureFocusBaked(focused, false);
        }
        if (this.hovered?.node && this.isFocusReady(focused.project.id)) {
          const idx = this.terrain.focus!.cardIndex.get(this.hovered.node.id);
          if (idx) this.hovered = { project: focused, site: focused.cards[idx - 1], node: focused.cards[idx - 1].node };
        }
      }
      this.pillsDirty = true;
      this.relationKey = undefined;
    }
    if (scopeChanged || cmd || focusChanged || structureChanged) this.clearHover();
    if (layoutChanged || scopeChanged || cmd || focusChanged || resolvedPendingCard) this.emitSelection();
    if (first) {
      if (this.viewRestored) {
        if (focused && this.isFocusReady(focused.project.id)) {
          this.baseFocusSpan = this.computeProjectPose(focused).baseFocusSpan;
          u.uFocusMix.value = computeMistFocusMix(this.reportedScope, this.span, this.currentThresholds(focused), true);
          u.uSpringFade.value = 1;
        }
        if (cmd || resolvedPendingCard) this.frameView({ crossProject: false, landingTransition: false, isCardCmd: Boolean(cmd?.kind === "card" || resolvedPendingCard) });
      } else {
        this.snapToCurrentView();
      }
      this.draw(performance.now(), waking);
    } else if (waking) {
      if (landingChanged || scopeChanged || focusChanged || layoutChanged || resolvedPendingCard) {
        this.pivotLock = null;
        this.zoomLatch = null;
        this.snapToCurrentView();
      }
    } else if (landingChanged || cmd || (scopeChanged && !matchesSelfReported) || resolvedPendingCard) {
      this.pivotLock = null;
      this.zoomLatch = null;
      this.frameView({ crossProject: crossProjectSwitch, landingTransition: landingChanged, isCardCmd: Boolean(cmd?.kind === "card" || resolvedPendingCard) });
    } else if (structureChanged && !this.hasUserExplored && !this.flight) this.snapToCurrentView();
    if (cmd) {
      this.command = cmd.seq;
      props.onConsumeCameraCmd?.(cmd.seq);
    }
    if (waking && !first) {
      this.lastTime = 0;
      this.dirty = true;
      this.draw(performance.now(), true);
      this.syncLoopState();
    }
  }
  private resize = () => {
    if (!this.active) {
      this.pendingResize = true;
      return;
    }
    this.invalidate();
    this.width = Math.max(1, this.host.clientWidth);
    this.height = Math.max(1, this.host.clientHeight);
    this.terrain.uniforms.uDpr.value = Math.min(window.devicePixelRatio || 1, 2);
    this.terrain.uniforms.uViewport.value.set(this.width, this.height);
    this.renderer.setPixelRatio(this.terrain.uniforms.uDpr.value);
    this.renderer.setSize(this.width, this.height, false);
    const dpr = this.terrain.uniforms.uDpr.value;
    this.survey.width = Math.round(this.width * dpr);
    this.survey.height = Math.round(this.height * dpr);
    this.ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    if (this.layout && !this.hasUserExplored && !this.flight) this.snapToCurrentView();
  };
  private snapToCurrentView() {
    if (this.focused) {
      const pose = this.computeProjectPose(this.focused, this.selected);
      this.baseFocusSpan = pose.baseFocusSpan;
      this.applyPose(pose.azimuth, pose.elevation, pose.span, pose.aim);
      const u = this.terrain.uniforms;
      u.uFocusMix.value = this.isFocusReady(this.focused.project.id) ? 1 : 0;
      u.uSpringFade.value = 1;
    } else {
      const pose = this.computeOverviewPose();
      this.applyPose(pose.azimuth, pose.elevation, pose.span, pose.aim);
      this.terrain.uniforms.uFocusMix.value = 0;
      this.terrain.uniforms.uSpringFade.value = 1;
    }
    this.controls.update();
    this.flight = null;
    this.pivotLock = null;
    this.zoomLatch = null;
    this.pillsDirty = true;
    if (this.props.landingActive) this.lastTime = 0;
  }
  private frameView(opts?: { crossProject?: boolean; landingTransition?: boolean; isCardCmd?: boolean }) {
    const p = this.focused;
    if (p) {
      const pose = this.computeProjectPose(p, this.selected);
      this.baseFocusSpan = pose.baseFocusSpan;
      const midSpanBoost = opts?.crossProject ? this.crossProjectBoost(pose.span) : 0;
      const durationMs = opts?.landingTransition ? 920
        : opts?.crossProject ? 880
        : opts?.isCardCmd ? 680
        : 780;
      this.startFlight({ toAzimuth: pose.azimuth, toElevation: pose.elevation, toSpan: pose.span, toTarget: pose.aim, durationMs, midSpanBoost, landingTransition: opts?.landingTransition });
    } else {
      const pose = this.computeOverviewPose();
      this.startFlight({
        toAzimuth: pose.azimuth,
        toElevation: pose.elevation,
        toSpan: pose.span,
        toTarget: pose.aim,
        durationMs: opts?.landingTransition ? 860 : 780,
        landingTransition: opts?.landingTransition,
      });
    }
    if (this.props.landingActive) this.lastTime = 0;
  }
  private interrupt = () => {
    if (this.flight) {
      this.flight = null;
    }
    this.hasUserExplored = true;
    this.interacting = true;
  };
  private release = () => {
    this.interacting = false;
    if (this.moving) this.scheduleRestore();
    else this.invalidate();
  };
  private scheduleRestore() {
    window.clearTimeout(this.settleTimer);
    if (this.interacting) return;
    this.settleTimer = window.setTimeout(() => {
      this.pillsDirty = true;
      this.moving = false;
      this.projection.moving(false);
      this.invalidate();
    }, 220);
  }
  private cameraChanged = () => {
    const userPanned = !this.flight && this.interacting && this.controls.target.distanceToSquared(this.lastTarget) > 1e-8;
    if (userPanned) {
      this.pivotLock = null;
      this.zoomLatch = null;
    }
    if (!this.flight && this.layout) {
      const half = (this.layout.terrainSize ?? 36) * 0.48;
      const cx = clamp(this.controls.target.x, -half, half);
      const cz = clamp(this.controls.target.z, -half, half);
      if (cx !== this.controls.target.x || cz !== this.controls.target.z) {
        this.shiftTargetAndCamera(cx - this.controls.target.x, 0, cz - this.controls.target.z);
      }
      if (userPanned && this.reportedScope === "project" && this.focused && this.layout.projects.length > 1) {
        const tx = this.controls.target.x, tz = this.controls.target.z;
        const focusedDist = Math.hypot(this.focused.summit.x - tx, this.focused.summit.z - tz);
        let nearest = this.focused;
        let nearestDist = focusedDist;
        for (const p of this.layout.projects) {
          if (p === this.focused) continue;
          const d = Math.hypot(p.summit.x - tx, p.summit.z - tz);
          if (d < nearestDist) {
            nearestDist = d;
            nearest = p;
          }
        }
        if (nearest !== this.focused && nearestDist < nearest.basinRadius * 1.65 && nearestDist < focusedDist * 0.72) {
          this.switchFocusedProject(nearest);
        }
      }
    }
    this.lastTarget.copy(this.controls.target);
    this.invalidate();
    this.pillsDirty = true;
    if (this.flight || !this.focused || !this.lastTime) return;
    if (!this.moving) {
      this.moving = true;
      this.clearHover();
      this.projection.moving(true);
    }
    this.scheduleRestore();
  };
  setLabeled(boxes: (typeof this.pillBounds[number] & { id: string })[]) {
    this.labeled = new Set(boxes.map(p => p.id));
    this.pillBounds = boxes;
    this.invalidate();
  }
  private emitSelection() {
    const node = this.selected && this.focused ? this.focused.cards.find(c => c.id === this.selected)?.node : undefined;
    if (node === this.emittedNode) return;
    this.emittedNode = node;
    this.projection.select(node);
  }
  selectCard(id: string) {
    this.pendingCard = undefined;
    this.selected = id;
    this.hovered = undefined;
    this.hoveredTickId = null;
    this.terrain.uniforms.uCursorActive.value = 0;
    this.canvas.classList.remove("is-hover");
    this.projection.hover(undefined, 0, 0);
    this.pillsDirty = true;
    this.invalidate();
    this.emitSelection();
  }
  private clearHover = () => {
    this.invalidate();
    this.hovered = undefined;
    this.hoveredTickId = null;
    this.terrain.uniforms.uCursorActive.value = 0;
    this.canvas.classList.remove("is-hover");
    this.projection.hover(undefined, 0, 0);
  };
  private cancel = (e?: PointerEvent) => {
    if (e && e.pointerType === "touch") {
      this.pinchTracker.delete(e.pointerId);
      if (this.pinchTracker.size >= 2) this.pinchTracker.resetPinchAnchor();
    } else if (!e) this.pinchTracker.clear();
    this.down = undefined;
    this.canvas.classList.remove("is-dragging");
    this.clearHover();
  };
  private pointerDown = (e: PointerEvent) => {
    this.lastInteractionTs = performance.now();
    if (this.props.landingActive) {
      this.cancel();
      return;
    }
    if (e.pointerType === "touch") {
      this.pinchTracker.set(e.pointerId, e.clientX, e.clientY);
      if (this.pinchTracker.size >= 2) {
        this.pinchTracker.hadMultiTouch = true;
        this.pinchTracker.resetPinchAnchor();
        if (this.down) this.down.dragged = true;
        this.clearHover();
        return;
      }
      this.pinchTracker.hadMultiTouch = false;
    }
    if (this.down || e.button !== 0) {
      this.cancel();
      return;
    }
    this.down = { x: e.clientX, y: e.clientY, id: e.pointerId, dragged: false };
    this.canvas.setPointerCapture(e.pointerId);
  };
  private pointerMove = (e: PointerEvent) => {
    this.lastInteractionTs = performance.now();
    if (e.pointerType === "touch" && this.pinchTracker.has(e.pointerId)) {
      this.pinchTracker.set(e.pointerId, e.clientX, e.clientY);
      if (this.pinchTracker.size >= 2) {
        const step = this.pinchTracker.stepPinch();
        if (step && step.prevDist >= 10 && step.curDist >= 10) this.applyContinuousZoom(clampPinchRatio(step.prevDist / step.curDist), step.curMidX, step.curMidY);
        return;
      }
    }
    if (this.down) {
      if (Math.hypot(e.clientX - this.down.x, e.clientY - this.down.y) > 5) {
        this.down.dragged = true;
        this.canvas.classList.add("is-dragging");
        this.clearHover();
      }
      return;
    }
    const tick = this.pickTick(e);
    if (tick && this.focused) {
      const idx = this.terrain.focus?.cardIndex.get(tick.cardId);
      const site = idx ? this.focused.cards[idx - 1] : undefined;
      if (site) {
        this.hoveredTickId = tick.cardId;
        this.hovered = { project: this.focused, site, node: site.node };
        this.terrain.uniforms.uCursorActive.value = 0;
        this.canvas.classList.add("is-hover");
        this.projection.hover(site.node, tick.x, tick.y);
        this.invalidate();
        return;
      }
    }
    this.hoveredTickId = null;
    if (this.reportedScope === "project" && this.selected) {
      if (this.hovered || this.terrain.uniforms.uCursorActive.value > 0 || this.canvas.classList.contains("is-hover")) {
        this.hovered = undefined;
        this.terrain.uniforms.uCursorActive.value = 0;
        this.canvas.classList.remove("is-hover");
        this.projection.hover(undefined, 0, 0);
        this.invalidate();
      }
      return;
    }
    this.hovered = this.pick(e);
    this.invalidate();
    this.canvas.classList.toggle("is-hover", !!this.hovered);
  };
  private pointerUp = (e: PointerEvent) => {
    const start = this.down;
    const hadMulti = this.pinchTracker.hadMultiTouch;
    if (e.pointerType === "touch") {
      this.pinchTracker.delete(e.pointerId);
      if (this.pinchTracker.size >= 2) {
        this.pinchTracker.resetPinchAnchor();
        return;
      }
      if (this.pinchTracker.size === 0) this.pinchTracker.hadMultiTouch = false;
    }
    this.cancel();
    if (hadMulti || !start || start.id !== e.pointerId || start.dragged || Math.hypot(e.clientX - start.x, e.clientY - start.y) > 5) return;
    if (this.reportedScope === "universe") {
      const target = this.pick(e);
      if (target) this.flyToProject(target.project.project.id);
      return;
    }
    // The first tap can move the entire ring when the preview opens.
    const tickId = this.repeatTick(e) ?? this.pickTick(e)?.cardId;
    this.tickTap = tickId ? { id: tickId, x: e.clientX, y: e.clientY, time: e.timeStamp } : undefined;
    const id = tickId ?? this.pick(e)?.node?.id;
    if (id) this.selectCard(id);
    else this.clearSelection();
  };
  private repeatTick(e: MouseEvent) {
    const tap = this.tickTap;
    if (tap && tap.id === this.selected && e.timeStamp - tap.time < 500 && Math.hypot(e.clientX - tap.x, e.clientY - tap.y) <= 5) return tap.id;
  }
  private pickTick(e: MouseEvent) {
    if (this.props.landingActive) return;
    if (this.reportedScope !== "project" || this.ringAlpha <= 0.15 || !this.isFocusReady() || !this.compassTicks.length) return;
    const rect = this.canvas.getBoundingClientRect();
    const x = e.clientX - rect.left, y = e.clientY - rect.top;
    let best, distance = Infinity;
    for (const tick of this.compassTicks) {
      const d = Math.hypot(x - tick.x, y - tick.y);
      if (d <= tick.radius && d <= distance) { best = tick; distance = d; }
    }
    return best;
  }
  private doubleClick = (e: MouseEvent) => {
    if (this.reportedScope !== "project" || this.props.landingActive) return;
    const id = this.repeatTick(e) ?? this.pickTick(e)?.cardId ?? this.pick(e)?.node?.id;
    if (!id) return;
    this.selectCard(id);
    this.props.onOpenDossier(id);
  };
  private anchor(target: Target, point: THREE.Vector3) {
    const p = target.site;
    if (target.marker) {
      point.copy(target.marker.group.position);
      point.y += target.marker.headY;
    } else if (target.monument) {
      point.copy(target.monument.body.position);
      point.y += target.monument.anchorY * target.monument.body.scale.y;
    } else {
      point.set(p.x, this.terrain.height(p), p.z);
    }
    return point;
  }
  private pick(e: MouseEvent) {
    if (this.props.landingActive) return;
    const rect = this.canvas.getBoundingClientRect(), u = this.terrain.uniforms;
    this.cursor.set(e.clientX - rect.left, e.clientY - rect.top);
    const ndc = new V2(this.cursor.x * 2 / rect.width - 1, 1 - this.cursor.y * 2 / rect.height);
    this.raycaster.setFromCamera(ndc, this.camera);
    const ray = this.raycaster.ray, project = this.focused;
    let hit: Target | undefined, closest = Infinity;
    for (const t of this.targets) {
      if (project && (t.project !== project || !t.node || !(t.marker || t.monument))) continue;
      if (t.monument && !t.monument.body.visible && !t.marker?.group.visible) continue;
      this.anchor(t, this.sphere.center);
      this.sphere.radius = t.marker
        ? Math.max(t.marker.radius * 1.15, 9 * u.uPixelWorld.value)
        : t.monument
          ? Math.max(t.monument.radius * t.monument.body.scale.x, 7 * u.uPixelWorld.value)
          : t.node ? Math.max(0.135, 10 * u.uPixelWorld.value) : t.project.basinRadius * 0.78;
      // The wide brim projects beyond the central hit sphere at shallow camera angles.
      const crossing = ray.intersectSphere(this.sphere, this.point)
        ?? (t.monument?.canopy ? this.raycaster.intersectObject(t.monument.body)[0]?.point : undefined);
      if (!crossing) continue;
      const d = crossing.distanceToSquared(ray.origin);
      if (d < closest) { hit = t; closest = d; }
    }
    if (!project || !this.isFocusReady(project.project.id)) return hit;
    const f = this.terrain.focus!, point = this.surfaceHit;
    this.localRay.copy(ray);
    const onGround = f.intersect(this.localRay, u.uReliefMix.value, point);
    // A tip behind the visible slope cannot take the pointer from the foreground cell.
    if (hit && (!onGround || closest <= point.distanceToSquared(this.localRay.origin))) {
      u.uCursorXZ.value.set(hit.site.x, hit.site.z);
      u.uCursorActive.value = 1;
      return hit;
    }
    u.uCursorActive.value = Number(onGround);
    if (!onGround) return;
    u.uCursorXZ.value.set(point.x, point.z);
    const card = project.cards[f.cardAt(point) - 1];
    if (card) return { project, site: card, node: card.node };
  }
  private updateRelations() {
    const project = this.focused, field = this.terrain.focus, u = this.terrain.uniforms;
    const ready = project && field && this.isFocusReady(project.project.id);
    const id = this.selected ?? this.hovered?.node?.id;
    const active = ready && id ? field.cardIndex.get(id) ?? 0 : 0;
    const key = ready ? `${project.project.id}:${active}:${this.motion.matches}` : "";
    if (this.relationKey === key && (!this.relayMesh || Math.abs(u.uReliefMix.value - this.relayRelief) <= 0.03)) return;
    this.relationKey = key;
    if (this.relayMesh) disposeObjectTree(this.relayMesh, { removeFromParent: true });
    this.relayMesh = undefined;
    this.relations = [];
    u.uGlowCount.value = 0;
    if (!active) u.uFocusRing.value.w = 0;
    if (!ready) return;
    const glow = (point: XZ, color: THREE.Color, radius: number, strength: number, isFocus: boolean) => {
      if (u.uGlowCount.value >= 16) return;
      const i = u.uGlowCount.value++;
      u.uGlowPos.value[i].set(point.x, point.z, radius, isFocus ? 1 : 0);
      u.uGlowMeta.value[i].set(color.r, color.g, color.b, strength);
    };
    if (!active) {
      for (const m of project.milestones) if (m.completed) glow(m, srgbColor(roleColors.ancestor), 0.43, 0.09, false);
      return;
    }
    this.relations = cardRelations(project, field, project.cards[active - 1]);
    for (const { card, role, hop } of this.relations) {
      if (role === "focus") {
        glow(card, srgbColor(card.node.status === "error" ? 0xa63d2f : 0x2e4f6a), 0.34, 0.36, true);
      } else {
        const decay = Math.max(0.52, 1 - hop * 0.05);
        glow(card, srgbColor(roleColors[role]), 0.38, 0.18 * decay, false);
      }
    }
    if (!this.motion.matches && this.relations[1]?.role === "ancestor") {
      this.relayRelief = u.uReliefMix.value;
      this.relayMesh = createRelay(this.terrain, this.relations.filter(r => r.role === "focus" || r.role === "ancestor"));
      this.scene.add(this.relayMesh);
    }
  }
  public setPreviewBox(rect: PreviewRect | null) {
    this.previewBox = rect;
    this.pillsDirty = true;
    this.invalidate();
  }
  private renderCompassRing(alpha: number) {
    const ctx = this.ctx, p = this.focused;
    ctx.clearRect(0, 0, this.width, this.height);
    this.compassTicks = [];
    this.ringAlpha = alpha;
    if (!p || !this.isFocusReady()) return;
    if (!this.hoveredTickId) this.bearings = this.relations;
    const active = this.bearings.length > 0;
    const focus = this.bearings.find(b => b.role === "focus")?.card;
    if (focus && this.selected === focus.id) {
      const mark = this.targets.find(t => t.project === p && t.node?.id === focus.id && (t.marker?.group.visible || t.monument?.body.visible));
      const q = this.anchor(mark ?? { project: p, site: focus }, this.projected).project(this.camera);
      const fx = (1 + q.x) * this.width / 2, fy = (1 - q.y) * this.height / 2;
      if (fx >= 0 && fx <= this.width && fy >= 0 && fy <= this.height) {
        ctx.save();
        ctx.beginPath();
        ctx.arc(fx, fy, 7.5, 0, TAU);
        ctx.fillStyle = "rgba(255, 255, 255, 0.90)";
        ctx.fill();
        ctx.beginPath();
        ctx.arc(fx, fy, 6.5, 0, TAU);
        ctx.strokeStyle = "#3b5d78";
        ctx.lineWidth = 1.6;
        ctx.stroke();
        ctx.beginPath();
        ctx.arc(fx, fy, 3, 0, TAU);
        ctx.fillStyle = "#3b5d78";
        ctx.fill();
        ctx.restore();
      }
    }
    if (alpha <= 0.01) return;
    // Orthographic projection of the basin circle compresses only its vertical axis.
    const centre = this.projected.set(p.centre.x, 0, p.centre.z).project(this.camera);
    const px = (centre.x + 1) * this.width / 2, py = (1 - centre.y) * this.height / 2;
    const radius = Math.max(p.basinRadius * 1.66, p.focusBox.size * 0.40) / this.terrain.uniforms.uPixelWorld.value;
    const { elevation, azimuth } = this.currentSpherical();
    const ellipse = computeCompassSafeEllipse(px, py, radius, radius * Math.sin(elevation), this.width, this.height, this.previewBox);
    if (!ellipse.visible) return;
    const { cx, cy, rx, ry } = ellipse;
    const point = (a: number, gap = 0) => new V2(cx + (rx + gap) * Math.cos(a), cy + (ry + gap) * Math.sin(a));
    const preview = this.previewBox;
    const previewPad = preview && preview.width > 0 ? {
      left: preview.left - 16, right: preview.right + 16, top: preview.top - 16, bottom: preview.bottom + 16,
    } : null;
    const boxes = [...this.pillBounds];
    ctx.save();
    if (previewPad) {
      boxes.push(previewPad);
      ctx.beginPath();
      ctx.rect(0, 0, this.width, this.height);
      ctx.rect(previewPad.left, previewPad.top, previewPad.right - previewPad.left, previewPad.bottom - previewPad.top);
      ctx.clip("evenodd");
    }
    ctx.globalAlpha = alpha * (active ? 0.85 : 0.30);
    ctx.lineWidth = 0.8;
    ctx.strokeStyle = "rgba(59,93,120,.56)";
    ctx.font = `500 10px ${MONO_FONT}`;
    ctx.textAlign = "center";
    ctx.textBaseline = "middle";
    ctx.beginPath();
    for (const gap of [0, -3]) {
      const ringRx = Math.max(1, rx + gap), ringRy = Math.max(1, ry + gap);
      ctx.moveTo(cx + ringRx, cy);
      ctx.ellipse(cx, cy, ringRx, ringRy, 0, 0, TAU);
    }
    const north = -Math.PI / 2 - azimuth;
    for (let i = 0; i < 120; i++) {
      const a = north + i * TAU / 120;
      const cos = Math.cos(a), sin = Math.sin(a);
      const length = i % 30 === 0 ? 9 : i % 10 === 0 ? 6 : 3;
      ctx.moveTo(cx + rx * cos, cy + ry * sin);
      ctx.lineTo(cx + (rx + length) * cos, cy + (ry + length) * sin);
    }
    ctx.stroke();
    const sites = active ? this.bearings : p.milestones.slice(0, 10).map(m => ({ card: m, role: "ancestor" as const }));
    const ticks = sites.map(({ card, role }) => {
      const v = this.projected.set(card.x, this.terrain.height(card), card.z).project(this.camera);
      const angle = Math.atan2(((1 - v.y) * this.height / 2 - py) / ry, ((1 + v.x) * this.width / 2 - px) / rx);
      return { card, role, angle, color: "#" + roleColors[role].toString(16) };
    }).sort((a, b) => a.angle - b.angle);
    // Repel adjacent bearings around the seam as well, keeping their circular order.
    const gap = Math.min(0.42, 34 / ry, TAU / ticks.length * 0.94);
    for (let pass = 0; pass < 32; pass++) {
      let settled = true;
      for (let i = 0; i < ticks.length; i++) {
        const a = ticks[i], b = ticks[(i + 1) % ticks.length];
        const overlap = gap - (b.angle - a.angle + (i === ticks.length - 1 ? TAU : 0));
        if (overlap <= 0.0001) continue;
        a.angle -= overlap / 2;
        b.angle += overlap / 2;
        settled = false;
      }
      if (settled) break;
    }
    const focusTick = ticks.find(t => t.role === "focus");
    if (focusTick) {
      const from = focusTick.angle, start = point(from), bow = Math.min(18, ry * 0.14);
      ctx.globalAlpha = alpha * 0.48;
      ctx.lineWidth = 0.85;
      for (const tick of ticks) {
        if (tick === focusTick) continue;
        const span = shortestAngleTarget(from, tick.angle) - from;
        const steps = Math.max(4, Math.ceil(Math.abs(span) / 0.2));
        const at = (t: number) => point(from + span * t, -bow * Math.sin(Math.PI * t));
        ctx.strokeStyle = tick.color;
        ctx.beginPath();
        ctx.moveTo(start.x, start.y);
        let prev = start;
        for (let j = 0; j < steps; j++) {
          const mid = at((j + 0.5) / steps), end = at((j + 1) / steps);
          // Interpolate the annulus midpoint so the curve stays within the prescribed bow.
          ctx.quadraticCurveTo(2 * mid.x - (prev.x + end.x) / 2, 2 * mid.y - (prev.y + end.y) / 2, end.x, end.y);
          prev = end;
        }
        ctx.stroke();
      }
    }
    for (const { card, angle, color, role } of ticks) {
      const { x, y } = point(angle), hot = card.id === this.hoveredTickId;
      if (previewPad && x >= previewPad.left && x <= previewPad.right && y >= previewPad.top && y <= previewPad.bottom) continue;
      this.compassTicks.push({ cardId: card.id, x, y, radius: 16 });
      ctx.globalAlpha = alpha * (active ? 0.85 : 0.30);
      ctx.beginPath();
      ctx.arc(x, y, hot ? 5 : role === "focus" ? 4 : active ? 3 : 2.5, 0, TAU);
      ctx.lineWidth = 2;
      ctx.strokeStyle = "#fff";
      ctx.stroke();
      const pigment = hot ? "#1d232b" : color;
      ctx.fillStyle = pigment;
      ctx.fill();
      if (!active || card.id === "TERMINAL" || (role !== "focus" && this.labeled.has(card.id))) continue;
      const label = card.id.length > 14 ? card.id.slice(0, 13) + "…" : card.id;
      const padX = 6, pillH = 15, w = ctx.measureText(label).width / 2 + padX;
      const pos = point(angle, 16);
      pos.x += w * Math.cos(angle);
      const left = pos.x - w, right = pos.x + w, top = pos.y - pillH / 2, bottom = pos.y + pillH / 2;
      if (left < 12 || right > this.width - 12 || top < 76 || bottom > this.height - 90 ||
          boxes.some(b => left < b.right && right > b.left && top < b.bottom && bottom > b.top)) continue;
      boxes.push({ left, right, top, bottom });
      ctx.globalAlpha = alpha;
      ctx.beginPath();
      ctx.roundRect(left, top, w * 2, pillH, 7);
      ctx.fillStyle = "rgba(246, 247, 249, 0.92)";
      ctx.fill();
      ctx.strokeStyle = "rgba(59, 93, 120, 0.18)";
      ctx.lineWidth = 0.8;
      ctx.stroke();
      ctx.fillStyle = pigment;
      ctx.fillText(label, pos.x, pos.y);
    }
    ctx.restore();
  }
  private topGap(mark: Monument) {
    const up = this.camera.matrixWorld.elements[5];
    const radius = mark.canopy ? canopyRadius(1) : mark.radius;
    return ((mark.topY - mark.anchorY) * up + radius * Math.sqrt(Math.max(0, 1 - up * up)))
      * mark.body.scale.x / this.terrain.uniforms.uPixelWorld.value;
  }
  private rankPills(project: TopoProjectLayout) {
    if (!this.isFocusReady(project.project.id)) {
      this.projection.pinPills([], this.width, this.height);
      return;
    }
    const u = this.terrain.uniforms, zoom = u.uZoomScale.value;
    const local = smoothstep(zoom, 1.35, 3.4);
    const markers = new Map(this.targets.filter(t => t.project === project && t.node && (t.marker?.group.visible || t.monument?.body.visible)).map(t => [t.node!.id, t]));
    const candidates: (PinProjection & { score: number; markY: number })[] = [];
    for (const site of project.cards) {
      const { id, node, tier } = site;
      if (node.status === "error" && this.selected !== id) continue;
      const marker = markers.get(id);
      const ground = this.terrain.height(site);
      const q = this.projected.set(site.x, ground, site.z).project(this.camera);
      const baseY = (1 - q.y) * this.height / 2;
      let markY = ground;
      if (marker) {
        this.anchor(marker, q);
        markY = q.y;
        q.project(this.camera);
      }
      const x = (q.x + 1) * this.width / 2, y = (1 - q.y) * this.height / 2;
      const kind = node.status === "error" ? "blocked" : node.cardKind === "TERMINAL" ? "terminal" : marker?.marker?.type
        ?? (node.cardKind === "MILESTONE" ? "milestone" : "card");
      const gap = marker?.monument?.canopy ? 8 + this.topGap(marker.monument) : 9;
      if (x < 24 || x > this.width - 24 || y - gap < 96 || y - gap > this.height - 96) continue;
      const priority = kind === "terminal" ? 6 : kind === "active" ? 5 : kind === "blocked" ? 4
        : kind === "milestone" ? 3 : 2 - tier;
      const score = (this.selected === id ? 12 : 0) + priority * (1 - .88 * local)
        + site.weight * 0.4 - (q.x * q.x + q.y * q.y) * (1.5 + 4 * local);
      candidates.push({ node, kind, x, y, baseY, gap, score, markY });
    }
    candidates.sort((a, b) => b.score - a.score);
    const points: PinProjection[] = [];
    for (const candidate of candidates) {
      const { x, y, markY } = candidate;
      // Reserve slots across the viewport, even in the middle of a dense fan.
      if (points.some(p => Math.abs(p.x - x) < 54 && Math.abs(p.y - y) < 30)) continue;
      this.raycaster.setFromCamera(this.pillNdc.set(x * 2 / this.width - 1, 1 - y * 2 / this.height), this.camera);
      this.localRay.copy(this.raycaster.ray);
      if (this.terrain.focus!.intersect(this.localRay, u.uReliefMix.value, this.surfaceHit)
        && this.surfaceHit.y > markY + 0.05) continue;
      points.push(candidate);
      if (points.length === 24) break;
    }
    this.projection.pinPills(points, this.width, this.height);
  }
  private drawMarks() {
    const u = this.terrain.uniforms, mix = u.uFocusMix.value;
    const px = u.uPixelWorld.value;
    const fade = 1 - smoothstep(u.uZoomScale.value, 2.15, 3.35);
    const ringR = computeMarkerWorldScale(px, 5.5, 10.5, 0.032);
    const milestoneR = computeMarkerWorldScale(px, 6.5, 13.5, 0.048);
    const stemH = computeMarkerWorldScale(px, 12, 18, 0.072);
    const headSize = computeMarkerWorldScale(px, 13, 19, 0.058);
    let markCount = 0;
    const pushGroundMark = (site: XZ, radius: number, kind: number, r: number, g: number, b: number, alpha: number) => {
      if (markCount >= MAX_GROUND_MARKS) return;
      u.uMarkPos.value[markCount].set(site.x, site.z, radius, kind);
      u.uMarkMeta.value[markCount].set(r / 255, g / 255, b / 255, alpha);
      markCount++;
    };
    const pushPin = (site: XZ) => pushGroundMark(site, ringR, 5, 184, 115, 51, 0.62);
    for (const t of this.targets) {
      const isFocusedProject = t.project.slot === u.uSlot.value;
      const ground = this.terrain.height(t.site);
      if (t.zenith) {
        const scale = fade;
        t.zenith.visible = scale > 0.001;
        t.zenith.scale.setScalar(0.024 * scale);
        t.zenith.position.set(t.site.x, ground + 0.014, t.site.z);
      }
      if (t.marker) {
        const m = t.marker;
        m.group.position.set(t.site.x, ground - 0.008, t.site.z);
        m.headY = stemH + 0.008;
        m.radius = t.monument ? milestoneR : ringR;
        m.stem.scale.y = m.headY;
        m.head.position.y = m.headY;
        m.head.scale.setScalar(headSize);
        const dim = t.node && this.focused && !this.labeled.has(t.node.id)
          ? smoothstep(u.uZoomScale.value, 2.2, 4.8)
          : 0;
        m.opacity.value = t.monument
          ? isFocusedProject ? mix : 0
          : (isFocusedProject ? 1 : lerp(1, 0.65, mix)) * lerp(1, 0.78, dim);
        m.group.visible = m.opacity.value > 0.001;
        if (!t.monument && isFocusedProject && m.group.visible) pushPin(t.site);
      }
      if (t.monument) {
        const { body, canopy, opacity, milestoneState } = t.monument;
        body.position.set(t.site.x, ground, t.site.z);
        opacity.value = canopy
          ? (isFocusedProject ? lerp(0.74, 1, mix) : 0.74) * fade
          : isFocusedProject ? mix : 0;
        body.visible = opacity.value > 0.001;
        if (canopy) {
          const breath = u.uTime.value ? 0.008 * Math.sin(u.uTime.value * 0.8 + t.project.slot * 1.1) : 0;
          canopy.breath.value = breath;
          body.position.y += breath;
          body.scale.setScalar(isFocusedProject ? lerp(0.72, 1, mix) : 0.72);
          const { plumb, yTip } = canopy;
          plumb.visible = body.visible;
          plumb.position.set(t.site.x, ground + 0.036, t.site.z);
          plumb.scale.y = yTip * body.scale.y + breath - 0.036;
        }
        if (milestoneState && isFocusedProject && body.visible) {
          t.monument.radius = milestoneR;
          t.monument.anchorY = t.monument.topY = t.marker ? stemH : 0.004;
          if (milestoneState === "completed") pushGroundMark(t.site, milestoneR, 1, 59, 74, 89, 0.68);
          else if (milestoneState === "pending") pushGroundMark(t.site, milestoneR, 2, 124, 143, 161, 0.50);
          else if (milestoneState === "active") pushGroundMark(t.site, milestoneR, 3, 184, 115, 51, 0.58);
          else pushGroundMark(t.site, milestoneR, 4, 166, 61, 47, 0.70);
        }
      }
    }
    // Give the focused project first use of the shared ground-mark uniforms.
    for (const t of this.targets) {
      if (markCount >= MAX_GROUND_MARKS) break;
      if (t.project.slot !== u.uSlot.value && !t.monument && t.marker?.group.visible) pushPin(t.site);
    }
    u.uMarkCount.value = markCount;
    const projects = this.layout.projects;
    const labelAlpha = this.props.landingActive ? 0 : this.lastOverviewLabelAlpha;
    if (!this.props.landingActive && labelAlpha > 0.01) {
      this.labelsHidden = false;
      const items: OverviewLabelProjection[] = [];
      for (const p of projects) {
        const q = p.summit;
        const v = this.projected.set(q.x, this.terrain.height(q), q.z).project(this.camera);
        const x = (v.x + 1) * this.width / 2;
        const depth = v.z;
        let top = (1 - v.y) * this.height / 2;
        for (const t of this.targets) {
          if (t.project !== p || !(t.marker?.group.visible || t.monument?.canopy)) continue;
          const y = (1 - this.anchor(t, v).project(this.camera).y) * this.height / 2;
          top = Math.min(top, y - (t.monument ? this.topGap(t.monument) : 0));
        }
        const y = top - (this.width <= 640 ? 28 : 30);
        items.push({ id: p.project.id, x, y, depth, priority: p.project.totalCards });
      }
      const hoveredProjectId = this.focused ? null : (this.hovered?.project.project.id ?? null);
      const visibleAnchors = this.projection.labels(items, labelAlpha, hoveredProjectId);
      let labelCount = 0;
      if (labelAlpha > 0.15) {
        for (const a of visibleAnchors) {
          if (labelCount >= MAX_LABELS) break;
          u.uLabels.value[labelCount++]?.set(a.x, this.height - a.y);
        }
      }
      u.uLabelCount.value = labelCount;
    } else {
      u.uLabelCount.value = 0;
      if (!this.labelsHidden) {
        this.labelsHidden = true;
        this.projection.labels([], 0, null);
      }
    }
    if (this.focused && this.isFocusReady(this.focused.project.id) && this.pillsDirty && !this.moving && !this.flight) {
      this.pillsDirty = false;
      this.rankPills(this.focused);
    }
    this.updateRelations();
    if (this.relations[0]?.role === "focus" && this.focused && this.isFocusReady(this.focused.project.id)) {
      const focus = this.relations[0].card;
      const haloR = computeMarkerWorldScale(px, 30, 68, 0.34);
      if (u.uGlowCount.value > 0 && u.uGlowPos.value[0].w > 0.5) u.uGlowPos.value[0].z = haloR;
      const focusRingR = computeMarkerWorldScale(px, 13, 24, 0.088);
      u.uFocusRing.value.set(focus.x, focus.z, focusRingR, 1.0);
      u.uFocusRingColor.value.copy(srgbColor(focus.node.status === "error" ? 0xa63d2f : 0x2e4f6a));
    } else {
      u.uFocusRing.value.w = 0;
    }
  }
  positionTooltip() {
    if (this.focused && this.hovered?.node) {
      const node = this.hovered.node;
      if (this.hoveredTickId) {
        const tick = this.compassTicks.find(t => t.cardId === this.hoveredTickId);
        if (tick) return this.projection.hover(node, tick.x, tick.y);
        return this.clearHover();
      }
      const mark = this.targets.find(t => t.project === this.focused && t.node?.id === node.id && (t.marker?.group.visible || t.monument?.body.visible));
      const q = this.anchor(mark ?? this.hovered, this.projected).project(this.camera);
      const radius = mark?.marker ? Math.max(mark.marker.radius * 0.72, 6 * this.terrain.uniforms.uPixelWorld.value)
        : mark?.monument ? mark.monument.radius * mark.monument.body.scale.x : 0;
      this.projection.hover(node, this.cursor.x, this.cursor.y, radius ? {
        x: (q.x + 1) * this.width / 2, y: (1 - q.y) * this.height / 2, radius: radius / this.terrain.uniforms.uPixelWorld.value,
      } : undefined);
    } else this.projection.hover(undefined, 0, 0);
  }
  private draw = (now: number, force = false) => {
    if (!force && (this.pageHidden || this.suspended || !this.active)) {
      this.frame = 0;
      return;
    }
    const u = this.terrain.uniforms, still = this.motion.matches;
    // Render the static rings once before skipping idle frames.
    if (!force && still && !this.dirty && u.uTime.value === 0) {
      this.lastTime = now;
      this.frame = requestAnimationFrame(this.draw);
      return;
    }
    const thresholdsIdle = this.currentThresholds(this.focused);
    const goalIdle = computeMistFocusMix(this.reportedScope, this.span, thresholdsIdle, this.isFocusReady());
    const isTrulyIdle =
      !still &&
      !this.dirty &&
      !this.flight &&
      !this.pivotLock &&
      !this.moving &&
      !this.interacting &&
      !this.uploadingFocus &&
      u.uGrowthMix.value >= 1 &&
      Math.abs(goalIdle - u.uFocusMix.value) < 0.002 &&
      now - this.lastInteractionTs > 450;
    if (!force && isTrulyIdle && now - this.lastDrawTs < 42) {
      this.frame = requestAnimationFrame(this.draw);
      return;
    }
    this.lastDrawTs = now;
    this.dirty = false;
    const dt = Math.max(0, Math.min(0.25, (now - this.lastTime) / 1000));
    const focusBlend = still || !this.lastTime ? 1 : 1 - Math.exp(-8.5 * dt);
    this.lastTime = now;
    if (still && u.uTime.value !== 0) {
      u.uGrowthMix.value = 1;
      this.pillsDirty = true;
      this.relationKey = undefined;
    }
    u.uTime.value = still ? 0 : u.uTime.value + dt;
    if (u.uGrowthMix.value < 1) {
      const t = clamp((now - this.growthStart) / 850, 0, 1);
      u.uGrowthMix.value = 1 - (1 - t) ** 3;
      this.pillsDirty = true;
      this.relationKey = undefined;
    }
    const camera = this.camera;
    if (this.flight) {
      const pose = evaluateFlight(this.flight, now, still);
      this.applyPose(pose.azimuth, pose.elevation, pose.span, pose.target);
      if (pose.done) {
        this.flight = null;
        this.pillsDirty = true;
      }
    } else if (this.pivotLock) {
      const target = this.layout?.projects.find(p => p.project.id === this.pivotLock!.projectId);
      const goalAim = target ? this.computeProjectPose(target).aim : this.pivotLock.aim;
      const step = stepPivotTarget(
        [this.controls.target.x, this.controls.target.y, this.controls.target.z],
        goalAim,
        dt,
        still,
      );
      this.shiftTargetAndCamera(step.dx, step.dy, step.dz);
      if (step.done) this.pivotLock = null;
      this.pillsDirty = true;
    }
    let thresholds = thresholdsIdle;
    const hadUpload = Boolean(this.uploadingFocus);
    const prevFocusReady = this.focusReadyProjectId;
    this.advanceFocusUpload();
    this.tryCommitPendingFocus();
    if (this.flight || hadUpload || prevFocusReady !== this.focusReadyProjectId) {
      thresholds = this.currentThresholds(this.focused);
    }
    const interactingRender = this.interacting || this.moving || Boolean(this.flight);
    u.uInteracting.value = interactingRender ? 1 : 0;
    const goal = computeMistFocusMix(this.reportedScope, this.span, thresholds, this.isFocusReady());
    u.uFocusMix.value = lerp(u.uFocusMix.value, goal, focusBlend);
    if (Math.abs(goal - u.uFocusMix.value) < 0.002) u.uFocusMix.value = goal;
    u.uSpringFade.value = 1;
    this.lastOverviewLabelAlpha = computeUniverseLabelAlpha(this.reportedScope, this.span, u.uFocusMix.value, thresholds);
    this.ground.visible = true;
    this.focusGround.visible = Boolean(this.terrain.focus && u.uFocusMix.value > 0.002);
    if (this.threads) this.threads.visible = true;
    if (!u.uFocusMix.value && !this.focused) u.uSlot.value = -1;
    camera.top = this.span / 2;
    camera.bottom = -camera.top;
    camera.right = (this.span / 2) * (this.width / this.height);
    camera.left = -camera.right;
    this.controls.update();
    camera.updateMatrixWorld();
    const effectiveSpan = this.span;
    const zoomScale = this.focused ? clamp(this.baseFocusSpan / Math.max(0.01, effectiveSpan), 0.65, 7.5) : 1;
    u.uZoomScale.value = zoomScale;
    u.uReliefMix.value = this.focused ? smoothstep(zoomScale, 1.38, 2.85) : 0;
    camera.updateProjectionMatrix();
    u.uLensRadius.value = 0.16 * effectiveSpan;
    if (this.focused) this.projection.scale(zoomScale);
    u.uZoomFactor.value = clamp((effectiveSpan - 7.5) / 14.0, 0, 1);
    u.uPixelWorld.value = effectiveSpan / Math.max(1, this.height);
    this.drawMarks();
    u.uNeighborFade.value = computeNeighborMistFade(this.reportedScope, u.uFocusMix.value, zoomScale);
    const ringAlpha = computeCompassRingAlpha(this.reportedScope, u.uFocusMix.value, zoomScale);
    this.renderCompassRing(ringAlpha);
    this.positionTooltip();
    this.renderer.render(this.scene, camera);
    if (this.retired.children.length) disposeTree(this.retired);
    if (!this.pageHidden && !this.suspended && this.active && !this.events.signal.aborted) {
      this.frame = requestAnimationFrame(this.draw);
    } else {
      this.frame = 0;
    }
  };
  dispose() {
    cancelAnimationFrame(this.frame);
    this.growthJob = undefined;
    this.worker?.terminate();
    this.fWorker?.terminate();
    this.focusBakeMeta.clear();
    if (this.uploadingFocus && !this.hasPoolField(this.uploadingFocus.field)) this.uploadingFocus.field.dispose();
    this.uploadingFocus = null;
    for (const f of this.focusPool.values()) f.dispose();
    this.focusPool.clear();
    this.terrain.focus = undefined;
    this.cachedProjectPoses.clear();
    this.pinchTracker.clear();
    this.observer.disconnect();
    this.events.abort();
    this.controls.removeEventListener("start", this.interrupt);
    this.controls.removeEventListener("change", this.cameraChanged);
    this.controls.removeEventListener("end", this.release);
    window.clearTimeout(this.settleTimer);
    this.controls.dispose();
    this.targets = [];
    this.hovered = undefined;
    // The scene traversal owns focusGeo and any live relay.
    disposeTree(this.scene);
    disposeTree(this.retired);
    this.terrainGeoHigh.dispose();
    this.survey.remove();
    this.terrain.dispose();
    disposeWebGLRenderer(this.renderer);
    this.canvas.remove();
  }
}
