import {
  useCallback,
  useDeferredValue,
  useEffect,
  useMemo,
  useRef,
  useState,
  type KeyboardEvent as ReactKeyboardEvent,
} from "react";
import { ChevronLeft, ChevronRight, SlidersHorizontal } from "lucide-react";
import { CARD_KIND_LABELS, CARD_STATUS_META } from "../domain";
import { middleTruncate } from "../format";
import { PaginationBar, SearchInput, SlidingTabs, VlCheckbox, VlSelect } from "../FormControls";
import { useMediaQuery } from "../hooks";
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
  { value: "pending_approval", label: "待审/复核" },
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

const matchesStatus = (n: ProgressNode, status: NodeStatus | "all") =>
  status === "all" ||
  n.status === status ||
  (status === "pending_approval" && n.status === "needs_human_review");

const matchesCard = (n: ProgressNode, status: NodeStatus | "all", qLower: string) =>
  matchesStatus(n, status) &&
  (!qLower ||
    n.id.toLowerCase().includes(qLower) ||
    n.title.toLowerCase().includes(qLower) ||
    (n.parentCardCode || "").toLowerCase().includes(qLower));

const cardStatusRank = (n: ProgressNode) => {
  if (n.status === "error" || n.status === "canceled") return 3;
  if (n.status === "completed") return n.cardKind === "MAINTENANCE" ? 2 : 1;
  return 0;
};

const sortCards = (a: ProgressNode, b: ProgressNode) =>
  cardStatusRank(a) - cardStatusRank(b) || a.splitDepth - b.splitDepth || b.priority - a.priority || a.id.localeCompare(b.id);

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
  const [tablePage, setTablePage] = useState(1);
  const [sortKey, setSortKey] = useState<"default" | "id" | "status" | "depth" | "up" | "down">("default");
  const [sortDir, setSortDir] = useState<"asc" | "desc">("asc");
  const [mobileFilterOpen, setMobileFilterOpen] = useState(false);
  const isTouchLike = useMediaQuery("(pointer: coarse), (max-width: 768px)");
  const isCompact = useMediaQuery("(max-width: 768px)");

  const canvasRef = useRef<CardDagCanvasHandle | null>(null);
  const prevCoordSpaceRef = useRef("");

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

  const coordSpaceKey = `${projectId}:${filterActive && filterScope === "subgraph" ? "sub" : "full"}:${effectiveShowDebris ? 1 : 0}`;
  const fitSig = `${coordSpaceKey}:${mode}:${filterActive ? 1 : 0}:${activeLayout.nodes.length}:${matchedNodes.length}:${matchedNodes[0]?.id || ""}:${matchedNodes[matchedNodes.length - 1]?.id || ""}`;
  useEffect(() => {
    if (mode !== "dag") return;
    const raf = requestAnimationFrame(() => {
      const animate = prevCoordSpaceRef.current === coordSpaceKey;
      prevCoordSpaceRef.current = coordSpaceKey;
      if (filterActive && filterScope === "full" && matchedIds.size > 0) canvasRef.current?.fitToIds(matchedIds, animate);
      else canvasRef.current?.fitToAll(animate, !filterActive);
    });
    return () => cancelAnimationFrame(raf);
  }, [fitSig, coordSpaceKey, mode, filterActive, filterScope, matchedIds]);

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

  const toggleSort = (nextKey: "id" | "status" | "depth" | "up" | "down") => {
    if (sortKey === nextKey) setSortDir(d => (d === "asc" ? "desc" : "asc"));
    else { setSortKey(nextKey); setSortDir(nextKey === "up" || nextKey === "down" ? "desc" : "asc"); }
  };
  const sortArrow = (k: "id" | "status" | "depth" | "up" | "down") =>
    sortKey === k
      ? <span style={{ color: "var(--text-1)", fontWeight: 700 }}>{sortDir === "asc" ? " ↑" : " ↓"}</span>
      : <span aria-hidden="true" style={{ opacity: 0.64 }}> ↕</span>;
  const thAriaSort = (k: "id" | "status" | "depth" | "up" | "down"): "ascending" | "descending" | "none" =>
    sortKey === k ? (sortDir === "asc" ? "ascending" : "descending") : "none";

  const statusCounts = useMemo(() => {
    const counts: Record<string, number> = {};
    for (const item of FILTER_STATUSES) counts[item.value] = 0;
    for (const n of nodes) {
      if (n.status === "error" || n.status === "canceled") counts[n.status] = (counts[n.status] || 0) + 1;
      if (!isLiveCard(n, effectiveShowDebris)) continue;
      counts.all += 1;
      if (n.status === "pending_approval" || n.status === "needs_human_review") {
        counts.pending_approval += 1;
      } else if (n.status !== "error" && n.status !== "canceled" && counts[n.status] != null) {
        counts[n.status] += 1;
      }
    }
    return counts;
  }, [nodes, effectiveShowDebris]);

  const filteredTableNodes = useMemo(() => {
    const list = nodes.filter(n => isLiveCard(n, effectiveShowDebris) && matchesCard(n, statusFilter, query.trim().toLowerCase()));
    if (sortKey === "default") return list.sort(sortCards);
    const dir = sortDir === "asc" ? 1 : -1;
    return list.sort((a, b) => {
      let cmp = 0;
      if (sortKey === "id") cmp = a.id.localeCompare(b.id);
      else if (sortKey === "status") cmp = a.status.localeCompare(b.status);
      else if (sortKey === "depth") cmp = a.splitDepth - b.splitDepth;
      else if (sortKey === "up") cmp = (upstreamCountById.get(a.id) ?? 0) - (upstreamCountById.get(b.id) ?? 0);
      else if (sortKey === "down") cmp = (downstreamCountById.get(a.id) ?? 0) - (downstreamCountById.get(b.id) ?? 0);
      return cmp * dir || a.id.localeCompare(b.id);
    });
  }, [nodes, effectiveShowDebris, statusFilter, query, sortKey, sortDir, upstreamCountById, downstreamCountById]);
  const liveTotal = useMemo(() => nodes.filter(n => isLiveCard(n, false)).length, [nodes]);
  const scopedTotal = effectiveShowDebris ? nodes.length : liveTotal;
  const TABLE_PAGE_SIZE = isCompact ? 25 : 60;
  useEffect(() => { setTablePage(1); }, [projectId, statusFilter, effectiveShowDebris, query, sortKey, sortDir]);
  const tableTotalPages = Math.max(1, Math.ceil(filteredTableNodes.length / TABLE_PAGE_SIZE));
  const safeTablePage = Math.min(tablePage, tableTotalPages);
  const pagedTableNodes = filteredTableNodes.slice((safeTablePage - 1) * TABLE_PAGE_SIZE, safeTablePage * TABLE_PAGE_SIZE);

  return (
    <section className={`vl-main-workspace full-bleed has-mode-rail${mode === "dag" ? " is-dag-view" : ""}`} aria-label="卡片工程实用视图">
      <div className="vl-subview-header">
        <div className="vl-subview-title">
          <div className="eyebrow">任务卡视图 · {snapshot?.project.title || snapshot?.project.id || "项目"}</div>
          <h1>{mode === "dag" ? "2D 卡片依赖拓扑图" : "卡片结构化清单"}</h1>
        </div>
        <span
          className="mono muted"
          style={{ fontSize: 12 }}
          title={
            liveTotal < nodes.length
              ? `有效卡片 = 不含已取消及拆卡回滚错误卡；当前共 ${nodes.length.toLocaleString()} 张，其中 ${(nodes.length - liveTotal).toLocaleString()} 张已取消/回滚`
              : undefined
          }
        >
          {!snapshot
            ? "正在加载卡片拓扑…"
            : mode === "table" && (filterActive || !effectiveShowDebris)
              ? !effectiveShowDebris && liveTotal < nodes.length
                ? `当前展示 ${filteredTableNodes.length.toLocaleString()} / 有效 ${liveTotal.toLocaleString()}\u00A0张（不含 ${(nodes.length - liveTotal).toLocaleString()}\u00A0张已取消/回滚）`
                : `当前展示 ${filteredTableNodes.length.toLocaleString()} / 共 ${scopedTotal.toLocaleString()}\u00A0张卡片`
              : mode === "dag" && !effectiveShowDebris && !filterActive && liveTotal < nodes.length
                ? `有效 ${liveTotal.toLocaleString()} / 共 ${nodes.length.toLocaleString()}\u00A0张卡片 · ${fullLayout.edges.length.toLocaleString()}\u00A0条依赖边`
                : liveTotal < nodes.length
                  ? `有效 ${liveTotal.toLocaleString()}\u00A0张（不含 ${(nodes.length - liveTotal).toLocaleString()}\u00A0张已取消/回滚）· 共 ${nodes.length.toLocaleString()}\u00A0张 · ${edges.length.toLocaleString()}\u00A0条依赖边`
                  : `共 ${nodes.length.toLocaleString()}\u00A0张卡片 · ${edges.length.toLocaleString()}\u00A0条依赖边`}
        </span>
      </div>

      {/* Compact Mobile Filter Trigger for 2D DAG to maximize canvas viewport */}
      {mode === "dag" && isTouchLike && (
        <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 8, marginBottom: 8 }}>
          <button
            type="button"
            className={`vl-btn sm${mobileFilterOpen || filterActive ? " primary" : ""}`}
            onClick={() => setMobileFilterOpen(v => !v)}
          >
            <SlidersHorizontal size={13} /> {mobileFilterOpen ? "收起筛选" : "筛选与检索"}
            {filterActive && !mobileFilterOpen && (
              <span className="mono">({matchedNodes.length})</span>
            )}
          </button>
          <button type="button" className="vl-btn sm" onClick={() => canvasRef.current?.fitToAll(true, false)}>
            全景适应
          </button>
        </div>
      )}

      {/* Shared Search & Status Filter Toolbar */}
      {(!(mode === "dag" && isTouchLike) || mobileFilterOpen) && (() => {
        const debrisCheck = (
          <VlCheckbox
            checked={!effectiveShowDebris}
            title="隐藏已取消及拆卡回滚的错误卡片"
            onChange={hide => {
              if (hide) {
                setShowDebris(false);
                if (statusFilter === "error" || statusFilter === "canceled") setStatusFilter("all");
              } else {
                setShowDebris(true);
              }
            }}
            label={!effectiveShowDebris && nodes.length > liveTotal ? `隐藏已取消/回滚 (${(nodes.length - liveTotal).toLocaleString()})` : "隐藏已取消/回滚"}
          />
        );
        const statusTabs = (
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
            items={FILTER_STATUSES.filter(item => effectiveShowDebris || (item.value !== "error" && item.value !== "canceled")).map(item => {
              const count = statusCounts[item.value] || 0;
              return {
                value: item.value,
                label: (
                  <span style={{ display: "inline-flex", alignItems: "center", gap: 4 }}>
                    {item.value !== "all" && <span className={`vl-dot dot-${item.value}`} />}
                    {item.label}
                    <span className="mono" style={{ opacity: count === 0 ? 0.52 : 0.72, fontSize: "0.9em" }}>
                      ({count.toLocaleString()})
                    </span>
                  </span>
                ),
              };
            })}
          />
        );
        const isDesktopCompact = !isCompact;
        return (
          <div
            className={`vl-card vl-practical-filter-bar${isDesktopCompact ? " is-dag-compact" : ""}`}
            style={isDesktopCompact ? undefined : { marginBottom: 14, padding: "11px 14px", display: "flex", flexDirection: "column", gap: 10 }}
          >
            {isDesktopCompact ? (
              <>
                <div style={{ flex: "0 1 210px", minWidth: 164 }} onKeyDown={onSearchKeyDown}>
                  <SearchInput value={query} onChange={setQuery} clearable placeholder="搜索卡号、标题或父卡…" style={{ width: "100%" }} />
                </div>
                {statusTabs}
                <div style={{ marginLeft: "auto", display: "inline-flex", alignItems: "center", gap: 8, flexShrink: 0 }}>
                  {mode === "table" && filterActive && (
                    <button
                      type="button"
                      className="vl-btn sm"
                      onClick={() => { setQuery(""); setStatusFilter("all"); }}
                      title="清除当前搜索与状态筛选"
                    >
                      清空筛选 ({(statusFilter !== "all" ? 1 : 0) + (qLower ? 1 : 0)})
                    </button>
                  )}
                  {debrisCheck}
                </div>
              </>
            ) : (
              <>
                <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", justifyContent: "space-between", gap: 10 }}>
                  <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 8, flex: "1 1 260px", minWidth: 0 }}>
                    <div style={{ minWidth: isCompact ? 0 : 220, flex: isCompact ? "1 1 100%" : "1 1 260px", maxWidth: isCompact ? "100%" : 420 }} onKeyDown={onSearchKeyDown}>
                      <SearchInput value={query} onChange={setQuery} clearable placeholder="搜索卡号、标题或父卡…" style={{ width: "100%" }} />
                    </div>
                    {mode === "table" && filterActive && (
                      <span className="vl-badge tone-info mono" style={{ display: "inline-flex", alignItems: "center", gap: 6 }}>
                        <span>
                          已筛选：{statusFilter !== "all" ? CARD_STATUS_META[statusFilter]?.label || statusFilter : ""}
                          {statusFilter !== "all" && qLower ? " · " : ""}
                          {qLower ? `“${query.trim()}”` : ""} ({filteredTableNodes.length.toLocaleString()})
                        </span>
                        <button
                          type="button"
                          style={{ border: 0, background: "transparent", color: "inherit", cursor: "pointer", padding: 0, fontWeight: 700, lineHeight: 1 }}
                          onClick={() => { setQuery(""); setStatusFilter("all"); }}
                          aria-label="清除当前搜索与状态筛选"
                          title="清除当前搜索与状态筛选"
                        >
                          ×
                        </button>
                      </span>
                    )}
                  </div>
                  {debrisCheck}
                </div>

                {!isCompact ? statusTabs : (
                  <div style={{ display: "inline-flex", flexWrap: "wrap", alignItems: "center", gap: 8, width: "100%", minWidth: 0 }}>
                    <VlSelect<NodeStatus | "all">
                      size="sm"
                      ariaLabel="按卡片状态筛选"
                      value={statusFilter}
                      options={FILTER_STATUSES.map(item => {
                        const count = statusCounts[item.value] || 0;
                        return {
                          value: item.value,
                          label: `状态：${item.label} (${count.toLocaleString()})`,
                          dotColor: item.value !== "all" ? CARD_STATUS_META[item.value]?.color : undefined,
                        };
                      })}
                      onChange={next => {
                        setStatusFilter(next);
                        if (next === "all" || next === "error" || next === "canceled") setShowDebris(true);
                      }}
                    />
                    {mode === "table" && (
                      <>
                        <VlSelect<"default" | "id" | "status" | "depth" | "up" | "down">
                          size="sm"
                          ariaLabel="卡片排序方式"
                          value={sortKey}
                          options={[
                            { value: "default", label: "排序：默认" },
                            { value: "id", label: "排序：卡号" },
                            { value: "status", label: "排序：状态" },
                            { value: "depth", label: "排序：深度" },
                            { value: "up", label: "排序：前置依赖" },
                            { value: "down", label: "排序：下游依赖" },
                          ]}
                          onChange={next => {
                            setSortKey(next);
                            setSortDir(next === "up" || next === "down" ? "desc" : "asc");
                          }}
                        />
                        {sortKey !== "default" && (
                          <button
                            type="button"
                            className="vl-btn sm"
                            aria-label="切换升降序"
                            title={sortDir === "asc" ? "当前升序，点击切换降序" : "当前降序，点击切换升序"}
                            onClick={() => setSortDir(d => (d === "asc" ? "desc" : "asc"))}
                          >
                            {sortDir === "asc" ? "升序 ↑" : "降序 ↓"}
                          </button>
                        )}
                      </>
                    )}
                  </div>
                )}
              </>
            )}
          </div>
        );
      })()}

      {!snapshot ? (
        <div className="vl-loading">正在加载项目卡片视图…</div>
      ) : mode === "dag" ? (
        <div className={`vl-dag-shell${isTouchLike ? " is-mobile-dag" : ""}`}>
          <div className="vl-dag-toolbar">
            <div className="vl-dag-toolbar-group">
              {filterActive ? (
                <>
                  <span className="vl-badge tone-info mono">匹配 {matchedNodes.length.toLocaleString()} 张</span>
                  {filterScope === "subgraph" && matchedNodes.length > 0 && contextIds.size > 0 && (
                    <span className="mono muted" style={{ fontSize: 12 }}>含 {contextIds.size.toLocaleString()} 张直接上下游</span>
                  )}
                  {!isTouchLike && (
                    <span className="vl-dag-hover-legend">
                      <span className="vl-dag-legend-edge is-up" aria-hidden="true">→</span>前置边
                      <span className="vl-dag-legend-edge is-down" aria-hidden="true">→</span>下游边
                      <span>· 虚线框=取消/回滚</span>
                    </span>
                  )}
                </>
              ) : (
                <span className="mono" style={{ fontSize: 12, color: "var(--text-2)" }}>
                  {isTouchLike
                    ? `${fullLayout.nodes.length.toLocaleString()} 节点 · ${fullLayout.edges.length.toLocaleString()} 边`
                    : `${fullLayout.nodes.length.toLocaleString()} 节点 · ${fullLayout.edges.length.toLocaleString()} 条依赖边 · 拖拽平移 / 滚轮缩放 / 点击打开完整档案`}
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
                  {focusedMatch && (
                    <button
                      type="button"
                      className="vl-btn sm"
                      onClick={() => onOpenDossier(focusedMatch.id)}
                      title={`打开 ${focusedMatch.id} 卡片档案`}
                    >
                      档案 ↗
                    </button>
                  )}
                  <SlidingTabs<"subgraph" | "full"> variant="sm" ariaLabel="筛选展示方式" value={filterScope} onChange={setFilterScope} items={FILTER_SCOPE_ITEMS} />
                </>
              ) : (
                <span className="vl-dag-hover-legend">
                  {hoveredId ? (
                    <>
                      <span className="vl-dag-legend-edge is-up" aria-hidden="true">→</span>前置边
                      <span className="vl-dag-legend-edge is-down" aria-hidden="true">→</span>下游边 · <code style={{ color: "var(--text-1)" }}>{hoveredId}</code>
                    </>
                  ) : isTouchLike ? null : (
                    <>
                      <span className="vl-dag-legend-edge is-up" aria-hidden="true">→</span>前置边
                      <span className="vl-dag-legend-edge is-down" aria-hidden="true">→</span>下游边
                      <span>{effectiveShowDebris ? "· 虚线框=已取消/回滚 · 右上角标=卡型" : "· 右上角标=卡型"}</span>
                    </>
                  )}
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
        <div className="vl-user-table-wrap vl-resp-table-wrap vl-sticky-table-wrap">
          {isCompact && filteredTableNodes.length > TABLE_PAGE_SIZE && (
            <PaginationBar
              page={safeTablePage}
              totalPages={tableTotalPages}
              total={filteredTableNodes.length}
              unit="张卡片"
              onPageChange={setTablePage}
              style={{ marginBottom: 10 }}
            />
          )}
          <table className="vl-user-table vl-resp-table vl-card-list-table">
            <thead>
              <tr>
                <th aria-sort={thAriaSort("id")}><button type="button" className="vl-th-sort-btn" onClick={() => toggleSort("id")}>卡号{sortArrow("id")}</button></th>
                <th>类型</th>
                <th aria-sort={thAriaSort("status")}><button type="button" className="vl-th-sort-btn" onClick={() => toggleSort("status")}>状态{sortArrow("status")}</button></th>
                <th>标题与父卡血缘</th>
                <th aria-sort={thAriaSort("depth")}><button type="button" className="vl-th-sort-btn" onClick={() => toggleSort("depth")}>深度{sortArrow("depth")}</button></th>
                <th aria-sort={thAriaSort("up")}><button type="button" className="vl-th-sort-btn" onClick={() => toggleSort("up")}>前置依赖{sortArrow("up")}</button></th>
                <th aria-sort={thAriaSort("down")}><button type="button" className="vl-th-sort-btn" onClick={() => toggleSort("down")}>下游依赖{sortArrow("down")}</button></th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              {pagedTableNodes.map(n => (
                <tr key={n.id}>
                  <td className="vl-resp-primary" data-label="卡号">
                    <button
                      type="button"
                      className="vl-card-title-btn mono vl-code-ellipsis"
                      style={{ fontWeight: 600 }}
                      title={n.id}
                      onClick={() => onOpenDossier(n.id)}
                    >
                      <code>{middleTruncate(n.id, 34)}</code>
                    </button>
                  </td>
                  <td data-label="类型"><span className="vl-badge">{CARD_KIND_LABELS[n.cardKind] || n.cardKind}</span></td>
                  <td data-label="状态">
                    <span className="vl-status-pill">
                      <span className={`vl-dot dot-${n.status}`} />
                      {CARD_STATUS_META[n.status]?.label || n.status}
                    </span>
                  </td>
                  <td className="vl-resp-stack" data-label="标题">
                    <div style={{ minWidth: 0 }}>
                      <button type="button" className="vl-card-title-btn" style={{ fontWeight: 500 }} onClick={() => onOpenDossier(n.id)}>
                        {n.title}
                      </button>
                      {n.parentCardCode && (
                        <div className="vl-code-ellipsis" title={`拆自 ${n.parentCardCode}`} style={{ fontSize: 11.5, color: "var(--text-3)", marginTop: 2 }}>
                          拆自 <code>{middleTruncate(n.parentCardCode, 34)}</code>
                        </div>
                      )}
                    </div>
                  </td>
                  <td className="mono vl-card-list-stat" data-label="深度">D{n.splitDepth}</td>
                  <td className="mono vl-card-list-stat" data-label="前置依赖">{upstreamCountById.get(n.id) ?? 0}</td>
                  <td className="mono vl-card-list-stat" data-label="下游依赖">{downstreamCountById.get(n.id) ?? 0}</td>
                  <td className="vl-resp-actions" data-label="">
                    <button type="button" className="vl-btn sm" onClick={() => onLocateIn3D(n.id)}>定位 3D ↗</button>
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
          {filteredTableNodes.length > TABLE_PAGE_SIZE && (
            <PaginationBar
              page={safeTablePage}
              totalPages={tableTotalPages}
              total={filteredTableNodes.length}
              unit="张卡片"
              onPageChange={setTablePage}
              style={{ marginTop: 12 }}
            />
          )}
        </div>
      )}
    </section>
  );
}
