import * as THREE from "three";
import { OrbitControls } from "three/examples/jsm/controls/OrbitControls.js";
import { prefersReducedMotion } from "../math";
import type { ThemeMode } from "../spatial/SpatialSceneAdapter";
import {
  computeDirectionalCone,
  resolveLeanNodeRgb,
  type DirectionalCone,
  type LeanBloomEdge,
  type LeanBloomLayout,
  type LeanBloomNode,
  type LeanColorMode,
} from "./leanLayout";

interface LeanProjectedLandmark {
  node: LeanBloomNode;
  x: number;
  y: number;
}

interface LeanProjectedSector {
  key: string;
  x: number;
  y: number;
}

export interface LeanHoverState {
  node: LeanBloomNode;
  x: number;
  y: number;
}

export interface LeanOverlayFrame {
  width: number;
  height: number;
  landmarks: LeanProjectedLandmark[];
  sectors: LeanProjectedSector[];
}

export interface LeanCameraPose {
  pos: [number, number, number];
  target: [number, number, number];
}

interface LeanBloomSceneCallbacks {
  onSelect: (modId: string | null) => void;
  onHoverChange: (node: LeanBloomNode | null) => void;
  onHoverMove: (x: number, y: number) => void;
  onOverlayFrame: (frame: LeanOverlayFrame) => void;
  onWebglError: (err: string) => void;
}

interface FocusGeoEntry {
  upGeo: THREE.BufferGeometry | null;
  downGeo: THREE.BufferGeometry | null;
  beadGeo: THREE.BufferGeometry | null;
}

const MAX_CONE_CACHE = 64;
const MAX_FOCUS_GEO_CACHE = 16;
const HOVER_FOCUS_DEBOUNCE_MS = 45;
const IDLE_DELAY_MS = 450;
const IDLE_FRAME_MS = 32;

interface CurveSpec {
  p0: THREE.Vector3;
  p1: THREE.Vector3;
  p2: THREE.Vector3;
  d0: number;
  d1: number;
  jitter: number;
  rel: "idle" | "up" | "down";
}

const EDGE_SEGMENTS = 14;
const TRAVEL_OVERVIEW_SEC = 6.8;
const TRAVEL_FOCUS_SEC = 4.4;
const SPARK_LAGS = [0.0, 0.11, 0.22] as const;
const SPARK_SIZE_MULS = [1.0, 0.76, 0.56] as const;
const SPARK_ALPHA_MULS = [1.0, 0.78, 0.56] as const;
const REALM_BG = {
  light: 0xf6f7f9,
  dark: 0x0c0d10,
};

function evalWaveProgress(p: number): number {
  const eased = p * 0.82 + (1 - (1 - p) * (1 - p)) * 0.18;
  return -0.04 + 1.26 * eased;
}

function computePulseWaves(
  elapsedSec: number,
  travelSec: number,
): { w1: number; w2: number; launchFrac: number } {
  const p1 = (elapsedSec % travelSec) / travelSec;
  const p2 = (p1 + 0.5) % 1;
  const halfPhase = (p1 * 2) % 1;
  const launchFrac = halfPhase < 0.42 ? halfPhase / 0.42 : -1.0;
  return {
    w1: evalWaveProgress(p1),
    w2: evalWaveProgress(p2),
    launchFrac,
  };
}

const POINT_VS = /* glsl */ `
  attribute vec3 aColor;
  attribute float aSize;
  attribute float aAlpha;
  attribute float aDepthNorm;
  attribute float aEmphasis;
  attribute float aIsolated;

  uniform float uPixelRatio;
  uniform float uReveal;
  uniform float uScaleFactor;
  uniform float uWave1;
  uniform float uWave2;

  varying vec3 vColor;
  varying float vAlpha;
  varying float vEmphasis;
  varying float vPulse;

  void main() {
    float wave = clamp((uReveal - (1.0 - aDepthNorm) * 0.42) / 0.58, 0.0, 1.0);
    float ease = 1.0 - pow(1.0 - wave, 3.0);
    vec3 p = position;
    p.xz *= mix(0.84, 1.0, ease);
    p.y -= (1.0 - ease) * 20.0;

    float pulse = 0.0;
    if (uWave1 >= -0.5 && aIsolated < 0.5) {
      float d1 = (uWave1 - aDepthNorm) / 0.055;
      float d2 = (uWave2 - aDepthNorm) / 0.055;
      pulse = max(exp(-(d1 * d1)), exp(-(d2 * d2)));
    }

    vec4 mv = modelViewMatrix * vec4(p, 1.0);
    float dist = max(55.0, -mv.z);
    gl_Position = projectionMatrix * mv;

    float basePx = aSize * (uScaleFactor / dist) * (1.0 + pulse * 0.50);
    float minPx = aEmphasis > 1.5 ? 16.0 : (aEmphasis > 0.5 ? 9.5 : 3.9);
    float maxPx = (aEmphasis > 1.5 ? 42.0 : (aEmphasis > 0.5 ? 26.0 : 17.5)) + pulse * 4.0;
    gl_PointSize = clamp(basePx, minPx, maxPx) * uPixelRatio;

    vColor = aColor;
    vAlpha = aAlpha * ease;
    vEmphasis = aEmphasis;
    vPulse = pulse;
  }
`;

const POINT_FS = /* glsl */ `
  uniform float uIsDark;
  varying vec3 vColor;
  varying float vAlpha;
  varying float vEmphasis;
  varying float vPulse;

  void main() {
    vec2 uv = gl_PointCoord * 2.0 - 1.0;
    float r = length(uv);
    if (r > 1.0) discard;

    if (uIsDark > 0.5) {
      // Night (Ink Obsidian): crisp luminous jade stardust with vivid reception relay flare
      float core = exp(-r * r * 17.0);
      float halo = exp(-r * r * 3.8) * (0.48 + vPulse * 0.68);
      float gleam = 0.0;
      if (vEmphasis > 1.4) {
        float sx = exp(-abs(uv.y) * 18.0) * exp(-abs(uv.x) * 3.4);
        float sy = exp(-abs(uv.x) * 18.0) * exp(-abs(uv.y) * 3.4);
        gleam = (sx + sy) * 0.42;
      }
      float ring = vEmphasis > 1.4
        ? smoothstep(0.64, 0.70, r) * smoothstep(0.76, 0.70, r) * 0.54
        : vEmphasis > 0.6
          ? smoothstep(0.66, 0.70, r) * smoothstep(0.74, 0.70, r) * 0.30
          : 0.0;
      float hot = clamp(core * (vEmphasis > 1.4 ? 0.74 : 0.48) + core * vPulse * 0.52, 0.0, 0.98);
      vec3 col = mix(vColor, vec3(0.99, 0.97, 0.93), hot);
      col += vColor * (gleam * 0.65 + ring * 0.7 + vPulse * halo * 0.55);
      float alpha = clamp((core * 0.96 + halo + gleam * 0.5 + ring) * vAlpha, 0.0, 1.0);
      if (alpha < 0.015) discard;
      gl_FragColor = vec4(col, alpha);
    } else {
      // Day (Xuan Paper): crisp mineral pigment dot with soft relay pulse wash
      float core = smoothstep(0.44, 0.12, r);
      float wash = exp(-r * r * 3.4) * (0.24 + vPulse * 0.44);
      float ring = vEmphasis > 1.4
        ? smoothstep(0.64, 0.70, r) * smoothstep(0.76, 0.70, r) * 0.50
        : vEmphasis > 0.6
          ? smoothstep(0.67, 0.71, r) * smoothstep(0.75, 0.71, r) * 0.24
          : 0.0;
      vec3 deepCol = vColor * (0.78 - vPulse * 0.18);
      vec3 col = mix(vColor, deepCol, core * (0.46 + vPulse * 0.24));
      float alpha = clamp((core * (0.88 + vPulse * 0.12) + wash + ring) * vAlpha, 0.0, 0.98);
      if (alpha < 0.015) discard;
      gl_FragColor = vec4(col, alpha);
    }
  }
`;

// GPU traveling-wave silk filament shader (rhythmic comet ribbon behind 3-spark volley)
const SILK_FLOW_VS = /* glsl */ `
  attribute float aT;
  attribute vec3 aSpan;
  varying float vT;
  varying vec3 vSpan;
  void main() {
    vT = aT;
    vSpan = aSpan;
    gl_Position = projectionMatrix * modelViewMatrix * vec4(position, 1.0);
  }
`;

const SILK_FLOW_FS = /* glsl */ `
  uniform float uWave1;
  uniform float uWave2;
  uniform float uBaseAlpha;
  uniform float uPulseAlpha;
  uniform float uReducedMotion;
  uniform vec3 uBaseColor;
  uniform vec3 uPulseColor;

  varying float vT;
  varying vec3 vSpan;

  float evalWave(float w, float d0, float d1, float jit) {
    float span = max(0.085, d1 - d0);
    float tLocal = (w - d0 - jit) / span;
    if (tLocal < -0.14 || tLocal > 1.38) return 0.0;
    float behind = tLocal - vT;
    float head = smoothstep(0.06, 0.0, abs(behind));
    float tail = behind >= 0.0 ? exp(-behind * 4.2) * smoothstep(0.0, 0.025, behind) : 0.0;
    float edgeMask = smoothstep(0.0, 0.06, vT) * (1.0 - smoothstep(0.94, 1.0, vT));
    float window = smoothstep(-0.08, 0.06, tLocal) * (1.0 - smoothstep(1.06, 1.34, tLocal));
    return (head * 0.95 + tail * 0.85) * edgeMask * window;
  }

  void main() {
    float pulse = 0.0;
    if (uReducedMotion > 0.5) {
      pulse = smoothstep(0.0, 0.85, vT) * 0.28;
    } else if (uWave1 >= -0.5) {
      float p1 = evalWave(uWave1, vSpan.x, vSpan.y, vSpan.z);
      float p2 = evalWave(uWave2, vSpan.x, vSpan.y, vSpan.z);
      pulse = max(p1, p2);
    }
    vec3 col = mix(uBaseColor, uPulseColor, clamp(pulse * 1.15, 0.0, 1.0));
    float alpha = clamp(uBaseAlpha + uPulseAlpha * pulse, 0.0, 0.96);
    if (alpha < 0.012) discard;
    gl_FragColor = vec4(col, alpha);
  }
`;

// GPU dual-wave 3-spark clustered cascade relay particles (zero CPU per-frame Bezier evaluation)
const CASCADE_BEAD_VS = /* glsl */ `
  attribute vec3 aP0;
  attribute vec3 aP1;
  attribute vec3 aP2;
  attribute vec3 aSpan;
  attribute vec3 aSpark;
  attribute vec3 aColor;
  attribute float aSize;

  uniform float uWave1;
  uniform float uWave2;
  uniform float uPixelRatio;
  uniform float uScaleFactor;

  varying vec3 vColor;
  varying float vAlpha;

  void main() {
    float w = aSpark.z < 0.5 ? uWave1 : uWave2;
    float span = max(0.085, aSpan.y - aSpan.x);
    float tLead = (w - aSpan.x - aSpan.z) / span;
    float t = tLead - aSpark.x;
    if (w < -0.5 || t <= 0.0 || t >= 1.0) {
      gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
      gl_PointSize = 0.0;
      vAlpha = 0.0;
      vColor = aColor;
      return;
    }
    float inv = 1.0 - t;
    vec3 p = inv * inv * aP0 + 2.0 * inv * t * aP1 + t * t * aP2;
    vec4 mv = modelViewMatrix * vec4(p, 1.0);
    float dist = max(55.0, -mv.z);
    gl_Position = projectionMatrix * mv;

    float env = sin(3.14159265 * t);
    gl_PointSize = clamp(aSize * (uScaleFactor / dist) * (0.72 + 0.42 * env), 4.2, 18.5) * uPixelRatio;
    vColor = aColor;
    vAlpha = pow(env, 0.52) * aSpark.y;
  }
`;

const CASCADE_BEAD_FS = /* glsl */ `
  uniform float uIsDark;
  uniform float uBaseAlpha;
  varying vec3 vColor;
  varying float vAlpha;
  void main() {
    if (vAlpha < 0.02) discard;
    float r = length(gl_PointCoord * 2.0 - 1.0);
    if (r > 1.0) discard;
    if (uIsDark > 0.5) {
      float core = exp(-r * r * 9.0);
      float glow = exp(-r * r * 2.4) * 0.72;
      vec3 col = mix(vColor, vec3(1.0, 0.98, 0.93), core * 0.72);
      float a = clamp((core + glow * 0.75) * vAlpha * uBaseAlpha, 0.0, 0.98);
      if (a < 0.02) discard;
      gl_FragColor = vec4(col, a);
    } else {
      float core = smoothstep(0.50, 0.14, r);
      float aura = exp(-r * r * 2.8) * 0.44;
      vec3 col = vColor;
      float a = clamp((core * 0.95 + aura) * vAlpha * uBaseAlpha, 0.0, 0.96);
      if (a < 0.02) discard;
      gl_FragColor = vec4(col, a);
    }
  }
`;

function srgbColor(hex: number): THREE.Color {
  // All custom ShaderMaterials write sRGB directly without colorspace_fragment chunk.
  return new THREE.Color().setHex(hex, THREE.LinearSRGBColorSpace);
}
function hashJitter(seed: number): number {
  const s = Math.sin(seed * 12.9898) * 43758.5453;
  return (s - Math.floor(s)) * 0.045;
}

function buildCurveSpec(
  a: LeanBloomNode,
  b: LeanBloomNode,
  edge: LeanBloomEdge,
  rel: CurveSpec["rel"],
  seed: number,
  liftBase: number,
): CurveSpec {
  const p0 = new THREE.Vector3(a.x, a.y, a.z);
  const p2 = new THREE.Vector3(b.x, b.y, b.z);
  const archLift = liftBase + Math.min(26, edge.depthSpan * 4.8);
  const p1 = new THREE.Vector3(
    (a.x + b.x) * 0.42,
    (a.y + b.y) * 0.5 + archLift,
    (a.z + b.z) * 0.42,
  );
  const d0 = edge.fromDepthNorm;
  const d1 = Math.max(d0 + 0.095, edge.toDepthNorm);
  return { p0, p1, p2, d0, d1, jitter: hashJitter(seed), rel };
}

function evalQuad(spec: CurveSpec, t: number, out: THREE.Vector3): THREE.Vector3 {
  const inv = 1 - t;
  const a = inv * inv;
  const b = 2 * inv * t;
  const c = t * t;
  return out.set(
    a * spec.p0.x + b * spec.p1.x + c * spec.p2.x,
    a * spec.p0.y + b * spec.p1.y + c * spec.p2.y,
    a * spec.p0.z + b * spec.p1.z + c * spec.p2.z,
  );
}

function buildSilkFlowGeometry(curves: readonly CurveSpec[]): THREE.BufferGeometry {
  const segCount = curves.length * EDGE_SEGMENTS;
  const pos = new Float32Array(segCount * 2 * 3);
  const aT = new Float32Array(segCount * 2);
  const aSpan = new Float32Array(segCount * 2 * 3);
  const tmpA = new THREE.Vector3();
  const tmpB = new THREE.Vector3();
  let vIdx = 0;

  for (const spec of curves) {
    for (let s = 0; s < EDGE_SEGMENTS; s++) {
      const t0 = s / EDGE_SEGMENTS;
      const t1 = (s + 1) / EDGE_SEGMENTS;
      evalQuad(spec, t0, tmpA);
      evalQuad(spec, t1, tmpB);

      const pOff = vIdx * 3;
      pos[pOff] = tmpA.x; pos[pOff + 1] = tmpA.y; pos[pOff + 2] = tmpA.z;
      pos[pOff + 3] = tmpB.x; pos[pOff + 4] = tmpB.y; pos[pOff + 5] = tmpB.z;

      aT[vIdx] = t0;
      aT[vIdx + 1] = t1;

      aSpan[pOff] = spec.d0; aSpan[pOff + 1] = spec.d1; aSpan[pOff + 2] = spec.jitter;
      aSpan[pOff + 3] = spec.d0; aSpan[pOff + 4] = spec.d1; aSpan[pOff + 5] = spec.jitter;

      vIdx += 2;
    }
  }

  const geo = new THREE.BufferGeometry();
  geo.setAttribute("position", new THREE.BufferAttribute(pos, 3));
  geo.setAttribute("aT", new THREE.BufferAttribute(aT, 1));
  geo.setAttribute("aSpan", new THREE.BufferAttribute(aSpan, 3));
  return geo;
}

function buildCascadeBeadGeometry(
  curves: readonly CurveSpec[],
  isDark: boolean,
  isFocused: boolean,
): THREE.BufferGeometry {
  // Two staggered wave slots x three clustered sparks per edge for continuous overlapping volleys
  const perEdge = SPARK_LAGS.length;
  const count = curves.length * perEdge * 2;
  const dummyPos = new Float32Array(count * 3);
  const p0 = new Float32Array(count * 3);
  const p1 = new Float32Array(count * 3);
  const p2 = new Float32Array(count * 3);
  const span = new Float32Array(count * 3);
  const spark = new Float32Array(count * 3);
  const col = new Float32Array(count * 3);
  const size = new Float32Array(count);

  const cRoot = srgbColor(isDark ? 0xf6c873 : 0xb86422);
  const cMid = srgbColor(isDark ? 0x89d9fa : 0x1f5b7d);
  const cCrown = srgbColor(isDark ? 0x73f2ce : 0x156e59);
  const cFocusUp = srgbColor(isDark ? 0x9be2ff : 0x1f5b7d);
  const cFocusDown = srgbColor(isDark ? 0x7df5d4 : 0x156e59);
  const tmpColor = new THREE.Color();

  const baseSz = isFocused ? 2.25 : 1.75;
  let ptr = 0;
  for (const sp of curves) {
    if (isFocused && sp.rel === "up") {
      tmpColor.copy(cFocusUp);
    } else if (isFocused && sp.rel === "down") {
      tmpColor.copy(cFocusDown);
    } else {
      const dm = Math.min(1, Math.max(0, (sp.d0 + sp.d1) * 0.5));
      if (dm < 0.5) {
        tmpColor.copy(cRoot).lerp(cMid, dm * 2);
      } else {
        tmpColor.copy(cMid).lerp(cCrown, (dm - 0.5) * 2);
      }
    }
    for (let waveSlot = 0; waveSlot < 2; waveSlot++) {
      for (let slot = 0; slot < perEdge; slot++) {
        const o3 = ptr * 3;
        p0[o3] = sp.p0.x; p0[o3 + 1] = sp.p0.y; p0[o3 + 2] = sp.p0.z;
        p1[o3] = sp.p1.x; p1[o3 + 1] = sp.p1.y; p1[o3 + 2] = sp.p1.z;
        p2[o3] = sp.p2.x; p2[o3 + 1] = sp.p2.y; p2[o3 + 2] = sp.p2.z;
        span[o3] = sp.d0; span[o3 + 1] = sp.d1; span[o3 + 2] = sp.jitter;
        spark[o3] = SPARK_LAGS[slot]!; spark[o3 + 1] = SPARK_ALPHA_MULS[slot]!; spark[o3 + 2] = waveSlot;
        col[o3] = tmpColor.r; col[o3 + 1] = tmpColor.g; col[o3 + 2] = tmpColor.b;
        size[ptr] = baseSz * SPARK_SIZE_MULS[slot]!;
        ptr += 1;
      }
    }
  }

  const geo = new THREE.BufferGeometry();
  geo.setAttribute("position", new THREE.BufferAttribute(dummyPos, 3));
  geo.setAttribute("aP0", new THREE.BufferAttribute(p0, 3));
  geo.setAttribute("aP1", new THREE.BufferAttribute(p1, 3));
  geo.setAttribute("aP2", new THREE.BufferAttribute(p2, 3));
  geo.setAttribute("aSpan", new THREE.BufferAttribute(span, 3));
  geo.setAttribute("aSpark", new THREE.BufferAttribute(spark, 3));
  geo.setAttribute("aColor", new THREE.BufferAttribute(col, 3));
  geo.setAttribute("aSize", new THREE.BufferAttribute(size, 1));
  return geo;
}

export class LeanBloomSceneController {
  private readonly host: HTMLElement;
  private readonly callbacks: LeanBloomSceneCallbacks;
  private readonly renderer: THREE.WebGLRenderer;
  private readonly scene: THREE.Scene;
  private readonly camera: THREE.PerspectiveCamera;
  private readonly controls: OrbitControls;
  private readonly resizeObserver: ResizeObserver;
  private readonly reducedMotion: boolean;

  private layout: LeanBloomLayout;
  private theme: ThemeMode;
  private colorMode: LeanColorMode;
  private selectedId: string | null = null;
  private hoveredIndex: number | null = null;
  private searchMatchIds: Set<string> | null = null;

  private guideGroup = new THREE.Group();
  private nodePoints: THREE.Points | null = null;
  private nodeMat: THREE.ShaderMaterial | null = null;
  private idleLines: THREE.LineSegments | null = null;
  private idleLineMat: THREE.ShaderMaterial | null = null;
  private upLines: THREE.LineSegments | null = null;
  private upLineMat: THREE.ShaderMaterial | null = null;
  private downLines: THREE.LineSegments | null = null;
  private downLineMat: THREE.ShaderMaterial | null = null;
  private beadPoints: THREE.Points | null = null;
  private beadMat: THREE.ShaderMaterial | null = null;
  private idleBeadGeo: THREE.BufferGeometry | null = null;
  private rippleRing: THREE.LineLoop | null = null;
  private rippleMat: THREE.LineBasicMaterial | null = null;
  private launchRing: THREE.LineLoop | null = null;
  private launchRingMat: THREE.LineBasicMaterial | null = null;

  private idleCurves: CurveSpec[] = [];
  private screenHits: Array<{ index: number; x: number; y: number; r: number }> = [];
  private hitsDirty = true;
  private domRect: DOMRect | null = null;

  private coneCache = new Map<number, DirectionalCone>();
  private focusGeoCache = new Map<number, FocusGeoEntry>();
  private hoverFocusTimer: number | null = null;
  private appliedFocusIdx: number | null | undefined = undefined;

  private rafId = 0;
  private disposed = false;
  private suspended = false;
  private hiddenAt = 0;
  private startTs = performance.now();
  private lastRenderTs = 0;
  private lastActiveTs = performance.now();
  private lastTickTs = 0;
  private reveal = 1;
  private isDragging = false;
  private pointerDownPos = { x: 0, y: 0 };
  private pointerMoved = false;
  private lastCamKey = "";

  private fly: {
    startTs: number;
    duration: number;
    fromPos: THREE.Vector3;
    toPos: THREE.Vector3;
    fromTarget: THREE.Vector3;
    toTarget: THREE.Vector3;
  } | null = null;

  private tmpProj = new THREE.Vector3();
  private tmpOffset = new THREE.Vector3();

  constructor(
    host: HTMLElement,
    initialLayout: LeanBloomLayout,
    initialTheme: ThemeMode,
    initialColorMode: LeanColorMode,
    callbacks: LeanBloomSceneCallbacks,
  ) {
    this.host = host;
    this.layout = initialLayout;
    this.theme = initialTheme;
    this.colorMode = initialColorMode;
    this.callbacks = callbacks;
    this.reducedMotion = prefersReducedMotion();
    this.reveal = this.reducedMotion ? 1 : 0;

    try {
      this.renderer = new THREE.WebGLRenderer({
        antialias: true,
        alpha: false,
        powerPreference: "default",
      });
    } catch (err) {
      const msg = err instanceof Error ? err.message : "WebGL 初始化失败";
      callbacks.onWebglError(msg);
      throw err;
    }

    const dpr = Math.min(window.devicePixelRatio || 1, 1.5);
    this.renderer.setPixelRatio(dpr);
    this.renderer.setSize(host.clientWidth || 800, host.clientHeight || 600);
    this.renderer.domElement.className = "lean-bloom-canvas";
    this.renderer.domElement.setAttribute("aria-label", "Lean 3D 依赖拓扑图");
    host.appendChild(this.renderer.domElement);

    this.scene = new THREE.Scene();
    const bgHex = REALM_BG[initialTheme];
    this.scene.background = new THREE.Color(bgHex);
    this.scene.fog = new THREE.FogExp2(bgHex, initialTheme === "dark" ? 0.00105 : 0.00095);

    const w = host.clientWidth || 800;
    const h = host.clientHeight || 600;
    this.camera = new THREE.PerspectiveCamera(44, w / Math.max(1, h), 4, 2400);
    this.controls = new OrbitControls(this.camera, this.renderer.domElement);
    this.controls.enableDamping = true;
    this.controls.dampingFactor = 0.068;
    this.controls.rotateSpeed = 0.62;
    this.controls.zoomSpeed = 0.85;
    this.controls.panSpeed = 0.72;
    this.controls.maxPolarAngle = Math.PI * 0.82;
    this.controls.minPolarAngle = Math.PI * 0.08;
    this.controls.addEventListener("start", () => {
      this.fly = null;
      this.isDragging = true;
      this.markActive();
    });
    this.controls.addEventListener("change", () => {
      this.markActive();
    });
    this.controls.addEventListener("end", () => {
      this.isDragging = false;
      this.markActive();
    });

    this.scene.add(this.guideGroup);
    this.initRippleRing();
    this.initPersistentFocusObjects();
    this.rebuildGeometry();
    this.placeCameraImmediate();

    const dom = this.renderer.domElement;
    dom.addEventListener("pointerenter", this.onPointerEnter);
    dom.addEventListener("pointerdown", this.onPointerDown);
    dom.addEventListener("pointermove", this.onPointerMove);
    dom.addEventListener("pointerup", this.onPointerUp);
    dom.addEventListener("pointerleave", this.onPointerLeave);

    this.resizeObserver = new ResizeObserver(() => this.resize());
    this.resizeObserver.observe(host);

    document.addEventListener("visibilitychange", this.onVisibilityChange);
    this.syncLoopState();
  }

  private markActive() {
    this.lastActiveTs = performance.now();
  }

  private syncLoopState() {
    if (this.disposed) return;
    if (document.hidden || this.suspended) {
      if (this.rafId) {
        cancelAnimationFrame(this.rafId);
        this.rafId = 0;
      }
      if (this.hiddenAt === 0) {
        this.hiddenAt = performance.now();
      }
    } else if (!this.rafId) {
      if (this.hiddenAt > 0) {
        const pausedMs = Math.max(0, performance.now() - this.hiddenAt);
        this.startTs += pausedMs;
        if (this.fly) this.fly.startTs += pausedMs;
        this.hiddenAt = 0;
      }
      this.lastTickTs = 0;
      this.lastActiveTs = performance.now();
      this.rafId = requestAnimationFrame(this.tick);
    }
  }

  public setSuspended(next: boolean) {
    if (this.suspended === next) return;
    this.suspended = next;
    this.syncLoopState();
  }

  private onVisibilityChange = () => {
    this.syncLoopState();
  };

  private initPersistentFocusObjects() {
    const isDark = this.theme === "dark";
    this.upLineMat = this.createSilkMaterial(
      isDark ? 0x6f98b8 : 0x4a6b82,
      isDark ? 0xd0e6f8 : 0x2a4f69,
      isDark ? 0.36 : 0.34,
      isDark ? 0.62 : 0.56,
    );
    this.upLines = new THREE.LineSegments(new THREE.BufferGeometry(), this.upLineMat);
    this.upLines.visible = false;
    this.upLines.renderOrder = 2;
    this.scene.add(this.upLines);

    this.downLineMat = this.createSilkMaterial(
      isDark ? 0x4a9e8b : 0x2f7d6d,
      isDark ? 0xa5ecd9 : 0x1a6354,
      isDark ? 0.40 : 0.38,
      isDark ? 0.64 : 0.58,
    );
    this.downLines = new THREE.LineSegments(new THREE.BufferGeometry(), this.downLineMat);
    this.downLines.visible = false;
    this.downLines.renderOrder = 3;
    this.scene.add(this.downLines);

    this.beadMat = new THREE.ShaderMaterial({
      vertexShader: CASCADE_BEAD_VS,
      fragmentShader: CASCADE_BEAD_FS,
      uniforms: {
        uWave1: { value: -1 },
        uWave2: { value: -1 },
        uPixelRatio: { value: this.renderer.getPixelRatio() },
        uScaleFactor: { value: 2600 },
        uIsDark: { value: isDark ? 1 : 0 },
        uBaseAlpha: { value: isDark ? 0.92 : 0.86 },
      },
      transparent: true,
      depthWrite: false,
      blending: isDark ? THREE.AdditiveBlending : THREE.NormalBlending,
    });
    this.beadPoints = new THREE.Points(new THREE.BufferGeometry(), this.beadMat);
    this.beadPoints.frustumCulled = false;
    this.beadPoints.visible = false;
    this.beadPoints.renderOrder = 5;
    this.scene.add(this.beadPoints);
  }

  private clearFocusGeoCache() {
    const activeUp = this.upLines?.geometry ?? null;
    const activeDown = this.downLines?.geometry ?? null;
    const activeBead = this.beadPoints?.geometry ?? null;
    const toDispose = new Set<THREE.BufferGeometry>();
    for (const entry of this.focusGeoCache.values()) {
      if (entry.upGeo) toDispose.add(entry.upGeo);
      if (entry.downGeo) toDispose.add(entry.downGeo);
      if (entry.beadGeo) toDispose.add(entry.beadGeo);
    }
    this.focusGeoCache.clear();
    if (this.upLines && activeUp && toDispose.has(activeUp)) {
      this.upLines.geometry = new THREE.BufferGeometry();
      this.upLines.visible = false;
    }
    if (this.downLines && activeDown && toDispose.has(activeDown)) {
      this.downLines.geometry = new THREE.BufferGeometry();
      this.downLines.visible = false;
    }
    if (this.beadPoints && activeBead && toDispose.has(activeBead)) {
      this.beadPoints.geometry = new THREE.BufferGeometry();
      this.beadPoints.visible = false;
    }
    for (const g of toDispose) g.dispose();
    this.appliedFocusIdx = undefined;
  }

  private clearHoverFocusTimer() {
    if (this.hoverFocusTimer !== null) {
      window.clearTimeout(this.hoverFocusTimer);
      this.hoverFocusTimer = null;
    }
  }

  private getCone(focusIdx: number): DirectionalCone {
    const cached = this.coneCache.get(focusIdx);
    if (cached) {
      this.coneCache.delete(focusIdx);
      this.coneCache.set(focusIdx, cached);
      return cached;
    }
    const cone = computeDirectionalCone(this.layout.edges, focusIdx, this.layout);
    this.coneCache.set(focusIdx, cone);
    if (this.coneCache.size > MAX_CONE_CACHE) {
      const oldest = this.coneCache.keys().next().value;
      if (oldest !== undefined) this.coneCache.delete(oldest);
    }
    return cone;
  }

  private putFocusGeoCache(focusIdx: number, entry: FocusGeoEntry) {
    this.focusGeoCache.delete(focusIdx);
    this.focusGeoCache.set(focusIdx, entry);
    while (this.focusGeoCache.size > MAX_FOCUS_GEO_CACHE) {
      let evictKey: number | undefined;
      const curUp = this.upLines?.geometry;
      const curDown = this.downLines?.geometry;
      const curBead = this.beadPoints?.geometry;
      for (const [k, v] of this.focusGeoCache) {
        if (k === focusIdx) continue;
        if (
          (v.upGeo && v.upGeo === curUp) ||
          (v.downGeo && v.downGeo === curDown) ||
          (v.beadGeo && v.beadGeo === curBead)
        ) {
          continue;
        }
        evictKey = k;
        break;
      }
      if (evictKey === undefined) break;
      const evicted = this.focusGeoCache.get(evictKey);
      this.focusGeoCache.delete(evictKey);
      evicted?.upGeo?.dispose();
      evicted?.downGeo?.dispose();
      evicted?.beadGeo?.dispose();
    }
  }

  private initRippleRing() {
    const segs = 48;
    const pts: number[] = [];
    for (let i = 0; i < segs; i++) {
      const a = (i / segs) * Math.PI * 2;
      pts.push(Math.cos(a), 0, Math.sin(a));
    }
    const geo = new THREE.BufferGeometry();
    geo.setAttribute("position", new THREE.Float32BufferAttribute(pts, 3));
    this.rippleMat = new THREE.LineBasicMaterial({
      color: this.theme === "dark" ? 0xeef1f5 : 0x1d232b,
      transparent: true,
      opacity: 0.48,
      depthWrite: false,
    });
    this.rippleRing = new THREE.LineLoop(geo, this.rippleMat);
    this.rippleRing.visible = false;
    this.rippleRing.renderOrder = 4;
    this.scene.add(this.rippleRing);

    const launchSegs = 96;
    const launchPts: number[] = [];
    for (let i = 0; i < launchSegs; i++) {
      const a = (i / launchSegs) * Math.PI * 2;
      launchPts.push(Math.cos(a), 0, Math.sin(a));
    }
    const launchGeo = new THREE.BufferGeometry();
    launchGeo.setAttribute("position", new THREE.Float32BufferAttribute(launchPts, 3));
    this.launchRingMat = new THREE.LineBasicMaterial({
      color: this.theme === "dark" ? 0xdfa55b : 0xa6632a,
      transparent: true,
      opacity: 0,
      depthWrite: false,
    });
    this.launchRing = new THREE.LineLoop(launchGeo, this.launchRingMat);
    this.launchRing.visible = false;
    this.launchRing.renderOrder = 3;
    this.scene.add(this.launchRing);
  }

  private disposeObj(obj: THREE.Object3D | null) {
    if (!obj) return;
    this.scene.remove(obj);
    obj.traverse(child => {
      if ((child as THREE.Mesh).geometry) (child as THREE.Mesh).geometry.dispose();
      const mat = (child as THREE.Mesh).material;
      if (Array.isArray(mat)) mat.forEach(m => m.dispose());
      else if (mat) mat.dispose();
    });
  }

  private clearGroup(group: THREE.Group) {
    while (group.children.length > 0) {
      const child = group.children[0]!;
      group.remove(child);
      if ((child as THREE.Mesh).geometry) (child as THREE.Mesh).geometry.dispose();
      const mat = (child as THREE.Mesh).material;
      if (Array.isArray(mat)) mat.forEach(m => m.dispose());
      else if (mat) mat.dispose();
    }
  }

  private rebuildGuides() {
    this.clearGroup(this.guideGroup);
    const { outerRadius, minY, maxY, sectors } = this.layout;
    const baseY = minY - 4;
    const guideColor = this.theme === "dark" ? 0xeef1f5 : 0x1d232b;

    [0.36, 0.70, 1.0].forEach((f, idx) => {
      const r = outerRadius * f;
      const segs = 96;
      const pts: number[] = [];
      for (let i = 0; i < segs; i++) {
        const a = (i / segs) * Math.PI * 2;
        pts.push(Math.cos(a) * r, baseY, Math.sin(a) * r);
      }
      const geo = new THREE.BufferGeometry();
      geo.setAttribute("position", new THREE.Float32BufferAttribute(pts, 3));
      const mat = new THREE.LineBasicMaterial({
        color: guideColor,
        transparent: true,
        opacity: idx === 1 ? 0.085 : 0.055,
        depthWrite: false,
      });
      this.guideGroup.add(new THREE.LineLoop(geo, mat));
    });

    const segPos: number[] = [];
    if (sectors.length > 1) {
      for (const s of sectors) {
        const a = s.startAngle - 0.02;
        const rIn = outerRadius * 0.22;
        const rOut = outerRadius * 1.04;
        segPos.push(Math.cos(a) * rIn, baseY, Math.sin(a) * rIn);
        segPos.push(Math.cos(a) * rOut, baseY, Math.sin(a) * rOut);
      }
    }
    segPos.push(0, baseY, 0, 0, maxY + 10, 0);
    const divGeo = new THREE.BufferGeometry();
    divGeo.setAttribute("position", new THREE.Float32BufferAttribute(segPos, 3));
    const divMat = new THREE.LineBasicMaterial({
      color: guideColor,
      transparent: true,
      opacity: this.theme === "dark" ? 0.075 : 0.065,
      depthWrite: false,
    });
    this.guideGroup.add(new THREE.LineSegments(divGeo, divMat));

    if (this.launchRing && this.launchRingMat) {
      this.launchRing.position.set(0, baseY, 0);
      this.launchRingMat.color.setHex(this.theme === "dark" ? 0xdfa55b : 0xa6632a);
    }
  }

  private createSilkMaterial(
    baseHex: number,
    pulseHex: number,
    baseAlpha: number,
    pulseAlpha: number,
  ): THREE.ShaderMaterial {
    return new THREE.ShaderMaterial({
      vertexShader: SILK_FLOW_VS,
      fragmentShader: SILK_FLOW_FS,
      uniforms: {
        uWave1: { value: -1 },
        uWave2: { value: -1 },
        uBaseAlpha: { value: baseAlpha },
        uPulseAlpha: { value: pulseAlpha },
        uReducedMotion: { value: this.reducedMotion ? 1 : 0 },
        uBaseColor: { value: srgbColor(baseHex) },
        uPulseColor: { value: srgbColor(pulseHex) },
      },
      transparent: true,
      depthWrite: false,
      blending: THREE.NormalBlending,
    });
  }

  private rebuildGeometry() {
    this.disposeObj(this.nodePoints);
    this.nodePoints = null;
    this.nodeMat = null;
    this.disposeObj(this.idleLines);
    this.idleLines = null;
    this.idleLineMat = null;

    this.rebuildGuides();

    const { nodes, edges, outerRadius } = this.layout;
    this.controls.minDistance = Math.max(44, outerRadius * 0.36);
    this.controls.maxDistance = Math.max(520, outerRadius * 4.4);

    if (nodes.length === 0) {
      this.rebuildFocusGeometry();
      return;
    }

    const pos = new Float32Array(nodes.length * 3);
    const col = new Float32Array(nodes.length * 3);
    const size = new Float32Array(nodes.length);
    const alpha = new Float32Array(nodes.length);
    const depthNorm = new Float32Array(nodes.length);
    const emphasis = new Float32Array(nodes.length);
    const isolated = new Float32Array(nodes.length);

    for (let i = 0; i < nodes.length; i++) {
      const nd = nodes[i]!;
      pos[i * 3] = nd.x;
      pos[i * 3 + 1] = nd.y;
      pos[i * 3 + 2] = nd.z;
      depthNorm[i] = nd.depthNorm;
      isolated[i] = nd.isolated ? 1 : 0;
    }

    const geo = new THREE.BufferGeometry();
    geo.setAttribute("position", new THREE.BufferAttribute(pos, 3));
    geo.setAttribute("aColor", new THREE.BufferAttribute(col, 3));
    geo.setAttribute("aSize", new THREE.BufferAttribute(size, 1));
    geo.setAttribute("aAlpha", new THREE.BufferAttribute(alpha, 1));
    geo.setAttribute("aDepthNorm", new THREE.BufferAttribute(depthNorm, 1));
    geo.setAttribute("aEmphasis", new THREE.BufferAttribute(emphasis, 1));
    geo.setAttribute("aIsolated", new THREE.BufferAttribute(isolated, 1));

    const isDark = this.theme === "dark";
    this.nodeMat = new THREE.ShaderMaterial({
      vertexShader: POINT_VS,
      fragmentShader: POINT_FS,
      uniforms: {
        uPixelRatio: { value: this.renderer.getPixelRatio() },
        uReveal: { value: this.reveal },
        uScaleFactor: { value: this.pointScaleFactor() },
        uIsDark: { value: isDark ? 1 : 0 },
        uWave1: { value: -1 },
        uWave2: { value: -1 },
      },
      transparent: true,
      depthWrite: false,
      blending: THREE.NormalBlending,
    });

    this.nodePoints = new THREE.Points(geo, this.nodeMat);
    this.nodePoints.renderOrder = 6;
    this.scene.add(this.nodePoints);

    // Build GPU traveling-wave backbone silk filaments
    this.idleCurves = edges
      .filter(e => e.backbone)
      .map((e, i) => buildCurveSpec(nodes[e.fromIndex]!, nodes[e.toIndex]!, e, "idle", i + 1, 5));

    const idleGeo = buildSilkFlowGeometry(this.idleCurves);
    this.idleLineMat = this.createSilkMaterial(
      isDark ? 0x8ea9c2 : 0x455b6e,
      isDark ? 0xbce8ff : 0x1d5b7a,
      this.idleBaseAlpha(),
      this.idlePulseAlpha(),
    );
    this.idleLines = new THREE.LineSegments(idleGeo, this.idleLineMat);
    this.idleLines.renderOrder = 1;
    this.scene.add(this.idleLines);

    this.idleBeadGeo?.dispose();
    this.idleBeadGeo =
      !this.reducedMotion && this.idleCurves.length > 0
        ? buildCascadeBeadGeometry(this.idleCurves, isDark, false)
        : null;

    this.clearFocusGeoCache();
    this.coneCache.clear();
    const cone = this.activeFocusCone();
    this.refreshNodeAttributes(cone);
    this.rebuildFocusGeometry(cone, true);
  }

  private activeFocusCone(): DirectionalCone | null {
    const focusIdx = this.activeFocusIndex();
    return focusIdx !== null ? this.getCone(focusIdx) : null;
  }

  private syncFocusThemeUniforms() {
    const isDark = this.theme === "dark";
    if (this.upLineMat) {
      this.upLineMat.uniforms.uBaseColor.value.setHex(isDark ? 0x6f98b8 : 0x4a6b82, THREE.LinearSRGBColorSpace);
      this.upLineMat.uniforms.uPulseColor.value.setHex(isDark ? 0xd0e6f8 : 0x2a4f69, THREE.LinearSRGBColorSpace);
      this.upLineMat.uniforms.uBaseAlpha.value = isDark ? 0.36 : 0.34;
      this.upLineMat.uniforms.uPulseAlpha.value = isDark ? 0.62 : 0.56;
    }
    if (this.downLineMat) {
      this.downLineMat.uniforms.uBaseColor.value.setHex(isDark ? 0x4a9e8b : 0x2f7d6d, THREE.LinearSRGBColorSpace);
      this.downLineMat.uniforms.uPulseColor.value.setHex(isDark ? 0xa5ecd9 : 0x1a6354, THREE.LinearSRGBColorSpace);
      this.downLineMat.uniforms.uBaseAlpha.value = isDark ? 0.40 : 0.38;
      this.downLineMat.uniforms.uPulseAlpha.value = isDark ? 0.64 : 0.58;
    }
    if (this.beadMat) {
      this.beadMat.uniforms.uIsDark.value = isDark ? 1 : 0;
      const nextBlending = isDark ? THREE.AdditiveBlending : THREE.NormalBlending;
      if (this.beadMat.blending !== nextBlending) {
        this.beadMat.blending = nextBlending;
        this.beadMat.needsUpdate = true;
      }
    }
  }

  private pointScaleFactor(): number {
    const n = this.layout.nodes.length;
    return n > 700 ? 2550 : n > 280 ? 2950 : 3500;
  }

  private idleBaseAlpha(): number {
    const n = this.layout.nodes.length;
    const hasFocus = this.selectedId !== null || this.hoveredIndex !== null;
    if (hasFocus) return this.theme === "dark" ? 0.025 : 0.028;
    if (n > 500) return this.theme === "dark" ? 0.068 : 0.054;
    if (n > 180) return this.theme === "dark" ? 0.095 : 0.082;
    return this.theme === "dark" ? 0.13 : 0.11;
  }

  private idlePulseAlpha(): number {
    const hasFocus = this.selectedId !== null || this.hoveredIndex !== null;
    if (hasFocus) return 0.032;
    return this.theme === "dark" ? 0.72 : 0.56;
  }

  private activeFocusIndex(): number | null {
    if (this.hoveredIndex !== null) return this.hoveredIndex;
    if (this.selectedId !== null) {
      const idx = this.layout.nodeIndexById.get(this.selectedId);
      if (idx !== undefined) return idx;
    }
    return null;
  }

  private refreshNodeAttributes(coneInput?: DirectionalCone | null) {
    if (!this.nodePoints) return;
    const geo = this.nodePoints.geometry;
    const colAttr = geo.getAttribute("aColor") as THREE.BufferAttribute;
    const sizeAttr = geo.getAttribute("aSize") as THREE.BufferAttribute;
    const alphaAttr = geo.getAttribute("aAlpha") as THREE.BufferAttribute;
    const emphAttr = geo.getAttribute("aEmphasis") as THREE.BufferAttribute;

    const { nodes } = this.layout;
    const dense = nodes.length > 320;
    const focusIdx = this.activeFocusIndex();
    const cone = coneInput !== undefined ? coneInput : focusIdx !== null ? this.getCone(focusIdx) : null;
    const searchSet = this.searchMatchIds;

    for (let i = 0; i < nodes.length; i++) {
      const nd = nodes[i]!;
      const [r, g, b] = resolveLeanNodeRgb(nd, this.colorMode, this.theme);
      colAttr.setXYZ(i, r, g, b);

      const isFocus = focusIdx === i;
      const inCone = !cone || isFocus || cone.upstreamNodes.has(i) || cone.downstreamNodes.has(i);
      const inSearch = !searchSet || searchSet.has(nd.id);
      const isHub = nd.hubScore > 0.84;

      const baseSize = dense ? 1.2 : 1.65;
      sizeAttr.setX(i, baseSize + nd.sizeWeight * (dense ? 1.75 : 2.15) + (isFocus ? 1.65 : 0));

      let a = nd.isolated ? 0.44 : 0.90;
      if (searchSet) {
        a = inSearch ? 0.96 : 0.14;
      }
      if (focusIdx !== null) {
        a = isFocus ? 1 : inCone ? Math.min(0.96, a * 1.05) : 0.12;
      }
      alphaAttr.setX(i, a);
      emphAttr.setX(i, isFocus ? 2 : isHub && inCone && inSearch ? 1 : 0);
    }

    colAttr.needsUpdate = true;
    sizeAttr.needsUpdate = true;
    alphaAttr.needsUpdate = true;
    emphAttr.needsUpdate = true;

    if (this.idleLineMat) {
      const isDark = this.theme === "dark";
      this.idleLineMat.uniforms.uBaseColor.value.setHex(isDark ? 0x8ea9c2 : 0x455b6e, THREE.LinearSRGBColorSpace);
      this.idleLineMat.uniforms.uPulseColor.value.setHex(isDark ? 0xbce8ff : 0x1d5b7a, THREE.LinearSRGBColorSpace);
      this.idleLineMat.uniforms.uBaseAlpha.value = this.idleBaseAlpha();
      this.idleLineMat.uniforms.uPulseAlpha.value = this.idlePulseAlpha();
    }
    if (this.nodeMat) {
      this.nodeMat.uniforms.uIsDark.value = this.theme === "dark" ? 1 : 0;
      this.nodeMat.uniforms.uScaleFactor.value = this.pointScaleFactor();
    }
  }

  private rebuildFocusGeometry(coneInput?: DirectionalCone | null, force = false) {
    const { nodes } = this.layout;
    const focusIdx = this.activeFocusIndex();
    const isDark = this.theme === "dark";

    if (!force && this.appliedFocusIdx === focusIdx) return;
    this.appliedFocusIdx = focusIdx;

    if (focusIdx !== null) {
      let entry = this.focusGeoCache.get(focusIdx);
      if (entry) {
        this.focusGeoCache.delete(focusIdx);
        this.focusGeoCache.set(focusIdx, entry);
      } else {
        const cone = coneInput ?? this.getCone(focusIdx);
        const capEdges = (list: LeanBloomEdge[], anchor: number, limit: number): LeanBloomEdge[] => {
          if (list.length <= limit) return list;
          const direct = list.filter(e => e.fromIndex === anchor || e.toIndex === anchor);
          const rest = list.filter(e => e.fromIndex !== anchor && e.toIndex !== anchor).sort((a, b) => b.weight - a.weight);
          return [...direct, ...rest].slice(0, limit);
        };
        const upChosen = capEdges(cone.upstreamEdges, focusIdx, 140);
        const downChosen = capEdges(cone.downstreamEdges, focusIdx, 120);
        const upCurves = upChosen.map((e, i) => buildCurveSpec(nodes[e.fromIndex]!, nodes[e.toIndex]!, e, "up", i + 11, 7));
        const downCurves = downChosen.map((e, i) => buildCurveSpec(nodes[e.fromIndex]!, nodes[e.toIndex]!, e, "down", i + 111, 7));
        const beadCurves = [...upCurves, ...downCurves];
        entry = {
          upGeo: upCurves.length > 0 ? buildSilkFlowGeometry(upCurves) : null,
          downGeo: downCurves.length > 0 ? buildSilkFlowGeometry(downCurves) : null,
          beadGeo: !this.reducedMotion && beadCurves.length > 0 ? buildCascadeBeadGeometry(beadCurves, isDark, true) : null,
        };
        this.putFocusGeoCache(focusIdx, entry);
      }

      if (this.upLines) {
        if (entry.upGeo) {
          this.upLines.geometry = entry.upGeo;
          this.upLines.visible = true;
        } else {
          this.upLines.visible = false;
        }
      }
      if (this.downLines) {
        if (entry.downGeo) {
          this.downLines.geometry = entry.downGeo;
          this.downLines.visible = true;
        } else {
          this.downLines.visible = false;
        }
      }
      if (this.beadPoints && this.beadMat) {
        if (entry.beadGeo && !this.reducedMotion) {
          this.beadPoints.geometry = entry.beadGeo;
          this.beadMat.uniforms.uScaleFactor.value = 2850;
          this.beadMat.uniforms.uBaseAlpha.value = isDark ? 0.96 : 0.92;
          this.beadPoints.visible = true;
        } else {
          this.beadPoints.visible = false;
        }
      }
    } else {
      if (this.upLines) this.upLines.visible = false;
      if (this.downLines) this.downLines.visible = false;
      if (this.beadPoints && this.beadMat) {
        if (this.idleBeadGeo && !this.reducedMotion) {
          this.beadPoints.geometry = this.idleBeadGeo;
          this.beadMat.uniforms.uScaleFactor.value = 2600;
          this.beadMat.uniforms.uBaseAlpha.value = isDark ? 0.92 : 0.86;
          this.beadPoints.visible = true;
        } else {
          this.beadPoints.visible = false;
        }
      }
    }

    if (this.rippleRing && this.rippleMat) {
      if (focusIdx !== null && nodes[focusIdx]) {
        const nd = nodes[focusIdx]!;
        this.rippleRing.position.set(nd.x, nd.y, nd.z);
        this.rippleRing.visible = true;
        this.rippleMat.color.setHex(isDark ? 0xeef1f5 : 0x1d232b);
      } else {
        this.rippleRing.visible = false;
      }
    }
  }

  private scheduleFocusUpdate(immediate: boolean) {
    this.clearHoverFocusTimer();
    const focusIdx = this.activeFocusIndex();
    const cone = focusIdx !== null ? this.getCone(focusIdx) : null;
    this.refreshNodeAttributes(cone);
    if (immediate || focusIdx === null || this.focusGeoCache.has(focusIdx)) {
      this.rebuildFocusGeometry(cone);
      return;
    }
    this.hoverFocusTimer = window.setTimeout(() => {
      this.hoverFocusTimer = null;
      if (this.disposed) return;
      const curFocus = this.activeFocusIndex();
      this.rebuildFocusGeometry(curFocus !== null ? this.getCone(curFocus) : null);
    }, HOVER_FOCUS_DEBOUNCE_MS);
  }

  public exportView(): LeanCameraPose {
    return {
      pos: [this.camera.position.x, this.camera.position.y, this.camera.position.z],
      target: [this.controls.target.x, this.controls.target.y, this.controls.target.z],
    };
  }

  public restoreView(pose: LeanCameraPose) {
    this.fly = null;
    this.camera.position.set(pose.pos[0], pose.pos[1], pose.pos[2]);
    this.controls.target.set(pose.target[0], pose.target[1], pose.target[2]);
    this.controls.update();
    this.reveal = 1;
    if (this.nodeMat) this.nodeMat.uniforms.uReveal.value = 1;
    this.lastCamKey = "";
    this.hitsDirty = true;
    this.markActive();
  }

  public requestOverlaySync() {
    if (this.disposed) return;
    this.lastCamKey = "";
    this.projectOverlays();
  }

  private defaultCameraPose(): { pos: THREE.Vector3; target: THREE.Vector3 } {
    const r = this.layout.outerRadius;
    const midY = (this.layout.minY + this.layout.maxY) * 0.42;
    const portrait = (this.host.clientWidth || 800) < (this.host.clientHeight || 600);
    const dist = r * (portrait ? 3.55 : 2.82);
    const elev = 0.64;
    return {
      pos: new THREE.Vector3(
        Math.sin(0.52) * Math.cos(elev) * dist,
        midY + Math.sin(elev) * dist,
        Math.cos(0.52) * Math.cos(elev) * dist,
      ),
      // Lift the projected dome and launch ring cleanly above the bottom telemetry dock
      target: new THREE.Vector3(0, midY - r * 0.16, 0),
    };
  }

  private placeCameraImmediate() {
    const pose = this.defaultCameraPose();
    this.camera.position.copy(pose.pos);
    this.controls.target.copy(pose.target);
    this.controls.update();
  }

  public resetCamera() {
    this.markActive();
    const pose = this.defaultCameraPose();
    if (this.reducedMotion) {
      this.fly = null;
      this.placeCameraImmediate();
      return;
    }
    this.fly = {
      startTs: performance.now(),
      duration: 620,
      fromPos: this.camera.position.clone(),
      toPos: pose.pos,
      fromTarget: this.controls.target.clone(),
      toTarget: pose.target,
    };
  }

  public focusModule(modId: string, inspectorOpen = true) {
    this.markActive();
    const idx = this.layout.nodeIndexById.get(modId);
    if (idx === undefined) return;
    const nd = this.layout.nodes[idx]!;
    const dist = Math.max(92, this.layout.outerRadius * 0.94);
    const dir = this.camera.position.clone().sub(this.controls.target).normalize();
    if (dir.lengthSq() < 0.01) dir.set(0.5, 0.5, 0.7).normalize();
    const target = new THREE.Vector3(nd.x, nd.y, nd.z);
    if (inspectorOpen && (this.host.clientWidth || 800) >= 768) {
      const right = new THREE.Vector3().crossVectors(new THREE.Vector3(0, 1, 0), dir).normalize();
      target.addScaledVector(right, dist * 0.16);
    }
    const toPos = target.clone().addScaledVector(dir, dist);
    if (this.reducedMotion) {
      this.fly = null;
      this.camera.position.copy(toPos);
      this.controls.target.copy(target);
      this.controls.update();
      return;
    }
    this.fly = {
      startTs: performance.now(),
      duration: 680,
      fromPos: this.camera.position.clone(),
      toPos,
      fromTarget: this.controls.target.clone(),
      toTarget: target,
    };
  }

  public setLayout(next: LeanBloomLayout) {
    if (this.layout === next) return;
    this.clearHoverFocusTimer();
    this.layout = next;
    this.fly = null;
    if (this.selectedId && !next.nodeIndexById.has(this.selectedId)) {
      this.selectedId = null;
    }
    if (this.hoveredIndex !== null) {
      this.hoveredIndex = null;
      this.callbacks.onHoverChange(null);
    }
    this.startTs = performance.now();
    this.reveal = this.reducedMotion ? 1 : 0;
    this.lastCamKey = "";
    this.hitsDirty = true;
    this.markActive();
    this.rebuildGeometry();
    this.placeCameraImmediate();
  }

  public setTheme(next: ThemeMode) {
    if (this.theme === next) return;
    this.theme = next;
    const isDark = next === "dark";
    const bgHex = REALM_BG[next];
    this.scene.background = new THREE.Color(bgHex);
    if (this.scene.fog instanceof THREE.FogExp2) {
      this.scene.fog.color.setHex(bgHex);
      this.scene.fog.density = isDark ? 0.00105 : 0.00095;
    }
    this.markActive();
    this.rebuildGuides();
    this.syncFocusThemeUniforms();
    this.clearFocusGeoCache();
    this.idleBeadGeo?.dispose();
    this.idleBeadGeo =
      !this.reducedMotion && this.idleCurves.length > 0
        ? buildCascadeBeadGeometry(this.idleCurves, isDark, false)
        : null;
    const cone = this.activeFocusCone();
    this.refreshNodeAttributes(cone);
    this.rebuildFocusGeometry(cone, true);
  }

  public setColorMode(next: LeanColorMode) {
    if (this.colorMode === next) return;
    this.colorMode = next;
    this.markActive();
    this.refreshNodeAttributes();
  }

  public setSelectedId(id: string | null) {
    if (this.selectedId === id) return;
    this.selectedId = id;
    this.markActive();
    this.scheduleFocusUpdate(true);
  }

  public setSearchMatchIds(ids: Set<string> | null) {
    this.searchMatchIds = ids;
    this.markActive();
    this.refreshNodeAttributes();
  }

  public resize() {
    if (this.disposed) return;
    const w = this.host.clientWidth || 800;
    const h = this.host.clientHeight || 600;
    const dpr = Math.min(window.devicePixelRatio || 1, 1.5);
    this.camera.aspect = w / Math.max(1, h);
    this.camera.updateProjectionMatrix();
    this.renderer.setPixelRatio(dpr);
    this.renderer.setSize(w, h);
    if (this.nodeMat) this.nodeMat.uniforms.uPixelRatio.value = dpr;
    if (this.beadMat) this.beadMat.uniforms.uPixelRatio.value = dpr;
    this.domRect = this.renderer.domElement.getBoundingClientRect();
    this.lastCamKey = "";
    this.hitsDirty = true;
    this.markActive();
  }

  private ensureScreenHits() {
    if (!this.hitsDirty) return;
    this.hitsDirty = false;
    const w = this.host.clientWidth || 800;
    const h = this.host.clientHeight || 600;
    const nodes = this.layout.nodes;
    this.screenHits.length = 0;
    const hitDense = nodes.length > 400;
    for (let i = 0; i < nodes.length; i++) {
      const nd = nodes[i]!;
      this.tmpProj.set(nd.x, nd.y, nd.z).project(this.camera);
      if (this.tmpProj.z < -1 || this.tmpProj.z > 1) continue;
      const sx = (this.tmpProj.x * 0.5 + 0.5) * w;
      const sy = (0.5 - this.tmpProj.y * 0.5) * h;
      if (sx < -24 || sx > w + 24 || sy < -24 || sy > h + 24) continue;
      this.screenHits.push({
        index: i,
        x: sx,
        y: sy,
        r: hitDense ? 8 + nd.sizeWeight * 6 : 11 + nd.sizeWeight * 7,
      });
    }
  }

  private pickAt(clientX: number, clientY: number): { index: number; x: number; y: number } | null {
    this.ensureScreenHits();
    const rect = this.domRect ?? (this.domRect = this.renderer.domElement.getBoundingClientRect());
    const mx = clientX - rect.left;
    const my = clientY - rect.top;
    let best: { index: number; x: number; y: number; dist: number } | null = null;
    for (const hit of this.screenHits) {
      const d = Math.hypot(mx - hit.x, my - hit.y);
      if (d <= hit.r && (!best || d < best.dist)) {
        best = { index: hit.index, x: hit.x, y: hit.y, dist: d };
      }
    }
    return best ? { index: best.index, x: best.x, y: best.y } : null;
  }

  private onPointerEnter = () => {
    this.domRect = this.renderer.domElement.getBoundingClientRect();
  };

  private onPointerDown = (e: PointerEvent) => {
    this.markActive();
    this.domRect = this.renderer.domElement.getBoundingClientRect();
    this.pointerDownPos = { x: e.clientX, y: e.clientY };
    this.pointerMoved = false;
  };

  private onPointerMove = (e: PointerEvent) => {
    this.markActive();
    if (Math.hypot(e.clientX - this.pointerDownPos.x, e.clientY - this.pointerDownPos.y) > 6) {
      this.pointerMoved = true;
    }
    if (this.isDragging) return;
    const hit = this.pickAt(e.clientX, e.clientY);
    const nextIdx = hit ? hit.index : null;
    this.renderer.domElement.style.cursor = hit ? "pointer" : "grab";
    if (nextIdx !== this.hoveredIndex) {
      this.hoveredIndex = nextIdx;
      this.scheduleFocusUpdate(false);
      this.callbacks.onHoverChange(nextIdx !== null ? this.layout.nodes[nextIdx] || null : null);
    }
    if (hit) {
      this.callbacks.onHoverMove(hit.x, hit.y);
    }
  };

  private onPointerUp = (e: PointerEvent) => {
    this.markActive();
    if (this.pointerMoved) return;
    const hit = this.pickAt(e.clientX, e.clientY);
    if (hit && this.layout.nodes[hit.index]) {
      this.callbacks.onSelect(this.layout.nodes[hit.index]!.id);
    } else {
      this.callbacks.onSelect(null);
    }
  };

  private onPointerLeave = () => {
    this.clearHoverFocusTimer();
    if (this.hoveredIndex !== null) {
      this.hoveredIndex = null;
      this.scheduleFocusUpdate(true);
      this.callbacks.onHoverChange(null);
    }
  };

  private syncWaveUniforms(mat: THREE.ShaderMaterial | null, w1: number, w2: number) {
    if (!mat) return;
    mat.uniforms.uWave1.value = w1;
    mat.uniforms.uWave2.value = w2;
  }

  private tick = (now: number) => {
    if (this.disposed || document.hidden || this.suspended) {
      this.rafId = 0;
      return;
    }
    this.rafId = requestAnimationFrame(this.tick);

    const isIdle =
      !this.isDragging &&
      !this.fly &&
      this.reveal >= 1 &&
      this.hoveredIndex === null &&
      now - this.lastActiveTs > IDLE_DELAY_MS;
    if (isIdle && now - this.lastRenderTs < IDLE_FRAME_MS) {
      return;
    }
    const dt = this.lastTickTs > 0 ? Math.min(0.05, Math.max(0.001, (now - this.lastTickTs) * 0.001)) : 1 / 60;
    this.lastTickTs = now;
    this.lastRenderTs = now;

    if (this.reveal < 1) {
      this.reveal = Math.min(1, (now - this.startTs) / 850);
      if (this.nodeMat) this.nodeMat.uniforms.uReveal.value = this.reveal;
    }

    // Two slower, continuously overlapping staggered waves: a new volley launches from D0 before the previous reaches the crown
    const elapsedSec = (now - this.startTs) * 0.001;
    const isFocused = this.selectedId !== null || this.hoveredIndex !== null;
    const pulseState = this.reducedMotion
      ? { w1: -1, w2: -1, launchFrac: -1 }
      : computePulseWaves(elapsedSec, isFocused ? TRAVEL_FOCUS_SEC : TRAVEL_OVERVIEW_SEC);
    this.syncWaveUniforms(this.nodeMat, pulseState.w1, pulseState.w2);
    this.syncWaveUniforms(this.idleLineMat, pulseState.w1, pulseState.w2);
    this.syncWaveUniforms(this.upLineMat, pulseState.w1, pulseState.w2);
    this.syncWaveUniforms(this.downLineMat, pulseState.w1, pulseState.w2);
    this.syncWaveUniforms(this.beadMat, pulseState.w1, pulseState.w2);

    if (this.launchRing && this.launchRingMat) {
      if (!this.reducedMotion && !isFocused && pulseState.launchFrac >= 0) {
        const easeOut = 1 - (1 - pulseState.launchFrac) * (1 - pulseState.launchFrac);
        const r = this.layout.outerRadius * (0.94 + easeOut * 0.18);
        this.launchRing.scale.set(r, 1, r);
        const fade = (1 - pulseState.launchFrac) * (1 - pulseState.launchFrac);
        this.launchRingMat.opacity = fade * (this.theme === "dark" ? 0.36 : 0.26);
        this.launchRing.visible = true;
      } else {
        this.launchRing.visible = false;
      }
    }

    if (this.fly) {
      const t = Math.min(1, (now - this.fly.startTs) / this.fly.duration);
      const ease = 1 - Math.pow(1 - t, 3);
      this.camera.position.lerpVectors(this.fly.fromPos, this.fly.toPos, ease);
      this.controls.target.lerpVectors(this.fly.fromTarget, this.fly.toTarget, ease);
      if (t >= 1) this.fly = null;
    } else if (
      !this.reducedMotion &&
      !this.isDragging &&
      this.hoveredIndex === null &&
      this.selectedId === null
    ) {
      this.tmpOffset.copy(this.camera.position).sub(this.controls.target);
      this.tmpOffset.applyAxisAngle(THREE.Object3D.DEFAULT_UP, 0.0168 * dt);
      this.camera.position.copy(this.controls.target).add(this.tmpOffset);
    }

    this.controls.update();

    if (this.rippleRing && this.rippleRing.visible && this.rippleMat) {
      if (this.reducedMotion) {
        this.rippleRing.scale.setScalar(8);
        this.rippleMat.opacity = 0.45;
      } else {
        const pulse = (now * 0.00055) % 1;
        this.rippleRing.scale.setScalar(4.8 + pulse * 10);
        this.rippleMat.opacity = (1 - pulse) * 0.48;
      }
    }

    this.renderer.render(this.scene, this.camera);
    this.projectOverlays();
  };

  private projectOverlays() {
    const w = this.host.clientWidth || 800;
    const h = this.host.clientHeight || 600;
    const nodes = this.layout.nodes;

    const camKey = `${Math.round(this.camera.position.x * 2)},${Math.round(this.camera.position.y * 2)},${Math.round(this.camera.position.z * 2)},${w}x${h},${this.selectedId || ""},${this.hoveredIndex ?? ""}`;
    if (camKey === this.lastCamKey) return;
    this.lastCamKey = camKey;
    this.hitsDirty = true;

    const candidateIndices = new Set<number>(this.layout.landmarkIndices);
    if (this.selectedId !== null) {
      const si = this.layout.nodeIndexById.get(this.selectedId);
      if (si !== undefined) candidateIndices.add(si);
    }
    const landmarks: LeanProjectedLandmark[] = [];
    for (const idx of candidateIndices) {
      const nd = nodes[idx];
      if (!nd) continue;
      this.tmpProj.set(nd.x, nd.y, nd.z).project(this.camera);
      if (this.tmpProj.z < -1 || this.tmpProj.z > 1) continue;
      landmarks.push({
        node: nd,
        x: (this.tmpProj.x * 0.5 + 0.5) * w,
        y: (0.5 - this.tmpProj.y * 0.5) * h,
      });
    }
    landmarks.sort((a, b) => {
      const aSel = a.node.id === this.selectedId ? 1 : 0;
      const bSel = b.node.id === this.selectedId ? 1 : 0;
      return bSel - aSel || b.node.hubScore - a.node.hubScore;
    });

    const sectors: LeanProjectedSector[] = [];
    const dist = this.camera.position.distanceTo(this.controls.target);
    if (dist > this.layout.outerRadius * 1.15 && this.layout.sectors.length > 1) {
      const tagR = this.layout.outerRadius * 1.28;
      const baseY = this.layout.minY - 6;
      for (const s of this.layout.sectors.slice(0, 8)) {
        if (s.key === "其他") continue;
        this.tmpProj.set(Math.cos(s.midAngle) * tagR, baseY, Math.sin(s.midAngle) * tagR).project(this.camera);
        if (this.tmpProj.z < -1 || this.tmpProj.z > 1) continue;
        sectors.push({
          key: s.key,
          x: (this.tmpProj.x * 0.5 + 0.5) * w,
          y: (0.5 - this.tmpProj.y * 0.5) * h,
        });
      }
    }

    this.callbacks.onOverlayFrame({ width: w, height: h, landmarks, sectors });
  }

  public dispose() {
    this.disposed = true;
    this.clearHoverFocusTimer();
    document.removeEventListener("visibilitychange", this.onVisibilityChange);
    cancelAnimationFrame(this.rafId);
    this.rafId = 0;
    this.resizeObserver.disconnect();
    const dom = this.renderer.domElement;
    dom.removeEventListener("pointerenter", this.onPointerEnter);
    dom.removeEventListener("pointerdown", this.onPointerDown);
    dom.removeEventListener("pointermove", this.onPointerMove);
    dom.removeEventListener("pointerup", this.onPointerUp);
    dom.removeEventListener("pointerleave", this.onPointerLeave);
    this.controls.dispose();
    this.coneCache.clear();
    this.clearFocusGeoCache();
    this.idleBeadGeo?.dispose();
    this.idleBeadGeo = null;
    this.clearGroup(this.guideGroup);
    this.disposeObj(this.nodePoints);
    this.disposeObj(this.idleLines);
    if (this.upLines) {
      this.scene.remove(this.upLines);
      this.upLines.geometry.dispose();
      this.upLines = null;
    }
    this.upLineMat?.dispose();
    this.upLineMat = null;
    if (this.downLines) {
      this.scene.remove(this.downLines);
      this.downLines.geometry.dispose();
      this.downLines = null;
    }
    this.downLineMat?.dispose();
    this.downLineMat = null;
    if (this.beadPoints) {
      this.scene.remove(this.beadPoints);
      this.beadPoints.geometry.dispose();
      this.beadPoints = null;
    }
    this.beadMat?.dispose();
    this.beadMat = null;
    this.disposeObj(this.rippleRing);
    this.disposeObj(this.launchRing);
    this.renderer.renderLists.dispose();
    this.renderer.dispose();
    this.renderer.forceContextLoss();
    if (dom.parentElement === this.host) this.host.removeChild(dom);
  }
}
