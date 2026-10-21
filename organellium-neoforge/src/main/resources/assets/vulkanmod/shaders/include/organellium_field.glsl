// [DELTA] Organellium (2026-10-19) - EL CAMPO DE IRRADIANCIA: muestreo compartido (vertex + fragment).
//
// POR QUE ESTE ARCHIVO (y no el codigo duplicado en cada .fsh): a partir de C2c el campo se muestrea
// en el VERTICE (como el smooth lighting de vanilla) y el fragment solo lo usa para el modo debug. El
// codigo tiene que ser EXACTAMENTE el mismo en los dos shaders: si el vertex y el fragment muestrean
// distinto, la luz se ve corrida respecto de lo que dice la sonda.
//
// EL CAMPO, en una frase: un volumen de irradiancia RGB (1 muestra cada 2 bloques) con la luz que
// llega de los emisores, con oclusion propia y fade largo. El lightmap de vanilla se queda con el CIELO.
//
// LA REGLA QUE ARREGLA "LA LUZ SE VE CUADRADA": el campo se aplica POR VERTICE (el smooth lighting de
// vanilla promedia la luz en las esquinas de cada cara; nuestro campo se interpola en el vertice y se
// interpola en la cara => el mismo look suave) y NO se modula por el AO por vertice (que es lo que
// producia los parches con forma de bloque).
//
// [DELTA] F0 (2026-10-19) - EL ATLAS COMO ANILLO (el arreglo estructural de la fluctuacion).
//
// EL PROBLEMA que arregla: el atlas estaba indexado por la posicion RELATIVA A LA CAJA. Al mover la
// caja (que sigue al jugador) hay que re-hornear las 256 secciones (0.53 s medidos) => durante medio
// segundo el atlas describe OTRA seccion => "la luz fluctua" y "se filtra luz cerca mio" (los dos
// reportes del General).
//
// EL ARREGLO: el slot del atlas pasa a ser el ANILLO de la seccion de MUNDO:
//     slot = ((sy & (BOX_Y-1)) * BOX_Z + (sz & (BOX_Z-1))) * BOX_X + (sx & (BOX_X-1))
// El anillo tiene periodo BOX => cada seccion del mundo cae SIEMPRE en el mismo slot => al mover la
// caja solo hay que re-hornear la COLUMNA QUE ENTRA (32-64 secciones), no las 256.
//
// POR QUE HACE FALTA LA SECCION DE MUNDO (y no la de la caja): el shader muestrea por posicion de
// mundo, y el indice del atlas depende de ella. La seccion de mundo se reconstruye como
// `u_OrgFieldSec.xyz (la origen de la caja en SECCIONES DE MUNDO, exacta) + la seccion dentro de la
// caja` => SIN CAMARA y SIN ERROR DE COMA FLOTANTE (la caja se moveria si el shader y la CPU tuvieran
// camaras distintas: la luz se correria un bloque en el borde de seccion).
//
// OJO: `u_OrgField` y `u_OrgFieldSec` tienen que estar declarados ANTES de este include (en el UBO
// de cada etapa). `u_OrgField` = la origen de la caja en BLOQUES relativa a la camara (los limites y el
// fade); `u_OrgFieldSec` = la misma origen en SECCIONES DE MUNDO (el indice del anillo).

const int ORG_BOX_X = 8;
const int ORG_BOX_Y = 4;
const int ORG_BOX_Z = 8;

// Media resolucion: 8 muestras por eje de seccion => 1 muestra cada 2 bloques. No es un compromiso: es
// la resolucion EFECTIVA del smooth lighting de vanilla, que promedia 4 voxeles por vertice.
const int FIELD_LATTICE = 8;

// Atlas 2D (1024 x 128 texeles). El vendor no tiene texturas 3D y no hacen falta: la grilla de L1 ya es
// un atlas 2D y el shader ya sabe calcular el tile desde la posicion. Un tile = los 8 cortes de 8x8 de
// la seccion, puestos en fila (por eso TILE_W = 64 y TILE_H = 8).
const int TILE_W = 64;
const int TILE_H = 8;
const int TILES_PER_ROW = 16;

/**
 * El ANILLO: el slot del atlas de una seccion de MUNDO. Es la MISMA formula en Java
 * (`VoxelOccupancyBuffer.ringSlot` / `SectionEmitters`) y en el compute (`field_bake.csh`): si
 * divergen, la luz cae en la seccion equivocada y el sintoma es "la luz esta corrida", que se
 * diagnostica mal. Las mascaras (`& BOX-1`) exigen que las cajas sean POTENCIAS DE 2.
 */
int orgRingSlot(ivec3 worldSec) {
    int sx = worldSec.x & (ORG_BOX_X - 1);
    int sy = worldSec.y & (ORG_BOX_Y - 1);
    int sz = worldSec.z & (ORG_BOX_Z - 1);
    return ((sy * ORG_BOX_Z) + sz) * ORG_BOX_X + sx;
}

/**
 * Una muestra del campo, por la seccion de MUNDO y el indice de muestra dentro de ella.
 * OJO: el parametro NO se puede llamar `sample` -- es palabra RESERVADA en GLSL y el error que da es
 * `unexpected SAMPLE, expecting RIGHT_PAREN` (medido, costo 1 corrida: yo mismo escribi la lista de
 * reservadas en el plan y despues use una).
 */
vec3 fieldSample(ivec3 worldSec, ivec3 ls) {
    int slot = orgRingSlot(worldSec);
    int tileX = slot % TILES_PER_ROW;
    int tileY = slot / TILES_PER_ROW;
    ivec2 texel = ivec2(tileX * TILE_W + ls.y * 8 + ls.x, tileY * TILE_H + ls.z);
    uvec4 t = texelFetch(Sampler6, texel, 0);
    return vec3(t.rgb) / 255.0;
}

/**
 * El campo en un punto del mundo.
 *   rgb = la luz del campo (0 si no hay dato)
 *   a   = 1 DENTRO de la caja, 0 fuera, y en el BORDE un fade suave (0..1) => el paso a la luz de
 *         vanilla (fuera de la caja) no es un corte, es una transicion.
 *
 * POR QUE EL FADE: el campo tiene un borde duro (la caja) y el motor de luz de vanilla tiene otro (los
 * 15 bloques de la antorcha). Si se cambian de golpe, se ve un ANILLO. Con el fade, la zona se
 * equlibra entre las dos autoridades y el anillo no existe.
 */
vec4 orgFieldMask(vec3 blockWorld) {
    if (u_OrgField.w <= 0.0) {
        return vec4(0.0);
    }
    // [DELTA] P8 (2026-10-21): EL INDICE DE BLOQUE EXACTO (el arreglo de raiz del "se bugea una
    // zona" y de la "media sombra" de los bloques 2D).
    //
    // EL BUG: la version anterior hacia `floor(blockWorld) - u_OrgField.xyz` y despues
    // `ivec3(local)`. `u_OrgField.xyz` es la origen de la caja RELATIVA A LA CAMARA => tiene parte
    // FRACCIONARIA (la de la camara) => `local` NO era un entero y el truncamiento lo corria de
    // forma SISTEMATICA (un bloque) y ADEMAS cambiaba al cruzar un borde de bloque de la camara =>
    // un salto de un bloque en TODA la luz de golpe ("a veces se bugea y oscurece una zona que nada
    // que ver") y las esquinas de los modelos 2D (plantas, antorchas) caian en bloques distintos =>
    // "media sombra" en los bloques 2D.
    //
    // EL ARREGLO: la posicion del vertice RELATIVA A LA CAJA se calcula RESTANDO primero
    // (`blockWorld - u_OrgField.xyz` = posicionMundo - origen, en bloques) y el floor va DESPUES.
    // La fraccion de la camara se cancela sola (es la misma en los dos terminos).
    //
    // EL EPSILON (1/4096 de bloque): un vertice EXACTAMENTE en un borde de bloque caeria al bloque
    // de al lado segun el redondeo del float (la posicion del vertice esta cuantizada a 1/2048 de
    // bloque => el epsilon es la mitad de ese paso y 30x mas grande que el error del float) => el
    // borde queda SIEMPRE del mismo lado.
    vec3 rel = blockWorld - u_OrgField.xyz;       // posicion del vertice relativa a la caja
    vec3 ext = vec3(float(ORG_BOX_X * 16), float(ORG_BOX_Y * 16), float(ORG_BOX_Z * 16));
    if (rel.x < 0.0 || rel.y < 0.0 || rel.z < 0.0) {
        return vec4(0.0);
    }
    if (rel.x >= ext.x || rel.y >= ext.y || rel.z >= ext.z) {
        return vec4(0.0);              // fuera de la caja: sin dato => sin aporte (mejor que inventar luz)
    }
    // Fade del borde: 8 bloques. Es lo que hace que la transicion campo -> vanilla sea continua.
    float edge = min(min(min(rel.x, ext.x - rel.x), min(rel.y, ext.y - rel.y)),
                      min(rel.z, ext.z - rel.z));
    float fade = clamp(edge / 8.0, 0.0, 1.0);

    ivec3 l = ivec3(floor(rel + (1.0 / 4096.0)));  // el bloque DENTRO de la caja
    ivec3 s0 = l >> 1;                             // indice de la muestra (2 bloques cada una)
    // La fraccion dentro de la CELDA de 2 muestras: la muestra vive en el bloque PAR de la celda =>
    // la fraccion es (l & 1) / 2. OJO: la fraccion SUB-bloque del vertice NO se usa (la malla es de
    // 2 bloques: el campo se interpola entre muestras, no dentro del bloque).
    vec3 fr = vec3(l - (s0 << 1)) * 0.5;
    // La seccion de MUNDO de la caja (exacta: la CPU la pasa en secciones, no en bloques).
    ivec3 originSec = ivec3(u_OrgFieldSec.xyz);
    vec3 light = vec3(0.0);
    for (int dz = 0; dz <= 1; dz++) {
        for (int dy = 0; dy <= 1; dy++) {
            for (int dx = 0; dx <= 1; dx++) {
                float w = (dx == 0 ? 1.0 - fr.x : fr.x)
                        * (dy == 0 ? 1.0 - fr.y : fr.y)
                        * (dz == 0 ? 1.0 - fr.z : fr.z);
                // La muestra vecina puede caer en OTRA seccion (y con el anillo, en otro tile del
                // atlas) => su seccion de mundo se recalcula aqui, no se hereda.
                ivec3 smp = s0 + ivec3(dx, dy, dz);
                ivec3 boxSec = smp >> 3;             // la seccion dentro de la caja (0..BOX-1)
                ivec3 ls = smp & 7;
                light += w * fieldSample(originSec + boxSec, ls);
            }
        }
    }
    return vec4(light, fade);
}

/**
 * [DELTA] P0 (2026-10-20): RECORTA LA LUZ AL PRESUPUESTO CONSERVANDO EL HUE.
 *
 * EL PROBLEMA que arregla: la composicion hacia `min(fld.rgb, room)`, con `room = 1 - cielo`. El
 * recorte es POR CANAL: con cielo de dia `room` es pequeno (~0,2) y el canal MAS FUERTE se recorta
 * antes que los otros => el color se CORRE (el rojo se vuelve naranja, el naranja se vuelve amarillo).
 * Reportado por el General: "actualmente la luz a la distancia pierde todo color".
 *
 * LA FORMA CORRECTA: escalar el color ENTERO por un factor. Se recorta la ENERGIA (que es lo que el
 * presupuesto puede limitar de verdad) y se conserva el TONO. El factor sale del canal MAS RESTRICTIVO
 * del presupuesto, asi el resultado lo respeta en los tres canales.
 *
 * OJO: esto NO arregla el otro motivo por el que la luz lejana pierde el color (el fallback GRIS del
 * lightmap de vanilla fuera de la caja). Ese lo arregla el far tier (RGB).
 */
vec3 orgScaleToBudget(vec3 v, vec3 budget) {
    float m = max(v.r, max(v.g, v.b));
    if (m <= 1.0e-5) {
        return vec3(0.0);           // sin luz: no hay nada que escalar
    }
    float b = min(budget.r, min(budget.g, budget.b));
    float s = (b >= m) ? 1.0 : (b / m);
    return v * s;
}
