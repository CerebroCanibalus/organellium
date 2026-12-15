#include "organellium_layout.glsl"
#ifndef ORG_ATLAS_GLSL
#define ORG_ATLAS_GLSL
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

// [DELTA] S4 (2026-11-20): DERIVADO, no literal. Era `256u` (la caja 8x4x8) y con 16x4x16 son 1.024;
// un literal aqui y el kernel escribiendo fuera de rango en silencio es peor que fallar. El Java tiene
// la puerta (`ensurePipeline` compara `SLOTS` con el numero del include) y el test de texto la
// mantiene. (x_x)
//
// OJO: va DESPUES de `BOX_X/Y/Z` (mas abajo en este fichero). En GLSL una constante no puede usar un
// identificador que aun no existe, y el error es `'BOX_X' : undeclared identifier` (medido).
/**
 * [DELTA] S4 (2026-11-20) **TILES POR FILA DEL ATLAS DE SOMBRA: ceil(sqrt(SLOTS)) = 32.**
 *
 * <p>El atlas de sombra tiene UN tile por seccion del anillo (es de 1 byte por bloque, no por muestra),
 * asi que su rejilla tiene que cubrir las mismas secciones que el campo. Con 256 eran 16x16; con 1.024
 * son 32x32. OJO: el lado del atlas es `TILES * TILE`, o sea que subir el lattice con 32 tiles es mucho
 * mas caro (lattice 4 daria 16.384 px de lado = 1 GB) => el lattice por defecto es 1 (2.048 px, 4 MB).
 * Espejo en `organellium_shadow.glsl` y en `OrganelliumField.SHADOW_TILES_ROW`. (o_-)</p>
 */
// [DELTA] LUMINA PERF (2026-12-02): LAS FILAS DEL ATLAS DE SOMBRA TAMBIEN VIENEN DE JAVA.
// Era `const int SHADOW_TILES_ROW = 90;` (el ceil(sqrt(8000)) de la caja de 20). Con una caja mayor el
// numero cambia (24^3 => 118) y, si el shader se queda con el viejo, coloca los tiles de sombra en otro
// sitio que Java: cada seccion lee la sombra de OTRA. El valor lo inyecta `VoxelOccupancyBuffer`.
#ifndef ORG_SOMBRA_FILAS
#define ORG_SOMBRA_FILAS 90
#endif
const int SHADOW_TILES_ROW = ORG_SOMBRA_FILAS;
/**
 * [DELTA] (2026-11-14) LA RESOLUCION DEL CAMPO, EN UN SOLO SITIO: <b>1 muestra por bloque</b>.
 *
 * <p>Antes eran 8 muestras por eje de seccion = 1 cada 2 bloques (512 por seccion). El General
 * pidio subir TODAS las calidades de LUMINA para ver si las optimizaciones aguantan; esta es la del
 * campo de irradiancia, la que decide el detalle del color de la luz.</p>
 *
 * <p><b>LO QUE CUESTA</b>: 4x muestras por seccion = 4x el horneado por seccion sucia y el atlas de
 * 1024x128 a <b>4096x256</b> (512 KB -> 4 MB por imagen; hay dos, A y B). <b>LO QUE SE GANA</b>: el
 * campo deja de interpolarse entre muestras separadas 2 bloques: cada bloque tiene la suya, como el
 * smooth lighting de vanilla pero con color. (o_O)</p>
 *
 * <p>OJO: `SAMPLE_STEP` es lo que hay que tocar si se vuelve a cambiar, y va ACOMPANADO de
 * `OrganelliumField.LATTICE` (Java) y del decode de la sonda. Si los dos lados no dicen lo mismo, la
 * sonda `[FieldProbe]` da DESAJUSTES (es justo su trabajo). (x_x)</p>
 */
const uint SAMPLES_PER_SECTION = 4096u;
const int LATTICE = 16;
const int LATTICE_MASK = LATTICE - 1;
const int LATTICE_LOG = 4;
/** Bloques por muestra: 16 / LATTICE. */
const int SAMPLE_STEP = 16 / LATTICE;
const int TILE_W = LATTICE * LATTICE;
const int TILE_H = LATTICE;
const int TILES_PER_ROW = 16;
// [DELTA] LUMINA PERF (2026-12-02): **EL TAMANO DE LA CAJA YA NO ESTA CABLEADO AQUI.**
//
// QUE CAMBIA: era `const int BOX_X = 20;` (un espejo del numero de Java, en tres sitios). Ahora el
// valor llega como `#define` desde Java (`VoxelOccupancyBuffer.BOX_X`) al compilar, y el fallback de
// abajo es solo para las compilaciones que NO pasan por el motor (los tests de SPIR-V, que compilan
// el fuente tal cual): asi el shader sigue compilando solo y el valor no se duplica en el codigo.
//
// POR QUE: la caja tiene que poder crecer (16^3, 20^3, 24^3...). Con el numero escrito aqui, subirla
// en Java dejaba el shader con el viejo y la luz caia en la seccion equivocada -- el fallo clasico de
// esta casa (landmines 106/111): compila, corre, y dibuja otra cosa. (^_^)
#ifndef ORG_CAJA_X
#define ORG_CAJA_X 20
#endif
#ifndef ORG_CAJA_Y
#define ORG_CAJA_Y 20
#endif
#ifndef ORG_CAJA_Z
#define ORG_CAJA_Z 20
#endif
const int BOX_X = ORG_CAJA_X;
const int BOX_Y = ORG_CAJA_Y;
const int BOX_Z = ORG_CAJA_Z;
// [DELTA] S4 (2026-11-20): ver el comentario de arriba (`SLOTS` se declara aqui, despues de BOX_*).
const uint SLOTS = uint(BOX_X * BOX_Y * BOX_Z);
/** [DELTA] (2026-11-14) 2 bits por voxel: 4096 voxeles x 2 / 32 = 256 palabras por seccion. (o_-) */
const int ORG_SLOT_WORDS = 256;

/**
 * EL ANILLO: el slot del atlas de una seccion de MUNDO. Es la MISMA formula en Java
 * (`VoxelOccupancyBuffer.ringSlot` / `SectionEmitters`) y en el compute: si divergen, la luz cae en
 * la seccion equivocada y el sintoma es "la luz esta corrida", que se diagnostica mal.
 * Las mascaras (`& BOX-1`) exigen que las cajas sean POTENCIAS DE 2.
 */
/**
 * [DELTA] S5-L128 (2026-11-23): EL MODULO DE LA CAJA, POSITIVO Y PARA CUALQUIER TAMANO.
 *
 * <p>El anillo se despejaba con `& (BOX-1)`, que SOLO vale si la caja es potencia de dos. Con BOX=20
 * (el tamano que hace falta para que 128 bloques tengan calidad completa) ese AND COLISIONA: dos
 * secciones a 20 de distancia caen en el mismo tile y la luz se lee de otra seccion. OJO: `%` en
 * GLSL es INDEFINIDO con un operando negativo (el driver lo compila como resto sin signo), asi que
 * el modulo se calcula sumando un multiplo grande ANTES del `%` (ver `orgModCaja`).
 * ESPEJO en Java (`VoxelOccupancyBuffer.ringSlot`, `Math.floorMod`) y en `organellium_field.glsl`. (x_x)</p>
 */
int orgModCaja(int v, int m) {
    // [DELTA] S5-V36 (2026-11-24) **EL `%` CON UN OPERANDO NEGATIVO ES INDEFINIDO EN GLSL.**
    //
    // MEDIDO: glslang/NVIDIA compilan `v % m` como resto SIN SIGNO, asi que `-3 % 20` da 13 y no
    // -3. El `r < 0 ? r + m : r` de antes NUNCA corregia (13 no es negativo), y el slot de la
    // seccion (-3,12,1) salia 4833 en vez de 4837: el horneado leia la lista de emisores de OTRA
    // seccion. De ahi "solo las 4 secciones con x>0 y z>0 tienen luz" y los "parches de luz sin
    // fuente". Lo cerro el instrumento que publicaba `orgRingSlot(sec) & 255`: 225 (4833) con la
    // seccion en el push contra 229 (4837) con el literal (que el compilador pliega en constante y
    // si resuelve bien). Mismo valor 4833 = ((12*20+1)*20) + 13, con 13 = 0xFFFFFFFD % 20.
    //
    // EL ARREGLO: sumar un multiplo GRANDE de `m` ANTES del modulo. `t = v + m * 524288` (2^19) es
    // POSITIVO para cualquier seccion del mundo (el borde son 1.875.000 secciones y m <= 20), y
    // `t % m` es un resto bien definido que coincide con el `Math.floorMod` de Java, que es el
    // espejo que vigila `FieldTileIndexTest` / `RingModuloTest`. (x_x)
    int t = v + m * 524288;
    return t % m;
}

int orgRingSlot(ivec3 worldSec) {
    int sx = orgModCaja(worldSec.x, BOX_X);
    int sy = orgModCaja(worldSec.y, BOX_Y);
    int sz = orgModCaja(worldSec.z, BOX_Z);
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
 * [DELTA] P7 (2026-10-20): LA LEY DE LA LUZ (UNA SOLA, para el near tier y el far tier).
 *
 * QUE ES: el peso que aporta un emisor de nivel `level` a una distancia `dist` (BLOQUES, la distancia
 * CHEBYSHEV, la de vanilla).
 *
 * LAS DOS RAMAS VIVEN EN LAS UNIDADES DEL CAMPO, no en niveles. Ese era EL error (S4-decies): el
 * horneado escribe `curva(nivel/15) = nivel/(60-3*nivel)` (`field_bake.csh`, `i255`), y aqui la rama
 * 1 devolvia `nivel/level` -una rampa LINEAL en nivel, entre 4 y 8 veces mayor en el ultimo bloque
 * del pozo- y la cola estaba normalizada contra ESA escala. Consecuencia medida el 21-11 jugando: la
 * costura subia en vez de bajar y el far tier pintaba un anillo de nivel 4-5 alrededor de una
 * antorcha de redstone (nivel 7), mas brillante que su propio pozo: "iluminan poco pero tienen un
 * area alrededor que ilumina demasiado".
 *
 *   RAMA 1 (d < level): `curva(nivel/15)`, EXACTAMENTE lo que escribe el horneado.
 *   RAMA 2 (d >= level): la inversa del cuadrado colgada del ULTIMO bloque del pozo (`curva(1/15)` =
 *   1/57), que es el mismo numero que deja la rama 1 en `d = level-1`. Monotona: la cola solo puede
 *   bajar, nunca saltar hacia arriba en el borde.
 *
 * POR QUE ESTA EN UN INCLUDE Y NO REPETIDA: el near tier (el horneado), el far tier (el gather) y el
 * espejo de CPU (`OrganelliumField.referenceChecksum`) tienen que decir EXACTAMENTE lo mismo; si
 * divergen, la sonda [FieldProbe] da desajustes y el transporte parece roto cuando lo que esta mal
 * es el espejo (la leccion #3 de L1).
 *
 * NOTA: el near tier usa la aritmetica ENTERA (la sonda compara enteros exactos, no tolerancias);
 * esta version es la de coma flotante, para el far tier (que trabaja en float). La diferencia es el
 * redondeo a 1/255, invisible.
 */
float orgEmitterWeightAlfa(int level, int dist, float alfa) {
    if (level <= 0) {
        return 0.0;
    }
    int n = level - dist;                       // el nivel que queda en esta muestra
    if (n >= 1) {
        // La curva de vanilla EN LAS UNIDADES DEL CAMPO: `w/(60-3w)` es `curva(w/15)`, el mismo
        // numero (al byte) que escribe el horneado. (o_-)
        float w = float(n);
        return w / (60.0 - 3.0 * w);
    }
    // La cola: colgada de `curva(1/15) = 1/57` (el ultimo bloque del pozo).
    //
    // [DELTA] S5-P1c (2026-11-22): **EL EXPONENTE ES UNA DECISION, Y SE DECLARA.**
    //
    // Irradiancia sobre el suelo es `1/d^2` (la verdad fisica: a 40 bloques queda en 1/255). Lo que
    // hace que una fuente "se vea de lejos" en el mundo real no es la irradiancia del suelo: es la luz
    // dispersa, que decae mas despacio. Por eso el exponente es un KNOB y no una constante escondida:
    // `alfa = 2,0` es la ley fisica (el default, y lo que el campo ya hacia); `alfa = 1,0` da a 2*nivel
    // el 50 % y a 4*nivel el 25 %. El DEFAULT ES LA LEY DE HOY: si nadie pide otra cosa, esto no
    // cambia un pixel (el camino rapido `base*base` se conserva para no mover la ultima ulp). (x_x)
    float d = float(max(dist, 1));
    float n1 = float(max(level - 1, 1));
    const float COLA_ANCLA = 1.0 / 57.0;         // curva(1/15): el valor del ultimo bloque del pozo
    float base = n1 / d;
    return COLA_ANCLA * ((alfa == 2.0) ? (base * base) : pow(base, alfa));
}

/** La ley con el exponente de hoy (`alfa = 2,0`). (o_-) */
float orgEmitterWeight(int level, int dist) {
    return orgEmitterWeightAlfa(level, dist, 2.0);
}

/**
 * [DELTA] F15 (2026-11-17, noche 9): EL TEXEL DEL TILE DE UNA SECCION, en su FORMULA CANONICA.
 *
 * <p>Hasta hoy la formula del tile vivia COPIADA en cada consumidor (el horneado, el splat, la subida,
 * el vertex...) y el gate `FieldTileIndexTest` existia para pillar la copia que se quedara atras. Con el
 * REBOTE FINO hace falta calcular el texel de un VECINO (que puede caer en OTRA seccion, con OTRO slot
 * del anillo) y meter una copia mas era justo el defecto que ese gate prohi-be: aqui pasa a ser UNA
 * funcion y los nuevos consumidores la llaman. Las lineas oficiales de los tres computes siguen tal
 * cual (el gate las vigila); esta es la via canonica para todo lo que venga. (o_-)</p>
 *
 * @param lx ly lz el INDICE DE MUESTRA dentro de la seccion (0..LATTICE-1 por eje)
 */
ivec2 orgTileTexel(int slot, int lx, int ly, int lz) {
    int tileX = orgTileX(slot, TILES_PER_ROW);
    int tileY = orgTileY(slot, TILES_PER_ROW);
    return ivec2(tileX * TILE_W + ly * LATTICE + lx, tileY * TILE_H + lz);
}
#endif
