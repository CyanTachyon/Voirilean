import dagre from '@dagrejs/dagre';

export const GEOMETRY = { width: 202, height: 88, rankdir: 'LR', ranksep: 76, nodesep: 26, marginx: 24, marginy: 24 } as const;

export function computeGraphLayout(
  ids: Iterable<string>,
  links: Iterable<{ source: string; target: string }>,
): Map<string, { x: number; y: number }> {
  const nodes = [...new Set(ids)].sort();
  const known = new Set(nodes);
  const g = new dagre.graphlib.Graph({ multigraph: true });
  g.setGraph({ ...GEOMETRY });
  g.setDefaultEdgeLabel(() => ({}));
  for (const id of nodes) g.setNode(id, { width: GEOMETRY.width, height: GEOMETRY.height });
  let idx = 0;
  for (const { source, target } of links) {
    if (known.has(source) && known.has(target)) g.setEdge(source, target, {}, String(idx++));
  }
  dagre.layout(g);
  const positions = new Map<string, { x: number; y: number }>();
  for (const id of nodes) {
    const pt = g.node(id);
    if (pt) positions.set(id, { x: pt.x - GEOMETRY.width / 2, y: pt.y - GEOMETRY.height / 2 });
  }
  return positions;
}
