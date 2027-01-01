import assert from "node:assert/strict";
import {
  dragProgress,
  LANDING_FLICK_VELOCITY,
  LANDING_RELEASE_PROGRESS,
  LANDING_WHEEL_COMMIT_DISTANCE,
  shouldCommit,
} from "../client/spatial/landingLift";

// Zero, negative, and non-finite inputs clamp cleanly to 0.
assert.equal(dragProgress(0), 0);
assert.equal(dragProgress(-40), 0);
assert.equal(dragProgress(Number.NaN), 0);
assert.equal(dragProgress(Number.POSITIVE_INFINITY), 0);
assert.equal(dragProgress(50, 0), 0);
assert.equal(dragProgress(50, -10), 0);
assert.equal(dragProgress(50, Number.NaN), 0);

// Exact saturation at commit distance and beyond.
assert.equal(dragProgress(LANDING_WHEEL_COMMIT_DISTANCE), 1);
assert.equal(dragProgress(LANDING_WHEEL_COMMIT_DISTANCE + 80), 1);
assert.equal(dragProgress(210, 210), 1);

// Strictly monotonic rubber-band curve (concave: fast initial response, easing out).
const pQuarter = dragProgress(LANDING_WHEEL_COMMIT_DISTANCE * 0.25);
const pHalf = dragProgress(LANDING_WHEEL_COMMIT_DISTANCE * 0.5);
const pThreeQuarter = dragProgress(LANDING_WHEEL_COMMIT_DISTANCE * 0.75);
assert.ok(pQuarter > 0.25 && pQuarter < pHalf, `Expected concave initial slope, got ${pQuarter} vs ${pHalf}`);
assert.ok(pHalf > 0.5 && pHalf < pThreeQuarter, `Expected monotonic midpoint, got ${pHalf} vs ${pThreeQuarter}`);
assert.ok(pThreeQuarter > pHalf && pThreeQuarter < 1, `Expected bounded progress, got ${pThreeQuarter}`);
assert.ok(pHalf - pQuarter < pQuarter, "Expected rubber-band resistance to increase with distance");

// Commit decision honors both progress and flick velocity thresholds.
assert.equal(shouldCommit(LANDING_RELEASE_PROGRESS - 0.01, LANDING_FLICK_VELOCITY - 0.01), false);
assert.equal(shouldCommit(LANDING_RELEASE_PROGRESS, 0), true);
assert.equal(shouldCommit(0, LANDING_FLICK_VELOCITY), true);
assert.equal(shouldCommit(0.1, 0.9), true);
assert.equal(shouldCommit(0.8, -0.2), true);

console.log("ALL LANDING LIFT CHECKS PASSED");
