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

// [DELTA] (2026-11-14) LA OCLUSION DE LA LUZ LEJANA: el mapa de alturas (`LadderHeights` en Java).
// Un uint por chunk de la ventana (+-512 bloques): la altura del bloque SOLIDO mas alto, + BIAS, y
// 0 = sin dato (ese texel no bloquea). Sin esto la escalera repartia luz A TRAVES de las montañas
// (era el agujero declarado del kernel: "fuera de la caja la oclusion no tiene dato").
layout(std430, binding = 2) readonly buffer HeightGrid {
    uint heights[];
};

const int H_LADO = 65;       // 2*RADIO+1 chunks (ESPEJO: `LadderHeights.LADO`)
const int H_BIAS = 1024;     // altura + BIAS (0 = sin dato; ESPEJO: `LadderHeights.BIAS`)
const int H_PASO = 8;        // bloques por paso de la marcha (`LadderHeights.PASO_MARCHA`)
const int H_SIN_DATO = -32000;

/** Division hacia -infinito (GLSL no garantiza el signo de `>>`). ESPEJO de `LadderHeights.floorDiv`. */
int orgFloorDiv(int a, int b) {
    return (a >= 0) ? (a / b) : -(((-a) + b - 1) / b);
}

/** Modulo corregido (el `%` de GLSL con negativos no esta definido). ESPEJO de `floorMod`. */
int orgFloorMod(int v, int m) {
    int r = v - m * orgFloorDiv(v, m);
    return r < 0 ? r + m : r;
}

/**
 * Division entera con TRUNCAMIENTO HACIA CERO, escrita a mano.
 *
 * <p>La `/` de GLSL con operandos negativos es <b>indefinida</b> (el spec solo define el caso
 * positivo). La marcha divide deltas que son negativos la mitad de las veces; si el compilador
 * redondea distinto que Java, el test (que compara contra el espejo de CPU) deja de valer. (x_x)</p>
 */
int orgDivTrunc(int a, int b) {
    int q = abs(a) / b;
    return (a < 0) ? -q : q;
}

/** La altura de la superficie en un bloque de mundo (H_SIN_DATO si ese chunk no se ha barrido). */
int orgHeightAt(int wx, int wz) {
    int tx = orgFloorMod(orgFloorDiv(wx, 16), H_LADO);
    int tz = orgFloorMod(orgFloorDiv(wz, 16), H_LADO);
    uint v = heights[tz * H_LADO + tx];
    return (v == 0u) ? H_SIN_DATO : int(v) - H_BIAS;
}

/**
 * [DELTA] (2026-11-14) LA MARCHA: ¿una montaña tapa el segmento de `a` a `b`?
 *
 * <p><b>LAS DOS REGLAS DECLARADAS</b>: (1) si CUALQUIERA de los extremos esta por debajo de la
 * superficie no se testea — el mapa de alturas no ve cuevas y bloquearia TODA la luz subterranea;
 * (2) si el texel no tiene dato (el barrido no ha llegado) tampoco se testea = el comportamiento de
 * antes. Nunca peor. (o_-)</p>
 */
bool orgBloquea(ivec3 a, ivec3 b) {
    int ha = orgHeightAt(a.x, a.z);
    int hb = orgHeightAt(b.x, b.z);
    if (ha == H_SIN_DATO || hb == H_SIN_DATO) {
        return false;
    }
    if (a.y <= ha || b.y <= hb) {
        return false;                       // algun extremo bajo tierra: no se testea (cuevas)
    }
    ivec3 d = b - a;
    int n = (max(abs(d.x), max(abs(d.y), abs(d.z))) + H_PASO - 1) / H_PASO;
    if (n < 2) {
        return false;                       // los dos extremos en el mismo texel de marcha
    }
    for (int i = 1; i < n; i++) {
        ivec3 p = a + ivec3(orgDivTrunc(d.x * i, n), orgDivTrunc(d.y * i, n), orgDivTrunc(d.z * i, n));
        int h = orgHeightAt(p.x, p.z);
        if (h != H_SIN_DATO && p.y <= h) {
            return true;                    // el rayo pasa por debajo del suelo: hay montaña en medio
        }
    }
    return false;
}

layout(push_constant) uniform LadderPush {
    uint nivel;      // 0 => celda de 8 bloques, 1 => 16, 2 => 32, 3 => 64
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
// compute NO dependa de la grilla de ocupacion del near tier: esa rejilla ES la caja del campo (256
// secciones) y no llega a 200 bloques. La oclusion de la luz LEJANA la da el mapa de alturas de
// arriba (`orgBloquea`), que cuesta 16 KB y no toca nada del near tier. (o_-)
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
    // [DELTA] (2026-11-14, tarde) 8, 16, 32, 64: el nivel 0 baja a 8 bloques para que la banda de
    // 64-128 mida 96..48 px (la ley `celda ~= profundidad/8`). Ver `OrganelliumField.LADDER_LEVELS`.
    int lado = 8 << lvl;                  // bloques por celda: 8, 16, 32, 64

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
        // [DELTA] (2026-11-14) LA OCLUSION, DESPUES DEL DESCARTE POR INTENSIDAD.
        //
        // EL ORDEN IMPORTA (y es gratis): la marcha solo corre para el emisor que va a GANAR. Como
        // `best` arranca en 0 y sube, en la practica se marcha 1-3 veces por celda, no 512.
        if (orgBloquea(ep, centro)) {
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