import { useCallback, useEffect, useRef, useState, type PointerEvent as ReactPointerEvent } from "react";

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
  const pointersRef = useRef<Map<number, { x: number; y: number }>>(new Map());
  const pinchRef = useRef({ hadMultiTouch: false, prevDist: 0, prevMidX: 0, prevMidY: 0 });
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

  const resetPinchAnchor = useCallback(() => {
    const pts = [...pointersRef.current.values()];
    if (pts.length < 2) {
      pinchRef.current.prevDist = 0;
      return;
    }
    pinchRef.current.prevDist = Math.hypot(pts[0].x - pts[1].x, pts[0].y - pts[1].y);
    pinchRef.current.prevMidX = (pts[0].x + pts[1].x) * 0.5;
    pinchRef.current.prevMidY = (pts[0].y + pts[1].y) * 0.5;
  }, []);

  useEffect(() => {
    if (!enabled) return;
    const el = wrapRef.current;
    if (!el) return;

    const onNativeWheel = (e: WheelEvent) => {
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
    };
    const onTouchMoveBlock = (e: TouchEvent) => {
      if (e.cancelable) e.preventDefault();
    };
    const onGestureBlock = (e: Event) => {
      e.preventDefault();
    };
    const clearPointers = () => {
      pointersRef.current.clear();
      dragRef.current.active = false;
      dragRef.current.captured = false;
      pinchRef.current.hadMultiTouch = false;
      pinchRef.current.prevDist = 0;
    };
    const onWindowPointerEnd = (e: PointerEvent) => {
      if (!pointersRef.current.delete(e.pointerId)) return;
      if (pointersRef.current.size >= 2) {
        resetPinchAnchor();
        return;
      }
      if (pointersRef.current.size === 0) clearPointers();
    };
    const onVisChange = () => {
      if (document.hidden) clearPointers();
    };

    el.addEventListener("wheel", onNativeWheel, { passive: false });
    el.addEventListener("touchmove", onTouchMoveBlock, { passive: false });
    el.addEventListener("gesturestart", onGestureBlock, { passive: false });
    el.addEventListener("gesturechange", onGestureBlock, { passive: false });
    window.addEventListener("pointerup", onWindowPointerEnd);
    window.addEventListener("pointercancel", onWindowPointerEnd);
    window.addEventListener("blur", clearPointers);
    document.addEventListener("visibilitychange", onVisChange);
    return () => {
      el.removeEventListener("wheel", onNativeWheel);
      el.removeEventListener("touchmove", onTouchMoveBlock);
      el.removeEventListener("gesturestart", onGestureBlock);
      el.removeEventListener("gesturechange", onGestureBlock);
      window.removeEventListener("pointerup", onWindowPointerEnd);
      window.removeEventListener("pointercancel", onWindowPointerEnd);
      window.removeEventListener("blur", clearPointers);
      document.removeEventListener("visibilitychange", onVisChange);
    };
  }, [enabled, minScale, maxScale, resetPinchAnchor]);

  const onPointerDown = (e: ReactPointerEvent<HTMLDivElement>) => {
    if ((e.target as HTMLElement).closest("button")) return;
    if (e.pointerType === "touch") e.preventDefault();
    pointersRef.current.set(e.pointerId, { x: e.clientX, y: e.clientY });
    if (pointersRef.current.size >= 2) {
      pinchRef.current.hadMultiTouch = true;
      dragRef.current.active = false;
      dragRef.current.moved = true;
      resetPinchAnchor();
      return;
    }
    pinchRef.current.hadMultiTouch = false;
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
    if (pointersRef.current.has(e.pointerId)) {
      pointersRef.current.set(e.pointerId, { x: e.clientX, y: e.clientY });
    }
    if (pointersRef.current.size >= 2) {
      const pts = [...pointersRef.current.values()];
      const curDist = Math.hypot(pts[0].x - pts[1].x, pts[0].y - pts[1].y);
      const curMidX = (pts[0].x + pts[1].x) * 0.5;
      const curMidY = (pts[0].y + pts[1].y) * 0.5;
      const { prevDist, prevMidX, prevMidY } = pinchRef.current;
      if (prevDist >= 10 && curDist >= 10) {
        const rect = e.currentTarget.getBoundingClientRect();
        const mx = curMidX - rect.left;
        const my = curMidY - rect.top;
        const mdx = curMidX - prevMidX;
        const mdy = curMidY - prevMidY;
        const rawRatio = Math.max(0.85, Math.min(1.18, curDist / prevDist));
        setPan(prev => {
          const nextScale = Math.max(minScale, Math.min(maxScale, prev.scale * rawRatio));
          const ratio = nextScale / prev.scale;
          return {
            scale: nextScale,
            x: mx - (mx - (prev.x + mdx)) * ratio,
            y: my - (my - (prev.y + mdy)) * ratio,
          };
        });
      }
      pinchRef.current.prevDist = curDist;
      pinchRef.current.prevMidX = curMidX;
      pinchRef.current.prevMidY = curMidY;
      return;
    }
    if (pinchRef.current.hadMultiTouch || !dragRef.current.active || dragRef.current.pointerId !== e.pointerId) {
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
    pointersRef.current.delete(e.pointerId);
    if (dragRef.current.captured && e.currentTarget.hasPointerCapture(e.pointerId)) {
      try {
        e.currentTarget.releasePointerCapture(e.pointerId);
      } catch {
        // ignore
      }
    }
    if (pointersRef.current.size >= 2) {
      resetPinchAnchor();
      return;
    }
    dragRef.current.active = false;
    dragRef.current.captured = false;
    pinchRef.current.prevDist = 0;
    if (pointersRef.current.size === 0) {
      pinchRef.current.hadMultiTouch = false;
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
