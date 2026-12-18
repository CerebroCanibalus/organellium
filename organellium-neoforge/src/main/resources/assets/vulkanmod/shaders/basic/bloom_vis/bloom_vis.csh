#version 450

// [DELTA] (2026-12-17) LA VISIBILIDAD DEL EMISOR, POR SU CENTRO.
//
// POR QUE: la oclusion del splat es POR TEXEL (compara la profundidad de ESE pixel con la
// distancia al emisor), asi que un emisor tapado por completo seguia dibujando su halo
// ALREDEDOR del oclusor - el reporte del General ("cofres, slabs, escaleras no lo tapan").
// Este pase mira UNA vez por emisor la profundidad en su centro proyectado y escribe un
// factor (0,2..1) en el ultimo uint de su entrada de la lista; el splat lo multiplica.
//
// Es un pase APARTE porque el splat corre un hilo por texel del atlas y aqui basta uno por
// emisor (<= 128): muestrear la profundidad del centro desde cada texel serian 128 muestras
// de textura por pixel.

layout (local_size_x = 64) in;

// La misma lista compacta que lee el splat (ver `OrganelliumBloom.construirLista`).
layout (std430, binding = 0) buffer ListData {
    uint lista[];
};

// La profundidad de la escena, ya en DEPTH_STENCIL_READ_ONLY (ver `prepararProfundidad`).
layout (binding = 1) uniform sampler2D escenaDepth;

layout (push_constant) uniform VisPush {
    mat4 mvp;           // la MISMA del splat (proyeccion x model-view)
    vec4 prof;          // x = P22, y = P32, z = 1 si hay profundidad, w = zCeroAUno
    uint voltearY;      // la misma convencion de Y que el splat
} pc;

const uint ENTRADA = 8u;

void main() {
    uint i = gl_GlobalInvocationID.x;
    uint n = min(lista[0], 128u);
    if (i >= n) {
        return;                               // mas alla del conteo no hay emisor
    }
    uint b = 1u + i * ENTRADA;
    vec3 rel = vec3(uintBitsToFloat(lista[b + 0u]), uintBitsToFloat(lista[b + 1u]),
            uintBitsToFloat(lista[b + 2u]));
    float vis = 1.0;
    vec4 clip = pc.mvp * vec4(rel, 1.0);
    if (clip.w > 0.05 && pc.prof.z > 0.5) {
        vec2 ndc = clip.xy / clip.w;
        float y = (pc.voltearY == 1u) ? (0.5 + ndc.y * 0.5) : (0.5 - ndc.y * 0.5);
        vec2 uv = vec2(ndc.x * 0.5 + 0.5, y);
        float d = texture(escenaDepth, uv).r;
        if (pc.prof.w < 0.5) {
            d = d * 2.0 - 1.0;                 // [0,1] del buffer -> [-1,1] del clip (GL)
        }
        float den = d + pc.prof.x;
        if (den < -1.0e-6) {
            float dist = pc.prof.y / den;
            if (dist > 0.06) {
                // La MISMA rampa que el splat: 1 hasta 0,75 bloques por delante (el emisor es el
                // centro de su bloque y la lava es solida emisiva), 0 a los 2 bloques. El suelo es
                // 0,2 y no 0: un emisor tapado conserva un rescoldo (la dispersion alrededor de un
                // borde no es cero), pero deja de pintar su disco entero.
                vis = 0.2 + 0.8 * clamp((dist + 2.0 - clip.w) / 1.25, 0.0, 1.0);
            }
        }
    }
    lista[b + 6u] = floatBitsToUint(vis);
}
