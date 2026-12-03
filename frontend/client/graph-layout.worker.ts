import dagre from '@dagrejs/dagre';
import type { Coordinates, LayoutReply, Topology } from './graph-layout';

// A dynamic import gives this module its own hashed production chunk. Its URL
// works both as an ordinary ES module and as a same-origin module worker.
export function createLayoutWorker() { return new Worker(import.meta.url, { type: 'module' }); }
export const workerModuleUrl = import.meta.url;

export function calculateCoordinates(input: Topology): Coordinates {
  const geometry = input.geometry;
  const graph = new dagre.graphlib.Graph({ multigraph: true });
  graph.setGraph({ ...geometry });
  graph.setDefaultEdgeLabel(() => ({}));
  for (const id of input.ids) graph.setNode(id, { width: geometry.width, height: geometry.height });
  input.edges.forEach(([source, target], index) => graph.setEdge(source, target, {}, String(index)));
  dagre.layout(graph);
  return input.ids.map(id => { const point = graph.node(id); return [id, point.x - geometry.width / 2, point.y - geometry.height / 2]; });
}

if (typeof document === 'undefined' && typeof self !== 'undefined' && typeof self.postMessage === 'function') {
  const endpoint = self as unknown as { onmessage: ((event: MessageEvent<Topology>) => void) | null; postMessage(value: LayoutReply): void };
  endpoint.onmessage = event => {
    try { endpoint.postMessage({ key: event.data.key, positions: calculateCoordinates(event.data) }); }
    catch (error) { endpoint.postMessage({ key: event.data.key, error: String(error) }); }
  };
}
