#version 450

// [DELTA 2026-10-14] HQAA - PASE 2: CALCULO DE PESOS DE MEZCLA (SMAA).
// Port fiel de HQAALBlendingWeightCalculationPS (HQAALite.fx:1441-1470) + los helpers
// SMAA (HQAALite.fx:1071-1257). Usa las DOS LUTs de SMAA:
//   AreaTex   (160x560) -> area lookup   (el tamano esta en AREATEX_TEXEL = 1/(160,560))
//   SearchTex (64x16)   -> patron search (SEARCHTEX_SIZE_PACKED = (64,16))
// Ambos tamanos coinciden con las texturas que bajamos (verificado por dimension real).
//
// SALIDA RGBA8: rg = pesos HORIZONTALES, ba = pesos VERTICALES.
//
// DIFERENCIAS de forma vs el HLSL (documentadas para no confundir con un error de port):
//   - `tex2Dlodoffset(tex, coord, off)` -> helper local `texOff(tex, coord, off, rcp)`, que
//     hace texture(coord + off*rcp): es la forma del SMAA de referencia.
//   - Los `offset[3]` que ReShade pasa por interpolador (VS, linea 1329-1344) se calculan aca
//     como uniformes (Offsets: xy = offset0.xy, zw = offset0.zw; Offsets2: ...).
//   - `HQAAMovc` -> if inline.

layout(binding = 0) uniform UBO {
    // x = 1/width, y = 1/height, z = enable, w = reserved
    vec4 DepthEdgeParams;
    // x = searchRadius (iteraciones), y = corners (0..1), z = areaRangeDiag, w = reserved
    vec4 DepthEdgeKernel;
    // NOTA: los offsets de SMAA (HQAA lineas 1336-1343) los INTERPOLA el VS de HQAA => son
    // por-pixel, NO pueden ser uniformes. Se calculan inline en main() desde texCoord + rcp.
};

layout(binding = 1) uniform sampler2D EdgesSampler;   // mapa de bordes (RGBA8 del pase 1)
layout(binding = 2) uniform sampler2D AreaSampler;    // AreaTex
layout(binding = 3) uniform sampler2D SearchSampler;  // SearchTex

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

// ---------------------------------------------------------------- helpers SMAA

vec2 texOff(sampler2D tex, vec2 coord, ivec2 off, vec2 rcp) {
    return texture(tex, coord + vec2(off) * rcp).rg;
}

float decodeDiagBilinearAccess(float e) {
    return round(e * abs(5.0 * e - 5.0 * 0.75));
}

// 5*e*(e-0.75) en magnitud + round => separa los canales del fetch bilineal diagonal.
vec4 decodeDiagBilinearAccess(vec4 e) {
    return vec4(decodeDiagBilinearAccess(e.x), decodeDiagBilinearAccess(e.y),
                decodeDiagBilinearAccess(e.z), decodeDiagBilinearAccess(e.w));
}

vec2 searchDiag(sampler2D edgesTex, vec2 texcoord, vec2 dir, vec2 rcp, out vec2 e) {
    vec4 coord = vec4(texcoord, -1.0, 1.0);
    vec3 t = vec3(rcp, 1.0);
    int guard = 0;
    while (coord.z < 20.0 && guard < 32) {
        coord.xyz = t * vec3(dir, 1.0) + coord.xyz;
        e = texture(edgesTex, coord.xy).rg;
        coord.w = dot(e, vec2(0.5));
        if (coord.w < 0.9) break;
        guard++;
    }
    return coord.zw;
}

vec2 areaDiag(sampler2D areaTex, vec2 dist, vec2 e, vec2 rcp, float areaRangeDiag) {
    vec2 texcoord = vec2(areaRangeDiag) * e + dist;
    texcoord = vec2(1.0 / 160.0, 1.0 / 560.0) * texcoord + 0.5 * vec2(1.0 / 160.0, 1.0 / 560.0);
    texcoord.x += 0.5;
    return texture(areaTex, texcoord).rg;
}

vec2 calculateDiagWeights(sampler2D edgesTex, sampler2D areaTex, vec2 texcoord, vec2 e,
                          vec2 rcp, float areaRangeDiag) {
    vec2 weights = vec2(0.0);
    vec2 end;
    vec4 d;

    vec2 sd = searchDiag(edgesTex, texcoord, vec2(1.0, -1.0), rcp, end);
    d.y = sd.x;
    d.w = sd.y;
    d.x = 0.0;
    d.z = 0.0;

    if (e.r > 0.0) {
        sd = searchDiag(edgesTex, texcoord, vec2(-1.0, 1.0), rcp, end);
        d.x = sd.x;
        d.z = sd.y;
        d.x += (end.y > 0.9) ? 1.0 : 0.0;
    }

    if (d.x + d.y > 2.0) {
        vec4 coords = vec4(-d.x + 0.25, d.x, d.y, -d.y - 0.25) * rcp.xyxy + texcoord.xyxy;
        // El HLSL hace: c.xy = fetch(...).rg ; c.zw = fetch(...).rg ; c.yxwz = decode(c)
        // El swizzle `c.yxwz = f(c)` intercambia DENTRO de cada par => c.x=f(g1) c.y=f(r1)
        // c.z=f(g2) c.w=f(r2). Portado explicitamente para no depender del orden.
        vec4 c;
        vec2 cxy = texOff(edgesTex, coords.xy, ivec2(-1, 0), rcp);
        vec2 czw = texOff(edgesTex, coords.zw, ivec2(1, 0), rcp);
        c.x = decodeDiagBilinearAccess(cxy.y);
        c.y = decodeDiagBilinearAccess(cxy.x);
        c.z = decodeDiagBilinearAccess(czw.y);
        c.w = decodeDiagBilinearAccess(czw.x);

        vec2 cc = 2.0 * c.xz + c.yw;
        if (d.z >= 0.9) cc.x = 0.0;
        if (d.w >= 0.9) cc.y = 0.0;
        weights += areaDiag(areaTex, d.xy, cc, rcp, areaRangeDiag);
    }

    sd = searchDiag(edgesTex, texcoord, vec2(-1.0, -1.0), rcp, end);
    d.x = sd.x;
    d.z = sd.y;
    d.y = 0.0;
    d.w = 0.0;

    if (texture(edgesTex, texcoord + vec2(rcp.x, 0.0)).r > 0.0) {
        sd = searchDiag(edgesTex, texcoord, vec2(1.0, 1.0), rcp, end);
        d.y = sd.x;
        d.w = sd.y;
        d.y += (end.y > 0.9) ? 1.0 : 0.0;
    }

    if (d.x + d.y > 2.0) {
        vec4 coords = vec4(-d.x, -d.x, d.y, d.y) * rcp.xyxy + texcoord.xyxy;
        // HLSL: c.x = fetch(...).g ; c.y = fetch(...).r ; c.zw = fetch(...).gr  (c.z=g, c.w=r)
        vec4 c;
        c.x = texOff(edgesTex, coords.xy, ivec2(-1, 0), rcp).y;
        c.y = texOff(edgesTex, coords.xy, ivec2(0, -1), rcp).x;
        vec2 czw = texOff(edgesTex, coords.zw, ivec2(1, 0), rcp);
        c.z = czw.y;
        c.w = czw.x;
        vec2 cc = 2.0 * c.xz + c.yw;
        if (d.z >= 0.9) cc.x = 0.0;
        if (d.w >= 0.9) cc.y = 0.0;
        vec2 w = areaDiag(areaTex, d.xy, cc, rcp, areaRangeDiag);
        weights += vec2(w.y, w.x);
    }

    return weights;
}

float searchLength(sampler2D searchTex, vec2 e, float offset) {
    vec2 scale = vec2(66.0, 33.0) * vec2(0.5, -1.0);
    vec2 bias = vec2(66.0, 33.0) * vec2(offset, 1.0);
    scale += vec2(-1.0, 1.0);
    bias += vec2(0.5, -0.5);
    scale /= vec2(64.0, 16.0);
    bias /= vec2(64.0, 16.0);
    return texture(searchTex, scale * e + bias).r;
}

float searchXLeft(sampler2D edgesTex, sampler2D searchTex, vec2 texcoord, vec2 rcp, float end) {
    vec2 e = vec2(0.0, 1.0);
    int guard = 0;
    while (texcoord.x > end && guard < 64) {
        e = texture(edgesTex, texcoord).rg;
        texcoord = -vec2(2.0, 0.0) * rcp + texcoord;
        if (e.r > 0.0) break;
        guard++;
    }
    float offset = -(255.0 / 127.0) * searchLength(searchTex, e, 0.0) + 3.25;
    return rcp.x * offset + texcoord.x;
}

float searchXRight(sampler2D edgesTex, sampler2D searchTex, vec2 texcoord, vec2 rcp, float end) {
    vec2 e = vec2(0.0, 1.0);
    int guard = 0;
    while (texcoord.x < end && guard < 64) {
        e = texture(edgesTex, texcoord).rg;
        texcoord = vec2(2.0, 0.0) * rcp + texcoord;
        if (e.r > 0.0) break;
        guard++;
    }
    float offset = -(255.0 / 127.0) * searchLength(searchTex, e, 0.5) + 3.25;
    return -rcp.x * offset + texcoord.x;
}

float searchYUp(sampler2D edgesTex, sampler2D searchTex, vec2 texcoord, vec2 rcp, float end) {
    vec2 e = vec2(1.0, 0.0);
    int guard = 0;
    while (texcoord.y > end && guard < 64) {
        e = texture(edgesTex, texcoord).rg;
        texcoord = -vec2(0.0, 2.0) * rcp + texcoord;
        if (e.g > 0.0) break;
        guard++;
    }
    float offset = -(255.0 / 127.0) * searchLength(searchTex, vec2(e.y, e.x), 0.0) + 3.25;
    return rcp.y * offset + texcoord.y;
}

float searchYDown(sampler2D edgesTex, sampler2D searchTex, vec2 texcoord, vec2 rcp, float end) {
    vec2 e = vec2(1.0, 0.0);
    int guard = 0;
    while (texcoord.y < end && guard < 64) {
        e = texture(edgesTex, texcoord).rg;
        texcoord = vec2(0.0, 2.0) * rcp + texcoord;
        if (e.g > 0.0) break;
        guard++;
    }
    float offset = -(255.0 / 127.0) * searchLength(searchTex, vec2(e.y, e.x), 0.5) + 3.25;
    return -rcp.y * offset + texcoord.y;
}

vec2 area(sampler2D areaTex, vec2 dist, float e1, float e2) {
    vec2 texcoord = vec2(16.0) * (4.0 * vec2(e1, e2)) + dist;
    texcoord = vec2(1.0 / 160.0, 1.0 / 560.0) * texcoord + 0.5 * vec2(1.0 / 160.0, 1.0 / 560.0);
    return texture(areaTex, texcoord).rg;
}

void detectHorizontalCornerPattern(sampler2D edgesTex, inout vec2 weights, vec4 texcoord,
                                   vec2 d, vec2 rcp, float corners) {
    vec2 leftRight = step(d.xy, d.yx);
    vec2 rounding = (1.0 - corners) * leftRight;

    vec2 factor = vec2(1.0);
    factor.x -= rounding.x * texOff(edgesTex, texcoord.xy, ivec2(0, 1), rcp).x;
    factor.x -= rounding.y * texOff(edgesTex, texcoord.zw, ivec2(1, 1), rcp).x;
    factor.y -= rounding.x * texOff(edgesTex, texcoord.xy, ivec2(0, -2), rcp).x;
    factor.y -= rounding.y * texOff(edgesTex, texcoord.zw, ivec2(1, -2), rcp).x;

    weights *= clamp(factor, 0.0, 1.0);
}

void detectVerticalCornerPattern(sampler2D edgesTex, inout vec2 weights, vec4 texcoord,
                                 vec2 d, vec2 rcp, float corners) {
    vec2 leftRight = step(d.xy, d.yx);
    vec2 rounding = (1.0 - corners) * leftRight;

    vec2 factor = vec2(1.0);
    factor.x -= rounding.x * texOff(edgesTex, texcoord.xy, ivec2(1, 0), rcp).y;
    factor.x -= rounding.y * texOff(edgesTex, texcoord.zw, ivec2(1, 1), rcp).y;
    factor.y -= rounding.x * texOff(edgesTex, texcoord.xy, ivec2(-2, 0), rcp).y;
    factor.y -= rounding.y * texOff(edgesTex, texcoord.zw, ivec2(-2, 1), rcp).y;

    weights *= clamp(factor, 0.0, 1.0);
}

// ---------------------------------------------------------------------- main

void main() {
    if (DepthEdgeParams.z < 0.5) {
        fragColor = vec4(0.0);
        return;
    }

    vec2 rcp = vec2(DepthEdgeParams.x, DepthEdgeParams.y);
    vec2 size = vec2(1.0 / max(rcp.x, 1.0e-9), 1.0 / max(rcp.y, 1.0e-9));
    float searchRadius = DepthEdgeKernel.x;
    float corners = DepthEdgeKernel.y;
    float areaRangeDiag = DepthEdgeKernel.z;

    // Offsets de SMAA calculados INLINE (el VS de HQAA los interpola por-pixel, lineas 1336-1343).
    vec4 off0 = texCoord.xyxy + rcp.xyxy * vec4(-0.25, -0.125, 1.25, -0.125);
    vec4 off1 = texCoord.xyxy + rcp.xyxy * vec4(-0.125, -0.25, -0.125, 1.25);
    vec4 off2 = rcp.xxyy * (vec2(-2.0, 2.0).xyxy * searchRadius) + vec4(off0.xz, off1.yw);

    vec4 weights = vec4(0.0);
    vec2 e = texture(EdgesSampler, texCoord).rg;
    vec2 diagWeights = vec2(0.0);

    if (e.x > 0.0 && e.y > 0.0) {
        diagWeights = calculateDiagWeights(EdgesSampler, AreaSampler, texCoord, e, rcp, areaRangeDiag);
        weights.rg = diagWeights;
    }

    if (e.g > 0.0) {
        vec3 coords = vec3(
                searchXLeft(EdgesSampler, SearchSampler, off0.xy, rcp, off2.x),
                off1.y,
                searchXRight(EdgesSampler, SearchSampler, off0.zw, rcp, off2.y));
        float e1 = texture(EdgesSampler, coords.xy).r;
        // d = |texel del extremo - centro| en TEXELES (el HLSL usa SM_BUFFERINFO.zz = ancho).
        vec2 d = abs(coords.xz * size - texCoord * size);
        float e2 = texture(EdgesSampler, vec2(coords.z, coords.y) + vec2(rcp.x, 0.0)).r;
        vec2 w = area(AreaSampler, sqrt(d), e1, e2);
        weights.rg = max(w, diagWeights);
        vec4 c4 = vec4(coords.x, texCoord.y, coords.z, texCoord.y);
        detectHorizontalCornerPattern(EdgesSampler, weights.rg, c4, d, rcp, corners);
    }

    if (e.r > 0.0) {
        vec3 coords = vec3(
                off0.x,
                searchYUp(EdgesSampler, SearchSampler, off1.xy, rcp, off2.z),
                searchYDown(EdgesSampler, SearchSampler, off1.zw, rcp, off2.w));
        float e1 = texture(EdgesSampler, coords.xy).g;
        vec2 d = abs(coords.yz * size - texCoord * size);
        float e2 = texture(EdgesSampler, vec2(coords.x, coords.z) + vec2(0.0, rcp.y)).g;
        weights.ba = area(AreaSampler, sqrt(d), e1, e2);
        vec4 c4 = vec4(texCoord.x, coords.y, texCoord.x, coords.z);
        detectVerticalCornerPattern(EdgesSampler, weights.ba, c4, d, rcp, corners);
    }

    fragColor = weights;
}
