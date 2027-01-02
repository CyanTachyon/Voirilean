import assert from "node:assert/strict";
import { computeJobStageProgress } from "../client/mission/DispatchCardIcons";
import { classifyJobOutcome, classifySessionOutcome, diffRemovedItems, EXIT_FILL_MS, EXIT_STAGGER_MS, IN_CARD_JOB_FILL_MS, MAX_CONCURRENT_FLIGHT_PILLS, mergeVisibleWithExiting, planExitBatch } from "../client/mission/dispatchExitMotion";

// Session outcome classification
assert.equal(classifySessionOutcome("completed"), "succeeded");
assert.equal(classifySessionOutcome("COMPLETED"), "succeeded");
assert.equal(classifySessionOutcome("aborted"), "cancelled");
assert.equal(classifySessionOutcome("active"), null);
assert.equal(classifySessionOutcome(null), null);
assert.equal(classifySessionOutcome(""), null);

// Job outcome classification
assert.equal(classifyJobOutcome("passed"), "succeeded");
assert.equal(classifyJobOutcome("PASSED"), "succeeded");
assert.equal(classifyJobOutcome("failed"), "failed");
assert.equal(classifyJobOutcome("resource_failed"), "failed");
assert.equal(classifyJobOutcome("cancelled"), "cancelled");
assert.equal(classifyJobOutcome("running"), null);
assert.equal(classifyJobOutcome("queued"), null);
assert.equal(classifyJobOutcome(undefined), null);

// Diff guards: initial mount & scope/filter changes must emit zero exits
const prev = [{ id: "s1", label: "P01" }, { id: "s2", label: "P02" }, { id: "s3", label: "P03" }, { id: "s4", label: "P04" }];
const next = [{ id: "s2", label: "P02" }];
const outcomes = { s1: "completed", s3: "aborted", s4: "active" };

assert.deepEqual(
  diffRemovedItems({
    prevItems: prev,
    nextItems: next,
    getId: x => x.id,
    outcomes,
    classify: classifySessionOutcome,
    prevScopeKey: null,
    nextScopeKey: "board:all",
  }),
  [],
  "Initial mount must not trigger exit animations",
);

assert.deepEqual(
  diffRemovedItems({
    prevItems: prev,
    nextItems: next,
    getId: x => x.id,
    outcomes,
    classify: classifySessionOutcome,
    prevScopeKey: "board:all",
    nextScopeKey: "board:projA",
  }),
  [],
  "Filter/project switch must not trigger exit animations",
);

const removed = diffRemovedItems({
  prevItems: prev,
  nextItems: next,
  getId: x => x.id,
  outcomes,
  classify: classifySessionOutcome,
  prevScopeKey: "board:all",
  nextScopeKey: "board:all",
});
assert.equal(removed.length, 2, "Only items with known terminal outcomes exit");
assert.deepEqual(removed.map(r => [r.id, r.outcome, r.prevIndex]), [["s1", "succeeded", 0], ["s3", "cancelled", 2]]);

// Burst exit planning: stagger + flight pill cap + non-success never flies
const burst = [
  { id: "j1", item: "j1", outcome: "succeeded" as const, prevIndex: 0 },
  { id: "j2", item: "j2", outcome: "failed" as const, prevIndex: 1 },
  { id: "j3", item: "j3", outcome: "succeeded" as const, prevIndex: 2 },
  { id: "j4", item: "j4", outcome: "succeeded" as const, prevIndex: 3 },
  { id: "j5", item: "j5", outcome: "succeeded" as const, prevIndex: 4 },
];
const planned = planExitBatch(burst, 0);
assert.equal(MAX_CONCURRENT_FLIGHT_PILLS, 3);
assert.deepEqual(
  planned.map(p => [p.id, p.staggerMs, p.flyPill]),
  [
    ["j1", 0 * EXIT_STAGGER_MS, true],
    ["j2", 1 * EXIT_STAGGER_MS, false],
    ["j3", 2 * EXIT_STAGGER_MS, true],
    ["j4", 3 * EXIT_STAGGER_MS, true],
    ["j5", 4 * EXIT_STAGGER_MS, false],
  ],
);

const plannedWithActive = planExitBatch(burst.slice(0, 3), 2);
assert.deepEqual(
  plannedWithActive.map(p => [p.id, p.flyPill]),
  [["j1", true], ["j2", false], ["j3", false]],
  "Existing active flight pills count toward concurrency cap",
);

// Merge keeps exiting items near original positions and drops reappeared ids
const merged = mergeVisibleWithExiting(
  [{ id: "b" }, { id: "d" }],
  [
    { id: "a", item: { id: "a" }, prevIndex: 0 },
    { id: "b", item: { id: "b-stale" }, prevIndex: 1 },
    { id: "c", item: { id: "c" }, prevIndex: 2 },
    { id: "z", item: { id: "z" }, prevIndex: 99 },
  ],
  x => x.id,
);
assert.deepEqual(merged.map(x => x.id), ["a", "b", "c", "d", "z"], "Reappeared live item wins and exiting items preserve order near prevIndex");

// computeJobStageProgress: prevent premature 100% flash on running Lake compile steps
const baseJob = {
  id: "j-prog",
  projectId: "demo",
  cardCode: "P01",
  cardTitle: "Demo",
  kind: "ACCEPTANCE" as const,
  state: "running",
  phase: "compiling",
  attempt: 1,
  createdAt: 1000,
  activeStepLabel: "编译主库与目标契约",
  activeStepProgressCurrent: 1,
  activeStepProgressTotal: 1,
};
assert.equal(computeJobStageProgress(baseJob).pct, null, "Running 1/1 Lake compile must stay indeterminate");
assert.equal(
  computeJobStageProgress({ ...baseJob, activeStepProgressCurrent: 5, activeStepProgressTotal: 5 }).pct,
  99.9,
  "Running 5/5 Lake compile must cap at 99.9% until finished",
);
assert.equal(computeJobStageProgress({ ...baseJob, state: "passed" }).pct, 100, "Passed 1/1 Lake compile still reports 100%");
const seedJob = { ...baseJob, phase: "seeding", activeStepLabel: "同步构建缓存", activeStepProgressUnit: "modules", activeStepProgressCurrent: 169, activeStepProgressTotal: 169 };
assert.equal(computeJobStageProgress(seedJob).pct, null, "Active seeding modules 169/169 must stay indeterminate");
assert.equal(computeJobStageProgress({ ...seedJob, activeStepProgressCurrent: 160 }).pct, null, "Active seeding modules 160/169 must stay indeterminate");
assert.equal(computeJobStageProgress({ ...seedJob, activeStepProgressUnit: "blobs", activeStepProgressCurrent: 3, activeStepProgressTotal: 10 }).pct, 30, "Active seeding blobs must keep determinate progress");

assert.ok(EXIT_FILL_MS > 0, "EXIT_FILL_MS must be positive so progress bar fills visibly before overlay");
assert.ok(IN_CARD_JOB_FILL_MS > 0, "IN_CARD_JOB_FILL_MS must be positive so embedded bar fills before checkmark flash");

const plannedFill = planExitBatch(
  [
    { id: "withBar", item: { hasBar: true }, outcome: "succeeded" as const, prevIndex: 0 },
    { id: "noBar", item: { hasBar: false }, outcome: "succeeded" as const, prevIndex: 1 },
    { id: "failedWithBar", item: { hasBar: true }, outcome: "failed" as const, prevIndex: 2 },
    { id: "cancelledWithBar", item: { hasBar: true }, outcome: "cancelled" as const, prevIndex: 3 },
  ],
  0,
  x => x.hasBar,
);
assert.deepEqual(
  plannedFill.map(p => [p.id, p.fillFirst]),
  [["withBar", true], ["noBar", false], ["failedWithBar", false], ["cancelledWithBar", false]],
  "Only succeeded items with a progress bar should run the fill-first phase",
);

console.log("ALL DISPATCH EXIT MOTION CHECKS PASSED");
