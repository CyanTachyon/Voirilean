import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { BookOpen, FolderOpen, Network, RotateCcw, Search } from "lucide-react";
import { setBoundedCache } from "../format";
import type { LeanModule } from "../schema";
import type { ThemeMode } from "../spatial/SpatialSceneAdapter";
import {
  buildLeanBloomLayout,
  resolveLeanNodeRgb,
  type LeanBloomLayout,
  type LeanBloomNode,
  type LeanColorMode,
} from "./leanLayout";
import {
  LeanBloomSceneController,
  type LeanCameraPose,
  type LeanOverlayFrame,
} from "./leanScene";
import { LeanLoadingOverlay, ModuleInspectorAside } from "./LeanShared";
import "./leanAtlas.css";

interface LeanConstellation3DProps {
  projectId: string;
  projectTitle?: string;
  theme: ThemeMode;
  modules: LeanModule[];
  loading: boolean;
  totalDecls: number;
  selectedModId: string | null;
  detailedSelected: LeanModule | null;
  loadingDecls: boolean;
  suspended?: boolean;
  onSelectModId: (id: string | null) => void;
  onOpenReader: (modId: string, line?: number) => void;
  onOpenCardDossier: (cardCode: string) => void;
  onOpenOverview?: () => void;
  onOpenDocs?: () => void;
  onSwitchTo2D?: () => void;
}

const layoutCache = new Map<string, LeanBloomLayout>();
const savedLeanViews = new Map<string, LeanCameraPose>();

function computeModulesFingerprint(modules: readonly LeanModule[]): string {
  const n = modules.length;
  if (n === 0) return "0";
  let declSum = 0;
  let impSum = 0;
  let hash = 2166136261;
  for (let i = 0; i < n; i++) {
    const m = modules[i]!;
    declSum += m.declarationCount;
    impSum += m.imports.length;
    const s = m.id;
    for (let j = 0; j < s.length; j++) {
      hash = Math.imul(hash ^ s.charCodeAt(j), 16777619);
    }
    const bh = m.blobHash;
    for (let j = 0; j < bh.length; j++) {
      hash = Math.imul(hash ^ bh.charCodeAt(j), 16777619);
    }
  }
  return `${n}:${modules[0]!.id}:${modules[n - 1]!.id}:${declSum}:${impSum}:${hash >>> 0}`;
}

function getCachedLeanLayout(projectId: string, modules: readonly LeanModule[]): LeanBloomLayout {
  if (modules.length === 0) return buildLeanBloomLayout(modules);
  const key = `${projectId}:${computeModulesFingerprint(modules)}`;
  const cached = layoutCache.get(key);
  if (cached) {
    layoutCache.delete(key);
    layoutCache.set(key, cached);
    return cached;
  }
  const built = buildLeanBloomLayout(modules);
  setBoundedCache(layoutCache, key, built, 4);
  return built;
}

const COLOR_MODES: ReadonlyArray<{ id: LeanColorMode; label: string; title: string }> = [
  { id: "depth", label: "深度", title: "按真实 import 拓扑深度着色（根基 → 主定理）" },
  { id: "hub", label: "枢纽", title: "按被引用频次与声明体量着色（突出核心引理枢纽）" },
  { id: "role", label: "角色", title: "按 Specs / Impl / Targets / Docs 模块角色着色" },
];

function rgbCss([r, g, b]: [number, number, number]): string {
  return `rgb(${Math.round(r * 255)}, ${Math.round(g * 255)}, ${Math.round(b * 255)})`;
}

export function LeanConstellation3D({
  projectId,
  projectTitle,
  theme,
  modules,
  loading,
  totalDecls,
  selectedModId,
  detailedSelected,
  loadingDecls,
  suspended = false,
  onSelectModId,
  onOpenReader,
  onOpenCardDossier,
  onOpenOverview,
  onOpenDocs,
  onSwitchTo2D,
}: LeanConstellation3DProps) {
  const hostRef = useRef<HTMLDivElement | null>(null);
  const controllerRef = useRef<LeanBloomSceneController | null>(null);
  const dockRef = useRef<HTMLDivElement | null>(null);
  const pinElsRef = useRef(new Map<string, HTMLButtonElement>());
  const pinSizesRef = useRef(new Map<string, { w: number; h: number }>());
  const sectorElsRef = useRef(new Map<string, HTMLSpanElement>());
  const sectorSizesRef = useRef(new Map<string, { w: number; h: number }>());
  const lastSizeBucketRef = useRef<boolean | null>(null);
  const searchInputRef = useRef<HTMLInputElement | null>(null);
  const hoverCardRef = useRef<HTMLDivElement | null>(null);
  const hoverPosRef = useRef<{ x: number; y: number }>({ x: 0, y: 0 });
  const projectIdRef = useRef(projectId);
  projectIdRef.current = projectId;

  const [colorMode, setColorMode] = useState<LeanColorMode>("depth");
  const [hoveredNode, setHoveredNode] = useState<LeanBloomNode | null>(null);
  const [webglError, setWebglError] = useState<string>("");
  const [searchOpen, setSearchOpen] = useState(false);
  const [quickQuery, setQuickQuery] = useState("");

  // Defer heavy layout + WebGL upload by two animation frames on project/module switch
  // so the loading animation paints immediately instead of freezing on the old frame.
  const targetLayoutKey = `${projectId}:${modules.length}:${computeModulesFingerprint(modules)}`;
  const [committed, setCommitted] = useState<{ key: string; projectId: string; layout: LeanBloomLayout }>(() => ({
    key: targetLayoutKey,
    projectId,
    layout: getCachedLeanLayout(projectId, modules),
  }));
  const isLayoutStale = committed.key !== targetLayoutKey;
  const isSwitching = loading || isLayoutStale;
  const layout = committed.layout;
  const layoutRef = useRef(layout);
  layoutRef.current = layout;

  useEffect(() => {
    if (committed.key === targetLayoutKey) return;
    if (loading) return;
    let cancelled = false;
    let innerRaf = 0;
    const outerRaf = window.requestAnimationFrame(() => {
      innerRaf = window.requestAnimationFrame(() => {
        if (cancelled) return;
        const nextLayout = getCachedLeanLayout(projectId, modules);
        controllerRef.current?.setLayout(nextLayout);
        setCommitted({ key: targetLayoutKey, projectId, layout: nextLayout });
      });
    });
    return () => {
      cancelled = true;
      window.cancelAnimationFrame(outerRaf);
      if (innerRaf) window.cancelAnimationFrame(innerRaf);
    };
  }, [committed.key, targetLayoutKey, loading, projectId, modules]);

  const selectedBloomNode = useMemo(() => {
    if (!selectedModId) return null;
    const idx = layout.nodeIndexById.get(selectedModId);
    return idx !== undefined ? layout.nodes[idx] || null : null;
  }, [layout, selectedModId]);

  const landmarkNodes = useMemo<LeanBloomNode[]>(() => {
    const seen = new Set<string>();
    const list: LeanBloomNode[] = [];
    if (selectedBloomNode) {
      seen.add(selectedBloomNode.id);
      list.push(selectedBloomNode);
    }
    for (const idx of layout.landmarkIndices) {
      const nd = layout.nodes[idx];
      if (nd && !seen.has(nd.id)) {
        seen.add(nd.id);
        list.push(nd);
      }
    }
    return list;
  }, [layout, selectedBloomNode]);

  const overlayStateRef = useRef({ selectedModId, hasInspector: Boolean(detailedSelected) });
  overlayStateRef.current = { selectedModId, hasInspector: Boolean(detailedSelected) };

  const positionHoverCard = useCallback((x: number, y: number) => {
    hoverPosRef.current = { x, y };
    const card = hoverCardRef.current;
    if (!card) return;
    const vw = hostRef.current?.clientWidth || 1200;
    const vh = hostRef.current?.clientHeight || 700;
    const tx = Math.max(14, Math.min(vw - 260, x + 14));
    const ty = Math.max(76, Math.min(vh - 140, y - 48));
    card.style.transform = `translate3d(${Math.round(tx)}px, ${Math.round(ty)}px, 0)`;
  }, []);

  const applyOverlayFrame = useCallback((frame: LeanOverlayFrame) => {
    const { width, height, landmarks, sectors } = frame;
    const mobile = width <= 768;
    if (lastSizeBucketRef.current !== null && lastSizeBucketRef.current !== mobile) {
      pinSizesRef.current.clear();
      sectorSizesRef.current.clear();
    }
    lastSizeBucketRef.current = mobile;

    const { selectedModId: selId, hasInspector } = overlayStateRef.current;
    const maxPills = mobile ? 3 : 6;
    const minLeft = mobile ? 10 : 76;
    const maxRight = hasInspector && !mobile ? Math.max(220, width - 384) : width - 14;
    const minTop = 74;
    const maxBottom = height - (mobile ? 148 : 88);

    // Phase 1: Batch all layout reads (cached per landmark/sector key)
    const pinMeasures: Array<{ id: string; el: HTMLButtonElement; x: number; y: number; w: number; h: number }> = [];
    for (const item of landmarks) {
      const id = item.node.id;
      const el = pinElsRef.current.get(id);
      if (!el) continue;
      let sz = pinSizesRef.current.get(id);
      if (!sz) {
        sz = { w: el.offsetWidth || 96, h: el.offsetHeight || 22 };
        pinSizesRef.current.set(id, sz);
      }
      pinMeasures.push({ id, el, x: item.x, y: item.y, w: sz.w, h: sz.h });
    }
    const sectorMeasures: Array<{ key: string; el: HTMLSpanElement; x: number; y: number; w: number; h: number }> = [];
    for (const s of sectors) {
      const el = sectorElsRef.current.get(s.key);
      if (!el) continue;
      let sz = sectorSizesRef.current.get(s.key);
      if (!sz) {
        sz = { w: el.offsetWidth || 64, h: el.offsetHeight || 14 };
        sectorSizesRef.current.set(s.key, sz);
      }
      sectorMeasures.push({ key: s.key, el, x: s.x, y: s.y, w: sz.w, h: sz.h });
    }

    // Phase 2: Pure collision resolution
    const placed: Array<{ l: number; r: number; t: number; b: number }> = [];
    const pinWrites: Array<{ el: HTMLButtonElement; visible: boolean; x?: number; y?: number }> = [];
    const visiblePinIds = new Set<string>();
    for (const m of pinMeasures) {
      const isSel = m.id === selId;
      const l = m.x - m.w * 0.5;
      const r = m.x + m.w * 0.5;
      const t = m.y - 16 - m.h;
      const b = m.y - 16;
      const outOfBounds = l < minLeft || r > maxRight || t < minTop || b > maxBottom;
      const overlaps = !isSel && placed.some(p => l < p.r + 14 && r + 14 > p.l && t < p.b + 10 && b + 10 > p.t);
      if ((!isSel && placed.length >= maxPills) || (!isSel && outOfBounds) || overlaps) {
        pinWrites.push({ el: m.el, visible: false });
      } else {
        placed.push({ l, r, t, b });
        visiblePinIds.add(m.id);
        pinWrites.push({
          el: m.el,
          visible: true,
          x: Math.round(Math.max(minLeft, Math.min(maxRight - m.w, l))),
          y: Math.round(Math.max(minTop, Math.min(maxBottom - m.h, t))),
        });
      }
    }

    const sectorWrites: Array<{ el: HTMLSpanElement; visible: boolean; x?: number; y?: number }> = [];
    const visibleSectorKeys = new Set<string>();
    for (const sm of sectorMeasures) {
      const l = sm.x - sm.w * 0.5;
      const t = sm.y - sm.h * 0.5;
      const r = l + sm.w;
      const b = t + sm.h;
      const blocked =
        mobile ||
        Boolean(selId) ||
        l < minLeft ||
        r > maxRight ||
        t < minTop + 34 ||
        b > maxBottom - 16 ||
        sm.y < height * 0.34 ||
        placed.some(p => l < p.r + 22 && r + 22 > p.l && t < p.b + 18 && b + 18 > p.t);
      if (blocked) {
        sectorWrites.push({ el: sm.el, visible: false });
      } else {
        visibleSectorKeys.add(sm.key);
        sectorWrites.push({ el: sm.el, visible: true, x: Math.round(l), y: Math.round(t) });
      }
    }

    // Phase 3: Batch all DOM style writes
    for (const w of pinWrites) {
      if (w.visible) {
        w.el.style.visibility = "visible";
        w.el.style.transform = `translate3d(${w.x}px, ${w.y}px, 0)`;
      } else {
        w.el.style.visibility = "hidden";
      }
    }
    for (const [id, el] of pinElsRef.current.entries()) {
      if (!visiblePinIds.has(id)) el.style.visibility = "hidden";
    }
    for (const w of sectorWrites) {
      if (w.visible) {
        w.el.style.opacity = "0.68";
        w.el.style.transform = `translate3d(${w.x}px, ${w.y}px, 0)`;
      } else {
        w.el.style.opacity = "0";
      }
    }
    for (const [key, el] of sectorElsRef.current.entries()) {
      if (!visibleSectorKeys.has(key)) el.style.opacity = "0";
    }
  }, []);

  const callbacksRef = useRef({ onSelectModId, applyOverlayFrame, positionHoverCard });
  callbacksRef.current = { onSelectModId, applyOverlayFrame, positionHoverCard };

  useEffect(() => {
    pinSizesRef.current.clear();
  }, [landmarkNodes]);

  useEffect(() => {
    sectorSizesRef.current.clear();
  }, [layout.sectors]);

  useLayoutEffect(() => {
    if (hoveredNode) {
      positionHoverCard(hoverPosRef.current.x, hoverPosRef.current.y);
    }
  }, [hoveredNode, positionHoverCard]);

  // Close quick search popover on outside click / Escape
  useEffect(() => {
    if (!searchOpen) return;
    window.requestAnimationFrame(() => searchInputRef.current?.focus());
    const onDown = (e: MouseEvent) => {
      if (dockRef.current?.contains(e.target as Node)) return;
      setSearchOpen(false);
    };
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        e.stopPropagation();
        setSearchOpen(false);
      }
    };
    document.addEventListener("mousedown", onDown);
    window.addEventListener("keydown", onKey, true);
    return () => {
      document.removeEventListener("mousedown", onDown);
      window.removeEventListener("keydown", onKey, true);
    };
  }, [searchOpen]);

  // Reset local search & hover card when project changes
  useEffect(() => {
    setQuickQuery("");
    setSearchOpen(false);
    setHoveredNode(null);
  }, [projectId]);

  // Mount Three.js scene controller once
  useEffect(() => {
    const host = hostRef.current;
    if (!host) return;
    try {
      const ctrl = new LeanBloomSceneController(host, layoutRef.current, theme, colorMode, {
        onSelect: modId => {
          callbacksRef.current.onSelectModId(modId);
          if (modId) ctrl.focusModule(modId, true);
        },
        onHoverChange: node => setHoveredNode(node),
        onHoverMove: (x, y) => callbacksRef.current.positionHoverCard(x, y),
        onOverlayFrame: frame => callbacksRef.current.applyOverlayFrame(frame),
        onWebglError: err => setWebglError(err),
      });
      const savedPose = projectIdRef.current ? savedLeanViews.get(projectIdRef.current) : undefined;
      if (savedPose && layoutRef.current.nodes.length > 0) {
        ctrl.restoreView(savedPose);
      }
      if (suspended) ctrl.setSuspended(true);
      controllerRef.current = ctrl;
      setWebglError("");
      return () => {
        if (projectIdRef.current && layoutRef.current.nodes.length > 0) {
          setBoundedCache(savedLeanViews, projectIdRef.current, ctrl.exportView(), 4);
        }
        ctrl.dispose();
        controllerRef.current = null;
      };
    } catch (err) {
      setWebglError(err instanceof Error ? err.message : "当前环境暂不支持 WebGL 渲染");
      return;
    }
    // Intentionally initialize WebGL context once; updates flow through imperative setters below.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  useEffect(() => {
    controllerRef.current?.setSuspended(suspended);
  }, [suspended]);

  useEffect(() => {
    controllerRef.current?.setLayout(layout);
  }, [layout]);

  useEffect(() => {
    controllerRef.current?.setTheme(theme);
  }, [theme]);

  useEffect(() => {
    controllerRef.current?.setColorMode(colorMode);
  }, [colorMode]);

  useEffect(() => {
    controllerRef.current?.setSelectedId(selectedModId);
  }, [selectedModId]);

  useLayoutEffect(() => {
    controllerRef.current?.requestOverlaySync();
  }, [landmarkNodes, detailedSelected, selectedModId]);

  const filteredNodes = useMemo(() => {
    const q = quickQuery.trim().toLowerCase();
    if (!q) return null;
    return layout.nodes.filter(
      nd => nd.id.toLowerCase().includes(q) || nd.mod.path.toLowerCase().includes(q),
    );
  }, [layout.nodes, quickQuery]);

  const matchedNodes = useMemo<LeanBloomNode[]>(() => {
    if (!filteredNodes) {
      return [...layout.nodes]
        .sort((a, b) => b.hubScore - a.hubScore || b.mod.declarationCount - a.mod.declarationCount)
        .slice(0, 12);
    }
    return [...filteredNodes].sort((a, b) => b.hubScore - a.hubScore).slice(0, 16);
  }, [layout.nodes, filteredNodes]);

  const searchMatchIds = useMemo(() => {
    if (!filteredNodes) return null;
    return new Set(filteredNodes.map(nd => nd.id));
  }, [filteredNodes]);

  useEffect(() => {
    controllerRef.current?.setSearchMatchIds(searchMatchIds);
  }, [searchMatchIds]);

  const handleReset = useCallback(() => {
    onSelectModId(null);
    setQuickQuery("");
    controllerRef.current?.resetCamera();
  }, [onSelectModId]);

  const handlePickNode = useCallback(
    (modId: string) => {
      onSelectModId(modId);
      setSearchOpen(false);
      controllerRef.current?.focusModule(modId, true);
    },
    [onSelectModId],
  );

  const legendItems = useMemo(() => {
    if (colorMode === "hub") {
      return [
        { label: "枝叶", color: rgbCss(resolveLeanNodeRgb({ depthNorm: 0.5, hubScore: 0.1, layer: "impl" }, "hub", theme)) },
        { label: "中枢", color: rgbCss(resolveLeanNodeRgb({ depthNorm: 0.5, hubScore: 0.55, layer: "impl" }, "hub", theme)) },
        { label: "核心枢纽", color: rgbCss(resolveLeanNodeRgb({ depthNorm: 0.5, hubScore: 0.95, layer: "impl" }, "hub", theme)) },
      ];
    }
    if (colorMode === "role") {
      return [
        { label: "Specs", color: rgbCss(resolveLeanNodeRgb({ depthNorm: 0, hubScore: 0, layer: "specs" }, "role", theme)) },
        { label: "Impl", color: rgbCss(resolveLeanNodeRgb({ depthNorm: 0.5, hubScore: 0, layer: "impl" }, "role", theme)) },
        { label: "Targets", color: rgbCss(resolveLeanNodeRgb({ depthNorm: 1, hubScore: 0, layer: "targets" }, "role", theme)) },
      ];
    }
    return [
      { label: "根基 D0", color: rgbCss(resolveLeanNodeRgb({ depthNorm: 0, hubScore: 0, layer: "specs" }, "depth", theme)) },
      { label: "引理脉", color: rgbCss(resolveLeanNodeRgb({ depthNorm: 0.5, hubScore: 0, layer: "impl" }, "depth", theme)) },
      { label: `主定理 D${layout.maxDepth}`, color: rgbCss(resolveLeanNodeRgb({ depthNorm: 1, hubScore: 0, layer: "targets" }, "depth", theme)) },
    ];
  }, [colorMode, theme, layout.maxDepth]);

  const showHoverCard = Boolean(!isSwitching && hoveredNode && detailedSelected?.id !== hoveredNode.id);

  return (
    <div className="lean-bloom-stage" aria-label="Lean 3D 依赖拓扑图">
      <div
        ref={hostRef}
        className="lean-bloom-host"
        style={{
          opacity: isSwitching ? 0.35 : 1,
          transition: isSwitching ? "opacity 160ms ease" : "opacity 240ms ease",
        }}
      />

      {isSwitching && <LeanLoadingOverlay dark={theme === "dark"} />}

      {webglError && (
        <div className="lean-fallback-card vl-glass" role="alert">
          <strong style={{ fontSize: 14 }}>当前环境无法启用 3D WebGL 图谱</strong>
          <span className="muted" style={{ fontSize: 12.5 }}>
            {webglError}。您可以切换至 2D 模块依赖图谱继续浏览。
          </span>
          {onSwitchTo2D && (
            <button type="button" className="vlm-btn vlm-btn-cta vlm-btn-sm" onClick={onSwitchTo2D}>
              <Network size={13} /> 切换 2D 模块图谱
            </button>
          )}
        </div>
      )}

      {/* Quiet outer namespace compass labels */}
      {!isSwitching && (
        <div className="lean-sector-layer" aria-hidden="true">
          {layout.sectors.slice(0, 8).map(s =>
            s.key === "其他" ? null : (
              <span
                key={s.key}
                ref={el => {
                  if (el) sectorElsRef.current.set(s.key, el);
                  else sectorElsRef.current.delete(s.key);
                }}
                className="lean-sector-tag mono"
              >
                {s.label}
              </span>
            ),
          )}
        </div>
      )}

      {/* Collision-free hub landmark pills */}
      {!isSwitching && (
        <div className="lean-pin-layer">
          {landmarkNodes.map(nd => {
            const isSel = nd.id === selectedModId;
            const dotCol = rgbCss(resolveLeanNodeRgb(nd, colorMode, theme));
            return (
              <button
                key={nd.id}
                type="button"
                ref={el => {
                  if (el) pinElsRef.current.set(nd.id, el);
                  else pinElsRef.current.delete(nd.id);
                }}
                className={`lean-pin-pill mono${isSel ? " is-selected" : ""}`}
                onClick={() => handlePickNode(nd.id)}
                title={`${nd.id} · D${nd.topoDepth} · ${nd.mod.declarationCount} 声明`}
              >
                <span className="lean-pin-dot" style={{ background: dotCol }} />
                <span>{nd.shortName}</span>
              </button>
            );
          })}
        </div>
      )}

      {/* Top-right restrained mineral legend (hidden while inspector open) */}
      {!detailedSelected && modules.length > 0 && (
        <div className="lean-realm-legend vl-glass" aria-hidden="true">
          {legendItems.map(item => (
            <span key={item.label}>
              <i style={{ background: item.color }} />
              {item.label}
            </span>
          ))}
        </div>
      )}

      {/* Lightweight hover micro-card */}
      {showHoverCard && hoveredNode && (
        <div
          ref={hoverCardRef}
          className="lean-hover-card"
          aria-hidden="true"
        >
          <div className="lean-hover-title mono">
            <span
              className="lean-pin-dot"
              style={{ background: rgbCss(resolveLeanNodeRgb(hoveredNode, colorMode, theme)) }}
            />
            <span>{hoveredNode.id.replace(/^src\./, "")}</span>
          </div>
          <div className="lean-hover-meta mono">
            <span>D{hoveredNode.topoDepth}</span>
            <span>{hoveredNode.mod.declarationCount} 声明</span>
            <span className="is-up">↑{hoveredNode.upstreamCount}</span>
            <span className="is-down">↓{hoveredNode.downstreamCount}</span>
            {hoveredNode.externalImportCount > 0 && <span>外依 {hoveredNode.externalImportCount}</span>}
            {hoveredNode.isolated && <span>孤立模块</span>}
          </div>
        </div>
      )}

      {/* Right-hand dual-realm module inspector */}
      {detailedSelected && (
        <ModuleInspectorAside
          module={detailedSelected}
          loadingDecls={loadingDecls}
          variant="hud"
          theme={theme}
          topoMeta={
            selectedBloomNode
              ? {
                  topoDepth: selectedBloomNode.topoDepth,
                  upstreamCount: selectedBloomNode.upstreamCount,
                  downstreamCount: selectedBloomNode.downstreamCount,
                  externalImportCount: selectedBloomNode.externalImportCount,
                }
              : undefined
          }
          onClose={() => onSelectModId(null)}
          onOpenReader={onOpenReader}
          onOpenCardDossier={onOpenCardDossier}
        />
      )}

      {/* Unified bottom-center frosted telemetry dock */}
      <div ref={dockRef} className="vl-telemetry-dock lean-bloom-dock" role="region" aria-label="Lean 图谱导航与遥测">
        {searchOpen && (
          <div className="lean-search-popover vl-glass" role="dialog" aria-label="定位 Lean 模块">
            <input
              ref={searchInputRef}
              type="search"
              className="lean-search-input mono"
              placeholder="输入模块名或路径定位…"
              value={quickQuery}
              onChange={e => setQuickQuery(e.target.value)}
            />
            <div className="lean-search-list">
              {matchedNodes.length === 0 ? (
                <div className="lean-search-empty">未找到匹配模块</div>
              ) : (
                matchedNodes.map(nd => (
                  <button
                    key={nd.id}
                    type="button"
                    className="lean-search-item"
                    onClick={() => handlePickNode(nd.id)}
                  >
                    <span className="lean-search-item-main mono">
                      <span
                        className="lean-pin-dot"
                        style={{ background: rgbCss(resolveLeanNodeRgb(nd, colorMode, theme)) }}
                      />
                      <span>{nd.id.replace(/^src\./, "")}</span>
                    </span>
                    <span className="lean-search-item-meta mono">
                      D{nd.topoDepth} · {nd.mod.declarationCount}
                    </span>
                  </button>
                ))
              )}
            </div>
          </div>
        )}

        <div className="vl-telemetry-bar vl-glass">
          <span className="vl-telemetry-seg vl-telemetry-proj-title" title={projectTitle || projectId}>
            <strong>{projectTitle || projectId || "Lean 图谱"}</strong>
            <span className="vl-telemetry-val mono lean-hide-sm">
              {isSwitching
                ? "加载中…"
                : `${modules.length.toLocaleString()} 模块 · ${totalDecls.toLocaleString()} 声明 · ${layout.maxDepth + 1} 层`}
            </span>
          </span>

          <span className="vl-telemetry-sep lean-hide-sm" aria-hidden="true" />

          <div className="vl-telemetry-actions lean-hide-sm" role="group" aria-label="着色维度">
            {COLOR_MODES.map(m => (
              <button
                key={m.id}
                type="button"
                className={`lean-bloom-color-chip${colorMode === m.id ? " active" : ""}`}
                title={m.title}
                onClick={() => setColorMode(m.id)}
              >
                {m.label}
              </button>
            ))}
          </div>

          <span className="vl-telemetry-sep" aria-hidden="true" />

          <div className="vl-telemetry-actions">
            <button
              type="button"
              className="vl-telemetry-action-btn"
              onClick={() => setSearchOpen(v => !v)}
              title="检索并飞镜定位模块"
            >
              <Search size={13} strokeWidth={1.75} />
              <span>定位</span>
            </button>
            <button
              type="button"
              className="vl-telemetry-action-btn"
              onClick={handleReset}
              title="复位全景视角"
            >
              <RotateCcw size={13} strokeWidth={1.75} />
              <span>复位</span>
            </button>
            {onOpenOverview && (
              <button type="button" className="vl-telemetry-action-btn lean-hide-sm" onClick={onOpenOverview} title="查看项目总纲">
                <BookOpen size={13} strokeWidth={1.75} />
                <span>总纲</span>
              </button>
            )}
            {onOpenDocs && (
              <button type="button" className="vl-telemetry-action-btn lean-hide-sm" onClick={onOpenDocs} title="浏览项目文件">
                <FolderOpen size={13} strokeWidth={1.75} />
                <span>文件</span>
              </button>
            )}
            {onSwitchTo2D && (
              <button type="button" className="vl-telemetry-action-btn vl-telemetry-only-mobile" onClick={onSwitchTo2D} title="切换 2D 模块图">
                <Network size={13} strokeWidth={1.75} />
                <span>2D</span>
              </button>
            )}
          </div>
        </div>
      </div>
    </div>
  );
}
