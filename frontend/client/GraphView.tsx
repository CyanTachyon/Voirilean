import { memo, useEffect, useMemo } from 'react';
import 'd3-transition';
import {
  Background,
  BackgroundVariant,
  Controls,
  Handle,
  MarkerType,
  MiniMap,
  Position,
  ReactFlow,
  ReactFlowProvider,
  useReactFlow,
  type Edge,
  type Node,
  type NodeProps,
} from '@xyflow/react';
import { computeGraphLayout, GEOMETRY } from './graph-layout';
import { CARD_STATUS_META } from './domain';
import type { NodeStatus } from './schema';
import '@xyflow/react/dist/style.css';
import './graph.css';

export interface GraphItem {
  id: string;
  title: string;
  status: NodeStatus;
  kind?: string;
  group?: string;
  subtitle?: string;
  searchText?: string;
}

export interface GraphLink {
  source: string;
  target: string;
}

interface GraphViewProps {
  nodes: GraphItem[];
  edges: GraphLink[];
  selectedId?: string;
  onSelect: (id: string) => void;
  onClearSelection?: () => void;
  query?: string;
  extraMatchIds?: ReadonlySet<string>;
  statusFilter?: string;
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

const FIT_OPTIONS = { padding: 0.14, minZoom: 0.04, maxZoom: 1.1 };

const FormalizationNode = memo(function FormalizationNode({ data }: NodeProps<DiagramNode>) {
  const statusLabel = CARD_STATUS_META[data.status]?.graphLabel || data.status;
  const classes = [
    'formalization-node',
    `status-${data.status}`,
    data.dimmed && 'is-dimmed',
    data.match && 'is-match',
    data.focused && 'is-focused',
    data.related && 'is-related',
  ].filter(Boolean).join(' ');

  return (
    <div className={classes} title={`${data.id} · ${data.title}\n${statusLabel}${data.subtitle ? ` · ${data.subtitle}` : ''}`}>
      <Handle type="target" position={Position.Left} isConnectable={false} />
      <div className="formalization-node-heading">
        <span className="formalization-node-led" aria-hidden="true" />
        <span className="formalization-node-id">{data.id}</span>
        <span className="formalization-node-status">{statusLabel}</span>
      </div>
      <div className="formalization-node-title">{data.title}</div>
      <div className="formalization-node-subtitle"><span>{data.subtitle || data.group || data.kind || '\u00a0'}</span></div>
      <Handle type="source" position={Position.Right} isConnectable={false} />
    </div>
  );
});

const nodeTypes = { formalization: FormalizationNode };

function FitOnTopologyChange({ fitKey, count }: { fitKey: string; count: number }) {
  const { fitView } = useReactFlow<DiagramNode>();
  useEffect(() => {
    if (!count) return;
    const frame = window.requestAnimationFrame(() => void fitView({ ...FIT_OPTIONS, duration: 180 }));
    return () => window.cancelAnimationFrame(frame);
  }, [fitKey, count, fitView]);
  return null;
}

function GraphCanvas({ nodes: items, edges: links, selectedId, onSelect, onClearSelection, query = '', extraMatchIds, statusFilter = 'all', graphKey = 'default', loading = false }: GraphViewProps) {
  const visibleItems = useMemo(
    () => items.filter((item) => !statusFilter || statusFilter === 'all' || item.status === statusFilter),
    [items, statusFilter],
  );
  const ids = useMemo(() => new Set(visibleItems.map((item) => item.id)), [visibleItems]);
  const visibleLinks = useMemo(() => {
    const seen = new Set<string>();
    return links.filter((link) => {
      const key = `${link.source}\0${link.target}`;
      if (!ids.has(link.source) || !ids.has(link.target) || seen.has(key)) return false;
      seen.add(key);
      return true;
    });
  }, [links, ids]);

  const topologyKey = useMemo(
    () => `${graphKey}:${statusFilter}:${[...ids].sort().join(',')}|${visibleLinks.map((l) => `${l.source}->${l.target}`).sort().join(',')}`,
    [graphKey, statusFilter, ids, visibleLinks],
  );
  const positions = useMemo(() => computeGraphLayout(ids, visibleLinks), [topologyKey]);

  const needle = query.trim().toLocaleLowerCase();
  const matches = useMemo(
    () => new Set(
      visibleItems
        .filter((item) => needle && (
          extraMatchIds?.has(item.id) ||
          [item.id, item.title, item.subtitle, item.group, item.searchText].filter(Boolean).join(' ').toLocaleLowerCase().includes(needle)
        ))
        .map((item) => item.id),
    ),
    [visibleItems, needle, extraMatchIds],
  );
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
      width: GEOMETRY.width,
      height: GEOMETRY.height,
      style: { width: GEOMETRY.width, height: GEOMETRY.height },
      selected: focused,
      draggable: false,
      connectable: false,
      ariaLabel: `${item.id}，${item.title}，${CARD_STATUS_META[item.status]?.graphLabel || item.status}`,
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
      const color = highlighted ? '#9cddd2' : completed ? '#4ca980' : '#526b80';
      const dimmed = source.data.dimmed || target.data.dimmed;
      return {
        id: `dependency:${link.source}:${link.target}:${index}`,
        source: link.source,
        target: link.target,
        type: 'smoothstep',
        selectable: false,
        animated: highlighted && (source.data.status === 'active' || target.data.status === 'active'),
        markerEnd: { type: MarkerType.ArrowClosed, color, width: 15, height: 15 },
        style: { stroke: color, strokeWidth: highlighted ? 2 : 1.35, opacity: dimmed ? 0.13 : highlighted ? 0.95 : 0.62 },
      };
    });
  }, [visibleLinks, diagramNodes, selectedId, selectedExists]);

  if (!visibleItems.length) {
    return (
      <div className="formalization-graph graph-empty" aria-busy={loading} role="status">
        {loading ? <span className="graph-loading-indicator" aria-hidden="true" /> : <span className="graph-empty-symbol" aria-hidden="true">◇</span>}
        <strong>{loading ? '正在读取形式化进度' : '暂无可显示节点'}</strong>
        <span>{loading ? '依赖图将在数据就绪后自动点亮。' : statusFilter !== 'all' ? '此状态下暂无节点，可切换筛选查看完整框架。' : '任务与模块登记后将在这里显示。'}</span>
      </div>
    );
  }

  return (
    <div className="formalization-graph" aria-label="形式化依赖图" aria-busy={loading}>
      <ReactFlow<DiagramNode>
        nodes={diagramNodes}
        edges={diagramEdges}
        nodeTypes={nodeTypes}
        onNodeClick={(_, node) => onSelect(node.id)}
        onNodeDoubleClick={(_, node) => onSelect(node.id)}
        onPaneClick={() => onClearSelection?.()}
        nodesDraggable={false}
        nodesConnectable={false}
        edgesFocusable={false}
        selectionOnDrag={false}
        zoomOnDoubleClick={false}
        fitView
        fitViewOptions={FIT_OPTIONS}
        minZoom={FIT_OPTIONS.minZoom}
        maxZoom={2.2}
        colorMode="dark"
        onlyRenderVisibleElements
      >
        <Background variant={BackgroundVariant.Dots} color="#2b4153" gap={20} size={1} />
        <Controls position="bottom-left" showInteractive={false} fitViewOptions={FIT_OPTIONS} />
        <FitOnTopologyChange fitKey={topologyKey} count={visibleItems.length} />
        <MiniMap
          position="bottom-right"
          nodeColor={(node) => CARD_STATUS_META[(node.data as DiagramData).status]?.color || '#637789'}
          nodeStrokeColor="#0f1a25"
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
      <div className="graph-interaction-hint" role="status">拖动平移 · 滚轮缩放 · 点击节点查看详情 · 点击空白收起</div>
    </div>
  );
}

export function GraphView(props: GraphViewProps) {
  return <ReactFlowProvider><GraphCanvas {...props} /></ReactFlowProvider>;
}
