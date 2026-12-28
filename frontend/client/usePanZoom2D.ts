import { useCallback, useEffect, useMemo, useRef, useState, type PointerEvent as ReactPointerEvent } from "react";
import { createPanZoom2DController, type PanZoom2D } from "./pointerGestures";

export type PanZoomState = PanZoom2D;

export interface Bounds2D {
  minX: number;
  maxX: number;
  minY: number;
  maxY: number;
  count: number;
}

export function computeBounds2D(
  items: Iterable<{ x: number; y: number }>,
  nodeW: number,
  nodeH: number,
  centeredY = false,
): Bounds2D {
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
  const panRef = useRef(pan);
  panRef.current = pan;

  const ctrl = useMemo(
    () => createPanZoom2DController({ minScale, maxScale, getPan: () => panRef.current, setPan }),
    [minScale, maxScale],
  );
  const dragRef = useRef(ctrl.drag);
  dragRef.current = ctrl.drag;

  useEffect(() => {
    if (!enabled || !wrapRef.current) return;
    return ctrl.bind(wrapRef.current);
  }, [enabled, ctrl]);

  const onPointerDown = (e: ReactPointerEvent<HTMLDivElement>) => {
    ctrl.pointerDown(e);
  };

  const onPointerMove = (e: ReactPointerEvent<HTMLDivElement>) => ctrl.pointerMove(e);
  const onPointerUp = (e: ReactPointerEvent<HTMLDivElement>) => ctrl.pointerUp(e);
  const zoomIn = useCallback(() => setPan(p => ({ ...p, scale: Math.min(maxScale, p.scale * 1.2) })), [maxScale]);
  const zoomOut = useCallback(() => setPan(p => ({ ...p, scale: Math.max(minScale, p.scale / 1.2) })), [minScale]);

  return { wrapRef, pan, setPan, dragRef, onPointerDown, onPointerMove, onPointerUp, zoomIn, zoomOut };
}
