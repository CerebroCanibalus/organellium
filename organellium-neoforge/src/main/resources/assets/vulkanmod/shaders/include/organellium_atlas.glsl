// [DELTA] P4 (2026-10-20): EL LAYOUT DEL ATLAS Y EL ANILLO, COMPARTIDOS.
//
// QUE ES: las constantes del atlas del campo (el near tier) + la formula del ANILLO (que slot del atlas
// le toca a cada seccion del mundo) + la aritmetica de seccion.
//
// POR QUE UN INCLUDE: lo usan el horneado, el splat, el far tier, la oclusion y la SUBIDA del cache
// (que escribe el tile de una seccion desde un buffer). Si el anillo viviera en cinco sitios, uno
// solo se desincronizaria => la luz caeria en la seccion equivocada (el sintoma es "la luz esta
// corrida", que se diagnostica mal).
//
// EL ANILLO: el slot de un tile es la posicion de la seccion de MUNDO modulo el tamano de la caja
// (`ring(seccionDeMundo)`), no su posicion dentro de la caja. Con eso, mover la caja no invalida lo
// horneado: cada seccion del mundo cae SIEMPRE en el mismo slot.
//
// OJO: `organellium_field.glsl` (el include del vertex/fragment) tiene SU PROPIA copia de
// `orgRingSlot` y de las constantes (con los nombres ORG_BOX_*/FIELD_LATTICE): es el camino de LECTURA
// y no incluye este archivo. Si tocas una de las dos copias, toca la otra.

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
