import { statusToShaderCode } from "../cosmos/cosmosLayout";
import { buildCardHierarchy, hashStr, isDebrisNode, type CardHierarchyMoon, type CardHierarchyStar } from "../spatial/cardHierarchy";
import type { GlobalPulseResponse, ProgressNode, ProjectSummary, Snapshot } from "../schema";
import type { SpatialScope } from "../spatial/SpatialSceneAdapter";
import type { UniverseCardGraph } from "../useSnapshot";

export interface XZ { x: number; z: number }
export interface TopoRidge extends XZ {
  angle: number;
  length: number;
  width: number;
  height: number;
  fullHeight: number;
  maturity: number;
  isMilestone: boolean;
  isSubPeak: boolean;
  scaleFactor: number;
  macroVisible: boolean;
}
export interface TopoKnoll extends XZ {
  id: string;
  radius: number;
  height: number;
  completion: number;
  tier: 2;
  parentId: string;
  tier1Id: string;
  node: ProgressNode;
}
export interface TopoCardSite extends XZ {
  id: string;
  node: ProgressNode;
  tier: 0 | 1 | 2 | 3;
  parentId: string | null;
  tier1Id: string | null;
  tier2Id: string | null;
  weight: number;
  facetRadius: number;
  knollHeight: number;
  knollRadius: number;
  statusCode: number;
}
export interface TopoFocusBox { cx: number; cz: number; size: number }
export interface TopoLandmark extends XZ {
  node: ProgressNode;
  subtreeSize: number;
}
export interface TopoPin extends TopoLandmark { type: "active" | "blocked" }
export interface TopoSpecMark extends TopoLandmark { type: "spec" }
export interface TopoMilestoneSite extends XZ {
  id: string;
  node: ProgressNode;
  completed: boolean;
  active: boolean;
  blocked: boolean;
  completion: number;
  hoverHeight: number;
}
export interface TopoStreamRoute {
  trunk: boolean;
  points: [XZ, XZ, XZ, XZ];
}
export interface TopoBrook { source: XZ; target: XZ; seed: number }
export interface TopoProjectLayout {
  project: ProjectSummary;
  slot: number;
  mass: number;
  basinRadius: number;
  centre: XZ;
  summit: XZ;
  completion: number;
  summitFullHeight: number;
  summitMaturity: number;
  summitCrownRadius: number;
  entry: XZ;
  terminalNode?: ProgressNode;
  terminalHoverHeight: number;
  milestones: TopoMilestoneSite[];
  terminalState: "missing" | "pending" | "completed";
  activeWeight: number;
  ridges: TopoRidge[];
  knolls: TopoKnoll[];
  cards: TopoCardSite[];
  focusBox: TopoFocusBox;
  activePoints: (XZ & { weight: number })[];
  landmarks: TopoLandmark[];
  pins: TopoPin[];
  specs: TopoSpecMark[];
  routes: TopoStreamRoute[];
  brooks: TopoBrook[];
  crossDeps: Snapshot["edges"];
  cardSites: Map<string, XZ>;
}
export interface TopoLayoutResult { projects: TopoProjectLayout[]; terrainSize: number }

const length = (p: XZ) => Math.hypot(p.x, p.z);
const distance = (a: XZ, b: XZ) => Math.hypot(a.x - b.x, a.z - b.z);
const offset = (p: XZ, x: number, z: number) => ({ x: p.x + x, z: p.z + z });
const clamp = (n: number, lo: number, hi: number) => Math.min(hi, Math.max(lo, n));
const lerp = (a: number, b: number, t: number) => a + (b - a) * t;

function place(slot: number, count: number, basinRadius: number, previous: { centre: XZ; basinRadius: number }[], portrait: boolean): XZ {
  if (portrait && count <= 4) {
    const seats = count === 1 ? [[0, -2.6]]
      : count === 2 ? [[-1.65, -4.4], [1.75, 4.2]]
      : count === 3 ? [[-1.85, -5.6], [1.95, -0.8], [-1.35, 5.2]]
      : [[-2.15, -5.9], [2.25, -2.6], [-2.05, 3], [2.15, 6.1]];
    return { x: seats[slot][0], z: seats[slot][1] };
  }
  if (!portrait && slot < 4) {
    const seats = count === 1 ? [[0, -3.5]]
      : count === 2 ? [[-4.7, -2.2], [4.8, -1.7]]
      : count === 3 ? [[-4.95, -2.25], [5, -2.1], [3.6, 4.9]]
      : [[-4.95, -2.15], [5.05, -2.55], [4.9, 5.75], [-4.35, 5.7]];
    // Fixed landscape seats bypass the exclusion disks. Give them the same extra clearance.
    const scale = (count === 1 ? 1 : 1.28 / 1.18) * (1 + 0.055 * clamp(count - 4, 0, 8));
    return { x: seats[slot][0] * scale, z: seats[slot][1] * scale };
  }

  const ring = Math.floor((slot - 4) / 6);
  const angle = portrait ? Math.PI : [0.04, -1.39, 1.41, -0.74, 0.78, Math.PI][(slot - 4) % 6] + 0.29 * ring;
  const x = Math.sin(angle), z = -Math.cos(angle);
  const column = portrait ? (slot % 2 ? 2.25 : -2.25) : 0;
  let radius = portrait ? (slot - (count - 1) / 2) * 3.6 : 8.4 + ring * 4.5;
  // Exit each overlapping exclusion disk along the bearing or portrait column.
  for (;;) {
    const before = radius;
    for (const other of previous) {
      const cx = other.centre.x - column, cz = other.centre.z;
      const gap = (other.basinRadius + basinRadius) * 1.28;
      if (Math.hypot(x * radius - cx, z * radius - cz) < gap) {
        radius = x * cx + z * cz + Math.sqrt(Math.max(0, gap ** 2 - (x * cz - z * cx) ** 2)) + 0.001;
      }
    }
    if (before === radius) return { x: column + x * radius, z: z * radius };
  }
}

function valleyMouth(centre: XZ, basinRadius: number, ridges: TopoRidge[], basins: { centre: XZ; basinRadius: number }[],
  overlapsPeak: (p: XZ) => boolean) {
  const radius = length(centre);
  const reach = clamp(radius - 1.15, basinRadius * 0.91, basinRadius * (basins.length === 1 ? 1 : 1.42));
  const inward = Math.atan2(-centre.z, -centre.x);
  let best = offset(centre, -reach * Math.cos(inward), -reach * Math.sin(inward));
  let cost = Infinity;
  // Search symmetrically from the spring-facing toe, including later basins.
  for (let i = 0; i <= 180; i++) {
    const angle = inward + (i % 2 ? -1 : 1) * Math.ceil(i / 2) * Math.PI / 90;
    const p = offset(centre, reach * Math.cos(angle), reach * Math.sin(angle));
    if (length(p) < 1.15 || overlapsPeak(p) ||
      basins.some(b => b.centre !== centre && distance(p, b.centre) < b.basinRadius * 1.12)) continue;
    // Prefer a shallow pass over the flank of a subsidiary peak.
    let score = 0.28 * Math.abs(angle - inward);
    for (const ridge of ridges) {
      const dx = p.x - ridge.x, dz = p.z - ridge.z;
      const c = Math.cos(ridge.angle), s = Math.sin(ridge.angle);
      const d = Math.hypot((dx * c + dz * s) / ridge.length, (dz * c - dx * s) / ridge.width);
      score += ridge.fullHeight * Math.exp(-1.38 * d ** 1.38);
    }
    if (score < cost) {
      cost = score;
      best = p;
    }
    if (score < 0.18) break;
  }
  return best;
}

// Project the ridge footprints and crest heights onto the orthographic camera axes.
export function focusView(centre: XZ, ridges: TopoRidge[], sites: XZ[], aspect = 16 / 9,
  measure?: (yaw: number) => { left: number; right: number; low: number; high: number }) {
  const single = centre.x === 0 && centre.z >= -3.5;
  const rear = centre.z < 0 && aspect >= 1.16;
  const azimuth = single ? (aspect < 1.16 ? Math.PI / 2 : 0)
    : rear ? clamp(Math.atan2(-centre.x, -centre.z), -0.94, 0.94)
    : clamp(Math.atan2(-centre.z * Math.sign(centre.x), Math.abs(centre.x)), -0.62, 0.62);
  const s = Math.sin(azimuth), c = Math.cos(azimuth);
  const elevation = Math.atan2(9.8, 16.4);
  const sin = Math.sin(elevation), cos = Math.cos(elevation);
  let left = Infinity, right = -Infinity, low = Infinity, high = -Infinity;
  function include(p: XZ, y: number, width = 0, depth = 0) {
    const u = p.x * c - p.z * s, v = y * cos - (p.x * s + p.z * c) * sin;
    left = Math.min(left, u - width);
    right = Math.max(right, u + width);
    low = Math.min(low, v - depth * sin);
    high = Math.max(high, v + depth * sin);
  }
  for (const ridge of ridges) {
    const a = ridge.angle + azimuth;
    const w = Math.hypot(ridge.length * Math.cos(a), ridge.width * Math.sin(a));
    const d = Math.hypot(ridge.width * Math.cos(a), ridge.length * Math.sin(a));
    include(ridge, 0, w * 1.38, d * 1.38);
    include(ridge, ridge.fullHeight + (ridge === ridges[1] ? 1.05 : 0.88)
      + (ridge === ridges[0] ? 0 : ridges[0].fullHeight * 0.75));
  }
  for (const p of sites) include(p, 0.15);
  if (measure) ({ left, right, low, high } = measure(azimuth));
  const span = Math.max((right - left) / (aspect * 0.72), (high - low) / 0.60);
  const u = (left + right) / 2;
  const v = clamp((low + high) * 0.5 - span * 0.065, high - span * 0.34, low + span * 0.27);
  // Separate the isolated range from the world spring without shifting its screen bounds.
  const clearance = Math.max(0, 0.55 * span - Math.max(Math.abs(u) / aspect, Math.abs(v)));
  const shiftU = Math.abs(u) / aspect > Math.abs(v) ? Math.sign(u) * clearance * aspect : 0;
  const shiftV = shiftU ? 0 : (Math.sign(v) || 1) * clearance;
  const shiftX = shiftU * c - shiftV * s / sin, shiftZ = -shiftU * s - shiftV * c / sin;
  const aimY = ridges[0].fullHeight * 0.78;
  const depth = (aimY * cos - v) / sin;
  return { aimX: u * c + depth * s + shiftX, aimY, aimZ: depth * c - u * s + shiftZ, span, azimuth, shiftX, shiftZ };
}

const goldenAngle = Math.PI * (3 - Math.sqrt(5));
const polar = (p: XZ, angle: number, r: number) => offset(p, r * Math.cos(angle), r * Math.sin(angle));

// Index discs in each cell their bounds touch. Wide relief can blend between branches,
// but the facets themselves must stay disjoint across all tiers.
function discGrid() {
  const cells = new Map<number, (XZ & { radius: number })[]>();
  function visit(p: XZ, radius: number, insert: boolean) {
    const disc = insert ? { x: p.x, z: p.z, radius } : null;
    const right = Math.floor((p.x + radius) * 6), bottom = Math.floor((p.z + radius) * 6);
    for (let x = Math.floor((p.x - radius) * 6); x <= right; x++) {
      for (let z = Math.floor((p.z - radius) * 6); z <= bottom; z++) {
        const key = x * 65536 + z;
        const cell = cells.get(key);
        if (disc) {
          if (cell) cell.push(disc);
          else cells.set(key, [disc]);
        } else if (cell) {
          for (const q of cell) {
            if ((q.x - p.x) ** 2 + (q.z - p.z) ** 2 < (radius + q.radius) ** 2) return true;
          }
        }
      }
    }
    return false;
  }
  return {
    add: (p: XZ, radius: number) => visit(p, radius, true),
    overlaps: (p: XZ, radius: number) => visit(p, radius, false),
  };
}

function focusBox(ridges: TopoRidge[], knolls: TopoKnoll[], cards: TopoCardSite[], entry: XZ, summit: XZ): TopoFocusBox {
  let left = Infinity, right = -Infinity, top = Infinity, bottom = -Infinity;
  function include(p: XZ, rx = 0, rz = rx) {
    left = Math.min(left, p.x - rx);
    right = Math.max(right, p.x + rx);
    top = Math.min(top, p.z - rz);
    bottom = Math.max(bottom, p.z + rz);
  }
  for (const r of ridges) {
    const c = Math.cos(r.angle), s = Math.sin(r.angle);
    include(r, Math.hypot(r.length * c, r.width * s), Math.hypot(r.length * s, r.width * c));
  }
  for (const k of knolls) include(k, k.radius);
  for (const p of cards) include(p, Math.max(p.facetRadius, p.knollRadius));
  include(entry);
  include(summit);
  const maxSpan = Math.max(right - left, bottom - top);
  return { cx: (left + right) / 2, cz: (top + bottom) / 2, size: clamp(maxSpan * 1.48, 8.2, 26) };
}

export function buildTopographyLayout(
  projects: ProjectSummary[], universeGraphs: Record<string, UniverseCardGraph>, snapshot: Snapshot | null,
  pulse: GlobalPulseResponse | null, activeProjectId: string, scope: SpatialScope, portrait = false, valleyDepth = 1,
): TopoLayoutResult {
  const inputs = projects.map(project => {
    const graph = universeGraphs[project.id] ?? (snapshot?.project.id === project.id ? snapshot : undefined);
    return { project, graph, size: Math.max(project.totalCards, graph?.nodes.length ?? 0) };
  }).sort((a, b) => b.size - a.size || a.project.id.localeCompare(b.project.id));
  const pulses = new Map(pulse?.projects.map(p => [p.projectId, p]));
  const horizontal = portrait ? 0.84 : 1;
  const basins: { centre: XZ; basinRadius: number; mass: number }[] = [];
  for (const [slot, { project }] of inputs.entries()) {
    const mass = clamp(Math.cbrt(project.totalCards / 280), 0.36, 1.38);
    const basinRadius = (1.15 + 1.12 * mass) * horizontal;
    const centre = place(slot, inputs.length, basinRadius, basins, portrait);
    basins.push({ centre, basinRadius, mass });
  }
  // Stretch the intervals between seats, keeping each ridge and survey circle in world units.
  for (const basin of basins) basin.centre.z *= valleyDepth;
  const result: TopoProjectLayout[] = [];
  let extent = 0, activeBudget = 24, blockedBudget = 12;

  for (const [slot, { project, graph }] of inputs.entries()) {
    const focused = scope === "project" && activeProjectId === project.id;
    const activity = pulses.get(project.id);
    const activeWeight = clamp(activity?.activeWeight ?? (project.activeSessions > 0 ? 0.45 : 0.14), 0.14, 1);
    const { mass, basinRadius, centre } = basins[slot];
    const { activeTerminal: terminal, genesis, liveStars, genesisHubs, liveParentOf, byId, liveCount, completedCount } =
      buildCardHierarchy(graph?.nodes ?? [], graph?.edges ?? []);
    const terminalState = !terminal ? "missing" : terminal.status === "completed" ? "completed" : "pending";
    const summit = offset(centre, -0.08 * mass, -0.10 * mass);
    const completion = liveCount ? clamp(completedCount / liveCount, 0, 1)
      : project.totalCards > 0 ? clamp(project.completedCards / project.totalCards, 0, 1) : 0;
    const easedProject = Math.pow(completion, 0.82);
    const baseFullHeight = 0.96 * mass;
    const baseHeight = baseFullHeight * lerp(0.42, 1, easedProject);
    const summitFullHeight = (terminal ? 0.68 : 0.36) + 1.56 * mass;
    const summitMaturity = clamp(easedProject * 0.86 + (terminalState === "completed" ? 0.14 : 0), 0, 1);
    const summitHeight = summitFullHeight * lerp(0.36, 1, summitMaturity);
    const terminalHoverHeight = 0.72 + 0.14 * mass;
    const summitCrownRadius = terminal ? 0.36 : 0.44;
    const ridges: TopoRidge[] = [
      { ...centre, angle: slot % 2 ? -0.22 : 0.12, length: (0.94 + 2.68 * mass) * horizontal,
        width: (0.66 + 1.80 * mass) * horizontal, height: baseHeight, fullHeight: baseFullHeight, maturity: easedProject,
        isMilestone: false, isSubPeak: false, scaleFactor: 1, macroVisible: true },
      { ...summit, angle: slot % 2 ? -0.32 : 0.44, length: (0.98 + 0.78 * mass) * horizontal,
        width: (0.82 + 0.70 * mass) * horizontal, height: summitHeight, fullHeight: summitFullHeight, maturity: summitMaturity,
        isMilestone: false, isSubPeak: false, scaleFactor: 1, macroVisible: true },
    ];
    const cards: TopoCardSite[] = [], knolls: TopoKnoll[] = [], landmarks: TopoLandmark[] = [];
    const cardSites = new Map<string, XZ>();
    const occupied = discGrid();
    const sizes = new Map<string, number>();
    const rootSize = (stars: CardHierarchyStar[]) =>
      stars.reduce((total, s) => total + (s.hop === 0 ? s.subtreeSize : 0), 1);
    function record(node: ProgressNode, point: XZ, tier: TopoCardSite["tier"], weight: number, facetRadius: number,
      tier1Id: string | null = null, tier2Id: string | null = null, knollHeight = 0, knollRadius = 0) {
      const { x, z } = point;
      const site = { id: node.id, node, x, z, tier, parentId: liveParentOf.get(node.id) ?? null, tier1Id, tier2Id,
        weight, facetRadius, knollHeight, knollRadius, statusCode: statusToShaderCode(node.status) };
      occupied.add(site, facetRadius);
      cards.push(site);
      cardSites.set(node.id, { x, z });
    }
    function mark(node: ProgressNode): TopoLandmark {
      return { node, ...cardSites.get(node.id)!, subtreeSize: sizes.get(node.id) ?? 1 };
    }
    if (terminal) {
      sizes.set(terminal.id, rootSize(liveStars));
      record(terminal, summit, 0, 1, 0.18);
      landmarks.push(mark(terminal));
    } else occupied.add(summit, 0.18);

    // Relax each new disc locally about its target, preserving already placed higher-priority anchors.
    function settle(target: XZ, radius: number, inside: (p: XZ) => boolean) {
      let point = target;
      for (let i = 1; i <= 512 && (!inside(point) || occupied.overlaps(point, radius)); i++) {
        const reach = radius * 0.88 * Math.sqrt(i);
        point = polar(target, i * goldenAngle, reach % (basinRadius * 2));
      }
      return point;
    }

    const shoulders: { star: CardHierarchyStar; point: XZ; width: number; height: number; root: XZ }[] = [];
    const peakRadius = Math.min(0.46 * horizontal, basinRadius * 0.66 / Math.sqrt(Math.max(1, liveStars.length)));
    const inner = 0.62, outer = 1.30, sweep = 1.95;
    for (const [i, star] of liveStars.entries()) {
      const { node, baseR, subtreeSize, isSupergiant } = star;
      const weight = 0.55 * baseR / 7.6 + 0.45 * Math.min(1, Math.log1p(subtreeSize) / Math.log(180));
      // Start at the two outer crests, then interleave chapters along both arms.
      const t = (0.97 + Math.floor(i / 2) * (1 - goldenAngle / (2 * Math.PI))) % 1;
      const theta = i % 2 * Math.PI + sweep * t - 2.22 + slot * 0.39 + (hashStr(node.id) % 19 - 9) * 0.014;
      const target = polar(summit, theta, basinRadius * (inner + (outer - inner) * t));
      const facet = peakRadius * (0.68 + 0.32 * weight);
      const point = settle(target, facet, p => {
        const d = distance(p, summit);
        return d >= inner * basinRadius && d <= outer * basinRadius;
      });
      const r = distance(point, summit) / basinRadius;
      const taper = 1 - 0.22 * (r - inner) / (outer - inner);
      const isMilestone = node.cardKind === "MILESTONE";
      const maturity = node.status === "completed" ? 1 : clamp(star.subtreeCompleted / Math.max(1, subtreeSize), 0, 1);
      const fullHeight = summitFullHeight * (isSupergiant ? 0.55 + 0.13 * weight * taper : 0.24 + 0.18 * weight ** 2 * taper);
      const grown = fullHeight * lerp(0.32, 1, Math.pow(maturity, 0.80));
      const height = Math.min(grown, summitHeight * (isSupergiant || isMilestone ? 0.84 : 0.68));
      // Follow the spiral tangent at the relaxed position, including the outward pitch.
      const angle = Math.atan2(point.z - summit.z, point.x - summit.x) + Math.atan2(r * sweep, outer - inner);
      // Keep even a single very wide fan inside the focus field at the minimum knoll radius.
      const width = Math.min(1.18 * (0.36 + 0.46 * weight), 12 / Math.sqrt(1 + star.planetKids.length)) * horizontal;
      ridges.push({ ...point, angle, length: 1.18 * (0.62 + 0.86 * weight) * horizontal, width, height,
        fullHeight, maturity, isMilestone, isSubPeak: true, scaleFactor: weight, macroVisible: false });
      record(node, point, 1, weight, facet, node.id);
      sizes.set(node.id, subtreeSize);
      shoulders.push({ star, point, width, height, root: summit });
    }
    const ranked = ridges.slice(2).sort((a, b) => b.fullHeight - a.fullHeight);
    const primary = new Set([...ranked.filter(r => r.isMilestone).slice(0, 8),
      ...ranked.filter(r => !r.isMilestone).slice(0, 4)]);
    for (const ridge of ranked) {
      if (primary.size >= 8) break;
      primary.add(ridge);
    }
    for (const ridge of primary) ridge.macroVisible = true;
    for (const [i, star] of liveStars.entries()) {
      if (ridges[i + 2].macroVisible) landmarks.push(mark(star.node));
    }

    const entry = valleyMouth(centre, basinRadius, ridges, basins, p => occupied.overlaps(p, 0.10));
    if (genesis && !isDebrisNode(genesis)) {
      sizes.set(genesis.id, rootSize(genesisHubs));
      record(genesis, entry, 0, 1, 0.10);
      landmarks.unshift(mark(genesis));
    }
    const inward = Math.atan2(centre.z - entry.z, centre.x - entry.x);
    for (const [i, star] of genesisHubs.entries()) {
      const weight = star.baseR / 1.61;
      const facet = Math.min(0.12, basinRadius * 0.18 / Math.sqrt(genesisHubs.length));
      const target = polar(entry, inward + 1.2 * Math.sin(i * goldenAngle), basinRadius * (0.32 + 0.36 * i / genesisHubs.length));
      const point = settle(target, facet, p => Math.max(distance(p, centre), distance(p, entry)) + facet <= basinRadius);
      record(star.node, point, 1, weight, facet, star.node.id);
      sizes.set(star.node.id, star.subtreeSize);
      shoulders.push({ star, point, width: 0.48 * horizontal, height: 0.36 * summitHeight, root: entry });
    }

    // Reserve every shoulder before filling the gaps with smaller leaf facets.
    const aprons: { knoll: TopoKnoll; angle: number; moons: CardHierarchyMoon[] }[] = [];
    for (const { star, point, width, height, root } of shoulders) {
      const siblings = discGrid();
      const downhill = Math.atan2(point.z - root.z, point.x - root.x);
      let cursor = 0;
      for (const planet of star.planetKids) {
        const { node, baseR, moons } = planet;
        const weight = clamp(0.65 * baseR / 0.82 + 0.35 * moons.length / (moons.length + 2), 0, 1);
        const radius = clamp(width * (0.32 + 0.18 * weight), 0.20, 0.56);
        const completion = planet.subtreeCompleted / (1 + moons.length);
        const rise = clamp(height * (0.07 + 0.08 * weight) * lerp(0.35, 1, completion), 0.015, 0.20);
        const facet = 0.36 * Math.min(radius, peakRadius);
        let shoulder: XZ;
        // Advance a single golden-angle sequence per fan, never rescanning occupied inner rings.
        for (;;) {
          const angle = downhill + ((cursor * goldenAngle + Math.PI) % (2 * Math.PI) - Math.PI) * 0.42;
          const reach = width * 0.54 + facet * Math.sqrt(cursor++) * 1.02;
          shoulder = polar(point, angle, reach);
          if (!siblings.overlaps(shoulder, radius) && !occupied.overlaps(shoulder, facet)) break;
        }
        siblings.add(shoulder, radius);
        const knoll: TopoKnoll = { ...shoulder, id: node.id, node, tier: 2, parentId: star.node.id, tier1Id: star.node.id,
          radius, height: rise, completion };
        knolls.push(knoll);
        record(node, shoulder, 2, weight, facet, star.node.id, node.id, rise, radius);
        sizes.set(node.id, 1 + moons.length);
        if (moons.length) aprons.push({ knoll, angle: Math.atan2(shoulder.z - point.z, shoulder.x - point.x), moons });
      }
    }
    for (const { knoll, angle, moons } of aprons) {
      const dx = Math.cos(angle), dz = Math.sin(angle);
      for (const [j, moon] of moons.entries()) {
        const strength = Math.min(1, moon.baseR / 0.21);
        const target = polar(knoll, angle + 1.4 * Math.sin(j * goldenAngle), knoll.radius * 0.72 + 0.048 * Math.sqrt(j));
        const leaf = settle(target, 0.036, p => (p.x - knoll.x) * dx + (p.z - knoll.z) * dz > 0);
        const rise = Math.min(0.036, 0.012 + 0.024 * strength) * (moon.node.status === "completed" ? 1 : 0.35);
        record(moon.node, leaf, 3, strength, 0.036, knoll.tier1Id, knoll.id, rise, 0.06 + 0.04 * strength);
      }
    }

    const nodes = cards.map(c => c.node);
    const edges = graph?.edges ?? [];
    const pins: TopoPin[] = [], specs: TopoSpecMark[] = [];
    const frontier = new Map(activity?.frontierCards.map((n, i) => [n.code, i]));
    const hot = new Set(nodes.filter(n => n.status === "active" || (n.status === "ready" && frontier.has(n.id))).map(n => n.id));
    const adjacent = new Set<string>();
    for (const { source, target } of edges) {
      if (hot.has(source)) adjacent.add(target);
      if (hot.has(target)) adjacent.add(source);
    }
    const active = nodes.filter(n => n.status === "active")
      .sort((a, b) => b.priority - a.priority || a.id.localeCompare(b.id));
    const ready = nodes.filter(n => n.status === "ready" && frontier.has(n.id))
      .sort((a, b) => frontier.get(a.id)! - frontier.get(b.id)!);
    const activePoints = [...active, ...ready].slice(0, 12).map(n => ({
      ...cardSites.get(n.id)!, weight: n.status === "active" ? 1 : 0.6,
    }));
    const review = nodes.filter(n => n.status === "needs_human_review");
    const blocked = [...nodes.filter(n => n.status === "error"), ...review,
      ...nodes.filter(n => n.status === "blocked" && adjacent.has(n.id))];
    const amber = [...active, ...ready.slice(0, active.length ? 0 : 2),
      ...nodes.filter(n => n.status === "pending_approval"), ...review];
    const marked = new Set<string>();
    const milestones: TopoMilestoneSite[] = [];
    for (const [i, { node }] of liveStars.entries()) {
      const ridge = ridges[i + 2];
      if (!ridge.isMilestone) continue;
      const isBlocked = blocked.includes(node);
      milestones.push({ id: node.id, node, x: ridge.x, z: ridge.z, completed: node.status === "completed",
        active: !isBlocked && amber.includes(node), blocked: isBlocked, completion: ridge.maturity,
        hoverHeight: 0.085 + 0.025 * ridge.scaleFactor });
      marked.add(node.id);
    }
    function addPins(candidates: ProgressNode[], type: TopoPin["type"], limit: number) {
      let used = 0;
      for (const n of candidates) {
        if (used >= limit) break;
        if (marked.has(n.id)) continue;
        pins.push({ ...mark(n), type });
        marked.add(n.id);
        used++;
      }
      return used;
    }
    const rustCount = addPins(blocked, "blocked", focused ? 5 : Math.min(3, blockedBudget));
    const amberCount = addPins(amber, "active", focused ? 8 : Math.min(5, activeBudget));
    if (!focused) {
      blockedBudget -= rustCount;
      activeBudget -= amberCount;
    }
    for (const n of nodes) {
      if (specs.length === 5) break;
      if (n.cardKind !== "SPEC" || marked.has(n.id)) continue;
      specs.push({ ...mark(n), type: "spec" });
    }
    const crossDeps = edges.filter(e => e.source !== e.target && liveParentOf.get(e.target) !== e.source &&
      cardSites.has(e.source) && cardSites.has(e.target));
    const targets = [...pins.filter(p => p.type === "active"), ...milestones.filter(m => m.active && !m.completed)];
    const upstream = new Map(targets.map(t => [t.node.id, new Set<string>()]));
    for (const { source, target } of edges) {
      if (source !== target && cardSites.has(source)) upstream.get(target)?.add(source);
    }
    const brooks: TopoBrook[] = [], secondary: TopoBrook[] = [];
    for (const [id, sources] of upstream) {
      const target = cardSites.get(id)!;
      const candidates = [...sources].map(source => ({
        source, dist: distance(cardSites.get(source)!, target), completed: byId.get(source)!.status === "completed",
      })).filter(c => c.dist >= 0.20 && c.dist <= 3.8)
        .sort((a, b) => Number(b.completed) - Number(a.completed) || a.dist - b.dist);
      const selected = candidates.slice(0, 2).map(c => c.source);
      if (!selected.length) {
        const parent = liveParentOf.get(id);
        if (parent && cardSites.has(parent) && distance(cardSites.get(parent)!, target) >= 0.20) selected.push(parent);
      }
      // Give each target its first tributary before spending the remaining budget.
      for (const [i, source] of selected.entries()) {
        (i ? secondary : brooks).push({ source: cardSites.get(source)!, target, seed: hashStr(source + "\0" + id) / 2 ** 32 });
      }
      if (brooks.length === 8) break;
    }
    brooks.push(...secondary.slice(0, 8 - brooks.length));
    const r = length(entry);
    const x = r > 1e-4 ? entry.x / r : 0;
    const z = r > 1e-4 ? entry.z / r : -1;
    const bend = Math.min(0.94, r * 0.33) * (slot % 2 ? -1 : 1);
    const handle = Math.min(0.66, r / 3);
    const control = offset(entry, -x * handle + z * bend * 0.35, -z * handle - x * bend * 0.35);
    const routes: TopoStreamRoute[] = [{
      trunk: true,
      points: [{ x: 0, z: 0 }, { x: entry.x * 0.32 - z * bend, z: entry.z * 0.32 + x * bend }, control, entry],
    }];
    result.push({ project, slot, centre, entry, summit, summitCrownRadius, mass, basinRadius, activeWeight, terminalState,
      completion, summitFullHeight, summitMaturity, terminalNode: terminal, terminalHoverHeight, milestones,
      ridges, knolls, cards, focusBox: focusBox(ridges, knolls, cards, entry, summit), landmarks, pins, specs,
      activePoints, routes, brooks, crossDeps, cardSites });
    extent = Math.max(extent, Math.max(Math.abs(centre.x), Math.abs(centre.z)) + ridges[0].length * 1.6);
  }
  return { projects: result, terrainSize: projects.length ? clamp(extent * 2 + 12, 38, 68) : 36 };
}
