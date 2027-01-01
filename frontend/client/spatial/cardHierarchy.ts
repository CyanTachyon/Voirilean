import type { ProgressNode } from "../schema";

export function hashStr(s: string): number {
  let h = 2166136261 >>> 0;
  for (let i = 0; i < s.length; i++) {
    h ^= s.charCodeAt(i);
    h = Math.imul(h, 16777619) >>> 0;
  }
  return h >>> 0;
}

export const SYNTHETIC_TERMINAL_ID = "__NASCENT_TERMINAL__";

export function isDebrisNode(n: ProgressNode): boolean {
  return n.status === "canceled" || (n.status === "error" && Boolean(n.splitRolledBack));
}

export interface CardHierarchyMoon {
  node: ProgressNode;
  baseR: number;
}

export interface CardHierarchyPlanet extends CardHierarchyMoon {
  subtreeCompleted: number;
  moons: CardHierarchyMoon[];
}

export interface CardHierarchyStar extends CardHierarchyMoon {
  armIdx: number;
  hop: number;
  isCrystal: boolean;
  isSupergiant: boolean;
  subtreeSize: number;
  subtreeCompleted: number;
  planetKids: CardHierarchyPlanet[];
}

export interface CardHierarchyResult {
  liveCount: number;
  completedCount: number;
  centerId: string;
  activeTerminal: ProgressNode | undefined;
  genesis: ProgressNode | undefined;
  byId: Map<string, ProgressNode>;
  childrenByParent: Map<string, ProgressNode[]>;
  liveParentOf: Map<string, string>;
  liveStars: CardHierarchyStar[];
  genesisHubs: CardHierarchyStar[];
}

export function buildCardHierarchy(
  nodes: ProgressNode[],
  edges: { source: string; target: string }[],
): CardHierarchyResult {
  const byId = new Map(nodes.map(n => [n.id, n]));
  const activeTerminal = nodes.find(
    n => n.cardKind === "TERMINAL" && n.status !== "canceled" && n.status !== "error",
  );
  const genesis = nodes.find(n => n.cardKind === "GENESIS");

  const centerId = activeTerminal ? activeTerminal.id : SYNTHETIC_TERMINAL_ID;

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
  let liveCount = 0, completedCount = 0;
  for (const n of nodes) {
    if (isDebrisNode(n)) continue;
    liveCount++;
    if (n.status === "completed") completedCount++;
    if (n.id === centerId || n.id === genesis?.id) continue;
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

  // Cosmos sends every path entering a cycle to the centre, including its incoming tails.
  const cyclic = new Set<string>();
  const visited = new Set<string>();
  for (const id of rawParent.keys()) {
    const path = new Set<string>();
    let cur: string | undefined = id;
    while (cur && rawParent.has(cur) && !visited.has(cur)) {
      path.add(cur);
      visited.add(cur);
      cur = rawParent.get(cur);
    }
    if (cur && (path.has(cur) || cyclic.has(cur))) {
      for (const member of path) cyclic.add(member);
    }
  }
  const liveParentOf = new Map<string, string>();
  const childrenByParent = new Map<string, ProgressNode[]>();
  for (const [id, parent] of rawParent) {
    const p = cyclic.has(id) ? centerId : parent;
    liveParentOf.set(id, p);
    const list = childrenByParent.get(p) || [];
    list.push(byId.get(id)!);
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

  type Counts = Pick<CardHierarchyStar, "subtreeSize" | "subtreeCompleted">;
  const countMemo = new Map<string, Counts>();
  const subtreeCounts = (node: ProgressNode): Counts => {
    const cached = countMemo.get(node.id);
    if (cached) return cached;
    const counts = { subtreeSize: 1, subtreeCompleted: Number(node.status === "completed") };
    for (const child of childrenByParent.get(node.id) ?? []) {
      const sub = subtreeCounts(child);
      counts.subtreeSize += sub.subtreeSize;
      counts.subtreeCompleted += sub.subtreeCompleted;
    }
    countMemo.set(node.id, counts);
    return counts;
  };

  const sortedChildren = (id: string) => sortKids([...(childrenByParent.get(id) ?? [])]);
  function expand(root: string, isGenesis: boolean) {
    const direct = sortedChildren(root);
    const stars: CardHierarchyStar[] = [];
    function promote(node: ProgressNode, armIdx: number, hop: number) {
      stars.push({
        node, armIdx, hop, isCrystal: isGenesis || node.cardKind === "SPEC",
        ...subtreeCounts(node), isSupergiant: false, baseR: 0, planetKids: [],
      });
    }
    direct.forEach((node, i) => promote(node, isGenesis ? 0 : i, 0));
    // Appended hubs are visited breadth-first, also preserving the GENESIS constellation order.
    for (const star of stars) {
      const kids = sortedChildren(star.node.id);
      let promotedIdx = 0;
      for (const node of kids) {
        const nonSpec = !star.isCrystal && node.cardKind !== "SPEC";
        const height = nonSpec ? liveSubtreeHeight(node.id) : allSubtreeHeight(node.id);
        const count = nonSpec ? getLiveNonSpecKids(node.id).length : childrenByParent.get(node.id)?.length ?? 0;
        if (height >= 2 || (height === 1 && (count >= 3 || kids.length >= 5))) {
          const arm = !isGenesis && star.hop <= 1 ? (star.armIdx + promotedIdx++) % direct.length : star.armIdx;
          promote(node, arm, star.hop + 1);
        } else {
          star.planetKids.push({ node, baseR: 0, subtreeCompleted: Number(node.status === "completed"), moons: [] });
        }
      }
    }
    return stars;
  }

  const liveStars = expand(centerId, false).sort(
    (a, b) => a.hop - b.hop || b.node.priority - a.node.priority || a.node.id.localeCompare(b.node.id),
  );

  // Identify Supergiant Beacon Stars (top primary chapters + top major deep hubs, capped at 12)
  const supergiantSet = new Set<string>();
  const primaryNonCrystal = liveStars
    .filter(s => s.hop === 0 && !s.isCrystal)
    .sort((a, b) => b.subtreeSize - a.subtreeSize || b.node.priority - a.node.priority || a.node.id.localeCompare(b.node.id));
  const primarySuperLimit = Math.min(6, Math.max(3, Math.ceil((childrenByParent.get(centerId)?.length ?? 0) * 0.55)));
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

  const genesisHubs = genesis ? expand(genesis.id, true) : [];
  for (const s of liveStars) {
    const h = hashStr(s.node.id);
    s.isSupergiant = !s.isCrystal && supergiantSet.has(s.node.id);
    s.baseR = s.isCrystal
      ? 1.05 + Math.min(0.65, Math.log10(Math.max(1, s.subtreeSize)) * 0.40) + (h % 9) * 0.03
      : s.isSupergiant
        ? 5.4 + Math.min(2.2, Math.log10(Math.max(10, s.subtreeSize)) * 0.9)
        : s.hop <= 2 || s.subtreeSize >= 18
          ? 3.3 + (h % 8) * 0.09
          : 2.05 + (h % 7) * 0.07;
  }
  for (const hub of genesisHubs) {
    hub.baseR = 0.88 + Math.min(0.55, Math.log10(Math.max(1, hub.subtreeSize)) * 0.35)
      + (hashStr(hub.node.id) % 7) * 0.03;
  }

  for (const star of [...liveStars, ...genesisHubs]) {
    for (const planet of star.planetKids) {
      const h = hashStr(planet.node.id);
      planet.baseR = star.isCrystal
        ? Math.max(0.08, star.baseR * (0.18 + (h % 6) * 0.008))
        : star.baseR * (0.072 + (h % 8) * 0.005);
      // Flatten remaining descendants in sibling-sorted BFS order without changing liveParentOf.
      const queue = sortedChildren(planet.node.id);
      for (const node of queue) {
        const baseR = Math.max(0.025, planet.baseR * (0.20 + (hashStr(node.id) % 5) * 0.014));
        planet.moons.push({ node, baseR });
        if (node.status === "completed") planet.subtreeCompleted++;
        for (const child of sortedChildren(node.id)) queue.push(child);
      }
    }
  }
  return { centerId, activeTerminal, genesis, byId, childrenByParent, liveParentOf, liveStars, genesisHubs,
    liveCount, completedCount };
}
