// Native WebGL2 (#version 300 es) Procedural Shaders for the Voirilean 3D Cosmos Engine

export const GLSL_NOISE = `
float hash31(vec3 p) {
  p = fract(p * 0.1031);
  p += dot(p, p.yzx + 33.33);
  return fract((p.x + p.y) * p.z);
}
float vnoise(vec3 p) {
  vec3 i = floor(p);
  vec3 f = fract(p);
  f = f * f * (3.0 - 2.0 * f);
  float n000 = hash31(i + vec3(0,0,0));
  float n100 = hash31(i + vec3(1,0,0));
  float n010 = hash31(i + vec3(0,1,0));
  float n110 = hash31(i + vec3(1,1,0));
  float n001 = hash31(i + vec3(0,0,1));
  float n101 = hash31(i + vec3(1,0,1));
  float n011 = hash31(i + vec3(0,1,1));
  float n111 = hash31(i + vec3(1,1,1));
  float nx00 = mix(n000, n100, f.x);
  float nx10 = mix(n010, n110, f.x);
  float nx01 = mix(n001, n101, f.x);
  float nx11 = mix(n011, n111, f.x);
  return mix(mix(nx00, nx10, f.y), mix(nx01, nx11, f.y), f.z);
}
float fbm(vec3 p) {
  float v = 0.0;
  float a = 0.5;
  for (int i = 0; i < 4; i++) {
    v += a * vnoise(p);
    p = p * 2.04 + vec3(17.1, 31.7, 11.3);
    a *= 0.5;
  }
  return v;
}
float fbm3(vec3 p) {
  float v = 0.0;
  float a = 0.5;
  for (int i = 0; i < 3; i++) {
    v += a * vnoise(p);
    p = p * 2.07 + vec3(13.7, 29.3, 7.9);
    a *= 0.5;
  }
  return v;
}
`;

const GLSL_ACES = `
vec3 acesToneMap(vec3 x) {
  return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0);
}
`;

export const SKYBOX_VS = `#version 300 es
precision highp float;
out vec2 vUv;
void main() {
  vec2 pos[3] = vec2[3](vec2(-1.0,-1.0), vec2(3.0,-1.0), vec2(-1.0,3.0));
  vUv = pos[gl_VertexID];
  gl_Position = vec4(pos[gl_VertexID], 0.999, 1.0);
}`;

export const SKYBOX_FS = `#version 300 es
precision highp float;
in vec2 vUv;
uniform vec3 uCamRight;
uniform vec3 uCamUp;
uniform vec3 uCamFwd;
uniform float uAspect;
uniform float uTanHalfFov;
out vec4 fragColor;
void main() {
  vec3 ray = normalize(uCamFwd + (uCamRight * vUv.x * uAspect + uCamUp * vUv.y) * uTanHalfFov);
  float horizon = exp(-6.0 * abs(ray.y));
  fragColor = vec4(vec3(0.026, 0.030, 0.036) + 0.003 * horizon, 1.0);
}`;

export const LOD_POINT_VS = `#version 300 es
precision highp float;
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec4 aColSize;
uniform mat4 uViewProj;
uniform float uDpr;
uniform float uPointScale;
uniform float uCloseUpT;
out vec3 vCol;
out float vHalfCss;
out float vBeacon;
void main() {
  gl_Position = uViewProj * vec4(aPos, 1.0);
  vBeacon = aColSize.a < 0.0 ? 1.0 : 0.0;
  float limit = mix(52.0 + 12.0 * vBeacon, 12.0 + 8.0 * vBeacon, uCloseUpT);
  float cssSz = clamp(abs(aColSize.a) * uPointScale, 2.2, limit);
  gl_PointSize = cssSz * uDpr;
  vCol = aColSize.rgb;
  vHalfCss = cssSz * 0.5;
}`;

export const LOD_POINT_FS = `#version 300 es
precision highp float;
in vec3 vCol;
in float vHalfCss;
in float vBeacon;
uniform float uPointEnergy;
uniform float uCloseUpT;
uniform float uVeilScale;
uniform float uWhiteHotScale;
out vec4 fragColor;
void main() {
  vec2 p = gl_PointCoord * 2.0 - 1.0;
  float r2 = dot(p, p);
  if (r2 > 1.0) discard;
  float r = sqrt(r2);
  float rPx = r * vHalfCss;
  float edge1 = 1.0 - r2;
  float edge2 = edge1 * edge1;

  float isStar = smoothstep(4.8, 8.0, vHalfCss);
  float coreRad = mix(0.76, mix(1.16, 1.62, vBeacon), isStar);
  coreRad *= 1.0 - 0.42 * uCloseUpT;
  float core = exp(-(rPx * rPx) / (coreRad * coreRad)) * edge1;

  float gleamRate = mix(1.05, 0.46, isStar);
  float gleamAmp = mix(0.16, mix(0.32, 0.48, vBeacon), isStar);
  float gleam = exp(-rPx * gleamRate) * edge1 * gleamAmp;

  float veilWeight = isStar * (0.095 + 0.065 * vBeacon) + 0.010;
  float veil = exp(-r * 1.80) * edge2 * veilWeight;
  veil *= uVeilScale * (1.0 - 0.76 * uCloseUpT);

  float spikes = 0.0;
  if (vBeacon > 0.5) {
    float sx = exp(-abs(p.y) * vHalfCss * 1.45) * exp(-abs(p.x) * 2.3);
    float sy = exp(-abs(p.x) * vHalfCss * 1.45) * exp(-abs(p.y) * 2.3);
    spikes = (sx + sy) * edge1 * 0.58;
  }

  float whiteHot = core * mix(0.38, 0.68, isStar) + spikes * 0.45;
  whiteHot *= uWhiteHotScale * smoothstep(0.18, 0.6, max(vCol.r, max(vCol.g, vCol.b)));
  vec3 col = vCol * (core * 1.48 + gleam + veil + spikes * 0.85) + vec3(1.0, 0.99, 0.97) * whiteHot;
  col *= uPointEnergy;
  float a = clamp(core + gleam + veil + spikes, 0.0, 1.0);
  fragColor = vec4(col, a);
}`;

export const BILLBOARD_VS = `#version 300 es
precision highp float;
layout(location = 0) in vec2 aQuad;
uniform mat4 uViewProj;
uniform vec3 uCamRight;
uniform vec3 uCamUp;
uniform vec3 uWorldPos;
uniform float uScale;
out vec2 vQuad;
out vec3 vWorldPos;
void main() {
  vQuad = aQuad;
  vec3 wp = uWorldPos + (uCamRight * aQuad.x + uCamUp * aQuad.y) * uScale;
  vWorldPos = wp;
  gl_Position = uViewProj * vec4(wp, 1.0);
}`;

export const BLACKHOLE_FS = `#version 300 es
precision highp float;
in vec2 vQuad;
in vec3 vWorldPos;
uniform vec3 uCamPos;
uniform vec3 uWorldPos;
uniform float uRadius;
uniform float uTime;
out vec4 fragColor;
${GLSL_NOISE}
uniform mat3 uBasis;

// Schwarzschild null geodesic in horizon-radius units. Keep the affine
// velocity unnormalized so the angular momentum stays constant.
vec3 gravity(vec3 p, float h2) {
  float r2 = dot(p, p);
  return -1.5 * h2 * p / (r2 * r2 * sqrt(r2));
}

float plasmaAt(vec3 p, float hr, float detail) {
  float omega = 0.66 / (hr * sqrt(hr));
  float a = atan(p.z, p.x) + 1.22 * log(hr) - omega * uTime;
  vec2 tangent = vec2(cos(a), sin(a));
  float warp = vnoise(vec3(tangent * 3.6, hr * 0.91));
  vec3 flow = vec3(tangent * 5.1, 6.4 * hr + 3.9 * warp);
  // Distant images of the disk collapse into only a few pixels near the limb.
  float broad = 0.49 + 0.30 * (vnoise(vec3(tangent * 9.0, hr * 0.54 + 0.85 * warp)) - 0.5);
  return mix(broad, fbm(flow), detail);
}

void main() {
  if (length(vQuad) > 0.995) discard;
  vec3 ro = transpose(uBasis) * (uCamPos - uWorldPos) / uRadius;
  vec3 rd = transpose(uBasis) * normalize(vWorldPos - uCamPos);
  float impact = length(cross(ro, rd));
  float width = max(length(vec2(dFdx(impact), dFdy(impact))), 0.013);
  float h2 = impact * impact;
  float bound = 16.5;
  if (impact >= bound) discard;
  // At the photon sphere (r = 1.5), b²/E² = 27/4. The affine
  // velocity at the finite march boundary gives E² = 1 - b²/bound³.
  float critical = sqrt(6.75 / (1.0 + 6.75 / (bound * bound * bound)));
  float edge = (impact - critical) / min(width, 1.0);
  vec3 pos = ro + rd * max(0.0, -dot(ro, rd) - sqrt(bound * bound - h2));
  vec3 dir = rd;
  vec3 acc = gravity(pos, h2);
  vec3 diskCol = vec3(0.0);
  float T = 1.0;
  float resolved = 1.0 - smoothstep(0.032, 0.28, width);
  for (int i = 0; i < 108; ++i) {
    float r = length(pos);
    if (r < 1.0 || (r > bound && dot(pos, dir) > 0.0)) break;
    float thickness = 0.068 + 0.016 * r;
    float dt = min(1.18, r * mix(0.046, 0.135, smoothstep(1.5, 4.2, r)));
    dt = min(dt, (0.6 * thickness + 0.52 * abs(pos.y)) / (0.18 + abs(dir.y)));
    // Resolve the sheet across the ray as well as through its thickness.
    float crossing = smoothstep(0.04, 0.18, abs(dir.y));
    float nearPlane = 1.0 - smoothstep(0.75, 2.8, abs(pos.y) / thickness);
    dt = mix(dt, min(dt, 0.09), crossing * nearPlane);
    vec3 segment = dt * (dir + 0.5 * dt * acc);
    vec3 p = pos + 0.5 * segment;
    pos += segment;
    vec3 nextAcc = gravity(pos, h2);
    dir += 0.5 * dt * (acc + nextAcc);
    acc = nextAcc;

    float ny = p.y / thickness;
    if (abs(ny) > 3.25) continue;
    float hr = length(p.xz);
    if (hr <= 1.8 || hr >= 13.5) continue;
    float radial = smoothstep(1.8, 3.0, hr) * (1.0 - smoothstep(3.3, 13.5, hr));
    float direct = smoothstep(0.72, 0.995, dot(rd, normalize(dir)));
    float farSide = smoothstep(0.0, 0.85, dot(p, rd) / hr);
    float detail = resolved * mix(1.0, 0.09 + 0.44 * direct, farSide);
    // Advect a narrow luminous layer around the local mid-plane crossing.
    vec3 samplePos = p - dir * (p.y * dir.y / (dir.y * dir.y + 0.017));
    float plasma = plasmaAt(samplePos, max(1.8, length(samplePos.xz)), detail);
    // Subpixel higher-order images merge into the analytic photon line.
    float transmission = mix(1.0, smoothstep(1.5, 4.5, edge), resolved * smoothstep(0.0, 0.5, dot(p, dir)));
    float density = radial * transmission * exp(-1.65 * ny * ny + 3.55 * (plasma - 0.5));
    vec3 velocity = vec3(-p.z, 0.0, p.x) / hr;
    float doppler = clamp(1.0 + dot(velocity, -dir) * 0.56 / sqrt(hr), 0.72, 1.32);
    float heat = clamp(1.0 - hr / 13.5 + (plasma - 0.46) * 0.85, 0.0, 1.0);
    vec3 emission = mix(vec3(0.74, 0.53, 0.32), vec3(1.0, 0.95, 0.83), heat);
    float trans = exp(-density * dt * 1.44);
    diskCol += T * (1.0 - trans) * emission * (0.32 + 1.77 * heat * heat) * doppler;
    T *= trans;
    if (T < 0.005) break;
  }

  float photon = exp(-edge * edge * 1.15);
  diskCol += vec3(1.0, 0.92, 0.78) * photon * (0.05 + 1.75 * T * T * T);
  float alpha = max(1.0 - T, 1.0 - smoothstep(0.0, 1.5, edge));
  fragColor = vec4(diskCol / (1.0 + 0.48 * diskCol), alpha);
}`;

export const PLANET_FS = `#version 300 es
precision highp float;
in vec2 vQuad;
in vec3 vWorldPos;
uniform vec3 uCamPos;
uniform vec3 uWorldPos;
uniform vec3 uLightDir;
uniform float uRadius;
uniform float uTime;
uniform float uSeed;
uniform int uKind;
uniform int uArchetype;
uniform int uStatus;
uniform int uQuality;
uniform int uRingStyle;
out vec4 fragColor;
${GLSL_NOISE}
vec3 rotY(vec3 v, float a) {
  float c = cos(a), s = sin(a);
  return vec3(c * v.x + s * v.z, v.y, -s * v.x + c * v.z);
}
float planetRingShadow(vec3 pr, vec3 lDir, float R) {
  float sb = dot(pr, lDir);
  if (sb >= 0.0) return 1.0;
  float perp2 = max(0.0, dot(pr, pr) - sb * sb);
  return mix(0.07, 1.0, smoothstep(R * 0.94, R * 1.06, sqrt(perp2)));
}
vec3 effectiveLightDir(vec3 L, vec3 V) {
  vec3 sideAxis = normalize(cross(V, vec3(0.18, 0.96, 0.21)) + vec3(1e-4));
  float camAlign = dot(L, V);
  return (camAlign > 0.76)
    ? normalize(mix(L, normalize(V * 0.58 + sideAxis * 0.81), smoothstep(0.76, 0.99, camAlign)))
    : L;
}
float starSpikes(vec2 q) {
  return (exp(-abs(q.y) * 26.0) * exp(-abs(q.x) * 2.6) + exp(-abs(q.x) * 26.0) * exp(-abs(q.y) * 2.6)) * (1.0 - min(1.0, dot(q, q))) * 0.36;
}
void compositeOver(inout vec3 col, inout float alp, vec3 srcCol, float srcAlp) {
  col = srcCol * srcAlp + col * (1.0 - srcAlp);
  alp = srcAlp + alp * (1.0 - srcAlp);
}
void blendRingPair(inout vec3 col, inout float alp, bool b1, vec3 c1, float a1, float t1, bool b2, vec3 c2, float a2, float t2) {
  if (b1 && b2) {
    if (t1 > t2) { compositeOver(col, alp, c1, a1); compositeOver(col, alp, c2, a2); }
    else { compositeOver(col, alp, c2, a2); compositeOver(col, alp, c1, a1); }
  } else if (b1) {
    compositeOver(col, alp, c1, a1);
  } else if (b2) {
    compositeOver(col, alp, c2, a2);
  }
}
vec3 fbmBumpNormal(vec3 p, float scale, float offset, float eps, float h0, float strength) {
  float hx = fbm((p + vec3(eps, 0.0, 0.0)) * scale + offset);
  float hy = fbm((p + vec3(0.0, eps, 0.0)) * scale + offset);
  float hz = fbm((p + vec3(0.0, 0.0, eps)) * scale + offset);
  return normalize(p - vec3(hx - h0, hy - h0, hz - h0) * strength);
}
float sphereHitDisc(vec3 ro, vec3 rd, float R, out float b) {
  b = dot(ro, rd);
  return b * b - (dot(ro, ro) - R * R);
}
void orthoBasis(vec3 n, out vec3 u, out vec3 v) {
  vec3 ref = abs(n.y) < 0.92 ? vec3(0.0, 1.0, 0.0) : vec3(1.0, 0.0, 0.0);
  u = normalize(cross(ref, n));
  v = cross(n, u);
}
float specRingMask(float rr, float r1Out, int ringStyle) {
  float g1 = smoothstep(0.025, 0.055, abs(rr - 1.68));
  float g2 = (ringStyle >= 2) ? smoothstep(0.020, 0.048, abs(rr - 2.02)) : 1.0;
  return smoothstep(1.38, 1.47, rr) * smoothstep(r1Out, r1Out - 0.12, rr) * g1 * g2;
}
vec3 specGoldColor(int st) {
  return (st == 4) ? vec3(1.0, 0.32, 0.14) : (st == 3) ? vec3(0.56, 0.52, 0.44)
    : (st == 1) ? vec3(0.48, 0.84, 1.0) : (st == 2) ? vec3(0.94, 0.88, 0.70) : vec3(1.0, 0.84, 0.46);
}
vec3 starToneColor(int st) {
  return (st == 1) ? vec3(0.50, 0.75, 1.0) : (st == 0) ? vec3(1.0, 0.86, 0.61)
    : (st == 2) ? vec3(0.93, 0.95, 0.99) : vec3(0.34, 0.25, 0.21);
}

void main() {
  vec3 ro = uCamPos - uWorldPos;
  vec3 rd = normalize(vWorldPos - uCamPos);
  float R = uRadius;

  if (uKind == 2) {
    float r = length(vQuad) * 3.4;
    if (r > 3.35) discard;
    float core = exp(-r * r * 3.4);
    float innerHalo = exp(-r * 2.15) * 0.72;
    float einstein = exp(-pow((r - 0.88) / 0.14, 2.0)) * 0.34;
    float neb = fbm(vec3(vQuad * 2.8, uTime * 0.08 + uSeed));
    float softCloud = exp(-r * 1.15) * (0.18 + 0.22 * neb);
    vec3 col = vec3(1.0, 0.99, 0.96) * (core * 2.1 + einstein)
             + vec3(0.84, 0.90, 1.0) * innerHalo
             + vec3(0.98, 0.84, 0.62) * softCloud;
    fragColor = vec4(col, clamp(core * 0.90, 0.0, 1.0));
    return;
  }

  if (uQuality == 1) {
    float bQ;
    float discQ = sphereHitDisc(ro, rd, R, bQ);
    vec3 clQ = ro + rd * max(0.0, -bQ);
    float dR = length(clQ) / R;
    vec3 outC = vec3(0.0);
    float outA = 0.0;
    if (uKind == 1) {
      vec3 sCol = starToneColor(uStatus);
      outC = sCol * (exp(-max(0.0, dR - 0.92) * 3.8) * (uStatus == 3 ? 0.24 : 0.85));
      if (uRadius > 5.0) outC += mix(sCol, vec3(1.0), 0.45) * starSpikes(vQuad);
      if (discQ > 0.0) {
        vec3 N = normalize(ro + rd * (-bQ - sqrt(discQ)));
        float limb = pow(max(dot(N, -rd), 0.0), 0.50);
        outC = mix(sCol, vec3(1.0), limb * 0.65) * (0.75 + 0.85 * limb);
        outA = 1.0;
      }
    } else {
      bool isSpec = (uKind == 3);
      vec3 goldSpec = specGoldColor(uStatus);
      vec3 baseTone = isSpec
        ? ((uStatus == 4) ? vec3(0.46, 0.16, 0.14) : (uStatus == 3) ? vec3(0.30, 0.32, 0.36)
          : (uStatus == 1) ? vec3(0.50, 0.64, 0.78) : (uStatus == 2) ? vec3(0.76, 0.78, 0.82) : vec3(0.84, 0.79, 0.68))
        : ((uStatus == 4) ? vec3(0.85, 0.32, 0.16) : (uStatus == 3) ? vec3(0.32, 0.34, 0.38)
          : (uArchetype == 2) ? vec3(0.24, 0.50, 0.78) : (uArchetype == 3) ? vec3(0.68, 0.78, 0.88) : vec3(0.78, 0.72, 0.60));
      if (discQ > 0.0) {
        vec3 N = normalize(ro + rd * (-bQ - sqrt(discQ)));
        vec3 V = -rd;
        float ndv = max(dot(N, V), 0.0);
        float ndl = dot(N, effectiveLightDir(uLightDir, V));
        float day = smoothstep(-0.14, 0.42, ndl);
        float fres = pow(1.0 - ndv, 3.0) * smoothstep(-0.20, 0.45, ndl);
        vec3 rim = isSpec
          ? goldSpec * (fres * 0.52 + exp(-abs(N.y) * 14.0) * (0.16 * day + 0.34 * smoothstep(0.08, -0.24, ndl)) * (uStatus == 3 ? 0.14 : 1.0))
          : baseTone * fres * 0.42;
        outC = baseTone * (0.035 + 1.07 * day * (0.51 + 0.49 * pow(ndv, 0.53))) + rim;
        outA = 1.0;
      } else if (isSpec) {
        float atmo3 = exp(-max(0.0, dR - 0.98) * 12.0) * (uStatus == 3 ? 0.18 : 0.38);
        outC = goldSpec * atmo3;
        outA = atmo3 * 0.45;
        float rOuter2D = (uRingStyle == 1) ? 2.05 : 2.35;
        if (uRingStyle >= 1 && dR > 1.32 && dR < rOuter2D) {
          float r1 = smoothstep(0.58, 0.24, abs(vQuad.y * 1.95 + vQuad.x * 0.48)) * smoothstep(rOuter2D, rOuter2D - 0.36, dR) * smoothstep(1.32, 1.46, dR) * (uStatus == 3 ? 0.22 : (uRingStyle == 1 ? 0.34 : 0.48));
          float r2 = (uRingStyle >= 2) ? smoothstep(0.24, 0.08, abs(vQuad.y * 0.65 - vQuad.x * 1.75)) * exp(-pow((dR - 1.80) / 0.14, 2.0)) * (uStatus == 3 ? 0.12 : 0.34) : 0.0;
          float rSum = clamp(r1 + r2, 0.0, 0.72);
          outC += goldSpec * rSum;
          outA = max(outA, rSum);
        }
      } else if (uArchetype == 1 && uStatus != 3 && dR > 1.38 && dR < 2.25) {
        float rHint = smoothstep(0.62, 0.30, abs(vQuad.y * 1.9 + vQuad.x * 0.4)) * smoothstep(2.25, 1.85, dR) * 0.35;
        outC = vec3(0.76, 0.74, 0.68) * rHint;
        outA = rHint;
      }
    }
    if (max(max(outC.r, outC.g), max(outC.b, outA)) < 0.004) discard;
    fragColor = vec4(outC, clamp(outA, 0.0, 1.0));
    return;
  }

  if (uKind == 3) {
    float b3;
    float disc3 = sphereHitDisc(ro, rd, R, b3);
    bool hitSp3 = disc3 > 0.0;
    float tSp3 = hitSp3 ? (-b3 - sqrt(max(0.0, disc3))) : 1e9;
    if (tSp3 < 0.0) { hitSp3 = false; tSp3 = 1e9; }

    float tiltA3 = 0.32 + fract(uSeed * 0.23) * 0.30;
    float az3 = uSeed * 6.283185;
    vec3 pUp = normalize(vec3(sin(az3) * sin(tiltA3), cos(tiltA3), cos(az3) * sin(tiltA3)));
    vec3 pEast, pNorth;
    orthoBasis(pUp, pEast, pNorth);

    vec3 goldAccent = specGoldColor(uStatus);
    vec3 atmoTint = (uStatus == 4) ? vec3(0.96, 0.30, 0.14)
      : (uStatus == 3) ? vec3(0.46, 0.48, 0.54)
      : (uStatus == 1) ? vec3(0.36, 0.76, 1.0)
      : (uStatus == 2) ? vec3(0.76, 0.84, 0.96)
      : vec3(0.96, 0.82, 0.54);

    // Ring A: Primary equatorial gilded dust & graduated astrolabe ring (Tier-1 full, Tier-2 slim single ring)
    float r1Out = (uRingStyle == 1) ? 2.05 : 2.28;
    vec3 r1Col = vec3(0.0);
    float r1Alpha = 0.0;
    float tR1 = 1e9;
    if (uRingStyle >= 1) {
      float den1 = dot(rd, pUp);
      if (abs(den1) > 0.001) {
        float tr = -dot(ro, pUp) / den1;
        if (tr > 0.0) {
          vec3 pr = ro + rd * tr;
          float rr = length(pr) / R;
          if (rr > 1.38 && rr < r1Out) {
            float theta = atan(dot(pr, pNorth), dot(pr, pEast));
            float sh = planetRingShadow(pr, uLightDir, R);
            float ringlets = 0.55 + 0.45 * sin(rr * 58.0 + uSeed * 7.0) * cos(rr * 23.0);
            float trackIn = exp(-pow((rr - 1.54) / 0.018, 2.0));
            float trackOut = (uRingStyle >= 2) ? exp(-pow((rr - 2.12) / 0.016, 2.0)) : exp(-pow((rr - 1.94) / 0.015, 2.0)) * 0.65;
            float spinAng = theta - uTime * (uStatus == 1 ? 0.14 : 0.055);
            float ticks = 0.65 + 0.35 * smoothstep(0.2, 0.92, cos(spinAng * 24.0));
            float nodes = (uRingStyle >= 2) ? pow(max(0.0, cos(spinAng * 2.0)), 36.0) * trackOut : 0.0;
            float dustDens = specRingMask(rr, r1Out, uRingStyle) * (0.26 + 0.32 * ringlets);
            float trackDens = (trackIn * 0.72 + trackOut * 0.88) * ticks;
            float tierFade = (uRingStyle == 1) ? 0.68 : 1.0;

            if (uStatus == 4) {
              float broken = step(0.14, sin(theta * 3.0 + uSeed * 5.0));
              r1Col = vec3(0.95, 0.28, 0.16) * (0.55 + 0.55 * ringlets + trackDens * 0.8) * (0.30 + 0.70 * sh);
              r1Alpha = clamp(dustDens + trackDens * 0.65, 0.0, 0.82) * broken * tierFade;
            } else {
              float dimF = ((uStatus == 3) ? 0.42 : 1.0) * tierFade;
              float selfGlow = (uStatus == 3) ? 0.06 : (uStatus == 1 ? 0.42 : 0.26);
              vec3 dustTone = mix(vec3(0.70, 0.66, 0.58), vec3(0.92, 0.88, 0.80), smoothstep(1.42, r1Out - 0.10, rr));
              if (uStatus == 1) dustTone = mix(dustTone, vec3(0.58, 0.82, 0.98), 0.42);
              if (uStatus == 3) dustTone = vec3(0.44, 0.43, 0.42);
              vec3 cDust = dustTone * (0.48 + 0.52 * ringlets) * sh;
              vec3 cTrack = goldAccent * (0.85 * sh + selfGlow) + vec3(1.0, 0.96, 0.88) * nodes * (uStatus == 3 ? 0.0 : 1.15);
              float tWeight = clamp(trackDens / max(0.001, dustDens + trackDens), 0.0, 1.0);
              r1Col = mix(cDust, cTrack, tWeight);
              r1Alpha = clamp(dustDens * 0.72 + trackDens * 0.82 + nodes * 0.35, 0.0, 0.88) * dimF;
            }
            tR1 = tr;
          }
        }
      }
    }

    // Ring B: Secondary inclined armillary meridian ring (Tier-1 SPEC sanctums only)
    vec3 r2Col = vec3(0.0);
    float r2Alpha = 0.0;
    float tR2 = 1e9;
    if (uRingStyle >= 2) {
      float precAng = uSeed * 4.1 + uTime * (uStatus == 1 ? 0.09 : 0.032);
      float inc2 = 0.92;
      vec3 ringN2 = normalize(
        pUp * cos(inc2) + (pEast * cos(precAng) + pNorth * sin(precAng)) * sin(inc2)
      );
      float den2 = dot(rd, ringN2);
      if (abs(den2) > 0.001) {
        float tr2 = -dot(ro, ringN2) / den2;
        if (tr2 > 0.0) {
          vec3 pr2 = ro + rd * tr2;
          float rr2 = length(pr2) / R;
          if (rr2 > 1.70 && rr2 < 1.90) {
            float band2 = exp(-pow((rr2 - 1.80) / 0.022, 2.0));
            vec3 r2U, r2V;
            orthoBasis(ringN2, r2U, r2V);
            float th2 = atan(dot(pr2, r2V), dot(pr2, r2U));
            float sh2 = planetRingShadow(pr2, uLightDir, R);
            float degTicks = 0.72 + 0.28 * smoothstep(0.1, 0.9, cos((th2 + uTime * 0.05) * 32.0));
            float bead2 = pow(max(0.0, cos((th2 + uTime * 0.05) * 2.0)), 48.0);
            float broken2 = (uStatus == 4) ? step(0.18, sin(th2 * 3.0 + uSeed * 2.0)) : 1.0;
            float dim2 = (uStatus == 3) ? 0.32 : 0.78;
            float glow2 = (uStatus == 3) ? 0.08 : (uStatus == 1 ? 0.45 : 0.28);
            r2Col = goldAccent * (0.90 * sh2 + glow2) + vec3(1.0, 0.97, 0.90) * bead2 * (uStatus == 3 ? 0.0 : 0.95);
            r2Alpha = clamp(band2 * degTicks * dim2 + bead2 * band2 * 0.30, 0.0, 0.85) * broken2;
            tR2 = tr2;
          }
        }
      }
    }

    vec3 closestPt3 = ro + rd * max(0.0, -b3);
    float distToRay3 = length(closestPt3) / R;
    float camD3 = max(0.001, length(ro));
    float angR3 = R / camD3;
    float pxAng3 = length(closestPt3) / camD3;
    float farGlint3 = exp(-pow(pxAng3 / 0.0022, 2.0)) * smoothstep(0.014, 0.003, angR3) * (uStatus == 3 ? 0.36 : 0.95);
    vec3 outCol3 = mix(goldAccent, vec3(1.0, 0.96, 0.88), 0.35) * farGlint3;
    float outAlp3 = 0.0;
    if (uStatus != 3) {
      float sunLimb3 = smoothstep(-0.18, 0.42, dot(normalize(closestPt3 + 1e-5), uLightDir));
      float thinHalo3 = exp(-max(0.0, distToRay3 - 0.98) * 13.5) * 0.52 * sunLimb3;
      outCol3 += atmoTint * thinHalo3;
    }

    // Back rings (behind planet sphere, depth-sorted farther-first)
    blendRingPair(outCol3, outAlp3, r1Alpha > 0.008 && tR1 > tSp3, r1Col, r1Alpha, tR1, r2Alpha > 0.008 && tR2 > tSp3, r2Col, r2Alpha, tR2);

    // Planet sphere: Gilded Obsidian & Alabaster Marble Sanctum World
    if (hitSp3) {
      vec3 hitP = ro + rd * tSp3;
      vec3 N = normalize(hitP);
      vec3 V = -rd;
      float rotAng = uTime * 0.032 + uSeed * 6.283185;
      vec3 nTilted = vec3(dot(N, pEast), dot(N, pUp), dot(N, pNorth));
      vec3 lTilted = vec3(dot(uLightDir, pEast), dot(uLightDir, pUp), dot(uLightDir, pNorth));
      vec3 vTilted = vec3(dot(V, pEast), dot(V, pUp), dot(V, pNorth));
      vec3 pLocal = rotY(nTilted, rotAng);
      vec3 L_loc = rotY(lTilted, rotAng);
      vec3 V_loc = rotY(vTilted, rotAng);

      float h0 = fbm(pLocal * 4.4 + uSeed * 3.7);
      vec3 bumpN = fbmBumpNormal(pLocal, 4.4, uSeed * 3.7, 0.028, h0, 1.55);

      // Primary ring cast shadow onto planet surface
      float ringSurfShadow = 1.0;
      float lDotUp = dot(uLightDir, pUp);
      if (uRingStyle >= 1 && abs(lDotUp) > 0.002) {
        float tSh = -dot(hitP, pUp) / lDotUp;
        if (tSh > 0.0) {
          float rrSh = length(hitP + uLightDir * tSh) / R;
          if (rrSh > 1.38 && rrSh < r1Out) {
            ringSurfShadow = 1.0 - specRingMask(rrSh, r1Out, uRingStyle) * (uStatus == 3 ? 0.25 : (uRingStyle == 1 ? 0.36 : 0.52));
          }
        }
      }

      float ndlRaw = dot(pLocal, L_loc);
      float ndl = dot(bumpN, L_loc);
      float day = smoothstep(-0.08, 0.30, ndl) * ringSurfShadow;
      float night = smoothstep(0.06, -0.22, ndlRaw);
      float twilight = exp(-pow((ndlRaw - 0.02) / 0.14, 2.0));
      float sunMask = smoothstep(-0.22, 0.35, ndlRaw);
      float fresnel = pow(1.0 - max(dot(N, V), 0.0), 3.4);

      float strata = fbm(pLocal * 7.2 + vec3(h0 * 2.2) + uSeed * 5.3);
      float plateau = smoothstep(0.45, 0.51, h0);
      float polarCap = smoothstep(0.75 - 0.10 * h0, 0.86 - 0.08 * h0, abs(pLocal.y));

      // Ultra-fine astrolabe meridian filigree & kintsugi mineral veins
      float cosLat = sqrt(max(0.02, 1.0 - pLocal.y * pLocal.y));
      float lon = atan(pLocal.z, pLocal.x);
      float eqLine = exp(-abs(pLocal.y) * 95.0);
      float crownLine = exp(-abs(abs(pLocal.y) - 0.78) * 85.0);
      float merDist = abs(sin(lon * 3.0)) * cosLat;
      float merLine = exp(-merDist * 75.0) * smoothstep(0.84, 0.74, abs(pLocal.y));
      float coastVein = smoothstep(0.43, 0.48, h0) * smoothstep(0.53, 0.48, h0) * 0.75;
      float filigree = clamp(max(max(eqLine, crownLine * 0.85), max(merLine * 0.75, coastVein)), 0.0, 1.0);

      vec3 surfCol = vec3(0.0);
      vec3 emitCol = vec3(0.0);
      float specAmt = 0.22;
      float amb = 0.022;

      if (uStatus == 4) {
        float rift = 1.0 - abs(fbm(pLocal * 6.8 + uSeed) * 2.0 - 1.0);
        float lava = smoothstep(0.75, 0.94, rift);
        surfCol = mix(vec3(0.11, 0.10, 0.11), vec3(0.24, 0.18, 0.17), plateau) * (amb + 0.98 * day);
        emitCol = vec3(1.0, 0.26, 0.08) * max(lava * 1.45, filigree * 0.65);
        specAmt = 0.16;
      } else if (uStatus == 3) {
        vec3 darkRock = mix(vec3(0.14, 0.15, 0.18), vec3(0.32, 0.33, 0.36), plateau * (0.55 + 0.45 * strata));
        darkRock = mix(darkRock, vec3(0.46, 0.48, 0.52), polarCap * 0.55);
        darkRock = mix(darkRock, goldAccent * 0.65, filigree * 0.35);
        surfCol = darkRock * (amb + 0.96 * day);
        emitCol = goldAccent * filigree * night * 0.08;
        specAmt = mix(0.18, 0.08, plateau);
      } else {
        vec3 basinCol = (uStatus == 1) ? vec3(0.04, 0.11, 0.22)
          : (uStatus == 2) ? vec3(0.09, 0.12, 0.18)
          : vec3(0.08, 0.09, 0.14);
        vec3 landLo = (uStatus == 1) ? vec3(0.24, 0.36, 0.50)
          : (uStatus == 2) ? vec3(0.56, 0.58, 0.62)
          : vec3(0.58, 0.53, 0.46);
        vec3 landHi = (uStatus == 1) ? vec3(0.76, 0.86, 0.96)
          : (uStatus == 2) ? vec3(0.88, 0.89, 0.92)
          : vec3(0.93, 0.89, 0.80);
        vec3 landCol = mix(landLo, landHi, smoothstep(0.35, 0.78, strata));
        vec3 baseMat = mix(basinCol, landCol, plateau);
        baseMat = mix(baseMat, vec3(0.95, 0.95, 0.97), polarCap * 0.78);
        baseMat = mix(baseMat, mix(goldAccent, vec3(1.0, 0.95, 0.82), 0.35), filigree * 0.68);

        vec3 cloudP = rotY(pLocal, uTime * 0.011);
        float clouds = smoothstep(0.58, 0.82, fbm(cloudP * 5.2 + 9.1 + uSeed));
        float cloudSh = smoothstep(0.58, 0.82, fbm((cloudP + L_loc * 0.024) * 5.2 + 9.1 + uSeed));
        baseMat *= (1.0 - cloudSh * 0.22);
        baseMat = mix(baseMat, vec3(0.96, 0.96, 0.98), clouds * 0.38);

        surfCol = baseMat * (amb + 1.10 * day) + vec3(0.52, 0.30, 0.14) * twilight * 0.16;
        float glowStrength = (uStatus == 1) ? 0.95 : (uStatus == 2 ? 0.45 : 0.78);
        emitCol = goldAccent * filigree * (0.06 + night * glowStrength);
        specAmt = mix(mix(0.58, 0.14, plateau), 0.88, filigree) * (1.0 - clouds * 0.65);
      }

      vec3 H = normalize(L_loc + V_loc);
      float spec = pow(max(dot(bumpN, H), 0.0), 42.0) * specAmt * day;
      vec3 atmoScatter = atmoTint * fresnel * sunMask * 0.90;
      vec3 lit3 = surfCol + vec3(1.0, 0.96, 0.88) * spec + atmoScatter + emitCol;
      outCol3 = lit3;
      outAlp3 = 1.0;
    }

    // Front rings (in front of planet sphere, depth-sorted farther-first)
    blendRingPair(outCol3, outAlp3, r1Alpha > 0.008 && tR1 < tSp3, r1Col, r1Alpha, tR1, r2Alpha > 0.008 && tR2 < tSp3, r2Col, r2Alpha, tR2);

    if (max(max(outCol3.r, outCol3.g), max(outCol3.b, outAlp3)) < 0.004) discard;
    fragColor = vec4(outCol3, clamp(outAlp3, 0.0, 1.0));
    return;
  }

  float b;
  float disc = sphereHitDisc(ro, rd, R, b);
  bool hitSphere = disc > 0.0;
  float tSphere = hitSphere ? (-b - sqrt(max(0.0, disc))) : 1e9;
  if (tSphere < 0.0) { hitSphere = false; tSphere = 1e9; }

  bool hasRing = (uArchetype == 1 || uStatus == 4) && uKind == 0 && uStatus != 3;
  vec3 ringCol = vec3(0.0);
  float ringAlpha = 0.0;
  float tRing = 1e9;
  if (hasRing) {
    float tiltA = 0.38 + fract(uSeed * 0.17) * 0.42;
    vec3 ringN = normalize(vec3(sin(uSeed) * 0.35, cos(tiltA), sin(tiltA) * 0.7));
    float denom = dot(rd, ringN);
    if (abs(denom) > 0.001) {
      float tr = -dot(ro, ringN) / denom;
      if (tr > 0.0) {
        vec3 pr = ro + rd * tr;
        float rr = length(pr) / R;
        float rInner = 1.42;
        float rOuter = 2.42;
        if (rr > rInner && rr < rOuter) {
          float bands = 0.52 + 0.48 * sin(rr * 42.0 + uSeed * 5.0) * cos(rr * 19.0);
          float cassini = smoothstep(0.04, 0.08, abs(rr - 1.92));
          float edgeFade = smoothstep(rInner, rInner + 0.10, rr) * smoothstep(rOuter, rOuter - 0.14, rr);
          float inShadow = planetRingShadow(pr, uLightDir, R);

          if (uStatus == 4) {
            float gapAngle = atan(pr.z, pr.x);
            float broken = step(0.18, sin(gapAngle * 3.0 + uSeed));
            ringCol = vec3(0.88, 0.30, 0.24) * (0.65 + 0.4 * bands) * inShadow;
            ringAlpha = edgeFade * broken * 0.65;
          } else {
            vec3 iceTone = mix(vec3(0.76, 0.72, 0.64), vec3(0.86, 0.88, 0.92), smoothstep(1.5, 2.3, rr));
            ringCol = iceTone * (0.45 + 0.55 * bands) * inShadow;
            ringAlpha = edgeFade * cassini * 0.66;
          }
          tRing = tr;
        }
      }
    }
  }

  vec3 closestPt = ro + rd * max(0.0, -b);
  float distToRay = length(closestPt) / R;
  vec3 finalCol = vec3(0.0);
  float finalAlpha = 0.0;

  if (uKind == 1) {
    vec3 starGlow = starToneColor(uStatus);
    float gScale = (uStatus == 3) ? 0.22 : 0.92;
    float corona = exp(-max(0.0, distToRay - 0.94) * 3.8) * gScale;
    finalCol = starGlow * corona;
    if (uRadius > 5.0) {
      finalCol += mix(starGlow, vec3(1.0), 0.45) * starSpikes(vQuad);
    }
  } else {
    float camD = max(0.001, length(ro));
    float angR = R / camD;
    float pxAng = length(closestPt) / camD;
    vec3 glintCol = (uStatus == 4) ? vec3(1.0, 0.42, 0.24)
      : (uArchetype == 2) ? vec3(0.68, 0.84, 1.0)
      : (uArchetype == 3) ? vec3(0.84, 0.92, 1.0)
      : (uStatus == 3) ? vec3(0.55, 0.58, 0.64)
      : vec3(0.95, 0.90, 0.80);
    float farGlint = exp(-pow(pxAng / 0.0022, 2.0)) * smoothstep(0.014, 0.003, angR) * (uStatus == 3 ? 0.34 : 0.95);
    finalCol = glintCol * farGlint;

    if (uStatus != 3) {
      float sunLimb = smoothstep(-0.18, 0.42, dot(normalize(closestPt + 1e-5), uLightDir));
      vec3 atmoCol = (uStatus == 4) ? vec3(0.95, 0.30, 0.16)
        : (uArchetype == 2 || uArchetype == 3) ? vec3(0.36, 0.68, 1.0)
        : vec3(0.82, 0.76, 0.64);
      float thinHalo = exp(-max(0.0, distToRay - 0.98) * 14.0) * 0.45 * sunLimb;
      finalCol += atmoCol * thinHalo;
    }
  }

  if (ringAlpha > 0.01 && tRing > tSphere) compositeOver(finalCol, finalAlpha, ringCol, ringAlpha);

  if (hitSphere) {
    vec3 hitP = ro + rd * tSphere;
    vec3 N = normalize(hitP);
    vec3 V = -rd;
    float rotAng = uTime * (uKind == 1 ? 0.02 : 0.035) + uSeed * 6.28;
    vec3 pLocal = rotY(N, rotAng);
    vec3 L_loc = rotY(uLightDir, rotAng);
    vec3 V_loc = rotY(V, rotAng);

    vec3 lit = vec3(0.5);

    if (uKind == 1) {
      float gran = fbm(pLocal * 6.2 + vec3(uTime * 0.05, -uTime * 0.04, uSeed));
      float flareN = fbm(pLocal * 12.0 - vec3(uTime * 0.07));
      float ndv = max(dot(N, V), 0.0);
      float limb = pow(ndv, 0.48);
      if (uStatus == 3) {
        lit = mix(vec3(0.10, 0.08, 0.09), vec3(0.34, 0.24, 0.20), gran) * (0.35 + 0.65 * limb);
      } else {
        vec3 sEdge = (uStatus == 1) ? vec3(0.32, 0.62, 1.0)
          : (uStatus == 0) ? vec3(0.96, 0.66, 0.28)
          : vec3(0.82, 0.86, 0.94);
        vec3 sCore = (uStatus == 1) ? vec3(0.94, 0.98, 1.0)
          : (uStatus == 0) ? vec3(1.0, 0.96, 0.86)
          : vec3(1.0, 1.0, 1.0);
        lit = mix(sEdge, sCore, clamp(limb * 0.72 + gran * 0.35 + flareN * 0.15, 0.0, 1.0)) * (0.75 + 0.95 * limb);
      }
    } else {
      float h0 = fbm(pLocal * 4.2 + uSeed * 3.1);
      vec3 bumpN = fbmBumpNormal(pLocal, 4.2, uSeed * 3.1, 0.03, h0, 1.45);

      float ndlRaw = dot(pLocal, L_loc);
      float ndl = dot(bumpN, L_loc);
      float day = smoothstep(-0.08, 0.30, ndl);
      float night = smoothstep(0.06, -0.22, ndlRaw);
      float twilight = exp(-pow((ndlRaw - 0.02) / 0.14, 2.0));
      float sunMask = smoothstep(-0.22, 0.35, ndlRaw);
      float fresnel = pow(1.0 - max(dot(N, V), 0.0), 3.6);

      vec3 surfCol = vec3(0.5);
      vec3 emitCol = vec3(0.0);
      vec3 rimCol = vec3(0.36, 0.68, 1.0);
      float specAmt = 0.12;
      float amb = 0.018;

      if (uStatus == 4) {
        float rift = 1.0 - abs(fbm(pLocal * 6.8 + uSeed) * 2.0 - 1.0);
        float lava = smoothstep(0.76, 0.94, rift);
        surfCol = vec3(0.16, 0.13, 0.13) * (amb + 0.98 * day);
        emitCol = vec3(1.0, 0.28, 0.10) * lava * 1.55;
        rimCol = vec3(0.96, 0.34, 0.16);
      } else if (uStatus == 3) {
        surfCol = vec3(0.28, 0.29, 0.32) * (0.45 + 0.60 * h0) * (amb + 0.95 * day);
        rimCol = vec3(0.42, 0.45, 0.52);
        specAmt = 0.05;
      } else if (uArchetype == 0 || uArchetype == 1) {
        float warp = fbm(pLocal * 3.4 + uSeed);
        float bands = sin(pLocal.y * 15.0 + warp * 4.2);
        vec3 c1 = (uArchetype == 1) ? vec3(0.64, 0.56, 0.44) : vec3(0.42, 0.48, 0.56);
        vec3 c2 = (uArchetype == 1) ? vec3(0.88, 0.83, 0.72) : vec3(0.82, 0.80, 0.74);
        surfCol = mix(c1, c2, bands * 0.5 + 0.5) * (amb + 1.05 * day);
        surfCol += vec3(0.45, 0.24, 0.12) * twilight * 0.14;
        rimCol = vec3(0.78, 0.80, 0.86);
        specAmt = 0.14;
      } else if (uArchetype == 2) {
        float ocean = smoothstep(0.47, 0.52, h0);
        vec3 seaCol = vec3(0.04, 0.16, 0.34);
        vec3 landCol = mix(vec3(0.16, 0.34, 0.22), vec3(0.62, 0.58, 0.48), smoothstep(0.54, 0.78, h0));
        vec3 cloudP = rotY(pLocal, uTime * 0.012);
        float clouds = smoothstep(0.54, 0.78, fbm(cloudP * 5.4 + 7.3));
        float cloudShadow = smoothstep(0.54, 0.78, fbm((cloudP + L_loc * 0.025) * 5.4 + 7.3));
        vec3 base = mix(seaCol, landCol, ocean) * (1.0 - cloudShadow * 0.28);
        base = mix(base, vec3(0.95, 0.96, 0.98), clouds * 0.68);
        surfCol = base * (amb + 1.08 * day) + vec3(0.42, 0.22, 0.14) * twilight * 0.16;
        specAmt = mix(0.62, 0.04, max(ocean, clouds));
        rimCol = vec3(0.32, 0.66, 1.0);
      } else {
        float ridge = 1.0 - abs(h0 * 2.0 - 1.0);
        surfCol = mix(vec3(0.34, 0.42, 0.52), vec3(0.86, 0.90, 0.94), ridge) * (amb + 1.02 * day);
        float aurora = smoothstep(0.62, 0.88, abs(pLocal.y)) * smoothstep(0.50, 0.78, fbm(pLocal * 6.5 + vec3(uTime * 0.08)));
        emitCol += vec3(0.24, 0.80, 0.68) * aurora * 0.45 * (0.3 + 0.7 * night);
        rimCol = vec3(0.55, 0.80, 0.96);
        specAmt = 0.34;
      }

      if (uStatus == 0 || uStatus == 1) {
        float city = step(0.86, fbm(pLocal * 22.0 + uSeed));
        vec3 cityCol = (uStatus == 1) ? vec3(0.55, 0.82, 1.0) : vec3(1.0, 0.82, 0.46);
        emitCol += cityCol * city * night * 0.72;
      }

      vec3 H = normalize(L_loc + V_loc);
      float spec = pow(max(dot(bumpN, H), 0.0), 38.0) * specAmt * day;
      vec3 atmoScatter = rimCol * fresnel * sunMask * 0.85;
      lit = surfCol + vec3(1.0, 0.97, 0.92) * spec + atmoScatter + emitCol;
    }

    finalCol = lit;
    finalAlpha = 1.0;
  }

  if (ringAlpha > 0.01 && tRing < tSphere) compositeOver(finalCol, finalAlpha, ringCol, ringAlpha);

  if (max(max(finalCol.r, finalCol.g), max(finalCol.b, finalAlpha)) < 0.004) discard;
  fragColor = vec4(finalCol, clamp(finalAlpha, 0.0, 1.0));
}`;

export const LINE_VS = `#version 300 es
precision highp float;
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec4 aCol;
uniform mat4 uViewProj;
out vec4 vCol;
void main() {
  gl_Position = uViewProj * vec4(aPos, 1.0);
  vCol = aCol;
}`;

export const LINE_FS = `#version 300 es
precision highp float;
in vec4 vCol;
out vec4 fragColor;
uniform float uLineEnergy;
void main() { fragColor = vec4(vCol.rgb, vCol.a * uLineEnergy); }`;

// Each instance spans one annulus. Concentrate vertices at the steep neck.
const WELL_UNIFORMS = `
uniform vec4 uGalaxyWells[8];
precision highp int;
uniform int uGalaxyWellCount;
uniform float uMeshRadius;
uniform float uScale;
uniform bool uPrimordial;
`;

export const BULK_STRATA_VS = `#version 300 es
precision highp float;
uniform mat4 uViewProj;
uniform vec3 uWorldPos;
uniform mat3 uBasis;
${WELL_UNIFORMS}
out vec2 vPlane;
out float vDepth;
void main() {
  float t = float(gl_InstanceID + gl_VertexID % 2) / 128.0;
  float a = 6.2831853 * float((gl_VertexID / 2) % 256) / 256.0;
  float rn = uMeshRadius * t * t;
  vPlane = rn * vec2(cos(a), sin(a));
  vec2 xz = vPlane * uScale;
  float y = uPrimordial
    ? -0.34 * uScale / length(vec2(rn / 0.32, 1.0))
    : -0.13 * uScale * (1.0 - smoothstep(0.32, 1.0, rn)) / length(vec2(rn / 0.14, 1.0));
  for (int i = 0; i < uGalaxyWellCount; ++i) {
    vec4 well = uGalaxyWells[i];
    vec2 delta = (xz - well.xy) / well.z;
    float d2 = dot(delta, delta);
    y -= 0.022 * uScale * well.w * (1.0 - smoothstep(1.0, 4.0, d2)) / (1.0 + d2);
  }
  vec3 p = uWorldPos + uBasis * vec3(xz.x, y, xz.y);
  gl_Position = uViewProj * vec4(p, 1.0);
  vDepth = gl_Position.w;
}`;

export const BULK_STRATA_FS = `#version 300 es
precision highp float;
in vec2 vPlane;
in float vDepth;
${WELL_UNIFORMS}
uniform float uTime;
uniform float uFade;
uniform float uDistance;
uniform float uDpr;
out vec4 fragColor;

float hairline(float phase) {
  float footprint = max(fwidth(phase), 0.00001);
  float px = abs(fract(phase + 0.5) - 0.5) / footprint;
  return (1.0 - smoothstep(0.06, 0.68, px / uDpr)) * (1.0 - smoothstep(0.18, 0.5, footprint));
}
float hairlinePeriodic(float phase) {
  vec2 cs = vec2(cos(6.2831853 * phase), sin(6.2831853 * phase));
  float footprint = max(length(fwidth(cs)) / 6.2831853, 0.00001);
  float px = abs(fract(phase + 0.5) - 0.5) / footprint;
  return (1.0 - smoothstep(0.06, 0.68, px / uDpr)) * (1.0 - smoothstep(0.18, 0.5, footprint));
}
void main() {
  float r = length(vPlane);
  float a = atan(vPlane.y, vPlane.x);
  float bend = log(1.0 + 6.0 * r);
  float level = bend * 4.6 + r * 0.95;
  vec2 xz = vPlane * uScale;
  float localBasin = 0.0;
  float bhThroatClear = 1.0;
  float localWarm = 0.0;
  for (int i = 0; i < uGalaxyWellCount; ++i) {
    vec4 well = uGalaxyWells[i];
    vec2 delta = (xz - well.xy) / well.z;
    float d = length(delta);
    float tidalEnv = 1.0 - smoothstep(1.15, 2.95, d);
    float massScale = clamp(0.68 + well.w * 2.1, 0.80, 1.18);
    float wellPot = log(1.0 + 1.45 / (d * d + 0.018)) * tidalEnv * massScale;
    level -= 0.72 * wellPot;
    localBasin = max(localBasin, 1.0 - smoothstep(0.65, 1.85, d));
    bhThroatClear = min(bhThroatClear, smoothstep(0.035, 0.11, d));
    localWarm = max(localWarm, 1.0 - smoothstep(0.04, 0.55, d));
  }
  float localReveal = 1.0 - smoothstep(1800.0, 5200.0, vDepth);
  float rings = hairline(level) * bhThroatClear;
  float spiral = a * 0.63662 + 1.15 * log(max(0.004, r)) + 0.010 * uTime;
  float stream = hairlinePeriodic(spiral) * smoothstep(0.04, 0.18, r) * (1.0 - smoothstep(0.65, 1.45, r)) * (1.0 - localBasin);
  float drift = 0.64 + 0.36 * cos(6.0 * bend + uTime * 0.32);
  float macroWarm = 1.0 - smoothstep(0.025, 0.42, r);
  float warm = clamp(max(macroWarm, localWarm * (0.36 + 0.36 * localReveal)), 0.0, 1.0);
  vec3 ink = mix(vec3(0.60, 0.66, 0.73), vec3(0.98, 0.86, 0.70), warm);
  float falloff = 1.0 - smoothstep(0.32, 1.0, r / uMeshRadius);
  float horizonRef = max(uDistance, uScale * 1.15);
  float depth = 1.0 - smoothstep(1.15, 3.10, vDepth / horizonRef);
  float alpha = rings * (0.048 + 0.034 * warm) + stream * drift * 0.022;
  float spark = uPrimordial ? 0.56 * exp(-r * r * 58000.0) * (1.0 - smoothstep(0.01, 0.025, r)) : 0.0;
  fragColor = vec4(ink, (min(alpha, 0.098) * falloff * depth + spark) * uFade);
}`;

export const GALAXY_VOLUME_VS = `#version 300 es
precision highp float;
layout(location = 0) in vec2 aQuad;
uniform mat4 uViewProj;
uniform vec3 uWorldPos;
uniform vec3 uCamPos;
uniform vec3 uCamRight;
uniform vec3 uCamUp;
uniform float uScale;
uniform mat3 uBasis;
out vec3 vRay;
flat out vec3 vEye;
void main() {
  vec3 p = uWorldPos + (uCamRight * aQuad.x + uCamUp * aQuad.y) * (uScale * 1.85);
  vRay = transpose(uBasis) * (p - uCamPos);
  vEye = transpose(uBasis) * (uCamPos - uWorldPos) / uScale;
  gl_Position = uViewProj * vec4(p, 1.0);
}`;

export const GALAXY_VOLUME_FS = `#version 300 es
precision highp float;
in vec3 vRay;
flat in vec3 vEye;
uniform float uFade;
uniform float uPattern;
uniform float uWinding;
uniform float uArmStart;
out vec4 fragColor;
void main() {
  vec3 ray = normalize(vRay);
  float mid = -dot(ray, vEye);
  vec3 closest = vEye + ray * mid;
  float chord = 1.02 - dot(closest, closest);
  if (chord <= 0.0) discard;
  float lo = max(0.0, mid - sqrt(chord));
  float hi = mid + sqrt(chord);
  if (abs(ray.y) > 0.0001) {
    float halfSpan = 0.38 / abs(ray.y);
    float t = -vEye.y / ray.y;
    lo = max(lo, t - halfSpan);
    hi = min(hi, t + halfSpan);
  }
  if (hi <= lo) discard;
  float stepSize = (hi - lo) / 36.0;
  float dy = stepSize * ray.y;
  float height = sqrt(0.036 * 0.036 + dy * dy / 6.0);
  float light = 0.0;
  float trans = 1.0;
  float edge = 1.0 - smoothstep(0.04, 0.31, abs(ray.y));
  for (int i = 0; i < 36; ++i) {
    vec3 p = vEye + ray * (lo + (float(i) + 0.5) * stepSize);
    float r = length(p.xz);
    float phase = atan(p.z, p.x) - uPattern - uWinding * log(max(r / uArmStart, 1.0));
    float arm = exp(4.4 * (cos(2.0 * phase) - 1.0)) * smoothstep(0.16, 0.39, r);
    float disk = exp(-p.y * p.y / (height * height)) * (0.036 / height);
    float taper = 1.0 - smoothstep(0.56, 1.0, r);
    disk *= (0.20 + 2.05 * arm) * taper;
    float bulge = exp(-9.5 * r * r - 51.0 * p.y * p.y);
    float dust = exp(-6200.0 * p.y * p.y - 1.6 * r * r) * taper;
    trans *= exp(-edge * dust * 10.0 * stepSize);
    light += trans * stepSize * (0.24 * bulge * taper + 0.53 * disk);
  }
  fragColor = vec4(vec3(1.0, 0.985, 0.96) * light, (1.0 - trans) * 0.72) * uFade;
}`;

export const BLOOM_FS = `#version 300 es
precision highp float;
in vec2 vUv;
uniform highp sampler2D uSource;
uniform vec2 uStep;
out vec4 fragColor;
void main() {
  vec2 uv = vUv * 0.5 + 0.5;
  vec3 col = vec3(0.0);
  if (uStep.x == 0.0 && uStep.y == 0.0) {
    vec2 d = 1.0 / vec2(textureSize(uSource, 0));
    for (int i = 0; i < 4; ++i) {
      vec2 offset = vec2(i % 2, i / 2) * 2.0 - 1.0;
      vec3 c = texture(uSource, uv + offset * d).rgb;
      col += max(c - 0.58, 0.0) * 0.25;
    }
  } else {
    col = texture(uSource, uv).rgb * 0.107027;
    for (int i = -1; i <= 1; i += 2) {
      vec2 dir = float(i) * uStep;
      col += texture(uSource, uv + dir * 1.384615).rgb * 0.316216;
      col += texture(uSource, uv + dir * 3.230769).rgb * 0.070270;
    }
  }
  fragColor = vec4(col, 1.0);
}`;

export const COMPOSITE_FS = `#version 300 es
precision highp float;
in vec2 vUv;
uniform highp sampler2D uScene;
uniform highp sampler2D uBloom;
out vec4 fragColor;
${GLSL_ACES}
void main() {
  vec2 uv = vUv * 0.5 + 0.5;
  vec3 hdr = texture(uScene, uv).rgb + texture(uBloom, uv).rgb * 0.22;
  float vignette = 1.0 - 0.13 * smoothstep(0.26, 1.88, dot(vUv, vUv));
  float dither = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));
  fragColor = vec4(acesToneMap(hdr * vignette) + (dither - 0.5) / 255.0, 1.0);
}`;

export const SHADER_SOURCES = {
  BLOOM_FS,
  COMPOSITE_FS,
  BULK_STRATA_VS,
  BULK_STRATA_FS,
  GALAXY_VOLUME_VS,
  GALAXY_VOLUME_FS,
  SKYBOX_VS,
  SKYBOX_FS,
  LOD_POINT_VS,
  LOD_POINT_FS,
  BILLBOARD_VS,
  BLACKHOLE_FS,
  PLANET_FS,
  LINE_VS,
  LINE_FS,
} as const;
