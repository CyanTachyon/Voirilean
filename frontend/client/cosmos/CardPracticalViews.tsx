import {
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
  type PointerEvent as ReactPointerEvent,
  type WheelEvent as ReactWheelEvent,
} from "react";
import { Maximize2, Minus, Plus, Search } from "lucide-react";
import { CARD_KIND_LABELS, CARD_STATUS_META } from "../domain";
import { durationMs } from "../format";
import { SlidingTabs } from "../FormControls";
import type { CardViewMode } from "../navigation";
import type { NodeStatus, ProgressNode, Snapshot } from "../schema";
import { buildCardDagLayout } from "./cosmosLayout";

interface CardPracticalViewsProps {
  snapshot: Snapshot | null;
  mode: Exclude<CardViewMode, "cosmos">;
  onOpenDossier: (cardCode: string) => void;
  onLocateIn3D: (cardCode: string) => void;
}

const FILTER_STATUSES: readonly { value: NodeStatus | "all"; label: string }[] = [
  { value: "all", label: "全部" },
  { value: "completed", label: "已完成" },
  { value: "active", label: "进行中" },
  { value: "ready", label: "就绪" },
  { value: "blocked", label: "待依赖" },
  { value: "pending_approval", label: "待审批" },
  { value: "error", label: "错误" },
  { value: "canceled", label: "已取消" },
];

export function CardPracticalViews({
  snapshot,
  mode,
  onOpenDossier,
  onLocateIn3D,
}: CardPracticalViewsProps) {
  const [query, setQuery] = useState("");
  const [statusFilter, setStatusFilter] = useState<NodeStatus | "all">("all");
  const [showDebris, setShowDebris] = useState(false);
  const [hoveredId, setHoveredId] = useState<string | null>(null);

  // Pan & zoom state for 2D DAG
  const canvasWrapRef = useRef<HTMLDivElement | null>(null);
  const [pan, setPan] = useState({ x: 32, y: 24, scale: 0.88 });
  const dragRef = useRef<{
    active: boolean;
    captured: boolean;
    pointerId: number;
    sx: number;
    sy: number;
    px: number;
    py: number;
    moved: boolean;
  }>({
    active: false,
    captured: false,
    pointerId: -1,
    sx: 0,
    sy: 0,
    px: 0,
    py: 0,
    moved: false,
  });

  const nodes = snapshot?.nodes || [];
  const edges = snapshot?.edges || [];

  const layout = useMemo(
    () => buildCardDagLayout(nodes, edges, showDebris || statusFilter === "error" || statusFilter === "canceled"),
    [nodes, edges, showDebris, statusFilter],
  );

  const fitToGraph = useCallback(() => {
    const rect = canvasWrapRef.current?.getBoundingClientRect();
    const viewW = rect?.width && rect.width > 120 ? rect.width : 1200;
    const viewH = rect?.height && rect.height > 120 ? rect.height : 620;
    if (!layout.nodes.length) {
      setPan({ x: 32, y: 24, scale: 0.9 });
      return;
    }
    let minX = Infinity;
    let maxX = -Infinity;
    let minY = Infinity;
    let maxY = -Infinity;
    for (const n of layout.nodes) {
      if (n.x < minX) minX = n.x;
      if (n.x + 196 > maxX) maxX = n.x + 196;
      if (n.y - 31 < minY) minY = n.y - 31;
      if (n.y + 31 > maxY) maxY = n.y + 31;
    }
    const graphW = Math.max(200, maxX - minX);
    const graphH = Math.max(120, maxY - minY);
    const fitScale = Math.min(1.05, Math.min((viewW - 64) / graphW, (viewH - 64) / graphH));
    if (fitScale >= 0.34) {
      setPan({
        scale: fitScale,
        x: (viewW - graphW * fitScale) * 0.5 - minX * fitScale,
        y: (viewH - graphH * fitScale) * 0.5 - minY * fitScale,
      });
    } else {
      const scale = Math.max(0.22, fitScale);
      const midY = (minY + maxY) * 0.5;
      setPan({
        scale,
        x: 36 - minX * scale,
        y: viewH * 0.5 - midY * scale,
      });
    }
  }, [layout.nodes]);

  const autoFitKey = `${snapshot?.project.id || ""}:${mode}:${layout.nodes.length > 0 ? 1 : 0}:${showDebris ? 1 : 0}`;
  useEffect(() => {
    if (mode !== "dag") return;
    const raf = requestAnimationFrame(() => fitToGraph());
    return () => cancelAnimationFrame(raf);
  }, [autoFitKey, mode, fitToGraph]);

  const qLower = query.trim().toLowerCase();
  const matchesFilter = (n: ProgressNode) => {
    if (statusFilter !== "all" && n.status !== statusFilter) return false;
    if (!qLower) return true;
    return (
      n.id.toLowerCase().includes(qLower) ||
      n.title.toLowerCase().includes(qLower) ||
      (n.parentCardCode || "").toLowerCase().includes(qLower)
    );
  };

  // Highlight direct upstream + downstream neighbors of hovered node
  const highlightedIds = useMemo(() => {
    if (!hoveredId) return null;
    const set = new Set<string>([hoveredId]);
    for (const e of layout.edges) {
      if (e.source === hoveredId) set.add(e.target);
      if (e.target === hoveredId) set.add(e.source);
    }
    return set;
  }, [hoveredId, layout.edges]);

  const filteredTableNodes = useMemo(() => {
    return nodes
      .filter(n => {
        if (!showDebris && statusFilter !== "error" && statusFilter !== "canceled") {
          if (n.status === "canceled" || (n.status === "error" && n.splitRolledBack)) return false;
        }
        return matchesFilter(n);
      })
      .sort((a, b) => a.splitDepth - b.splitDepth || b.priority - a.priority || a.id.localeCompare(b.id));
  }, [nodes, showDebris, statusFilter, qLower]);

  const onPointerDown = (e: ReactPointerEvent<HTMLDivElement>) => {
    if ((e.target as HTMLElement).closest("button")) return;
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
    if (!dragRef.current.active) return;
    const dx = e.clientX - dragRef.current.sx;
    const dy = e.clientY - dragRef.current.sy;
    if (!dragRef.current.moved && Math.hypot(dx, dy) <= 4) return;
    if (!dragRef.current.captured) {
      e.currentTarget.setPointerCapture(e.pointerId);
      dragRef.current.captured = true;
    }
    dragRef.current.moved = true;
    setPan(prev => ({ ...prev, x: dragRef.current.px + dx, y: dragRef.current.py + dy }));
  };

  const onPointerUp = (e: ReactPointerEvent<HTMLDivElement>) => {
    if (dragRef.current.captured && e.currentTarget.hasPointerCapture(e.pointerId)) {
      e.currentTarget.releasePointerCapture(e.pointerId);
    }
    dragRef.current.active = false;
    dragRef.current.captured = false;
  };

  const onWheel = (e: ReactWheelEvent<HTMLDivElement>) => {
    e.preventDefault();
    const factor = Math.exp(-Math.max(-180, Math.min(180, e.deltaY)) * 0.0014);
    setPan(prev => ({
      ...prev,
      scale: Math.max(0.14, Math.min(2.4, prev.scale * factor)),
    }));
  };

  return (
    <section className="vl-main-workspace full-bleed has-project-dock" aria-label="卡片工程实用视图">
      <div className="vl-subview-header">
        <div className="vl-subview-title">
          <div className="eyebrow">CARDS PRACTICAL ATLAS · {snapshot?.project.slug || "PROJECT"}</div>
          <h1>{mode === "dag" ? "2D 卡片依赖拓扑图" : "卡片结构化清单"}</h1>
        </div>
        <span className="mono muted" style={{ fontSize: 12 }}>
          共 {nodes.length} 张卡片 · {edges.length} 条依赖边
        </span>
      </div>

      {/* Shared Search & Status Filter Toolbar */}
      <div
        className="vl-card"
        style={{
          marginBottom: 14,
          padding: "11px 14px",
          display: "flex",
          flexWrap: "wrap",
          alignItems: "center",
          justifyContent: "space-between",
          gap: 10,
        }}
      >
        <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 8, flex: 1 }}>
          <div style={{ position: "relative", minWidth: 210, flex: "0 1 280px" }}>
            <Search size={14} style={{ position: "absolute", left: 11, top: 10, color: "var(--text-3)" }} />
            <input
              className="vl-input"
              style={{ width: "100%", paddingLeft: 32 }}
              value={query}
              onChange={e => setQuery(e.target.value)}
              placeholder="搜索卡号、标题或父卡…"
            />
          </div>
          <SlidingTabs<NodeStatus | "all">
            variant="sm"
            ariaLabel="按卡片状态筛选"
            value={statusFilter}
            onChange={setStatusFilter}
            items={FILTER_STATUSES.map(item => ({
              value: item.value,
              label: (
                <>
                  {item.value !== "all" && <span className={`vl-dot dot-${item.value}`} />}
                  {item.label}
                </>
              ),
            }))}
          />
        </div>

        <button
          type="button"
          className={`vl-btn sm ${showDebris ? "primary" : ""}`}
          onClick={() => setShowDebris(v => !v)}
        >
          {showDebris ? "隐藏残骸" : "显示已取消/回滚"}
        </button>
      </div>

      {mode === "dag" ? (
        <div className="vl-dag-shell">
          <div className="vl-dag-toolbar" style={{ justifyContent: "space-between" }}>
            <span className="mono" style={{ fontSize: 12, color: "var(--text-2)" }}>
              {layout.nodes.length} 节点 · {layout.edges.length} 条依赖边 · 拖拽平移 / 滚轮缩放 / 点击打开完整档案
            </span>
            <span style={{ fontSize: 12, color: "var(--text-3)" }}>
              {hoveredId ? `高亮上下游：${hoveredId}` : "悬停任意节点高亮直接上下游"}
            </span>
          </div>

          <div
            ref={canvasWrapRef}
            className="vl-dag-canvas-wrap"
            onMouseDown={e => { if (e.button === 1 || e.button === 2) e.preventDefault(); }}
            onPointerDown={onPointerDown}
            onPointerMove={onPointerMove}
            onPointerUp={onPointerUp}
            onPointerCancel={onPointerUp}
            onWheel={onWheel}
            onContextMenu={e => e.preventDefault()}
          >
            <svg width="100%" height="100%" role="img" aria-label="2D 卡片依赖拓扑图">
              <defs>
                <marker id="vl-arrow" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
                  <path d="M 0 1.5 L 8.5 5 L 0 8.5 z" fill="var(--border-strong)" />
                </marker>
                <marker id="vl-arrow-hi" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
                  <path d="M 0 1.5 L 8.5 5 L 0 8.5 z" fill="var(--text-1)" />
                </marker>
              </defs>
              <g transform={`translate(${pan.x}, ${pan.y}) scale(${pan.scale})`}>
                {layout.edges.map(e => {
                  const s = layout.byId.get(e.source);
                  const t = layout.byId.get(e.target);
                  if (!s || !t) return null;
                  const x1 = s.x + 196;
                  const y1 = s.y;
                  const x2 = t.x;
                  const y2 = t.y;
                  const mx = (x1 + x2) * 0.5;
                  const hot = hoveredId && (e.source === hoveredId || e.target === hoveredId);
                  const dimmed = Boolean(hoveredId && !hot);
                  return (
                    <path
                      key={`${e.source}->${e.target}`}
                      d={`M ${x1} ${y1} C ${mx} ${y1}, ${mx} ${y2}, ${x2} ${y2}`}
                      fill="none"
                      stroke={hot ? "var(--text-1)" : "var(--border-strong)"}
                      strokeWidth={hot ? 2 : 1.15}
                      opacity={dimmed ? 0.14 : hot ? 0.95 : 0.65}
                      markerEnd={hot ? "url(#vl-arrow-hi)" : "url(#vl-arrow)"}
                    />
                  );
                })}

                {layout.nodes.map(item => {
                  const { node, x, y } = item;
                  const match = matchesFilter(node);
                  const dimByHover = Boolean(highlightedIds && !highlightedIds.has(node.id));
                  const opacity = !match ? 0.18 : dimByHover ? 0.24 : 1;
                  const meta = CARD_STATUS_META[node.status];
                  const isHot = hoveredId === node.id;
                  return (
                    <g
                      key={node.id}
                      data-card-id={node.id}
                      transform={`translate(${x}, ${y - 31})`}
                      opacity={opacity}
                      style={{ cursor: "pointer", userSelect: "none" }}
                      onMouseEnter={() => setHoveredId(node.id)}
                      onMouseLeave={() => setHoveredId(null)}
                      onClick={() => {
                        if (!dragRef.current.moved) onOpenDossier(node.id);
                      }}
                    >
                      <rect
                        width={196}
                        height={62}
                        rx={14}
                        fill="var(--surface-2)"
                        stroke={isHot ? "var(--text-1)" : "var(--border-strong)"}
                        strokeWidth={isHot ? 1.6 : 1}
                      />
                      <circle cx={15} cy={21} r={3.5} fill={meta?.color || "#71717A"} />
                      <text
                        x={26}
                        y={25}
                        fill="var(--text-1)"
                        fontSize={12}
                        fontWeight={600}
                        fontFamily="ui-monospace,SFMono-Regular,Menlo,monospace"
                      >
                        {node.id.length > 16 ? `${node.id.slice(0, 15)}…` : node.id}
                      </text>
                      <text
                        x={184}
                        y={24}
                        textAnchor="end"
                        fill="var(--text-3)"
                        fontSize={10}
                        fontFamily="ui-monospace,SFMono-Regular,Menlo,monospace"
                      >
                        {CARD_KIND_LABELS[node.cardKind] || node.cardKind}
                      </text>
                      <text x={14} y={46} fill="var(--text-2)" fontSize={11.5}>
                        {node.title.length > 15 ? `${node.title.slice(0, 15)}…` : node.title}
                      </text>
                    </g>
                  );
                })}
              </g>
            </svg>

            <div className="vl-dag-controls vl-glass">
              <button
                type="button"
                className="icon-button"
                onClick={() => setPan(p => ({ ...p, scale: Math.min(2.4, p.scale * 1.2) }))}
                title="放大"
                aria-label="放大"
              >
                <Plus size={14} />
              </button>
              <button
                type="button"
                className="icon-button"
                onClick={() => setPan(p => ({ ...p, scale: Math.max(0.14, p.scale / 1.2) }))}
                title="缩小"
                aria-label="缩小"
              >
                <Minus size={14} />
              </button>
              <button
                type="button"
                className="icon-button"
                onClick={fitToGraph}
                title="适应画布"
                aria-label="适应画布"
              >
                <Maximize2 size={14} />
              </button>
            </div>
          </div>
        </div>
      ) : (
        <div className="vl-user-table-wrap">
          <table className="vl-user-table">
            <thead>
              <tr>
                <th>卡号</th>
                <th>类型</th>
                <th>状态</th>
                <th>标题与父卡血缘</th>
                <th>深度</th>
                <th>依赖</th>
                <th>报错</th>
                <th>耗时</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              {filteredTableNodes.map(n => (
                <tr key={n.id} style={{ cursor: "pointer" }} onClick={() => onOpenDossier(n.id)}>
                  <td><code style={{ fontWeight: 600 }}>{n.id}</code></td>
                  <td><span className="vl-badge">{CARD_KIND_LABELS[n.cardKind] || n.cardKind}</span></td>
                  <td>
                    <span className="vl-status-pill">
                      <span className={`vl-dot dot-${n.status}`} />
                      {CARD_STATUS_META[n.status]?.label || n.status}
                    </span>
                  </td>
                  <td>
                    <div style={{ fontWeight: 500 }}>{n.title}</div>
                    {n.parentCardCode && (
                      <div style={{ fontSize: 11.5, color: "var(--text-3)", marginTop: 2 }}>
                        拆自 <code>{n.parentCardCode}</code>
                        {n.completedByUsername ? ` · 完成者 @${n.completedByUsername}` : ""}
                      </div>
                    )}
                  </td>
                  <td className="mono">D{n.splitDepth}</td>
                  <td className="mono">{n.dependsOn.length}</td>
                  <td className="mono" style={{ color: n.invalidStatementStreak > 0 ? "var(--danger-text)" : "var(--text-3)" }}>
                    {n.invalidStatementStreak}
                  </td>
                  <td className="mono">{durationMs(n.completionDurationMs)}</td>
                  <td>
                    <button
                      type="button"
                      className="vl-btn sm"
                      onClick={e => {
                        e.stopPropagation();
                        onLocateIn3D(n.id);
                      }}
                    >
                      定位 3D ↗
                    </button>
                  </td>
                </tr>
              ))}
              {filteredTableNodes.length === 0 && (
                <tr>
                  <td colSpan={9} className="muted" style={{ textAlign: "center", padding: 32 }}>
                    没有匹配当前筛选条件的卡片。
                  </td>
                </tr>
              )}
            </tbody>
          </table>
        </div>
      )}
    </section>
  );
}
