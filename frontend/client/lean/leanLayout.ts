import { clamp, GOLDEN_ANGLE, TAU } from "../math";
import type { LeanModule } from "../schema";
import { hashStr } from "../spatial/cardHierarchy";
import type { ThemeMode } from "../spatial/SpatialSceneAdapter";
import { buildModuleImportEdges, classifyModuleLayer, type ModuleLayer } from "./LeanShared";

export type LeanColorMode = "depth" | "hub" | "role";

export interface LeanBloomNode {
  mod: LeanModule;
  index: number;
  id: string;
  shortName: string;
  branchKey: string;
  branchIndex: number;
  layer: ModuleLayer;
  topoDepth: number;
  depthNorm: number;
  upstreamCount: number;
  downstreamCount: number;
  externalImportCount: number;
  hubScore: number;
  isolated: boolean;
  x: number;
  y: number;
  z: number;
  sizeWeight: number;
}

export interface LeanBloomEdge {
  fromIndex: number;
  toIndex: number;
  fromId: string;
  toId: string;
  fromDepthNorm: number;
  toDepthNorm: number;
  depthSpan: number;
  weight: number;
  backbone: boolean;
}

interface LeanBloomSector {
  key: string;
  label: string;
  startAngle: number;
  endAngle: number;
  midAngle: number;
  count: number;
  outerRadius: number;
}

export interface LeanBloomLayout {
  nodes: LeanBloomNode[];
  nodeIndexById: Map<string, number>;
  edges: LeanBloomEdge[];
  upstreamAdj: Map<number, LeanBloomEdge[]>;
  downstreamAdj: Map<number, LeanBloomEdge[]>;
  sectors: LeanBloomSector[];
  maxDepth: number;
  outerRadius: number;
  minY: number;
  maxY: number;
  landmarkIndices: number[];
}

export interface DirectionalCone {
  upstreamNodes: Set<number>;
  downstreamNodes: Set<number>;
  upstreamEdges: LeanBloomEdge[];
  downstreamEdges: LeanBloomEdge[];
}

const MAX_SECTORS = 10;
const SECTOR_GAP_RAD = 0.018;

const DEPTH_STOPS_LIGHT: ReadonlyArray<[number, number, number]> = [
  [154 / 255, 108 / 255, 66 / 255],
  [74 / 255, 107 / 255, 130 / 255],
  [58 / 255, 120 / 255, 126 / 255],
  [47 / 255, 125 / 255, 109 / 255],
];

const DEPTH_STOPS_DARK: ReadonlyArray<[number, number, number]> = [
  [223 / 255, 165 / 255, 91 / 255],
  [126 / 255, 166 / 255, 194 / 255],
  [96 / 255, 170 / 255, 168 / 255],
  [79 / 255, 168 / 255, 147 / 255],
];

const HUB_STOPS_LIGHT: ReadonlyArray<[number, number, number]> = [
  [138 / 255, 152 / 255, 168 / 255],
  [74 / 255, 107 / 255, 130 / 255],
  [184 / 255, 115 / 255, 51 / 255],
];

const HUB_STOPS_DARK: ReadonlyArray<[number, number, number]> = [
  [104 / 255, 118 / 255, 137 / 255],
  [126 / 255, 166 / 255, 194 / 255],
  [238 / 255, 209 / 255, 154 / 255],
];

const ROLE_RGB_LIGHT: Record<ModuleLayer, [number, number, number]> = {
  specs: [184 / 255, 115 / 255, 51 / 255],
  impl: [74 / 255, 107 / 255, 130 / 255],
  targets: [47 / 255, 125 / 255, 109 / 255],
  docs: [88 / 255, 98 / 255, 112 / 255],
};

const ROLE_RGB_DARK: Record<ModuleLayer, [number, number, number]> = {
  specs: [223 / 255, 165 / 255, 91 / 255],
  impl: [126 / 255, 166 / 255, 194 / 255],
  targets: [79 / 255, 168 / 255, 147 / 255],
  docs: [141 / 255, 152 / 255, 168 / 255],
};

function lerpStops(stops: ReadonlyArray<[number, number, number]>, t: number): [number, number, number] {
  const s = clamp(t, 0, 0.9999) * (stops.length - 1);
  const i = Math.floor(s);
  const f = s - i;
  const a = stops[i]!;
  const b = stops[Math.min(stops.length - 1, i + 1)]!;
  return [
    a[0] + (b[0] - a[0]) * f,
    a[1] + (b[1] - a[1]) * f,
    a[2] + (b[2] - a[2]) * f,
  ];
}

function hashUnit(text: string): number {
  return (hashStr(text) % 10000) / 10000;
}

function extractBranchKey(mod: LeanModule, layer: ModuleLayer): string {
  if (layer === "docs") return "Docs";
  const parts = mod.id.replace(/^src\./, "").split(".").filter(Boolean);
  const withoutProj = parts.length >= 2 ? parts.slice(1) : parts;
  const stripped =
    withoutProj.length >= 2 && /^(Specs|Impl|Targets)$/i.test(withoutProj[0]!)
      ? withoutProj.slice(1)
      : withoutProj;
  if (stripped.length >= 2) return stripped[0]!;
  if (layer === "targets") {
    const segs = (stripped[0] || "Targets").split("_").filter(Boolean);
    return segs.length >= 2 ? segs[0]! : "Targets";
  }
  return stripped[0] || parts[0] || "Core";
}

function extractShortName(modId: string): string {
  const parts = modId.replace(/^src\./, "").split(".").filter(Boolean);
  return parts[parts.length - 1] || modId;
}

export function resolveLeanNodeRgb(
  node: Pick<LeanBloomNode, "depthNorm" | "hubScore" | "layer">,
  colorMode: LeanColorMode,
  theme: ThemeMode,
): [number, number, number] {
  const isDark = theme === "dark";
  if (colorMode === "hub") {
    return lerpStops(isDark ? HUB_STOPS_DARK : HUB_STOPS_LIGHT, Math.pow(clamp(node.hubScore, 0, 1), 0.85));
  }
  if (colorMode === "role") {
    return (isDark ? ROLE_RGB_DARK : ROLE_RGB_LIGHT)[node.layer];
  }
  return lerpStops(isDark ? DEPTH_STOPS_DARK : DEPTH_STOPS_LIGHT, node.depthNorm);
}

function buildDirectionalAdjacency(edges: readonly LeanBloomEdge[]): {
  upstreamAdj: Map<number, LeanBloomEdge[]>;
  downstreamAdj: Map<number, LeanBloomEdge[]>;
} {
  const upstreamAdj = new Map<number, LeanBloomEdge[]>();
  const downstreamAdj = new Map<number, LeanBloomEdge[]>();
  for (const e of edges) {
    let uList = upstreamAdj.get(e.toIndex);
    if (!uList) { uList = []; upstreamAdj.set(e.toIndex, uList); }
    uList.push(e);
    let dList = downstreamAdj.get(e.fromIndex);
    if (!dList) { dList = []; downstreamAdj.set(e.fromIndex, dList); }
    dList.push(e);
  }
  return { upstreamAdj, downstreamAdj };
}

export function computeDirectionalCone(
  edges: readonly LeanBloomEdge[],
  nodeIndex: number,
  adj?: { upstreamAdj: Map<number, LeanBloomEdge[]>; downstreamAdj: Map<number, LeanBloomEdge[]> },
): DirectionalCone {
  const { upstreamAdj, downstreamAdj } = adj ?? buildDirectionalAdjacency(edges);

  const upstreamNodes = new Set<number>();
  const upstreamEdges: LeanBloomEdge[] = [];
  const uQueue: number[] = [nodeIndex];
  const uSeenEdges = new Set<string>();
  let uHead = 0;
  while (uHead < uQueue.length) {
    const cur = uQueue[uHead++]!;
    for (const e of upstreamAdj.get(cur) || []) {
      const key = `${e.fromIndex}->${e.toIndex}`;
      if (!uSeenEdges.has(key)) {
        uSeenEdges.add(key);
        upstreamEdges.push(e);
      }
      if (!upstreamNodes.has(e.fromIndex) && e.fromIndex !== nodeIndex) {
        upstreamNodes.add(e.fromIndex);
        uQueue.push(e.fromIndex);
      }
    }
  }

  const downstreamNodes = new Set<number>();
  const downstreamEdges: LeanBloomEdge[] = [];
  const dQueue: number[] = [nodeIndex];
  const dSeenEdges = new Set<string>();
  let dHead = 0;
  while (dHead < dQueue.length) {
    const cur = dQueue[dHead++]!;
    for (const e of downstreamAdj.get(cur) || []) {
      const key = `${e.fromIndex}->${e.toIndex}`;
      if (!dSeenEdges.has(key)) {
        dSeenEdges.add(key);
        downstreamEdges.push(e);
      }
      if (!downstreamNodes.has(e.toIndex) && e.toIndex !== nodeIndex) {
        downstreamNodes.add(e.toIndex);
        dQueue.push(e.toIndex);
      }
    }
  }

  return { upstreamNodes, downstreamNodes, upstreamEdges, downstreamEdges };
}

export function buildLeanBloomLayout(modules: readonly LeanModule[]): LeanBloomLayout {
  const n = modules.length;
  const nodeIndexById = new Map<string, number>();
  if (n === 0) {
    return {
      nodes: [],
      nodeIndexById,
      edges: [],
      upstreamAdj: new Map(),
      downstreamAdj: new Map(),
      sectors: [],
      maxDepth: 0,
      outerRadius: 120,
      minY: -40,
      maxY: 40,
      landmarkIndices: [],
    };
  }

  const sortedMods = [...modules].sort((a, b) => a.id.localeCompare(b.id));
  sortedMods.forEach((m, i) => nodeIndexById.set(m.id, i));

  // Deduplicated internal import edges (from = dependency, to = consumer)
  const rawEdges = buildModuleImportEdges(sortedMods);
  const edgeKeys = new Set<string>();
  const edgePairs: Array<{ from: number; to: number }> = [];
  const upstreamCount = new Int32Array(n);
  const downstreamCount = new Int32Array(n);
  const outAdj: number[][] = Array.from({ length: n }, () => []);

  for (const e of rawEdges) {
    const fi = nodeIndexById.get(e.from);
    const ti = nodeIndexById.get(e.to);
    if (fi === undefined || ti === undefined || fi === ti) continue;
    const key = `${fi}->${ti}`;
    if (edgeKeys.has(key)) continue;
    edgeKeys.add(key);
    edgePairs.push({ from: fi, to: ti });
    upstreamCount[ti] += 1;
    downstreamCount[fi] += 1;
    outAdj[fi]!.push(ti);
  }

  // Kahn's longest-path DAG depth with safe fallback for cyclic remainders
  const inDeg = Int32Array.from(upstreamCount);
  const topoDepth = new Int32Array(n);
  const queue: number[] = [];
  for (let i = 0; i < n; i++) {
    if (inDeg[i] === 0) queue.push(i);
  }
  let head = 0;
  let visited = 0;
  let maxDepth = 0;
  while (head < queue.length) {
    const u = queue[head++]!;
    visited += 1;
    const du = topoDepth[u]!;
    if (du > maxDepth) maxDepth = du;
    for (const v of outAdj[u]!) {
      if (du + 1 > topoDepth[v]!) topoDepth[v] = du + 1;
      inDeg[v] -= 1;
      if (inDeg[v] === 0) queue.push(v);
    }
  }
  if (visited < n) {
    const cycleDepth = maxDepth + 1;
    for (let i = 0; i < n; i++) {
      if (inDeg[i] > 0) topoDepth[i] = cycleDepth;
    }
    maxDepth = cycleDepth;
  }

  const layers = sortedMods.map(classifyModuleLayer);
  const rawBranchKeys = sortedMods.map((m, i) => extractBranchKey(m, layers[i]!));

  // Fallback rank depth when graph has zero edges so flat projects still bloom gracefully
  const depthRankByIndex = new Float32Array(n);
  if (maxDepth === 0) {
    const ranked = sortedMods.map((m, i) => ({ i, d: m.declarationCount }))
      .sort((a, b) => a.d - b.d || a.i - b.i);
    ranked.forEach((item, pos) => {
      depthRankByIndex[item.i] = ranked.length > 1 ? pos / (ranked.length - 1) : 0.65;
    });
  }

  let maxLogDown = 1;
  let maxLogDecl = 1;
  for (let i = 0; i < n; i++) {
    maxLogDown = Math.max(maxLogDown, Math.log1p(downstreamCount[i]!));
    maxLogDecl = Math.max(maxLogDecl, Math.log1p(Math.max(0, sortedMods[i]!.declarationCount)));
  }

  // Classify dome vs outer-halo isolated modules BEFORE allocating sector angular spans,
  // so branches made mostly of isolated files never carve empty vertical wedges into the dome.
  const isolatedIndices: number[] = [];
  const domeIndices: number[] = [];
  const crownIndices: number[] = [];
  const depthNorms = new Float32Array(n);

  for (let i = 0; i < n; i++) {
    const isIso = upstreamCount[i] === 0 && downstreamCount[i] === 0;
    const dn = maxDepth > 0 ? topoDepth[i]! / maxDepth : depthRankByIndex[i]!;
    depthNorms[i] = dn;
    if (isIso && n > 4) {
      isolatedIndices.push(i);
    } else {
      if (maxDepth > 0 && dn >= 0.999) crownIndices.push(i);
      domeIndices.push(i);
    }
  }

  // Group active dome branches into up to MAX_SECTORS petals (top 9 + "其他")
  const branchFreq = new Map<string, number>();
  for (const i of domeIndices) {
    const bk = rawBranchKeys[i]!;
    branchFreq.set(bk, (branchFreq.get(bk) || 0) + 1);
  }
  const sortedBranches = [...branchFreq.entries()].sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0]));
  const keptBranches =
    sortedBranches.length > MAX_SECTORS
      ? new Set(sortedBranches.slice(0, MAX_SECTORS - 1).map(([k]) => k))
      : new Set(sortedBranches.map(([k]) => k));
  const finalBranchKeys = rawBranchKeys.map(bk => (keptBranches.has(bk) ? bk : "其他"));

  const finalBranchCounts = new Map<string, number>();
  for (const i of domeIndices) {
    const bk = finalBranchKeys[i]!;
    finalBranchCounts.set(bk, (finalBranchCounts.get(bk) || 0) + 1);
  }
  const sectorEntries = [...finalBranchCounts.entries()].sort((a, b) => {
    if (a[0] === "其他") return 1;
    if (b[0] === "其他") return -1;
    return b[1] - a[1] || a[0].localeCompare(b[0]);
  });
  const branchIndexMap = new Map<string, number>();
  sectorEntries.forEach(([k], idx) => branchIndexMap.set(k, idx));

  const outerRadius = clamp(102 + Math.sqrt(n) * 3.8, 108, 200);
  const heightSpan = clamp(76 + Math.sqrt(maxDepth + 1) * 23, 82, 154);

  // Allocate proportional petal angular spans with subtle breathing gaps
  const sectorCount = Math.max(1, sectorEntries.length);
  const gap = sectorCount > 1 ? Math.min(SECTOR_GAP_RAD, (TAU * 0.22) / sectorCount) : 0;
  const usableArc = TAU - gap * sectorCount;
  const weightSum = sectorEntries.reduce((s, [, c]) => s + Math.pow(c, 0.72), 0) || 1;
  const sectors: LeanBloomSector[] = [];
  let cursor = -Math.PI * 0.5;
  for (const [key, count] of sectorEntries) {
    const span = (Math.pow(count, 0.72) / weightSum) * usableArc;
    const startAngle = cursor + gap * 0.5;
    const endAngle = startAngle + span;
    sectors.push({
      key,
      label: key,
      startAngle,
      endAngle,
      midAngle: (startAngle + endAngle) * 0.5,
      count,
      outerRadius,
    });
    cursor += span + gap;
  }

  const branchMembers: number[][] = Array.from({ length: sectorCount }, () => []);
  for (const i of domeIndices) {
    const bi = branchIndexMap.get(finalBranchKeys[i]!) ?? 0;
    branchMembers[bi]!.push(i);
  }

  // Sort within each petal by depth so golden-angle offsets remain balanced across radius
  for (const list of branchMembers) {
    list.sort((a, b) => depthNorms[a]! - depthNorms[b]! || downstreamCount[b]! - downstreamCount[a]! || a - b);
  }

  const posX = new Float32Array(n);
  const posY = new Float32Array(n);
  const posZ = new Float32Array(n);
  const fewCrown = crownIndices.length > 0 && crownIndices.length <= 2;

  for (let bi = 0; bi < branchMembers.length; bi++) {
    const sector = sectors[bi]!;
    const members = branchMembers[bi]!;
    const span = Math.max(0.08, sector.endAngle - sector.startAngle);
    const fullSpan = span + gap;
    members.forEach((idx, slot) => {
      const dn = depthNorms[idx]!;
      const invD = 1 - dn;
      const crownPos = fewCrown ? crownIndices.indexOf(idx) : -1;
      const jitter = (hashUnit(sortedMods[idx]!.id) - 0.5) * Math.min(12, outerRadius * 0.075);
      const r =
        crownPos >= 0
          ? crownPos * 5
          : clamp(10 + Math.pow(invD, 0.82) * (outerRadius - 14) + jitter, 7, outerRadius);
      // Golden-angle sequence mapped softly inside the sector petal (zero concentric ring banding!)
      // Bound seam margins in radians and taper toward the apex so few-sector graphs never split open.
      const u = ((slot * GOLDEN_ANGLE) / TAU) % 1;
      const seamWeight = sectorCount > 1 ? Math.pow(invD, 0.75) : 0;
      const margin = (gap * 0.5 + Math.min(0.02, span * 0.03)) * seamWeight;
      const fillSpan = Math.max(0.04, fullSpan - margin * 2);
      const ang = sector.midAngle + (u - 0.5) * fillSpan;
      const yWave = (hashUnit(`${sortedMods[idx]!.id}:y`) - 0.5) * (heightSpan * 0.055);
      const y = -heightSpan * 0.42 + Math.pow(dn, 1.32) * heightSpan - Math.sin(invD * Math.PI) * (heightSpan * 0.10) + yWave;
      posX[idx] = Math.cos(ang) * r;
      posY[idx] = y;
      posZ[idx] = Math.sin(ang) * r;
    });
  }

  // Quiet outer halo for isolated modules
  const isoR = outerRadius * 1.04;
  const isoY = -heightSpan * 0.44;
  isolatedIndices.forEach((idx, slot) => {
    const ang = slot * GOLDEN_ANGLE;
    posX[idx] = Math.cos(ang) * isoR;
    posY[idx] = isoY;
    posZ[idx] = Math.sin(ang) * isoR;
  });

  const nodes: LeanBloomNode[] = [];
  let minY = Infinity;
  let maxY = -Infinity;
  for (let i = 0; i < n; i++) {
    const mod = sortedMods[i]!;
    const up = upstreamCount[i]!;
    const down = downstreamCount[i]!;
    const ext = Math.max(0, mod.imports.length - up);
    const hubScore = clamp(
      0.68 * (Math.log1p(down) / maxLogDown) + 0.32 * (Math.log1p(Math.max(0, mod.declarationCount)) / maxLogDecl),
      0,
      1,
    );
    const y = posY[i]!;
    if (y < minY) minY = y;
    if (y > maxY) maxY = y;
    nodes.push({
      mod,
      index: i,
      id: mod.id,
      shortName: extractShortName(mod.id),
      branchKey: finalBranchKeys[i]!,
      branchIndex: branchIndexMap.get(finalBranchKeys[i]!) ?? 0,
      layer: layers[i]!,
      topoDepth: topoDepth[i]!,
      depthNorm: depthNorms[i]!,
      upstreamCount: up,
      downstreamCount: down,
      externalImportCount: ext,
      hubScore,
      isolated: up === 0 && down === 0,
      x: posX[i]!,
      y,
      z: posZ[i]!,
      sizeWeight: clamp(0.28 + hubScore * 0.72, 0.25, 1),
    });
  }

  // Score edges and pick adaptive backbone budget so every depth transition cascades smoothly
  const edges: LeanBloomEdge[] = edgePairs.map(({ from, to }) => {
    const a = nodes[from]!;
    const b = nodes[to]!;
    const crossBranch = a.branchIndex !== b.branchIndex;
    const depthSpan = Math.abs(b.topoDepth - a.topoDepth);
    const weight = 0.55 * (a.hubScore + b.hubScore) + (depthSpan >= 2 ? 0.22 : 0) + (crossBranch ? 0.08 : 0.14);
    return {
      fromIndex: from,
      toIndex: to,
      fromId: a.id,
      toId: b.id,
      fromDepthNorm: a.depthNorm,
      toDepthNorm: b.depthNorm,
      depthSpan,
      weight,
      backbone: false,
    };
  });

  const backboneBudget = n <= 140 ? 280 : n <= 500 ? 380 : 480;
  if (edges.length <= backboneBudget) {
    for (const e of edges) e.backbone = true;
  } else {
    const ranked = edges.map((e, i) => ({ i, w: e.weight })).sort((a, b) => b.w - a.w);
    const chosen = new Set<number>();
    const perDepth = new Int32Array(Math.max(1, maxDepth + 1));
    const perSector = new Int32Array(sectorCount);
    const depthQuota = Math.max(16, Math.floor((backboneBudget * 0.48) / Math.max(1, maxDepth + 1)));
    // Guarantee balanced coverage across every depth tier so cascade waves flow uninterrupted root -> crown
    for (const { i } of ranked) {
      if (chosen.size >= backboneBudget) break;
      const d = nodes[edges[i]!.fromIndex]!.topoDepth;
      if (perDepth[d]! < depthQuota) {
        chosen.add(i);
        perDepth[d] += 1;
        perSector[nodes[edges[i]!.toIndex]!.branchIndex] += 1;
      }
    }
    for (const { i } of ranked) {
      if (chosen.size >= backboneBudget) break;
      const bi = nodes[edges[i]!.toIndex]!.branchIndex;
      if (perSector[bi]! < 24) {
        chosen.add(i);
        perSector[bi] += 1;
      }
    }
    for (const { i } of ranked) {
      if (chosen.size >= backboneBudget) break;
      chosen.add(i);
    }
    for (const i of chosen) edges[i]!.backbone = true;
  }

  // Pick up to 8 well-spaced landmark modules
  const minSep = Math.max(36, outerRadius * 0.28);
  const landmarkCandidates = nodes
    .filter(nd => !nd.isolated)
    .map(nd => ({ index: nd.index, score: nd.hubScore * 0.65 + nd.depthNorm * 0.35 }))
    .sort((a, b) => b.score - a.score);
  const landmarkIndices: number[] = [];
  for (const cand of landmarkCandidates) {
    if (landmarkIndices.length >= 8) break;
    const cur = nodes[cand.index]!;
    const tooClose = landmarkIndices.some(existingIdx => {
      const other = nodes[existingIdx]!;
      return Math.hypot(cur.x - other.x, cur.y - other.y, cur.z - other.z) < minSep;
    });
    if (!tooClose) landmarkIndices.push(cand.index);
  }

  const { upstreamAdj, downstreamAdj } = buildDirectionalAdjacency(edges);

  return {
    nodes,
    nodeIndexById,
    edges,
    upstreamAdj,
    downstreamAdj,
    sectors,
    maxDepth,
    outerRadius,
    minY: Number.isFinite(minY) ? minY : -40,
    maxY: Number.isFinite(maxY) ? maxY : 40,
    landmarkIndices,
  };
}
