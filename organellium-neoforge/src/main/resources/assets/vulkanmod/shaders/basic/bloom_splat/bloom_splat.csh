#version 450

// [DELTA] S4-decies-octies (2026-11-22) **EL SPLAT: los emisores, proyectados a la pantalla.**
//
// POR QUE ESTE ES EL BLOOM "EN LAS LUCES": la fuente no es la IMAGEN (que difumina tambien las
// texturas y necesita un umbral ciego), son los EMISORES: su posicion exacta, su color, su nivel.
// El halo nace donde esta la fuente, asi que de dia no se enciende el cielo ni la nieve, y una
// antorcha detras de una pared no se inventa un resplandor sobre el muro visible... salvo por la
// oclusion, que TODAVIA NO SE PRUEBA aqui (se dice en la telemetria y en el commit). (^o^)
//
// ES UN GATHER, NO UN SCATTER: cada texel del buffer recorre la lista y suma. Un scatter con
// blending aditivo necesitaria atomics sobre float (`VK_EXT_shader_atomic_float`, que no esta
// garantizada), y ademas dos emisores vecinos se pisarian. El gather no necesita atomics: cada
// texel escribe el suyo. (o_-)
//
// LA PROYECCION: `mvp` es proyeccion x model-view (la camara esta en el ORIGEN de `rel`, que es
// como este motor pasa las posiciones al terreno). `rel` ya viene relativo a la camara desde la
// lista. La Y se puede VOLTEAR en caliente (`voltearY`): la convencion de clip-Y de este motor no
// se adivina, se mide con `forma=1` (disco duro) y una foto. (x_x)

layout (local_size_x = 8, local_size_y = 8) in;

// binding 0 = la lista compacta del pase anterior (ver bloom_list.csh).
layout (std430, binding = 0) readonly buffer ListData {
    uint lista[];
};

// binding 1 = el atlas del bloom. rgba16f: la suma de varios emisores puede pasar de 1 y el
// recorte a 1 aqui seria el mismo error que el `clampColor` del lightmap (landmine 130). (o_-)
layout (binding = 1, rgba16f) writeonly uniform image2D bloomDest;

layout (push_constant) uniform SplatPush {
    mat4 mvp;               // 64 B, columna mayor (JOML)
    vec2 tam;               // resolucion del buffer del bloom
    float radio;            // radio base del halo, en texeles de ESTE buffer
    float radioNivel;       // texeles de radio por nivel de luz
    uint tope;              // emisores que se recorren como maximo
    uint forma;             // 0 = gaussiana, 1 = disco duro (PRUEBA de proyeccion),
                            // 2 = NUCLEO + FALDA (la forma de un bloom de lente)
    uint voltearY;          // 1 = invertir la Y de la proyeccion
} pc;

const uint ENTRADA = 8u;

void main() {
    ivec2 px = ivec2(gl_GlobalInvocationID.xy);
    ivec2 tam = ivec2(pc.tam);
    if (px.x >= tam.x || px.y >= tam.y) {
        return;
    }

    vec2 centro = (vec2(px) + 0.5) / pc.tam;
    vec3 acc = vec3(0.0);
    uint n = min(lista[0], pc.tope);

    for (uint i = 0u; i < n; i++) {
        uint b = 1u + i * ENTRADA;
        vec3 rel = vec3(uintBitsToFloat(lista[b + 0u]), uintBitsToFloat(lista[b + 1u]),
                        uintBitsToFloat(lista[b + 2u]));
        uint col = lista[b + 3u];
        float level = float(lista[b + 4u]);

        vec4 clip = pc.mvp * vec4(rel, 1.0);
        if (clip.w <= 0.05) {
            continue;                       // detras de la camara
        }
        vec2 ndc = clip.xy / clip.w;
        float y = (pc.voltearY == 1u) ? (0.5 + ndc.y * 0.5) : (0.5 - ndc.y * 0.5);
        vec2 uv = vec2(ndc.x * 0.5 + 0.5, y);
        vec2 d = (uv - centro) * pc.tam;    // distancia en TEXELES de este buffer
        float r = pc.radio + pc.radioNivel * level;
        float d2 = dot(d, d);
        if (d2 > r * r) {
            continue;
        }

        // EL COLOR DEL EMISOR: 0x00RRGGBB, el mismo empaquetado que el far tier. (o_-)
        vec3 c = vec3(float(col & 255u), float((col >> 8u) & 255u), float((col >> 16u) & 255u))
                / 255.0;
        float w;
        if (pc.forma == 1u) {
            w = 1.0;                                    // disco duro: PRUEBA de la proyeccion
        } else if (pc.forma == 2u) {
            // [DELTA] S4-decies-nonies (2026-11-22) **NUCLEO + FALDA.** Un bloom de lente no es una
            // gaussiana sola: es un nucleo pequeno y brillante (la fuente) sobre una falda ancha y
            // tenue (la dispersion). Con una sola gaussiana el halo se lee como una BOLA de color
            // (medido en la foto de bloom-v2: el alma sumaba +0,31 de luma en el centro, 2,5x el
            // suelo, y el borde caia en 3 bloques). Dos lobulos cuestan dos `exp` (una pasada de
            // compute de un cuarto de resolucion, barato) y dan la cola larga sin subir el pico.
            w = 0.55 * exp(-7.0 * d2 / (r * r)) + 0.45 * exp(-1.4 * d2 / (r * r));
        } else {
            w = exp(-3.0 * d2 / (r * r));
        }
        // La ENERGIA por nivel: un nivel 15 (lava) pesa 1 y uno de 7 (redstone) 0,47. Es la misma
        // idea que el alcance `level*2` del far tier: lo debil no puede tener un halo de lava. (o_-)
        acc += c * w * (level / 15.0);
    }

    imageStore(bloomDest, px, vec4(clamp(acc, 0.0, 8.0), 1.0));
}
