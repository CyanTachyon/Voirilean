import { Fragment, useEffect, useMemo, useState } from "react";
import { ArrowLeft, ChevronRight, Folder, Grid2x2, List } from "lucide-react";
import { middleTruncate } from "../format";
import { PaginationBar, SlidingTabs } from "../FormControls";
import { useMediaQuery } from "../hooks";
import type { LeanModule } from "../schema";
import { classifyModuleLayer, layerColor, layerLabel, type ModuleLayer } from "./LeanShared";

const GENERIC_MODULE_LEAVES = new Set([
  "Basic", "Defs", "Solve", "Main", "Core", "Lemma", "Lemmas", "Aux", "Utils", "Types", "Spec", "Impl",
  "Proof", "Bridge", "Index", "Helper", "Helpers", "Test", "Tests",
]);

interface LeanTreemapViewProps {
  modules: LeanModule[];
  loading?: boolean;
  searchQuery?: string;
  searchMatchedIds: Set<string> | null;
  onClearSearch?: () => void;
  onOpenReader: (modId: string, line?: number) => void;
}

const PAGE_SIZE = 60;
const MAX_TREEMAP_TILES = 35;
const MAX_NESTED_TILES = 16;
type LayerFilter = "all" | ModuleLayer;
type TreemapDisplayMode = "treemap" | "list";

interface TreeNode {
  key: string;
  label: string;
  parentLabel?: string;
  layer: ModuleLayer;
  weight: number;
  declCount: number;
  moduleCount: number;
  mod?: LeanModule;
  children: Map<string, TreeNode>;
}

interface SqItem {
  key: string;
  label: string;
  parentLabel?: string;
  layer: ModuleLayer | "more";
  weight: number;
  declCount: number;
  moduleCount: number;
  isFolder: boolean;
  isOverflow?: boolean;
  mod?: LeanModule;
  node?: TreeNode;
  drillKeys?: string[];
}

interface SqRect {
  item: SqItem;
  x: number;
  y: number;
  w: number;
  h: number;
}

function modulePathSegments(mod: LeanModule, layer: ModuleLayer): string[] {
  const clean = mod.path.replace(/\.lean$/i, "");
  if (layer === "docs") {
    const rest = clean.replace(/^docs\//, "").split("/").filter(Boolean);
    return ["Docs", ...(rest.length ? rest : [mod.id])];
  }
  if (layer === "targets") {
    const rest = clean.replace(/^src\/Targets\//, "").split("/").filter(Boolean);
    return ["Targets", ...(rest.length ? rest : [mod.id])];
  }
  const stripped = clean.replace(/^src\/[^/]+\//, "").replace(/^src\//, "");
  const parts = stripped.split("/").filter(Boolean);
  return parts.length ? parts : [mod.id];
}

function buildModuleTree(mods: readonly LeanModule[]): TreeNode {
  const root: TreeNode = { key: "", label: "全部模块", layer: "impl", weight: 0, declCount: 0, moduleCount: 0, children: new Map() };
  for (const mod of mods) {
    const layer = classifyModuleLayer(mod);
    const segs = modulePathSegments(mod, layer);
    const w = Math.max(1, mod.declarationCount);
    root.weight += w;
    root.declCount += mod.declarationCount;
    root.moduleCount += 1;
    let cur = root;
    for (let i = 0; i < segs.length; i++) {
      const seg = segs[i]!;
      const isLeaf = i === segs.length - 1;
      const key = isLeaf ? `leaf:${mod.id}` : seg;
      let child = cur.children.get(key);
      if (!child) {
        child = {
          key,
          label: seg,
          layer,
          weight: 0,
          declCount: 0,
          moduleCount: 0,
          mod: isLeaf ? mod : undefined,
          children: new Map(),
        };
        cur.children.set(key, child);
      }
      child.weight += w;
      child.declCount += mod.declarationCount;
      child.moduleCount += 1;
      cur = child;
    }
  }

  // Compact single-child intermediate folder chains & collapse single-leaf folders directly to their leaf
  const compact = (node: TreeNode): TreeNode => {
    const next = new Map<string, TreeNode>();
    for (const child of node.children.values()) {
      let c = compact(child);
      while (!c.mod && c.children.size === 1) {
        const only = [...c.children.values()][0]!;
        if (only.mod) {
          c = { ...only, key: only.key, label: only.label, parentLabel: only.parentLabel ? `${c.label}.${only.parentLabel}` : c.label };
          break;
        }
        c = { ...only, key: `${c.key}/${only.key}`, label: `${c.label}.${only.label}` };
      }
      next.set(c.key, c);
    }
    node.children = next;
    return node;
  };
  return compact(root);
}

function toSqItems(node: TreeNode, maxTiles: number): SqItem[] {
  const rawChildren = [...node.children.values()].sort(
    (a, b) => b.weight - a.weight || b.moduleCount - a.moduleCount || a.label.localeCompare(b.label),
  );
  let limit = rawChildren.length > maxTiles ? maxTiles - 1 : rawChildren.length;
  if (rawChildren.length >= 6 && node.weight > 0) {
    const minShare = node.weight * 0.025;
    let sliverCut = limit;
    while (sliverCut > 4 && rawChildren[sliverCut - 1]!.weight < minShare) sliverCut--;
    if (rawChildren.length > maxTiles || rawChildren.length - sliverCut >= 2) limit = sliverCut;
  }
  const items: SqItem[] = [];
  for (let i = 0; i < limit; i++) {
    const c = rawChildren[i]!;
    items.push({
      key: c.key,
      label: c.label,
      parentLabel: c.parentLabel,
      layer: c.layer,
      weight: c.weight,
      declCount: c.declCount,
      moduleCount: c.moduleCount,
      isFolder: !c.mod,
      mod: c.mod,
      node: c,
    });
  }
  if (rawChildren.length > limit) {
    const rest = rawChildren.slice(limit);
    items.push({
      key: "__more__",
      label: `其余 ${rest.reduce((s, c) => s + c.moduleCount, 0).toLocaleString()} 个模块`,
      layer: "more",
      weight: rest.reduce((s, c) => s + c.weight, 0),
      declCount: rest.reduce((s, c) => s + c.declCount, 0),
      moduleCount: rest.reduce((s, c) => s + c.moduleCount, 0),
      isFolder: false,
      isOverflow: true,
    });
  }
  return items;
}

function toNestedSubItems(folder: TreeNode, maxTiles: number): SqItem[] {
  let entries = [...folder.children.values()].map(c => ({
    node: c,
    label: c.label,
    drillKeys: [folder.key, c.key],
  }));
  for (let pass = 0; pass < 3; pass++) {
    const domIdx = entries.findIndex(
      e => !e.node.mod && e.node.children.size >= 2 && e.node.weight >= folder.weight * 0.75,
    );
    if (domIdx < 0) break;
    const dom = entries[domIdx]!;
    const expanded = [...dom.node.children.values()].map(gc => ({
      node: gc,
      label: `${dom.label}.${gc.label}`,
      drillKeys: [...dom.drillKeys, gc.key],
    }));
    entries = [...entries.slice(0, domIdx), ...expanded, ...entries.slice(domIdx + 1)];
  }
  entries.sort(
    (a, b) => b.node.weight - a.node.weight || b.node.moduleCount - a.node.moduleCount || a.label.localeCompare(b.label),
  );
  let cut = entries.length > maxTiles ? maxTiles - 1 : entries.length;
  if (entries.length >= 4 && folder.weight > 0) {
    const minShare = folder.weight * 0.036;
    let sliverCut = cut;
    while (sliverCut > 2 && entries[sliverCut - 1]!.node.weight < minShare) sliverCut--;
    if (entries.length > maxTiles || entries.length - sliverCut >= 2) cut = sliverCut;
  }
  const items: SqItem[] = [];
  for (let i = 0; i < cut; i++) {
    const e = entries[i]!;
    items.push({
      key: e.drillKeys.join("/"),
      label: e.label,
      parentLabel: e.node.parentLabel,
      layer: e.node.layer,
      weight: e.node.weight,
      declCount: e.node.declCount,
      moduleCount: e.node.moduleCount,
      isFolder: !e.node.mod,
      mod: e.node.mod,
      node: e.node,
      drillKeys: e.drillKeys,
    });
  }
  if (entries.length > cut) {
    const rest = entries.slice(cut);
    items.push({
      key: "__more__",
      label: `其余 ${rest.reduce((s, e) => s + e.node.moduleCount, 0).toLocaleString()} 个模块`,
      layer: "more",
      weight: rest.reduce((s, e) => s + e.node.weight, 0),
      declCount: rest.reduce((s, e) => s + e.node.declCount, 0),
      moduleCount: rest.reduce((s, e) => s + e.node.moduleCount, 0),
      isFolder: false,
      isOverflow: true,
    });
  }
  return items;
}

function squarifyTreemap(items: readonly SqItem[], x: number, y: number, w: number, h: number): SqRect[] {
  const out: SqRect[] = [];
  const total = items.reduce((s, i) => s + i.weight, 0);
  if (total <= 0 || w <= 0 || h <= 0 || items.length === 0) return out;
  const totalArea = w * h;
  const scaled = items.map(item => ({ item, area: (item.weight / total) * totalArea }));

  const worst = (row: typeof scaled, side: number): number => {
    if (!row.length || side <= 0) return Infinity;
    const sum = row.reduce((s, r) => s + r.area, 0);
    const s2 = side * side;
    let maxR = 0;
    for (const r of row) {
      const ratio = Math.max((s2 * r.area) / (sum * sum), (sum * sum) / (s2 * Math.max(1e-6, r.area)));
      if (ratio > maxR) maxR = ratio;
    }
    return maxR;
  };

  let cx = x, cy = y, cw = w, ch = h;
  let idx = 0;
  while (idx < scaled.length) {
    const horiz = cw >= ch;
    const side = Math.min(cw, ch);
    const row = [scaled[idx++]!];
    while (idx < scaled.length) {
      const nextRow = [...row, scaled[idx]!];
      if (worst(nextRow, side) <= worst(row, side)) {
        row.push(scaled[idx++]!);
      } else {
        break;
      }
    }
    const rowSum = row.reduce((s, r) => s + r.area, 0);
    const thickness = side > 0 ? rowSum / side : 0;
    let offset = 0;
    for (const r of row) {
      const len = thickness > 0 ? r.area / thickness : 0;
      if (horiz) {
        out.push({ item: r.item, x: cx, y: cy + offset, w: thickness, h: len });
      } else {
        out.push({ item: r.item, x: cx + offset, y: cy, w: len, h: thickness });
      }
      offset += len;
    }
    if (horiz) { cx += thickness; cw = Math.max(0, cw - thickness); }
    else { cy += thickness; ch = Math.max(0, ch - thickness); }
  }
  return out;
}

export function LeanTreemapView({
  modules,
  loading = false,
  searchQuery = "",
  searchMatchedIds,
  onClearSearch,
  onOpenReader,
}: LeanTreemapViewProps) {
  const [viewMode, setViewMode] = useState<TreemapDisplayMode>("treemap");
  const [layerFilter, setLayerFilter] = useState<LayerFilter>("all");
  const [drillPath, setDrillPath] = useState<string[]>([]);
  const [hoveredTip, setHoveredTip] = useState<string | null>(null);
  const [page, setPage] = useState(1);
  const isCompact = useMediaQuery("(max-width: 640px)");

  const hasDocsLayer = useMemo(() => modules.some(m => classifyModuleLayer(m) === "docs"), [modules]);
  const layerCounts = useMemo(() => {
    const counts = { all: 0, specs: 0, impl: 0, targets: 0, docs: 0 };
    for (const m of modules) {
      if (searchMatchedIds && !searchMatchedIds.has(m.id)) continue;
      counts.all++;
      counts[classifyModuleLayer(m)]++;
    }
    return counts;
  }, [modules, searchMatchedIds]);

  const sortedModules = useMemo(
    () =>
      modules
        .filter(m =>
          (!searchMatchedIds || searchMatchedIds.has(m.id)) &&
          (layerFilter === "all" || classifyModuleLayer(m) === layerFilter),
        )
        .sort((a, b) => b.declarationCount - a.declarationCount || a.id.localeCompare(b.id)),
    [modules, searchMatchedIds, layerFilter],
  );

  useEffect(() => {
    setPage(1);
    setDrillPath([]);
  }, [layerFilter, searchMatchedIds, modules.length]);

  const treeRoot = useMemo(() => buildModuleTree(sortedModules), [sortedModules]);

  const { currentNode, breadcrumbs } = useMemo(() => {
    let cur = treeRoot;
    const crumbs: { key: string; label: string; depth: number }[] = [];
    for (let i = 0; i < drillPath.length; i++) {
      const child = cur.children.get(drillPath[i]!);
      if (!child || child.mod) break;
      cur = child;
      crumbs.push({ key: child.key, label: child.label, depth: i + 1 });
    }
    if (crumbs.length === 0 && cur.children.size === 1) {
      const only = [...cur.children.values()][0]!;
      if (!only.mod) cur = only;
    }
    return { currentNode: cur, breadcrumbs: crumbs };
  }, [treeRoot, drillPath]);

  const currentItems = useMemo(
    () => (viewMode === "treemap" ? toSqItems(currentNode, MAX_TREEMAP_TILES) : []),
    [viewMode, currentNode],
  );
  const sqRects = useMemo(
    () => (viewMode === "treemap" && !isCompact ? squarifyTreemap(currentItems, 0, 0, 100, 100) : []),
    [viewMode, isCompact, currentItems],
  );

  const maxDecls = Math.max(1, sortedModules[0]?.declarationCount ?? 1);
  const totalPages = Math.max(1, Math.ceil(sortedModules.length / PAGE_SIZE));
  const safePage = Math.min(page, totalPages);
  const pageItems = sortedModules.slice((safePage - 1) * PAGE_SIZE, safePage * PAGE_SIZE);

  if (modules.length === 0 && loading) {
    return <div className="vl-loading">正在加载项目 Lean 模块分布…</div>;
  }

  return (
    <div style={{ display: "flex", flexDirection: "column", gap: 14 }}>
      <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", justifyContent: "space-between", gap: 10 }}>
        <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 8, minWidth: 0 }}>
          <SlidingTabs<LayerFilter>
            variant="sm"
            className="lean-treemap-tabs"
            ariaLabel="按模块层级筛选"
            value={layerFilter}
            onChange={setLayerFilter}
            items={[
              { value: "all", label: `全部 (${layerCounts.all.toLocaleString()})` },
              { value: "specs", label: <><span className="vl-dot" style={{ background: layerColor("specs") }} />{`Specs (${layerCounts.specs.toLocaleString()})`}</> },
              { value: "impl", label: <><span className="vl-dot" style={{ background: layerColor("impl") }} />{`Impl (${layerCounts.impl.toLocaleString()})`}</> },
              { value: "targets", label: <><span className="vl-dot" style={{ background: layerColor("targets") }} />{`Targets (${layerCounts.targets.toLocaleString()})`}</> },
              ...(hasDocsLayer ? [{ value: "docs" as const, label: <><span className="vl-dot" style={{ background: layerColor("docs") }} />{`Docs (${layerCounts.docs.toLocaleString()})`}</> }] : []),
            ]}
          />
          {searchMatchedIds && (
            <span className="vl-badge tone-info mono" style={{ display: "inline-flex", alignItems: "center", gap: 6 }}>
              <span>检索 “{searchQuery.trim()}” · 匹配 {layerCounts.all.toLocaleString()} 模块</span>
              {onClearSearch && (
                <button
                  type="button"
                  className="icon-button"
                  style={{ width: 16, height: 16, minWidth: 16, minHeight: 16 }}
                  onClick={onClearSearch}
                  aria-label="清空模块检索"
                  title="清空检索"
                >
                  ×
                </button>
              )}
            </span>
          )}
        </div>
        <div style={{ display: "inline-flex", alignItems: "center", gap: 10, flexWrap: "wrap" }}>
          <SlidingTabs<TreemapDisplayMode>
            variant="sm"
            ariaLabel="模块分布展示方式"
            value={viewMode}
            onChange={setViewMode}
            items={[
              { value: "treemap", label: <><Grid2x2 size={12} /> {isCompact ? "占比分布" : "矩形树图"}</> },
              { value: "list", label: <><List size={12} /> 密度列表</> },
            ]}
          />
        </div>
      </div>

      {sortedModules.length === 0 ? (
        <div className="mission-empty-inline">没有匹配当前筛选条件的 Lean 模块。</div>
      ) : viewMode === "treemap" ? (
        <>
          <div className="lean-sq-crumb">
            <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 4, minWidth: 0 }}>
              {breadcrumbs.length > 0 && (
                <button
                  type="button"
                  className="vl-btn sm"
                  style={{ marginRight: 4 }}
                  onClick={() => setDrillPath(p => p.slice(0, -1))}
                >
                  <ArrowLeft size={12} /> 返回上级
                </button>
              )}
              <button
                type="button"
                className={`lean-sq-crumb-btn${breadcrumbs.length === 0 ? " active" : ""}`}
                onClick={() => setDrillPath([])}
              >
                {layerFilter === "all" ? "全部模块" : layerLabel(layerFilter).split(" ")[0]}
              </button>
              {breadcrumbs.map((c, idx) => (
                <Fragment key={c.key}>
                  <ChevronRight size={12} style={{ color: "var(--text-3)", flexShrink: 0 }} />
                  <button
                    type="button"
                    className={`lean-sq-crumb-btn mono${idx === breadcrumbs.length - 1 ? " active" : ""}`}
                    onClick={() => setDrillPath(p => p.slice(0, c.depth))}
                  >
                    {c.label}
                  </button>
                </Fragment>
              ))}
            </div>
            <span className="mono muted" style={{ fontSize: 11.5 }}>
              {hoveredTip
                ? hoveredTip
                : isCompact
                  ? `${currentNode.moduleCount.toLocaleString()}\u00A0模块 · ${currentNode.declCount.toLocaleString()}\u00A0声明 · 按声明占比`
                  : `${currentNode.moduleCount.toLocaleString()}\u00A0模块 · ${currentNode.declCount.toLocaleString()}\u00A0声明 · 面积按声明数占比（点击目录可下钻）`}
            </span>
          </div>

          {isCompact ? (
            <div className="lean-sq-mobile-list" role="region" aria-label="Lean 模块声明体量占比列表">
              {currentItems.map(item => {
                const pct = Math.max(0.1, (item.weight / Math.max(1, currentNode.weight)) * 100);
                const dotBg = item.layer === "more" ? "var(--text-3)" : layerColor(item.layer);
                return (
                  <button
                    key={item.key}
                    type="button"
                    className="lean-sq-mobile-row"
                    aria-label={`${item.label}，占 ${pct.toFixed(1)}%，${item.isFolder || item.isOverflow ? `${item.moduleCount} 个模块，` : ""}${item.declCount} 个声明`}
                    onClick={() => {
                      if (item.isOverflow) setViewMode("list");
                      else if (item.isFolder) setDrillPath(p => [...p, item.key]);
                      else if (item.mod) onOpenReader(item.mod.id);
                    }}
                  >
                    <div className="lean-sq-mobile-top">
                      <span style={{ display: "inline-flex", alignItems: "center", gap: 6, minWidth: 0 }}>
                        <span className="vl-dot" style={{ background: dotBg, flexShrink: 0 }} />
                        {item.isFolder && <Folder size={13} style={{ color: "var(--text-3)", flexShrink: 0 }} />}
                        <span className="lean-sq-title mono">{item.label}</span>
                      </span>
                      <span style={{ display: "inline-flex", alignItems: "center", gap: 4, flexShrink: 0 }}>
                        <span className="mono" style={{ fontSize: 12, fontWeight: 600 }}>{pct >= 10 ? pct.toFixed(1) : pct.toFixed(1)}%</span>
                        {(item.isFolder || item.isOverflow) && <ChevronRight size={14} style={{ color: "var(--text-3)" }} />}
                      </span>
                    </div>
                    <div className="lean-sq-mobile-bar" aria-hidden="true">
                      <span style={{ width: `${Math.max(2, Math.min(100, pct))}%`, background: dotBg }} />
                    </div>
                    <div className="lean-sq-mobile-meta mono">
                      <span>{item.isFolder || item.isOverflow ? `${item.moduleCount.toLocaleString()} 模块` : layerLabel(item.layer === "more" ? "impl" : item.layer).split(" ")[0]}</span>
                      <span>{item.declCount.toLocaleString()} 声明</span>
                    </div>
                  </button>
                );
              })}
            </div>
          ) : (
            <div className="lean-sq-stage" role="region" aria-label="Lean 模块声明体量矩形树图">
              {sqRects.map(({ item, x, y, w, h }) => {
                const canNest = Boolean(item.isFolder && item.node && item.node.children.size >= 2 && w >= 20 && h >= 28);
                if (canNest && item.node) {
                  const subItems = toNestedSubItems(item.node, MAX_NESTED_TILES);
                  const subRects = squarifyTreemap(subItems, 0, 0, 100, 100);
                  const hasSubFolders = subItems.some(s => s.isFolder);
                  return (
                    <div
                      key={item.key}
                      className="lean-sq-cell"
                      style={{ left: `${x.toFixed(3)}%`, top: `${y.toFixed(3)}%`, width: `${w.toFixed(3)}%`, height: `${h.toFixed(3)}%` }}
                    >
                      <div className={`lean-sq-group is-${item.layer}`}>
                        <button
                          type="button"
                          className="lean-sq-group-head"
                          aria-label={`进入目录 ${item.label}，${item.moduleCount} 个模块，${item.declCount} 个声明`}
                          title={`进入目录 ${item.label}/ · ${item.moduleCount.toLocaleString()} 模块 · ${item.declCount.toLocaleString()} 声明`}
                          onClick={() => setDrillPath(p => [...p, item.key])}
                        >
                          <span style={{ display: "inline-flex", alignItems: "center", gap: 5, minWidth: 0 }}>
                            <span className="vl-dot" style={{ background: item.layer === "more" ? "var(--text-3)" : layerColor(item.layer), flexShrink: 0 }} />
                            <Folder size={11} style={{ color: "var(--text-3)", flexShrink: 0 }} />
                            <span className="lean-sq-title mono">{item.label}</span>
                          </span>
                          <span className="lean-sq-meta mono" style={{ flexShrink: 0 }}>
                            {item.moduleCount.toLocaleString()} 模块 · {item.declCount.toLocaleString()} 声明
                          </span>
                        </button>
                        <div className="lean-sq-substage">
                          {subRects.map(sr => {
                            const sub = sr.item;
                            const effW = (w * sr.w) / 100;
                            const effH = (h * sr.h) / 100;
                            const showSubTitle = effW >= 3.2 && effH >= 4.2;
                            const showSubMeta = effW >= 7.2 && effH >= 7.5;
                            const isTight = effH < 9.5;
                            const subTip = sub.isOverflow
                              ? `${item.label} · ${sub.label}（${sub.declCount.toLocaleString()} 声明）· 点击查看全部`
                              : sub.isFolder
                                ? `${item.label}/${sub.label}/ · ${sub.moduleCount.toLocaleString()} 模块 · ${sub.declCount.toLocaleString()} 声明 · 点击下钻`
                                : `${sub.mod?.id || sub.label} · ${sub.declCount.toLocaleString()} 声明 · 点击打开源码`;
                            return (
                              <div
                                key={sub.key}
                                className="lean-sq-subcell"
                                style={{ left: `${sr.x.toFixed(3)}%`, top: `${sr.y.toFixed(3)}%`, width: `${sr.w.toFixed(3)}%`, height: `${sr.h.toFixed(3)}%` }}
                              >
                                <button
                                  type="button"
                                  className={`lean-sq-subtile is-${sub.layer}`}
                                  style={isTight ? { padding: "2px 6px", justifyContent: "center" } : undefined}
                                  aria-label={
                                    sub.isOverflow
                                      ? `${item.label} ${sub.label}，共 ${sub.declCount} 个声明`
                                      : sub.isFolder
                                        ? `进入子目录 ${item.label}/${sub.label}，${sub.moduleCount} 个模块，${sub.declCount} 个声明`
                                        : `打开模块 ${sub.mod?.id || sub.label}，${sub.declCount} 个声明`
                                  }
                                  title={subTip}
                                  onMouseEnter={() => setHoveredTip(subTip.replace(/ · 点击.*$/, ""))}
                                  onMouseLeave={() => setHoveredTip(null)}
                                  onClick={() => {
                                    if (sub.isOverflow) {
                                      if (hasSubFolders) setDrillPath(p => [...p, item.key]);
                                      else setViewMode("list");
                                    } else if (sub.isFolder) {
                                      setDrillPath(p => [...p, ...(sub.drillKeys || [item.key, sub.key])]);
                                    } else if (sub.mod) {
                                      onOpenReader(sub.mod.id);
                                    }
                                  }}
                                >
                                  {showSubTitle && (
                                    <span className="lean-sq-title mono" style={{ fontSize: effW < 6.5 ? 10 : isTight ? 10.5 : 11 }}>{sub.label}</span>
                                  )}
                                  {showSubMeta && (
                                    <span className="lean-sq-meta mono">
                                      {sub.isFolder && effW >= 13.5 && effH >= 7.5
                                        ? `${sub.moduleCount.toLocaleString()} 模块 · ${sub.declCount.toLocaleString()} 声明`
                                        : `${sub.declCount.toLocaleString()} 声明`}
                                    </span>
                                  )}
                                </button>
                              </div>
                            );
                          })}
                        </div>
                      </div>
                    </div>
                  );
                }

                const showMeta = w >= 11 && h >= 13;
                const showTitle = w >= 4.5 && h >= 6;
                const tip = item.isOverflow
                  ? `${item.label} · 共 ${item.declCount.toLocaleString()} 声明 · 点击切换密度列表查看全部`
                  : item.isFolder
                    ? `${item.label}/ · ${item.moduleCount.toLocaleString()} 模块 · ${item.declCount.toLocaleString()} 声明 · 点击下钻`
                    : `${item.mod?.id || item.label} · ${item.declCount.toLocaleString()} 声明 · 点击打开源码`;
                return (
                  <div
                    key={item.key}
                    className="lean-sq-cell"
                    style={{ left: `${x.toFixed(3)}%`, top: `${y.toFixed(3)}%`, width: `${w.toFixed(3)}%`, height: `${h.toFixed(3)}%` }}
                  >
                    <button
                      type="button"
                      className={`lean-sq-tile is-${item.layer}`}
                      aria-label={
                        item.isOverflow
                          ? `${item.label}，共 ${item.declCount} 个声明，切换密度列表`
                          : item.isFolder
                            ? `进入目录 ${item.label}，${item.moduleCount} 个模块，${item.declCount} 个声明`
                            : `打开模块 ${item.mod?.id || item.label}，${item.declCount} 个声明`
                      }
                      title={tip}
                      onMouseEnter={() => setHoveredTip(tip.replace(/ · 点击.*$/, ""))}
                      onMouseLeave={() => setHoveredTip(null)}
                      onClick={() => {
                        if (item.isOverflow) {
                          setViewMode("list");
                        } else if (item.isFolder) {
                          setDrillPath(p => [...p, item.key]);
                        } else if (item.mod) {
                          onOpenReader(item.mod.id);
                        }
                      }}
                    >
                      {showTitle ? (
                        <>
                          <div className="lean-sq-head">
                            <span
                              className="vl-dot"
                              style={{ background: item.layer === "more" ? "var(--text-3)" : layerColor(item.layer), flexShrink: 0 }}
                            />
                            {item.isFolder && w >= 12 && <Folder size={11} style={{ color: "var(--text-3)", flexShrink: 0 }} />}
                            <span className="lean-sq-title mono">{item.label}</span>
                          </div>
                          {showMeta && (
                            <span className="lean-sq-meta mono">
                              {item.isOverflow
                                ? `${item.declCount.toLocaleString()} 声明 · 切至列表 →`
                                : item.isFolder
                                  ? `${item.moduleCount.toLocaleString()} 模块 · ${item.declCount.toLocaleString()} 声明`
                                  : item.parentLabel
                                    ? `${item.parentLabel} · ${item.declCount.toLocaleString()} 声明`
                                    : `${item.declCount.toLocaleString()} 声明`}
                            </span>
                          )}
                        </>
                      ) : (
                        <span
                          className="vl-dot"
                          style={{ background: item.layer === "more" ? "var(--text-3)" : layerColor(item.layer), margin: "auto" }}
                        />
                      )}
                    </button>
                  </div>
                );
              })}
            </div>
          )}
        </>
      ) : (
        <>
          <div style={{ display: "flex", justifyContent: "flex-end" }}>
            <span className="mono muted" style={{ fontSize: 12 }}>
              按声明密度降序 · 最高 {maxDecls.toLocaleString()} 声明/模块
            </span>
          </div>
          <div className="lean-treemap-grid">
            {pageItems.map(mod => {
              const layer = classifyModuleLayer(mod);
              const ratio = Math.max(0.06, Math.min(1, mod.declarationCount / maxDecls));
              const cleanId = mod.id.replace(/^src\./, "");
              const parts = cleanId.split(".");
              const shortName = parts[parts.length - 1] || cleanId;
              const parentParts = parts.slice(0, -1);
              const displayTitle =
                GENERIC_MODULE_LEAVES.has(shortName) && parentParts.length > 0
                  ? `${parentParts[parentParts.length - 1]}.${shortName}`
                  : shortName;
              const subNsParts =
                parentParts.length >= 2 && /^(Specs|Impl|Targets)$/.test(parentParts[1]!)
                  ? parentParts.slice(2)
                  : parentParts.length >= 1 && /^(Specs|Impl|Targets)$/.test(parentParts[0]!)
                    ? parentParts.slice(1)
                    : parentParts;
              const subNs = subNsParts.join(".") || parentParts.join(".") || cleanId;
              return (
                <button
                  key={mod.id}
                  type="button"
                  className="lean-treemap-tile"
                  title={`${mod.id} · ${mod.path}`}
                  onClick={() => onOpenReader(mod.id)}
                >
                  <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 8 }}>
                    <span style={{ display: "inline-flex", alignItems: "center", gap: 6, minWidth: 0 }}>
                      <span className="vl-dot" style={{ background: layerColor(layer) }} />
                      <span className="mono" style={{ fontSize: 11, color: "var(--text-3)" }}>{layerLabel(layer).split(" ")[0]}</span>
                    </span>
                    <span className="mono" style={{ fontSize: 11.5, color: "var(--text-2)", whiteSpace: "nowrap" }}>
                      {mod.declarationCount.toLocaleString()} 声明
                    </span>
                  </div>
                  <code style={{ fontSize: 12.5, fontWeight: 600, overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" }}>{displayTitle}</code>
                  <span
                    className="mono"
                    title={subNs}
                    style={{ fontSize: 11, color: "var(--text-3)", overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" }}
                  >
                    {middleTruncate(subNs, 36)}
                  </span>
                  <div className="lean-heat-bar" aria-hidden="true">
                    <span style={{ width: `${Math.round(ratio * 100)}%`, background: layerColor(layer), opacity: 0.35 + ratio * 0.65 }} />
                  </div>
                  <div style={{ display: "flex", flexWrap: "wrap", gap: 5, minWidth: 0, width: "100%" }}>
                    {mod.taskIds.slice(0, 2).map(tid => (
                      <span key={tid} className="vl-badge" style={{ maxWidth: "100%", overflow: "hidden", textOverflow: "ellipsis" }} title={tid}>{tid}</span>
                    ))}
                    {mod.taskIds.length > 2 && (
                      <span className="vl-badge tone-muted" title={mod.taskIds.slice(2).join(", ")}>
                        +{mod.taskIds.length - 2}
                      </span>
                    )}
                  </div>
                </button>
              );
            })}
          </div>

          {sortedModules.length > PAGE_SIZE && (
            <PaginationBar
              page={safePage}
              totalPages={totalPages}
              total={sortedModules.length}
              unit="个模块"
              onPageChange={setPage}
            />
          )}
        </>
      )}
    </div>
  );
}
