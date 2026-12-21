import { useCallback, useEffect, useRef, useState, type PointerEvent as ReactPointerEvent } from "react";
import { bindTouchAndWindowReset, clampPinchRatio, MultiTouchTracker } from "./pointerGestures";

export interface PanZoomState {
  x: number;
  y: number;
  scale: number;
}

export function usePanZoom2D({
  enabled,
  initialPan,
  minScale = 0.14,
  maxScale = 2.4,
}: {
  enabled: boolean;
  initialPan: PanZoomState;
  minScale?: number;
  maxScale?: number;
}) {
  const wrapRef = useRef<HTMLDivElement | null>(null);
  const [pan, setPan] = useState<PanZoomState>(initialPan);
  const trackerRef = useRef<MultiTouchTracker>(new MultiTouchTracker());
  const dragRef = useRef({
    active: false,
    captured: false,
    pointerId: -1,
    sx: 0,
    sy: 0,
    px: 0,
    py: 0,
    moved: false,
  });

  useEffect(() => {
    if (!enabled) return;
    const el = wrapRef.current;
    if (!el) return;
    const tracker = trackerRef.current;

    const clearPointers = () => {
      tracker.clear();
      dragRef.current.active = false;
      dragRef.current.captured = false;
    };

    return bindTouchAndWindowReset(el, {
      onWheel: (e: WheelEvent) => {
        e.preventDefault();
        e.stopPropagation();
        const rect = el.getBoundingClientRect();
        const mx = e.clientX - rect.left;
        const my = e.clientY - rect.top;
        const factor = Math.exp(-Math.max(-180, Math.min(180, e.deltaY)) * 0.0014);
        setPan(prev => {
          const nextScale = Math.max(minScale, Math.min(maxScale, prev.scale * factor));
          const ratio = nextScale / prev.scale;
          return {
            scale: nextScale,
            x: mx - (mx - prev.x) * ratio,
            y: my - (my - prev.y) * ratio,
          };
        });
      },
      onWindowPointerEnd: (e: PointerEvent) => {
        if (!tracker.delete(e.pointerId)) return;
        if (tracker.size >= 2) {
          tracker.resetPinchAnchor();
          return;
        }
        if (tracker.size === 0) clearPointers();
      },
      onReset: clearPointers,
    });
  }, [enabled, minScale, maxScale]);

  const onPointerDown = (e: ReactPointerEvent<HTMLDivElement>) => {
    if ((e.target as HTMLElement).closest("button")) return;
    if (e.pointerType === "touch") e.preventDefault();
    const tracker = trackerRef.current;
    tracker.set(e.pointerId, e.clientX, e.clientY);
    if (tracker.size >= 2) {
      tracker.hadMultiTouch = true;
      dragRef.current.active = false;
      dragRef.current.moved = true;
      tracker.resetPinchAnchor();
      return;
    }
    tracker.hadMultiTouch = false;
    dragRef.current = {
      active: true,
      captured: false,
      pointerId: e.pointerId,
      sx: e.clientX,
      sy: e.clientY,
      px: pan.x,
      py: pan.y,
      moved: false,
    };
  };

  const onPointerMove = (e: ReactPointerEvent<HTMLDivElement>) => {
    const tracker = trackerRef.current;
    if (tracker.has(e.pointerId)) {
      tracker.set(e.pointerId, e.clientX, e.clientY);
    }
    if (tracker.size >= 2) {
      const step = tracker.stepPinch();
      if (step && step.prevDist >= 10 && step.curDist >= 10) {
        const rect = e.currentTarget.getBoundingClientRect();
        const mx = step.curMidX - rect.left;
        const my = step.curMidY - rect.top;
        const rawRatio = clampPinchRatio(step.curDist / step.prevDist);
        setPan(prev => {
          const nextScale = Math.max(minScale, Math.min(maxScale, prev.scale * rawRatio));
          const ratio = nextScale / prev.scale;
          return {
            scale: nextScale,
            x: mx - (mx - (prev.x + step.mdx)) * ratio,
            y: my - (my - (prev.y + step.mdy)) * ratio,
          };
        });
      }
      return;
    }
    if (tracker.hadMultiTouch || !dragRef.current.active || dragRef.current.pointerId !== e.pointerId) {
      return;
    }
    const dx = e.clientX - dragRef.current.sx;
    const dy = e.clientY - dragRef.current.sy;
    if (!dragRef.current.moved && Math.hypot(dx, dy) <= 4) return;
    if (!dragRef.current.captured && e.pointerType !== "touch") {
      try {
        e.currentTarget.setPointerCapture(e.pointerId);
        dragRef.current.captured = true;
      } catch {
        // ignore capture error
      }
    }
    dragRef.current.moved = true;
    setPan(prev => ({ ...prev, x: dragRef.current.px + dx, y: dragRef.current.py + dy }));
  };

  const onPointerUp = (e: ReactPointerEvent<HTMLDivElement>) => {
    const tracker = trackerRef.current;
    tracker.delete(e.pointerId);
    if (dragRef.current.captured && e.currentTarget.hasPointerCapture(e.pointerId)) {
      try {
        e.currentTarget.releasePointerCapture(e.pointerId);
      } catch {
        // ignore
      }
    }
    if (tracker.size >= 2) {
      tracker.resetPinchAnchor();
      return;
    }
    dragRef.current.active = false;
    dragRef.current.captured = false;
    tracker.prevDist = 0;
    if (tracker.size === 0) {
      tracker.hadMultiTouch = false;
    }
  };

  const zoomIn = useCallback(() => {
    setPan(p => ({ ...p, scale: Math.min(maxScale, p.scale * 1.2) }));
  }, [maxScale]);

  const zoomOut = useCallback(() => {
    setPan(p => ({ ...p, scale: Math.max(minScale, p.scale / 1.2) }));
  }, [minScale]);

  return { wrapRef, pan, setPan, dragRef, onPointerDown, onPointerMove, onPointerUp, zoomIn, zoomOut };
}
