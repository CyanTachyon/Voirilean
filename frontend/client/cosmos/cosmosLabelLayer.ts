export const COSMOS_SVG_IDLE_INTERVAL_MS = 48;
export const COSMOS_SVG_INTERACT_TAIL_MS = 180;

export interface CosmosLabelSyncInput {
  now: number;
  lastSyncTs: number;
  cameraActive: boolean;
  wasCameraActive: boolean;
  stateChanged: boolean;
  frozenJustRendered: boolean;
  idleIntervalMs?: number;
}

export function shouldSyncCosmosLabels({
  now,
  lastSyncTs,
  cameraActive,
  wasCameraActive,
  stateChanged,
  frozenJustRendered,
  idleIntervalMs = COSMOS_SVG_IDLE_INTERVAL_MS,
}: CosmosLabelSyncInput): boolean {
  return (cameraActive || wasCameraActive || stateChanged || frozenJustRendered || now - lastSyncTs >= idleIntervalMs);
}

export interface SvgElementLike {
  textContent: string | null;
  setAttribute(name: string, value: string): void;
  removeAttribute(name: string): void;
  appendChild(child: any): any;
  removeChild(child: any): any;
  replaceChildren(...nodes: any[]): void;
}

export type SvgNodeFactory = (tag: string) => SvgElementLike;

interface GalaxyCalloutBase {
  strokeCol: string;
  statusColor: string;
  textX: string;
  titleY: string;
  progY: string;
  titleFill: string;
  titleFs: string;
  titleWeight: string;
  progFill: string;
  progFs: string;
  titleText: string;
  progText: string;
}

export interface GalaxyDesktopCallout extends GalaxyCalloutBase { mode: "desktop"; points: string; dotX: string; dotY: string; textAnchor: "start" | "end"; }

export interface GalaxyCompactCallout extends GalaxyCalloutBase {
  mode: "compact";
  sx: string;
  sy: string;
  lx: string;
  ly: string;
  ux1: string;
  ux2: string;
  uy: string;
  dotX: string;
  dotY: string;
}

export interface GalaxyLabelSpec {
  id: string;
  opacity: string;
  cx: string;
  cy: string;
  retR: string;
  ringColor: string;
  ringWidth: string;
  ringDash: string;
  loadingHalo: { outerR: string; innerR: string } | null;
  callout: null | GalaxyDesktopCallout | GalaxyCompactCallout;
}

export interface BodyLabelSpec {
  key: string;
  hotRing: { cx: string; cy: string; r: string } | null;
  gx: string;
  gy: string;
  opacity: string;
  width: string;
  rectStroke: string;
  statusColor: string;
  textFill: string;
  fontSize: string;
  fontWeight: string;
  labelText: string;
}

interface CachedEl {
  el: SvgElementLike;
  attrs: Record<string, string>;
  text: string | null;
  visible: boolean;
}

interface GalaxyEntry {
  root: CachedEl;
  haloOuter: CachedEl;
  haloInner: CachedEl;
  reticle: CachedEl;
  leaderPoly: CachedEl;
  leaderLine: CachedEl;
  underLine: CachedEl;
  dot: CachedEl;
  title: CachedEl;
  prog: CachedEl;
}

interface BodyEntry { hotRing: CachedEl; pill: CachedEl; rect: CachedEl; dot: CachedEl; text: CachedEl; }

const MAX_GALAXY_POOL = 32;
const MAX_BODY_POOL = 96;

function defaultSvgFactory(tag: string): SvgElementLike {
  return document.createElementNS("http://www.w3.org/2000/svg", tag);
}

function wrapEl(create: SvgNodeFactory, tag: string): CachedEl {
  return { el: create(tag), attrs: Object.create(null) as Record<string, string>, text: null, visible: true };
}

function setAttr(node: CachedEl, name: string, value: string): void {
  if (node.attrs[name] === value) return;
  node.attrs[name] = value;
  node.el.setAttribute(name, value);
}

function removeAttr(node: CachedEl, name: string): void {
  if (!(name in node.attrs)) return;
  delete node.attrs[name];
  node.el.removeAttribute(name);
}

function setAttrs(node: CachedEl, attrs: Record<string, string>): void {
  for (const k in attrs) setAttr(node, k, attrs[k]!);
}

function removeAttrs(node: CachedEl, names: readonly string[]): void {
  for (const k of names) removeAttr(node, k);
}

function mkEl(create: SvgNodeFactory, tag: string, attrs?: Record<string, string>, hidden = false): CachedEl {
  const node = wrapEl(create, tag);
  if (attrs) setAttrs(node, attrs);
  if (hidden) setVisible(node, false);
  return node;
}

const HALO_STROKE_ATTRS = ["paint-order", "stroke", "stroke-width"] as const;
const MONO_FAMILY = "ui-monospace,SFMono-Regular,Menlo,monospace";

function setText(node: CachedEl, value: string): void {
  if (node.text === value) return;
  node.text = value;
  node.el.textContent = value;
}

function setVisible(node: CachedEl, visible: boolean): void {
  if (node.visible === visible) return;
  node.visible = visible;
  if (visible) removeAttr(node, "display");
  else setAttr(node, "display", "none");
}

export class CosmosLabelLayer {
  attachedSvg: SvgElementLike | null = null;
  private galaxiesGroup: SvgElementLike | null = null;
  private bodiesGroup: SvgElementLike | null = null;
  private galaxyPool = new Map<string, GalaxyEntry>();
  private bodyPool = new Map<string, BodyEntry>();
  private readonly create: SvgNodeFactory;

  constructor(create: SvgNodeFactory = defaultSvgFactory) { this.create = create; }

  private createGalaxyEntry(): GalaxyEntry {
    const c = this.create;
    const root = mkEl(c, "g");
    const haloOuter = mkEl(c, "circle", { fill: "rgba(255,244,224,0.14)", stroke: "rgba(255,244,224,0.22)", "stroke-width": "0.7" }, true);
    const haloInner = mkEl(c, "circle", { fill: "rgba(255,250,240,0.28)" }, true);
    const reticle = mkEl(c, "circle", { fill: "none" });
    const leaderPoly = mkEl(c, "polyline", { fill: "none", "stroke-width": "0.9" }, true);
    const leaderLine = mkEl(c, "line", { "stroke-width": "0.85" }, true);
    const underLine = mkEl(c, "line", { "stroke-width": "0.9" }, true);
    const dot = mkEl(c, "circle", { r: "2.2" }, true);
    const title = mkEl(c, "text", undefined, true);
    const prog = mkEl(c, "text", { "font-family": MONO_FAMILY, "font-weight": "400" }, true);
    for (const child of [haloOuter, haloInner, reticle, leaderPoly, leaderLine, underLine, dot, title, prog]) root.el.appendChild(child.el);
    return { root, haloOuter, haloInner, reticle, leaderPoly, leaderLine, underLine, dot, title, prog };
  }

  private createBodyEntry(): BodyEntry {
    const c = this.create;
    const hotRing = mkEl(c, "circle", { fill: "none", stroke: "rgba(255,255,255,0.55)", "stroke-width": "1", "stroke-dasharray": "3 3" }, true);
    const pill = mkEl(c, "g");
    const rect = mkEl(c, "rect", { x: "-12", y: "-13", height: "18", rx: "9", fill: "rgba(9,9,11,0.96)", "stroke-width": "0.85" });
    const dot = mkEl(c, "circle", { cx: "-4", cy: "-4", r: "2.6" });
    const text = mkEl(c, "text", { x: "4", y: "-0.5", "font-family": MONO_FAMILY });
    for (const child of [rect, dot, text]) pill.el.appendChild(child.el);
    return { hotRing, pill, rect, dot, text };
  }

  private attach(svg: SvgElementLike): void {
    this.galaxyPool.clear();
    this.bodyPool.clear();
    this.attachedSvg = svg;
    this.galaxiesGroup = this.create("g");
    this.bodiesGroup = this.create("g");
    svg.replaceChildren(this.galaxiesGroup, this.bodiesGroup);
  }

  sync(svg: SvgElementLike, galaxies: readonly GalaxyLabelSpec[], bodies: readonly BodyLabelSpec[]): void {
    if (svg !== this.attachedSvg) this.attach(svg);
    const gGroup = this.galaxiesGroup!;
    const bGroup = this.bodiesGroup!;
    const activeGalaxies = new Set<string>();
    for (const spec of galaxies) {
      activeGalaxies.add(spec.id);
      let entry = this.galaxyPool.get(spec.id);
      if (!entry) { entry = this.createGalaxyEntry(); this.galaxyPool.set(spec.id, entry); gGroup.appendChild(entry.root.el); }
      setVisible(entry.root, true);
      setAttr(entry.root, "opacity", spec.opacity);
      if (spec.loadingHalo) {
        setVisible(entry.haloOuter, true);
        setAttrs(entry.haloOuter, { cx: spec.cx, cy: spec.cy, r: spec.loadingHalo.outerR });
        setVisible(entry.haloInner, true);
        setAttrs(entry.haloInner, { cx: spec.cx, cy: spec.cy, r: spec.loadingHalo.innerR });
      } else {
        setVisible(entry.haloOuter, false);
        setVisible(entry.haloInner, false);
      }
      setAttrs(entry.reticle, { cx: spec.cx, cy: spec.cy, r: spec.retR, stroke: spec.ringColor, "stroke-width": spec.ringWidth, "stroke-dasharray": spec.ringDash });
      const c = spec.callout;
      if (!c) {
        for (const el of [entry.leaderPoly, entry.leaderLine, entry.underLine, entry.dot, entry.title, entry.prog]) setVisible(el, false);
        continue;
      }
      if (c.mode === "desktop") {
        setVisible(entry.leaderPoly, true);
        setAttrs(entry.leaderPoly, { points: c.points, stroke: c.strokeCol });
        setVisible(entry.leaderLine, false);
        setVisible(entry.underLine, false);
        for (const node of [entry.title, entry.prog]) { removeAttrs(node, HALO_STROKE_ATTRS); setAttr(node, "text-anchor", c.textAnchor); }
      } else {
        setVisible(entry.leaderPoly, false);
        setVisible(entry.leaderLine, true);
        setAttrs(entry.leaderLine, { x1: c.sx, y1: c.sy, x2: c.lx, y2: c.ly, stroke: c.strokeCol });
        setVisible(entry.underLine, true);
        setAttrs(entry.underLine, { x1: c.ux1, y1: c.uy, x2: c.ux2, y2: c.uy, stroke: c.strokeCol });
        for (const node of [entry.title, entry.prog]) setAttrs(node, { "paint-order": "stroke", stroke: "#050608", "stroke-width": "2", "text-anchor": "start" });
      }
      setVisible(entry.dot, true);
      setAttrs(entry.dot, { cx: c.dotX, cy: c.dotY, fill: c.statusColor });
      setVisible(entry.title, true);
      setAttrs(entry.title, { x: c.textX, y: c.titleY, fill: c.titleFill, "font-size": c.titleFs, "font-weight": c.titleWeight });
      setText(entry.title, c.titleText);
      const hasProg = c.progText.length > 0;
      setVisible(entry.prog, hasProg);
      if (hasProg) { setAttrs(entry.prog, { x: c.textX, y: c.progY, fill: c.progFill, "font-size": c.progFs }); setText(entry.prog, c.progText); }
    }
    for (const [id, entry] of this.galaxyPool) {
      if (activeGalaxies.has(id)) continue;
      if (this.galaxyPool.size > MAX_GALAXY_POOL) { gGroup.removeChild(entry.root.el); this.galaxyPool.delete(id); }
      else if (entry.root.visible) setVisible(entry.root, false);
    }
    const activeBodies = new Set<string>();
    for (const spec of bodies) {
      activeBodies.add(spec.key);
      let entry = this.bodyPool.get(spec.key);
      if (!entry) { entry = this.createBodyEntry(); this.bodyPool.set(spec.key, entry); bGroup.appendChild(entry.hotRing.el); bGroup.appendChild(entry.pill.el); }
      if (spec.hotRing) { setVisible(entry.hotRing, true); setAttrs(entry.hotRing, { cx: spec.hotRing.cx, cy: spec.hotRing.cy, r: spec.hotRing.r }); }
      else setVisible(entry.hotRing, false);
      setVisible(entry.pill, true);
      setAttrs(entry.pill, { transform: `translate(${spec.gx},${spec.gy})`, opacity: spec.opacity });
      setAttrs(entry.rect, { width: spec.width, stroke: spec.rectStroke });
      setAttr(entry.dot, "fill", spec.statusColor);
      setAttrs(entry.text, { fill: spec.textFill, "font-size": spec.fontSize, "font-weight": spec.fontWeight });
      setText(entry.text, spec.labelText);
    }
    for (const [key, entry] of this.bodyPool) {
      if (activeBodies.has(key)) continue;
      if (this.bodyPool.size > MAX_BODY_POOL) { bGroup.removeChild(entry.hotRing.el); bGroup.removeChild(entry.pill.el); this.bodyPool.delete(key); }
      else if (entry.pill.visible || entry.hotRing.visible) { setVisible(entry.hotRing, false); setVisible(entry.pill, false); }
    }
  }

  dispose(): void {
    if (this.attachedSvg) this.attachedSvg.replaceChildren();
    this.galaxyPool.clear();
    this.bodyPool.clear();
    this.galaxiesGroup = null;
    this.bodiesGroup = null;
    this.attachedSvg = null;
  }
}
