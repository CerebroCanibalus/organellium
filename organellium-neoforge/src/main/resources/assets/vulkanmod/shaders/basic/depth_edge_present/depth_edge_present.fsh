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

    // [DELTA 2026-10-14] TAA (DepthEdgeParams.x > 1.5): el tier BAJO. REPROYECTA el historial
    // y MEZCLA (promedia) con CLAMPING DE VECINDARIO. Distinto de la SELECCION (x == 1, el
    // GAA): la seleccion COPIA una muestra (dither de N niveles); el TAA PROMEDIA con rechazo
    // de muestras viejas. El clamping (min/max del vecindario 3x3 del frame ACTUAL) es lo que
    // evita el ghosting y era exactamente lo que faltaba cuando el acumulador viejo dejo la
    // "estela": sin el, una muestra vieja entra tal cual y se arrastra.
    if (DepthEdgeParams.x > 1.5) {
        vec2 pxSize = vec2(DepthEdgeProj.x, DepthEdgeProj.y);
        float d = texture(DepthSampler, texCoord).r;

        // Reproyeccion: mundo desde el depth (matriz zZeroToOne) -> clip del frame ANTERIOR
        // -> UV previa. El terreno es ESTATICO => la reproyeccion por camara es exacta.
        vec4 wp = FogInvMVPMat * vec4(texCoord * 2.0 - 1.0, d, 1.0);
        vec3 world = wp.xyz / max(abs(wp.w), 1.0e-9);
        vec4 pc = FogPrevMVP * vec4(world, 1.0);
        vec2 prevUV = (pc.xy / max(abs(pc.w), 1.0e-9)) * 0.5 + 0.5;

        // [DELTA 2026-10-14] VARIANCE CLIPPING (Salvi 2016) en vez de min/max PUROS: en el
        // terreno LEJANO cada pixel abarca muchos bloques => el vecindario 3x3 tiene un rango
        // de color enorme (aliasing de la escalera voxel) => min/max queda DEMASIADO permisivo
        // y deja pasar historial viejo => ghosting a la lejania (medido por el General: cerca
        // casi no ghostea porque el vecindario es homogeneo). El recorte por DESVIACION acota
        // el rango segun la variacion real del frame actual.
        vec3 m1 = vec3(0.0);
        vec3 m2 = vec3(0.0);
        for (int y = -1; y <= 1; y++) {
            for (int x = -1; x <= 1; x++) {
                vec3 c = texture(ColorSampler, texCoord + vec2(float(x), float(y)) * pxSize).rgb;
                m1 += c;
                m2 += c * c;
            }
        }
        m1 /= 9.0;
        m2 /= 9.0;
        vec3 sigma = sqrt(max(m2 - m1 * m1, vec3(0.0)));
        vec3 mn = m1 - 1.25 * sigma;
        vec3 mx = m1 + 1.25 * sigma;

        // Fuera de pantalla (disoclusion) => historial invalido => se usa el frame actual.
        bool offScreen = any(lessThan(prevUV, vec2(0.0))) || any(greaterThan(prevUV, vec2(1.0)));
        vec3 hist = clamp(texture(HistorySampler, prevUV).rgb, mn, mx);

        // [DELTA 2026-10-14] RECHAZO por LUMINANCIA + BORDE DE PROFUNDIDAD (tecnica tomada de
        // Salt's Anti Aliasing, taa_resolve.fsh) + factor de MOVIMIENTO. El peso del historial
        // baja donde el frame actual difiere del historial (luminancia) o donde hay un borde de
        // profundidad. MOTIVO MEDIDO (General): el ghosting era "mas que nada a la lejania" --
        // alla cada pixel cruza muchos escalones voxel, o sea el borde de profundidad es DENSO
        // justo donde ghosteaba; cerca el vecindario es homogeneo y no hace falta rechazar.
        float depthEdge = 0.0;
        for (int y = -1; y <= 1; y++) {
            for (int x = -1; x <= 1; x++) {
                float dn = texture(DepthSampler, texCoord + vec2(float(x), float(y)) * pxSize).r;
                depthEdge = max(depthEdge, abs(d - dn) / max(1.0 - d, 1.0e-5));
            }
        }
        float lumaDelta = abs(dot(current, vec3(0.299, 0.587, 0.114))
                            - dot(hist, vec3(0.299, 0.587, 0.114)));
        float rejection = clamp(lumaDelta * 2.5 + depthEdge * 12.0, 0.0, 1.0);
        float motion = clamp(DepthEdgeProj.w, 0.0, 1.0);

        // alpha = peso del frame ACTUAL: sube con el rechazo y con el movimiento (menos historia
        // = menos estela). offScreen (disoclusion) => frame actual puro.
        float alpha = offScreen ? 1.0
                : clamp(0.12 + rejection * 0.70 + motion * 0.50, 0.0, 1.0);
        fragColor = vec4(mix(hist, current, alpha), 1.0);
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
