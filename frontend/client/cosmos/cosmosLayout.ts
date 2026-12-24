import { compareProjects } from "../domain";
import type { ProgressNode, ProjectSummary } from "../schema";

export type Vec3 = [number, number, number];

export interface UniverseGalaxy {
  project: ProjectSummary;
  center: Vec3;
  radius: number;
}

export type BodyVisualKind = "blackhole" | "whitehole" | "star" | "planet" | "crystal";

export interface CosmosBody {
  id: string;
  node: ProgressNode | null; // null only for synthetic nascent singularity when TERMINAL is not yet created
  label: string;
  title: string;
  visualKind: BodyVisualKind;
  parentId: string | null;
  starId: string | null; // top-level star illuminating planets/moons
  tier: number; // 0 = BH/WH, 1 = star or genesis crystal, 2 = planet, 3 = moon
  orbitR: number;
  orbitY?: number; // cylindrical Y height for coherent-rotation 3D Galactic Bulge & Spiral Disc stars
  hillR: number; // safe outer radius allocated to this body's children (non-overlapping Hill sphere)
  orbitSpeed: number;
  inc: number;
  phase: number;
  baseR: number;
  archetype: number; // 0=gas, 1=ringed, 2=terran, 3=glacial, 4=volcanic
  hasRing: boolean;
  ringStyle?: 0 | 1 | 2; // 0=none, 1=single equatorial ring, 2=dual astrolabe rings (Tier-1 SPEC)
  seed: number;
  subtreeSize?: number;
  isSupergiant?: boolean;
  fixedPos?: Vec3;
  statusCode: number; // 0=completed, 1=active, 2=ready, 3=blocked, 4=error
}

export function bodyVisualExtent(
  baseR: number,
  visualKind: BodyVisualKind,
  ringStyle: 0 | 1 | 2,
  hasRing: boolean,
): number {
  if (visualKind === "crystal") {
    if (ringStyle === 2) return baseR * 2.38;
    if (ringStyle === 1) return baseR * 2.15;
    return baseR * 1.15;
  }
  if (hasRing) return baseR * 2.48;
  return baseR * 1.15;
}

export interface CosmosSpread {
  planetFarT?: number; // 0 = exact close-up physical orbit, 1 = far-distance dispersed orbit
  moonFarT?: number; // 0 = exact close-up physical orbit, 1 = far-distance dispersed orbit
}

export const CARD_DAG_NODE_W = 196;
export const CARD_DAG_NODE_H = 62;

export interface DagNodeLayout {
  node: ProgressNode;
  x: number;
  y: number;
  col: number;
  row: number;
}

export interface DagEdgeLayout {
  source: string;
  target: string;
  waypoints?: { x: number; y: number }[];
}

export interface DagLayoutResult {
  nodes: DagNodeLayout[];
  byId: Map<string, DagNodeLayout>;
  edges: DagEdgeLayout[];
  width: number;
  height: number;
}

export function hashStr(s: string): number {
  let h = 2166136261 >>> 0;
  for (let i = 0; i < s.length; i++) {
    h ^= s.charCodeAt(i);
    h = Math.imul(h, 16777619) >>> 0;
  }
  return h >>> 0;
}

export function statusToShaderCode(status: string): number {
  switch (status) {
    case "completed":
      return 0;
    case "active":
    case "pending_approval":
    case "needs_human_review":
      return 1;
    case "ready":
      return 2;
    case "blocked":
      return 3;
    case "error":
      return 4;
    case "canceled":
      return 5;
    default:
      return 3;
  }
}

export function statusPointRgb(
  status: string,
  archetype: number,
  visualKind: BodyVisualKind,
  seed = 0.5,
): Vec3 {
  if (status === "error") return [1.0, 0.42, 0.26];
  if (status === "canceled") return [0.50, 0.52, 0.58];
  if (status === "active" || status === "pending_approval" || status === "needs_human_review") {
    return visualKind === "crystal" ? [0.66, 0.88, 1.0] : [0.58, 0.86, 1.0];
  }
  if (status === "blocked") return visualKind === "crystal" ? [0.68, 0.66, 0.62] : [0.62, 0.68, 0.78];
  if (visualKind === "crystal") return status === "ready" ? [0.94, 0.92, 0.82] : [1.0, 0.88, 0.58];
  const t = ((seed * 13.7 + archetype * 0.23) % 1 + 1) % 1;
  if (visualKind === "star") {
    if (status === "ready") return t < 0.5 ? [0.94, 0.97, 1.0] : [0.80, 0.90, 1.0];
    if (t < 0.22) return [1.0, 0.80, 0.56];
    if (t < 0.52) return [1.0, 0.90, 0.72];
    if (t < 0.76) return [1.0, 0.96, 0.90];
    return t < 0.90 ? [0.92, 0.96, 1.0] : [0.76, 0.89, 1.0];
  }
  if (t < 0.20) return [1.0, 0.82, 0.60];
  if (t < 0.42) return [1.0, 0.94, 0.84];
  return t < 0.68 ? [0.92, 0.96, 1.0] : [0.72, 0.87, 1.0];
}

export function buildUniverseGalaxies(projects: ProjectSummary[]): UniverseGalaxy[] {
  if (!projects.length) return [];
  const ordered = [...projects].sort(compareProjects);
  const goldenAngle = 2.399963229728653;
  const raw = ordered.map((project, i) => {
    const h = hashStr(project.id);
    let center: Vec3 = [0, 0, 0];
    if (i > 0) {
      const r = 3800 * Math.sqrt(i);
      const ang = i * goldenAngle + ((h % 100) / 100) * 0.4;
      const y = (((h >>> 8) % 200) / 100 - 1) * 420;
      center = [Math.cos(ang) * r, y, Math.sin(ang) * r];
    }
    const radius = Math.min(1850, Math.max(520, 440 + Math.sqrt(Math.max(1, project.totalCards)) * 38));
    return {
      project,
      center,
      radius,
    };
  });

  if (raw.length > 1) {
    let sx = 0;
    let sy = 0;
    let sz = 0;
    for (const g of raw) {
      sx += g.center[0];
      sy += g.center[1];
      sz += g.center[2];
    }
    const cx = sx / raw.length;
    const cy = sy / raw.length;
    const cz = sz / raw.length;
    for (const g of raw) {
      g.center = [g.center[0] - cx, g.center[1] - cy, g.center[2] - cz];
    }
  }
  return raw;
}

export const SYNTHETIC_TERMINAL_ID = "__NASCENT_TERMINAL__";

function isDebrisNode(n: ProgressNode): boolean {
  return n.status === "canceled" || (n.status === "error" && Boolean(n.splitRolledBack));
}

/**
 * Deterministic 3-tier Continuous Galactic Bulge & Balanced Logarithmic Spiral synthesizer
 * (from a brand-new 1-card GENESIS project up to 1,280+ cards at splitDepth 17+):
 *   Tier 0 = TERMINAL Black Hole & outer GENESIS White Hole
 *   Tier 1 = Coherent-rotation 3D Galactic Bulge & Balanced Spiral Arm Stars (+ GENESIS SPEC Crystals)
 *   Tier 2 = Planets orbiting a Star (disjoint up close, smooth star-stream dispersion far away)
 *   Tier 3 = Leaf Moons orbiting a Planet (strict 0 <= tier <= 3)
 */
export function buildGalaxyBodies(
  nodes: ProgressNode[],
  edges: { source: string; target: string }[],
): CosmosBody[] {
  const byId = new Map(nodes.map(n => [n.id, n]));
  const activeTerminal = nodes.find(
    n => n.cardKind === "TERMINAL" && n.status !== "canceled" && n.status !== "error",
  );
  const genesis = nodes.find(n => n.cardKind === "GENESIS");

  const centerId = activeTerminal ? activeTerminal.id : SYNTHETIC_TERMINAL_ID;
  const bodies: CosmosBody[] = [];

  // 1. Central Supermassive Black Hole (TERMINAL or Nascent Singularity)
  const blackHoleBody: CosmosBody = {
    id: centerId,
    node: activeTerminal || null,
    label: activeTerminal ? activeTerminal.id : "TERMINAL (待创世)",
    title: activeTerminal ? activeTerminal.title : "等待 GENESIS 创世提交终极目标",
    visualKind: "blackhole",
    parentId: null,
    starId: null,
    tier: 0,
    orbitR: 0,
    hillR: 0,
    orbitSpeed: 0,
    inc: 0,
    phase: 0,
    baseR: 4.2,
    archetype: 0,
    hasRing: false,
    seed: 0.13,
    fixedPos: [0, 0, 0],
    statusCode: activeTerminal ? statusToShaderCode(activeTerminal.status) : 3,
  };
  bodies.push(blackHoleBody);

  // Build reverse dependency lookup (dependents) as fallback parent for standalone admin-created cards
  const dependentsOf = new Map<string, string[]>();
  for (const e of edges) {
    if (e.source === e.target) continue;
    const arr = dependentsOf.get(e.source) || [];
    arr.push(e.target);
    dependentsOf.set(e.source, arr);
  }

  // Resolve parent ID for every non-root card: live cards skip rolled-back/canceled ancestors to attach to their nearest live ancestor
  const findLiveAncestor = (startId: string | null | undefined, selfId: string): string | null => {
    let curId = startId;
    const visited = new Set<string>([selfId]);
    while (curId && byId.has(curId) && !visited.has(curId)) {
      visited.add(curId);
      const anc = byId.get(curId)!;
      if (!isDebrisNode(anc)) return anc.id;
      curId = anc.parentCardCode;
    }
    return null;
  };

  const rawParent = new Map<string, string>();
  for (const n of nodes) {
    if (n.id === centerId || (genesis && n.id === genesis.id) || isDebrisNode(n)) continue;
    if (n.cardKind === "MILESTONE") {
      rawParent.set(n.id, centerId);
      continue;
    }
    const liveAnc = findLiveAncestor(n.parentCardCode, n.id);
    if (liveAnc) {
      rawParent.set(n.id, liveAnc);
    } else if (n.cardKind === "SPEC" && genesis) {
      rawParent.set(n.id, genesis.id);
    } else if (n.cardKind === "TERMINAL") {
      rawParent.set(n.id, centerId);
    } else {
      const liveDeps = (dependentsOf.get(n.id) || [])
        .map(id => byId.get(id))
        .filter((x): x is ProgressNode => x !== undefined && x.id !== n.id && !isDebrisNode(x));
      rawParent.set(n.id, liveDeps[0] ? liveDeps[0].id : centerId);
    }
  }

  // Break any accidental cycles cleanly so tree walk always terminates at centerId or genesis.id
  const childrenByParent = new Map<string, ProgressNode[]>();
  for (const n of nodes) {
    if (n.id === centerId || (genesis && n.id === genesis.id) || isDebrisNode(n)) continue;
    let p = rawParent.get(n.id) || centerId;
    const seen = new Set<string>([n.id]);
    let cur: string | undefined = p;
    let cyclic = false;
    while (cur && cur !== centerId && cur !== genesis?.id) {
      if (seen.has(cur)) {
        cyclic = true;
        break;
      }
      seen.add(cur);
      cur = rawParent.get(cur);
    }
    if (cyclic) p = centerId;
    const list = childrenByParent.get(p) || [];
    list.push(n);
    childrenByParent.set(p, list);
  }

  const sortKids = (arr: ProgressNode[]) =>
    arr.sort((a, b) => b.priority - a.priority || a.id.localeCompare(b.id));

  const getLiveNonSpecKids = (id: string): ProgressNode[] =>
    (childrenByParent.get(id) || []).filter(k => k.cardKind !== "SPEC");

  const makeSubtreeHeight = (getKids: (id: string) => ProgressNode[]) => {
    const memo = new Map<string, number>();
    const fn = (id: string): number => {
      const cached = memo.get(id);
      if (cached !== undefined) return cached;
      let h = 0;
      for (const k of getKids(id)) h = Math.max(h, 1 + fn(k.id));
      memo.set(id, h);
      return h;
    };
    return fn;
  };
  const liveSubtreeHeight = makeSubtreeHeight(getLiveNonSpecKids);
  const allSubtreeHeight = makeSubtreeHeight(id => childrenByParent.get(id) || []);

  const countMemo = new Map<string, number>();
  const subtreeCount = (id: string): number => {
    const cached = countMemo.get(id);
    if (cached !== undefined) return cached;
    let total = 1;
    for (const k of childrenByParent.get(id) || []) total += subtreeCount(k.id);
    countMemo.set(id, total);
    return total;
  };

  const relaxBodies3D = <T extends { x: number; y: number; z: number }>(
    items: T[],
    opts: {
      passes: number;
      reqDist: (a: T, b: T) => number;
      tol: number;
      pushScale: number;
      yScale: number;
      coreXZ: (item: T) => number;
      core3D?: (item: T) => number;
      coreSetsOverlap?: boolean;
    },
  ) => {
    for (let pass = 0; pass < opts.passes; pass++) {
      let anyOverlap = false;
      for (let i = 0; i < items.length; i++) {
        const pi = items[i]!;
        for (let j = i + 1; j < items.length; j++) {
          const pj = items[j]!;
          const reqD = opts.reqDist(pi, pj);
          const dx = pj.x - pi.x, dy = pj.y - pi.y, dz = pj.z - pi.z;
          const d2 = dx * dx + dy * dy + dz * dz;
          if (d2 < reqD * reqD) {
            const d = Math.sqrt(d2) || 0.01;
            if (reqD - d > opts.tol) anyOverlap = true;
            const push = (reqD - d) * opts.pushScale;
            const nx = dx / d, ny = (dy / d) * opts.yScale, nz = dz / d;
            pi.x -= nx * push; pi.y -= ny * push; pi.z -= nz * push;
            pj.x += nx * push; pj.y += ny * push; pj.z += nz * push;
          }
        }
      }
      for (let i = 0; i < items.length; i++) {
        const p = items[i]!;
        const minXZ = opts.coreXZ(p);
        const rxz = Math.hypot(p.x, p.z);
        if (rxz < minXZ) {
          if (rxz < 0.001) { p.x = Math.cos(i * goldenAngle) * minXZ; p.z = Math.sin(i * goldenAngle) * minXZ; }
          else { const sc = minXZ / rxz; p.x *= sc; p.z *= sc; }
          if (opts.coreSetsOverlap) anyOverlap = true;
        }
        if (opts.core3D) {
          const min3 = opts.core3D(p);
          const r3 = Math.hypot(p.x, p.y, p.z);
          if (r3 < min3) { const sc = min3 / (r3 || 1); p.x *= sc; p.y *= sc; p.z *= sc; }
        }
      }
      if (!anyOverlap) break;
    }
  };

  interface StarEntry {
    node: ProgressNode;
    armIdx: number;
    hop: number;
    isCrystal: boolean;
    subtreeSize: number;
    planetKids: ProgressNode[];
  }

  // Expand deep / wide split hubs under centerId into Primary & Companion Sector Stars / SPEC Hubs (strictly max 3 tiers)
  const centerMainline = [...(childrenByParent.get(centerId) || [])];
  sortKids(centerMainline);

  const armCount = Math.max(1, centerMainline.length);
  const starQueue: StarEntry[] = [];
  const starEntries: StarEntry[] = [];

  centerMainline.forEach((k, idx) => {
    const entry: StarEntry = {
      node: k,
      armIdx: idx,
      hop: 0,
      isCrystal: k.cardKind === "SPEC",
      subtreeSize: subtreeCount(k.id),
      planetKids: [],
    };
    starQueue.push(entry);
    starEntries.push(entry);
  });

  while (starQueue.length > 0) {
    const cur = starQueue.shift()!;
    const mainlineKids = [...(childrenByParent.get(cur.node.id) || [])];
    if (!mainlineKids.length) continue;
    sortKids(mainlineKids);

    let promotedIdx = 0;
    for (const v of mainlineKids) {
      const promoteNonSpec = !cur.isCrystal && v.cardKind !== "SPEC";
      const shouldPromote = promoteNonSpec
        ? (() => {
            const hVal = liveSubtreeHeight(v.id);
            const vLiveKidsCount = getLiveNonSpecKids(v.id).length;
            return hVal >= 2 || (hVal === 1 && (vLiveKidsCount >= 3 || mainlineKids.length >= 5));
          })()
        : (() => {
            const hAll = allSubtreeHeight(v.id);
            const vKidsCount = (childrenByParent.get(v.id) || []).length;
            return hAll >= 2 || (hAll === 1 && (vKidsCount >= 3 || mainlineKids.length >= 5));
          })();

      if (shouldPromote) {
        const nextArmIdx =
          cur.hop <= 1 ? (cur.armIdx + promotedIdx++) % Math.max(1, armCount) : cur.armIdx;
        const promoted: StarEntry = {
          node: v,
          armIdx: nextArmIdx,
          hop: cur.hop + 1,
          isCrystal: v.cardKind === "SPEC",
          subtreeSize: subtreeCount(v.id),
          planetKids: [],
        };
        starQueue.push(promoted);
        starEntries.push(promoted);
        continue;
      }
      cur.planetKids.push(v);
    }
  }

  // Place all Tier-1 Stars via Power-Law Stellar Classes + Compact 3D Core Bulge + 2-Arm Grand-Design Whirlpool Spiral
  const GALAXY_PATTERN_SPEED = 0.0052;
  const goldenAngle = 2.399963229728653;

  // Bottom-up exact geometric footprint synthesizer for any Tier-1 parent's Tier-2 planets & Tier-3 moons
  const buildSubtreeBodies = (
    parent: CosmosBody,
    directPlanetKids: ProgressNode[],
    isCrystalParent: boolean,
  ): { planets: CosmosBody[]; moons: CosmosBody[]; systemR: number } => {
    const parentExtent = isCrystalParent
      ? bodyVisualExtent(parent.baseR, "crystal", 2, true)
      : parent.baseR * 2.55;
    if (!directPlanetKids.length) {
      parent.hillR = Math.max(parent.hillR, parentExtent * 1.15);
      return { planets: [], moons: [], systemR: parentExtent };
    }

    const orderedKids = [...directPlanetKids];
    sortKids(orderedKids);
    const isSg = Boolean(parent.isSupergiant);

    interface PreparedPlanet {
      body: CosmosBody;
      moons: CosmosBody[];
      footprint: number;
    }

    const prepared: PreparedPlanet[] = orderedKids.map((k, idx) => {
      const h = hashStr(k.id);
      const seed = ((h % 9973) + 1) / 9973;
      const archetype = k.status === "error" ? 4 : [2, 1, 0, 3, 2, 1][h % 6];
      const visualKind: BodyVisualKind = k.cardKind === "SPEC" ? "crystal" : "planet";
      const hasRing =
        visualKind === "crystal" ||
        (visualKind === "planet" &&
          (archetype === 1 || k.status === "error") &&
          k.status !== "blocked");
      const ringStyle: 0 | 1 | 2 = visualKind === "crystal" ? 1 : hasRing ? 1 : 0;
      const baseR = isCrystalParent
        ? Math.max(0.08, parent.baseR * (0.18 + (h % 6) * 0.008))
        : parent.baseR * (0.072 + (h % 8) * 0.005);

      // Collect & flatten any remaining descendants under this Tier-2 body into Tier-3 moons
      const directMoons = [...(childrenByParent.get(k.id) || [])];
      const mainMoons: ProgressNode[] = [];
      if (directMoons.length > 0) {
        sortKids(directMoons);
        const walkQueue: ProgressNode[] = [...directMoons];
        while (walkQueue.length > 0) {
          const cur = walkQueue.shift()!;
          mainMoons.push(cur);
          const deeper = childrenByParent.get(cur.id) || [];
          if (deeper.length > 0) {
            const sortedDeeper = [...deeper];
            sortKids(sortedDeeper);
            for (const d of sortedDeeper) walkQueue.push(d);
          }
        }
      }

      const moonBodies: CosmosBody[] = [];
      const parentClear = (hasRing ? 2.95 : 2.55) * baseR;
      const gapM = Math.max(0.10, baseR * 0.62);
      let prevMoonOrbit = 0;
      let prevMoonVis = 0;

      mainMoons.forEach((m, mIdx) => {
        const hm = hashStr(m.id);
        const mSeed = ((hm % 9973) + 1) / 9973;
        const mArch = m.status === "error" ? 4 : [3, 0, 2, 3][hm % 4];
        const mKind: BodyVisualKind = m.cardKind === "SPEC" ? "crystal" : "planet";
        const mBaseR = Math.max(0.025, baseR * (0.20 + (hm % 5) * 0.014));
        const mVis = bodyVisualExtent(mBaseR, mKind, 0, false);

        const mOrbitR =
          mIdx === 0
            ? isCrystalParent
              ? parentClear + mVis + gapM * 0.5
              : Math.max(parentClear + mVis + gapM * 0.5, Math.max(2.3, baseR * 13.0))
            : prevMoonOrbit + prevMoonVis + mVis + gapM;

        prevMoonOrbit = mOrbitR;
        prevMoonVis = mVis;

        moonBodies.push({
          id: m.id,
          node: m,
          label: m.id,
          title: m.title,
          visualKind: mKind,
          parentId: k.id,
          starId: parent.starId,
          tier: 3,
          orbitR: mOrbitR,
          hillR: mBaseR * 2.5,
          orbitSpeed: 0.055 / Math.pow(1 + mIdx * 0.35, 0.72),
          inc: (((hm >> 5) % 100) / 100 - 0.5) * 0.25,
          phase: mIdx * goldenAngle + ((hm >> 11) % 100) * 0.05,
          baseR: mBaseR,
          archetype: mArch,
          hasRing: false,
          ringStyle: 0,
          seed: mSeed,
          statusCode: statusToShaderCode(m.status),
        });
      });

      const ownExtent = bodyVisualExtent(baseR, visualKind, ringStyle, hasRing);
      const footprint =
        moonBodies.length > 0
          ? Math.max(ownExtent, prevMoonOrbit + prevMoonVis + gapM * 0.5)
          : ownExtent;
      const hillR = Math.max(baseR * 5.2, footprint * 1.08);

      const planetBody: CosmosBody = {
        id: k.id,
        node: k,
        label: k.id,
        title: k.title,
        visualKind,
        parentId: parent.id,
        starId: parent.starId,
        tier: 2,
        orbitR: 0,
        hillR,
        orbitSpeed: 0.030 / Math.pow(1 + idx * 0.35, 0.72),
        inc: (((h >> 5) % 100) / 100 - 0.5) * 0.18,
        phase: idx * goldenAngle + ((h >> 11) % 100) * 0.03,
        baseR,
        archetype,
        hasRing,
        ringStyle,
        seed,
        statusCode: statusToShaderCode(k.status),
      };

      return { body: planetBody, moons: moonBodies, footprint };
    });

    const minClear = isCrystalParent
      ? Math.max(parentExtent + parent.baseR * 1.15, 3.6)
      : isSg
        ? 15.5
        : 10.5;
    const gapP = isCrystalParent
      ? Math.max(0.55, parent.baseR * 0.65)
      : isSg
        ? 1.8
        : 1.3;

    const minOrbits: number[] = [];
    for (let i = 0; i < prepared.length; i++) {
      if (i === 0) {
        minOrbits.push(minClear + prepared[0]!.footprint);
      } else {
        minOrbits.push(minOrbits[i - 1]! + prepared[i - 1]!.footprint + prepared[i]!.footprint + gapP);
      }
    }

    // For airy PROOF star systems with only a few planets, gently spread toward nominal range without ever shrinking below minOrbits
    const finalOrbits = [...minOrbits];
    if (!isCrystalParent) {
      const targetMax = isSg ? 31.0 : 21.5;
      const lastMin = minOrbits[minOrbits.length - 1]!;
      if (prepared.length === 1) {
        finalOrbits[0] = Math.max(minOrbits[0]!, isSg ? 22.5 : 16.5);
      } else if (lastMin < targetMax) {
        const extra = targetMax - lastMin;
        for (let i = 0; i < finalOrbits.length; i++) {
          finalOrbits[i] = minOrbits[i]! + (extra * i) / (finalOrbits.length - 1);
        }
      }
    }

    const planets: CosmosBody[] = [];
    const moons: CosmosBody[] = [];
    for (let i = 0; i < prepared.length; i++) {
      const item = prepared[i]!;
      item.body.orbitR = finalOrbits[i]!;
      planets.push(item.body);
      for (const m of item.moons) moons.push(m);
    }

    const lastIdx = prepared.length - 1;
    const systemR = Math.max(parentExtent, finalOrbits[lastIdx]! + prepared[lastIdx]!.footprint + gapP);
    parent.hillR = Math.max(parent.hillR, systemR * 1.06);
    return { planets, moons, systemR };
  };

  const liveStars = [...starEntries].sort(
    (a, b) => a.hop - b.hop || b.node.priority - a.node.priority || a.node.id.localeCompare(b.node.id),
  );

  // Identify Supergiant Beacon Stars (top primary chapters + top major deep hubs, capped at 12)
  const supergiantSet = new Set<string>();
  const primaryNonCrystal = liveStars
    .filter(s => s.hop === 0 && !s.isCrystal)
    .sort((a, b) => b.subtreeSize - a.subtreeSize || b.node.priority - a.node.priority || a.node.id.localeCompare(b.node.id));
  const primarySuperLimit = Math.min(6, Math.max(3, Math.ceil(centerMainline.length * 0.55)));
  for (let i = 0; i < Math.min(primarySuperLimit, primaryNonCrystal.length); i++) {
    supergiantSet.add(primaryNonCrystal[i]!.node.id);
  }
  const deepMajors = liveStars
    .filter(s => s.hop >= 1 && !s.isCrystal && s.subtreeSize >= 28 && !supergiantSet.has(s.node.id))
    .sort((a, b) => b.subtreeSize - a.subtreeSize || a.node.id.localeCompare(b.node.id));
  const usedDeepRoots = new Set<string>();
  for (const dm of deepMajors) {
    if (supergiantSet.size >= 12) break;
    const rootKey = dm.node.id.slice(0, 3);
    if (usedDeepRoots.has(rootKey)) continue;
    usedDeepRoots.add(rootKey);
    supergiantSet.add(dm.node.id);
  }
  if (supergiantSet.size < 9) {
    for (const dm of deepMajors) {
      if (supergiantSet.size >= 11) break;
      supergiantSet.add(dm.node.id);
    }
  }

  // Pre-build Tier-1 stars/crystals and their exact bottom-up Tier-2/Tier-3 systems so 3D repulsion uses true footprints
  interface PrebuiltStar {
    entry: StarEntry;
    body: CosmosBody;
    planets: CosmosBody[];
    moons: CosmosBody[];
    systemR: number;
    clearR: number;
  }

  const prebuiltStars = new Map<string, PrebuiltStar>();
  for (const s of liveStars) {
    const h = hashStr(s.node.id);
    const seed = ((h % 9973) + 1) / 9973;
    const isSupergiant = !s.isCrystal && supergiantSet.has(s.node.id);
    const baseR = s.isCrystal
      ? 1.05 + Math.min(0.65, Math.log10(Math.max(1, s.subtreeSize)) * 0.40) + (h % 9) * 0.03
      : isSupergiant
        ? 5.4 + Math.min(2.2, Math.log10(Math.max(10, s.subtreeSize)) * 0.9)
        : s.hop <= 2 || s.subtreeSize >= 18
          ? 3.3 + (h % 8) * 0.09
          : 2.05 + (h % 7) * 0.07;
    const body: CosmosBody = {
      id: s.node.id,
      node: s.node,
      label: s.node.id,
      title: s.node.title,
      visualKind: s.isCrystal ? "crystal" : "star",
      parentId: centerId,
      starId: s.isCrystal ? centerId : s.node.id,
      tier: 1,
      orbitR: 0,
      orbitY: 0,
      hillR: isSupergiant ? 38 : 26,
      orbitSpeed: GALAXY_PATTERN_SPEED,
      inc: 0,
      phase: 0,
      baseR,
      archetype: s.node.status === "error" ? 4 : 0,
      hasRing: s.isCrystal,
      ringStyle: s.isCrystal ? 2 : 0,
      seed,
      subtreeSize: s.subtreeSize,
      isSupergiant,
      statusCode: statusToShaderCode(s.node.status),
    };
    const sub = buildSubtreeBodies(body, s.planetKids, s.isCrystal);
    const clearR = s.isCrystal
      ? Math.max(30, sub.systemR + 5)
      : isSupergiant
        ? Math.max(45, Math.min(68, sub.systemR + 4))
        : Math.max(30, Math.min(54, sub.systemR + 4));
    prebuiltStars.set(s.node.id, {
      entry: s,
      body,
      planets: sub.planets,
      moons: sub.moons,
      systemR: sub.systemR,
      clearR,
    });
  }

  const SPIRAL_WINDING = 3.25;
  let spiralArmMinR = 185;
  let spiralDiscMaxR = 520;
  const N = liveStars.length;
  const placedLive: { pre: PrebuiltStar; x: number; y: number; z: number; clearR: number }[] = [];

  if (N <= 10) {
    liveStars.forEach((entry, idx) => {
      const pre = prebuiltStars.get(entry.node.id)!;
      const h = hashStr(entry.node.id);
      const r = 128 + idx * 38;
      const theta = idx * goldenAngle;
      const y = (((h >>> 5) % 200) / 100 - 1.0) * 18;
      placedLive.push({
        pre,
        x: Math.cos(theta) * r,
        y,
        z: Math.sin(theta) * r,
        clearR: pre.clearR,
      });
    });
  } else {
    const targetBulge = Math.min(Math.max(8, Math.round(N * 0.26)), 72);
    const bulgeStars: StarEntry[] = [];
    const rawArmStars: StarEntry[] = [];
    let bulgeSgCount = 0;
    for (let i = 0; i < N; i++) {
      const st = liveStars[i]!;
      const isSg = supergiantSet.has(st.node.id);
      if (isSg && bulgeSgCount >= 2) {
        rawArmStars.push(st);
      } else if (bulgeStars.length < targetBulge) {
        bulgeStars.push(st);
        if (isSg) bulgeSgCount++;
      } else {
        rawArmStars.push(st);
      }
    }

    const bulgeMaxR = Math.min(340, 145 + Math.sqrt(Math.max(1, bulgeStars.length)) * 23);
    for (let idx = 0; idx < bulgeStars.length; idx++) {
      const entry = bulgeStars[idx]!;
      const pre = prebuiltStars.get(entry.node.id)!;
      const h = hashStr(entry.node.id);
      const u = (idx + 0.5) / Math.max(1, bulgeStars.length);
      const r = 110 + (bulgeMaxR - 110) * Math.pow(u, 0.68);
      const theta = idx * goldenAngle + (((h % 100) / 100) - 0.5) * 0.24;
      const y = ((((h >>> 5) % 200) / 100) - 1.0) * (56 * (1 - 0.55 * u));
      placedLive.push({
        pre,
        x: Math.cos(theta) * r,
        y,
        z: Math.sin(theta) * r,
        clearR: pre.clearR,
      });
    }

    // 2-Arm Grand-Design Whirlpool Spiral (180° centrosymmetric -> full-wrap arms, feathered trailing spurs & wide dark inter-arm lanes)
    rawArmStars.sort(
      (a, b) =>
        a.armIdx - b.armIdx ||
        a.hop - b.hop ||
        a.node.id.localeCompare(b.node.id),
    );
    const arms: [StarEntry[], StarEntry[]] = [[], []];
    rawArmStars.forEach((entry, idx) => {
      arms[Math.floor(idx / 2) % 2]!.push(entry);
    });

    const discMaxR = Math.min(1240, Math.max(460, 270 + Math.sqrt(N) * 51));
    const armMinR = Math.min(190, bulgeMaxR * 0.62);
    spiralArmMinR = armMinR;
    spiralDiscMaxR = discMaxR;

    for (let a = 0; a < 2; a++) {
      const bucket = arms[a]!;
      const armSg = bucket
        .filter(e => supergiantSet.has(e.node.id))
        .sort((x, y) => y.subtreeSize - x.subtreeSize || x.node.id.localeCompare(y.node.id));
      const armReg = bucket
        .filter(e => !supergiantSet.has(e.node.id))
        .sort(
          (x, y) =>
            x.hop - y.hop ||
            y.subtreeSize - x.subtreeSize ||
            x.node.id.localeCompare(y.node.id),
        );

      // Distribute Supergiant beacons evenly along spiral spine stations (s in [0.14, 0.76])
      const orderedBucket: StarEntry[] = [];
      const sgSlots = new Map<number, StarEntry[]>();
      for (let k = 0; k < armSg.length; k++) {
        const targetIdx = Math.min(
          armReg.length,
          Math.round(((k + 0.7) / Math.max(1, armSg.length + 0.4)) * armReg.length * 0.82),
        );
        const list = sgSlots.get(targetIdx) || [];
        list.push(armSg[k]!);
        sgSlots.set(targetIdx, list);
      }
      for (let rIdx = 0; rIdx <= armReg.length; rIdx++) {
        const sgs = sgSlots.get(rIdx);
        if (sgs) {
          for (const sg of sgs) orderedBucket.push(sg);
        }
        if (rIdx < armReg.length) orderedBucket.push(armReg[rIdx]!);
      }

      const M = Math.max(1, orderedBucket.length);
      for (let j = 0; j < orderedBucket.length; j++) {
        const entry = orderedBucket[j]!;
        const pre = prebuiltStars.get(entry.node.id)!;
        const h = hashStr(entry.node.id);
        const s = (j + 0.5) / M;
        const rBase = armMinR + (discMaxR - armMinR) * Math.pow(s, 1.06);
        const twist = SPIRAL_WINDING * Math.log(Math.max(1.001, rBase / armMinR));
        const isSg = supergiantSet.has(entry.node.id);
        const bell = ((h % 100) + ((h >>> 7) % 100)) / 100 - 1.0;
        const isSpur = !isSg && j % 4 === 3;
        const angSpread = isSg ? 0.08 : 0.19 + 0.07 * s;
        const spurOffset = isSpur ? -(0.22 + 0.18 * (((h >>> 19) % 100) / 100)) : 0;
        const radJitter = ((((h >>> 14) % 100) / 100) - 0.5) * (isSg ? 28 : 52 + 34 * s);
        const r = Math.max(112, rBase + radJitter);
        const theta = a * Math.PI + twist + bell * angSpread + spurOffset;
        const y = ((((h >>> 5) % 200) / 100) - 1.0) * (24 * (1 - 0.62 * s));
        placedLive.push({
          pre,
          x: Math.cos(theta) * r,
          y,
          z: Math.sin(theta) * r,
          clearR: pre.clearR,
        });
      }
    }
  }

  // Class- and footprint-aware deterministic 3D repulsion relaxation
  relaxBodies3D(placedLive, {
    passes: 48,
    reqDist: (a, b) => a.clearR + b.clearR,
    tol: 0.5,
    pushScale: 0.52,
    yScale: 0.45,
    coreXZ: p => Math.max(96, p.pre.systemR + 58),
    core3D: p => Math.max(106, p.pre.systemR + 62),
  });

  const starBodies: CosmosBody[] = [];
  const allPlanets: CosmosBody[] = [];
  const allMoons: CosmosBody[] = [];
  let maxStarOrbitR = 128;

  for (const p of placedLive) {
    const orbitR = Math.hypot(p.x, p.z);
    if (orbitR > maxStarOrbitR) maxStarOrbitR = orbitR;
    p.pre.body.orbitR = orbitR;
    p.pre.body.orbitY = p.y;
    p.pre.body.phase = Math.atan2(p.z, p.x);
    starBodies.push(p.pre.body);
    for (const pl of p.pre.planets) allPlanets.push(pl);
    for (const mn of p.pre.moons) allMoons.push(mn);
  }

  const maxLiveR = maxStarOrbitR;

  // 2. Co-Rotating Spiral-Tip White Hole Fountainhead (GENESIS) with collision-free 3D SPEC Sanctum Constellation
  const genesisChildBodies: CosmosBody[] = [];
  if (genesis) {
    interface GenEntry {
      node: ProgressNode;
      hop: number;
      subtreeSize: number;
      planetKids: ProgressNode[];
    }
    const genDirect = [...(childrenByParent.get(genesis.id) || [])];
    sortKids(genDirect);
    const genQueue: GenEntry[] = [];
    const genEntries: GenEntry[] = [];
    for (const k of genDirect) {
      const entry: GenEntry = {
        node: k,
        hop: 0,
        subtreeSize: subtreeCount(k.id),
        planetKids: [],
      };
      genQueue.push(entry);
      genEntries.push(entry);
    }

    while (genQueue.length > 0) {
      const cur = genQueue.shift()!;
      const kids = [...(childrenByParent.get(cur.node.id) || [])];
      if (!kids.length) continue;
      sortKids(kids);
      for (const v of kids) {
        const hAll = allSubtreeHeight(v.id);
        const vKidsCount = (childrenByParent.get(v.id) || []).length;
        if (hAll >= 2 || (hAll === 1 && (vKidsCount >= 3 || kids.length >= 5))) {
          const promoted: GenEntry = {
            node: v,
            hop: cur.hop + 1,
            subtreeSize: subtreeCount(v.id),
            planetKids: [],
          };
          genQueue.push(promoted);
          genEntries.push(promoted);
        } else {
          cur.planetKids.push(v);
        }
      }
    }

    interface PlacedGen {
      body: CosmosBody;
      planets: CosmosBody[];
      moons: CosmosBody[];
      systemR: number;
      x: number;
      y: number;
      z: number;
    }

    const placedGen: PlacedGen[] = genEntries.map((entry, idx) => {
      const k = entry.node;
      const h = hashStr(k.id);
      const seed = ((h % 9973) + 1) / 9973;
      const baseR =
        0.88 +
        Math.min(0.55, Math.log10(Math.max(1, entry.subtreeSize)) * 0.35) +
        (h % 7) * 0.03;
      const body: CosmosBody = {
        id: k.id,
        node: k,
        label: k.id,
        title: k.title,
        visualKind: "crystal",
        parentId: genesis.id,
        starId: genesis.id,
        tier: 1,
        orbitR: 0,
        orbitY: 0,
        hillR: 8.5,
        orbitSpeed: 0.012,
        inc: 0,
        phase: 0,
        baseR,
        archetype: k.status === "error" ? 4 : 0,
        hasRing: true,
        ringStyle: 2,
        seed,
        subtreeSize: entry.subtreeSize,
        statusCode: statusToShaderCode(k.status),
      };
      const sub = buildSubtreeBodies(body, entry.planetKids, true);
      const initR = Math.max(20, 4.6 * 3.2 + sub.systemR + 4.0) + Math.sqrt(idx) * 14.0;
      const theta = idx * goldenAngle + ((h >>> 11) % 100) * 0.02;
      const initY = ((((h >>> 5) % 200) / 100) - 1.0) * (10.0 + Math.sqrt(idx) * 4.5);
      return {
        body,
        planets: sub.planets,
        moons: sub.moons,
        systemR: sub.systemR,
        x: Math.cos(theta) * initR,
        y: initY,
        z: Math.sin(theta) * initR,
      };
    });

    // Deterministic 3D repulsion relaxation inside the co-rotating GENESIS SPEC constellation
    relaxBodies3D(placedGen, {
      passes: 56,
      reqDist: (a, b) => a.systemR + b.systemR + 4.5,
      tol: 0.25,
      pushScale: 0.54,
      yScale: 0.65,
      coreXZ: p => Math.max(18, 4.6 * 3.2 + p.systemR + 3.0),
      coreSetsOverlap: true,
    });

    let maxGenConstellationR = 24;
    for (const p of placedGen) {
      const orbitR = Math.hypot(p.x, p.z);
      const outerR = Math.hypot(p.x, p.y, p.z) + p.systemR;
      if (outerR > maxGenConstellationR) maxGenConstellationR = outerR;
      p.body.orbitR = orbitR;
      p.body.orbitY = p.y;
      p.body.phase = Math.atan2(p.z, p.x);
      genesisChildBodies.push(p.body);
      for (const pl of p.planets) allPlanets.push(pl);
      for (const mn of p.moons) allMoons.push(mn);
    }

    let armTipR = Math.max(maxLiveR + 40 + maxGenConstellationR * 0.5, spiralDiscMaxR + 40);
    const armTipAng =
      N > 10
        ? SPIRAL_WINDING * Math.log(Math.max(1.05, (spiralDiscMaxR + 24) / spiralArmMinR))
        : 0.6;
    let genesisPos: Vec3 = [Math.cos(armTipAng) * armTipR, 16, Math.sin(armTipAng) * armTipR];
    for (let step = 0; step < 16; step++) {
      const tooClose = placedLive.some(
        p =>
          Math.hypot(p.x - genesisPos[0], p.y - genesisPos[1], p.z - genesisPos[2]) <
          Math.max(84, maxGenConstellationR + p.clearR + 14),
      );
      if (!tooClose) break;
      armTipR += 36;
      genesisPos = [Math.cos(armTipAng) * armTipR, 16, Math.sin(armTipAng) * armTipR];
    }

    bodies.push({
      id: genesis.id,
      node: genesis,
      label: genesis.id,
      title: genesis.title,
      visualKind: "whitehole",
      parentId: null,
      starId: null,
      tier: 0,
      orbitR: armTipR,
      orbitY: 16,
      hillR: Math.max(96, maxGenConstellationR * 1.08),
      orbitSpeed: GALAXY_PATTERN_SPEED,
      inc: 0,
      phase: armTipAng,
      baseR: 4.6,
      archetype: 0,
      hasRing: false,
      ringStyle: 0,
      seed: 0.77,
      statusCode: statusToShaderCode(genesis.status),
    });
  }

  // Push Tier-1 -> Tier-2 -> Tier-3 in strict topological order
  for (const b of genesisChildBodies) bodies.push(b);
  for (const b of starBodies) bodies.push(b);
  for (const b of allPlanets) bodies.push(b);
  for (const b of allMoons) bodies.push(b);

  return bodies;
}

/**
 * Smooth camera-distance-driven orbital dispersion radius:
 * - Up close (planetFarT=0, moonFarT=0): exact physical Dyson Sphere Program proportions.
 * - Far away (Galaxy / Universe overview): gently fans out planets (<= 114.4, safe inside >= 218 star gap)
 *   and moons (<= 22) so clusters look airy and legible instead of clumping onto one pixel.
 */
export function effectiveOrbitRadius(b: CosmosBody, spread?: CosmosSpread): number {
  if (b.orbitR <= 0 || !spread) return b.orbitR;
  if (b.tier === 2 && b.visualKind === "planet") {
    const pT = Math.max(0, Math.min(1, spread.planetFarT ?? 0));
    if (pT <= 0) return b.orbitR;
    const rFar = b.orbitR * 1.26 + 3.8;
    return b.orbitR + (rFar - b.orbitR) * pT;
  }
  if (b.tier === 3) {
    const mT = Math.max(0, Math.min(1, spread.moonFarT ?? 0));
    if (mT <= 0) return b.orbitR;
    const rFar = Math.max(b.orbitR * 1.35 + 1.2, Math.min(9.5, b.orbitR * 1.9 + 2.4));
    return b.orbitR + (rFar - b.orbitR) * mT;
  }
  return b.orbitR;
}

/**
 * Evaluate exact 64-bit world positions of all bodies at simulation time `simTime`.
 * Because `bodies` is in topological tier order, every parent is evaluated before its children.
 */
export function evaluateWorldPositions(
  bodies: CosmosBody[],
  simTime: number,
  spread?: CosmosSpread,
): Map<string, Vec3> {
  const pos = new Map<string, Vec3>();
  for (const b of bodies) {
    if (b.fixedPos) {
      pos.set(b.id, [b.fixedPos[0], b.fixedPos[1], b.fixedPos[2]]);
      continue;
    }
    const pPos = (b.parentId && pos.get(b.parentId)) || [0, 0, 0];
    const effR = effectiveOrbitRadius(b, spread);
    const ang = b.phase + simTime * b.orbitSpeed;
    const ox = Math.cos(ang) * effR;
    const oz = Math.sin(ang) * effR;
    if (b.orbitY !== undefined) {
      pos.set(b.id, [pPos[0] + ox, pPos[1] + b.orbitY, pPos[2] + oz]);
    } else {
      const oy = Math.sin(ang) * Math.sin(b.inc) * effR;
      const ozTilted = oz * Math.cos(b.inc);
      pos.set(b.id, [pPos[0] + ox, pPos[1] + oy, pPos[2] + ozTilted]);
    }
  }
  return pos;
}

/**
 * Deterministic component-wise 4-stage Sugiyama layered DAG layout for the 2D Card Dependency view:
 * weakly-connected component decomposition -> independent Sugiyama layout per component -> non-overlapping shelf packing -> isolated strip.
 */
export function buildCardDagLayout(
  nodes: ProgressNode[],
  edges: { source: string; target: string }[],
  showDebris: boolean,
): DagLayoutResult {
  const padX = 64, padY = 64, COMP_GAP_X = 152, COMP_GAP_Y = 128;
  const filtered = nodes.filter(n => showDebris || (n.status !== "canceled" && !(n.status === "error" && n.splitRolledBack)));
  if (!filtered.length) return { nodes: [], byId: new Map(), edges: [], width: 760, height: 420 };

  const byNode = new Map(filtered.map(n => [n.id, n]));
  const adj = new Map<string, string[]>(filtered.map(n => [n.id, []]));
  const rev = new Map<string, string[]>(filtered.map(n => [n.id, []]));
  const seenE = new Set<string>();
  const cleanEdges: { source: string; target: string }[] = [];
  for (const e of edges) {
    if (e.source === e.target || !byNode.has(e.source) || !byNode.has(e.target)) continue;
    const k = `${e.source}\0${e.target}`;
    if (seenE.has(k)) continue;
    seenE.add(k);
    cleanEdges.push({ source: e.source, target: e.target });
    adj.get(e.source)!.push(e.target);
    rev.get(e.target)!.push(e.source);
  }

  const connected = filtered.filter(n => adj.get(n.id)!.length > 0 || rev.get(n.id)!.length > 0);
  const isolated = filtered.filter(n => adj.get(n.id)!.length === 0 && rev.get(n.id)!.length === 0);
  const layoutNodes: DagNodeLayout[] = [];
  const byId = new Map<string, DagNodeLayout>();
  const outEdges: DagEdgeLayout[] = [];
  let maxX = padX + CARD_DAG_NODE_W, maxY = padY;

  const sortedVals = (nbrs: string[] | undefined, map: Map<string, number>) =>
    (nbrs || []).map(n => map.get(n)).filter((x): x is number => x !== undefined).sort((a, b) => a - b);
  const median = (a: number[]) => (a.length % 2 ? a[a.length >> 1]! : (a[(a.length >> 1) - 1]! + a[a.length >> 1]!) * 0.5);

  const layoutComponent = (compNodes: ProgressNode[], compEdges: { source: string; target: string }[]) => {
    // Stage 1: Kahn topo + ASAP + ALAP + min-span tightening + equal-degree load balance
    const remIn = new Map(compNodes.map(n => [n.id, rev.get(n.id)!.length]));
    const q = compNodes.filter(n => !remIn.get(n.id)).map(n => n.id);
    const topo: string[] = [], rank = new Map<string, number>();
    for (let i = 0; i < q.length; i++) {
      const u = q[i]!, ru = rank.get(u) ?? 0;
      topo.push(u); rank.set(u, ru);
      for (const v of adj.get(u)!) {
        rank.set(v, Math.max(rank.get(v) ?? 0, ru + 1));
        const next = (remIn.get(v) || 1) - 1;
        remIn.set(v, next);
        if (next === 0) q.push(v);
      }
    }
    for (const n of compNodes) if (!rank.has(n.id)) { rank.set(n.id, Math.max(0, n.splitDepth)); topo.push(n.id); }
    for (let i = topo.length - 1; i >= 0; i--) {
      const u = topo[i]!, outs = adj.get(u)!;
      if (outs.length) rank.set(u, Math.max(rank.get(u)!, Math.min(...outs.map(v => rank.get(v)!)) - 1));
    }
    const rankBounds = (u: string): [number, number] => {
      const ins = rev.get(u)!, outs = adj.get(u)!;
      const lo = ins.length ? Math.max(...ins.map(p => rank.get(p)! + 1)) : -Infinity;
      const hi = outs.length ? Math.min(...outs.map(c => rank.get(c)! - 1)) : Infinity;
      return [Number.isFinite(lo) ? lo : hi, Number.isFinite(hi) ? hi : lo];
    };
    const revTopo = [...topo].reverse();
    for (let pass = 0; pass < 20; pass++) {
      let changed = false;
      for (const order of [topo, revTopo]) for (const u of order) {
        const [lo, hi] = rankBounds(u);
        if (lo > hi) continue;
        const ins = rev.get(u)!.length, outs = adj.get(u)!.length;
        const next = ins > outs ? lo : outs > ins ? hi : rank.get(u)!;
        if (next !== rank.get(u)!) { rank.set(u, next); changed = true; }
      }
      if (!changed) break;
    }
    const minR = Math.min(...topo.map(u => rank.get(u)!));
    if (minR !== 0 && Number.isFinite(minR)) for (const u of topo) rank.set(u, rank.get(u)! - minR);

    const colLoad = new Map<number, number>();
    for (const u of topo) colLoad.set(rank.get(u)!, (colLoad.get(rank.get(u)!) || 0) + 1);
    for (let pass = 0; pass < 3; pass++) for (const u of topo) {
      if (!rev.get(u)!.length || rev.get(u)!.length !== adj.get(u)!.length) continue;
      const [lo, hi] = rankBounds(u), cur = rank.get(u)!;
      if (lo >= hi) continue;
      let best = cur, bestLoad = (colLoad.get(cur) || 1) - 1;
      for (let r = hi; r >= lo; r--) {
        const load = r === cur ? (colLoad.get(r) || 1) - 1 : (colLoad.get(r) || 0);
        if (load < bestLoad) { bestLoad = load; best = r; }
      }
      if (best !== cur) {
        colLoad.set(cur, (colLoad.get(cur) || 1) - 1);
        colLoad.set(best, (colLoad.get(best) || 0) + 1);
        rank.set(u, best);
      }
    }

    // Stage 2: Virtual dummy waypoints + median-barycenter crossing reduction
    const maxRank = Math.max(0, ...topo.map(u => rank.get(u)!));
    const foldedRanks = new Set<number>();
    const foldThresh = Math.max(44, Math.ceil(compNodes.length * 0.35));
    for (let r = 0; r <= maxRank; r++) if ((colLoad.get(r) || 0) > foldThresh) foldedRanks.add(r);

    let layers: string[][] = Array.from({ length: maxRank + 1 }, () => []);
    const vAdj = new Map<string, string[]>(topo.map(u => [u, []]));
    const vRev = new Map<string, string[]>(topo.map(u => [u, []]));
    const isDummy = new Set<string>(), chains = new Map<string, string[]>();
    for (const u of topo) layers[rank.get(u)!]!.push(u);

    let dSeq = 0;
    for (const e of compEdges) {
      const rs = rank.get(e.source)!, rt = rank.get(e.target)!;
      if (rt <= rs) continue;
      if (rt === rs + 1) { vAdj.get(e.source)!.push(e.target); vRev.get(e.target)!.push(e.source); continue; }
      let spansFolded = false;
      for (let r = rs; r <= rt; r++) if (foldedRanks.has(r)) { spansFolded = true; break; }
      if (spansFolded) continue;
      const chain: string[] = [];
      let prev = e.source;
      for (let r = rs + 1; r < rt; r++) {
        const d = `__d${dSeq++}`;
        isDummy.add(d); layers[r]!.push(d); vAdj.set(d, []); vRev.set(d, []);
        vAdj.get(prev)!.push(d); vRev.get(d)!.push(prev); chain.push(d); prev = d;
      }
      vAdj.get(prev)!.push(e.target); vRev.get(e.target)!.push(prev);
      chains.set(`${e.source}\0${e.target}`, chain);
    }

    for (const lay of layers) {
      lay.sort((a, b) => Number(isDummy.has(a)) - Number(isDummy.has(b)) || (byNode.get(a)?.parentCardCode || "").localeCompare(byNode.get(b)?.parentCardCode || "") || a.localeCompare(b));
    }
    const pos = new Map<string, number>();
    const syncPos = (r: number) => layers[r]!.forEach((id, i) => pos.set(id, i));
    layers.forEach((_, r) => syncPos(r));

    const countCross = () => {
      let total = 0;
      for (let r = 0; r < layers.length - 1; r++) {
        const nextPos = new Map(layers[r + 1]!.map((id, i) => [id, i]));
        const m = layers[r + 1]!.length + 1, bit = new Int32Array(m + 1);
        const ts = layers[r]!.flatMap(u => sortedVals(vAdj.get(u), nextPos));
        for (let i = ts.length - 1; i >= 0; i--) {
          const idx = ts[i]! + 1;
          for (let k = idx - 1; k > 0; k -= k & -k) total += bit[k]!;
          for (let k = idx; k <= m; k += k & -k) bit[k]! += 1;
        }
      }
      return total;
    };
    const sweep = (r: number, nbrMap: Map<string, string[]>) => {
      const w = new Map(layers[r]!.map((id, i) => {
        const ps = sortedVals(nbrMap.get(id), pos);
        return [id, ps.length ? median(ps) * 0.7 + (ps.reduce((a, b) => a + b, 0) / ps.length) * 0.3 : i] as const;
      }));
      layers[r]!.sort((a, b) => w.get(a)! - w.get(b)!);
      syncPos(r);
    };

    let bestLayers = layers.map(l => [...l]), bestCross = countCross();
    for (let it = 0; it < 12 && bestCross > 0; it++) {
      for (let r = 1; r < layers.length; r++) sweep(r, vRev);
      for (let r = layers.length - 2; r >= 0; r--) sweep(r, vAdj);
      const c = countCross();
      if (c < bestCross) { bestCross = c; bestLayers = layers.map(l => [...l]); }
    }
    layers = bestLayers;

    // Stage 3: Isotonic PAVA neighbor-aligned Y placement (82px cards, 18px edge corridors)
    const itemH = (id: string) => (isDummy.has(id) ? 18 : 82);
    const yPos = new Map<string, number>();
    for (const lay of layers) { let y = 0; for (const id of lay) { const h = itemH(id); yPos.set(id, y + h * 0.5); y += h; } }
    const pava = (r: number, nbrMap: Map<string, string[]>) => {
      const lay = layers[r]!;
      if (!lay.length || foldedRanks.has(r)) return;
      const off = new Float64Array(lay.length);
      for (let i = 1; i < lay.length; i++) off[i] = off[i - 1]! + (itemH(lay[i - 1]!) + itemH(lay[i]!)) * 0.5;
      const blocks: { sum: number; w: number; s: number; e: number }[] = [];
      for (let i = 0; i < lay.length; i++) {
        const id = lay[i]!, ys = sortedVals(nbrMap.get(id), yPos);
        const tgt = ys.length ? median(ys) : yPos.get(id)!, w = isDummy.has(id) ? 1 : 2;
        blocks.push({ sum: (tgt - off[i]!) * w, w, s: i, e: i });
        while (blocks.length >= 2 && blocks[blocks.length - 2]!.sum / blocks[blocks.length - 2]!.w > blocks[blocks.length - 1]!.sum / blocks[blocks.length - 1]!.w) {
          const b2 = blocks.pop()!, b1 = blocks[blocks.length - 1]!;
          b1.sum += b2.sum; b1.w += b2.w; b1.e = b2.e;
        }
      }
      for (const b of blocks) for (let i = b.s; i <= b.e; i++) yPos.set(lay[i]!, b.sum / b.w + off[i]!);
    };
    for (let it = 0; it < 6; it++) {
      for (let r = 1; r < layers.length; r++) pava(r, vRev);
      for (let r = layers.length - 2; r >= 0; r--) pava(r, vAdj);
    }

    // Stage 4: Local X assignment, flat-star fold safeguard, exact Y normalization & waypoints
    const xPos = new Map<string, number>(), vCol = new Map<string, number>(), vRow = new Map<string, number>();
    let cx = 0, colIdx = 0, localMaxX = CARD_DAG_NODE_W;
    for (let r = 0; r < layers.length; r++) {
      const lay = layers[r]!;
      if (foldedRanks.has(r)) {
        const real = lay.filter(id => !isDummy.has(id));
        const subCols = Math.max(1, Math.ceil(real.length / 36)), per = Math.ceil(real.length / subCols);
        for (let sc = 0; sc < subCols; sc++, colIdx++) {
          real.slice(sc * per, (sc + 1) * per).forEach((id, row) => { xPos.set(id, cx); yPos.set(id, row * 82); vCol.set(id, colIdx); vRow.set(id, row); });
          localMaxX = Math.max(localMaxX, cx + CARD_DAG_NODE_W);
          cx += sc < subCols - 1 ? 248 : 276;
        }
      } else {
        let row = 0;
        for (const id of lay) { xPos.set(id, cx); if (!isDummy.has(id)) { vCol.set(id, colIdx); vRow.set(id, row++); } }
        if (lay.length) localMaxX = Math.max(localMaxX, cx + CARD_DAG_NODE_W);
        cx += 276; colIdx++;
      }
    }
    if (foldedRanks.size > 0) {
      const fYs = [...foldedRanks].flatMap(r => layers[r]!.filter(id => !isDummy.has(id)).map(id => yPos.get(id)!));
      const fMid = (Math.min(...fYs) + Math.max(...fYs)) * 0.5;
      for (let r = 0; r < layers.length; r++) {
        if (foldedRanks.has(r)) continue;
        const real = layers[r]!.filter(id => !isDummy.has(id));
        if (!real.length) continue;
        const dy = fMid - (yPos.get(real[0]!)! + yPos.get(real[real.length - 1]!)!) * 0.5;
        for (const id of layers[r]!) yPos.set(id, yPos.get(id)! + dy);
      }
    }
    let minY = Infinity, maxLocalY = -Infinity;
    for (const [id, y] of yPos.entries()) {
      const half = isDummy.has(id) ? 9 : CARD_DAG_NODE_H * 0.5;
      minY = Math.min(minY, y - half); maxLocalY = Math.max(maxLocalY, y + half);
    }
    const yShift = -(Number.isFinite(minY) ? minY : 0);
    return {
      nodes: topo.map(u => ({ node: byNode.get(u)!, x: xPos.get(u)!, y: yPos.get(u)! + yShift, col: vCol.get(u) ?? 0, row: vRow.get(u) ?? 0 })),
      edges: compEdges.map((e): DagEdgeLayout => { const ch = chains.get(`${e.source}\0${e.target}`); return ch ? { ...e, waypoints: ch.map(d => ({ x: xPos.get(d)!, y: yPos.get(d)! + yShift })) } : e; }),
      width: localMaxX,
      height: Math.max(CARD_DAG_NODE_H, Number.isFinite(maxLocalY) && Number.isFinite(minY) ? maxLocalY - minY : CARD_DAG_NODE_H),
      hasTerminal: compNodes.some(n => n.cardKind === "TERMINAL"),
      minId: compNodes.reduce((m, n) => (n.id < m ? n.id : m), compNodes[0]!.id),
    };
  };

  if (connected.length > 0) {
    const compIdx = new Map<string, number>(), compNodes: ProgressNode[][] = [];
    for (const n of connected) {
      if (compIdx.has(n.id)) continue;
      const idx = compNodes.length, comp: ProgressNode[] = [], stack = [n.id];
      compIdx.set(n.id, idx);
      while (stack.length) {
        const u = stack.pop()!;
        comp.push(byNode.get(u)!);
        for (const v of [...adj.get(u)!, ...rev.get(u)!]) if (!compIdx.has(v)) { compIdx.set(v, idx); stack.push(v); }
      }
      compNodes.push(comp);
    }
    const compEdges: { source: string; target: string }[][] = compNodes.map(() => []);
    for (const e of cleanEdges) { const i = compIdx.get(e.source); if (i !== undefined) compEdges[i]!.push(e); }

    const comps = compNodes
      .map((cn, i) => layoutComponent(cn, compEdges[i]!))
      .sort((a, b) => Number(b.hasTerminal) - Number(a.hasTerminal) || b.nodes.length - a.nodes.length || b.width * b.height - a.width * a.height || a.minId.localeCompare(b.minId));

    const targetRowW = Math.max(
      Math.max(...comps.map(c => c.width)),
      Math.sqrt(comps.reduce((s, c) => s + (c.width + COMP_GAP_X) * (c.height + COMP_GAP_Y), 0) * 1.65),
    );
    let shelfY = padY, curItems: typeof comps = [], curW = 0, curH = 0;
    const flushShelf = () => {
      if (!curItems.length) return;
      let cursorX = padX;
      for (const c of curItems) {
        const oy = shelfY + (curH - c.height) * 0.5;
        for (const n of c.nodes) { const p: DagNodeLayout = { ...n, x: n.x + cursorX, y: n.y + oy }; layoutNodes.push(p); byId.set(p.node.id, p); }
        for (const e of c.edges) outEdges.push(e.waypoints ? { ...e, waypoints: e.waypoints.map(wp => ({ x: wp.x + cursorX, y: wp.y + oy })) } : e);
        maxX = Math.max(maxX, cursorX + c.width);
        cursorX += c.width + COMP_GAP_X;
      }
      maxY = Math.max(maxY, shelfY + curH);
      shelfY += curH + COMP_GAP_Y;
      curItems = []; curW = 0; curH = 0;
    };
    for (const c of comps) {
      const nextW = curItems.length ? curW + COMP_GAP_X + c.width : c.width;
      if (curItems.length && (nextW > targetRowW || (curH > c.height * 2.5 && curH > 320))) flushShelf();
      curItems.push(c);
      curW = curItems.length === 1 ? c.width : curW + COMP_GAP_X + c.width;
      curH = Math.max(curH, c.height);
    }
    flushShelf();
  }

  // Isolated nodes strip below all connected component shelves
  if (isolated.length > 0) {
    isolated.sort((a, b) => Number(a.cardKind !== "GENESIS") - Number(b.cardKind !== "GENESIS") || a.id.localeCompare(b.id));
    const perRow = Math.max(6, Math.min(12, Math.floor((maxX - padX + 24) / 232) || 6));
    const y0 = connected.length > 0 ? maxY + COMP_GAP_Y : padY + CARD_DAG_NODE_H * 0.5;
    isolated.forEach((node, i) => {
      const r = Math.floor(i / perRow), c = i % perRow, x = padX + c * 232, y = y0 + r * 86;
      maxX = Math.max(maxX, x + CARD_DAG_NODE_W); maxY = Math.max(maxY, y + CARD_DAG_NODE_H * 0.5);
      const item: DagNodeLayout = { node, x, y, col: c, row: r };
      layoutNodes.push(item); byId.set(node.id, item);
    });
  }

  return { nodes: layoutNodes, byId, edges: outEdges, width: Math.max(760, maxX + padX), height: Math.max(420, maxY + padY) };
}
