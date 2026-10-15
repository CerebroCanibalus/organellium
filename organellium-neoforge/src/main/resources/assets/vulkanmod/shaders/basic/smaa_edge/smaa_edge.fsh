#version 450

// [DELTA 2026-10-14] HQAA - PASE 1: DETECCION DE BORDES (SMAA "hybrid" de HQAA).
// Port fiel de HQAALHybridEdgeDetectionPS (HQAALite.fx:1363-1438).
//
// DIFERENCIA CLAVE vs el SMAA stock: en vez de luma pura usa `chromadelta` (el delta medio
// por canal) => detecta bordes tambien en cambios de CROMA con luma parecida. De ahi el
// nombre "Hybrid".
//
// SALIDA RGBA8 (el contrato que consume el resto de la cadena):
//   rg = mapa de bordes (H en r, V en g)
//   b  = luma local (L)        -> lo usa el pase de Hysteresis
//   a  = UMBRAL DE BORDE       -> ESTE es el valor que el FXAA de HQAA lee como su umbral
//                                 (la linea que hace a HQAA "HQAA"; ver fxaa.fsh)
//
// Sin HDR: ConditionalDecode/Encode son IDENTIDAD con HqaaOutputMode==0, asi que se omiten.

layout(binding = 0) uniform UBO {
    // x = 1/width, y = 1/height, z = enable, w = edgeThreshold (base)
    vec4 DepthEdgeParams;
    // x = dynamicRange (0..1), y = lowLumaThreshold, z = smallestColorStep, w = reserved
    vec4 DepthEdgeKernel;
};

layout(binding = 1) uniform sampler2D ColorSampler;

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

const vec3 LUMA_REF = vec3(0.2126, 0.7152, 0.0722);
const vec3 AVERAGE_REF = vec3(0.333333);

// Delta medio por canal (el "hybrid" de HQAA).
float chromadelta(vec3 a, vec3 b) {
    return dot(abs(a - b), AVERAGE_REF);
}

// Operadores logicos sin bitwise (helpers de HQAA).
float lxor(float x, float y) {
    return ((x == 0.0) != (y == 0.0)) ? x + y : 0.0;
}
float lnand(float x, float y) {
    return (y == 0.0) ? x : 0.0;
}

void main() {
    vec2 rcp = vec2(DepthEdgeParams.x, DepthEdgeParams.y);

    if (DepthEdgeParams.z < 0.5) {
        fragColor = vec4(0.0);
        return;
    }

    float baseThreshold = DepthEdgeParams.w;
    float dynamicRange = DepthEdgeKernel.x;
    float lowLumaThreshold = DepthEdgeKernel.y;
    float smallestColorStep = DepthEdgeKernel.z;

    vec3 middle = texture(ColorSampler, texCoord).rgb;
    vec2 diagStep = rcp * 0.70710678;

    float L = dot(middle, LUMA_REF);

    vec3 scan = texture(ColorSampler, texCoord - vec2(0.0, rcp.y)).rgb;
    float dTop = chromadelta(middle, scan);
    float lTop = dot(scan, LUMA_REF);
    scan = texture(ColorSampler, texCoord - vec2(rcp.x, 0.0)).rgb;
    float dLeft = chromadelta(middle, scan);
    float lLeft = dot(scan, LUMA_REF);
    scan = texture(ColorSampler, texCoord + vec2(rcp.x, 0.0)).rgb;
    float dRight = chromadelta(middle, scan);
    float lRight = dot(scan, LUMA_REF);
    scan = texture(ColorSampler, texCoord + vec2(0.0, rcp.y)).rgb;
    float dBottom = chromadelta(middle, scan);
    float lBottom = dot(scan, LUMA_REF);
    scan = texture(ColorSampler, texCoord - diagStep).rgb;
    float dTopLeft = chromadelta(middle, scan);
    float lTopLeft = dot(scan, LUMA_REF);
    scan = texture(ColorSampler, texCoord + diagStep).rgb;
    float dBottomRight = chromadelta(middle, scan);
    float lBottomRight = dot(scan, LUMA_REF);
    scan = texture(ColorSampler, texCoord + vec2(diagStep.x, -diagStep.y)).rgb;
    float dTopRight = chromadelta(middle, scan);
    float lTopRight = dot(scan, LUMA_REF);
    scan = texture(ColorSampler, texCoord + vec2(-diagStep.x, diagStep.y)).rgb;
    float dBottomLeft = chromadelta(middle, scan);
    float lBottomLeft = dot(scan, LUMA_REF);

    // Umbral ADAPTATIVO: baja en zonas oscuras (evita falsos positivos en sombras).
    float lAvg = sqrt(L * clamp((lLeft + lTop + lRight + lBottom
            + lTopLeft + lTopRight + lBottomLeft + lBottomRight) / 8.0,
            smallestColorStep, 1.0));
    float rangeMult = 1.0 - log2(1.0 + clamp(log2(1.0 + lAvg), 0.0, lowLumaThreshold)
            / max(lowLumaThreshold, 1.0e-5));
    float edgeThreshold = baseThreshold - rangeMult * (dynamicRange * baseThreshold);

    // delta (H/V): x=izq y=arriba z=der w=abajo ; diagdelta: r=TL g=BL b=TR a=BR
    vec4 delta = step(vec4(edgeThreshold), vec4(dLeft, dTop, dRight, dBottom));
    vec4 diagDelta = step(vec4(edgeThreshold), vec4(dTopLeft, dBottomLeft, dTopRight, dBottomRight));

    float fullDiag = lxor(diagDelta.r * diagDelta.a, diagDelta.g * diagDelta.b);
    float nearDiag1 = clamp(lnand(diagDelta.b * delta.z * delta.w, diagDelta.a)
            + lnand(diagDelta.g * delta.x * delta.y, diagDelta.r), 0.0, 1.0);
    float nearDiag2 = clamp(lnand(diagDelta.a * delta.z * delta.y, diagDelta.b)
            + lnand(diagDelta.r * delta.x * delta.w, diagDelta.g), 0.0, 1.0);
    float nearDiag3 = clamp(lnand(diagDelta.b * delta.y * delta.x, diagDelta.r)
            + lnand(diagDelta.g * delta.w * delta.z, diagDelta.a), 0.0, 1.0);
    float nearDiag4 = clamp(lnand(diagDelta.r * delta.y * delta.z, diagDelta.b)
            + lnand(diagDelta.a * delta.w * delta.x, diagDelta.g), 0.0, 1.0);
    float nearDiag = lxor(lxor(nearDiag1, nearDiag2), lxor(nearDiag3, nearDiag4));

    vec2 hvEdges = clamp(vec2(delta.x + delta.z, delta.y + delta.w), 0.0, 1.0);

    vec2 edges = vec2(nearDiag);
    if (edges.x == 0.0 && edges.y == 0.0) {
        edges = hvEdges;
    }
    if (edges.x == 0.0 && edges.y == 0.0) {
        edges = vec2(fullDiag);
    }

    fragColor = vec4(edges, L, edgeThreshold);
}
