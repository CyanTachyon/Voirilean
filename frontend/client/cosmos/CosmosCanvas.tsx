import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { Code2, Focus, X } from "lucide-react";
import { fetchPanelCardDetail } from "../api";
import { CARD_KIND_LABELS, CARD_STATUS_META } from "../domain";
import { durationMs } from "../format";
import type { PanelCardDetailResponse, ProgressNode, ProjectSummary, Snapshot } from "../schema";
import type { UniverseCardGraph } from "../useSnapshot";
import {
  buildGalaxyBodies,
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
  BLACKHOLE_FS,
  LINE_FS,
  LINE_VS,
  LOD_POINT_FS,
  LOD_POINT_VS,
  PLANET_FS,
  SKYBOX_FS,
  SKYBOX_VS,
} from "./cosmosShaders";

export interface CosmosCameraCommand {
  seq: number;
  kind: "universe" | "galaxy" | "card";
  cardCode?: string;
}

interface CosmosCanvasProps {
  projects: ProjectSummary[];
  activeProjectId: string;
  snapshot: Snapshot | null;
  universeGraphs: Record<string, UniverseCardGraph>;
  cosmosScope: "universe" | "galaxy";
  cameraCmd: CosmosCameraCommand | null;
  onScopeChange: (scope: "universe" | "galaxy", focusedBodyId: string | null) => void;
  onSelectProject: (projectId: string) => void;
  onOpenDossier: (cardCode: string, prefetchedDetail?: PanelCardDetailResponse | null) => void;
  onOpenCodeForCard: (cardCode: string, leanPath?: string | null) => void;
  onSwitchTo2D: () => void;
}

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

function smoothstep(edge0: number, edge1: number, x: number): number {
  const t = Math.max(0, Math.min(1, (x - edge0) / (edge1 - edge0)));
  return t * t * (3 - 2 * t);
}

function escapeSvgText(s: string): string {
  return s.replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;").replace(/"/g, "&quot;");
}

function formatCompactLines(lines: number): string {
  if (lines >= 1000) return `${(lines / 1000).toFixed(1)}k 行`;
  return `${lines} 行`;
}

function computeUniverseOverviewDistance(galaxies: UniverseGalaxy[]): number {
  if (galaxies.length <= 1) {
    const r = galaxies[0]?.radius ?? 1400;
    return Math.max(1800, r * 1.65);
  }
  let maxClusterR = 0;
  for (const g of galaxies) {
    const d = Math.hypot(g.center[0], g.center[1], g.center[2]) + g.radius * 0.75;
    if (d > maxClusterR) maxClusterR = d;
  }
  return Math.max(8400, maxClusterR * 1.98);
}

// 4x4 column-major perspective & lookAt helpers
function mat4Perspective(fovy: number, aspect: number, near: number, far: number): Float32Array {
  const f = 1 / Math.tan(fovy / 2);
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
  const fs = compile(gl.FRAGMENT_SHADER, fsSrc);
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

interface ScreenHit {
  kind: "galaxy" | "body";
  id: string;
  projectId: string;
  label: string;
  x: number;
  y: number;
  hitR: number;
  depth: number;
  labelAlpha: number;
  statusColor: string;
  tier?: number;
  inFocusedGroup?: boolean;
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

const FOV_RAD = (46 * Math.PI) / 180;
const TAN_HALF_FOV = Math.tan(FOV_RAD / 2);

export function CosmosCanvas({
  projects,
  activeProjectId,
  snapshot,
  universeGraphs,
  cosmosScope,
  cameraCmd,
  onScopeChange,
  onSelectProject,
  onOpenDossier,
  onOpenCodeForCard,
  onSwitchTo2D,
}: CosmosCanvasProps) {
  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  const labelSvgRef = useRef<SVGSVGElement | null>(null);

  const [webglError, setWebglError] = useState("");
  const [paused, setPaused] = useState(false);
  const [previewBodyId, setPreviewBodyId] = useState<string | null>(null);
  const [highlightedGalaxyId, setHighlightedGalaxyId] = useState<string | null>(null);
  const [lodCounts, setLodCounts] = useState({ d3: 0, d2: 0, pts: 0 });
  const [focusedBodyId, setFocusedBodyId] = useState<string | null>(null);
  const [isCoarsePointer, setIsCoarsePointer] = useState(() =>
    typeof window !== "undefined" && typeof window.matchMedia === "function"
      ? window.matchMedia("(pointer: coarse)").matches
      : false,
  );

  useEffect(() => {
    if (typeof window === "undefined" || typeof window.matchMedia !== "function") return;
    const mq = window.matchMedia("(pointer: coarse)");
    const sync = () => setIsCoarsePointer(mq.matches);
    sync();
    mq.addEventListener("change", sync);
    return () => mq.removeEventListener("change", sync);
  }, []);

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
        if (b.isDebris) continue;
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

  const callbacksRef = useRef({
    onScopeChange,
    onSelectProject,
  });
  callbacksRef.current = { onScopeChange, onSelectProject };

  const stateRef = useRef({
    paused,
    activeProjectId,
    reportedScope: cosmosScope as "universe" | "galaxy",
    hoveredId: null as string | null,
    selectedId: null as string | null,
    highlightedGalaxyId: null as string | null,
    galaxySystems,
    systemByProjectId,
    universeOverviewDist,
    simTime: 0,
    curTimeScale: 1,
    hits: [] as ScreenHit[],
  });

  stateRef.current.paused = paused;
  stateRef.current.activeProjectId = activeProjectId;
  stateRef.current.selectedId = previewBodyId;
  stateRef.current.highlightedGalaxyId = highlightedGalaxyId;
  stateRef.current.galaxySystems = galaxySystems;
  stateRef.current.systemByProjectId = systemByProjectId;
  stateRef.current.universeOverviewDist = universeOverviewDist;

  const camRef = useRef<CameraState>({
    yaw: 0.32,
    pitch: cosmosScope === "universe" ? 0.48 : 0.56,
    distance: cosmosScope === "universe" ? universeOverviewDist : 1480,
    target:
      cosmosScope === "universe"
        ? [0, 0, 0]
        : [
            activeSystem?.galaxy.center[0] ?? 0,
            activeSystem?.galaxy.center[1] ?? 0,
            activeSystem?.galaxy.center[2] ?? 0,
          ],
    panOffset: [0, 0, 0],
    focusProjectId: null,
    focusBodyId: null,
    fly: null,
  });

  // Align initial camera distance once projects AND the active galaxy's real card graph finish loading
  const initialUniverseAlignedRef = useRef(false);
  const initialGalaxyAlignedProjectRef = useRef<string | null>(null);
  useEffect(() => {
    if (galaxies.length === 0) return;
    const cam = camRef.current;
    if (cam.fly) return;
    if (cosmosScope === "universe") {
      if (!initialUniverseAlignedRef.current) {
        initialUniverseAlignedRef.current = true;
        cam.distance = universeOverviewDist;
        cam.target = [0, 0, 0];
        cam.panOffset = [0, 0, 0];
      }
    } else if (activeSystem && !cam.focusBodyId) {
      const hasLoadedGraph =
        activeSystem.bodies.length > 1 || activeSystem.galaxy.project.totalCards <= 1;
      if (initialGalaxyAlignedProjectRef.current !== activeProjectId) {
        cam.target = [
          activeSystem.galaxy.center[0],
          activeSystem.galaxy.center[1],
          activeSystem.galaxy.center[2],
        ];
        cam.panOffset = [0, 0, 0];
        cam.pitch = 0.56;
        cam.distance = Math.min(3350, Math.max(760, activeSystem.maxStarR * 2.08));
        if (hasLoadedGraph) {
          initialGalaxyAlignedProjectRef.current = activeProjectId;
        }
      }
    }
  }, [cosmosScope, galaxies.length, universeOverviewDist, activeSystem, activeProjectId]);

  // Clear preview body when switching active project
  const prevProjectIdRef = useRef(activeProjectId);
  useEffect(() => {
    if (prevProjectIdRef.current !== activeProjectId) {
      prevProjectIdRef.current = activeProjectId;
      setPreviewBodyId(null);
      setFocusedBodyId(null);
    }
  }, [activeProjectId]);

  const flyTo = useCallback(
    (opts: {
      targetProjectId: string | null;
      targetBodyId: string | null;
      staticTarget?: Vec3;
      distance: number;
      pitch?: number;
      yaw?: number;
      duration?: number;
    }) => {
      const cam = camRef.current;
      const now = performance.now();
      cam.fly = {
        startT: now,
        dur: opts.duration ?? 1020,
        fromYaw: cam.yaw,
        toYaw: opts.yaw ?? cam.yaw,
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
      setFocusedBodyId(opts.targetBodyId);
    },
    [],
  );

  const flyToBody = useCallback(
    (projectId: string, body: CosmosBody, openPreview = true) => {
      stateRef.current.reportedScope = "galaxy";
      setHighlightedGalaxyId(null);
      if (openPreview && body.node) setPreviewBodyId(body.id);
      callbacksRef.current.onScopeChange("galaxy", body.id);
      const sys = stateRef.current.systemByProjectId.get(projectId);
      const kids = sys?.childrenByParent.get(body.id) || [];
      const maxKidR = kids.reduce((m, k) => Math.max(m, k.orbitR), 0);
      const dist =
        body.visualKind === "blackhole"
          ? Math.max(110, body.baseR * 25)
          : body.visualKind === "whitehole"
            ? kids.length > 0
              ? Math.max(110, maxKidR * 2.2)
              : 88
            : body.visualKind === "star"
              ? kids.length > 0
                ? Math.max(82, maxKidR * 2.35)
                : Math.max(54, body.baseR * 17)
              : body.visualKind === "crystal"
                ? kids.length > 0
                  ? Math.max(body.baseR * 15, maxKidR * 2.4)
                  : Math.max(body.baseR * 9.2, 0.45)
                : body.tier === 2
                ? kids.length > 0
                  ? Math.max(body.baseR * 18, maxKidR * 2.4)
                  : Math.max(body.baseR * 11.5, 0.45)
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
      const center: Vec3 = sys ? sys.galaxy.center : [0, 0, 0];
      const maxStarR = sys ? sys.maxStarR : 140;
      stateRef.current.reportedScope = "galaxy";
      setHighlightedGalaxyId(null);
      setPreviewBodyId(null);
      callbacksRef.current.onScopeChange("galaxy", null);
      flyTo({
        targetProjectId: null,
        targetBodyId: null,
        staticTarget: [center[0], center[1], center[2]],
        distance: Math.min(3350, Math.max(760, maxStarR * 2.08)),
        pitch: 0.56,
        duration: 1180,
      });
    },
    [flyTo],
  );

  const flyToUniverse = useCallback(() => {
    stateRef.current.reportedScope = "universe";
    setPreviewBodyId(null);
    setHighlightedGalaxyId(null);
    callbacksRef.current.onScopeChange("universe", null);
    flyTo({
      targetProjectId: null,
      targetBodyId: null,
      staticTarget: [0, 0, 0],
      distance: stateRef.current.universeOverviewDist,
      pitch: 0.44,
      duration: 1180,
    });
  }, [flyTo]);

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

  // Execute external camera commands dispatched from App (Topbar breadcrumb / ⌘K / Locate in 3D)
  const pendingCardCmdRef = useRef<string | null>(null);
  const lastSeqRef = useRef(0);
  useEffect(() => {
    if (!cameraCmd || cameraCmd.seq === lastSeqRef.current) return;
    lastSeqRef.current = cameraCmd.seq;
    if (cameraCmd.kind === "universe") {
      pendingCardCmdRef.current = null;
      flyToUniverse();
    } else if (cameraCmd.kind === "galaxy") {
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
  }, [cameraCmd, flyToBody, flyToGalaxyOverview, flyToUniverse]);

  // Fulfill deferred card jump once that galaxy's card graph loads
  useEffect(() => {
    const code = pendingCardCmdRef.current;
    if (!code || !activeSystem) return;
    const body = activeSystem.bodyById.get(code);
    if (body) {
      pendingCardCmdRef.current = null;
      flyToBody(activeSystem.galaxy.project.id, body, true);
    }
  }, [activeSystem, flyToBody]);

  // Keyboard shortcuts: Space (pause/resume), Backspace (ascend tier), Escape (close preview)
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      const tag = (e.target as HTMLElement | null)?.tagName;
      if (tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT") return;
      if (e.code === "Space") {
        e.preventDefault();
        setPaused(p => !p);
      } else if (e.key === "Backspace") {
        e.preventDefault();
        flyUpOneTier();
      } else if (e.key === "Escape") {
        if (previewBodyId || highlightedGalaxyId) {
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
      powerPreference: "high-performance",
    });
    if (!gl) {
      setWebglError("当前浏览器不支持 WebGL2，请切换到 2D 卡片拓扑图或卡片清单查看。");
      return;
    }

    let progs: {
      skybox: WebGLProgram;
      lodPoint: WebGLProgram;
      blackHole: WebGLProgram;
      planet: WebGLProgram;
      line: WebGLProgram;
    };
    try {
      progs = {
        skybox: compileProgram(gl, SKYBOX_VS, SKYBOX_FS),
        lodPoint: compileProgram(gl, LOD_POINT_VS, LOD_POINT_FS),
        blackHole: compileProgram(gl, BILLBOARD_VS, BLACKHOLE_FS),
        planet: compileProgram(gl, BILLBOARD_VS, PLANET_FS),
        line: compileProgram(gl, LINE_VS, LINE_FS),
      };
    } catch (err) {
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

    const lodVao = gl.createVertexArray()!;
    const lodBuf = gl.createBuffer()!;
    gl.bindVertexArray(lodVao);
    gl.bindBuffer(gl.ARRAY_BUFFER, lodBuf);
    gl.enableVertexAttribArray(0);
    gl.vertexAttribPointer(0, 3, gl.FLOAT, false, 28, 0);
    gl.enableVertexAttribArray(1);
    gl.vertexAttribPointer(1, 4, gl.FLOAT, false, 28, 12);

    const lineVao = gl.createVertexArray()!;
    const lineBuf = gl.createBuffer()!;
    gl.bindVertexArray(lineVao);
    gl.bindBuffer(gl.ARRAY_BUFFER, lineBuf);
    gl.enableVertexAttribArray(0);
    gl.vertexAttribPointer(0, 3, gl.FLOAT, false, 28, 0);
    gl.enableVertexAttribArray(1);
    gl.vertexAttribPointer(1, 4, gl.FLOAT, false, 28, 12);
    gl.bindVertexArray(null);

    const uSky = {
      right: gl.getUniformLocation(progs.skybox, "uCamRight"),
      up: gl.getUniformLocation(progs.skybox, "uCamUp"),
      fwd: gl.getUniformLocation(progs.skybox, "uCamFwd"),
      aspect: gl.getUniformLocation(progs.skybox, "uAspect"),
      tanHalfFov: gl.getUniformLocation(progs.skybox, "uTanHalfFov"),
      time: gl.getUniformLocation(progs.skybox, "uTime"),
    };
    const uLod = {
      vp: gl.getUniformLocation(progs.lodPoint, "uViewProj"),
      dpr: gl.getUniformLocation(progs.lodPoint, "uDpr"),
      alpha: gl.getUniformLocation(progs.lodPoint, "uAlpha"),
    };
    const uBh = {
      vp: gl.getUniformLocation(progs.blackHole, "uViewProj"),
      right: gl.getUniformLocation(progs.blackHole, "uCamRight"),
      up: gl.getUniformLocation(progs.blackHole, "uCamUp"),
      worldPos: gl.getUniformLocation(progs.blackHole, "uWorldPos"),
      scale: gl.getUniformLocation(progs.blackHole, "uScale"),
      camPos: gl.getUniformLocation(progs.blackHole, "uCamPos"),
      radius: gl.getUniformLocation(progs.blackHole, "uRadius"),
      time: gl.getUniformLocation(progs.blackHole, "uTime"),
      alpha: gl.getUniformLocation(progs.blackHole, "uAlpha"),
    };
    const uPl = {
      vp: gl.getUniformLocation(progs.planet, "uViewProj"),
      right: gl.getUniformLocation(progs.planet, "uCamRight"),
      up: gl.getUniformLocation(progs.planet, "uCamUp"),
      worldPos: gl.getUniformLocation(progs.planet, "uWorldPos"),
      scale: gl.getUniformLocation(progs.planet, "uScale"),
      camPos: gl.getUniformLocation(progs.planet, "uCamPos"),
      lightDir: gl.getUniformLocation(progs.planet, "uLightDir"),
      radius: gl.getUniformLocation(progs.planet, "uRadius"),
      time: gl.getUniformLocation(progs.planet, "uTime"),
      seed: gl.getUniformLocation(progs.planet, "uSeed"),
      kind: gl.getUniformLocation(progs.planet, "uKind"),
      archetype: gl.getUniformLocation(progs.planet, "uArchetype"),
      status: gl.getUniformLocation(progs.planet, "uStatus"),
      quality: gl.getUniformLocation(progs.planet, "uQuality"),
      alpha: gl.getUniformLocation(progs.planet, "uAlpha"),
    };
    const uLine = {
      vp: gl.getUniformLocation(progs.line, "uViewProj"),
    };

    let rafId = 0;
    let lastMs = performance.now();
    let lastHudUpdate = 0;
    let lastLodStr = "";

    const renderFrame = (now: number) => {
      rafId = requestAnimationFrame(renderFrame);
      const dt = Math.min(0.05, Math.max(0.001, (now - lastMs) / 1000));
      lastMs = now;

      const st = stateRef.current;
      const cam = camRef.current;
      const dpr = Math.min(window.devicePixelRatio || 1, 2);
      const cssW = canvas.clientWidth || window.innerWidth;
      const cssH = canvas.clientHeight || window.innerHeight;
      const fbW = Math.max(1, Math.round(cssW * dpr));
      const fbH = Math.max(1, Math.round(cssH * dpr));
      if (canvas.width !== fbW || canvas.height !== fbH) {
        canvas.width = fbW;
        canvas.height = fbH;
      }
      gl.viewport(0, 0, fbW, fbH);

      // 1. Advance orbital simulation time
      const targetScale = st.paused ? 0 : 1;
      st.curTimeScale += (targetScale - st.curTimeScale) * Math.min(1, dt * 10);
      st.simTime += dt * st.curTimeScale;

      // 2. Advance scalar camera flight first so distance-driven far dispersion stays 100% zero-lag synced
      const activeFly = cam.fly;
      let flyEase = 0;
      let flyFinished = false;
      if (activeFly) {
        const u = Math.min(1, (now - activeFly.startT) / activeFly.dur);
        flyEase = u < 0.5 ? 16 * u * u * u * u * u : 1 - Math.pow(-2 * u + 2, 5) / 2;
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
        moonFarT: smoothstep(35, 850, cam.distance),
      };

      // 3. Evaluate exact 64-bit world positions for EVERY galaxy's real card bodies with live far dispersion
      const worldByProject = new Map<string, Map<string, Vec3>>();
      for (const sys of st.galaxySystems) {
        const localPos = evaluateWorldPositions(sys.bodies, st.simTime, spread);
        const gc = sys.galaxy.center;
        const wpMap = new Map<string, Vec3>();
        for (const [id, p] of localPos) {
          wpMap.set(id, [p[0] + gc[0], p[1] + gc[1], p[2] + gc[2]]);
        }
        worldByProject.set(sys.galaxy.project.id, wpMap);
      }

      // 4. Complete camera target interpolation OR exact zero-lag co-moving target lock
      if (activeFly) {
        const endTarget =
          (activeFly.toTargetProjectId &&
            activeFly.toTargetBodyId &&
            worldByProject.get(activeFly.toTargetProjectId)?.get(activeFly.toTargetBodyId)) ||
          activeFly.toTargetStatic;
        cam.target[0] = activeFly.fromTarget[0] + (endTarget[0] - activeFly.fromTarget[0]) * flyEase;
        cam.target[1] = activeFly.fromTarget[1] + (endTarget[1] - activeFly.fromTarget[1]) * flyEase;
        cam.target[2] = activeFly.fromTarget[2] + (endTarget[2] - activeFly.fromTarget[2]) * flyEase;
        if (flyFinished) cam.fly = null;
      } else if (cam.focusProjectId && cam.focusBodyId) {
        const want = worldByProject.get(cam.focusProjectId)?.get(cam.focusBodyId);
        if (want) {
          cam.target[0] = want[0] + cam.panOffset[0];
          cam.target[1] = want[1] + cam.panOffset[1];
          cam.target[2] = want[2] + cam.panOffset[2];
        }
      }

      // 5. Seamless continuous wheel-zoom scope detection (no fake fade swaps!)
      const multiGalaxy = st.galaxySystems.length > 1;
      const universeUnlockDist = multiGalaxy ? 4550 : st.universeOverviewDist * 0.92;
      const galaxyLockDist = multiGalaxy ? 3650 : st.universeOverviewDist * 0.72;

      if (!cam.fly && st.galaxySystems.length > 0) {
        if (cam.distance > universeUnlockDist) {
          if (cam.focusBodyId !== null) {
            cam.focusProjectId = null;
            cam.focusBodyId = null;
            setFocusedBodyId(null);
          }
          if (st.reportedScope !== "universe") {
            st.reportedScope = "universe";
            setPreviewBodyId(null);
            callbacksRef.current.onScopeChange("universe", null);
          }
        } else if (cam.distance < galaxyLockDist && st.reportedScope === "universe") {
          let nearest = st.galaxySystems[0];
          let bestD2 = Infinity;
          for (const sys of st.galaxySystems) {
            const c = sys.galaxy.center;
            const dx = c[0] - cam.target[0];
            const dy = c[1] - cam.target[1];
            const dz = c[2] - cam.target[2];
            const d2 = dx * dx + dy * dy + dz * dz;
            if (d2 < bestD2) {
              bestD2 = d2;
              nearest = sys;
            }
          }
          st.reportedScope = "galaxy";
          setHighlightedGalaxyId(null);
          if (nearest.galaxy.project.id !== st.activeProjectId) {
            callbacksRef.current.onSelectProject(nearest.galaxy.project.id);
          }
          callbacksRef.current.onScopeChange("galaxy", cam.focusBodyId);
        }
      }

      const universeHudAlpha =
        st.reportedScope === "universe"
          ? smoothstep(3200, 4350, cam.distance)
          : smoothstep(4200, 4550, cam.distance);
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
      const proj = mat4Perspective(FOV_RAD, aspect, near, far);
      const view = mat4LookAt(relCamPos, [0, 0, 0], [0, 1, 0]);
      const vp = mat4Mul(proj, view);
      const timeSec = now * 0.001;

      gl.disable(gl.DEPTH_TEST);
      gl.disable(gl.BLEND);

      // PASS 1: Pure Deep-Space Obsidian Skybox (ZERO fake white star dots!)
      gl.useProgram(progs.skybox);
      gl.bindVertexArray(skyVao);
      gl.uniform3fv(uSky.right, camRight);
      gl.uniform3fv(uSky.up, camUp);
      gl.uniform3fv(uSky.fwd, camFwd);
      gl.uniform1f(uSky.aspect, aspect);
      gl.uniform1f(uSky.tanHalfFov, TAN_HALF_FOV);
      gl.uniform1f(uSky.time, timeSec);
      gl.drawArrays(gl.TRIANGLES, 0, 3);

      gl.enable(gl.BLEND);

      const hits: ScreenHit[] = [];
      let count3D = 0;
      let count2D = 0;
      let countPts = 0;

      // PASS 2: Subtle Hairline Orbits & Dependency Arcs (active galaxy close-up only, zero universe clutter)
      const activeSys = st.systemByProjectId.get(st.activeProjectId) || null;
      const activeWorldPos = activeSys ? worldByProject.get(activeSys.galaxy.project.id) : null;
      if (orbitFade > 0.02 && activeSys && activeWorldPos) {
        const lineVerts: number[] = [];
        const pushLineSeg = (a: Vec3, b: Vec3, r: number, g: number, bl: number, al: number) => {
          lineVerts.push(a[0], a[1], a[2], r, g, bl, al, b[0], b[1], b[2], r, g, bl, al);
        };
        const focusedBody = cam.focusBodyId ? activeSys.bodyById.get(cam.focusBodyId) || null : null;
        const focusStarId = focusedBody ? focusedBody.starId : null;

        for (const b of activeSys.bodies) {
          if (b.isDebris || b.orbitR <= 0 || !b.parentId) continue;
          const showThisOrbit =
            (cam.distance <= 440 && Boolean(focusStarId) && b.tier === 2 && b.parentId === focusStarId) ||
            (cam.distance <= 85 &&
              Boolean(focusedBody) &&
              ((focusedBody!.tier === 2 && b.parentId === focusedBody!.id) ||
                (focusedBody!.tier === 3 && b.parentId === focusedBody!.parentId))) ||
            b.id === st.hoveredId ||
            b.id === st.selectedId;
          if (!showThisOrbit) continue;

          const pPos = activeWorldPos.get(b.parentId);
          if (!pPos) continue;
          const effOrbitR = effectiveOrbitRadius(b, spread);
          const relP: Vec3 = [pPos[0] - origin[0], pPos[1] - origin[1], pPos[2] - origin[2]];
          const segs = b.tier === 1 ? 72 : 48;
          const isHighlighted = b.id === st.hoveredId || b.id === st.selectedId;
          const alpha = (isHighlighted ? 0.34 : 0.085) * orbitFade;
          const hasCylY = b.orbitY !== undefined;
          const cylY = b.orbitY ?? 0;
          for (let s = 0; s < segs; s++) {
            const a0 = (s / segs) * Math.PI * 2;
            const a1 = ((s + 1) / segs) * Math.PI * 2;
            const p0: Vec3 = hasCylY
              ? [relP[0] + Math.cos(a0) * effOrbitR, relP[1] + cylY, relP[2] + Math.sin(a0) * effOrbitR]
              : [
                  relP[0] + Math.cos(a0) * effOrbitR,
                  relP[1] + Math.sin(a0) * Math.sin(b.inc) * effOrbitR,
                  relP[2] + Math.sin(a0) * Math.cos(b.inc) * effOrbitR,
                ];
            const p1: Vec3 = hasCylY
              ? [relP[0] + Math.cos(a1) * effOrbitR, relP[1] + cylY, relP[2] + Math.sin(a1) * effOrbitR]
              : [
                  relP[0] + Math.cos(a1) * effOrbitR,
                  relP[1] + Math.sin(a1) * Math.sin(b.inc) * effOrbitR,
                  relP[2] + Math.sin(a1) * Math.cos(b.inc) * effOrbitR,
                ];
            pushLineSeg(p0, p1, 0.88, 0.90, 0.96, alpha);
          }
        }

        const activeArcTarget = st.hoveredId || st.selectedId;
        if (activeArcTarget) {
          for (const e of activeSys.edges) {
            if (e.source !== activeArcTarget && e.target !== activeArcTarget) continue;
            const pa = activeWorldPos.get(e.source);
            const pb = activeWorldPos.get(e.target);
            if (!pa || !pb) continue;
            const ra: Vec3 = [pa[0] - origin[0], pa[1] - origin[1], pa[2] - origin[2]];
            const rb: Vec3 = [pb[0] - origin[0], pb[1] - origin[1], pb[2] - origin[2]];
            const span = Math.hypot(rb[0] - ra[0], rb[1] - ra[1], rb[2] - ra[2]);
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
              pushLineSeg(prev, cur, ar, ag, ab, 0.42 * orbitFade);
              prev = cur;
            }
          }
        }

        if (lineVerts.length > 0) {
          gl.blendFunc(gl.SRC_ALPHA, gl.ONE_MINUS_SRC_ALPHA);
          gl.useProgram(progs.line);
          gl.bindVertexArray(lineVao);
          gl.bindBuffer(gl.ARRAY_BUFFER, lineBuf);
          gl.bufferData(gl.ARRAY_BUFFER, new Float32Array(lineVerts), gl.DYNAMIC_DRAW);
          gl.uniformMatrix4fv(uLine.vp, false, vp);
          gl.drawArrays(gl.LINES, 0, lineVerts.length / 7);
        }
      }

      // PASS 3 & 4: Unified Continuous 3-Tier Distance LOD Over ALL Galaxies' REAL Card Bodies!
      const farPointData: number[] = [];
      const drawList: {
        body: CosmosBody;
        galaxyCenter: Vec3;
        worldMap: Map<string, Vec3>;
        relPos: Vec3;
        dist: number;
        pxR: number;
        quality: 1 | 2;
        bhScaleBoost: number;
      }[] = [];

      const activeFocusedBody =
        activeSys && cam.focusBodyId ? activeSys.bodyById.get(cam.focusBodyId) || null : null;
      const inStarView = cam.distance <= 420;
      const inPlanetView = cam.distance <= 85;
      const farGlowT = smoothstep(380, 1800, cam.distance);
      const activeBhOverviewBoost = 1.0 + 0.34 * smoothstep(260, 1800, cam.distance);
      const focusStarId = inStarView && activeFocusedBody ? activeFocusedBody.starId : null;
      const focusPlanetId =
        inPlanetView && activeFocusedBody
          ? activeFocusedBody.tier === 2
            ? activeFocusedBody.id
            : activeFocusedBody.tier === 3
              ? activeFocusedBody.parentId
              : null
          : null;

      for (const sys of st.galaxySystems) {
        const pid = sys.galaxy.project.id;
        const isActiveGalaxy = pid === st.activeProjectId;
        const wpMap = worldByProject.get(pid);
        if (!wpMap) continue;

        // Project galaxy center for universe astronomical callout & generous double-click hitbox
        if (universeHudAlpha > 0.05) {
          const relG: Vec3 = [
            sys.galaxy.center[0] - origin[0],
            sys.galaxy.center[1] - origin[1],
            sys.galaxy.center[2] - origin[2],
          ];
          const pg = projectRelToScreen(relG, vp, cssW, cssH);
          if (pg.visible) {
            const projRadPx = (sys.galaxy.radius * cssH) / (2 * Math.max(1, pg.w) * TAN_HALF_FOV);
            hits.push({
              kind: "galaxy",
              id: pid,
              projectId: pid,
              label: sys.galaxy.project.title,
              x: pg.x,
              y: pg.y,
              hitR: Math.max(48, Math.min(148, projRadPx * 0.72)),
              depth: pg.w,
              labelAlpha: universeHudAlpha,
              statusColor: sys.galaxy.project.status === "COMPLETED" ? "#10B981" : "#FAFAFA",
              inFocusedGroup: true,
              galaxy: sys.galaxy,
            });
          }
        }

        const sysBhBoost = isActiveGalaxy ? activeBhOverviewBoost : 1.0;

        for (const b of sys.bodies) {
          if (b.isDebris) continue;
          const wp = wpMap.get(b.id);
          if (!wp) continue;
          const relPos: Vec3 = [wp[0] - origin[0], wp[1] - origin[1], wp[2] - origin[2]];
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
          const pxR = (visualR * cssH) / (2 * dist * TAN_HALF_FOV);

          const isBh = b.visualKind === "blackhole";
          const isWh = b.visualKind === "whitehole";
          const renderAsPoint = isBh
            ? (!isActiveGalaxy && (st.reportedScope === "galaxy" || pxR < 3.6)) || pxR < 1.8
            : isWh
              ? pxR < 2.6
              : b.isSupergiant
                ? pxR < 6.8
                : b.tier === 1 && b.visualKind === "star"
                  ? pxR < 4.2
                  : b.visualKind === "crystal" || b.tier >= 2
                    ? pxR < 2.8
                    : pxR < 2.4;

          if (renderAsPoint) {
            let rgb: Vec3;
            let ptSz: number;
            if (isBh) {
              rgb = [1.0, 0.72, 0.36];
              ptSz = -(34.0 + 24.0 * farGlowT);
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
            countPts++;
          } else {
            const quality: 1 | 2 = isBh || isWh || pxR >= 5.2 ? 2 : 1;
            if (quality === 2) count3D++;
            else count2D++;
            drawList.push({
              body: b,
              galaxyCenter: sys.galaxy.center,
              worldMap: wpMap,
              relPos,
              dist,
              pxR,
              quality,
              bhScaleBoost: sysBhBoost,
            });
          }

          // Strict Hierarchical Cluster Hit-Gating (Universe -> Galaxy Tier<=1 -> Star Tier==2 -> Planet Tier==3)
          if (isActiveGalaxy && universeHudAlpha <= 0.45 && orbitFade > 0.12) {
            let canPickBody = false;
            let childrenFoldedIntoCluster = false;

            if (isBh) {
              canPickBody = true;
            } else if (isWh) {
              canPickBody = true;
              const crystalsUnlocked =
                (activeFocusedBody?.id === b.id && cam.distance <= 340) || dist <= 220;
              childrenFoldedIntoCluster = !crystalsUnlocked;
            } else if (b.tier === 1 && b.visualKind === "crystal") {
              canPickBody =
                !b.parentId ||
                (activeFocusedBody?.id === b.parentId && cam.distance <= 340) ||
                dist <= 220;
            } else if (b.tier === 1 && b.visualKind === "star") {
              canPickBody = true;
              const planetsUnlocked =
                (inStarView && focusStarId === b.id) ||
                (!focusStarId && cam.distance <= 240 && dist <= 300);
              childrenFoldedIntoCluster = !planetsUnlocked;
            } else if (b.tier === 2) {
              canPickBody = Boolean(
                (inStarView && focusStarId === b.starId) ||
                  (!focusStarId && cam.distance <= 240 && dist <= 300),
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
                  const clusterPxR = (maxClusterWorldR * cssH) / (2 * dist * TAN_HALF_FOV);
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
                  : focusStarId
                    ? b.id === focusStarId || b.parentId === focusStarId
                    : true;

                const isHot = b.id === st.hoveredId || b.id === st.selectedId;
                const rawAlpha = isHot
                  ? 1
                  : focusPlanetId
                    ? b.id === focusPlanetId || b.parentId === focusPlanetId
                      ? 0.86
                      : 0
                    : focusStarId
                      ? b.id === focusStarId || b.parentId === focusStarId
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
                  id: b.id,
                  projectId: pid,
                  label: b.label,
                  x: projPt.x,
                  y: projPt.y,
                  hitR,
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
      }

      // PASS 3: Single-Call Batched Real-Card Point Sprites with Screen-Additive Starlight Blending!
      if (farPointData.length > 0) {
        gl.blendFunc(gl.ONE, gl.ONE_MINUS_SRC_COLOR);
        gl.useProgram(progs.lodPoint);
        gl.bindVertexArray(lodVao);
        gl.bindBuffer(gl.ARRAY_BUFFER, lodBuf);
        gl.bufferData(gl.ARRAY_BUFFER, new Float32Array(farPointData), gl.DYNAMIC_DRAW);
        gl.uniformMatrix4fv(uLod.vp, false, vp);
        gl.uniform1f(uLod.dpr, dpr);
        gl.uniform1f(uLod.alpha, 1.0);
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
          gl.uniform1f(uBh.time, timeSec);
          gl.uniform1f(uBh.alpha, 1.0);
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

          const uKind =
            body.visualKind === "whitehole"
              ? 2
              : body.visualKind === "star"
                ? 1
                : body.visualKind === "crystal"
                  ? 3
                  : 0;
          const padScale =
            uKind === 2
              ? body.baseR * 6.5
              : uKind === 1
                ? body.baseR * 3.0
                : uKind === 3
                  ? body.baseR * 2.95
                  : body.hasRing
                    ? body.baseR * 2.85
                    : body.baseR * 1.45;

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
          gl.uniform1f(uPl.alpha, 1.0);
          gl.drawArrays(gl.TRIANGLES, 0, 6);
        }
      }

      st.hits = hits;

      // Update lightweight SVG labels & astronomical galaxy callouts imperatively
      const svg = labelSvgRef.current;
      if (svg) {
        let html = "";
        const galaxyHits = hits
          .filter(h => h.kind === "galaxy" && h.labelAlpha > 0.05)
          .sort((a, b) => a.y - b.y || a.x - b.x);
        const compactCallout = cssW < 520;
        const calloutW = compactCallout ? 148 : 196;
        const placedGalaxyBoxes: { x: number; y: number; w: number; h: number }[] = [];
        for (const h of galaxyHits) {
          const g = h.galaxy!;
          const p = g.project;
          const isHot = h.id === st.hoveredId || h.id === st.highlightedGalaxyId;
          const retR = Math.max(22, Math.min(58, h.hitR * 0.56));
          const preferLeft = h.x + retR + 22 + calloutW > cssW - 10;
          const flipLeft = preferLeft && h.x - retR - 22 - calloutW >= 10;
          const x0 = flipLeft ? h.x - retR * 0.72 : h.x + retR * 0.72;
          const y0 = h.y - retR * 0.72;
          let x1: number;
          let x2: number;
          let boxLeft: number;
          let textAnchor: "start" | "end";
          let textX: number;
          if (flipLeft) {
            x1 = Math.max(calloutW + 10, Math.min(cssW - 10, h.x - retR - 20));
            x2 = x1 - calloutW;
            boxLeft = x2;
            textAnchor = "end";
            textX = x1 - 6;
          } else if (preferLeft) {
            // Very narrow viewport where neither side has full room: clamp right-aligned box inside viewport
            x2 = cssW - 10;
            x1 = Math.max(10, x2 - calloutW);
            boxLeft = x1;
            textAnchor = "start";
            textX = x1 + 6;
          } else {
            x1 = Math.max(10, Math.min(cssW - calloutW - 10, h.x + retR + 20));
            x2 = x1 + calloutW;
            boxLeft = x1;
            textAnchor = "start";
            textX = x1 + 6;
          }

          const boxH = isHot ? 54 : 40;
          const minY = compactCallout ? 150 : 86;
          const maxY = Math.max(minY, cssH - (compactCallout ? 110 : 84));
          let y1 = Math.max(minY, Math.min(maxY, h.y - retR - 14));
          const overlapsGalaxyBox = (cy: number) =>
            placedGalaxyBoxes.some(
              b =>
                boxLeft < b.x + b.w + 6 &&
                boxLeft + calloutW + 6 > b.x &&
                cy - 20 < b.y + b.h &&
                cy - 20 + boxH > b.y,
            );
          if (overlapsGalaxyBox(y1)) {
            const offsets = [44, -44, 88, -88, 132, -132];
            for (const off of offsets) {
              const cand = Math.max(minY, Math.min(maxY, y1 + off));
              if (!overlapsGalaxyBox(cand)) {
                y1 = cand;
                break;
              }
            }
          }
          placedGalaxyBoxes.push({ x: boxLeft, y: y1 - 20, w: calloutW, h: boxH });

          const strokeCol = isHot ? "rgba(250,250,250,0.85)" : "rgba(250,250,250,0.34)";
          const maxTitleLen = compactCallout ? 15 : 20;
          const titleEsc = escapeSvgText(
            p.title.length > maxTitleLen ? `${p.title.slice(0, maxTitleLen - 1)}…` : p.title,
          );
          const subText = escapeSvgText(
            compactCallout
              ? `${p.completedCards}/${p.totalCards} 卡 · ${p.codeStats.theorems} 定理`
              : `${p.slug} · ${p.completedCards}/${p.totalCards} 卡 · ${formatCompactLines(p.codeStats.leanCodeLines)} · ${p.codeStats.theorems} 定理`,
          );
          html += `<g opacity="${h.labelAlpha.toFixed(2)}">`;
          html += `<circle cx="${h.x.toFixed(1)}" cy="${h.y.toFixed(1)}" r="${retR.toFixed(1)}" fill="none" stroke="${strokeCol}" stroke-width="${isHot ? 1.3 : 0.9}" stroke-dasharray="${isHot ? "none" : "3 4"}" />`;
          html += `<polyline points="${x0.toFixed(1)},${y0.toFixed(1)} ${x1.toFixed(1)},${y1.toFixed(1)} ${x2.toFixed(1)},${y1.toFixed(1)}" fill="none" stroke="${strokeCol}" stroke-width="0.9" />`;
          html += `<circle cx="${x0.toFixed(1)}" cy="${y0.toFixed(1)}" r="2.2" fill="${h.statusColor}" />`;
          html += `<text x="${textX.toFixed(1)}" y="${(y1 - 7).toFixed(1)}" text-anchor="${textAnchor}" fill="#FAFAFA" font-size="${compactCallout ? 12 : 13}" font-weight="600" style="text-shadow:0 2px 10px rgba(0,0,0,0.95)">${titleEsc}</text>`;
          html += `<text x="${textX.toFixed(1)}" y="${(y1 + 13).toFixed(1)}" text-anchor="${textAnchor}" fill="rgba(250,250,250,0.72)" font-size="${compactCallout ? 10 : 10.5}" font-family="ui-monospace,SFMono-Regular,Menlo,monospace" style="text-shadow:0 1px 8px rgba(0,0,0,0.95)">${subText}</text>`;
          if (isHot) {
            html += `<text x="${textX.toFixed(1)}" y="${(y1 + 28).toFixed(1)}" text-anchor="${textAnchor}" fill="rgba(250,250,250,0.92)" font-size="10.5" font-family="ui-monospace,SFMono-Regular,Menlo,monospace">双击飞入星系 ↗</text>`;
          }
          html += `</g>`;
        }

        const bodyLabels = hits
          .filter(h => h.kind === "body" && h.labelAlpha > 0.05)
          .sort((a, b) => {
            const aHot = a.id === st.hoveredId || a.id === st.selectedId ? 0 : 1;
            const bHot = b.id === st.hoveredId || b.id === st.selectedId ? 0 : 1;
            if (aHot !== bHot) return aHot - bHot;
            const tDiff = (a.tier ?? 9) - (b.tier ?? 9);
            if (tDiff !== 0) return tDiff;
            return a.depth - b.depth;
          });
        const placedBoxes: { x: number; y: number; w: number }[] = [];
        for (const h of bodyLabels) {
          const isHot = h.id === st.hoveredId || h.id === st.selectedId;
          const yOff = Math.max(14, Math.min(28, h.hitR * 0.65 + 9));
          const lx = h.x - 8;
          const ly = h.y + yOff;
          const lw = h.label.length * 7.2 + 20;
          if (
            !isHot &&
            placedBoxes.some(
              box => Math.abs(ly - box.y) < 20 && lx < box.x + box.w && lx + lw > box.x,
            )
          ) {
            continue;
          }
          placedBoxes.push({ x: lx, y: ly, w: lw });
          const esc = escapeSvgText(h.label);
          if (isHot) {
            html += `<circle cx="${h.x.toFixed(1)}" cy="${h.y.toFixed(1)}" r="${Math.max(12, h.hitR).toFixed(1)}" fill="none" stroke="rgba(255,255,255,0.55)" stroke-width="1" stroke-dasharray="3 3" />`;
          }
          html += `<g transform="translate(${h.x.toFixed(1)},${ly.toFixed(1)})" opacity="${h.labelAlpha.toFixed(2)}">`;
          html += `<circle cx="-6" cy="-3.5" r="2.6" fill="${h.statusColor}" />`;
          html += `<text x="2" y="0" fill="${isHot ? "#FAFAFA" : "rgba(250,250,250,0.82)"}" font-size="${isHot ? 11.5 : 10.5}" font-family="ui-monospace,SFMono-Regular,Menlo,monospace" font-weight="${isHot ? 600 : 400}" style="text-shadow:0 1px 6px rgba(0,0,0,0.92)">${esc}</text>`;
          html += `</g>`;
        }
        svg.innerHTML = html;
      }

      if (now - lastHudUpdate > 260) {
        lastHudUpdate = now;
        const lodStr = `${count3D}:${count2D}:${countPts}`;
        if (lodStr !== lastLodStr) {
          lastLodStr = lodStr;
          setLodCounts({ d3: count3D, d2: count2D, pts: countPts });
        }
      }
    };

    rafId = requestAnimationFrame(renderFrame);

    let dragMode: "none" | "rotate" | "pan" = "none";
    let hadMultiTouch = false;
    let movedDist = 0;
    let lastX = 0;
    let lastY = 0;
    let lastTouchTapAt = 0;
    let lastTouchTapId: string | null = null;
    const pointers = new Map<number, { x: number; y: number }>();
    let pinchPrevDist = 0;
    let pinchPrevMidX = 0;
    let pinchPrevMidY = 0;

    const resetPinchAnchor = () => {
      if (pointers.size < 2) {
        pinchPrevDist = 0;
        return;
      }
      const pts = [...pointers.values()];
      pinchPrevDist = Math.hypot(pts[0].x - pts[1].x, pts[0].y - pts[1].y);
      pinchPrevMidX = (pts[0].x + pts[1].x) * 0.5;
      pinchPrevMidY = (pts[0].y + pts[1].y) * 0.5;
    };

    const applyCameraPan = (dx: number, dy: number) => {
      const cam = camRef.current;
      cam.fly = null;
      const cosP = Math.cos(cam.pitch), sinP = Math.sin(cam.pitch);
      const cosY = Math.cos(cam.yaw), sinY = Math.sin(cam.yaw);
      const rightX = cosY, rightZ = -sinY;
      const upX = -sinP * sinY, upY = cosP, upZ = -sinP * cosY;
      const worldPerPx =
        (2 * cam.distance * TAN_HALF_FOV) / Math.max(1, canvas.clientHeight || 800);
      const shiftX = (-dx * rightX + dy * upX) * worldPerPx;
      const shiftY = dy * upY * worldPerPx;
      const shiftZ = (-dx * rightZ + dy * upZ) * worldPerPx;
      if (cam.focusProjectId && cam.focusBodyId) {
        cam.panOffset[0] += shiftX;
        cam.panOffset[1] += shiftY;
        cam.panOffset[2] += shiftZ;
      }
      cam.target[0] += shiftX;
      cam.target[1] += shiftY;
      cam.target[2] += shiftZ;
    };

    const clearAllPointers = () => {
      pointers.clear();
      dragMode = "none";
      hadMultiTouch = false;
      pinchPrevDist = 0;
    };

    const pickHit = (clientX: number, clientY: number): ScreenHit | null => {
      const rect = canvas.getBoundingClientRect();
      const mx = clientX - rect.left;
      const my = clientY - rect.top;
      let best: ScreenHit | null = null;
      let bestScore = Infinity;
      for (const h of stateRef.current.hits) {
        const d = Math.hypot(mx - h.x, my - h.y);
        if (d <= h.hitR + 6) {
          const score = d + (h.inFocusedGroup === false ? 36 : 0) + Math.min(18, h.depth * 0.004);
          if (score < bestScore) {
            bestScore = score;
            best = h;
          }
        }
      }
      return best;
    };

    const diveIntoHit = (hit: ScreenHit) => {
      if (hit.kind === "galaxy") {
        const sys = stateRef.current.systemByProjectId.get(hit.projectId);
        if (!sys) return;
        stateRef.current.reportedScope = "galaxy";
        setHighlightedGalaxyId(null);
        setPreviewBodyId(null);
        callbacksRef.current.onSelectProject(sys.galaxy.project.id);
        callbacksRef.current.onScopeChange("galaxy", null);
        flyTo({
          targetProjectId: null,
          targetBodyId: null,
          staticTarget: [sys.galaxy.center[0], sys.galaxy.center[1], sys.galaxy.center[2]],
          distance: Math.min(3350, Math.max(760, sys.maxStarR * 2.08)),
          pitch: 0.56,
          duration: 1180,
        });
      } else {
        const sys = stateRef.current.systemByProjectId.get(hit.projectId);
        const b = sys?.bodyById.get(hit.id);
        if (sys && b) flyToBody(sys.galaxy.project.id, b, true);
      }
    };

    const onPointerDown = (e: PointerEvent) => {
      if (e.pointerType === "touch") {
        e.preventDefault();
      } else if (e.button === 2 || e.button === 1) {
        e.preventDefault();
        e.stopPropagation();
      }
      if (e.pointerType !== "touch") {
        try {
          canvas.setPointerCapture(e.pointerId);
        } catch {
          // ignore synthetic or non-active pointer capture errors
        }
      }
      pointers.set(e.pointerId, { x: e.clientX, y: e.clientY });
      if (pointers.size === 1) {
        hadMultiTouch = false;
        if (e.button === 2 || e.button === 1 || (e.button === 0 && (e.shiftKey || e.altKey))) {
          dragMode = "pan";
        } else if (e.button === 0 || e.pointerType === "touch") {
          dragMode = "rotate";
        } else {
          dragMode = "none";
        }
        movedDist = 0;
        lastX = e.clientX;
        lastY = e.clientY;
      } else {
        hadMultiTouch = true;
        dragMode = "none";
        movedDist = 999;
        resetPinchAnchor();
      }
    };

    const onPointerMove = (e: PointerEvent) => {
      if (pointers.has(e.pointerId)) {
        if (e.pointerType === "touch" && e.cancelable) e.preventDefault();
        pointers.set(e.pointerId, { x: e.clientX, y: e.clientY });
      }
      if (pointers.size >= 2) {
        const pts = [...pointers.values()];
        const curDist = Math.hypot(pts[0].x - pts[1].x, pts[0].y - pts[1].y);
        const curMidX = (pts[0].x + pts[1].x) * 0.5;
        const curMidY = (pts[0].y + pts[1].y) * 0.5;
        if (pinchPrevDist >= 10 && curDist >= 10) {
          const cam = camRef.current;
          cam.fly = null;
          const ratio = Math.max(0.85, Math.min(1.18, pinchPrevDist / curDist));
          cam.distance = Math.max(0.015, Math.min(48000, cam.distance * ratio));
        }
        if (pinchPrevDist > 0) {
          const mdx = curMidX - pinchPrevMidX;
          const mdy = curMidY - pinchPrevMidY;
          const mSpan = Math.hypot(mdx, mdy);
          if (mSpan > 0.25 && mSpan < 180) {
            applyCameraPan(mdx, mdy);
          }
        }
        pinchPrevDist = curDist;
        pinchPrevMidX = curMidX;
        pinchPrevMidY = curMidY;
        return;
      }
      if (pointers.size === 1 && hadMultiTouch) {
        lastX = e.clientX;
        lastY = e.clientY;
        return;
      }
      if (dragMode !== "none") {
        const dx = e.clientX - lastX;
        const dy = e.clientY - lastY;
        lastX = e.clientX;
        lastY = e.clientY;
        movedDist += Math.hypot(dx, dy);
        if (movedDist > 2) {
          const cam = camRef.current;
          cam.fly = null;
          if (dragMode === "rotate") {
            cam.yaw -= dx * 0.0052;
            cam.pitch = Math.max(-1.42, Math.min(1.42, cam.pitch + dy * 0.0052));
            canvas.style.cursor = "grabbing";
          } else {
            applyCameraPan(dx, dy);
            canvas.style.cursor = "move";
          }
        }
      } else {
        const hit = pickHit(e.clientX, e.clientY);
        stateRef.current.hoveredId = hit?.id || null;
        canvas.style.cursor = hit ? "pointer" : "grab";
      }
    };

    const onPointerUp = (e: PointerEvent) => {
      if (!pointers.delete(e.pointerId)) return;
      if (pointers.size >= 2) {
        resetPinchAnchor();
        return;
      }
      if (pointers.size === 1) {
        const rem = [...pointers.values()][0]!;
        lastX = rem.x;
        lastY = rem.y;
        dragMode = "none";
        pinchPrevDist = 0;
        return;
      }
      const wasClick = !hadMultiTouch && dragMode === "rotate" && movedDist < 6 && e.type === "pointerup";
      dragMode = "none";
      hadMultiTouch = false;
      pinchPrevDist = 0;
      const curHit = pickHit(e.clientX, e.clientY);
      canvas.style.cursor = curHit ? "pointer" : "grab";
      if (wasClick) {
        const hit = curHit;
        if (e.pointerType === "touch") {
          const nowTs = performance.now();
          const isTouchDbl = Boolean(hit && lastTouchTapId === hit.id && nowTs - lastTouchTapAt < 340);
          lastTouchTapAt = nowTs;
          lastTouchTapId = hit?.id || null;
          if (isTouchDbl && hit) {
            diveIntoHit(hit);
            return;
          }
        }

        if (!hit) {
          setPreviewBodyId(null);
          setHighlightedGalaxyId(null);
        } else if (hit.kind === "galaxy") {
          setHighlightedGalaxyId(hit.id);
          setPreviewBodyId(null);
        } else {
          const sys = stateRef.current.systemByProjectId.get(hit.projectId);
          const b = sys?.bodyById.get(hit.id);
          if (b?.node) {
            setPreviewBodyId(b.id);
            setHighlightedGalaxyId(null);
          }
        }
      }
    };

    const onDblClick = (e: MouseEvent) => {
      e.preventDefault();
      const hit = pickHit(e.clientX, e.clientY);
      if (hit) diveIntoHit(hit);
    };

    const onTouchMoveBlock = (e: TouchEvent) => {
      if (e.cancelable) e.preventDefault();
    };

    const onGestureBlock = (e: Event) => {
      e.preventDefault();
    };

    const onVisibilityChange = () => {
      if (document.hidden) clearAllPointers();
    };

    const onWheel = (e: WheelEvent) => {
      e.preventDefault();
      const cam = camRef.current;
      cam.fly = null;
      const factor = Math.exp(Math.max(-240, Math.min(240, e.deltaY)) * 0.00115);
      cam.distance = Math.max(0.015, Math.min(48000, cam.distance * factor));
    };

    const onMouseBlock = (e: MouseEvent) => {
      if (e.button === 1 || e.button === 2) {
        e.preventDefault();
        e.stopPropagation();
      }
    };

    const onContextMenu = (e: MouseEvent) => {
      e.preventDefault();
      e.stopPropagation();
    };

    canvas.addEventListener("pointerdown", onPointerDown, { passive: false });
    canvas.addEventListener("pointermove", onPointerMove, { passive: false });
    canvas.addEventListener("pointerup", onPointerUp);
    canvas.addEventListener("pointercancel", onPointerUp);
    canvas.addEventListener("lostpointercapture", onPointerUp);
    window.addEventListener("pointerup", onPointerUp);
    window.addEventListener("pointercancel", onPointerUp);
    window.addEventListener("blur", clearAllPointers);
    document.addEventListener("visibilitychange", onVisibilityChange);
    canvas.addEventListener("touchmove", onTouchMoveBlock, { passive: false });
    canvas.addEventListener("gesturestart", onGestureBlock, { passive: false });
    canvas.addEventListener("gesturechange", onGestureBlock, { passive: false });
    canvas.addEventListener("dblclick", onDblClick);
    canvas.addEventListener("wheel", onWheel, { passive: false });
    canvas.addEventListener("mousedown", onMouseBlock, { passive: false, capture: true });
    canvas.addEventListener("auxclick", onMouseBlock, { passive: false, capture: true });
    canvas.addEventListener("contextmenu", onContextMenu, { passive: false, capture: true });

    return () => {
      cancelAnimationFrame(rafId);
      canvas.removeEventListener("pointerdown", onPointerDown);
      canvas.removeEventListener("pointermove", onPointerMove);
      canvas.removeEventListener("pointerup", onPointerUp);
      canvas.removeEventListener("pointercancel", onPointerUp);
      canvas.removeEventListener("lostpointercapture", onPointerUp);
      window.removeEventListener("pointerup", onPointerUp);
      window.removeEventListener("pointercancel", onPointerUp);
      window.removeEventListener("blur", clearAllPointers);
      document.removeEventListener("visibilitychange", onVisibilityChange);
      canvas.removeEventListener("touchmove", onTouchMoveBlock);
      canvas.removeEventListener("gesturestart", onGestureBlock);
      canvas.removeEventListener("gesturechange", onGestureBlock);
      canvas.removeEventListener("dblclick", onDblClick);
      canvas.removeEventListener("wheel", onWheel);
      canvas.removeEventListener("mousedown", onMouseBlock, { capture: true });
      canvas.removeEventListener("auxclick", onMouseBlock, { capture: true });
      canvas.removeEventListener("contextmenu", onContextMenu, { capture: true });
      gl.deleteBuffer(quadBuf);
      gl.deleteBuffer(lodBuf);
      gl.deleteBuffer(lineBuf);
      gl.deleteVertexArray(quadVao);
      gl.deleteVertexArray(skyVao);
      gl.deleteVertexArray(lodVao);
      gl.deleteVertexArray(lineVao);
      Object.values(progs).forEach(p => gl.deleteProgram(p));
    };
  }, [flyTo, flyToBody]);

  const previewBody = previewBodyId && activeSystem ? activeSystem.bodyById.get(previewBodyId) || null : null;
  const previewNode: ProgressNode | null = previewBody?.node || null;

  const activeProject = projects.find(p => p.id === activeProjectId) || null;
  const totalUniverseCards = useMemo(
    () => projects.reduce((sum, p) => sum + p.totalCards, 0),
    [projects],
  );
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
    if (cosmosScope !== "galaxy" || !activeProjectId || !previewBodyId || !previewNode) {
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
        const cache = previewDetailCacheRef.current;
        if (cache.size >= 64) {
          const oldest = cache.keys().next().value;
          if (oldest !== undefined) cache.delete(oldest);
        }
        cache.set(cacheKey, detail);
        setPreviewDetail(detail);
      })
      .catch(() => {
        if (!ac.signal.aborted) setPreviewDetail(null);
      })
      .finally(() => {
        if (!ac.signal.aborted) setPreviewLoading(false);
      });
    return () => ac.abort();
  }, [cosmosScope, activeProjectId, previewBodyId, previewStateVersion, Boolean(previewNode)]);

  const previewLeanPaths = useMemo(
    () => (previewDetail ? previewDetail.ownedPaths.filter(p => p.endsWith(".lean")) : []),
    [previewDetail],
  );
  const primaryLeanPath = previewLeanPaths[0] || previewDetail?.targetPath || null;
  const completedCount =
    snapshotMatches && snapshot
      ? snapshot.nodes.filter(n => n.status === "completed").length
      : activeProject?.completedCards ?? 0;
  const totalCount =
    snapshotMatches && snapshot
      ? snapshot.nodes.filter(n => n.status !== "canceled" && n.status !== "error").length
      : activeProject?.totalCards ?? 0;
  const pct = totalCount > 0 ? Math.round((completedCount / totalCount) * 100) : 0;

  return (
    <div className="cosmos-stage">
      {webglError ? (
        <div className="vl-loading cosmos-hud-dark" style={{ height: "100%", flexDirection: "column", gap: 12 }}>
          <p className="vl-error">{webglError}</p>
          <button type="button" className="vl-btn primary" onClick={onSwitchTo2D}>
            切换到 2D 卡片拓扑图
          </button>
        </div>
      ) : (
        <>
          <canvas ref={canvasRef} className="cosmos-canvas" aria-label="Voirilean 3D 形式化宇宙" />
          <svg ref={labelSvgRef} className="cosmos-labels" aria-hidden="true" />
        </>
      )}

      {/* Top-Left Minimal Telemetry HUD */}
      <div className="cosmos-hud-tl cosmos-hud-dark">
        <div className="cosmos-telemetry-pill vl-glass">
          <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 10 }}>
            <strong style={{ fontSize: 13.5, letterSpacing: "-0.02em" }}>
              {cosmosScope === "universe"
                ? `形式化宇宙 · ${projects.length} 座星系 · ${totalUniverseCards.toLocaleString()} 张真实任务卡`
                : (snapshotMatches ? snapshot?.project.title : null) || activeProject?.title || "正在载入星系…"}
            </strong>
            {cosmosScope === "galaxy" && (
              <span className="mono" style={{ fontSize: 12, color: "var(--text-2)" }}>
                {completedCount}/{totalCount} ({pct}%)
              </span>
            )}
          </div>
          <div className="cosmos-telemetry-row mono">
            {cosmosScope === "universe" ? (
              <span>
                {isCoarsePointer
                  ? "单指旋转 · 双指缩放与平移 · 双击星系飞入"
                  : "左键旋转 · 右键平移 · 滚轮缩放 · 双击任意星系飞入"}
              </span>
            ) : (
              <>
                {snapshotMatches && snapshot?.codeStats ? (
                  <span>
                    {snapshot.codeStats.leanCodeLines.toLocaleString()} 行 Lean · {snapshot.codeStats.theorems} 定理
                  </span>
                ) : activeProject ? (
                  <span>
                    {activeProject.codeStats.leanCodeLines.toLocaleString()} 行 Lean · {activeProject.codeStats.theorems} 定理
                  </span>
                ) : null}
                <span title="连续三级距离降级 LOD 实时分布">
                  · 3D {lodCounts.d3} · 2D {lodCounts.d2} · 星点 {lodCounts.pts}
                </span>
              </>
            )}
          </div>
          {snapshotMatches && snapshot?.warnings?.length ? (
            <div style={{ fontSize: 11.5, color: "#FCD34D" }}>
              {snapshot.warnings[0]}
            </div>
          ) : null}
        </div>
      </div>

      {/* Lightweight 344px Preview Card (Single-click Celestial Body inside a Galaxy) */}
      {cosmosScope === "galaxy" && previewNode && previewBody && activeSystem && (
        <aside className="cosmos-preview vl-glass cosmos-hud-dark" aria-label="卡片星球预览">
          <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 8 }}>
            <div style={{ display: "flex", alignItems: "center", gap: 7, minWidth: 0 }}>
              <span className={`vl-dot lg dot-${previewNode.status}`} />
              <code style={{ fontSize: 12.5, fontWeight: 600 }}>{previewNode.id}</code>
              <span className="vl-badge">{CARD_KIND_LABELS[previewNode.cardKind] || previewNode.cardKind}</span>
              <span style={{ fontSize: 11.5, color: "var(--text-2)" }}>
                {CARD_STATUS_META[previewNode.status]?.label || previewNode.status}
              </span>
            </div>
            <button type="button" className="icon-button" onClick={() => setPreviewBodyId(null)} aria-label="关闭预览">
              <X size={15} />
            </button>
          </div>
          <div>
            <h3 style={{ margin: 0, fontSize: 15.5, fontWeight: 600, lineHeight: 1.4 }}>{previewNode.title}</h3>
            {previewNode.parentCardCode && (
              <div style={{ marginTop: 4, fontSize: 11.5, color: "var(--text-3)" }}>
                拆自 <code style={{ color: "var(--text-2)" }}>{previewNode.parentCardCode}</code> · 深度 D{previewNode.splitDepth}
              </div>
            )}
          </div>
          <div className="cosmos-preview-stats">
            <div className="cosmos-preview-stat">
              <span>完成耗时</span>
              <strong className="mono">
                {previewDetail ? durationMs(previewDetail.completionDurationMs) : previewLoading ? "…" : "—"}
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
                {previewDetail ? previewLeanPaths.length : previewLoading ? "…" : "—"}
              </strong>
            </div>
          </div>
          <div style={{ display: "flex", flexWrap: "wrap", gap: 8 }}>
            <button
              type="button"
              className="vl-btn primary"
              style={{ flex: 1 }}
              onClick={() => onOpenDossier(previewNode.id, previewDetail)}
            >
              查看完整档案
            </button>
            <button
              type="button"
              className="vl-btn"
              onClick={() => flyToBody(activeSystem.galaxy.project.id, previewBody, true)}
              title="平滑拉近至该星球近轨"
            >
              <Focus size={14} /> 飞入近轨
            </button>
            {primaryLeanPath && (
              <button
                type="button"
                className="vl-btn"
                onClick={() => onOpenCodeForCard(previewNode.id, primaryLeanPath)}
                title="对照阅读数学笔记与 Lean 源码"
              >
                <Code2 size={14} /> 读码
              </button>
            )}
          </div>
        </aside>
      )}
    </div>
  );
}
