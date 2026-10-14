#version 450

// [DELTA v16] Resolve AA por MSAA + GAA (SELECCION), SIN gate de profundidad.
//
// PRODUCTO (escalera del menu, AaOptions): Off = sin AA | Bajo = MSAA 2x | Alto = MSAA 4x.
// La tecnica: en vez de PROMEDIAR las N muestras (el promedio MEZCLA y genera una banda de
// medio valor en cada costura del mesher por-bloque = la REJILLA), cada pixel COPIA UNA
// muestra elegida por dither (IGN + fase temporal del frame en el hash). Nunca se inventa
// un color intermedio => en una costura coplanar el pixel queda con el color real de un
// quad y los bloques se mantienen NITIDOS por construccion (regla de oro: NO se aliasean
// bloques individuales). En bordes reales, dither por pixel + variedad temporal = suavizado
// perceptual con huella <= 1px (la misma receta que el "Experimental Bajo" validado en SSAA).
// Los samples de un mismo quad son IDENTICOS tras el shade por pixel => en regiones planas
// la seleccion no cambia absolutamente nada (cero ruido agregado).
//
// DIAGNOSTICO DEL GATE (docs/architecture/aa-gaussian.md 12): el clasificador v5 de
// profundidad queda DORMIDO (DepthEdgeKernel.w = 0) y solo se usa en los modos debug o con
// -Dorganellium.render.depthEdgeAA=true. Motivo medido:
//   * su RUIDO = el redondeo con que dos quads COPLANARES adyacentes interpolan la depth,
//     proporcional al gradiente local ("arena rasante rejillada / cesped de frente limpio");
//   * su SENAL = el escalon, y el gradiente que usaria el piso INCLUYE el propio escalon
//     => cualquier piso que mata el ruido mata la senal. Umbral 0.5 / 1.0 / 2.0 = rejilla en
//     los tres casos (2026-10-13/14): ruido y senal en la MISMA cantidad => el gate no sirve
//     y la tecnica de seleccion no lo necesita.
//
// Modos debug (DepthEdgeProj.z, -Dorganellium.render.depthEdgeAA.debug=...):
//   1 mask  = rojo donde el gate RESPONDERIA, mundo atenuado
//   2 delta = clasificador v5 en escala de grises
//   3 blur  = calibracion en escala de color (magenta=silueta; azul .125 cian .25 verde .5
//             amarillo 1 naranja 2 rojo >=4 bloques)
//   4 depth = depth cruda como rampa de distancia (prueba de vida)
//   5 spread= rango de las N muestras MSAA en bloques (prueba de vida multi-sampled)

layout(binding = 0) uniform UBO {
    // x = enable (0 off, 1 PROMEDIO, 2 SELECCION), y = edgeBlocksLow, z = edgeBlocksHigh,
    // w = CURV_NOISE (piso de cuantizacion del clasificador v5)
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

// Respuesta GAA: SELECCION (default) o PROMEDIO (override de A/B).
vec3 resolvePixel(ivec2 px, int n) {
    if (DepthEdgeParams.x > 1.5) {
        // SELECCION: dither del autor con la fase TEMPORAL del frame en el hash (la
        // variedad por frame es lo que hace que el ojo integre el suavizado).
        float phase = DepthEdgeKernel.z;
        int dither = int(DepthEdgeKernel.y + 0.5);
        vec3 screenCoords = vec3(floor(gl_FragCoord.x) + 0.5, phase, floor(gl_FragCoord.y) + 0.5);
        float d = (dither == 1)
                ? ign(gl_FragCoord.xy + phase * 5.0)
                : rand3dTo1d(screenCoords, vec3(12.9898, 78.233, 37.719));
        int s = int(d * float(n)) % n;
        return texelFetch(MsaaColor, px, s).rgb;
    }

    // PROMEDIO (solo A/B: mezcla en cada costura).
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

    // PRODUCTO: gate dormido y sin debug => respuesta directa. NO se lee depth (ni la
    // silueta ni el clasificador intervienen: la seleccion no mezcla en ninguna costura).
    if (!gate && dbg == 0) {
        fragColor = vec4(resolvePixel(px, n), 1.0);
        return;
    }

    // ---------------- camino de DIAGNOSTICO (gate y/o debug activo) ----------------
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

    // Clasificador v5: 2da diferencia de 1/dist escalada por el producto de distancias
    // (paso en BLOQUES, invariante a la pendiente en superficies lisas). Ver diagnostico
    // arriba: su ruido ~ gradiente local, sin piso fiable => dormido en el producto.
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
    // Debug 1 (mask): rojo donde el gate RESPONDERIA, mundo atenuado.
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

    // Gate activo y sin borde real => pixel INTACTO (costuras coplanares, escalones de 1
    // bloque, cielo). Con gate dormido esto NUNCA se ejecuta (se retorno arriba).
    if (gate && !realEdge) {
        fragColor = vec4(color0, 1.0);
        return;
    }

    fragColor = vec4(resolvePixel(px, n), 1.0);
}
