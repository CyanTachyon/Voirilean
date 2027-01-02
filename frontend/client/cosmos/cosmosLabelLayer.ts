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
  return (
    cameraActive ||
    wasCameraActive ||
    stateChanged ||
    frozenJustRendered ||
    now - lastSyncTs >= idleIntervalMs
  );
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

export interface GalaxyDesktopCallout extends GalaxyCalloutBase {
  mode: "desktop";
  points: string;
  dotX: string;
  dotY: string;
  textAnchor: "start" | "end";
}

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

interface BodyEntry {
  hotRing: CachedEl;
  pill: CachedEl;
  rect: CachedEl;
  dot: CachedEl;
  text: CachedEl;
}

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

  constructor(create: SvgNodeFactory = defaultSvgFactory) {
    this.create = create;
  }

  private createGalaxyEntry(): GalaxyEntry {
    const root = wrapEl(this.create, "g");
    const haloOuter = wrapEl(this.create, "circle");
    setAttr(haloOuter, "fill", "rgba(255,244,224,0.14)");
    setAttr(haloOuter, "stroke", "rgba(255,244,224,0.22)");
    setAttr(haloOuter, "stroke-width", "0.7");
    setVisible(haloOuter, false);

    const haloInner = wrapEl(this.create, "circle");
    setAttr(haloInner, "fill", "rgba(255,250,240,0.28)");
    setVisible(haloInner, false);

    const reticle = wrapEl(this.create, "circle");
    setAttr(reticle, "fill", "none");

    const leaderPoly = wrapEl(this.create, "polyline");
    setAttr(leaderPoly, "fill", "none");
    setAttr(leaderPoly, "stroke-width", "0.9");
    setVisible(leaderPoly, false);

    const leaderLine = wrapEl(this.create, "line");
    setAttr(leaderLine, "stroke-width", "0.85");
    setVisible(leaderLine, false);

    const underLine = wrapEl(this.create, "line");
    setAttr(underLine, "stroke-width", "0.9");
    setVisible(underLine, false);

    const dot = wrapEl(this.create, "circle");
    setAttr(dot, "r", "2.2");
    setVisible(dot, false);

    const title = wrapEl(this.create, "text");
    setVisible(title, false);

    const prog = wrapEl(this.create, "text");
    setAttr(prog, "font-family", "ui-monospace,SFMono-Regular,Menlo,monospace");
    setAttr(prog, "font-weight", "400");
    setVisible(prog, false);

    root.el.appendChild(haloOuter.el);
    root.el.appendChild(haloInner.el);
    root.el.appendChild(reticle.el);
    root.el.appendChild(leaderPoly.el);
    root.el.appendChild(leaderLine.el);
    root.el.appendChild(underLine.el);
    root.el.appendChild(dot.el);
    root.el.appendChild(title.el);
    root.el.appendChild(prog.el);

    return { root, haloOuter, haloInner, reticle, leaderPoly, leaderLine, underLine, dot, title, prog };
  }

  private createBodyEntry(): BodyEntry {
    const hotRing = wrapEl(this.create, "circle");
    setAttr(hotRing, "fill", "none");
    setAttr(hotRing, "stroke", "rgba(255,255,255,0.55)");
    setAttr(hotRing, "stroke-width", "1");
    setAttr(hotRing, "stroke-dasharray", "3 3");
    setVisible(hotRing, false);

    const pill = wrapEl(this.create, "g");
    const rect = wrapEl(this.create, "rect");
    setAttr(rect, "x", "-12");
    setAttr(rect, "y", "-13");
    setAttr(rect, "height", "18");
    setAttr(rect, "rx", "9");
    setAttr(rect, "fill", "rgba(9,9,11,0.96)");
    setAttr(rect, "stroke-width", "0.85");

    const dot = wrapEl(this.create, "circle");
    setAttr(dot, "cx", "-4");
    setAttr(dot, "cy", "-4");
    setAttr(dot, "r", "2.6");

    const text = wrapEl(this.create, "text");
    setAttr(text, "x", "4");
    setAttr(text, "y", "-0.5");
    setAttr(text, "font-family", "ui-monospace,SFMono-Regular,Menlo,monospace");

    pill.el.appendChild(rect.el);
    pill.el.appendChild(dot.el);
    pill.el.appendChild(text.el);

    return { hotRing, pill, rect, dot, text };
  }

  private attach(svg: SvgElementLike): void {
    this.galaxyPool.clear();
    this.bodyPool.clear();
    this.attachedSvg = svg;
    const gGroup = this.create("g");
    const bGroup = this.create("g");
    this.galaxiesGroup = gGroup;
    this.bodiesGroup = bGroup;
    svg.replaceChildren(gGroup, bGroup);
  }

  sync(svg: SvgElementLike, galaxies: readonly GalaxyLabelSpec[], bodies: readonly BodyLabelSpec[]): void {
    if (svg !== this.attachedSvg) this.attach(svg);
    const gGroup = this.galaxiesGroup!;
    const bGroup = this.bodiesGroup!;

    const activeGalaxies = new Set<string>();
    for (const spec of galaxies) {
      activeGalaxies.add(spec.id);
      let entry = this.galaxyPool.get(spec.id);
      if (!entry) {
        entry = this.createGalaxyEntry();
        this.galaxyPool.set(spec.id, entry);
        gGroup.appendChild(entry.root.el);
      }
      setVisible(entry.root, true);
      setAttr(entry.root, "opacity", spec.opacity);

      if (spec.loadingHalo) {
        setVisible(entry.haloOuter, true);
        setAttr(entry.haloOuter, "cx", spec.cx);
        setAttr(entry.haloOuter, "cy", spec.cy);
        setAttr(entry.haloOuter, "r", spec.loadingHalo.outerR);
        setVisible(entry.haloInner, true);
        setAttr(entry.haloInner, "cx", spec.cx);
        setAttr(entry.haloInner, "cy", spec.cy);
        setAttr(entry.haloInner, "r", spec.loadingHalo.innerR);
      } else {
        setVisible(entry.haloOuter, false);
        setVisible(entry.haloInner, false);
      }

      setAttr(entry.reticle, "cx", spec.cx);
      setAttr(entry.reticle, "cy", spec.cy);
      setAttr(entry.reticle, "r", spec.retR);
      setAttr(entry.reticle, "stroke", spec.ringColor);
      setAttr(entry.reticle, "stroke-width", spec.ringWidth);
      setAttr(entry.reticle, "stroke-dasharray", spec.ringDash);

      const c = spec.callout;
      if (!c) {
        setVisible(entry.leaderPoly, false);
        setVisible(entry.leaderLine, false);
        setVisible(entry.underLine, false);
        setVisible(entry.dot, false);
        setVisible(entry.title, false);
        setVisible(entry.prog, false);
        continue;
      }

      if (c.mode === "desktop") {
        setVisible(entry.leaderPoly, true);
        setAttr(entry.leaderPoly, "points", c.points);
        setAttr(entry.leaderPoly, "stroke", c.strokeCol);
        setVisible(entry.leaderLine, false);
        setVisible(entry.underLine, false);

        removeAttr(entry.title, "paint-order");
        removeAttr(entry.title, "stroke");
        removeAttr(entry.title, "stroke-width");
        setAttr(entry.title, "text-anchor", c.textAnchor);

        removeAttr(entry.prog, "paint-order");
        removeAttr(entry.prog, "stroke");
        removeAttr(entry.prog, "stroke-width");
        setAttr(entry.prog, "text-anchor", c.textAnchor);
      } else {
        setVisible(entry.leaderPoly, false);
        setVisible(entry.leaderLine, true);
        setAttr(entry.leaderLine, "x1", c.sx);
        setAttr(entry.leaderLine, "y1", c.sy);
        setAttr(entry.leaderLine, "x2", c.lx);
        setAttr(entry.leaderLine, "y2", c.ly);
        setAttr(entry.leaderLine, "stroke", c.strokeCol);

        setVisible(entry.underLine, true);
        setAttr(entry.underLine, "x1", c.ux1);
        setAttr(entry.underLine, "y1", c.uy);
        setAttr(entry.underLine, "x2", c.ux2);
        setAttr(entry.underLine, "y2", c.uy);
        setAttr(entry.underLine, "stroke", c.strokeCol);

        setAttr(entry.title, "paint-order", "stroke");
        setAttr(entry.title, "stroke", "#050608");
        setAttr(entry.title, "stroke-width", "2");
        setAttr(entry.title, "text-anchor", "start");

        setAttr(entry.prog, "paint-order", "stroke");
        setAttr(entry.prog, "stroke", "#050608");
        setAttr(entry.prog, "stroke-width", "2");
        setAttr(entry.prog, "text-anchor", "start");
      }

      setVisible(entry.dot, true);
      setAttr(entry.dot, "cx", c.dotX);
      setAttr(entry.dot, "cy", c.dotY);
      setAttr(entry.dot, "fill", c.statusColor);

      setVisible(entry.title, true);
      setAttr(entry.title, "x", c.textX);
      setAttr(entry.title, "y", c.titleY);
      setAttr(entry.title, "fill", c.titleFill);
      setAttr(entry.title, "font-size", c.titleFs);
      setAttr(entry.title, "font-weight", c.titleWeight);
      setText(entry.title, c.titleText);

      setVisible(entry.prog, true);
      setAttr(entry.prog, "x", c.textX);
      setAttr(entry.prog, "y", c.progY);
      setAttr(entry.prog, "fill", c.progFill);
      setAttr(entry.prog, "font-size", c.progFs);
      setText(entry.prog, c.progText);
    }

    for (const [id, entry] of this.galaxyPool) {
      if (activeGalaxies.has(id)) continue;
      if (this.galaxyPool.size > MAX_GALAXY_POOL) {
        gGroup.removeChild(entry.root.el);
        this.galaxyPool.delete(id);
      } else if (entry.root.visible) {
        setVisible(entry.root, false);
      }
    }

    const activeBodies = new Set<string>();
    for (const spec of bodies) {
      activeBodies.add(spec.key);
      let entry = this.bodyPool.get(spec.key);
      if (!entry) {
        entry = this.createBodyEntry();
        this.bodyPool.set(spec.key, entry);
        bGroup.appendChild(entry.hotRing.el);
        bGroup.appendChild(entry.pill.el);
      }
      if (spec.hotRing) {
        setVisible(entry.hotRing, true);
        setAttr(entry.hotRing, "cx", spec.hotRing.cx);
        setAttr(entry.hotRing, "cy", spec.hotRing.cy);
        setAttr(entry.hotRing, "r", spec.hotRing.r);
      } else {
        setVisible(entry.hotRing, false);
      }

      setVisible(entry.pill, true);
      setAttr(entry.pill, "transform", `translate(${spec.gx},${spec.gy})`);
      setAttr(entry.pill, "opacity", spec.opacity);
      setAttr(entry.rect, "width", spec.width);
      setAttr(entry.rect, "stroke", spec.rectStroke);
      setAttr(entry.dot, "fill", spec.statusColor);
      setAttr(entry.text, "fill", spec.textFill);
      setAttr(entry.text, "font-size", spec.fontSize);
      setAttr(entry.text, "font-weight", spec.fontWeight);
      setText(entry.text, spec.labelText);
    }

    for (const [key, entry] of this.bodyPool) {
      if (activeBodies.has(key)) continue;
      if (this.bodyPool.size > MAX_BODY_POOL) {
        bGroup.removeChild(entry.hotRing.el);
        bGroup.removeChild(entry.pill.el);
        this.bodyPool.delete(key);
      } else if (entry.pill.visible || entry.hotRing.visible) {
        setVisible(entry.hotRing, false);
        setVisible(entry.pill, false);
      }
    }
  }

  dispose(): void {
    if (this.attachedSvg) {
      this.attachedSvg.replaceChildren();
    }
    this.galaxyPool.clear();
    this.bodyPool.clear();
    this.galaxiesGroup = null;
    this.bodiesGroup = null;
    this.attachedSvg = null;
  }
}
