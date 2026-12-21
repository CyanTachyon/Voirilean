export interface PointerPoint {
  x: number;
  y: number;
}

export interface PinchStep {
  prevDist: number;
  curDist: number;
  curMidX: number;
  curMidY: number;
  mdx: number;
  mdy: number;
}

/**
 * Low-level multi-pointer & pinch-anchor tracker shared across 2D pan-zoom
 * canvases (`usePanZoom2D`) and 3D orbital viewports (`CosmosCanvas`, `LeanConstellation3D`).
 */
export class MultiTouchTracker {
  readonly pointers = new Map<number, PointerPoint>();
  hadMultiTouch = false;
  prevDist = 0;
  prevMidX = 0;
  prevMidY = 0;

  get size(): number {
    return this.pointers.size;
  }

  has(pointerId: number): boolean {
    return this.pointers.has(pointerId);
  }

  set(pointerId: number, x: number, y: number): number {
    this.pointers.set(pointerId, { x, y });
    return this.pointers.size;
  }

  delete(pointerId: number): boolean {
    return this.pointers.delete(pointerId);
  }

  firstPoint(): PointerPoint | undefined {
    return this.pointers.values().next().value;
  }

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
    const step: PinchStep = {
      prevDist: this.prevDist,
      curDist,
      curMidX,
      curMidY,
      mdx: curMidX - this.prevMidX,
      mdy: curMidY - this.prevMidY,
    };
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
export function bindTouchAndWindowReset(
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
