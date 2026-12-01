#version 450

// [DELTA] P5 (2026-10-20): EL FAR TIER REESCRITO COMO "GATHER" (el algoritmo del paper
// "Clustered voxel real-time global illumination", Ayerbe & Patow, CAG 2022).
//
// QUE CAMBIA RESPECTO A LA VERSION ANTERIOR (que era una DIFUSION sobre un grafo de celdas):
//
// 1. NO HAY ITERACION. La version anterior sumaba los 6 vecinos de la celda multiplicados por
//    att=0.94 => el factor por paso era 6*0.94 = 5,6 (>> 1) => LA ITERACION DIVERGIA => en pocos
//    frames todo el volumen se saturaba a 1 => el "transportado" valia ~0,45 en todas partes => el
//    VELO GRIS que seguia al jugador y las cuevas sin oscuridad. El paper NO itera: hace un GATHER.
//
// 2. NO HAY FUENTE NI APERTURA. El paper no usa "la fraccion abierta de la cara": usa la
//    VISIBILIDAD (una linea de Bresenham 3D entre el emisor y el destino). Aqui se usa el MISMO
//    march de oclusion del near tier (`occluded` del include compartido) => la luz no atraviesa
//    las paredes Y LA VISION ES LA MISMA QUE LA DEL NEAR TIER (una sola verdad).
//
// 3. EL FORM FACTOR ES FISICO (el del paper): cos1*cos2/(pi*d^2). Aqui se usa la cola 1/d^2
//    normalizada, multiplicada por el nivel del emisor (su radiancia) y por el `gain` (el knob que
//    decide cuanta luz transportada se ve; el paper lo tiene en unidades radiometricas).
//
// 4. NO LEE EL ATLAS DEL NEAR TIER. La version anterior si lo leia => heredaba los "tiles viejos"
//    del anillo (la causa de las fugas y de las luces incompletas). El gather usa SOLO los emisores
//    y la geometria => es INDEPENDIENTE del near tier => esa familia de bugs desaparece.
//
// 5. NO HAY MASCARA. No hay "tiles validos" que consultar: el gather no depende de que el near tier
//    haya horneado nada.
//
// EL ALCANCE: las celdas son de 8 bloques (16x8x16 = 128x64x128 bloques, la misma caja del near
// tier) y cada celda gathers los emisores de las 27 secciones vecinas (las que estan a +-2
// secciones = +-32 bloques). La luz que se recoge a mas de 15 bloques es la que el near tier NO
// cubre (su radio es el del emisor) => no hay doble cuenta.

layout (local_size_x = 64) in;

// La salida: el color y la intensidad de la luz transportada de cada celda.
layout (binding = 0, rgba8) writeonly uniform image2D farGather;
// La grilla de ocupacion (para la visibilidad).
layout (std430, binding = 1) readonly buffer OccupancyData {
    uint words[];
};
// La lista de emisores por seccion (posicion + nivel + color).
layout (std430, binding = 2) readonly buffer EmitterData {
    uint emitter[];
};

// La caja (en secciones de mundo) + la escala del form factor + el alcance maximo (en bloques).
// OJO: el bloque del push constant tiene que coincidir EXACTAMENTE con el espejo Java
// (`OrganelliumFarField.PUSH`): 9 palabras = 36 bytes, en este orden.
layout (push_constant) uniform FarPush {
    int orgSecX;
    int orgSecY;
    int orgSecZ;
    float gain;      // la escala del form factor (el knob de "cuanta luz transportada se ve")
    uint reach;      // el alcance maximo en bloques
    uint nearReach;  // el alcance REAL del near tier (en bloques): el gather arranca donde el near acaba
    uint pad0;       // el flag de oclusion ESTRICTA
    // [DELTA] P8 (2026-10-20): EL FAR TIER SOLO HABLA DE LA COLA.
    //   pad1 = 1 => el near tier es la UNICA autoridad dentro de su alcance (el muro tapa y la luz
    //           NO se cuela). 0 => el comportamiento viejo (el far compite con el near por el
    //           maximo => la luz atraviesa los muros).
    uint pad1;
    // [DELTA] S4-ter-bis (2026-11-21): EL RADIO DE BUSQUEDA EN SECCIONES (2..8). Estaba CABLEADO a 4
    // y el Java mandaba 6 sin que llegara: el log decia `busqueda=6` y el bucle miraba +-64 bloques.
    // ESPEJO: `OrganelliumFarField.BUSQUEDA`. (x_x)
    uint busqueda;
    // [DELTA] S5-P1c (2026-11-22): EL EXPONENTE DE LA COLA en centesimas (200 = alfa 2,0 = la ley
    // fisica de siempre). Viaja en el push porque es la perilla que decide CUANTO dura el resplandor y
    // se mide con la foto delante (`docs/plans/luz-campo-medio.md` 10.3). ESPEJO:
    // `OrganelliumFarField.ALFA`. (o_-)
    uint alfaFP;
} pc;

// La celda gruesa, el anillo y el atlas (compartidos con el composito).
#include "organellium_far.glsl"
// La oclusion (el march) y el anillo de las SECCIONES (compartidos con el horneado).
#include "organellium_occlusion.glsl"

// [DELTA] P5: EL TOPE DE EMISORES POR SECCION. Tiene que ser IGUAL que en Java
// (SectionEmitters.MAX_PER_SECTION = 32) y que en el horneado (field_bake.csh): 1 (count) + 2x32.
const uint EMITTER_UINTS = 129u;   // [DELTA] S5-P1: 1 + 2*64 (SectionEmitters: 32 puntuales + 32 extendidos)
const uint MAX_EMITTERS = 64u;      // [DELTA] S5-P1: PUNTUAL_MAX + EXTENDIDO_MAX
// [DELTA] S4-nonies: el alcance del far tier es el DOBLE del nivel del emisor (ver el filtro del bucle).
// ESPEJO: `OrganelliumFarField.ALCANCE_FACTOR` (la puerta de texto lo compara).
const float FAR_ALCANCE_FACTOR = 2.0;

void main() {
    int id = int(gl_GlobalInvocationID.x);
    if (id >= FAR_CELLS) {
        return;
    }
    ivec3 cellPos = farCellOf(id);
    ivec3 orgSec = ivec3(pc.orgSecX, pc.orgSecY, pc.orgSecZ);
    ivec3 orgCell = orgSec * 2;                    // la caja en celdas (2 celdas por seccion)
    ivec3 worldCell = orgCell + cellPos;
    int slot = farRingSlot(worldCell);
    ivec2 texel = farTexel(slot);

    // El CENTRO de la celda (en bloques de mundo): es el punto donde se evalua la luz que llega.
    ivec3 center = worldCell * 8 + 4;

    // [DELTA] P7 (2026-10-20): EL FAR TIER REDISEÃ‘ADO (la ley unica + el maximo).
    //
    // QUE CAMBIA Y POR QUE (los tres sintomas del General tienen la MISMA causa):
    //
    // 1. LA LEY. Antes el far tier usaba el form factor del paper (1/d^2) con un `gain` a ojo, y
    //    ADEMAS se saltaba los emisores que estaban a menos de `nearReach` (15 bloques) "para no
    //    hacer doble cuenta" con el near tier. Con eso: (a) el near tier se apagaba en 15 bloques y
    //    el far tier aparecia de golpe (un anillo = la costura), (b) las dos capas vivian en escalas
    //    distintas (la del near es 0..1 y la del far era 0..0.30 con un gain de 60) => al sumarlas se
    //    veian DOS LUCES. AHORA las dos capas usan LA MISMA LEY (`orgEmitterWeight`, en el include
    //    compartido): la curva de vanilla hasta el nivel del emisor y despues la cola (inversa del
    //    cuadrado NORMALIZADA en el borde) => el far tier continua exactamente donde el near tier se
    //    apaga, sin costura y en las MISMAS unidades.
    //
    // 2. EL MAXIMO, NO LA SUMA. El near tier toma el MAXIMO de los emisores (la ley de vanilla) y el
    //    color es el promedio ponderado. El far tier SUMABA => en un campo de lava (cientos de
    //    emisores) la suma se saturaba y pintaba el color del emisor a plena intensidad por toda la
    //    zona (la "alfombra roja" del General). Con el maximo, un campo de lava da la luz de UNA lava.
    //
    // 3. TODOS LOS EMISORES. Ya no se salta el rango cercano: el far tier calcula la MISMA ley que el
    //    near tier (toda la ley, no solo la cola) y el composito elige el MAXIMO de las dos capas =>
    //    la cola aparece donde el near tier ya no llega, y no hay doble cuenta.
    vec3 sum = vec3(0.0);          // el color acumulado (ponderado, para el promedio)
    float wsum = 0.0;              // la suma de los pesos (para el promedio)
    // [DELTA] S4-ter (2026-11-20) LOS CONTADORES DEL INSTRUMENTO (ver `pc.gain < 0`):
    //   vistos   = emisores que PASARON el filtro de nivel y de alcance (el bucle los miro)
    //   tapados  = de esos, los que la visibilidad corto (`tr == 0`)
    // Con esto una corrida dice CUAL de las tres ramas mata la luz, sin adivinar. (o_-)
    int vistos = 0;
    int tapados = 0;
    float maxW = 0.0;
    // [DELTA] S4-sexies-ter (2026-11-21): la DISTANCIA del emisor que MAS aporta. La ganancia del far
    // tier tiene que entrar CON la distancia (ver el `imageStore` del final). (o_-)
    float distMax = 0.0;
    // EL COLOR de la fuente que mas aporta (ver el comentario del bucle).
    uint colMax = 0u;              // el MAXIMO (la intensidad, como en vanilla)
    float reach = float(pc.reach);
    // [DELTA] P8 (2026-10-21): LA AUTORIDAD DEL NEAR TIER EN SU ALCANCE.
    //
    // EL BUG (el reporte del General del 2026-10-20: "encierre un cristal de luz y sigue
    // mostrando luz" y, la PISTA DEFINITIVA, "las ENTIDADES SI se oscurecen cuando bloqueo la luz,
    // los bloques NO"): el gather evaluaba la MISMA ley que el near tier (rama DIRECTA incluida)
    // para TODAS las distancias, y el composito elegia el MAXIMO de las dos capas. La del far tier
    // se evalua en el CENTRO de una celda de 8 bloques => su visibilidad es 8 veces mas gruesa que
    // la del near tier (que es POR MUESTRA, de 2 bloques) => en un sitio donde el near tier dice
    // "sombra" (el muro tapa) el far dice "hay luz" y GANA el maximo => LA LUZ ATRAVIESA EL MURO.
    // Las entidades no se ven afectadas porque usan el LIGHTMAP DE VANILLA (la oclusion la calcula
    // el servidor) => por eso el General ve "las entidades SI se oscurecen y los bloques NO": no es
    // que el near tier falle, es que el far tier lo PISA.
    //
    // EL ARREGLO: el near tier es la UNICA autoridad dentro de su alcance (su oclusion es de
    // bloque, la del far tier es de celda de 8) => la celda se marca como "tocada por el near tier"
    // y el composito IGNORA ahi el valor DIRECTO del far tier. FUERA de ese alcance el near tier
    // calla (0) => el far tier aporta la cola y el rebote.
    //
    // LA MARCA va en el ALFA del atlas (a = 1.0 = "el near tier calla aqui, el far tier manda";
    // a = 0.0 = "el near tier manda, no le pises"). EL RGB sigue siendo la ley completa: es la
    // MATERIA PRIMA del rebote (que transporta luz alrededor de una esquina), y ahi si tiene que
    // estar (el rebote lee el RGB, no el alfa).
    //
    // EL CORTE ES POR CELDA ENTERA: si el punto MAS CERCANO de la celda al emisor esta dentro del
    // alcance del near tier, la celda la manda el near tier. Con el centro, una celda a medio camino
    // se colaba con su valor (que es de la celda ENTERA) y pisaba al near tier justo en la zona que
    // este tiene que tapar.
    bool nearAuthority = false;    // el near tier tiene cobertura en esta celda
    // La seccion del centro: el rango de secciones que se mira.
    ivec3 csec = ivec3(orgSectionOf(center.x), orgSectionOf(center.y), orgSectionOf(center.z));

    // [DELTA] S4-ter (2026-11-20) **EL RADIO DE BUSQUEDA ES UNA CONSTANTE, Y SU DEFAULT ES 4.**
    //
    // ANTES era `-2..2` cableado en los tres bucles (125 secciones = +-32 bloques). MEDIDO: con la
    // cola borrada, la luz de una lava a 86 bloques daba R-B = 0,0000 aunque `reach` valiera 128,
    // porque el emisor **ni se miraba**. `reach` filtra DESPUES; lo que decide el alcance es este
    // bucle.
    //
    // 4 secciones = +-64 bloques alrededor de la celda. El coste: 9^3 = 729 secciones por celda en vez
    // de 5^3 = 125 (5,8x), pero la mayoria son un `continue` por caja (el rango util esta limitado a
    // BOX = 16 secciones) y el gather SOLO corre al anclar la caja o cuando cambia el mundo.
    //
    // [DELTA] S4-ter-bis (2026-11-21) **ESTE NUMERO VENIA DEL PUSH Y ESTABA CABLEADO: landmine 175.**
    //
    // MEDIDO: la corrida imprimia `busqueda=6` en `[far]` (el valor del Java) y la luz a 94 bloques
    // seguia en R-B = 0,0000 porque AQUI seguia valiendo 4 (+-64 bloques) => el emisor ni se miraba,
    // y el instrumento del gather tampoco lo veia. Ahora manda `pc.busqueda` (ESPEJO:
    // `OrganelliumFarField.BUSQUEDA`), acotado a 2..8. El valor efectivo sale en el log. (x_x)
    int busqueda = int(clamp(pc.busqueda, 2u, 8u));

    for (int dy = -busqueda; dy <= busqueda; dy++) {
        for (int dz = -busqueda; dz <= busqueda; dz++) {
            for (int dx = -busqueda; dx <= busqueda; dx++) {
                ivec3 sec = csec + ivec3(dx, dy, dz);
                ivec3 rel = sec - orgSec;
                if (rel.x < 0 || rel.x >= BOX_X || rel.y < 0 || rel.y >= BOX_Y
                        || rel.z < 0 || rel.z >= BOX_Z) {
                    continue;               // fuera de la caja: no hay dato
                }
                int eslot = orgRingSlot(sec);
                uint count = min(emitter[eslot * EMITTER_UINTS], MAX_EMITTERS);
                for (uint e = 0u; e < count; e++) {
                    uint u0 = emitter[eslot * EMITTER_UINTS + 1u + e * 2u];
                    uint u1 = emitter[eslot * EMITTER_UINTS + 2u + e * 2u];
                    ivec3 ep = sec * 16 + ivec3(int(u0 & 15u), int((u0 >> 4) & 15u),
                            int((u0 >> 8) & 15u));
                    int level = int((u0 >> 12) & 15u);
                    if (level <= 0) {
                        continue;
                    }
                    // [DELTA] S3 (2026-11-20) **EUCLIDEA, NO CHEBYSHEV: EL CHARCO ES UN CIRCULO.**
                    //
                    // Aqui estaba `max(|dx|,|dy|,|dz|)` (Chebyshev) "para que coincida con el near
                    // tier". Pero el near tier YA cambio a euclidea el 17-11 (`field_bake.csh`:
                    // "EUCLIDIANA, NO L1: EL CHARCO ES UN CIRCULO", `dist = int(sqrt(d2))`), asi que
                    // desde entonces las dos capas NO median lo mismo: el far tier dibujaba un
                    // CUADRADO de 8 bloques por celda y era lo que el General veia como "campo de
                    // irradiancia cuadrado feo" en cuanto la cola dejaba de taparlo.
                    //
                    // MEDIDO el 20-11 en `charco-cenital`: con Chebyshev los lados del charco son
                    // rectos y las esquinas se quedan cortas; la redondez no baja aunque la fuente sea
                    // el mismo cuadrado de 9x9. Es la MISMA ley que el horneado, ahora de verdad: un
                    // emisor emite en todas direcciones y su irradiancia cae con la distancia REAL.
                    // [DELTA] R1 (2026-11-24) **LA DISTANCIA ES DE VOLUMEN A VOLUMEN, NO DE CENTRO A PUNTO.**
                    //
                    // El horneado ya cambio el 23-11 (`field_bake.csh`, S5-P1): mide del punto a la CAJA del
                    // emisor (0 dentro de la lava) porque la lava es un VOLUMEN y vanilla da 15 a todo su
                    // interior. El far tier se quedo con `center - ep`, o sea centro de la CELDA de 8 contra el
                    // representante del emisor, con dos defectos: (a) una celda pegada al emisor cuenta como si
                    // estuviera a 8 bloques => el pozo empieza ya atenuado y el borde con el near tier (que es
                    // por bloque) no casa: escalon en el cruce; (b) el radio efectivo cambia +-4 bloques segun
                    // donde caiga la celda => la cola no es isotropa aunque la ley sea euclidea.
                    // La ley pasa a ser LA MISMA del horneado: distancia entre la CAJA de la celda y la CAJA del
                    // emisor, con la misma raiz entera. ESPEJO: `FarVolumenTest` (fija la FORMA de las dos
                    // copias). (x_x)
                    bool extendido = ((u1 >> 24) & 1u) != 0u;
                    ivec3 cellMin = center - ivec3(4);
                    ivec3 cellMax = center + ivec3(4);
                    ivec3 boxMin = ep;
                    ivec3 boxMax = ep;
                    if (extendido) {
                        uint aabb = (u0 >> 16u) & 0xFFFu;
                        ivec3 base4 = ep & ivec3(~3);
                        boxMin = base4 + ivec3(int(aabb & 3u), int((aabb >> 2u) & 3u),
                                               int((aabb >> 4u) & 3u));
                        boxMax = base4 + ivec3(int((aabb >> 6u) & 3u), int((aabb >> 8u) & 3u),
                                               int((aabb >> 10u) & 3u));
                    }
                    ivec3 dd = max(max(boxMin - cellMax, cellMin - boxMax), ivec3(0));
                    int d2 = dd.x * dd.x + dd.y * dd.y + dd.z * dd.z;
                    int dist = int(sqrt(float(d2)));
                    if (float(dist) > reach) {
                        continue;               // fuera del alcance
                    }
                    // [DELTA] S4-nonies (2026-11-21) **EL ALCANCE ES DEL EMISOR, NO SOLO DE LA CAJA.**
                    //
                    // MEDIDO por el General jugando (foto cenital de noche): una antorcha de REDSTONE
                    // (nivel 7) y una de ALMA (nivel 10) dejaban un halo grande y PLANO alrededor -mas
                    // brillante que el propio bloque- mientras su pozo real es de 7 y 10 bloques. La
                    // causa es la forma de la cola: `(1/level) * ((level-1)/d)^2` NORMALIZA por el nivel,
                    // asi que un emisor DEBIL tiene una cola RELATIVAMENTE mas larga, y con la rampa de
                    // ganancia (hasta 4x) se ve a 40 bloques.
                    //
                    // LA REGLA: la luz de un emisor no viaja mas alla del DOBLE de su propio alcance
                    // (nivel 7 => 14 bloques, nivel 15 => 30). Es la misma idea que vanilla (el nivel ES
                    // el alcance) con el margen que el borde necesita para no cortar en seco.
                    // ESPEJO: `OrganelliumFarField.ALCANCE_FACTOR` (puerta en `SinEscaleraTest`). (x_x)
                    if (float(dist) > float(level) * FAR_ALCANCE_FACTOR) {
                        continue;               // mas alla del doble de su propio alcance
                    }
                    // [DELTA] P8 (2026-10-20): LA AUTORIDAD DEL NEAR TIER EN SU RANGO.
                    //
                    // EL BUG (el reporte del General del 2026-10-20: "encierre un cristal de luz y
                    // sigue mostrando luz" y, la PISTA DEFINITIVA, "las ENTIDADES SI se oscurecen
                    // cuando bloqueo la luz, los bloques NO"): el gather evaluaba la MISMA ley que el
                    // near tier (rama DIRECTA incluida) para TODAS las distancias, y el composito
                    // elegia el MAXIMO de las dos capas. La del far tier se evalua en el CENTRO de
                    // una celda de 8 bloques => su visibilidad es 8 veces mas gruesa que la del near
                    // tier => en un sitio donde el near tier dice "sombra" (el muro tapa) el far dice
                    // "hay luz" y GANA el maximo => LA LUZ ATRAVIESA EL MURO. Las entidades no se
                    // ven afectadas porque usan el LIGHTMAP DE VANILLA (la oclusion la calcula el
                    // servidor) => por eso el General ve "las entidades SI se oscurecen y los bloques
                    // NO": no es que el near tier falle, es que el far tier lo PISA.
                    //
                    // EL ARREGLO: el near tier es la UNICA autoridad dentro de su alcance (su
                    // oclusion es de bloque, la del far tier es de celda de 8) => la celda se marca
                    // como "tocada por el near tier" y el composito IGNORA ahi el valor directo del
                    // far tier. FUERA de ese alcance el near tier calla (0) => el far tier aporta la
                    // cola y el rebote.
                    //
                    // LA MARCA va en el ALFA del atlas (a = 1.0 = "el near tier calla aqui, el far
                    // tier manda"; a = 0.0 = "el near tier manda, no le pises"). El RGB sigue
                    // siendo la ley completa: es la MATERIA PRIMA del rebote (que transporta luz
                    // alrededor de una esquina), y ahi si tiene que estar.
                    //
                    // EL CORTE ES POR CELDA ENTERA: si el punto MAS CERCANO de la celda al emisor
                    // esta dentro del alcance del near tier, la celda la manda el near tier. Con el
                    // centro, una celda a medio camino se colaba con su valor (que es de la celda
                    // ENTERA) y pisaba al near tier justo en la zona que este tiene que tapar.
                    int nearReachEmitter = min(level, int(pc.nearReach));
                    // [DELTA] S3 (2026-11-20): la MISMA metrica que arriba (euclidea). La cota del
                    // punto mas cercano de la celda al emisor es `dist - media diagonal` (la celda es
                    // de 8 bloques: sqrt(3)*4 ~ 6,9 => 7). Se redondea a la baja para no dejar ninguna
                    // celda sin marcar: aqui ser conservador significa "el near manda", que es el lado
                    // seguro (el otro deja pasar luz por el muro, que fue el bug del 20-10).
                    int distMin = max(dist - 7, 0);
                    if (distMin < nearReachEmitter) {
                        nearAuthority = true;      // aqui el near tier manda: no le pises
                    }
                    // [DELTA] P7: LA LEY UNICA (la del include compartido).
                    float w = orgEmitterWeightAlfa(level, dist, float(pc.alfaFP) / 100.0);
                    if (w <= 0.0) {
                        continue;
                    }
                    // La VISIBILIDAD: el MISMO march que el near tier => la luz no atraviesa las
                    // paredes y la vision es una sola verdad en todo el sistema.
                    // [DELTA] (2026-11-14) Y la MISMA atenuacion por medios bloques: el far tier es
                    // de celda de 8 bloques, asi que no puede resolver una losa, pero si respetar
                    // que la luz que cruza una no llega entera. (o_-)
                    // [DELTA] D1 (2026-11-20) **EL EMISOR NO SE HACE SOMBRA A SI MISMO.**
                    //
                    // EL DEFECTO (reporte del General, 20-11: "un lago de lava deja un cuadro de
                    // oscuridad raro y un campo de irradiancia cuadrado feo"): el march arranca DENTRO
                    // del bloque emisor, asi que el rayo de una lava del FONDO del lago cruza las otras
                    // lavas del propio lago => `tr = 0` => solo iluminan las del BORDE. El charco sale
                    // descentrado y del otro lado queda una banda oscura (la sombra del propio lago).
                    //
                    // LA REGLA: la luz sale de la SUPERFICIE del emisor. Si su bloque es OPACO (lava,
                    // glowstone, linterna marina) el rayo arranca UN BLOQUE ARRIBA. Un emisor de AIRE
                    // (antorcha, alma, linterna colgada) NO se toca: ya esta en el aire y subirlo le
                    // sumaria un bloque de distancia a todo su charco.
                    //
                    // Lo que NO cambia: un muro al lado del lago lo sigue tapando (su bloque es opaco y
                    // el rayo SI lo cruza); lo unico que deja de tapar es el CUERPO DEL EMISOR.
                    vistos++;
                    ivec3 epLuz = (opacidadRel(ep, orgSec) != 0) ? (ep + ivec3(0, 1, 0)) : ep;
                    uint tr = orgTransmitencia255(epLuz, center, orgSec, pc.pad0 != 0u);
                    if (tr == 0u) {
                        tapados++;
                        continue;
                    }
                    w *= float(tr) / 255.0;
                    if (w <= 0.0) {
                        continue;
                    }
                    // [DELTA] LUMINA 2.0 (2026-11-18): la MISMA regla que el horneado del near tier: el
                    // color es el de la fuente que MAS aporta, no el promedio (tres fuentes de colores
                    // distintos promediadas dan GRIS: medido en la escena `sala`). Si el near tier y el
                    // far tier no dicen lo mismo, la costura near/far se ve como un cambio de color.
                    if (w > maxW) {
                        maxW = w;
                        colMax = u1;
                        distMax = float(dist);
                    }
                    wsum += w;
                }
            }
        }
    }

    // [DELTA] P7 (2026-10-20): LA INTENSIDAD ES EL MAXIMO (la ley de vanilla) y el COLOR es el
    // promedio ponderado (idem) => MISMA formula que el near tier (`field_bake.csh`), y por tanto las
    // MISMAS unidades (0..1). El tope de 0.30 de la version anterior desaparece: con el maximo la
    // suma ya no se satura (la alfombra roja era la SUMA saturada, no el tope).
    vec3 col = (wsum > 1.0e-5)
            ? vec3(float(colMax & 255u), float((colMax >> 8) & 255u),
                    float((colMax >> 16) & 255u)) / 255.0
            : vec3(0.0);
    // [DELTA] P8 (2026-10-21): LA MARCA DE AUTORIDAD DEL NEAR TIER EN EL ALFA.
    //   pc.pad1 != 0 (exclusive ON, el fix): el alfa es 0.0 si el near tier manda en esta celda
    //   (el muro tapa: el far tier NO pisa) y 1.0 si el near tier calla (el far tier aporta la cola).
    //   pc.pad1 == 0 (exclusive OFF, comportamiento viejo): el alfa siempre es 1.0 => el far tier
    //   compite con el near tier por el maximo (la luz puede atravesar los muros, como antes).
    float farAlpha = (pc.pad1 != 0u) ? (nearAuthority ? 0.0 : 1.0) : 1.0;
    // [DELTA] S4-ter (2026-11-20) **EL ALFABETO DEL GATHER: `gain` NEGATIVO = instrumento.**
    //
    // POR QUE: con `gain=1000` la luz a 95 bloques seguia dando 0 y no habia forma de saber si el
    // emisor ni se miraba, si lo tapaba el rayo o si aportaba. Tres causas, tres canales:
    //   R = 1 -> el bucle MIRO algun emisor en alcance (nivel y distancia)
    //   G = 1 -> y TODOS los que miro estaban TAPADOS (`tr == 0`)
    //   B = 1 -> y alguno APORTO (`wsum > 0`)
    // Se lee con una foto normal (`gain=-16`): el splat lo mete en el composito y el suelo del
    // lago sale rojo, amarillo o cian segun la rama. (x_x)
    // [DELTA] S4-quinquies (2026-11-21) **SEGUNDO ALFABETO (`gain <= -100`): POR QUE UNA CELDA NO
    // LLEVA LUZ.** MEDIDO en `lejos-altura`: el suelo a 95 bloques se enciende (+0,0235 de R-B) y el
    // pad elevado 8 bloques a la MISMA distancia sale apagado. Tres causas posibles y tres canales:
    //   R = 1 -> el CENTRO de la celda cae dentro de un solido (el pad): el march acaba en piedra
    //   G = 1 -> el bucle MIRO algun emisor en alcance
    //   B = 1 -> y alguno APORTO (`wsum > 0`)
    // Si el pad sale MAGENTA (R+B) el problema es el composito; si sale ROJO (solo R) el problema es
    // que la celda del pad es solida y su valor es 0 por construccion. (x_x)
    if (pc.gain < 0.0) {
        if (pc.gain <= -100.0) {
            bool solido = opacidadRel(center, orgSec) != 0;
            imageStore(farGather, texel, vec4(solido ? 1.0 : 0.0,
                    vistos > 0 ? 1.0 : 0.0, wsum > 0.0 ? 1.0 : 0.0, 1.0));
            return;
        }
        imageStore(farGather, texel, vec4(vistos > 0 ? 1.0 : 0.0,
                (vistos > 0 && tapados == vistos) ? 1.0 : 0.0,
                wsum > 0.0 ? 1.0 : 0.0, 1.0));
        return;
    }
    // [DELTA] S4-sexies-ter (2026-11-21) **LA GANANCIA DEL FAR TIER ENTRA CON LA DISTANCIA.**
    //
    // MEDIDO en `charco-cenital` con `gain=16` aplicado PLANO: el perfil radial deja de caer (12-15
    // bloques a luma 0,222) y el iso-contorno de forma ya no encierra el charco: la plataforma entera
    // se ilumina igual. Es el "todo plano" de siempre, ahora por el extremo contrario.
    //
    // LA CAUSA: el far tier evalua la LEY ENTERA en el centro de la celda, y su tramo de cola arranca
    // en `dist = level` con un valor (1/level)*((level-1)/level)^2 = 0,058 para nivel 15, mientras el
    // horneado acaba en 0. Multiplicar ese escalon por 16 lo convierte en 0,93: un halo pegado a la
    // fuente.
    //
    // LA REGLA: la ganancia se aplica como una rampa que empieza donde TERMINA el near tier (1x en
    // `nearReach`) y llega al valor del knob a 2,5 veces ese radio. Asi el borde sigue siendo continuo
    // (no hay escalon que multiplicar) y a 40+ bloques manda el knob. ESPEJO del valor en el log:
    // `[far] ... gain=16.0 (rampa 15->37)`. (x_x)
    float ganancia = mix(1.0, pc.gain,
            smoothstep(float(pc.nearReach), float(pc.nearReach) * 2.5, distMax));
    imageStore(farGather, texel, vec4(col * maxW * ganancia, farAlpha));
}
