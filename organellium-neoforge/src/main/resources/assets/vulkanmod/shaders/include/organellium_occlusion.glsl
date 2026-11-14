// [DELTA] P2 (2026-10-20): LA OCLUSION Y EL ANILLO, COMPARTIDOS por los DOS computes del campo.
//
// POR QUE UN INCLUDE Y NO UNA COPIA: la oclusion tiene que ser EXACTAMENTE la misma en el horneado
// (`field_bake.csh`) y en el splat de la luz dinamica (`field_splat.csh`): si divergen, la luz de la
// antorcha EN LA MANO se ve distinta de la de la antorcha COLOCADA, que es exactamente el defecto
// que el General reporto ("la luz que sale de la mano se ve pesima comparada a la del mundo").
// Y la sonda [FieldProbe] compara el horneado contra una referencia de CPU
// (`OrganelliumField.referenceChecksum` + `VoxelOcclusion.transmitencia`): son TRES copias que
// tienen que decir lo mismo. Este include baja a DOS la parte de GLSL.
//
// OJO: `organellium_field.glsl` (el include del vertex/fragment) tiene SU PROPIA copia de
// `orgRingSlot` y de las constantes del atlas (con los nombres ORG_BOX_*/FIELD_LATTICE): es el camino
// de LECTURA y no incluye este archivo. Si tocas una de las dos copias, toca la otra.
//
// EL ANILLO: el slot del atlas de una seccion es su POSICION EN EL MUNDO modulo el tamano de la caja
// (`ring(seccionDeMundo)`), no su posicion dentro de la caja. Con eso, mover la caja no invalida lo
// horneado: cada seccion del mundo cae SIEMPRE en el mismo slot.

#include "organellium_atlas.glsl"

/**
 * [DELTA] (2026-11-14): LA OPACIDAD DE UN BLOQUE, EN 0..3 (2 bits por voxel).
 *
 * <p><b>POR QUE EXISTE</b>: el reporte del General ("LUMINA toma los medios bloques como bloques
 * completos"). Con un bit, una capa de nieve de 2/16 tapaba la luz como un cubo de 16/16, porque
 * `canOcclude()` responde que si a las dos. Con la opacidad, el march ATENUA por celda cruzada
 * (`orgTransmitencia255`) en vez de cortar en seco. (o_O)</p>
 *
 * <p>Los cuatro niveles los decide el CPU por el VOLUMEN de la forma del bloque
 * (`VoxelOccupancy.codigoPorVolumen`): 0 nada, 1 fino (nieve/alfombra), 2 medio (losa/escalera),
 * 3 cubo lleno. Los cortes viven en `TRANSMITANCIA` (Java) y en `ORG_TRANS` (aqui): si se cambian en
 * un solo lado, el horneado y su espejo de CPU dejan de coincidir y la sonda da DESAJUSTES. (x_x)</p>
 *
 * <p>ESPEJO EXACTO de `VoxelOccupancyBuffer.opacidadRel` (mismo orden de bits
 * `idx = (y << 8) | (z << 4) | x`, mismo empaquetado `word = idx >> 4`, `shift = (idx & 15) * 2`).
 * Fuera de la caja = sin dato = NO ocluye (mejor que ocluir de mas).</p>
 */
int opacidadRel(ivec3 blk, ivec3 org) {
    ivec3 wsec = ivec3(orgSectionOf(blk.x), orgSectionOf(blk.y), orgSectionOf(blk.z));
    ivec3 rel = wsec - org;
    if (rel.x < 0 || rel.x >= BOX_X || rel.y < 0 || rel.y >= BOX_Y || rel.z < 0 || rel.z >= BOX_Z) {
        return 0;                     // fuera de la caja: sin dato => NO ocluye
    }
    int slot = orgRingSlot(wsec);
    int idx = (((blk.y - wsec.y * 16) << 8) | ((blk.z - wsec.z * 16) << 4) | (blk.x - wsec.x * 16));
    uint w = words[slot * ORG_SLOT_WORDS + (idx >> 4)];
    return int((w >> uint((idx & 15) * 2)) & 3u);
}

/** [DELTA] (2026-11-14) La transmitancia por celda cruzada, en 0..255. ESPEJO: `VoxelOccupancy.TRANSMITANCIA`. */
const uint ORG_TRANS[4] = uint[4](255u, 232u, 128u, 0u);

/** Solidez binaria (solo el cubo lleno). Se mantiene para los consumidores que solo preguntan eso. (o_-) */
bool solidRel(ivec3 blk, ivec3 org) {
    return opacidadRel(blk, org) >= 3;
}

/**
 * LA COBERTURA DEL OCLUSOR, EN 0..255 (la PENUMBRA, sin marchar mas ni subir la resolucion).
 *
 * <p><b>QUE PROBLEMA RESUELVE</b>: la sombra se calculaba con la transmitancia binaria del bloque
 * (0 o 255) evaluada en una rejilla de 1 muestra por bloque =&gt; el terminador es un ESCALON de un
 * bloque ("entrecortado", reportado con captura). Subir la rejilla no es opcion: 2 muestras/bloque
 * cuesta 8x (1,05 M muestras/frame hoy). Lo que si se puede hacer GRATIS es que el valor sea
 * FRACCIONARIO: el oclusor no tapa "de golpe", tapa una parte del disco de la luz, y el trilineal que
 * ya existe reparte ese valor por el bloque. (o_O)</p>
 *
 * <p><b>LA CUENTA</b>: un oclusor de 1 bloque de ancho visto desde el receptor tiene un tamano
 * angular de `0,5/dS`; la luz (un disco de radio R) tiene `R/dR`; la fraccion tapada es la razon
 * `cov = 0,5 * dR / (R * dS)`. Consecuencias (las que se buscan): un oclusor PEGADO al receptor
 * (`dS` chico) tapa entero =&gt; contacto nitido; un oclusor PEGADO a la luz (`dS ~ dR`) tapa la mitad
 * =&gt; penumbra ancha. Es el "contact hardening" de las sombras suaves de verdad, y sale de la MISMA
 * marcha: solo hay que anotar la distancia al primer oclusor. (⌒‿⌒)</p>
 *
 * <p><b>ARITMETICA ENTERA</b> (obligatorio: el espejo de CPU compara EXACTO). `radio16` = el radio del
 * emisor en 1/16 de bloque (0 = sin penumbra =&gt; 255, el comportamiento viejo bit a bit, que es el
 * brazo OFF del A/B). ESPEJO: `VoxelOcclusion.cobertura255`. (x_x)</p>
 */
uint orgCobertura255(int dS, int dR, int radio16) {
    if (radio16 <= 0 || dS <= 0 || dR <= 0) {
        return 255u;                  // sin penumbra: el oclusor tapa todo (el comportamiento viejo)
    }
    // cov = 0,5 * dR / (R * dS) con R = radio16 / 16  =>  cov = 8 * dR / (radio16 * dS)
    uint num = uint(8 * dR) * 255u;
    uint den = uint(radio16 * dS);
    uint cov = num / den;
    return (cov > 255u) ? 255u : cov;
}

/**
 * LA MARCHA DE OCLUSION DE A A B, TODO EN ENTEROS (y en coordenadas DE MUNDO).
 *
 * <p>[DELTA] (2026-11-14) DEVUELVE LA TRANSMITANCIA (0..255), NO UN BOOLEANO. La luz que cruza una
 * losa sale a la mitad; la que cruza una capa de nieve, casi entera; la que cruza un cubo lleno, a
 * cero. Es el cambio que hace que LUMINA "interactue distinto con los medios bloques". El producto es
 * ENTERO (punto fijo 0..255) para que el espejo de CPU (`VoxelOcclusion.transmitencia`) pueda
 * compararse EXACTAMENTE contra el horneado: con floats la sonda compararia con tolerancia, y una
 * tolerancia esconde el bug que hay que encontrar. (o_O)</p>
 *
 * <p>Por que NO se muestrean los extremos: arranca a 1 bloque del origen y termina a 1 del destino
 * =&gt; un bloque solido no se sombrea a si mismo (mismo criterio que el DDA del terreno).</p>
 *
 * <p>EL HUECO DE LA ESQUINA (la regla de vanilla): cuando el paso avanza DOS o TRES ejes, se
 * comprueban tambien las celdas ROZADAS. Para la ESQUINA solo cuenta lo que TAPA DE VERDAD (opacidad
 * 3): una losa rozada NO sella la diagonal. Si sellara, una capa de nieve volveria a oscurecer las
 * esquinas, que es justo el defecto que se esta arreglando. (o_-)</p>
 *
 * <p>EL FLAG `strict` (P7): con el, un paso de dos ejes NO pasa si CUALQUIER rozada es un cubo lleno
 * (un muro de un bloque tapa siempre, como en vanilla). Sin el, hacen falta DOS rozadas opacas (la
 * regla de la diagonal de vanilla).</p>
 *
 * <p>ESPEJO OBLIGATORIO: `VoxelOcclusion.transmitencia` (Java) hace EXACTAMENTE esto, en el MISMO
 * orden y con la MISMA aritmetica entera.</p>
 */
uint orgMarcha255(ivec3 a, ivec3 b, ivec3 org, bool strict, int radio16) {
    int dx = b.x - a.x;
    int dy = b.y - a.y;
    int dz = b.z - a.z;
    int adx = abs(dx);
    int ady = abs(dy);
    int adz = abs(dz);
    int steps = max(adx, max(ady, adz));
    if (steps <= 1) {
        return 255u;                  // demasiado cerca para que algo se interponga
    }
    uint t = 255u;
    // [DELTA] (2026-11-14) LA PENUMBRA VA EN EL PRIMER OCLUSOR (ver `orgCobertura255`).
    bool primera = true;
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
        int c = opacidadRel(ivec3(px, py, pz), org);
        if (c != 0) {
            uint tr = ORG_TRANS[c];
            if (primera) {
                // [DELTA] (2026-11-14) LA PENUMBRA DEL PRIMER OCLUSOR. `i` cuenta los pasos DESDE LA
                // LUZ => `steps - i` es la distancia del oclusor al RECEPTOR (1 = pegado a la
                // superficie que recibe, steps-1 = pegado a la luz).
                //
                // LA CUENTA: la cobertura escala la OPACIDAD EFECTIVA de la celda, no el producto.
                //   tr' = 255 - cov * (255 - tr) / 255
                // Con `cov = 255` => `tr' = tr` EXACTO (el comportamiento viejo, bit a bit); con un
                // cubo lleno (tr = 0) y cov = 148 => 107 (media sombra). Aplicarlo al producto no
                // serviria: `0 * cov = 0` y un cubo nunca se ablandaria (lo cazo el test).
                uint cov = orgCobertura255(steps - i, steps, radio16);
                tr = 255u - cov * (255u - tr) / 255u;
                primera = false;
            }
            t = t * tr / 255u;
            if (t == 0u) {
                return 0u;            // cubo lleno: la luz muere aqui y no hace falta seguir
            }
        }
        // LA ESQUINA: si el paso avanzo dos o tres ejes, la recta paso por una arista (o por un
        // punto) y hay celdas que SOLO rozo. Con dos de ellas opacas, la luz no pasa (la regla de
        // vanilla para la diagonal).
        int mov = (mx ? 1 : 0) + (my ? 1 : 0) + (mz ? 1 : 0);
        if (mov >= 2) {
            bool gx = false;
            bool gy = false;
            bool gz = false;
            if (mx) {
                gx = opacidadRel(ivec3(px, oy, oz), org) >= 3;
            }
            if (my) {
                gy = opacidadRel(ivec3(ox, py, oz), org) >= 3;
            }
            if (mz) {
                gz = opacidadRel(ivec3(ox, oy, pz), org) >= 3;
            }
            if (strict) {
                if (gx || gy || gz) {
                    return 0u;
                }
                continue;
            }
            // POR DIAGONAL (la regla de vanilla): si uno de los dos cambia, la sonda [FieldProbe] da
            // desajustes. Ver `VoxelOcclusion.transmitencia` (Java) para el por que.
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
                return 0u;
            }
        }
    }
    return t;
}

/**
 * [DELTA] (2026-11-14) LA TRANSMITANCIA DE SIEMPRE (sin penumbra): `radio16 = 0`.
 *
 * <p>Se queda como el nombre que ya usaban el rebote y la sombra de entidades, donde la pregunta es
 * "pasa o no" y ablandar el borde no aporta nada (el rebote es de celdas de 8 bloques y la sombra de
 * entidades tiene su propio atlas). El campo (horneado y splat) usa {@link #orgSombra255}. (o_-)</p>
 */
uint orgTransmitencia255(ivec3 a, ivec3 b, ivec3 org, bool strict) {
    return orgMarcha255(a, b, org, strict, 0);
}

/**
 * [DELTA] (2026-11-14) LA SOMBRA CON PENUMBRA, PARA EL CAMPO (el horneado y la luz dinamica).
 *
 * <p>Misma marcha, mismo coste (la distancia al primer oclusor es un contador que ya se lleva), pero
 * el primer oclusor atenua una FRACCION del disco de la luz (`orgCobertura255`) en vez de cortar en
 * seco =&gt; el terminador deja de ser un escalon de 1 bloque y el trilineal del vertex lo reparte.
 * El radio es el del EMISOR, no el de la luz: una antorcha son ~2 bloques de "fuente" visual (32 en
 * 1/16), que es lo que decide cuanto ablanda. ESPEJO: `VoxelOcclusion.sombra`. (⌒‿⌒)</p>
 */
uint orgSombra255(ivec3 a, ivec3 b, ivec3 org, bool strict, int radio16) {
    return orgMarcha255(a, b, org, strict, radio16);
}

/**
 * [DELTA] (2026-11-14) EL PREDICADO BINARIO, PARA QUIEN SOLO NECESITA "PASA O NO".
 *
 * <p>Es `orgTransmitencia255(a, b, org, strict) != 0`: si un solo cubo lleno cruza el rayo, no pasa;
 * cualquier atenuacion parcial (losa, nieve) SI pasa. Lo usan el rebote y la sombra de entidades,
 * donde la pregunta es "esta tapado" y no "cuanto". (o_-)</p>
 */
bool occluded(ivec3 a, ivec3 b, ivec3 org, bool strict) {
    return orgTransmitencia255(a, b, org, strict) == 0u;
}