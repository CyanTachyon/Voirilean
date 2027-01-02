import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { ArrowUpRight, X } from "lucide-react";
import { fetchPanelCardDetail } from "../api";
import { CARD_KIND_LABELS, CARD_STATUS_META } from "../domain";
import { durationMs, middleTruncate, setBoundedCache } from "../format";
import { useMediaQuery } from "../hooks";
import {
  COSMOS_SVG_INTERACT_TAIL_MS,
  CosmosLabelLayer,
  shouldSyncCosmosLabels,
  type BodyLabelSpec,
  type GalaxyLabelSpec,
} from "./cosmosLabelLayer";
import { smoothstep } from "../math";
import { bindOrbitPointerGestures, clampPinchRatio, createDoubleTapDetector } from "../pointerGestures";
import type { PanelCardDetailResponse, ProgressNode } from "../schema";
import type { SpatialSceneProps } from "../spatial/SpatialSceneAdapter";
import {
  buildGalaxyBodies,
  buildGalaxyOrientationBasis,
  evaluateUniverseGalaxyCenter,
  transformLocalToGalaxyWorld,
  GALAXY_PATTERN_SPEED,
  SPIRAL_WINDING,
  UNIVERSE_ORIGIN_POS,
  UNIVERSE_REF_BASIN_SCALE,
  evaluateSpacetimeWellY,
  type GalaxyBasis,
  buildUniverseGalaxies,
  effectiveOrbitRadius,
  evaluateWorldPositions,
  statusPointRgb,
  type CosmosBody,
  type CosmosSpread,
  type UniverseGalaxy,
  type Vec3,
} from "./cosmosLayout";
import {
  BILLBOARD_VS,
  BLOOM_FS,
  BULK_STRATA_FS,
  BULK_STRATA_VS,
  COMPOSITE_FS,
  GALAXY_VOLUME_FS,
  GALAXY_VOLUME_VS,
  BLACKHOLE_FS,
  LINE_FS,
  LINE_VS,
  LOD_POINT_FS,
  LOD_POINT_VS,
  PLANET_FS,
  SKYBOX_FS,
  SKYBOX_VS,
} from "./cosmosShaders";

interface GalaxySystem {
  galaxy: UniverseGalaxy;
  bodies: CosmosBody[];
  bodyById: Map<string, CosmosBody>;
  childrenByParent: Map<string, CosmosBody[]>;
  landmarkIds: Set<string>;
  tier1StarCount: number;
  edges: { source: string; target: string }[];
  maxStarR: number;
}

function galaxyOverviewDistance(maxStarR: number): number {
  return Math.min(2550, Math.max(820, maxStarR * 1.84));
}

function galaxyOverviewTarget(sys: GalaxySystem, simTime: number): Vec3 {
  const [x, y, z] = evaluateUniverseGalaxyCenter(sys.galaxy, simTime);
  return [x, y - galaxyOverviewDistance(sys.maxStarR) * 0.055, z];
}

function universeAngles(portrait: boolean) {
  return { yaw: portrait ? -0.56 : 0, pitch: portrait ? 1.06 : 0.39 };
}

function computeUniverseOverviewDistance(galaxies: UniverseGalaxy[]): number {
  if (galaxies.length === 0) return 9800;
  let maxClusterR = 0;
  for (const g of galaxies) {
    const d = Math.hypot(g.center[0], g.center[1], g.center[2]) + g.radius * 0.75;
    if (d > maxClusterR) maxClusterR = d;
  }
  return Math.max(5900, maxClusterR * 1.90);
}

// 4x4 column-major perspective & lookAt helpers
function mat4Perspective(tanHalfFov: number, aspect: number, near: number, far: number): Float32Array {
  const f = 1 / tanHalfFov;
  const nf = 1 / (near - far);
  const out = new Float32Array(16);
  out[0] = f / aspect;
  out[5] = f;
  out[10] = (far + near) * nf;
  out[11] = -1;
  out[14] = 2 * far * near * nf;
  return out;
}

function mat4LookAt(eye: Vec3, center: Vec3, up: Vec3): Float32Array {
  let zx = eye[0] - center[0];
  let zy = eye[1] - center[1];
  let zz = eye[2] - center[2];
  const zLen = Math.hypot(zx, zy, zz) || 1;
  zx /= zLen;
  zy /= zLen;
  zz /= zLen;

  let xx = up[1] * zz - up[2] * zy;
  let xy = up[2] * zx - up[0] * zz;
  let xz = up[0] * zy - up[1] * zx;
  const xLen = Math.hypot(xx, xy, xz) || 1;
  xx /= xLen;
  xy /= xLen;
  xz /= xLen;

  const yx = zy * xz - zz * xy;
  const yy = zz * xx - zx * xz;
  const yz = zx * xy - zy * xx;

  const out = new Float32Array(16);
  out[0] = xx; out[1] = yx; out[2] = zx; out[3] = 0;
  out[4] = xy; out[5] = yy; out[6] = zy; out[7] = 0;
  out[8] = xz; out[9] = yz; out[10] = zz; out[11] = 0;
  out[12] = -(xx * eye[0] + xy * eye[1] + xz * eye[2]);
  out[13] = -(yx * eye[0] + yy * eye[1] + yz * eye[2]);
  out[14] = -(zx * eye[0] + zy * eye[1] + zz * eye[2]);
  out[15] = 1;
  return out;
}

function mat4Mul(a: Float32Array, b: Float32Array): Float32Array {
  const out = new Float32Array(16);
  for (let c = 0; c < 4; c++) {
    for (let r = 0; r < 4; r++) {
      out[c * 4 + r] =
        a[r] * b[c * 4] +
        a[4 + r] * b[c * 4 + 1] +
        a[8 + r] * b[c * 4 + 2] +
        a[12 + r] * b[c * 4 + 3];
    }
  }
  return out;
}

function projectRelToScreen(
  relPos: Vec3,
  vp: Float32Array,
  width: number,
  height: number,
): { x: number; y: number; w: number; visible: boolean } {
  const cx = vp[0] * relPos[0] + vp[4] * relPos[1] + vp[8] * relPos[2] + vp[12];
  const cy = vp[1] * relPos[0] + vp[5] * relPos[1] + vp[9] * relPos[2] + vp[13];
  const cw = vp[3] * relPos[0] + vp[7] * relPos[1] + vp[11] * relPos[2] + vp[15];
  if (cw <= 0.0001) return { x: -9999, y: -9999, w: cw, visible: false };
  const nx = cx / cw;
  const ny = cy / cw;
  return {
    x: (nx * 0.5 + 0.5) * width,
    y: (0.5 - ny * 0.5) * height,
    w: cw,
    visible: nx >= -1.25 && nx <= 1.25 && ny >= -1.25 && ny <= 1.25,
  };
}

function compileProgram(gl: WebGL2RenderingContext, vsSrc: string, fsSrc: string): WebGLProgram {
  const compile = (type: number, src: string) => {
    const sh = gl.createShader(type)!;
    gl.shaderSource(sh, src);
    gl.compileShader(sh);
    if (!gl.getShaderParameter(sh, gl.COMPILE_STATUS)) {
      const log = gl.getShaderInfoLog(sh) || "Unknown shader error";
      gl.deleteShader(sh);
      throw new Error(log);
    }
    return sh;
  };
  const vs = compile(gl.VERTEX_SHADER, vsSrc);
  let fs: WebGLShader;
  try {
    fs = compile(gl.FRAGMENT_SHADER, fsSrc);
  } catch (err) {
    gl.deleteShader(vs);
    throw err;
  }
  const prog = gl.createProgram()!;
  gl.attachShader(prog, vs);
  gl.attachShader(prog, fs);
  gl.linkProgram(prog);
  gl.deleteShader(vs);
  gl.deleteShader(fs);
  if (!gl.getProgramParameter(prog, gl.LINK_STATUS)) {
    const log = gl.getProgramInfoLog(prog) || "Program link error";
    gl.deleteProgram(prog);
    throw new Error(log);
  }
  return prog;
}

function createRenderTarget(gl: WebGL2RenderingContext) {
  const texture = gl.createTexture()!;
  const framebuffer = gl.createFramebuffer()!;
  gl.bindTexture(gl.TEXTURE_2D, texture);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
  gl.bindFramebuffer(gl.FRAMEBUFFER, framebuffer);
  gl.framebufferTexture2D(gl.FRAMEBUFFER, gl.COLOR_ATTACHMENT0, gl.TEXTURE_2D, texture, 0);
  let hdr = Boolean(gl.getExtension("EXT_color_buffer_float") || gl.getExtension("EXT_color_buffer_half_float"));
  let width = 0, height = 0;
  return {
    texture,
    bind(w: number, h: number) {
      gl.bindFramebuffer(gl.FRAMEBUFFER, framebuffer);
      gl.viewport(0, 0, w, h);
      if (width === w && height === h) return true;
      gl.bindTexture(gl.TEXTURE_2D, texture);
      if (hdr) {
        gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA16F, w, h, 0, gl.RGBA, gl.HALF_FLOAT, null);
        hdr = gl.checkFramebufferStatus(gl.FRAMEBUFFER) === gl.FRAMEBUFFER_COMPLETE;
      }
      if (!hdr) {
        gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA8, w, h, 0, gl.RGBA, gl.UNSIGNED_BYTE, null);
        if (gl.checkFramebufferStatus(gl.FRAMEBUFFER) !== gl.FRAMEBUFFER_COMPLETE) return false;
      }
      width = w;
      height = h;
      return true;
    },
    dispose() {
      gl.deleteTexture(texture);
      gl.deleteFramebuffer(framebuffer);
    },
  };
}

function difference(a: Vec3, b: Vec3): Vec3 {
  return [a[0] - b[0], a[1] - b[1], a[2] - b[2]];
}

interface GalaxyAnchor {
  projectId: string;
  world: Vec3;
  x: number;
  y: number;
  visible: boolean;
  hitR: number;
}

interface CameraFrame {
  apex: ReturnType<typeof projectRelToScreen>;
  galaxyAnchors: GalaxyAnchor[];
  universeUnlockDist: number;
  cssW: number;
  cssH: number;
}

interface ScreenHit {
  kind: "galaxy" | "body";
  world: Vec3;
  id: string;
  projectId: string;
  label: string;
  x: number;
  y: number;
  hitR: number;
  visualR?: number;
  depth: number;
  labelAlpha: number;
  statusColor: string;
  tier?: number;
  inFocusedGroup?: boolean;
  loadingGraph?: boolean;
  galaxy?: UniverseGalaxy;
}

interface CameraState {
  yaw: number;
  pitch: number;
  distance: number;
  target: Vec3;
  panOffset: Vec3;
  focusProjectId: string | null;
  focusBodyId: string | null;
  fly: {
    startT: number;
    dur: number;
    landingTransition?: boolean;
    fromYaw: number;
    toYaw: number;
    fromPitch: number;
    toPitch: number;
    fromDist: number;
    toDist: number;
    fromTarget: Vec3;
    toTargetProjectId: string | null;
    toTargetBodyId: string | null;
    toTargetStatic: Vec3;
  } | null;
}

interface SavedCosmosView {
  scope: "universe" | "galaxy";
  projectId: string;
  yaw: number;
  pitch: number;
  distance: number;
  target: Vec3;
  panOffset: Vec3;
  focusProjectId: string | null;
  focusBodyId: string | null;
  previewBodyId: string | null;
  simTime: number;
  paused: boolean;
}

let savedCosmosView: SavedCosmosView | null = null;

const FOV_RAD = (50 * Math.PI) / 180;
const TAN_HALF_FOV = Math.tan(FOV_RAD / 2);
const BASIN_APEX: Vec3 = [
  UNIVERSE_ORIGIN_POS[0],
  UNIVERSE_ORIGIN_POS[1] + evaluateSpacetimeWellY(0, UNIVERSE_REF_BASIN_SCALE),
  UNIVERSE_ORIGIN_POS[2],
];

export function CosmosCanvas({
  projects,
  activeProjectId,
  snapshot,
  universeGraphs,
  scope,
  landingActive,
  suspended = false,
  cameraCmd,
  onConsumeCameraCmd,
  onScopeChange,
  onSelectProject,
  onOpenDossier,
  onSwitchTo2D,
}: SpatialSceneProps) {
  const cosmosScope: "universe" | "galaxy" = scope === "project" ? "galaxy" : "universe";
  const restoredView =
    !landingActive &&
    savedCosmosView &&
    savedCosmosView.scope === cosmosScope &&
    (cosmosScope === "universe" || savedCosmosView.projectId === activeProjectId)
      ? savedCosmosView
      : null;

  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  const frameRef = useRef<CameraFrame | null>(null);
  const pivotRef = useRef({ centering: false, ceiling: 0 });
  const releaseSelectedBodyRef = useRef<(() => void) | null>(null);
  const hasUserExploredRef = useRef(Boolean(restoredView));
  const canvasSizeRef = useRef({ cssW: 0, cssH: 0 });
  const labelSvgRef = useRef<SVGSVGElement | null>(null);
  const previewRef = useRef<HTMLElement | null>(null);
  const previewBoxRef = useRef<{ x: number; y: number; w: number; h: number } | null>(null);
  const syncLoopRef = useRef<(() => void) | null>(null);

  const [webglError, setWebglError] = useState("");
  const [paused, setPaused] = useState(() => restoredView?.paused ?? false);
  const [previewBodyId, setPreviewBodyId] = useState<string | null>(() => restoredView?.previewBodyId ?? null);
  const [highlightedGalaxyId, setHighlightedGalaxyId] = useState<string | null>(null);
  const [focusedBodyId, setFocusedBodyId] = useState<string | null>(() => restoredView?.focusBodyId ?? null);
  const reducedMotion = useMediaQuery("(prefers-reduced-motion: reduce)");

  const galaxies = useMemo(() => buildUniverseGalaxies(projects), [projects]);

  // Build real celestial systems for ALL galaxies simultaneously (zero fake spiral textures!)
  const galaxySystems = useMemo<GalaxySystem[]>(() => {
    return galaxies.map(galaxy => {
      const graph = universeGraphs[galaxy.project.id];
      const nodes = graph?.nodes || (snapshot?.project.id === galaxy.project.id ? snapshot.nodes : []);
      const edges = graph?.edges || (snapshot?.project.id === galaxy.project.id ? snapshot.edges : []);
      const bodies = buildGalaxyBodies(nodes, edges);
      const bodyById = new Map(bodies.map(b => [b.id, b]));
      const childrenByParent = new Map<string, CosmosBody[]>();
      const supergiants: CosmosBody[] = [];
      let tier1StarCount = 0;
      let maxStarR = 140;
      for (const b of bodies) {
        if (b.parentId) {
          const list = childrenByParent.get(b.parentId) || [];
          list.push(b);
          childrenByParent.set(b.parentId, list);
        }
        if (b.fixedPos) {
          const gr = Math.hypot(b.fixedPos[0], b.fixedPos[2]);
          if (gr > maxStarR) maxStarR = gr;
        }
        if (b.visualKind === "whitehole" && b.orbitR > maxStarR) {
          maxStarR = b.orbitR;
        }
        if (b.tier === 1 && b.visualKind === "star") {
          tier1StarCount++;
          if (b.orbitR > maxStarR) maxStarR = b.orbitR;
          if (b.isSupergiant) supergiants.push(b);
        }
      }
      supergiants.sort((a, b) => (b.subtreeSize ?? 0) - (a.subtreeSize ?? 0) || a.id.localeCompare(b.id));
      const pickedLandmarks: CosmosBody[] = [];
      const pickedPos: [number, number][] = [];
      for (const sg of supergiants) {
        if (pickedLandmarks.length >= 6) break;
        if (sg.orbitR < 175) continue;
        const sx = Math.cos(sg.phase) * sg.orbitR;
        const sz = Math.sin(sg.phase) * sg.orbitR;
        if (pickedPos.some(([px, pz]) => Math.hypot(sx - px, sz - pz) < 210)) continue;
        pickedLandmarks.push(sg);
        pickedPos.push([sx, sz]);
      }
      if (pickedLandmarks.length < 5) {
        const pickedSet = new Set(pickedLandmarks.map(b => b.id));
        for (const sg of supergiants) {
          if (pickedLandmarks.length >= 5) break;
          if (pickedSet.has(sg.id)) continue;
          pickedLandmarks.push(sg);
          pickedSet.add(sg.id);
        }
      }
      const landmarkIds = new Set(pickedLandmarks.map(b => b.id));
      return { galaxy, bodies, bodyById, childrenByParent, landmarkIds, tier1StarCount, edges, maxStarR };
    });
  }, [galaxies, universeGraphs, snapshot]);

  const systemByProjectId = useMemo(
    () => new Map(galaxySystems.map(s => [s.galaxy.project.id, s])),
    [galaxySystems],
  );
  const activeSystem = systemByProjectId.get(activeProjectId) || null;
  const universeOverviewDist = useMemo(() => computeUniverseOverviewDistance(galaxies), [galaxies]);
  const universeFocusTarget = useCallback((portrait: boolean): Vec3 => [0, portrait ? -800 : -250, 0], []);
  const portraitUniverseDist = useCallback((base: number) => {
    const w = canvasRef.current?.clientWidth || window.innerWidth;
    const h = Math.max(1, canvasRef.current?.clientHeight || window.innerHeight);
    const aspect = w / h;
    return aspect < 1 ? base * Math.min(3.2, 1.17 / Math.max(0.35, aspect)) : base;
  }, []);
  const landingFrame = useCallback(
    (base: number, portrait: boolean) => ({
      distance: portraitUniverseDist(base) * 1.05,
      pitch: universeAngles(portrait).pitch,
      target: universeFocusTarget(portrait),
    }),
    [portraitUniverseDist, universeFocusTarget],
  );

  // Re-fit universe zoom cleanly when resizing between landscape desktop and portrait mobile
  const lastPortraitRef = useRef(typeof window !== "undefined" ? window.innerWidth < window.innerHeight : false);
  useEffect(() => {
    const onResize = () => {
      const isPortrait = window.innerWidth < window.innerHeight;
      if (isPortrait === lastPortraitRef.current) return;
      lastPortraitRef.current = isPortrait;
      if (!stateRef.current.landingActive && hasUserExploredRef.current) return;
      if (stateRef.current.reportedScope === "universe" && !camRef.current.fly) {
        Object.assign(camRef.current, universeAngles(isPortrait));
      }
      if (stateRef.current.landingActive) {
        const frame = landingFrame(stateRef.current.universeOverviewDist, isPortrait);
        camRef.current.distance = frame.distance;
        camRef.current.pitch = frame.pitch;
        camRef.current.target = [...frame.target];
        camRef.current.fly = null;
      } else if (stateRef.current.reportedScope === "universe" && !camRef.current.fly) {
        camRef.current.distance = portraitUniverseDist(stateRef.current.universeOverviewDist);
        camRef.current.target = universeFocusTarget(isPortrait);
      }
    };
    window.addEventListener("resize", onResize);
    return () => window.removeEventListener("resize", onResize);
  }, [landingFrame, portraitUniverseDist, universeFocusTarget]);

  const callbacksRef = useRef({
    onConsumeCameraCmd,
    onScopeChange,
    onSelectProject,
  });
  callbacksRef.current = { onConsumeCameraCmd, onScopeChange, onSelectProject };
  const emitScopeChange = useCallback((nextScope: "universe" | "galaxy", bodyId: string | null) => {
    callbacksRef.current.onScopeChange(nextScope === "galaxy" ? "project" : "universe", bodyId);
  }, []);

  const stateRef = useRef({
    paused,
    suspended,
    landingActive,
    reducedMotion,
    activeProjectId,
    cosmosScope,
    reportedScope: cosmosScope as "universe" | "galaxy",
    hoveredHit: null as ScreenHit | null,
    selectedId: null as string | null,
    highlightedGalaxyId: null as string | null,
    galaxySystems,
    systemByProjectId,
    universeOverviewDist,
    simTime: restoredView?.simTime ?? 0,
    curTimeScale: 1,
    hits: [] as ScreenHit[],
  });

  Object.assign(stateRef.current, {
    paused,
    suspended,
    landingActive,
    reducedMotion,
    activeProjectId,
    cosmosScope,
    selectedId: previewBodyId,
    highlightedGalaxyId,
    galaxySystems,
    systemByProjectId,
    universeOverviewDist,
  });

  const camRef = useRef<CameraState>(
    restoredView
      ? {
          yaw: restoredView.yaw,
          pitch: restoredView.pitch,
          distance: restoredView.distance,
          target: [...restoredView.target],
          panOffset: [...restoredView.panOffset],
          focusProjectId: restoredView.focusProjectId,
          focusBodyId: restoredView.focusBodyId,
          fly: null,
        }
      : {
          ...(cosmosScope === "universe" ? universeAngles(lastPortraitRef.current) : { yaw: 0.32, pitch: 0.28 }),
          distance: cosmosScope === "universe" ? universeOverviewDist : 1480,
          target: cosmosScope === "universe" ? universeFocusTarget(lastPortraitRef.current) : [0, 0, 0],
          panOffset: [0, 0, 0],
          focusProjectId: null,
          focusBodyId: null,
          fly: null,
        },
  );

  // Persist current camera & focused planet on unmount so switching 3D -> 2D/list -> 3D restores the exact view
  useEffect(() => () => {
    const cam = camRef.current;
    const st = stateRef.current;
    if (st.landingActive) return;
    const fly = cam.fly;
    savedCosmosView = {
      scope: st.reportedScope || st.cosmosScope,
      projectId: st.activeProjectId,
      yaw: fly ? fly.toYaw : cam.yaw,
      pitch: fly ? fly.toPitch : cam.pitch,
      distance: fly ? fly.toDist : cam.distance,
      target: fly && !fly.toTargetBodyId ? [...fly.toTargetStatic] : [...cam.target],
      panOffset: fly ? [0, 0, 0] : [...cam.panOffset],
      focusProjectId: fly ? fly.toTargetProjectId : cam.focusProjectId,
      focusBodyId: fly ? fly.toTargetBodyId : cam.focusBodyId,
      previewBodyId: st.selectedId,
      simTime: st.simTime,
      paused: st.paused,
    };
  }, []);

  // Align initial camera distance once projects AND the active galaxy's real card graph finish loading
  const prevLandingRef = useRef(landingActive);
  const initialUniverseAlignedRef = useRef(restoredView?.scope === "universe");
  const initialGalaxyAlignedProjectRef = useRef<string | null>(
    restoredView?.scope === "galaxy" ? restoredView.projectId : null,
  );
  useEffect(() => {
    if (prevLandingRef.current !== landingActive || galaxies.length === 0) return;
    const cam = camRef.current;
    if (cam.fly) return;
    if (landingActive) {
      const frame = landingFrame(universeOverviewDist, lastPortraitRef.current);
      cam.distance = frame.distance;
      cam.pitch = frame.pitch;
      cam.target = [...frame.target];
      cam.panOffset = [0, 0, 0];
      return;
    }
    if (hasUserExploredRef.current) return;
    if (cosmosScope === "universe") {
      if (!initialUniverseAlignedRef.current) {
        initialUniverseAlignedRef.current = true;
        const isPortrait = (canvasRef.current?.clientWidth || window.innerWidth) < (canvasRef.current?.clientHeight || window.innerHeight);
        cam.distance = portraitUniverseDist(universeOverviewDist);
        cam.target = universeFocusTarget(isPortrait);
        cam.panOffset = [0, 0, 0];
      }
    } else if (activeSystem && !cam.focusBodyId) {
      const hasLoadedGraph =
        activeSystem.bodies.length > 1 || activeSystem.galaxy.project.totalCards <= 1;
      if (initialGalaxyAlignedProjectRef.current !== activeProjectId) {
        cam.focusProjectId = activeProjectId;
        cam.target = galaxyOverviewTarget(activeSystem, stateRef.current.simTime);
        cam.panOffset = [0, 0, 0];
        cam.pitch = 0.28;
        cam.distance = galaxyOverviewDistance(activeSystem.maxStarR);
        if (hasLoadedGraph) {
          initialGalaxyAlignedProjectRef.current = activeProjectId;
        }
      }
    }
  }, [landingActive, landingFrame, cosmosScope, galaxies.length, universeOverviewDist, activeSystem, activeProjectId, portraitUniverseDist, universeFocusTarget]);

  // Clear preview body when switching active project
  const prevProjectIdRef = useRef(activeProjectId);
  useEffect(() => {
    if (prevProjectIdRef.current !== activeProjectId) {
      prevProjectIdRef.current = activeProjectId;
      setPreviewBodyId(null);
      setFocusedBodyId(null);
    }
  }, [activeProjectId]);

  const pendingCardCmdRef = useRef<string | null>(null);
  const flyTo = useCallback(
    (opts: {
      targetProjectId: string | null;
      targetBodyId: string | null;
      staticTarget?: Vec3;
      distance: number;
      pitch?: number;
      yaw?: number;
      duration?: number;
      landingTransition?: boolean;
    }) => {
      const cam = camRef.current;
      hasUserExploredRef.current = true;
      pendingCardCmdRef.current = null;
      const now = performance.now();
      cam.fly = {
        startT: now,
        dur: opts.duration ?? 1020,
        landingTransition: Boolean(opts.landingTransition),
        fromYaw: cam.yaw,
        toYaw: opts.yaw === undefined
          ? cam.yaw
          : cam.yaw + Math.atan2(Math.sin(opts.yaw - cam.yaw), Math.cos(opts.yaw - cam.yaw)),
        fromPitch: cam.pitch,
        toPitch: opts.pitch ?? cam.pitch,
        fromDist: cam.distance,
        toDist: opts.distance,
        fromTarget: [cam.target[0], cam.target[1], cam.target[2]],
        toTargetProjectId: opts.targetProjectId,
        toTargetBodyId: opts.targetBodyId,
        toTargetStatic: opts.staticTarget ?? [0, 0, 0],
      };
      cam.panOffset = [0, 0, 0];
      cam.focusProjectId = opts.targetProjectId;
      cam.focusBodyId = opts.targetBodyId;
      pivotRef.current.centering = false;
      pivotRef.current.ceiling = 0;
      setFocusedBodyId(opts.targetBodyId);
    },
    [],
  );

  const flyToBody = useCallback(
    (projectId: string, body: CosmosBody, openPreview = true) => {
      stateRef.current.reportedScope = "galaxy";
      setHighlightedGalaxyId(null);
      if (openPreview && body.node) setPreviewBodyId(body.id);
      emitScopeChange("galaxy", body.id);
      const sys = stateRef.current.systemByProjectId.get(projectId);
      const kids = sys?.childrenByParent.get(body.id) || [];
      const maxKidR = kids.reduce((m, k) => Math.max(m, k.orbitR), 0);
      const hasKids = kids.length > 0;
      const dist =
        body.visualKind === "blackhole" ? Math.max(110, body.baseR * 25)
          : body.visualKind === "whitehole" ? (hasKids ? Math.max(110, maxKidR * 2.2) : 88)
          : body.visualKind === "star" ? (hasKids ? Math.max(82, maxKidR * 2.35) : Math.max(54, body.baseR * 17))
          : body.visualKind === "crystal" ? (hasKids ? Math.max(body.baseR * 15, maxKidR * 2.45) : body.tier === 1 ? Math.max(body.baseR * 12, 12) : Math.max(body.baseR * 9.2, 0.45))
          : body.tier === 2 && hasKids ? Math.max(body.baseR * 18, maxKidR * 2.4)
          : Math.max(body.baseR * 11.5, 0.45);
      flyTo({
        targetProjectId: projectId,
        targetBodyId: body.id,
        distance: dist,
        pitch: body.visualKind === "blackhole" ? 0.22 : 0.30,
        duration: 940,
      });
    },
    [flyTo],
  );

  const flyToGalaxyOverview = useCallback(
    (pid?: string) => {
      const targetPid = pid || stateRef.current.activeProjectId;
      const sys = stateRef.current.systemByProjectId.get(targetPid);
      const maxStarR = sys ? sys.maxStarR : 140;
      stateRef.current.reportedScope = "galaxy";
      setHighlightedGalaxyId(null);
      setPreviewBodyId(null);
      emitScopeChange("galaxy", null);
      flyTo({
        targetProjectId: targetPid,
        targetBodyId: null,
        distance: galaxyOverviewDistance(maxStarR),
        pitch: 0.28,
        duration: 680,
      });
    },
    [flyTo],
  );

  const flyToUniverse = useCallback(() => {
    stateRef.current.reportedScope = "universe";
    setPreviewBodyId(null);
    setHighlightedGalaxyId(null);
    emitScopeChange("universe", null);
    const isPortrait = (canvasRef.current?.clientWidth || window.innerWidth) < (canvasRef.current?.clientHeight || window.innerHeight);
    flyTo({
      targetProjectId: null,
      targetBodyId: null,
      staticTarget: universeFocusTarget(isPortrait),
      distance: portraitUniverseDist(stateRef.current.universeOverviewDist),
      ...universeAngles(isPortrait),
      duration: 1180,
    });
  }, [emitScopeChange, flyTo, portraitUniverseDist, universeFocusTarget]);

  const flyUpOneTier = useCallback(() => {
    if (stateRef.current.reportedScope === "universe") return;
    if (!focusedBodyId) {
      flyToUniverse();
      return;
    }
    const sys = stateRef.current.systemByProjectId.get(stateRef.current.activeProjectId);
    const cur = sys?.bodyById.get(focusedBodyId);
    if (!sys || !cur || !cur.parentId) {
      flyToGalaxyOverview();
      return;
    }
    const parent = sys.bodyById.get(cur.parentId);
    if (!parent || parent.visualKind === "blackhole") {
      flyToGalaxyOverview();
    } else {
      flyToBody(sys.galaxy.project.id, parent, false);
    }
  }, [flyToBody, flyToGalaxyOverview, flyToUniverse, focusedBodyId]);

  // Smoothly ease camera between serene landing framing and interactive L1/L2 view
  useEffect(() => {
    if (prevLandingRef.current === landingActive) return;
    prevLandingRef.current = landingActive;
    stateRef.current.hoveredHit = null;
    stateRef.current.reportedScope = cosmosScope;
    pendingCardCmdRef.current = null;
    setPreviewBodyId(null);
    setHighlightedGalaxyId(null);
    const isPortrait = lastPortraitRef.current;
    const frame = landingFrame(universeOverviewDist, isPortrait);
    const targetProject = cosmosScope === "galaxy" && activeSystem ? activeSystem : null;
    if (!landingActive) {
      initialUniverseAlignedRef.current = cosmosScope === "universe" && galaxies.length > 0;
      initialGalaxyAlignedProjectRef.current = targetProject && targetProject.bodies.length > 1 ? activeProjectId : null;
    }
    flyTo({
      targetProjectId: landingActive ? null : targetProject?.galaxy.project.id ?? null,
      targetBodyId: null,
      staticTarget: landingActive
        ? frame.target
        : targetProject
          ? galaxyOverviewTarget(targetProject, stateRef.current.simTime)
          : universeFocusTarget(isPortrait),
      distance: landingActive
        ? frame.distance
        : targetProject
          ? galaxyOverviewDistance(targetProject.maxStarR)
          : portraitUniverseDist(universeOverviewDist),
      ...(landingActive ? { pitch: frame.pitch } : targetProject ? { pitch: 0.28 } : universeAngles(isPortrait)),
      duration: landingActive ? 860 : 920,
      landingTransition: true,
    });
  }, [
    landingActive,
    cosmosScope,
    activeSystem,
    activeProjectId,
    galaxies.length,
    universeOverviewDist,
    flyTo,
    landingFrame,
    portraitUniverseDist,
    universeFocusTarget,
  ]);

  // Execute external camera commands dispatched from App (Topbar breadcrumb / ⌘K / Locate in 3D)
  const lastSeqRef = useRef(0);
  useEffect(() => {
    if (landingActive || !cameraCmd || cameraCmd.seq === lastSeqRef.current) return;
    lastSeqRef.current = cameraCmd.seq;
    callbacksRef.current.onConsumeCameraCmd?.(cameraCmd.seq);
    if (cameraCmd.kind === "universe") {
      pendingCardCmdRef.current = null;
      flyToUniverse();
    } else if (cameraCmd.kind === "project") {
      pendingCardCmdRef.current = null;
      flyToGalaxyOverview();
    } else if (cameraCmd.kind === "card" && cameraCmd.cardCode) {
      const sys = stateRef.current.systemByProjectId.get(stateRef.current.activeProjectId);
      const target = sys?.bodyById.get(cameraCmd.cardCode);
      if (sys && target) {
        pendingCardCmdRef.current = null;
        flyToBody(sys.galaxy.project.id, target, true);
      } else {
        pendingCardCmdRef.current = cameraCmd.cardCode;
      }
    }
  }, [landingActive, cameraCmd, flyToBody, flyToGalaxyOverview, flyToUniverse]);

  // Fulfill deferred card jump once that galaxy's card graph loads
  useEffect(() => {
    const code = pendingCardCmdRef.current;
    if (landingActive || !code || !activeSystem) return;
    const body = activeSystem.bodyById.get(code);
    if (body) {
      pendingCardCmdRef.current = null;
      flyToBody(activeSystem.galaxy.project.id, body, true);
    }
  }, [landingActive, activeSystem, flyToBody]);

  // Keyboard shortcuts: Space (pause/resume), Backspace (ascend tier), Escape (close preview)
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.defaultPrevented || stateRef.current.landingActive) return;
      const tag = (e.target as HTMLElement | null)?.tagName;
      if (tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT") return;
      if (e.code === "Space" && tag !== "BUTTON") {
        e.preventDefault();
        setPaused(p => !p);
      } else if (e.key === "Backspace") {
        e.preventDefault();
        flyUpOneTier();
      } else if (e.key === "Escape") {
        if (previewBodyId || highlightedGalaxyId || camRef.current.focusBodyId) {
          if (camRef.current.focusBodyId) releaseSelectedBodyRef.current?.();
          setPreviewBodyId(null);
          setHighlightedGalaxyId(null);
        }
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [flyUpOneTier, highlightedGalaxyId, previewBodyId]);

  // WebGL2 Engine Lifecycle (Pure Real-Card Rendering Across All Galaxies!)
  useEffect(() => {
    const canvas = canvasRef.current;
    if (!canvas) return;
    const gl = canvas.getContext("webgl2", {
      antialias: true,
      alpha: false,
      powerPreference: "default",
    });
    if (!gl) {
      setWebglError("当前浏览器不支持 WebGL2，请切换到 2D 卡片拓扑图或卡片清单查看。");
      return;
    }

    const sources = {
      skybox: [SKYBOX_VS, SKYBOX_FS],
      lodPoint: [LOD_POINT_VS, LOD_POINT_FS],
      blackHole: [BILLBOARD_VS, BLACKHOLE_FS],
      planet: [BILLBOARD_VS, PLANET_FS],
      line: [LINE_VS, LINE_FS],
      strata: [BULK_STRATA_VS, BULK_STRATA_FS],
      volume: [GALAXY_VOLUME_VS, GALAXY_VOLUME_FS],
      bloom: [SKYBOX_VS, BLOOM_FS],
      composite: [SKYBOX_VS, COMPOSITE_FS],
    } as const;
    const progs = {} as Record<keyof typeof sources, WebGLProgram>;
    try {
      for (const name of Object.keys(sources) as (keyof typeof sources)[]) {
        const [vs, fs] = sources[name];
        progs[name] = compileProgram(gl, vs, fs);
      }
    } catch (err) {
      Object.values(progs).forEach(p => gl.deleteProgram(p));
      setWebglError(`WebGL2 着色器编译失败：${err instanceof Error ? err.message : String(err)}`);
      return;
    }

    const quadVao = gl.createVertexArray()!;
    const quadBuf = gl.createBuffer()!;
    gl.bindVertexArray(quadVao);
    gl.bindBuffer(gl.ARRAY_BUFFER, quadBuf);
    gl.bufferData(
      gl.ARRAY_BUFFER,
      new Float32Array([-1, -1, 1, -1, -1, 1, -1, 1, 1, -1, 1, 1]),
      gl.STATIC_DRAW,
    );
    gl.enableVertexAttribArray(0);
    gl.vertexAttribPointer(0, 2, gl.FLOAT, false, 0, 0);

    const skyVao = gl.createVertexArray()!;
    const createVec3Vec4Stream = () => {
      const vao = gl.createVertexArray()!;
      const buf = gl.createBuffer()!;
      gl.bindVertexArray(vao);
      gl.bindBuffer(gl.ARRAY_BUFFER, buf);
      gl.enableVertexAttribArray(0);
      gl.vertexAttribPointer(0, 3, gl.FLOAT, false, 28, 0);
      gl.enableVertexAttribArray(1);
      gl.vertexAttribPointer(1, 4, gl.FLOAT, false, 28, 12);
      return { vao, buf };
    };
    const { vao: lodVao, buf: lodBuf } = createVec3Vec4Stream();
    const { vao: lineVao, buf: lineBuf } = createVec3Vec4Stream();
    gl.bindVertexArray(null);
    const scene = createRenderTarget(gl);
    const bloomA = createRenderTarget(gl);
    const bloomB = createRenderTarget(gl);

    const bindUniforms = <K extends string>(prog: WebGLProgram, map: Record<K, string>) => {
      const out = {} as Record<K, WebGLUniformLocation | null>;
      for (const k in map) out[k] = gl.getUniformLocation(prog, map[k]);
      return out;
    };
    const layer = { vp: "uViewProj", center: "uWorldPos", scale: "uScale", fade: "uFade" } as const;
    const billboard = { ...layer, right: "uCamRight", up: "uCamUp" } as const;
    const uStrata = bindUniforms(progs.strata, {
      wells: "uGalaxyWells[0]", wellCount: "uGalaxyWellCount", meshRadius: "uMeshRadius",
      ...layer, distance: "uDistance", time: "uTime", dpr: "uDpr",
    });
    const uVolume = bindUniforms(progs.volume, {
      ...billboard, basis: "uBasis", eye: "uCamPos", pattern: "uPattern", winding: "uWinding", armStart: "uArmStart",
    });
    const uBloom = bindUniforms(progs.bloom, { source: "uSource", step: "uStep" });
    const uComposite = bindUniforms(progs.composite, { scene: "uScene", bloom: "uBloom" });
    const uSky = bindUniforms(progs.skybox, { right: "uCamRight", up: "uCamUp", fwd: "uCamFwd", aspect: "uAspect", tanHalfFov: "uTanHalfFov" });
    const uLod = bindUniforms(progs.lodPoint, {
      vp: "uViewProj", dpr: "uDpr", scale: "uPointScale", energy: "uPointEnergy",
      closeUp: "uCloseUpT", veil: "uVeilScale", whiteHot: "uWhiteHotScale",
    });
    const uBh = bindUniforms(progs.blackHole, { basis: "uBasis", vp: "uViewProj", right: "uCamRight", up: "uCamUp", worldPos: "uWorldPos", scale: "uScale", camPos: "uCamPos", radius: "uRadius", time: "uTime" });
    const uPl = bindUniforms(progs.planet, {
      vp: "uViewProj", right: "uCamRight", up: "uCamUp", worldPos: "uWorldPos", scale: "uScale",
      camPos: "uCamPos", lightDir: "uLightDir", radius: "uRadius", time: "uTime", seed: "uSeed",
      kind: "uKind", archetype: "uArchetype", status: "uStatus", quality: "uQuality", ringStyle: "uRingStyle",
    });
    const uLine = bindUniforms(progs.line, { vp: "uViewProj", energy: "uLineEnergy" });

    const wells = new Float32Array(8 * 4);
    let lineScratch: Float32Array<ArrayBuffer> = new Float32Array(1024);
    let distantScratch: Float32Array<ArrayBuffer> = new Float32Array(1024);
    let farScratch: Float32Array<ArrayBuffer> = new Float32Array(1024);
    const ensureFloatScratch = (cur: Float32Array<ArrayBuffer>, needed: number): Float32Array<ArrayBuffer> => {
      if (cur.length >= needed) return cur;
      let cap = cur.length || 1024;
      while (cap < needed) cap *= 2;
      return new Float32Array(cap);
    };
    const fillScratch = (scratch: Float32Array<ArrayBuffer>, src: readonly number[]): Float32Array<ArrayBuffer> => {
      const buf = ensureFloatScratch(scratch, src.length);
      for (let i = 0; i < src.length; i++) buf[i] = src[i]!;
      return buf;
    };
    const labelLayer = new CosmosLabelLayer();
    let draggingCamera = false;
    let lastCameraInputTs = -Infinity;
    let wasCameraActive = false;
    let lastSvgTs = 0;
    let lastSvgHoverId: string | null = null;
    let lastSvgSelectedId: string | null = null;
    let lastSvgHighlightId: string | null = null;
    let lastSvgPreviewKey = "";
    let lastSvgViewportKey = "";
    let lastFrozenKey = "";
    let tanHalfFov = TAN_HALF_FOV;
    let rafId = 0;
    let disposed = false;
    let lastMs = performance.now();
    let releasedProjectId: string | null = null;
    let targetMoved = false;

    const releaseProject = (cam: CameraState) => {
      cam.focusProjectId = null;
      cam.panOffset = [0, 0, 0];
      pivotRef.current.centering = false;
      pivotRef.current.ceiling = 0;
    };

    const releaseBodyPivot = (cam: CameraState) => {
      if (!cam.focusBodyId) {
        pivotRef.current.centering = false;
        pivotRef.current.ceiling = 0;
        return;
      }
      const sys = cam.focusProjectId ? stateRef.current.systemByProjectId.get(cam.focusProjectId) : null;
      cam.panOffset = sys ? difference(cam.target, galaxyOverviewTarget(sys, stateRef.current.simTime)) : [0, 0, 0];
      cam.focusBodyId = null;
      pivotRef.current.centering = false;
      pivotRef.current.ceiling = 0;
      setFocusedBodyId(null);
      setPreviewBodyId(null);
      emitScopeChange(stateRef.current.reportedScope, null);
    };
    releaseSelectedBodyRef.current = () => releaseBodyPivot(camRef.current);

    const renderFrame = (now: number, scheduleNext = true) => {
      if (disposed || document.hidden || (scheduleNext && stateRef.current.suspended)) {
        rafId = 0;
        return;
      }
      if (scheduleNext) {
        rafId = requestAnimationFrame(renderFrame);
      }
      const dt = Math.min(0.05, Math.max(0.001, (now - lastMs) / 1000));
      lastMs = now;

      const st = stateRef.current;
      const cam = camRef.current;
      const dpr = Math.min(window.devicePixelRatio || 1, 2);
      const { cssW, cssH } = canvasSizeRef.current;
      const isFrozen = st.paused && st.curTimeScale < 0.001 && !cam.fly && !pivotRef.current.centering;
      let frozenJustRendered = false;
      if (isFrozen) {
        const pb = previewBoxRef.current;
        const frozenKey = `${cam.yaw.toFixed(4)},${cam.pitch.toFixed(4)},${cam.distance.toFixed(3)},${cam.target[0].toFixed(2)},${cam.target[1].toFixed(2)},${cam.target[2].toFixed(2)},${cam.focusProjectId || ""},${cam.focusBodyId || ""},${st.simTime.toFixed(3)},${st.hoveredHit?.id || ""},${st.selectedId || ""},${st.highlightedGalaxyId || ""},${st.landingActive ? 1 : 0},${cssW}x${cssH},${st.galaxySystems.length},${pb ? `${pb.x},${pb.y},${pb.w},${pb.h}` : ""}`;
        if (frozenKey === lastFrozenKey) return;
        lastFrozenKey = frozenKey;
        frozenJustRendered = true;
      } else {
        lastFrozenKey = "";
      }
      const fbW = Math.max(1, Math.round(cssW * dpr));
      const fbH = Math.max(1, Math.round(cssH * dpr));
      if (canvas.width !== fbW || canvas.height !== fbH) {
        canvas.width = fbW;
        canvas.height = fbH;
      }
      const bw = Math.max(1, Math.ceil(fbW / 4)), bh = Math.max(1, Math.ceil(fbH / 4));
      if (!bloomA.bind(bw, bh) || !bloomB.bind(bw, bh) || !scene.bind(fbW, fbH)) {
        cancelAnimationFrame(rafId);
        rafId = 0;
        setWebglError("无法创建 WebGL2 渲染缓冲区，请切换到 2D 卡片拓扑图或卡片清单查看。");
        return;
      }

      // 1. Advance orbital simulation time
      const targetScale = st.paused ? 0 : 1;
      st.curTimeScale += (targetScale - st.curTimeScale) * Math.min(1, dt * 10);
      if (!st.reducedMotion) {
        st.simTime += dt * st.curTimeScale;
        if (st.landingActive && !cam.fly && !st.paused) cam.yaw += dt * 0.018;
      }

      // 2. Advance scalar camera flight first so distance-driven far dispersion stays 100% zero-lag synced
      const activeFly = cam.fly;
      let flyEase = 0;
      let flyFinished = false;
      if (activeFly) {
        const u = st.reducedMotion ? 1 : Math.max(0, Math.min(1, (now - activeFly.startT) / activeFly.dur));
        flyEase = activeFly.landingTransition
          ? 1 - Math.pow(1 - u, 5)
          : u < 0.5
            ? 16 * u * u * u * u * u
            : 1 - Math.pow(-2 * u + 2, 5) / 2;
        cam.yaw = activeFly.fromYaw + (activeFly.toYaw - activeFly.fromYaw) * flyEase;
        cam.pitch = activeFly.fromPitch + (activeFly.toPitch - activeFly.fromPitch) * flyEase;
        cam.distance = Math.exp(
          Math.log(Math.max(0.005, activeFly.fromDist)) * (1 - flyEase) +
            Math.log(Math.max(0.005, activeFly.toDist)) * flyEase,
        );
        flyFinished = u >= 1;
      }

      const spread: CosmosSpread = {
        planetFarT: smoothstep(165, 1150, cam.distance),
        moonFarT: smoothstep(220, 1050, cam.distance),
      };

      // 3. Evaluate exact 64-bit world positions for EVERY galaxy's real card bodies with live far dispersion
      const poses = new Map<string, { center: Vec3; basis: GalaxyBasis }>();
      const tiltWeight = smoothstep(2550, 4600, cam.distance);
      const worldByProject = new Map<string, Map<string, Vec3>>();
      for (const sys of st.galaxySystems) {
        const localPos = evaluateWorldPositions(sys.bodies, st.simTime, spread);
        const gc = evaluateUniverseGalaxyCenter(sys.galaxy, st.simTime);
        const pid = sys.galaxy.project.id;
        const basis = buildGalaxyOrientationBasis(sys.galaxy, tiltWeight, st.simTime);
        poses.set(pid, { center: gc, basis });
        const wpMap = new Map<string, Vec3>();
        for (const [id, p] of localPos) {
          wpMap.set(id, transformLocalToGalaxyWorld(p, gc, basis));
        }
        worldByProject.set(sys.galaxy.project.id, wpMap);
      }

      // 4. Resolve the moving endpoint on this same simulation tick, even during flight.
      const multiGalaxy = st.galaxySystems.length > 1;
      const universeUnlockDist = multiGalaxy
        ? Math.min(4300, st.universeOverviewDist * 0.66)
        : Math.max(2900, st.universeOverviewDist * 0.92);
      const galaxyLockDist = multiGalaxy
        ? Math.min(3400, st.universeOverviewDist * 0.52)
        : Math.max(2400, st.universeOverviewDist * 0.72);
      const focusedSystem = cam.focusProjectId && st.systemByProjectId.get(cam.focusProjectId);
      if (pivotRef.current.centering && !activeFly && cam.focusBodyId) {
        const k = Math.exp(-dt * 9.5);
        cam.panOffset[0] *= k;
        cam.panOffset[1] *= k;
        cam.panOffset[2] *= k;
        if (Math.hypot(cam.panOffset[0], cam.panOffset[1], cam.panOffset[2]) < 0.25) {
          cam.panOffset = [0, 0, 0];
          pivotRef.current.centering = false;
        }
      }
      if (!activeFly && cam.focusBodyId && focusedSystem) {
        const body = focusedSystem.bodyById.get(cam.focusBodyId);
        const pulledAway = !pivotRef.current.centering && Math.hypot(...cam.panOffset) > Math.max(80, cam.distance * 0.95);
        const baseLimit = body?.tier === 3 ? 140 : body?.tier === 2 ? 380 : 780;
        if (pivotRef.current.ceiling > baseLimit) {
          pivotRef.current.ceiling = Math.min(pivotRef.current.ceiling, Math.max(baseLimit, cam.distance * 1.45));
        }
        const limit = Math.min(universeUnlockDist * 0.96, Math.max(baseLimit, pivotRef.current.ceiling));
        if (!body || pulledAway || cam.distance > limit) {
          // Rebase the displayed target before zoom-dependent orbital spread moves the old anchor.
          let parent = body;
          while (parent && parent.tier >= 2 && cam.distance > (parent.tier === 3 ? 140 : 380)) {
            parent = parent.parentId ? focusedSystem.bodyById.get(parent.parentId) : undefined;
          }
          cam.focusBodyId = !pulledAway && parent && cam.distance <= 780 ? parent.id : null;
          pivotRef.current.centering = false;
          pivotRef.current.ceiling = 0;
          const anchor = cam.focusBodyId && worldByProject.get(focusedSystem.galaxy.project.id)?.get(cam.focusBodyId);
          cam.panOffset = difference(cam.target, anchor || galaxyOverviewTarget(focusedSystem, st.simTime));
          targetMoved = true;
          setFocusedBodyId(cam.focusBodyId);
          setPreviewBodyId(null);
          emitScopeChange("galaxy", cam.focusBodyId);
        }
      }
      const want = focusedSystem
        ? cam.focusBodyId
          ? worldByProject.get(focusedSystem.galaxy.project.id)?.get(cam.focusBodyId)
          : galaxyOverviewTarget(focusedSystem, st.simTime)
        : null;
      if (activeFly) {
        const endTarget = want ?? activeFly.toTargetStatic;
        cam.target[0] = activeFly.fromTarget[0] + (endTarget[0] - activeFly.fromTarget[0]) * flyEase;
        cam.target[1] = activeFly.fromTarget[1] + (endTarget[1] - activeFly.fromTarget[1]) * flyEase;
        cam.target[2] = activeFly.fromTarget[2] + (endTarget[2] - activeFly.fromTarget[2]) * flyEase;
        if (flyFinished) cam.fly = null;
      } else if (want) {
        // A late graph can change the overview height. Keep the explored world altitude.
        if (!cam.focusBodyId && hasUserExploredRef.current) cam.panOffset[1] = cam.target[1] - want[1];
        cam.target = [want[0] + cam.panOffset[0], want[1] + cam.panOffset[1], want[2] + cam.panOffset[2]];
      }

      // 5. Seamless continuous wheel-zoom scope detection (no fake fade swaps!)

      if (!st.landingActive && !cam.fly && st.galaxySystems.length > 0) {
        if (cam.distance > universeUnlockDist) {
          if (cam.focusProjectId) releaseProject(cam);
          releasedProjectId = null;
          if (st.reportedScope !== "universe") {
            initialUniverseAlignedRef.current = true;
            st.reportedScope = "universe";
            setPreviewBodyId(null);
            emitScopeChange("universe", null);
          }
        } else if (!cam.focusBodyId) {
          if (targetMoved && focusedSystem && Math.hypot(...cam.panOffset) > focusedSystem.galaxy.radius * 1.45) {
            releasedProjectId = cam.focusProjectId;
            releaseProject(cam);
          }
          if (cam.distance < galaxyLockDist) {
            let nearest = st.galaxySystems[0];
            let nearestDist = Infinity;
            for (const sys of st.galaxySystems) {
              const center = poses.get(sys.galaxy.project.id)!.center;
              const dist = Math.hypot(...difference(center, cam.target));
              if (dist < nearestDist) {
                nearestDist = dist;
                nearest = sys;
              }
            }
            const id = nearest.galaxy.project.id;
            if (id !== cam.focusProjectId && nearestDist < Math.max(nearest.galaxy.radius * 2.2, 1850)) {
              const offset = difference(cam.target, galaxyOverviewTarget(nearest, st.simTime));
              // The capture and release bands overlap. Don't immediately reattach on the way out.
              if (id !== releasedProjectId || Math.hypot(...offset) <= nearest.galaxy.radius * 1.45) {
                releasedProjectId = null;
                cam.focusProjectId = id;
                cam.panOffset = offset;
                st.reportedScope = "galaxy";
                setHighlightedGalaxyId(null);
                if (id !== st.activeProjectId) callbacksRef.current.onSelectProject(id);
                emitScopeChange("galaxy", null);
              }
            }
          }
        }
      }

      targetMoved = false;
      const zoomOutT = smoothstep(1800, 5600, cam.distance);
      const farExtraT = smoothstep(7500, 18000, cam.distance);
      const landingFade = st.landingActive ? 0 : activeFly?.landingTransition ? flyEase : 1;
      const landingAmount = st.landingActive ? (activeFly?.landingTransition ? flyEase : 1) : 1 - landingFade;
      const universeHudAlpha = landingFade * smoothstep(3200, 4350, cam.distance);
      const orbitFade = 1 - smoothstep(3500, 4400, cam.distance);

      // Camera-relative origin shifting in 64-bit JS floats
      const origin: Vec3 = [cam.target[0], cam.target[1], cam.target[2]];
      const cosP = Math.cos(cam.pitch), sinP = Math.sin(cam.pitch);
      const cosY = Math.cos(cam.yaw), sinY = Math.sin(cam.yaw);
      const relCamPos: Vec3 = [
        cam.distance * cosP * sinY,
        cam.distance * sinP,
        cam.distance * cosP * cosY,
      ];
      const fwdLen = Math.hypot(relCamPos[0], relCamPos[1], relCamPos[2]) || 1;
      const camFwd: Vec3 = [-relCamPos[0] / fwdLen, -relCamPos[1] / fwdLen, -relCamPos[2] / fwdLen];
      const rx = -camFwd[2], rz = camFwd[0];
      const rLen = Math.hypot(rx, rz) || 1;
      const camRight: Vec3 = [rx / rLen, 0, rz / rLen];
      const camUp: Vec3 = [
        camRight[1] * camFwd[2] - camRight[2] * camFwd[1],
        camRight[2] * camFwd[0] - camRight[0] * camFwd[2],
        camRight[0] * camFwd[1] - camRight[1] * camFwd[0],
      ];

      const aspect = cssW / Math.max(1, cssH);
      const near = Math.max(0.0002, cam.distance * 0.02);
      const far = Math.max(90000, cam.distance * 40);
      const view = mat4LookAt(relCamPos, [0, 0, 0], [0, 1, 0]);
      const portrait = aspect < 1;
      const panorama = zoomOutT;
      tanHalfFov = TAN_HALF_FOV;
      let shiftX = 0;
      let shiftY = (portrait ? -0.12 : -0.14) * panorama;

      // Fit the rotating cover to the space beside (or above) the editorial column.
      if (landingAmount > 0 && st.galaxySystems.length) {
        let left = Infinity, right = -Infinity, top = -Infinity, bottom = Infinity;
        for (const { galaxy } of st.galaxySystems) {
          const { center } = poses.get(galaxy.project.id)!;
          const x = center[0] - origin[0], y = center[1] - origin[1], z = center[2] - origin[2];
          const depth = Math.max(1, cam.distance - (view[2] * x + view[6] * y + view[10] * z));
          const cx = (view[0] * x + view[8] * z) / depth;
          const cy = (view[1] * x + view[5] * y + view[9] * z) / depth;
          const radius = galaxy.radius / Math.max(1, depth - galaxy.radius);
          left = Math.min(left, cx - radius);
          right = Math.max(right, cx + radius);
          bottom = Math.min(bottom, cy - radius);
          top = Math.max(top, cy + radius);
        }
        const fit = Math.max(
          tanHalfFov,
          (right - left) / (aspect * (portrait ? 1.84 : 1.20)),
          (top - bottom) / (portrait ? 0.68 : 1.4),
        );
        tanHalfFov += (fit - tanHalfFov) * landingAmount;
        shiftX += ((left + right) / (2 * fit * aspect) - (portrait ? 0 : 0.29) - shiftX) * landingAmount;
        shiftY += ((top + bottom) / (2 * fit) - (portrait ? 0.48 : 0.04) - shiftY) * landingAmount;
      }
      const proj = mat4Perspective(tanHalfFov, aspect, near, far);
      proj[8] = shiftX;
      proj[9] = shiftY;
      const vp = mat4Mul(proj, view);
      const apex = projectRelToScreen(difference(BASIN_APEX, origin), vp, cssW, cssH);
      const galaxyAnchors: GalaxyAnchor[] = st.galaxySystems.map(sys => {
        const world = poses.get(sys.galaxy.project.id)!.center;
        const projPt = projectRelToScreen(difference(world, origin), vp, cssW, cssH);
        const hitR = Math.min(260, Math.max(42, (sys.galaxy.radius / Math.max(1, projPt.w)) * (cssH / (2 * tanHalfFov))));
        return { projectId: sys.galaxy.project.id, world, x: projPt.x, y: projPt.y, visible: projPt.visible, hitR };
      });
      frameRef.current = { cssW, cssH, apex, galaxyAnchors, universeUnlockDist };
      const timeSec = st.simTime;

      gl.disable(gl.DEPTH_TEST);
      gl.disable(gl.BLEND);

      // PASS 1: Pure Deep-Space Obsidian Skybox (ZERO fake white star dots!)
      gl.useProgram(progs.skybox);
      gl.bindVertexArray(skyVao);
      gl.uniform3fv(uSky.right, camRight);
      gl.uniform3fv(uSky.up, camUp);
      gl.uniform3fv(uSky.fwd, camFwd.map((v, i) =>
        v + tanHalfFov * (shiftX * aspect * camRight[i] + shiftY * camUp[i]),
      ));
      gl.uniform1f(uSky.aspect, aspect);
      gl.uniform1f(uSky.tanHalfFov, tanHalfFov);
      gl.drawArrays(gl.TRIANGLES, 0, 3);

      gl.enable(gl.BLEND);

      const hits: ScreenHit[] = [];

      const lineVerts: number[] = [];
      const pushLineSeg = (a: Vec3, b: Vec3, r: number, g: number, bl: number, al: number) => {
        lineVerts.push(a[0], a[1], a[2], r, g, bl, al, b[0], b[1], b[2], r, g, bl, al);
      };
      const drawLines = (energy: number) => {
        if (!lineVerts.length) return;
        gl.blendFunc(gl.SRC_ALPHA, gl.ONE_MINUS_SRC_ALPHA);
        gl.useProgram(progs.line);
        gl.bindVertexArray(lineVao);
        gl.bindBuffer(gl.ARRAY_BUFFER, lineBuf);
        gl.bufferData(gl.ARRAY_BUFFER, (lineScratch = fillScratch(lineScratch, lineVerts)).subarray(0, lineVerts.length), gl.DYNAMIC_DRAW);
        gl.uniformMatrix4fv(uLine.vp, false, vp);
        gl.uniform1f(uLine.energy, energy);
        gl.drawArrays(gl.LINES, 0, lineVerts.length / 7);
        lineVerts.length = 0;
      };

      // Single continuous spacetime manifold across L1–L2 (no dual-mesh swap).
      const manifoldFade = smoothstep(220, 620, cam.distance);
      const closeFade = smoothstep(120, 490, cam.distance);
      const relative = (p: Vec3): Vec3 => [p[0] - origin[0], p[1] - origin[1], p[2] - origin[2]];
      const basinSize = UNIVERSE_REF_BASIN_SCALE;
      const primordialCenter = relative(UNIVERSE_ORIGIN_POS);
      if (manifoldFade > 0.005) {
        gl.blendFunc(gl.SRC_ALPHA, gl.ONE_MINUS_SRC_ALPHA);
        gl.useProgram(progs.strata);
        gl.bindVertexArray(skyVao);
        gl.uniformMatrix4fv(uStrata.vp, false, vp);
        gl.uniform3fv(uStrata.center, primordialCenter);
        gl.uniform1f(uStrata.scale, basinSize);
        gl.uniform1f(uStrata.fade, manifoldFade);
        gl.uniform1f(uStrata.distance, cam.distance);
        gl.uniform1f(uStrata.dpr, dpr);
        gl.uniform1f(uStrata.time, timeSec);
        const count = Math.min(8, st.galaxySystems.length);
        for (let i = 0; i < count; ++i) {
          const { galaxy } = st.galaxySystems[i]!;
          const { center } = poses.get(galaxy.project.id)!;
          wells[i * 4] = center[0] - UNIVERSE_ORIGIN_POS[0];
          wells[i * 4 + 1] = center[2] - UNIVERSE_ORIGIN_POS[2];
          wells[i * 4 + 2] = galaxy.radius;
          wells[i * 4 + 3] = galaxy.radius / basinSize * 1.35;
        }
        gl.uniform1i(uStrata.wellCount, count);
        if (count) gl.uniform4fv(uStrata.wells, wells);
        gl.uniform1f(uStrata.meshRadius, Math.max(3, st.universeOverviewDist * 1.5 / basinSize));
        gl.drawArraysInstanced(gl.TRIANGLE_STRIP, 0, 514, 128);
      }
      const volBoost = smoothstep(2200, 5400, cam.distance);
      for (const sys of st.galaxySystems) {
        const pid = sys.galaxy.project.id;
        const fade = closeFade;
        if (fade <= 0) continue;
        const { center, basis } = poses.get(pid)!;
        const rel = relative(center);
        const size = Math.max(300, sys.maxStarR);

        if (sys.tier1StarCount === 0) continue;
        gl.blendFunc(gl.ONE, gl.ONE_MINUS_SRC_ALPHA);
        gl.useProgram(progs.volume);
        gl.bindVertexArray(quadVao);
        gl.uniformMatrix4fv(uVolume.vp, false, vp);
        gl.uniform3fv(uVolume.center, rel);
        gl.uniform3fv(uVolume.eye, relCamPos);
        gl.uniform3fv(uVolume.right, camRight);
        gl.uniform3fv(uVolume.up, camUp);
        gl.uniformMatrix3fv(uVolume.basis, false, basis.flat());
        gl.uniform1f(uVolume.scale, size);
        const bulgeCount = Math.min(72, Math.max(8, Math.round(sys.tier1StarCount * 0.26)));
        const distToVol = Math.hypot(rel[0] - relCamPos[0], rel[1] - relCamPos[1], rel[2] - relCamPos[2]);
        const isDistantVol = pid !== st.activeProjectId && orbitFade > 0.05;
        const distantVolDim = isDistantVol ? 1 - 0.42 * orbitFade * smoothstep(2800, 7200, distToVol) : 1;
        gl.uniform1f(uVolume.armStart, Math.min(190, (145 + Math.sqrt(bulgeCount) * 23) * 0.62) / size);
        gl.uniform1f(uVolume.pattern, st.simTime * GALAXY_PATTERN_SPEED);
        gl.uniform1f(uVolume.winding, SPIRAL_WINDING);
        gl.uniform1f(uVolume.fade, fade * (0.86 + 0.36 * volBoost) * distantVolDim);
        gl.drawArrays(gl.TRIANGLES, 0, 6);
      }

      // PASS 2: Orbits and dependency arcs
      const activeSys = st.systemByProjectId.get(st.activeProjectId) || null;
      const activeWorldPos = activeSys ? worldByProject.get(activeSys.galaxy.project.id) : null;
      const activeFocusedBody = activeSys && cam.focusProjectId === st.activeProjectId && cam.focusBodyId
        ? activeSys.bodyById.get(cam.focusBodyId) || null : null;
      const hoveredGalaxyId = st.hoveredHit?.kind === "galaxy" ? st.hoveredHit.id : null;
      const hoveredBody = st.hoveredHit?.kind === "body" ? st.hoveredHit : null;
      const activeHover = hoveredBody?.projectId === st.activeProjectId ? hoveredBody.id : null;
      const isHotBody = (pid: string, id: string) =>
        (pid === hoveredBody?.projectId && id === hoveredBody.id) || (pid === st.activeProjectId && id === st.selectedId);
      const focusedBlackHole = activeFocusedBody?.visualKind === "blackhole";
      const closeUpT = focusedBlackHole ? 1 - smoothstep(115, 180, cam.distance) : 0;
      const activeFocusTier1Id =
        activeFocusedBody && activeSys
          ? activeFocusedBody.tier === 1
            ? activeFocusedBody.id
            : activeFocusedBody.tier === 2
              ? activeFocusedBody.parentId
              : activeFocusedBody.tier === 3
                ? activeSys.bodyById.get(activeFocusedBody.parentId || "")?.parentId || null
                : null
          : null;
      const activeFocusTier2Id =
        activeFocusedBody
          ? activeFocusedBody.tier === 2
            ? activeFocusedBody.id
            : activeFocusedBody.tier === 3
              ? activeFocusedBody.parentId
              : null
          : null;

      if (orbitFade > 0.02 && activeSys && activeWorldPos) {
        const tier1Kids = activeFocusTier1Id ? activeSys.childrenByParent.get(activeFocusTier1Id) || [] : [];
        const tier1OutermostId =
          tier1Kids.length > 10
            ? tier1Kids.reduce((best, k) => (k.orbitR > best.orbitR ? k : best), tier1Kids[0]!).id
            : null;
        const tier2Moons = activeFocusTier2Id ? activeSys.childrenByParent.get(activeFocusTier2Id) || [] : [];

        for (const b of activeSys.bodies) {
          if (b.orbitR <= 0 || !b.parentId) continue;
          const showTier2Orbit =
            cam.distance <= 440 &&
            Boolean(activeFocusTier1Id) &&
            b.tier === 2 &&
            b.parentId === activeFocusTier1Id &&
            (tier1Kids.length <= 10 || b.id === tier1OutermostId);
          const showTier3Orbit =
            cam.distance <= 85 &&
            Boolean(activeFocusTier2Id) &&
            b.tier === 3 &&
            b.parentId === activeFocusTier2Id &&
            tier2Moons.length <= 6;
          const showTier1Highlight =
            b.tier === 1 &&
            b.id !== cam.focusBodyId &&
            cam.distance >= 480 &&
            (b.id === activeHover || b.id === st.selectedId);
          const showThisOrbit = b.tier === 1
            ? showTier1Highlight
            : showTier2Orbit ||
              showTier3Orbit ||
              b.id === activeHover ||
              b.id === st.selectedId;
          if (!showThisOrbit) continue;

          const pPos = activeWorldPos.get(b.parentId);
          if (!pPos) continue;
          const effOrbitR = effectiveOrbitRadius(b, spread);
          const relP: Vec3 = [pPos[0] - origin[0], pPos[1] - origin[1], pPos[2] - origin[2]];
          const segs = b.tier === 1 ? 96 : 72;
          const isHighlighted = b.id === activeHover || b.id === st.selectedId;
          const tier1Fade = b.tier === 1 ? smoothstep(480, 900, cam.distance) * 0.5 : 1;
          const alpha = (isHighlighted ? 0.22 : 0.068) * orbitFade * tier1Fade;
          const cylY = b.orbitY ?? 0;
          const basis = poses.get(st.activeProjectId)!.basis;
          const evalOrbitPoint = (a: number): Vec3 => transformLocalToGalaxyWorld(
            [Math.cos(a) * effOrbitR, cylY, Math.sin(a) * effOrbitR],
            relP, basis,
          );
          let prev = evalOrbitPoint(0);
          for (let s = 1; s <= segs; s++) {
            const cur = evalOrbitPoint((s / segs) * Math.PI * 2);
            pushLineSeg(prev, cur, 0.88, 0.90, 0.96, alpha);
            prev = cur;
          }
        }

        const activeArcTarget = activeHover || st.selectedId;
        if (activeArcTarget) {
          for (const e of activeSys.edges) {
            if (e.source !== activeArcTarget && e.target !== activeArcTarget) continue;
            const pa = activeWorldPos.get(e.source);
            const pb = activeWorldPos.get(e.target);
            if (!pa || !pb) continue;
            const ra: Vec3 = [pa[0] - origin[0], pa[1] - origin[1], pa[2] - origin[2]];
            const rb: Vec3 = [pb[0] - origin[0], pb[1] - origin[1], pb[2] - origin[2]];
            const span = Math.hypot(rb[0] - ra[0], rb[1] - ra[1], rb[2] - ra[2]);
            const longSpanFade =
              activeFocusedBody && !focusedBlackHole
                ? 1 - 0.82 * smoothstep(cam.distance * 1.6, cam.distance * 3.6, span)
                : 1;
            const lift = Math.min(span * 0.22, 160);
            const mid: Vec3 = [(ra[0] + rb[0]) * 0.5, (ra[1] + rb[1]) * 0.5 + lift, (ra[2] + rb[2]) * 0.5];
            const isUpstream = e.target === activeArcTarget;
            const ar = isUpstream ? 0.45 : 0.95;
            const ag = isUpstream ? 0.78 : 0.85;
            const ab = isUpstream ? 1.0 : 0.55;
            let prev = ra;
            for (let k = 1; k <= 18; k++) {
              const t = k / 18;
              const inv = 1 - t;
              const cur: Vec3 = [
                inv * inv * ra[0] + 2 * inv * t * mid[0] + t * t * rb[0],
                inv * inv * ra[1] + 2 * inv * t * mid[1] + t * t * rb[1],
                inv * inv * ra[2] + 2 * inv * t * mid[2] + t * t * rb[2],
              ];
              pushLineSeg(
                prev,
                cur,
                ar,
                ag,
                ab,
                0.42 * orbitFade * longSpanFade * (focusedBlackHole ? 0.34 * (1 - 0.87 * closeUpT) : 1),
              );
              prev = cur;
            }
          }
        }

        drawLines(1 - 0.35 * zoomOutT);
      }

      // PASS 3 & 4: Unified Continuous 3-Tier Distance LOD Over ALL Galaxies' REAL Card Bodies!
      const farPointData: number[] = [];
      const distantPointData: number[] = [];
      const drawList: {
        body: CosmosBody;
        galaxyCenter: Vec3;
        basis: GalaxyBasis;
        worldMap: Map<string, Vec3>;
        relPos: Vec3;
        dist: number;
        pxR: number;
        quality: 1 | 2;
        bhScaleBoost: number;
      }[] = [];

      const inStarView = cam.distance <= 420;
      const inPlanetView = cam.distance <= 85;
      const farGlowT = smoothstep(380, 1800, cam.distance) * (1 - 0.54 * zoomOutT);
      const activeBhOverviewBoost = 1.0 + 0.34 * smoothstep(260, 1800, cam.distance);

      for (const sys of st.galaxySystems) {
        const pid = sys.galaxy.project.id;
        const isActiveGalaxy = pid === st.activeProjectId;
        const focusTier1Id = isActiveGalaxy && inStarView ? activeFocusTier1Id : null;
        const focusPlanetId = isActiveGalaxy && inPlanetView ? activeFocusTier2Id : null;
        const { center, basis } = poses.get(pid)!;
        const wpMap = worldByProject.get(pid);
        if (!wpMap) continue;

        let galaxyHit: ScreenHit | undefined;
        let maxScreenDist = 0;
        const relG = relative(center);
        const distToGalaxy = Math.hypot(...difference(relG, relCamPos));
        const pickBodies = !st.landingActive && orbitFade > 0.05 &&
          (pid === cam.focusProjectId || distToGalaxy <= Math.max(sys.galaxy.radius * 3.4, 3400));
        if (!st.landingActive && (universeHudAlpha > 0.05 || distToGalaxy > sys.galaxy.radius * 1.55)) {
          const pg = projectRelToScreen(relG, vp, cssW, cssH);
          if (pg.visible) {
            galaxyHit = {
              kind: "galaxy",
              world: center,
              id: pid,
              projectId: pid,
              label: sys.galaxy.project.title,
              x: pg.x,
              y: pg.y,
              hitR: 0,
              depth: pg.w,
              labelAlpha: universeHudAlpha,
              statusColor: sys.galaxy.project.status === "COMPLETED" ? "#4FA893" : sys.galaxy.project.status === "ARCHIVED" ? "#9AA3B2" : "#7EA6C2",
              inFocusedGroup: true,
              loadingGraph: sys.bodies.length <= 1 && sys.galaxy.project.totalCards > 1,
              galaxy: sys.galaxy,
            };
          }
        }

        const sysBhBoost = isActiveGalaxy ? activeBhOverviewBoost : 1.0;

        for (const b of sys.bodies) {
          const wp = wpMap.get(b.id);
          if (!wp) continue;
          const relPos: Vec3 = [wp[0] - origin[0], wp[1] - origin[1], wp[2] - origin[2]];
          if (galaxyHit) {
            const p = projectRelToScreen(relPos, vp, cssW, cssH);
            if (p.visible && p.x >= 0 && p.x <= cssW && p.y >= 0 && p.y <= cssH) {
              maxScreenDist = Math.max(maxScreenDist, Math.hypot(p.x - galaxyHit.x, p.y - galaxyHit.y));
            }
          }
          const dist = Math.max(
            0.0005,
            Math.hypot(relPos[0] - relCamPos[0], relPos[1] - relCamPos[1], relPos[2] - relCamPos[2]),
          );
          const visualR =
            b.visualKind === "blackhole"
              ? b.baseR * sysBhBoost * 13.5
              : b.visualKind === "whitehole"
                ? b.baseR * 5.2
                : b.baseR;
          const pxR = (visualR * cssH) / (2 * dist * tanHalfFov);

          const isBh = b.visualKind === "blackhole";
          const isWh = b.visualKind === "whitehole";
          const renderAsPoint = (closeUpT > 0 && !isBh) || (isBh
            ? (!isActiveGalaxy && pxR < 9.0) || pxR < 1.8
            : isWh
              ? pxR < 2.6
              : b.isSupergiant
                ? pxR < 6.8
                : b.tier === 1 && b.visualKind === "star"
                  ? pxR < 4.2
                  : b.visualKind === "crystal" || b.tier >= 2
                    ? pxR < 2.8
                    : pxR < 2.4);

          if (renderAsPoint) {
            const isDistantGalaxyStar = !isActiveGalaxy && dist >= 2600;
            let rgb: Vec3;
            let ptSz: number;
            if (isDistantGalaxyStar) {
              const distShrink = 1 - 0.35 * smoothstep(2600, 9000, dist);
              if (isBh) {
                rgb = [0.14, 0.126, 0.106];
                ptSz = 3.2;
              } else if (isWh) {
                rgb = [1.0, 0.94, 0.84];
                ptSz = 5.4 * distShrink;
              } else {
                rgb = statusPointRgb(b.node?.status || "blocked", b.archetype, b.visualKind, b.seed);
                if (b.tier === 1 && b.isSupergiant) {
                  ptSz = 5.8 * distShrink;
                } else if (b.tier === 1) {
                  const starScale = Math.max(0, Math.min(1, (b.baseR - 1.8) / 2.2));
                  ptSz = (3.2 + starScale * 1.4) * distShrink;
                } else if (b.visualKind === "crystal" || b.tier === 2) {
                  ptSz = 2.6 * distShrink;
                } else {
                  ptSz = 2.2;
                }
              }
              distantPointData.push(relPos[0], relPos[1], relPos[2], rgb[0], rgb[1], rgb[2], Math.max(2.2, ptSz));
            } else {
              if (isBh) {
                rgb = [0.14, 0.126, 0.106];
                ptSz = 6.5;
              } else if (isWh) {
                rgb = [1.0, 0.96, 0.88];
                ptSz = -(24.0 + 16.0 * farGlowT);
              } else if (b.visualKind === "crystal") {
                rgb = statusPointRgb(b.node?.status || "blocked", b.archetype, b.visualKind, b.seed);
                ptSz = 5.6 + 2.8 * farGlowT;
              } else {
                rgb = statusPointRgb(b.node?.status || "blocked", b.archetype, b.visualKind, b.seed);
                if (b.tier === 1 && b.isSupergiant) {
                  ptSz = -(18.0 + Math.min(8.0, pxR * 2.5) + 30.0 * farGlowT);
                } else if (b.tier === 1) {
                  const starScale = Math.max(0, Math.min(1, (b.baseR - 1.8) / 2.2));
                  ptSz = 8.0 + starScale * 5.5 + (14.0 + starScale * 14.0) * farGlowT;
                } else if (b.tier === 2) {
                  ptSz = 5.4 + 3.8 * farGlowT;
                } else {
                  ptSz = 4.4 + 2.8 * farGlowT;
                }
              }
              farPointData.push(relPos[0], relPos[1], relPos[2], rgb[0], rgb[1], rgb[2], ptSz);
            }
          } else {
            const quality: 1 | 2 = isBh || isWh || pxR >= 5.2 ? 2 : 1;
            drawList.push({
              body: b,
              galaxyCenter: center,
              basis,
              worldMap: wpMap,
              relPos,
              dist,
              pxR,
              quality,
              bhScaleBoost: sysBhBoost,
            });
          }

          // Preserve the cluster hierarchy independently in each nearby system.
          if (pickBodies) {
            let canPickBody = false;
            let childrenFoldedIntoCluster = false;

            if (isBh) {
              canPickBody = true;
            } else if (isWh) {
              canPickBody = true;
              const crystalsUnlocked =
                (isActiveGalaxy && activeFocusedBody?.id === b.id && cam.distance <= 340) || dist <= 220;
              childrenFoldedIntoCluster = !crystalsUnlocked;
            } else if (b.tier === 1 && b.visualKind === "crystal") {
              const isGalaxyCenterChild = !b.parentId || b.parentId === sys.bodies[0]?.id;
              canPickBody =
                isGalaxyCenterChild ||
                (isActiveGalaxy && activeFocusedBody?.id === b.parentId && cam.distance <= 460) ||
                focusTier1Id === b.id ||
                dist <= 280;
              if (canPickBody) {
                const planetsUnlocked =
                  (inStarView && focusTier1Id === b.id) ||
                  (!focusTier1Id && cam.distance <= 240 && dist <= 300);
                childrenFoldedIntoCluster = !planetsUnlocked;
              }
            } else if (b.tier === 1 && b.visualKind === "star") {
              canPickBody = true;
              const planetsUnlocked =
                (inStarView && focusTier1Id === b.id) ||
                (!focusTier1Id && cam.distance <= 240 && dist <= 300);
              childrenFoldedIntoCluster = !planetsUnlocked;
            } else if (b.tier === 2) {
              canPickBody = Boolean(
                (inStarView && focusTier1Id === b.parentId) ||
                  (!focusTier1Id && cam.distance <= 240 && dist <= 300),
              );
              if (canPickBody) {
                const moonsUnlocked =
                  (inPlanetView && focusPlanetId === b.id) ||
                  (!focusPlanetId && cam.distance <= 52 && dist <= 64);
                childrenFoldedIntoCluster = !moonsUnlocked;
              }
            } else {
              canPickBody = Boolean(
                (inPlanetView && focusPlanetId === b.parentId) ||
                  (!focusPlanetId && cam.distance <= 52 && dist <= 64),
              );
            }

            if (canPickBody) {
              const projPt = projectRelToScreen(relPos, vp, cssW, cssH);
              if (projPt.visible) {
                const kids = sys.childrenByParent.get(b.id) || [];
                let hitR: number;
                if (childrenFoldedIntoCluster && kids.length > 0) {
                  const maxClusterWorldR =
                    kids.reduce((m, k) => Math.max(m, effectiveOrbitRadius(k, spread)), 0) +
                    (b.tier === 1 ? 16 : 0);
                  const clusterPxR = (maxClusterWorldR * cssH) / (2 * dist * tanHalfFov);
                  if (b.tier <= 1) {
                    hitR = Math.max(16, Math.min(36, clusterPxR * 0.58 + 6));
                  } else {
                    hitR = Math.max(14, Math.min(44, clusterPxR * 1.12 + 5));
                  }
                } else {
                  hitR = Math.max(b.tier <= 1 ? 14 : 12, Math.min(42, pxR * 1.18));
                }

                const inFocusedGroup = focusPlanetId
                  ? b.id === focusPlanetId || b.parentId === focusPlanetId
                  : focusTier1Id
                    ? b.id === focusTier1Id || b.parentId === focusTier1Id
                    : true;

                const isHot = isHotBody(pid, b.id);
                const rawAlpha = isHot
                  ? 1
                  : focusPlanetId
                    ? b.id === focusPlanetId || b.parentId === focusPlanetId
                      ? 0.86
                      : 0
                    : focusTier1Id
                      ? b.id === focusTier1Id || b.parentId === focusTier1Id
                        ? 0.86
                        : 0
                      : b.tier === 0
                        ? 0.82
                        : sys.landmarkIds.has(b.id)
                          ? 0.76
                          : 0;
                const stMeta = b.node ? CARD_STATUS_META[b.node.status] : undefined;
                hits.push({
                  kind: "body",
                  world: wp,
                  id: b.id,
                  projectId: pid,
                  label: b.label,
                  x: projPt.x,
                  y: projPt.y,
                  hitR,
                  visualR: pxR,
                  depth: dist,
                  labelAlpha: rawAlpha * orbitFade,
                  statusColor: stMeta?.color || "#A1A1AA",
                  tier: b.tier,
                  inFocusedGroup,
                });
              }
            }
          }
        }
        if (galaxyHit) {
          galaxyHit.visualR = Math.max(36, Math.min(138, maxScreenDist + 14));
          galaxyHit.hitR = Math.max(64, Math.min(180, galaxyHit.visualR * 1.12));
          hits.push(galaxyHit);
        }
      }

      // PASS 3: Additive HDR starlight from real card point sprites (distant background galaxies first at attenuated energy)
      if (distantPointData.length > 0) {
        gl.blendFunc(gl.ONE, gl.ONE);
        gl.useProgram(progs.lodPoint);
        gl.bindVertexArray(lodVao);
        gl.bindBuffer(gl.ARRAY_BUFFER, lodBuf);
        gl.bufferData(gl.ARRAY_BUFFER, (distantScratch = fillScratch(distantScratch, distantPointData)).subarray(0, distantPointData.length), gl.DYNAMIC_DRAW);
        gl.uniformMatrix4fv(uLod.vp, false, vp);
        gl.uniform1f(uLod.dpr, dpr);
        gl.uniform1f(uLod.closeUp, closeUpT);
        gl.uniform1f(uLod.scale, 0.85);
        gl.uniform1f(uLod.energy, (0.36 - 0.08 * farExtraT) * (1 - 0.25 * orbitFade));
        gl.uniform1f(uLod.veil, 0.16);
        gl.uniform1f(uLod.whiteHot, 0.20);
        gl.drawArrays(gl.POINTS, 0, distantPointData.length / 7);
      }
      if (farPointData.length > 0) {
        gl.blendFunc(gl.ONE, gl.ONE);
        gl.useProgram(progs.lodPoint);
        gl.bindVertexArray(lodVao);
        gl.bindBuffer(gl.ARRAY_BUFFER, lodBuf);
        gl.bufferData(gl.ARRAY_BUFFER, (farScratch = fillScratch(farScratch, farPointData)).subarray(0, farPointData.length), gl.DYNAMIC_DRAW);
        gl.uniformMatrix4fv(uLod.vp, false, vp);
        gl.uniform1f(uLod.dpr, dpr);
        gl.uniform1f(uLod.closeUp, closeUpT);
        gl.uniform1f(uLod.scale, 1 - 0.48 * zoomOutT - 0.08 * farExtraT);
        gl.uniform1f(uLod.energy, 1 - 0.56 * zoomOutT - 0.10 * farExtraT);
        gl.uniform1f(uLod.veil, 1 - 0.64 * zoomOutT);
        gl.uniform1f(uLod.whiteHot, 1 - 0.65 * zoomOutT);
        gl.drawArrays(gl.POINTS, 0, farPointData.length / 7);
      }

      // PASS 4: Back-to-Front Painter's Sort for Tier-1 (2D) & Tier-0 (Full 3D) Bodies + Black Holes
      drawList.sort((a, b) => b.dist - a.dist);
      gl.blendFunc(gl.ONE, gl.ONE_MINUS_SRC_ALPHA);
      gl.bindVertexArray(quadVao);

      for (const item of drawList) {
        const { body, galaxyCenter, worldMap, relPos, quality, bhScaleBoost } = item;
        if (body.visualKind === "blackhole") {
          const effBhR = body.baseR * bhScaleBoost;
          gl.useProgram(progs.blackHole);
          gl.uniformMatrix4fv(uBh.vp, false, vp);
          gl.uniform3fv(uBh.right, camRight);
          gl.uniform3fv(uBh.up, camUp);
          gl.uniform3fv(uBh.worldPos, relPos);
          gl.uniform1f(uBh.scale, effBhR * 16.8);
          gl.uniform3fv(uBh.camPos, relCamPos);
          gl.uniform1f(uBh.radius, effBhR);
          gl.uniformMatrix3fv(uBh.basis, false, item.basis.flat());
          gl.uniform1f(uBh.time, timeSec);
          gl.drawArrays(gl.TRIANGLES, 0, 6);
        } else {
          const starWp = (body.starId && worldMap.get(body.starId)) || galaxyCenter;
          const bodyWp = worldMap.get(body.id) || galaxyCenter;
          let lx = starWp[0] - bodyWp[0];
          let ly = starWp[1] - bodyWp[1];
          let lz = starWp[2] - bodyWp[2];
          const lLen = Math.hypot(lx, ly, lz);
          if (lLen < 0.001) {
            lx = 0.7; ly = 0.5; lz = 0.5;
          } else {
            lx /= lLen; ly /= lLen; lz /= lLen;
          }

          const uKind = body.visualKind === "whitehole" ? 2 : body.visualKind === "star" ? 1 : body.visualKind === "crystal" ? 3 : 0;
          const ringStyle = body.ringStyle ?? (uKind === 3 ? 2 : body.hasRing ? 1 : 0);
          const scaleMul =
            uKind === 2 ? 6.5 : uKind === 1 ? 3.0
              : uKind === 3 ? (ringStyle === 2 ? 2.95 : ringStyle === 1 ? 2.55 : 1.45)
              : body.hasRing ? 2.85 : 1.45;
          const padScale = body.baseR * scaleMul;

          gl.useProgram(progs.planet);
          gl.uniformMatrix4fv(uPl.vp, false, vp);
          gl.uniform3fv(uPl.right, camRight);
          gl.uniform3fv(uPl.up, camUp);
          gl.uniform3fv(uPl.worldPos, relPos);
          gl.uniform1f(uPl.scale, padScale);
          gl.uniform3fv(uPl.camPos, relCamPos);
          gl.uniform3f(uPl.lightDir, lx, ly, lz);
          gl.uniform1f(uPl.radius, body.baseR);
          gl.uniform1f(uPl.time, timeSec);
          gl.uniform1f(uPl.seed, body.seed);
          gl.uniform1i(uPl.kind, uKind);
          gl.uniform1i(uPl.archetype, body.archetype);
          gl.uniform1i(uPl.status, body.statusCode);
          gl.uniform1i(uPl.quality, quality);
          gl.uniform1i(uPl.ringStyle, ringStyle);
          gl.drawArrays(gl.TRIANGLES, 0, 6);
        }
      }

      // Quarter-resolution bright pass and separable blur. Only the final pass maps HDR to display.
      gl.disable(gl.BLEND);
      gl.bindVertexArray(skyVao);
      gl.useProgram(progs.bloom);
      gl.uniform1i(uBloom.source, 0);
      const blur = (src: WebGLTexture, dst: typeof bloomA, dx: number, dy: number) => {
        dst.bind(bw, bh);
        gl.bindTexture(gl.TEXTURE_2D, src);
        gl.uniform2f(uBloom.step, dx, dy);
        gl.drawArrays(gl.TRIANGLES, 0, 3);
      };
      blur(scene.texture, bloomA, 0, 0);
      blur(bloomA.texture, bloomB, 1 / bw, 0);
      blur(bloomB.texture, bloomA, 0, 1 / bh);
      gl.bindFramebuffer(gl.FRAMEBUFFER, null);
      gl.viewport(0, 0, fbW, fbH);
      gl.useProgram(progs.composite);
      gl.activeTexture(gl.TEXTURE1);
      gl.bindTexture(gl.TEXTURE_2D, bloomA.texture);
      gl.uniform1i(uComposite.bloom, 1);
      gl.activeTexture(gl.TEXTURE0);
      gl.bindTexture(gl.TEXTURE_2D, scene.texture);
      gl.uniform1i(uComposite.scene, 0);
      gl.drawArrays(gl.TRIANGLES, 0, 3);

      st.hits = hits;

      // Update lightweight SVG labels & astronomical galaxy callouts via persistent pooled DOM nodes.
      // Sync 1:1 every frame during drag/pan/zoom/flight/centering; keep 48ms throttle when idle.
      const svg = labelSvgRef.current;
      const curHoverId = st.hoveredHit ? `${st.hoveredHit.projectId}:${st.hoveredHit.id}` : null;
      const pbSvg = previewBoxRef.current;
      const previewKey = pbSvg ? `${pbSvg.x.toFixed(0)},${pbSvg.y.toFixed(0)},${pbSvg.w.toFixed(0)},${pbSvg.h.toFixed(0)}` : "";
      const viewportKey = `${cssW}x${cssH}`;
      const cameraActive =
        draggingCamera ||
        Boolean(activeFly) ||
        pivotRef.current.centering ||
        now - lastCameraInputTs <= COSMOS_SVG_INTERACT_TAIL_MS;
      const stateChanged =
        curHoverId !== lastSvgHoverId ||
        st.selectedId !== lastSvgSelectedId ||
        st.highlightedGalaxyId !== lastSvgHighlightId ||
        previewKey !== lastSvgPreviewKey ||
        viewportKey !== lastSvgViewportKey ||
        (svg !== null && svg !== labelLayer.attachedSvg);
      if (
        svg &&
        shouldSyncCosmosLabels({
          now,
          lastSyncTs: lastSvgTs,
          cameraActive,
          wasCameraActive,
          stateChanged,
          frozenJustRendered,
        })
      ) {
        lastSvgHoverId = curHoverId;
        lastSvgSelectedId = st.selectedId;
        lastSvgHighlightId = st.highlightedGalaxyId;
        lastSvgPreviewKey = previewKey;
        lastSvgViewportKey = viewportKey;
        lastSvgTs = now;
        const galaxySpecs: GalaxyLabelSpec[] = [];
        const bodySpecs: BodyLabelSpec[] = [];
        const compactCallout = cssW < 520;
        const bottomHudClear = compactCallout ? 116 : 98;
        const galaxyHits = hits
          .filter(h => h.kind === "galaxy" && h.labelAlpha > 0.05)
          .sort((a, b) => {
            if (compactCallout) {
              const aHot = a.id === hoveredGalaxyId || a.id === st.highlightedGalaxyId ? 0 : 1;
              const bHot = b.id === hoveredGalaxyId || b.id === st.highlightedGalaxyId ? 0 : 1;
              if (aHot !== bHot) return aHot - bHot;
              return (b.galaxy?.project.totalCards ?? 0) - (a.galaxy?.project.totalCards ?? 0);
            }
            return a.y - b.y || a.x - b.x;
          });
        const estTextWidth = (s: string, fs: number) => {
          let w = 0;
          for (let i = 0; i < s.length; i++) w += s.charCodeAt(i) > 127 ? fs * 1.04 : fs * 0.64;
          return w;
        };
        const galaxyCores = galaxyHits.map(gh => ({
          id: gh.id,
          x: gh.x,
          y: gh.y,
          r: gh.visualR! + 14,
        }));
        if (galaxyHits.length && apex.visible) {
          galaxyCores.push({ id: "", x: apex.x, y: apex.y, r: Math.min(cssW, cssH) * 0.17 + 14 });
        }
        const placedGalaxyBoxes: { x: number; y: number; w: number; h: number }[] = [];
        const previewBox = previewBoxRef.current;
        if (previewBox) placedGalaxyBoxes.push(previewBox);
        const placedLeaders: { x0: number; y0: number; x1: number; y1: number }[] = [];
        const segHitsCircle = (ax: number, ay: number, bx: number, by: number, cx: number, cy: number, r: number) => {
          const dx = bx - ax, dy = by - ay;
          const len2 = dx * dx + dy * dy;
          if (len2 < 1e-4) return (ax - cx) ** 2 + (ay - cy) ** 2 < r * r;
          const t = Math.max(0, Math.min(1, ((cx - ax) * dx + (cy - ay) * dy) / len2));
          const px = ax + t * dx, py = ay + t * dy;
          return (px - cx) ** 2 + (py - cy) ** 2 < r * r;
        };
        const segCrosses = (ax: number, ay: number, bx: number, by: number, cx: number, cy: number, dx: number, dy: number) => {
          const ccw = (px: number, py: number, qx: number, qy: number, rx: number, ry: number) =>
            (ry - py) * (qx - px) > (qy - py) * (rx - px);
          return ccw(ax, ay, cx, cy, dx, dy) !== ccw(bx, by, cx, cy, dx, dy) &&
            ccw(ax, ay, bx, by, cx, cy) !== ccw(ax, ay, bx, by, dx, dy);
        };
        const segHitsBox = (ax: number, ay: number, bx: number, by: number, b: { x: number; y: number; w: number; h: number }) => {
          const x0 = b.x - 4, y0 = b.y - 4, x1 = b.x + b.w + 4, y1 = b.y + b.h + 4;
          if ((ax >= x0 && ax <= x1 && ay >= y0 && ay <= y1) || (bx >= x0 && bx <= x1 && by >= y0 && by <= y1)) return true;
          return segCrosses(ax, ay, bx, by, x0, y0, x1, y0) ||
            segCrosses(ax, ay, bx, by, x1, y0, x1, y1) ||
            segCrosses(ax, ay, bx, by, x1, y1, x0, y1) ||
            segCrosses(ax, ay, bx, by, x0, y1, x0, y0);
        };
        const trimTextToWidth = (s: string, fs: number, maxW: number) => {
          let w = 0;
          for (let i = 0; i < s.length; i++) {
            const cw = s.charCodeAt(i) > 127 ? fs * 1.04 : fs * 0.68;
            if (w + cw > maxW) {
              let cut = i;
              while (cut > 1 && estTextWidth(`${s.slice(0, cut)}…`, fs) > maxW) cut--;
              return `${s.slice(0, cut).trimEnd()}…`;
            }
            w += cw;
          }
          return s;
        };
        for (const h of galaxyHits) {
          const g = h.galaxy!;
          const p = g.project;
          const isHot = h.id === hoveredGalaxyId || h.id === st.highlightedGalaxyId;
          const retR = h.visualR!;
          const loadingHalo = h.loadingGraph
            ? (() => {
                const haloR = Math.min(retR * 0.78, 10 + Math.log10(Math.max(10, p.totalCards)) * 8.5);
                return { outerR: haloR.toFixed(1), innerR: (haloR * 0.45).toFixed(1) };
              })()
            : null;
          const pct = p.totalCards > 0 ? Math.round((100 * p.completedCards) / p.totalCards) : 0;
          const progTxt = `${p.completedCards.toLocaleString()} / ${p.totalCards.toLocaleString()} · ${pct}%`;
          const ringColor = isHot ? "rgba(250,250,250,0.78)" : "rgba(226,232,240,0.14)";
          const baseSpec: GalaxyLabelSpec = {
            id: h.id,
            opacity: h.labelAlpha.toFixed(2),
            cx: h.x.toFixed(1),
            cy: h.y.toFixed(1),
            retR: retR.toFixed(1),
            ringColor,
            ringWidth: isHot ? "1.3" : "0.8",
            ringDash: isHot ? "none" : "2.5 5",
            loadingHalo,
            callout: null,
          };
          if (compactCallout) {
            const strokeColM = isHot ? "rgba(250,250,250,0.92)" : "rgba(250,250,250,0.34)";
            const hudClearM = bottomHudClear;
            const minYM = 66;
            const pillFs = 10;
            const progFsM = 9;
            const maxPillW = Math.min(cssW - 36, isHot ? 212 : 202);
            const titleTxt = trimTextToWidth(p.title, pillFs, maxPillW - 20);
            const pillW = Math.min(
              maxPillW,
              Math.max(76, Math.ceil(Math.max(estTextWidth(titleTxt, pillFs), estTextWidth(progTxt, progFsM))) + 20),
            );
            const pillH = 34;
            const maxYM = Math.max(minYM, cssH - hudClearM - pillH);
            const clampXM = (x: number) => Math.max(18, Math.min(cssW - pillW - 18, x));
            const clampYM = (y: number) => Math.max(minYM, Math.min(maxYM, y));
            const rM = retR;
            const candidates: [number, number][] = [
              [h.x - pillW * 0.5, h.y - rM - pillH - 16],
              [h.x - pillW * 0.5, h.y + rM + 16],
              [h.x + rM + 16, h.y - pillH * 0.5],
              [h.x - rM - pillW - 16, h.y - pillH * 0.5],
              [h.x + rM * 0.4, h.y - rM - pillH - 14],
              [h.x - pillW - rM * 0.4, h.y - rM - pillH - 14],
              [h.x + rM * 0.4, h.y + rM + 14],
              [h.x - pillW - rM * 0.4, h.y + rM + 14],
              [h.x - pillW * 0.5, h.y - rM - pillH - 36],
              [h.x - pillW * 0.5, h.y + rM + 36],
            ];
            const hitsBoxM = (bx: number, by: number) =>
              placedGalaxyBoxes.some(b => bx < b.x + b.w + 6 && bx + pillW + 6 > b.x && by < b.y + b.h + 6 && by + pillH + 6 > b.y) ||
              placedLeaders.some(l => segHitsBox(l.x0, l.y0, l.x1, l.y1, { x: bx, y: by, w: pillW, h: pillH }));
            const hitsCoreM = (bx: number, by: number) =>
              galaxyCores.some(c => {
                const coreRad = c.r - 14;
                const rad = Math.max(coreRad + 10, c.id === h.id ? 34 : 38);
                const cx = Math.max(bx, Math.min(c.x, bx + pillW));
                const cyC = Math.max(by, Math.min(c.y, by + pillH));
                return (c.x - cx) ** 2 + (c.y - cyC) ** 2 < rad * rad;
              });
            const mobileLeader = (x: number, y: number) => {
              const lx = Math.max(x, Math.min(x + pillW, h.x));
              const ly = Math.max(y - 2, Math.min(y + pillH + 2, h.y));
              const ang = Math.atan2(ly - h.y, lx - h.x);
              return { x, y, lx, ly, sx: h.x + Math.cos(ang) * rM, sy: h.y + Math.sin(ang) * rM };
            };
            const canPlace = ({ x, y, sx, sy, lx, ly }: ReturnType<typeof mobileLeader>) =>
              !hitsBoxM(x, y) && !hitsCoreM(x, y) &&
              !placedGalaxyBoxes.some(b => segHitsBox(sx, sy, lx, ly, b)) &&
              !placedLeaders.some(l => segCrosses(sx, sy, lx, ly, l.x0, l.y0, l.x1, l.y1));
            let placedM = candidates.map(([x, y]) => mobileLeader(clampXM(x), clampYM(y))).find(canPlace);
            if (!placedM) {
              let bestDist = Infinity;
              for (const bx of [clampXM(h.x - pillW * 0.5), 18, clampXM(cssW)]) {
                for (let by = minYM; by <= maxYM; by += 12) {
                  const d = Math.hypot(bx + pillW * 0.5 - h.x, by + pillH * 0.5 - h.y);
                  if (d >= bestDist) continue;
                  const leader = mobileLeader(bx, by);
                  if (!canPlace(leader)) continue;
                  bestDist = d;
                  placedM = leader;
                }
              }
            }
            if (placedM) {
              const { x: fx, y: placedY, sx, sy, lx, ly } = placedM;
              placedGalaxyBoxes.push({ x: fx, y: placedY, w: pillW, h: pillH });
              const underlineY = placedY + 19;
              placedLeaders.push({ x0: sx, y0: sy, x1: lx, y1: ly });
              baseSpec.callout = {
                mode: "compact",
                sx: sx.toFixed(1),
                sy: sy.toFixed(1),
                lx: lx.toFixed(1),
                ly: ly.toFixed(1),
                ux1: fx.toFixed(1),
                ux2: (fx + pillW).toFixed(1),
                uy: underlineY.toFixed(1),
                dotX: (fx + 5).toFixed(1),
                dotY: (underlineY - 7).toFixed(1),
                strokeCol: strokeColM,
                statusColor: h.statusColor,
                textX: (fx + 11).toFixed(1),
                titleY: (underlineY - 4).toFixed(1),
                progY: (underlineY + 11).toFixed(1),
                titleFill: isHot ? "#FFFFFF" : "rgba(250,250,250,0.92)",
                titleFs: String(pillFs),
                titleWeight: isHot ? "600" : "500",
                progFill: isHot ? "rgba(250,250,250,0.82)" : "rgba(212,212,216,0.68)",
                progFs: String(progFsM),
                titleText: titleTxt,
                progText: progTxt,
              };
            }
            galaxySpecs.push(baseSpec);
            continue;
          }
          const titleFs = 13;
          const progFs = 11;
          const maxBoxW = cssW - 24;
          const maxTitleLen = 28;
          const titleCapped = p.title.length > maxTitleLen ? `${p.title.slice(0, maxTitleLen - 1)}…` : p.title;
          const titleRaw = trimTextToWidth(titleCapped, titleFs, maxBoxW - 20);
          const calloutW = Math.min(
            maxBoxW,
            Math.max(108, Math.ceil(Math.max(estTextWidth(titleRaw, titleFs), estTextWidth(progTxt, progFs))) + 16),
          );
          const boxH = 38;
          const minY = 78;
          const hudClearBottom = bottomHudClear;
          const maxY = Math.max(minY, cssH - hudClearBottom - boxH + 14);
          const computeSide = (leftSide: boolean) => {
            const padEdge = 10;
            const preferLeft = h.x + retR + 16 + calloutW > cssW - padEdge;
            const flipLeft = leftSide && h.x - retR - 16 - calloutW >= padEdge;
            const rawLeft = flipLeft ? h.x - retR - 16 - calloutW : preferLeft ? cssW - padEdge - calloutW : h.x + retR + 16;
            const boxLeft = Math.max(padEdge, Math.min(Math.max(padEdge, cssW - calloutW - padEdge), rawLeft));
            const x1 = flipLeft ? boxLeft + calloutW : boxLeft;
            const x2 = flipLeft ? boxLeft : boxLeft + calloutW;
            return { flipLeft, x1, x2, boxLeft };
          };
          const overlapsBoxes = (bx: number, cy: number) => {
            const by = cy - 20;
            return placedGalaxyBoxes.some(b => bx < b.x + b.w + 8 && bx + calloutW + 8 > b.x && by < b.y + b.h + 6 && by + boxH + 6 > b.y);
          };
          const overlapsCores = (bx: number, cy: number) => {
            const by = cy - 20;
            return galaxyCores.some(c => {
              const rad = c.id === h.id ? c.r * 0.68 : c.r;
              const cx = Math.max(bx, Math.min(c.x, bx + calloutW));
              const cyClamped = Math.max(by, Math.min(c.y, by + boxH));
              return (c.x - cx) ** 2 + (c.y - cyClamped) ** 2 < rad * rad;
            });
          };
          const leaderPenalty = (x1: number, cy: number) => {
            const ang = Math.atan2(cy - h.y, x1 - h.x);
            const sx = h.x + Math.cos(ang) * retR;
            const sy = h.y + Math.sin(ang) * retR;
            let pen = galaxyCores.some(c => c.id !== h.id && segHitsCircle(sx, sy, x1, cy, c.x, c.y, c.r * 0.85)) ? 1000 : 0;
            for (const pb of placedGalaxyBoxes) {
              if (segHitsBox(sx, sy, x1, cy, pb)) pen += 900;
            }
            for (const pl of placedLeaders) {
              if (segCrosses(sx, sy, x1, cy, pl.x0, pl.y0, pl.x1, pl.y1)) pen += 800;
            }
            return pen;
          };
          const defaultFlip = h.x + retR + 18 + calloutW > cssW - 10;
          const sides = [computeSide(defaultFlip), computeSide(!defaultFlip)];
          const baseY = Math.max(minY, Math.min(maxY, h.y - retR - 12));
          const yOffsets = [0, 30, -30, 60, -60, 90, -90, 120, -120, 150, -150];
          let chosen = sides[0]!;
          let y1 = baseY;
          let bestScore = Infinity;
          for (const side of sides) {
            for (const off of yOffsets) {
              const cand = Math.max(minY, Math.min(maxY, baseY + off));
              if (overlapsBoxes(side.boxLeft, cand) || overlapsCores(side.boxLeft, cand)) continue;
              const score = leaderPenalty(side.x1, cand) + Math.abs(cand - baseY);
              if (score < bestScore) {
                bestScore = score;
                chosen = side;
                y1 = cand;
              }
            }
          }
          if (!Number.isFinite(bestScore)) {
            const step = boxH + 6;
            for (const side of sides) {
              for (let cand = minY; cand <= maxY; cand += step) {
                if (overlapsBoxes(side.boxLeft, cand)) continue;
                const score = Math.abs(cand - baseY) + (overlapsCores(side.boxLeft, cand) ? 120 : 0);
                if (score < bestScore) {
                  bestScore = score;
                  chosen = side;
                  y1 = cand;
                }
              }
            }
          }
          const { flipLeft, x1, x2, boxLeft } = chosen;
          const leadAng = Math.atan2(y1 - h.y, x1 - h.x);
          const x0 = h.x + Math.cos(leadAng) * retR;
          const y0 = h.y + Math.sin(leadAng) * retR;
          const textAnchor: "start" | "end" = flipLeft ? "end" : "start";
          const textX = flipLeft ? x1 - 6 : x1 + 6;
          const boxTop = y1 - 20;
          placedGalaxyBoxes.push({ x: boxLeft, y: boxTop, w: calloutW, h: boxH });
          placedLeaders.push({ x0, y0, x1, y1 });

          const strokeCol = isHot ? "rgba(250,250,250,0.85)" : "rgba(250,250,250,0.34)";
          baseSpec.callout = {
            mode: "desktop",
            points: `${x0.toFixed(1)},${y0.toFixed(1)} ${x1.toFixed(1)},${y1.toFixed(1)} ${x2.toFixed(1)},${y1.toFixed(1)}`,
            dotX: x0.toFixed(1),
            dotY: y0.toFixed(1),
            strokeCol,
            statusColor: h.statusColor,
            textAnchor,
            textX: textX.toFixed(1),
            titleY: (y1 - 6).toFixed(1),
            progY: (y1 + 13).toFixed(1),
            titleFill: isHot ? "#FFFFFF" : "rgba(250,250,250,0.92)",
            titleFs: String(titleFs),
            titleWeight: isHot ? "600" : "500",
            progFill: isHot ? "rgba(250,250,250,0.82)" : "rgba(212,212,216,0.70)",
            progFs: String(progFs),
            titleText: titleRaw,
            progText: progTxt,
          };
          galaxySpecs.push(baseSpec);
        }

        const bodyLabels = hits
          .filter(h => h.kind === "body" && h.labelAlpha > 0.05)
          .sort((a, b) => {
            const aHot = isHotBody(a.projectId, a.id) ? 0 : 1;
            const bHot = isHotBody(b.projectId, b.id) ? 0 : 1;
            if (aHot !== bHot) return aHot - bHot;
            const tDiff = (a.tier ?? 9) - (b.tier ?? 9);
            if (tDiff !== 0) return tDiff;
            return a.depth - b.depth;
          });
        const placedBoxes: { x: number; y: number; w: number }[] = [];
        const bodySafeMaxY = Math.max(24, cssH - Math.max(bottomHudClear, 84) - 8);
        const blocked = [];
        if (cssW >= 720) blocked.push({ x: 0, y: 180, w: 78, h: cssH - 360 });
        if (previewBox) blocked.push({ x: previewBox.x - 12, y: previewBox.y - 12, w: previewBox.w + 24, h: previewBox.h + 24 });
        for (const h of bodyLabels) {
          const isHot = isHotBody(h.projectId, h.id);
          const yOff =
            h.tier === 0
              ? Math.max(36, Math.min(48, h.hitR * 0.85 + 18))
              : Math.max(17, Math.min(30, h.hitR * 0.72 + 11));
          const labelText = compactCallout ? middleTruncate(h.label, 20) : h.label;
          const lw = Math.ceil(labelText.length * (isHot ? 6.95 : 6.35)) + 24;
          const closeHole = focusedBlackHole && h.projectId === cam.focusProjectId && h.id === cam.focusBodyId && h.tier === 0 && cam.distance < 160;
          const offset = closeHole ? Math.max(h.hitR + 28, cssH * 0.165, (h.visualR ?? 0) * 0.36 + 24) : yOff;
          let lx = Math.max(8, Math.min(cssW - lw - 8, h.x - (closeHole ? lw / 2 : 12)));
          let gy = Math.max(24, Math.min(bodySafeMaxY, h.y + offset));
          const overlaps = (b: { x: number; y: number; w: number; h: number }) =>
            lx < b.x + b.w && lx + lw > b.x && gy - 13 < b.y + b.h && gy + 5 > b.y;
          for (const b of blocked) {
            if (!overlaps(b)) continue;
            if (b.x === 0) lx = b.w + 2;
            else if (b.y + b.h + 15 <= bodySafeMaxY) gy = b.y + b.h + 15;
            else lx = b.x - lw - 2;
          }
          if (lx < 6 || lx + lw > cssW - 6 || blocked.some(overlaps)) continue;
          if (!isHot && placedBoxes.some(box => Math.abs(gy - box.y) < 22 && lx < box.x + box.w && lx + lw > box.x)) continue;
          const gx = lx + 12;
          placedBoxes.push({ x: lx, y: gy, w: lw });
          bodySpecs.push({
            key: `${h.projectId}:${h.id}`,
            hotRing: isHot && !closeHole ? { cx: h.x.toFixed(1), cy: h.y.toFixed(1), r: Math.max(12, h.hitR).toFixed(1) } : null,
            gx: gx.toFixed(1),
            gy: gy.toFixed(1),
            opacity: Math.max(0.88, h.labelAlpha).toFixed(2),
            width: lw.toFixed(1),
            rectStroke: isHot ? "rgba(255,255,255,0.52)" : h.tier === 0 ? "rgba(255,255,255,0.34)" : "rgba(255,255,255,0.22)",
            statusColor: h.statusColor,
            textFill: isHot || h.tier === 0 ? "#FFFFFF" : "rgba(250,250,250,0.92)",
            fontSize: isHot ? "11.5" : "10.5",
            fontWeight: isHot || h.tier === 0 ? "600" : "500",
            labelText,
          });
        }
        labelLayer.sync(svg, galaxySpecs, bodySpecs);
      }
      wasCameraActive = cameraActive;
    };

    const syncLoop = () => {
      if (disposed) return;
      if (document.hidden || stateRef.current.suspended) {
        if (rafId) {
          cancelAnimationFrame(rafId);
          rafId = 0;
        }
      } else if (!rafId) {
        lastMs = performance.now();
        lastFrozenKey = "";
        rafId = requestAnimationFrame(renderFrame);
      }
    };
    syncLoopRef.current = syncLoop;
    document.addEventListener("visibilitychange", syncLoop);
    if (canvasSizeRef.current.cssW <= 0 || canvasSizeRef.current.cssH <= 0) {
      canvasSizeRef.current = {
        cssW: canvas.clientWidth || window.innerWidth,
        cssH: canvas.clientHeight || window.innerHeight,
      };
    }
    lastMs = performance.now();
    renderFrame(lastMs, false);
    syncLoop();

    const isDoubleTap = createDoubleTapDetector(450);
    let lastTouchDiveAt = -Infinity;
    const takeControl = () => {
      hasUserExploredRef.current = true;
      pendingCardCmdRef.current = null;
      const cam = camRef.current;
      if (cam.fly) {
        // The flight's destination is already recorded as focus, even mid-flight.
        cam.fly = null;
        releaseProject(cam);
        cam.focusBodyId = null;
        setFocusedBodyId(null);
        setPreviewBodyId(null);
      }
      return cam;
    };

    const moveTarget = (cam: CameraState, offset: Vec3, scale = 1) => {
      targetMoved = true;
      for (let i = 0; i < 3; i++) {
        const delta = offset[i] * scale;
        cam.target[i] += delta;
        if (cam.focusProjectId) cam.panOffset[i] += delta;
      }
    };

    let zoomAnchor: { kind: "singularity" } | { kind: "blackhole"; projectId: string } | null = null;
    let zoomAnchorAt = 0;
    const clearZoomLatch = () => {
      zoomAnchor = null;
      zoomAnchorAt = 0;
    };

    const resolveGravitationalZoomAnchor = (
      cam: CameraState,
      frame: CameraFrame,
      clientX: number,
      clientY: number,
      rect: DOMRect,
    ): { kind: "singularity"; world: Vec3 } | { kind: "blackhole"; projectId: string; world: Vec3 } => {
      const mx = clientX - rect.left;
      const my = clientY - rect.top;
      const now = performance.now();

      if (cam.focusProjectId && cam.distance < frame.universeUnlockDist) {
        let overrideAnchor: { kind: "singularity"; world: Vec3 } | { kind: "blackhole"; projectId: string; world: Vec3 } | null = null;
        let overrideDist = 64;
        if (frame.apex.visible) {
          const d = Math.hypot(mx - frame.apex.x, my - frame.apex.y);
          if (d <= overrideDist) {
            overrideDist = d;
            overrideAnchor = { kind: "singularity", world: BASIN_APEX };
          }
        }
        for (const ga of frame.galaxyAnchors) {
          if (!ga.visible || ga.projectId === cam.focusProjectId) continue;
          const d = Math.hypot(mx - ga.x, my - ga.y);
          if (d <= overrideDist) {
            overrideDist = d;
            overrideAnchor = { kind: "blackhole", projectId: ga.projectId, world: ga.world };
          }
        }
        if (overrideAnchor) return overrideAnchor;
        const activeGa = frame.galaxyAnchors.find(ga => ga.projectId === cam.focusProjectId);
        if (activeGa) return { kind: "blackhole", projectId: activeGa.projectId, world: activeGa.world };
      }

      // Universe panorama: direct capture radius around singularity or any galaxy black hole.
      let directBest: { kind: "singularity"; world: Vec3 } | { kind: "blackhole"; projectId: string; world: Vec3 } | null = null;
      let directDist = Infinity;
      if (frame.apex.visible) {
        const d = Math.hypot(mx - frame.apex.x, my - frame.apex.y);
        if (d <= 120 && d < directDist) {
          directDist = d;
          directBest = { kind: "singularity", world: BASIN_APEX };
        }
      }
      for (const ga of frame.galaxyAnchors) {
        if (!ga.visible) continue;
        const d = Math.hypot(mx - ga.x, my - ga.y);
        if (d <= Math.max(ga.hitR * 1.35, 120) && d < directDist) {
          directDist = d;
          directBest = { kind: "blackhole", projectId: ga.projectId, world: ga.world };
        }
      }
      if (directBest) return directBest;

      if (zoomAnchor && now - zoomAnchorAt <= 450) {
        if (zoomAnchor.kind === "singularity") return { kind: "singularity", world: BASIN_APEX };
        const latchedId = zoomAnchor.projectId;
        const latchedGa = frame.galaxyAnchors.find(ga => ga.projectId === latchedId);
        if (latchedGa) return { kind: "blackhole", projectId: latchedGa.projectId, world: latchedGa.world };
      }

      // Empty space: snap forward zoom reference to the nearest visible gravitational anchor.
      let nearestBest: { kind: "singularity"; world: Vec3 } | { kind: "blackhole"; projectId: string; world: Vec3 } = {
        kind: "singularity",
        world: BASIN_APEX,
      };
      let nearestDist = frame.apex.visible ? Math.hypot(mx - frame.apex.x, my - frame.apex.y) : Infinity;
      for (const ga of frame.galaxyAnchors) {
        if (!ga.visible) continue;
        const d = Math.hypot(mx - ga.x, my - ga.y);
        if (d < nearestDist) {
          nearestDist = d;
          nearestBest = { kind: "blackhole", projectId: ga.projectId, world: ga.world };
        }
      }
      return nearestBest;
    };

    const applyCameraPan = (dx: number, dy: number) => {
      if (stateRef.current.landingActive) return;
      lastCameraInputTs = performance.now();
      clearZoomLatch();
      pivotRef.current.centering = false;
      const cam = takeControl();
      const cosP = Math.cos(cam.pitch), sinP = Math.sin(cam.pitch);
      const cosY = Math.cos(cam.yaw), sinY = Math.sin(cam.yaw);
      const rightX = cosY, rightZ = -sinY;
      const upX = -sinP * sinY, upY = cosP, upZ = -sinP * cosY;
      const worldPerPx =
        (2 * cam.distance * tanHalfFov) / Math.max(1, canvas.clientHeight || 800);
      const shiftX = (-dx * rightX + dy * upX) * worldPerPx;
      const shiftY = dy * upY * worldPerPx;
      const shiftZ = (-dx * rightZ + dy * upZ) * worldPerPx;
      moveTarget(cam, [shiftX, shiftY, shiftZ]);
    };

    const pickHit = (clientX: number, clientY: number, rect = canvas.getBoundingClientRect()): ScreenHit | null => {
      const mx = clientX - rect.left;
      const my = clientY - rect.top;
      let best: ScreenHit | null = null;
      let bestScore = Infinity;
      for (const h of stateRef.current.hits) {
        const d = Math.hypot(mx - h.x, my - h.y);
        if (d <= h.hitR + 6) {
          const score = d + (h.inFocusedGroup === false ? 36 : 0) + Math.min(18, h.depth * 0.004);
          if (!best || (h.kind === best.kind ? score < bestScore : h.kind === "body")) {
            bestScore = score;
            best = h;
          }
        }
      }
      return best;
    };

    const selectBodyProject = (hit: ScreenHit) => {
      const st = stateRef.current;
      if (hit.projectId !== st.activeProjectId) {
        // The preview set by this gesture belongs to the incoming project.
        prevProjectIdRef.current = hit.projectId;
        callbacksRef.current.onSelectProject(hit.projectId);
      }
      if (st.reportedScope !== "galaxy") {
        st.reportedScope = "galaxy";
        emitScopeChange("galaxy", null);
      }
    };

    const diveIntoHit = (hit: ScreenHit) => {
      clearZoomLatch();
      pivotRef.current.centering = false;
      pivotRef.current.ceiling = 0;
      if (hit.kind === "galaxy") {
        const sys = stateRef.current.systemByProjectId.get(hit.projectId);
        if (!sys) return;
        callbacksRef.current.onSelectProject(sys.galaxy.project.id);
        flyToGalaxyOverview(sys.galaxy.project.id);
      } else {
        const sys = stateRef.current.systemByProjectId.get(hit.projectId);
        const b = sys?.bodyById.get(hit.id);
        if (sys && b) {
          selectBodyProject(hit);
          flyToBody(sys.galaxy.project.id, b, true);
        }
      }
    };

    const applyZoom = (factor: number, clientX?: number, clientY?: number, bhGainScale = 2.6) => {
      lastCameraInputTs = performance.now();
      const cam = takeControl();
      const distance = Math.max(0.015, Math.min(48000, cam.distance * factor));
      const frame = frameRef.current;
      if (distance < cam.distance && frame) {
        if (cam.focusBodyId) {
          clearZoomLatch();
          if (pivotRef.current.centering) {
            const damp = Math.max(0.4, distance / cam.distance);
            cam.panOffset[0] *= damp;
            cam.panOffset[1] *= damp;
            cam.panOffset[2] *= damp;
          }
        } else {
          const now = performance.now();
          const rect = canvas.getBoundingClientRect();
          const anchor = resolveGravitationalZoomAnchor(
            cam,
            frame,
            clientX ?? rect.left + frame.cssW * 0.5,
            clientY ?? rect.top + frame.cssH * 0.5,
            rect,
          );
          zoomAnchor = anchor.kind === "singularity" ? { kind: "singularity" } : { kind: "blackhole", projectId: anchor.projectId };
          zoomAnchorAt = now;
          if (anchor.kind === "blackhole" && releasedProjectId === anchor.projectId) releasedProjectId = null;
          const gain = anchor.kind === "blackhole"
            ? Math.min(0.58, (1 - distance / cam.distance) * bhGainScale)
            : Math.min(0.50, (1 - distance / cam.distance) * 1.8);
          moveTarget(cam, difference(anchor.world, cam.target), gain);
        }
      } else if (distance >= cam.distance) {
        clearZoomLatch();
      }
      cam.distance = distance;
    };

    const clearHover = () => {
      stateRef.current.hoveredHit = null;
    };
    canvas.addEventListener("pointerleave", clearHover);
    const unbindGestures = bindOrbitPointerGestures(canvas, {
      moveThreshold: 2,
      onDragStateChange: dragging => {
        if (stateRef.current.landingActive) return;
        draggingCamera = dragging;
        lastCameraInputTs = performance.now();
      },
      onRotate: (dx, dy) => {
        if (stateRef.current.landingActive) return;
        lastCameraInputTs = performance.now();
        clearZoomLatch();
        const cam = takeControl();
        cam.yaw -= dx * 0.0052;
        cam.pitch = Math.max(-1.42, Math.min(1.42, cam.pitch + dy * 0.0052));
      },
      onPan: applyCameraPan,
      onPinchZoom: (prevDist, curDist) => {
        if (stateRef.current.landingActive) return;
        applyZoom(clampPinchRatio(prevDist / curDist), undefined, undefined, 2.4);
      },
      onWheel: (e: WheelEvent) => {
        if (stateRef.current.landingActive) return;
        e.preventDefault();
        const factor = Math.exp(Math.max(-240, Math.min(240, e.deltaY)) * (e.ctrlKey ? 0.0052 : 0.00115));
        applyZoom(factor, e.clientX, e.clientY, 2.6);
      },
      onHover: (e: PointerEvent) => {
        if (stateRef.current.landingActive) return;
        const hit = pickHit(e.clientX, e.clientY);
        stateRef.current.hoveredHit = hit;
        canvas.style.cursor = hit ? "pointer" : "grab";
      },
      onPointerEnd: (e: PointerEvent, wasClick: boolean) => {
        if (stateRef.current.landingActive) return;
        const curHit = pickHit(e.clientX, e.clientY);
        canvas.style.cursor = curHit ? "pointer" : "grab";
        if (!wasClick) return;
        hasUserExploredRef.current = true;
        pendingCardCmdRef.current = null;
        const hit = curHit;
        if (e.pointerType === "touch" && hit && isDoubleTap(`${hit.kind}:${hit.projectId}:${hit.id}`)) {
          lastTouchDiveAt = performance.now();
          diveIntoHit(hit);
          return;
        }
        if (!hit) {
          releaseBodyPivot(camRef.current);
          setHighlightedGalaxyId(null);
        } else if (hit.kind === "galaxy") {
          if (camRef.current.focusBodyId) releaseBodyPivot(camRef.current);
          setHighlightedGalaxyId(hit.id);
          setPreviewBodyId(null);
        } else {
          const sys = stateRef.current.systemByProjectId.get(hit.projectId);
          const b = sys?.bodyById.get(hit.id);
          if (sys && b) {
            const cam = camRef.current;
            cam.fly = null;
            clearZoomLatch();
            selectBodyProject(hit);
            cam.focusProjectId = hit.projectId;
            cam.focusBodyId = b.id;
            cam.panOffset = difference(cam.target, hit.world);
            pivotRef.current.centering = true;
            const baseLimit = b.tier === 3 ? 140 : b.tier === 2 ? 380 : 780;
            pivotRef.current.ceiling = Math.max(baseLimit, cam.distance * 1.35);
            setFocusedBodyId(b.id);
            setPreviewBodyId(b.node ? b.id : null);
            setHighlightedGalaxyId(null);
            emitScopeChange("galaxy", b.id);
          }
        }
      },
      onDblClick: (e: MouseEvent) => {
        if (stateRef.current.landingActive) return;
        e.preventDefault();
        // Chromium can synthesize a mouse dblclick after the second touch pointerup.
        if (performance.now() - lastTouchDiveAt < 280) return;
        hasUserExploredRef.current = true;
        pendingCardCmdRef.current = null;
        const hit = pickHit(e.clientX, e.clientY);
        if (hit) diveIntoHit(hit);
      },
    });

    return () => {
      disposed = true;
      syncLoopRef.current = null;
      document.removeEventListener("visibilitychange", syncLoop);
      releaseSelectedBodyRef.current = null;
      cancelAnimationFrame(rafId);
      rafId = 0;
      unbindGestures();
      labelLayer.dispose();
      canvas.removeEventListener("pointerleave", clearHover);
      gl.deleteBuffer(quadBuf);
      gl.deleteBuffer(lodBuf);
      gl.deleteBuffer(lineBuf);
      gl.useProgram(null);
      scene.dispose();
      bloomA.dispose();
      bloomB.dispose();
      gl.deleteVertexArray(quadVao);
      gl.deleteVertexArray(skyVao);
      gl.deleteVertexArray(lodVao);
      gl.deleteVertexArray(lineVao);
      Object.values(progs).forEach(p => gl.deleteProgram(p));
      if (!gl.isContextLost()) gl.getExtension("WEBGL_lose_context")?.loseContext();
    };
  }, [emitScopeChange, flyTo, flyToBody, flyToGalaxyOverview]);

  useEffect(() => {
    syncLoopRef.current?.();
  }, [suspended]);

  const previewBody = previewBodyId && activeSystem ? activeSystem.bodyById.get(previewBodyId) || null : null;
  const previewNode: ProgressNode | null = previewBody?.node || null;

  const highlightedProject = highlightedGalaxyId ? projects.find(p => p.id === highlightedGalaxyId) || null : null;

  useEffect(() => {
    const canvas = canvasRef.current;
    const preview = previewRef.current;
    if (!canvas) return;

    const updateBounds = () => {
      canvasSizeRef.current = {
        cssW: canvas.clientWidth || window.innerWidth,
        cssH: canvas.clientHeight || window.innerHeight,
      };
      const rect = preview?.getBoundingClientRect();
      if (!rect || rect.width <= 0 || rect.height <= 0) {
        previewBoxRef.current = null;
        return;
      }
      const canvasRect = canvas.getBoundingClientRect();
      previewBoxRef.current = {
        x: rect.left - canvasRect.left,
        y: rect.top - canvasRect.top,
        w: rect.width,
        h: rect.height,
      };
    };
    updateBounds();
    const observer = new ResizeObserver(updateBounds);
    observer.observe(canvas);
    if (preview) {
      observer.observe(preview);
      preview.addEventListener("animationend", updateBounds);
      preview.addEventListener("animationcancel", updateBounds);
      window.addEventListener("scroll", updateBounds, true);
    }
    window.addEventListener("resize", updateBounds);
    return () => {
      observer.disconnect();
      preview?.removeEventListener("animationend", updateBounds);
      preview?.removeEventListener("animationcancel", updateBounds);
      window.removeEventListener("scroll", updateBounds, true);
      window.removeEventListener("resize", updateBounds);
      previewBoxRef.current = null;
    };
  }, [landingActive, cosmosScope, highlightedGalaxyId, previewBodyId, Boolean(previewNode), Boolean(highlightedProject)]);

  const snapshotMatches = Boolean(activeProjectId && snapshot && snapshot.project.id === activeProjectId);
  const previewStateVersion = snapshotMatches
    ? snapshot!.stateVersion
    : universeGraphs[activeProjectId]?.stateVersion ?? 0;

  // On-demand detail loader for the single selected celestial body
  const previewDetailCacheRef = useRef<Map<string, PanelCardDetailResponse>>(new Map());
  const [previewDetail, setPreviewDetail] = useState<PanelCardDetailResponse | null>(null);
  const [previewLoading, setPreviewLoading] = useState(false);

  const previewUpstreamCount = useMemo(() => {
    if (!previewBodyId || !activeSystem) return 0;
    let count = 0;
    for (const e of activeSystem.edges) {
      if (e.target === previewBodyId) count++;
    }
    return count;
  }, [previewBodyId, activeSystem]);

  useEffect(() => {
    if (landingActive || cosmosScope !== "galaxy" || !activeProjectId || !previewBodyId || !previewNode) {
      setPreviewDetail(null);
      setPreviewLoading(false);
      return;
    }
    const cacheKey = `${activeProjectId}:${previewStateVersion}:${previewBodyId}`;
    const cached = previewDetailCacheRef.current.get(cacheKey);
    if (cached) {
      setPreviewDetail(cached);
      setPreviewLoading(false);
      return;
    }
    const ac = new AbortController();
    setPreviewDetail(prev => (prev && prev.projectId === activeProjectId && prev.code === previewBodyId ? prev : null));
    setPreviewLoading(true);
    void fetchPanelCardDetail(activeProjectId, previewBodyId, ac.signal)
      .then(detail => {
        if (ac.signal.aborted) return;
        setBoundedCache(previewDetailCacheRef.current, cacheKey, detail, 64);
        setPreviewDetail(detail);
      })
      .catch(() => {
        if (!ac.signal.aborted) setPreviewDetail(null);
      })
      .finally(() => {
        if (!ac.signal.aborted) setPreviewLoading(false);
      });
    return () => ac.abort();
  }, [landingActive, cosmosScope, activeProjectId, previewBodyId, previewStateVersion, Boolean(previewNode)]);

  const previewLeanPaths = useMemo(
    () => (previewDetail ? previewDetail.ownedPaths.filter(p => p.endsWith(".lean")) : []),
    [previewDetail],
  );
  const previewStyle = {
    fontVariantNumeric: "tabular-nums",
    animation: reducedMotion ? "none" : undefined,
  } as const;

  return (
    <div className="cosmos-stage">
      {webglError ? (
        <div className="vl-loading cosmos-hud-dark" style={{ height: "100%", flexDirection: "column", gap: 12 }}>
          <p className="vl-error">{webglError}</p>
          <button type="button" className="vlm-btn vlm-btn-cta" onClick={onSwitchTo2D}>
            切换到 2D 卡片拓扑图
          </button>
        </div>
      ) : (
        <>
          <canvas ref={canvasRef} className="cosmos-canvas" aria-label="Voirilean 3D 形式化宇宙" />
          {!landingActive && (
            <svg
              ref={labelSvgRef}
              className="cosmos-labels"
              aria-hidden="true"
              style={{ clipPath: "inset(0 0 calc(98px + env(safe-area-inset-bottom)) 0)" }}
            />
          )}
        </>
      )}

      {/* Compact Top-Right Galaxy Preview (Single-click Galaxy in Universe Panorama) */}
      {!landingActive && cosmosScope === "universe" && highlightedProject && (
        <aside ref={previewRef} className="cosmos-preview vl-glass cosmos-hud-dark" style={previewStyle} aria-label="星系预览">
          <div className="cosmos-preview-head">
            <div className="cosmos-preview-bar">
              <span className="cosmos-preview-eyebrow">星系</span>
              <button type="button" className="cosmos-preview-close" onClick={() => setHighlightedGalaxyId(null)} aria-label="关闭预览">
                <X size={14} />
              </button>
            </div>
            <h3 className="cosmos-preview-title">{highlightedProject.title}</h3>
          </div>
          <div className="cosmos-preview-stats">
            <div className="cosmos-preview-stat">
              <span>任务卡</span>
              <strong className="mono">
                {highlightedProject.completedCards.toLocaleString()}/{highlightedProject.totalCards.toLocaleString()}
              </strong>
            </div>
            <div className="cosmos-preview-stat">
              <span>Lean 净行数</span>
              <strong className="mono">{highlightedProject.codeStats.leanCodeLines.toLocaleString()}</strong>
            </div>
            <div className="cosmos-preview-stat">
              <span>定理</span>
              <strong className="mono">{highlightedProject.codeStats.theorems.toLocaleString()}</strong>
            </div>
          </div>
          <button
            type="button"
            className="cosmos-preview-action"
            onClick={() => {
              onSelectProject(highlightedProject.id);
              flyToGalaxyOverview(highlightedProject.id);
            }}
          >
            <span>进入星系</span>
            <ArrowUpRight size={14} className="cosmos-preview-action-icon" aria-hidden="true" />
          </button>
        </aside>
      )}

      {/* Lightweight Preview Card (Single-click Celestial Body inside a Galaxy) */}
      {!landingActive && cosmosScope === "galaxy" && previewNode && previewBody && activeSystem && (
        <aside ref={previewRef} className="cosmos-preview vl-glass cosmos-hud-dark" style={previewStyle} aria-label="卡片星球预览">
          <div className="cosmos-preview-head">
            <div className="cosmos-preview-bar">
              <div className="cosmos-preview-meta">
                <span className={`vl-dot dot-${previewNode.status}`} />
                <code className="cosmos-preview-code">{previewNode.id}</code>
                <span className="cosmos-preview-kind">{CARD_KIND_LABELS[previewNode.cardKind] || previewNode.cardKind}</span>
                <span className="cosmos-preview-status">
                  {CARD_STATUS_META[previewNode.status]?.label || previewNode.status}
                </span>
              </div>
              <button type="button" className="cosmos-preview-close" onClick={() => setPreviewBodyId(null)} aria-label="关闭预览">
                <X size={14} />
              </button>
            </div>
            <h3 className="cosmos-preview-title">{previewNode.title}</h3>
            {previewNode.parentCardCode && (
              <div className="cosmos-preview-lineage">
                拆自 <code>{previewNode.parentCardCode}</code> · D{previewNode.splitDepth}
              </div>
            )}
          </div>
          <div className="cosmos-preview-stats">
            <div className="cosmos-preview-stat">
              <span>完成耗时</span>
              <strong className="mono">
                {previewDetail ? durationMs(previewDetail.completionDurationMs) : previewLoading ? <span className="vl-inline-skel" aria-label="加载中" /> : "—"}
              </strong>
            </div>
            <div className="cosmos-preview-stat">
              <span>前置依赖</span>
              <strong className="mono">
                {previewDetail ? previewDetail.dependsOn.length : previewUpstreamCount}
              </strong>
            </div>
            <div className="cosmos-preview-stat">
              <span>源码文件</span>
              <strong className="mono">
                {previewDetail ? previewLeanPaths.length : previewLoading ? <span className="vl-inline-skel" aria-label="加载中" /> : "—"}
              </strong>
            </div>
          </div>
          <button
            type="button"
            className="cosmos-preview-action"
            onClick={() => onOpenDossier(previewNode.id, previewDetail)}
          >
            <span>档案</span>
            <ArrowUpRight size={14} className="cosmos-preview-action-icon" aria-hidden="true" />
          </button>
        </aside>
      )}
    </div>
  );
}
