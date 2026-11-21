#version 450

// [DELTA] (2026-11-16) EL PASE DE LA COLA: la unica luz que hay que CALCULAR.
//
// QUE ESCRIBE: la COLA de las fuentes (la luz que pasa de `nivel` bloques), y NADA MAS. Ver la cabecera
// de `PaseLuz` para la ley completa; en corto:
//
//     NUCLEO = (nivel + 1 - d) / 16      el circulo de vanilla. NO se calcula aqui: lo tiene el lightmap
//                                        del vertice (1 bloque) y la caja horneada (1 muestra/bloque).
//     COLA   = (nivel-1)^2 / (nivel*d^2) lo que vanilla no tiene. Es de BAJA FRECUENCIA, por eso una
//                                        rejilla de 16 bloques la representa sin degradarla.
//
// POR QUE ESA SEPARACION (hipotesis de la penumbra, Radiance Cascades): la resolucion ESPACIAL que hace
// falta es inversa a la distancia, y la ANGULAR es proporcional. Cerca: 1 bloque de detalle y una fuente.
// Lejos: ningun detalle y todas las fuentes sumadas. Intentar hacer las dos cosas con un solo campo y una
// sola rejilla es lo que produjo, uno detras de otro, el aura, el cubo, el velo y el lienzo blanco.
//
// EL ARBOL: agrega la SUMA de la cola con un criterio de error de 1/255 por nodo, y el kernel suma lo
// que devuelve. La HOJA es una columna de chunk: la cola exacta de sus top-K mas el RESTO de la columna
// como un cluster (asi una columna con lava no se queda 16 veces mas apagada).
//
// LA OCLUSION: un rayo por nodo (no por emisor) y va POR ENCIMA DEL HORIZONTE: se levantan los dos
// extremos. Un rayo a ras de suelo lo apaga cualquier mogote.
//
// NO HAY `frac`, NI `AURA`, NI `pc.copiar`, NI CADENA. Y la rejilla se ancla a la COLUMNA (el suelo), no
// a la altura del centro de la celda: la cola es un campo 2D sobre XZ, sin rayado en Y.

layout(local_size_x = 64) in;

// El COMPOSITO del campo (el mismo `Sampler6` que lee el terreno): el pase vive en las filas de abajo.
layout(binding = 0, rgba8ui) uniform uimage2D ladderImage;

// EL ARBOL DE CLUSTERS (espejo EXACTO de `ArbolLuz`): cabecera con las raices no vacias + nodos.
layout(std430, binding = 1) readonly buffer ArbolLuz {
    uint nodos[];
};
const int NODO_CAB = 32;         // ESPEJO: ArbolLuz.CAB
const int NODO_STRIDE = 12;      // ESPEJO: ArbolLuz.STRIDE
/** Los hijos valen esto cuando el nodo es una HOJA (no se puede usar -1 con `uint`). */
const uint NODO_HOJA = 0xFFFFFFFFu;
const int NODO_Y_BIAS = 1024;    // la Y viaja con bias para que sea un uint positivo
const int NODO_POS_BIAS = 2048;  // la X/Z viajan relativas a la ventana, con bias

/** La distancia minima de la ley (ESPEJO: ArbolLuz.DIST_MIN). */
const int NODO_DIST_MIN = 8;
/** El error maximo por nodo, en 8 bits (ESPEJO: ArbolLuz.ERROR_MAX). */
const float NODO_ERROR = 1.0 / 255.0;
/** EL TOPE DE LA COLA (ESPEJO: `PaseLuz.TAIL_MAX`). Es la garantia de que el campo lejano no puede
 *  pintar blanco: con la lava de una columna sumando ~31.000 de intensidad, sin tope el terreno entero
 *  salia a 255 (el "lienzo blanco" del 16-11). (x_x)
 *
 *  `[DELTA] (2026-11-16, noche 2)` ERA 0,2 (51/255) y con ese tope el resplandor de un campo de lava
 *  dejaba un VELO del 20 % de luz sobre todo el terreno visible: una capa de pintura. 0,12 (31/255) se lee
 *  como resplandor y no altera el color de una superficie oscura. */
const float COLA_MAX = 0.2;

// La oclusion: el mapa de alturas (y la rejilla de secciones para las cuevas). Va en el MISMO buffer
// que antes, asi que las constantes no cambian.
layout(std430, binding = 2) readonly buffer HeightGrid {
    uint heights[];
};
const int H_LADO = 65;
const int H_BIAS = 1024;
const int H_PASO = 8;
const int H_SIN_DATO = -32000;
const int S_LADO = 64;
const int S_ALTO = 16;
const int S_BASE = 4225;
const int S_PASO = 16;
const int S_AIRE = 0;
const int S_SOLIDA = 1;
const int MIP_LEVELS = 7;
const int MIP_BASE = 8321;
const int MIP_DIM[7] = int[7](33, 17, 9, 5, 3, 2, 1);
const int MIP_OFF[7] = int[7](0, 1089, 1378, 1459, 1484, 1493, 1497);

// Las fuentes de la hoja: el bucket por columna de `LadderEmitters` (ESPEJO de sus constantes).
layout(std430, binding = 3) readonly buffer EmitterBuckets {
    uint buckets[];
};
const int BUCK_K = 8;
const int BUCK_STRIDE = 18;      // 2 + 2*K
const int BUCK_PASO = 16;
const int BUCK_YBIAS = 1024;
const int RESTO_I = 76050;       // 4225 * BUCK_STRIDE
const int RESTO_Y = 80275;       // RESTO_I + 4225
const int RESTO_RGB = 84500;     // RESTO_Y + 4225

layout(push_constant) uniform PasePush {
    int ventanaX;    // el centro de la ventana, en bloques: las X/Z del arbol son relativas a el
    int ventanaZ;
    uint base;       // el primer texel del atlas donde escribe este pase
    int originX;     // el origen de la rejilla, en bloques de mundo
    int originY;
    int originZ;
    uint atlasW;
    /**
     * [DELTA] LUMINA 2.0 (2026-11-19, T11) **LA GANANCIA DE LA COLA, EN CALIENTE.**
     *
     * <p>Estaba compilada como una constante (`COLA_GANANCIA`, 4,0) y por eso la magnitud del campo
     * lejano NO se podia medir: para cambiar el numero habia que recompilar y correr otra sesion, y el
     * ruido entre sesiones es del 2-3 % (landmine 6). Con el valor en el push constant, la ganancia es
     * una PERILLA (`organellium.light.field.colaGanancia`) y el A/B se hace con el MISMO cliente, que es
     * la unica forma de ver un efecto fino (landmine 138). El tope no se mueve: `x/(1+x)` sigue acotado
     * por `COLA_MAX`, la ganancia solo decide CUANTO ANTES se llega a el. (o_-)</p>
     */
    float ganancia;
} pc;

const int GRID = 64;
const int GRID_Y = 1;                     // la cola es 2D sobre XZ (ESPEJO: OrganelliumField.LADDER_GRID_Y)
const int CELLS = GRID * GRID_Y * GRID;   // 4096
/**
 * [DELTA] LUMINA 2.0 S2 (2026-11-20) **4 BLOQUES POR CELDA, NO 8.**
 *
 * <p>La rejilla son 4.096 celdas (64x64). Con 16 bloques cubria +-512 (el doble de la distancia de
 * render); con 8, +-256. <b>Con 4 cubre +-128</b>, que es el radio en el que el reporte pide fidelidad,
 * y a cambio la celda mide la mitad otra vez en todo el campo visible. Coste: CERO memoria y CERO
 * calculo (mismo dispatch de 4.096 hilos); lo que se pierde es el anillo de 128 a 256 bloques.</p>
 *
 * <p><b>POR QUE (medido el 20-11)</b>: un lago de 9x9 daba el campo un <b>43 % mas brillante por un lado
 * que por el otro</b> (0,3089 en -X contra 0,2167 en +X, escena `charco-lago`). Con celdas de 8 el lago
 * cae a caballo entre DOS celdas: la de un lado toma el centro de la fuente y la del otro la vecina a
 * medias. La celda es una MUESTRA de un campo liso y con 4 bloques la interpolacion tiene el doble de
 * puntos.</p>
 *
 * <p>El muestreo (`orgLadderSample` / `orgLadderDir` / `orgLadderDirTono`) tiene que decir el MISMO numero
 * (`ORG_LADDER_LADO`): si divergen, la cola se lee corrida 8 bloques por celda y nadie sabria por que.
 * (x_x)</p>
 */
const int PASE_LADO = 4;
/** La rejilla cubre 64*4 = 256 bloques de lado (+-128 desde la caja). */
const int PASE_LADO_TOTAL = 64 * PASE_LADO;
/** Cuanto se levantan los dos extremos del rayo (la luz lejana viaja por el aire, no a ras de suelo). */
const int RAYO_LEVANTE = 6;
/**
 * [DELTA] S1 (2026-11-20) **EL EMISOR ENTERRADO NO ALUMBRA LA SUPERFICIE (margen en bloques).**
 *
 * <p>MEDIDO (S0): con la escalera encendida el suelo daba 0,1489 a 26 bloques de la lava y 0,1481 a
 * 46 (-0,5 %): un PLATO. Con `light.ladder=false`, 0,1510 y 0,1373 (gris): el campo decae. El plato
 * era esta capa, y su causa: cuando un extremo del rayo estaba bajo tierra se abandonaba la prueba de
 * alturas y se pasaba a la rejilla de secciones, que devuelve MIXTA para una cueva (roca con aire) y
 * MIXTA **no tapa** por contrato. La lava ENTERRADA del mundo (miles de columnas: `conLuz=5801`)
 * sumaba `1/d^2` en la superficie atravesando el terreno => el `x/(1+x)` se saturaba en toda la escena.</p>
 *
 * <p>El mapa de alturas es el TECHO de cada columna: un emisor por debajo del techo de SU columna esta
 * tapado para todo receptor por encima del suyo. Un lago en la superficie no se toca; uno en un pozo
 * tampoco (el techo de su columna es el fondo). (o_-)</p>
 */
const int ENTERRADO_MARGEN = 2;
/** El tope de nodos que se visitan por celda (el contrato mide ~56; 192 es el cinturon). */
const int VISITAS_TOPE = 192;

/** Division hacia -infinito. ESPEJO de `LadderHeights.floorDiv`. */
int orgFloorDiv(int a, int b) {
    return (a >= 0) ? (a / b) : -(((-a) + b - 1) / b);
}

/** Modulo corregido (el `%` de GLSL con negativos no esta definido). */
int orgFloorMod(int v, int m) {
    int r = v - m * orgFloorDiv(v, m);
    return r < 0 ? r + m : r;
}

/** Division con truncamiento hacia cero (la `/` de GLSL con negativos es indefinida). */
int orgDivTrunc(int a, int b) {
    int q = abs(a) / b;
    return (a < 0) ? -q : q;
}

/** El estado de una seccion de mundo (ANILLO). */
int orgSecEstado(ivec3 sec) {
    int sx = orgFloorMod(sec.x, S_LADO);
    int sy = orgFloorMod(sec.y, S_ALTO);
    int sz = orgFloorMod(sec.z, S_LADO);
    int idx = sx + S_LADO * (sy + S_ALTO * sz);
    uint w = heights[S_BASE + (idx >> 4)];
    return int((w >> uint((idx & 15) * 2)) & 3u);
}

/** La marcha bajo tierra: solo una seccion SOLIDA bloquea. */
bool orgBloqueaPorSecciones(ivec3 a, ivec3 b) {
    ivec3 d = b - a;
    int n = (max(abs(d.x), max(abs(d.y), abs(d.z))) + S_PASO - 1) / S_PASO;
    for (int i = 1; i < n; i++) {
        ivec3 p = a + ivec3(orgDivTrunc(d.x * i, n), orgDivTrunc(d.y * i, n), orgDivTrunc(d.z * i, n));
        ivec3 sec = ivec3(orgFloorDiv(p.x, 16), orgFloorDiv(p.y, 16), orgFloorDiv(p.z, 16));
        if (orgSecEstado(sec) == S_SOLIDA) {
            return true;
        }
    }
    return false;
}

/** La altura de la superficie (H_SIN_DATO si ese chunk no se ha barrido). */
int orgHeightAt(int wx, int wz) {
    int tx = orgFloorMod(orgFloorDiv(wx, 16), H_LADO);
    int tz = orgFloorMod(orgFloorDiv(wz, 16), H_LADO);
    uint v = heights[tz * H_LADO + tx];
    return (v == 0u) ? H_SIN_DATO : int(v) - H_BIAS;
}

/** El maximo CRUDO de la caja de texeles [tx0..tx1]x[tz0..tz1] del max-mip. */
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

/** El atajo conservador: el rayo es claro si TODO el terreno de su caja esta por debajo. */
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

/** La marcha: ¿una montana tapa el segmento de `a` a `b`? (las dos reglas declaradas de siempre) */
bool orgBloquea(ivec3 a, ivec3 b) {
    int ha = orgHeightAt(a.x, a.z);
    int hb = orgHeightAt(b.x, b.z);
    // [DELTA] S1-bis (2026-11-20): el ATAJO del max-mip solo puede decir "claro" si las DOS columnas
    // tienen techo medido; si falta una, decide la marcha exacta (ESPEJO de LadderHeights).
    if (ha != H_SIN_DATO && hb != H_SIN_DATO && orgDiceClaro(a, b, min(a.y, b.y))) {
        return false;
    }
    if (hb == H_SIN_DATO) {
        return false;                 // sin dato en el RECEPTOR: se calla (la regla de siempre)
    }
    // [DELTA] S1-bis (2026-11-20) **SIN DATO DE ALTURA NO SE ALUMBRA HACIA ARRIBA.**
    //
    // MEDIDO (S1): con la regla del emisor enterrado el campo NO cambio (0,1489 / 0,1481, igual que
    // antes), y el log lo explica: `escalera-alturas: texeles=609/4225`. La ventana de la escalera son
    // 65x65 texeles (+-512 bloques) pero solo hay dato donde el chunk esta CARGADO (+-200): el 86 %
    // de la ventana es H_SIN_DATO, y la regla vieja ("no saber nunca puede apagar nada") devolvia
    // `false` => miles de emisores sin oclusion evaluable sumaban `1/d^2` y saturaban el tope.
    //
    // LA ASIMETRIA, que es la que manda: un emisor sin techo medido puede alumbrar HACIA ABAJO (de una
    // cueva a otra cueva no hay terreno desconocido de por medio) pero NO hacia arriba, porque la
    // unica forma de llegar es cruzar un terreno que no hemos medido. Es `canSeeSky` de vanilla, con
    // el techo por columna en vez de un unico mapa por chunk. (o_-)
    if (ha == H_SIN_DATO) {
        return b.y > a.y + ENTERRADO_MARGEN;
    }
    // [DELTA] S1 (2026-11-20): el emisor enterrado no alumbra la superficie (ESPEJO de LadderHeights).
    if (a.y < ha - ENTERRADO_MARGEN && b.y > hb + ENTERRADO_MARGEN) {
        return true;
    }
    if (a.y <= ha || b.y <= hb) {
        return orgBloqueaPorSecciones(a, b);
    }
    ivec3 d = b - a;
    int n = (max(abs(d.x), max(abs(d.y), abs(d.z))) + H_PASO - 1) / H_PASO;
    if (n < 2) {
        return false;
    }
    for (int i = 1; i < n; i++) {
        ivec3 p = a + ivec3(orgDivTrunc(d.x * i, n), orgDivTrunc(d.y * i, n), orgDivTrunc(d.z * i, n));
        int h = orgHeightAt(p.x, p.z);
        if (h != H_SIN_DATO && p.y <= h) {
            return true;
        }
    }
    return false;
}

/**
 * LA COLA de un emisor: lo que vanilla NO tiene, `(nivel-1)^2 / (nivel*d^2)`, y CERO dentro del
 * circulo de vanilla.
 *
 * <p>[DELTA] (2026-11-16) ESTE ES EL CAMBIO DE FONDO DEL DIA. Antes esta funcion devolvia la ley
 * completa (lineal dentro del nivel, cola fuera), asi que el pase lejano escribia tambien el NUCLEO de
 * cada fuente en una rejilla de 16 bloques: un charco de 1 bloque de detalle dibujado con celdas de 16.
 * Eso es el "cubo enorme", el borde duro y el velo. El nucleo NO se toca aqui: lo entrega vanilla en el
 * vertice (1 bloque) y, dentro de la caja, el campo horneado (1 muestra por bloque). El pase lejano solo
 * tiene que poner lo que no existe en ningun otro sitio: la cola. (⌒‿⌒)</p>
 */
float orgEmitterNucleo(int level, int dist) {
    if (level <= 0) {
        return 0.0;
    }
    return max(0.0, float(level + 1 - dist) / 16.0);
}

float orgEmitterCola(int level, int dist) {
    if (level <= 1 || dist <= level) {
        return 0.0;
    }
    // [DELTA] (2026-11-16, noche) LA RADIANCIA, NO `(L-1)^2/L`: ESPEJO de `PaseLuz.intensidadDeNivel`.
    // Con 12 en vez de 1, un lago de lava sumaba 19.134 y la cola se quedaba PLANA a tope por 309
    // bloques: el mundo entero barnizado y los charcos saturados a blanco (color perdido).
    float n = float(min(level, 15)) / 15.0;
    float d = float(max(dist, 1));
    return (n * n) / (d * d);
}

/**
 * ACUMULA una contribucion de COLA (intensidad y color).
 *
 * <p>[DELTA] (2026-11-16) **SE SUMA**. Los dos extremos que probamos estaban mal por el MISMO motivo:
 * el pase estaba escribiendo tambien el NUCLEO. Sumando el nucleo de todos los emisores el terreno se
 * iba a blanco (el velo); tomando el maximo, el resultado dejaba de depender de CUANTA luz hay alli (una
 * antorcha y un pueblo daban lo mismo, que es el "degradado que no encaja"). Lo unico que se suma ahora
 * es la COLA, que es aditiva por fisica -la irradiancia de varias fuentes se suma- y esta acotada por
 * COLA_MAX, asi que sumar no puede volver a pintar blanco. (⌒‿⌒)</p>
 */
/** El color empaquetado `r | g<<8 | b<<16` como vector 0..1. (o_-) */
vec3 orgColor(uint color) {
    return vec3(float(color & 255u), float((color >> 8u) & 255u), float((color >> 16u) & 255u)) / 255.0;
}

/**
 * [DELTA] (2026-11-17, noche 2) **EL TONO ES EL DE LA FUENTE DOMINANTE, NO LA MEDIA.**
 *
 * <p>Con la media ponderada, una celda con una antorcha y una lampara de redstone daba un color intermedio
 * para las DOS: el General lo describio como "al alejarme las luces no mantienen su color, se van a naranja
 * todas". Una celda no tiene un color: tiene el color de la fuente que manda en ella. Se queda el color de
 * la fuente con mas peso `1/d^2` y punto. (⌒‿⌒)</p>
 */
void orgVotaTono(inout float mejorW, inout vec3 mejorColor, inout vec3 mejorPos,
        float w, uint color, vec3 pos) {
    if (w > mejorW) {
        mejorW = w;
        mejorColor = orgColor(color);
        // [DELTA] LUMINA 2.0 (2026-11-19, T7) **LA DIRECCION DE LA FUENTE QUE MANDO.**
        // Se guarda con el tono porque es el mismo voto: la celda no tiene "una direccion", tiene la
        // de la fuente que mas la ilumina (igual que el tono, que tampoco es la media - landmine 144).
        mejorPos = pos;
    }
}

/**
 * EL TONO DE LA CELDA (punto 2 del 16-11, tarde): **de que COLOR es la luz que hay aqui**.
 *
 * <p>POR QUE NO BASTA CON GUARDAR `intensidad * color`: el atlas es RGBA8 y el color premultiplicado
 * pierde el TONO justo cuando mas falta hace. Una antorcha a 300 bloques aporta 1/255: al guardarla
 * premultiplicada el tono se queda en UN nivel por canal y el naranja se colapsa a amarillo o a blanco.
 * El General lo dijo sin rodeos: "la luz con color se debe mantener a la distancia, nada de luz blanca".
 * Guardando el tono NORMALIZADO (el canal mas fuerte a 255) el color tiene los 8 bits enteros A CUALQUIER
 * distancia, y la magnitud va aparte, en el alfa. Por eso el pase escribe `uvec4(tono, magnitud)`.
 * (⌒‿⌒)</p>
 *
 * <p>El tono se vota con TODAS las fuentes que iluminan la celda -nucleo y cola-, ponderadas por lo que
 * dan EN ELLA: asi, si hay una antorcha al lado, el tono es el de la antorcha y no el de la lava que hay
 * a 200 bloques. (o_-)</p>
 */
vec3 orgTono(vec3 acumuladoTono, float peso) {
    float m = max(acumuladoTono.r, max(acumuladoTono.g, acumuladoTono.b));
    if (peso <= 1e-6 || m <= 1e-6) {
        return vec3(1.0);                    // sin dato: blanco = neutro (no tiñe nada)
    }
    return acumuladoTono / m;
}

/**
 * [DELTA] S1-ter (2026-11-20) **UN APORTE TAPADO NO SUMA, AUNQUE NO PAGUE LA MARCHA.**
 *
 * <p>MEDIDO (S1-bis): quitar las fuentes SIN techo medido no movio el campo (0,1489 / 0,1481) ni
 * `plano=20b`. Las que saturan estan DENTRO del area cargada, y se saltan la oclusion por una regla de
 * rendimiento: *"el aporte que no llega a 1/4 de nivel no paga una marcha (se toma por visible)"*.
 * Miles de aportes diminutos, cada uno inofensivo, suman dos ordenes de magnitud por encima del tope.
 * El defecto es el de siempre: conservador por pieza, catastrofico en agregado.</p>
 *
 * <p>La prueba es O(1) y no marcha: el mapa de alturas es el TECHO de la columna del emisor. Un nodo
 * por debajo de su techo esta tapado para un receptor de superficie. Sin techo medido tampoco suma
 * (S1-bis). El TONO si sigue votando: el color a distancia era deliberado y no depende de la
 * oclusion. (o_-)</p>
 */
bool orgTapadoPorTecho(ivec3 p) {
    int hp = orgHeightAt(p.x, p.z);
    return (hp == H_SIN_DATO) || (p.y < hp - ENTERRADO_MARGEN);
}

void main() {
    int id = int(gl_GlobalInvocationID.x);
    if (id >= CELLS) {
        return;
    }
    ivec3 c = ivec3(id % GRID, (id / GRID) % GRID_Y, id / (GRID * GRID_Y));
    ivec3 centro = ivec3(int(pc.originX), int(pc.originY), int(pc.originZ)) + c * PASE_LADO
            + PASE_LADO / 2;

    // El objetivo del rayo es el SUELO de la celda: la cola se ve en la SUPERFICIE. Ojo, es el suelo de
    // la columna, no "el suelo si esta mas bajo": [DELTA] (2026-11-16) SIEMPRE la altura de la columna.
    //
    // POR QUE SIEMPRE (y no solo cuando el centro queda por encima): la cola varia a escala de decenas de
    // bloques, asi que lo que manda es DONDE esta el suelo, no a que altura cae el centro de la celda. Con
    // el clamp a medias, las celdas por debajo del suelo se evaluaban bajo tierra (ocluidas => 0) y el
    // vertice del terreno interpolaba entre una celda encendida y una apagada: un rayado horizontal que
    // dependia de la altura del jugador (reportado: "la luz aparece solo si me levanto en el aire"). Con
    // la columna entera al mismo valor la cola es un campo 2D sobre XZ: sin rayado y sin costuras. El
    // precio declarado es una fuga de <= COLA_MAX hacia una cueva que tenga una aldea justo encima. (o_-)
    ivec3 objetivo = centro;
    int h = orgHeightAt(centro.x, centro.z);
    if (h != H_SIN_DATO) {
        objetivo.y = h;
    }
    // POR ENCIMA DEL HORIZONTE: la luz lejana viaja por el aire; un rayo a ras de suelo lo apaga
    // cualquier mogote y el borde del charco sale duro. (x_x)
    ivec3 hasta = objetivo + ivec3(0, RAYO_LEVANTE, 0);

    // [DELTA] (2026-11-16, tarde) TRES ACUMULADORES Y NO UNO: la MAGNITUD de la cola (lo que se suma),
    // el TONO ponderado por lo que cada fuente da aqui (nucleo + cola) y el peso de ese tono. El tono y
    // la magnitud viajan SEPARADOS al atlas (ver `orgTono`).
    float magAcc = 0.0;
    float mejorW = 0.0;
    vec3 mejorColor = vec3(1.0);
    vec3 mejorPos = vec3(0.0);
    int pila[48];
    int sp = 0;
    int nRaices = int(nodos[0]);
    for (int r = 0; r < nRaices && sp < 48; r++) {
        pila[sp++] = int(nodos[1 + r]);
    }
    int visitas = 0;
    while (sp > 0 && visitas < VISITAS_TOPE) {
        visitas++;
        int idx = pila[--sp];
        int o = NODO_CAB + idx * NODO_STRIDE;
        float inten = uintBitsToFloat(nodos[o + 4]);
        if (inten <= 0.0) {
            continue;
        }
        int wx = int(nodos[o]) + pc.ventanaX - NODO_POS_BIAS;
        int wy = int(nodos[o + 1]) - NODO_Y_BIAS;
        int wz = int(nodos[o + 2]) + pc.ventanaZ - NODO_POS_BIAS;
        ivec3 p = ivec3(wx, wy, wz);
        int d = max(abs(wx - centro.x), max(abs(objetivo.y - wy), abs(wz - centro.z)));
        int dm = max(d, NODO_DIST_MIN);
        // [DELTA] LUMINA 2.0 P8 (2026-11-18): **EL NODO ES UN AREA LIGHT, NO UN PUNTO.**
        //
        // Un nodo de este arbol no es una fuente: es un GRUPO de fuentes de lado `ladoN`. Tratarlo como
        // un punto con `1/d^2` tiene los dos defectos de siempre: de cerca EXPLOTA (d -> 0) y de lejos
        // se apaga como si fuera una cerilla. La irradiancia de una superficie emisiva de radio `r` es
        // `E / (d^2 + r^2)`:
        //   - con `d >> r` es el `1/d^2` de siempre (no cambia NADA en el campo lejano: G1 intacta);
        //   - con `d ~ r` vale la mitad y no crece sin freno al acercarse;
        //   - y una lava de 30x30 conserva su TAMANO ANGULAR a cientos de bloques (lo que pide el
        //     General: "a cientos de bloques se ve casi intacta").
        // En la HOJA el radio es 0 (sus fuentes se suman EXACTAS, una a una, mas abajo).
        int ladoNodo = int(nodos[o + 5]);
        float radio = 0.5 * float(ladoNodo);
        float crudo = inten / float(dm * dm + int(radio * radio));

        if (nodos[o + 8] == NODO_HOJA) {
            // ---- LA HOJA: sus fuentes EXACTAS + el RESTO de la columna ----
            int col = int(nodos[o + 6]);
            int baseB = col * BUCK_STRIDE;
            int nf = int(buckets[baseB]);
            int wbx = orgFloorDiv(wx, BUCK_PASO) * BUCK_PASO;
            int wbz = orgFloorDiv(wz, BUCK_PASO) * BUCK_PASO;
            for (int i = 0; i < nf; i++) {
                uint q = buckets[baseB + 2 + i * 2];
                int ex = wbx + int(q & 15u);
                int ez = wbz + int((q >> 4u) & 15u);
                int ey = int((q >> 8u) & 0xFFFFu) - BUCK_YBIAS;
                int nivel = int((q >> 24u) & 15u);
                int de = max(abs(ex - centro.x), max(abs(ey - objetivo.y), abs(ez - centro.z)));
                float v = orgEmitterCola(nivel, de);
                float nuc = orgEmitterNucleo(nivel, de);
                if (v * 255.0 < 0.25 && nuc < 0.06) {
                    // [DELTA] (2026-11-16, noche 2) **NO APORTA LUZ, PERO SI PUEDE APORTAR COLOR.**
                    //
                    // Antes se iba sin votar el tono, y por eso el mundo se veia BLANCO a partir de ~30
                    // bloques de la fuente: la luz de vanilla llega a 15 bloques y el TONO de la rejilla
                    // solo existia en celdas con una fuente a menos de ~15. Aqui el color vota con su
                    // peso inverso al cuadrado SIN marchar la oclusion: la oclusion de una cromaticidad
                    // de baja frecuencia no paga una marcha de alturas (el brillo, que si paga, ya va en
                    // `magAcc` y ese SI se marcha). (⌒‿⌒)
                    float wt = 1.0 / (float(max(de, NODO_DIST_MIN)) * float(max(de, NODO_DIST_MIN)));
                    orgVotaTono(mejorW, mejorColor, mejorPos, wt, buckets[baseB + 3 + i * 2],
                            vec3(float(ex), float(ey), float(ez)));
                    continue;
                }
                if (orgBloquea(ivec3(ex, ey, ez), hasta)) {
                    continue;
                }
                // El TONO vota con nucleo + cola: una antorcha al lado manda sobre la lava de 200 bloques.
                float w = nuc + v;
                orgVotaTono(mejorW, mejorColor, mejorPos, w, buckets[baseB + 3 + i * 2],
                        vec3(float(ex), float(ey), float(ez)));
                // [DELTA] S1-ter: si el emisor esta bajo el techo de su columna, NO suma (el tono ya
                // voto arriba). Sin esto, miles de aportes diminutos sin marcha saturaban el tope.
                if (!orgTapadoPorTecho(ivec3(ex, ey, ez))) {
                    magAcc += v;
                }
            }
            float resto = uintBitsToFloat(buckets[RESTO_I + col]);
            if (resto > 0.0) {
                int ry = int(buckets[RESTO_Y + col]) - BUCK_YBIAS;
                ivec3 rp = ivec3(wbx + 8, ry, wbz + 8);
                int dr = max(abs(rp.x - centro.x), max(abs(rp.y - objetivo.y), abs(rp.z - centro.z)));
                int drm = max(dr, NODO_DIST_MIN);
                // [DELTA] LUMINA 2.0 P8 (2026-11-18): EL RESTO ES UN AREA (la columna entera: radio 8).
                // Es el caso donde la ley de area MAS cambia: a 16 bloques de una columna de lava el
                // modelo de punto daba `resto/256` y la superficie real da la mitad.
                const int RESTO_R2 = (BUCK_PASO / 2) * (BUCK_PASO / 2);
                float vr = resto / float(drm * drm + RESTO_R2);
                if (vr * 255.0 >= 0.25 && !orgBloquea(rp, hasta)) {
                    orgVotaTono(mejorW, mejorColor, mejorPos, vr, buckets[RESTO_RGB + col],
                            vec3(float(rp.x), float(rp.y), float(rp.z)));
                    if (!orgTapadoPorTecho(rp)) {
                        magAcc += vr;
                    }
                } else if (vr * 255.0 < 0.25) {
                    // [DELTA] (2026-11-16, noche 2) el RESTO tambien vota el TONO cuando ya no aporta
                    // luz (mismo motivo que la hoja: el color tiene que llegar donde la luz no llega).
                    float wt = 1.0 / (float(drm) * float(drm));
                    orgVotaTono(mejorW, mejorColor, mejorPos, wt, buckets[RESTO_RGB + col],
                            vec3(float(rp.x), float(rp.y), float(rp.z)));
                }
            }
            continue;
        }

        // ---- UN NODO INTERIOR: ¿se ve el error de agruparlo? ----
        float rel = float(ladoNodo) / float(max(d, 1));
        if (crudo * rel * rel > NODO_ERROR) {
            for (int k = 0; k < 4; k++) {
                if (sp < 48) {
                    pila[sp++] = int(nodos[o + 8 + k]);
                }
            }
            continue;
        }
        // El error no se ve: se para aqui. El aporte que no llega a 1/4 de nivel no paga una marcha
        // (se toma por visible: es lo conservador y no puede inventar sombra).
        if (crudo * 255.0 >= 0.25 && orgBloquea(p, hasta)) {
            continue;
        }
        orgVotaTono(mejorW, mejorColor, mejorPos, crudo, nodos[o + 3], vec3(p));
        // [DELTA] S1-ter: y lo mismo para el agregado (es el que mas pesa: cubre regiones enteras).
        if (!orgTapadoPorTecho(p)) {
            magAcc += crudo;
        }
    }

    // EL TOPE: la cola no puede pintar blanco nunca. Es un limite DECLARADO (COLA_MAX), no un numero de
    // gusto: con el, por mucha lava que haya, el campo lejano jamas satura. (x_x)
    //
    // [DELTA] (2026-11-16, noche 2) **SATURACION SUAVE, NO RECORTE**. El recorte duro (`clamp`) hace que
    // todo lo que exceda el tope valga EXACTAMENTE lo mismo: alrededor de un lago de lava se pintaba un
    // DISCO PLANO del tope (medido: 103 bloques) con un borde de escalon, y dentro de ese disco el terreno
    // tenia un velo uniforme que se leia como pintura. `x/(1+x)` es monotona, no tiene escalon y sigue
    // apuntando al tope: el mismo lago da 0,99·tope en su vera y 0,5·tope donde la fisica pide la mitad.
    // Lo que se ve es un GRADIENTE, que es lo que una fuente de luz tiene que parecer. (⌒‿⌒)
    vec3 tono = orgTono(mejorColor, mejorW);
    // [DELTA] LUMINA 2.0 (2026-11-19, T8) **LA GANANCIA DE LA COLA: 4.**
    //
    // MEDIDO en la escena `borde` (T7): con la escalera ya encendida y direccion, un lago de lava de
    // 9x9 a 100 bloques aportaba ~2 % del lightmap y el muro solo cambiaba de R-B +0,020 a +0,043: se
    // ve, pero "aun falta". La ley `n^2/d^2` con `intensidadDeNivel(15)` deja la cola MUY por debajo de
    // la continuidad con vanilla en el borde del circulo (vanilla vale 1/16 = 0,0625 a 15 bloques y
    // nosotros damos 0,0044). 4x la lleva a ~8 % a 100 bloques y sigue plana lejos.
    //
    // El TOPE no se toca: `x = magAcc * GANANCIA / COLA_MAX` y despues `x/(1+x)` => la cola sigue sin
    // poder pasar de COLA_MAX (31/255). Lo que cambia es cuanto antes llega a el.
    // [DELTA] T11 (2026-11-19): la ganancia llega del push constant (perilla, no constante).
    // El suelo `max(..., 1e-4)` es por si el flag llega a 0: con 0 la cola desaparece sin avisar y eso
    // es un camino apagado en silencio (landmine 102), no una decision. Para apagarla esta `light.ladder`.
    float x = magAcc * max(pc.ganancia, 1.0e-4) / COLA_MAX;
    float mag = x / (1.0 + x);
    int idx = int(pc.base) + id;
    imageStore(ladderImage, ivec2(idx % int(pc.atlasW), idx / int(pc.atlasW)),
            uvec4(uint(tono.r * 255.0 + 0.5), uint(tono.g * 255.0 + 0.5), uint(tono.b * 255.0 + 0.5),
                    uint(mag * 255.0 + 0.5)));
    // [DELTA] LUMINA 2.0 (2026-11-19, T7) **LA DIRECCION DE LA CELDA, EN LA FILA DE ABAJO.**
    //
    // `vec4(0.5, 0.5, 0.5, 255)` = "sin direccion" (el vector (0,0,0) no se puede normalizar); el alfa
    // 255 marca que hay dato. El vector va de la CELDA a la FUENTE: es la direccion desde la que llega
    // la luz, que es la que el vertex necesita para el `N.L`.
    // [DELTA] LUMINA 2.0 (2026-11-19, T8-ter) **LA DIRECCION SALE DEL SUELO, NO DEL FONDO DE LA CAJA.**
    //
    // `centro.y` es el centro de la celda en Y, y la rejilla tiene UNA celda en Y anclada al ORIGEN de
    // la caja (que esta 32 bloques por DEBAJO del jugador): con el jugador en y=202 el centro vale 164
    // y la lava esta en 199 => la direccion salia inclinada 19 grados hacia arriba EN TODAS PARTES (y
    // el `N.L` de un suelo horizontal salia 0,33 donde la fisica pide ~0). La altura que manda es la de
    // la COLUMNA, que es la que ya usa el objetivo del rayo (`objetivo.y`). (x_x)
    vec3 dpos = mejorPos - vec3(centro.x, objetivo.y, centro.z);
    // [DELTA] LUMINA 2.0 (2026-11-19, T11-bis) **SIN ALTURA NO SE INVENTA UNA INCLINACION.**
    //
    // `objetivo.y` es el SUELO de la columna, pero solo cuando el mapa de alturas tiene ese chunk. Sin
    // dato se queda el centro de la celda, que es el FONDO de la caja: con el jugador en y=202 y la caja
    // empezando en 160, esa Y vale 164, o sea **35 bloques por debajo de los pies**. La direccion a una
    // fuente que esta a la MISMA altura salia inclinada `atan(35/d)` hacia arriba: 41 grados a 40 bloques
    // y 10 grados a 200. Con el `N.L` de un suelo (+Y) eso es 0,66 y 0,17 de luz **inventada**, y es el
    // mecanismo exacto del "velo" (una fuente lejana barnizando el terreno llano). Medido como sospecha
    // al razonar el sesgo; el mapa solo tenia dato en 619 de 4.225 columnas.
    //
    // La cola es un campo 2D sobre XZ (ver la cabecera del pase): si no se sabe donde esta el suelo, lo
    // honesto es NO inventar la componente vertical. Con dato, la inclinacion real se queda. (x_x)
    if (h == H_SIN_DATO) {
        dpos.y = 0.0;
    }
    float dlen = length(dpos);
    vec3 dir = (dlen > 1e-4) ? dpos / dlen : vec3(0.0);
    int didx = int(pc.base) + CELLS + id;
    imageStore(ladderImage, ivec2(didx % int(pc.atlasW), didx / int(pc.atlasW)),
            uvec4(uint((dir.x * 0.5 + 0.5) * 255.0 + 0.5), uint((dir.y * 0.5 + 0.5) * 255.0 + 0.5),
                    uint((dir.z * 0.5 + 0.5) * 255.0 + 0.5), 255u));
}
