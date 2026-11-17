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

// [DELTA] (2026-11-14) LA RESOLUCION DEL CAMPO: 16 muestras por eje de seccion = **1 muestra por
// bloque**. Antes eran 8 (1 cada 2 bloques). El paso entre muestras es `SAMPLE_STEP` bloques y el
// muestreo de abajo ya no interpola en X/Z cuando vale 1 (cada bloque tiene su muestra).
const int FIELD_LATTICE = 16;
const int FIELD_LATTICE_MASK = FIELD_LATTICE - 1;
const int FIELD_LATTICE_LOG = 4;
const int FIELD_SAMPLE_STEP = 16 / FIELD_LATTICE;

// Atlas 2D (4096 x 256 texeles con lattice 16). El vendor no tiene texturas 3D y no hacen falta: la
// grilla de L1 ya es un atlas 2D y el shader ya sabe calcular el tile desde la posicion. Un tile =
// los `FIELD_LATTICE` cortes de `FIELD_LATTICE` x `FIELD_LATTICE` de la seccion, puestos en fila (por
// eso TILE_W = LATTICE^2 y TILE_H = LATTICE).
const int TILE_W = FIELD_LATTICE * FIELD_LATTICE;
const int TILE_H = FIELD_LATTICE;
const int TILES_PER_ROW = 16;

/**
 * [DELTA] (2026-11-14) LA ESCALERA POR PROFUNDIDAD (ver `orgLadder`).
 *
 * <p>El atlas del campo mide `FIELD_ATLAS_W x 256` (16x16 tiles) y debajo tiene `LADDER_ROWS` filas
 * mas: la ESCALERA. Son 3 niveles de 8192 celdas = 24.576 texeles = 6 filas de 4096. Mismo
 * `Sampler6`, mismo formato y CERO descriptores nuevos: es el mismo atlas, mas alto.</p>
 */
const int FIELD_ATLAS_W = TILES_PER_ROW * TILE_W;
// [DELTA] (2026-11-14, tarde) 8 filas: 4 niveles x 8192 celdas (antes 6 filas para 3 niveles).
// [DELTA] (2026-11-16) 64x8x64 celdas por nivel (antes 32x8x32). ESPEJO de `OrganelliumField.LADDER_*`.
// Con 32 celdas el nivel 0 cubria +-128 bloques y a 18 chunks de vista casi todo eran celdas gruesas.
const int LADDER_ROWS = 48;
const int LADDER_BASE = 256 * (TILES_PER_ROW * TILE_W);
const int LADDER_GRID = 64;
const int LADDER_GRID_Y = 8;
const int LADDER_CELLS = LADDER_GRID * LADDER_GRID_Y * LADDER_GRID;
/** La ultima capa que se puede muestrear (ESPEJO: OrganelliumField.LADDER_LEVELS - 1). */
const int LADDER_NIVEL_TOPE = 5;

/**
 * [DELTA] (2026-11-14) EL INDICE DE UNA CELDA DE LA ESCALERA: `x + 32*y + 256*z`.
 *
 * <p>TIENE que ser el MISMO que usa `field_ladder.csh` (que escribe en `id` con el decode
 * `x = id % 32, y = (id/32) % 8, z = id/256`). Con dos permutaciones distintas el muestreo lee otra
 * celda y la escalera parece vacia aunque el kernel escriba bien. (x_x)</p>
 */
int LADDER_CELL_INDEX(ivec3 c) {
    return c.x + LADDER_GRID * c.y + LADDER_GRID * LADDER_GRID_Y * c.z;
}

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
    ivec2 texel = ivec2(tileX * TILE_W + ls.y * FIELD_LATTICE + ls.x, tileY * TILE_H + ls.z);
    uvec4 t = texelFetch(Sampler6, texel, 0);
    return vec3(t.rgb) / 255.0;
}

/**
 * [DELTA] (2026-11-14) LA ESCALERA POR PROFUNDIDAD: el campo fuera de la caja, a 16/32/64 bloques.
 *
 * <p><b>EL PROBLEMA QUE ARREGLA</b>: fuera de la caja el campo devolvia 0 y el terreno caia al
 * <i>lightmap</i> de vanilla, que es GRIS y muere a los 15 bloques del emisor => el color se apagaba
 * en un anillo a ~56 bloques y no habia NADA mas alla. Es el <b>anillo</b> que el General ve.</p>
 *
 * <p><b>EL NIVEL LO ELIGE LA PROFUNDIDAD DE VISTA</b> (`gl_Position.w`, lo mismo que guarda el depth
 * buffer), NO la distancia radial: dos muestras a la misma profundidad de pantalla caen en el MISMO
 * nivel aunque una este en el centro y otra en una esquina. Con la radial las esquinas se degradaban
 * antes (el defecto reportado).</p>
 *
 * <p><b>LA LEY</b>: la celda tiene que medir un numero de pixeles parecido en todo el rango =>
 * `celda ~= profundidad / 8` => nivel 0 (8 bloques) de 64 a 128, nivel 1 (16) de 128 a 256, nivel 2
 * (32) de 256 a 512, nivel 3 (64) de ahi en adelante, y <b>mezcla entre niveles vecinos</b> con la
 * parte fraccionaria de `log2(prof/64)`: sin mezcla, cada frontera es otro anillo.</p>
 *
 * <p><b>LOS DATOS</b>: la escalera vive en las 6 filas de abajo del atlas del campo (el MISMO
 * `Sampler6`), y la llena `field_ladder.csh` a partir de `LadderEmitters` (los emisores hasta +-512,
 * que `SectionEmitters` no tiene porque solo cubre la caja). Fuera de esa rejilla no hay dato y se
 * devuelve 0 (el <i>lightmap</i> de vanilla cubre el cielo).</p>
 */
vec3 orgLadderSample(vec3 local, int nivel) {
    // [DELTA] (2026-11-14, tarde) 8 << nivel (8, 16, 32, 64). Antes 16 << nivel (16, 32, 64): le
    // faltaba el nivel fino y la banda de 64-128 bloques se degradaba al doble de rapido.
    int lado = 8 << nivel;
    // [DELTA] (2026-11-14) EL OFFSET ES POR NIVEL (el bug que dejo la escalera a CERO).
    //
    // La rejilla mide 32xGRID_Y celdas DE ESTE NIVEL, asi que su centro en bloques depende del lado:
    // 16*lado de ancho y 4*lado de alto. Centrarla con un numero fijo (256/224) solo vale para celdas
    // de 64: con celdas de 16 la Y del jugador caia en la celda 16 de una rejilla de 8 =&gt; fuera
    // =&gt; 0 en TODAS las muestras (medido: `n=512, pasadas=21` y ni un pixel de luz lejos).
    vec3 off = vec3(float((LADDER_GRID / 2) * lado - 64), float((LADDER_GRID_Y / 2) * lado - 32),
            float((LADDER_GRID / 2) * lado - 64));
    vec3 q = (local + off) / float(lado);
    ivec3 c0 = ivec3(floor(q));
    vec3 f = q - vec3(c0);
    vec3 suma = vec3(0.0);
    for (int dz = 0; dz <= 1; dz++) {
        for (int dy = 0; dy <= 1; dy++) {
            for (int dx = 0; dx <= 1; dx++) {
                ivec3 c = c0 + ivec3(dx, dy, dz);
                if (c.x < 0 || c.x >= LADDER_GRID || c.y < 0 || c.y >= LADDER_GRID_Y
                        || c.z < 0 || c.z >= LADDER_GRID) {
                    continue;                       // fuera de la rejilla: sin dato (0)
                }
                float w = (dx == 0 ? 1.0 - f.x : f.x)
                        * (dy == 0 ? 1.0 - f.y : f.y)
                        * (dz == 0 ? 1.0 - f.z : f.z);
                if (w <= 0.0) {
                    continue;
                }
                // [DELTA] (2026-11-14) EL INDICE ES `x + 32*y + 256*z`, EL MISMO QUE EL KERNEL.
                //
                // EL BUG (medido el 2026-11-14): aqui se calculaba `((y*32)+z)*32+x` y el kernel
                // escribe en `id` con el decode `x = id%32, y = (id/32)%8, z = id/256` =&gt;
                // `x + 32*y + 256*z`. Las DOS formulas no son la misma permutacion: el muestreo leia
                // OTRA celda (con la Y y la Z cruzadas y otro paso) =&gt; la escalera parecia vacia
                // aunque el kernel escribiera bien (`n=512, pasadas=21` y ni un pixel de luz).
                // Lo fija `LadderLayoutTest.elIndiceDeLaCeldaEsElMismoQueElDelKernel`.
                int slot = LADDER_CELL_INDEX(c);
                int idx = LADDER_BASE + nivel * LADDER_CELLS + slot;
                uvec4 t = texelFetch(Sampler6, ivec2(idx % FIELD_ATLAS_W, idx / FIELD_ATLAS_W), 0);
                suma += w * (vec3(t.rgb) / 255.0);
            }
        }
    }
    // [DELTA] (2026-11-16) SIN NORMALIZAR, A PROPOSITO.
    //
    // Se probo a dividir por el peso (para que el borde de la rejilla de un nivel valga lo de dentro
    // en vez de apagarse). MEDIDO en juego: convierte el DESVANECIDO del borde en un CORTE SECO, y con
    // el nivel ya anclado al MUNDO ese corte queda clavado (el borde en Y cae a 32 bloques por encima
    // y por debajo del jugador: "hay lugares donde siempre que paso se iluminan"). El desvanecido que
    // habia no era un descuido: era lo que cosia el borde. Se deja como estaba. (o_-)
    return suma;
}

/** [DELTA] (2026-11-14) La escalera en un punto, con la mezcla entre niveles por DISTANCIA AL MUNDO. */
/**
 * [DELTA] (2026-11-16) LA DISTANCIA QUE DECIDE EL NIVEL: la de la MUESTRA a la CAJA.
 *
 * <p>0 sobre la superficie de la caja y crece hacia fuera. Es una funcion PURA DEL MUNDO (no mira la
 * camara), que es lo que hace falta para que la luz no cambie al girar. Ver `orgLadder`.</p>
 */
float orgLadderDistancia(vec3 rel) {
    vec3 ext = vec3(float(ORG_BOX_X * 16), float(ORG_BOX_Y * 16), float(ORG_BOX_Z * 16));
    vec3 fuera = max(max(-rel, rel - ext), vec3(0.0));
    return length(fuera);
}

vec4 orgLadder(vec3 local) {
    // [DELTA] (2026-11-16) EL NIVEL SE ANCLA AL MUNDO, NO A LA CAMARA (Fase 4.1).
    //
    // ANTES: `d = prof`, la profundidad de VISTA. El mismo punto del mundo cambiaba de nivel al GIRAR
    // (su `w` cambia aunque no se mueva) => el nivel grueso PROMEDIA el foco y lo borra, el fino lo
    // ve. Reportado con captura: "una charca de lava ilumina y la otra no, y depende de hacia donde
    // mire" (2026-11-16). Un nivel de detalle de la LUZ tiene que anclarse al mundo: la luz no muda
    // al mirar a otro lado.
    //
    // AHORA: `d` es la distancia a la CAJA y las bandas caen donde acaba cada rejilla (el nivel n
    // tiene celdas de `8<<n` y llega a `16*(8<<n)` del centro de la caja; su banda de distancia a la
    // caja es `64<<n`). Lo fija `LadderLayoutTest.laRejillaDeCadaNivelCubreSuBanda`.
    //
    // Se pierde el "detalle constante en pantalla" que motivo `prof`. Se paga a gusto: con los
    // niveles ENCADENADOS (Fase 4) una frontera de banda ya no salta.
    float d = max(orgLadderDistancia(local) + 64.0, 1.0);
    // [DELTA] (2026-11-16) `+ 64`: EL FIN DE CADA REJILLA TIENE QUE CAER EN EL FIN DE SU BANDA.
    //
    // El nivel n mide celdas de `8<<n` y su rejilla llega a `16*(8<<n)` del CENTRO de la caja, o sea
    // `128<<n - 64` bloques FUERA de la caja (la caja tiene 64 de medio ancho). Su banda es
    // `[64<<n, 128<<n)` de distancia a la caja. Sumando el medio ancho de la caja, el fin de la
    // rejilla (`d+64 = 128<<n`) cae EXACTAMENTE donde el nivel deja de pesar (fr = 1): asi el
    // desvanecido del borde de la rejilla no apaga nada que se este usando. Sin ese `+64` queda una
    // franja de 64 bloques donde el nivel todavia pesa y ya no tiene dato => ANILLO OSCURO.
    // Lo fija `LadderLayoutTest.laRejillaDeCadaNivelAcabaDondeAcabaSuBanda`.
    float u = log2(max(d, 64.0) / 64.0);
    if (u <= 0.0) {
        return vec4(orgLadderSample(local, 0), 1.0);
    }
    int n0 = int(min(floor(u), float(LADDER_NIVEL_TOPE)));
    float fr = (n0 >= LADDER_NIVEL_TOPE) ? 0.0 : (u - float(n0));
    vec3 a = orgLadderSample(local, n0);
    if (fr <= 0.001) {
        return vec4(a, 1.0);
    }
    vec3 b = orgLadderSample(local, n0 + 1);
    return vec4(mix(a, b, fr), 1.0);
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
/** Declaracion adelantada: GLSL no tiene prototipos implicito (usa antes de definir = error). (o_-) */
vec4 orgFieldMaskCore(vec3 blockWorld, bool escalera);

/**
 * [DELTA] (2026-11-14) EL CAMINO DE LA GEOMETRIA: LA CAJA + LA ESCALERA. Es el del TERRENO.
 *
 * <p>[DELTA] (2026-11-16) SIN PROFUNDIDAD DE VISTA: el nivel de la escalera se ancla al MUNDO
 * (`orgLadder`), asi que la luz de un punto no cambia al girar la camara. El parametro `prof` se
 * retiro de toda la cadena (era lo unico que lo usaba).</p>
 *
 * <p><b>NO SE LLAMA `orgFieldMask`</b> a proposito: ese nombre es el camino de la NIEBLA y del debug
 * (solo la caja, sin escalera). Si el terreno usara ese, la niebla se tinta con la luz lejana y el
 * cielo cambia (medido: 84 % de los pixeles). Dos nombres = dos contratos. (o_-)</p>
 */
vec4 orgFieldMaskTerreno(vec3 blockWorld) {
    return orgFieldMaskCore(blockWorld, true);
}

/**
 * [DELTA] (2026-11-14) EL CAMINO SIN PROFUNDIDAD: **SOLO LA CAJA** (la niebla y el modo debug).
 *
 * <p><b>POR QUE LA NIEBLA NO USA LA ESCALERA</b> (medido el 2026-11-14): la niebla es un efecto de
 * PANTALLA y sus rayos cruzan medio mundo; con la escalera metida ahi, una lava a 110 bloques te
 * teñia el CIELO entero de naranja a medianoche (el A/B dio **84 % de los pixeles** cambiados y el
 * cielo pasando de gris oscuro a naranja). La niebla se queda con el near tier (el aire que rodea al
 * jugador) y la escalera habla SOLO en la geometria, que es donde la profundidad existe.</p>
 */
vec4 orgFieldMaskCerca(vec3 blockWorld) {
    return orgFieldMaskCore(blockWorld, false);
}

/** El camino viejo de una sola llamada (lo usan la niebla y el debug): solo la caja. (o_-) */
vec4 orgFieldMask(vec3 blockWorld) {
    return orgFieldMaskCerca(blockWorld);
}

/** El cuerpo compartido. `escalera = false` = solo la caja (fuera de ella, 0 como siempre). (o_-) */
vec4 orgFieldMaskCore(vec3 blockWorld, bool escalera) {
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
    // [DELTA] (2026-11-14) FUERA DE LA CAJA: LA ESCALERA, NO CERO. Antes esto devolvia 0 y el terreno
    // caia al gris de vanilla; ahora la luz sigue hasta +-512 bloques con celdas que crecen con la
    // PROFUNDIDAD DE VISTA. Fuera de la rejilla de la escalera tambien devuelve 0 (sin dato).
    if (rel.x < 0.0 || rel.y < 0.0 || rel.z < 0.0
            || rel.x >= ext.x || rel.y >= ext.y || rel.z >= ext.z) {
        // [DELTA] (2026-11-14) fuera de la caja: la escalera SOLO en el camino que tiene profundidad.
        // La niebla y el debug devuelven 0 (el comportamiento de siempre: ahi manda el lightmap).
        // El alfa 1 = "aqui manda nuestro campo" (fuera de la caja no hay termino de vanilla que
        // mezclar: el bloque de vanilla muere a 15 bloques del emisor y esto es la luz lejana).
        return escalera ? vec4(orgLadder(rel).rgb, 1.0) : vec4(0.0);
    }
    // Fade del borde: 8 bloques. Es lo que hace que la transicion campo -> vanilla sea continua.
    float edge = min(min(min(rel.x, ext.x - rel.x), min(rel.y, ext.y - rel.y)),
                      min(rel.z, ext.z - rel.z));
    float fade = clamp(edge / 8.0, 0.0, 1.0);

    ivec3 l = ivec3(floor(rel + (1.0 / 4096.0)));  // el bloque DENTRO de la caja
    // [DELTA] (2026-11-14) EL PASO ENTRE MUESTRAS ES `FIELD_SAMPLE_STEP` BLOQUES (1 con lattice 16,
    // 2 con lattice 8). El indice de la muestra y la fraccion dentro de la celda salen de el, y con
    // paso 1 la fraccion es 0 (cada bloque TIENE su muestra: no se interpola, se lee).
    ivec3 s0 = l / FIELD_SAMPLE_STEP;              // indice de la muestra
    vec3 fr = vec3(l - s0 * FIELD_SAMPLE_STEP) / float(FIELD_SAMPLE_STEP);
    // La seccion de MUNDO de la caja (exacta: la CPU la pasa en secciones, no en bloques).
    ivec3 originSec = ivec3(u_OrgFieldSec.xyz);
    vec3 light = vec3(0.0);
    for (int dz = 0; dz <= 1; dz++) {
        for (int dy = 0; dy <= 1; dy++) {
            for (int dx = 0; dx <= 1; dx++) {
                float w = (dx == 0 ? 1.0 - fr.x : fr.x)
                        * (dy == 0 ? 1.0 - fr.y : fr.y)
                        * (dz == 0 ? 1.0 - fr.z : fr.z);
                // [DELTA] (2026-11-14) EL PESO CERO NO SE LEE (8x menos texeles en el camino CALIENTE).
                //
                // POR QUE: desde que el campo es de 1 muestra por bloque (`FIELD_SAMPLE_STEP == 1`)
                // la fraccion `fr` es SIEMPRE exactamente 0 => de los 8 vecinos, 7 tienen peso 0.0 y
                // se leian IGUAL: 8 `texelFetch` por vertice para multiplicar 7 de ellos por cero.
                // Esto corre en el VERTICE de todo el terreno y de todas las entidades.
                //
                // ES BIT A BIT EL MISMO RESULTADO: `0.0 * x` vale 0.0 y sumar 0.0 no cambia la suma
                // (los valores son >= 0, no hay -0.0 ni NaN), asi que omitir los terminos nulos deja
                // el mismo float. Con paso 2 (lattice 8) sigue valiendo: los 8 pesos son > 0 y se
                // leen los 8. (o_O)
                if (w <= 0.0) {
                    continue;
                }
                // La muestra vecina puede caer en OTRA seccion (y con el anillo, en otro tile del
                // atlas) => su seccion de mundo se recalcula aqui, no se hereda.
                ivec3 smp = s0 + ivec3(dx, dy, dz);
                ivec3 boxSec = smp >> FIELD_LATTICE_LOG;   // la seccion dentro de la caja (0..BOX-1)
                ivec3 ls = smp & FIELD_LATTICE_MASK;
                light += w * fieldSample(originSec + boxSec, ls);
            }
        }
    }
    // [DELTA] (2026-11-16) LA ESCALERA DEJA DE SER "OTRA CAPA": ES EL SUELO DE LA LUZ.
    //
    // Antes: `mix(escalera, caja, fade)` — dos autoridades que se relevan en el borde de la caja, y un
    // HUECO de luz entre los 15 bloques de la caja (donde muere el emisor en vanilla) y los 64 donde
    // empieza la escalera. Ahora: `max`. Donde la caja tiene luz, manda la caja (detalle de bloque);
    // donde no, manda la escalera, que con el AURA llega a 256 bloques. El cruce entre las dos es
    // continuo POR CONSTRUCCION (se comparan punto a punto), asi que no hay borde que coser.
    //
    // Coste: dentro de la caja el nivel es SIEMPRE el 0 (d = 64 exacto, u = 0), asi que es UNA muestra
    // de 8 texeles, y solo se paga cuando la caja esta a oscuras (el resto del tiempo no aportaria).
    if (escalera) {
        float brilloCaja = max(light.r, max(light.g, light.b));
        if (fade < 1.0 || brilloCaja < 0.08) {
            light = max(light, orgLadder(rel).rgb);
        }
    }
    // [DELTA] (2026-11-14) EL ALFA VUELVE A SER `fade` (era `1.0` por error y rompia la
    // composicion DENTRO de la caja: el terreno dejaba de mezclar con el termino de bloque de
    // vanilla en TODO el interior => cambiaba el 100 % del suelo cercano en el A/B).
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
