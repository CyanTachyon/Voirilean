import { useCallback, useEffect, useRef } from "react";
import type { RefObject } from "react";
import {
  dragProgress,
  LANDING_TOUCH_COMMIT_DISTANCE,
  LANDING_WHEEL_COMMIT_DISTANCE,
  shouldCommit,
} from "./landingLift";

type LiftPhase = "idle" | "drag" | "commit";

const WHEEL_IDLE_MS = 160;

interface UseLandingLiftOptions {
  /** Landing root element receiving `--lift` and `data-phase`. */
  stageRef: RefObject<HTMLElement | null>;
  /** Gesture listeners are active only while the landing view is shown. */
  enabled: boolean;
  /** Synchronously invoked when commit starts so the 3D camera moves in lockstep. */
  onCommitStart: () => void;
}

function prefersReducedMotion(): boolean {
  return (
    typeof window !== "undefined" &&
    typeof window.matchMedia === "function" &&
    window.matchMedia("(prefers-reduced-motion: reduce)").matches
  );
}

function hasModalOpen(): boolean {
  return Boolean(document.querySelector('[role="dialog"][aria-modal="true"]'));
}

/**
 * Drives the minimalist Guofeng landing swipe-up gesture: wheel / trackpad,
 * touch drag, and ArrowDown / PageDown smoothly modulate `--lift` in [0, 1]
 * via requestAnimationFrame with zero per-frame React re-renders.
 */
export function useLandingLift({ stageRef, enabled, onCommitStart }: UseLandingLiftOptions) {
  const enabledRef = useRef(enabled);
  const onCommitStartRef = useRef(onCommitStart);
  const phaseRef = useRef<LiftPhase>("idle");
  const distanceRef = useRef(0);
  const wheelTimerRef = useRef<number | null>(null);
  const rafRef = useRef<number | null>(null);
  const pendingLiftRef = useRef(0);

  enabledRef.current = enabled;
  onCommitStartRef.current = onCommitStart;

  const setPhase = useCallback(
    (phase: LiftPhase) => {
      phaseRef.current = phase;
      stageRef.current?.setAttribute("data-phase", phase);
    },
    [stageRef],
  );

  const writeLift = useCallback(
    (lift: number) => {
      pendingLiftRef.current = lift;
      if (rafRef.current !== null) return;
      rafRef.current = window.requestAnimationFrame(() => {
        rafRef.current = null;
        stageRef.current?.style.setProperty("--lift", pendingLiftRef.current.toFixed(4));
      });
    },
    [stageRef],
  );

  const clearWheelTimer = useCallback(() => {
    if (wheelTimerRef.current !== null) {
      window.clearTimeout(wheelTimerRef.current);
      wheelTimerRef.current = null;
    }
  }, []);

  const springBack = useCallback(() => {
    if (phaseRef.current === "commit") return;
    distanceRef.current = 0;
    setPhase("idle");
    writeLift(0);
  }, [setPhase, writeLift]);

  const commit = useCallback(() => {
    if (phaseRef.current === "commit") return;
    clearWheelTimer();
    if (prefersReducedMotion()) {
      phaseRef.current = "commit";
      stageRef.current?.setAttribute("data-phase", "commit");
      stageRef.current?.style.setProperty("--lift", "1");
      onCommitStartRef.current();
      return;
    }
    setPhase("commit");
    writeLift(1);
    onCommitStartRef.current();
  }, [clearWheelTimer, setPhase, stageRef, writeLift]);

  const drag = useCallback(
    (distance: number, commitDistance: number) => {
      distanceRef.current = Math.max(0, distance);
      const progress = dragProgress(distanceRef.current, commitDistance);
      if (distanceRef.current === 0) {
        springBack();
        return progress;
      }
      if (phaseRef.current !== "drag") setPhase("drag");
      writeLift(progress);
      return progress;
    },
    [setPhase, springBack, writeLift],
  );

  useEffect(() => {
    if (!enabled) return;

    clearWheelTimer();
    distanceRef.current = 0;
    pendingLiftRef.current = 0;
    if (rafRef.current !== null) {
      window.cancelAnimationFrame(rafRef.current);
      rafRef.current = null;
    }
    phaseRef.current = "idle";
    stageRef.current?.setAttribute("data-phase", "idle");
    stageRef.current?.style.setProperty("--lift", "0");

    const onWheel = (e: WheelEvent) => {
      if (!enabledRef.current || phaseRef.current === "commit" || hasModalOpen()) return;
      if (e.ctrlKey || Math.abs(e.deltaX) > Math.abs(e.deltaY)) return;
      if (phaseRef.current === "idle" && e.deltaY <= 0) return;

      e.preventDefault();
      const unit = e.deltaMode === 1 ? 16 : e.deltaMode === 2 ? window.innerHeight : 1;
      const progress = drag(distanceRef.current + e.deltaY * unit, LANDING_WHEEL_COMMIT_DISTANCE);
      if (progress >= 1) {
        commit();
        return;
      }
      clearWheelTimer();
      wheelTimerRef.current = window.setTimeout(springBack, WHEEL_IDLE_MS);
    };

    let touchStartY: number | null = null;
    let lastY = 0;
    let lastT = 0;
    let velocity = 0;

    const onTouchStart = (e: TouchEvent) => {
      if (!enabledRef.current || phaseRef.current === "commit" || hasModalOpen() || e.touches.length !== 1) {
        touchStartY = null;
        return;
      }
      touchStartY = e.touches[0]!.clientY;
      lastY = touchStartY;
      lastT = performance.now();
      velocity = 0;
    };

    const onTouchMove = (e: TouchEvent) => {
      if (touchStartY === null || phaseRef.current === "commit") return;
      if (hasModalOpen()) {
        touchStartY = null;
        springBack();
        return;
      }
      if (e.touches.length !== 1) return;
      const y = e.touches[0]!.clientY;
      const now = performance.now();
      const dt = Math.max(1, now - lastT);
      velocity = 0.8 * ((lastY - y) / dt) + 0.2 * velocity;
      lastY = y;
      lastT = now;
      const dy = touchStartY - y;
      if (phaseRef.current === "idle" && dy <= 0) return;
      drag(dy, LANDING_TOUCH_COMMIT_DISTANCE);
    };

    const onTouchEnd = () => {
      if (touchStartY === null) return;
      touchStartY = null;
      if (phaseRef.current !== "drag") return;
      const progress = dragProgress(distanceRef.current, LANDING_TOUCH_COMMIT_DISTANCE);
      if (shouldCommit(progress, velocity)) commit();
      else springBack();
    };

    const onTouchCancel = () => {
      touchStartY = null;
      springBack();
    };

    const onKeyDown = (e: KeyboardEvent) => {
      if (!enabledRef.current || phaseRef.current === "commit" || hasModalOpen()) return;
      if (e.metaKey || e.ctrlKey || e.altKey || e.shiftKey) return;
      const tag = (e.target as HTMLElement | null)?.tagName;
      if (tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT") return;
      if (e.key === "ArrowDown" || e.key === "PageDown") {
        e.preventDefault();
        commit();
      }
    };

    window.addEventListener("wheel", onWheel, { passive: false });
    window.addEventListener("touchstart", onTouchStart, { passive: true });
    window.addEventListener("touchmove", onTouchMove, { passive: true });
    window.addEventListener("touchend", onTouchEnd);
    window.addEventListener("touchcancel", onTouchCancel);
    window.addEventListener("keydown", onKeyDown);

    return () => {
      clearWheelTimer();
      window.removeEventListener("wheel", onWheel);
      window.removeEventListener("touchstart", onTouchStart);
      window.removeEventListener("touchmove", onTouchMove);
      window.removeEventListener("touchend", onTouchEnd);
      window.removeEventListener("touchcancel", onTouchCancel);
      window.removeEventListener("keydown", onKeyDown);
    };
  }, [clearWheelTimer, commit, drag, enabled, springBack, stageRef]);

  useEffect(
    () => () => {
      clearWheelTimer();
      if (rafRef.current !== null) window.cancelAnimationFrame(rafRef.current);
    },
    [clearWheelTimer],
  );

  return { commit };
}
