#version 450
#include "organellium_layout.glsl"

// [DELTA] C1c (2026-10-19): EL HORNEADO DEL CAMPO DE IRRADIANCIA, con los EMISORES REALES.
// [DELTA] C3 (2026-10-19): AMORTIZADO POR SECCION + FALLOFF LARGO CON FADE SUAVE.
// [DELTA] F0 (2026-10-19): EL ATLAS COMO ANILLO (la seccion de MUNDO manda, no la posicion en la caja).
// [DELTA] 2026-10-19: LA ESQUINA DE LA OCLUSION (supercover): la luz ya no se cuela por las aristas.
// Ver docs/plans/luz-vigente.md (Batch 1 C1c / Batch 2 C3 / F0).
//
// QUE HACE: escribe, para cada muestra del campo, la luz que llega de los bloques que emiten. Es el
// reemplazo del lightmap: en vez de una tabla 2D (nivelBloque, nivelCielo) que NO PUEDE llevar color (es
// 2D: aplica el mismo color a todas las posiciones con ese nivel), un volumen espacial con RGB.
//
// POR QUE ESTE SHADER EXISTE Y NO SE HACE EN EL FRAGMENT: el costo. Hoy el fragment paga, POR PIXEL Y
// POR FRAME, un fetch del lightmap + un march DDA + un loop de K fuentes. Aca el trabajo se paga POR
// MUESTRA Y POR CAMBIO (y la luz cambia poco) => el fragment queda con UN fetch.
//
// ---------------------------------------------------------------------------------------------
// [DELTA] C3: UN DISPATCH = UNA SECCION, Y SOLO SI ESTA SUCIA.
//
// El horneado original recorria el ATLAS ENTERO (131.072 muestras) TODOS los frames: ~28M iteraciones
// por frame para volver a escribir el mismo resultado (la luz cambia poco, y esa es la premisa de todo
// el plan). Con el falloff largo (ver abajo) ese costo deja de ser despreciable => el trabajo pasa a ser
// PROPORCIONAL A LO QUE CAMBIO: la CPU mantiene la lista de secciones sucias (un bloque colocado, una
// seccion nueva, la caja que se movio) y manda UN dispatch por seccion, con la seccion en un push
// constant. `gl_LocalInvocationID.x` reparte las 512 muestras de ESA seccion entre los 64 hilos.
//
// ---------------------------------------------------------------------------------------------
// [DELTA] F0: EL ATLAS COMO ANILLO (2026-10-19).
//
// EL PROBLEMA: el atlas estaba indexado por la posicion RELATIVA A LA CAJA. Al mover la caja (que
// sigue al jugador) hay que re-hornear las 256 secciones (0.53 s medidos) => durante medio segundo el
// atlas describe OTRA seccion => "la luz fluctua" y "se filtra luz cerca mio" (los dos reportes del
// General).
//
// EL ARREGLO: el slot del atlas pasa a ser el ANILLO de la seccion de MUNDO:
//     slot = ((sy & (BOX_Y-1)) * BOX_Z + (sz & (BOX_Z-1))) * BOX_X + (sx & (BOX_X-1))
// El anillo tiene periodo BOX => cada seccion del mundo cae SIEMPRE en el mismo slot => al mover la
// caja solo hay que re-hornear lo que cambia de verdad (la columna que entra y su halo), no las 256.
//
// POR QUE TOCA ESTE SHADER Y NO SOLO EL FRAGMENT: el bucle de emisores y el march de oclusion
// trabajan en coordenadas RELATIVAS A LA CAJA. Con el anillo TODAS las coordenadas pasan a ser de
// MUNDO (seccion de mundo, bloque de mundo) y el indice del atlas sale del ANILLO. La seccion que se
// hornea llega por el push constant (no se deduce de nada): asi la CPU decide QUE seccion es y el
// shader solo la hornea.
//
// EL ESPEJO EN JAVA (que tiene que ser EXACTO): `VoxelOccupancyBuffer.ringSlot` (el slot),
// `VoxelOccupancyBuffer.solidRel` (la oclusion) y `OrganelliumField.referenceChecksum` (la referencia
// de CPU que compara la sonda). Si divergen, la luz cae en la seccion equivocada.
//
// ---------------------------------------------------------------------------------------------
// [DELTA] C3: EL FALLOFF ES UN FADE LARGO, NO UN DIAMANTE DE 15 BLOQUES.
//
// MEDIDO (reportado por el General): "alejarme unos pocos chunks de las fuentes de luz hace que
// desaparezca; deberia tener mucha mas distancia y dar un fade elegante". El falloff de vanilla
// (`nivel - distancia` manhattan) vale CERO a 15 bloques => la luz muere a un chunk y no hay fade: hay
// un corte. El nuevo es `(nivel/15) * (1 - d/R)^2` con R = el ALCANCE (el mismo radio que el jugador
// configura para la luz dinamica) => llega al doble o al triple, y llega a CERO de forma cuadratica
// (en el borde el valor es ~0,1% => no se ve el corte).
//
// POR QUE NO 1/d^2 (que seria lo fisico): con 1/d^2 una antorcha de nivel 15 seguiria aportando a 100
// bloques, y eso no es Minecraft. El alcance acotado mantiene la luz LOCAL (que es la identidad visual
// del juego) y el fade cuadrado evita el corte. Es un INTERCAMBIO declarado, no un descuido.
//
// ARITMETICA ENTERA A PROPOSITO: la sonda compara el contenido de esta textura contra una referencia de
// CPU. Con enteros la comparacion es EXACTA (no por tolerancia) -- y la leccion #3 de L1 fue justo esa:
// "aritmetica distinta en los dos lados" hizo que la verificacion MIENTIERA con el transporte perfecto.
//
// COMO SE COMBINAN VARIOS EMISORES (y por que asi): la INTENSIDAD es el MAXIMO de los aportes (que es lo
// que hace vanilla: un bloque de luz tiene UN nivel, el mayor que le llega) y el COLOR es el promedio
// PESADO POR APORTE. Con dos antorchas iguales da una antorcha; con una antorcha y una lampara de mar da
// la mezcla, con la intensidad de la mas fuerte. Sumar intensidades daria un blanco saturado en cuanto
// hubiera dos luces cerca, que es justo lo que no queremos.
//
// QUE NO HACE TODAVIA (declarado, para que nadie crea que esta):
//   - NO REBOTA (GI = C4) y NO ESCRIBE EL CANAL DE CIELO (C2). El canal A va en 0.
//   - NO conoce las fuentes DINAMICAS (antorcha en mano, proyectiles): esas van aparte (D1), porque no
//     estan en el mundo y por lo tanto no pueden estar en un horneado.

layout (local_size_x = 64) in;

// El campo. R8G8B8A8_UINT: bytes EXACTOS de ida y vuelta. Un `rgba8` (unorm) metia floats en el camino
// de verificacion, y ahi no queremos redondeos de ningun tipo.
//
// [DELTA] P2 (2026-10-20): HAY DOS IMAGENES.
//   A (`fieldA`) = el campo HORNEADO (el de siempre). Lo escribe este compute y lo lee la sonda
//       [FieldProbe] para compararlo contra la referencia de CPU.
//   B (`fieldB`) = el COMPOSITO: A + la luz DINAMICA (la antorcha en la mano, los mobs). Lo escribe
//       este compute (copiando A) y despues el splat (`field_splat.csh`) le suma la parte dinamica.
//   El VERTEX lee B (la misma textura que antes, el mismo sampler, el mismo codigo de muestreo).
//   POR QUE DOS Y NO UNA: el splat necesita LEER lo horneado (para sumarle) sin tocarlo => dos
//   imagenes. Con una sola, la luz dinamica se acumularia frame a frame.
layout (binding = 0, rgba8ui) uniform writeonly uimage2D fieldA;
layout (binding = 1, rgba8ui) uniform writeonly uimage2D fieldB;

// Los emisores por seccion (SectionEmitters): [count, u0, u1, u0, u1, ...] con UINTS_PER_SECTION = 17.
// OJO (F0): el indice de este buffer es el ANILLO de la seccion de MUNDO, no la posicion en la caja.
layout (std430, binding = 2) readonly buffer EmitterData {
    uint emitters[];
};

// La grilla de ocupacion (VoxelOccupancyBuffer): la MISMA que lee el DDA del terrain.fsh, leida del
// SSBO. Mismo contenido, dos vistas (el fragment no puede leer storage buffers; el compute si).
// OJO (F0): tambien por ANILLO.
layout (std430, binding = 3) readonly buffer OccupancyData {
    uint words[];
};

// [DELTA] C3 + F0: QUE seccion de MUNDO se hornea en este dispatch, el ALCANCE de la luz (en bloques)
// y la ORIGEN DE LA CAJA en secciones de mundo.
// OJO: el nombre del bloque (`pc`) es lo que se usa en el cuerpo. No se puede llamar `sample` a nada
// (palabra reservada de GLSL, costo 1 corrida) ni `out`.
// POR QUE LA CAJA VIAJA EN EL PUSH CONSTANT (y no se deduce): la caja puede moverse entre el frame que
// encola el horneado y el dispatch => si el shader la deduciera, hornearia la seccion equivocada. Con
// la caja explicita, el compute DESCARTA (return) la seccion que ya no esta en la caja.
layout (push_constant) uniform BakePush {
    // [DELTA] S5-V10 (2026-11-23) **LAS COORDENADAS SON `int`, NO `uint`.**
    //
    // El Java manda `putInt` (mismos 4 bytes) y aqui se hacia `int(pc.secX)`. Para una seccion
    // NEGATIVA (p. ej. -3 = 0xFFFFFFFD) la conversion `int(uint)` es **INDEFINIDA en GLSL** cuando el
    // valor no cabe en `int`: el driver puede devolver un numero enorme positivo. Entonces
    // `boxRel = sec - org` se sale de la caja y el horneado DESCARTA la seccion en silencio.
    //
    // MEDIDO en la planicie de 16 antorchas: solo las 4 con `x>0, z>0` tenian tile
    // (`maxTileLuma=0,51`); las otras 12 lo tenian a CERO y el instrumento de dispatch ni siquiera
    // corria para ellas. Y como la caja se mueve con el jugador, el octante "positivo" se mueve con
    // ella: la luz se apagaba por zonas SEGUN CAMINAS. Declarar `int` elimina la conversion. (x_x)
    int secX;
    int secY;
    int secZ;
    int range;
    int orgX;
    int orgY;
    int orgZ;
    uint pad;
    // [DELTA] LUMINA 2.0 P3 (2026-11-18): 1 = la oclusion de cada emisor es el CONO de 5 rayos
    // (`orgTransmitenciaCono255`), 0 = la linea central sola (el camino de antes, para el A/B).
    // Va en el push constant y NO en una constante de compilacion para que el A/B sea una corrida y
    // no un recompilado (y para que el espejo de CPU sepa cual de los dos caminos comparar).
    uint pad2;
    // [DELTA] S5-B1 (2026-11-23): 1 = pre-pase de vecinas (default); 0 = recorrer las 27 siempre
    // (el camino viejo, para el A/B en caliente sin recompilar). (o_-)
    uint filtrar;
    // [DELTA] LUMINA PERF (2026-12-02): **CUANTOS GRUPOS DE TRABAJO HORNEA ESTA SECCION.**
    //
    // MEDIDO (`fuego-tope`/`fuego-cono-off`): una seccion densa costaba 20-45 ms de TARJETA. La
    // causa no era la ley: era que el dispatch era `(1,1,1)`, o sea UN grupo de 64 hilos para las
    // 4.096 muestras. La seccion entera se horneaba en SERIE sobre 1 de las 10 unidades de la
    // tarjeta (5 % de ella). Con este numero, el bucle de muestras se reparte entre N grupos.
    // Java manda EL MISMO numero en el dispatch: si divergen, quedarian muestras sin escribir.
    uint bakeWg;
} pc;


// [DELTA] P2 (2026-10-20): LA OCLUSION, EL ANILLO Y EL LAYOUT DEL ATLAS, en un include COMPARTIDO.
//
// POR QUE (el include y no una copia): el splat de la luz dinamica (`field_splat.csh`) tiene que
// ocluir EXACTAMENTE igual que el horneado; si divergen, la luz de la antorcha en la mano se ve
// distinta de la de la antorcha colocada. Y la sonda [FieldProbe] compara contra una referencia de
// CPU (`VoxelOcclusion.occluded`): son tres copias que tienen que decir lo mismo.
//
// [DELTA] S5-V (2026-11-23): aqui SOLO se usa el bit 1 (emisores). La opacidad estricta NO se activa
// en el horneado: si una seccion se horneara mientras su rejilla no esta barrida, saldria NEGRA y no
// se rehornearia sola. El horneado sigue con la politica de siempre; el que necesita la duda
// resuelta es el que pinta cada frame (bloom y splat). (o_-)
// [DELTA] S5-V34 (2026-11-24): EL HORNEADO NO LEE EL BUFFER DE VALIDEZ. La validez existe
// para el slot RECICLADO y su politica es "un no lo se no deja pasar luz", pero en el
// horneado el sello de Java ya impide encolar una seccion cuyo dato es de otra: aqui solo
// podia RESTAR luz, y en silencio. Ademas, declarado y sin usar, glslang lo elimina del
// SPIR-V y el numero de descriptores deja de cuadrar con el bind de Java (pipeline sin
// crear => campo muerto sin log). Sin el define, el include no declara el bloque. (x_x)
#include "organellium_occlusion.glsl"
// [DELTA] LUMINA 2.0 P10b-1 (2026-11-18): EL TINTE DEL CRISTAL. El albedo por bloque llega como 5o
// descriptor (binding 4) y su alfa 254 marca las celdas de color: sin esto el cristal solo atenuaria,
// que es lo que ya hace vanilla.
#define ORG_ALBEDO_BINDING 4
#include "organellium_tinte.glsl"

// [DELTA] P4-fix (2026-10-20): EL TOPE DE EMISORES POR SECCION = 32 (era 8). Con 8, una seccion que
// ya tenia 8 emisores no admitia mas => una antorcha nueva en esa seccion NUNCA entraba en la lista
// => su luz no existia. El Java (SectionEmitters.MAX_PER_SECTION) y estas dos constantes tienen que
// decir lo MISMO: 1 (count) + 2 x 32 = 65 uints por seccion.
const uint EMITTER_UINTS = 129u;   // [DELTA] S5-P1: 1 + 2*64 (SectionEmitters: 32 puntuales + 32 extendidos)
const uint MAX_EMITTERS = 64u;      // [DELTA] S5-P1: PUNTUAL_MAX + EXTENDIDO_MAX

// [DELTA] S5-B1 (2026-11-23): el bitmask de vecinas que pueden alcanzar la seccion. Va a nivel
// GLOBAL porque GLSL no admite `shared` en un ambito anidado (medido: `'shared' : not allowed in
// nested scope`); el contenido se reinicia al principio de cada dispatch. (o_-)
shared uint vecinasOk;

void main() {
    // [DELTA] F0: la seccion de MUNDO que se hornea y la origen de la CAJA (secciones de mundo).
    ivec3 sec = ivec3(pc.secX, pc.secY, pc.secZ);
    ivec3 org = ivec3(pc.orgX, pc.orgY, pc.orgZ);
    ivec3 boxRel = sec - org;
    if (boxRel.x < 0 || boxRel.x >= BOX_X || boxRel.y < 0 || boxRel.y >= BOX_Y
            || boxRel.z < 0 || boxRel.z >= BOX_Z) {
        return;                       // la caja se movio entre el frame y este dispatch: ya no aplica
    }
    int range = pc.range;
    if (range < 4) {
        range = 4;
    }
    if (range > 64) {
        range = 64;
    }

    // Cuantos anillos de secciones hay que mirar (y marcar sucios) para que NINGUN emisor dentro del
    // alcance quede afuera. Un sample del borde de la seccion + `range` bloques => (range + 15) / 16
    // secciones de distancia.
    int nb = (range + 15) / 16;
    if (nb < 1) {
        nb = 1;
    }
    if (nb > 4) {
        nb = 4;
    }

    // [DELTA] P1 (2026-10-20): EL FALLOFF ES EL DE VANILLA (el nivel baja 1 por bloque).
    //
    // EL FALLOFF VIEJO era `(nivel/15) * (1 - d/R)^2` con `R` = el radio del jugador (16..48): la luz
    // vivia hasta 48 bloques con un radio que NO es el de vanilla, y el halo de un cambio de bloque
    // eran 125 secciones (16 frames de latencia, el reporte "la luz tarda 1 s").
    //
    // EL NUEVO: el alcance de un emisor es su NIVEL (una antorcha 14 => 14 bloques, la lava 15 => 15),
    // y el brillo cae linealmente con la distancia: `i255 = (nivel - d) * 255 / nivel`. Es EXACTAMENTE
    // la curva de vanilla (nivel 14 en la fuente, 13 a un bloque, 0 a 14) y el tope `range` (15) solo
    // recorta. Con esto el halo de un cambio cae a 27 secciones (~4 frames).
    //
    // `range` (el push constant) es el TOPE del alcance, no el radio: el radio lo pone el nivel.
    // ESPEJO EN JAVA: `OrganelliumField.referenceChecksum` (la referencia de CPU que compara la
    // sonda). Si divergen, la sonda [FieldProbe] da DESAJUSTES y el transporte pareceria roto.
    //
    // (el falloff viejo necesitaba un denominador `15*R^2`; el de vanilla es lineal y no lo usa).

    // [DELTA] F0: el slot del atlas es el ANILLO de la seccion de MUNDO (mismo slot para la misma
    // seccion de mundo, siempre). El TILE se sigue calculando igual que antes.
    uint slot = uint(orgRingSlot(sec));
    if (slot >= SLOTS) {
        return;
    }

    // [DELTA] S5-B1 (2026-11-23): EL PRE-PASE DE VECINAS. (⌒‿⌒)
    //
    // QUE ARREGLA: el bucle de muestras recorria las (2nb+1)^3 = 27 secciones vecinas POR CADA UNA
    // de las 4.096 muestras, aunque 26 de ellas no tuvieran ningun emisor que alcanzara la seccion.
    // Eso es trabajo que NO depende de cuantas luces hay: depende del tamano de la caja. MEDIDO en
    // `y20.log`: 8.000 secciones y solo 335 con emisores (el 96 % sin emisor propio).
    //
    // COMO: UNA vez por dispatch (no por muestra), cada hilo prueba una vecina y anota en un bit si
    // ALGUN emisor suyo puede alcanzar el AABB de ESTA seccion. El bucle de muestras recorre solo
    // las vecinas marcadas. NO HAY TOPE y NO SE PIERDE NINGUN EMISOR: el criterio es exactamente el
    // mismo `dist < reach` que usa el bucle, pero medido a la distancia MINIMA del emisor al AABB
    // de la seccion (si esa distancia ya es >= reach, no puede alcanzar NINGUN bloque de aqui).
    //
    // CON nb > 1 (729 vecinas) no cabe en 32 bits: se dejan todas encendidas y no se filtra. El
    // regimen normal es nb = 1 (range 15 => 27 vecinas). (o_-)
    if (gl_LocalInvocationID.x == 0u) {
        // [DELTA] S5-B1: con `filtrar == 0` (el brazo viejo del A/B) todas las vecinas quedan
        // encendidas y el bucle recorre las 27, como antes del pre-pase. (o_-)
        vecinasOk = (pc.filtrar == 0u || nb > 1) ? 0xFFFFFFFFu : 0u;
    }
    barrier();
    if (nb == 1 && pc.filtrar != 0u) {
        uint d = gl_LocalInvocationID.x;
        if (d < 27u) {
            int dx = int(d % 3u) - 1;
            int dz = int((d / 3u) % 3u) - 1;
            int dy = int(d / 9u) - 1;
            ivec3 nsec = sec + ivec3(dx, dy, dz);
            ivec3 nrel = nsec - org;
            if (nrel.x >= 0 && nrel.x < BOX_X && nrel.y >= 0 && nrel.y < BOX_Y
                    && nrel.z >= 0 && nrel.z < BOX_Z) {
                uint nslot = uint(orgRingSlot(nsec));
                uint count = min(emitters[nslot * EMITTER_UINTS], MAX_EMITTERS);
                ivec3 secMin = sec * 16;
                ivec3 secMax = secMin + 15;
                for (uint e = 0u; e < count; e++) {
                    uint u0 = emitters[nslot * EMITTER_UINTS + 1u + e * 2u];
                    uint u1 = emitters[nslot * EMITTER_UINTS + 2u + e * 2u];
                    int level = int((u0 >> 12) & 15u);
                    int reach = min(level, range);
                    if (reach <= 0) {
                        continue;
                    }
                    bool extendido = ((u1 >> 24) & 1u) != 0u;
                    ivec3 ep = nsec * 16 + ivec3(int(u0 & 15u),
                            int((u0 >> 4) & 15u), int((u0 >> 8) & 15u));
                    int dmin;
                    if (extendido) {
                        // [DELTA] LUMINA PERF (2026-12-02): **UN VOLUMEN TAMBIEN SE DESCARTA POR
                        // DISTANCIA.** Antes esta rama no existia ("su AABB puede estar mas cerca que
                        // su punto y decodificarlo seria duplicar la ley") y por eso un lago de lava
                        // marcaba como alcanzables las 27 vecinas SIEMPRE: el emisor que fluctua era
                        // el unico sin criba. La caja DA una cota inferior exacta: si su distancia
                        // MINIMA al AABB de la seccion ya es >= reach, ningun bloque de aqui la
                        // alcanza. Mismo criterio que el punto, misma ley, cero luz perdida. (o_-)
                        uint aabb = (u0 >> 16u) & 0xFFFu;
                        ivec3 base4 = ep & ivec3(~3);
                        ivec3 boxMin = base4 + ivec3(int(aabb & 3u), int((aabb >> 2u) & 3u),
                                int((aabb >> 4u) & 3u));
                        ivec3 boxMax = base4 + ivec3(int((aabb >> 6u) & 3u), int((aabb >> 8u) & 3u),
                                int((aabb >> 10u) & 3u));
                        ivec3 ddL = max(max(secMin - boxMax, boxMin - secMax), ivec3(0));
                        dmin = int(sqrt(float(ddL.x * ddL.x + ddL.y * ddL.y + ddL.z * ddL.z)));
                    } else {
                        ivec3 dd = max(max(secMin - ep, ep - secMax), ivec3(0));
                        dmin = int(sqrt(float(dd.x * dd.x + dd.y * dd.y + dd.z * dd.z)));
                    }
                    if (dmin < reach) {
                        atomicOr(vecinasOk, 1u << d);
                        break;      // con UNA que alcance, la vecina entra
                    }
                }
            }
        }
    }
    barrier();

    // Las muestras de ESTA seccion, repartidas entre los 64 hilos del grupo.
    // [DELTA] LUMINA PERF (2026-12-02): LAS MUESTRAS SE REPARTEN ENTRE `pc.bakeWg` GRUPOS.
    //
    // Antes `s` empezaba en `gl_LocalInvocationID.x` y saltaba de 64 en 64: UN solo grupo hacia las
    // 4.096 muestras en serie (64 por hilo). Ahora cada grupo toma su franja y salta `64 * grupos`,
    // asi que el reparto es exhaustivo y sin solapes: cada muestra la escribe UN hilo. (o_-)
    uint grupos = max(1u, pc.bakeWg);
    for (uint s = gl_WorkGroupID.x * 64u + gl_LocalInvocationID.x;
            s < SAMPLES_PER_SECTION; s += grupos * 64u) {
        int lx = int(s & uint(LATTICE_MASK));
        int lz = int((s >> uint(LATTICE_LOG)) & uint(LATTICE_MASK));
        int ly = int((s >> uint(2 * LATTICE_LOG)) & uint(LATTICE_MASK));

        // [DELTA] (2026-11-14) LA MUESTRA CUBRE `SAMPLE_STEP` BLOQUES (1 hoy): se usa la esquina (el
        // bloque de menor coordenada). El espacio es de MUNDO: la seccion que se hornea mas el indice
        // de la muestra dentro de ella.
        ivec3 blk = sec * 16 + ivec3(lx, ly, lz) * SAMPLE_STEP;

        uint sumW = 0u;
        uint sumR = 0u;
        uint sumG = 0u;
        uint sumB = 0u;
        uint maxW = 0u;
    // EL COLOR de la fuente que mas aporta (ver el comentario del bucle).
    uint colMax = 0u;
    // [DELTA] LUMINA 2.0 P10b-1 (2026-11-18): EL TINTE DEL CAMINO DE LA FUENTE QUE MANDA (1,1,1 =
    // sin cristal). Se calcula solo cuando una fuente pasa a ser la que mas aporta.
    vec3 tinteMax = vec3(1.0);
    // [DELTA] LUMINA 2.0 P1 (2026-11-18): EL NIVEL SIN OCLUSION, que hasta hoy se calculaba (`w`
    // abajo) y se TIRABA. Viaja en el ALFA del atlas: con el, la composicion del terreno sabe que
    // brillo daria esta muestra SI no hubiera sombra (`curva(nivel/15)`, la tabla de vanilla) y el
    // resto -la oscuridad- es lo que aporta el march de oclusion. Sin canal nuevo. (o_-)
    uint maxNivel = 0u;
        // [DELTA] P8 (2026-10-21): LA COBERTURA DEL NEAR TIER (el alfa del atlas).
        // 1 = HAY un emisor dentro del alcance de esta MUESTRA (este la gobierna: su sombra es la
        // verdad, muestra a muestra). 0 = el near tier calla aqui (no hay emisor que alcance) =>
        // el far tier (y el rebote) pueden hablar (la cola de la luz que viene de lejos).
        // OJO: la cobertura se marca ANTES del test de oclusion: un emisor tapado por un muro
        // SIGUE estando dentro del alcance => el near tier sigue siendo la autoridad (=> el muro
        // tapa). Si se marcara despues, un muro dejaria la muestra "sin cobertura" => el far tier
        // entraria => LA LUZ ATRAVESARIA EL MURO (el bug que se acaba de arreglar).
        uint covered = 0u;

        // La luz CRUZA los bordes de seccion: una antorcha a un bloque del borde ilumina la seccion vecina.
        // Por eso se recorren los (2nb+1)^3 vecinos. Sin esto quedaria un corte recto de luz en cada borde.
        for (int dy = -nb; dy <= nb; dy++) {
            for (int dz = -nb; dz <= nb; dz++) {
                for (int dx = -nb; dx <= nb; dx++) {
                    // [DELTA] S5-B1 (2026-11-23): si el pre-pase vio que esta vecina no alcanza la
                    // seccion, no se recorre: sus emisores no aportan a NINGUNA muestra de aqui. (⌒‿⌒)
                    if (nb == 1) {
                        int d = (dy + 1) * 9 + (dz + 1) * 3 + (dx + 1);
                        if ((vecinasOk & (1u << uint(d))) == 0u) {
                            continue;
                        }
                    }
                    ivec3 nsec = sec + ivec3(dx, dy, dz);
                    ivec3 nrel = nsec - org;
                    if (nrel.x < 0 || nrel.x >= BOX_X || nrel.y < 0 || nrel.y >= BOX_Y
                            || nrel.z < 0 || nrel.z >= BOX_Z) {
                        continue;       // la seccion vecina esta FUERA de la caja: no hay dato
                    }
                    uint nslot = uint(orgRingSlot(nsec));
                    // [DELTA] S5-V34 (2026-11-24) **LA VALIDEZ NO BLOQUEA EL HORNEADO.**
                    //
                    // MEDIDO en la planicie: el registro tiene las 16 antorchas (slot, seccion, nivel 14,
                    // validez 3 en el STAGING) y el buffer de emisores llega a la GPU con count=1 y
                    // u0=0xE090; y aun asi solo 4 tiles salen con luz y `vecinasOk` queda a CERO, que es
                    // lo que pasa cuando ESTA puerta dice que no. La validez es una optimizacion para el
                    // slot RECICLADO, y el sello de Java ya impide encolar una seccion cuyo dato es de
                    // otra: aqui solo puede restar luz, y en silencio (sin log, sin contador). (x_x)
                    // Si vuelve a hacer falta, que sea con un contador que diga cuantas secciones corta.
                    uint count = min(emitters[nslot * EMITTER_UINTS], MAX_EMITTERS);
                    for (uint e = 0u; e < count; e++) {
                        uint u0 = emitters[nslot * EMITTER_UINTS + 1u + e * 2u];
                        uint u1 = emitters[nslot * EMITTER_UINTS + 2u + e * 2u];
                        ivec3 ep = nsec * 16 + ivec3(int(u0 & 15u),
                                                    int((u0 >> 4) & 15u),
                                                    int((u0 >> 8) & 15u));
                        int level = int((u0 >> 12) & 15u);
                        // [DELTA] S5-P1 (2026-11-23): la marca de fuente extendida se lee AQUI (antes que
                        // la distancia) porque ahora decide COMO se mide: al VOLUMEN (AABB) si es medio,
                        // al PUNTO si es puntual. Antes se leia mas abajo, solo para el cono. (o_-)
                        bool extendido = ((u1 >> 24) & 1u) != 0u;
                        // [DELTA] P1 (2026-10-20): EL ALCANCE ES EL NIVEL DEL EMISOR (el de vanilla).
                        //
                        // Antes: `dist >= range` (el radio del jugador) y un falloff cuadratico. Ahora:
                        // el alcance real es `min(nivel, range)`: una antorcha (nivel 14) ilumina 14
                        // bloques y se apaga; el tope `range` (15) solo recorta (sirve para el A/B).
                        // OJO: `level == 0` no puede dividir => se descarta (no aporta nada).
                        int reach = level;
                        if (reach > range) {
                            reach = range;
                        }
                        if (reach <= 0) {
                            continue;
                        }
                        // [DELTA] P1-fix (2026-10-20): LA DISTANCIA ES CHEBYSHEV, NO MANHATTAN.
                        //
                        // POR QUE: en VANILLA el nivel de luz baja 1 por bloque en CUALQUIER direccion
                        // (la propagacion va a los 6 vecinos de cara y a las diagonales, con la regla de
                        // las celdas rozadas) => la luz de una antorcha es un CUBO, no un diamante.
                        // Con Manhattan (un diamante) la luz solo llegaba en los ejes: la lava alumbra
                        // el suelo de abajo pero las paredes de al lado quedan a oscuras => el
                        // reporte del General "la lava ilumina parcialmente".
                        // ESPEJO EN JAVA: `OrganelliumField.referenceChecksum` (mismo max).
                        // [DELTA] (2026-11-17, noche) **L1, EL DIAMANTE DE VANILLA, NO CHEBYSHEV.**
                        //
                        // Aqui estaba `max(|dx|,|dy|,|dz|)` (Chebyshev) y el charco salia un **CUADRADO
                        // de borde recto**: medido en el arnes, dos antorchas sobre nieve producian una
                        // banda rectangular de luz de 8-10 bloques de ancho con esquinas de 90 grados, que
                        // es el "parche" que se ve en el juego. La afirmacion del comentario anterior -"en
                        // vanilla la luz es un CUBO"- es FALSA: el motor de luz de Minecraft propaga a los
                        // **6 vecinos de cara**, un paso = un nivel, luego la iso-superficie es un
                        // OCTAEDRO: en un suelo llano, un DIAMANTE (|dx|+|dy|+|dz|). Con Chebyshev la luz
                        // llegaba 14 bloques en diagonal cuando vanilla llega 7 => cuadrados.
                        // Vanilla suaviza el resultado porque INTERPOLA el lightmap entre vertices; el
                        // diamante duro no se ve, el cuadrado si. (x_x)
                        //
                        // ESPEJO EN JAVA: `OrganelliumField.referenceChecksum` (misma suma).
                        // [DELTA] (2026-11-17, noche 5) **EUCLIDIANA, NO L1: EL CHARCO ES UN CIRCULO.**
                        // Reporte: "en los bordes tiene mas intensidad de forma desorganizada y la
                        // intensidad no es uniforme desde el centro... lo mas circular posible". Con L1
                        // el brillo a la MISMA distancia real cambia hasta un 30 % segun la direccion.
                        // La raiz es ENTERA (floor) para que el kernel y el espejo de CPU sigan
                        // comparandose byte a byte en `[FieldProbe]`; `sqrt` de un entero <= 588 es
                        // exacto en float. ESPEJO: `OrganelliumField.referenceChecksum`.
                        // [DELTA] S5-P1 (2026-11-23): LA DISTANCIA DE UN MEDIO ES AL VOLUMEN, NO AL PUNTO.
                        //
                        // La lava es un VOLUMEN: vanilla da 15 a todo su interior y baja 1 por bloque
                        // desde el BORDE del charco. Con la distancia al PUNTO (el representante de la
                        // celda) el centro de una celda de 4^3 quedaba a ~3 bloques => nivel ~11, y el
                        // lago se veia como rejilla de manchas (medido 22-11: alfa 147/255 = nivel 8,6
                        // con lava de 15). El AABB del volumen viaja en la parte alta de `u0`
                        // (SectionEmitters: 6 bits min + 6 bits max, coords 0..3 dentro de la celda).
                        // La distancia es la del punto a la CAJA (0 dentro), con la MISMA raiz entera que
                        // el resto para que la sonda [FieldProbe] siga comparando byte a byte. (⌒‿⌒)
                        int dist;
                        if (extendido) {
                            uint aabb = (u0 >> 16u) & 0xFFFu;
                            ivec3 base4 = ep & ivec3(~3);
                            ivec3 boxMin = base4 + ivec3(int(aabb & 3u),
                                                         int((aabb >> 2u) & 3u),
                                                         int((aabb >> 4u) & 3u));
                            ivec3 boxMax = base4 + ivec3(int((aabb >> 6u) & 3u),
                                                         int((aabb >> 8u) & 3u),
                                                         int((aabb >> 10u) & 3u));
                            ivec3 dd = max(max(boxMin - blk, blk - boxMax), ivec3(0));
                            int d2 = dd.x * dd.x + dd.y * dd.y + dd.z * dd.z;
                            dist = int(sqrt(float(d2)));
                        } else {
                            ivec3 d3 = blk - ep;
                            int d2 = d3.x * d3.x + d3.y * d3.y + d3.z * d3.z;   // `dot` entero no existe en GLSL 4.5
                            dist = int(sqrt(float(d2)));
                        }
                        if (dist >= reach) {
                            continue;
                        }
                        // [DELTA] P8 (2026-10-21): la cobertura se marca aqui (el emisor esta en
                        // el alcance de esta muestra) y ANTES de la oclusion (ver la nota de `covered`).
                        covered = 1u;
                        // [DELTA] P1 (2026-10-20): LA CURVA DE VANILLA: el nivel baja 1 por bloque.
                        //
                        // [DELTA] (2026-11-17) **Y EL NIVEL NO ES EL BRILLO**: aqui se escribia
                        // `w * 255 / reach`, o sea una rampa LINEAL en nivel, y el shader la usaba como
                        // BRILLO. La de vanilla no es lineal: su lightmap convierte nivel -> brillo con
                        // `notGamma(x) = x / (4 - 3x)` (`LightTexture` de Minecraft). MEDIDO en el arnes
                        // (2 antorchas sobre nieve, punto a 10 bloques): nuestro campo daba 0,27 lineal y
                        // vanilla 0,08 => el charco se veia **casi 3x mas grande y mas cremoso** de lo que
                        // debe. Con la misma curva: `255*w / (4*reach - 3*w)`. (x_x)
                        //
                        // [DELTA] (2026-11-17, noche 4) **EL DENOMINADOR ES 15, NO `reach`.** La fuente de
                        // vanilla (`build/_extract/.../LightTexture.java`) dice:
                        //     float f = nivel / 15.0F;  float f1 = f / (4.0F - 3.0F * f);
                        // o sea `notGamma(nivel/15)`. Con `4*reach - 3*w` el denominador era el NIVEL DEL
                        // EMISOR (14 para una antorcha) y el resultado salia ~15 % mas brillante que la
                        // tabla de vanilla. MEDIDO con el arnes (perfil RADIAL alrededor de una antorcha,
                        // ON - OFF en luma): el charco de 5 bloques estaba 0,109 MAS OSCURO que vanilla y
                        // a 1 bloque 0,027. Con 60 (=4*15) la curva es EXACTAMENTE la de vanilla.
                        // ESPEJO EXACTO: `OrganelliumField.referenceChecksum`.
                        uint w = uint(reach - dist);
                        uint den = 60u - 3u * w;            // 4*15 - 3*w (w <= 15 => den >= 15)
                        if (den == 0u) {
                            continue;
                        }
                        uint i255 = (w * 255u) / den;
                        if (i255 == 0u) {
                            continue;
                        }
                        // [DELTA] LUMINA PERF (2026-12-02): **SI NO PUEDE GANAR, NO SE MARCHA.**
                        //
                        // Lo que se escribe al final es `maxW` (la intensidad es el MAXIMO de los
                        // aportes) y el color de ESA fuente: `sumW` solo se usa como "hay luz". La
                        // transmision del march solo puede BAJAR el aporte (`tr/255 <= 1`), asi que
                        // un candidato con `i255 <= maxW` no puede mejorar el resultado ni aunque su
                        // rayo salga limpio. El march es lo caro; esto lo salta.
                        //
                        // ES EXACTO, y tambien para `maxNivel` (`w` crece con `i255`, asi que el
                        // descartado no puede tener mas nivel que el que ya manda) y para `covered`
                        // (se marca arriba, antes de este corte). (o_-)
                        //
                        // Y ES ADAPTATIVO: cuanto mas iluminada esta la muestra, antes llega a un
                        // `maxW` alto y mas candidatos se saltan. Un lago de lava satura a la
                        // primera; una antorcha sola en un pasillo no descarta casi nada.
                        if (i255 <= maxW) {
                            continue;
                        }
                        // [DELTA] C1b: OCLUSION. Se prueba DESPUES del falloff: si el aporte ya es 0, el
                        // march seria trabajo tirado. Es lo que hace que una antorcha NO ilumine a traves
                        // de la pared.
                        // [DELTA] 2026-10-19 (noche): EL MARCH VA DEL EMISOR A LA MUESTRA.
                        // POR QUE (medido en la escena "cueva"): el DDA por ejes NO es simetrico: la
                        // celda que visita depende de desde donde se arranca. Marchando desde la
                        // MUESTRA (que esta DENTRO de un bloque solido) la primera celda visitada es
                        // la del propio bloque => el bloque se tapa a si mismo => el SUELO nunca se
                        // ilumina (medido: la pared si se ilumina, el suelo sale a 0). Marchando desde
                        // el EMISOR la celda visitada es la de AIRE => el bloque recibe la luz que le
                        // llega a su superficie, y un muro de verdad (una celda solida en medio del
                        // camino) sigue tapando => no se cuela luz por las paredes.
                        // ESPEJO: `VoxelOcclusion.occluded` (Java) con los MISMOS extremos.
                        // [DELTA] (2026-11-14) LA TRANSMITANCIA, NO EL BOOLEANO. ESPEJO de
                        // `OrganelliumField.referenceChecksum`: el producto es entero (0..255) y se
                        // aplica DESPUES del falloff. Un cubo lleno devuelve 0 (la luz muere); una
                        // losa devuelve 128 (la mitad); una capa de nieve, casi todo. (o_O)
                        // el nivel SE GUARDA ANTES de la transmitancia: es el "sin sombra" (o_-)
                        maxNivel = max(maxNivel, w);
                        // [DELTA] LUMINA 2.0 P3 (2026-11-18): LA PENUMBRA, Y DONDE ES CIERTA.
                        //
                        // `pc.pad2`: 0 = nunca (A/B), 1 = solo FUENTES EXTENDIDAS (el default), 2 =
                        // todas (el experimento que hay que poder medir).
                        //
                        // La marca del bit 24 de `u1` la pone el CPU para lava y fuego: son un MEDIO
                        // CONTINUO, su tamano es de bloques, y un cono de un bloque es su penumbra de
                        // verdad. La llama de una antorcha mide ~0,15 bloques => su penumbra es
                        // SUB-BLOQUE y este campo tiene 1 muestra por bloque: dibujarla seria un
                        // engaño que se ve borroso. (o_-)
                        // `extendido` ya se leyo arriba (decide la distancia); aqui solo decide el cono.
                        bool usaCono = (pc.pad2 >= 2u) || (pc.pad2 == 1u && extendido);
                        uint tr = usaCono
                                ? orgTransmitenciaCono255(ep, blk, org, pc.pad != 0u)
                                : orgTransmitencia255(ep, blk, org, pc.pad != 0u);
                        if (tr == 0u) {
                            continue;
                        }
                        i255 = i255 * tr / 255u;
                        if (i255 == 0u) {
                            continue;
                        }
                        // [DELTA] LUMINA 2.0 (2026-11-18): **EL COLOR NO SE PROMEDIA: ES EL DE LA FUENTE
                        // QUE MAS APORTA.**
                        //
                        // MEDIDO con la escena `sala` (tres fuentes de colores distintos en una sala de 11
                        // bloques): el compuesto crudo salia (0,31/0,31/0,24), o sea BLANCO. La causa era
                        // este promedio: ambar (255,200,120) + azul de alma (120,200,255) + rojo de
                        // redstone (255,60,60) dan una media gris. El color se perdia en el HORNEADO, antes
                        // de que la GI tocara nada -y por eso la sala se "blanqueaba" al encenderla: solo
                        // subia la magnitud de un valor que ya era gris-.
                        //
                        // Es el MISMO defecto que se corrigio en la rejilla lejana (`orgTonoLuz` /
                        // `field_ladder.csh`: "al alejarme se van a naranja todas") y la MISMA regla que ya
                        // usaba la luz dinamica del splat (`if (i255 > best)`): manda la fuente que MAS
                        // aporta. El promedio no es fisica: dos luces de colores distintos no se mezclan en
                        // un color intermedio en la superficie que iluminan.
                        sumW += i255;
                        if (i255 > maxW) {
                            maxW = i255;
                            colMax = u1;
                            // [DELTA] LUMINA 2.0 P10b-1 (2026-11-18): EL TINTE DEL QUE MANDA.
                            //
                            // Se paga SOLO cuando esta fuente pasa a ser la que mas aporta (unas
                            // pocas veces por muestra) y solo donde `tr > 0` (la luz llega). Es el
                            // cristal que hay entre el emisor y esta muestra: rojo, azul, verde.
                            tinteMax = orgTinteRayo(ep, blk, org);
                        }
                    }
                }
            }
        }

        uint r = 0u;
        uint g = 0u;
        uint b = 0u;
        if (sumW > 0u) {
            // La intensidad es el MAXIMO aporte y el COLOR el de ESA fuente (ver el bucle).
            // [DELTA] P10b-1: y ese color pasa por el TINTE del camino (1,1,1 si no hay cristal).
            // El tinte se aplica EN PUNTO FIJO (0..255) para no meter floats en un camino que es
            // entero de punta a punta y que la sonda compara al bit.
            uint tr0 = uint(tinteMax.r * 255.0 + 0.5);
            uint tg0 = uint(tinteMax.g * 255.0 + 0.5);
            uint tb0 = uint(tinteMax.b * 255.0 + 0.5);
            r = (maxW * (colMax & 255u)) / 255u;
            g = (maxW * ((colMax >> 8) & 255u)) / 255u;
            b = (maxW * ((colMax >> 16) & 255u)) / 255u;
            r = (r * tr0) / 255u;
            g = (g * tg0) / 255u;
            b = (b * tb0) / 255u;
        }

        // [DELTA] (2026-11-14) EL TEXEL DEL TILE: `ly * LATTICE + lx`, como el splat y la subida.
        //
        // EL BUG (medido el 2026-11-14 por el reporte del General: "la luz de bloque se ve rara, con
        // sombras random, como partida y como si no saliera del bloque; la dinamica se ve excelente"):
        // aqui habia `ly * 8 + lx`, un 8 de la epoca de la rejilla de 8 muestras. La rejilla paso a 16
        // (1 muestra por bloque) y este shader se quedo atras: escribia en la columna `8*ly + lx` de un
        // tile de 256 columnas. Como el vertex, el splat y la subida LEEN/ESCRIBEN en `16*ly + lx`:
        //   - para ly <= 8 el muestreo leia OTRA muestra (una permutacion de la rejilla por ALTURA),
        //   - para ly >= 9 leia columnas (136..255) que el horneado NUNCA escribio => negro,
        // y el resultado se ve como bandas de 16 bloques con luz corrida y manchas negras.
        // La dinamica se salvaba porque `field_splat.csh` SI usa `LATTICE`.
        // Gate: `FieldTileIndexTest` exige la MISMA formula en los cuatro sitios (textual).
        int tileX = orgTileX(int(slot), TILES_PER_ROW);
        int tileY = orgTileY(int(slot), TILES_PER_ROW);
        ivec2 texel = ivec2(tileX * TILE_W + ly * LATTICE + lx, tileY * TILE_H + lz);

        // A = 0: la visibilidad de cielo todavia no se hornea (C2).
        //
        // [DELTA] P2 (2026-10-20): se escribe en LAS DOS imagenes. A es el campo horneado (el que
        // compara la sonda); B es el composito que lee el vertex. El splat (`field_splat.csh`) le
        // suma despues la luz dinamica => B = A + dinamica, sin acumular nada de un frame a otro
        // (el splat reescribe B entero cada frame).
        //
        // [DELTA] P8 (2026-10-21): EL ALFA ES LA COBERTURA DEL NEAR TIER (0 o 255). No es "cielo":
        // es la marca de autoridad POR MUESTRA que el composito respeta (el near tier manda
        // muestra a muestra; el far tier y el rebote, que son de CELDA de 8 bloques, solo hablan
        // donde el near tier calla). ESPEJO EXACTO: `OrganelliumField.referenceChecksum` (la sonda
        // compara el alfa tambien: `t.a << 24`).
        //
        // [DELTA] LUMINA 2.0 P1 (2026-11-18): EL ALFA PASO A SER EL NIVEL (0..15 escalado a 0..255).
        // `nivel > 0` ES "hay un emisor que alcanza" (== la cobertura de antes), asi que no se perdia
        // nada: el far tier y el rebote siguen callando donde el near tier tiene nivel. (o_-)
        //
        // [DELTA] LUMINA PERF (2026-12-03) **Y ESO ROMPIO LA AUTORIDAD: EL ALFA VUELVE A SER LA
        // COBERTURA (255).**
        //
        // MEDIDO en la partida del General ("las luces estaticas sumamente lentas"): el vertex
        // calcula `cobertura = suma(w * m.a)` y `orgPesoDueno(cobertura)` decide si manda LUMINA o
        // la luz de BLOQUE DE VANILLA. Con el alfa = nivel, una muestra horneada SIN luz (nivel 0)
        // tenia alfa 0 => cobertura 0 => **manda vanilla**, y vanilla vive en el lightmap de la
        // MALLA, que tarda segundos (`[rebuild] p50=4615 ms`). Al quitar una antorcha el campo
        // apagaba en 0 frames, pero como el nivel caia a 0 el shader cambiaba de dueno justo
        // entonces y ensenaba la luz VIEJA de la malla. El circulo vicioso: apagar la luz cedía el
        // mando a la copia lenta.
        //
        // La marca correcta es "esta muestra se horneo" (255), no "cuanta luz tiene". Es ademas la
        // semantica que YA usaban `field_blur` ("el .a es la COBERTURA"), `field_gi` (`a != 0`) y el
        // gather del far tier. El nivel se sigue leyendo del RGB (que ya lleva la intensidad).
        // Donde la seccion NO se horneo el tile queda a 0 y manda vanilla (contrato de R2: sin
        // agujeros negros). (x_x)
        uvec4 value = uvec4(r, g, b, 255u);
        imageStore(fieldA, texel, value);
        imageStore(fieldB, texel, value);
    }
}
