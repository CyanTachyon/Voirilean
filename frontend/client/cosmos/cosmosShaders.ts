// Native WebGL2 (#version 300 es) Procedural Shaders for the Voirilean 3D Cosmos Engine
// 5 Shader Pipelines: Pure Obsidian Skybox (zero fake background stars), Far LOD Real-Card Point Sprites,
// 84-Step Schwarzschild Geodesic Black Hole, Dual-Quality Planets/Stars/White Hole/Gilded Astrolabe SPEC Planets, Hairline Orbits.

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

export const GLSL_SKY = `
vec3 acesToneMap(vec3 x) {
  return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0);
}
vec3 sampleSky(vec3 rd, float t) {
  float c1 = 0.88, s1 = 0.47;
  vec3 g = vec3(rd.x, rd.y * c1 - rd.z * s1, rd.y * s1 + rd.z * c1);
  float band = exp(-abs(g.y) * 5.2);
  float n1 = fbm3(g * 2.8 + vec3(1.2, 0.0, 2.4 + t * 0.0005));
  vec3 col = vec3(0.0025, 0.0030, 0.0045);
  col += band * n1 * vec3(0.007, 0.009, 0.014);
  return col;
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
uniform float uTime;
out vec4 fragColor;
${GLSL_NOISE}
${GLSL_SKY}
void main() {
  vec3 rd = normalize(uCamFwd + vUv.x * uAspect * uTanHalfFov * uCamRight + vUv.y * uTanHalfFov * uCamUp);
  vec3 col = acesToneMap(sampleSky(rd, uTime));
  fragColor = vec4(col, 1.0);
}`;

export const LOD_POINT_VS = `#version 300 es
precision highp float;
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec4 aColSize;
uniform mat4 uViewProj;
uniform float uDpr;
out vec3 vCol;
out float vHalfCss;
out float vBeacon;
void main() {
  gl_Position = uViewProj * vec4(aPos, 1.0);
  vBeacon = aColSize.a < 0.0 ? 1.0 : 0.0;
  float cssSz = clamp(abs(aColSize.a), 3.0, 64.0);
  gl_PointSize = cssSz * uDpr;
  vCol = aColSize.rgb;
  vHalfCss = cssSz * 0.5;
}`;

export const LOD_POINT_FS = `#version 300 es
precision highp float;
in vec3 vCol;
in float vHalfCss;
in float vBeacon;
uniform float uAlpha;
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
  float core = exp(-(rPx * rPx) / (coreRad * coreRad)) * edge1;

  float gleamRate = mix(1.05, 0.46, isStar);
  float gleamAmp = mix(0.16, mix(0.32, 0.48, vBeacon), isStar);
  float gleam = exp(-rPx * gleamRate) * edge1 * gleamAmp;

  float veilWeight = isStar * (0.095 + 0.065 * vBeacon) + 0.010;
  float veil = exp(-r * 1.80) * edge2 * veilWeight;

  float spikes = 0.0;
  if (vBeacon > 0.5) {
    float sx = exp(-abs(p.y) * vHalfCss * 1.45) * exp(-abs(p.x) * 2.3);
    float sy = exp(-abs(p.x) * vHalfCss * 1.45) * exp(-abs(p.y) * 2.3);
    spikes = (sx + sy) * edge1 * 0.58;
  }

  float whiteHot = core * mix(0.38, 0.68, isStar) + spikes * 0.45;
  vec3 col = vCol * (core * 1.48 + gleam + veil + spikes * 0.85) + vec3(1.0, 0.99, 0.97) * whiteHot;
  float a = clamp(core + gleam + veil + spikes, 0.0, 1.0) * uAlpha;
  fragColor = vec4(col * uAlpha, a);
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
uniform float uAlpha;
out vec4 fragColor;
${GLSL_NOISE}
${GLSL_SKY}

void main() {
  if (length(vQuad) > 0.995) discard;

  vec3 ro = (uCamPos - uWorldPos) / uRadius;
  vec3 rd = normalize(vWorldPos - uCamPos);

  float R_bound = 16.5;
  float b = dot(ro, rd);
  float c = dot(ro, ro) - R_bound * R_bound;
  float disc = b * b - c;
  if (disc < 0.0) discard;

  float tStart = max(0.0, -b - sqrt(disc));
  vec3 pos = ro + rd * tStart;
  vec3 dir = rd;

  vec3 hVec = cross(pos, dir);
  float h2 = dot(hVec, hVec);
  float bDist = sqrt(h2);

  vec3 diskCol = vec3(0.0);
  float T = 1.0;
  bool hitHorizon = false;
  float minR = 1e9;
  float coronaAccum = 0.0;

  float diskIn = 1.75;
  float diskOut = 13.5;

  for (int i = 0; i < 84; i++) {
    float r2 = dot(pos, pos);
    float r = sqrt(r2);
    minR = min(minR, r);
    if (r < 1.02) { hitHorizon = true; break; }
    if (r > R_bound + 0.6 && dot(pos, dir) > 0.0) break;

    float dt = clamp(r * 0.11, 0.045, 0.36);
    float invR5 = 1.0 / (r2 * r2 * r + 1e-5);
    vec3 acc = -1.5 * h2 * pos * invR5;
    dir = normalize(dir + acc * dt);
    pos += dir * dt;

    coronaAccum += exp(-r * 0.42) * dt * 0.022 * T;

    float hr = length(pos.xz);
    if (hr > diskIn && hr < diskOut) {
      float halfH = 0.24 + 0.095 * pow(max(0.0, hr - diskIn), 1.08);
      if (abs(pos.y) < halfH * 2.2) {
        float ny = abs(pos.y) / halfH;
        float coreVert = exp(-ny * ny * 3.0);
        float cloudVert = exp(-ny * 1.32) * 0.50;
        float vertProfile = coreVert + cloudVert;

        float tRad = clamp((hr - diskIn) / (diskOut - diskIn), 0.0, 1.0);
        float radProfile = smoothstep(0.0, 0.05, tRad) * pow(1.0 - smoothstep(0.16, 1.0, tRad), 1.32);

        float ang = atan(pos.z, pos.x);
        float omega = 0.52 / pow(hr, 1.15);
        float a1 = ang - uTime * omega + 3.8 * log(hr);
        float a2 = ang * 2.0 - uTime * omega * 1.55 + 6.1 * log(hr);
        float turb1 = fbm3(vec3(cos(a1) * hr * 0.38, pos.y * 1.7, sin(a1) * hr * 0.38));
        float turb2 = fbm3(vec3(cos(a2) * hr * 0.68, pos.y * 2.9 - uTime * 0.05, sin(a2) * hr * 0.68));
        float cloudStruct = smoothstep(0.20, 0.82, turb1 * 0.62 + turb2 * 0.48);

        float darkDust = smoothstep(0.50, 0.82, turb2) * smoothstep(0.18, 0.78, tRad) * smoothstep(0.18, 1.15, ny);
        float localDens = vertProfile * radProfile * (0.28 + 1.05 * cloudStruct);

        if (localDens > 0.003) {
          vec3 orbVel = normalize(vec3(-pos.z, 0.0, pos.x));
          float vMag = clamp(0.52 / sqrt(hr), 0.12, 0.46);
          float doppler = pow(clamp(1.0 + dot(orbVel, -dir) * vMag, 0.48, 1.72), 2.1);

          float temp = clamp((1.0 - tRad * 0.88) * (1.0 - ny * 0.38) * mix(0.75, 1.28, cloudStruct) * pow(doppler, 0.45), 0.0, 1.6);

          vec3 cDust  = vec3(0.16, 0.04, 0.01);
          vec3 cDeep  = vec3(0.84, 0.21, 0.03);
          vec3 cAmber = vec3(1.00, 0.54, 0.12);
          vec3 cGold  = vec3(1.00, 0.84, 0.52);
          vec3 cWhite = vec3(1.00, 0.98, 0.94);

          vec3 emitCol = mix(cDust, cDeep, smoothstep(0.05, 0.32, temp));
          emitCol = mix(emitCol, cAmber, smoothstep(0.28, 0.62, temp));
          emitCol = mix(emitCol, cGold, smoothstep(0.58, 0.95, temp));
          emitCol = mix(emitCol, cWhite, smoothstep(0.92, 1.42, temp));
          emitCol *= (1.0 - darkDust * 0.66);

          float stepSigma = localDens * dt * (1.42 + darkDust * 1.15);
          float stepTrans = exp(-stepSigma);
          float emitStrength = (1.60 + 1.35 * coreVert) * doppler;

          diskCol += T * (1.0 - stepTrans) * emitCol * emitStrength;
          T *= stepTrans;
          if (T < 0.012) break;
        }
      }
    }
  }

  float photonRing = hitHorizon ? 0.0 : exp(-pow((minR - 1.52) / 0.075, 2.0)) * 0.95 * T;
  diskCol += vec3(1.0, 0.91, 0.74) * photonRing;
  diskCol += vec3(1.0, 0.56, 0.18) * coronaAccum;

  vec3 bgCol = hitHorizon ? vec3(0.0) : sampleSky(normalize(dir), uTime);
  float diskAlpha = 1.0 - T;
  vec3 composite = acesToneMap(diskCol + T * bgCol);

  float lensBlend = smoothstep(8.5, 3.2, bDist);
  float outA = max(hitHorizon ? 1.0 : lensBlend, clamp(diskAlpha * 1.15 + coronaAccum * 1.5, 0.0, 1.0)) * uAlpha;
  if (outA < 0.004) discard;
  fragColor = vec4(composite * outA, outA);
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
uniform float uAlpha;
out vec4 fragColor;
${GLSL_NOISE}

vec3 acesMap(vec3 x) {
  return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0);
}
vec3 rotY(vec3 v, float a) {
  float c = cos(a), s = sin(a);
  return vec3(c * v.x + s * v.z, v.y, -s * v.x + c * v.z);
}
vec3 rotX(vec3 v, float a) {
  float c = cos(a), s = sin(a);
  return vec3(v.x, c * v.y - s * v.z, s * v.y + c * v.z);
}
float planetRingShadow(vec3 pr, vec3 lDir, float R) {
  float sb = dot(pr, lDir);
  if (sb >= 0.0) return 1.0;
  float perp2 = max(0.0, dot(pr, pr) - sb * sb);
  float perp = sqrt(perp2);
  return mix(0.07, 1.0, smoothstep(R * 0.94, R * 1.06, perp));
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
    col = acesMap(col);
    fragColor = vec4(col * uAlpha, clamp(core * 0.90, 0.0, 1.0) * uAlpha);
    return;
  }

  if (uQuality == 1 && uKind != 2) {
    float bQ = dot(ro, rd);
    vec3 clQ = ro + rd * max(0.0, -bQ);
    float dR = length(clQ) / R;
    if (uKind == 3) {
      float cQ3 = dot(ro, ro) - R * R;
      float discQ3 = bQ * bQ - cQ3;
      vec3 baseSpec = (uStatus == 4) ? vec3(0.46, 0.16, 0.14)
        : (uStatus == 3 || uStatus == 5) ? vec3(0.30, 0.32, 0.36)
        : (uStatus == 1) ? vec3(0.50, 0.64, 0.78)
        : (uStatus == 2) ? vec3(0.76, 0.78, 0.82)
        : vec3(0.84, 0.79, 0.68);
      vec3 goldSpec = (uStatus == 4) ? vec3(1.0, 0.34, 0.16)
        : (uStatus == 3 || uStatus == 5) ? vec3(0.50, 0.46, 0.40)
        : (uStatus == 1) ? vec3(0.56, 0.88, 1.0)
        : (uStatus == 2) ? vec3(0.95, 0.88, 0.68)
        : vec3(1.0, 0.86, 0.52);
      vec3 outC3 = vec3(0.0);
      float outA3 = 0.0;
      if (discQ3 > 0.0) {
        float tS3 = -bQ - sqrt(discQ3);
        vec3 N3 = normalize(ro + rd * tS3);
        vec3 V3 = -rd;
        float ndv3 = max(dot(N3, V3), 0.0);
        vec3 sideAxis3 = normalize(cross(V3, vec3(0.18, 0.96, 0.21)) + vec3(1e-4));
        float camAlign3 = dot(uLightDir, V3);
        vec3 effL3 = (camAlign3 > 0.76)
          ? normalize(mix(uLightDir, normalize(V3 * 0.58 + sideAxis3 * 0.81), smoothstep(0.76, 0.99, camAlign3)))
          : uLightDir;
        float ndl3 = dot(N3, effL3);
        float day3 = smoothstep(-0.14, 0.42, ndl3);
        float night3 = smoothstep(0.08, -0.24, ndl3);
        float limb3 = pow(ndv3, 0.52);
        float fres3 = pow(1.0 - ndv3, 3.0) * smoothstep(-0.20, 0.45, ndl3);
        float eqBand3 = exp(-abs(N3.y) * 14.0);
        float activeGlow = (uStatus == 3 || uStatus == 5) ? 0.14 : 1.0;
        outC3 = acesMap(
          baseSpec * (0.04 + 1.06 * day3 * (0.50 + 0.50 * limb3)) +
          goldSpec * (fres3 * 0.52 + eqBand3 * (0.16 * day3 + 0.34 * night3) * activeGlow)
        );
        outA3 = (uStatus == 5) ? 0.36 : 1.0;
      } else if (uStatus != 5) {
        float atmo3 = exp(-max(0.0, dR - 0.98) * 12.0) * (uStatus == 3 ? 0.18 : 0.38);
        outC3 = goldSpec * atmo3;
        outA3 = atmo3 * 0.45;
        if (dR > 1.32 && dR < 2.35) {
          float tiltN1 = abs(vQuad.y * 1.95 + vQuad.x * 0.48);
          float tiltN2 = abs(vQuad.y * 0.65 - vQuad.x * 1.75);
          float r1 = smoothstep(0.58, 0.24, tiltN1) * smoothstep(2.35, 1.88, dR) * smoothstep(1.32, 1.46, dR) * (uStatus == 3 ? 0.22 : 0.48);
          float r2 = smoothstep(0.24, 0.08, tiltN2) * exp(-pow((dR - 1.80) / 0.14, 2.0)) * (uStatus == 3 ? 0.12 : 0.34);
          float rSum = clamp(r1 + r2, 0.0, 0.72);
          outC3 += goldSpec * rSum;
          outA3 = max(outA3, rSum);
        }
      }
      if (max(max(outC3.r, outC3.g), max(outC3.b, outA3)) < 0.004) discard;
      fragColor = vec4(outC3 * uAlpha, clamp(outA3, 0.0, 1.0) * uAlpha);
      return;
    }
    float cQ = dot(ro, ro) - R * R;
    float discQ = bQ * bQ - cQ;
    vec3 outC = vec3(0.0);
    float outA = 0.0;
    if (uKind == 1) {
      vec3 sCol = (uStatus == 1) ? vec3(0.55, 0.78, 1.0) : (uStatus == 0) ? vec3(1.0, 0.88, 0.64) : (uStatus == 2) ? vec3(0.94, 0.96, 1.0) : vec3(0.35, 0.26, 0.22);
      float cor = exp(-max(0.0, dR - 0.92) * 3.8) * (uStatus == 3 ? 0.24 : 0.85);
      outC = sCol * cor;
      if (uRadius > 5.0) {
        float spk = (exp(-abs(vQuad.y) * 26.0) * exp(-abs(vQuad.x) * 2.6) + exp(-abs(vQuad.x) * 26.0) * exp(-abs(vQuad.y) * 2.6)) * (1.0 - min(1.0, dot(vQuad, vQuad))) * 0.36;
        outC += mix(sCol, vec3(1.0), 0.45) * spk;
      }
      if (discQ > 0.0) {
        float tS = -bQ - sqrt(discQ);
        vec3 N = normalize(ro + rd * tS);
        float limb = pow(max(dot(N, -rd), 0.0), 0.50);
        outC = acesMap(mix(sCol, vec3(1.0), limb * 0.65) * (0.75 + 0.85 * limb));
        outA = 1.0;
      }
    } else {
      vec3 baseTone = (uStatus == 4) ? vec3(0.85, 0.32, 0.16)
        : (uStatus == 3 || uStatus == 5) ? vec3(0.32, 0.34, 0.38)
        : (uArchetype == 2) ? vec3(0.24, 0.50, 0.78)
        : (uArchetype == 3) ? vec3(0.68, 0.78, 0.88)
        : vec3(0.78, 0.72, 0.60);
      if (discQ > 0.0) {
        float tS = -bQ - sqrt(discQ);
        vec3 N = normalize(ro + rd * tS);
        vec3 V = -rd;
        float ndv = max(dot(N, V), 0.0);
        vec3 sideAxis = normalize(cross(V, vec3(0.18, 0.96, 0.21)) + vec3(1e-4));
        float camAlign = dot(uLightDir, V);
        vec3 effL = (camAlign > 0.76)
          ? normalize(mix(uLightDir, normalize(V * 0.58 + sideAxis * 0.81), smoothstep(0.76, 0.99, camAlign)))
          : uLightDir;
        float ndl = dot(N, effL);
        float day = smoothstep(-0.14, 0.42, ndl);
        float limb = pow(ndv, 0.54);
        float fres = pow(1.0 - ndv, 3.0) * smoothstep(-0.20, 0.45, ndl);
        float spA = (uStatus == 5) ? 0.36 : 1.0;
        outC = acesMap(baseTone * (0.03 + 1.08 * day * (0.52 + 0.48 * limb)) + baseTone * fres * 0.42);
        outA = spA;
      } else if (uArchetype == 1 && uStatus != 3 && uStatus != 5 && dR > 1.38 && dR < 2.25) {
        float tiltN = abs(vQuad.y * 1.9 + vQuad.x * 0.4);
        float rHint = smoothstep(0.62, 0.30, tiltN) * smoothstep(2.25, 1.85, dR) * 0.35;
        outC = vec3(0.76, 0.74, 0.68) * rHint;
        outA = rHint;
      }
    }
    if (max(max(outC.r, outC.g), max(outC.b, outA)) < 0.004) discard;
    fragColor = vec4(outC * uAlpha, clamp(outA, 0.0, 1.0) * uAlpha);
    return;
  }

  if (uKind == 3) {
    float b3 = dot(ro, rd);
    float c3 = dot(ro, ro) - R * R;
    float disc3 = b3 * b3 - c3;
    bool hitSp3 = disc3 > 0.0;
    float tSp3 = hitSp3 ? (-b3 - sqrt(max(0.0, disc3))) : 1e9;
    if (tSp3 < 0.0) { hitSp3 = false; tSp3 = 1e9; }

    float tiltA3 = 0.32 + fract(uSeed * 0.23) * 0.30;
    float az3 = uSeed * 6.283185;
    vec3 pUp = normalize(vec3(sin(az3) * sin(tiltA3), cos(tiltA3), cos(az3) * sin(tiltA3)));
    vec3 pRef = abs(pUp.y) < 0.92 ? vec3(0.0, 1.0, 0.0) : vec3(1.0, 0.0, 0.0);
    vec3 pEast = normalize(cross(pRef, pUp));
    vec3 pNorth = cross(pUp, pEast);

    vec3 goldAccent = (uStatus == 4) ? vec3(1.0, 0.32, 0.14)
      : (uStatus == 3 || uStatus == 5) ? vec3(0.56, 0.52, 0.44)
      : (uStatus == 1) ? vec3(0.48, 0.84, 1.0)
      : (uStatus == 2) ? vec3(0.94, 0.88, 0.70)
      : vec3(1.0, 0.84, 0.46);
    vec3 atmoTint = (uStatus == 4) ? vec3(0.96, 0.30, 0.14)
      : (uStatus == 3 || uStatus == 5) ? vec3(0.46, 0.48, 0.54)
      : (uStatus == 1) ? vec3(0.36, 0.76, 1.0)
      : (uStatus == 2) ? vec3(0.76, 0.84, 0.96)
      : vec3(0.96, 0.82, 0.54);

    // Ring A: Primary equatorial gilded dust & graduated astrolabe ring
    vec3 r1Col = vec3(0.0);
    float r1Alpha = 0.0;
    float tR1 = 1e9;
    {
      float den1 = dot(rd, pUp);
      if (abs(den1) > 0.001) {
        float tr = -dot(ro, pUp) / den1;
        if (tr > 0.0) {
          vec3 pr = ro + rd * tr;
          float rr = length(pr) / R;
          if (rr > 1.38 && rr < 2.28) {
            float theta = atan(dot(pr, pNorth), dot(pr, pEast));
            float sh = planetRingShadow(pr, uLightDir, R);
            float ringlets = 0.55 + 0.45 * sin(rr * 58.0 + uSeed * 7.0) * cos(rr * 23.0);
            float gap1 = smoothstep(0.025, 0.055, abs(rr - 1.68));
            float gap2 = smoothstep(0.020, 0.048, abs(rr - 2.02));
            float edge = smoothstep(1.38, 1.47, rr) * smoothstep(2.28, 2.16, rr);
            float trackIn = exp(-pow((rr - 1.54) / 0.018, 2.0));
            float trackOut = exp(-pow((rr - 2.12) / 0.016, 2.0));
            float spinAng = theta - uTime * (uStatus == 1 ? 0.14 : 0.055);
            float ticks = 0.65 + 0.35 * smoothstep(0.2, 0.92, cos(spinAng * 24.0));
            float nodes = pow(max(0.0, cos(spinAng * 2.0)), 36.0) * trackOut;
            float dustDens = edge * gap1 * gap2 * (0.26 + 0.32 * ringlets);
            float trackDens = (trackIn * 0.72 + trackOut * 0.88) * ticks;

            if (uStatus == 4) {
              float broken = step(0.14, sin(theta * 3.0 + uSeed * 5.0));
              r1Col = acesMap(vec3(0.95, 0.28, 0.16) * (0.55 + 0.55 * ringlets + trackDens * 0.8) * (0.30 + 0.70 * sh));
              r1Alpha = clamp(dustDens + trackDens * 0.65, 0.0, 0.82) * broken;
            } else if (uStatus == 5) {
              r1Col = vec3(0.50, 0.52, 0.56) * (0.45 + 0.35 * ringlets) * sh;
              r1Alpha = clamp(dustDens + trackDens * 0.35, 0.0, 0.6) * 0.24;
            } else {
              float dimF = (uStatus == 3) ? 0.42 : 1.0;
              float selfGlow = (uStatus == 3) ? 0.06 : (uStatus == 1 ? 0.42 : 0.26);
              vec3 dustTone = mix(vec3(0.70, 0.66, 0.58), vec3(0.92, 0.88, 0.80), smoothstep(1.42, 2.18, rr));
              if (uStatus == 1) dustTone = mix(dustTone, vec3(0.58, 0.82, 0.98), 0.42);
              if (uStatus == 3) dustTone = vec3(0.44, 0.43, 0.42);
              vec3 cDust = dustTone * (0.48 + 0.52 * ringlets) * sh;
              vec3 cTrack = goldAccent * (0.85 * sh + selfGlow) + vec3(1.0, 0.96, 0.88) * nodes * (uStatus == 3 ? 0.0 : 1.15);
              float tWeight = clamp(trackDens / max(0.001, dustDens + trackDens), 0.0, 1.0);
              r1Col = acesMap(mix(cDust, cTrack, tWeight));
              r1Alpha = clamp(dustDens * 0.72 + trackDens * 0.82 + nodes * 0.35, 0.0, 0.88) * dimF;
            }
            tR1 = tr;
          }
        }
      }
    }

    // Ring B: Secondary inclined armillary meridian ring (slowly precessing)
    vec3 r2Col = vec3(0.0);
    float r2Alpha = 0.0;
    float tR2 = 1e9;
    if (uStatus != 5) {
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
            vec3 r2Ref = abs(ringN2.y) < 0.92 ? vec3(0.0, 1.0, 0.0) : vec3(1.0, 0.0, 0.0);
            vec3 r2U = normalize(cross(r2Ref, ringN2));
            vec3 r2V = cross(ringN2, r2U);
            float th2 = atan(dot(pr2, r2V), dot(pr2, r2U));
            float sh2 = planetRingShadow(pr2, uLightDir, R);
            float degTicks = 0.72 + 0.28 * smoothstep(0.1, 0.9, cos((th2 + uTime * 0.05) * 32.0));
            float bead2 = pow(max(0.0, cos((th2 + uTime * 0.05) * 2.0)), 48.0);
            float broken2 = (uStatus == 4) ? step(0.18, sin(th2 * 3.0 + uSeed * 2.0)) : 1.0;
            float dim2 = (uStatus == 3) ? 0.32 : 0.78;
            float glow2 = (uStatus == 3) ? 0.08 : (uStatus == 1 ? 0.45 : 0.28);
            r2Col = acesMap(goldAccent * (0.90 * sh2 + glow2) + vec3(1.0, 0.97, 0.90) * bead2 * (uStatus == 3 ? 0.0 : 0.95));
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
    float farGlint3 = exp(-pow(pxAng3 / 0.0022, 2.0)) * smoothstep(0.014, 0.003, angR3) * (uStatus == 3 || uStatus == 5 ? 0.36 : 0.95);
    vec3 outCol3 = mix(goldAccent, vec3(1.0, 0.96, 0.88), 0.35) * farGlint3;
    float outAlp3 = 0.0;
    if (uStatus != 3 && uStatus != 5) {
      float sunLimb3 = smoothstep(-0.18, 0.42, dot(normalize(closestPt3 + 1e-5), uLightDir));
      float thinHalo3 = exp(-max(0.0, distToRay3 - 0.98) * 13.5) * 0.52 * sunLimb3;
      outCol3 += atmoTint * thinHalo3;
    }

    // Back rings (behind planet sphere, depth-sorted farther-first)
    bool r1Back = r1Alpha > 0.008 && tR1 > tSp3;
    bool r2Back = r2Alpha > 0.008 && tR2 > tSp3;
    if (r1Back && r2Back) {
      if (tR1 > tR2) {
        outCol3 = r1Col * r1Alpha + outCol3 * (1.0 - r1Alpha);
        outAlp3 = r1Alpha + outAlp3 * (1.0 - r1Alpha);
        outCol3 = r2Col * r2Alpha + outCol3 * (1.0 - r2Alpha);
        outAlp3 = r2Alpha + outAlp3 * (1.0 - r2Alpha);
      } else {
        outCol3 = r2Col * r2Alpha + outCol3 * (1.0 - r2Alpha);
        outAlp3 = r2Alpha + outAlp3 * (1.0 - r2Alpha);
        outCol3 = r1Col * r1Alpha + outCol3 * (1.0 - r1Alpha);
        outAlp3 = r1Alpha + outAlp3 * (1.0 - r1Alpha);
      }
    } else if (r1Back) {
      outCol3 = r1Col * r1Alpha + outCol3 * (1.0 - r1Alpha);
      outAlp3 = r1Alpha + outAlp3 * (1.0 - r1Alpha);
    } else if (r2Back) {
      outCol3 = r2Col * r2Alpha + outCol3 * (1.0 - r2Alpha);
      outAlp3 = r2Alpha + outAlp3 * (1.0 - r2Alpha);
    }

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

      float eps3 = 0.028;
      float h0 = fbm(pLocal * 4.4 + uSeed * 3.7);
      float hx = fbm((pLocal + vec3(eps3, 0.0, 0.0)) * 4.4 + uSeed * 3.7);
      float hy = fbm((pLocal + vec3(0.0, eps3, 0.0)) * 4.4 + uSeed * 3.7);
      float hz = fbm((pLocal + vec3(0.0, 0.0, eps3)) * 4.4 + uSeed * 3.7);
      vec3 bumpN = normalize(pLocal - vec3(hx - h0, hy - h0, hz - h0) * 1.55);

      // Primary ring cast shadow onto planet surface
      float ringSurfShadow = 1.0;
      float lDotUp = dot(uLightDir, pUp);
      if (abs(lDotUp) > 0.002) {
        float tSh = -dot(hitP, pUp) / lDotUp;
        if (tSh > 0.0) {
          float rrSh = length(hitP + uLightDir * tSh) / R;
          if (rrSh > 1.38 && rrSh < 2.28) {
            float g1 = smoothstep(0.025, 0.055, abs(rrSh - 1.68));
            float g2 = smoothstep(0.020, 0.048, abs(rrSh - 2.02));
            float eSh = smoothstep(1.38, 1.47, rrSh) * smoothstep(2.28, 2.16, rrSh);
            ringSurfShadow = 1.0 - eSh * g1 * g2 * (uStatus == 3 || uStatus == 5 ? 0.25 : 0.52);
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
      } else if (uStatus == 3 || uStatus == 5) {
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
      vec3 lit3 = acesMap(surfCol + vec3(1.0, 0.96, 0.88) * spec + atmoScatter + emitCol);
      float spAlpha3 = (uStatus == 5) ? 0.34 : 1.0;

      outCol3 = lit3 * spAlpha3 + outCol3 * (1.0 - spAlpha3);
      outAlp3 = spAlpha3 + outAlp3 * (1.0 - spAlpha3);
    }

    // Front rings (in front of planet sphere, depth-sorted farther-first)
    bool r1Front = r1Alpha > 0.008 && tR1 < tSp3;
    bool r2Front = r2Alpha > 0.008 && tR2 < tSp3;
    if (r1Front && r2Front) {
      if (tR1 > tR2) {
        outCol3 = r1Col * r1Alpha + outCol3 * (1.0 - r1Alpha);
        outAlp3 = r1Alpha + outAlp3 * (1.0 - r1Alpha);
        outCol3 = r2Col * r2Alpha + outCol3 * (1.0 - r2Alpha);
        outAlp3 = r2Alpha + outAlp3 * (1.0 - r2Alpha);
      } else {
        outCol3 = r2Col * r2Alpha + outCol3 * (1.0 - r2Alpha);
        outAlp3 = r2Alpha + outAlp3 * (1.0 - r2Alpha);
        outCol3 = r1Col * r1Alpha + outCol3 * (1.0 - r1Alpha);
        outAlp3 = r1Alpha + outAlp3 * (1.0 - r1Alpha);
      }
    } else if (r1Front) {
      outCol3 = r1Col * r1Alpha + outCol3 * (1.0 - r1Alpha);
      outAlp3 = r1Alpha + outAlp3 * (1.0 - r1Alpha);
    } else if (r2Front) {
      outCol3 = r2Col * r2Alpha + outCol3 * (1.0 - r2Alpha);
      outAlp3 = r2Alpha + outAlp3 * (1.0 - r2Alpha);
    }

    if (max(max(outCol3.r, outCol3.g), max(outCol3.b, outAlp3)) < 0.004) discard;
    fragColor = vec4(outCol3 * uAlpha, clamp(outAlp3, 0.0, 1.0) * uAlpha);
    return;
  }

  float b = dot(ro, rd);
  float c = dot(ro, ro) - R * R;
  float disc = b * b - c;
  bool hitSphere = disc > 0.0;
  float tSphere = hitSphere ? (-b - sqrt(max(0.0, disc))) : 1e9;
  if (tSphere < 0.0) { hitSphere = false; tSphere = 1e9; }

  bool hasRing = (uArchetype == 1 || uStatus == 4) && uKind == 0 && uStatus != 3 && uStatus != 5;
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
          float sb = dot(pr, uLightDir);
          float sc = dot(pr, pr) - R * R;
          float inShadow = (sb < 0.0 && (sb * sb - sc) > 0.0) ? 0.06 : 1.0;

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
    vec3 starGlow = (uStatus == 1) ? vec3(0.45, 0.72, 1.0)
      : (uStatus == 0) ? vec3(1.0, 0.84, 0.58)
      : (uStatus == 2) ? vec3(0.92, 0.94, 0.98)
      : vec3(0.32, 0.24, 0.20);
    float gScale = (uStatus == 3) ? 0.22 : 0.92;
    float corona = exp(-max(0.0, distToRay - 0.94) * 3.8) * gScale;
    finalCol = starGlow * corona;
    if (uRadius > 5.0) {
      float spk = (exp(-abs(vQuad.y) * 26.0) * exp(-abs(vQuad.x) * 2.6) + exp(-abs(vQuad.x) * 26.0) * exp(-abs(vQuad.y) * 2.6)) * (1.0 - min(1.0, dot(vQuad, vQuad))) * 0.36;
      finalCol += mix(starGlow, vec3(1.0), 0.45) * spk;
    }
  } else {
    float camD = max(0.001, length(ro));
    float angR = R / camD;
    float pxAng = length(closestPt) / camD;
    vec3 glintCol = (uStatus == 4) ? vec3(1.0, 0.42, 0.24)
      : (uArchetype == 2) ? vec3(0.68, 0.84, 1.0)
      : (uArchetype == 3) ? vec3(0.84, 0.92, 1.0)
      : (uStatus == 3 || uStatus == 5) ? vec3(0.55, 0.58, 0.64)
      : vec3(0.95, 0.90, 0.80);
    float farGlint = exp(-pow(pxAng / 0.0022, 2.0)) * smoothstep(0.014, 0.003, angR) * (uStatus == 3 || uStatus == 5 ? 0.34 : 0.95);
    finalCol = glintCol * farGlint;

    if (uStatus != 3 && uStatus != 5) {
      float sunLimb = smoothstep(-0.18, 0.42, dot(normalize(closestPt + 1e-5), uLightDir));
      vec3 atmoCol = (uStatus == 4) ? vec3(0.95, 0.30, 0.16)
        : (uArchetype == 2 || uArchetype == 3) ? vec3(0.36, 0.68, 1.0)
        : vec3(0.82, 0.76, 0.64);
      float thinHalo = exp(-max(0.0, distToRay - 0.98) * 14.0) * 0.45 * sunLimb;
      finalCol += atmoCol * thinHalo;
    }
  }

  if (ringAlpha > 0.01 && tRing > tSphere) {
    finalCol = ringCol * ringAlpha + finalCol * (1.0 - ringAlpha);
    finalAlpha = ringAlpha + finalAlpha * (1.0 - ringAlpha);
  }

  if (hitSphere) {
    vec3 hitP = ro + rd * tSphere;
    vec3 N = normalize(hitP);
    vec3 V = -rd;
    float rotAng = uTime * (uKind == 1 ? 0.02 : 0.035) + uSeed * 6.28;
    vec3 pLocal = rotY(N, rotAng);
    vec3 L_loc = rotY(uLightDir, rotAng);
    vec3 V_loc = rotY(V, rotAng);

    vec3 lit = vec3(0.5);
    float sphereAlpha = 1.0;

    if (uKind == 1) {
      float gran = fbm(pLocal * 6.2 + vec3(uTime * 0.05, -uTime * 0.04, uSeed));
      float flareN = fbm(pLocal * 12.0 - vec3(uTime * 0.07));
      float ndv = max(dot(N, V), 0.0);
      float limb = pow(ndv, 0.48);
      if (uStatus == 3 || uStatus == 5) {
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
      lit = acesMap(lit);
    } else {
      float eps = 0.03;
      float h0 = fbm(pLocal * 4.2 + uSeed * 3.1);
      float hx = fbm((pLocal + vec3(eps, 0.0, 0.0)) * 4.2 + uSeed * 3.1);
      float hy = fbm((pLocal + vec3(0.0, eps, 0.0)) * 4.2 + uSeed * 3.1);
      float hz = fbm((pLocal + vec3(0.0, 0.0, eps)) * 4.2 + uSeed * 3.1);
      vec3 grad = vec3(hx - h0, hy - h0, hz - h0);
      vec3 bumpN = normalize(pLocal - grad * 1.45);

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
      } else if (uStatus == 3 || uStatus == 5) {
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
      lit = acesMap(surfCol + vec3(1.0, 0.97, 0.92) * spec + atmoScatter + emitCol);
      sphereAlpha = (uStatus == 5) ? 0.34 : 1.0;
    }

    finalCol = lit * sphereAlpha + finalCol * (1.0 - sphereAlpha);
    finalAlpha = sphereAlpha + finalAlpha * (1.0 - sphereAlpha);
  }

  if (ringAlpha > 0.01 && tRing < tSphere) {
    finalCol = ringCol * ringAlpha + finalCol * (1.0 - ringAlpha);
    finalAlpha = ringAlpha + finalAlpha * (1.0 - ringAlpha);
  }

  if (max(max(finalCol.r, finalCol.g), max(finalCol.b, finalAlpha)) < 0.004) discard;
  fragColor = vec4(finalCol * uAlpha, clamp(finalAlpha, 0.0, 1.0) * uAlpha);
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
void main() { fragColor = vCol; }`;

export const SHADER_SOURCES = {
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
