#version 450

// [DELTA v10] Resolve del Gaussian Antialiasing (tecnica de Bob Burrough).
// Doc: docs/architecture/aa-gaussian.md
//
// LA TECNICA SELECCIONA (rama `#if 1` del autor), NO PROMEDIA (la `#else`). El proyecto
// habia porteado la rama del PROMEDIO + un acumulador temporal => promedio = blur = lag =
// la estela. Aca se SELECCIONA por pixel UNA muestra y se escribe TAL CUAL.
//
// Muestras = (SxS espacial) x (N temporal):
//   espacial: sub-posiciones dentro del pixel de un render a Sx (cada sub-texel es una
//             muestra distinta del MISMO instante => sin staleness);
//   temporal: frames previos jitterizados (el eje temporal es invencion nuestra: el autor
//             es puramente espacial; lo mitiga el MOTION-AWARE).
// El indice 0..(S*S*N-1) sale de un dither seleccionable (DepthEdgeKernel.w): el RUIDO
// BLANCO del autor (rand3dTo1d) o IGN (interleaved gradient noise, coherente en espacio).
// La fase temporal rebaraja la seleccion por frame (el autor usa fmod(_Time,100)).
//
// SIN reproyeccion: una muestra vieja se ve como RUIDO (un pixel con un frame anterior),
// no como MANCHA (lo que hacia el promedio). Eso elimina la cadena fragil del TAA.

layout(binding = 0) uniform UBO {
    // x = enable, y = nT (muestras temporales), z = nS (sub-posiciones por eje), w = fase
    vec4 DepthEdgeParams;
    // x = 1/width, y = 1/height, z = debug (0 off), w = motion (0..1)
    vec4 DepthEdgeProj;
    // reservado
    vec4 DepthEdgeKernel;
    // reservado (sin reproyeccion)
    mat4 FogInvMVPMat;
    mat4 FogPrevMVP;
    vec3 FogCameraPos;
    vec3 FogPrevCameraPos;
};

layout(binding = 1) uniform sampler2D ColorSampler;    // frame actual (render a Sx)
layout(binding = 2) uniform sampler2D DepthSampler;    // reservado
layout(binding = 3) uniform sampler2D HistorySampler;  // muestra temporal st=1
layout(binding = 4) uniform sampler2D HistorySampler1; // muestra temporal st=2
layout(binding = 5) uniform sampler2D HistorySampler2; // muestra temporal st=3

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

// [DELTA v12] Hash del AUTOR (`rand3dTo1d`, GaussianAntialias.shader:147-155): dither de
// RUIDO BLANCO por pixel y por frame. Organellium habia puesto un Bayer 4x4 "ordenado"
// argumentando mejor tolerancia al ruido correlacionado => ERROR DE FONDO: con un grid SxS
// el dither ordenado se CORRELACIONA con la grilla de sub-posiciones (con S=4 el bloque 4x4
// recorre las 16 en orden = tiling perfecto visible; con S=2 el interleave es fino y se
// disimula). El rebaraje por frame tampoco salvaba: era la traslacion de un patron ordenado.
// El ruido blanco NO se correlaciona con la grilla en ningun S.
float rand3dTo1d(vec3 value, vec3 dotDir) {
    vec3 smallValue = sin(value);
    float random = dot(smallValue, dotDir);
    return fract(sin(random) * 143758.5453);
}

// [DELTA v12] IGN = interleaved gradient noise (Jorge Jimenez). El autor lo dejo
// DEFINIDO pero sin usar (GaussianAntialias.shader:134-138). Es un dither COHERENTE en
// espacio (gradiente diagonal suave) => menos grano que el ruido blanco, y a diferencia
// del Bayer NO se correlaciona en tiling con la grilla SxS. Se rebaraja por frame con un
// offset en las coordenadas (el ojo integra). Seleccionable via DepthEdgeKernel.w.
float ign(vec2 px) {
    return fract(52.9829189 * fract(dot(px, vec2(0.06711056, 0.00583715))));
}

void main() {
    vec3 current = texture(ColorSampler, texCoord).rgb;

    // Kill-switch: sin AA, solo copia.
    if (DepthEdgeParams.x < 0.5) {
        fragColor = vec4(current, 1.0);
        return;
    }

    int nS = max(1, int(DepthEdgeParams.z + 0.5));   // sub-posiciones por eje
    int nT = clamp(int(DepthEdgeParams.y + 0.5), 1, 4);   // muestras temporales (anillo=4)
    float phase = DepthEdgeParams.w;
    float motion = clamp(DepthEdgeProj.w, 0.0, 1.0);

    // [DELTA v12] Coords del autor: centro de PIXEL en UV (snap) + el TIEMPO, y el hash de
    // ruido blanco. El indice sale del hash, NO de un dither ordenado (ver rand3dTo1d).
    vec2 pxSize = vec2(DepthEdgeProj.x, DepthEdgeProj.y);   // 1/width, 1/height
    vec3 screenCoords = vec3(
        (floor(texCoord.x / pxSize.x) + 0.5) * pxSize.x,
        phase,
        (floor(texCoord.y / pxSize.y) + 0.5) * pxSize.y);
    // [DELTA v12] Dither seleccionable (DepthEdgeKernel.w): 0 = ruido blanco del autor,
    // 1 = IGN. IGN usa el pixel + un offset temporal (phase) para rebarajar por frame.
    int dither = int(DepthEdgeKernel.w + 0.5);
    float d = (dither == 1)
            ? ign(floor(texCoord / pxSize) + 0.5 + phase * 5.0)
            : rand3dTo1d(screenCoords, vec3(12.9898, 78.233, 37.719));
    int total = nS * nS * nT;
    int s = int(d * float(total)) % total;

    // Reparte el indice: sub-posicion espacial + indice temporal.
    int ss = s % (nS * nS);
    int st = s / (nS * nS);

    // Sub-posicion dentro del pixel de SALIDA (centro del sub-texel del render a Sx).
    float fi = float(ss % nS);
    float fj = float(ss / nS);
    vec2 sub = vec2((fi + 0.5) / float(nS) - 0.5, (fj + 0.5) / float(nS) - 0.5);
    vec2 uv = texCoord + sub * vec2(DepthEdgeProj.x, DepthEdgeProj.y);

    // SELECCION (no promedio): stEff=0 => frame actual; stEff>0 => muestra temporal del anillo.
    // MOTION-AWARE (detalle 5): al moverse cae SOLO la variedad TEMPORAL (frames viejos =
    // staleness) a 0; la variedad ESPACIAL se conserva (sub-posiciones del MISMO instante)
    // => no hay staleness Y el AA no se pierde al moverse. Sin `mix`: es SELECCION pura.
    int stEff = (motion > 0.5) ? 0 : st;
    vec3 sel;
    if (stEff == 0)      sel = texture(ColorSampler, uv).rgb;
    else if (stEff == 1) sel = texture(HistorySampler, uv).rgb;
    else if (stEff == 2) sel = texture(HistorySampler1, uv).rgb;
    else                 sel = texture(HistorySampler2, uv).rgb;

    // Motion-aware (detalle 5): al moverse, la seleccion cae al frame actual => sin
    // staleness (el autor no lo necesita porque es puramente espacial).
    sel = mix(sel, current, motion);

    // Debug: R = dither, G = indice temporal, B = sub-posicion espacial.
    if (DepthEdgeProj.z > 0.5) {
        fragColor = vec4(d, float(st) / float(max(1, nT)), float(ss) / float(max(1, nS * nS)), 1.0);
        return;
    }

    fragColor = vec4(sel, 1.0);
}
