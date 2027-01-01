/**
 * Pure math helpers for the Landing "ink thread" rubber-band swipe-up gesture
 * that transitions from the landing veil into the live spatial overview.
 * Kept free of DOM APIs so it can be unit tested directly.
 */

/** Accumulated wheel delta (px equivalent) at which the lift reaches 1. */
export const LANDING_WHEEL_COMMIT_DISTANCE = 140;

/** Raw upward touch drag distance (px) at which the lift reaches 1. */
export const LANDING_TOUCH_COMMIT_DISTANCE = 210;

/** Touch release threshold: progress at/above this commits the transition. */
export const LANDING_RELEASE_PROGRESS = 0.35;

/** Touch release threshold: upward flick velocity (px/ms) that commits regardless of distance. */
export const LANDING_FLICK_VELOCITY = 0.6;

/**
 * Exponential rubber-band resistance curve mapping raw upward distance to [0, 1].
 * Grows responsively at first and eases out, reaching 1 exactly at `commit`.
 */
export function dragProgress(distance: number, commit = LANDING_WHEEL_COMMIT_DISTANCE): number {
  if (!Number.isFinite(distance) || distance <= 0 || !Number.isFinite(commit) || commit <= 0) return 0;
  if (distance >= commit) return 1;
  const k = 2.2;
  return (1 - Math.exp((-k * distance) / commit)) / (1 - Math.exp(-k));
}

/** Decide on touch release whether to commit the transition or spring back. */
export function shouldCommit(progress: number, velocity: number): boolean {
  return progress >= LANDING_RELEASE_PROGRESS || velocity >= LANDING_FLICK_VELOCITY;
}
