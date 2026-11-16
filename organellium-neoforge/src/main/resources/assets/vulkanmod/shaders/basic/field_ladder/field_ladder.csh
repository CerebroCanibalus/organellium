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
//
// [DELTA] (2026-11-16) YA NO ES `writeonly`: la Fase 4 ENCADENA los niveles (el nivel L>0 es el
// promedio de sus hijas del nivel L-1), asi que este dispatch LEE las celdas que escribio el anterior.
// Con `writeonly` el compilador rechaza el `imageLoad` y el `imageStore` de la misma imagen. La
// visibilidad entre niveles la da la barrera compute->compute que pone `OrganelliumField.ladder`. (o_-)
layout(binding = 0, rgba8ui) uniform uimage2D ladderImage;
// [DELTA] (2026-11-16) BUCKETS POR COLUMNA DE CHUNK (docs/plans/luz-cascadas.md; espejo de
// `CascadeGather` / `LadderEmitters`). La lista PLANA global con tope saturaba (`n=2048 max=2048` => lo
// lejano fuera). Ahora cada COLUMNA de chunk (16x16 XZ, todo Y) guarda sus K emisores mas fuertes, y una
// celda junta SOLO las columnas que cubre => local, sin saturacion, sin reordenarse al caminar.
layout(std430, binding = 1) readonly buffer EmitterBuckets {
    uint buckets[];   // por columna: [count, (u0,u1) x K]
};
const int BUCK_K = 4;           // emisores por columna (ESPEJO: LadderEmitters.BUCK_K)
const int BUCK_STRIDE = 9;      // 1 + 2*K (ESPEJO: LadderEmitters.BUCK_STRIDE)
const int BUCK_PASO = 16;       // bloques por columna (ESPEJO: LadderEmitters.PASO)
const int BUCK_YBIAS = 1024;    // altura + BIAS en u0 (ESPEJO: LadderEmitters.Y_BIAS)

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

// [DELTA] (2026-11-15) LA REJILLA DE SECCIONES: el dato que faltaba para las cuevas.
//
// Va DENTRO DEL MISMO BUFFER (despues de las alturas: `SEC_BASE`), asi que no hay un tercer binding ni
// se repite la landmine 119 (el pipeline tiene que declarar EXACTAMENTE los descriptores del kernel).
// 2 bits por seccion de 16^3: 0 AIRE, 1 SOLIDA (no tiene un solo bloque que no ocluya), 2 MIXTA (no
// se decide). ESPEJO EXACTO de `LadderHeights` (las constantes y el ANILLO son los mismos).
const int S_LADO = 64;       // secciones por eje XZ (=+-512 bloques)
const int S_ALTO = 16;       // secciones en Y (=+-128 bloques)
const int S_BASE = 4225;     // el primer int de la rejilla (H_LADO*H_LADO; ESPEJO: `SEC_BASE`)
const int S_PASO = 16;       // bloques por paso de la marcha bajo tierra
const int S_AIRE = 0;
const int S_SOLIDA = 1;

// [DELTA] (2026-11-16) EL MAX-MIP DE ALTURAS (docs/plans/luz-cascadas.md, Fase 1): atajo conservador de
// la marcha. Va tras las secciones (MIP_BASE = S_BASE + S_INTS = 4225 + 4096). Lado de nivel l = 2^l
// chunks; dim = ceil(65/2^l). ESPEJO de `LadderHeights.MIP_*`: si divergen, GPU y CPU mienten distinto.
const int MIP_LEVELS = 7;
const int MIP_BASE = 8321;   // H_LADO*H_LADO + (S_LADO*S_ALTO*S_LADO/16)
const int MIP_DIM[7] = int[7](33, 17, 9, 5, 3, 2, 1);
const int MIP_OFF[7] = int[7](0, 1089, 1378, 1459, 1484, 1493, 1497);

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

/** El estado de una seccion de mundo (ANILLO; ESPEJO de `LadderHeights.secSlot`). (o_-) */
int orgSecEstado(ivec3 sec) {
    int sx = orgFloorMod(sec.x, S_LADO);
    int sy = orgFloorMod(sec.y, S_ALTO);
    int sz = orgFloorMod(sec.z, S_LADO);
    int idx = sx + S_LADO * (sy + S_ALTO * sz);
    uint w = heights[S_BASE + (idx >> 4)];
    return int((w >> uint((idx & 15) * 2)) & 3u);
}

/**
 * [DELTA] (2026-11-15) LA MARCHA BAJO TIERRA (espejo de `LadderHeights.bloqueaPorSecciones`).
 *
 * <p>Solo la seccion SOLIDA bloquea. La MIXTA no decide (el peor caso es el comportamiento de antes,
 * que es no tapar), y los extremos no se testean: el emisor puede estar dentro de una seccion mixta.</p>
 */
bool orgBloqueaPorSecciones(ivec3 a, ivec3 b) {
    ivec3 d = b - a;
    int n = (max(abs(d.x), max(abs(d.y), abs(d.z))) + S_PASO - 1) / S_PASO;
    for (int i = 1; i < n; i++) {
        ivec3 p = a + ivec3(orgDivTrunc(d.x * i, n), orgDivTrunc(d.y * i, n), orgDivTrunc(d.z * i, n));
        if (orgSecEstado(ivec3(orgFloorDiv(p.x, 16), orgFloorDiv(p.y, 16), orgFloorDiv(p.z, 16))) == S_SOLIDA) {
            return true;
        }
    }
    return false;
}


/** La altura de la superficie en un bloque de mundo (H_SIN_DATO si ese chunk no se ha barrido). */
int orgHeightAt(int wx, int wz) {
    int tx = orgFloorMod(orgFloorDiv(wx, 16), H_LADO);
    int tz = orgFloorMod(orgFloorDiv(wz, 16), H_LADO);
    uint v = heights[tz * H_LADO + tx];
    return (v == 0u) ? H_SIN_DATO : int(v) - H_BIAS;
}

/**
 * [DELTA] (2026-11-16) EL MAX-MIP: el maximo CRUDO de la caja de TEXELES [tx0..tx1]x[tz0..tz1]. Elige el
 * nivel cuyo lado cubre la caja en <=2 celdas por eje (<=4 lecturas). Espejo de `mipMaxEnTexeles`.
 */
int orgMipMaxEnTexeles(int tx0, int tz0, int tx1, int tz1) {
    int span = max(tx1 - tx0, tz1 - tz0);
    int l = 1;
    while (l < MIP_LEVELS && (1 << l) < span) {
        l++;
    }
    int li = l - 1;
    int dim = MIP_DIM[li];
    int off = MIP_OFF[li];
    int ix0 = max(0, tx0 >> l);
    int ix1 = min(dim - 1, tx1 >> l);
    int iz0 = max(0, tz0 >> l);
    int iz1 = min(dim - 1, tz1 >> l);
    int m = 0;
    for (int iz = iz0; iz <= iz1; iz++) {
        for (int ix = ix0; ix <= ix1; ix++) {
            int v = int(heights[MIP_BASE + off + iz * dim + ix]);
            if (v > m) {
                m = v;
            }
        }
    }
    return m;
}

/**
 * [DELTA] (2026-11-16) ¿EL RAYO ES CLARAMENTE CLARO? (espejo de `LadderHeights.mipDiceClaro`). true SOLO
 * si el terreno MAXIMO de la caja del segmento esta entero por debajo del rayo. Conservador: ante
 * envolver el anillo o no tener dato, devuelve FALSE. Nunca aclara un rayo que la marcha taparia.
 */
bool orgDiceClaro(ivec3 a, ivec3 b, int minY) {
    int cax = orgFloorDiv(a.x, 16);
    int caz = orgFloorDiv(a.z, 16);
    int cbx = orgFloorDiv(b.x, 16);
    int cbz = orgFloorDiv(b.z, 16);
    int wminx = min(cax, cbx);
    int wmaxx = max(cax, cbx);
    int wminz = min(caz, cbz);
    int wmaxz = max(caz, cbz);
    if (wmaxx - wminx >= H_LADO || wmaxz - wminz >= H_LADO) {
        return false;
    }
    int t0x = orgFloorMod(wminx, H_LADO);
    int t1x = orgFloorMod(wmaxx, H_LADO);
    int t0z = orgFloorMod(wminz, H_LADO);
    int t1z = orgFloorMod(wmaxz, H_LADO);
    if (t1x - t0x != wmaxx - wminx || t1z - t0z != wmaxz - wminz) {
        return false;
    }
    int raw = orgMipMaxEnTexeles(t0x, t0z, t1x, t1z);
    if (raw == 0) {
        return false;
    }
    return (raw - H_BIAS) < minY;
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
    // [DELTA] (2026-11-16) ATAJO CONSERVADOR (max-mip). Si todo el terreno de la caja del rayo esta por
    // debajo del rayo, no puede tapar => claro en O(1) sin marchar. Espejo de `LadderHeights.bloquea`.
    if (orgDiceClaro(a, b, min(a.y, b.y))) {
        return false;
    }
    int ha = orgHeightAt(a.x, a.z);
    int hb = orgHeightAt(b.x, b.z);
    if (ha == H_SIN_DATO || hb == H_SIN_DATO) {
        return false;
    }
    if (a.y <= ha || b.y <= hb) {
        // [DELTA] (2026-11-15) BAJO TIERRA: ya no se abandona la prueba. Se cruza la rejilla de
        // SECCIONES (2 bits): si alguna es SOLIDA (roca maciza), el rayo esta tapado. Antes esto era
        // `return false` y la luz atravesaba el interior de una montana.
        return orgBloqueaPorSecciones(a, b);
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

    // [DELTA] (2026-11-16) FASE 4: LOS NIVELES VAN ENCADENADOS (docs/plans/luz-cascadas.md, 3.4).
    //
    // QUE ARREGLA (los dos sintomas del General, 2026-11-16). (1) EL PARCHE QUE PARPADEA: antes cada
    // nivel se calculaba por su cuenta y `orgLadder` mezcla dos vecinos por profundidad; dos
    // aproximaciones INDEPENDIENTES del mismo campo no coinciden, asi que al moverse la mezcla saltaba.
    // (2) LA LUZ EN BLOQUE UNIFORME: con `frac` = 1 (celdas de 8 y 16) una antorcha pintaba el cubo
    // ENTERO a plena intensidad; un mipmap lo promedia y lo convierte en degradado.
    //
    // COMO: la celda gruesa es el PROMEDIO de sus 8 celdas hijas del nivel anterior (es un mipmap:
    // conserva energia y patron). La geometria cuadra EXACTA porque los origenes son
    // `-16*lado + 64` / `32 - 4*lado` y `lado` se DOBLA por nivel => la hija 0 es
    // `2*(c - (16,4,16)) + (16,4,16)` y la celda gruesa cubre exactamente 2x2x2 hijas.
    // Lo prueba `LadderChainTest` con los origenes de verdad (Java), no con un texto.
    //
    // FUERA de la cobertura del nivel fino no hay hijas (cada nivel cubre +-16*lado bloques, y el
    // grueso cubre el DOBLE que el fino): ahi la celda se resuelve con el gather de siempre, y por eso
    // la luz sigue llegando a +-1024 bloques. La region encadenada (+-14*lado) cubre de sobra la banda
    // donde los dos niveles se MEZCLAN (+-8*lado), que es donde el escalon se veia.
    if (lvl > 0) {
        ivec3 h0 = 2 * (c - ivec3(16, 4, 16)) + ivec3(16, 4, 16);
        if (h0.x >= 0 && h0.x + 1 < GRID && h0.y >= 0 && h0.y + 1 < GRID_Y
                && h0.z >= 0 && h0.z + 1 < GRID) {
            int prevBase = int(pc.base) - CELLS;    // los niveles son contiguos en el atlas
            uvec3 acc = uvec3(0u);
            for (int j = 0; j < 8; j++) {
                ivec3 h = h0 + ivec3(j & 1, (j >> 1) & 1, (j >> 2) & 1);
                int idxH = prevBase + (h.x + GRID * h.y + GRID * GRID_Y * h.z);
                acc += imageLoad(ladderImage, ivec2(idxH % int(pc.atlasW), idxH / int(pc.atlasW))).rgb;
            }
            uvec3 media = (acc + uvec3(4u)) / 8u;   // redondeo, no truncamiento
            int idxG = int(pc.base) + id;
            imageStore(ladderImage, ivec2(idxG % int(pc.atlasW), idxG / int(pc.atlasW)),
                    uvec4(media, 255u));
            return;
        }
    }

    // [DELTA] (2026-11-16) GATHER LOCAL: junta los emisores de las COLUMNAS que cubre la celda (espejo
    // de `CascadeGather.celda`). Sin lista global => sin saturacion; la columna de un lago lejano tiene
    // sus emisores aunque el jugador este en otro sitio.
    int mitad = lado / 2;
    int ccx0 = orgFloorDiv(centro.x - mitad, BUCK_PASO);
    int ccx1 = orgFloorDiv(centro.x + mitad, BUCK_PASO);
    int ccz0 = orgFloorDiv(centro.z - mitad, BUCK_PASO);
    int ccz1 = orgFloorDiv(centro.z + mitad, BUCK_PASO);
    uint best = 0u;         // la intensidad (0..255) del emisor que MAS aporta
    uint bestR = 0u;
    uint bestG = 0u;
    uint bestB = 0u;
    for (int cz = ccz0; cz <= ccz1; cz++) {
        int colZ = orgFloorMod(cz, H_LADO);
        int wbz = cz * BUCK_PASO;
        for (int cx = ccx0; cx <= ccx1; cx++) {
            int base = (orgFloorMod(cx, H_LADO) + H_LADO * colZ) * BUCK_STRIDE;
            int n = int(buckets[base]);
            int wbx = cx * BUCK_PASO;
            for (int i = 0; i < n; i++) {
                uint p = buckets[base + 1 + i * 2];
                int wx = wbx + int(p & 15u);
                int wz = wbz + int((p >> 4u) & 15u);
                int wy = int((p >> 8u) & 0xFFFFu) - BUCK_YBIAS;
                int level = int((p >> 24u) & 15u);
                int dist = max(abs(wx - centro.x), max(abs(wy - centro.y), abs(wz - centro.z)));
                float w = orgEmitterWeightLadder(level, dist) * frac;
                uint i255 = uint(clamp(w, 0.0, 1.0) * 255.0 + 0.5);
                if (i255 <= best) {
                    continue;
                }
                // La oclusion solo corre para el emisor que va a GANAR (1-3 veces por celda).
                if (orgBloquea(ivec3(wx, wy, wz), centro)) {
                    continue;
                }
                uint color = buckets[base + 2 + i * 2];
                best = i255;
                bestR = color & 255u;
                bestG = (color >> 8u) & 255u;
                bestB = (color >> 16u) & 255u;
            }
        }
    }

    uint outR = best * bestR / 255u;
    uint outG = best * bestG / 255u;
    uint outB = best * bestB / 255u;

    int idx = int(pc.base) + id;
    ivec2 uv = ivec2(idx % int(pc.atlasW), idx / int(pc.atlasW));
    // Alfa 255: fuera del near tier la escalera manda (misma semantica que la autoridad del gather).
    imageStore(ladderImage, uv, uvec4(outR, outG, outB, 255u));
}