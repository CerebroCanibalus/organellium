// [DELTA] P2 (2026-10-20): LA OCLUSION Y EL ANILLO, COMPARTIDOS por los DOS computes del campo.
//
// POR QUE UN INCLUDE Y NO UNA COPIA: la oclusion tiene que ser EXACTAMENTE la misma en el horneado
// (`field_bake.csh`) y en el splat de la luz dinamica (`field_splat.csh`): si divergen, la luz de la
// antorcha EN LA MANO se ve distinta de la de la antorcha COLOCADA, que es exactamente el defecto
// que el General reporto ("la luz que sale de la mano se ve pesima comparada a la del mundo").
// Y la sonda [FieldProbe] compara el horneado contra una referencia de CPU
// (`OrganelliumField.referenceChecksum` + `VoxelOcclusion.occluded`): son TRES copias que tienen que
// decir lo mismo. Este include baja a DOS la parte de GLSL.
//
// OJO: `organellium_field.glsl` (el include del vertex/fragment) tiene SU PROPIA copia de
// `orgRingSlot` y de las constantes del atlas (con los nombres ORG_BOX_*/FIELD_LATTICE): es el camino
// de LECTURA y no incluye este archivo. Si tocas una de las dos copias, toca la otra.
//
// EL ANILLO: el slot del atlas de una seccion es su POSICION EN EL MUNDO modulo el tamano de la caja
// (`ring(seccionDeMundo)`), no su posicion dentro de la caja. Con eso, mover la caja no invalida lo
// horneado: cada seccion del mundo cae SIEMPRE en el mismo slot.

const uint SLOTS = 256u;
const uint SAMPLES_PER_SECTION = 512u;
const int LATTICE = 8;
const int TILE_W = 64;
const int TILE_H = 8;
const int TILES_PER_ROW = 16;
const int BOX_X = 8;
const int BOX_Y = 4;
const int BOX_Z = 8;
const int ORG_SLOT_WORDS = 128;

/**
 * EL ANILLO: el slot del atlas de una seccion de MUNDO. Es la MISMA formula en Java
 * (`VoxelOccupancyBuffer.ringSlot` / `SectionEmitters`) y en el compute: si divergen, la luz cae en
 * la seccion equivocada y el sintoma es "la luz esta corrida", que se diagnostica mal.
 * Las mascaras (`& BOX-1`) exigen que las cajas sean POTENCIAS DE 2.
 */
int orgRingSlot(ivec3 worldSec) {
    int sx = worldSec.x & (BOX_X - 1);
    int sy = worldSec.y & (BOX_Y - 1);
    int sz = worldSec.z & (BOX_Z - 1);
    return ((sy * BOX_Z) + sz) * BOX_X + sx;
}

/**
 * La seccion de mundo de un bloque de mundo (division por 16 con redondeo hacia -inf).
 *
 * POR QUE NO UN `>>` A SECAS: el desplazamiento a la derecha de un entero con signo depende de la
 * implementacion en GLSL, y en Java es aritmetica (floor). El mundo tiene coordenadas NEGATIVAS (el
 * Y bajo 0, el X/Z al oeste del origen) => los dos lados tienen que dar la MISMA seccion o la
 * oclusion lee la seccion del al lado (y la luz se corre un bloque).
 */
int orgSectionOf(int blockCoord) {
    return (blockCoord >= 0) ? (blockCoord >> 4) : -(((-blockCoord) + 15) >> 4);
}

/**
 * Solidez de un bloque, en coordenadas DE MUNDO. ESPEJO EXACTO de `orgSolid` del terrain.fsh (mismo
 * orden de bits: idx = (y << 8) | (z << 4) | x) y de `VoxelOccupancyBuffer.solidRel`.
 * Fuera de la caja = sin dato = NO ocluye (mejor que ocluir de mas).
 *
 * `org` es la origen de la CAJA en secciones de mundo: sin ella no se puede saber si el bloque cae
 * dentro de la caja (y el slot del anillo tampoco se puede calcular).
 */
bool solidRel(ivec3 blk, ivec3 org) {
    ivec3 wsec = ivec3(orgSectionOf(blk.x), orgSectionOf(blk.y), orgSectionOf(blk.z));
    ivec3 rel = wsec - org;
    if (rel.x < 0 || rel.x >= BOX_X || rel.y < 0 || rel.y >= BOX_Y || rel.z < 0 || rel.z >= BOX_Z) {
        return false;                 // fuera de la caja: sin dato => NO ocluye
    }
    int slot = orgRingSlot(wsec);
    int idx = (((blk.y - wsec.y * 16) << 8) | ((blk.z - wsec.z * 16) << 4) | (blk.x - wsec.x * 16));
    uint w = words[slot * ORG_SLOT_WORDS + (idx >> 5)];
    return (w & (1u << (idx & 31))) != 0u;
}

/**
 * March de oclusion de A a B, TODO EN ENTEROS (y en coordenadas DE MUNDO).
 *
 * POR QUE ENTERO Y NO EL MARCH EN FLOATS DEL terrain.fsh: la sonda compara este horneado contra una
 * referencia de CPU y con floats la comparacion seria una TOLERANCIA. La leccion #3 de L1 fue
 * exactamente esa: "aritmetica distinta en los dos lados" => la verificacion miente con el
 * transporte perfecto.
 *
 * POR QUE NO SE MUESTREAN LOS EXTREMOS: arranca a 1 bloque del origen y termina a 1 del destino =>
 * un bloque solido no se sombrea a si mismo (mismo criterio que el DDA del terreno).
 *
 * EL HUECO DE LA ESQUINA (la regla de vanilla): cuando el paso avanza DOS o TRES ejes, se comprueban
 * tambien las celdas ROZADAS (la de salida con UN eje avanzado). Si DOS de ellas estan solidas, la
 * luz NO pasa (hacen falta DOS vecinos opacos para tapar la diagonal). Con UNA sola rozada solida la
 * luz SI pasa (si no, un cuerpo sobre el suelo bloquearia toda la luz diagonal y la escena quedaria
 * a oscuras).
 *
 * ESPEJO OBLIGATORIO: `VoxelOcclusion.occluded` (Java, que es el que usa `OrganelliumField` como
 * referencia de CPU) hace EXACTAMENTE esto, en el MISMO orden.
 */
bool occluded(ivec3 a, ivec3 b, ivec3 org) {
    int dx = b.x - a.x;
    int dy = b.y - a.y;
    int dz = b.z - a.z;
    int adx = abs(dx);
    int ady = abs(dy);
    int adz = abs(dz);
    int steps = max(adx, max(ady, adz));
    if (steps <= 1) {
        return false;                 // demasiado cerca para que algo se interponga
    }
    int px = a.x;
    int py = a.y;
    int pz = a.z;
    int sx = (dx > 0) ? 1 : ((dx < 0) ? -1 : 0);
    int sy = (dy > 0) ? 1 : ((dy < 0) ? -1 : 0);
    int sz = (dz > 0) ? 1 : ((dz < 0) ? -1 : 0);
    int accx = 0;
    int accy = 0;
    int accz = 0;
    for (int i = 1; i < steps; i++) {
        // La celda DE LA QUE SE SALE (la de salida con UN eje avanzado): hace falta para las rozadas.
        int ox = px;
        int oy = py;
        int oz = pz;
        accx += adx;
        accy += ady;
        accz += adz;
        bool mx = accx >= steps;
        bool my = accy >= steps;
        bool mz = accz >= steps;
        if (mx) {
            px += sx;
            accx -= steps;
        }
        if (my) {
            py += sy;
            accy -= steps;
        }
        if (mz) {
            pz += sz;
            accz -= steps;
        }
        if (solidRel(ivec3(px, py, pz), org)) {
            return true;
        }
        // LA ESQUINA: si el paso avanzo dos o tres ejes, la recta paso por una arista (o por un punto) y
        // hay celdas que SOLO rozo. Con dos de ellas solidas, la luz no pasa (la regla de vanilla para
        // la diagonal).
        int mov = (mx ? 1 : 0) + (my ? 1 : 0) + (mz ? 1 : 0);
        if (mov >= 2) {
            bool gx = false;
            bool gy = false;
            bool gz = false;
            if (mx) {
                gx = solidRel(ivec3(px, oy, oz), org);
            }
            if (my) {
                gy = solidRel(ivec3(ox, py, oz), org);
            }
            if (mz) {
                gz = solidRel(ivec3(ox, oy, pz), org);
            }
            // POR DIAGONAL (la regla de vanilla): si uno de los dos cambia, la sonda [FieldProbe] da
            // desajustes. Ver `VoxelOcclusion.occluded` (Java) para el por que.
            bool blocked = false;
            if (mx && my) {
                blocked = gx && gy;               // la diagonal XY
            }
            if (mx && mz) {
                blocked = blocked || (gx && gz);  // la diagonal XZ
            }
            if (my && mz) {
                blocked = blocked || (gy && gz);  // la diagonal YZ
            }
            if (blocked) {
                return true;
            }
        }
    }
    return false;
}
