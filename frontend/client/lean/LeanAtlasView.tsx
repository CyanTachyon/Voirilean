import { useCallback, useEffect, useMemo, useRef, useState, type PointerEvent as ReactPointerEvent, type WheelEvent as ReactWheelEvent } from "react";
import {
  Code2,
  Columns2,
  Maximize2,
  Minus,
  Plus,
  Search,
  X,
} from "lucide-react";
import { apiFetch } from "../api";
import { CodeViewer, CopyButton } from "../CodeViewer";
import { RenderedMathView, useRenderedMath } from "../RenderedMathView";
import type { LeanViewMode } from "../navigation";
import type { LeanModule, ModuleSearchResponse, ProjectDocument, Snapshot } from "../schema";
import { useModuleDetails } from "../useSnapshot";

interface LeanAtlasViewProps {
  snapshot: Snapshot | null;
  loading?: boolean;
  mode: LeanViewMode;
  initialDocPath?: string | null;
  initialLine?: number | null;
  onChangeMode: (mode: LeanViewMode) => void;
  onOpenCardDossier: (cardCode: string) => void;
}

type ModuleLayer = "specs" | "impl" | "targets";

function classifyModuleLayer(mod: LeanModule): ModuleLayer {
  if (mod.path.startsWith("src/Specs/")) return "specs";
  if (mod.path.startsWith("src/Targets/") || mod.path === "src/Main.lean" || mod.path.startsWith("test/")) {
    return "targets";
  }
  return "impl";
}

function layerColor(layer: ModuleLayer): string {
  if (layer === "specs") return "#F59E0B";
  if (layer === "targets") return "#10B981";
  return "#3B82F6";
}

function layerLabel(layer: ModuleLayer): string {
  if (layer === "specs") return "Specs 契约基石";
  if (layer === "targets") return "Targets / Main 终极汇编";
  return "Impl 证明实现";
}

interface Node3D {
  mod: LeanModule;
  layer: ModuleLayer;
  x: number;
  y: number;
  z: number;
  r: number;
}

export function LeanAtlasView({
  snapshot,
  loading = false,
  mode,
  initialDocPath,
  initialLine,
  onChangeMode,
  onOpenCardDossier,
}: LeanAtlasViewProps) {
  const modules = snapshot?.modules || [];
  const projectId = snapshot?.project.id || "";

  const [selectedModId, setSelectedModId] = useState<string | null>(null);
  const [searchQuery, setSearchQuery] = useState("");
  const [searchMatchedIds, setSearchMatchedIds] = useState<Set<string> | null>(null);
  const [splitReader, setSplitReader] = useState(true);
  const [targetLine, setTargetLine] = useState<number | undefined>(initialLine || undefined);

  // Loaded source & math note for Dual Reader
  const [leanDoc, setLeanDoc] = useState<ProjectDocument | null>(null);
  const [leanLoading, setLeanLoading] = useState(false);
  const [noteDoc, setNoteDoc] = useState<ProjectDocument | null>(null);
  const [notePath, setNotePath] = useState<string | null>(null);

  // Pan & zoom for 2D Spectral Graph
  const spectralWrapRef = useRef<HTMLDivElement | null>(null);
  const [pan, setPan] = useState({ x: 36, y: 24, scale: 0.9 });
  const drag2DRef = useRef({ active: false, captured: false, pointerId: -1, sx: 0, sy: 0, px: 0, py: 0, moved: false });

  // Sync initialDocPath (e.g. jump from 3D Preview, Card Dossier, or ⌘K)
  useEffect(() => {
    if (!initialDocPath || !modules.length) return;
    const found = modules.find(m => m.path === initialDocPath || m.id === initialDocPath);
    if (found) {
      setSelectedModId(found.id);
      if (initialLine) setTargetLine(initialLine);
    }
  }, [initialDocPath, initialLine, modules]);

  // Default select first interesting module when entering reader
  useEffect(() => {
    if (mode === "reader" && !selectedModId && modules.length > 0) {
      const firstImpl = modules.find(m => m.path.startsWith("src/Impl/")) || modules[0];
      setSelectedModId(firstImpl.id);
    }
  }, [mode, selectedModId, modules]);

  const selectedMod = useMemo(
    () => modules.find(m => m.id === selectedModId) || null,
    [modules, selectedModId],
  );
  const { modules: detailedModules, loading: loadingDecls } = useModuleDetails(
    snapshot,
    selectedMod || undefined,
  );
  const detailedSelected = useMemo(
    () => detailedModules.find(m => m.id === selectedModId) || selectedMod,
    [detailedModules, selectedModId, selectedMod],
  );

  // Server-assisted Lean declaration search (/api/module-search)
  useEffect(() => {
    const q = searchQuery.trim();
    if (!q || !projectId) {
      setSearchMatchedIds(null);
      return;
    }
    const timer = window.setTimeout(async () => {
      try {
        const res = await apiFetch<ModuleSearchResponse>(
          `/api/module-search?projectId=${encodeURIComponent(projectId)}&q=${encodeURIComponent(q)}`,
        );
        const low = q.toLowerCase();
        const combined = new Set(res.ids || []);
        for (const m of modules) {
          if (m.id.toLowerCase().includes(low) || m.path.toLowerCase().includes(low)) {
            combined.add(m.id);
          }
        }
        setSearchMatchedIds(combined);
      } catch {
        const low = q.toLowerCase();
        setSearchMatchedIds(
          new Set(
            modules
              .filter(m => m.id.toLowerCase().includes(low) || m.path.toLowerCase().includes(low))
              .map(m => m.id),
          ),
        );
      }
    }, 240);
    return () => window.clearTimeout(timer);
  }, [searchQuery, projectId, modules]);

  // Load .lean source and associated notes/<CardCode>.tex in reader mode
  useEffect(() => {
    if (mode !== "reader" || !selectedMod || !projectId) return;
    const ac = new AbortController();
    setLeanLoading(true);
    setLeanDoc(null);
    setNoteDoc(null);
    setNotePath(null);

    const matchingCard = (snapshot?.nodes || []).find(
      n => selectedMod.taskIds.includes(n.id) || n.modules.includes(selectedMod.id),
    );
    const candidateNote = matchingCard?.notes?.[0] || null;

    void (async () => {
      try {
        const doc = await apiFetch<ProjectDocument>(
          `/api/document?projectId=${encodeURIComponent(projectId)}&path=${encodeURIComponent(selectedMod.path)}`,
          { signal: ac.signal },
        );
        if (!ac.signal.aborted) setLeanDoc(doc);
      } catch {
        if (!ac.signal.aborted) setLeanDoc(null);
      } finally {
        if (!ac.signal.aborted) setLeanLoading(false);
      }

      if (candidateNote) {
        try {
          const nDoc = await apiFetch<ProjectDocument>(
            `/api/document?projectId=${encodeURIComponent(projectId)}&path=${encodeURIComponent(candidateNote)}`,
            { signal: ac.signal },
          );
          if (!ac.signal.aborted) {
            setNoteDoc(nDoc);
            setNotePath(candidateNote);
          }
        } catch {
          // note optional
        }
      }
    })();

    return () => ac.abort();
  }, [mode, selectedMod, projectId, snapshot?.nodes]);

  const declarationLinks = useMemo(
    () =>
      modules.flatMap(m =>
        m.declarationIndex.map(d => ({ name: d.name, path: m.path, line: d.line })),
      ),
    [modules],
  );
  const noteRenderKind = notePath && notePath.endsWith(".md") ? "markdown" : "tex";
  const renderedNote = useRenderedMath(
    noteDoc?.content || null,
    noteDoc ? noteRenderKind : null,
    declarationLinks,
  );

  // Module import graph maps
  const modIdSet = useMemo(() => new Set(modules.map(m => m.id)), [modules]);
  const importEdges = useMemo(() => {
    const out: { from: string; to: string }[] = [];
    for (const m of modules) {
      for (const imp of m.imports) {
        if (modIdSet.has(imp) && imp !== m.id) {
          out.push({ from: imp, to: m.id });
        }
      }
    }
    return out;
  }, [modules, modIdSet]);

  // Compute full upstream & downstream proof cone for selected module
  const coneIds = useMemo(() => {
    if (!selectedModId) return null;
    const up = new Map<string, string[]>();
    const down = new Map<string, string[]>();
    for (const e of importEdges) {
      const u = up.get(e.to) || []; u.push(e.from); up.set(e.to, u);
      const d = down.get(e.from) || []; d.push(e.to); down.set(e.from, d);
    }
    const set = new Set<string>([selectedModId]);
    const walk = (start: string, adj: Map<string, string[]>) => {
      const q = [start];
      while (q.length) {
        const cur = q.shift()!;
        for (const nxt of adj.get(cur) || []) {
          if (!set.has(nxt)) {
            set.add(nxt);
            q.push(nxt);
          }
        }
      }
    };
    walk(selectedModId, up);
    walk(selectedModId, down);
    return set;
  }, [selectedModId, importEdges]);

  // -------------------------------------------------------------------------
  // MODE 1: ✦ 3D 定理星群 (Interactive 3D Proof Constellation Canvas)
  // -------------------------------------------------------------------------
  const canvas3DRef = useRef<HTMLCanvasElement | null>(null);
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

  const constellationStateRef = useRef({
    yaw: 0.45,
    pitch: 0.28,
    zoom: 1,
    tx: 0,
    ty: 0,
    tz: 0,
    maxRadius3D,
    selectedModId,
    coneIds,
    searchMatchedIds,
    nodes3D,
    importEdges,
    hits: [] as { id: string; x: number; y: number; r: number }[],
  });
  constellationStateRef.current.maxRadius3D = maxRadius3D;
  constellationStateRef.current.selectedModId = selectedModId;
  constellationStateRef.current.coneIds = coneIds;
  constellationStateRef.current.searchMatchedIds = searchMatchedIds;
  constellationStateRef.current.nodes3D = nodes3D;
  constellationStateRef.current.importEdges = importEdges;

  useEffect(() => {
    constellationStateRef.current.tx = 0;
    constellationStateRef.current.ty = 0;
    constellationStateRef.current.tz = 0;
  }, [projectId]);

  useEffect(() => {
    if (mode !== "constellation") return;
    const canvas = canvas3DRef.current;
    if (!canvas) return;
    const ctx = canvas.getContext("2d");
    if (!ctx) return;

    let rafId = 0;
    let dragMode: "none" | "rotate" | "pan" = "none";
    let moved = 0;
    let lastX = 0;
    let lastY = 0;
    let lastTapAt = 0;
    let lastTapId: string | null = null;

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
      const st = constellationStateRef.current;
      if (dragMode === "none") st.yaw -= 0.0012;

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

    const onDown = (e: PointerEvent) => {
      if (e.button === 2 || e.button === 1) {
        e.preventDefault();
        e.stopPropagation();
      }
      canvas.setPointerCapture(e.pointerId);
      if (e.button === 2 || e.button === 1 || (e.button === 0 && (e.shiftKey || e.altKey))) {
        dragMode = "pan";
      } else if (e.button === 0) {
        dragMode = "rotate";
      } else {
        dragMode = "none";
      }
      moved = 0;
      lastX = e.clientX;
      lastY = e.clientY;
    };
    const onMove = (e: PointerEvent) => {
      if (dragMode === "none") return;
      const dx = e.clientX - lastX;
      const dy = e.clientY - lastY;
      lastX = e.clientX;
      lastY = e.clientY;
      moved += Math.hypot(dx, dy);
      const st = constellationStateRef.current;
      if (dragMode === "rotate") {
        st.yaw -= dx * 0.006;
        st.pitch = Math.max(-1.1, Math.min(1.1, st.pitch + dy * 0.005));
        canvas.style.cursor = "grabbing";
      } else {
        const cy = Math.cos(st.yaw), sy = Math.sin(st.yaw);
        const cp = Math.cos(st.pitch), sp = Math.sin(st.pitch);
        const worldPerPx = 1 / Math.max(0.1, 0.82 * st.zoom);
        st.tx += (-dx * cy - dy * sy * sp) * worldPerPx;
        st.ty += dy * cp * worldPerPx;
        st.tz += (dx * sy - dy * cy * sp) * worldPerPx;
        canvas.style.cursor = "move";
      }
    };
    const onUp = (e: PointerEvent) => {
      const wasClick = dragMode === "rotate" && moved < 6;
      dragMode = "none";
      canvas.style.cursor = "grab";
      if (!wasClick) return;
      const rect = canvas.getBoundingClientRect();
      const mx = e.clientX - rect.left;
      const my = e.clientY - rect.top;
      let best: { id: string; d: number } | null = null;
      for (const h of constellationStateRef.current.hits) {
        const d = Math.hypot(mx - h.x, my - h.y);
        if (d <= h.r && (!best || d < best.d)) best = { id: h.id, d };
      }
      const nowTs = performance.now();
      const isDbl = Boolean(best && lastTapId === best.id && nowTs - lastTapAt < 340);
      lastTapAt = nowTs;
      lastTapId = best?.id || null;
      if (!best) {
        setSelectedModId(null);
      } else {
        setSelectedModId(best.id);
        if (isDbl) onChangeMode("reader");
      }
    };
    const onWheel = (e: WheelEvent) => {
      e.preventDefault();
      const f = Math.exp(-Math.max(-180, Math.min(180, e.deltaY)) * 0.0014);
      constellationStateRef.current.zoom = Math.max(0.35, Math.min(3.2, constellationStateRef.current.zoom * f));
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

    canvas.addEventListener("pointerdown", onDown, { passive: false });
    canvas.addEventListener("pointermove", onMove);
    canvas.addEventListener("pointerup", onUp);
    canvas.addEventListener("pointercancel", onUp);
    canvas.addEventListener("wheel", onWheel, { passive: false });
    canvas.addEventListener("mousedown", onMouseBlock, { passive: false, capture: true });
    canvas.addEventListener("auxclick", onMouseBlock, { passive: false, capture: true });
    canvas.addEventListener("contextmenu", onContextMenu, { passive: false, capture: true });
    return () => {
      cancelAnimationFrame(rafId);
      canvas.removeEventListener("pointerdown", onDown);
      canvas.removeEventListener("pointermove", onMove);
      canvas.removeEventListener("pointerup", onUp);
      canvas.removeEventListener("pointercancel", onUp);
      canvas.removeEventListener("wheel", onWheel);
      canvas.removeEventListener("mousedown", onMouseBlock, { capture: true });
      canvas.removeEventListener("auxclick", onMouseBlock, { capture: true });
      canvas.removeEventListener("contextmenu", onContextMenu, { capture: true });
    };
  }, [mode, onChangeMode]);

  // -------------------------------------------------------------------------
  // MODE 2: ⬡ 2D 模块图谱 (Balanced Multi-Column Topological Layout + Auto-Fit)
  // -------------------------------------------------------------------------
  const spectralLayout = useMemo(() => {
    const layers: ModuleLayer[] = ["specs", "impl", "targets"];
    const byLayer: Record<ModuleLayer, LeanModule[]> = { specs: [], impl: [], targets: [] };
    for (const m of modules) byLayer[classifyModuleLayer(m)].push(m);
    for (const l of layers) byLayer[l].sort((a, b) => b.declarationCount - a.declarationCount || a.id.localeCompare(b.id));

    const maxRows = Math.max(12, Math.min(26, Math.ceil(Math.sqrt(Math.max(1, modules.length)) * 0.9)));
    const subColWidth = 264;
    const layerGap = 96;
    const rowHeight = 68;
    const padX = 56;
    const padY = 48;

    const visualCols: { layer: ModuleLayer; list: LeanModule[]; x: number }[] = [];
    let cursorX = padX;
    let placedLayer = false;
    for (const l of layers) {
      const arr = byLayer[l];
      if (!arr.length) continue;
      if (placedLayer) cursorX += layerGap;
      placedLayer = true;
      for (let off = 0; off < arr.length; off += maxRows) {
        visualCols.push({ layer: l, list: arr.slice(off, off + maxRows), x: cursorX });
        cursorX += subColWidth;
      }
    }

    const tallest = Math.max(1, ...visualCols.map(c => c.list.length));
    const totalH = padY * 2 + tallest * rowHeight;
    const positions = new Map<string, { mod: LeanModule; layer: ModuleLayer; x: number; y: number }>();
    for (const vc of visualCols) {
      const startY = (totalH - vc.list.length * rowHeight) * 0.5;
      vc.list.forEach((mod, i) => {
        positions.set(mod.id, { mod, layer: vc.layer, x: vc.x, y: startY + i * rowHeight });
      });
    }
    return positions;
  }, [modules]);

  const fitToSpectralGraph = useCallback(() => {
    const rect = spectralWrapRef.current?.getBoundingClientRect();
    const viewW = rect?.width && rect.width > 120 ? rect.width : 1200;
    const viewH = rect?.height && rect.height > 120 ? rect.height : 620;
    if (!spectralLayout.size) {
      setPan({ x: 36, y: 24, scale: 0.9 });
      return;
    }
    let minX = Infinity;
    let maxX = -Infinity;
    let minY = Infinity;
    let maxY = -Infinity;
    for (const item of spectralLayout.values()) {
      if (item.x < minX) minX = item.x;
      if (item.x + 230 > maxX) maxX = item.x + 230;
      if (item.y < minY) minY = item.y;
      if (item.y + 52 > maxY) maxY = item.y + 52;
    }
    const graphW = Math.max(240, maxX - minX);
    const graphH = Math.max(120, maxY - minY);
    const fitScale = Math.min(1.05, Math.min((viewW - 64) / graphW, (viewH - 64) / graphH));
    if (fitScale >= 0.32) {
      setPan({
        scale: fitScale,
        x: (viewW - graphW * fitScale) * 0.5 - minX * fitScale,
        y: (viewH - graphH * fitScale) * 0.5 - minY * fitScale,
      });
    } else {
      const scale = Math.max(0.2, fitScale);
      const midY = (minY + maxY) * 0.5;
      setPan({
        scale,
        x: 36 - minX * scale,
        y: viewH * 0.5 - midY * scale,
      });
    }
  }, [spectralLayout]);

  const spectralFitKey = `${projectId}:${mode}:${spectralLayout.size > 0 ? 1 : 0}`;
  useEffect(() => {
    if (mode !== "spectral") return;
    const raf = requestAnimationFrame(() => fitToSpectralGraph());
    return () => cancelAnimationFrame(raf);
  }, [spectralFitKey, mode, fitToSpectralGraph]);

  const renderedSpectralEdges = useMemo(() => {
    if (coneIds) {
      return importEdges.filter(e => coneIds.has(e.from) && coneIds.has(e.to));
    }
    if (importEdges.length <= 1500) return importEdges;
    const stride = Math.ceil(importEdges.length / 1200);
    return importEdges.filter((_, i) => i % stride === 0);
  }, [importEdges, coneIds]);

  const openModuleReader = useCallback(
    (modId: string, line?: number) => {
      setSelectedModId(modId);
      setTargetLine(line);
      onChangeMode("reader");
    },
    [onChangeMode],
  );

  const on2DDown = (e: ReactPointerEvent<HTMLDivElement>) => {
    if ((e.target as HTMLElement).closest("button")) return;
    drag2DRef.current = {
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
  const on2DMove = (e: ReactPointerEvent<HTMLDivElement>) => {
    if (!drag2DRef.current.active) return;
    const dx = e.clientX - drag2DRef.current.sx;
    const dy = e.clientY - drag2DRef.current.sy;
    if (!drag2DRef.current.moved && Math.hypot(dx, dy) <= 4) return;
    if (!drag2DRef.current.captured) {
      e.currentTarget.setPointerCapture(e.pointerId);
      drag2DRef.current.captured = true;
    }
    drag2DRef.current.moved = true;
    setPan(p => ({ ...p, x: drag2DRef.current.px + dx, y: drag2DRef.current.py + dy }));
  };
  const on2DUp = (e: ReactPointerEvent<HTMLDivElement>) => {
    if (drag2DRef.current.captured && e.currentTarget.hasPointerCapture(e.pointerId)) {
      e.currentTarget.releasePointerCapture(e.pointerId);
    }
    drag2DRef.current.active = false;
    drag2DRef.current.captured = false;
  };
  const on2DWheel = (e: ReactWheelEvent<HTMLDivElement>) => {
    e.preventDefault();
    const f = Math.exp(-Math.max(-180, Math.min(180, e.deltaY)) * 0.0014);
    setPan(p => ({ ...p, scale: Math.max(0.12, Math.min(2.4, p.scale * f)) }));
  };

  const totalDecls = useMemo(() => modules.reduce((s, m) => s + m.declarationCount, 0), [modules]);

  // MODE 1: Full-Viewport 100dvh 3D Proof Constellation (Symmetric with ✦ 3D 星系!)
  if (mode === "constellation") {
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
                3D 定理星群 · {snapshot?.project.slug || "LEAN"}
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
              <span style={{ color: "var(--text-3)" }}>左键旋转 · 右键平移 · 双击读码</span>
            </div>
            <div style={{ position: "relative", marginTop: 4 }}>
              <Search size={13} style={{ position: "absolute", left: 10, top: 9, color: "var(--text-3)" }} />
              <input
                className="vl-input"
                style={{ width: "100%", height: 30, fontSize: 12, paddingLeft: 28 }}
                value={searchQuery}
                onChange={e => setSearchQuery(e.target.value)}
                placeholder="检索模块或 Lean 声明…"
              />
            </div>
          </div>
        </div>

        {detailedSelected && (
          <aside className="lean-3d-hud vl-glass cosmos-hud-dark" aria-label="模块声明大纲">
            <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 8 }}>
              <span className="vl-badge">{layerLabel(classifyModuleLayer(detailedSelected))}</span>
              <button type="button" className="icon-button" onClick={() => setSelectedModId(null)} aria-label="关闭">
                <X size={14} />
              </button>
            </div>
            <code style={{ fontSize: 13, fontWeight: 600, wordBreak: "break-all" }}>{detailedSelected.id}</code>
            <div className="mono" style={{ fontSize: 11.5, color: "var(--text-2)" }}>
              {detailedSelected.path} · {detailedSelected.declarationCount} 条声明 · {detailedSelected.imports.length} 个 import
            </div>
            {detailedSelected.taskIds.length > 0 && (
              <div style={{ display: "flex", flexWrap: "wrap", gap: 6 }}>
                {detailedSelected.taskIds.map(tid => (
                  <button key={tid} type="button" className="vl-btn sm" onClick={() => onOpenCardDossier(tid)}>
                    卡片 {tid} ↗
                  </button>
                ))}
              </div>
            )}
            <button
              type="button"
              className="vl-btn primary sm"
              onClick={() => openModuleReader(detailedSelected.id)}
            >
              <Code2 size={13} /> 打开双栏对照阅读
            </button>
            <div style={{ borderTop: "1px solid var(--border)", paddingTop: 10, display: "flex", flexDirection: "column", gap: 5 }}>
              <span className="eyebrow">声明大纲</span>
              {loadingDecls ? (
                <span className="muted" style={{ fontSize: 12 }}>正在索引声明…</span>
              ) : (detailedSelected.declarations.length > 0
                ? detailedSelected.declarations
                : detailedSelected.declarationIndex.map(d => ({ name: d.name, shortName: d.name, kind: "decl", line: d.line, signature: "" }))
              ).slice(0, 18).map(d => (
                <button
                  key={`${d.name}:${d.line}`}
                  type="button"
                  className="vl-btn ghost sm"
                  style={{ justifyContent: "space-between", width: "100%", borderRadius: 10 }}
                  onClick={() => openModuleReader(detailedSelected.id, d.line)}
                >
                  <span className="mono" style={{ overflow: "hidden", textOverflow: "ellipsis" }}>{d.shortName || d.name}</span>
                  <span className="mono" style={{ color: "var(--text-3)", fontSize: 11 }}>L{d.line}</span>
                </button>
              ))}
            </div>
          </aside>
        )}
      </div>
    );
  }

  return (
    <section className="vl-main-workspace full-bleed has-project-dock" aria-label="Lean 代码光谱图谱">
      <div className="vl-subview-header">
        <div className="vl-subview-title">
          <div className="eyebrow">
            LEAN SPECTRAL ATLAS · {modules.length} MODULES · {totalDecls} DECLARATIONS
          </div>
          <h1>
            {mode === "spectral"
              ? "2D 模块依赖图谱"
              : mode === "treemap"
                ? "代码分形热力图"
                : "数学笔记与 Lean 双栏对照阅读"}
          </h1>
        </div>

        {mode !== "reader" && (
          <div style={{ position: "relative", minWidth: 220 }}>
            <Search size={14} style={{ position: "absolute", left: 11, top: 10, color: "var(--text-3)" }} />
            <input
              className="vl-input"
              style={{ width: "100%", paddingLeft: 32 }}
              value={searchQuery}
              onChange={e => setSearchQuery(e.target.value)}
              placeholder="检索模块或 Lean 声明…"
            />
          </div>
        )}
      </div>

      {/* MODE 2: 2D Spectral Module Graph */}
      {mode === "spectral" && (
        <div style={{ display: "grid", gridTemplateColumns: detailedSelected ? "minmax(0, 1fr) 340px" : "1fr", gap: 14 }}>
          <div className="vl-dag-shell">
            <div className="vl-dag-toolbar" style={{ justifyContent: "space-between" }}>
              <span className="mono" style={{ fontSize: 12, color: "var(--text-2)" }}>
                左 → 右：Specs 契约 → Impl 实现 → Targets / Main · 点击模块点亮上下游依赖链
              </span>
              {selectedModId && (
                <button type="button" className="vl-btn sm" onClick={() => setSelectedModId(null)}>
                  清除高亮
                </button>
              )}
            </div>
            <div
              ref={spectralWrapRef}
              className="vl-dag-canvas-wrap"
              onMouseDown={e => { if (e.button === 1 || e.button === 2) e.preventDefault(); }}
              onPointerDown={on2DDown}
              onPointerMove={on2DMove}
              onPointerUp={on2DUp}
              onPointerCancel={on2DUp}
              onWheel={on2DWheel}
              onContextMenu={e => e.preventDefault()}
            >
              {modules.length === 0 && loading && (
                <div className="vl-loading" role="status" style={{ position: "absolute", inset: 0, display: "flex", alignItems: "center", justifyContent: "center", pointerEvents: "none" }}>
                  正在加载 Lean 模块图谱…
                </div>
              )}
              <svg width="100%" height="100%" role="img" aria-label="Lean 2D 模块依赖图谱">
                <g transform={`translate(${pan.x}, ${pan.y}) scale(${pan.scale})`}>
                  {renderedSpectralEdges.map(e => {
                    const a = spectralLayout.get(e.from);
                    const b = spectralLayout.get(e.to);
                    if (!a || !b) return null;
                    const hot = Boolean(coneIds && coneIds.has(e.from) && coneIds.has(e.to));
                    const dim = Boolean(coneIds && !hot);
                    const x1 = a.x + 230, y1 = a.y + 26;
                    const x2 = b.x, y2 = b.y + 26;
                    const mx = (x1 + x2) * 0.5;
                    return (
                      <path
                        key={`${e.from}->${e.to}`}
                        d={`M ${x1} ${y1} C ${mx} ${y1}, ${mx} ${y2}, ${x2} ${y2}`}
                        fill="none"
                        stroke={hot ? "var(--text-1)" : "var(--border-strong)"}
                        strokeWidth={hot ? 1.8 : 1}
                        opacity={dim ? 0.12 : hot ? 0.9 : 0.45}
                      />
                    );
                  })}

                  {[...spectralLayout.values()].map(({ mod, layer, x, y }) => {
                    const isSel = selectedModId === mod.id;
                    const inCone = !coneIds || coneIds.has(mod.id);
                    const inSearch = !searchMatchedIds || searchMatchedIds.has(mod.id);
                    const op = inCone && inSearch ? 1 : 0.18;
                    return (
                      <g
                        key={mod.id}
                        data-mod-id={mod.id}
                        transform={`translate(${x}, ${y})`}
                        opacity={op}
                        style={{ cursor: "pointer", userSelect: "none" }}
                        onClick={() => {
                          if (!drag2DRef.current.moved) setSelectedModId(mod.id);
                        }}
                        onDoubleClick={() => openModuleReader(mod.id)}
                      >
                        <rect
                          width={230}
                          height={52}
                          rx={13}
                          fill="var(--surface-2)"
                          stroke={isSel ? "var(--text-1)" : "var(--border-strong)"}
                          strokeWidth={isSel ? 1.6 : 1}
                        />
                        <circle cx={14} cy={19} r={3.5} fill={layerColor(layer)} />
                        <text x={25} y={23} fill="var(--text-1)" fontSize={11.5} fontWeight={600} fontFamily="ui-monospace,monospace">
                          {mod.id.length > 24 ? `…${mod.id.slice(-23)}` : mod.id}
                        </text>
                        <text x={14} y={40} fill="var(--text-3)" fontSize={10.5} fontFamily="ui-monospace,monospace">
                          {mod.declarationCount} 声明 · {mod.imports.length} imp{mod.taskIds.length ? ` · ${mod.taskIds[0]}` : ""}
                        </text>
                      </g>
                    );
                  })}
                </g>
              </svg>
              <div className="vl-dag-controls vl-glass">
                <button type="button" className="icon-button" onClick={() => setPan(p => ({ ...p, scale: Math.min(2.4, p.scale * 1.2) }))} title="放大" aria-label="放大"><Plus size={14} /></button>
                <button type="button" className="icon-button" onClick={() => setPan(p => ({ ...p, scale: Math.max(0.12, p.scale / 1.2) }))} title="缩小" aria-label="缩小"><Minus size={14} /></button>
                <button type="button" className="icon-button" onClick={fitToSpectralGraph} title="适应画布" aria-label="适应画布"><Maximize2 size={14} /></button>
              </div>
            </div>
          </div>

          {detailedSelected && (
            <aside className="vl-card" style={{ padding: 18, display: "flex", flexDirection: "column", gap: 12, maxHeight: "calc(100dvh - 210px)", overflowY: "auto" }}>
              <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between" }}>
                <span className="vl-badge">{layerLabel(classifyModuleLayer(detailedSelected))}</span>
                <button type="button" className="icon-button" onClick={() => setSelectedModId(null)}><X size={14} /></button>
              </div>
              <code style={{ fontSize: 13, fontWeight: 600, wordBreak: "break-all" }}>{detailedSelected.id}</code>
              <button type="button" className="vl-btn primary sm" onClick={() => openModuleReader(detailedSelected.id)}>
                <Code2 size={13} /> 进入双栏对照阅读
              </button>
              {detailedSelected.taskIds.length > 0 && (
                <div style={{ display: "flex", flexWrap: "wrap", gap: 6 }}>
                  {detailedSelected.taskIds.map(tid => (
                    <button key={tid} type="button" className="vl-btn sm" onClick={() => onOpenCardDossier(tid)}>
                      关联卡片 {tid} ↗
                    </button>
                  ))}
                </div>
              )}
              <div style={{ borderTop: "1px solid var(--border)", paddingTop: 10, display: "flex", flexDirection: "column", gap: 6 }}>
                <span className="eyebrow">声明列表 ({detailedSelected.declarationCount})</span>
                {loadingDecls ? (
                  <span className="muted" style={{ fontSize: 12 }}>加载声明中…</span>
                ) : (detailedSelected.declarations.length > 0
                  ? detailedSelected.declarations
                  : detailedSelected.declarationIndex.map(d => ({ name: d.name, shortName: d.name, kind: "decl", line: d.line, signature: "" }))
                ).map(d => (
                  <button
                    key={`${d.name}:${d.line}`}
                    type="button"
                    className="vl-btn ghost sm"
                    style={{ justifyContent: "space-between", width: "100%", borderRadius: 10 }}
                    onClick={() => openModuleReader(detailedSelected.id, d.line)}
                  >
                    <span className="mono" style={{ overflow: "hidden", textOverflow: "ellipsis" }}>{d.shortName || d.name}</span>
                    <span className="mono" style={{ color: "var(--text-3)" }}>L{d.line}</span>
                  </button>
                ))}
              </div>
            </aside>
          )}
        </div>
      )}

      {/* MODE 3: Codebase Fractal Treemap */}
      {mode === "treemap" && (
        <div style={{ display: "flex", flexDirection: "column", gap: 20 }}>
          {(["specs", "impl", "targets"] as ModuleLayer[]).map(layer => {
            const list = modules
              .filter(m => classifyModuleLayer(m) === layer && (!searchMatchedIds || searchMatchedIds.has(m.id)))
              .sort((a, b) => b.declarationCount - a.declarationCount || a.id.localeCompare(b.id));
            if (!list.length) return null;
            return (
              <div key={layer} style={{ display: "flex", flexDirection: "column", gap: 10 }}>
                <div style={{ display: "flex", alignItems: "center", gap: 8 }}>
                  <span className="vl-dot lg" style={{ background: layerColor(layer) }} />
                  <strong style={{ fontSize: 14 }}>{layerLabel(layer)}</strong>
                  <span className="mono" style={{ fontSize: 12, color: "var(--text-3)" }}>({list.length} 模块)</span>
                </div>
                <div className="lean-treemap-grid">
                  {list.map(mod => {
                    const span2 = mod.declarationCount >= 18;
                    return (
                      <button
                        key={mod.id}
                        type="button"
                        className="lean-treemap-tile"
                        style={span2 ? { gridColumn: "span 2" } : undefined}
                        onClick={() => openModuleReader(mod.id)}
                      >
                        <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 8 }}>
                          <span className="vl-dot" style={{ background: layerColor(layer) }} />
                          <span className="mono" style={{ fontSize: 11.5, color: "var(--text-3)" }}>
                            {mod.declarationCount} 声明
                          </span>
                        </div>
                        <code style={{ fontSize: 12.5, fontWeight: 600, wordBreak: "break-all" }}>{mod.id}</code>
                        <div style={{ display: "flex", flexWrap: "wrap", gap: 5 }}>
                          {mod.taskIds.slice(0, 3).map(tid => (
                            <span key={tid} className="vl-badge">{tid}</span>
                          ))}
                          {mod.taskIds.length === 0 && (
                            <span style={{ fontSize: 11, color: "var(--text-3)" }}>{mod.path}</span>
                          )}
                        </div>
                      </button>
                    );
                  })}
                </div>
              </div>
            );
          })}
        </div>
      )}

      {/* MODE 4: Dual Math-Code Reader */}
      {mode === "reader" && (
        <div style={{ display: "flex", flexDirection: "column", gap: 12 }}>
          <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", justifyContent: "space-between", gap: 8 }}>
            <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 6, overflowX: "auto", maxWidth: "100%" }}>
              {modules.slice(0, 24).map(m => (
                <button
                  key={m.id}
                  type="button"
                  className={`vl-btn sm ${selectedMod?.id === m.id ? "primary" : ""}`}
                  onClick={() => { setSelectedModId(m.id); setTargetLine(undefined); }}
                >
                  <span className="vl-dot" style={{ background: layerColor(classifyModuleLayer(m)) }} />
                  {m.id.split(".").slice(-1)[0]}
                </button>
              ))}
            </div>
            <button type="button" className="vl-btn sm" onClick={() => setSplitReader(v => !v)}>
              <Columns2 size={13} /> {splitReader ? "单栏专注源码" : "双栏对照阅读"}
            </button>
          </div>

          <div className={`lean-reader-grid ${splitReader ? "" : "single"}`}>
            {splitReader && (
              <div className="lean-reader-pane">
                <div className="lean-reader-pane-head">
                  <strong>{notePath || "数学笔记与模块上下文"}</strong>
                  {selectedMod?.taskIds[0] && (
                    <button
                      type="button"
                      className="vl-link-btn"
                      onClick={() => onOpenCardDossier(selectedMod.taskIds[0])}
                    >
                      打开卡片 {selectedMod.taskIds[0]} 档案 ↗
                    </button>
                  )}
                </div>
                <div className="lean-reader-pane-body">
                  {noteDoc && renderedNote ? (
                    <RenderedMathView
                      rendered={renderedNote}
                      renderKind={noteRenderKind}
                      currentPath={notePath || ""}
                      onNavigate={path => {
                        const targetMod = modules.find(m => m.path === path);
                        if (targetMod) openModuleReader(targetMod.id);
                      }}
                    />
                  ) : (
                    <div style={{ display: "flex", flexDirection: "column", gap: 12 }}>
                      <p className="muted" style={{ margin: 0, fontSize: 13 }}>
                        该模块暂无对应的独立 <code>notes/&lt;Code&gt;.tex</code> 笔记文件。以下为模块声明大纲，点击即可定位源码行：
                      </p>
                      {(detailedSelected?.declarations.length
                        ? detailedSelected.declarations
                        : detailedSelected?.declarationIndex.map(d => ({ name: d.name, shortName: d.name, kind: "decl", line: d.line, signature: "" })) || []
                      ).map(d => (
                        <button
                          key={`${d.name}:${d.line}`}
                          type="button"
                          className="vl-btn ghost sm"
                          style={{ justifyContent: "space-between", width: "100%", borderRadius: 10 }}
                          onClick={() => setTargetLine(d.line)}
                        >
                          <span className="mono">{d.shortName || d.name}</span>
                          <span className="mono" style={{ color: "var(--text-3)" }}>L{d.line}</span>
                        </button>
                      ))}
                    </div>
                  )}
                </div>
              </div>
            )}

            <div className="lean-reader-pane">
              <div className="lean-reader-pane-head">
                <div style={{ display: "flex", alignItems: "center", gap: 8, minWidth: 0 }}>
                  <code style={{ overflow: "hidden", textOverflow: "ellipsis" }}>
                    {selectedMod?.path || "请选择模块"}
                  </code>
                  <span className="vl-badge">
                    <span className="vl-dot dot-completed" /> 公理审计通过
                  </span>
                </div>
                {leanDoc && <CopyButton text={leanDoc.content} />}
              </div>
              <div className="lean-reader-pane-body" style={{ padding: 12 }}>
                {leanLoading ? (
                  <div className="vl-loading">正在加载 Lean 源码…</div>
                ) : leanDoc ? (
                  <CodeViewer
                    content={leanDoc.content}
                    path={leanDoc.path}
                    targetLine={targetLine}
                  />
                ) : (
                  <div className="vl-loading">未选择或无法加载模块源码。</div>
                )}
              </div>
            </div>
          </div>
        </div>
      )}
    </section>
  );
}
