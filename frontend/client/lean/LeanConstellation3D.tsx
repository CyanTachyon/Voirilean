import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { BookOpen, FolderOpen, Network, RotateCcw, Search } from "lucide-react";
import type { LeanModule } from "../schema";
import type { ThemeMode } from "../spatial/SpatialSceneAdapter";
import {
  buildLeanBloomLayout,
  resolveLeanNodeRgb,
  type LeanBloomNode,
  type LeanColorMode,
} from "./leanLayout";
import {
  LeanBloomSceneController,
  type LeanHoverState,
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
  onSelectModId: (id: string | null) => void;
  onOpenReader: (modId: string, line?: number) => void;
  onOpenCardDossier: (cardCode: string) => void;
  onOpenOverview?: () => void;
  onOpenDocs?: () => void;
  onSwitchTo2D?: () => void;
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
  const sectorElsRef = useRef(new Map<string, HTMLSpanElement>());
  const searchInputRef = useRef<HTMLInputElement | null>(null);

  const [colorMode, setColorMode] = useState<LeanColorMode>("depth");
  const [hover, setHover] = useState<LeanHoverState | null>(null);
  const [webglError, setWebglError] = useState<string>("");
  const [searchOpen, setSearchOpen] = useState(false);
  const [quickQuery, setQuickQuery] = useState("");
  const [overlayFrame, setOverlayFrame] = useState<LeanOverlayFrame>({
    width: 1200,
    height: 700,
    landmarks: [],
    sectors: [],
    hover: null,
  });

  const layout = useMemo(() => buildLeanBloomLayout(modules), [modules]);
  const layoutRef = useRef(layout);
  layoutRef.current = layout;

  const selectedBloomNode = useMemo(() => {
    if (!selectedModId) return null;
    const idx = layout.nodeIndexById.get(selectedModId);
    return idx !== undefined ? layout.nodes[idx] || null : null;
  }, [layout, selectedModId]);

  const callbacksRef = useRef({ onSelectModId });
  callbacksRef.current = { onSelectModId };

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
    setHover(null);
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
        onHover: state => setHover(state),
        onOverlayFrame: frame => setOverlayFrame(frame),
        onWebglError: err => setWebglError(err),
      });
      controllerRef.current = ctrl;
      setWebglError("");
      return () => {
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

  // Position collision-free landmark pills and subtle sector tags
  useEffect(() => {
    const { width, height, landmarks, sectors } = overlayFrame;
    const mobile = width <= 768;
    const maxPills = mobile ? 3 : 6;
    const minLeft = mobile ? 10 : 76;
    const maxRight = detailedSelected && !mobile ? Math.max(220, width - 384) : width - 14;
    const minTop = 74;
    const maxBottom = height - (mobile ? 148 : 88);

    const placed: Array<{ l: number; r: number; t: number; b: number }> = [];
    const visibleIds = new Set<string>();

    for (const item of landmarks) {
      const el = pinElsRef.current.get(item.node.id);
      if (!el) continue;
      const isSel = item.node.id === selectedModId;
      const w = el.offsetWidth || 96;
      const h = el.offsetHeight || 22;
      const x = item.x;
      const y = item.y - 16;
      const l = x - w * 0.5;
      const r = x + w * 0.5;
      const t = y - h;
      const b = y;

      const outOfBounds = l < minLeft || r > maxRight || t < minTop || b > maxBottom;
      const overlaps = !isSel && placed.some(p => l < p.r + 14 && r + 14 > p.l && t < p.b + 10 && b + 10 > p.t);
      if ((!isSel && placed.length >= maxPills) || (!isSel && outOfBounds) || overlaps) {
        el.style.visibility = "hidden";
      } else {
        placed.push({ l, r, t, b });
        visibleIds.add(item.node.id);
        el.style.visibility = "visible";
        el.style.transform = `translate3d(${Math.round(Math.max(minLeft, Math.min(maxRight - w, l)))}px, ${Math.round(Math.max(minTop, Math.min(maxBottom - h, t)))}px, 0)`;
      }
    }

    for (const [id, el] of pinElsRef.current.entries()) {
      if (!visibleIds.has(id)) el.style.visibility = "hidden";
    }

    const visibleSectors = new Set<string>();
    for (const s of sectors) {
      const el = sectorElsRef.current.get(s.key);
      if (!el) continue;
      const w = el.offsetWidth || 64;
      const h = el.offsetHeight || 14;
      const l = s.x - w * 0.5;
      const t = s.y - h * 0.5;
      const r = l + w;
      const b = t + h;
      const blocked =
        mobile ||
        Boolean(selectedModId) ||
        l < minLeft ||
        r > maxRight ||
        t < minTop + 34 ||
        b > maxBottom - 16 ||
        s.y < height * 0.34 ||
        placed.some(p => l < p.r + 22 && r + 22 > p.l && t < p.b + 18 && b + 18 > p.t);
      if (blocked) {
        el.style.opacity = "0";
      } else {
        visibleSectors.add(s.key);
        el.style.opacity = "0.68";
        el.style.transform = `translate3d(${Math.round(l)}px, ${Math.round(t)}px, 0)`;
      }
    }
    for (const [key, el] of sectorElsRef.current.entries()) {
      if (!visibleSectors.has(key)) el.style.opacity = "0";
    }
  }, [overlayFrame, detailedSelected, selectedModId]);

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

  const hoverPos = useMemo(() => {
    if (!hover || detailedSelected?.id === hover.node.id) return null;
    const vw = overlayFrame.width || 1200;
    const vh = overlayFrame.height || 700;
    const tx = Math.max(14, Math.min(vw - 260, hover.x + 14));
    const ty = Math.max(76, Math.min(vh - 140, hover.y - 48));
    return { x: tx, y: ty };
  }, [hover, overlayFrame.width, overlayFrame.height, detailedSelected?.id]);

  return (
    <div className="lean-bloom-stage" aria-label="Lean 3D 依赖拓扑图">
      <div ref={hostRef} className="lean-bloom-host" />

      {modules.length === 0 && loading && <LeanLoadingOverlay />}

      {webglError && (
        <div className="lean-fallback-card vl-glass" role="alert">
          <strong style={{ fontSize: 14 }}>当前环境无法启用 3D WebGL 图谱</strong>
          <span className="muted" style={{ fontSize: 12.5 }}>
            {webglError}。您可以切换至 2D 模块依赖图谱继续浏览。
          </span>
          {onSwitchTo2D && (
            <button type="button" className="vl-btn primary sm" onClick={onSwitchTo2D}>
              <Network size={13} /> 切换 2D 模块图谱
            </button>
          )}
        </div>
      )}

      {/* Quiet outer namespace compass labels */}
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

      {/* Collision-free hub landmark pills */}
      <div className="lean-pin-layer">
        {overlayFrame.landmarks.map(item => {
          const isSel = item.node.id === selectedModId;
          const dotCol = rgbCss(resolveLeanNodeRgb(item.node, colorMode, theme));
          return (
            <button
              key={item.node.id}
              type="button"
              ref={el => {
                if (el) pinElsRef.current.set(item.node.id, el);
                else pinElsRef.current.delete(item.node.id);
              }}
              className={`lean-pin-pill mono${isSel ? " is-selected" : ""}`}
              onClick={() => handlePickNode(item.node.id)}
              title={`${item.node.id} · D${item.node.topoDepth} · ${item.node.mod.declarationCount} 声明`}
            >
              <span className="lean-pin-dot" style={{ background: dotCol }} />
              <span>{item.node.shortName}</span>
            </button>
          );
        })}
      </div>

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
      {hover && hoverPos && (
        <div
          className="lean-hover-card"
          style={{ transform: `translate3d(${Math.round(hoverPos.x)}px, ${Math.round(hoverPos.y)}px, 0)` }}
          aria-hidden="true"
        >
          <div className="lean-hover-title mono">
            <span
              className="lean-pin-dot"
              style={{ background: rgbCss(resolveLeanNodeRgb(hover.node, colorMode, theme)) }}
            />
            <span>{hover.node.id.replace(/^src\./, "")}</span>
          </div>
          <div className="lean-hover-meta mono">
            <span>D{hover.node.topoDepth}</span>
            <span>{hover.node.mod.declarationCount} 声明</span>
            <span className="is-up">↑{hover.node.upstreamCount}</span>
            <span className="is-down">↓{hover.node.downstreamCount}</span>
            {hover.node.externalImportCount > 0 && <span>外依 {hover.node.externalImportCount}</span>}
            {hover.node.isolated && <span>孤立模块</span>}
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
              {modules.length === 0 && loading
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
