import { useLayoutEffect, useMemo, useRef, useState, type RefObject } from "react";
import { middleTruncate } from "../format";
import { prefersReducedMotion } from "../mathCore";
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

export interface RemovedExitCandidate<T> { id: string; item: T; outcome: ExitOutcome; prevIndex: number; }
export interface PlannedExitEntry<T> extends RemovedExitCandidate<T> { staggerMs: number; flyPill: boolean; fillFirst: boolean; }
export interface ExitingCardEntry<T> { id: string; item: T; outcome: ExitOutcome; phase: ExitPhase; flyPill: boolean; prevIndex: number; }
export interface CompletedInCardJob { job: OpsJobRow; outcome: ExitOutcome; phase: "filling" | "flash" | "collapsing"; }

export function classifySessionOutcome(rawState?: string | null): ExitOutcome | null {
  const s = (rawState || "").trim().toLowerCase();
  return s === "completed" ? "succeeded" : s === "aborted" ? "cancelled" : null;
}

export function classifyJobOutcome(rawState?: string | null): ExitOutcome | null {
  const s = (rawState || "").trim().toLowerCase();
  return s === "passed" ? "succeeded" : s === "failed" || s === "resource_failed" ? "failed" : s === "cancelled" ? "cancelled" : null;
}

export function diffRemovedItems<T>(params: {
  prevItems: readonly T[]; nextItems: readonly T[]; getId: (item: T) => string; getOutcomeKey?: (item: T) => string | null;
  outcomes?: Record<string, string>; classify: (rawState?: string | null) => ExitOutcome | null;
  prevScopeKey: string | null; nextScopeKey: string | null;
}): RemovedExitCandidate<T>[] {
  const { prevItems, nextItems, getId, getOutcomeKey, outcomes, classify, prevScopeKey, nextScopeKey } = params;
  if (prevScopeKey === null || nextScopeKey === null || prevScopeKey !== nextScopeKey || !outcomes || prevItems.length === 0) return [];
  const nextIds = new Set(nextItems.map(getId));
  const out: RemovedExitCandidate<T>[] = [];
  for (let i = 0; i < prevItems.length; i++) {
    const item = prevItems[i]!;
    const id = getId(item);
    if (nextIds.has(id)) continue;
    const outcomeKey = getOutcomeKey ? getOutcomeKey(item) : id;
    const outcome = outcomeKey ? classify(outcomes[outcomeKey]) : null;
    if (outcome) out.push({ id, item, outcome, prevIndex: i });
  }
  return out;
}

export function planExitBatch<T>(removed: readonly RemovedExitCandidate<T>[], activeFlightCount: number, hasProgressBar?: (item: T) => boolean): PlannedExitEntry<T>[] {
  let succeededRank = 0;
  return removed.map((entry, idx) => {
    const ok = entry.outcome === "succeeded";
    const flyPill = ok && activeFlightCount + succeededRank < MAX_CONCURRENT_FLIGHT_PILLS;
    if (ok) succeededRank += 1;
    return { ...entry, staggerMs: idx * EXIT_STAGGER_MS, flyPill, fillFirst: ok && Boolean(hasProgressBar?.(entry.item)) };
  });
}

export function mergeVisibleWithExiting<T>(liveItems: readonly T[], exiting: ReadonlyArray<Pick<ExitingCardEntry<T>, "id" | "item" | "prevIndex">>, getId: (item: T) => string): T[] {
  if (exiting.length === 0) return liveItems as T[];
  const liveIds = new Set(liveItems.map(getId));
  const pending = exiting.filter(e => !liveIds.has(e.id)).sort((a, b) => a.prevIndex - b.prevIndex);
  if (pending.length === 0) return liveItems as T[];
  const out = [...liveItems];
  for (const entry of pending) out.splice(Math.max(0, Math.min(entry.prevIndex, out.length)), 0, entry.item);
  return out;
}

function clearTimerKey(map: Map<string, number[]>, key: string): void {
  const list = map.get(key);
  if (!list) return;
  for (const tid of list) window.clearTimeout(tid);
  map.delete(key);
}

function clearTimerMap(map: Map<string, number[]>): void {
  for (const list of map.values()) for (const tid of list) window.clearTimeout(tid);
  map.clear();
}

export { prefersReducedMotion };

const escapeAttrValue = (value: string) => value.replace(/\\/g, "\\\\").replace(/"/g, '\\"');

export function captureSiblingRects(container: HTMLElement | null, excludeKey: string): Map<string, DOMRect> {
  const map = new Map<string, DOMRect>();
  if (!container) return map;
  for (const el of container.querySelectorAll<HTMLElement>("[data-exit-key]")) {
    const key = el.dataset.exitKey;
    if (key && key !== excludeKey) map.set(key, el.getBoundingClientRect());
  }
  return map;
}

export function playFlipGlides(container: HTMLElement | null, beforeMap: Map<string, DOMRect>): void {
  if (!container || beforeMap.size === 0 || prefersReducedMotion()) return;
  for (const el of container.querySelectorAll<HTMLElement>("[data-exit-key]")) {
    const prev = el.dataset.exitKey ? beforeMap.get(el.dataset.exitKey) : undefined;
    if (!prev || typeof el.animate !== "function") continue;
    const next = el.getBoundingClientRect();
    const dx = prev.left - next.left, dy = prev.top - next.top;
    if (Math.abs(dx) < 0.5 && Math.abs(dy) < 0.5) continue;
    el.animate([{ transform: `translate3d(${dx}px, ${dy}px, 0)` }, { transform: "translate3d(0, 0, 0)" }], { duration: 280, easing: "cubic-bezier(0.22, 1, 0.36, 1)" });
  }
}

export function launchFlightPillToTarget(cardEl: HTMLElement, targetEl: HTMLElement, label: string, onArrive?: () => void, onDone?: () => void): () => void {
  const cRect = cardEl.getBoundingClientRect(), tRect = targetEl.getBoundingClientRect();
  if (cRect.width === 0 || tRect.width === 0) { onArrive?.(); onDone?.(); return () => undefined; }
  const startCx = cRect.left + cRect.width * 0.5, startCy = cRect.top + cRect.height * 0.5;
  const dx = tRect.left + tRect.width * 0.5 - startCx, dy = tRect.top + tRect.height * 0.5 - startCy;
  const midX = dx * 0.52, midY = Math.min(dy * 0.35, -24);
  const pill = document.createElement("div");
  pill.className = "dc-flight-pill vlm-mono";
  pill.setAttribute("aria-hidden", "true");
  pill.style.left = `${startCx}px`;
  pill.style.top = `${startCy}px`;
  const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
  for (const [k, v] of [["width", "12"], ["height", "12"], ["viewBox", "0 0 20 20"], ["fill", "none"], ["stroke", "currentColor"], ["stroke-width", "2.6"], ["stroke-linecap", "round"], ["stroke-linejoin", "round"]] as const) svg.setAttribute(k, v);
  const path = document.createElementNS("http://www.w3.org/2000/svg", "path");
  path.setAttribute("d", "M4 10.5l4 4 8-8.5");
  svg.appendChild(path);
  const text = document.createElement("span");
  text.textContent = middleTruncate(label, 18);
  pill.append(svg, text);
  document.body.appendChild(pill);
  let cleaned = false, anim: Animation | null = null, arriveTimer: number | null = null, finishTimer: number | null = null;
  const cleanup = (notifyDone: boolean) => {
    if (cleaned) return;
    cleaned = true;
    if (arriveTimer != null) window.clearTimeout(arriveTimer);
    if (finishTimer != null) window.clearTimeout(finishTimer);
    if (anim) try { anim.cancel(); } catch { /* ignore */ }
    pill.remove();
    if (notifyDone) onDone?.();
  };
  arriveTimer = window.setTimeout(() => { if (!cleaned) onArrive?.(); }, Math.round(EXIT_FLIGHT_MS * 0.84));
  if (typeof pill.animate === "function") {
    anim = pill.animate([
      { transform: "translate3d(-50%, -50%, 0) scale(1.12)", opacity: 0.96 },
      { transform: `translate3d(calc(-50% + ${midX}px), calc(-50% + ${midY}px), 0) scale(0.94)`, opacity: 1, offset: 0.45 },
      { transform: `translate3d(calc(-50% + ${dx}px), calc(-50% + ${dy}px), 0) scale(0.3)`, opacity: 0 },
    ], { duration: EXIT_FLIGHT_MS, easing: "cubic-bezier(0.32, 0, 0.2, 1)", fill: "forwards" });
    finishTimer = window.setTimeout(() => cleanup(true), EXIT_FLIGHT_MS + 40);
  } else cleanup(true);
  return () => cleanup(false);
}

export interface UseExitingCardsOptions<T> {
  items: readonly T[]; getId: (item: T) => string; getOutcomeKey?: (item: T) => string | null; getFlightLabel: (item: T) => string;
  outcomes?: Record<string, string>; classify: (rawState?: string | null) => ExitOutcome | null; hasProgressBar?: (item: T) => boolean;
  scopeKey: string | null; containerRef: RefObject<HTMLElement | null>; historyTargetRef?: RefObject<HTMLElement | null>; onHistoryHit?: () => void;
}

export function useExitingCards<T>({
  items, getId, getOutcomeKey, getFlightLabel, outcomes, classify, hasProgressBar, scopeKey, containerRef, historyTargetRef, onHistoryHit,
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
    const prevScope = prevScopeRef.current, prevItems = prevItemsRef.current;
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
        if (liveIds.has(e.id)) { clearTimerKey(timersRef.current, e.id); return false; }
        return true;
      });
      changed = true;
    }
    const existingIds = new Set(nextExiting.map(e => e.id));
    const removed = diffRemovedItems({ prevItems, nextItems: items, getId, getOutcomeKey, outcomes, classify, prevScopeKey: prevScope, nextScopeKey: scopeKey }).filter(r => !existingIds.has(r.id));
    if (removed.length > 0) {
      const activeFlights = activeFlightsRef.current.size + nextExiting.filter(e => e.flyPill).length;
      const planned = planExitBatch(removed, activeFlights, hasProgressBar);
      if (prefersReducedMotion()) {
        if (planned.some(p => p.outcome === "succeeded")) onHistoryHitRef.current?.();
      } else {
        nextExiting = [...nextExiting, ...planned.map(p => ({ id: p.id, item: p.item, outcome: p.outcome, phase: (p.fillFirst ? "filling" : "overlay") as ExitPhase, flyPill: p.flyPill, prevIndex: p.prevIndex }))];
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
          if (p.fillFirst) entryTimers.push(window.setTimeout(() => {
            setExiting(curr => curr.map(e => (e.id === p.id && e.phase === "filling" ? { ...e, phase: "overlay" } : e)));
          }, p.staggerMs + EXIT_FILL_MS));
          entryTimers.push(window.setTimeout(() => {
            const container = containerRef.current, target = historyTargetRef?.current ?? null;
            const cardEl = container ? container.querySelector<HTMLElement>(`[data-exit-key="${escapeAttrValue(p.id)}"]`) : null;
            if (p.outcome === "succeeded" && p.flyPill && cardEl && target && !prefersReducedMotion()) {
              let flightDone = false;
              const cancel = launchFlightPillToTarget(cardEl, target, getFlightLabelRef.current(p.item), () => onHistoryHitRef.current?.(), () => { flightDone = true; activeFlightsRef.current.delete(p.id); });
              if (!flightDone) activeFlightsRef.current.set(p.id, cancel);
              removeWithFlip(false);
              return;
            }
            setExiting(curr => curr.map(e => (e.id === p.id ? { ...e, phase: "departing" } : e)));
            entryTimers.push(window.setTimeout(() => removeWithFlip(p.outcome === "succeeded"), EXIT_FAIL_FADE_MS));
          }, p.staggerMs + fillDelay + EXIT_OVERLAY_MS));
          timersRef.current.set(p.id, entryTimers);
        }
      }
    }
    if (changed) setExiting(nextExiting);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [items, outcomes, scopeKey]);
  useLayoutEffect(() => () => clearAllEffects(), []);
  const mergedItems = useMemo(() => mergeVisibleWithExiting(items, exiting, getId), [items, exiting, getId]);
  const exitingMap = useMemo(() => new Map(exiting.map(e => [e.id, e])), [exiting]);
  return { mergedItems, exitingMap };
}

export function useInCardJobCompletion(params: {
  activeJobsBySession: ReadonlyMap<string, OpsJobRow[]>; activeSessionIds: ReadonlySet<string>;
  jobOutcomes?: Record<string, string>; scopeKey: string | null; onHistoryHit?: () => void;
}): ReadonlyMap<string, CompletedInCardJob> {
  const { activeJobsBySession, activeSessionIds, jobOutcomes, scopeKey, onHistoryHit } = params;
  const [completedMap, setCompletedMap] = useState<Map<string, CompletedInCardJob>>(() => new Map());
  const prevJobsRef = useRef<Map<string, OpsJobRow[]>>(new Map());
  const prevScopeRef = useRef<string | null>(null);
  const timersRef = useRef<Map<string, number[]>>(new Map());
  const onHistoryHitRef = useRef(onHistoryHit);
  onHistoryHitRef.current = onHistoryHit;
  useLayoutEffect(() => {
    const prevScope = prevScopeRef.current, prevJobs = prevJobsRef.current;
    prevScopeRef.current = scopeKey;
    prevJobsRef.current = new Map([...activeJobsBySession.entries()].map(([sid, list]) => [sid, [...list]]));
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
        const currIds = new Set((activeJobsBySession.get(sessionId) || []).map(j => j.id));
        for (const job of prevList) {
          if (currIds.has(job.id)) continue;
          const outcome = classifyJobOutcome(jobOutcomes[job.id]);
          if (outcome) { newlyCompleted.push({ sessionId, job, outcome }); break; }
        }
      }
    }
    const staleSids = [...prevJobs.keys()].filter(sid => !activeSessionIds.has(sid));
    for (const sid of staleSids) clearTimerKey(timersRef.current, sid);
    const patchJobPhase = (sessionId: string, jobId: string, phase: CompletedInCardJob["phase"] | null, onlyFrom?: CompletedInCardJob["phase"]) => {
      setCompletedMap(m => {
        const cur = m.get(sessionId);
        if (!cur || cur.job.id !== jobId || (onlyFrom && cur.phase !== onlyFrom)) return m;
        const copy = new Map(m);
        if (phase === null) copy.delete(sessionId); else copy.set(sessionId, { ...cur, phase });
        return copy;
      });
    };
    if (prefersReducedMotion()) {
      for (const item of newlyCompleted) if (item.outcome === "succeeded") onHistoryHitRef.current?.();
      if (staleSids.length > 0) setCompletedMap(curr => {
        const next = new Map(curr);
        let dirty = false;
        for (const sid of staleSids) if (next.delete(sid)) dirty = true;
        return dirty ? next : curr;
      });
      return;
    }
    if (newlyCompleted.length > 0 || staleSids.length > 0) {
      setCompletedMap(curr => {
        const next = new Map(curr);
        let dirty = false;
        for (const sid of staleSids) if (next.delete(sid)) dirty = true;
        for (const item of newlyCompleted) {
          next.set(item.sessionId, { job: item.job, outcome: item.outcome, phase: item.outcome === "succeeded" ? "filling" : "flash" });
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
      if (fillFirst) entryTimers.push(window.setTimeout(() => patchJobPhase(item.sessionId, item.job.id, "flash", "filling"), IN_CARD_JOB_FILL_MS));
      entryTimers.push(
        window.setTimeout(() => { patchJobPhase(item.sessionId, item.job.id, "collapsing"); if (item.outcome === "succeeded") onHistoryHitRef.current?.(); }, fillDelay + IN_CARD_JOB_HOLD_MS),
        window.setTimeout(() => { patchJobPhase(item.sessionId, item.job.id, null); timersRef.current.delete(item.sessionId); }, fillDelay + IN_CARD_JOB_HOLD_MS + IN_CARD_JOB_COLLAPSE_MS),
      );
      timersRef.current.set(item.sessionId, entryTimers);
    }
  }, [activeJobsBySession, activeSessionIds, jobOutcomes, scopeKey]);
  useLayoutEffect(() => () => clearTimerMap(timersRef.current), []);
  return completedMap;
}
