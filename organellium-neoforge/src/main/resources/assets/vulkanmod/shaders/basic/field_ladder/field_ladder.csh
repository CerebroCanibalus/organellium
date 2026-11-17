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
// [DELTA] (2026-11-16) NO ES `writeonly`: la cadena ENCADENA los niveles (el nivel L>0 lee las celdas
// del L-1: su interior es el promedio de sus 8 hijas, y su anillo se cose con el borde del anterior).
// Con `writeonly` el compilador rechaza el `imageLoad`. La visibilidad entre niveles la da la barrera
// compute->compute que pone `OrganelliumField.ladder`.
layout(binding = 0, rgba8ui) uniform uimage2D ladderImage;
// [DELTA] (2026-11-16) BUCKETS POR COLUMNA DE CHUNK (docs/plans/luz-cascadas.md; espejo de
// `CascadeGather` / `LadderEmitters`). La lista PLANA global con tope saturaba (`n=2048 max=2048` => lo
// lejano fuera). Ahora cada COLUMNA de chunk (16x16 XZ, todo Y) guarda sus K emisores mas fuertes, y una
// celda junta SOLO las columnas que cubre => local, sin saturacion, sin reordenarse al caminar.
layout(std430, binding = 1) readonly buffer EmitterBuckets {
    uint buckets[];   // por columna: [count, sello, (u0,u1) x K]
};
const int BUCK_K = 4;           // emisores por columna (ESPEJO: LadderEmitters.BUCK_K)
const int BUCK_STRIDE = 10;     // 2 + 2*K (ESPEJO: LadderEmitters.BUCK_STRIDE)
const int BUCK_PASO = 16;       // bloques por columna (ESPEJO: LadderEmitters.PASO)
const int BUCK_YBIAS = 1024;    // altura + BIAS en u0 (ESPEJO: LadderEmitters.Y_BIAS)

/**
 * [DELTA] (2026-11-16) EL SELLO DE LA COLUMNA: a que chunk pertenece. ESPEJO de `LadderEmitters.sello`.
 *
 * <p>Una columna del anillo puede seguir teniendo los emisores de OTRO chunk (el barrido se salta los
 * chunks no cargados y no la limpia). Sin este test, el gather coloca esos emisores en la posicion del
 * chunk pedido => luz donde no hay nada, clavada en el terreno. Con el test, una columna que no es la
 * del chunk pedido NO APORTA. 0 = columna vacia. (o_-)</p>
 */
uint orgSelloCol(int cx, int cz) {
    return uint(((cx & 0xFFFF) | ((cz & 0xFFFF) << 16)) + 1);
}

// [DELTA] (2026-11-14) LA OCLUSION DE LA LUZ LEJANA: el mapa de alturas (`LadderHeights` en Java).
// Un uint por chunk de la ventana (+-512 bloques): la altura del bloque SOLIDO mas alto, + BIAS, y
// 0 = sin dato (ese texel no bloquea). Sin esto la escalera repartia luz A TRAVES de las montañas
// (era el agujero declarado del kernel: "fuera de la caja la oclusion no tiene dato").
layout(std430, binding = 2) readonly buffer HeightGrid {
    uint heights[];
};

// [DELTA] (2026-11-16) LAS LUCES CLUSTERIZADAS (docs/plans/luz-clusters.md).
//
// POR QUE EXISTE: una celda de 256 bloques cubre 256 columnas x K emisores = hasta 1024 evaluaciones
// por celda, y la cola `1/d^2` de un emisor suelto se redondea a CERO a partir de ~50 bloques (atlas de
// 8 bits). De ahi nacio el AURA: una rampa de 256 bloques que el General ve como "un degradado que no
// encaja nada con Minecraft".
//
// LA LEY DEL NODO: se clusterizan las LUCES. Para un grupo de emisores de radio `s` visto desde `d`,
// `SUM_i I_i/d_i^2 = I_cluster/d^2 (1 + O((s/d)^2))` con `I_i = (L_i-1)^2/L_i` (el coeficiente de la
// cola de `orgEmitterFisica`, ver `LightClusters.intensidadDeNivel`). O sea: es LA MISMA LEY, SUMADA.
// Un pueblo de 50 luces se ve a 120 bloques; una antorcha sola no llega (0/255), como Minecraft.
//
// La piramide (2 niveles): N1 = 4x4 columnas (64x64 bloques) para las celdas de 32-64, N2 = 16x16
// columnas (256x256) para las de 128-256. ESPEJO EXACTO de `LightClusters`.
layout(std430, binding = 3) readonly buffer ClusterNodes {
    uint nodos[];        // por nodo: x, y, z (centroide), color RGB8, intensidad (bits de float), sello
};
const int NODO_STRIDE = 6;       // ESPEJO: LightClusters.STRIDE
const int NODO_GRUPO1 = 4;       // columnas por grupo N1 (ESPEJO: GRUPO1)
const int NODO_LADO1 = 17;       // ESPEJO: LADO1
const int NODO_GRUPO2 = 16;      // ESPEJO: GRUPO2
const int NODO_LADO2 = 5;        // ESPEJO: LADO2
const int NODO_BASE2 = 289;      // ESPEJO: BASE2 (NODOS1)
const int NODO_DIST_MIN = 8;     // ESPEJO: DIST_MIN
const int NODO_DESDE_NIVEL = 2;  // ESPEJO: DESDE_NIVEL

/**
 * EL SELLO DEL NODO: que region del mundo describe. ESPEJO de `LightClusters.selloNodo`.
 *
 * <p>Los indices de la piramide son un anillo MODULO `lado`, asi que una celda de la escalera que caiga
 * FUERA de la ventana (el nivel 5 llega a +-8.192 bloques) leeria el nodo de otra region y pondria luz
 * de otro sitio. Con el sello, ese nodo NO aporta: se prefiere oscuridad (que se corrige sola) a luz
 * inventada. Es la misma regla que el sello de las columnas de emisores. 0 = nodo vacio. (x_x)</p>
 */
uint orgSelloNodo(int gx, int gz) {
    return (uint(gx & 0xFFFF) | (uint(gz & 0xFFFF) << 16)) + 1u;
}

/** La irradiancia de un nodo: la cola `1/d^2` de la ley fisica, con la intensidad SUMADA. (o_-) */
float orgClusterLey(float intensidad, int dist) {
    if (intensidad <= 0.0) {
        return 0.0;
    }
    float d = float(max(dist, NODO_DIST_MIN));
    return min(1.0, intensidad / (d * d));
}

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
    uint copiar;     // != 0 => NO calcular: copiar el nivel `copiar` a este hueco (espejo)
} pc;

const int GRID = 64;        // celdas por eje XZ (ESPEJO: OrganelliumField.LADDER_GRID)
const int GRID_Y = 8;       // celdas en Y
const int CELLS = GRID * GRID_Y * GRID;   // 32768

// La ley del emisor (la MISMA que el near tier y el far tier): `dist` es CHEBYSHEV, como vanilla.
// [DELTA] (2026-11-14) se declara aqui (y no se incluye `organellium_occlusion.glsl`) para que este
// compute NO dependa de la grilla de ocupacion del near tier: esa rejilla ES la caja del campo (256
// secciones) y no llega a 200 bloques. La oclusion de la luz LEJANA la da el mapa de alturas de
// arriba (`orgBloquea`), que cuesta 16 KB y no toca nada del near tier. (o_-)
//
// [DELTA] (2026-11-16) EL AURA DE ALCANCE (decision del General: "en la aldea no deberia ver ni una
// sola degradacion; deberia ocurrir apenas como a 256 bloques").
//
// EL PROBLEMA MEDIDO: la cola fisica `(n/d)^2` vale 0,0012 a 100 bloques, y el atlas guarda 8 bits =>
// se redondea a CERO. Con eso, la luz lejana existia de 64 a ~80 bloques y moria: las casas a 100
// bloques no se degradaban, simplemente NO TENIAN DATO.
//
// LA SOLUCION: un aura LINEAL por emisor hasta `ALCANCE`, escalada por el nivel (un bloque de nivel 1
// no ilumina como la lava), y `max` con la ley fisica. De cerca NO cambia nada (a 16 bloques las dos
// valen casi lo mismo: 0,047 fisica vs 0,045 aura), y de lejos mantiene la aldea legible.
//
// POR QUE AQUI Y NO EN LA CAJA: el horneado del near tier solo mira el halo de al lado; un alcance de
// 256 bloques le costaria 33^3 secciones por muestra. La escalera ya tiene los emisores de toda la
// ventana (buckets), asi que es el unico sitio donde el aura es barata. (o_-)
/**
 * La ley FISICA del emisor: lineal dentro del nivel, cola 1/d^2 fuera. Es la que se OCLUYE. (o_-)
 */
float orgEmitterFisica(int level, int dist) {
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

// [DELTA] (2026-11-16) EL AURA SE RETIRA (la rampa lineal de 256 bloques).
//
// POR QUE: era un RELLENO. Se aplicaba a toda celda con un emisor al aire, con amplitud casi plana
// (era un `max`, no una suma) y sin oclusion => el aire a 200 bloques quedaba iluminado y todo el
// paisaje lejano flotaba en el mismo tono. Eso es exactamente lo que se lee como "degradado que no
// encaja con Minecraft". Lo sustituye la ley del NODO (`orgClusterLey`): la MISMA cola de la fisica,
// sumada sobre el grupo de luces. Lo unico que sobrevive del aura es la idea del FARO, y ahora es un
// caso de la oclusion: un nodo AL AIRE (su centroide esta por encima del suelo) se sube a la superficie
// antes de marchar, asi una aldea se ve desde fuera Y una montana en medio la tapa (que es la verdad).
// (⌒‿⌒)

void main() {
    int id = int(gl_GlobalInvocationID.x);
    if (id >= CELLS) {
        return;
    }
    // ---- [DELTA] (2026-11-16) LA CADENA: CADA NIVEL ES LA VERSION BORROSA DEL ANTERIOR ----
    //
    // EL PROBLEMA DE DISENO QUE CIERRA ESTO (por que hubo que rehacerlo dos veces): la luz lejana
    // tenia CUATRO capas independientes (lightmap de vanilla, caja, far tier, escalera) y DENTRO de
    // la escalera, cuatro niveles que se calculaban por su cuenta. Cada frontera era una costura, y
    // ninguna capa estaba construida a partir de la anterior: no habia forma de que coincidieran.
    //
    // AHORA, una sola cadena:
    //   * El GATHER es un PROMEDIO DE VOLUMEN: se evalua la ley en los OCHO sub-centros de la celda
    //     (los centros de sus octantes) y se promedia. Es la MISMA magnitud que el promedio de las
    //     hijas => el interior encadenado y el anillo no pueden tener escalas distintas.
    //     [ANTES: `ley(centro) * frac` con frac = 1, 1, 0.82, 0.10 por nivel => el brillo SALTABA
    //     entre niveles y era imposible coserlo. `frac` SE RETIRA: el promedio ya es la correccion.]
    //   * El INTERIOR de cada nivel es el PROMEDIO de sus 8 hijas del nivel anterior (mipmap): no se
    //     recalcula, se hereda.
    //   * El ANILLO nuevo (lo que este nivel cubre de mas) mezcla el gather con el BORDE del nivel
    //     anterior, extrapolado, en una rampa de 2 celdas: ahi esta la costura, y se cose en vez de
    //     cortarse.
    //
    // El muestreo (`orgLadder`) elige nivel por distancia AL MUNDO y mezcla dos consecutivos. Ahora
    // coinciden porque uno es la version borrosa del otro. (o_-)
    int lvl = int(pc.nivel);
    int lado = 8 << lvl;                  // bloques por celda: 8, 16, 32, 64

    ivec3 c = ivec3(id % GRID, (id / GRID) % GRID_Y, id / (GRID * GRID_Y));
    ivec3 minBlk = ivec3(int(pc.originX), int(pc.originY), int(pc.originZ)) + c * lado;
    ivec3 centro = minBlk + lado / 2;

    int idxSalida = int(pc.base) + id;

    // [DELTA] (2026-11-16) MODO APAGADO: este nivel NO se calcula (queda fuera de la distancia de
    // dibujado). Se escribe CERO para que no quede luz vieja de otra vuelta en un hueco que el muestreo
    // pudiera mezclar. (o_-)
    if (pc.copiar != 0u) {
        imageStore(ladderImage, ivec2(idxSalida % int(pc.atlasW), idxSalida / int(pc.atlasW)),
                uvec4(0u, 0u, 0u, 255u));
        return;
    }

    // ---- 1) EL INTERIOR: herencia del nivel anterior (mipmap). ----
    // La geometria cuadra EXACTA: los origenes son `-16*lado + 64` / `32 - 4*lado` y `lado` se DOBLA
    // por nivel => la hija 0 es `2*(c - (16,4,16)) + (16,4,16)` y la celda gruesa cubre 2x2x2 hijas.
    // Lo fija `LadderChainTest` con los origenes de verdad (Java), no con un texto.
    ivec3 h0 = ivec3(0);
    bool encadenable = false;
    if (lvl > 0) {
        // La mitad de la rejilla es el centro: la hija 0 de la celda central es ella misma. Se escribe
        // con las constantes (antes eran los literales 16 y 4, atados a una rejilla de 32).
        h0 = 2 * (c - ivec3(GRID / 2, GRID_Y / 2, GRID / 2)) + ivec3(GRID / 2, GRID_Y / 2, GRID / 2);
        encadenable = (h0.x >= 0 && h0.x + 1 < GRID && h0.y >= 0 && h0.y + 1 < GRID_Y
                && h0.z >= 0 && h0.z + 1 < GRID);
    }
    if (encadenable) {
        int prevBase = int(pc.base) - CELLS;    // los niveles son contiguos en el atlas
        uvec3 acc = uvec3(0u);
        for (int j = 0; j < 8; j++) {
            ivec3 h = h0 + ivec3(j & 1, (j >> 1) & 1, (j >> 2) & 1);
            int idxH = prevBase + (h.x + GRID * h.y + GRID * GRID_Y * h.z);
            acc += imageLoad(ladderImage, ivec2(idxH % int(pc.atlasW), idxH / int(pc.atlasW))).rgb;
        }
        // Redondeo (no truncamiento) y alfa 255: fuera del near tier manda la escalera.
        imageStore(ladderImage, ivec2(idxSalida % int(pc.atlasW), idxSalida / int(pc.atlasW)),
                uvec4((acc + uvec3(4u)) / 8u, 255u));
        return;
    }

    // ---- 2) EL GATHER: la luz que llega al VOLUMEN de la celda. ----
    // Se SUMA (no se maximiza): dos focos en zonas distintas suman su irradiancia, como en la fisica.
    // El clamp a 1 se hace al final, por canal.
    int sueloCelda = orgHeightAt(centro.x, centro.z);
    ivec3 objetivo = centro;
    if (sueloCelda != H_SIN_DATO && sueloCelda < objetivo.y) {
        objetivo.y = sueloCelda;
    }
    vec3 acc = vec3(0.0);
    if (lvl >= NODO_DESDE_NIVEL) {
        // ---- LUCES CLUSTERIZADAS: los nodos que cubren la celda y su vecindad (3x3). ----
        int nl = (lvl <= 3) ? 1 : 2;
        int grupos = (nl == 1) ? NODO_GRUPO1 : NODO_GRUPO2;
        int ladoN = (nl == 1) ? NODO_LADO1 : NODO_LADO2;
        int baseN = (nl == 1) ? 0 : NODO_BASE2;
        int ancho = grupos * BUCK_PASO;          // bloques que cubre un nodo
        int gx0 = orgFloorDiv(centro.x, ancho) - 1;
        int gz0 = orgFloorDiv(centro.z, ancho) - 1;
        for (int gz = gz0; gz <= gz0 + 2; gz++) {
            for (int gx = gx0; gx <= gx0 + 2; gx++) {
                int o = (baseN + orgFloorMod(gx, ladoN) + ladoN * orgFloorMod(gz, ladoN)) * NODO_STRIDE;
                if (nodos[o + 5] != orgSelloNodo(gx, gz)) {
                    continue;                    // el nodo es de OTRA region (anillo modulo): no aporta
                }
                float inten = uintBitsToFloat(nodos[o + 4]);
                if (inten <= 0.0) {
                    continue;                    // nodo vacio (y la mayoria lo estan: 314 en total)
                }
                ivec3 p = ivec3(int(nodos[o]), int(nodos[o + 1]), int(nodos[o + 2]));
                // EL FARO: si el centroide esta al aire (por encima del suelo de su columna), se sube a
                // la superficie. Asi una aldea se ve desde fuera y una montana en medio la TAPA.
                int hN = orgHeightAt(p.x, p.z);
                if (hN != H_SIN_DATO && p.y >= hN) {
                    p.y = max(p.y, hN);
                }
                int dist = max(abs(p.x - objetivo.x), max(abs(p.y - objetivo.y), abs(p.z - objetivo.z)));
                uint i8 = uint(orgClusterLey(inten, dist) * 255.0 + 0.5);
                if (i8 == 0u) {
                    continue;                    // no aporta: ni se marcha (la oclusion es lo caro)
                }
                if (orgBloquea(p, objetivo)) {
                    continue;
                }
                uint c = nodos[o + 3];
                float w = float(i8) / 255.0;
                acc += w * vec3(float(c & 255u) / 255.0, float((c >> 8u) & 255u) / 255.0,
                        float((c >> 16u) & 255u) / 255.0);
            }
        }
    } else {
        // ---- LOS EMISORES POR COLUMNA (capas 0 y 1: pegadas a la caja, donde el detalle importa). ----
        int cuarto = lado / 4;                // medio lado de sub-celda: los 8 centros de octante
        int mitad = lado / 2;
        int ccx0 = orgFloorDiv(centro.x - mitad, BUCK_PASO);
        int ccx1 = orgFloorDiv(centro.x + mitad, BUCK_PASO);
        int ccz0 = orgFloorDiv(centro.z - mitad, BUCK_PASO);
        int ccz1 = orgFloorDiv(centro.z + mitad, BUCK_PASO);
        for (int cz = ccz0; cz <= ccz1; cz++) {
            int colZ = orgFloorMod(cz, H_LADO);
            int wbz = cz * BUCK_PASO;
            for (int cx = ccx0; cx <= ccx1; cx++) {
                int base = (orgFloorMod(cx, H_LADO) + H_LADO * colZ) * BUCK_STRIDE;
                // EL SELLO: la columna tiene que ser la de ESTE chunk. Si no, sus emisores son de otro
                // sitio (el barrido no la reescribio) y colocarlos aqui inventaria luz. (o_-)
                if (buckets[base + 1] != orgSelloCol(cx, cz)) {
                    continue;
                }
                int n = int(buckets[base]);
                int wbx = cx * BUCK_PASO;
                for (int i = 0; i < n; i++) {
                    uint p = buckets[base + 2 + i * 2];
                    int wx = wbx + int(p & 15u);
                    int wz = wbz + int((p >> 4u) & 15u);
                    int wy = int((p >> 8u) & 0xFFFFu) - BUCK_YBIAS;
                    int level = int((p >> 24u) & 15u);
                    // PROMEDIO DE VOLUMEN: la ley en los 8 centros de octante de la celda.
                    float wAcum = 0.0;
                    for (int j = 0; j < 8; j++) {
                        ivec3 sub = centro + ivec3((j & 1) != 0 ? cuarto : -cuarto,
                                ((j >> 1) & 1) != 0 ? cuarto : -cuarto,
                                ((j >> 2) & 1) != 0 ? cuarto : -cuarto);
                        int dist = max(abs(wx - sub.x), max(abs(wy - sub.y), abs(wz - sub.z)));
                        wAcum += orgEmitterFisica(level, dist);
                    }
                    uint i8 = uint(clamp(wAcum * 0.125, 0.0, 1.0) * 255.0 + 0.5);
                    if (i8 == 0u) {
                        continue;                // no aporta: ni se marcha
                    }
                    // La oclusion mide contra el SUELO de la celda (`objetivo`), no contra su centro
                    // (una celda gruesa tiene el centro en el aire y el rayo pasaba sobre la cresta).
                    if (orgBloquea(ivec3(wx, wy, wz), objetivo)) {
                        continue;
                    }
                    uint c = buckets[base + 3 + i * 2];
                    float w = float(i8) / 255.0;
                    acc += w * vec3(float(c & 255u) / 255.0, float((c >> 8u) & 255u) / 255.0,
                            float((c >> 16u) & 255u) / 255.0);
                }
            }
        }
    }
    vec3 rgb = clamp(acc, 0.0, 1.0);
    uint outR = uint(rgb.r * 255.0 + 0.5);
    uint outG = uint(rgb.g * 255.0 + 0.5);
    uint outB = uint(rgb.b * 255.0 + 0.5);

    // ---- 3) EL ANILLO: se cose con el BORDE del nivel anterior en una rampa de 2 celdas. ----
    if (lvl > 0) {
        // El borde del nivel anterior, LEIDO EN LA CELDA FINA MAS CERCANA (lectura clampada): es el
        // valor que el interior de este nivel tiene justo al lado, asi que la rampa arranca pegada.
        ivec3 hc = clamp(h0, ivec3(0), ivec3(GRID - 1, GRID_Y - 1, GRID - 1));
        int idxE = (int(pc.base) - CELLS) + (hc.x + GRID * hc.y + GRID * GRID_Y * hc.z);
        uvec3 borde = imageLoad(ladderImage, ivec2(idxE % int(pc.atlasW), idxE / int(pc.atlasW))).rgb;
        // Cuanto mas alla del interior esta la celda, en celdas FINAS (la hija valida mas alta es
        // GRID-2 / GRID_Y-2). Rampa de 4 celdas finas = 2 celdas gruesas.
        ivec3 fuera = max(max(-h0, h0 - ivec3(GRID - 2, GRID_Y - 2, GRID - 2)), ivec3(0));
        int dk = max(fuera.x, max(fuera.y, fuera.z));
        float t = clamp(1.0 - float(dk) / 4.0, 0.0, 1.0);
        uvec3 mezcla = uvec3(round(mix(vec3(outR, outG, outB), vec3(borde), t)));
        imageStore(ladderImage, ivec2(idxSalida % int(pc.atlasW), idxSalida / int(pc.atlasW)),
                uvec4(mezcla, 255u));
        return;
    }

    imageStore(ladderImage, ivec2(idxSalida % int(pc.atlasW), idxSalida / int(pc.atlasW)),
            uvec4(outR, outG, outB, 255u));
}