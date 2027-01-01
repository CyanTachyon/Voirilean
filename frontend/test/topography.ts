import assert from "node:assert/strict";
import type { GlobalPulseResponse, ProgressNode, ProjectSummary } from "../client/schema";
import { buildCardHierarchy, SYNTHETIC_TERMINAL_ID } from "../client/spatial/cardHierarchy";
import { buildTopographyLayout, focusView, type TopoProjectLayout, type XZ } from "../client/topography/topographyLayout";
import {
  computeMarkerWorldScale,
  computeMistFocusMix,
  computeOrthographicReanchor,
  computeUniverseLabelAlpha,
  computeZoomThresholds,
  createFlight,
  evaluateFlight,
  resolveZoomAnchor,
  ZOOM_LATCH_WINDOW_MS,
} from "../client/topography/topographyTransition";
import type { UniverseCardGraph } from "../client/useSnapshot";

function node(id: string, overrides: Partial<ProgressNode> = {}): ProgressNode {
  return { id, title: id, cardKind: "PROOF", status: "completed", priority: 10, splitDepth: 0, ...overrides };
}

function project(graph: UniverseCardGraph): ProjectSummary {
  return {
    id: graph.projectId, title: graph.projectId, moduleRoot: "PNT", goal: "Prime number theorem", status: "ACTIVE",
    leanToolchain: "leanprover/lean4:v4.16.0", headRevisionSeq: 1, activeSessions: 1, readyWorkers: 4,
    totalCards: graph.nodes.length, completedCards: graph.nodes.filter(n => n.status === "completed").length,
    config: { maxChildrenPerSplit: 12, maxSplitDepth: 24, invalidStatementThreshold: 3, deduplicateInvalidBySameUser: true,
      requireTerminalApproval: true, autoRollbackGenesis: false, requireCardNotes: false, experimentalFeatures: false },
    codeStats: { leanFiles: 10, leanTotalLines: 1000, leanCodeLines: 800, declarations: 50, theorems: 30,
      definitions: 20, noteFiles: 3, noteLines: 200, docFiles: 1, docBytes: 1024 },
  };
}

function fixture(count: 1 | 314 | 1282): UniverseCardGraph {
  const graph: UniverseCardGraph = { projectId: "PNT+", stateVersion: 1, nodes: [], edges: [] };
  const { nodes, edges } = graph;
  const genesis = node("GENESIS", { cardKind: "GENESIS" });
  nodes.push(genesis);
  if (count === 1) return graph;
  const terminal = node("TERMINAL", { cardKind: "TERMINAL", status: "blocked" });
  nodes.push(terminal);
  function add(id: string, parent: ProgressNode, fields: Partial<ProgressNode> = {}) {
    const child = node(id, { parentCardCode: parent.id, splitDepth: parent.splitDepth + 1,
      priority: nodes.length % 17, ...fields });
    nodes.push(child);
    edges.push({ source: parent.id, target: id });
    return child;
  }
  for (let i = 0; i < 6; i++) {
    const hub = add(`S${i}`, genesis, { cardKind: "SPEC" });
    const spec = add(hub.id + "A", hub, { cardKind: "SPEC" });
    add(hub.id + "B", hub, { cardKind: "SPEC" });
    add(spec.id + "1", spec, { cardKind: "SPEC" });
  }
  for (let i = 0; i < (count === 314 ? 8 : 10); i++) {
    const chapter = add(`M${i}`, terminal, { cardKind: "MILESTONE" });
    for (let j = 0; j < 5; j++) {
      const proof = add(`${chapter.id}P${j}`, chapter, { status: j === 0 ? "active" : "completed" });
      for (let k = 0; k < 3; k++) {
        const lemma = add(`${proof.id}L${k}`, proof, { title: `Lemma ${k}`,
          status: k === 0 ? "ready" : k === 1 ? "blocked" : "completed" });
        add(lemma.id + "a", lemma, { status: j === 2 && k === 0 ? "error" : "completed" });
      }
      edges.push({ source: proof.id, target: `M${(i + 1) % 8}P${j}L1` });
    }
  }
  if (count === 314) {
    Object.assign(nodes.find(n => n.id === "M1P2L1")!, { status: "error", splitRolledBack: true });
    nodes.find(n => n.id === "M2P3L0")!.status = "canceled";
    edges.push({ source: "M0", target: "M0" }, { source: "M0", target: "absent" });
  } else {
    const spine: ProgressNode[] = [];
    for (let i = 0; i < 16; i++) spine.push(add(`D${i}`, spine.at(-1) ?? terminal));
    for (let i = 0; i < 110; i++) {
      const branch = add(`B${i}`, spine[i % spine.length]);
      for (let j = 0; j < 4; j++) {
        const child = add(`${branch.id}P${j}`, branch);
        if (j < 3) add(child.id + "a", child);
      }
    }
  }
  assert.equal(nodes.length, count);
  return graph;
}

const distance = (a: XZ, b: XZ) => Math.hypot(a.x - b.x, a.z - b.z);
function verify(graph: UniverseCardGraph, p: TopoProjectLayout) {
  const { liveStars, genesisHubs, liveParentOf, centerId, genesis } = buildCardHierarchy(graph.nodes, graph.edges);
  const live = graph.nodes.filter(n => n.status !== "canceled" && !(n.status === "error" && n.splitRolledBack));
  const sites = new Map(p.cards.map(c => [c.id, c]));
  assert.equal(p.cards.length, live.length);
  assert.equal(p.cardSites.size, live.length);
  assert.deepEqual(new Set(sites.keys()), new Set(live.map(n => n.id)));
  const box = p.focusBox;
  assert(box.size >= 8.2 && box.size <= 26);
  for (const obj of [box, p.entry, p.summit, ...p.ridges, ...p.cards, ...p.knolls, focusView(p.centre, p.ridges, p.cards)]) {
    for (const n of Object.values(obj)) if (typeof n === "number") assert(Number.isFinite(n));
  }
  for (const pos of [p.entry, p.summit, ...p.ridges, ...p.cards, ...p.knolls]) {
    assert(Math.max(Math.abs(pos.x - box.cx), Math.abs(pos.z - box.cz)) <= box.size / 2);
  }
  assert.equal(p.ridges.length, liveStars.length + 2);
  const ranked = p.ridges.slice(2).sort((a, b) => b.fullHeight - a.fullHeight);
  const chapters = ranked.filter(r => r.isMilestone), shoulders = ranked.filter(r => !r.isMilestone);
  assert.equal(p.milestones.length, chapters.length);
  assert.equal(p.terminalHoverHeight, 0.72 + 0.14 * p.mass);
  for (const m of p.milestones) {
    const peak = sites.get(m.id)!;
    assert.equal(distance(m, peak), 0);
  }
  assert.equal(p.pins.filter(pin => pin.node.cardKind === "MILESTONE").length, 0);
  assert(chapters.slice(0, 8).every(r => r.macroVisible));
  assert(shoulders.slice(0, 4).every(r => r.macroVisible));
  assert(ranked.filter(r => r.macroVisible).length >= Math.min(8, ranked.length));
  assert.equal(p.completion, live.filter(n => n.status === "completed").length / live.length);
  const [base, summit] = p.ridges;
  assert(base.macroVisible && summit.macroVisible && !base.isSubPeak && !summit.isSubPeak);
  assert.equal(distance(base, p.centre), 0);
  assert.equal(distance(summit, p.summit), 0);
  assert(p.summitCrownRadius >= 0.34 && p.summitCrownRadius <= 0.44);
  assert(p.ridges.every(r => r === summit || r.height < summit.height));
  liveStars.forEach((s, i) => {
    const r = p.ridges[i + 2], ratio = r.fullHeight / summit.fullHeight;
    assert(r.isSubPeak && distance(r, p.summit) <= 1.32 * p.basinRadius);
    assert(s.isSupergiant ? ratio >= 0.55 && ratio <= 0.78 : ratio >= 0.24 && ratio <= 0.52);
    assert(r.height >= r.fullHeight * 0.32 && r.height <= r.fullHeight);
    assert(r.height <= summit.height * (s.isSupergiant || r.isMilestone ? 0.84 : 0.68));
    assert.equal(distance(r, sites.get(s.node.id)!), 0);
  });
  for (const hub of genesisHubs) {
    const site = sites.get(hub.node.id)!;
    assert(distance(site, p.entry) <= p.basinRadius && distance(site, p.centre) <= p.basinRadius);
  }
  const stars = [...liveStars, ...genesisHubs];
  assert.equal(p.knolls.length, stars.reduce((n, s) => n + s.planetKids.length, 0));
  for (const s of stars) {
    assert.equal(sites.get(s.node.id)!.tier, 1);
    for (const planet of s.planetKids) {
      const site = sites.get(planet.node.id)!;
      assert(site.tier === 2 && site.tier1Id === s.node.id);
      for (const moon of planet.moons) {
        const leaf = sites.get(moon.node.id)!;
        assert(leaf.tier === 3 && leaf.tier2Id === site.id && leaf.tier1Id === s.node.id);
      }
    }
  }
  for (const [i, k] of p.knolls.entries()) {
    assert(k.radius >= 0.20 && k.radius <= 0.56 && k.height >= 0.015 && k.height <= 0.20);
    const parent = sites.get(k.parentId)!;
    assert(parent.tier === 1 && k.tier1Id === parent.id && distance(k, parent) < 2, k.id);
    const root = parent.node.cardKind === "SPEC" ? p.entry : p.summit;
    assert((k.x - parent.x) * (parent.x - root.x) + (k.z - parent.z) * (parent.z - root.z) > 0);
    assert.equal(distance(k, sites.get(k.id)!), 0);
    for (let j = 0; j < i; j++) {
      const other = p.knolls[j];
      if (other.parentId === k.parentId) assert(distance(k, other) >= k.radius + other.radius);
    }
  }
  for (const [i, card] of p.cards.entries()) {
    assert.deepEqual(p.cardSites.get(card.id), { x: card.x, z: card.z });
    assert.equal(card.parentId, liveParentOf.get(card.id) ?? null);
    if (card.tier === 3) {
      const scale = card.node.status === "completed" ? 1 : 0.35;
      assert(card.knollHeight >= 0.012 * scale && card.knollHeight <= 0.036 * scale);
      assert.equal(sites.get(card.tier2Id!)?.tier, 2);
    }
    let root = card;
    for (let depth = 0; root.parentId !== null; depth++) {
      assert(depth < live.length && sites.has(root.parentId), card.id);
      root = sites.get(root.parentId)!;
    }
    assert(root.id === centerId || root.id === genesis?.id);
    for (let j = 0; j < i; j++) {
      const other = p.cards[j];
      assert(distance(card, other) >= Math.max(0.01, card.facetRadius + other.facetRadius), card.id);
    }
  }
  for (const m of [...p.pins, ...p.specs, ...p.landmarks]) assert.equal(distance(m, sites.get(m.node.id)!), 0);
  assert.equal(p.routes.length, 1);
  assert.deepEqual(p.routes[0].points[0], { x: 0, z: 0 });
  assert.deepEqual(p.routes[0].points[3], p.entry);
  return sites;
}

const one = fixture(1);
const solo = buildTopographyLayout([project(one)], { "PNT+": one }, null, null).projects[0];
verify(one, solo);
assert.equal(solo.terminalState, "missing");
assert.equal(solo.milestones.length, 0);
assert.equal(solo.cards.length, 1);
assert.equal(distance(solo.cards[0], solo.entry), 0);

// Twenty live cards, with a two-card chapter finishing first and the terminal last.
function stage(done: number, upstream: string[] = []) {
  const nodes = [node("A", { cardKind: "MILESTONE" }), node("a", { parentCardCode: "A" }),
    ...Array.from({ length: 16 }, (_, i) => node(String(i), { parentCardCode: "B" })),
    node("B", { cardKind: "MILESTONE" }), node("T", { cardKind: "TERMINAL" })];
  for (const n of nodes.slice(done)) n.status = n.id === "B" ? "active" : "ready";
  const graph = { ...one, nodes, edges: upstream.map(source => ({ source, target: "B" })) };
  return buildTopographyLayout([project(graph)], { "PNT+": graph }, null, null).projects[0];
}
const [draft, early, middle, late, pending, complete] = [0, 2, 9, 17, 19, 20].map(done => stage(done));
assert(draft.ridges.every(r => r.height >= 0.30 * r.fullHeight && r.maturity === 0));
assert.equal(draft.milestones.length, 2);
assert(draft.milestones.every(m => !m.completed));
assert.equal(early.completion, 0.10);
assert(early.milestones.find(m => m.id === "A")?.completed);
assert.equal(early.ridges[2].height, 0.84 * early.ridges[1].height);
assert(early.ridges.slice(2).every(r => r.height < early.ridges[1].height));
assert.equal(middle.milestones.find(m => m.id === "B")?.completion, 7 / 17);
assert(late.milestones.some(m => m.active) && !late.pins.some(pin => pin.node.cardKind === "MILESTONE"));
const stages = [draft, middle, late, pending, complete];
assert.deepEqual(stages.map(p => p.completion), [0, 0.45, 0.85, 0.95, 1]);
for (const [i, p] of stages.entries()) {
  assert.deepEqual(focusView(p.centre, p.ridges, p.cards), focusView(draft.centre, draft.ridges, draft.cards));
  if (!i) continue;
  const before = stages[i - 1];
  assert(p.ridges[1].height > before.ridges[1].height && p.summitMaturity > before.summitMaturity);
  assert(p.ridges.every((r, j) => r.height >= before.ridges[j].height));
}
assert.equal(complete.terminalState, "completed");
assert.equal(complete.ridges[1].height, complete.summitFullHeight);
assert(complete.milestones.every(m => m.completed));
assert(Math.abs(complete.summitMaturity - pending.summitMaturity - 0.86 * (1 - 0.95 ** 0.82) - 0.14) < 1e-10);

const pnt = fixture(314);
// A ninth eligible dependency must not displace another target's only brook.
pnt.edges.push({ source: "M0P1", target: "M0P0" });
const frontierCards = pnt.nodes.filter(n => n.status === "ready").reverse().slice(0, 8)
  .map(n => ({ code: n.id, title: n.title, kind: n.cardKind, status: n.status }));
const pulse: GlobalPulseResponse = {
  totalTokens: 0, tokensPerHour: 0, activeAgentsCount: 8, onlineWorkersCount: 4, activeJobsCount: 0,
  totalCompletedCards: project(pnt).completedCards, totalCards: 314,
  projects: [{ projectId: "PNT+", activeWeight: 1, activeSessions: 8, activeJobs: 0, frontierCards }],
};
const layout = () => buildTopographyLayout([project(pnt)], { "PNT+": pnt }, null, pulse).projects[0];
const focused = layout();
const sites = verify(pnt, focused);
assert(focused.ridges.slice(2).filter(r => !r.isMilestone && r.macroVisible).length >= 4);
assert.deepEqual(layout(), focused);
const finished = { ...pnt, nodes: pnt.nodes.map(n => n.status === "active" ? { ...n, status: "completed" as const } : n) };
const after = buildTopographyLayout([project(finished)], { "PNT+": finished }, null, pulse).projects[0];
assert.deepEqual(after.cardSites, focused.cardSites);
assert.equal(distance(sites.get("TERMINAL")!, focused.summit), 0);
assert.equal(sites.get("M1P2L1a")!.parentId, "M1P2");
assert.equal(sites.get("M2P3L0a")!.parentId, "M2P3");
assert(focused.ridges.length > 10 && focused.knolls.length > 0 && focused.cards.some(c => c.tier === 3));
assert(focused.ridges.slice(2).some(r => distance(r, focused.summit) >= 0.62 * focused.basinRadius));
assert.deepEqual(focused.crossDeps, pnt.edges.filter(e => e.source !== e.target && sites.has(e.source) &&
  sites.has(e.target) && sites.get(e.target)!.parentId !== e.source));
assert(focused.crossDeps.length > 16);
const graphs = Object.fromEntries(Array.from({ length: 6 }, (_, i) => [String(i), { ...pnt, projectId: String(i) }]));
const overview = buildTopographyLayout(Object.values(graphs).map(project), graphs, null, null, true, 1.7);
const portrait = buildTopographyLayout(Object.values(graphs).slice(0, 3).map(project), graphs, null, null, true, 2);
assert.deepEqual(portrait.projects.map(p => p.centre), [{ x: -1.85, z: -11.2 }, { x: 1.95, z: -1.6 }, { x: -1.35, z: 10.4 }]);
const pinCount = (p: TopoProjectLayout, type: "active" | "blocked") => p.pins.filter(pin => pin.type === type).length;
assert.equal(pinCount(focused, "active"), 8);
assert.equal(pinCount(focused, "blocked"), 5);
assert.equal(focused.specs.length, 5);
assert.deepEqual(overview.projects.map(p => pinCount(p, "active")), [8, 8, 8, 8, 8, 8]);
assert.deepEqual(overview.projects.map(p => pinCount(p, "blocked")), [5, 5, 5, 5, 5, 5]);

const orphan: UniverseCardGraph = { ...one,
  nodes: [...one.nodes, node("a", { parentCardCode: "b" }), node("b", { parentCardCode: "a" }),
    node("tail"), node("spec", { cardKind: "SPEC" }), node("child")],
  edges: [{ source: "tail", target: "a" }, { source: "child", target: "spec" }],
};
const missing = buildTopographyLayout([project(orphan)], { "PNT+": orphan }, null, null).projects[0];
const parents = new Map(missing.cards.map(c => [c.id, c.parentId]));
for (const id of ["a", "b", "tail"]) assert.equal(parents.get(id), SYNTHETIC_TERMINAL_ID);
assert.equal(parents.get("spec"), "GENESIS");
assert.equal(parents.get("child"), "spec");
assert(!parents.has(SYNTHETIC_TERMINAL_ID));

const stress = fixture(1282);
const projects = [project(stress)];
const start = performance.now();
const large = buildTopographyLayout(projects, { "PNT+": stress }, null, null).projects[0];
const ms = performance.now() - start;
assert(ms < 30, `1,282-card layout took ${ms.toFixed(2)} ms`);
verify(stress, large);
assert(large.cards.some(c => c.tier === 3 && c.node.splitDepth >= 17));

// Transition math: zoom thresholds, hysteresis, Option 1A mist pre-reveal, gravity latch, and flights.
for (const [overviewSpan, focusSpan, count] of [
  [24, 6, 4],
  [18, 7.5, 2],
  [6.2, 6.5, 1],
  [10, 4, 1],
] as const) {
  const th = computeZoomThresholds(overviewSpan, focusSpan, count);
  assert(th.minSpan < th.baseFocusSpan, `minSpan < baseFocusSpan for ${count}`);
  assert(th.baseFocusSpan < th.enterSpan, `baseFocusSpan < enterSpan for ${count}`);
  assert(th.enterSpan < th.exitSpan, `enterSpan < exitSpan for ${count}`);
  assert(th.exitSpan < th.preBakeSpan, `exitSpan < preBakeSpan for ${count}`);
  assert(th.preBakeSpan <= th.overviewSpan, `preBakeSpan <= overviewSpan for ${count}`);
  assert(th.overviewSpan < th.maxSpan, `overviewSpan < maxSpan for ${count}`);
  assert((th.exitSpan - th.enterSpan) / th.enterSpan >= 0.12, `hysteresis >= 12% for ${count}`);
}

const multiTh = computeZoomThresholds(24, 6, 4);
assert.equal(computeMistFocusMix("universe", 10, multiTh, true), 0);
assert.equal(computeMistFocusMix("project", 8, multiTh, false), 0);
assert.equal(computeMistFocusMix("project", multiTh.enterSpan, multiTh, true), 1);
const midMist = computeMistFocusMix("project", (multiTh.enterSpan + multiTh.exitSpan) / 2, multiTh, true);
assert(midMist > 0.42 && midMist < 1, `mid mist mix should ease between 0.42 and 1, got ${midMist}`);
assert.equal(computeMistFocusMix("project", multiTh.exitSpan, multiTh, true), 0.42);
assert.equal(computeUniverseLabelAlpha("project", 24, 0, multiTh), 0);
assert(computeUniverseLabelAlpha("universe", 24, 0, multiTh) > 0.99);
assert(computeUniverseLabelAlpha("universe", 24, 0.8, multiTh) < 0.01);

const anchors = [
  { projectId: "A", x: 200, y: 200, hitR: 60, aim: [-4, 1, -2] as [number, number, number] },
  { projectId: "B", x: 700, y: 200, hitR: 60, aim: [4, 1, -2] as [number, number, number] },
];
const spring = { x: 450, y: 500, visible: true };
const directA = resolveZoomAnchor(210, 210, anchors, spring, [0, 0, 0], null, 0, 1000);
assert.equal(directA.kind, "project");
assert.equal(directA.projectId, "A");
const latchedA = resolveZoomAnchor(500, 120, anchors, spring, [0, 0, 0], { kind: "project", projectId: "A" }, 1000, 1000 + ZOOM_LATCH_WINDOW_MS - 50);
assert.equal(latchedA.kind, "project");
assert.equal(latchedA.projectId, "A");
const expiredToB = resolveZoomAnchor(560, 120, anchors, spring, [0, 0, 0], { kind: "project", projectId: "A" }, 1000, 1000 + ZOOM_LATCH_WINDOW_MS + 50);
assert.equal(expiredToB.kind, "project");
assert.equal(expiredToB.projectId, "B");
const directSpring = resolveZoomAnchor(450, 500, anchors, spring, [0, 0, 0], null, 0, 1000);
assert.equal(directSpring.kind, "spring");

const wrapFlight = createFlight({
  startMs: 0, durationMs: 800,
  fromAzimuth: 3.0, toAzimuth: -3.0,
  fromElevation: 0.5, toElevation: 0.6,
  fromSpan: 4, toSpan: 16,
  fromTarget: [0, 0, 0], toTarget: [10, 2, -4],
});
assert(Math.abs(wrapFlight.toAzimuth - wrapFlight.fromAzimuth) < 0.4, "azimuth must take shortest wraparound arc");
const midPose = evaluateFlight(wrapFlight, 400, false);
assert(Math.abs(midPose.span - 8) < 1e-6, `log-space span midpoint should be sqrt(4*16)=8, got ${midPose.span}`);
const arcFlight = createFlight({
  startMs: 0, durationMs: 880,
  fromAzimuth: 0, toAzimuth: 0.5,
  fromElevation: 0.5, toElevation: 0.5,
  fromSpan: 6, toSpan: 6,
  midSpanBoost: 0.6,
  fromTarget: [-4, 0, 0], toTarget: [4, 0, 0],
});
assert(evaluateFlight(arcFlight, 440, false).span > 6 * 1.5, "cross-project flight should arc outward");
const reducedPose = evaluateFlight(wrapFlight, 10, true);
assert.equal(reducedPose.done, true);
assert.equal(reducedPose.span, 16);

// Marker world-space clamping prevents shrinking into invisibility or inflating on close-up slopes.
assert(Math.abs(computeMarkerWorldScale(0.002, 5.5, 11, 0.032) - 0.022) < 1e-9);
assert(Math.abs(computeMarkerWorldScale(0.0005, 5.5, 11, 0.032) - 0.0055) < 1e-9);
assert(Math.abs(computeMarkerWorldScale(0.02, 5.5, 11, 0.032) - 0.11) < 1e-9);

// Orthographic pivot re-anchor moves camera & target along the view ray with zero projected drift.
{
  const camPos: [number, number, number] = [4, 12, 18];
  const oldTarget: [number, number, number] = [1, 0.8, -2];
  const fx = oldTarget[0] - camPos[0], fy = oldTarget[1] - camPos[1], fz = oldTarget[2] - camPos[2];
  const len = Math.hypot(fx, fy, fz);
  const fwd: [number, number, number] = [fx / len, fy / len, fz / len];
  // Point sitting directly on the optical axis ahead of oldTarget (e.g. a sloped hillside).
  const hit: [number, number, number] = [oldTarget[0] - fwd[0] * 3.2, oldTarget[1] - fwd[1] * 3.2, oldTarget[2] - fwd[2] * 3.2];
  const orbitDist = 19;
  const re = computeOrthographicReanchor(camPos, oldTarget, hit, orbitDist);
  assert.deepEqual(re.target, hit);
  const actualDist = Math.hypot(re.cameraPos[0] - re.target[0], re.cameraPos[1] - re.target[1], re.cameraPos[2] - re.target[2]);
  assert(Math.abs(actualDist - orbitDist) < 1e-9, `expected orbitDist ${orbitDist}, got ${actualDist}`);
  // Verify screen-plane projection (dot with camera right & up basis) is unchanged for any 3D sample.
  const cross = (a: number[], b: number[]) => [a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]];
  const norm = (v: number[]) => { const m = Math.hypot(v[0], v[1], v[2]); return [v[0] / m, v[1] / m, v[2] / m]; };
  const right = norm(cross(fwd, [0, 1, 0]));
  const up = cross(right, fwd);
  const dot = (a: number[], b: number[]) => a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
  for (const sample of [[0, 0, 0], [3.5, 2.2, -1.7], [-2.1, 1.4, 4.3]]) {
    const oldRel = [sample[0] - oldTarget[0], sample[1] - oldTarget[1], sample[2] - oldTarget[2]];
    const newRel = [sample[0] - re.target[0], sample[1] - re.target[1], sample[2] - re.target[2]];
    assert(Math.abs(dot(oldRel, right) - dot(newRel, right)) < 1e-9);
    assert(Math.abs(dot(oldRel, up) - dot(newRel, up)) < 1e-9);
  }
}

console.log(`Topography PASS (1, 314, 1,282 cards + transitions; 1,282-card layout ${ms.toFixed(2)} ms)`);
