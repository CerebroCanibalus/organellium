#version 450

// [DELTA] (2026-11-16) EL PASE UNICO DE LA LUZ LEJANA (docs/plans/luz-clusters.md, F6).
//
// QUE SUSTITUYE: seis dispatches (una capa por resolucion) con una CADENA entre ellas: el interior de
// cada capa era el promedio de sus 8 hijas y su anillo se cosia con el borde de la anterior. De ahi
// salieron TODAS las costuras de la semana: la frontera caja/capa, cada frontera capa/capa, el cosido
// del anillo, la mezcla de dos niveles en el muestreo y el aura que tapaba lo que no llegaba.
//
// QUE ES AHORA: UN dispatch, UNA rejilla (celdas de 16 bloques) y UN arbol de clusters que se recorre
// con un criterio de error:
//
//     irr = I / d^2                                  (la MISMA cola de la ley fisica, sumada)
//     if (irr * (s/d)^2 <= 1/255)  ->  parar         (el error de agrupar no se ve)
//     else                         ->  bajar a los hijos
//
// POR QUE ESE CRITERIO Y NO UN NIVEL POR CAPA: el error de representar un grupo por su centroide es
// `(I/d^2)(s/d)^2`. Para que no se vea tiene que caber en UN nivel de 8 bits, y eso obliga a que la
// granularidad crezca con el CUADRADO de la distancia. Ningun nivel fijo lo cumple en todo el rango; el
// arbol si, y ademas solo paga el descenso donde hay luz brillante.
//
// LA HOJA es una columna de chunk: suma EXACTA sus fuentes (top-K del bucket) mas el RESTO de la columna
// como un cluster (asi una columna con lava no se queda 16 veces mas apagada).
//
// LA OCLUSION: un rayo por nodo (no por emisor: son 10 veces menos) y va POR ENCIMA DEL HORIZONTE: se
// levantan los dos extremos. Antes el rayo iba de suelo a suelo y a 200 bloques rozaba el terreno, asi
// que un mogote de un bloque apagaba la celda entera => bordes duros e irregulares.
//
// NO HAY `frac`, NI `AURA`, NI `pc.copiar`, NI CADENA. Lo que no tiene dato devuelve 0 y el muestreo
// solo tiene UNA rejilla que leer.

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
} pc;

const int GRID = 64;
const int GRID_Y = 8;
const int CELLS = GRID * GRID_Y * GRID;   // 32768
/** Bloques por celda del pase unico. La rejilla cubre 64*16 = 1024 bloques = la ventana. */
const int PASE_LADO = 16;
/** Cuanto se levantan los dos extremos del rayo (la luz lejana viaja por el aire, no a ras de suelo). */
const int RAYO_LEVANTE = 6;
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
    if (orgDiceClaro(a, b, min(a.y, b.y))) {
        return false;
    }
    int ha = orgHeightAt(a.x, a.z);
    int hb = orgHeightAt(b.x, b.z);
    if (ha == H_SIN_DATO || hb == H_SIN_DATO) {
        return false;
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

/** La ley FISICA del emisor: lineal dentro del nivel, cola 1/d^2 fuera. */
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

/**
 * COMBINA una contribucion con la que ya habia: **MAXIMO**, no suma.
 *
 * <p>[DELTA] (2026-11-16) POR QUE MAX Y NO SUMA (el lienzo blanco): la SUMA se queda DENTRO del cluster
 * (un nodo ya suma sus fuentes: eso es lo que hace que un pueblo o un lago se lean a distancia). Pero
 * sumar ademas ENTRE nodos hace que dos focos cualesquiera se refuercen en todo el medio: con la lava
 * de una columna (intensidad ~31.000, medido en el log) el terreno entero se iba a 255. Un nodo ya
 * agregado es una fuente; dos fuentes no se suman en el ojo, se combinan. (x_x)</p>
 */
void orgSuma(inout vec3 acc, float v, uint color) {
    vec3 c = vec3(float(color & 255u), float((color >> 8u) & 255u), float((color >> 16u) & 255u)) / 255.0;
    acc = max(acc, min(v, 1.0) * c);
}

void main() {
    int id = int(gl_GlobalInvocationID.x);
    if (id >= CELLS) {
        return;
    }
    ivec3 c = ivec3(id % GRID, (id / GRID) % GRID_Y, id / (GRID * GRID_Y));
    ivec3 centro = ivec3(int(pc.originX), int(pc.originY), int(pc.originZ)) + c * PASE_LADO
            + PASE_LADO / 2;

    // El objetivo del rayo es el SUELO de la celda (una celda de 16 tiene el centro en el aire).
    ivec3 objetivo = centro;
    int h = orgHeightAt(centro.x, centro.z);
    if (h != H_SIN_DATO && h < objetivo.y) {
        objetivo.y = h;
    }
    // POR ENCIMA DEL HORIZONTE: la luz lejana viaja por el aire; un rayo a ras de suelo lo apaga
    // cualquier mogote y el borde del charco sale duro. (x_x)
    ivec3 hasta = objetivo + ivec3(0, RAYO_LEVANTE, 0);

    vec3 acc = vec3(0.0);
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
        int d = max(abs(wx - centro.x), max(abs(wy - centro.y), abs(wz - centro.z)));
        int dm = max(d, NODO_DIST_MIN);
        float crudo = inten / float(dm * dm);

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
                int de = max(abs(ex - centro.x), max(abs(ey - centro.y), abs(ez - centro.z)));
                float v = orgEmitterFisica(nivel, de);
                if (v * 255.0 < 0.25) {
                    continue;                       // no aporta (y no se marcha)
                }
                if (orgBloquea(ivec3(ex, ey, ez), hasta)) {
                    continue;
                }
                orgSuma(acc, v, buckets[baseB + 3 + i * 2]);
            }
            float resto = uintBitsToFloat(buckets[RESTO_I + col]);
            if (resto > 0.0) {
                int ry = int(buckets[RESTO_Y + col]) - BUCK_YBIAS;
                ivec3 rp = ivec3(wbx + 8, ry, wbz + 8);
                int dr = max(abs(rp.x - centro.x), max(abs(rp.y - centro.y), abs(rp.z - centro.z)));
                int drm = max(dr, NODO_DIST_MIN);
                float vr = resto / float(drm * drm);
                if (vr * 255.0 >= 0.25 && !orgBloquea(rp, hasta)) {
                    orgSuma(acc, vr, buckets[RESTO_RGB + col]);
                }
            }
            continue;
        }

        // ---- UN NODO INTERIOR: ¿se ve el error de agruparlo? ----
        int ladoN = int(nodos[o + 5]);
        float rel = float(ladoN) / float(max(d, 1));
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
        orgSuma(acc, crudo, nodos[o + 3]);
    }

    vec3 rgb = clamp(acc, 0.0, 1.0);
    int idx = int(pc.base) + id;
    imageStore(ladderImage, ivec2(idx % int(pc.atlasW), idx / int(pc.atlasW)),
            uvec4(uint(rgb.r * 255.0 + 0.5), uint(rgb.g * 255.0 + 0.5), uint(rgb.b * 255.0 + 0.5), 255u));
}
