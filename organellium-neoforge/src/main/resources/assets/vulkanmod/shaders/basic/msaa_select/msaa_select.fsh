#version 450

// [DELTA v17] Resolve AA por MSAA + GAA con GATE de profundidad (ON por defecto).
//
// PRODUCTO (escalera del menu, AaOptions): Off = sin AA | Bajo = MSAA 2x | Alto = MSAA 4x.
// El resolve corre en el limite de la GUI (post-mano) => mundo + mano con AA, GUI nitida.
//
// COMO FUNCIONA (diseno final 2026-10-14, tras las 3 mediciones del General):
//  1) El CLASIFICADOR (binding 3, depth resuelta 1x) decide POR PIXEL si hay borde real:
//     silueta (terreno con vecino cielo) o escalon >= edgeBlocksLow bloques (2da
//     diferencia de 1/dist escalada por z^2 => paso en bloques; el ruido de cuantizacion
//     del D24 tambien escala con z^2 y lo cubre el piso CURV_NOISE = DepthEdgeParams.w).
//  2) Borde real => PROMEDIO de las N muestras (DepthEdgeParams.x = 1): el AA clasico,
//     suave; en los bordes alpha de las hojas (cutout) entrega el blend correcto.
//  3) Sin borde (costura coplanar, escalon de 1 bloque, terreno liso) => el pixel queda
//     INTACTO (sample 0): ni mezcla ni dither => los bloques se quedan NITIDOS
//     (regla de oro: NO se aliasean bloques individuales).
//
// POR QUE NO "SELECCION GAA" SIN GATE (medido, no teorico): sin un downsample que la
// promedie, la seleccion deja un dither a escala de PIXEL ENTERO (en SSAA lo promedia el
// present; en MSAA no hay) => rejilla sobre los bloques y dientes de sierra dentro de las
// hojas. Y el promedio SIN gate deja banda de medio valor en CADA escalon de 1 bloque.
// Por eso el gate es el mecanismo que cumple a la vez "sin rejilla" + "hojas/cumulos
// suaves".
//
// Overrides: -Dorganellium.render.depthEdgeAA=false (opt-out => promedia en TODO),
//   -Dorganellium.render.depthEdgeAA.response=select (respuesta GAA pura, A/B).
// Debug (-Dorganellium.render.depthEdgeAA.debug=...): 1 mask | 2 delta | 3 blur (escala
//   de color calibrada: magenta=silueta; azul .125 cian .25 verde .5 amarillo 1 naranja 2
//   rojo >=4 bloques) | 4 depth | 5 spread.

layout(binding = 0) uniform UBO {
    // x = enable (0 off, 1 PROMEDIO, 2 SELECCION), y = edgeBlocksLow, z = edgeBlocksHigh,
    // w = CURV_NOISE (piso de cuantizacion D24 del clasificador)
    vec4 DepthEdgeParams;
    // x = A, y = B (dist_bloques = B/(d-A)), z = debug, w = SKY DEPTH (umbral de cielo)
    vec4 DepthEdgeProj;
    // x = nSamples, y = dither (0 ruido blanco / 1 IGN), z = phase, w = GATE (0 off / 1 on)
    vec4 DepthEdgeKernel;
    mat4 FogInvMVPMat;
    mat4 FogPrevMVP;
    vec3 FogCameraPos;
    vec3 FogPrevCameraPos;
};

layout(binding = 1) uniform sampler2DMS MsaaColor;    // muestras de color
layout(binding = 2) uniform sampler2DMS MsaaDepth;    // muestras de PROFUNDIDAD (debug 5)
layout(binding = 3) uniform sampler2D ResolvedDepth;  // depth resuelta 1x (clasificador)

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

float rand3dTo1d(vec3 value, vec3 dotDir) {
    vec3 smallValue = sin(value);
    float random = dot(smallValue, dotDir);
    return fract(sin(random) * 143758.5453);
}

float ign(vec2 px) {
    return fract(52.9829189 * fract(dot(px, vec2(0.06711056, 0.00583715))));
}

// Escala de color de calibracion (log2): azul 0.125 | cian 0.25 | verde 0.5 |
// amarillo 1 | naranja 2 | rojo >= 4 (unidades de bloque).
vec3 colorScale(float v) {
    float lv = clamp((log2(max(v, 1.0e-3)) + 3.0) / 6.0, 0.0, 1.0);
    if (lv < 0.3333) {
        return mix(vec3(0.0, 0.0, 1.0), vec3(0.0, 1.0, 1.0), lv * 3.0);
    } else if (lv < 0.6666) {
        return mix(vec3(0.0, 1.0, 1.0), vec3(1.0, 1.0, 0.0), (lv - 0.3333) * 3.0);
    }
    return mix(vec3(1.0, 1.0, 0.0), vec3(1.0, 0.0, 0.0), (lv - 0.6666) * 3.0);
}

// Respuesta en un borde APROBADO: PROMEDIO (default) o SELECCION (override de A/B).
vec3 resolvePixel(ivec2 px, int n) {
    if (DepthEdgeParams.x > 1.5) {
        // SELECCION: dither del autor con la fase TEMPORAL del frame en el hash.
        float phase = DepthEdgeKernel.z;
        int dither = int(DepthEdgeKernel.y + 0.5);
        vec3 screenCoords = vec3(floor(gl_FragCoord.x) + 0.5, phase, floor(gl_FragCoord.y) + 0.5);
        float d = (dither == 1)
                ? ign(gl_FragCoord.xy + phase * 5.0)
                : rand3dTo1d(screenCoords, vec3(12.9898, 78.233, 37.719));
        int s = int(d * float(n)) % n;
        return texelFetch(MsaaColor, px, s).rgb;
    }

    // PROMEDIO (default): el AA clasico sobre las N muestras.
    vec3 acc = vec3(0.0);
    for (int i = 0; i < 4; i++) {
        if (i >= n) {
            break;
        }
        acc += texelFetch(MsaaColor, px, i).rgb;
    }
    return acc / float(n);
}

void main() {
    ivec2 px = ivec2(gl_FragCoord.xy);
    int n = max(1, int(DepthEdgeKernel.x + 0.5));
    int dbg = int(DepthEdgeProj.z + 0.5);

    vec3 color0 = texelFetch(MsaaColor, px, 0).rgb;

    // Kill-switch: sin AA (Off del menu / taaActive apagado).
    if (DepthEdgeParams.x < 0.5) {
        fragColor = vec4(color0, 1.0);
        return;
    }

    bool gate = DepthEdgeKernel.w > 0.5;

    // Opt-out del gate: respuesta en TODO el cuadro (el PROMEDIO ahi es el resolve MSAA
    // clasico: suave pero con banda de medio valor en cada escalon de 1 bloque).
    if (!gate && dbg == 0) {
        fragColor = vec4(resolvePixel(px, n), 1.0);
        return;
    }

    // ---------------- clasificador sobre la depth resuelta 1x ----------------
    float A = DepthEdgeProj.x;
    float B = DepthEdgeProj.y;

    ivec2 size = textureSize(ResolvedDepth, 0);
    ivec2 maxP = size - ivec2(1);
    ivec2 p = clamp(px, ivec2(0), maxP);
    float sky = DepthEdgeProj.w;

    float d0 = texelFetch(ResolvedDepth, p, 0).r;
    float dL = texelFetch(ResolvedDepth, clamp(p + ivec2(-1, 0), ivec2(0), maxP), 0).r;
    float dR = texelFetch(ResolvedDepth, clamp(p + ivec2(1, 0), ivec2(0), maxP), 0).r;
    float dU = texelFetch(ResolvedDepth, clamp(p + ivec2(0, -1), ivec2(0), maxP), 0).r;
    float dD = texelFetch(ResolvedDepth, clamp(p + ivec2(0, 1), ivec2(0), maxP), 0).r;

    // Debug 4: depth cruda como rampa de distancia (prueba de vida del camino de depth).
    if (dbg == 4) {
        float v = clamp((1.0 / max((d0 - A) / B, 1.0e-9)) / 256.0, 0.0, 1.0);
        fragColor = vec4(vec3(1.0 - v), 1.0);
        return;
    }

    bool isSky = d0 >= sky;
    bool skyN = (dL >= sky) || (dR >= sky) || (dU >= sky) || (dD >= sky);
    bool silhouette = !isSky && skyN;

    // Clasificador: 2da diferencia de 1/dist escalada por el producto de distancias =>
    // paso en BLOQUES (1/dist es afine en screen space para cualquier plano => en superficies
    // lisas ~0). El piso DepthEdgeParams.w cubre la cuantizacion del D24 (tambien ~z^2).
    float delta = 0.0;
    if (!isSky) {
        float id0 = (d0 - A) / B;
        float idL = (dL - A) / B;
        float idR = (dR - A) / B;
        float idU = (dU - A) / B;
        float idD = (dD - A) / B;

        float z0 = 1.0 / max(id0, 1.0e-9);
        float zL = 1.0 / max(idL, 1.0e-9);
        float zR = 1.0 / max(idR, 1.0e-9);
        float zU = 1.0 / max(idU, 1.0e-9);
        float zD = 1.0 / max(idD, 1.0e-9);

        float mx = max(z0 * zL, z0 * zR);
        float my = max(z0 * zU, z0 * zD);

        float stepX = abs(idL + idR - 2.0 * id0) * mx - DepthEdgeParams.w * mx;
        float stepY = abs(idU + idD - 2.0 * id0) * my - DepthEdgeParams.w * my;

        delta = max(0.0, max(stepX, stepY));
    }

    bool realEdge = silhouette || (delta >= DepthEdgeParams.y);

    // Debug 5: RANGO de las muestras MSAA (dMax-dMin) en bloques con zRef corregido.
    if (dbg == 5) {
        float dMin = 1.0;
        float dMax = 0.0;
        for (int i = 0; i < 4; i++) {
            if (i >= n) {
                break;
            }
            float di = texelFetch(MsaaDepth, px, i).r;
            dMin = min(dMin, di);
            dMax = max(dMax, di);
        }
        float zRef = 1.0 / max((d0 - A) / B, 1.0e-9);
        fragColor = vec4(colorScale((dMax - dMin) * zRef * zRef / abs(B)), 1.0);
        return;
    }
    // Debug 1 (mask): rojo donde el gate PROMEDIA, mundo atenuado.
    if (dbg == 1) {
        fragColor = vec4(mix(color0 * 0.25, vec3(1.0, 0.0, 0.0), realEdge ? 1.0 : 0.0), 1.0);
        return;
    }
    // Debug 2 (delta, grises) / 3 (blur, escala de color calibrada).
    if (dbg == 2) {
        fragColor = vec4(vec3(clamp(delta, 0.0, 1.0)), 1.0);
        return;
    }
    if (dbg == 3) {
        fragColor = vec4(silhouette ? vec3(1.0, 0.0, 1.0) : colorScale(delta), 1.0);
        return;
    }

    // Sin borde real => pixel INTACTO (costura coplanar, escalon de 1 bloque, terreno
    // liso): sample 0 tal cual. Es lo que evita la rejilla por bloque.
    if (!realEdge) {
        fragColor = vec4(color0, 1.0);
        return;
    }

    // Borde real (silueta / cumulo de 2+ bloques / borde alpha de hojas) => respuesta.
    fragColor = vec4(resolvePixel(px, n), 1.0);
}
