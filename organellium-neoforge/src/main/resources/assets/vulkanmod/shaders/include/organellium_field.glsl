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

// [DELTA] LUMINA 2.0 (2026-11-18): LA LEY VIAJA CON EL CAMPO. `orgPropio` entrega nuestro aporte en
// las unidades del TEXEL de vanilla y para eso necesita el acabado (`orgAcabadoBrillo`), que vive en
// `organellium_ley.glsl`. Las doce variantes de ENTIDAD incluyen SOLO este fichero, asi que la ley tiene
// que venir de aqui o `orgPropio` no compila (paso: tres shaders rotos con "no matching overloaded
// function found"). La ley tiene guarda de include, asi que quien ya la incluye no la duplica. (o_-)
#include "organellium_ley.glsl"

// ESPEJO de `VoxelOccupancyBuffer.BOX_X/Y/Z`. [DELTA] S4 (2026-11-20): 16x4x16 secciones = +-128
// bloques en XZ (antes 8x4x8 = +-64). Tiene que decir lo mismo en los tres sitios o el muestreo lee
// OTRA seccion y el sintoma es "la luz esta desplazada". (x_x)
const int ORG_BOX_X = 16;
const int ORG_BOX_Y = 4;
const int ORG_BOX_Z = 16;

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
 * [DELTA] (2026-11-16) LA REJILLA DE LA COLA (ya no hay "escalera por profundidad").
 *
 * <p>El atlas del campo mide `FIELD_ATLAS_W x 256` (16x16 tiles) y debajo tiene `LADDER_ROWS` filas mas:
 * la cola lejana. Con 64x1x64 celdas de 16 bloques son 4.096 texeles = **una sola fila** de 4.096
 * (antes eran 48 filas: seis capas que ya no existen). Mismo `Sampler6`, mismo formato y CERO
 * descriptores nuevos: es el mismo atlas, una fila mas alto. (⌒‿⌒)</p>
 */
const int FIELD_ATLAS_W = TILES_PER_ROW * TILE_W;
// [DELTA] S4 (2026-11-20): el campo ocupa `SLOTS` tiles, y cada tile son TILE_W*TILE_H texeles. Antes
// estaba fijado a 256 tiles (la caja 8x4x8); con 16x4x16 son 1.024 y la escalera empezaba en el texel
// equivocado (leeria el campo como cola). (x_x)
const int LADDER_BASE = ORG_BOX_X * ORG_BOX_Y * ORG_BOX_Z * TILE_W * TILE_H;
// [DELTA] (2026-11-16) 64x1x64 celdas: la cola es un campo 2D sobre XZ (una sola celda en Y), asi que
// no hay banda vertical que seguir. ESPEJO de `OrganelliumField.LADDER_*`. El atlas BAJA de 48 filas a 1.
const int LADDER_ROWS = 2;             // [DELTA] T7: tono+magnitud y DIRECCION (ver LADDER_DIR_BASE)
const int LADDER_GRID = 64;
const int LADDER_GRID_Y = 1;
const int LADDER_CELLS = LADDER_GRID * LADDER_GRID_Y * LADDER_GRID;
/** [DELTA] T7: la fila de DIRECCIONES (un texel por celda, 3 bytes de vector + alfa 255 = hay dato). */
const int LADDER_DIR_BASE = LADDER_BASE + LADDER_CELLS;
/** El tope de la magnitud de la cola (ESPEJO de `PaseLuz.TAIL_MAX` y de `COLA_MAX` del kernel): 31/255.
 *
 *  <p>[DELTA] (2026-11-16, noche 2) ERA 51/255. Con 51 el resplandor lejano de un campo de lava dejaba un
 *  VELO de un 20 % de luz sobre todo el terreno visible: se leia como una capa de pintura marron, no como
 *  luz (la captura del General). El tope no es una perilla de gusto: marca donde el campo lejano deja de
 *  poder alterar el aspecto de una superficie oscura. 31/255 = 12 %, que se ve como resplandor. (x_x)</p> */
const float LADDER_COLA_MAX = 0.2;      // ESPEJO de PaseLuz.TAIL_MAX (lo vigila PaseUnicoTest)
/** Cuanto manda el TONO sobre la luz de bloque de vanilla (que es blanca), DESPUES de compensar la
 *  luminancia. Al 100 % el color es el exacto de la fuente; al 0 % queda el blanco de vanilla, que es
 *  justo lo que el General no quiere. 0,8 da color inequivoco sin que la penumbra se vuelva sepia,
 *  porque `orgTinte` ya devuelve el brillo original. (⌒‿⌒) */
/**
 * [DELTA] LUMINA 2.0 (2026-11-19, T13) **LA COLA NO ES SOLO DIRECTA: LLEVA UNA PARTE ISOTROPA.**
 *
 * <p>MEDIDO: el suelo daba `R-B = 0,0000` a CUALQUIER distancia en las dos escenas de prueba. No era un
 * bug del `N.L` (T10 lo arreglo y los muros se encendieron): es que la direccion a una fuente que esta a
 * la MISMA altura es horizontal, asi que el `cos` de un suelo vale 0 y la cola no le llega. El jugador
 * camina sobre superficies horizontales => "apenas me alejo se ve el degradamiento de la luz", que es
 * exactamente lo que reporto el General. Un resplandor lejano no es una lampara puntual: es luz difusa
 * de muchas fuentes y de un volumen, y su parte difusa NO depende del angulo.</p>
 *
 * <p>Modelo: `nl = mix(max(N.L, 0), 1, AMBIENTE)` = `(1-AMBIENTE)*max(N.L,0) + AMBIENTE`. Con 0,35 una
 * cara de espaldas recibe el 35 % y la que mira a la fuente el 100 %: la DIRECCION SIGUE LEYENDOSE (el
 * defecto de T7 era el 100 % para las dos caras) y el suelo deja de estar a cero. (o_-)</p>
 */
const float ORG_COLA_AMBIENTE = 0.35;

const float LADDER_TONO_FUERZA = 0.8;
/** La luminancia (Rec. 709). Es la que se conserva al teñir: si se conserva la ENERGIA y no la
 *  luminancia, la luz naranja (que pierde el azul) sale mas oscura y la penumbra se ve MARRON. (o_-) */
const vec3 LADDER_LUM = vec3(0.2126, 0.7152, 0.0722);

/**
 * [DELTA] (2026-11-16, noche 2) **LA MITAD QUE FALTABA PARA QUE EL COLOR LLEGUE**: el tono de un color de
 * muestra, normalizado para que el canal mas fuerte valga 1. Sin dato devuelve BLANCO, que es neutro.
 *
 * <p>El atlas de la cola ya guarda tono+magnitud, pero la CAJA (`fld`) guarda el color PREMULTIPLICADO por
 * la intensidad. Normalizar aqui lo convierte en el TONO de la muestra, que es lo que necesita el tinte y
 * es EXACTO SEA CUAL SEA la intensidad: una muestra con 3/255 conserva su proporcion igual que una con
 * 255/255. (⌒‿⌒)</p>
 */
vec3 orgTonoDe(vec3 rgb) {
    float m = max(rgb.r, max(rgb.g, rgb.b));
    return (m <= 1e-5) ? vec3(1.0) : rgb / m;
}

/**
 * [DELTA] (2026-11-16, noche 2) **EL TINTE QUE NO OSCURECE**.
 *
 * <p>El defecto que reporto el General -"empieza a aparecer la luz tenue marron alrededor"- no era el color
 * de la fuente: era la ARITMETICA. Multiplicar la luz por el tono crudo de una antorcha `(1, 0,62, 0,12)`
 * tira el azul al 12 % => la energia baja un 35 % => en la penumbra, que ya es oscura, naranja + oscuro =
 * MARRON. Y en el centro del charco, al reves: los tres canales a tope = CREMA/blanco.</p>
 *
 * <p>La forma correcta: teñir conservando la LUMINANCIA. Se divide el tono por su luminancia (la energia
 * vuelve a 1) y NO se recorta por canal: recortar el canal dominante -el rojo de una antorcha pide 1,5-
 * cambiaria la CROMATICIDAD, que es justo lo que hay que conservar (saldria crema). Dividir por un escalar
 * deja las proporciones intactas, asi que el tono es EXACTAMENTE el de la fuente; lo que puede pasar de 1
 * se recorta solo donde la superficie ya esta saturada (el centro del charco), no en la penumbra. El suelo
 * del divisor (0,5) limita la compensacion a 2x para que un color muy saturado -la lava, luminancia
 * 0,34- no pida multiplicar por 3. (⌒‿⌒)</p>
 */
vec3 orgTinte(vec3 hue, float fuerza) {
    float lum = dot(hue, LADDER_LUM);
    vec3 comp = hue / max(lum, 0.5);
    return mix(vec3(1.0), comp, fuerza);
}

/**
 * [DELTA] (2026-11-17) **EL TINTE A DISTANCIA VUELVE, PERO CON EL COLOR DE LA FUENTE DOMINANTE**.
 *
 * <p>La version anterior (fuera de la caja, tono de la REJILLA) tenia dos defectos a la vez: (a) se
 * apagaba por completo fuera de la caja -"se pierde totalmente el encanto", el General- y (b) cuando
 * estaba, era el PROMEDIO de las fuentes de la celda: una antorcha + una lampara de redstone daban una
 * media anaranjada para las dos, y "al alejarme se van a naranja todas".</p>
 *
 * <p>Ahora la rejilla guarda el color de la fuente que MAS aporta a esa celda (ver `orgTono` del kernel),
 * no la media: una celda con una lampara blanca se tiñe de blanco y una con una antorcha de naranja. El
 * color se mantiene a la distancia (que es el encanto) sin volver naranja lo que no lo es. Dentro de la
 * caja manda la muestra de 1 bloque, que es exacta. (⌒‿⌒)</p>
 */
vec3 orgTonoLuz(vec4 fld, vec4 colaLuz) {
    return mix(orgTonoDe(colaLuz.rgb), orgTonoDe(fld.rgb), clamp(fld.a, 0.0, 1.0));
}

/**
 * [DELTA] (2026-11-17, noche 3) **EL HUECO SE FUE: LA AUTORIDAD ES LA COBERTURA.**
 *
 * <p>Aqui vivia `orgHueco`, una rampa sobre la luz de bloque de vanilla que decidia donde "cabia"
 * nuestro campo. Nacio para un problema real (dos calculos del mismo fenomeno metidos con `max` dan la
 * UNION de las dos sombras) pero la respuesta era mala en los dos sentidos: donde vanilla ya iluminaba
 * el campo se apagaba, y en la penumbra se SUMABA a la luz teñida de vanilla -el anillo mas brillante
 * que la fuente, medido en el arnes: 0,612 pegado a la antorcha y 0,832 a 5 bloques-. Y su peor efecto
 * era conceptual: con `max` el campo NUNCA puede oscurecer, asi que la sombra que el march de oclusion
 * ya calculaba era invisible -"las sombras se perdieron completamente", el General-. (x_x)</p>
 *
 * <p>La respuesta correcta estaba ya escrita en el alfa del atlas: la COBERTURA por muestra (ver
 * `fieldSample` y `orgFieldMaskCaja`). Donde hay un emisor que alcanza la muestra, nuestro campo es la
 * AUTORIDAD y su sombra es la verdad; donde no, la autoridad es vanilla. Sin rampas ni `max`: un
 * `mix` por cobertura. (⌒‿⌒)</p>
 */

/**
 * [DELTA] (2026-11-14) EL INDICE DE UNA CELDA DE LA COLA: `x + GRID*y + GRID*GRID_Y*z` (con GRID_Y = 1
 * queda `x + 64*z`, porque no hay Y).
 *
 * <p>TIENE que ser el MISMO que usa `field_ladder.csh` (que escribe en `id` con el decode
 * `x = id % GRID, y = (id/GRID) % GRID_Y, z = id/(GRID*GRID_Y)`). Con dos permutaciones distintas el
 * muestreo lee otra celda y la cola parece vacia aunque el kernel escriba bien. (x_x)</p>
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
vec4 fieldSample(ivec3 worldSec, ivec3 ls) {
    int slot = orgRingSlot(worldSec);
    int tileX = slot % TILES_PER_ROW;
    int tileY = slot / TILES_PER_ROW;
    ivec2 texel = ivec2(tileX * TILE_W + ls.y * FIELD_LATTICE + ls.x, tileY * TILE_H + ls.z);
    uvec4 t = texelFetch(Sampler6, texel, 0);
    // [DELTA] (2026-11-17, noche 3) **EL ALFA SALE DE AQUI: ES LA COBERTURA** y era el dato que
    // faltaba para que las sombras existieran. Lo escribe el horneado desde el principio
    // (`covered * 255` en `field_bake.csh`: 1 = hay un emisor dentro del alcance de ESTA muestra,
    // 0 = aqui no hay emisor que mande) y hasta hoy se tiraba a la basura: la composicion era
    // `max(vanilla, campo)`, que por definicion NUNCA puede oscurecer => las sombras que el march de
    // oclusion sí calcula eran invisibles. La cobertura es la AUTORIDAD por muestra: donde vale 1
    // manda nuestro campo (con su sombra), donde vale 0 manda la luz de vanilla. (⌒‿⌒)
    return vec4(vec3(t.rgb) / 255.0, float(t.a) / 255.0);
}

/**
 * [DELTA] (2026-11-16, tarde) **LA CELDA ES TONO + MAGNITUD**, no color premultiplicado.
 *
 * <p>`rgb` = el TONO de la luz normalizado (el canal mas fuerte a 255) y `a` = la magnitud sobre
 * `LADDER_COLA_MAX`. El por que esta en `orgTono` del kernel: premultiplicado, una antorcha a 300 bloques
 * aporta 1/255 y su naranja se colapsa a un nivel por canal; con el tono aparte, el color tiene 8 bits
 * enteros a cualquier distancia. (⌒‿⌒)</p>
 *
 * <p>El TONO se interpola NORMALIZADO por el peso (asi en el borde de la rejilla se conserva el color y
 * lo que se desvanece es la magnitud); la MAGNITUD se interpola SIN normalizar, a proposito, para que el
 * borde de la ventana se apague en vez de acabar en una pared de luz.
 *
 * <p>[DELTA] (2026-11-19, T4-a) **EL PESO DEL TONO ES LA MAGNITUD: UNA CELDA VACIA NO TIENE COLOR, Y
 * CONTARLA ES LAVARLO.** El kernel escribe `orgTono` = BLANCO `(1,1,1)` cuando la celda no tiene ninguna
 * fuente (o su aporte es menor de 1e-6), porque el blanco es el neutro que no debe tinir nada. Pero esa
 * celda blanca SI entraba en el promedio del muestreo bilineal con el mismo peso que una celda naranja, y
 * entonces el color se iba al blanco justo donde el campo lejano importa: alrededor de una fuente aislada
 * (1 celda encendida de 4 => 3 blancas) y en el borde de la ventana. Con una antorcha `(1,0.62,0.12)` y 3
 * vecinas vacias el tono interpolado sale `(1,0.905,0.78)` -croma 0,18- en vez de `(1,0.62,0.12)`
 * -croma 0,75 despues de `orgTinte`: **4,2x menos color**. Es el "a la lejania se pierde el color" del
 * reporte. La interpolacion tiene que ponderar por lo que la celda APORTA (`w * magnitud`), que ademas es
 * la mezcla correcta entre dos fuentes: manda la que mas ilumina el punto. (x_x)</p>
 */
/**
 * [DELTA] LUMINA 2.0 (2026-11-19, T9) **LOS BLOQUES POR CELDA, EN UN SOLO SITIO DE ESTE FICHERO.**
 *
 * <p>Es el ESPEJO de `field_ladder.csh:PASE_LADO` y de `OrganelliumField.LADDER_PASE`; las tres copias
 * tienen que decir el mismo numero (con dos desalineadas la rejilla se coloca 448 bloques fuera y la
 * cola se apaga sin un error, medido en T8). Aqui estaba escrito DOS veces (muestreo y direccion), que
 * es la mitad del camino a que se desincronicen: ahora es una constante y la usan las tres funciones.
 * La puerta `PaseUnicoTest` comprueba que vale lo que dice Java. (o_-)</p>
 *
 * <p>[DELTA] S2 (2026-11-20): vale **4** (era 8). La anisotropia del 43 % de la escena `charco-lago`
 * era resolucion: con celdas de 8 un lago de 9x9 cae a caballo entre DOS celdas. El alcance pasa de
 * +-256 a +-128 bloques. (⌒‿⌒)</p>
 */
const int ORG_LADDER_LADO = 4;

vec4 orgLadderSample(vec3 local) {
    // ESPEJO de `field_ladder.csh` (`PASE_LADO`). Si los dos lados no dicen lo mismo, la cola se lee
    // corrida la mitad de una celda y el sintoma es "la luz esta desplazada".
    const int lado = ORG_LADDER_LADO;
    // [DELTA] (2026-11-16) SIN Y: la cola es un campo 2D sobre XZ (una celda en Y). Antes habia 8 celdas
    // en Y, o sea una BANDA de 128 bloques que ademas seguia al jugador: fuera de ella la cola
    // desaparecia. Eso era "la luz aparece solo si me levanto mucho en el aire". (x_x)
    const float off = float((LADDER_GRID / 2) * lado - 64);
    vec2 q = vec2(local.x + off, local.z + off) / float(lado);
    ivec2 c0 = ivec2(floor(q));
    vec2 f = q - vec2(c0);
    vec3 tono = vec3(0.0);
    float mag = 0.0;
    float peso = 0.0;
    for (int dz = 0; dz <= 1; dz++) {
        for (int dx = 0; dx <= 1; dx++) {
            ivec2 c = c0 + ivec2(dx, dz);
            if (c.x < 0 || c.x >= LADDER_GRID || c.y < 0 || c.y >= LADDER_GRID) {
                continue;                       // fuera de la rejilla: sin dato
            }
            float w = (dx == 0 ? 1.0 - f.x : f.x) * (dz == 0 ? 1.0 - f.y : f.y);
            if (w <= 0.0) {
                continue;
            }
            // [DELTA] (2026-11-14) EL INDICE ES `x + GRID*y + GRID*GRID_Y*z`, EL MISMO QUE EL
            // KERNEL. Con otra permutacion el muestreo lee OTRA celda (paso el 2026-11-14: la
            // escalera parecia vacia aunque el kernel escribiera bien).
            int slot = LADDER_CELL_INDEX(ivec3(c.x, 0, c.y));
            int idx = LADDER_BASE + slot;
            uvec4 t = texelFetch(Sampler6, ivec2(idx % FIELD_ATLAS_W, idx / FIELD_ATLAS_W), 0);
            // [DELTA] (2026-11-19, T4-a) EL PESO DEL TONO ES LA MAGNITUD (ver la cabecera).
            float mi = float(t.a) / 255.0;
            tono += (w * mi) * (vec3(t.rgb) / 255.0);
            mag += w * mi;
            peso += w * mi;
        }
    }
    if (peso <= 1e-6) {
        return vec4(1.0, 1.0, 1.0, mag);         // sin aporte: tono NEUTRO (no tiñe nada)
    }
    return vec4(tono / peso, mag);
}

/**
 * [DELTA] (2026-11-16) **LA COLA LEJANA**: la luz que no existe en ningun otro sitio.
 *
 * <p>Devuelve `(tono, magnitud)`. El TONO es lo que mantiene el color de la luz a la distancia: se
 * aplica tambien a la luz de bloque de vanilla (que es blanca), asi que un pueblo iluminado se ve naranja
 * a 300 bloques y no gris. La MAGNITUD es el aporte que se SUMA (acotado por `LADDER_COLA_MAX`). (o_-)</p>
 *
 * <p>Ya no es "la luz lejana" completa: es la parte de la ley que pasa de `nivel` bloques (ver
 * `PaseLuz`). Lo de dentro del circulo lo entrega el lightmap de vanilla en el vertice y, cerca del
 * jugador, la caja horneada (1 muestra por bloque). (o_-)</p>
 */
vec4 orgColaLuz(vec3 blockWorld) {
    if (u_OrgField.w <= 0.0) {
        return vec4(1.0, 1.0, 1.0, 0.0);
    }
    return orgLadderSample(blockWorld - u_OrgField.xyz);
}

/**
 * [DELTA] LUMINA 2.0 (2026-11-19, T7) **LA DIRECCION DE LA LUZ LEJANA (el vector de irradiancia).**
 *
 * <p>El kernel escribe, en la fila de direcciones del atlas, el vector unitario que va de la CELDA a la
 * fuente que mas la ilumina (la misma que vota el tono). Se muestrea con `texelFetch` de la celda MAS
 * CERCANA: es una cantidad POR CELDA (16 bloques), interpolarla sugeriria una precision que no existe.
 * Devuelve `(0,1,0)` cuando la celda no tiene dato, que es el neutro (luz de arriba) y ademas deja el
 * termino en ~0 porque la magnitud sera 0.</p>
 */
vec3 orgLadderDir(vec3 local) {
    const int lado = ORG_LADDER_LADO;         // ESPEJO de `PASE_LADO` (T8)
    const float off = float((LADDER_GRID / 2) * lado - 64);
    vec2 q = vec2(local.x + off, local.z + off) / float(lado);
    ivec2 c0 = ivec2(floor(q));
    vec2 f = q - vec2(c0);
    // [DELTA] LUMINA 2.0 (2026-11-19, T8-bis) **LA DIRECCION SE INTERPOLA, NO SE TOMA DEL VECINO.**
    //
    // Con `texelFetch` de la celda mas cercana el `N.L` era CONSTANTE dentro de cada celda => una cara
    // de 8x8 bloques por celda en TODO el terreno lejano (facetas), y con la ganancia de T8 se notan
    // mas. Se promedian los CUATRO vectores con peso bilineal y se renormaliza: el promedio de vectores
    // es lo correcto para un lobulo (y si dos fuentes se cancelan, el vector se acorta y el `N.L` se
    // apaga, que es lo fisico). Cuatro lecturas en vez de una: la celda mide 8 bloques y el vertex del
    // terreno ya paga ocho. (⌒‿⌒)
    vec3 acc = vec3(0.0);
    float wsum = 0.0;
    for (int dz = 0; dz <= 1; dz++) {
        for (int dx = 0; dx <= 1; dx++) {
            ivec2 c = c0 + ivec2(dx, dz);
            if (c.x < 0 || c.x >= LADDER_GRID || c.y < 0 || c.y >= LADDER_GRID) {
                continue;
            }
            float w = (dx == 0 ? 1.0 - f.x : f.x) * (dz == 0 ? 1.0 - f.y : f.y);
            if (w <= 0.0) {
                continue;
            }
            int idx = LADDER_DIR_BASE + LADDER_CELL_INDEX(ivec3(c.x, 0, c.y));
            uvec4 t = texelFetch(Sampler6, ivec2(idx % FIELD_ATLAS_W, idx / FIELD_ATLAS_W), 0);
            if (t.a == 0u) {
                continue;                     // celda sin dato: no vota (no es "direccion cero")
            }
            acc += w * (vec3(t.rgb) / 255.0 * 2.0 - 1.0);
            wsum += w;
        }
    }
    if (wsum <= 0.0) {
        return vec3(0.0, 1.0, 0.0);
    }
    vec3 d = acc / wsum;
    float l2 = dot(d, d);
    return (l2 > 1.0e-6) ? d * inversesqrt(l2) : vec3(0.0, 1.0, 0.0);
}

/**
 * [DELTA] LUMINA 2.0 (2026-11-19, T9) **¿TIENE DATO DE DIRECCION ESA CELDA? (solo el instrumento).**
 *
 * <p>`orgLadderDir` devuelve `(0,1,0)` tanto si la celda no tiene dato como si la direccion real es
 * hacia arriba, asi que no sirve para diagnosticar. Esta pregunta la respuesta cruda: el alfa del texel
 * de direccion lo escribe el kernel SIEMPRE (255), y vale 0 solo cuando el kernel no llego a esa celda
 * (o la fila de direcciones no esta donde el muestreo la busca). (o_-)</p>
 */
bool orgLadderDirDato(vec3 local) {
    const int lado = ORG_LADDER_LADO;
    const float off = float((LADDER_GRID / 2) * lado - 64);
    ivec2 c = ivec2(floor(vec2(local.x + off, local.z + off) / float(lado)));
    if (c.x < 0 || c.x >= LADDER_GRID || c.y < 0 || c.y >= LADDER_GRID) {
        return false;
    }
    int idx = LADDER_DIR_BASE + LADDER_CELL_INDEX(ivec3(c.x, 0, c.y));
    return texelFetch(Sampler6, ivec2(idx % FIELD_ATLAS_W, idx / FIELD_ATLAS_W), 0).a != 0u;
}

/** La direccion de la cola, en las mismas coordenadas que `orgColaLuz`. (o_-) */
vec3 orgColaDir(vec3 blockWorld) {
    if (u_OrgField.w <= 0.0) {
        return vec3(0.0, 1.0, 0.0);
    }
    return orgLadderDir(blockWorld - u_OrgField.xyz);
}

/** El aporte ADITIVO de la cola, ya con su color: `tono * magnitud * tope`. (o_-) */
vec3 orgColaRgb(vec4 colaLuz) {
    return colaLuz.rgb * (colaLuz.a * LADDER_COLA_MAX);
}

/**
 * **EL CAMPO DE LA CAJA = EL NUCLEO**, y nada mas.
 *   rgb = la luz del campo (0 fuera de la caja)
 *   a   = COBERTURA * fade: 1 donde un emisor manda aqui (nuestro campo es la autoridad y su sombra
 *         es la verdad), 0 donde no hay emisor que alcance (manda la luz de vanilla). El fade del
 *         borde (8 bloques) se multiplica para que el cambio de autoridad en el borde de la caja sea
 *         continuo.
 *
 * <p>[DELTA] (2026-11-16) **FUERA DE LA CAJA YA NO DEVUELVE LA REJILLA GRUESA COMO SUSTITUTA.** Ese era
 * el bug de fondo del dia: al reemplazar el termino de bloque de vanilla por una rejilla de 16 bloques se
 * tiraba a la basura el charco nitido de 15 bloques que vanilla ya tiene horneado en el vertice. De ahi
 * "la luz se corta a muy poca distancia" y los mobs como agujeros oscuros. Ahora fuera de la caja manda
 * el lightmap de vanilla (que es exacto a 1 bloque y NO se degrada con la distancia) y la rejilla entra
 * SOLO como {@link #orgColaLuz} (lo que no existe en ningun otro sitio), sumandose. (x_x)</p>
 */
vec4 orgFieldMaskCaja(vec3 blockWorld);

/**
 * [DELTA] (2026-11-14) EL CAMINO DE LA GEOMETRIA: la caja. Es el del TERRENO.
 *
 * <p>[DELTA] (2026-11-16) Ahora es EXACTAMENTE la caja: la cola lejana se pide aparte con
 * {@code orgColaLuz} y se SUMA. El nombre se mantiene para no romper los dos shaders de terreno, pero
 * ya no hay dos contratos distintos: la niebla y el terreno leen la misma caja, y la diferencia es que el
 * terreno ademas suma la cola. (o_-)</p>
 */
vec4 orgFieldMaskTerreno(vec3 blockWorld) {
    return orgFieldMaskCaja(blockWorld);
}

/**
 * [DELTA] (2026-11-14) EL CAMINO SIN PROFUNDIDAD: **SOLO LA CAJA** (la niebla, el debug y las entidades).
 *
 * <p><b>POR QUE LA NIEBLA NO SUMA LA COLA</b> (medido el 2026-11-14): la niebla es un efecto de PANTALLA
 * y sus rayos cruzan medio mundo; con la luz lejana metida ahi, una lava a 110 bloques teñia el CIELO
 * entero de naranja a medianoche (el A/B dio **84 % de los pixeles** cambiados). La niebla se queda con el
 * nucleo (el aire que rodea al jugador) y la cola habla SOLO en la geometria. (o_-)</p>
 */
vec4 orgFieldMaskCerca(vec3 blockWorld) {
    return orgFieldMaskCaja(blockWorld);
}

/** El camino viejo de una sola llamada (lo usan la niebla y el debug): solo la caja. (o_-) */
vec4 orgFieldMask(vec3 blockWorld) {
    return orgFieldMaskCerca(blockWorld);
}

/**
 * [DELTA] LUMINA 2.0 P5 (2026-11-18) **EL CAMPO Y SU GRADIENTE EN LA MISMA PASADA, Y LA FRACCION
 * CONTINUA.**
 *
 * <p><b>QUE CAMBIA RESPECTO DE AYER</b>: la fraccion dentro de la celda era `l - s0 * STEP`, que con
 * `FIELD_SAMPLE_STEP == 1` es SIEMPRE 0 => de los 8 vecinos, 7 pesaban 0 y el campo se leia NEAREST:
 * cada bloque era un escalon. Eso no era solo estetico: (a) el charco y el borde de la sombra salian
 * escalonados aunque la penumbra del cono (P3) ya tuviera 5 niveles, y (b) un GRADIENTE de un campo
 * escalonado no tiene direccion, asi que el `N.L` de las entidades (P5) no se podia calcular. Con
 * `fract(rel)` los 8 taps son los de la interpolacion trilineal de verdad.</p>
 *
 * <p><b>EL GRADIENTE ES EXACTO, NO UNA DIFERENCIA FINITA</b>: la derivada de la interpolacion
 * trilineal sale de los MISMOS 8 texeles que ya se leen -el peso de un corner para `d/dx` es
 * `(dx==1 ? +1 : -1) * wy * wz`-, asi que la direccion no cuesta ni un fetch. Es lo que necesita P5:
 * `N.L` contra el emisor dominante sin saber donde esta el emisor.</p>
 *
 * <p><b>OJO</b>: el `continue` por peso cero SIGUE valiendo para la LUZ (no leer 7 texeles), pero la
 * DERIVADA necesita los 8 (en un vertice exactamente en la muestra, la derivada derecha es la de los
 * corners con `dx == 1`). Ahora se leen los 8 siempre y se omite solo la suma nula. Coste: 8 fetches
 * por vertice en vez de 1; es el precio de que el campo sea continuo y tiene su propia medida (fps en
 * el A/B de P5). (o_O)</p>
 */
vec4 orgCampoGrad(vec3 blockWorld, out vec3 grad, bool conGradiente) {
    grad = vec3(0.0);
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
    // [DELTA] (2026-11-16) FUERA DE LA CAJA: CERO. La luz de ahi la pone el lightmap de vanilla (exacto a
    // 1 bloque y sin degradacion por distancia) mas la cola (`orgColaLejana`), que suma el shader.
    // Devolver aqui la rejilla gruesa era SUSTITUIR a vanilla: el charco nitido de 15 bloques se perdia.
    if (rel.x < 0.0 || rel.y < 0.0 || rel.z < 0.0
            || rel.x >= ext.x || rel.y >= ext.y || rel.z >= ext.z) {
        return vec4(0.0);
    }
    // Fade del borde: 8 bloques. Es lo que hace que la transicion campo -> vanilla sea continua.
    float edge = min(min(min(rel.x, ext.x - rel.x), min(rel.y, ext.y - rel.y)),
                      min(rel.z, ext.z - rel.z));
    float fade = clamp(edge / 8.0, 0.0, 1.0);

    // [DELTA] LUMINA 2.0 P5-bis (2026-11-18): **LAS MUESTRAS ESTAN EN EL CENTRO DEL BLOQUE.**
    //
    // Sin este medio bloque, la interpolacion trilineal NO INTERPOLA NADA en el terreno: los vertices
    // del terreno caen en posiciones ENTERAS (las esquinas de los bloques) y `fract(rel)` vale 0, asi
    // que el vertice lee UN texel y el campo sigue siendo NEAREST. Medido en el A/B de P5: el terreno
    // no se movio (-0,5 % en las regiones sin entidades) porque `fr` era exactamente 0.
    //
    // Corrigiendo el origen de la rejilla (la muestra describe el bloque, o sea su CENTRO) el vertice
    // de una esquina cae entre las 4 muestras de alrededor con fraccion 0,5 y ahi si interpola: el
    // borde del charco y el escalon de la penumbra pasan de 1 bloque a una rampa.
    //
    // LIMITE CONOCIDO (medido): donde el BRICK manda (P2, 62,5 % de la superficie) el vertice lee UN
    // texel del brick => ahi sigue siendo nearest. Para que el suavizado llegue a todo, el brick tiene
    // que interpolarse DENTRO de si mismo (8 taps de su propio tile, con el borde 7->0 que es otro
    // brick): esta anotado y no hecho.
    vec3 relMuestra = rel - vec3(0.5);
    ivec3 l = ivec3(floor(relMuestra + (1.0 / 4096.0)));  // el bloque DENTRO de la caja
    // [DELTA] (2026-11-14) EL PASO ENTRE MUESTRAS ES `FIELD_SAMPLE_STEP` BLOQUES (1 con lattice 16,
    // 2 con lattice 8). El indice de la muestra y la fraccion dentro de la celda salen de el.
    ivec3 s0 = l / FIELD_SAMPLE_STEP;              // indice de la muestra
    // [DELTA] LUMINA 2.0 P5 (2026-11-18): **LA FRACCION CONTINUA.** Era
    // `vec3(l - s0 * FIELD_SAMPLE_STEP) / STEP`, que con STEP = 1 es exactamente 0 => 7 de los 8
    // pesos valian 0 y el campo se leia NEAREST (escalones de un bloque). `rel - l` es `fract(rel)`
    // (la `l` ya salio de un floor) y con STEP = 2 sigue dando la fraccion dentro de la celda.
    vec3 fr = clamp((relMuestra - vec3(s0 * FIELD_SAMPLE_STEP)) / float(FIELD_SAMPLE_STEP), 0.0, 1.0);
    // La seccion de MUNDO de la caja (exacta: la CPU la pasa en secciones, no en bloques).
    ivec3 originSec = ivec3(u_OrgFieldSec.xyz);
    vec3 light = vec3(0.0);
    float cobertura = 0.0;
    // Los acumuladores del GRADIENTE (la derivada de la interpolacion, ver la cabecera).
    vec3 sumaGrad = vec3(0.0);
    float wx0 = 1.0 - fr.x;
    float wy0 = 1.0 - fr.y;
    float wz0 = 1.0 - fr.z;
    for (int dz = 0; dz <= 1; dz++) {
        for (int dy = 0; dy <= 1; dy++) {
            for (int dx = 0; dx <= 1; dx++) {
                float wx = (dx == 0) ? wx0 : fr.x;
                float wy = (dy == 0) ? wy0 : fr.y;
                float wz = (dz == 0) ? wz0 : fr.z;
                float w = wx * wy * wz;
                // [DELTA] LUMINA 2.0 P5-bis (2026-11-18): **EL TERRENO VUELVE A LEER 1 TEXEL.**
                //
                // El gradiente obliga a leer los 8 corners (la derivada derecha vive en los de peso
                // cero), pero SOLO LAS ENTIDADES lo usan. `conGradiente` es un LITERAL en cada sitio
                // de llamada (`false` en el terreno y la niebla, `true` en `orgDireccionEmisor`), asi
                // que el compilador lo pliega y el terreno se salta los corners de peso nulo como
                // antes: con `fr ~ 0` (los vertices del terreno caen en posiciones enteras) eso es 1
                // fetch de 8. Medido: el terreno queda IDENTICO (el A/B de P5 dio -0,5 % en las
                // regiones sin entidades).
                if (!conGradiente && w <= 0.0) {
                    continue;
                }
                // La muestra vecina puede caer en OTRA seccion (y con el anillo, en otro tile del
                // atlas) => su seccion de mundo se recalcula aqui, no se hereda.
                // [DELTA] LUMINA 2.0 P5-bis (2026-11-18): EL CORNER SE QUEDA DENTRO DE LA CAJA.
                //
                // Con la rejilla centrada (medio bloque) un vertice de la PRIMERA esquina de la caja da
                // `l = -1` y uno de la ultima da `l = ultimo`, y el corner +1 se sale. Sin este clamp
                // se leeria la seccion VECINA DEL ANILLO -que en el atlas es OTRA seccion del mundo-:
                // luz ajena en el borde de la caja. Con el clamp, el borde EXTIENDE su propia muestra
                // (el valor se mantiene) y el `fade` de 8 bloques lo entrega a vanilla de todos modos.
                ivec3 tope = ivec3(ORG_BOX_X, ORG_BOX_Y, ORG_BOX_Z) * FIELD_LATTICE - 1;
                ivec3 smp = clamp(s0 + ivec3(dx, dy, dz), ivec3(0), tope);
                ivec3 boxSec = smp >> FIELD_LATTICE_LOG;   // la seccion dentro de la caja (0..BOX-1)
                ivec3 ls = smp & FIELD_LATTICE_MASK;
                vec4 m = fieldSample(originSec + boxSec, ls);
                if (w > 0.0) {
                    light += w * m.rgb;
                    // [DELTA] (2026-11-17, noche 3) LA COBERTURA, con el MISMO peso que la luz: es lo
                    // que convierte la caja en AUTORIDAD en vez de un aporte que se suma. Sin ella el
                    // `max` tapaba la sombra que el march de oclusion ya calculaba. (x_x)
                    cobertura += w * m.a;
                }
                // [DELTA] LUMINA 2.0 P5 (2026-11-18): LA DERIVADA. El peso de este corner en `d/dx` es
                // `(dx == 1 ? +1 : -1) * wy * wz`; idem en Y y Z. Se calcula SIEMPRE que se pida (con
                // `w == 0` tambien: en un vertice justo en la muestra, la derivada derecha vive en esos
                // corners). (o_-)
                if (conGradiente) {
                    float lum = dot(m.rgb, LADDER_LUM);
                    sumaGrad.x += ((dx == 0) ? -1.0 : 1.0) * wy * wz * lum;
                    sumaGrad.y += ((dy == 0) ? -1.0 : 1.0) * wx * wz * lum;
                    sumaGrad.z += ((dz == 0) ? -1.0 : 1.0) * wx * wy * lum;
                }
            }
        }
    }
    // [DELTA] (2026-11-16) AQUI ESTABA `max(caja, orgLadder(rel))` y ya no: la cola NO es "el suelo de la
    // luz" que tapa lo que la caja no llega. Ahora son dos piezas de la misma ley (nucleo + cola) y cada
    // una la aplica quien la tiene: la caja aqui, la cola en el shader que la suma. Mezclarlas en esta
    // funcion era lo que obligaba a que la cola fuera "casi la luz entera" para tapar huecos, y de ahi el
    // cubo y el velo. (⌒‿⌒)
    // [DELTA] (2026-11-14) EL ALFA ES `fade`: es la autoridad de NUESTRA caja contra el lightmap de
    // vanilla dentro del borde. (Era 1.0 por error y rompia la composicion en TODO el interior.)
    // [DELTA] (2026-11-17, noche 3) Y DESDE HOY ES `cobertura * fade`, no solo `fade`: la cobertura
    // por muestra dice donde manda nuestro campo, y el fade del borde dice como se entrega esa
    // autoridad a vanilla al llegar al limite de la caja. (⌒‿⌒)
    // [DELTA] LUMINA 2.0 P5 (2026-11-18): el gradiente se ESCALA por el fade para que en el borde de
    // la caja la direccion se apague a la vez que la autoridad (si no, un mob en el limite recibiria
    // un `N.L` de un campo que ya casi no manda).
    grad = sumaGrad * fade;
    return vec4(light, clamp(cobertura, 0.0, 1.0) * fade);
}

/** El cuerpo de siempre: la caja, sin pedir el gradiente. (o_-) */
vec4 orgFieldMaskCaja(vec3 blockWorld) {
    vec3 ignorado;
    // LITERAL `false`: el terreno y la niebla NO usan el gradiente => no pagan sus 8 texeles.
    return orgCampoGrad(blockWorld, ignorado, false);
}

/**
 * [DELTA] LUMINA 2.0 P5 (2026-11-18): **LA DIRECCION DEL EMISOR DOMINANTE, SIN SABER DONDE ESTA.**
 *
 * <p>El campo es la irradiancia; su GRADIENTE apunta hacia donde la luz viene (la irradiancia sube
 * al acercarse a la fuente). Es exacto para la interpolacion trilineal y no cuesta ni un fetch: sale
 * de los 8 texeles que ya se leen. Devuelve el vector unitario en el MISMO espacio que la posicion
 * que se le pasa (relativa a la camara = mundo sin rotar, que es el espacio del atributo `Normal` de
 * los modelos). Devuelve (0,0,0) cuando no hay direccion fiable: fuera de la caja, sin autoridad, o
 * en el pico del charco (gradiente nulo) - ahi manda el ambiente y el llamante no toca nada.</p>
 */
vec3 orgDireccionEmisor(vec3 camRelBlock) {
    vec3 g = vec3(0.0);
    vec4 c = orgCampoGrad(camRelBlock, g, true);
    if (c.a <= 0.02) {
        return vec3(0.0);
    }
    float len2 = dot(g, g);
    if (len2 < 1.0e-12) {
        return vec3(0.0);
    }
    return g * inversesqrt(len2);
}

/**
 * [DELTA] LUMINA 2.0 P5 (2026-11-18): EL DIFUSO POR CARA CONTRA EL EMISOR DOMINANTE (G7).
 *
 * <p>Antes la entidad recibia el campo PLANO: la cara que mira a la antorcha y la que le da la
 * espalda tenian el mismo brillo, y por eso un mob parecia de plastico. Ahora la cara que NO ve la
 * fuente se queda al 10 % de nuestro aporte y la que la ve al 100 %. Solo se aplica a NUESTRO termino
 * (`orgPropio`): el del cielo y el de la luz de bloque de vanilla no se tocan, porque su sombreado ya
 * lo hace vanilla (y multiplicarlo dos veces fue el bug de "las entidades estan bugeadas de luz").</p>
 *
 * <p>DEVUELVE 1.0 (inerte) cuando no hay direccion fiable o el modelo no trae normal: el kill-switch
 * es la geometria, no un flag - si el `Normal` no llega, esto no hace NADA y el shader queda como
 * ayer.</p>
 */
float orgDifusoEntidad(vec3 camRelBlock, vec3 normal) {
    float n2 = dot(normal, normal);
    if (n2 < 1.0e-8) {
        return 1.0;                       // modelo sin normal: inerte
    }
    vec3 dir = orgDireccionEmisor(camRelBlock);
    if (dot(dir, dir) < 0.5) {
        return 1.0;                       // sin direccion (fuera de la caja / charco plano): inerte
    }
    float ndl = dot(normal * inversesqrt(n2), dir);
    // 0,55 de ambiente + 0,45 direccional: la cara opuesta queda al 10 % y la que mira a la fuente
    // al 100 % (no se SUMA nada: esto solo puede reducir, nunca superar a la fuente -> G8 intacta).
    return clamp(0.55 + 0.45 * ndl, 0.0, 1.0);
}

/**
 * [DELTA] P0 (2026-10-20): RECORTA LA LUZ AL PRESUPUESTO CONSERVANDO EL HUE.
 *
 * <p>[DELTA] (2026-11-17, noche 8) <b>YA NO SE USA EN LA COMPOSICION</b>: `orgPropio` la llamaba con
 * `room = 1 - cielo` y eso era el "el charco se ve apagado" (medido: 0,721 contra 0,976 de vanilla en
 * el centro). Vanilla no recorta el bloque para que "quepa" antes del cielo: suma los dos y satura al
 * final (`clampColor`). Se conserva porque es la unica forma probada de recortar SIN correr el hue, y
 * puede volver si algun dia se quiere un modo "sin saturacion". (o_-)</p>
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

/**
 * [DELTA] (2026-11-17, noche 4) **LA GANANCIA DEL TERMINO DE BLOQUE DE VANILLA: 2,0.**
 *
 * <p>MEDIDO en el arnes con un perfil RADIAL alrededor de una antorcha (ON - OFF, luma): nuestro charco
 * estaba **0,109 mas oscuro** que vanilla a 5 bloques y 0,027 a 1 bloque, y en cambio las dos cosas
 * parecian iguales a 2-3 bloques. Dos errores del mismo signo se tapaban en el centro (donde los dos
 * saturan) y se sumaban en el borde.</p>
 *
 * <p>LA FUENTE (vanilla, `build/_extract/.../LightTexture.java`):
 * <pre>
 *   // tick(): un paseo aleatorio de media CERO
 *   blockLightRedFlicker += (random()-random())*random()*random()*0.1;   blockLightRedFlicker *= 0.9;
 *   ...
 *   float f7 = this.blockLightRedFlicker + 1.5F;          // 1,5 +- 0,03
 *   float f9 = getBrightness(dimensionType, nivel) * f7;  // getBrightness ya es notGamma(nivel/15)
 *   ...
 *   clampColor(vector3f1);
 * </pre>
 * O sea: vanilla **multiplica la tabla por 1,5** (y satura a 1). El `blockLightRedFlicker` es un paseo
 * aleatorio de MEDIA CERO (se retroalimenta con 0,9), asi que la ganancia estable es 1,5 y no 2,0: un
 * primer intento con 2,0 dejaba el charco un tercio mas brillante que vanilla. Nuestro horneado escribe
 * la tabla PURA (`notGamma(nivel/15)`, que es lo correcto: el parpadeo de la antorcha no entra en el
 * byte), asi que la ganancia va en la COMPOSICION, que es donde se declara la misma unidad que el
 * lightmap. Sin ella, la composicion por cobertura sustituia la luz de vanilla por una 1,5x mas oscura:
 * eso era el "solo hemos empeorado la calidad". (x_x)</p>
 *
 * <p>La ganancia NO se aplica al canal de cielo (no lo toca nadie) ni a la cola (`orgColaRgb`, que trae
 * su propio tope `LADDER_COLA_MAX` calibrado en estas mismas unidades).</p>
 */
const float ORG_GANANCIA = 1.5;

/**
 * Nuestro aporte de bloque **EN LAS UNIDADES DEL TEXEL DE VANILLA**: curva x ganancia x acabado.
 *
 * <p>[DELTA] LUMINA 2.0 (2026-11-18) **AQUI FALTABA EL ACABADO, Y COSTABA UN FACTOR 3.** Esto devolvia
 * `min(nucleo*1.5, 1)`, o sea la tabla PURA, mientras que lo que se ve en pantalla es la tabla **con los
 * dos pasos a gris y la opcion de brillo** (`orgAcabadoBrillo`, `LightTexture:151-155`). Vanilla no
 * entrega la tabla: entrega la tabla acabada. MEDIDO en la escena `sala` (GI apagada, antorcha de nivel
 * 14): a 10 bloques vanilla 0,408 contra nuestros 0,139, y en el borde de la luz 6x de diferencia, que es
 * el charco que "muere a 4-5 bloques".</p>
 *
 * <p><b>Y SE LE RESTA EL SUELO</b>: el suelo de gris (0,1371 con el brillo por defecto) YA viene en el
 * termino de cielo del lightmap, que viaja aparte. Sin la resta, el suelo se contaria dos veces y una
 * sombra no seria negra: la sala entera subiria un escalon de ambiente que vanilla no tiene.</p>
 */
vec3 orgPropio(vec3 nucleo) {
    // [DELTA] LUMINA 2.0 (2026-11-19, T5) **EL ESCALAR DE ENERGIA: AQUI, NO EN EL COLOR.**
    //
    // EL DEFECTO (reporte del General, 19-11): "las antorchas son casi verdosas, no anaranjadas".
    // La compensacion de luminancia vivia en el COLOR EMPAQUETADO (`PaseLuz.tonoCompensado255`), que
    // divide el color por su luma para devolverle la energia de vanilla. En FLOTANTE eso es un escalar
    // y no toca el tono, pero el color viaja en 8 BITS: la antorcha (255,158,31) compensada pide
    // (384,238,46) y el recorte por canal deja (255,238,46) => el verde sube del 62 % al 93 % del rojo
    // y la luz sale AMARILLA (matiz 31 grados -> 55). Medido en el log del cliente: `torch ->
    // rgb=(1.0, 0.619, 0.1197)` y lo que llegaba al shader era `(1.0, 0.93, 0.18)`. Ningun grado de
    // libertad del color puede subir su energia Y conservar sus proporciones dentro de un byte.
    //
    // LA FORMA CORRECTA: el color del emisor viaja PURO (es la cromaticidad de su textura, el 100 % del
    // color de la fuente) y la energia se devuelve con un ESCALAR en la composicion, donde hay rango de
    // sobra: `k = max(canal) / luma` es exactamente `1/luma(color)` (el `i` de la muestra se cancela) y
    // multiplica los TRES canales por lo mismo, asi que el tono no se mueve. El tope 2,0 es el mismo
    // suelo de 0,5 de `PaseLuz.compensa`: una fuente casi monocromatica no se amplifica sin freno.
    //
    // Y NO se duplica con `ORG_GANANCIA`: aquella es el 1,5 de vanilla (`blockLightRedFlicker + 1.5`),
    // un factor del LIGHTMAP que va despues; esta es la energia que el color se llevaba por delante.
    float lum = dot(max(nucleo, vec3(0.0)), LADDER_LUM);
    float mx = max(nucleo.r, max(nucleo.g, nucleo.b));
    float k = (lum > 1e-5) ? clamp(mx / lum, 1.0, 2.0) : 1.0;
    vec3 c = min(max(nucleo, vec3(0.0)) * (k * ORG_GANANCIA), vec3(1.0));
    return max(orgAcabadoBrillo(c) - vec3(ORG_LEY_SUELO), vec3(0.0));
}

// [DELTA] LUMINA 2.0 P1 (2026-11-18): AQUI VIVIA orgRampaAutoridad (luma/(luma + 0,02)) Y SE
// FUE. Medía cuanta SENAL hay, que era el arreglo correcto para los emisores de nivel bajo, pero
// tenia el defecto del max: en el muro la luma es 0, la autoridad caia a 0 y volvia a mandar
// vanilla => LA SOMBRA DESAPARECIA otra vez. La autoridad de LUMINA 2.0 es una rampa sobre el NIVEL
// (smoothstep(0, 0,10, fld.a) en 	errain.vsh), que vale 0 solo cuando no hay emisor que alcance:
// el muro conserva el nivel (se marca antes del march de oclusion) y por lo tanto conserva la
// autoridad, que es justo lo que hace visible la sombra. Ver AutoridadContinuaTest. (x_x)


/**
 * [DELTA] (2026-11-17) **PLENA LUZ: LA GUI, EL ITEM EN LA MANO Y TODO LO FULL-BRIGHT NO LLEVAN CAMPO.**
 *
 * <p>El lightmap de vanilla vale (1,1,1) EXACTO ahi (255/255, <code>LightTexture.FULL_BRIGHT</code>),
 * asi que la comparacion no necesita umbral que calibrar. En la GUI el termino de bloque es cero y el
 * campo solo metia su color encima: los objetos del inventario salian anaranjados y brillosos, y el
 * sintoma crecia al acercarse a una luz (era la cola y la caja leidas en la posicion de la camara). (o_-)</p>
 */
bool orgPlenaLuz(vec3 full, vec3 sky) {
    return min(full.r, min(full.g, full.b)) >= 1.0 && min(sky.r, min(sky.g, sky.b)) >= 1.0;
}
