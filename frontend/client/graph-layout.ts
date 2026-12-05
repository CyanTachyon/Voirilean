/** Coordinates are derived presentation data; progress and task authority stay in the snapshot. */
export const GEOMETRY = { width: 202, height: 88, rankdir: 'LR', ranksep: 76, nodesep: 26, marginx: 24, marginy: 24 } as const;
export const LAYOUT_VERSION = 'dagre-3.1.1-worker-1';
const STORAGE_KEY = 'voirilean.graph-layout.v1';
const MAX_ENTRIES = 6;
const MAX_CHARACTERS = 1_000_000;
export type Point = { x: number; y: number };
export type Coordinates = [string, number, number][];
export interface Topology { key: string; ids: string[]; edges: [string, string][]; geometry: typeof GEOMETRY }
export interface LayoutReply { key: string; positions?: Coordinates; error?: string }
export interface CacheStorage { getItem(key: string): string | null; setItem(key: string, value: string): void }

export function topology(ids: Iterable<string>, links: Iterable<{ source: string; target: string }>): Topology {
  const nodes = [...new Set(ids)].sort(), known = new Set(nodes);
  const unique = new Map<string, [string, string]>();
  for (const { source, target } of links) if (known.has(source) && known.has(target)) {
    const edge: [string, string] = [source, target];
    unique.set(JSON.stringify(edge), edge);
  }
  const edges = [...unique.values()].sort((a, b) => a[0].localeCompare(b[0]) || a[1].localeCompare(b[1]));
  // Keep the complete canonical topology, rather than accepting a hash collision.
  return { ids: nodes, edges, geometry: GEOMETRY, key: JSON.stringify([LAYOUT_VERSION, GEOMETRY, nodes, edges]) };
}

export function validCoordinates(value: unknown, graph: Topology): value is Coordinates {
  if (!Array.isArray(value) || value.length !== graph.ids.length) return false;
  const unseen = new Set(graph.ids);
  for (const point of value) {
    if (!Array.isArray(point) || point.length !== 3 || !unseen.delete(point[0]) ||
      typeof point[1] !== 'number' || !Number.isFinite(point[1]) || Math.abs(point[1]) > 1e9 ||
      typeof point[2] !== 'number' || !Number.isFinite(point[2]) || Math.abs(point[2]) > 1e9) return false;
  }
  return unseen.size === 0;
}

/** Small LRU; unavailable/quota-limited storage never prevents drawing a graph. */
export class LayoutCache {
  private entries = new Map<string, Coordinates>();
  private loaded = false;
  constructor(private storage?: CacheStorage) {}
  private load() {
    if (this.loaded) return;
    this.loaded = true;
    try {
      const raw = this.storage?.getItem(STORAGE_KEY);
      if (!raw || raw.length > MAX_CHARACTERS) return;
      const saved = JSON.parse(raw);
      if (saved.version !== LAYOUT_VERSION || !Array.isArray(saved.entries) || saved.entries.length > MAX_ENTRIES) return;
      for (const entry of saved.entries) {
        if (Array.isArray(entry) && typeof entry[0] === 'string' && Array.isArray(entry[1])) this.entries.set(entry[0], entry[1]);
      }
    } catch { /* Treat corrupt or denied persistent storage as a cold cache. */ }
  }
  get(graph: Topology): Coordinates | undefined {
    this.load();
    const value = this.entries.get(graph.key);
    if (!value) return;
    this.entries.delete(graph.key);
    if (!validCoordinates(value, graph)) return;
    this.entries.set(graph.key, value);
    return value;
  }
  put(graph: Topology, value: Coordinates) {
    this.load();
    if (!validCoordinates(value, graph)) return;
    this.entries.delete(graph.key);
    this.entries.set(graph.key, value);
    while (this.entries.size > MAX_ENTRIES) this.entries.delete(this.entries.keys().next().value!);
    let saved = JSON.stringify({ version: LAYOUT_VERSION, entries: [...this.entries] });
    while (saved.length > MAX_CHARACTERS && this.entries.size) {
      this.entries.delete(this.entries.keys().next().value!);
      saved = JSON.stringify({ version: LAYOUT_VERSION, entries: [...this.entries] });
    }
    try { this.storage?.setItem(STORAGE_KEY, saved); } catch { /* Memory cache remains usable. */ }
  }
}

let sharedCache: LayoutCache | undefined;
export function layoutCache() {
  if (!sharedCache) {
    let storage: CacheStorage | undefined;
    try { if (typeof window !== 'undefined') storage = window.localStorage; } catch { /* Private browser mode. */ }
    sharedCache = new LayoutCache(storage);
  }
  return sharedCache;
}

/** Linear-time initial/failure layout; cycles occupy a final stable column. */
export function fallbackCoordinates(graph: Topology): Coordinates {
  const incoming = new Map(graph.ids.map(id => [id, 0]));
  const next = new Map(graph.ids.map(id => [id, [] as string[]]));
  for (const [source, target] of graph.edges) { incoming.set(target, incoming.get(target)! + 1); next.get(source)!.push(target); }
  const queue = graph.ids.filter(id => incoming.get(id) === 0), rank = new Map<string, number>();
  for (let i = 0; i < queue.length; i++) {
    const source = queue[i], level = rank.get(source) || 0;
    for (const target of next.get(source)!) {
      rank.set(target, Math.max(rank.get(target) || 0, level + 1));
      incoming.set(target, incoming.get(target)! - 1);
      if (incoming.get(target) === 0) queue.push(target);
    }
  }
  const finalRank = Math.max(0, ...rank.values()) + 1;
  const rows = new Map<number, number>();
  return graph.ids.map(id => {
    const level = incoming.get(id)! > 0 ? finalRank : rank.get(id) || 0;
    const row = rows.get(level) || 0;
    rows.set(level, row + 1);
    return [id, GEOMETRY.marginx + level * (GEOMETRY.width + GEOMETRY.ranksep), GEOMETRY.marginy + row * (GEOMETRY.height + GEOMETRY.nodesep)];
  });
}

export interface LayoutWorker {
  postMessage(value: Topology): void;
  terminate(): void;
  onmessage: ((event: MessageEvent<LayoutReply>) => unknown) | null;
  onerror: ((event: ErrorEvent) => unknown) | null;
  onmessageerror: ((event: MessageEvent) => unknown) | null;
}
export type WorkerFactory = () => Promise<LayoutWorker>;
const workerFactory: WorkerFactory = async () => (await import('./graph-layout.worker')).createLayoutWorker();

/** Every request owns its worker, so unmount/view changes really stop obsolete CPU work. */
export async function computeLayout(graph: Topology, signal: AbortSignal, factory = workerFactory, cache = layoutCache(), timeoutMs = 30_000): Promise<Coordinates> {
  const cancelled = () => new DOMException('Layout cancelled', 'AbortError');
  if (signal.aborted) throw cancelled();
  const cached = cache.get(graph);
  if (cached) return cached;
  return new Promise<Coordinates>((resolve, reject) => {
    let worker: LayoutWorker | undefined, settled = false;
    const settle = (error?: unknown, positions?: Coordinates) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      signal.removeEventListener('abort', abort);
      worker?.terminate();
      if (error) reject(error);
      else { cache.put(graph, positions!); resolve(positions!); }
    };
    const abort = () => settle(cancelled());
    const timer = setTimeout(() => settle(new Error('Layout worker timed out')), timeoutMs);
    signal.addEventListener('abort', abort, { once: true });
    Promise.resolve().then(factory).then(instance => {
      if (settled) { instance.terminate(); return; }
      worker = instance;
      worker.onmessage = (event: MessageEvent<LayoutReply>) => {
        const reply = event.data;
        if (reply?.key !== graph.key || !validCoordinates(reply.positions, graph)) return settle(new Error(reply?.error || 'Invalid layout reply'));
        settle(undefined, reply.positions);
      };
      worker.onerror = () => settle(new Error('Layout worker failed'));
      worker.onmessageerror = () => settle(new Error('Layout worker response could not be read'));
      worker.postMessage(graph);
    }).catch(error => settle(error));
  });
}
