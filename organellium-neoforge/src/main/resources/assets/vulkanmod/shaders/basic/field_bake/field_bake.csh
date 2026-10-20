#version 450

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
layout (binding = 0, rgba8ui) uniform writeonly uimage2D fieldImage;

// Los emisores por seccion (SectionEmitters): [count, u0, u1, u0, u1, ...] con UINTS_PER_SECTION = 17.
// OJO (F0): el indice de este buffer es el ANILLO de la seccion de MUNDO, no la posicion en la caja.
layout (std430, binding = 1) readonly buffer EmitterData {
    uint emitters[];
};

// La grilla de ocupacion (VoxelOccupancyBuffer): la MISMA que lee el DDA del terrain.fsh, leida del
// SSBO. Mismo contenido, dos vistas (el fragment no puede leer storage buffers; el compute si).
// OJO (F0): tambien por ANILLO.
layout (std430, binding = 2) readonly buffer OccupancyData {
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
    uint secX;
    uint secY;
    uint secZ;
    uint range;
    uint orgX;
    uint orgY;
    uint orgZ;
    uint pad;
} pc;

const int ORG_SLOT_WORDS = 128;

// Las constantes van ANTES de las funciones que las usan: GLSL exige declaracion antes de uso y el error
// que da es `undeclared identifier` sobre la constante, no sobre la funcion. (Medido: costo 1 corrida.)
const uint SLOTS = 256u;
const uint SAMPLES_PER_SECTION = 512u;
const uint EMITTER_UINTS = 17u;
const uint MAX_EMITTERS = 8u;

const int BOX_X = 8;
const int BOX_Y = 4;
const int BOX_Z = 8;

// Media resolucion: 8 muestras por eje de seccion => 1 muestra cada 2 bloques. No es un compromiso: es
// la resolucion EFECTIVA del smooth lighting de vanilla, que promedia 4 voxeles por vertice.
const int LATTICE = 8;

// Atlas 2D (1024 x 128 texeles). El vendor no tiene texturas 3D y no hacen falta: la grilla de L1 ya es
// un atlas 2D y el shader ya sabe calcular el tile desde la posicion. Un tile = los 8 cortes de 8x8 de
// la seccion, puestos en fila (por eso TILE_W = 64 y TILE_H = 8).
const int TILE_W = 64;
const int TILE_H = 8;
const int TILES_PER_ROW = 16;

/**
 * EL ANILLO: el slot del atlas de una seccion de MUNDO.
 *
 * <p>ESPEJO EXACTO de `VoxelOccupancyBuffer.ringSlot` (Java) y de `orgRingSlot` del include
 * `organellium_field.glsl` (que usa el fragment y el vertex). La mascara exige que las cajas sean
 * POTENCIAS DE 2 (hoy 8/4/8). Si los tres lados divergen, la luz cae en la seccion equivocada: el
 * sintoma es "la luz esta corrida", que se diagnostica mal.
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
 * <p>POR QUE NO UN `>>` A SECAS: el desplazamiento a la derecha de un entero con signo depende de la
 * implementacion en GLSL, y en Java es aritmetico (floor). El mundo tiene coordenadas NEGATIVAS (el
 * Y bajo 0, el X/Z al oeste del origen) => los dos lados tienen que dar la MISMA seccion o la
 * oclusion lee la seccion de al lado (y la luz se corre un bloque).
 */
int orgSectionOf(int blockCoord) {
    return (blockCoord >= 0) ? (blockCoord >> 4) : -(((-blockCoord) + 15) >> 4);
}

/**
 * Solidez de un bloque, en coordenadas DE MUNDO. ESPEJO EXACTO de `orgSolid` del terrain.fsh (mismo
 * orden de bits: idx = (y << 8) | (z << 4) | x) y de `VoxelOccupancyBuffer.solidRel`.
 * Fuera de la caja = sin dato = NO ocluye (mejor que ocluir de mas).
 *
 * <p>`org` es la origen de la CAJA en secciones de mundo: sin ella no se puede saber si el bloque cae
 * dentro de la caja (y el slot del anillo tampoco se puede calcular).
 */
bool solidRel(ivec3 blk, ivec3 org) {
    ivec3 wsec = ivec3(orgSectionOf(blk.x), orgSectionOf(blk.y), orgSectionOf(blk.z));
    ivec3 rel = wsec - org;
    if (rel.x < 0 || rel.x >= BOX_X || rel.y < 0 || rel.y >= BOX_Y || rel.z < 0 || rel.z >= BOX_Z) {
        return false;                 // fuera de la caja: sin dato => NO ocluye
    }
    int slot = orgRingSlot(wsec);
    int idx = (((blk.y - wsec.y * 16) << 8) | ((blk.z - wsec.z * 16) << 4) | (blk.x - wsec.x * 16));
    uint w = words[slot * ORG_SLOT_WORDS + (idx >> 5)];
    return (w & (1u << (idx & 31))) != 0u;
}

/**
 * March de oclusion de A a B, TODO EN ENTEROS (y en coordenadas DE MUNDO).
 *
 * <p>POR QUE ENTERO Y NO EL MARCH EN FLOATS DEL terrain.fsh: la sonda compara este horneado contra una
 * referencia de CPU y con floats la comparacion seria una TOLERANCIA. La leccion #3 de L1 fue exactamente
 * esa: aritmetica distinta en los dos lados => la verificacion miente con el transporte perfecto.
 *
 * <p>POR QUE NO SE MUESTREAN LOS EXTREMOS: arranca a 1 bloque del origen y termina a 1 del destino =>
 * un bloque solido no se sombrea a si mismo (mismo criterio que el DDA del terreno).
 *
 * <p>[DELTA] 2026-10-19: EL HUECO DE LA ESQUINA (CERRADO). El walk por ejes es un "sparse" (visita
 * una celda por paso): cuando DOS ejes cruzan en el MISMO paso, la recta pasa EXACTAMENTE por la
 * arista y las DOS celdas que la recta solo roza (la de al lado en X y la de al lado en Y) NO se
 * visitan. Con dos paredes que se encuentran en una esquina, la luz se colaba por ese hueco diagonal
 * y el bloque de al otro lado quedaba iluminado (el reporte del General: "no produce sombra incluso
 * si la encierro en bloques").
 *
 * <p>EL ARREGLO (supercover con la regla de Minecraft): cuando el paso avanza DOS o TRES ejes, se
 * comprueban tambien las celdas ROZADAS (la celda de salida con UN eje avanzado). Si DOS de ellas
 * estan solidas, la luz NO pasa: es la regla de vanilla ("la luz no se cuela en diagonal entre dos
 * bloques opacos"). Con UNA sola rozada solida la luz SI pasa (si no, un cuerpo sobre el suelo
 * bloquearia toda la luz diagonal y la escena quedaria a oscuras).
 *
 * <p>POR QUE ESTA REGLA Y NO "CUALQUIER ROZADA SOLIDA BLOQUEA": con esa regla, una antorcha sobre el
 * suelo no iluminaria en diagonal (las celdas del suelo se rozarian) => la luz dying en las cuatro
 * direcciones. Es la misma razon por la que vanilla exige DOS vecinos opacos para tapar la diagonal.
 *
 * <p>ESPEJO OBLIGATORIO: `VoxelOcclusion.occluded` (Java, que es el que usa `OrganelliumField` como
 * referencia de CPU) hace EXACTAMENTE esto, en el MISMO orden. Si divergen, la sonda [FieldProbe] da
 * DESAJUSTES y el transporte pareceria roto cuando lo que esta mal es el espejo.
 */
bool occluded(ivec3 a, ivec3 b, ivec3 org) {
    int dx = b.x - a.x;
    int dy = b.y - a.y;
    int dz = b.z - a.z;
    int adx = abs(dx);
    int ady = abs(dy);
    int adz = abs(dz);
    int steps = max(adx, max(ady, adz));
    if (steps <= 1) {
        return false;                 // demasiado cerca para que algo se interponga
    }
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
        // [DELTA] 2026-10-19: la celda DE LA QUE SE SALE. Se necesita para las celdas rozadas
        // (la de salida con UN eje avanzado) cuando el paso avanza dos o tres ejes a la vez.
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
        if (solidRel(ivec3(px, py, pz), org)) {
            return true;
        }
        // [DELTA] 2026-10-19: LA ESQUINA. Si el paso avanzo dos o tres ejes, la recta paso por una
        // arista (o por un punto) y hay celdas que SOLO rozó. Con dos de ellas solidas, la luz no
        // pasa (la regla de vanilla para la diagonal).
        int mov = (mx ? 1 : 0) + (my ? 1 : 0) + (mz ? 1 : 0);
        if (mov >= 2) {
            bool gx = false;
            bool gy = false;
            bool gz = false;
            if (mx) {
                gx = solidRel(ivec3(px, oy, oz), org);
            }
            if (my) {
                gy = solidRel(ivec3(ox, py, oz), org);
            }
            if (mz) {
                gz = solidRel(ivec3(ox, oy, pz), org);
            }
            // [DELTA] 2026-10-19: LA ESQUINA, POR DIAGONAL (la regla de vanilla). ESPEJO EXACTO de
            // `VoxelOcclusion.occluded` (Java): si uno de los dos cambia, la sonda [FieldProbe] da
            // desajustes. Ver alli el POR QUE de "por diagonal" y no "cualquier par".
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
                return true;
            }
        }
    }
    return false;
}

void main() {
    // [DELTA] F0: la seccion de MUNDO que se hornea y la origen de la CAJA (secciones de mundo).
    ivec3 sec = ivec3(int(pc.secX), int(pc.secY), int(pc.secZ));
    ivec3 org = ivec3(int(pc.orgX), int(pc.orgY), int(pc.orgZ));
    ivec3 boxRel = sec - org;
    if (boxRel.x < 0 || boxRel.x >= BOX_X || boxRel.y < 0 || boxRel.y >= BOX_Y
            || boxRel.z < 0 || boxRel.z >= BOX_Z) {
        return;                       // la caja se movio entre el frame y este dispatch: ya no aplica
    }
    int range = int(pc.range);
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

    // Las 512 muestras de ESTA seccion, repartidas entre los 64 hilos del grupo.
    for (uint s = gl_LocalInvocationID.x; s < SAMPLES_PER_SECTION; s += 64u) {
        int lx = int(s & 7u);
        int lz = int((s >> 3) & 7u);
        int ly = int((s >> 6) & 7u);

        // La muestra cubre 2x2x2 bloques: se usa la esquina (el bloque de menor coordenada). El espacio
        // es de MUNDO: la seccion que se hornea mas el indice de la muestra dentro de ella.
        ivec3 blk = sec * 16 + ivec3(lx * 2, ly * 2, lz * 2);

        uint sumW = 0u;
        uint sumR = 0u;
        uint sumG = 0u;
        uint sumB = 0u;
        uint maxW = 0u;

        // La luz CRUZA los bordes de seccion: una antorcha a un bloque del borde ilumina la seccion vecina.
        // Por eso se recorren los (2nb+1)^3 vecinos. Sin esto quedaria un corte recto de luz en cada borde.
        for (int dy = -nb; dy <= nb; dy++) {
            for (int dz = -nb; dz <= nb; dz++) {
                for (int dx = -nb; dx <= nb; dx++) {
                    ivec3 nsec = sec + ivec3(dx, dy, dz);
                    ivec3 nrel = nsec - org;
                    if (nrel.x < 0 || nrel.x >= BOX_X || nrel.y < 0 || nrel.y >= BOX_Y
                            || nrel.z < 0 || nrel.z >= BOX_Z) {
                        continue;       // la seccion vecina esta FUERA de la caja: no hay dato
                    }
                    uint nslot = uint(orgRingSlot(nsec));
                    uint count = min(emitters[nslot * EMITTER_UINTS], MAX_EMITTERS);
                    for (uint e = 0u; e < count; e++) {
                        uint u0 = emitters[nslot * EMITTER_UINTS + 1u + e * 2u];
                        uint u1 = emitters[nslot * EMITTER_UINTS + 2u + e * 2u];
                        ivec3 ep = nsec * 16 + ivec3(int(u0 & 15u),
                                                    int((u0 >> 4) & 15u),
                                                    int((u0 >> 8) & 15u));
                        int level = int((u0 >> 12) & 15u);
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
                        // La DISTANCIA es Manhattan (la forma de la luz de MC: un diamante, no una
                        // esfera) y el alcance es el del emisor (P1).
                        int dist = abs(blk.x - ep.x) + abs(blk.y - ep.y) + abs(blk.z - ep.z);
                        if (dist >= reach) {
                            continue;
                        }
                        // [DELTA] P1 (2026-10-20): LA CURVA DE VANILLA: el nivel baja 1 por bloque =>
                        // `i255 = (nivel - d) * 255 / nivel` (lineal, entera, determinista).
                        uint w = uint(reach - dist);
                        uint i255 = w * 255u / uint(reach);
                        if (i255 == 0u) {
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
                        if (occluded(ep, blk, org)) {
                            continue;
                        }
                        sumW += i255;
                        sumR += i255 * (u1 & 255u);
                        sumG += i255 * ((u1 >> 8) & 255u);
                        sumB += i255 * ((u1 >> 16) & 255u);
                        maxW = max(maxW, i255);
                    }
                }
            }
        }

        uint r = 0u;
        uint g = 0u;
        uint b = 0u;
        if (sumW > 0u) {
            // La intensidad es el MAXIMO aporte; el color es el promedio PESADO POR APORTE (ver arriba).
            r = (maxW * (sumR / sumW)) / 255u;
            g = (maxW * (sumG / sumW)) / 255u;
            b = (maxW * (sumB / sumW)) / 255u;
        }

        int tileX = int(slot) % TILES_PER_ROW;
        int tileY = int(slot) / TILES_PER_ROW;
        ivec2 texel = ivec2(tileX * TILE_W + ly * 8 + lx, tileY * TILE_H + lz);

        // A = 0: la visibilidad de cielo todavia no se hornea (C2).
        imageStore(fieldImage, texel, uvec4(r, g, b, 0u));
    }
}
