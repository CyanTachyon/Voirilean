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
import { CARD_KIND_LABELS, CARD_STATUS_META, isDebrisCard, isVoidedCard } from "../domain";
import { middleTruncate } from "../format";
import { PaginationBar, SearchInput, VlCheckbox, VlSelect } from "../FormControls";
import { useClientPagination, useMediaQuery } from "../hooks";
import type { CardViewMode } from "../navigation";
import type { NodeStatus, ProgressNode, Snapshot } from "../schema";
import { LeanLoadingOverlay } from "../lean/LeanShared";
import { CardDagCanvas, type CardDagCanvasHandle } from "./CardDagCanvas";
import { buildCardDagLayout, type DagLayoutResult } from "./cosmosLayout";
import "./cardAtlas.css";

interface CardPracticalViewsProps {
  snapshot: Snapshot | null;
  loading?: boolean;
  mode: Exclude<CardViewMode, "cosmos">;
  onOpenDossier: (cardCode: string) => void;
  onLocateIn3D: (cardCode: string) => void;
}

const FILTER_STATUSES: readonly { value: NodeStatus | "all"; label: string }[] = [
  { value: "all", label: "全部" },
  { value: "completed", label: CARD_STATUS_META.completed.label },
  { value: "active", label: CARD_STATUS_META.active.label },
  { value: "ready", label: CARD_STATUS_META.ready.label },
  { value: "blocked", label: CARD_STATUS_META.blocked.label },
  { value: "pending_approval", label: "待审/复核" },
  { value: "error", label: CARD_STATUS_META.error.label },
  { value: "canceled", label: CARD_STATUS_META.canceled.label },
];

const FILTER_SCOPE_ITEMS: readonly { value: "subgraph" | "full"; label: string }[] = [
  { value: "subgraph", label: "仅看子图" },
  { value: "full", label: "全图定位" },
];

const EMPTY_LAYOUT: DagLayoutResult = { nodes: [], byId: new Map(), edges: [], width: 760, height: 420 };

const isLiveCard = (n: ProgressNode, showDebris: boolean) => showDebris || !isDebrisCard(n);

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
  if (isVoidedCard(n.status)) return 3;
  if (n.status === "completed") return n.cardKind === "MAINTENANCE" ? 2 : 1;
  return 0;
};

const sortCards = (a: ProgressNode, b: ProgressNode) =>
  cardStatusRank(a) - cardStatusRank(b) || a.splitDepth - b.splitDepth || b.priority - a.priority || a.id.localeCompare(b.id);

function kindToneClass(kind: string): string {
  if (kind === "TERMINAL" || kind === "GENESIS") return " vlm-tone-ochre";
  if (kind === "MILESTONE") return " vlm-tone-celadon";
  if (kind === "SPEC") return " vlm-tone-jade";
  return " vlm-tone-muted";
}

export function CardPracticalViews({
  snapshot,
  loading = false,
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
  const activeFilterCount = (statusFilter !== "all" ? 1 : 0) + (qLower ? 1 : 0);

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
      ? <span style={{ color: "var(--ca-ink)", fontWeight: 700 }}>{sortDir === "asc" ? " ↑" : " ↓"}</span>
      : <span aria-hidden="true" style={{ opacity: 0.45 }}> ↕</span>;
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
  const { page: safeTablePage, setPage: setTablePage, totalPages: tableTotalPages, pageItems: pagedTableNodes } =
    useClientPagination(filteredTableNodes, TABLE_PAGE_SIZE, `${projectId}|${statusFilter}|${effectiveShowDebris}|${query}|${sortKey}|${sortDir}`);

  const handleSelectStatus = (next: NodeStatus | "all") => {
    setStatusFilter(next);
    if (next === "all" || next === "error" || next === "canceled") {
      setShowDebris(true);
    }
  };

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

  const visibleStatuses = FILTER_STATUSES.filter(item => effectiveShowDebris || (item.value !== "error" && item.value !== "canceled"));

  return (
    <section
      className={`vl-main-workspace full-bleed has-mode-rail vlm-page ca-workspace${mode === "dag" ? " is-dag-view" : ""}`}
      aria-label="卡片工程实用视图"
    >
      {/* Layer 0: Single-row balanced editorial masthead */}
      <div className="vlm-masthead-top ca-masthead">
        <div className="vlm-row ca-masthead-left">
          <h1 className="vlm-masthead-title">{mode === "dag" ? "2D 卡片依赖拓扑" : "卡片结构化清单"}</h1>
          <span className="vlm-masthead-sep ca-masthead-sep" aria-hidden="true" />
          <span
            className="vlm-masthead-meta ca-masthead-meta mono"
            title={
              liveTotal < nodes.length
                ? `有效卡片 = 不含已取消及拆卡回滚错误卡；当前共 ${nodes.length.toLocaleString()} 张，其中 ${(nodes.length - liveTotal).toLocaleString()} 张已取消/回滚`
                : undefined
            }
          >
            <span className="ca-masthead-context">{snapshot?.project.title || snapshot?.project.id || "项目"} ·</span>
            {!snapshot ? (
              "加载中…"
            ) : mode === "table" && (filterActive || !effectiveShowDebris) ? (
              <>
                展示 <b>{filteredTableNodes.length.toLocaleString()}</b> / {(!effectiveShowDebris && liveTotal < nodes.length ? liveTotal : scopedTotal).toLocaleString()} 张
                {!effectiveShowDebris && liveTotal < nodes.length && `（不含 ${(nodes.length - liveTotal).toLocaleString()}）`}
              </>
            ) : mode === "dag" && !effectiveShowDebris && !filterActive && liveTotal < nodes.length ? (
              <>
                有效 <b>{liveTotal.toLocaleString()}</b> / {nodes.length.toLocaleString()} 张 · {fullLayout.edges.length.toLocaleString()} 边
              </>
            ) : liveTotal < nodes.length ? (
              <>
                有效 <b>{liveTotal.toLocaleString()}</b> / {nodes.length.toLocaleString()} 张 · {edges.length.toLocaleString()} 边
              </>
            ) : (
              <>
                共 <b>{nodes.length.toLocaleString()}</b> 张 · {edges.length.toLocaleString()} 边
              </>
            )}
          </span>
        </div>

        {!isCompact && (
          <div className="vlm-row vlm-shrink-0 ca-masthead-right">
            <div className="ca-search-wrap" onKeyDown={onSearchKeyDown}>
              <SearchInput value={query} onChange={setQuery} clearable placeholder="搜索卡号、标题或父卡…" style={{ width: "100%" }} />
            </div>
          </div>
        )}
      </div>

      {/* Layer 1: Borderless hairline filter strip */}
      {mode === "dag" && isTouchLike && (
        <div className="vlm-row-between ca-mobile-bar">
          <button
            type="button"
            className={`vlm-btn${mobileFilterOpen || filterActive ? " is-active" : ""}`}
            onClick={() => setMobileFilterOpen(v => !v)}
          >
            <SlidersHorizontal size={13} /> {mobileFilterOpen ? "收起筛选" : "筛选与检索"}
            {filterActive && !mobileFilterOpen && <span className="mono">({matchedNodes.length})</span>}
          </button>
          <button type="button" className="vlm-btn vlm-btn-sm" onClick={() => canvasRef.current?.fitToAll(true, false)}>
            全景适应
          </button>
        </div>
      )}

      {(!(mode === "dag" && isTouchLike) || mobileFilterOpen) && (
        isCompact ? (
          <div className="vlm-stack ca-mobile-filters">
            <div className="ca-search-wrap" onKeyDown={onSearchKeyDown}>
              <SearchInput value={query} onChange={setQuery} clearable placeholder="搜索卡号、标题或父卡…" style={{ width: "100%" }} />
            </div>
            <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 8, width: "100%" }}>
              <VlSelect<NodeStatus | "all">
                size="sm"
                ariaLabel="按卡片状态筛选"
                value={statusFilter}
                options={FILTER_STATUSES.map(item => {
                  const count = statusCounts[item.value] || 0;
                  return {
                    value: item.value,
                    label: `${item.label} (${count.toLocaleString()})`,
                    dotColor: item.value !== "all" ? CARD_STATUS_META[item.value]?.color : undefined,
                  };
                })}
                onChange={handleSelectStatus}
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
                      className="vlm-btn vlm-btn-sm"
                      aria-label="切换升降序"
                      onClick={() => setSortDir(d => (d === "asc" ? "desc" : "asc"))}
                    >
                      {sortDir === "asc" ? "升序 ↑" : "降序 ↓"}
                    </button>
                  )}
                </>
              )}
              <div style={{ marginLeft: "auto" }}>{debrisCheck}</div>
            </div>
            {filterActive && (
              <div className="vlm-row-between">
                <span className="mono muted" style={{ fontSize: 11.5 }}>
                  已筛选 {mode === "table" ? filteredTableNodes.length.toLocaleString() : matchedNodes.length.toLocaleString()} 张
                </span>
                <button type="button" className="vlm-btn vlm-btn-sm vlm-btn-ghost vlm-tone-celadon ca-clear-btn" onClick={() => { setQuery(""); setStatusFilter("all"); }}>
                  清空筛选 ({activeFilterCount})
                </button>
              </div>
            )}
          </div>
        ) : (
          <div className="vlm-row-between ca-filter-strip">
            <div className="vlm-utabs" role="tablist" aria-label="按卡片状态筛选">
              {visibleStatuses.map(item => {
                const count = statusCounts[item.value] || 0;
                const active = statusFilter === item.value;
                return (
                  <button
                    key={item.value}
                    type="button"
                    role="tab"
                    aria-selected={active}
                    className={`vlm-utab ca-utab${active ? " is-active" : ""}`}
                    onClick={() => handleSelectStatus(item.value)}
                  >
                    {item.value !== "all" && <span className={`vl-dot dot-${item.value}`} aria-hidden="true" />}
                    <span>{item.label}</span>
                    <span className={`vlm-num ca-utab-count mono${count === 0 ? " is-zero" : ""}`}>
                      {count.toLocaleString()}
                    </span>
                  </button>
                );
              })}
            </div>

            <div className="vlm-row vlm-shrink-0 ca-filter-actions">
              {filterActive && (
                <button
                  type="button"
                  className="vlm-btn vlm-btn-sm vlm-btn-ghost vlm-tone-celadon ca-clear-btn"
                  onClick={() => { setQuery(""); setStatusFilter("all"); }}
                  title="清除当前搜索与状态筛选"
                >
                  清空筛选 ({activeFilterCount})
                </button>
              )}
              {debrisCheck}
            </div>
          </div>
        )
      )}

      {!snapshot || loading ? (
        <div style={{ position: "relative", minHeight: 360, flex: 1 }}>
          <LeanLoadingOverlay label="正在加载项目卡片视图…" />
        </div>
      ) : mode === "dag" ? (
        <div className={`ca-dag-stage-wrap${isTouchLike ? " is-mobile-dag" : ""}`}>
          <div className="vlm-row-wrap vlm-row-between ca-dag-float-bar">
            <div className="vlm-row-wrap ca-dag-float-group">
              {filterActive ? (
                <>
                  <span className="vlm-row ca-dag-whisper mono">
                    匹配 <b>{matchedNodes.length.toLocaleString()}</b> 张
                    {filterScope === "subgraph" && matchedNodes.length > 0 && contextIds.size > 0 && (
                      <span> · 含 {contextIds.size.toLocaleString()} 上下游</span>
                    )}
                  </span>
                  {matchedNodes.length > 0 && (
                    <div className="vlm-row ca-match-nav" role="group" aria-label="匹配结果快速跳转">
                      <button type="button" className="vlm-btn vlm-btn-ghost ca-match-btn" onClick={() => stepMatch(-1)} disabled={matchedNodes.length <= 1} title="上一张匹配卡片" aria-label="上一张匹配卡片">
                        <ChevronLeft size={14} />
                      </button>
                      <button
                        type="button"
                        className="vlm-btn vlm-btn-ghost ca-match-pill mono"
                        onClick={() => { if (focusedMatch) canvasRef.current?.flyToCard(focusedMatch.id, true); }}
                        title={`定位到 ${focusedMatch?.id || ""}`}
                      >
                        {focusedMatch && <span className={`vl-dot dot-${focusedMatch.status}`} aria-hidden="true" />}
                        <span className="vlm-trunc ca-match-code">{focusedMatch?.id}</span>
                        <span className="vlm-num ca-match-idx">{safeCursor + 1}/{matchedNodes.length}</span>
                      </button>
                      <button type="button" className="vlm-btn vlm-btn-ghost ca-match-btn" onClick={() => stepMatch(1)} disabled={matchedNodes.length <= 1} title="下一张匹配卡片" aria-label="下一张匹配卡片">
                        <ChevronRight size={14} />
                      </button>
                    </div>
                  )}
                  {focusedMatch && (
                    <button
                      type="button"
                      className="vlm-row vlm-tone-celadon ca-dag-whisper"
                      style={{ cursor: "pointer" }}
                      onClick={() => onOpenDossier(focusedMatch.id)}
                      title={`打开 ${focusedMatch.id} 卡片档案`}
                    >
                      档案 ↗
                    </button>
                  )}
                </>
              ) : hoveredId ? (
                <span className="vlm-row ca-dag-whisper">
                  <span className="vlm-row vlm-gap-xs ca-edge-key"><span className="vlm-tone-celadon" aria-hidden="true">→</span>前置</span>
                  <span className="vlm-row vlm-gap-xs ca-edge-key"><span className="vlm-tone-jade" aria-hidden="true">→</span>下游</span>
                  <code className="mono">{hoveredId}</code>
                </span>
              ) : !isTouchLike ? (
                <span className="vlm-row ca-dag-whisper">
                  <span className="vlm-row vlm-gap-xs ca-edge-key"><span className="vlm-tone-celadon" aria-hidden="true">→</span>前置</span>
                  <span className="vlm-row vlm-gap-xs ca-edge-key"><span className="vlm-tone-jade" aria-hidden="true">→</span>下游</span>
                  {effectiveShowDebris && <span style={{ opacity: 0.78 }}>· 虚线=取消/回滚</span>}
                </span>
              ) : null}
            </div>

            {filterActive && (
              <div className="vlm-row-wrap ca-dag-float-group">
                <div className="vlm-seg ca-seg" role="group" aria-label="筛选展示方式">
                  {FILTER_SCOPE_ITEMS.map(item => (
                    <button
                      key={item.value}
                      type="button"
                      aria-pressed={filterScope === item.value}
                      className={`vlm-seg-btn ca-seg-btn${filterScope === item.value ? " is-active" : ""}`}
                      onClick={() => setFilterScope(item.value)}
                    >
                      {item.label}
                    </button>
                  ))}
                </div>
              </div>
            )}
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
                  <button type="button" className="vlm-btn vlm-btn-cta vlm-btn-sm" onClick={() => { setQuery(""); setStatusFilter("all"); }}>清除筛选</button>
                </div>
              </div>
            )}
          </div>
        </div>
      ) : (
        <>
        <div className="vlm-card ca-ledger-wrap">
          {isCompact && filteredTableNodes.length > TABLE_PAGE_SIZE && (
            <PaginationBar
              page={safeTablePage}
              totalPages={tableTotalPages}
              total={filteredTableNodes.length}
              unit="张卡片"
              onPageChange={setTablePage}
              style={{ marginBottom: 8 }}
            />
          )}
          <table className="vlm-table ca-ledger-table vl-resp-table">
            <thead>
              <tr>
                <th aria-sort={thAriaSort("id")}><button type="button" className="vl-th-sort-btn" onClick={() => toggleSort("id")}>卡号{sortArrow("id")}</button></th>
                <th>类型</th>
                <th aria-sort={thAriaSort("status")}><button type="button" className="vl-th-sort-btn" onClick={() => toggleSort("status")}>状态{sortArrow("status")}</button></th>
                <th>标题与父卡血缘</th>
                <th className="ca-num-th" aria-sort={thAriaSort("depth")}><button type="button" className="vl-th-sort-btn" onClick={() => toggleSort("depth")}>深度{sortArrow("depth")}</button></th>
                <th className="ca-num-th" aria-sort={thAriaSort("up")}><button type="button" className="vl-th-sort-btn" onClick={() => toggleSort("up")}>前置{sortArrow("up")}</button></th>
                <th className="ca-num-th" aria-sort={thAriaSort("down")}><button type="button" className="vl-th-sort-btn" onClick={() => toggleSort("down")}>下游{sortArrow("down")}</button></th>
                <th style={{ textAlign: "right" }}>操作</th>
              </tr>
            </thead>
            <tbody>
              {pagedTableNodes.map(n => {
                const upCount = upstreamCountById.get(n.id) ?? 0;
                const downCount = downstreamCountById.get(n.id) ?? 0;
                const isMutedRow = n.status === "canceled" || n.status === "blocked";
                return (
                  <tr key={n.id}>
                    <td className="vl-resp-primary" data-label="卡号">
                      <button
                        type="button"
                        className="vl-card-title-btn mono vl-code-ellipsis"
                        style={{ fontWeight: 600 }}
                        title={n.id}
                        onClick={() => onOpenDossier(n.id)}
                      >
                        <code>{middleTruncate(n.id, 28)}</code>
                      </button>
                    </td>
                    <td data-label="类型">
                      <span className={`vlm-stamp ca-kind-stamp${kindToneClass(n.cardKind)}`}>
                        {CARD_KIND_LABELS[n.cardKind] || n.cardKind}
                      </span>
                    </td>
                    <td data-label="状态">
                      <span className={`vlm-row vlm-gap-sm ca-status-inline${isMutedRow ? " is-muted" : ""}`}>
                        <span className={`vl-dot dot-${n.status}`} />
                        {CARD_STATUS_META[n.status]?.label || n.status}
                      </span>
                    </td>
                    <td className="vl-resp-stack" data-label="标题">
                      <div className="vlm-stack ca-title-stack">
                        <button type="button" className="ca-title-clamp" title={n.title} onClick={() => onOpenDossier(n.id)}>
                          {n.title}
                        </button>
                        {n.parentCardCode && (
                          <div className="vlm-trunc ca-parent-line" title={`拆自 ${n.parentCardCode}`}>
                            拆自 <code>{middleTruncate(n.parentCardCode, 28)}</code>
                          </div>
                        )}
                      </div>
                    </td>
                    <td className="vlm-num ca-num-cell mono" data-label="深度">D{n.splitDepth}</td>
                    <td className={`vlm-num ca-num-cell mono${upCount === 0 ? " is-zero" : ""}`} data-label="前置">
                      {upCount === 0 ? "—" : upCount}
                    </td>
                    <td className={`vlm-num ca-num-cell mono${downCount === 0 ? " is-zero" : ""}`} data-label="下游">
                      {downCount === 0 ? "—" : downCount}
                    </td>
                    <td className="vl-resp-actions" data-label="">
                      <button type="button" className="vlm-btn vlm-btn-sm vlm-btn-ghost vlm-tone-celadon ca-locate-btn" onClick={() => onLocateIn3D(n.id)}>
                        定位 3D ↗
                      </button>
                    </td>
                  </tr>
                );
              })}
              {filteredTableNodes.length === 0 && (
                <tr className="vl-resp-empty-row">
                  <td colSpan={8} className="muted" style={{ textAlign: "center", padding: 36 }}>没有匹配当前筛选条件的卡片。</td>
                </tr>
              )}
            </tbody>
          </table>
        </div>
        {filteredTableNodes.length > TABLE_PAGE_SIZE && (
          <div className="ca-ledger-pager">
            <PaginationBar
              page={safeTablePage}
              totalPages={tableTotalPages}
              total={filteredTableNodes.length}
              unit="张卡片"
              onPageChange={setTablePage}
            />
          </div>
        )}
        </>
      )}
    </section>
  );
}
