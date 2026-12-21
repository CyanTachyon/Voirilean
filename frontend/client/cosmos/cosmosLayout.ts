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
  seed: number;
  isDebris: boolean;
  subtreeSize?: number;
  isSupergiant?: boolean;
  fixedPos?: Vec3;
  statusCode: number; // 0=completed, 1=active, 2=ready, 3=blocked, 4=error, 5=canceled
}

export interface CosmosSpread {
  planetFarT?: number; // 0 = exact close-up physical orbit, 1 = far-distance dispersed orbit
  moonFarT?: number; // 0 = exact close-up physical orbit, 1 = far-distance dispersed orbit
}

export interface DagNodeLayout {
  node: ProgressNode;
  x: number;
  y: number;
  col: number;
  row: number;
}

export interface DagLayoutResult {
  nodes: DagNodeLayout[];
  byId: Map<string, DagNodeLayout>;
  edges: { source: string; target: string }[];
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
  if (visualKind === "crystal") {
    if (status === "error") return [1.0, 0.42, 0.26];
    if (status === "canceled") return [0.50, 0.52, 0.58];
    if (status === "blocked") return [0.68, 0.66, 0.62];
    if (status === "active" || status === "pending_approval" || status === "needs_human_review") {
      return [0.66, 0.88, 1.0];
    }
    if (status === "ready") return [0.94, 0.92, 0.82];
    return [1.0, 0.88, 0.58];
  }
  if (status === "error") return [1.0, 0.42, 0.26];
  if (status === "canceled") return [0.50, 0.52, 0.58];
  if (status === "blocked") return [0.62, 0.68, 0.78];
  if (status === "active" || status === "pending_approval" || status === "needs_human_review") {
    return [0.58, 0.86, 1.0];
  }
  const t = ((seed * 13.7 + archetype * 0.23) % 1 + 1) % 1;
  if (visualKind === "star") {
    if (status === "ready") {
      return t < 0.5 ? [0.94, 0.97, 1.0] : [0.80, 0.90, 1.0];
    }
    if (t < 0.22) return [1.0, 0.80, 0.56]; // warm K-giant amber
    if (t < 0.52) return [1.0, 0.90, 0.72]; // solar G-star gold
    if (t < 0.76) return [1.0, 0.96, 0.90]; // F-star warm ivory
    if (t < 0.90) return [0.92, 0.96, 1.0]; // A-star diamond white
    return [0.76, 0.89, 1.0]; // B-star sapphire blue-white
  }
  if (t < 0.20) return [1.0, 0.82, 0.60];
  if (t < 0.42) return [1.0, 0.94, 0.84];
  if (t < 0.68) return [0.92, 0.96, 1.0];
  return [0.72, 0.87, 1.0];
}

export function buildUniverseGalaxies(projects: ProjectSummary[]): UniverseGalaxy[] {
  if (!projects.length) return [];
  const ordered = [...projects].sort(compareProjects);
  const goldenAngle = 2.399963229728653;
  const raw = ordered.map((project, i) => {
    const h = hashStr(project.slug || project.id);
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
export const GENESIS_FIXED_POS: Vec3 = [-920, 250, -460];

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
    isDebris: false,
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
    if (n.id === centerId || (genesis && n.id === genesis.id)) continue;
    const selfDebris = isDebrisNode(n);
    if (!selfDebris) {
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
    } else if (n.parentCardCode && byId.has(n.parentCardCode) && n.parentCardCode !== n.id) {
      rawParent.set(n.id, n.parentCardCode);
    } else if (n.cardKind === "SPEC" && genesis) {
      rawParent.set(n.id, genesis.id);
    } else if (n.cardKind === "TERMINAL") {
      rawParent.set(n.id, centerId);
    } else {
      const deps = (dependentsOf.get(n.id) || [])
        .map(id => byId.get(id))
        .filter((x): x is ProgressNode => x !== undefined && x.id !== n.id);
      const preferred =
        deps.find(d => d.status !== "canceled" && d.status !== "error") || deps[0];
      rawParent.set(n.id, preferred ? preferred.id : centerId);
    }
  }

  // Break any accidental cycles cleanly so tree walk always terminates at centerId or genesis.id
  const childrenByParent = new Map<string, ProgressNode[]>();
  for (const n of nodes) {
    if (n.id === centerId || (genesis && n.id === genesis.id)) continue;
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
    (childrenByParent.get(id) || []).filter(k => !isDebrisNode(k) && k.cardKind !== "SPEC");

  // Memoized non-debris subtree height & total non-debris subtree card count over the acyclic parent tree
  const heightMemo = new Map<string, number>();
  const liveSubtreeHeight = (id: string): number => {
    const cached = heightMemo.get(id);
    if (cached !== undefined) return cached;
    const liveKids = getLiveNonSpecKids(id);
    let h = 0;
    for (const k of liveKids) {
      h = Math.max(h, 1 + liveSubtreeHeight(k.id));
    }
    heightMemo.set(id, h);
    return h;
  };

  const countMemo = new Map<string, number>();
  const subtreeCount = (id: string): number => {
    const cached = countMemo.get(id);
    if (cached !== undefined) return cached;
    let total = 1;
    for (const k of childrenByParent.get(id) || []) {
      if (!isDebrisNode(k)) total += subtreeCount(k.id);
    }
    countMemo.set(id, total);
    return total;
  };

  interface StarEntry {
    node: ProgressNode;
    isDebris: boolean;
    armIdx: number;
    hop: number;
    isCrystal: boolean;
    subtreeSize: number;
    planetKids: { k: ProgressNode; isDebris: boolean }[];
  }

  // Expand deep / wide split hubs under centerId into Primary & Companion Sector Stars (strictly max 3 tiers)
  const centerAllKids = childrenByParent.get(centerId) || [];
  const centerMainline: ProgressNode[] = [];
  const centerDebris: ProgressNode[] = [];
  for (const k of centerAllKids) {
    if (isDebrisNode(k)) centerDebris.push(k);
    else centerMainline.push(k);
  }
  sortKids(centerMainline);
  sortKids(centerDebris);

  const armCount = Math.max(1, centerMainline.length);
  const starQueue: StarEntry[] = [];
  const starEntries: StarEntry[] = [];

  centerMainline.forEach((k, idx) => {
    const entry: StarEntry = {
      node: k,
      isDebris: false,
      armIdx: idx,
      hop: 0,
      isCrystal: k.cardKind === "SPEC",
      subtreeSize: subtreeCount(k.id),
      planetKids: [],
    };
    starQueue.push(entry);
    starEntries.push(entry);
  });
  centerDebris.forEach((k, idx) => {
    const entry: StarEntry = {
      node: k,
      isDebris: true,
      armIdx: centerMainline.length + idx,
      hop: 0,
      isCrystal: k.cardKind === "SPEC",
      subtreeSize: 1,
      planetKids: [],
    };
    starQueue.push(entry);
    starEntries.push(entry);
  });

  while (starQueue.length > 0) {
    const cur = starQueue.shift()!;
    const allKids = childrenByParent.get(cur.node.id) || [];
    if (!allKids.length) continue;

    const mainlineKids: ProgressNode[] = [];
    const debrisKids: ProgressNode[] = [];
    for (const k of allKids) {
      if (isDebrisNode(k)) debrisKids.push(k);
      else mainlineKids.push(k);
    }
    sortKids(mainlineKids);
    sortKids(debrisKids);

    let promotedIdx = 0;
    for (const v of mainlineKids) {
      if (!cur.isDebris && !cur.isCrystal && v.cardKind !== "SPEC") {
        const hVal = liveSubtreeHeight(v.id);
        const vLiveKidsCount = getLiveNonSpecKids(v.id).length;
        if (hVal >= 2 || (hVal === 1 && (vLiveKidsCount >= 3 || mainlineKids.length >= 5))) {
          const nextArmIdx =
            cur.hop <= 1 ? (cur.armIdx + promotedIdx++) % Math.max(1, armCount) : cur.armIdx;
          const promoted: StarEntry = {
            node: v,
            isDebris: false,
            armIdx: nextArmIdx,
            hop: cur.hop + 1,
            isCrystal: false,
            subtreeSize: subtreeCount(v.id),
            planetKids: [],
          };
          starQueue.push(promoted);
          starEntries.push(promoted);
          continue;
        }
      }
      cur.planetKids.push({ k: v, isDebris: isDebrisNode(v) });
    }
    for (const d of debrisKids) {
      cur.planetKids.push({ k: d, isDebris: true });
    }
  }

  // Place all Tier-1 Stars via Power-Law Stellar Classes + Compact 3D Core Bulge + 2-Arm Grand-Design Whirlpool Spiral
  const GALAXY_PATTERN_SPEED = 0.0052;
  const goldenAngle = 2.399963229728653;

  const liveStars = starEntries
    .filter(s => !s.isDebris)
    .sort((a, b) => a.hop - b.hop || b.node.priority - a.node.priority || a.node.id.localeCompare(b.node.id));
  const debrisStars = starEntries
    .filter(s => s.isDebris)
    .sort((a, b) => a.hop - b.hop || b.node.priority - a.node.priority || a.node.id.localeCompare(b.node.id));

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

  const SPIRAL_WINDING = 3.25;
  let spiralArmMinR = 185;
  let spiralDiscMaxR = 520;
  const N = liveStars.length;
  const placedLive: { entry: StarEntry; x: number; y: number; z: number; clearR: number }[] = [];

  if (N <= 10) {
    liveStars.forEach((entry, idx) => {
      const h = hashStr(entry.node.id);
      const r = 128 + idx * 38;
      const theta = idx * goldenAngle;
      const y = (((h >>> 5) % 200) / 100 - 1.0) * 18;
      placedLive.push({
        entry,
        x: Math.cos(theta) * r,
        y,
        z: Math.sin(theta) * r,
        clearR: supergiantSet.has(entry.node.id) ? 45 : 30,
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
      const h = hashStr(entry.node.id);
      const u = (idx + 0.5) / Math.max(1, bulgeStars.length);
      const r = 110 + (bulgeMaxR - 110) * Math.pow(u, 0.68);
      const theta = idx * goldenAngle + (((h % 100) / 100) - 0.5) * 0.24;
      const y = ((((h >>> 5) % 200) / 100) - 1.0) * (56 * (1 - 0.55 * u));
      placedLive.push({
        entry,
        x: Math.cos(theta) * r,
        y,
        z: Math.sin(theta) * r,
        clearR: supergiantSet.has(entry.node.id) ? 45 : 30,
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
          entry,
          x: Math.cos(theta) * r,
          y,
          z: Math.sin(theta) * r,
          clearR: isSg ? 45 : 30,
        });
      }
    }
  }

  // Class-aware deterministic 3D repulsion relaxation (Regular >= 60, Supergiant-Regular >= 75, Supergiant-Supergiant >= 90)
  for (let pass = 0; pass < 34; pass++) {
    let anyOverlap = false;
    for (let i = 0; i < placedLive.length; i++) {
      const pi = placedLive[i]!;
      for (let j = i + 1; j < placedLive.length; j++) {
        const pj = placedLive[j]!;
        const reqD = pi.clearR + pj.clearR;
        const dx = pj.x - pi.x;
        const dy = pj.y - pi.y;
        const dz = pj.z - pi.z;
        const d2 = dx * dx + dy * dy + dz * dz;
        if (d2 < reqD * reqD) {
          const d = Math.sqrt(d2) || 0.01;
          if (reqD - d > 0.5) anyOverlap = true;
          const push = (reqD - d) * 0.52;
          const nx = dx / d;
          const ny = (dy / d) * 0.45;
          const nz = dz / d;
          pi.x -= nx * push;
          pi.y -= ny * push;
          pi.z -= nz * push;
          pj.x += nx * push;
          pj.y += ny * push;
          pj.z += nz * push;
        }
      }
    }
    for (let i = 0; i < placedLive.length; i++) {
      const p = placedLive[i]!;
      const rxz = Math.hypot(p.x, p.z);
      if (rxz < 96) {
        if (rxz < 0.001) {
          const ang = i * goldenAngle;
          p.x = Math.cos(ang) * 96;
          p.z = Math.sin(ang) * 96;
        } else {
          const sc = 96 / rxz;
          p.x *= sc;
          p.z *= sc;
        }
      }
      const r3 = Math.hypot(p.x, p.y, p.z);
      if (r3 < 106) {
        const sc = 106 / (r3 || 1);
        p.x *= sc;
        p.y *= sc;
        p.z *= sc;
      }
    }
    if (!anyOverlap) break;
  }

  const starBodies: CosmosBody[] = [];
  const starEntryByBodyId = new Map<string, StarEntry>();
  let maxStarOrbitR = 128;

  for (const p of placedLive) {
    const s = p.entry;
    const h = hashStr(s.node.id);
    const seed = ((h % 9973) + 1) / 9973;
    const orbitR = Math.hypot(p.x, p.z);
    if (orbitR > maxStarOrbitR) maxStarOrbitR = orbitR;
    const isSupergiant = !s.isCrystal && supergiantSet.has(s.node.id);
    const baseR = s.isCrystal
      ? 0.78 + (h % 9) * 0.04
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
      orbitR,
      orbitY: p.y,
      hillR: isSupergiant ? 38 : 26,
      orbitSpeed: GALAXY_PATTERN_SPEED,
      inc: 0,
      phase: Math.atan2(p.z, p.x),
      baseR,
      archetype: s.node.status === "error" ? 4 : 0,
      hasRing: s.isCrystal && s.node.status !== "canceled",
      seed,
      isDebris: false,
      subtreeSize: s.subtreeSize,
      isSupergiant,
      statusCode: statusToShaderCode(s.node.status),
    };
    starBodies.push(body);
    starEntryByBodyId.set(body.id, s);
  }

  const maxLiveR = maxStarOrbitR;
  debrisStars.forEach((s, idx) => {
    const h = hashStr(s.node.id);
    const seed = ((h % 9973) + 1) / 9973;
    const orbitR = maxLiveR + 95 + idx * 18;
    const body: CosmosBody = {
      id: s.node.id,
      node: s.node,
      label: s.node.id,
      title: s.node.title,
      visualKind: s.isCrystal ? "crystal" : "star",
      parentId: centerId,
      starId: s.isCrystal ? centerId : s.node.id,
      tier: 1,
      orbitR,
      orbitY: 0,
      hillR: 26,
      orbitSpeed: GALAXY_PATTERN_SPEED,
      inc: 0,
      phase: idx * goldenAngle,
      baseR: s.isCrystal ? 0.78 + (h % 9) * 0.04 : 2.1 + (h % 7) * 0.07,
      archetype: s.node.status === "error" ? 4 : 0,
      hasRing: s.isCrystal && s.node.status !== "canceled",
      seed,
      isDebris: true,
      subtreeSize: 1,
      isSupergiant: false,
      statusCode: statusToShaderCode(s.node.status),
    };
    starBodies.push(body);
    starEntryByBodyId.set(body.id, s);
  });

  // 2. Co-Rotating Spiral-Tip White Hole Fountainhead (GENESIS) with 3D SPEC crystal dust cloud
  const genesisChildBodies: CosmosBody[] = [];
  if (genesis) {
    let armTipR = Math.max(maxLiveR + 36, spiralDiscMaxR + 36);
    const armTipAng =
      N > 10
        ? SPIRAL_WINDING * Math.log(Math.max(1.05, (spiralDiscMaxR + 24) / spiralArmMinR))
        : 0.6;
    let genesisPos: Vec3 = [Math.cos(armTipAng) * armTipR, 16, Math.sin(armTipAng) * armTipR];
    for (let step = 0; step < 4; step++) {
      const tooClose = placedLive.some(
        p => Math.hypot(p.x - genesisPos[0], p.y - genesisPos[1], p.z - genesisPos[2]) < 84,
      );
      if (!tooClose) break;
      armTipR += 34;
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
      hillR: 96,
      orbitSpeed: GALAXY_PATTERN_SPEED,
      inc: 0,
      phase: armTipAng,
      baseR: 4.6,
      archetype: 0,
      hasRing: false,
      seed: 0.77,
      isDebris: false,
      statusCode: statusToShaderCode(genesis.status),
    });

    // Tier-1 SPEC crystals arranged in a 3D golden-angle spherical crystal cloud around GENESIS
    const genAll = childrenByParent.get(genesis.id) || [];
    const genMain: ProgressNode[] = [];
    const genDebris: ProgressNode[] = [];
    for (const k of genAll) {
      if (isDebrisNode(k)) genDebris.push(k);
      else genMain.push(k);
    }
    sortKids(genMain);
    sortKids(genDebris);
    const genOrdered = [
      ...genMain.map(k => ({ k, isDebris: false })),
      ...genDebris.map(k => ({ k, isDebris: true })),
    ];
    genOrdered.forEach(({ k, isDebris }, idx) => {
      const h = hashStr(k.id);
      const seed = ((h % 9973) + 1) / 9973;
      const body: CosmosBody = {
        id: k.id,
        node: k,
        label: k.id,
        title: k.title,
        visualKind: "crystal",
        parentId: genesis.id,
        starId: genesis.id,
        tier: 1,
        orbitR: 13 + Math.sqrt(idx + 1) * 8.5 + (isDebris ? 12 : 0),
        hillR: 8.5,
        orbitSpeed: 0.024 / Math.pow(1 + idx * 0.25, 0.7),
        inc: (((h >>> 5) % 200) / 100 - 1.0) * 0.52,
        phase: idx * goldenAngle + ((h >>> 11) % 100) * 0.02,
        baseR: 0.68 + (h % 7) * 0.045,
        archetype: k.status === "error" ? 4 : 0,
        hasRing: k.status !== "canceled",
        seed,
        isDebris,
        statusCode: statusToShaderCode(k.status),
      };
      genesisChildBodies.push(body);
    });
  }

  // Push Tier-1 bodies (GENESIS crystals + Sector Stars) before Tier-2 & Tier-3 for topological order
  for (const b of genesisChildBodies) bodies.push(b);
  for (const b of starBodies) bodies.push(b);

  // 3. Tier-2 Planets (strictly bound within each Star's local gravitational territory)
  const planetBodies: CosmosBody[] = [];

  const emitPlanetsForParent = (
    parent: CosmosBody,
    orderedKids: { k: ProgressNode; isDebris: boolean }[],
    isCrystalParent: boolean,
  ) => {
    const totalSlots = Math.max(1, orderedKids.length);
    const isSg = Boolean(parent.isSupergiant);
    const minR = isCrystalParent ? Math.max(2.6 * parent.baseR + 0.5, 2.2) : isSg ? 15.5 : 10.5;
    const maxR = isCrystalParent ? Math.max(minR + 3.5, parent.hillR * 0.88) : isSg ? 33.0 : 23.0;
    const slotStep = totalSlots <= 1 ? (isCrystalParent ? 3.2 : 15) : (maxR - minR) / (totalSlots - 1);

    orderedKids.forEach(({ k, isDebris }, idx) => {
      const h = hashStr(k.id);
      const seed = ((h % 9973) + 1) / 9973;
      const archetype = k.status === "error" ? 4 : [2, 1, 0, 3, 2, 1][h % 6];
      const visualKind: BodyVisualKind = k.cardKind === "SPEC" ? "crystal" : "planet";
      const hasRing =
        (visualKind === "crystal" && k.status !== "canceled") ||
        (visualKind === "planet" &&
          (archetype === 1 || k.status === "error") &&
          k.status !== "blocked" &&
          k.status !== "canceled");
      const baseR = isCrystalParent
        ? Math.max(0.08, parent.baseR * 0.42)
        : parent.baseR * (0.072 + (h % 8) * 0.005);
      let orbitR =
        totalSlots === 1
          ? isCrystalParent
            ? (minR + maxR) * 0.5
            : isSg
              ? 22.5
              : 16.5
          : minR + (idx / (totalSlots - 1)) * (maxR - minR);
      if (isDebris) {
        orbitR = isCrystalParent
          ? Math.min(parent.hillR * 0.95, orbitR + 1.2)
          : Math.min(maxR + 3.0, orbitR + 2.5);
      }
      const hillR = isCrystalParent
        ? Math.max(baseR * 5.2, Math.min(3.5, slotStep * 0.44))
        : Math.max(baseR * 5.8, Math.min(6.4, slotStep * 0.44));

      const body: CosmosBody = {
        id: k.id,
        node: k,
        label: k.id,
        title: k.title,
        visualKind,
        parentId: parent.id,
        starId: parent.starId,
        tier: 2,
        orbitR,
        hillR,
        orbitSpeed: 0.030 / Math.pow(1 + idx * 0.35, 0.72),
        inc: (((h >> 5) % 100) / 100 - 0.5) * 0.18,
        phase: idx * goldenAngle + ((h >> 11) % 100) * 0.03,
        baseR,
        archetype,
        hasRing,
        seed,
        isDebris,
        statusCode: statusToShaderCode(k.status),
      };
      bodies.push(body);
      planetBodies.push(body);
    });
  };

  for (const star of starBodies) {
    const entry = starEntryByBodyId.get(star.id);
    if (!entry || !entry.planetKids.length) continue;
    emitPlanetsForParent(star, entry.planetKids, entry.isCrystal);
  }
  for (const crystal of genesisChildBodies) {
    const cKids = childrenByParent.get(crystal.id) || [];
    if (!cKids.length) continue;
    const cMain: ProgressNode[] = [];
    const cDebris: ProgressNode[] = [];
    for (const k of cKids) {
      if (isDebrisNode(k)) cDebris.push(k);
      else cMain.push(k);
    }
    sortKids(cMain);
    sortKids(cDebris);
    emitPlanetsForParent(
      crystal,
      [...cMain.map(k => ({ k, isDebris: false })), ...cDebris.map(k => ({ k, isDebris: true }))],
      true,
    );
  }

  // 4. Tier-3 Moons (orbiting each Tier-2 Planet; flatten any deeper debris chains directly to Tier-3)
  for (const planet of planetBodies) {
    const directKids = childrenByParent.get(planet.id) || [];
    if (!directKids.length) continue;

    const mainMoons: ProgressNode[] = [];
    const debrisMoons: ProgressNode[] = [];
    const walkQueue: { n: ProgressNode; forceDebris: boolean }[] = [];

    const firstMain: ProgressNode[] = [];
    const firstDebris: ProgressNode[] = [];
    for (const k of directKids) {
      if (isDebrisNode(k)) firstDebris.push(k);
      else firstMain.push(k);
    }
    sortKids(firstMain);
    sortKids(firstDebris);
    for (const k of firstMain) walkQueue.push({ n: k, forceDebris: false });
    for (const k of firstDebris) walkQueue.push({ n: k, forceDebris: true });

    while (walkQueue.length > 0) {
      const item = walkQueue.shift()!;
      if (item.forceDebris) debrisMoons.push(item.n);
      else mainMoons.push(item.n);
      const deeper = childrenByParent.get(item.n.id) || [];
      if (deeper.length > 0) {
        const sortedDeeper = [...deeper];
        sortKids(sortedDeeper);
        for (const d of sortedDeeper) {
          walkQueue.push({ n: d, forceDebris: isDebrisNode(d) });
        }
      }
    }

    const orderedMoons = [
      ...mainMoons.map(k => ({ k, isDebris: false })),
      ...debrisMoons.map(k => ({ k, isDebris: true })),
    ];
    const totalSlots = Math.max(1, orderedMoons.length);

    orderedMoons.forEach(({ k, isDebris }, idx) => {
      const h = hashStr(k.id);
      const seed = ((h % 9973) + 1) / 9973;
      const archetype = k.status === "error" ? 4 : [3, 0, 2, 3][h % 4];
      const visualKind: BodyVisualKind = k.cardKind === "SPEC" ? "crystal" : "planet";
      const hasRing =
        (visualKind === "crystal" && k.status !== "canceled") ||
        (visualKind === "planet" &&
          (archetype === 1 || k.status === "error") &&
          k.status !== "blocked" &&
          k.status !== "canceled");
      const baseR = Math.max(0.02, planet.baseR * (0.22 + (h % 5) * 0.015));
      const ringClear = (planet.hasRing ? 2.85 : 2.55) * planet.baseR + 3.2 * baseR;
      const minR = Math.max(ringClear, planet.hillR * 0.28);
      const maxR = Math.max(minR + planet.baseR * 1.8, planet.hillR * 0.86);
      let orbitR =
        totalSlots === 1
          ? (minR + maxR) * 0.5
          : minR + (idx / (totalSlots - 1)) * (maxR - minR);
      if (isDebris) orbitR = Math.min(planet.hillR * 0.95, orbitR + planet.baseR * 0.85);

      bodies.push({
        id: k.id,
        node: k,
        label: k.id,
        title: k.title,
        visualKind,
        parentId: planet.id,
        starId: planet.starId,
        tier: 3,
        orbitR,
        hillR: baseR * 2.5,
        orbitSpeed: 0.055 / Math.pow(1 + idx * 0.35, 0.72),
        inc: (((h >> 5) % 100) / 100 - 0.5) * 0.25,
        phase: idx * goldenAngle + ((h >> 11) % 100) * 0.05,
        baseR,
        archetype,
        hasRing,
        seed,
        isDebris,
        statusCode: statusToShaderCode(k.status),
      });
    });
  }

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
    const rFar = Math.min(9.5, Math.max(4.0, b.orbitR * 1.9 + 2.4));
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
 * Clean deterministic layered topological layout for the 2D Card Dependency DAG view.
 */
export function buildCardDagLayout(
  nodes: ProgressNode[],
  edges: { source: string; target: string }[],
  showDebris: boolean,
): DagLayoutResult {
  const filtered = nodes.filter(
    n => showDebris || (n.status !== "canceled" && !(n.status === "error" && n.splitRolledBack)),
  );
  const keepSet = new Set(filtered.map(n => n.id));
  const filteredEdges = edges.filter(e => keepSet.has(e.source) && keepSet.has(e.target) && e.source !== e.target);

  const inDeg = new Map<string, number>();
  const adj = new Map<string, string[]>();
  for (const n of filtered) {
    inDeg.set(n.id, 0);
    adj.set(n.id, []);
  }
  for (const e of filteredEdges) {
    adj.get(e.source)!.push(e.target);
    inDeg.set(e.target, (inDeg.get(e.target) || 0) + 1);
  }

  // Kahn topological layering (longest path rank from sources)
  const rank = new Map<string, number>();
  const q: string[] = [];
  for (const n of filtered) {
    if ((inDeg.get(n.id) || 0) === 0) {
      rank.set(n.id, 0);
      q.push(n.id);
    }
  }
  while (q.length > 0) {
    const u = q.shift()!;
    const ru = rank.get(u) || 0;
    for (const v of adj.get(u) || []) {
      rank.set(v, Math.max(rank.get(v) || 0, ru + 1));
      const nextDeg = (inDeg.get(v) || 1) - 1;
      inDeg.set(v, nextDeg);
      if (nextDeg === 0) q.push(v);
    }
  }
  // Assign fallback rank for any unvisited nodes
  for (const n of filtered) {
    if (!rank.has(n.id)) rank.set(n.id, Math.max(0, n.splitDepth));
  }

  const columns = new Map<number, ProgressNode[]>();
  for (const n of filtered) {
    const c = rank.get(n.id) || 0;
    const list = columns.get(c) || [];
    list.push(n);
    columns.set(c, list);
  }

  const colKeys = [...columns.keys()].sort((a, b) => a - b);
  const subColSpacing = 248;
  const rankGapExtra = 56;
  const rowSpacing = 88;
  const padX = 64;
  const padY = 56;
  const maxRowsPerSubCol = Math.max(
    14,
    Math.min(26, Math.ceil(Math.sqrt(Math.max(1, filtered.length)) * 0.85)),
  );

  const visualCols: { rankIdx: number; nodes: ProgressNode[]; x: number }[] = [];
  let cursorX = padX;
  colKeys.forEach((colKey, rankIdx) => {
    const list = columns.get(colKey)!;
    list.sort((a, b) => b.priority - a.priority || a.id.localeCompare(b.id));
    if (rankIdx > 0) cursorX += rankGapExtra;
    for (let offset = 0; offset < list.length; offset += maxRowsPerSubCol) {
      visualCols.push({
        rankIdx,
        nodes: list.slice(offset, offset + maxRowsPerSubCol),
        x: cursorX,
      });
      cursorX += subColSpacing;
    }
  });

  const maxRows = Math.max(1, ...visualCols.map(c => c.nodes.length));
  const totalHeight = Math.max(420, padY * 2 + maxRows * rowSpacing);
  const totalWidth = Math.max(760, cursorX + padX);

  const layoutNodes: DagNodeLayout[] = [];
  const byId = new Map<string, DagNodeLayout>();

  visualCols.forEach((vc, colIdx) => {
    const colHeight = vc.nodes.length * rowSpacing;
    const startY = (totalHeight - colHeight) / 2 + rowSpacing * 0.5;
    vc.nodes.forEach((node, rowIdx) => {
      const item: DagNodeLayout = {
        node,
        x: vc.x,
        y: startY + rowIdx * rowSpacing,
        col: colIdx,
        row: rowIdx,
      };
      layoutNodes.push(item);
      byId.set(node.id, item);
    });
  });

  return {
    nodes: layoutNodes,
    byId,
    edges: filteredEdges,
    width: totalWidth,
    height: totalHeight,
  };
}
