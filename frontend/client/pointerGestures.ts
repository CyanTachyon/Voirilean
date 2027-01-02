export interface PointerPoint { x: number; y: number; }

export interface PinchStep { prevDist: number; curDist: number; curMidX: number; curMidY: number; mdx: number; mdy: number; }

/**
 * Low-level multi-pointer & pinch-anchor tracker shared across 2D pan-zoom
 * canvases and 3D orbital viewports (`CosmosCanvas`, `LeanConstellation3D`).
 */
export class MultiTouchTracker {
  readonly pointers = new Map<number, PointerPoint>();
  hadMultiTouch = false;
  prevDist = 0;
  prevMidX = 0;
  prevMidY = 0;

  get size(): number { return this.pointers.size; }
  has(pointerId: number): boolean { return this.pointers.has(pointerId); }
  set(pointerId: number, x: number, y: number): number { this.pointers.set(pointerId, { x, y }); return this.pointers.size; }
  delete(pointerId: number): boolean { return this.pointers.delete(pointerId); }
  firstPoint(): PointerPoint | undefined { return this.pointers.values().next().value; }

  resetPinchAnchor(): void {
    if (this.pointers.size < 2) {
      this.prevDist = 0;
      return;
    }
    const pts = [...this.pointers.values()];
    this.prevDist = Math.hypot(pts[0].x - pts[1].x, pts[0].y - pts[1].y);
    this.prevMidX = (pts[0].x + pts[1].x) * 0.5;
    this.prevMidY = (pts[0].y + pts[1].y) * 0.5;
  }

  stepPinch(): PinchStep | null {
    if (this.pointers.size < 2) return null;
    const pts = [...this.pointers.values()];
    const curDist = Math.hypot(pts[0].x - pts[1].x, pts[0].y - pts[1].y);
    const curMidX = (pts[0].x + pts[1].x) * 0.5;
    const curMidY = (pts[0].y + pts[1].y) * 0.5;
    const step: PinchStep = { prevDist: this.prevDist, curDist, curMidX, curMidY, mdx: curMidX - this.prevMidX, mdy: curMidY - this.prevMidY };
    this.prevDist = curDist;
    this.prevMidX = curMidX;
    this.prevMidY = curMidY;
    return step;
  }

  clear(): void {
    this.pointers.clear();
    this.hadMultiTouch = false;
    this.prevDist = 0;
  }
}

export function clampPinchRatio(ratio: number): number {
  return Math.max(0.85, Math.min(1.18, ratio));
}

export interface PanZoom2D { x: number; y: number; scale: number; }

export function computeZoomAround(
  prev: PanZoom2D,
  mx: number,
  my: number,
  factor: number,
  minScale: number,
  maxScale: number,
  dx = 0,
  dy = 0,
): PanZoom2D {
  const scale = Math.max(minScale, Math.min(maxScale, prev.scale * factor));
  const ratio = scale / prev.scale;
  return { scale, x: mx - (mx - (prev.x + dx)) * ratio, y: my - (my - (prev.y + dy)) * ratio };
}

export function createDoubleTapDetector(windowMs = 340) {
  let lastAt = 0;
  let lastId: string | null = null;
  return (id: string | null): boolean => {
    const now = performance.now();
    const hit = Boolean(id && lastId === id && now - lastAt < windowMs);
    lastAt = now;
    lastId = id;
    return hit;
  };
}

export function createPanZoom2DController(opts: {
  minScale: number | (() => number);
  maxScale: number;
  getPan: () => PanZoom2D;
  setPan: (next: PanZoom2D) => void;
  onCancelAnim?: () => void;
  onDragMove?: () => void;
  onHoverMove?: (e: PointerEvent) => void;
  onClick?: (e: PointerEvent) => void;
  onDragEnd?: () => void;
  onWheel?: (e: WheelEvent, el: HTMLElement) => void;
  onPointerLeave?: () => void;
}) {
  const minScaleOf = () => (typeof opts.minScale === "function" ? opts.minScale() : opts.minScale);
  const tracker = new MultiTouchTracker();
  const drag = { active: false, captured: false, pointerId: -1, sx: 0, sy: 0, px: 0, py: 0, moved: false };
  const clear = () => {
    tracker.clear();
    drag.active = false;
    drag.captured = false;
  };
  return {
    drag,
    bind(el: HTMLElement) {
      const cleanupTouch = bindTouchAndWindowReset(el, {
        blockAuxAndContextMenu: true,
        onWheel: (e: WheelEvent) => {
          if (opts.onWheel) { opts.onWheel(e, el); return; }
          e.preventDefault();
          e.stopPropagation();
          opts.onCancelAnim?.();
          const r = el.getBoundingClientRect();
          const factor = Math.exp(-Math.max(-180, Math.min(180, e.deltaY)) * 0.0014);
          opts.setPan(computeZoomAround(opts.getPan(), e.clientX - r.left, e.clientY - r.top, factor, minScaleOf(), opts.maxScale));
        },
        onWindowPointerEnd: (e: PointerEvent) => {
          if (!tracker.delete(e.pointerId)) return;
          if (tracker.size >= 2) tracker.resetPinchAnchor();
          else if (tracker.size === 0) clear();
        },
        onReset: clear,
      });
      if (!opts.onPointerLeave) return cleanupTouch;
      const onLeave = () => opts.onPointerLeave?.();
      el.addEventListener("pointerleave", onLeave);
      return () => {
        cleanupTouch();
        el.removeEventListener("pointerleave", onLeave);
      };
    },
    pointerDown(e: { target: EventTarget | null; pointerType: string; pointerId: number; clientX: number; clientY: number; preventDefault: () => void }) {
      if ((e.target as HTMLElement | null)?.closest("button")) return;
      if (e.pointerType === "touch") e.preventDefault();
      opts.onCancelAnim?.();
      tracker.set(e.pointerId, e.clientX, e.clientY);
      if (tracker.size >= 2) {
        tracker.hadMultiTouch = true;
        drag.active = false;
        drag.moved = true;
        tracker.resetPinchAnchor();
        return;
      }
      tracker.hadMultiTouch = false;
      const cur = opts.getPan();
      Object.assign(drag, { active: true, captured: false, pointerId: e.pointerId, sx: e.clientX, sy: e.clientY, px: cur.x, py: cur.y, moved: false });
    },
    pointerMove(e: { currentTarget: HTMLElement; pointerType: string; pointerId: number; clientX: number; clientY: number; nativeEvent?: PointerEvent }) {
      if (tracker.has(e.pointerId)) tracker.set(e.pointerId, e.clientX, e.clientY);
      if (tracker.size >= 2) {
        const step = tracker.stepPinch();
        if (step && step.prevDist >= 10 && step.curDist >= 10) {
          opts.onCancelAnim?.();
          const r = e.currentTarget.getBoundingClientRect();
          opts.setPan(computeZoomAround(opts.getPan(), step.curMidX - r.left, step.curMidY - r.top, clampPinchRatio(step.curDist / step.prevDist), minScaleOf(), opts.maxScale, step.mdx, step.mdy));
        }
        return;
      }
      if (drag.active && drag.pointerId === e.pointerId && !tracker.hadMultiTouch) {
        const dx = e.clientX - drag.sx, dy = e.clientY - drag.sy;
        if (!drag.moved && Math.hypot(dx, dy) <= 4) return;
        if (!drag.captured && e.pointerType !== "touch") {
          try { e.currentTarget.setPointerCapture(e.pointerId); drag.captured = true; } catch { /* ignore */ }
        }
        drag.moved = true;
        opts.setPan({ ...opts.getPan(), x: drag.px + dx, y: drag.py + dy });
        opts.onDragMove?.();
        return;
      }
      if (e.pointerType !== "touch" && opts.onHoverMove) opts.onHoverMove((e.nativeEvent ?? e) as PointerEvent);
    },
    pointerUp(e: { currentTarget: HTMLElement; target: EventTarget | null; pointerId: number; clientX: number; clientY: number; nativeEvent?: PointerEvent }) {
      const wasDrag = drag.active && drag.pointerId === e.pointerId;
      const moved = drag.moved;
      tracker.delete(e.pointerId);
      if (drag.captured && e.currentTarget.hasPointerCapture(e.pointerId)) {
        try { e.currentTarget.releasePointerCapture(e.pointerId); } catch { /* ignore */ }
      }
      if (tracker.size >= 2) { tracker.resetPinchAnchor(); return; }
      const hadMulti = tracker.hadMultiTouch;
      drag.active = false;
      drag.captured = false;
      tracker.prevDist = 0;
      if (tracker.size === 0) tracker.hadMultiTouch = false;
      if (wasDrag && !moved && !hadMulti && !(e.target as HTMLElement | null)?.closest("button")) {
        opts.onClick?.((e.nativeEvent ?? e) as PointerEvent);
      }
      opts.onDragEnd?.();
    },
  };
}

export interface TouchWindowGuardsOptions {
  onWindowPointerEnd: (e: PointerEvent) => void;
  onReset: () => void;
  onWheel?: (e: WheelEvent) => void;
  onDblClick?: (e: MouseEvent) => void;
  blockAuxAndContextMenu?: boolean;
}

/**
 * Registers shared native touch-scroll/Safari-gesture guards, window pointer
 * cleanup, blur/visibilitychange reset, and optional wheel / dblclick / capture-phase
 * middle- & right-click blockers.
 */
function bindTouchAndWindowReset(
  el: HTMLElement,
  opts: TouchWindowGuardsOptions,
): () => void {
  const onTouchMoveBlock = (e: TouchEvent) => {
    if (e.cancelable) e.preventDefault();
  };
  const onGestureBlock = (e: Event) => {
    e.preventDefault();
  };
  const onVisibilityChange = () => {
    if (document.hidden) opts.onReset();
  };
  const onMouseBlock = (e: MouseEvent) => {
    if (e.button === 1 || e.button === 2) {
      e.preventDefault();
      e.stopPropagation();
    }
  };
  const onContextMenu = (e: MouseEvent) => {
    e.preventDefault();
    e.stopPropagation();
  };

  if (opts.onWheel) el.addEventListener("wheel", opts.onWheel, { passive: false });
  el.addEventListener("touchmove", onTouchMoveBlock, { passive: false });
  el.addEventListener("gesturestart", onGestureBlock, { passive: false });
  el.addEventListener("gesturechange", onGestureBlock, { passive: false });
  if (opts.onDblClick) el.addEventListener("dblclick", opts.onDblClick);
  if (opts.blockAuxAndContextMenu) {
    el.addEventListener("mousedown", onMouseBlock, { passive: false, capture: true });
    el.addEventListener("auxclick", onMouseBlock, { passive: false, capture: true });
    el.addEventListener("contextmenu", onContextMenu, { passive: false, capture: true });
  }
  window.addEventListener("pointerup", opts.onWindowPointerEnd);
  window.addEventListener("pointercancel", opts.onWindowPointerEnd);
  window.addEventListener("blur", opts.onReset);
  document.addEventListener("visibilitychange", onVisibilityChange);

  return () => {
    if (opts.onWheel) el.removeEventListener("wheel", opts.onWheel);
    el.removeEventListener("touchmove", onTouchMoveBlock);
    el.removeEventListener("gesturestart", onGestureBlock);
    el.removeEventListener("gesturechange", onGestureBlock);
    if (opts.onDblClick) el.removeEventListener("dblclick", opts.onDblClick);
    if (opts.blockAuxAndContextMenu) {
      el.removeEventListener("mousedown", onMouseBlock, { capture: true });
      el.removeEventListener("auxclick", onMouseBlock, { capture: true });
      el.removeEventListener("contextmenu", onContextMenu, { capture: true });
    }
    window.removeEventListener("pointerup", opts.onWindowPointerEnd);
    window.removeEventListener("pointercancel", opts.onWindowPointerEnd);
    window.removeEventListener("blur", opts.onReset);
    document.removeEventListener("visibilitychange", onVisibilityChange);
  };
}

export interface OrbitGestureHandlers {
  moveThreshold?: number;
  onRotate: (dx: number, dy: number) => void;
  onPan: (dx: number, dy: number) => void;
  onPinchZoom: (prevDist: number, curDist: number) => void;
  onWheel: (e: WheelEvent) => void;
  onHover?: (e: PointerEvent) => void;
  onPointerEnd?: (e: PointerEvent, wasClick: boolean) => void;
  onDblClick?: (e: MouseEvent) => void;
  onDragStateChange?: (dragging: boolean) => void;
}

/**
 * Shared 3D orbital viewport gesture binder (left-drag rotate, right/middle/Shift+left pan,
 * two-finger pinch zoom + midpoint pan, non-eager touch capture, capture-phase contextmenu/auxclick block).
 */
export function bindOrbitPointerGestures(
  el: HTMLElement,
  handlers: OrbitGestureHandlers,
): () => void {
  const tracker = new MultiTouchTracker();
  const moveThreshold = handlers.moveThreshold ?? 0;
  let dragMode: "none" | "rotate" | "pan" = "none";
  let movedDist = 0;
  let lastX = 0;
  let lastY = 0;

  const setDragMode = (next: "none" | "rotate" | "pan") => {
    if (dragMode !== next) {
      dragMode = next;
      handlers.onDragStateChange?.(next !== "none");
    }
  };

  const clearAllPointers = () => {
    tracker.clear();
    setDragMode("none");
  };

  const onPointerDown = (e: PointerEvent) => {
    if (e.pointerType === "touch") {
      e.preventDefault();
    } else if (e.button === 2 || e.button === 1) {
      e.preventDefault();
      e.stopPropagation();
    }
    if (e.pointerType !== "touch") {
      try {
        el.setPointerCapture(e.pointerId);
      } catch {
        // ignore synthetic or non-active pointer capture errors
      }
    }
    tracker.set(e.pointerId, e.clientX, e.clientY);
    if (tracker.size === 1) {
      tracker.hadMultiTouch = false;
      if (e.button === 2 || e.button === 1 || (e.button === 0 && (e.shiftKey || e.altKey))) {
        setDragMode("pan");
      } else if (e.button === 0 || e.pointerType === "touch") {
        setDragMode("rotate");
      } else {
        setDragMode("none");
      }
      movedDist = 0;
      lastX = e.clientX;
      lastY = e.clientY;
    } else {
      tracker.hadMultiTouch = true;
      setDragMode("none");
      movedDist = 999;
      tracker.resetPinchAnchor();
    }
  };

  const onPointerMove = (e: PointerEvent) => {
    if (tracker.has(e.pointerId)) {
      if (e.pointerType === "touch" && e.cancelable) e.preventDefault();
      tracker.set(e.pointerId, e.clientX, e.clientY);
    }
    if (tracker.size >= 2) {
      const step = tracker.stepPinch();
      if (step) {
        if (step.prevDist >= 10 && step.curDist >= 10) {
          handlers.onPinchZoom(step.prevDist, step.curDist);
        }
        if (step.prevDist > 0) {
          const mSpan = Math.hypot(step.mdx, step.mdy);
          if (mSpan > 0.25 && mSpan < 180) {
            handlers.onPan(step.mdx, step.mdy);
          }
        }
      }
      return;
    }
    if (tracker.size === 1 && tracker.hadMultiTouch) {
      lastX = e.clientX;
      lastY = e.clientY;
      return;
    }
    if (dragMode !== "none") {
      const dx = e.clientX - lastX;
      const dy = e.clientY - lastY;
      lastX = e.clientX;
      lastY = e.clientY;
      movedDist += Math.hypot(dx, dy);
      if (movedDist > moveThreshold) {
        if (dragMode === "rotate") {
          handlers.onRotate(dx, dy);
          el.style.cursor = "grabbing";
        } else {
          handlers.onPan(dx, dy);
          el.style.cursor = "move";
        }
      }
    } else {
      handlers.onHover?.(e);
    }
  };

  const onPointerUp = (e: PointerEvent) => {
    if (!tracker.delete(e.pointerId)) return;
    if (tracker.size >= 2) {
      tracker.resetPinchAnchor();
      return;
    }
    if (tracker.size === 1) {
      const rem = tracker.firstPoint()!;
      lastX = rem.x;
      lastY = rem.y;
      setDragMode("none");
      tracker.prevDist = 0;
      return;
    }
    const wasClick = !tracker.hadMultiTouch && dragMode === "rotate" && movedDist < 6 && e.type === "pointerup";
    setDragMode("none");
    tracker.hadMultiTouch = false;
    tracker.prevDist = 0;
    handlers.onPointerEnd?.(e, wasClick);
  };

  el.addEventListener("pointerdown", onPointerDown, { passive: false });
  el.addEventListener("pointermove", onPointerMove, { passive: false });
  el.addEventListener("pointerup", onPointerUp);
  el.addEventListener("pointercancel", onPointerUp);
  el.addEventListener("lostpointercapture", onPointerUp);

  const unbindGuards = bindTouchAndWindowReset(el, {
    onWindowPointerEnd: onPointerUp,
    onReset: clearAllPointers,
    onWheel: handlers.onWheel,
    onDblClick: handlers.onDblClick,
    blockAuxAndContextMenu: true,
  });

  return () => {
    el.removeEventListener("pointerdown", onPointerDown);
    el.removeEventListener("pointermove", onPointerMove);
    el.removeEventListener("pointerup", onPointerUp);
    el.removeEventListener("pointercancel", onPointerUp);
    el.removeEventListener("lostpointercapture", onPointerUp);
    unbindGuards();
  };
}

export interface Bounds2D { minX: number; maxX: number; minY: number; maxY: number; count: number; }

export function computeBounds2D(items: Iterable<{ x: number; y: number }>, nodeW: number, nodeH: number, centeredY = false): Bounds2D {
  let minX = Infinity, maxX = -Infinity, minY = Infinity, maxY = -Infinity, count = 0;
  const yOffTop = centeredY ? -nodeH * 0.5 : 0;
  const yOffBot = centeredY ? nodeH * 0.5 : nodeH;
  for (const item of items) {
    count++;
    if (item.x < minX) minX = item.x;
    if (item.x + nodeW > maxX) maxX = item.x + nodeW;
    if (item.y + yOffTop < minY) minY = item.y + yOffTop;
    if (item.y + yOffBot > maxY) maxY = item.y + yOffBot;
  }
  return { minX, maxX, minY, maxY, count };
}
