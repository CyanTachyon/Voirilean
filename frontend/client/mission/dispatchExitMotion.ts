import { useLayoutEffect, useMemo, useRef, useState, type RefObject } from "react";
import { middleTruncate } from "../format";
import type { OpsJobRow } from "../schema";

export type ExitOutcome = "succeeded" | "failed" | "cancelled";
export type ExitPhase = "filling" | "overlay" | "departing";

export const EXIT_FILL_MS = 280;
export const EXIT_OVERLAY_MS = 340;
export const EXIT_FLIGHT_MS = 380;
export const EXIT_FAIL_FADE_MS = 280;
export const EXIT_STAGGER_MS = 70;
export const MAX_CONCURRENT_FLIGHT_PILLS = 3;
export const IN_CARD_JOB_FILL_MS = 260;
export const IN_CARD_JOB_HOLD_MS = 520;
export const IN_CARD_JOB_COLLAPSE_MS = 260;

export interface RemovedExitCandidate<T> {
  id: string;
  item: T;
  outcome: ExitOutcome;
  prevIndex: number;
}

export interface PlannedExitEntry<T> extends RemovedExitCandidate<T> {
  staggerMs: number;
  flyPill: boolean;
  fillFirst: boolean;
}

export interface ExitingCardEntry<T> {
  id: string;
  item: T;
  outcome: ExitOutcome;
  phase: ExitPhase;
  flyPill: boolean;
  prevIndex: number;
}

export interface CompletedInCardJob {
  job: OpsJobRow;
  outcome: ExitOutcome;
  phase: "filling" | "flash" | "collapsing";
}

export function classifySessionOutcome(rawState?: string | null): ExitOutcome | null {
  const s = (rawState || "").trim().toLowerCase();
  if (s === "completed") return "succeeded";
  if (s === "aborted") return "cancelled";
  return null;
}

export function classifyJobOutcome(rawState?: string | null): ExitOutcome | null {
  const s = (rawState || "").trim().toLowerCase();
  if (s === "passed") return "succeeded";
  if (s === "failed" || s === "resource_failed") return "failed";
  if (s === "cancelled") return "cancelled";
  return null;
}

export function diffRemovedItems<T>(params: {
  prevItems: readonly T[];
  nextItems: readonly T[];
  getId: (item: T) => string;
  getOutcomeKey?: (item: T) => string | null;
  outcomes?: Record<string, string>;
  classify: (rawState?: string | null) => ExitOutcome | null;
  prevScopeKey: string | null;
  nextScopeKey: string | null;
}): RemovedExitCandidate<T>[] {
  const { prevItems, nextItems, getId, getOutcomeKey, outcomes, classify, prevScopeKey, nextScopeKey } = params;
  if (prevScopeKey === null || nextScopeKey === null || prevScopeKey !== nextScopeKey) return [];
  if (!outcomes || prevItems.length === 0) return [];
  const nextIds = new Set(nextItems.map(getId));
  const out: RemovedExitCandidate<T>[] = [];
  for (let i = 0; i < prevItems.length; i++) {
    const item = prevItems[i]!;
    const id = getId(item);
    if (nextIds.has(id)) continue;
    const outcomeKey = getOutcomeKey ? getOutcomeKey(item) : id;
    if (!outcomeKey) continue;
    const outcome = classify(outcomes[outcomeKey]);
    if (!outcome) continue;
    out.push({ id, item, outcome, prevIndex: i });
  }
  return out;
}

export function planExitBatch<T>(
  removed: readonly RemovedExitCandidate<T>[],
  activeFlightCount: number,
  hasProgressBar?: (item: T) => boolean,
): PlannedExitEntry<T>[] {
  let succeededRank = 0;
  return removed.map((entry, idx) => {
    const canFly = entry.outcome === "succeeded" && activeFlightCount + succeededRank < MAX_CONCURRENT_FLIGHT_PILLS;
    if (entry.outcome === "succeeded") succeededRank += 1;
    const fillFirst = entry.outcome === "succeeded" && (hasProgressBar ? hasProgressBar(entry.item) : false);
    return {
      ...entry,
      staggerMs: idx * EXIT_STAGGER_MS,
      flyPill: canFly,
      fillFirst,
    };
  });
}

export function mergeVisibleWithExiting<T>(
  liveItems: readonly T[],
  exiting: ReadonlyArray<Pick<ExitingCardEntry<T>, "id" | "item" | "prevIndex">>,
  getId: (item: T) => string,
): T[] {
  if (exiting.length === 0) return liveItems as T[];
  const liveIds = new Set(liveItems.map(getId));
  const pending = exiting
    .filter(e => !liveIds.has(e.id))
    .sort((a, b) => a.prevIndex - b.prevIndex);
  if (pending.length === 0) return liveItems as T[];
  const out = [...liveItems];
  for (const entry of pending) {
    const idx = Math.max(0, Math.min(entry.prevIndex, out.length));
    out.splice(idx, 0, entry.item);
  }
  return out;
}

function clearTimerKey(map: Map<string, number[]>, key: string): void {
  const list = map.get(key);
  if (!list) return;
  for (const tid of list) window.clearTimeout(tid);
  map.delete(key);
}

function clearTimerMap(map: Map<string, number[]>): void {
  for (const list of map.values()) {
    for (const tid of list) window.clearTimeout(tid);
  }
  map.clear();
}

export function prefersReducedMotion(): boolean {
  if (typeof window === "undefined" || typeof window.matchMedia !== "function") return false;
  return window.matchMedia("(prefers-reduced-motion: reduce)").matches;
}

function escapeAttrValue(value: string): string {
  return value.replace(/\\/g, "\\\\").replace(/"/g, '\\"');
}

export function captureSiblingRects(container: HTMLElement | null, excludeKey: string): Map<string, DOMRect> {
  const map = new Map<string, DOMRect>();
  if (!container) return map;
  const nodes = container.querySelectorAll<HTMLElement>("[data-exit-key]");
  for (const el of nodes) {
    const key = el.dataset.exitKey;
    if (!key || key === excludeKey) continue;
    map.set(key, el.getBoundingClientRect());
  }
  return map;
}

export function playFlipGlides(container: HTMLElement | null, beforeMap: Map<string, DOMRect>): void {
  if (!container || beforeMap.size === 0 || prefersReducedMotion()) return;
  const nodes = container.querySelectorAll<HTMLElement>("[data-exit-key]");
  for (const el of nodes) {
    const key = el.dataset.exitKey;
    if (!key) continue;
    const prev = beforeMap.get(key);
    if (!prev) continue;
    const next = el.getBoundingClientRect();
    const dx = prev.left - next.left;
    const dy = prev.top - next.top;
    if (Math.abs(dx) < 0.5 && Math.abs(dy) < 0.5) continue;
    if (typeof el.animate !== "function") continue;
    el.animate(
      [{ transform: `translate3d(${dx}px, ${dy}px, 0)` }, { transform: "translate3d(0, 0, 0)" }],
      { duration: 280, easing: "cubic-bezier(0.22, 1, 0.36, 1)" },
    );
  }
}

export function launchFlightPillToTarget(
  cardEl: HTMLElement,
  targetEl: HTMLElement,
  label: string,
  onArrive?: () => void,
  onDone?: () => void,
): () => void {
  const cRect = cardEl.getBoundingClientRect();
  const tRect = targetEl.getBoundingClientRect();
  if (cRect.width === 0 || tRect.width === 0) {
    onArrive?.();
    onDone?.();
    return () => undefined;
  }

  const startCx = cRect.left + cRect.width * 0.5;
  const startCy = cRect.top + cRect.height * 0.5;
  const endCx = tRect.left + tRect.width * 0.5;
  const endCy = tRect.top + tRect.height * 0.5;
  const dx = endCx - startCx;
  const dy = endCy - startCy;
  const midX = dx * 0.52;
  const midY = Math.min(dy * 0.35, -24);

  const pill = document.createElement("div");
  pill.className = "dc-flight-pill vlm-mono";
  pill.setAttribute("aria-hidden", "true");
  pill.style.left = `${startCx}px`;
  pill.style.top = `${startCy}px`;

  const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
  svg.setAttribute("width", "12");
  svg.setAttribute("height", "12");
  svg.setAttribute("viewBox", "0 0 20 20");
  svg.setAttribute("fill", "none");
  svg.setAttribute("stroke", "currentColor");
  svg.setAttribute("stroke-width", "2.6");
  svg.setAttribute("stroke-linecap", "round");
  svg.setAttribute("stroke-linejoin", "round");
  const path = document.createElementNS("http://www.w3.org/2000/svg", "path");
  path.setAttribute("d", "M4 10.5l4 4 8-8.5");
  svg.appendChild(path);

  const text = document.createElement("span");
  text.textContent = middleTruncate(label, 18);
  pill.append(svg, text);
  document.body.appendChild(pill);

  let cleaned = false;
  let anim: Animation | null = null;
  let arriveTimer: number | null = null;
  let finishTimer: number | null = null;

  const cleanup = (notifyDone: boolean) => {
    if (cleaned) return;
    cleaned = true;
    if (arriveTimer != null) window.clearTimeout(arriveTimer);
    if (finishTimer != null) window.clearTimeout(finishTimer);
    if (anim) {
      try { anim.cancel(); } catch { /* ignore */ }
    }
    pill.remove();
    if (notifyDone) onDone?.();
  };

  arriveTimer = window.setTimeout(() => {
    if (!cleaned) onArrive?.();
  }, Math.round(EXIT_FLIGHT_MS * 0.84));

  if (typeof pill.animate === "function") {
    anim = pill.animate(
      [
        { transform: "translate3d(-50%, -50%, 0) scale(1.12)", opacity: 0.96 },
        { transform: `translate3d(calc(-50% + ${midX}px), calc(-50% + ${midY}px), 0) scale(0.94)`, opacity: 1, offset: 0.45 },
        { transform: `translate3d(calc(-50% + ${dx}px), calc(-50% + ${dy}px), 0) scale(0.3)`, opacity: 0 },
      ],
      { duration: EXIT_FLIGHT_MS, easing: "cubic-bezier(0.32, 0, 0.2, 1)", fill: "forwards" },
    );
    finishTimer = window.setTimeout(() => cleanup(true), EXIT_FLIGHT_MS + 40);
  } else {
    cleanup(true);
  }

  return () => cleanup(false);
}

export interface UseExitingCardsOptions<T> {
  items: readonly T[];
  getId: (item: T) => string;
  getOutcomeKey?: (item: T) => string | null;
  getFlightLabel: (item: T) => string;
  outcomes?: Record<string, string>;
  classify: (rawState?: string | null) => ExitOutcome | null;
  hasProgressBar?: (item: T) => boolean;
  scopeKey: string | null;
  containerRef: RefObject<HTMLElement | null>;
  historyTargetRef?: RefObject<HTMLElement | null>;
  onHistoryHit?: () => void;
}

export function useExitingCards<T>({
  items,
  getId,
  getOutcomeKey,
  getFlightLabel,
  outcomes,
  classify,
  hasProgressBar,
  scopeKey,
  containerRef,
  historyTargetRef,
  onHistoryHit,
}: UseExitingCardsOptions<T>) {
  const [exiting, setExiting] = useState<ExitingCardEntry<T>[]>([]);
  const exitingRef = useRef<ExitingCardEntry<T>[]>([]);
  exitingRef.current = exiting;

  const prevItemsRef = useRef<readonly T[]>([]);
  const prevScopeRef = useRef<string | null>(null);
  const timersRef = useRef<Map<string, number[]>>(new Map());
  const activeFlightsRef = useRef<Map<string, () => void>>(new Map());
  const pendingFlipRef = useRef<Map<string, DOMRect> | null>(null);
  const onHistoryHitRef = useRef(onHistoryHit);
  onHistoryHitRef.current = onHistoryHit;
  const getFlightLabelRef = useRef(getFlightLabel);
  getFlightLabelRef.current = getFlightLabel;

  const clearAllEffects = () => {
    clearTimerMap(timersRef.current);
    for (const cancel of activeFlightsRef.current.values()) cancel();
    activeFlightsRef.current.clear();
    pendingFlipRef.current = null;
  };

  useLayoutEffect(() => {
    if (pendingFlipRef.current) {
      const before = pendingFlipRef.current;
      pendingFlipRef.current = null;
      playFlipGlides(containerRef.current, before);
    }
  });

  useLayoutEffect(() => {
    const prevScope = prevScopeRef.current;
    const prevItems = prevItemsRef.current;
    prevScopeRef.current = scopeKey;
    prevItemsRef.current = items;

    if (prevScope !== scopeKey) {
      clearAllEffects();
      if (exitingRef.current.length > 0) setExiting([]);
      return;
    }

    if (scopeKey === null) return;

    const liveIds = new Set(items.map(getId));
    let changed = false;
    let nextExiting = exitingRef.current;

    // Drop any exiting card whose id reappeared in the live list.
    if (nextExiting.some(e => liveIds.has(e.id))) {
      nextExiting = nextExiting.filter(e => {
        if (liveIds.has(e.id)) {
          clearTimerKey(timersRef.current, e.id);
          return false;
        }
        return true;
      });
      changed = true;
    }

    const existingIds = new Set(nextExiting.map(e => e.id));
    const removed = diffRemovedItems({
      prevItems,
      nextItems: items,
      getId,
      getOutcomeKey,
      outcomes,
      classify,
      prevScopeKey: prevScope,
      nextScopeKey: scopeKey,
    }).filter(r => !existingIds.has(r.id));

    if (removed.length > 0) {
      const activeFlights = activeFlightsRef.current.size + nextExiting.filter(e => e.flyPill).length;
      const planned = planExitBatch(removed, activeFlights, hasProgressBar);
      const reduced = prefersReducedMotion();

      if (reduced) {
        if (planned.some(p => p.outcome === "succeeded")) onHistoryHitRef.current?.();
      } else {
        const addedEntries: ExitingCardEntry<T>[] = planned.map(p => ({
          id: p.id,
          item: p.item,
          outcome: p.outcome,
          phase: p.fillFirst ? "filling" : "overlay",
          flyPill: p.flyPill,
          prevIndex: p.prevIndex,
        }));
        nextExiting = [...nextExiting, ...addedEntries];
        changed = true;

        for (const p of planned) {
          const entryTimers: number[] = [];
          const removeWithFlip = (notifyHit: boolean) => {
            pendingFlipRef.current = captureSiblingRects(containerRef.current, p.id);
            setExiting(curr => curr.filter(e => e.id !== p.id));
            clearTimerKey(timersRef.current, p.id);
            if (notifyHit) onHistoryHitRef.current?.();
          };

          const fillDelay = p.fillFirst ? EXIT_FILL_MS : 0;
          if (p.fillFirst) {
            const tFill = window.setTimeout(() => {
              setExiting(curr => curr.map(e => (e.id === p.id && e.phase === "filling" ? { ...e, phase: "overlay" } : e)));
            }, p.staggerMs + EXIT_FILL_MS);
            entryTimers.push(tFill);
          }

          const tOverlay = window.setTimeout(() => {
            const container = containerRef.current;
            const target = historyTargetRef?.current ?? null;
            const selector = `[data-exit-key="${escapeAttrValue(p.id)}"]`;
            const cardEl = container ? container.querySelector<HTMLElement>(selector) : null;

            if (p.outcome === "succeeded" && p.flyPill && cardEl && target && !prefersReducedMotion()) {
              let flightDone = false;
              const cancel = launchFlightPillToTarget(
                cardEl,
                target,
                getFlightLabelRef.current(p.item),
                () => onHistoryHitRef.current?.(),
                () => {
                  flightDone = true;
                  activeFlightsRef.current.delete(p.id);
                },
              );
              if (!flightDone) activeFlightsRef.current.set(p.id, cancel);
              removeWithFlip(false);
              return;
            }

            setExiting(curr => curr.map(e => (e.id === p.id ? { ...e, phase: "departing" } : e)));
            const tDepart = window.setTimeout(() => {
              removeWithFlip(p.outcome === "succeeded");
            }, EXIT_FAIL_FADE_MS);
            entryTimers.push(tDepart);
          }, p.staggerMs + fillDelay + EXIT_OVERLAY_MS);

          entryTimers.push(tOverlay);
          timersRef.current.set(p.id, entryTimers);
        }
      }
    }

    if (changed) setExiting(nextExiting);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [items, outcomes, scopeKey]);

  useLayoutEffect(() => () => clearAllEffects(), []);

  const mergedItems = useMemo(
    () => mergeVisibleWithExiting(items, exiting, getId),
    [items, exiting, getId],
  );

  const exitingMap = useMemo(() => {
    const map = new Map<string, ExitingCardEntry<T>>();
    for (const e of exiting) map.set(e.id, e);
    return map;
  }, [exiting]);

  return { mergedItems, exitingMap };
}

export function useInCardJobCompletion(params: {
  activeJobsBySession: ReadonlyMap<string, OpsJobRow[]>;
  activeSessionIds: ReadonlySet<string>;
  jobOutcomes?: Record<string, string>;
  scopeKey: string | null;
  onHistoryHit?: () => void;
}): ReadonlyMap<string, CompletedInCardJob> {
  const { activeJobsBySession, activeSessionIds, jobOutcomes, scopeKey, onHistoryHit } = params;
  const [completedMap, setCompletedMap] = useState<Map<string, CompletedInCardJob>>(() => new Map());
  const prevJobsRef = useRef<Map<string, OpsJobRow[]>>(new Map());
  const prevScopeRef = useRef<string | null>(null);
  const timersRef = useRef<Map<string, number[]>>(new Map());
  const onHistoryHitRef = useRef(onHistoryHit);
  onHistoryHitRef.current = onHistoryHit;

  useLayoutEffect(() => {
    const prevScope = prevScopeRef.current;
    const prevJobs = prevJobsRef.current;

    const snapshot = new Map<string, OpsJobRow[]>();
    for (const [sid, list] of activeJobsBySession.entries()) snapshot.set(sid, [...list]);
    prevScopeRef.current = scopeKey;
    prevJobsRef.current = snapshot;

    if (prevScope !== scopeKey) {
      clearTimerMap(timersRef.current);
      setCompletedMap(curr => (curr.size === 0 ? curr : new Map()));
      return;
    }

    if (scopeKey === null) return;

    const newlyCompleted: Array<{ sessionId: string; job: OpsJobRow; outcome: ExitOutcome }> = [];
    if (jobOutcomes) {
      for (const [sessionId, prevList] of prevJobs.entries()) {
        if (!activeSessionIds.has(sessionId)) continue;
        const currList = activeJobsBySession.get(sessionId) || [];
        const currIds = new Set(currList.map(j => j.id));
        for (const job of prevList) {
          if (currIds.has(job.id)) continue;
          const outcome = classifyJobOutcome(jobOutcomes[job.id]);
          if (!outcome) continue;
          newlyCompleted.push({ sessionId, job, outcome });
          break;
        }
      }
    }

    const staleSids: string[] = [];
    for (const sid of prevJobs.keys()) {
      if (!activeSessionIds.has(sid)) staleSids.push(sid);
    }

    const reduced = prefersReducedMotion();
    if (reduced) {
      for (const item of newlyCompleted) {
        if (item.outcome === "succeeded") onHistoryHitRef.current?.();
      }
      if (staleSids.length > 0) {
        for (const sid of staleSids) clearTimerKey(timersRef.current, sid);
        setCompletedMap(curr => {
          let dirty = false;
          const next = new Map(curr);
          for (const sid of staleSids) {
            if (next.delete(sid)) dirty = true;
          }
          return dirty ? next : curr;
        });
      }
      return;
    }

    for (const sid of staleSids) clearTimerKey(timersRef.current, sid);

    if (newlyCompleted.length > 0 || staleSids.length > 0) {
      setCompletedMap(curr => {
        let dirty = false;
        const next = new Map(curr);
        for (const sid of staleSids) {
          if (next.delete(sid)) dirty = true;
        }
        for (const item of newlyCompleted) {
          next.set(item.sessionId, {
            job: item.job,
            outcome: item.outcome,
            phase: item.outcome === "succeeded" ? "filling" : "flash",
          });
          dirty = true;
        }
        return dirty ? next : curr;
      });
    }

    for (const item of newlyCompleted) {
      clearTimerKey(timersRef.current, item.sessionId);
      const fillFirst = item.outcome === "succeeded";
      const fillDelay = fillFirst ? IN_CARD_JOB_FILL_MS : 0;
      const entryTimers: number[] = [];

      if (fillFirst) {
        const tFlash = window.setTimeout(() => {
          setCompletedMap(m => {
            const cur = m.get(item.sessionId);
            if (!cur || cur.job.id !== item.job.id || cur.phase !== "filling") return m;
            const copy = new Map(m);
            copy.set(item.sessionId, { ...cur, phase: "flash" });
            return copy;
          });
        }, IN_CARD_JOB_FILL_MS);
        entryTimers.push(tFlash);
      }

      const tCollapse = window.setTimeout(() => {
        setCompletedMap(m => {
          const cur = m.get(item.sessionId);
          if (!cur || cur.job.id !== item.job.id) return m;
          const copy = new Map(m);
          copy.set(item.sessionId, { ...cur, phase: "collapsing" });
          return copy;
        });
        if (item.outcome === "succeeded") onHistoryHitRef.current?.();
      }, fillDelay + IN_CARD_JOB_HOLD_MS);

      const tClear = window.setTimeout(() => {
        setCompletedMap(m => {
          const cur = m.get(item.sessionId);
          if (!cur || cur.job.id !== item.job.id) return m;
          const copy = new Map(m);
          copy.delete(item.sessionId);
          return copy;
        });
        timersRef.current.delete(item.sessionId);
      }, fillDelay + IN_CARD_JOB_HOLD_MS + IN_CARD_JOB_COLLAPSE_MS);

      entryTimers.push(tCollapse, tClear);
      timersRef.current.set(item.sessionId, entryTimers);
    }
  }, [activeJobsBySession, activeSessionIds, jobOutcomes, scopeKey]);

  useLayoutEffect(() => () => clearTimerMap(timersRef.current), []);

  return completedMap;
}
