import { memo, useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, type RefObject } from 'react';
// D3 registers transition/interrupt on selection.prototype. Keep this explicit
// side-effect import so Bun preserves the methods used by ReactFlow's viewport.
import 'd3-transition';
import {
  Background,
  BackgroundVariant,
  ControlButton,
  Controls,
  getNodesBounds,
  getViewportForBounds,
  Handle,
  MarkerType,
  MiniMap,
  Position,
  ReactFlow,
  ReactFlowProvider,
  useReactFlow,
  useStoreApi,
  type Edge,
  type Node,
  type NodeProps,
} from '@xyflow/react';
import { computeLayout, fallbackCoordinates, GEOMETRY, layoutCache, topology as graphTopology } from './graph-layout';
import '@xyflow/react/dist/style.css';
import './graph.css';

export type GraphStatus =
  | 'completed'
  | 'active'
  | 'ready'
  | 'blocked'
  | 'planned'
  | 'partial'
  | 'design'
  | 'error'
  | 'pending_approval'
  | 'needs_human_review'
  | 'rolled_back'
  | 'archived';

export interface GraphItem {
  id: string;
  title: string;
  status: GraphStatus;
  kind?: string;
  group?: string;
  subtitle?: string;
  searchText?: string;
  /** Membership in the current proof campaign, independent of task status. */
  campaign?: boolean;
  campaignLabel?: string;
}

export interface GraphLink {
  source: string;
  target: string;
  kind?: string;
}

export interface GraphViewProps {
  nodes: GraphItem[];
  edges: GraphLink[];
  selectedId?: string;
  onSelect: (id: string) => void;
  query?: string;
  statusFilter?: string;
  /** Changes only when switching graph modes, never for a live status update. */
  graphKey?: string;
  loading?: boolean;
}

type DiagramData = GraphItem & Record<string, unknown> & {
  dimmed: boolean;
  match: boolean;
  focused: boolean;
  related: boolean;
};
type DiagramNode = Node<DiagramData, 'formalization'>;

const WIDTH = GEOMETRY.width;
const HEIGHT = GEOMETRY.height;
const FIT_OPTIONS = { padding: 0.14, minZoom: 0.04, maxZoom: 1.1 };
const STATUS: Record<GraphStatus, { label: string; color: string }> = {
  completed: { label: '已完成', color: '#62dca1' },
  active: { label: '已领取', color: '#efbd63' },
  ready: { label: '依赖就绪', color: '#8cabdf' },
  blocked: { label: '待依赖', color: '#728395' },
  planned: { label: '规划中', color: '#637789' },
  partial: { label: '部分完成', color: 'rgba(93, 43, 144, 0.62)' },
  design: { label: '已设计', color: '#63c6c9' },
  error: { label: '需处理', color: '#ee7b87' },
  pending_approval: { label: '待审批', color: '#f3b758' },
  needs_human_review: { label: '需人工复核', color: '#ee7b87' },
  rolled_back: { label: '已回退', color: '#8a6c7a' },
  archived: { label: '已归档', color: '#566471' },
};

const FormalizationNode = memo(function FormalizationNode({ data }: NodeProps<DiagramNode>) {
  const classes = [
    'formalization-node',
    `status-${data.status}`,
    data.dimmed && 'is-dimmed',
    data.match && 'is-match',
    data.focused && 'is-focused',
    data.related && 'is-related',
    data.campaign && 'is-campaign',
  ].filter(Boolean).join(' ');

  return (
    <div className={classes} title={`${data.id} · ${data.title}\n${STATUS[data.status].label}${data.subtitle ? ` · ${data.subtitle}` : ''}`}>
      <Handle type="target" position={Position.Left} isConnectable={false} />
      <div className="formalization-node-heading">
        <span className="formalization-node-led" aria-hidden="true" />
        <span className="formalization-node-id">{data.id.replace(/^phase:/, '')}</span>
        <span className="formalization-node-status">{STATUS[data.status].label}</span>
      </div>
      <div className="formalization-node-title">{data.title}</div>
      <div className="formalization-node-subtitle">{data.campaign && <span className="formalization-campaign-badge">{data.campaignLabel || '攻坚'}</span>}<span>{data.subtitle || data.group || data.kind || '\u00a0'}</span></div>
      <Handle type="source" position={Position.Right} isConnectable={false} />
    </div>
  );
});

const nodeTypes = { formalization: FormalizationNode };

function ViewportTools({ containerRef, mode, count }: { containerRef: RefObject<HTMLDivElement | null>; mode: string; count: number }) {
  const { getNodes, setViewport, zoomIn, zoomOut, viewportInitialized } = useReactFlow<DiagramNode>();
  const store = useStoreApi<DiagramNode>();
  const [size, setSize] = useState({ width: 0, height: 0 });
  const fittedKey = useRef<string | null>(null);

  // Panel changes resize the real canvas without always updating ReactFlow's
  // cached dimensions. Measure the element used for rendering, then keep the
  // store in sync so minimap and zoom controls use the same center as fitting.
  const syncSize = useCallback(() => {
    const element = containerRef.current;
    const next = { width: element?.clientWidth || 0, height: element?.clientHeight || 0 };
    if (next.width > 0 && next.height > 0) {
      const state = store.getState();
      if (state.width !== next.width || state.height !== next.height) store.setState(next);
      setSize((previous) => previous.width === next.width && previous.height === next.height ? previous : next);
    }
    return next;
  }, [containerRef, store]);

  // Child layout effects can run before the parent's canvas ref is attached.
  // Sync opportunistically on each commit; attach the observer in the passive
  // effect, after all DOM refs exist, rather than permanently skipping startup.
  useLayoutEffect(() => { syncSize(); });
  useEffect(() => {
    let cancelled = false;
    let frame = 0;
    let observer: ResizeObserver | null = null;
    const attach = () => {
      if (cancelled) return;
      const element = containerRef.current;
      if (!element) {
        frame = window.requestAnimationFrame(attach);
        return;
      }
      syncSize();
      observer = typeof ResizeObserver === 'undefined' ? null : new ResizeObserver(() => syncSize());
      observer?.observe(element);
      frame = window.requestAnimationFrame(() => syncSize());
    };
    attach();
    window.addEventListener('resize', syncSize);
    return () => {
      cancelled = true;
      observer?.disconnect();
      window.cancelAnimationFrame(frame);
      window.removeEventListener('resize', syncSize);
    };
  }, [containerRef, syncSize]);

  const fitCanvas = useCallback(async (duration = 220) => {
    const measured = syncSize();
    const nodes = getNodes().filter((node) => !node.hidden);
    if (!measured.width || !measured.height || !nodes.length) return false;
    const bounds = getNodesBounds(nodes);
    const viewport = getViewportForBounds(bounds, measured.width, measured.height, FIT_OPTIONS.minZoom, FIT_OPTIONS.maxZoom, FIT_OPTIONS.padding);
    // Set the computed viewport directly; this avoids a queued fit being
    // calculated later against dimensions from before the reading panel opened.
    return setViewport(viewport, { duration });
  }, [syncSize, getNodes, setViewport]);

  const fitKey = `${mode}:${size.width}x${size.height}`;
  useEffect(() => {
    if (!viewportInitialized || !size.width || !size.height || !count || fittedKey.current === fitKey) return;
    let cancelled = false;
    let timer = 0;
    let attempts = 0;
    const fitWhenReady = async () => {
      if (cancelled) return;
      attempts += 1;
      const fitted = await fitCanvas(fittedKey.current === null ? 0 : 180);
      if (cancelled) return;
      if (fitted) fittedKey.current = fitKey;
      else if (attempts < 8) timer = window.setTimeout(() => void fitWhenReady(), 100);
    };
    const frame = window.requestAnimationFrame(() => void fitWhenReady());
    return () => {
      cancelled = true;
      window.cancelAnimationFrame(frame);
      window.clearTimeout(timer);
    };
  }, [viewportInitialized, size.width, size.height, count, fitKey, fitCanvas]);

  return (
    <Controls position="bottom-left" showZoom={false} showFitView={false} showInteractive={false}>
      <ControlButton title="放大" aria-label="放大依赖图" onClick={() => { syncSize(); void zoomIn({ duration: 180 }); }}>
        <svg viewBox="0 0 20 20" aria-hidden="true"><path d="M10 4v12M4 10h12" /></svg>
      </ControlButton>
      <ControlButton title="缩小" aria-label="缩小依赖图" onClick={() => { syncSize(); void zoomOut({ duration: 180 }); }}>
        <svg viewBox="0 0 20 20" aria-hidden="true"><path d="M4 10h12" /></svg>
      </ControlButton>
      <ControlButton title="适应全部节点" aria-label="适应全部节点" onClick={() => void fitCanvas(220)}>
        <svg viewBox="0 0 20 20" aria-hidden="true"><path d="M7 3H3v4m10-4h4v4M3 13v4h4m10-4v4h-4" /></svg>
      </ControlButton>
    </Controls>
  );
}

function GraphCanvas({ nodes: items, edges: links, selectedId, onSelect, query = '', statusFilter = 'all', graphKey = 'default', loading = false }: GraphViewProps) {
  const containerRef = useRef<HTMLDivElement>(null);
  const visibleItems = useMemo(
    () => items.filter((item) => !statusFilter || statusFilter === 'all' || item.status === statusFilter),
    [items, statusFilter],
  );
  const ids = useMemo(() => new Set(visibleItems.map((item) => item.id)), [visibleItems]);
  const visibleLinks = useMemo(() => {
    const seen = new Set<string>();
    return links.filter((link) => {
      const key = JSON.stringify([link.source, link.target, link.kind || '']);
      if (!ids.has(link.source) || !ids.has(link.target) || seen.has(key)) return false;
      seen.add(key);
      return true;
    });
  }, [links, ids]);

  // Layout depends on topology, not progress. A status-only update leaves nodes in place.
  const shape = graphTopology(ids, visibleLinks);
  const initial = useMemo(() => ({ key: shape.key, cached: layoutCache().get(shape), fallback: fallbackCoordinates(shape) }), [shape.key]);
  const [laidOut, setLaidOut] = useState<{ key: string; coordinates: ReturnType<typeof fallbackCoordinates>; failed?: boolean }>();
  const settled = laidOut?.key === shape.key;
  const coordinates = settled ? laidOut.coordinates : initial.cached || initial.fallback;
  const arranging = !initial.cached && !settled && visibleItems.length > 0;
  const positions = useMemo(() => new Map(coordinates.map(([id, x, y]) => [id, { x, y }])), [coordinates]);
  useEffect(() => {
    if (initial.cached || !shape.ids.length) return;
    const controller = new AbortController();
    void computeLayout(shape, controller.signal).then(result => {
      if (!controller.signal.aborted) setLaidOut({ key: shape.key, coordinates: result });
    }).catch(() => {
      if (!controller.signal.aborted) setLaidOut({ key: shape.key, coordinates: initial.fallback, failed: true });
    });
    return () => controller.abort();
  }, [shape.key, initial]);
  const needle = query.trim().toLocaleLowerCase();
  const matches = useMemo(() => new Set(visibleItems.filter((item) => needle && [item.id, item.title, item.subtitle, item.group, item.searchText].filter(Boolean).join(' ').toLocaleLowerCase().includes(needle)).map((item) => item.id)), [visibleItems, needle]);
  const selectedExists = !!selectedId && ids.has(selectedId);
  const neighbors = useMemo(() => {
    const result = new Set<string>();
    if (!selectedId || !ids.has(selectedId)) return result;
    result.add(selectedId);
    for (const link of visibleLinks) {
      if (link.source === selectedId) result.add(link.target);
      if (link.target === selectedId) result.add(link.source);
    }
    return result;
  }, [visibleLinks, selectedId, ids]);

  const diagramNodes = useMemo<DiagramNode[]>(() => visibleItems.map((item) => {
    const focused = item.id === selectedId;
    return {
      id: item.id,
      type: 'formalization',
      position: positions.get(item.id) || { x: 0, y: 0 },
      width: WIDTH,
      height: HEIGHT,
      style: { width: WIDTH, height: HEIGHT },
      selected: focused,
      draggable: false,
      connectable: false,
      ariaLabel: `${item.id}，${item.title}，${STATUS[item.status].label}`,
      data: {
        ...item,
        focused,
        related: selectedExists && !focused && neighbors.has(item.id),
        match: !!needle && matches.has(item.id),
        dimmed: !focused && ((selectedExists && !neighbors.has(item.id)) || (!!needle && !matches.has(item.id))),
      },
    };
  }), [visibleItems, positions, selectedId, selectedExists, neighbors, matches, needle]);

  const diagramEdges = useMemo<Edge[]>(() => {
    const byId = new Map(diagramNodes.map((node) => [node.id, node]));
    return visibleLinks.map((link, index) => {
      const source = byId.get(link.source)!;
      const target = byId.get(link.target)!;
      const highlighted = selectedExists && (link.source === selectedId || link.target === selectedId);
      const completed = source.data.status === 'completed' && target.data.status === 'completed';
      const campaign = source.data.campaign && target.data.campaign;
      const color = highlighted ? '#9cddd2' : campaign ? '#c9a966' : completed ? '#4ca980' : '#526b80';
      const dimmed = source.data.dimmed || target.data.dimmed;
      return {
        id: `dependency:${link.source}:${link.target}:${index}`,
        source: link.source,
        target: link.target,
        type: 'smoothstep',
        selectable: false,
        animated: highlighted && (source.data.status === 'active' || target.data.status === 'active'),
        markerEnd: { type: MarkerType.ArrowClosed, color, width: 15, height: 15 },
        style: { stroke: color, strokeWidth: highlighted ? 2 : campaign ? 1.65 : 1.35, opacity: dimmed ? 0.13 : highlighted ? 0.95 : campaign ? 0.78 : 0.62 },
        data: { kind: link.kind },
      };
    });
  }, [visibleLinks, diagramNodes, selectedId, selectedExists]);

  if (!visibleItems.length) {
    return (
      <div ref={containerRef} className="formalization-graph graph-empty" aria-busy={loading} role="status">
        {loading ? <span className="graph-loading-indicator" aria-hidden="true" /> : <span className="graph-empty-symbol" aria-hidden="true">◇</span>}
        <strong>{loading ? '正在读取形式化进度' : '暂无可显示节点'}</strong>
        <span>{loading ? '依赖图将在数据就绪后自动点亮。' : statusFilter !== 'all' ? '此状态下暂无节点，可切换筛选查看完整框架。' : '任务与模块登记后将在这里显示。'}</span>
      </div>
    );
  }

  return (
    <div ref={containerRef} className="formalization-graph" aria-label="形式化依赖图" aria-busy={loading}>
      <ReactFlow<DiagramNode>
        nodes={diagramNodes}
        edges={diagramEdges}
        nodeTypes={nodeTypes}
        onNodeClick={(_, node) => onSelect(node.id)}
        onNodeDoubleClick={(_, node) => onSelect(node.id)}
        nodesDraggable={false}
        nodesConnectable={false}
        edgesFocusable={false}
        selectionOnDrag={false}
        zoomOnDoubleClick={false}
        minZoom={FIT_OPTIONS.minZoom}
        maxZoom={2.2}
        colorMode="dark"
        onlyRenderVisibleElements
      >
        <Background variant={BackgroundVariant.Dots} color="#2b4153" gap={20} size={1} />
        <ViewportTools containerRef={containerRef} mode={`${graphKey}:${statusFilter}:${shape.key}:${arranging ? 'arranging' : 'settled'}`} count={visibleItems.length} />
        <MiniMap
          position="bottom-right"
          nodeColor={(node) => STATUS[(node.data as DiagramData).status]?.color || '#637789'}
          nodeStrokeColor={(node) => (node.data as DiagramData).status === 'partial' ? '#b779ff' : '#0f1a25'}
          nodeStrokeWidth={2}
          nodeBorderRadius={4}
          maskColor="rgba(9, 16, 24, 0.7)"
          bgColor="#152432"
          pannable
          zoomable
          ariaLabel="依赖图缩略图，可拖动定位"
        />
      </ReactFlow>
      {needle && <div className="graph-search-summary" role="status">匹配 {matches.size} 个节点 · 保留完整依赖位置</div>}
      <div className="graph-interaction-hint" role="status">{arranging ? '正在后台整理依赖位置 · 可继续操作' : settled && laidOut.failed ? '已使用简洁依赖布局 · 拖动平移 · 滚轮缩放' : '拖动平移 · 滚轮缩放 · 点击节点查看证明'}</div>
    </div>
  );
}

export function GraphView(props: GraphViewProps) {
  return <ReactFlowProvider><GraphCanvas {...props} /></ReactFlowProvider>;
}
