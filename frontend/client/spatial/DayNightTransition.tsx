import { useEffect, useRef } from "react";
import { clamp as clampRange, TAU } from "../math";
import type { DayNightTransitionProps, ThemeMode } from "./SpatialSceneAdapter";
import "./dayNightTransition.css";

const CREST_COUNT = 90;
const INTERIOR_COUNT = 90;

const clamp = (x: number, max = 1) => clampRange(x, 0, max);

function smooth(x: number) {
  const t = clamp(x);
  return t * t * (3 - 2 * t);
}

function cubicBezier(x1: number, y1: number, x2: number, y2: number) {
  function sample(t: number, a: number, b: number) {
    const v = 1 - t;
    return 3 * v * t * (v * a + t * b) + t ** 3;
  }
  return (x: number) => {
    if (x <= 0 || x >= 1) return clamp(x);
    let lo = 0;
    let hi = 1;
    for (let i = 0; i < 24; i++) {
      const t = (lo + hi) / 2;
      if (sample(t, x1, x2) < x) lo = t;
      else hi = t;
    }
    return sample((lo + hi) / 2, y1, y2);
  };
}

// Identical easing to the WAAPI circular clip-path on ::view-transition-new(root).
const revealEase = cubicBezier(0.5, 0, 0.2, 1);

function createWavefrontParticles(seed: number, fromTheme: ThemeMode, toTheme: ThemeMode) {
  let state = seed ^ (fromTheme === "light" ? 0x91e7 : 0x5af3);
  function random() {
    state = (Math.imul(state, 1664525) + 1013904223) >>> 0;
    return state / 4294967296;
  }
  const night = toTheme === "dark";
  const crestTones = night ? ["#e6f1f6", "#cbd5e1", "#6fa3b8"] : ["#4b7f96", "#4b5563"];
  const innerTones = night ? [...crestTones, "#f2eadc"] : ["#4b7f96", "#6fa3b8", "#52606d"];
  return Array.from({ length: CREST_COUNT + INTERIOR_COUNT }, (_, index) => {
    const rider = index < CREST_COUNT;
    const palette = rider ? crestTones : innerTones;
    const brightness = rider ? random() : random() ** 0.8;
    const diameter = (rider || !night ? 0.6 : 0.5) + brightness * (rider ? 1.1 : 1);
    const opacity = rider
      ? (night ? 0.42 + brightness * 0.54 : 0.22 + brightness * 0.34)
      : (night ? 0.16 + brightness * 0.58 : 0.12 + brightness * 0.26);
    return {
      rider,
      x: random(),
      y: random(),
      lag: random() ** 1.6,
      vy: (night ? -1 : 1) * (rider ? 12 + random() * 18 : 2 + random() * 6),
      radius: diameter / 2,
      tone: palette[Math.floor(random() * palette.length)],
      opacity,
      halo: brightness > 0.75 ? 2.5 + random() * 2 : 0,
      glint: night && brightness > 0.96,
    };
  });
}

interface FrameParams {
  width: number;
  height: number;
  originX?: number;
  originY?: number;
  toTheme: ThemeMode;
  progress: number;
  particles: ReturnType<typeof createWavefrontParticles>;
  halo: CanvasGradient;
}

function microHalo(ctx: CanvasRenderingContext2D, tone: string) {
  const glow = ctx.createRadialGradient(0, 0, 0, 0, 0, 1);
  glow.addColorStop(0, tone + "45");
  glow.addColorStop(0.25, tone + "32");
  glow.addColorStop(0.5, tone + "14");
  glow.addColorStop(0.75, tone + "04");
  glow.addColorStop(1, tone + "00");
  return glow;
}

function drawOpticalDust(
  ctx: CanvasRenderingContext2D,
  frame: FrameParams,
  ax: number,
  ay: number,
  rClip: number,
) {
  const { progress: p, particles, width, height } = frame;
  const rise = smooth((p - 0.06) / 0.14);
  if (!rise || rClip <= 2) return;
  const riders = rise * (1 - smooth((p - 0.72) / 0.24));
  const drift = rise * (1 - smooth((p - 0.58) / 0.40));

  for (let i = riders ? 0 : CREST_COUNT; i < particles.length; i++) {
    const mote = particles[i];
    // Project only the crest motes onto rays. Interior stars stay in viewport coordinates.
    const dx = width * mote.x - ax;
    const dy = height * mote.y - ay;
    const lag = Math.min(rClip * 0.65, 84) * mote.lag;
    const scale = mote.rider ? (rClip - lag) / Math.max(1, Math.hypot(dx, dy)) : 1;
    const x = dx * scale;
    const y = dy * scale + mote.vy * p;
    const dist = Math.hypot(x, y);
    const life = mote.rider
      ? riders
      : drift * smooth((rClip - dist) / 44);
    if (!life || dist > rClip + 6 || x < -ax - 5 || x > width - ax + 5 || y < -ay - 5 || y > height - ay + 5) continue;

    ctx.globalAlpha = life * mote.opacity;
    if (mote.halo) {
      ctx.save();
      ctx.translate(x, y);
      ctx.scale(mote.halo, mote.halo);
      ctx.fillStyle = frame.halo;
      ctx.fillRect(-1, -1, 2, 2);
      ctx.restore();
    }
    ctx.fillStyle = mote.tone;
    ctx.beginPath();
    ctx.arc(x, y, mote.radius, 0, TAU);
    ctx.fill();
    if (mote.glint) {
      ctx.globalAlpha = life * 0.4;
      ctx.strokeStyle = mote.tone;
      ctx.lineWidth = 0.55;
      ctx.beginPath();
      ctx.moveTo(x - 2.4, y);
      ctx.lineTo(x + 2.4, y);
      ctx.moveTo(x, y - 2.4);
      ctx.lineTo(x, y + 2.4);
      ctx.stroke();
    }
  }
}

function renderWavefrontFrame(ctx: CanvasRenderingContext2D, frame: FrameParams) {
  const { width, height, originX, originY, toTheme } = frame;
  const p = clamp(frame.progress);
  ctx.clearRect(0, 0, width, height);
  if (p <= 0 || p >= 1) return;

  const ax = Number.isFinite(originX) ? clamp(originX!, width) : width / 2;
  const ay = Number.isFinite(originY) ? clamp(originY!, height) : height / 2;
  const maxR = Math.hypot(Math.max(ax, width - ax), Math.max(ay, height - ay));
  if (!maxR) return;

  const night = toTheme === "dark";
  const line = night ? "#e6f1f6" : "#4b7f96";
  const mineral = night ? "#6fa3b8" : "#4b7f96";
  const r = revealEase(p) * maxR;
  const opening = smooth(p / 0.06);
  const edgeFade = 1 - smooth((p - 0.80) / 0.20);

  ctx.save();
  ctx.translate(ax, ay);
  // Clip strictly inside the circular clip-path radius so no glow is hard-cut at the edge.
  ctx.beginPath();
  ctx.arc(0, 0, r, 0, TAU);
  ctx.clip();

  const wash = (gradient: CanvasGradient, opacity: number) => {
    ctx.globalAlpha = opacity;
    ctx.fillStyle = gradient;
    ctx.fillRect(-ax, -ay, width, height);
  };

  const arc = (radius: number, color: string | CanvasGradient, weight: number, opacity: number) => {
    if (radius <= 0.5) return;
    ctx.globalAlpha = opacity;
    ctx.strokeStyle = color;
    ctx.lineWidth = weight;
    ctx.beginPath();
    ctx.arc(0, 0, radius, 0, TAU);
    ctx.stroke();
  };

  // 1. Origin ignition shimmer
  if (p < 0.18) {
    const shimmer = Math.sin((Math.PI * p) / 0.18);
    const glow = ctx.createRadialGradient(0, 0, 0, 0, 0, Math.min(r, 88));
    glow.addColorStop(0, line);
    glow.addColorStop(1, mineral + "00");
    wash(glow, shimmer * (night ? 0.34 : 0.24));
    arc(4 + 48 * smooth(p / 0.18), line, 0.9, shimmer * (night ? 0.68 : 0.42));
  }

  const light = ctx.createConicGradient(p * 1.6, 0, 0);
  light.addColorStop(0, line);
  light.addColorStop(0.12, line + "74");
  light.addColorStop(0.32, line + "ee");
  light.addColorStop(0.43, line + "88");
  light.addColorStop(0.68, line);
  light.addColorStop(0.83, line + "64");
  light.addColorStop(1, line);

  // 2. Optical refractive double-ripple wavefront crest (echoes CatNote's soft ripple edge)
  if (r > 4 && edgeFade > 0) {
    const crestWidth = night ? 68 : 56;
    const innerStart = Math.max(0, r - crestWidth);
    const span = Math.max(1, r - innerStart);
    const at = (offsetFromEdge: number) => clamp((r - offsetFromEdge - innerStart) / span);

    const shell = ctx.createRadialGradient(0, 0, innerStart, 0, 0, r);
    shell.addColorStop(0, mineral + "00");
    if (r > 44) {
      shell.addColorStop(at(42), night ? "#4b7f9622" : "#6fa3b81c");
      shell.addColorStop(at(28), mineral + "00");
    }
    shell.addColorStop(at(12), night ? "#4b7f9658" : "#6fa3b838");
    shell.addColorStop(at(2.5), night ? "#bcdce799" : "#6fa3b862");
    shell.addColorStop(1, night ? "#e6f1f600" : "#4b7f9600");
    wash(shell, opening * edgeFade * (night ? 0.85 : 0.68));

    if (night) {
      arc(r - 1.5, mineral, 1.8, opening * edgeFade * 0.72);
      arc(r - 1.5, light, 1.35, opening * edgeFade * 0.96);
    } else {
      arc(r - 1.5, light, 1.4, opening * edgeFade * 0.78);
      arc(r - 3.5, "#52606d", 0.85, opening * edgeFade * 0.28);
    }
  }

  // 3. Delicate celestial meridian wake arcs & graduations
  const wake = smooth((p - 0.10) / 0.16) * (1 - smooth((p - 0.56) / 0.38));
  if (wake > 0) {
    for (let ring = 0; ring < 2; ring++) {
      const rr = r * (ring ? 0.64 : 0.84);
      arc(rr, light, 0.7, wake * (night ? 0.18 : 0.13));
      if (!night || rr < 80) continue;
      ctx.beginPath();
      for (let i = 0; i < 72; i++) {
        const angle = (TAU * i) / 72;
        const x = Math.cos(angle);
        const y = Math.sin(angle);
        const end = rr - (i % 6 ? 3 : 6.5);
        ctx.moveTo(x * rr, y * rr);
        ctx.lineTo(x * end, y * end);
      }
      ctx.strokeStyle = line;
      ctx.globalAlpha = wake * 0.16;
      ctx.lineWidth = 0.65;
      ctx.stroke();
    }
  }

  // 4. 180 sub-pixel starfield / optical mist motes
  drawOpticalDust(ctx, frame, ax, ay, Math.max(0, r - 2));
  ctx.restore();
}

export function DayNightTransition(props: DayNightTransitionProps) {
  const { transitioning, active, fromTheme, toTheme, originX, originY, durationMs, animation } = props;
  const canvasRef = useRef<HTMLCanvasElement>(null);

  useEffect(() => {
    if (!transitioning) return;
    const canvas = canvasRef.current;
    const ctx = canvas?.getContext("2d");
    if (!canvas || !ctx) return;

    const particles = createWavefrontParticles(0x1701, fromTheme, toTheme);
    const halo = microHalo(ctx, toTheme === "dark" ? "#e6f1f6" : "#6fa3b8");
    const frame: FrameParams = {
      width: 0,
      height: 0,
      originX,
      originY,
      toTheme,
      progress: 0,
      particles,
      halo,
    };

    const resize = () => {
      const dpr = Math.min(window.devicePixelRatio || 1, 2);
      frame.width = window.innerWidth;
      frame.height = window.innerHeight;
      canvas.width = Math.round(frame.width * dpr);
      canvas.height = Math.round(frame.height * dpr);
      ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
      renderWavefrontFrame(ctx, frame);
    };

    resize();
    window.addEventListener("resize", resize);
    if (!active) {
      return () => {
        window.removeEventListener("resize", resize);
      };
    }

    let cancelled = false;
    let frameId = 0;
    let startTs: number | undefined;

    const tick = (ts: number) => {
      if (cancelled) return;
      startTs ??= ts;
      const animTime = animation && typeof animation.currentTime === "number" ? animation.currentTime : null;
      const p = animTime !== null ? clamp(animTime / durationMs) : clamp((ts - startTs) / durationMs);
      frame.progress = p;
      renderWavefrontFrame(ctx, frame);
      if (p < 1) {
        frameId = requestAnimationFrame(tick);
      }
    };

    frameId = requestAnimationFrame(tick);
    return () => {
      cancelled = true;
      cancelAnimationFrame(frameId);
      window.removeEventListener("resize", resize);
    };
  }, [transitioning, active, fromTheme, toTheme, originX, originY, durationMs, animation]);

  if (!transitioning) return null;
  return (
    <div className="vl-dn-transition" aria-hidden="true">
      <canvas ref={canvasRef} className="vl-dn-canvas" />
    </div>
  );
}
