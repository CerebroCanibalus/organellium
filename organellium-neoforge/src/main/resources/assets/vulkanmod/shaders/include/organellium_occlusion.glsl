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

#ifdef ORG_VALIDEZ
// [DELTA] S5-V (2026-11-23): **LA AUTORIDAD DE LOS DATOS, EN GPU.**
//
// QUE ARREGLA: "el bloom traspasa bloques, sobre todo cuando estan cargando las luces". El slot del
// anillo se REUTILIZA: mientras no se refresca, su contenido es de OTRA seccion, y el rayo lo lee
// como "aire". Aqui el slot se declara NO VALIDO y la lectura se vuelve CONSERVADORA:
//   - bit 0 (ocupacion) + ORG_OPACO_SIN_DATO => la celda es OPACA (la luz no atraviesa una duda);
//   - bit 1 (emisores) => el registro del slot no se lee (no hay emisor fantasma).
// El bit lo pone el dueno del dato al escribir (Java) y lo quita el movimiento de caja. (⌒‿⌒)
//
// OJO: el binding es DISTINTO en cada shader (`ORG_VALIDEZ_BINDING`), para no renumerar los que ya
// existian. Los shaders que no definen `ORG_VALIDEZ` no ven este bloque y su pipeline no cambia.
layout (std430, binding = ORG_VALIDEZ_BINDING) readonly buffer ValidezData {
    uint orgValidezSlots[];
};

/** ¿el slot declara valido el dato del bit dado? Fuera del anillo = no. (o_-) */
bool orgSlotValido(int slot, uint bit) {
    if (slot < 0 || slot >= SLOTS) {
        return false;
    }
    return (orgValidezSlots[slot] & bit) != 0u;
}
#endif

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
#ifdef ORG_OPACO_SIN_DATO
    // [DELTA] S5-V (2026-11-23): "un no lo se NO deja pasar luz". Antes de leer la celda se pregunta
    // si el slot tiene la rejilla de SU seccion; si no, se trata como cubo lleno. El defecto que
    // cierra es el bloom (y la luz) atravesando el muro de una seccion recien entrada. (x_x)
    if (!orgSlotValido(slot, 1u)) {
        return 3;
    }
#endif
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
 * EL MARCH DE OCLUSION DE A A B, TODO EN ENTEROS (y en coordenadas DE MUNDO).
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
uint orgTransmitencia255(ivec3 a, ivec3 b, ivec3 org, bool strict) {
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
            t = t * ORG_TRANS[c] / 255u;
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
 * [DELTA] LUMINA 2.0 P3 (2026-11-18): LA PENUMBRA, POR UN CONO DE 5 RAYOS.
 *
 * <p><b>POR QUE HACE FALTA UN CONO Y NO BASTA LA LINEA CENTRAL</b>: el march de arriba devuelve UN
 * numero por (muestra, emisor) y ese numero solo cambia cuando el rayo central cruza una celda de
 * otra opacidad. O sea: la silueta de un oclusor mide EXACTAMENTE un bloque y el borde de la sombra
 * es un escalon. El difuminado del composito (`field_blur.csh`) lo ablanda despues, pero con un radio
 * FIJO de un bloque, que es lo que hace que la sombra se vea "pegada" e igual de dura cerca y lejos.</p>
 *
 * <p><b>QUE HACE</b>: promedia la transmitancia de CINCO rayos: el central y cuatro que salen de
 * puntos desplazados UN BLOQUE de la fuente, en el plano PERPENDICULAR al rayo. En el interior de un
 * charco los cinco dan 255 y no cambia nada; sobre la SILUETA unos estan tapados y otros no, y el
 * promedio da los escalones intermedios (0, 51, 102, 153, 204, 255 en 0..255). El vertex interpola
 * ese octavo de bloque de forma trilineal => el borde de la sombra pasa de 1 escalon a un degradado
 * continuo.</p>
 *
 * <p><b>LOS DESPLAZAMIENTOS VAN EN LA FUENTE, NO EN LA MUESTRA (esto costo un analisis, no una
 * corrida)</b>: desplazar el DESTINO un bloque es exactamente un difuminado espacial mas -la
 * desviacion en el oclusor es `f` bloques, con `f` la fraccion del rayo, o sea MENOS de un bloque y
 * el DDA entero se la come-; es el landmine 113 y por eso el difuminado del composito ya lo hace
 * mejor. Desplazar la FUENTE es un CONO: los rayos divergen con la distancia, la desviacion en el
 * oclusor es `1 - f` bloques, y como la fuente de halo suele estar cerca de casa, la penumbra sale
 * ANCHA donde el oclusor esta cerca de la fuente y estrecha sobre la superficie. Es el caso fisico.</p>
 *
 * <p><b>Y ESO ES LO QUE HACE "BUENA" UNA SOMBRA</b>: la de un bloque de oro al lado de una antorcha
 * tiene el borde a un bloque (el oclusor esta pegado a la fuente); la de un muro a cinco bloques
 * tiene el borde de varios bloques. Antes las dos median lo mismo porque el radio del difuminado es
 * fijo.</p>
 *
 * <p><b>EL PRECIO</b>: cinco marches en vez de uno, solo donde de verdad hay emisor y alcance. El
 * horneado esta amortizado por seccion sucia, no es por frame; aun asi el interruptor va en el push
 * constant (`pad2`) para poder hacer A/B sin recompilar nada.</p>
 *
 * <p><b>LOS DESPLAZAMIENTOS SON ENTEROS A PROPOSITO</b>: el muestreo es por BLOQUE (1 muestra por
 * bloque) y este march trabaja en enteros, asi que un desplazamiento de 1 bloque es el unico que
 * expresa "un punto distinto del cono" sin inventar punto fijo. Se elige el plano perpendicular por
 * el EJE DOMINANTE del rayo (mismo criterio en los dos lados).</p>
 *
 * <p><b>ESPEJO OBLIGATORIO</b>: `VoxelOcclusion.transmitenciaCono` (Java) hace EXACTAMENTE esto con
 * el MISMO orden de sumandos (la suma entera no depende del orden, pero la eleccion del eje si). Si
 * uno de los dos cambia, la sonda `[FieldProbe]` da DESAJUSTES. (o_-)</p>
 */
uint orgTransmitenciaCono255(ivec3 ep, ivec3 blk, ivec3 org, bool strict) {
    ivec3 d = blk - ep;
    int adx = abs(d.x);
    int ady = abs(d.y);
    int adz = abs(d.z);
    ivec3 o1 = ivec3(0);
    ivec3 o2 = ivec3(0);
    if (ady >= adx && ady >= adz) {
        o1 = ivec3(1, 0, 0);
        o2 = ivec3(0, 0, 1);
    } else if (adx >= adz) {
        o1 = ivec3(0, 1, 0);
        o2 = ivec3(0, 0, 1);
    } else {
        o1 = ivec3(0, 1, 0);
        o2 = ivec3(1, 0, 0);
    }
    // [DELTA] LUMINA 2.0 P3-fix (2026-11-18): **UNA FUENTE DENTRO DE UN SOLIDO NO ES UNA FUENTE.**
    //
    // MEDIDO: con el cono, el anillo de borde del lago de lava salia 11 % MAS OSCURO que sin el
    // (luma 89,8 contra 100,9). La causa es que el desplazamiento de un bloque puede caer DENTRO del
    // suelo (o de la pilastra): el rayo arranca dentro del cubo, el DDA solo salta la primera celda y
    // el resto del camino cruza el propio solido => transmitancia 0 para ESE rayo => el promedio baja
    // un 20 % aunque la fuente real no tenga nada delante.
    //
    // El arreglo es el correcto de fisica: los rayos cuya fuente cae dentro de un cubo lleno NO
    // cuentan (ni en la suma ni en el divisor). El rayo CENTRAL siempre cuenta (el bloque del emisor
    // puede ser solido: un glowstone lo es, y su luz sale igual).
    uint total = orgTransmitencia255(ep, blk, org, strict);
    uint n = 1u;
    ivec3 c1 = ep + o1;
    ivec3 c2 = ep - o1;
    ivec3 c3 = ep + o2;
    ivec3 c4 = ep - o2;
    if (opacidadRel(c1, org) < 3) {
        total += orgTransmitencia255(c1, blk, org, strict);
        n++;
    }
    if (opacidadRel(c2, org) < 3) {
        total += orgTransmitencia255(c2, blk, org, strict);
        n++;
    }
    if (opacidadRel(c3, org) < 3) {
        total += orgTransmitencia255(c3, blk, org, strict);
        n++;
    }
    if (opacidadRel(c4, org) < 3) {
        total += orgTransmitencia255(c4, blk, org, strict);
        n++;
    }
    return total / n;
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