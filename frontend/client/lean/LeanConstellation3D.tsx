import { useEffect, useMemo, useRef } from "react";
import { SearchInput } from "../FormControls";
import { useCoarsePointer } from "../hooks";
import { bindOrbitPointerGestures, clampPinchRatio } from "../pointerGestures";
import type { LeanModule } from "../schema";
import {
  classifyModuleLayer,
  layerColor,
  ModuleInspectorAside,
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
  modules: LeanModule[];
  loading: boolean;
  totalDecls: number;
  searchQuery: string;
  onSearchChange: (q: string) => void;
  searchMatchedIds: Set<string> | null;
  selectedModId: string | null;
  detailedSelected: LeanModule | null;
  loadingDecls: boolean;
  onSelectModId: (id: string | null) => void;
  onOpenReader: (modId: string, line?: number) => void;
  onOpenCardDossier: (cardCode: string) => void;
}

export function LeanConstellation3D({
  projectId,
  modules,
  loading,
  totalDecls,
  searchQuery,
  onSearchChange,
  searchMatchedIds,
  selectedModId,
  detailedSelected,
  loadingDecls,
  onSelectModId,
  onOpenReader,
  onOpenCardDossier,
}: LeanConstellation3DProps) {
  const canvas3DRef = useRef<HTMLCanvasElement | null>(null);
  const isCoarsePointer = useCoarsePointer();
  const { importEdges, coneIds } = useModuleImportGraph(modules, selectedModId);

  const nodes3D = useMemo<Node3D[]>(() => {
    const groups: Record<ModuleLayer, LeanModule[]> = { specs: [], impl: [], targets: [] };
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
    placeRing(groups.specs, "specs", -130, 150);
    placeRing(groups.impl, "impl", 0, 195);
    placeRing(groups.targets, "targets", 145, 95);
    return out;
  }, [modules]);

  const maxRadius3D = useMemo(
    () => nodes3D.reduce((m, n) => Math.max(m, Math.hypot(n.x, n.z)), 240),
    [nodes3D],
  );

  const callbacksRef = useRef({ onSelectModId, onOpenReader });
  callbacksRef.current = { onSelectModId, onOpenReader };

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
    searchMatchedIds,
    nodes3D,
    importEdges,
    hits: [] as { id: string; x: number; y: number; r: number }[],
  });
  stateRef.current.maxRadius3D = maxRadius3D;
  stateRef.current.selectedModId = selectedModId;
  stateRef.current.coneIds = coneIds;
  stateRef.current.searchMatchedIds = searchMatchedIds;
  stateRef.current.nodes3D = nodes3D;
  stateRef.current.importEdges = importEdges;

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
    let lastTapAt = 0;
    let lastTapId: string | null = null;

    const apply3DPan = (dx: number, dy: number) => {
      const st = stateRef.current;
      const cy = Math.cos(st.yaw), sy = Math.sin(st.yaw);
      const cp = Math.cos(st.pitch), sp = Math.sin(st.pitch);
      const worldPerPx = 1 / Math.max(0.1, 0.82 * st.zoom);
      st.tx += (-dx * cy - dy * sy * sp) * worldPerPx;
      st.ty += dy * cp * worldPerPx;
      st.tz += (dx * sy - dy * cy * sp) * worldPerPx;
    };

    const project = (
      x: number,
      y: number,
      z: number,
      w: number,
      h: number,
      yaw: number,
      pitch: number,
      zoom: number,
      maxRad: number,
      tx: number,
      ty: number,
      tz: number,
    ) => {
      const rx = x - tx;
      const ry = y - ty;
      const rz = z - tz;
      const cy = Math.cos(yaw), sy = Math.sin(yaw);
      const cp = Math.cos(pitch), sp = Math.sin(pitch);
      const x1 = rx * cy - rz * sy;
      const z1 = rx * sy + rz * cy;
      const y2 = ry * cp - z1 * sp;
      const z2 = ry * sp + z1 * cp;
      const baseCamZ = Math.max(680, maxRad * 1.95);
      const camZ = baseCamZ / zoom;
      const persp = (baseCamZ * 0.82) / Math.max(80, camZ - z2);
      return { sx: w * 0.5 + x1 * persp, sy: h * 0.52 - y2 * persp, scale: persp, z: z2 };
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

      // Subtle architectural reference rings for Specs / Impl / Targets planes
      const planes: [number, number, string][] = [
        [-130, 175, "rgba(245, 158, 11, 0.14)"],
        [0, 225, "rgba(59, 130, 246, 0.12)"],
        [145, 115, "rgba(16, 185, 129, 0.14)"],
      ];
      for (const [py, pr, col] of planes) {
        ctx.beginPath();
        for (let s = 0; s <= 64; s++) {
          const a = (s / 64) * Math.PI * 2;
          const pt = project(Math.cos(a) * pr, py, Math.sin(a) * pr, w, h, st.yaw, st.pitch, st.zoom, st.maxRadius3D, st.tx, st.ty, st.tz);
          if (s === 0) ctx.moveTo(pt.sx, pt.sy);
          else ctx.lineTo(pt.sx, pt.sy);
        }
        ctx.strokeStyle = col;
        ctx.lineWidth = 1;
        ctx.stroke();
      }

      const projById = new Map<string, { n: Node3D; sx: number; sy: number; scale: number; z: number }>();
      const projected = st.nodes3D.map(n => {
        const p = project(n.x, n.y, n.z, w, h, st.yaw, st.pitch, st.zoom, st.maxRadius3D, st.tx, st.ty, st.tz);
        const item = { n, ...p };
        projById.set(n.mod.id, item);
        return item;
      });

      // Draw curved 3D import filaments (adaptive budget on 2,600+ module repos; 100% inside selected proof cone!)
      const pulsePhase = (now * 0.00045) % 1;
      const edgeStride = !st.coneIds && st.importEdges.length > 1200 ? Math.ceil(st.importEdges.length / 900) : 1;
      for (let ei = 0; ei < st.importEdges.length; ei++) {
        const e = st.importEdges[ei];
        const inCone = !st.coneIds || (st.coneIds.has(e.from) && st.coneIds.has(e.to));
        if (!st.coneIds && edgeStride > 1 && ei % edgeStride !== 0) continue;
        if (st.coneIds && !inCone && st.importEdges.length > 800) continue;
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
            ? "rgba(250, 250, 250, 0.48)"
            : "rgba(161, 161, 170, 0.16)"
          : "rgba(113, 113, 122, 0.04)";
        ctx.lineWidth = inCone && st.coneIds ? 1.4 : 0.8;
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
      let drawnLabels = 0;

      for (const item of projected) {
        const { n, sx, sy, scale } = item;
        const isSel = st.selectedModId === n.mod.id;
        const inCone = !st.coneIds || st.coneIds.has(n.mod.id);
        const inSearch = !st.searchMatchedIds || st.searchMatchedIds.has(n.mod.id);
        const alpha = inCone && inSearch ? 1 : 0.14;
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

        const wantLabel = isSel || (drawnLabels < 48 && (r >= 8.5 || (st.coneIds && inCone) || (st.searchMatchedIds && inSearch)));
        if (wantLabel) {
          drawnLabels++;
          ctx.font = `${isSel ? 600 : 400} 11px ui-monospace, SFMono-Regular, Menlo, monospace`;
          ctx.fillStyle = isSel ? "#FAFAFA" : "rgba(250, 250, 250, 0.78)";
          const shortName = n.mod.id.split(".").slice(-1)[0] || n.mod.id;
          ctx.fillText(shortName, sx + r + 6, sy + 4);
        }
        ctx.globalAlpha = 1;
        hits.push({ id: n.mod.id, x: sx, y: sy, r: Math.max(11, r + 5) });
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
        const nowTs = performance.now();
        const isDbl = Boolean(best && lastTapId === best.id && nowTs - lastTapAt < 340);
        lastTapAt = nowTs;
        lastTapId = best?.id || null;
        if (!best) {
          callbacksRef.current.onSelectModId(null);
        } else if (isDbl) {
          callbacksRef.current.onOpenReader(best.id);
        } else {
          callbacksRef.current.onSelectModId(best.id);
        }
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

      {modules.length === 0 && loading && (
        <div
          className="vl-glass cosmos-hud-dark"
          role="status"
          style={{
            position: "absolute",
            left: "50%",
            top: "50%",
            transform: "translate(-50%, -50%)",
            padding: "10px 18px",
            borderRadius: 999,
            fontSize: 13,
            color: "var(--text-1)",
            pointerEvents: "none",
          }}
        >
          正在加载 Lean 模块图谱…
        </div>
      )}

      {/* Top-Left Deep-Space Telemetry & Search Pill */}
      <div className="cosmos-hud-tl cosmos-hud-dark">
        <div className="cosmos-telemetry-pill vl-glass">
          <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 10 }}>
            <strong style={{ fontSize: 13.5, letterSpacing: "-0.02em" }}>
              3D 定理星群 · {projectId || "LEAN"}
            </strong>
            <span className="mono" style={{ fontSize: 11.5, color: "var(--text-2)" }}>
              {modules.length} 模块 · {totalDecls.toLocaleString()} 声明
            </span>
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
            <span style={{ color: "var(--text-3)" }}>
              {isCoarsePointer ? "单指旋转 · 双指缩放/平移 · 双击读码" : "左键旋转 · 右键平移 · 双击读码"}
            </span>
          </div>
          <SearchInput
            value={searchQuery}
            onChange={onSearchChange}
            placeholder="检索模块或 Lean 声明…"
            iconSize={13}
            paddingLeft={28}
            style={{ marginTop: 4 }}
          />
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
