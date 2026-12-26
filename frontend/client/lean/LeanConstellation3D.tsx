import { useEffect, useMemo, useRef } from "react";
import { useMediaQuery } from "../hooks";
import { bindOrbitPointerGestures, clampPinchRatio } from "../pointerGestures";
import type { LeanModule } from "../schema";
import {
  classifyModuleLayer,
  LAYER_GEOMETRY,
  layerColor,
  LeanLoadingOverlay,
  ModuleInspectorAside,
  sampleImportEdges,
  useModuleImportGraph,
  type ModuleLayer,
} from "./LeanShared";

interface Node3D {
  mod: LeanModule;
  layer: ModuleLayer;
  x: number;
  y: number;
  z: number;
  r: number;
}

interface LeanConstellation3DProps {
  projectId: string;
  projectTitle?: string;
  modules: LeanModule[];
  loading: boolean;
  totalDecls: number;
  selectedModId: string | null;
  detailedSelected: LeanModule | null;
  loadingDecls: boolean;
  onSelectModId: (id: string | null) => void;
  onOpenReader: (modId: string, line?: number) => void;
  onOpenCardDossier: (cardCode: string) => void;
}

export function LeanConstellation3D({
  projectId,
  projectTitle,
  modules,
  loading,
  totalDecls,
  selectedModId,
  detailedSelected,
  loadingDecls,
  onSelectModId,
  onOpenReader,
  onOpenCardDossier,
}: LeanConstellation3DProps) {
  const canvas3DRef = useRef<HTMLCanvasElement | null>(null);
  const hudRef = useRef<HTMLDivElement | null>(null);
  const isTouchLike = useMediaQuery("(pointer: coarse), (max-width: 768px)");
  const { importEdges, coneIds } = useModuleImportGraph(modules, selectedModId);

  const hasDocsLayer = useMemo(() => modules.some(m => classifyModuleLayer(m) === "docs"), [modules]);
  const nodes3D = useMemo<Node3D[]>(() => {
    const groups: Record<ModuleLayer, LeanModule[]> = { specs: [], impl: [], targets: [], docs: [] };
    for (const m of modules) groups[classifyModuleLayer(m)].push(m);
    const out: Node3D[] = [];
    const placeRing = (list: LeanModule[], layer: ModuleLayer, yBase: number, baseRadius: number) => {
      const perRing = Math.max(18, Math.min(64, Math.ceil(Math.sqrt(Math.max(1, list.length)) * 2.2)));
      const ringStep = list.length > 400 ? 34 : 58;
      list.forEach((mod, i) => {
        const ringIdx = Math.floor(i / perRing);
        const slot = i % perRing;
        const ringCount = Math.min(perRing, list.length - ringIdx * perRing);
        const ang = (slot / Math.max(1, ringCount)) * Math.PI * 2 + ringIdx * 0.45;
        const rad = list.length === 1 && layer === "targets" ? 0 : baseRadius + ringIdx * ringStep;
        const y = yBase + (layer === "impl" ? ((i % 7) - 3) * 24 : 0);
        const r = Math.min(14, Math.max(3.6, 3.8 + Math.sqrt(Math.max(1, mod.declarationCount)) * 1.15));
        out.push({ mod, layer, x: Math.cos(ang) * rad, y, z: Math.sin(ang) * rad, r });
      });
    };
    for (const layer of ["specs", "impl", "targets", "docs"] as const) {
      placeRing(groups[layer], layer, LAYER_GEOMETRY[layer].y, LAYER_GEOMETRY[layer].baseR);
    }
    return out;
  }, [modules]);

  const maxRadius3D = useMemo(
    () => nodes3D.reduce((m, n) => Math.max(m, Math.hypot(n.x, n.z)), 240),
    [nodes3D],
  );

  const callbacksRef = useRef({ onSelectModId });
  callbacksRef.current = { onSelectModId };

  const stateRef = useRef({
    yaw: 0.45,
    pitch: 0.28,
    zoom: 1,
    tx: 0,
    ty: 0,
    tz: 0,
    dragging: false,
    maxRadius3D,
    selectedModId,
    coneIds,
    nodes3D,
    importEdges,
    hits: [] as { id: string; x: number; y: number; r: number }[],
  });
  Object.assign(stateRef.current, { maxRadius3D, selectedModId, coneIds, nodes3D, importEdges });

  useEffect(() => {
    stateRef.current.tx = 0;
    stateRef.current.ty = 0;
    stateRef.current.tz = 0;
  }, [projectId]);

  useEffect(() => {
    const canvas = canvas3DRef.current;
    if (!canvas) return;
    const ctx = canvas.getContext("2d");
    if (!ctx) return;

    let rafId = 0;

    const apply3DPan = (dx: number, dy: number) => {
      const st = stateRef.current;
      const cy = Math.cos(st.yaw), sy = Math.sin(st.yaw);
      const cp = Math.cos(st.pitch), sp = Math.sin(st.pitch);
      const worldPerPx = 1 / Math.max(0.1, 0.82 * st.zoom);
      st.tx += (-dx * cy - dy * sy * sp) * worldPerPx;
      st.ty += dy * cp * worldPerPx;
      st.tz += (dx * sy - dy * cy * sp) * worldPerPx;
    };

    const draw = (now: number) => {
      rafId = requestAnimationFrame(draw);
      const st = stateRef.current;
      if (!st.dragging) st.yaw -= 0.0012;

      const dpr = Math.min(window.devicePixelRatio || 1, 2);
      const w = canvas.clientWidth || 800;
      const h = canvas.clientHeight || 520;
      if (canvas.width !== Math.round(w * dpr) || canvas.height !== Math.round(h * dpr)) {
        canvas.width = Math.round(w * dpr);
        canvas.height = Math.round(h * dpr);
      }
      ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
      ctx.fillStyle = "#050507";
      ctx.fillRect(0, 0, w, h);

      const cy = Math.cos(st.yaw), sy = Math.sin(st.yaw);
      const cp = Math.cos(st.pitch), sp = Math.sin(st.pitch);
      const baseCamZ = Math.max(680, st.maxRadius3D * 1.95);
      const camZ = baseCamZ / st.zoom;
      const project = (x: number, y: number, z: number) => {
        const rx = x - st.tx, ry = y - st.ty, rz = z - st.tz;
        const x1 = rx * cy - rz * sy, z1 = rx * sy + rz * cy;
        const y2 = ry * cp - z1 * sp, z2 = ry * sp + z1 * cp;
        const persp = (baseCamZ * 0.82) / Math.max(80, camZ - z2);
        return { sx: w * 0.5 + x1 * persp, sy: h * 0.52 - y2 * persp, scale: persp, z: z2 };
      };

      // Subtle architectural reference rings for Specs / Impl / Targets planes
      for (const { y: py, planeR: pr, ringColor: col } of Object.values(LAYER_GEOMETRY)) {
        ctx.beginPath();
        for (let s = 0; s <= 64; s++) {
          const a = (s / 64) * Math.PI * 2;
          const pt = project(Math.cos(a) * pr, py, Math.sin(a) * pr);
          if (s === 0) ctx.moveTo(pt.sx, pt.sy);
          else ctx.lineTo(pt.sx, pt.sy);
        }
        ctx.strokeStyle = col;
        ctx.lineWidth = 1;
        ctx.stroke();
      }

      const projById = new Map<string, { n: Node3D; sx: number; sy: number; scale: number; z: number }>();
      const projected = st.nodes3D.map(n => {
        const item = { n, ...project(n.x, n.y, n.z) };
        projById.set(n.mod.id, item);
        return item;
      });

      // Draw curved 3D import filaments (adaptive budget on dense repos to prevent white blowout)
      const pulsePhase = (now * 0.00045) % 1;
      const edgeBudget = st.nodes3D.length > 500 ? 560 : 900;
      const coneBudget = st.nodes3D.length > 500 ? 420 : 800;
      const drawnEdges = st.coneIds && st.importEdges.length <= coneBudget
        ? st.importEdges
        : sampleImportEdges(st.importEdges, st.coneIds, edgeBudget, coneBudget);
      for (const e of drawnEdges) {
        const inCone = !st.coneIds || (st.coneIds.has(e.from) && st.coneIds.has(e.to));
        const a = projById.get(e.from);
        const b = projById.get(e.to);
        if (!a || !b) continue;
        const mx = (a.sx + b.sx) * 0.5;
        const my = (a.sy + b.sy) * 0.5 - 24;
        ctx.beginPath();
        ctx.moveTo(a.sx, a.sy);
        ctx.quadraticCurveTo(mx, my, b.sx, b.sy);
        ctx.strokeStyle = inCone
          ? st.coneIds
            ? "rgba(250, 250, 250, 0.26)"
            : "rgba(161, 161, 170, 0.10)"
          : "rgba(113, 113, 122, 0.035)";
        ctx.lineWidth = inCone && st.coneIds ? 1.0 : 0.7;
        ctx.stroke();

        if (inCone && (st.coneIds || st.importEdges.length <= 900)) {
          const t = (pulsePhase + (e.from.length * 0.13)) % 1;
          const inv = 1 - t;
          const px = inv * inv * a.sx + 2 * inv * t * mx + t * t * b.sx;
          const py = inv * inv * a.sy + 2 * inv * t * my + t * t * b.sy;
          ctx.beginPath();
          ctx.arc(px, py, st.coneIds ? 2.1 : 1.3, 0, Math.PI * 2);
          ctx.fillStyle = st.coneIds ? "rgba(250, 250, 250, 0.9)" : "rgba(250, 250, 250, 0.35)";
          ctx.fill();
        }
      }

      // Draw back-to-front module prisms & adaptive orbiting theorem particles
      projected.sort((a, b) => a.z - b.z);
      const hits: { id: string; x: number; y: number; r: number }[] = [];
      const maxParticlesPerMod = st.nodes3D.length > 600 ? 0 : st.nodes3D.length > 180 ? 4 : 14;
      const labelCandidates: { item: (typeof projected)[number]; isSel: boolean; r: number; col: string }[] = [];

      for (const item of projected) {
        const { n, sx, sy, scale } = item;
        const isSel = st.selectedModId === n.mod.id;
        const inCone = !st.coneIds || st.coneIds.has(n.mod.id);
        const alpha = inCone ? 1 : 0.14;
        const r = Math.max(2.6, n.r * scale);
        const col = layerColor(n.layer);

        if (maxParticlesPerMod > 0 && alpha > 0.5) {
          const declParticles = Math.min(maxParticlesPerMod, Math.max(1, n.mod.declarationCount));
          ctx.fillStyle = col;
          ctx.globalAlpha = alpha * 0.52;
          for (let k = 0; k < declParticles; k++) {
            const pa = (k / declParticles) * Math.PI * 2 + now * 0.00035 * (k % 2 ? 1 : -1);
            const pr = r + 5 + (k % 3) * 4;
            ctx.fillRect(sx + Math.cos(pa) * pr - 0.8, sy + Math.sin(pa) * pr * 0.55 - 0.8, 1.6, 1.6);
          }
        }

        ctx.globalAlpha = alpha;
        ctx.beginPath();
        ctx.arc(sx, sy, r, 0, Math.PI * 2);
        ctx.fillStyle = isSel ? "#FAFAFA" : col;
        ctx.fill();

        if (isSel) {
          ctx.beginPath();
          ctx.arc(sx, sy, r + 6, 0, Math.PI * 2);
          ctx.strokeStyle = "rgba(250, 250, 250, 0.8)";
          ctx.lineWidth = 1.4;
          ctx.stroke();
        }

        if (isSel || (alpha > 0.5 && (r >= 8.5 || (st.coneIds && inCone)))) {
          labelCandidates.push({ item, isSel, r, col });
        }
        ctx.globalAlpha = 1;
        hits.push({ id: n.mod.id, x: sx, y: sy, r: Math.max(11, r + 5) });
      }

      // Dedicated priority label pass (selected first, then largest declaration hubs, max 14, pill-backed, zero overlap)
      labelCandidates.sort((a, b) =>
        (a.isSel === b.isSel ? 0 : a.isSel ? -1 : 1) ||
        b.item.n.mod.declarationCount - a.item.n.mod.declarationCount ||
        b.item.z - a.item.z,
      );
      const leafCounts = new Map<string, number>();
      for (const { item } of labelCandidates) {
        const leaf = item.n.mod.id.split(".").slice(-1)[0] || item.n.mod.id;
        leafCounts.set(leaf, (leafCounts.get(leaf) || 0) + 1);
      }
      const placedLabels: { x: number; y: number; w: number; h: number }[] = [];
      const maxAutoLabels = w < 640 ? 5 : 8;
      const hudRect = hudRef.current?.getBoundingClientRect();
      const canvasRect = canvas.getBoundingClientRect();
      const hudClearW = hudRect && hudRect.width > 0 ? hudRect.right - canvasRect.left + 16 : Math.min(500, w * 0.68);
      const hudClearTop = hudRect && hudRect.height > 0 ? hudRect.top - canvasRect.top - 16 : h - 176;
      const maxLabelRight = st.selectedModId && w >= 768 ? Math.max(180, w - 384) : w - 16;
      let drawnLabels = 0;
      for (const { item, isSel, r, col } of labelCandidates) {
        if (!isSel && drawnLabels >= maxAutoLabels) break;
        const { n, sx, sy } = item;
        if (!isSel && st.selectedModId && w >= 768 && sx > maxLabelRight) continue;
        ctx.font = `${isSel ? 600 : 500} 11px ui-monospace, SFMono-Regular, Menlo, monospace`;
        const segs = n.mod.id.split(".");
        const leaf = segs[segs.length - 1] || n.mod.id;
        const shortName =
          (leafCounts.get(leaf) || 0) > 1 && segs.length > 1 ? `${segs[segs.length - 2]}.${leaf}` : leaf;
        const textW = ctx.measureText(shortName).width;
        const pw = textW + 18, ph = 20;
        const px = Math.max(16, Math.min(Math.max(16, maxLabelRight - pw), sx + r + 5));
        const py = Math.max(12, Math.min(Math.max(12, h - ph - 12), sy - 10));
        const hitsRail = px < 72 && py + ph > h * 0.5 - 78 && py < h * 0.5 + 78;
        const hitsHud = !isSel && (py < 68 || hitsRail || (px < hudClearW && py + ph > hudClearTop));
        const overlaps = !isSel && placedLabels.some(b => px < b.x + b.w + 20 && px + pw + 20 > b.x && py < b.y + b.h + 14 && py + ph + 14 > b.y);
        if (hitsHud || overlaps) continue;
        placedLabels.push({ x: px, y: py, w: pw, h: ph });
        drawnLabels++;
        ctx.fillStyle = "rgba(9, 9, 11, 0.84)";
        ctx.strokeStyle = isSel ? "rgba(250, 250, 250, 0.45)" : "rgba(255, 255, 255, 0.16)";
        ctx.lineWidth = 1;
        ctx.beginPath();
        ctx.roundRect(px, py, pw, ph, 10);
        ctx.fill();
        ctx.stroke();
        ctx.beginPath();
        ctx.arc(px + 8, py + ph * 0.5, 2.5, 0, Math.PI * 2);
        ctx.fillStyle = col;
        ctx.fill();
        ctx.fillStyle = isSel ? "#FAFAFA" : "rgba(250, 250, 250, 0.92)";
        ctx.fillText(shortName, px + 14, py + 13.5);
      }
      st.hits = hits;
    };

    rafId = requestAnimationFrame(draw);

    const unbindGestures = bindOrbitPointerGestures(canvas, {
      onDragStateChange: dragging => {
        stateRef.current.dragging = dragging;
      },
      onRotate: (dx, dy) => {
        const st = stateRef.current;
        st.yaw -= dx * 0.006;
        st.pitch = Math.max(-1.1, Math.min(1.1, st.pitch + dy * 0.005));
      },
      onPan: apply3DPan,
      onPinchZoom: (prevDist, curDist) => {
        const st = stateRef.current;
        const ratio = clampPinchRatio(curDist / prevDist);
        st.zoom = Math.max(0.35, Math.min(3.2, st.zoom * ratio));
      },
      onWheel: (e: WheelEvent) => {
        e.preventDefault();
        const f = Math.exp(-Math.max(-180, Math.min(180, e.deltaY)) * 0.0014);
        stateRef.current.zoom = Math.max(0.35, Math.min(3.2, stateRef.current.zoom * f));
      },
      onPointerEnd: (e: PointerEvent, wasClick: boolean) => {
        canvas.style.cursor = "grab";
        if (!wasClick) return;
        const rect = canvas.getBoundingClientRect();
        const mx = e.clientX - rect.left;
        const my = e.clientY - rect.top;
        let best: { id: string; d: number } | null = null;
        for (const h of stateRef.current.hits) {
          const d = Math.hypot(mx - h.x, my - h.y);
          if (d <= h.r && (!best || d < best.d)) best = { id: h.id, d };
        }
        callbacksRef.current.onSelectModId(best ? best.id : null);
      },
      onDblClick: (e: MouseEvent) => {
        e.preventDefault();
      },
    });

    return () => {
      cancelAnimationFrame(rafId);
      unbindGestures();
    };
  }, []);

  return (
    <div className="cosmos-stage lean-constellation-stage" aria-label="Lean 3D 定理星群">
      <canvas ref={canvas3DRef} className="cosmos-canvas" aria-label="3D 定理星群" />

      {modules.length === 0 && loading && <LeanLoadingOverlay dark />}

      {/* Bottom-Left Compact Deep-Space Telemetry Pill */}
      <div ref={hudRef} className={`cosmos-hud-tl cosmos-hud-dark${detailedSelected ? " is-preview-open" : ""}`}>
        <div className="cosmos-telemetry-pill vl-glass">
          <strong style={{ fontSize: 13.5, letterSpacing: "-0.02em" }}>
            3D 定理星群 · {projectTitle || projectId || "LEAN"}
          </strong>
          <div className="cosmos-telemetry-row mono">
            {modules.length === 0 && loading
              ? "加载模块中…"
              : `${modules.length.toLocaleString()} 模块 · ${totalDecls.toLocaleString()} 声明`}
          </div>
          <div className="cosmos-telemetry-row">
            <span style={{ display: "inline-flex", alignItems: "center", gap: 5 }}>
              <span className="vl-dot" style={{ background: "#F59E0B" }} /> Specs
            </span>
            <span style={{ display: "inline-flex", alignItems: "center", gap: 5 }}>
              <span className="vl-dot" style={{ background: "#3B82F6" }} /> Impl
            </span>
            <span style={{ display: "inline-flex", alignItems: "center", gap: 5 }}>
              <span className="vl-dot" style={{ background: "#10B981" }} /> Targets
            </span>
            {hasDocsLayer && (
              <span style={{ display: "inline-flex", alignItems: "center", gap: 5 }}>
                <span className="vl-dot" style={{ background: layerColor("docs") }} /> Docs
              </span>
            )}
          </div>
          <div className="cosmos-telemetry-row cosmos-3d-legend cosmos-hint-desktop">
            {isTouchLike ? "单指旋转 · 双指缩放/平移" : "左键旋转 · 右键平移"}
          </div>
        </div>
      </div>

      {detailedSelected && (
        <ModuleInspectorAside
          module={detailedSelected}
          loadingDecls={loadingDecls}
          variant="hud"
          onClose={() => onSelectModId(null)}
          onOpenReader={onOpenReader}
          onOpenCardDossier={onOpenCardDossier}
        />
      )}
    </div>
  );
}
