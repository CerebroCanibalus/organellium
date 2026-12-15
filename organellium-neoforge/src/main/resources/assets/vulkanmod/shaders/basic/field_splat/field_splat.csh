#version 450
#include "organellium_layout.glsl"

// [DELTA] P2 (2026-10-20): EL SPLAT DE LA LUZ DINAMICA AL MISMO VOLUMEN QUE LA DEL MUNDO.
// [DELTA] P3 (2026-10-20): Y EL FAR TIER (la luz TRANSPORTADA) se suma en la MISMA pasada.
//
// QUE HACE: escribe, para cada muestra del campo, la luz que llega de (a) las fuentes DINAMICAS (la
// antorcha EN LA MANO, los mobs con antorcha, los items, los mobs ardiendo) y (b) la luz TRANSPORTADA
// del far tier (la que ya reboto: dobla esquinas y tiÃ±e de color). El resultado se suma al campo
// horneado (A) y se escribe en el composito (B), que es lo que lee el vertex.
//
// POR QUE ESTO Y NO EL DDA POR PIXEL (que es lo que habia antes):
//   El DDA era un SEGUNDO camino de luz (por fragment, con su propio modelo de color y su propia
//   sombra) => la luz de la mano se veia PEPSIMA comparada con la del mundo (el reporte del General).
//   Con el splat, la luz de la mano pasa por el MISMO volumen, el MISMO falloff, la MISMA oclusion y
//   el MISMO muestreo que la de las antorchas COLOCADAS => se ve igual POR CONSTRUCCION.
//   Y el DDA por pixel (el termino mas caro del fragment) desaparece.
//
// LA REGLA DE COMBINACION: manda la mas fuerte (la de vanilla). Si el campo horneado tiene mas
// intensidad que la fuente dinamica, se queda el horneado; si la dinamica es mas fuerte, se queda la
// dinamica (con SU color). Es la misma regla que usa el horneado entre emisores ("la intensidad es
// el MAXIMO y el color es el de la fuente que mas aporta").
//
// LA LUZ TRANSPORTADA (P3) se suma SIEMPRE (no compite): es la que YA REBOto, y el near tier no la
// tiene (su march es en linea recta y no dobla esquinas). Lo que se suma es `L - E` (el TOTAL del
// far tier menos su fuente): si se sumara el total, la luz directa contaria dos veces.
//
// EL COSTO: un dispatch sobre la CAJA entera (256 secciones x 512 muestras = 131.072) por frame. El
// march de oclusion solo corre para las muestras que estan DENTRO del alcance de una fuente (~3.400
// por fuente) => ~400.000 pasos de march por frame con 8 fuentes. El resto es una copia.

layout (local_size_x = 64) in;

// A = el campo horneado (se LEE). B = el composito (se ESCRIBE).
layout (binding = 0, rgba8ui) readonly uniform uimage2D fieldA;
layout (binding = 1, rgba8ui) writeonly uniform uimage2D fieldB;

// Las fuentes dinamicas de este frame (ver `DynLightSplatSources` en Java): 8 uints por fuente.
//   [0..2] = la posicion en BLOQUES DE MUNDO (enteros, no floats: en un float un(world x de 30
//            millones) tiene precision de 2 bloques).
//   [3]    = nivel (0..15) | factor de intensidad (0..255) << 8
//   [4]    = color rgb (8 bits cada uno)
//   [5..7] = relleno
layout (std430, binding = 2) readonly buffer DynSources {
    uint dyn[];
};

// La grilla de ocupacion (la MISMA que el horneado): la oclusion.
layout (std430, binding = 3) readonly buffer OccupancyData {
    uint words[];
};

// [DELTA] P5: el far tier. `farGather` = LA LUZ TRANSPORTADA (el gather del paper: solo lo que llega
// desde mas lejos que el radio del near tier) => lo que se suma es ESO DIRECTO (antes era
// `farLight - farSource`, porque el far tier era una difusion con una fuente que restar; ahora el
// gather ya devuelve SOLO la parte transportada => no hay doble cuenta y no hace falta restar).
layout (binding = 4, rgba8) readonly uniform image2D farGather;

// La caja (en secciones de MUNDO) + cuantas fuentes hay + el peso de la luz transportada.
layout (push_constant) uniform SplatPush {
    int orgX;
    int orgY;
    int orgZ;
    uint count;
    float kFar;
    // [DELTA] P7.4: el peso del REBOTE (float, no uint: el rebote es una fraccion).
    float pad0;
    uint pad1;
    // [DELTA] F15 (2026-11-17, noche 9): EL PESO DEL REBOTE FINO en punto fijo 0..255 (64 = 0,25).
    // 0 = apagado (la clave del jugador es `organellium.lumina.bounce`). ESPEJO de
    // `PaseLuz.REBOTE_FINO_K`: misma unidad, misma media sobre los 6 vecinos.
    // OJO: ocupa el HUECO del viejo `pad2` a proposito -el struct son 16 uints y asi sigue-: si se
    // anadiera uno mas, Java (SPLAT_PUSH_SIZE = 64 B) mandaria 4 bytes de menos y `mask[8]` leeria
    // corrida (gate: ReboteFinoTest.elPushConstantDelSplatSonDieciseisUints). (x_x)
    uint reboteFinoK;
    // [DELTA] LUMINA PERF (2026-12-02): LA GI ESTA ENCENDIDA (0/1). Con la GI apagada `giField` es
    // una imagen de 1x1 (el ahorro de 125 MB de tarjeta) y leerla fuera de sus limites devuelve un
    // valor INDEFINIDO por spec: con 0 aqui no se lee y no hay luz inventada. Espejo:
    // `SPLAT_PUSH.putInt(GI_ENABLED ? 1 : 0)` en OrganelliumField. (o_-)
    uint giOn;
    // [DELTA] (2026-11-15) LA MASCARA DE SECCIONES SUCIAS: un bit por TILE del atlas (el `slot` del
    // anillo coincide con el indice del bit). La pone la CPU cada frame; ver el early-out de `main`.
    //
    // [DELTA] LUMINA PERF (2026-12-02): **YA NO VIAJA EN EL PUSH: ES UN BUFFER (binding 10).**
    // Con la caja de 20^3 la mascara son 250 uints = 1.000 B, y el push pasaba de 1.032 B mientras el
    // minimo garantizado por la API son 128 (256 en casi todo escritorio) y NADA comprobaba el limite.
    // Ademas la mascara CRECE con la caja (24^3 => 1.728 B, 32^3 => 4.096 B), asi que la caja grande
    // era imposible con la mascara aqui dentro. El struct se queda en los 8 uints de los parametros.
    // Ver `SuciosMask` mas abajo (tiene que ir DESPUES de este bloque para no partir el struct). (^_^)
} pc;

// [DELTA] LUMINA PERF (2026-12-02): LA MASCARA DE TILES SUCIOS, en un SSBO que sube Java.
layout (std430, binding = 10) readonly buffer SuciosMask {
    uint sucios[];        // un bit por tile: los que el splat recompone este frame
};

// [DELTA] P2: la oclusion, el anillo y el layout del atlas, en un include COMPARTIDO con el
// horneado (las dos copias tienen que decir EXACTAMENTE lo mismo, o la luz de la mano se ve distinta
// de la del mundo).
//
// [DELTA] S5-V (2026-11-23): el splat dinamico es el otro consumidor que se pinta CADA FRAME, asi que
// tambien exige la autoridad de la rejilla: una antorcha en la mano no debe atravesar el muro de una
// seccion que aun no se ha barrido. El binding 9 es el unico hueco (0..8 ya estan todos). (⌒‿⌒)
#define ORG_VALIDEZ_BINDING 9
#define ORG_VALIDEZ
#define ORG_OPACO_SIN_DATO
#include "organellium_occlusion.glsl"

// [DELTA] P3: la celda gruesa y su anillo (compartido con el compute del far tier).
#include "organellium_far.glsl"

// [DELTA] P4-fix (2026-10-20): la mascara de tiles validos (el include compartido con el far tier).
#define ORG_MASK_BINDING 5
#include "organellium_mask.glsl"
// [DELTA] P10b-1: el TINTE del cristal (usa el albedo del binding 7, que ya estaba enlazado).
#define ORG_ALBEDO_BINDING 7
#include "organellium_tinte.glsl"

// [DELTA] P7.4 (2026-10-20): EL REBOTE (la luz que dobla una esquina, con el color de la fuente).
// Es el segundo compute del far tier (`field_bounce.csh`): cada celda junta la luz que le llega de
// sus 26 vecinas (con la visibilidad del march) => la que dobla una esquina. Se SUMA al termino
// elegido (es luz EXTRA, no una segunda luz: el rebote ES la misma luz, la que bounced).
layout(binding = 6, rgba8) readonly uniform image2D farBounce;

// [DELTA] F15 (2026-11-17, noche 9): EL ALBEDO (el color de superficie de cada bloque, 1 muestra por
// bloque, mismo layout que el campo). Lo llena la CPU desde el MapColor de vanilla (SectionAlbedo) y
// es la materia prima del REBOTE FINO: la luz que refleja cada superficie, con SU color.
// OJO: el alfa del albedo es la MARCA de "subido": una imagen nueva nace sin limpiar y aqui solo
// cuenta un albedo con su alfa a 255 (la landmine de siempre).
// [DELTA] LUMINA 2.0 P10b-1 (2026-11-18): el albedo pasa a declararlo el include del tinte (mismo
// binding 7, mismo uso: el rebote fino lo lee como reflectancia y el cristal como color de filtro).

// [DELTA] MEMORIA (2026-12-10): EL ALBEDO DE COLOR (RGBA8: color en rgb, marca en alfa), el que lee
// el REBOTE FINO. El binding 7 es ahora la MARCA en R8 (la lee el tinte, que corre SIEMPRE); esta
// solo tiene datos cuando la GI/rebote esta encendido (si no, es de 1x1 y el rebote ni se ejecuta:
// `reboteFinoK` = 0). Dos lectores, dos formatos, dos bindings: es lo que permite que el tinte
// pague 1 B por muestra y el rebote siga teniendo su color.
layout(binding = 11, rgba8ui) readonly uniform uimage2D orgAlbedoColor;

// [DELTA] LUMINA 2.0 P6-bis (2026-11-18): **LA GI QUE VIAJA** (`field_gi.csh`, el frame anterior).
// Es la difusion sobre el COMPUESTO: el rebote de F15 leia `fieldA` (la directa) y por eso no podia
// pasar de un bloque. Esto ya trae la GI de la iteracion anterior => se SUMA igual que el rebote (es
// la misma luz, la que reboto) y su energia esta acotada por construccion (media sobre 6, K <= 0,25).
layout(binding = 8, rgba8ui) readonly uniform uimage2D giField;

// [DELTA] P8-bis (2026-10-21): LA SOMBRA DE LAS ENTIDADES YA NO SE APLICA AQUI.
// Antes este compute multiplicaba el total por `1 - k * sh` (con `sh` = el atlas de sombra, que era
// de 1 byte por MUESTRA de 2x2x2 => la silueta del mob salia quantizada a 2 bloques: "lo que mas
// duele"). Ahora el atlas de sombra es de 1 byte por BLOQUE y lo aplica el VERTEX del terreno
// (`organellium_shadow.glsl`), sobre el mismo termino (el campo) => la misma semantica, el doble de
// resolucion y el splat sale mas barato (ya no carga el atlas).
// OJO: la DECLARACION del atlas desaparece de este shader (no solo deja de usarse): los recursos del
// compute se bindean por POSICION (la lista de `bindResources` = los bindings 0..N-1 del GLSL) => si
// el shader declarara el binding 7 sin que nadie lo bindee, el descriptor set queda incompleto.

// [DELTA] F15 (2026-11-17, noche 9): LOS 6 VECINOS DE CARA, en el MISMO orden que `PaseLuz.reboteFino`
// y que el test de la sala de mentira (+x, -x, +y, -y, +z, -z). El orden no cambia la media, pero el
// espejo es espejo. (o_-)
const ivec3 REBOTE_VECINO[6] = ivec3[6](
        ivec3(1, 0, 0), ivec3(-1, 0, 0), ivec3(0, 1, 0),
        ivec3(0, -1, 0), ivec3(0, 0, 1), ivec3(0, 0, -1));

// [DELTA] LUMINA 2.0 P1 (2026-11-18): EL ALFA DEL COMPOSITO ES EL NIVEL.
//
// El terreno lee `fieldB` (el composito) y este kernel lo reescribe ENTERO cada frame: el bake pone el
// nivel en el alfa, y aqui hay que CONSERVARLO. Donde el splat anade una fuente que no viene del horneado
// (la luz dinamica, el far tier, el rebote), se escribe el NIVEL EQUIVALENTE a su brillo, invirtiendo la
// ley: c = lum/1.5 ; f = 4c/(1+3c) ; alfa = f*255, con f = nivel/15. Asi la composicion mide
// `esperado = curva(f)*1.5 = lum` y la oclusion de esa muestra sale 1 (nadie la tapa). (o_-)
uint nivelDeBrillo255(float lum) {
    float c = clamp(lum / 1.5, 0.0, 1.0);
    float f = 4.0 * c / (1.0 + 3.0 * c);
    return uint(clamp(f, 0.0, 1.0) * 255.0 + 0.5);
}

void main() {
    // El workgroup ES una seccion de la caja: dispatch(BOX_X, BOX_Y, BOX_Z).
    ivec3 boxPos = ivec3(gl_WorkGroupID.xyz);
    if (boxPos.x >= BOX_X || boxPos.y >= BOX_Y || boxPos.z >= BOX_Z) {
        return;
    }
    ivec3 org = ivec3(pc.orgX, pc.orgY, pc.orgZ);
    ivec3 sec = org + boxPos;                 // la seccion de MUNDO de esta celda
    uint slot = uint(orgRingSlot(sec));
    if (slot >= SLOTS) {
        return;
    }
    // [DELTA] (2026-11-15) LA SECCION QUE NO CAMBIO NO SE RECOMPONE.
    //
    // POR QUE: el splat compone `fieldB` a partir de `fieldA` (horneado) + el far tier + el rebote, y
    // lo hacia para las 256 secciones en cuanto ALGO cambiaba. En regimen cambian 1-2 => se reescribian
    // 131.072 muestras x2 imagenes para volver a dejar 254 tiles iguales. Con la mascara, el grupo sale
    // en 4 instrucciones. La CPU solo deja fuera una seccion si NADA de lo que lee cambio (ni su
    // horneado, ni el far tier, ni el rebote, ni las fuentes dinamicas); si hay duda, manda todo a 1.
    // [DELTA] LUMINA PERF (2026-12-02): la mascara se lee del BUFFER (binding 10), no del push.
    if ((sucios[slot >> 5] & (1u << (slot & 31u))) == 0u) {
        return;
    }
    int tileX = orgTileX(int(slot), TILES_PER_ROW);
    int tileY = orgTileY(int(slot), TILES_PER_ROW);

    // La celda gruesa de esta seccion (la de la esquina, para el rango de la luz transportada).
    ivec3 orgCell = org * 2;                  // la caja en celdas (8 bloques por celda)

    int count = int(pc.count);
    for (uint s = gl_LocalInvocationID.x; s < SAMPLES_PER_SECTION; s += 64u) {
        // [DELTA] (2026-11-14) el decode sigue la MISMA constante que el horneado (`organellium_atlas.glsl`).
        int lx = int(s & uint(LATTICE_MASK));
        int lz = int((s >> uint(LATTICE_LOG)) & uint(LATTICE_MASK));
        int ly = int((s >> uint(2 * LATTICE_LOG)) & uint(LATTICE_MASK));
        ivec3 blk = sec * 16 + ivec3(lx, ly, lz) * SAMPLE_STEP;
        ivec2 texel = ivec2(tileX * TILE_W + ly * LATTICE + lx, tileY * TILE_H + lz);

        // [DELTA] P4-fix (2026-10-20): LA MASCARA DE TILES VALIDOS. El atlas es un anillo por seccion
        // de mundo: cuando la caja se mueve, el tile de un slot lo hereda la seccion que entra (con la
        // luz de OTRO sitio) => se ve luz filtrada lejos y luego la correcta (el parpadeo). Con la
        // mascara, un tile sin hornear vale 0 (oscuro) en vez de la luz ajena.
        // (OJO: la luz DINAMICA si se splatea igual: no depende del horneado.)
        //
        // [DELTA] LUMINA (2026-12-01): **`tileConDato` ES LA DIFERENCIA ENTRE "NO HAY LUZ" Y "NO LO SE".**
        // Se lee UNA vez por muestra y lo usan las dos puertas: aqui (que tile se lee) y en `farAllowed`
        // (si la cola tiene permiso para hablar). Landmine 257: con solo `baked.a == 0` la duda se
        // interpretaba como "aqui no hay emisor" y el far tier pintaba su propia ley en las secciones
        // que aun no se habian horneado. (???)
        bool tileConDato = tileValido(int(slot));
        uvec4 baked = uvec4(0u);
        if (tileConDato) {
            baked = imageLoad(fieldA, texel);
        }
        uint bakedMax = max(baked.r, max(baked.g, baked.b));

        // El aporte de las fuentes dinamicas: el que MAS aporta manda (el resto se descartan).
        uint best = 0u;
        uint bestR = 0u;
        uint bestG = 0u;
        uint bestB = 0u;
        for (int e = 0; e < count; e++) {
            int base = e * 8;
            ivec3 ep = ivec3(int(dyn[base]), int(dyn[base + 1]), int(dyn[base + 2]));
            int level = int(dyn[base + 3] & 255u);
            int factor = int(dyn[base + 3] >> 8);
            if (level <= 0 || factor <= 0) {
                continue;
            }
            // [DELTA] P1: el alcance es el NIVEL de la fuente (el de vanilla) y el brillo cae
            // linealmente: `i255 = (nivel - d) * 255 / nivel`. El `factor` es la intensidad (la
            // ganancia de la luz dinamica) escalada a 0..255.
            // [DELTA] P1-fix (2026-10-20): AQUI ESTABA CHEBYSHEV ("igual que el horneado"). Era
            // mentira desde F14: el horneado paso a EUCLIDIANA y este camino se quedo con
            // `max(|dx|,|dy|,|dz|)` => la antorcha COLOCADA pintaba un circulo y la misma antorcha
            // en la MANO un cubo, y con varias luces se veian las dos geometrias superpuestas.
            // [DELTA] (2026-11-17, noche 11) **EUCLIDIANA, COMO EL HORNEADO.** Una sola forma.
            // [DELTA] (2026-11-14) LA POSICION REAL DE LA FUENTE, EN 1/16 DE BLOQUE.
            //
            // ANTES: `Math.floor` en la CPU (el bloque truncado) y una distancia de centro de bloque a
            // centro de bloque => la luz y SU SOMBRA quedaban corridas hasta un bloque respecto de
            // donde se ve la fuente ("la sombra no sale del objeto"). Ahora la CPU manda el bloque
            // (`ep`) y el resto en 1/16 (`dyn[base+5..7]`) y la distancia se mide desde el centro de
            // la muestra al punto REAL. Con resto 0 la cuenta es IDENTICA a la de antes (los dos
            // extremos llevan el mismo +8), asi que las luces de bloque no cambian ni un byte. (o_-)
            ivec3 pos16 = ep * 16 + ivec3(8)
                    + ivec3(int(dyn[base + 5]), int(dyn[base + 6]), int(dyn[base + 7]));
            ivec3 centro16 = blk * 16 + ivec3(8);
            // [DELTA] (2026-11-17, noche 11) **EUCLIDIANA CON EL CORTE EN ENTEROS, Y LA CURVA DE
            // VANILLA.** Dos defectos del mismo camino, los dos medibles:
            //
            // (1) LA DISTANCIA era `max(|dx|,|dy|,|dz|)` (Chebyshev = un CUBO) mientras el horneado
            //     usa `sqrt` (esfera). La luz dinamica y la colocada tenian FORMAS distintas.
            // (2) EL BRILLO era la rampa LINEAL `(reach-d)/reach`, y el horneado usa `notGamma`
            //     `255*w/(60-3w)`. Dos luces del mismo nivel daban intensidades distintas segun
            //     estuvieran en la mano o puestas. La ley canonica es `PaseLuz.brilloDeUnaFuente`.
            //
            // EL CORTE VA EN `d2` ENTERO, no en `sqrt`: `sqrt` en GPU tiene 2 ulp y en la frontera
            // exacta de la esfera daria 13 donde toca 14 (1 nivel de salto en una muestra suelta).
            // `d2` es exacto; `sqrt` solo se usa para el PESO, igual que `field_bake.csh:285`.
            // ESPEJO DE UNIDADES: aqui todo va en 1/16 de bloque, asi que la curva es
            // `255*w16/(960 - 3*w16)` = `255*w/(60 - 3*w)` cuando `dist16` es multiplo de 16. (o_O)
            ivec3 d16 = centro16 - pos16;
            int d2 = d16.x * d16.x + d16.y * d16.y + d16.z * d16.z;
            int reach16 = level * 16;
            if (d2 >= reach16 * reach16) {
                continue;                       // fuera de la esfera: corte EXACTO, sin float
            }
            int dist16 = int(sqrt(float(d2)));  // floor de la raiz: la MISMA cuenta que el horneado
            uint w16 = uint(reach16 - dist16);
            uint den16 = 960u - 3u * w16;       // 4*15*16 - 3*w16; w16 <= 240 => den >= 240
            if (den16 == 0u) {
                continue;
            }
            uint i255 = w16 * 255u / den16;
            i255 = i255 * uint(factor) / 255u;
            if (i255 == 0u) {
                continue;
            }
            // La MISMA oclusion que el horneado (el include compartido): la fuente no ilumina a
            // traves de la pared, y la luz llega desde la superficie (no desde dentro del bloque).
            // [DELTA] (2026-11-14) Y la MISMA atenuacion: el producto entero 0..255 de los medios
            // bloques que cruza (una antorcha en la mano alumbra a traves de una losa, atenuada,
            // igual que la colocada). (o_-)
            uint tr = orgTransmitencia255(ep, blk, org, pc.pad1 != 0u);
            if (tr == 0u) {
                continue;
            }
            i255 = i255 * tr / 255u;
            if (i255 == 0u) {
                continue;
            }
            if (i255 > best) {
                best = i255;
                uint col = dyn[base + 4];
                // [DELTA] LUMINA 2.0 P10b-1 (2026-11-18): EL CRISTAL TINE TAMBIEN LA LUZ DINAMICA.
                //
                // La antorcha EN LA MANO tiene que atravesar el mismo cristal que la colocada: si la
                // colocada tine y la de la mano no, el mismo objeto da dos luces distintas (que es
                // exactamente el defecto que ya costo una corrida con la oclusion). Se paga solo en
                // el cambio de ganador, y `fieldAlbedo` ya estaba enlazado (binding 7).
                vec3 tinte = orgTinteRayo(ep, blk, org);
                uint tr0 = uint(tinte.r * 255.0 + 0.5);
                uint tg0 = uint(tinte.g * 255.0 + 0.5);
                uint tb0 = uint(tinte.b * 255.0 + 0.5);
                bestR = ((col & 255u) * tr0) / 255u;
                bestG = (((col >> 8) & 255u) * tg0) / 255u;
                bestB = (((col >> 16) & 255u) * tb0) / 255u;
            }
        }

        uvec4 outv = baked;
        if (best > bakedMax) {
            // [DELTA] (2026-11-17, noche 3) **EL ALFA ES 255, NO 0: LA LUZ DINAMICA ES UN EMISOR.**
            //
            // Aqui se escribia `0u` cuando la luz dinamica ganaba. Con el alfa como simple marca para
            // el far tier no importaba (nadie mas lo leia). Desde que el alfa es la COBERTURA que el
            // vertex usa para decidir quien manda (`mix(vanilla, propio, cobertura)`), un 0 significa
            // "aqui manda vanilla" => la antorcha en la mano DESAPARECERIA del terreno. Su oclusion ya
            // se aplico arriba con `orgTransmitencia255` (la misma del horneado), asi que donde manda
            // es exactamente donde el near tier tiene la autoridad. (x_x)
            outv = uvec4(best * bestR / 255u, best * bestG / 255u, best * bestB / 255u,
                nivelDeBrillo255(float(best) / 255.0));
        }

        // [DELTA] P7 (2026-10-20): EL MAXIMO, NO LA SUMA (una sola luz).
        //
        // EL FAR TIER ahora calcula la MISMA ley que el near tier (la de vanilla hasta el nivel del
        // emisor y despues la cola, `orgEmitterWeight`) y en las MISMAS unidades => el composito toma
        // el MAXIMO de las dos capas: (a) no hay doble cuenta, (b) donde el near tier se apaga (su
        // ultimo bloque) el far tier vale EXACTAMENTE lo mismo => no hay costura ni anillo, y (c) se
        // ve UNA sola luz (la de antes: el near + el far con OTRAS unidades = dos luces encimadas).
        //
        // EL MAXIMO SE ELIGE POR LUMINOSIDAD, no canal a canal: un rojo cerca y un azul lejos darian
        // un morado mezclado, que no es ninguna de las dos luces (el color va con SU luz).
        //
        // `pc.kFar` es la escala global del far tier (0 = apagado; 1 = el valor tal cual).
        ivec3 local = blk - org * 16;                       // la posicion dentro de la caja, en bloques
        ivec3 cell = ivec3(farEighth(local.x), farEighth(local.y), farEighth(local.z));
        int farSlot = farRingSlot(orgCell + cell);
        // [DELTA] P8 (2026-10-21): LA AUTORIDAD, POR MUESTRA (el fix de raiz del "la luz atraviesa
        // los muros").
        //
        // EL ALFA DE `fieldA` (el campo horneado) es la COBERTURA del near tier: 255 = hay un emisor
        // dentro del alcance de ESTA MUESTRA (2x2x2 bloques) => el near tier MANDA (su sombra es la
        // verdad, muestra a muestra) y el far tier calla. 0 = el near tier calla aqui (no hay emisor
        // que alcance) => el far tier (la cola) y el rebote pueden hablar.
        //
        // POR QUE POR MUESTRA Y NO POR CELDA: el far tier y el rebote son de CELDA de 8 bloques y
        // su visibilidad se evalua en el CENTRO de la celda => 8 veces mas gruesa que la del near
        // tier => aunque la celda entera se silencie, el borde (donde el near tiene alcance y la
        // celda no) dejaba entrar la luz del far tier => la "media sombra" y la luz que atraviesa.
        // Con la cobertura POR MUESTRA, el near tier decide en cada muestra y el far tier solo
        // aporta donde de verdad no hay nadie (la cola de la luz lejana).
        //
        // OJO: la cobertura se marca ANTES de la oclusion (en el horneado) => un emisor tapado por
        // un muro SIGUE contando => el near tier manda ahi => EL MURO TAPA.
        //
        // [DELTA] LUMINA (2026-12-01) **LA COLA NO HABLA DONDE EL NUCLEO ES UNA DUDA (landmine 257).**
        //
        // EL DEFECTO MEDIDO: "al alejarme se ilumina alrededor de las fuentes de luz". En `planicie`,
        // misma escena, mismo far tier (`gain=4 rampa=15->38`) y los mismos 16 emisores, la unica
        // diferencia entre las dos corridas era cuantos tiles estaban horneados (`tilesValidos`
        // 3857 -> 4751) y el anillo de 50-60 de luma en r=13..21 (fondo 32) estaba en la primera y NO
        // en la segunda. Empezaba en el BORDE DE SECCION (16 bloques): exactamente las secciones que
        // aun no se habian horneado.
        //
        // LA CAUSA: un tile sin hornear se lee como `baked = 0`, o sea COBERTURA CERO, y la regla de
        // arriba ("cobertura 0 => el near tier calla aqui") no distingue eso de "esta seccion no tiene
        // ningun emisor que la alcance". Son dos hechos distintos y la cola solo tiene derecho al
        // segundo. Es la landmine 209 al reves: alli una duda no dejaba pasar luz; aqui una duda
        // DEJABA PINTAR.
        //
        // LA REGLA: la cola habla si (a) la cobertura es 0 Y (b) el tile tiene dato (`tileConDato`,
        // el bit de la mascara de tiles validos que ya se lee arriba). Si la seccion esta sin hornear,
        // `farAllowed` = 0 => `chosen` = 0 y el alfa de autoridad no se reclama (linea de abajo) =>
        // el vertex entrega la luz de BLOQUE DE VANILLA, que es continua y no tiene escalones de
        // celda de 8. Es el mismo contrato de R2 ("una seccion sin hornear da cobertura 0 => vanilla,
        // y asi no hay agujeros negros mientras el horneado alcanza"), que esta puerta incumplia.
        //
        // NO se pierde cola lejana: fuera del anillo no hay muestras (el splat solo recorre la caja) y
        // dentro, en cuanto la seccion se hornea, `marcarMascara` la vuelve a componer y la cola habla.
        // [DELTA] LUMINA PERF (2026-12-03): el alfa del atlas es COBERTURA (255 = horneada), asi que
        // "el near tier calla aqui" ya no se puede leer del alfa: se lee de la LUZ (max(rgb) == 0).
        float farAllowed = (max(baked.r, max(baked.g, baked.b)) == 0u && tileConDato) ? 1.0 : 0.0;
        // [DELTA] D2 (2026-11-20) **EL FAR TIER SE INTERPOLA: TRILINEAL, NO VECINO MAS PROXIMO.**
        //
        // EL DEFECTO (mismo reporte: "campo de irradiancia cuadrado feo"; el General pide que "debe ser
        // esferico como la luz"): aqui se hacia `imageLoad(farGather, farTexel(farSlot))`, o sea el
        // valor de la celda de 8 bloques entera, constante en 8x8x8 => alrededor de un lago se dibujaba
        // un CUADRADO con escalon. La celda no es un bloque de color: es una MUESTRA de un campo liso,
        // y una muestra se interpola.
        //
        // Coste declarado: 8 `imageLoad` en vez de 1 (el atlas es un `image2D`, no admite filtro del
        // sampler). El ALFA no se interpola: es la mascara de autoridad y aqui no se usa (la autoridad
        // del near tier llega por `baked.a`, por muestra).
        //
        // El peso de cada esquina es el producto de los tres ejes con `abs(fr)` (0 en el centro de la
        // celda, 0,5 en su cara) => en el centro de una celda el resultado es EXACTAMENTE el de antes,
        // y en la frontera es la media de las dos. (⌒‿⌒)
        vec3 farVal = vec3(0.0);
        if (pc.kFar > 0.0) {
            vec3 fr = (vec3(local) - (vec3(cell) * 8.0 + 4.0)) / 8.0;
            vec3 au = abs(fr);
            ivec3 sg = ivec3(fr.x < 0.0 ? -1 : 1, fr.y < 0.0 ? -1 : 1, fr.z < 0.0 ? -1 : 1);
            for (int k = 0; k < 8; k++) {
                ivec3 d = ivec3(((k & 1) != 0) ? sg.x : 0, ((k & 2) != 0) ? sg.y : 0,
                        ((k & 4) != 0) ? sg.z : 0);
                float w = (((k & 1) != 0) ? au.x : (1.0 - au.x))
                        * (((k & 2) != 0) ? au.y : (1.0 - au.y))
                        * (((k & 4) != 0) ? au.z : (1.0 - au.z));
                farVal += imageLoad(farGather, farTexel(farRingSlot(orgCell + cell + d))).rgb * w;
            }
            farVal *= pc.kFar * farAllowed;
        }
        vec3 nearVal = vec3(float(outv.r), float(outv.g), float(outv.b)) / 255.0;
        const vec3 LUMA = vec3(0.299, 0.587, 0.114);
        vec3 chosen = (dot(farVal, LUMA) > dot(nearVal, LUMA)) ? farVal : nearVal;
        // [DELTA] P7.4: EL REBOTE se SUMA (es la misma luz, la que bounced: no es una segunda luz).
        // `pc.pad0` es el peso del rebote (0 = sin rebote).
        //
        // [DELTA] P8 (2026-10-21): EL REBOTE TAMBIEN RESPETA LA AUTORIDAD DEL NEAR TIER (y ahora POR
        // MUESTRA, no por celda). El bug (el "no se arreglo en absoluto" del General del 2026-10-21):
        // el rebote se sumaba SIN gate y su SEMILLA era la luz DIRECTA de la celda vecina (la ley
        // completa, no la cola) => repartia luz de emisor como si fuera luz lejana, en celdas de 8
        // BLOQUES, y como el rebote es un ping-pong que se autoalimenta (cada frame siembra un salto
        // mas) => la luz se extendia a ~8 bloques POR FRAME => el "todo plano" y la luz a traves de
        // los muros. EL ARREGLO: (a) aqui el rebote se multiplica por `farAllowed` (la misma marca
        // por muestra que el far directo) => el rebote solo habla donde el near tier no tiene
        // cobertura; y (b) en el compute del rebote la semilla se multiplica por el alfa del vecino
        // => la luz DIRECTA no entra al pipeline del rebote (solo la cola).
        vec3 bounce = imageLoad(farBounce, farTexel(farSlot)).rgb * pc.pad0 * farAllowed;
        // [DELTA] F15 (2026-11-17, noche 9): **EL REBOTE FINO: muestra a muestra (1 bloque), con el
        // COLOR de la superficie que refleja.**
        //
        // QUE ES: la luz indirecta de verdad. Cada muestra junta lo que reflejan sus vecinos SOLIDOS:
        // `FACTOR * media de (luz recibida x albedo)` sobre los 6 vecinos (los de AIRE no reflejan, y
        // el propio solido no TRANSMITE). Con la MEDIA (no la suma) el maximo es el factor: no puede
        // pintar blanco ni encenderse solo.
        //
        // POR QUE AQUI (en el splat) Y NO EN UN COMPUTE APARTE: el splat YA reescribe B cada frame y
        // YA lee A: sumarle 6 lecturas de A y 6 de albedo por muestra no abre ni un pipeline ni una
        // imagen temporal. Y lee A (el horneado), no B => no se autoalimenta (el rebote NUNCA entra al
        // atlas del horneado: una iteracion por recomposicion, la convergencia la mide la puerta).
        //
        // ESPEJO EXACTO de `PaseLuz.reboteFino` (enteros, media sobre 6, `6u*255u*255u`): si un lado
        // cambia, el otro con el. Gate: `ReboteFinoTest`. (⌒‿⌒)
        vec3 reboteFino = vec3(0.0);
        if (pc.reboteFinoK > 0u) {
            // [DELTA] LUMINA 2.0 P6 (2026-11-18): **LA REFLECTANCIA ES ESCALAR. EL MATERIAL NO TIENE
            // CROMA.**
            //
            // ANTES: `luzVecino.rgb * alb.rgb` por canal => el material TENIA croma y teñia la luz
            // (un suelo de redstone devolvia luz roja aunque la fuente fuera blanca). Eso es
            // exactamente lo que el General pidio que NO pasara ("el material no debe teñir mucho;
            // el tono se conserva"), y ademas rompia G7b (la misma luz con dos materiales distintos
            // tiene que dar el MISMO tono, solo cambia la magnitud).
            //
            // AHORA: `refl = luma(albedo)/255` (un escalar 0..1) => el rebote lleva EL COLOR DE LA LUZ
            // y el material solo decide CUANTO devuelve. La puerta G7b se cumple POR CONSTRUCCION: el
            // croma de la luz no se toca, asi que dE entre dos materiales es 0.
            //
            // ESPEJO EXACTO de `PaseLuz.reboteFino` (misma luma, misma media sobre 6, mismo tope).
            vec3 sumaRebote = vec3(0.0);
            for (int n = 0; n < 6; n++) {
                ivec3 nv = blk + REBOTE_VECINO[n];
                ivec3 nsec = ivec3(orgSectionOf(nv.x), orgSectionOf(nv.y), orgSectionOf(nv.z));
                ivec3 nrel = nsec - org;
                if (nrel.x < 0 || nrel.x >= BOX_X || nrel.y < 0 || nrel.y >= BOX_Y
                        || nrel.z < 0 || nrel.z >= BOX_Z) {
                    continue;               // el vecino cae fuera de la caja: no hay dato
                }
                if (opacidadRel(nv, org) == 0) {
                    continue;               // vecino de AIRE: no refleja
                }
                uint nslot = uint(orgRingSlot(nsec));
                if (nslot >= SLOTS) {
                    continue;
                }
                // el texel del vecino: la FORMULA CANONICA del include (el vecino puede caer en OTRA
                // seccion => su slot del anillo es otro). `* LATTICE`, jamas un literal.
                ivec2 ntx = orgTileTexel(int(nslot),
                        nv.x - nsec.x * LATTICE, nv.y - nsec.y * LATTICE, nv.z - nsec.z * LATTICE);
                uvec4 alb = imageLoad(orgAlbedoColor, ntx);
                if (alb.a == 0u) {
                    continue;               // albedo sin subir (imagen nueva sin limpiar): no cuenta
                }
                if (!tileValido(int(nslot))) {
                    continue;               // luz del vecino sin hornear: nada que reflejar todavia
                }
                uvec4 luzVecino = imageLoad(fieldA, ntx);
                float refl = dot(vec3(alb.rgb), LUMA) / 255.0;      // ESCALAR: sin croma
                sumaRebote += vec3(luzVecino.rgb) * refl;
            }
            // [DELTA] LUMINA 2.0 P6 (2026-11-18): **EL REBOTE RESPETA LA AUTORIDAD DEL NEAR TIER.**
            //
            // Sin `farAllowed` el rebote sumaba encima de la luz DIRECTA (hasta +25 % de la luz del
            // vecino) tambien donde el horneado ya manda => el "medido +125 %" de la noche del 17.
            // La GI existe para lo que la luz directa no alcanza (el pasillo, la cara de atras): ahi
            // `baked.a == 0` y habla; donde la directa manda, no suma nada. Con la media sobre 6 y
            // este gate, la energia no puede crecer con los frames (G6 por construccion).
            reboteFino = sumaRebote * float(pc.reboteFinoK) / (6.0 * 255.0) * farAllowed;
        }
        // [DELTA] LUMINA 2.0 P6-bis (2026-11-18): la GI (la difusion del frame anterior). Se lee por la
        // MISMA formula del tile que todo lo demas (el texel ya esta calculado arriba).
        vec3 giVal = (pc.giOn != 0u) ? vec3(imageLoad(giField, texel).rgb) / 255.0 : vec3(0.0);
        // ================= EL PRESUPUESTO DE ENERGIA DE LA GI (P6-quater) =================
        //
        // MEDIDO el 18-11 con el A/B en caliente (misma sesion, `-Escena sala-ab`): la GI tal cual daba
        // **+52 % de luma** pero las paredes pasaban de OLIVA (0,39/0,35/0,16) a **GRIS**
        // (0,61/0,61/0,61), o sea que la saturacion media se caia de 0,176 a 0,073. No era el color de
        // la luz: era el RECORTE POR CANAL. La GI se sumaba encima de una superficie YA saturada
        // (0,9/0,55/0,25 + 0,3/0,18/0,08), el rojo llegaba a 1 y el resto no, y al recortar el canal
        // dominante la cromaticidad se va al blanco. Es exactamente lo que el comentario de `orgTinte`
        // avisa: recortar por canal es lo que NO hay que hacer con el color.
        //
        // Y el equilibrio de la difusion en una sala CERRADA es `directa / (1 - ganancia)` con
        // ganancia = reflectancia media (~0,46 en piedra) => 1,85x la luz directa. Eso es fisicamente
        // correcto (una sala blanca cerrada acumula rebotes) pero NUESTRA composicion no tiene
        // tonemapping: recorta, y recortar es perder el color. Vanilla tampoco amplifica.
        //
        // LA REGLA: la GI solo aporta donde CABE. Multiplicada por el hueco que deja la luz directa
        // (`1 - luma(chosen)`), la GI entra ENTERA en la sombra (donde no hay nada) y aporta CERO donde
        // la superficie ya esta saturada (donde sumar no se veria, solo se recortaria). No pierde brillo
        // -esos pixeles ya estaban al maximo- y conserva el tono. Es la misma idea que el `room` que se
        // quito en P1, pero aplicada al termino NUEVO (la GI) y no a la luz entera: el nucleo de vanilla
        // no se toca. (o_-)
        // PRIMER INTENTO (medido, INSUFICIENTE): `hueco = 1 - luma(chosen)`. Bajo el +52 % a +60 % pero
        // las paredes SEGUIAN con r == g (0,65/0,65/0,57 contra 0,35/0,31/0,15 en off): el atlas seguia
        // saturando por canal y el TONO se calcula DEL VALOR DEL ATLAS (`orgTonoDe`), asi que un valor
        // recortado da tono BLANCO y la piedra gris se ilumina de blanco. Con la luma no se protege el
        // canal que menos margen tiene (el rojo de una antorcha).
        //
        // LA REGLA, con el MARGEN DEL CANAL MAS ALTO (un ESCALAR, no un vector): sumar una copia del
        // mismo tono escalada por `1 - max(canal)` deja las PROPORCIONES intactas (el tono del atlas no
        // cambia) y no puede pasar de 1 en NINGUN canal:
        //     chosen + gi * (1 - max(chosen)) * escala   <=   max + (1 - max) * escala   <=   1
        // Un presupuesto POR CANAL tambien evita el recorte, pero tine el aporte (da mas margen al azul
        // y desatura): por eso es un escalar.
        //
        // LA MAGNITUD NO VIVE AQUI: es `pc.escala255` del kernel `field_gi.csh`
        // (`/organellium lumina escala 20|40|60|100`), para poder elegir el preset en la misma sesion.
        // Este shader pone el PRESUPUESTO (no cabe mas de lo que hay) y el TONO (el rebote lleva el
        // color de la luz que lo produce, no el promedio de todas).
        float hueco = clamp(1.0 - max(chosen.r, max(chosen.g, chosen.b)), 0.0, 1.0);
        // [DELTA] LUMINA 2.0 (2026-11-18, MEDIDO) **EL COLOR DEL REBOTE ES EL DE LA FUENTE, NO SU
        // PROMEDIO.** La difusion es una SUMA sobre vecinos, asi que en una sala con tres fuentes de
        // colores distintos el rebote sale GRIS (ambar + azul + rojo, la landmine 144 otra vez). Medido
        // en `sala` con el A/B en caliente: la GI ponia la sala en blanco -croma 0,555 -> 0,027- aunque
        // solo subiera la luma. Y no es que el rebote este mal: es que el rebote es una MAGNITUD, y el
        // tono es de la luz que la produce (la misma regla que el horneado, el far tier y la cola).
        //
        // LA REGLA: se difunde el BRILLO y se tinta con la CROMATICIDAD de la luz directa de esta misma
        // muestra (`chosen`), que es la de la fuente dominante de aqui. Donde no hay luz directa que
        // votar (sombra profunda sin transmitancia) el rebote va blanco: es un caso de borde y teñirlo
        // de lo que hubiera al lado seria inventar la fuente.
        float giLuma = dot(giVal, LUMA);
        float maxC = max(chosen.r, max(chosen.g, chosen.b));
        vec3 tonoLocal = (maxC > 0.02) ? (chosen / maxC) : vec3(1.0);
        vec3 giTintado = tonoLocal * giLuma;
        vec3 total = chosen + bounce + reboteFino + giTintado * hueco;
        // [DELTA] S5-P1a (2026-11-22) **SIN AUTORIDAD, EL RGB VIAJA SOLO CON LA LUZ DIRECTA DEL FAR
        // TIER.**
        //
        // El vertex SUMA este RGB a la luz de vanilla cuando el alfa es 0 (el canal aditivo, ver
        // `terrain.vsh`). Si aqui se dejase el `total`, el REBOTE y la GI entrarian por esa puerta y se
        // sumarian donde hoy no se ven: dos efectos nuevos, sin medir. Con `chosen` (que SIN autoridad
        // es exactamente la cola del far tier, porque sin cobertura el near tier vale 0) la puerta
        // lleva UNA sola cosa. (⌒‿⌒)
        if (outv.a == 0u) {
            total = chosen;
        }
        // [DELTA] P8-bis (2026-10-21): aqui YA NO se recorta la luz con la sombra de las entidades: la
        // aplica el VERTEX del terreno, con el atlas de 1 byte por BLOQUE (aqui era por muestra de
        // 2x2x2 => la silueta del mob salia gruesa). Mismo termino y misma semantica.
        outv.r = uint(clamp(total.r, 0.0, 1.0) * 255.0 + 0.5);
        outv.g = uint(clamp(total.g, 0.0, 1.0) * 255.0 + 0.5);
        outv.b = uint(clamp(total.b, 0.0, 1.0) * 255.0 + 0.5);
        // [DELTA] (2026-11-17, noche 3) LA AUTORIDAD: si alguna pieza de nuestro campo HABLA en esta
        // muestra (el horneado, la dinamica, el far tier o el rebote), la cobertura es 1 y el vertex
        // usa `propio` en vez de la luz de bloque de vanilla. Si no habla ninguna, se queda la del
        // horneado (0 => manda vanilla). Sin esto, la luz del far tier y el rebote -que solo entran
        // donde el near tier calla- quedarian dibujadas en el atlas pero invisibles en pantalla. (o_-)
        // [DELTA] LUMINA 2.0 P1: **NO SE REESCRIBE EL ALFA CUANDO EL HORNEADO YA HABLO.**
        //
        // Aqui se ponia `255` y despues `nivelDeBrillo255(total)`. Las dos versiones ROMPEN el
        // contrato: el brillo total YA lleva la sombra del horneado, asi que escribir su nivel hace
        // `esperado == mag` => la oclusion mediria 1 SIEMPRE y la sombra que el march de oclusion
        // calculo seria invisible (el defecto de "las sombras se perdieron completamente").
        // Donde el near tier tiene nivel, su alfa MANDA (es el nivel SIN sombra). Solo se escribe el
        // nivel donde no lo habia: far tier y rebote, que no pasan por el horneado. (x_x)
        // [DELTA] LUMINA 2.0 (2026-11-18, medido): **LA GI NO RECLAMA AUTORIDAD.**
        //
        // El nivel que se escribe aqui es la AUTORIDAD de la composicion (cuanta luz de vanilla se
        // sustituye por la nuestra). Escribirlo desde `total` hacia que la GI -que solo es un refino de
        // NUESTRA luz- se apropiara de muestras donde el horneado no manda: medido en la sala, donde la
        // linterna marina de vanilla ilumina todo, la GI reemplazaba un termino de nivel 15 por un refino
        // de nivel 1 y **OSCURECIA**. Y como subir la escala metia mas GI, la escalera salia INVERTIDA
        // (40 % mas claro que 100 %).
        //
        // La regla: la autoridad la dan las piezas que SON una luz (el horneado, la dinamica, el far
        // tier y el rebote); la GI se SUMA a lo que ya es nuestro y nunca sustituye a vanilla. Donde no
        // hay cobertura, manda vanilla y la GI calla (es el mismo contrato que su `permiso` en el
        // kernel: `baked.a != 0`).
        // [DELTA] S4-sexies-bis (2026-11-21) **LA AUTORIDAD LA DA LA LUZ DIRECTA, NO EL REBOTE.**
        //
        // MEDIDO con la autoridad entera sobre `totalSinGi` (chosen + bounce + reboteFino) en
        // `lejos-sombra2`: el parche AL AIRE subio a R-B +0,1059 (lo que se buscaba) y el TAPADO a
        // +0,0706 => el muro solo quitaba el 33 % del ambar. El relleno era el REBOTE (la difusion de
        // 24 frames que dobla esquinas), que sumaba su valor dentro de `totalSinGi` y asi RECLAMABA
        // autoridad en la sombra: `mix(vanilla=0, propio, 1)` = el rebote pintado como si fuera luz
        // directa. Con la autoridad proporcional de antes no se veia porque el alfa salia al 3 %.
        //
        // LA REGLA: la autoridad se reclama por la luz DIRECTA (`chosen`: el horneado o el far tier).
        // El rebote y el rebote fino se SUMAN a esa luz (van dentro de `outv.rgb`), y en la sombra,
        // donde no hay directa, no hay autoridad que reclamar: la sombra se queda sombra. (x_x)
        // [DELTA] S4-sexies-quater (2026-11-21) **EL UMBRAL DE AUTORIDAD NO PUEDE SER EL RUIDO.**
        //
        // MEDIDO en `lejos-sombra2`: con el umbral en 0,5/255 el parche TRAS el muro quedaba igual de
        // ambar que el del aire (R-B +0,098 contra +0,106; 3,7 % de sombra). El instrumento
        // (`gain=-100`) decia que detras del muro el gather "vio y aporto": la fuga DIRECTA del far
        // tier ahi vale ~0,0039 (1/255, la celda de 8 no resuelve el muro), y con el umbral en
        // 0,5/255 esa fuga bastaba para reclamar autoridad ENTERA => el REBOTE (que si rodea el muro)
        // se pintaba encima como si fuera luz directa. La sombra desaparecia.
        //
        // LA REGLA: reclamar autoridad exige una luz directa que se VEA (> 3/255). Por debajo de eso
        // manda vanilla (que ahi es 0), y el rebote no tiene autoridad que usar: la sombra se queda
        // sombra. A 95 bloques la luz que llega al aire supera ese umbral de sobra (medido R-B +0,105).
        // (x_x)
        // [DELTA] S4-decies-bis (2026-11-21): aqui vivia `vec3 totalSinGi = chosen + bounce +
        // reboteFino;` de la regla PROPORCIONAL anterior, sin un solo consumidor (el alfa ya se decide
        // abajo por `chosen`). Un resto con nombre de ley es lo que hace que una puerta vieja siga
        // pasando: se borra. (o_-)
        // [DELTA] LUMINA PERF (2026-12-03): el alfa ya NO distingue "sin luz": es la cobertura
        // (255 en todo tile horneado). La cola reclama autoridad donde el near tier NO TIENE LUZ,
        // que se lee del RGB. (o_-)
        if (max(baked.r, max(baked.g, baked.b)) == 0u
                && dot(chosen, LUMA) > (3.0 / 255.0)) {
            outv.a = 255u;
        }

        imageStore(fieldB, texel, outv);
    }
}
