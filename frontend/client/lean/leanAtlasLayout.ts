import type { LeanModule } from "../schema";
import { hashStr } from "../spatial/cardHierarchy";
import type { Point2D } from "./leanGraphGeometry";
import { buildModuleImportEdges, classifyModuleLayer, layerColumnLabel, type ModuleLayer } from "./LeanShared";

export type LeanHierarchyKind = "root" | "layer" | "namespace";

export interface LeanHierarchyNode {
  id: string;
  label: string;
  kind: LeanHierarchyKind;
  layer: ModuleLayer | "all";
  depth: number;
  parentId: string | null;
  childNodeIds: string[];
  leafNoteIds: string[];
  descendantIds: string[];
  moduleCount: number;
  declarationCount: number;
  cohesion: number;
}

export interface LeanAtlasNode {
  id: string;
  mod: LeanModule;
  shortName: string;
  layer: ModuleLayer;
  hierarchyNodeId: string;
  topoDepth: number;
  upstreamCount: number;
  downstreamCount: number;
  importance: number;
  bridgeScore: number;
}

export interface LeanAtlasEdge {
  from: string;
  to: string;
  weight: number;
  crossLayer: boolean;
  crossNamespace: boolean;
}

export interface HierarchyBound {
  x: number;
  y: number;
  radius: number;
}

export interface LeanAtlasLayoutResult {
  rootId: string;
  hierarchy: Record<string, LeanHierarchyNode>;
  nodes: LeanAtlasNode[];
  nodeById: Map<string, LeanAtlasNode>;
  edges: LeanAtlasEdge[];
  nodePositions: Record<string, Point2D>;
  hierarchyBounds: Record<string, HierarchyBound>;
  bounds: { minX: number; maxX: number; minY: number; maxY: number };
}

export interface LeanAggregatedEdge {
  source: string;
  target: string;
  edgeCount: number;
  totalWeight: number;
  dominantLayer: ModuleLayer;
}

export interface LeanAtlasCutResult {
  visibleAtomicIds: string[];
  visibleSuperNodeIds: string[];
  atomicToFrontierId: Record<string, string>;
  visibleAtomicEdges: LeanAtlasEdge[];
  aggregatedEdges: LeanAggregatedEdge[];
}

export interface LeanHierarchyCollisionResult {
  hierarchyBounds: Record<string, HierarchyBound>;
  displacedAtomics: Map<string, Point2D>;
}

const ROOT_ID = "h:root";
const LAYER_ORDER: ModuleLayer[] = ["specs", "impl", "targets", "docs"];
const MAX_NS_PER_LAYER = 14;
const DIRECT_LAYER_LIMIT = 8;

function mulberry32(seed: number): () => number {
  let a = seed >>> 0;
  return () => {
    a |= 0;
    a = (a + 0x6d2b79f5) | 0;
    let t = Math.imul(a ^ (a >>> 15), 1 | a);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

function extractNamespaceKey(mod: LeanModule, layer: ModuleLayer): string {
  const rawParts = mod.id.replace(/^src\./, "").split(".").filter(Boolean);
  const withoutProj = rawParts.length >= 2 ? rawParts.slice(1) : rawParts;
  const withoutLayer =
    withoutProj.length >= 2 && /^(Specs|Impl|Targets)$/i.test(withoutProj[0]!)
      ? withoutProj.slice(1)
      : withoutProj;
  if (layer === "targets") {
    if (withoutLayer.length >= 2) return withoutLayer[0]!;
    const leaf = withoutLayer[0] || rawParts[rawParts.length - 1] || "Targets";
    const segs = leaf.split("_").filter(Boolean);
    return segs.length >= 2 ? segs.slice(0, 2).join("_") : "Targets";
  }
  if (withoutLayer.length >= 2 && /^(Full|Core|Base|Basic|Main)$/i.test(withoutLayer[0]!)) {
    return withoutLayer.slice(0, 2).join(".");
  }
  return withoutLayer[0] || rawParts[0] || "Core";
}

function extractShortName(modId: string): string {
  const parts = modId.replace(/^src\./, "").split(".").filter(Boolean);
  return parts[parts.length - 1] || modId;
}

export function getLeanAtomicRadius(node: Pick<LeanAtlasNode, "importance" | "upstreamCount" | "downstreamCount">): number {
  return 5.5 + node.importance * 6.0 + Math.min(3.0, Math.sqrt(Math.max(0, node.upstreamCount + node.downstreamCount)) * 0.55);
}

function getHierarchyGap(depth: number): number {
  return depth === 0 ? 48 : depth === 1 ? 30 : 20;
}

function getWrapperPadding(gap: number): number {
  return Math.max(18, gap * 0.65);
}

interface LayoutCircle extends Point2D {
  r: number;
}

interface PackedCircle extends LayoutCircle {
  id: string;
}

function getCircleBounds(circles: LayoutCircle[], padding: number, minRadius = 0): HierarchyBound {
  let minX = Infinity;
  let maxX = -Infinity;
  let minY = Infinity;
  let maxY = -Infinity;
  for (const c of circles) {
    if (c.x - c.r < minX) minX = c.x - c.r;
    if (c.x + c.r > maxX) maxX = c.x + c.r;
    if (c.y - c.r < minY) minY = c.y - c.r;
    if (c.y + c.r > maxY) maxY = c.y + c.r;
  }
  const x = (minX + maxX) * 0.5;
  const y = (minY + maxY) * 0.5;
  let radius = minRadius;
  for (const c of circles) {
    const d = Math.hypot(c.x - x, c.y - y) + c.r + padding;
    if (d > radius) radius = d;
  }
  return { x, y, radius };
}

function packSiblingCircles(
  items: Array<{ id: string; r: number }>,
  siblingWeights: Map<string, number>,
  gap: number,
  seedStr: string,
): { packed: PackedCircle[]; containerRadius: number } {
  if (items.length === 0) return { packed: [], containerRadius: 48 };
  if (items.length === 1) {
    return {
      packed: [{ id: items[0]!.id, x: 0, y: 0, r: items[0]!.r }],
      containerRadius: items[0]!.r + gap,
    };
  }

  const sorted = [...items].sort((a, b) => b.r - a.r || a.id.localeCompare(b.id));
  const rng = mulberry32(hashStr(seedStr));
  const placed: PackedCircle[] = [];

  for (let idx = 0; idx < sorted.length; idx++) {
    const item = sorted[idx]!;
    if (idx === 0) {
      placed.push({ id: item.id, x: 0, y: 0, r: item.r });
      continue;
    }
    if (idx === 1) {
      const angle = (rng() - 0.5) * 0.35;
      const dist = placed[0]!.r + item.r + gap;
      placed.push({ id: item.id, x: Math.cos(angle) * dist, y: Math.sin(angle) * dist, r: item.r });
      continue;
    }

    const connected = placed.filter((p) => {
      const k = p.id < item.id ? `${p.id}::${item.id}` : `${item.id}::${p.id}`;
      return (siblingWeights.get(k) ?? 0) > 0;
    });

    const maxR = placed.reduce((m, p) => Math.max(m, Math.hypot(p.x, p.y) + p.r), 0);
    let bestX = 0;
    let bestY = 0;
    let bestScore = Infinity;
    const steps = 140;

    for (let s = 0; s < steps; s++) {
      const t = s / steps;
      const rad = item.r + gap + t * (maxR + item.r + gap * 2);
      const theta = s * 2.399963229728653 + rng() * 0.04;
      const cx = Math.cos(theta) * rad;
      const cy = Math.sin(theta) * rad;

      let overlaps = false;
      for (const p of placed) {
        const minDist = p.r + item.r + gap;
        const dx = cx - p.x;
        const dy = cy - p.y;
        if (dx * dx + dy * dy < minDist * minDist - 0.5) {
          overlaps = true;
          break;
        }
      }
      if (overlaps) continue;

      let pullDist = 0;
      for (const p of connected) {
        const k = p.id < item.id ? `${p.id}::${item.id}` : `${item.id}::${p.id}`;
        pullDist += (siblingWeights.get(k) ?? 0) * Math.hypot(cx - p.x, cy - p.y);
      }
      const score = Math.hypot(cx, cy) + pullDist * 0.35;
      if (score < bestScore) {
        bestScore = score;
        bestX = cx;
        bestY = cy;
      }
    }

    if (!Number.isFinite(bestScore)) {
      const fallbackRad = maxR + item.r + gap;
      const a = idx * 2.399963229728653;
      bestX = Math.cos(a) * fallbackRad;
      bestY = Math.sin(a) * fallbackRad;
    }
    placed.push({ id: item.id, x: bestX, y: bestY, r: item.r });
  }

  // Bounded attraction-repulsion relaxation keeping siblings strictly separated
  for (let iter = 0; iter < 18; iter++) {
    for (let i = 0; i < placed.length; i++) {
      for (let j = i + 1; j < placed.length; j++) {
        const a = placed[i]!;
        const b = placed[j]!;
        const k = a.id < b.id ? `${a.id}::${b.id}` : `${b.id}::${a.id}`;
        const w = siblingWeights.get(k) ?? 0;
        const dx = b.x - a.x;
        const dy = b.y - a.y;
        const dist = Math.hypot(dx, dy) || 1;
        const minDist = a.r + b.r + gap;

        if (dist < minDist) {
          const push = ((minDist - dist) / dist) * 0.52;
          a.x -= dx * push;
          a.y -= dy * push;
          b.x += dx * push;
          b.y += dy * push;
        } else if (w > 0 && dist > minDist + 10) {
          const pull = Math.min(0.08, 0.018 * Math.log1p(w)) * ((dist - minDist) / dist);
          a.x += dx * pull;
          a.y += dy * pull;
          b.x -= dx * pull;
          b.y -= dy * pull;
        }
      }
    }
    for (let i = 0; i < placed.length; i++) {
      for (let j = i + 1; j < placed.length; j++) {
        const a = placed[i]!;
        const b = placed[j]!;
        const dx = b.x - a.x;
        const dy = b.y - a.y;
        const dist = Math.hypot(dx, dy) || 0.01;
        const minDist = a.r + b.r + gap;
        if (dist < minDist) {
          const fix = ((minDist - dist) / dist) * 0.51;
          a.x -= dx * fix;
          a.y -= dy * fix;
          b.x += dx * fix;
          b.y += dy * fix;
        }
      }
    }
  }

  const bound = getCircleBounds(placed, gap * 1.1);
  for (const p of placed) {
    p.x -= bound.x;
    p.y -= bound.y;
  }
  return { packed: placed, containerRadius: bound.radius };
}

export function buildLeanHierarchy(
  modules: readonly LeanModule[],
  rawImportEdges?: ReadonlyArray<{ from: string; to: string }>,
): {
  rootId: string;
  hierarchy: Record<string, LeanHierarchyNode>;
  nodes: LeanAtlasNode[];
  nodeById: Map<string, LeanAtlasNode>;
  edges: LeanAtlasEdge[];
} {
  const sortedMods = [...modules].sort((a, b) => a.id.localeCompare(b.id));
  const modSet = new Set(sortedMods.map((m) => m.id));
  const imports = rawImportEdges ?? buildModuleImportEdges(sortedMods);

  // Deduplicate internal edges
  const edgeKeys = new Set<string>();
  const dedupPairs: Array<{ from: string; to: string }> = [];
  const upCount = new Map<string, number>();
  const downCount = new Map<string, number>();
  const outAdj = new Map<string, string[]>();

  for (const m of sortedMods) {
    upCount.set(m.id, 0);
    downCount.set(m.id, 0);
    outAdj.set(m.id, []);
  }
  for (const e of imports) {
    if (e.from === e.to || !modSet.has(e.from) || !modSet.has(e.to)) continue;
    const key = `${e.from}=>${e.to}`;
    if (edgeKeys.has(key)) continue;
    edgeKeys.add(key);
    dedupPairs.push({ from: e.from, to: e.to });
    downCount.set(e.from, (downCount.get(e.from) ?? 0) + 1);
    upCount.set(e.to, (upCount.get(e.to) ?? 0) + 1);
    outAdj.get(e.from)!.push(e.to);
  }

  // Kahn's longest-path DAG depth with cycle-safe fallback
  const inDeg = new Map<string, number>();
  const topoDepth = new Map<string, number>();
  const queue: string[] = [];
  for (const m of sortedMods) {
    const d = upCount.get(m.id) ?? 0;
    inDeg.set(m.id, d);
    topoDepth.set(m.id, 0);
    if (d === 0) queue.push(m.id);
  }
  let head = 0;
  let maxDepth = 0;
  while (head < queue.length) {
    const u = queue[head++]!;
    const du = topoDepth.get(u)!;
    if (du > maxDepth) maxDepth = du;
    for (const v of outAdj.get(u)!) {
      if (du + 1 > topoDepth.get(v)!) topoDepth.set(v, du + 1);
      const rem = inDeg.get(v)! - 1;
      inDeg.set(v, rem);
      if (rem === 0) queue.push(v);
    }
  }
  if (head < sortedMods.length) {
    const cycDepth = maxDepth + 1;
    for (const m of sortedMods) {
      if ((inDeg.get(m.id) ?? 0) > 0) topoDepth.set(m.id, cycDepth);
    }
  }

  const hierarchy: Record<string, LeanHierarchyNode> = {};
  const rootNode: LeanHierarchyNode = {
    id: ROOT_ID,
    label: "全部模块",
    kind: "root",
    layer: "all",
    depth: 0,
    parentId: null,
    childNodeIds: [],
    leafNoteIds: [],
    descendantIds: sortedMods.map((m) => m.id),
    moduleCount: sortedMods.length,
    declarationCount: sortedMods.reduce((s, m) => s + m.declarationCount, 0),
    cohesion: 1,
  };
  hierarchy[ROOT_ID] = rootNode;

  const byLayer: Record<ModuleLayer, LeanModule[]> = { specs: [], impl: [], targets: [], docs: [] };
  const layerOfMod = new Map<string, ModuleLayer>();
  for (const m of sortedMods) {
    const l = classifyModuleLayer(m);
    byLayer[l].push(m);
    layerOfMod.set(m.id, l);
  }

  const hierarchyIdOfMod = new Map<string, string>();
  const nsOfMod = new Map<string, string>();

  for (const layer of LAYER_ORDER) {
    const list = byLayer[layer];
    if (list.length === 0) continue;

    const layerId = `h:layer:${layer}`;
    const layerNode: LeanHierarchyNode = {
      id: layerId,
      label: layerColumnLabel(layer),
      kind: "layer",
      layer,
      depth: 1,
      parentId: ROOT_ID,
      childNodeIds: [],
      leafNoteIds: [],
      descendantIds: list.map((m) => m.id),
      moduleCount: list.length,
      declarationCount: list.reduce((s, m) => s + m.declarationCount, 0),
      cohesion: 0,
    };
    hierarchy[layerId] = layerNode;
    rootNode.childNodeIds.push(layerId);

    // Group modules by namespace key
    const nsGroups = new Map<string, LeanModule[]>();
    for (const m of list) {
      const ns = extractNamespaceKey(m, layer);
      let g = nsGroups.get(ns);
      if (!g) {
        g = [];
        nsGroups.set(ns, g);
      }
      g.push(m);
    }

    // Anti-fragmentation: attach directly to layer if small or single-namespace
    if (list.length <= DIRECT_LAYER_LIMIT || nsGroups.size <= 1) {
      layerNode.leafNoteIds = list.map((m) => m.id);
      for (const m of list) {
        hierarchyIdOfMod.set(m.id, layerId);
        nsOfMod.set(m.id, layerId);
      }
      continue;
    }

    const sortedNs = [...nsGroups.entries()].sort((a, b) => b[1].length - a[1].length || a[0].localeCompare(b[0]));
    const buckets: Array<{ key: string; label: string; mods: LeanModule[] }> = [];
    if (sortedNs.length > MAX_NS_PER_LAYER) {
      for (const [key, mods] of sortedNs.slice(0, MAX_NS_PER_LAYER - 1)) {
        buckets.push({ key, label: key, mods });
      }
      const tail = sortedNs.slice(MAX_NS_PER_LAYER - 1);
      const mergedMods: LeanModule[] = [];
      for (const [, mods] of tail) mergedMods.push(...mods);
      buckets.push({ key: "__other__", label: `其他 (${tail.length})`, mods: mergedMods });
    } else {
      for (const [key, mods] of sortedNs) {
        buckets.push({ key, label: key, mods });
      }
    }

    for (const b of buckets) {
      const nsId = `h:ns:${layer}:${b.key}`;
      const nsNode: LeanHierarchyNode = {
        id: nsId,
        label: b.label,
        kind: "namespace",
        layer,
        depth: 2,
        parentId: layerId,
        childNodeIds: [],
        leafNoteIds: b.mods.map((m) => m.id),
        descendantIds: b.mods.map((m) => m.id),
        moduleCount: b.mods.length,
        declarationCount: b.mods.reduce((s, m) => s + m.declarationCount, 0),
        cohesion: 0,
      };
      hierarchy[nsId] = nsNode;
      layerNode.childNodeIds.push(nsId);
      for (const m of b.mods) {
        hierarchyIdOfMod.set(m.id, nsId);
        nsOfMod.set(m.id, nsId);
      }
    }
  }

  // Build typed edges + cross-namespace / cohesion counters
  const crossNsIncident = new Map<string, number>();
  const totalIncident = new Map<string, number>();
  const internalCount = new Map<string, number>();
  const hierTotalCount = new Map<string, number>();

  const edges: LeanAtlasEdge[] = dedupPairs.map(({ from, to }) => {
    const fl = layerOfMod.get(from)!;
    const tl = layerOfMod.get(to)!;
    const fn = nsOfMod.get(from)!;
    const tn = nsOfMod.get(to)!;
    const crossLayer = fl !== tl;
    const crossNamespace = fn !== tn;

    totalIncident.set(from, (totalIncident.get(from) ?? 0) + 1);
    totalIncident.set(to, (totalIncident.get(to) ?? 0) + 1);
    if (crossNamespace) {
      crossNsIncident.set(from, (crossNsIncident.get(from) ?? 0) + 1);
      crossNsIncident.set(to, (crossNsIncident.get(to) ?? 0) + 1);
    }

    // Track cohesion for namespace and layer ancestors
    const addHier = (hid: string, internal: boolean) => {
      hierTotalCount.set(hid, (hierTotalCount.get(hid) ?? 0) + 1);
      if (internal) internalCount.set(hid, (internalCount.get(hid) ?? 0) + 1);
    };
    const fLayerId = `h:layer:${fl}`;
    const tLayerId = `h:layer:${tl}`;
    if (fLayerId === tLayerId) addHier(fLayerId, true);
    else {
      addHier(fLayerId, false);
      addHier(tLayerId, false);
    }
    if (fn.startsWith("h:ns:") || tn.startsWith("h:ns:")) {
      if (fn === tn) addHier(fn, true);
      else {
        if (fn.startsWith("h:ns:")) addHier(fn, false);
        if (tn.startsWith("h:ns:")) addHier(tn, false);
      }
    }

    return {
      from,
      to,
      weight: crossLayer ? 1.2 : 1,
      crossLayer,
      crossNamespace,
    };
  });

  for (const h of Object.values(hierarchy)) {
    if (h.id === ROOT_ID) continue;
    const tot = hierTotalCount.get(h.id) ?? 0;
    const intr = internalCount.get(h.id) ?? 0;
    h.cohesion = tot > 0 ? intr / tot : 1;
  }

  let maxLogDown = 1;
  let maxLogDecl = 1;
  for (const m of sortedMods) {
    const ld = Math.log1p(downCount.get(m.id) ?? 0);
    const ldc = Math.log1p(Math.max(0, m.declarationCount));
    if (ld > maxLogDown) maxLogDown = ld;
    if (ldc > maxLogDecl) maxLogDecl = ldc;
  }

  const nodes: LeanAtlasNode[] = sortedMods.map((mod) => {
    const up = upCount.get(mod.id) ?? 0;
    const down = downCount.get(mod.id) ?? 0;
    const tot = totalIncident.get(mod.id) ?? 0;
    const cns = crossNsIncident.get(mod.id) ?? 0;
    const importance = Math.min(
      1,
      0.65 * (Math.log1p(down) / maxLogDown) + 0.35 * (Math.log1p(Math.max(0, mod.declarationCount)) / maxLogDecl),
    );
    return {
      id: mod.id,
      mod,
      shortName: extractShortName(mod.id),
      layer: layerOfMod.get(mod.id)!,
      hierarchyNodeId: hierarchyIdOfMod.get(mod.id) ?? ROOT_ID,
      topoDepth: topoDepth.get(mod.id) ?? 0,
      upstreamCount: up,
      downstreamCount: down,
      importance,
      bridgeScore: tot > 0 ? cns / tot : 0,
    };
  });

  const nodeById = new Map(nodes.map((n) => [n.id, n]));
  return { rootId: ROOT_ID, hierarchy, nodes, nodeById, edges };
}

export function computeLeanAtlasLayout(
  modules: readonly LeanModule[],
  rawImportEdges?: ReadonlyArray<{ from: string; to: string }>,
  width = 1200,
  height = 800,
): LeanAtlasLayoutResult {
  const { rootId, hierarchy, nodes, nodeById, edges } = buildLeanHierarchy(modules, rawImportEdges);

  if (nodes.length === 0) {
    return {
      rootId,
      hierarchy,
      nodes,
      nodeById,
      edges,
      nodePositions: {},
      hierarchyBounds: { [rootId]: { x: width * 0.5, y: height * 0.5, radius: 120 } },
      bounds: { minX: 0, maxX: width, minY: 0, maxY: height },
    };
  }

  // Adjacency for fast local leaf relaxation
  const adj = new Map<string, Array<{ to: string; weight: number }>>();
  for (const n of nodes) adj.set(n.id, []);
  for (const e of edges) {
    adj.get(e.from)?.push({ to: e.to, weight: e.weight });
    adj.get(e.to)?.push({ to: e.from, weight: e.weight });
  }

  const computeSiblingEdgeWeights = (childIds: string[], directLeafIds: string[]): Map<string, number> => {
    const owner = new Map<string, string>();
    for (const cid of childIds) {
      const ch = hierarchy[cid];
      if (!ch) continue;
      for (const mid of ch.descendantIds) owner.set(mid, cid);
    }
    for (const mid of directLeafIds) owner.set(mid, `leaf:${mid}`);

    const wMap = new Map<string, number>();
    for (const e of edges) {
      const cu = owner.get(e.from);
      const cv = owner.get(e.to);
      if (!cu || !cv || cu === cv) continue;
      const k = cu < cv ? `${cu}::${cv}` : `${cv}::${cu}`;
      wMap.set(k, (wMap.get(k) ?? 0) + e.weight);
    }
    return wMap;
  };

  const localChildOffsets = new Map<string, Point2D>();
  const localLeafOffsets = new Map<string, Point2D>();
  const nodeRadii = new Map<string, number>();

  const layoutBottomUp = (hid: string): number => {
    const h = hierarchy[hid];
    if (!h) return 44;

    const childItems: Array<{ id: string; r: number }> = [];
    for (const cid of h.childNodeIds) {
      childItems.push({ id: cid, r: layoutBottomUp(cid) });
    }

    const leafNodes = h.leafNoteIds.map((id) => nodeById.get(id)).filter((n): n is LeanAtlasNode => Boolean(n));

    if (childItems.length === 0 && leafNodes.length > 0) {
      const count = leafNodes.length;
      const spacing = count > 24 ? 42 : 48;
      const targetRadius = Math.max(54, Math.sqrt(count) * spacing * 0.72);
      const byDepth = new Map<number, LeanAtlasNode[]>();
      let minDepth = Infinity;
      let maxDepth = -Infinity;
      for (const n of leafNodes) {
        if (n.topoDepth < minDepth) minDepth = n.topoDepth;
        if (n.topoDepth > maxDepth) maxDepth = n.topoDepth;
        let arr = byDepth.get(n.topoDepth);
        if (!arr) {
          arr = [];
          byDepth.set(n.topoDepth, arr);
        }
        arr.push(n);
      }
      const spanDepth = Math.max(0, maxDepth - minDepth);
      const localPos = new Map<string, { x: number; y: number; r: number }>();
      const rng = mulberry32(hashStr(hid));
      const leafSet = new Set(leafNodes.map((n) => n.id));

      for (const [d, group] of byDepth) {
        group.sort((a, b) => b.importance - a.importance || a.id.localeCompare(b.id));
        const xNorm = spanDepth > 0 ? ((d - minDepth) / spanDepth) * 2 - 1 : 0;
        const baseX = xNorm * targetRadius * 0.62;
        const spreadY = targetRadius * 0.72;
        group.forEach((n, idx) => {
          const yNorm = group.length === 1 ? 0 : (idx / (group.length - 1)) * 2 - 1;
          localPos.set(n.id, {
            x: baseX + (rng() - 0.5) * 8,
            y: yNorm * spreadY + (rng() - 0.5) * 6,
            r: getLeanAtomicRadius(n),
          });
        });
      }

      // Cap iterations on very large single-namespace clusters to stay fast (<40ms @ 1500 mods)
      const iters = count > 60 ? 12 : count > 28 ? 20 : 30;
      const itemsArr = leafNodes.map((n) => ({ n, p: localPos.get(n.id)! }));

      for (let it = 0; it < iters; it++) {
        for (let idx = 0; idx < itemsArr.length; idx++) {
          const { n, p: pA } = itemsArr[idx]!;
          for (const edge of adj.get(n.id) ?? []) {
            if (!leafSet.has(edge.to) || n.id >= edge.to) continue;
            const pB = localPos.get(edge.to)!;
            const dx = pB.x - pA.x;
            const dy = pB.y - pA.y;
            const dist = Math.hypot(dx, dy) || 1;
            const ideal = 46;
            const delta = ((dist - ideal) / dist) * 0.12;
            pA.x += dx * delta;
            pA.y += dy * delta;
            pB.x -= dx * delta;
            pB.y -= dy * delta;
          }
          // Gentle foundation -> advanced X anchor & bridge rim bias
          const dNorm = spanDepth > 0 ? ((n.topoDepth - minDepth) / spanDepth) * 2 - 1 : 0;
          pA.x += (dNorm * targetRadius * 0.62 - pA.x) * 0.06;
          if (n.bridgeScore > 0.35) {
            const rad = Math.hypot(pA.x, pA.y) || 1;
            pA.x += (pA.x / rad) * targetRadius * n.bridgeScore * 0.05;
            pA.y += (pA.y / rad) * targetRadius * n.bridgeScore * 0.05;
          }
        }

        // Collision separation (use simple grid buckets when cluster is huge)
        if (itemsArr.length <= 72) {
          for (let i = 0; i < itemsArr.length; i++) {
            const pA = itemsArr[i]!.p;
            for (let j = i + 1; j < itemsArr.length; j++) {
              const pB = itemsArr[j]!.p;
              const dx = pB.x - pA.x;
              const dy = pB.y - pA.y;
              const minGap = pA.r + pB.r + 20;
              const dSq = dx * dx + dy * dy;
              if (dSq < minGap * minGap) {
                const dist = Math.sqrt(dSq) || 0.01;
                const fix = ((minGap - dist) / dist) * 0.5;
                pA.x -= dx * fix;
                pA.y -= dy * fix;
                pB.x += dx * fix;
                pB.y += dy * fix;
              }
            }
          }
        } else {
          const cellSize = 48;
          const grid = new Map<string, number[]>();
          for (let i = 0; i < itemsArr.length; i++) {
            const p = itemsArr[i]!.p;
            const key = `${Math.floor(p.x / cellSize)}:${Math.floor(p.y / cellSize)}`;
            let b = grid.get(key);
            if (!b) {
              b = [];
              grid.set(key, b);
            }
            b.push(i);
          }
          for (let i = 0; i < itemsArr.length; i++) {
            const pA = itemsArr[i]!.p;
            const cx = Math.floor(pA.x / cellSize);
            const cy = Math.floor(pA.y / cellSize);
            for (let ox = -1; ox <= 1; ox++) {
              for (let oy = -1; oy <= 1; oy++) {
                const bucket = grid.get(`${cx + ox}:${cy + oy}`);
                if (!bucket) continue;
                for (const j of bucket) {
                  if (j <= i) continue;
                  const pB = itemsArr[j]!.p;
                  const dx = pB.x - pA.x;
                  const dy = pB.y - pA.y;
                  const minGap = pA.r + pB.r + 18;
                  const dSq = dx * dx + dy * dy;
                  if (dSq < minGap * minGap) {
                    const dist = Math.sqrt(dSq) || 0.01;
                    const fix = ((minGap - dist) / dist) * 0.5;
                    pA.x -= dx * fix;
                    pA.y -= dy * fix;
                    pB.x += dx * fix;
                    pB.y += dy * fix;
                  }
                }
              }
            }
          }
        }

        const maxAllowed = targetRadius * 1.05;
        for (let i = 0; i < itemsArr.length; i++) {
          const p = itemsArr[i]!.p;
          const dist = Math.hypot(p.x, p.y);
          if (dist > maxAllowed) {
            p.x = (p.x / dist) * maxAllowed;
            p.y = (p.y / dist) * maxAllowed;
          }
        }
      }

      const bound = getCircleBounds([...localPos.values()], 22, 44);
      for (const [mid, p] of localPos) {
        localLeafOffsets.set(mid, { x: p.x - bound.x, y: p.y - bound.y });
      }
      nodeRadii.set(hid, bound.radius);
      return bound.radius;
    }

    // Internal node (layer or root)
    const packingItems = [...childItems];
    for (const n of leafNodes) {
      packingItems.push({ id: `leaf:${n.id}`, r: getLeanAtomicRadius(n) + 18 });
    }
    const siblingWeights = computeSiblingEdgeWeights(
      childItems.map((c) => c.id),
      leafNodes.map((n) => n.id),
    );
    const gap = getHierarchyGap(h.depth);

    if (childItems.length === 1 && leafNodes.length === 0) {
      const only = childItems[0]!;
      localChildOffsets.set(only.id, { x: 0, y: 0 });
      const tightR = only.r + getWrapperPadding(gap);
      nodeRadii.set(hid, tightR);
      return tightR;
    }

    const { packed, containerRadius } = packSiblingCircles(packingItems, siblingWeights, gap, hid);
    for (const p of packed) {
      if (p.id.startsWith("leaf:")) localLeafOffsets.set(p.id.slice(5), { x: p.x, y: p.y });
      else localChildOffsets.set(p.id, { x: p.x, y: p.y });
    }
    nodeRadii.set(hid, containerRadius);
    return containerRadius;
  };

  layoutBottomUp(rootId);

  const nodePositions: Record<string, Point2D> = {};
  const hierarchyBounds: Record<string, HierarchyBound> = {};
  let minX = Infinity;
  let maxX = -Infinity;
  let minY = Infinity;
  let maxY = -Infinity;

  const placeTopDown = (hid: string, wx: number, wy: number) => {
    const h = hierarchy[hid];
    if (!h) return;
    const radius = nodeRadii.get(hid) ?? 50;
    hierarchyBounds[hid] = { x: wx, y: wy, radius };

    if (hid !== rootId) {
      if (wx - radius < minX) minX = wx - radius;
      if (wx + radius > maxX) maxX = wx + radius;
      if (wy - radius < minY) minY = wy - radius;
      if (wy + radius > maxY) maxY = wy + radius;
    }
    for (const cid of h.childNodeIds) {
      const off = localChildOffsets.get(cid) ?? { x: 0, y: 0 };
      placeTopDown(cid, wx + off.x, wy + off.y);
    }
    for (const mid of h.leafNoteIds) {
      const off = localLeafOffsets.get(mid) ?? { x: 0, y: 0 };
      const px = wx + off.x;
      const py = wy + off.y;
      nodePositions[mid] = { x: px, y: py };
      if (hid === rootId) {
        const nr = getLeanAtomicRadius(nodeById.get(mid)!) + 24;
        if (px - nr < minX) minX = px - nr;
        if (px + nr > maxX) maxX = px + nr;
        if (py - nr < minY) minY = py - nr;
        if (py + nr > maxY) maxY = py + nr;
      }
    }
  };

  placeTopDown(rootId, width * 0.5, height * 0.5);

  return {
    rootId,
    hierarchy,
    nodes,
    nodeById,
    edges,
    nodePositions,
    hierarchyBounds,
    bounds: {
      minX: Number.isFinite(minX) ? minX : 0,
      maxX: Number.isFinite(maxX) ? maxX : width,
      minY: Number.isFinite(minY) ? minY : 0,
      maxY: Number.isFinite(maxY) ? maxY : height,
    },
  };
}

export function projectLeanAtlasCut(
  hierarchy: Record<string, LeanHierarchyNode>,
  expandedSet: ReadonlySet<string>,
  edges: readonly LeanAtlasEdge[],
  rootId: string,
  nodeById?: ReadonlyMap<string, LeanAtlasNode>,
): LeanAtlasCutResult {
  const visibleAtomicIds: string[] = [];
  const visibleSuperNodeIds: string[] = [];
  const atomicToFrontierId: Record<string, string> = {};

  const mapDescendants = (hid: string, frontierId: string) => {
    const h = hierarchy[hid];
    if (!h) return;
    for (const id of h.descendantIds) atomicToFrontierId[id] = frontierId;
  };

  const walk = (hid: string) => {
    const h = hierarchy[hid];
    if (!h) return;
    if (hid !== rootId && !expandedSet.has(hid)) {
      visibleSuperNodeIds.push(hid);
      mapDescendants(hid, hid);
      return;
    }
    for (const mid of h.leafNoteIds) {
      visibleAtomicIds.push(mid);
      atomicToFrontierId[mid] = mid;
    }
    for (const cid of h.childNodeIds) walk(cid);
  };

  walk(rootId);

  const visibleAtomicEdges: LeanAtlasEdge[] = [];
  const aggMap = new Map<string, { source: string; target: string; edgeCount: number; totalWeight: number; layerCounts: Record<ModuleLayer, number> }>();

  for (const e of edges) {
    const fs = atomicToFrontierId[e.from];
    const ft = atomicToFrontierId[e.to];
    if (!fs || !ft || fs === ft) continue;

    if (fs === e.from && ft === e.to) {
      visibleAtomicEdges.push(e);
    } else {
      const key = `${fs}=>${ft}`;
      let agg = aggMap.get(key);
      if (!agg) {
        agg = {
          source: fs,
          target: ft,
          edgeCount: 0,
          totalWeight: 0,
          layerCounts: { specs: 0, impl: 0, targets: 0, docs: 0 },
        };
        aggMap.set(key, agg);
      }
      agg.edgeCount += 1;
      agg.totalWeight += e.weight;
      // Resolve source layer accurately for both collapsed super-nodes and expanded atomic modules
      const srcH = hierarchy[fs];
      const layer: ModuleLayer =
        srcH && srcH.layer !== "all"
          ? srcH.layer
          : nodeById?.get(e.from)?.layer ?? "impl";
      agg.layerCounts[layer] += 1;
    }
  }

  const aggregatedEdges: LeanAggregatedEdge[] = [];
  for (const agg of aggMap.values()) {
    let dominantLayer: ModuleLayer = "impl";
    let best = -1;
    for (const l of LAYER_ORDER) {
      if (agg.layerCounts[l] > best) {
        best = agg.layerCounts[l];
        dominantLayer = l;
      }
    }
    aggregatedEdges.push({
      source: agg.source,
      target: agg.target,
      edgeCount: agg.edgeCount,
      totalWeight: agg.totalWeight,
      dominantLayer,
    });
  }

  return { visibleAtomicIds, visibleSuperNodeIds, atomicToFrontierId, visibleAtomicEdges, aggregatedEdges };
}

export function collectDirtyHierarchyIds(
  hierarchy: Record<string, LeanHierarchyNode>,
  atomicIds: Iterable<string>,
  nodeById: ReadonlyMap<string, LeanAtlasNode>,
): Set<string> {
  const dirty = new Set<string>();
  for (const id of atomicIds) {
    let hid: string | null | undefined = nodeById.get(id)?.hierarchyNodeId;
    while (hid && !dirty.has(hid)) {
      dirty.add(hid);
      hid = hierarchy[hid]?.parentId;
    }
  }
  return dirty;
}

export function recomputeDynamicLeanBounds(
  hierarchy: Record<string, LeanHierarchyNode>,
  rootId: string,
  nodeById: ReadonlyMap<string, LeanAtlasNode>,
  getAtomicPos: (id: string) => Point2D | undefined,
  baseBounds: Record<string, HierarchyBound>,
  dirtyIds: ReadonlySet<string>,
): Record<string, HierarchyBound> {
  const out = { ...baseBounds };
  if (dirtyIds.size === 0 || !hierarchy[rootId]) return out;

  const visit = (hid: string) => {
    const h = hierarchy[hid];
    if (!h || !dirtyIds.has(hid)) return;
    const childBounds: HierarchyBound[] = [];
    for (const cid of h.childNodeIds) {
      visit(cid);
      if (out[cid]) childBounds.push(out[cid]!);
    }
    const leaves: LayoutCircle[] = [];
    for (const mid of h.leafNoteIds) {
      const n = nodeById.get(mid);
      const pos = getAtomicPos(mid);
      if (n && pos) leaves.push({ x: pos.x, y: pos.y, r: getLeanAtomicRadius(n) });
    }
    if (childBounds.length === 0) {
      if (leaves.length > 0) out[hid] = getCircleBounds(leaves, 22, 44);
      return;
    }
    const gap = getHierarchyGap(h.depth);
    if (childBounds.length === 1 && leaves.length === 0) {
      const only = childBounds[0]!;
      out[hid] = { ...only, radius: only.radius + getWrapperPadding(gap) };
      return;
    }
    const circles: LayoutCircle[] = [
      ...childBounds.map(({ x, y, radius }) => ({ x, y, r: radius })),
      ...leaves.map(({ x, y, r }) => ({ x, y, r: r + 18 })),
    ];
    out[hid] = getCircleBounds(circles, gap * 1.1);
  };

  visit(rootId);
  return out;
}

export function resolveLeanHierarchyCollisions(
  hierarchy: Record<string, LeanHierarchyNode>,
  rootId: string,
  activeHierarchyId: string,
  nodeById: ReadonlyMap<string, LeanAtlasNode>,
  getAtomicPos: (id: string) => Point2D | undefined,
  baseBounds: Record<string, HierarchyBound>,
): LeanHierarchyCollisionResult {
  const outBounds = { ...baseBounds };
  const displacedAtomics = new Map<string, Point2D>();
  if (activeHierarchyId === rootId || !hierarchy[activeHierarchyId]) {
    return { hierarchyBounds: outBounds, displacedAtomics };
  }

  const getCurrentPos = (id: string) => displacedAtomics.get(id) ?? getAtomicPos(id);
  const translateBounds = (hid: string, dx: number, dy: number) => {
    const b = outBounds[hid];
    if (b) outBounds[hid] = { x: b.x + dx, y: b.y + dy, radius: b.radius };
    for (const cid of hierarchy[hid]?.childNodeIds ?? []) translateBounds(cid, dx, dy);
  };

  type Item = PackedCircle & { kind: "hierarchy" | "leaf"; origX: number; origY: number };
  const eps = 1e-4;
  let pinnedChildId = activeHierarchyId;
  let parentId = hierarchy[pinnedChildId]!.parentId;

  while (parentId && hierarchy[parentId]) {
    const parent = hierarchy[parentId]!;
    const gap = getHierarchyGap(parent.depth);
    const items: Item[] = [];
    for (const cid of parent.childNodeIds) {
      const b = outBounds[cid];
      if (b) items.push({ kind: "hierarchy", id: cid, x: b.x, y: b.y, r: b.radius, origX: b.x, origY: b.y });
    }
    const childCount = items.length;
    const pinned = items.find((it) => it.id === pinnedChildId);
    for (const mid of parent.leafNoteIds) {
      const n = nodeById.get(mid);
      const p = getCurrentPos(mid);
      if (n && p) {
        items.push({ kind: "leaf", id: mid, x: p.x, y: p.y, r: getLeanAtomicRadius(n) + 18, origX: p.x, origY: p.y });
      }
    }

    for (let pass = 0; pass < 16 && items.length > 1; pass++) {
      let moved = false;
      for (let i = 0; i < items.length - 1; i++) {
        const a = items[i]!;
        for (let j = i + 1; j < items.length; j++) {
          const b = items[j]!;
          const dx = b.x - a.x;
          const dy = b.y - a.y;
          const dist = Math.hypot(dx, dy);
          const overlap = a.r + b.r + gap - dist;
          if (overlap <= eps) continue;

          let ux: number;
          let uy: number;
          if (dist < eps) {
            const ang = hashStr(a.id < b.id ? b.id : a.id);
            const dir = a.id <= b.id ? 1 : -1;
            ux = Math.cos(ang) * dir;
            uy = Math.sin(ang) * dir;
          } else {
            ux = dx / dist;
            uy = dy / dist;
          }
          const aShare = a === pinned ? 0 : b === pinned ? 1 : 0.5;
          const aShift = overlap * aShare;
          const bShift = overlap - aShift;
          a.x -= ux * aShift;
          a.y -= uy * aShift;
          b.x += ux * bShift;
          b.y += uy * bShift;
          moved = true;
        }
      }
      if (!moved) break;
    }

    for (const it of items) {
      const dx = it.x - it.origX;
      const dy = it.y - it.origY;
      if (Math.hypot(dx, dy) <= eps) continue;
      if (it.kind === "leaf") {
        displacedAtomics.set(it.id, { x: it.x, y: it.y });
        continue;
      }
      translateBounds(it.id, dx, dy);
      for (const mid of hierarchy[it.id]?.descendantIds ?? []) {
        const p = getCurrentPos(mid);
        if (p) displacedAtomics.set(mid, { x: p.x + dx, y: p.y + dy });
      }
    }

    if (childCount === 1 && items.length === 1) {
      const only = items[0]!;
      outBounds[parentId] = { x: only.x, y: only.y, radius: only.r + getWrapperPadding(gap) };
    } else if (childCount > 0) {
      outBounds[parentId] = getCircleBounds(items, gap * 1.1);
    } else if (items.length > 0) {
      outBounds[parentId] = getCircleBounds(
        items.map(({ x, y, r }) => ({ x, y, r: r - 18 })),
        22,
        44,
      );
    }

    if (parentId === rootId) break;
    pinnedChildId = parentId;
    parentId = parent.parentId;
  }

  return { hierarchyBounds: outBounds, displacedAtomics };
}
