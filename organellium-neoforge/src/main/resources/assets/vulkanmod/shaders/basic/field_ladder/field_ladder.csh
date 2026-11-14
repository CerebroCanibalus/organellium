#version 450

// [DELTA] (2026-11-14) LA ESCALERA DE LUZ POR PROFUNDIDAD (el nivel grueso de LUMINA).
//
// QUE ES: el campo de luz tiene TRES resoluciones para la distancia (celdas de 16, 32 y 64 bloques),
// y el nivel lo elige la PROFUNDIDAD DE VISTA de la muestra (no un anillo de distancia): asi una
// pared que cubre la pantalla tiene el MISMO nivel en toda su superficie y las esquinas no se
// degradan antes (que es el sintoma que el General describio: "los anillos hacen que las esquinas
// tengan peor calidad").
//
// POR QUE UN NIVEL POR DISPATCH (`pc.nivel`): el kernel es el MISMO para las tres resoluciones; lo
// unico que cambia es el lado de la celda, la base del atlas y la rejilla. Tres dispatches de 8192
// hilos cuando la escalera se ensucia, ninguno cuando esta quieta.
//
// LA LEY DE UN EMISOR ES LA MISMA DEL NEAR TIER Y DEL FAR TIER (`orgEmitterWeight`, el include
// compartido) => no hay una tercera escala que cuadrar: a 40 bloques vale lo mismo que la cola del
// far tier, y en el borde del alcance del emisor se apaga sola.
//
// [DELTA] (2026-11-14) LA FRACCION DE CELDA: un emisor ilumina una ESFERA de ~2*nivel bloques de
// diametro. Si la celda mide 64, ese emisor NO puede pintar los 64x64x64 bloques: aporta la fraccion
// de volumen que de verdad cubre, `(2*nivel / celda)^3`. Sin eso, una antorcha a 300 bloques pinta
// un cubo de 64 bloques a plena intensidad (una mancha de 96 px) en vez de un punto brillante.

layout(local_size_x = 64) in;

// El COMPOSITO del campo (el mismo `Sampler6` que lee el terreno): la escalera vive en las filas de
// abajo del atlas (`pc.base`), asi que NO hace falta sampler ni uniform nuevos.
layout(binding = 0, rgba8ui) uniform writeonly uimage2D ladderImage;
// La lista compacta de emisores: 5 uints por emisor (x, y, z, nivel, color RGB empaquetado).
layout(std430, binding = 1) readonly buffer EmitterList {
    uint emitters[];
};

layout(push_constant) uniform LadderPush {
    uint nivel;      // 0 => celda de 16 bloques, 1 => 32, 2 => 64
    uint base;       // el texel (en la imagen) donde empieza este nivel
    uint count;      // emisores validos en la lista
    uint originX;    // el origen de la rejilla, en BLOQUES de mundo (alineado a la celda mayor)
    uint originY;
    uint originZ;
    uint atlasW;     // el ancho del atlas (para el texel)
} pc;

const int GRID = 32;        // celdas por eje XZ
const int GRID_Y = 8;       // celdas en Y
const int CELLS = GRID * GRID_Y * GRID;   // 8192

// La ley del emisor (la MISMA que el near tier y el far tier): `dist` es CHEBYSHEV, como vanilla.
// [DELTA] (2026-11-14) se declara aqui (y no se incluye `organellium_occlusion.glsl`) para que este
// compute NO dependa de la grilla de ocupacion: la escalera no hace march (documentado en el plan:
// fuera de la caja la oclusion no tiene dato y el alcance de la fuente es el criterio).
float orgEmitterWeightLadder(int level, int dist) {
    if (level <= 0) {
        return 0.0;
    }
    if (dist < level) {
        return float(level - dist) / float(level);
    }
    float d = float(max(dist, 1));
    float n = float(level - 1);
    return (1.0 / float(level)) * ((n / d) * (n / d));
}

void main() {
    int id = int(gl_GlobalInvocationID.x);
    if (id >= CELLS) {
        return;
    }
    int lvl = int(pc.nivel);
    int lado = 16 << lvl;                 // bloques por celda: 16, 32, 64

    ivec3 c = ivec3(id % GRID, (id / GRID) % GRID_Y, id / (GRID * GRID_Y));
    ivec3 minBlk = ivec3(int(pc.originX), int(pc.originY), int(pc.originZ)) + c * lado;
    ivec3 centro = minBlk + lado / 2;

    // La fraccion de volumen que un emisor de nivel L cubre en una celda de `lado`:
    // (diametro / lado)^3, con diametro = 2*L. Con L=14 y lado=16 => 1 (la celda cabe en la luz);
    // con lado=64 => 0,09 (la antorcha no pinta el cubo entero).
    float diam = float(2 * 15);
    float frac = clamp(diam / float(lado), 0.0, 1.0);
    frac = frac * frac * frac;

    uint best = 0u;         // la intensidad (0..255) del emisor que MAS aporta
    uint bestR = 0u;
    uint bestG = 0u;
    uint bestB = 0u;

    for (uint e = 0u; e < pc.count; e++) {
        uint b = e * 5u;
        ivec3 ep = ivec3(int(emitters[b]), int(emitters[b + 1u]), int(emitters[b + 2u]));
        int level = int(emitters[b + 3u] & 255u);
        uint color = emitters[b + 4u];
        int dist = max(abs(ep.x - centro.x), max(abs(ep.y - centro.y), abs(ep.z - centro.z)));
        float w = orgEmitterWeightLadder(level, dist) * frac;
        uint i255 = uint(clamp(w, 0.0, 1.0) * 255.0 + 0.5);
        if (i255 <= best) {
            continue;
        }
        best = i255;
        bestR = color & 255u;
        bestG = (color >> 8) & 255u;
        bestB = (color >> 16) & 255u;
    }

    uint outR = best * bestR / 255u;
    uint outG = best * bestG / 255u;
    uint outB = best * bestB / 255u;

    int idx = int(pc.base) + id;
    ivec2 uv = ivec2(idx % int(pc.atlasW), idx / int(pc.atlasW));
    // Alfa 255: fuera del near tier la escalera manda (misma semantica que la autoridad del gather).
    imageStore(ladderImage, uv, uvec4(outR, outG, outB, 255u));
}