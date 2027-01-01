import { useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { CARD_KIND_LABELS, CARD_STATUS_NAMES } from "../domain";
import type { ProgressNode } from "../schema";
import type { SpatialSceneProps } from "../spatial/SpatialSceneAdapter";
import { buildTopographyLayout } from "./topographyLayout";
import { TopographySceneController, type PinProjection } from "./topographyScene";
import type { SavedTopographyView } from "./topographyTransition";
import "./topography.css";

let savedTopographyView: SavedTopographyView | null = null;

interface PillFrame {
  points: PinProjection[];
  width: number;
  height: number;
}

interface PillBox {
  id: string;
  button: HTMLButtonElement;
  left: number;
  right: number;
  top: number;
  bottom: number;
}

function positionPills(buttons: Map<string, HTMLButtonElement>, { points, width, height }: PillFrame) {
  const mobile = width <= 640, padX = 22, padY = 16;
  // Batch all layout reads before any style writes to avoid forced reflow per pill.
  const measured: { point: PillFrame["points"][number]; id: string; button: HTMLButtonElement; w: number; h: number }[] = [];
  for (const point of points) {
    const id = point.node.id, button = buttons.get(id);
    if (!button) continue;
    measured.push({ point, id, button, w: button.offsetWidth, h: button.offsetHeight });
  }
  const placed: PillBox[] = [];
  const updates: { button: HTMLButtonElement; hidden: boolean; x: number; bottom: number }[] = [];
  for (const { point, id, button, w, h } of measured) {
    const half = w / 2, bottom = point.y - point.gap;
    const left = point.x - half, right = point.x + half, top = bottom - h;
    const hidden = placed.length >= (mobile ? 3 : 5) || left < (mobile ? 8 : 76) || right > width - 8
      || top < 76 || bottom > height - (mobile ? 152 : 108)
      || placed.some(b => left < b.right + padX && right + padX > b.left && top < b.bottom + padY && bottom + padY > b.top)
      || points.some(p => p.node.id !== id && p.x > left - 8 && p.x < right + 8 && p.y < bottom + 8 && p.baseY > top - 8);
    updates.push({ button, hidden, x: point.x, bottom });
    if (!hidden) placed.push({ id, button, left, right, top, bottom });
  }
  for (const u of updates) {
    u.button.style.visibility = u.hidden ? "hidden" : "visible";
    if (!u.hidden) {
      u.button.style.transform = `translate3d(${u.x}px,${u.bottom}px,0) translate(-50%,-100%)`;
    }
  }
  return placed;
}

function placeTooltip(tag: HTMLElement, host: HTMLElement, x: number, y: number, pills: PillBox[],
  id: string, dot?: { x: number; y: number; radius: number }) {
  // offsetWidth/Height round to whole pixels, while translated boxes retain subpixels.
  const w = Math.min(host.clientWidth - 24, tag.offsetWidth + 0.5), h = tag.offsetHeight + 0.5;
  const minX = 12, maxX = host.clientWidth - w - 12;
  const minY = 84, maxY = host.clientHeight - h - (host.clientWidth <= 640 ? 128 : 96);
  const neighbors = pills.filter(p => p.id !== id);
  const anchor = { left: x - 18, right: x + 18, top: y - 18, bottom: y + 18 };
  const obstacles = [anchor];
  if (dot) {
    const r = dot.radius + 17;
    if (Math.abs(dot.x - x) < r && Math.abs(dot.y - y) < r) {
      anchor.left = Math.min(anchor.left, dot.x - r);
      anchor.right = Math.max(anchor.right, dot.x + r);
      anchor.top = Math.min(anchor.top, dot.y - r);
      anchor.bottom = Math.max(anchor.bottom, dot.y + r);
    } else obstacles.push({ left: dot.x - r, right: dot.x + r, top: dot.y - r, bottom: dot.y + r });
  }
  const fits = (l: number, t: number) => l >= minX && t >= minY && l <= maxX && t <= maxY &&
    !obstacles.some(b => l < b.right && l + w > b.left && t < b.bottom && t + h > b.top);
  const covers = (l: number, t: number, p: PillBox) =>
    l < p.right + 6 && l + w > p.left - 6 && t < p.bottom + 6 && t + h > p.top - 6;
  const move = (l: number, t: number) => {
    tag.style.transform = `translate3d(${l}px,${t}px,0)`;
    // On short viewports a tag may not fit anywhere among all five labels.
    // Reserve its footprint until the pointer moves, without changing the pill ranking.
    for (const p of pills) {
      p.button.style.visibility = p.id !== id && covers(l, t, p) ? "hidden" : "visible";
    }
  };
  const xs = [anchor.right, anchor.left - w], ys = [anchor.top - h, anchor.bottom];
  for (const t of ys) for (const l of xs) {
    if (fits(l, t) && !neighbors.some(p => covers(l, t, p))) return move(l, t);
  }

  // Search the edges of each free rectangle, keeping at least 16px around the pointer.
  anchor.left += 1; anchor.right -= 1;
  anchor.top += 1; anchor.bottom -= 1;
  xs.push(minX, maxX);
  ys.push(minY, maxY);
  for (const b of obstacles) {
    xs.push(b.left - w, b.right);
    ys.push(b.top - h, b.bottom);
  }
  for (const p of neighbors) {
    xs.push(p.left - w - 6, p.right + 6);
    ys.push(p.top - h - 6, p.bottom + 6);
  }
  let best = Infinity, fewest = Infinity, left = minX, top = y > host.clientHeight / 2 ? minY : maxY;
  for (const t of ys) for (const l of xs) {
    if (!fits(l, t)) continue;
    let count = 0;
    for (const p of neighbors) if (covers(l, t, p)) count++;
    const distance = (l + w / 2 - x) ** 2 + (t + h / 2 - y) ** 2;
    if (count < fewest || (count === fewest && distance < best)) {
      fewest = count; best = distance; left = l; top = t;
    }
  }
  move(left, top);
}

export function TopographyCanvas(props: SpatialSceneProps) {
  const { projects, universeGraphs, snapshot, pulse, activeProjectId, scope, landingActive } = props;
  const stage = useRef<HTMLDivElement>(null);
  const host = useRef<HTMLDivElement>(null);
  const labels = useRef(new Map<string, HTMLButtonElement>());
  const pills = useRef(new Map<string, HTMLButtonElement>());
  const pillBoxes = useRef<PillBox[]>([]);
  const tooltip = useRef<HTMLDivElement>(null);
  const scene = useRef<TopographySceneController | null>(null);
  const [failed, setFailed] = useState(false);
  const [hover, setHover] = useState<ProgressNode>();
  const [stageSize, setStageSize] = useState<{ w: number; h: number }>({ w: 0, h: 0 });
  const [moving, setMoving] = useState(false);
  const [pillFrame, setPillFrame] = useState<PillFrame>();
  const scaleCue = useRef<HTMLSpanElement>(null);
  const latestRef = useRef({ landingActive, scope, activeProjectId });
  latestRef.current = { landingActive, scope, activeProjectId };

  const portrait = stageSize.w > 0 && stageSize.h > 0 && stageSize.w / stageSize.h < 0.85;
  const valleyDepth = portrait && projects.length > 1 && projects.length <= 4
    ? Math.min(2.6, Math.max(1, stageSize.h / stageSize.w * 1.14)) : 1;
  const fallbackSnapshot = snapshot && !universeGraphs[snapshot.project.id] ? snapshot : null;
  const layout = useMemo(
    () => buildTopographyLayout(projects, universeGraphs, fallbackSnapshot, pulse, portrait, valleyDepth),
    [projects, universeGraphs, fallbackSnapshot, pulse, portrait, valleyDepth],
  );

  useLayoutEffect(() => {
    if (!pillFrame || landingActive || scope !== "project") return;
    pillBoxes.current = positionPills(pills.current, pillFrame);
    scene.current?.setLabeled(new Set(pillBoxes.current.map(p => p.id)));
  }, [pillFrame, landingActive, scope]);

  useEffect(() => {
    const el = host.current;
    if (!el) return;
    const syncSize = () => setStageSize({ w: el.clientWidth, h: el.clientHeight });
    syncSize();
    const ro = new ResizeObserver(syncSize);
    ro.observe(el);

    return () => ro.disconnect();
  }, []);

  useLayoutEffect(() => {
    let current: ProgressNode | undefined;
    try {
      const controller = new TopographySceneController(host.current!, {
        label(id, x, y, alpha) {
          const button = labels.current.get(id);
          const container = host.current;
          if (!button || !container) return;
          const visible = alpha > 0.01;
          button.style.opacity = alpha.toFixed(3);
          button.style.visibility = visible ? "visible" : "hidden";
          button.style.pointerEvents = alpha > 0.15 ? "auto" : "none";
          button.tabIndex = alpha > 0.15 ? 0 : -1;
          if (!visible) return;
          const cw = container.clientWidth || window.innerWidth;
          const ch = container.clientHeight || window.innerHeight;
          const halfW = button.offsetWidth / 2;
          // Leave the spring visible between the two portrait columns.
          const side = Math.sign(x - cw / 2);
          const gutter = cw <= 640 ? 24 : 12;
          const inset = cw / ch < 0.85 && labels.current.size > 1
            ? Math.min(gutter + 12, Math.max(0, halfW + gutter - Math.abs(x - cw / 2))) : 0;
          const adjX = Math.max(halfW + 8, Math.min(cw - halfW - 8, x + side * inset));
          const halfH = button.offsetHeight / 2;
          const baseline = cw <= 640 ? y - Math.max(0, halfH - 12) : y;
          const adjY = Math.max(72 + halfH, Math.min(ch - 92, baseline));
          button.style.transform = `translate3d(${adjX}px,${adjY}px,0) translate(-50%,-50%)`;
          return { x: adjX, y: adjY };
        },
        pinPills(points, width, height) {
          setPillFrame({ points, width, height });
        },
        moving: setMoving,
        scale(zoom) {
          const text = zoom < 1.85 ? "山势" : zoom < 3.4 ? "峰脉" : "卡块";
          const el = scaleCue.current;
          if (el && el.textContent !== text) el.textContent = text;
        },
        hover(node, x, y, dot) {
          if (node !== current) {
            if (!node) for (const p of pillBoxes.current) p.button.style.visibility = "visible";
            current = node;
            setHover(node);
          }
          const tag = tooltip.current;
          if (!tag || !node || !host.current) return;
          placeTooltip(tag, host.current, x, y, pillBoxes.current, node.id, dot);
        },
      });
      const latest = latestRef.current;
      if (
        !latest.landingActive &&
        savedTopographyView &&
        savedTopographyView.scope === latest.scope &&
        (latest.scope === "universe" || savedTopographyView.projectId === latest.activeProjectId)
      ) {
        controller.restoreView(savedTopographyView);
      }
      scene.current = controller;
    } catch {
      setFailed(true);
    }
    return () => {
      if (!latestRef.current.landingActive) {
        savedTopographyView = scene.current?.exportView() ?? null;
      }
      scene.current?.dispose();
      scene.current = null;
    };
  }, []);

  useEffect(() => {
    const el = stage.current;
    if (!el) return;
    const onWheel = (e: WheelEvent) => {
      if (e.target === host.current || (e.target instanceof Node && host.current?.contains(e.target))) return;
      if ((e.target as HTMLElement | null)?.closest(".vl-topo-label")) {
        scene.current?.handleWheel(e);
      }
    };
    el.addEventListener("wheel", onWheel, { passive: false });
    return () => el.removeEventListener("wheel", onWheel);
  }, []);

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.defaultPrevented || latestRef.current.landingActive) return;
      const el = e.target as HTMLElement | null;
      const tag = el?.tagName;
      if (tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT" || el?.isContentEditable) return;
      if (e.key === "Backspace" && latestRef.current.scope === "project") {
        e.preventDefault();
        scene.current?.flyToUniverse();
      } else if (e.key === "Escape") {
        scene.current?.clearSelection();
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, []);

  useLayoutEffect(() => {
    scene.current?.update(props, layout);
  }, [props, layout]);

  useEffect(() => {
    scene.current?.setSuspended(Boolean(props.suspended));
  }, [props.suspended]);

  useLayoutEffect(() => {
    if (hover) scene.current?.positionTooltip();
  }, [hover, pillFrame]);

  return (
    <div ref={stage} className="vl-topo-stage">
      <div ref={host} className="vl-topo-host" />
      {failed ? (
        <div className="vl-topo-fallback" role="alert">
          <span>无法启动 WebGL</span>
          <button type="button" onClick={props.onSwitchTo2D}>切换到 2D</button>
        </div>
      ) : !landingActive && (
        <>
          {layout.projects.map(({ project: p }) => (
            <button
              key={p.id}
              type="button"
              className="vl-topo-label"
              title={p.title}
              tabIndex={-1}
              ref={el => {
                if (el) labels.current.set(p.id, el);
                else labels.current.delete(p.id);
              }}
              onClick={() => scene.current?.flyToProject(p.id)}
            >
              <strong>{p.title}</strong>
              <span className="mono">
                {p.completedCards} / {p.totalCards} · {p.totalCards ? Math.round((100 * p.completedCards) / p.totalCards) : 0}%
              </span>
            </button>
          ))}
          {scope === "project" && (
            <>
              <span ref={scaleCue} className="vl-topo-scale-cue">山势</span>
              {pillFrame?.points.map(({ node, kind }) => (
                <button
                  key={node.id}
                  ref={el => {
                    if (el) pills.current.set(node.id, el);
                    else pills.current.delete(node.id);
                  }}
                  type="button"
                  className={`vl-topo-pin-pill${moving ? " is-faded" : ""}${hover?.id === node.id ? " is-suppressed" : ""}`}
                  tabIndex={moving || hover?.id === node.id ? -1 : 0}
                  title={`${node.id} · ${node.title}`}
                  onClick={() => scene.current?.selectCard(node.id)}
                >
                  <span className={`vl-topo-pin-dot is-${kind}`} aria-hidden="true" />
                  <span className="vl-topo-pin-code mono">{node.id}</span>
                </button>
              ))}

              {hover && (
                <div ref={tooltip} className="vl-topo-tooltip" role="tooltip">
                  <span className="mono">{hover.id} · {CARD_KIND_LABELS[hover.cardKind] ?? hover.cardKind}</span>
                  <strong>{hover.title}</strong>
                  <span className="vl-topo-status">{CARD_STATUS_NAMES[hover.status] ?? hover.status}</span>
                </div>
              )}
            </>
          )}
        </>
      )}
    </div>
  );
}
