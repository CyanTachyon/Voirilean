import {
  useCallback,
  useDeferredValue,
  useEffect,
  useMemo,
  useRef,
  useState,
  type KeyboardEvent as ReactKeyboardEvent,
} from "react";
import { ChevronLeft, ChevronRight } from "lucide-react";
import { CARD_KIND_LABELS, CARD_STATUS_META } from "../domain";
import { SearchInput, SlidingTabs } from "../FormControls";
import type { CardViewMode } from "../navigation";
import type { NodeStatus, ProgressNode, Snapshot } from "../schema";
import { CardDagCanvas, type CardDagCanvasHandle } from "./CardDagCanvas";
import { buildCardDagLayout, type DagLayoutResult } from "./cosmosLayout";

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

const FILTER_SCOPE_ITEMS: readonly { value: "subgraph" | "full"; label: string }[] = [
  { value: "subgraph", label: "仅看子图" },
  { value: "full", label: "全图定位" },
];

const EMPTY_LAYOUT: DagLayoutResult = { nodes: [], byId: new Map(), edges: [], width: 760, height: 420 };

const isLiveCard = (n: ProgressNode, showDebris: boolean) =>
  showDebris || (n.status !== "canceled" && !(n.status === "error" && n.splitRolledBack));

const matchesCard = (n: ProgressNode, status: NodeStatus | "all", qLower: string) =>
  (status === "all" || n.status === status) &&
  (!qLower ||
    n.id.toLowerCase().includes(qLower) ||
    n.title.toLowerCase().includes(qLower) ||
    (n.parentCardCode || "").toLowerCase().includes(qLower));

const sortCards = (a: ProgressNode, b: ProgressNode) =>
  a.splitDepth - b.splitDepth || b.priority - a.priority || a.id.localeCompare(b.id);

export function CardPracticalViews({
  snapshot,
  mode,
  onOpenDossier,
  onLocateIn3D,
}: CardPracticalViewsProps) {
  const [query, setQuery] = useState("");
  const deferredQuery = useDeferredValue(query);
  const [statusFilter, setStatusFilter] = useState<NodeStatus | "all">("all");
  const [showDebris, setShowDebris] = useState(true);
  const [filterScope, setFilterScope] = useState<"subgraph" | "full">("subgraph");
  const [matchCursor, setMatchCursor] = useState(0);
  const [hoveredId, setHoveredId] = useState<string | null>(null);

  const canvasRef = useRef<CardDagCanvasHandle | null>(null);
  const hasFittedProjectRef = useRef("");

  const nodes = snapshot?.nodes || [];
  const edges = snapshot?.edges || [];
  const projectId = snapshot?.project.id || "";
  const effectiveShowDebris = showDebris || statusFilter === "error" || statusFilter === "canceled";
  const qLower = deferredQuery.trim().toLowerCase();
  const filterActive = statusFilter !== "all" || qLower.length > 0;

  const { upstreamCountById, downstreamCountById } = useMemo(() => {
    const up = new Map<string, number>(), down = new Map<string, number>();
    for (const e of edges) {
      up.set(e.target, (up.get(e.target) || 0) + 1);
      down.set(e.source, (down.get(e.source) || 0) + 1);
    }
    return { upstreamCountById: up, downstreamCountById: down };
  }, [edges]);

  const fullLayout = useMemo(
    () => (mode === "dag" ? buildCardDagLayout(nodes, edges, effectiveShowDebris) : EMPTY_LAYOUT),
    [mode, nodes, edges, effectiveShowDebris],
  );

  const { matchedNodes, matchedIds, contextIds } = useMemo(() => {
    if (!filterActive) return { matchedNodes: [] as ProgressNode[], matchedIds: new Set<string>(), contextIds: new Set<string>() };
    const visible = nodes.filter(n => isLiveCard(n, effectiveShowDebris));
    const visibleSet = new Set(visible.map(n => n.id));
    const matched = visible.filter(n => matchesCard(n, statusFilter, qLower)).sort(sortCards);
    const mIds = new Set(matched.map(n => n.id));
    const cIds = new Set<string>();
    for (const e of edges) {
      if (!visibleSet.has(e.source) || !visibleSet.has(e.target)) continue;
      if (mIds.has(e.source) && !mIds.has(e.target)) cIds.add(e.target);
      else if (mIds.has(e.target) && !mIds.has(e.source)) cIds.add(e.source);
    }
    return { matchedNodes: matched, matchedIds: mIds, contextIds: cIds };
  }, [filterActive, nodes, edges, effectiveShowDebris, statusFilter, qLower]);

  const subgraphLayout = useMemo(() => {
    if (mode !== "dag" || !filterActive || filterScope !== "subgraph" || !matchedIds.size) return EMPTY_LAYOUT;
    const subSet = new Set<string>([...matchedIds, ...contextIds]);
    return buildCardDagLayout(
      nodes.filter(n => subSet.has(n.id)),
      edges.filter(e => subSet.has(e.source) && subSet.has(e.target) && (matchedIds.has(e.source) || matchedIds.has(e.target))),
      effectiveShowDebris,
    );
  }, [mode, filterActive, filterScope, matchedIds, contextIds, nodes, edges, effectiveShowDebris]);

  const activeLayout = filterActive && filterScope === "subgraph" ? subgraphLayout : fullLayout;
  useEffect(() => { setMatchCursor(0); }, [projectId, statusFilter, qLower]);

  const safeCursor = matchedNodes.length ? matchCursor % matchedNodes.length : 0;
  const focusedMatch = filterActive && matchedNodes.length ? matchedNodes[safeCursor] ?? null : null;

  const fitSig = `${projectId}:${mode}:${effectiveShowDebris ? 1 : 0}:${filterActive ? 1 : 0}:${filterScope}:${activeLayout.nodes.length}:${matchedNodes.length}:${matchedNodes[0]?.id || ""}:${matchedNodes[matchedNodes.length - 1]?.id || ""}`;
  useEffect(() => {
    if (mode !== "dag") return;
    const raf = requestAnimationFrame(() => {
      const animate = hasFittedProjectRef.current === projectId;
      hasFittedProjectRef.current = projectId;
      if (filterActive && filterScope === "full" && matchedIds.size > 0) canvasRef.current?.fitToIds(matchedIds, animate);
      else canvasRef.current?.fitToAll(animate);
    });
    return () => cancelAnimationFrame(raf);
  }, [fitSig, mode, projectId, filterActive, filterScope, matchedIds]);

  const stepMatch = useCallback((delta: number) => {
    if (!matchedNodes.length) return;
    const nextIdx = (safeCursor + delta + matchedNodes.length) % matchedNodes.length;
    setMatchCursor(nextIdx);
    const target = matchedNodes[nextIdx];
    if (target) canvasRef.current?.flyToCard(target.id, true);
  }, [matchedNodes, safeCursor]);

  const onSearchKeyDown = (e: ReactKeyboardEvent<HTMLDivElement>) => {
    if (e.key !== "Enter" || mode !== "dag" || !focusedMatch) return;
    e.preventDefault();
    canvasRef.current?.flyToCard(focusedMatch.id, true);
    if (matchedNodes.length > 1) setMatchCursor((safeCursor + 1) % matchedNodes.length);
  };

  const filteredTableNodes = useMemo(
    () => nodes.filter(n => isLiveCard(n, effectiveShowDebris) && matchesCard(n, statusFilter, query.trim().toLowerCase())).sort(sortCards),
    [nodes, effectiveShowDebris, statusFilter, query],
  );

  return (
    <section className="vl-main-workspace full-bleed has-project-dock" aria-label="卡片工程实用视图">
      <div className="vl-subview-header">
        <div className="vl-subview-title">
          <div className="eyebrow">CARDS PRACTICAL ATLAS · {snapshot?.project.id || "PROJECT"}</div>
          <h1>{mode === "dag" ? "2D 卡片依赖拓扑图" : "卡片结构化清单"}</h1>
        </div>
        <span className="mono muted" style={{ fontSize: 12 }}>
          共 {nodes.length} 张卡片 · {edges.length} 条依赖边
        </span>
      </div>

      {/* Shared Search & Status Filter Toolbar */}
      <div
        className="vl-card"
        style={{ marginBottom: 14, padding: "11px 14px", display: "flex", flexWrap: "wrap", alignItems: "center", justifyContent: "space-between", gap: 10 }}
      >
        <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 8, flex: 1, minWidth: 0 }}>
          <div style={{ minWidth: 190, flex: "0 1 260px", maxWidth: "100%" }} onKeyDown={onSearchKeyDown}>
            <SearchInput value={query} onChange={setQuery} placeholder="搜索卡号、标题或父卡…" style={{ width: "100%" }} />
          </div>
          <SlidingTabs<NodeStatus | "all">
            variant="sm"
            ariaLabel="按卡片状态筛选"
            value={statusFilter}
            onChange={next => {
              setStatusFilter(next);
              if (next === "all" || next === "error" || next === "canceled") {
                setShowDebris(true);
              }
            }}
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
          className={`vl-btn sm ${!effectiveShowDebris ? "primary" : ""}`}
          onClick={() => {
            if (effectiveShowDebris) {
              if (statusFilter === "error" || statusFilter === "canceled") setStatusFilter("all");
              setShowDebris(false);
            } else {
              setShowDebris(true);
            }
          }}
        >
          {effectiveShowDebris ? "隐藏已取消/回滚" : "显示全部状态"}
        </button>
      </div>

      {mode === "dag" ? (
        <div className="vl-dag-shell">
          <div className="vl-dag-toolbar">
            <div className="vl-dag-toolbar-group">
              {filterActive ? (
                <>
                  <span className="vl-badge tone-info mono">匹配 {matchedNodes.length} 张</span>
                  {filterScope === "subgraph" && matchedNodes.length > 0 && contextIds.size > 0 && (
                    <span className="mono muted" style={{ fontSize: 12 }}>含 {contextIds.size} 张直接上下游</span>
                  )}
                </>
              ) : (
                <span className="mono" style={{ fontSize: 12, color: "var(--text-2)" }}>
                  {fullLayout.nodes.length} 节点 · {fullLayout.edges.length} 条依赖边 · 拖拽平移 / 滚轮缩放 / 点击打开完整档案
                </span>
              )}
            </div>

            <div className="vl-dag-toolbar-group">
              {filterActive ? (
                <>
                  {matchedNodes.length > 0 && (
                    <div className="vl-dag-match-nav" role="group" aria-label="匹配结果快速跳转">
                      <button type="button" className="vl-dag-nav-btn" onClick={() => stepMatch(-1)} disabled={matchedNodes.length <= 1} title="上一张匹配卡片" aria-label="上一张匹配卡片">
                        <ChevronLeft size={14} />
                      </button>
                      <button
                        type="button"
                        className="vl-dag-match-pill mono"
                        onClick={() => { if (focusedMatch) canvasRef.current?.flyToCard(focusedMatch.id, true); }}
                        title={`定位到 ${focusedMatch?.id || ""}`}
                      >
                        {focusedMatch && <span className={`vl-dot dot-${focusedMatch.status}`} aria-hidden="true" />}
                        <span className="vl-dag-match-code">{focusedMatch?.id}</span>
                        <span className="vl-dag-match-idx">{safeCursor + 1}/{matchedNodes.length}</span>
                      </button>
                      <button type="button" className="vl-dag-nav-btn" onClick={() => stepMatch(1)} disabled={matchedNodes.length <= 1} title="下一张匹配卡片" aria-label="下一张匹配卡片">
                        <ChevronRight size={14} />
                      </button>
                    </div>
                  )}
                  <SlidingTabs<"subgraph" | "full"> variant="sm" ariaLabel="筛选展示方式" value={filterScope} onChange={setFilterScope} items={FILTER_SCOPE_ITEMS} />
                </>
              ) : (
                <span className="vl-dag-hover-legend">
                  {hoveredId ? (
                    <>
                      <span className="vl-dag-legend-dot is-up" />前置
                      <span className="vl-dag-legend-dot is-down" />下游 · <code style={{ color: "var(--text-1)" }}>{hoveredId}</code>
                    </>
                  ) : "悬停任意节点高亮前置 / 下游依赖"}
                </span>
              )}
            </div>
          </div>

          <div className="vl-dag-stage">
            <CardDagCanvas
              ref={canvasRef}
              layout={activeLayout}
              filterActive={filterActive}
              filterMode={filterScope}
              matchedIds={matchedIds}
              contextIds={contextIds}
              focusedMatchId={focusedMatch?.id || null}
              onHoverChange={setHoveredId}
              onOpenDossier={onOpenDossier}
            />
            {filterActive && matchedNodes.length === 0 && (
              <div className="vl-dag-empty-overlay">
                <div className="vl-dag-empty-card vl-glass">
                  <div style={{ fontWeight: 500, marginBottom: 4 }}>没有匹配当前筛选条件的卡片</div>
                  <div className="muted" style={{ fontSize: 12.5, marginBottom: 12 }}>可以更换状态标签、清空搜索词，或显示已取消/回滚卡片。</div>
                  <button type="button" className="vl-btn sm primary" onClick={() => { setQuery(""); setStatusFilter("all"); }}>清除筛选</button>
                </div>
              </div>
            )}
          </div>
        </div>
      ) : (
        <div className="vl-user-table-wrap vl-resp-table-wrap">
          <table className="vl-user-table vl-resp-table">
            <thead>
              <tr>
                <th>卡号</th>
                <th>类型</th>
                <th>状态</th>
                <th>标题与父卡血缘</th>
                <th>深度</th>
                <th>前置依赖</th>
                <th>下游依赖</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              {filteredTableNodes.map(n => (
                <tr key={n.id} style={{ cursor: "pointer" }} onClick={() => onOpenDossier(n.id)}>
                  <td className="vl-resp-primary" data-label="卡号"><code style={{ fontWeight: 600 }}>{n.id}</code></td>
                  <td data-label="类型"><span className="vl-badge">{CARD_KIND_LABELS[n.cardKind] || n.cardKind}</span></td>
                  <td data-label="状态">
                    <span className="vl-status-pill">
                      <span className={`vl-dot dot-${n.status}`} />
                      {CARD_STATUS_META[n.status]?.label || n.status}
                    </span>
                  </td>
                  <td data-label="标题">
                    <div style={{ fontWeight: 500 }}>{n.title}</div>
                    {n.parentCardCode && <div style={{ fontSize: 11.5, color: "var(--text-3)", marginTop: 2 }}>拆自 <code>{n.parentCardCode}</code></div>}
                  </td>
                  <td className="mono" data-label="深度">D{n.splitDepth}</td>
                  <td className="mono" data-label="前置依赖">{upstreamCountById.get(n.id) ?? 0}</td>
                  <td className="mono" data-label="下游依赖">{downstreamCountById.get(n.id) ?? 0}</td>
                  <td className="vl-resp-actions" data-label="">
                    <button type="button" className="vl-btn sm" onClick={e => { e.stopPropagation(); onLocateIn3D(n.id); }}>定位 3D ↗</button>
                  </td>
                </tr>
              ))}
              {filteredTableNodes.length === 0 && (
                <tr className="vl-resp-empty-row">
                  <td colSpan={8} className="muted" style={{ textAlign: "center", padding: 32 }}>没有匹配当前筛选条件的卡片。</td>
                </tr>
              )}
            </tbody>
          </table>
        </div>
      )}
    </section>
  );
}
