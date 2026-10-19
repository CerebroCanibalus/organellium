#version 450

// [DELTA] C1c (2026-10-19): EL HORNEADO DEL CAMPO DE IRRADIANCIA, con los EMISORES REALES.
// [DELTA] C3 (2026-10-19): AMORTIZADO POR SECCION + FALLOFF LARGO CON FADE SUAVE.
// Ver docs/plans/luz-vigente.md (Batch 1 C1c / Batch 2 C3).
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
// seccion nueva, la caja que se movio) y manda UN dispatch por seccion, con el slot en un push
// constant. `gl_LocalInvocationID.x` reparte las 512 muestras de ESA seccion entre los 64 hilos.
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
layout (std430, binding = 1) readonly buffer EmitterData {
    uint emitters[];
};

// La grilla de ocupacion (VoxelOccupancyBuffer): la MISMA que lee el DDA del terrain.fsh, leida del
// SSBO. Mismo contenido, dos vistas (el fragment no puede leer storage buffers; el compute si).
layout (std430, binding = 2) readonly buffer OccupancyData {
    uint words[];
};

// [DELTA] C3: QUE seccion se hornea en este dispatch + el ALCANCE de la luz (en bloques).
// OJO: el nombre del bloque (`pc`) es lo que se usa en el cuerpo. No se puede llamar `sample` a nada
// (palabra reservada de GLSL, costo 1 corrida) ni `out`.
layout (push_constant) uniform BakePush {
    uint slot;
    uint range;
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
 * Solidez de un bloque, en coordenadas RELATIVAS AL ORIGEN DE LA CAJA. ESPEJO EXACTO de `orgSolid` del
 * terrain.fsh (mismo orden de bits: idx = (y << 8) | (z << 4) | x) y de `VoxelOccupancyBuffer.solidRel`.
 * Fuera de la caja = sin dato = NO ocluye (mejor que ocluir de mas).
 */
bool solidRel(int bx, int by, int bz) {
    if (bx < 0 || by < 0 || bz < 0) {
        return false;
    }
    if (bx >= BOX_X * 16 || by >= BOX_Y * 16 || bz >= BOX_Z * 16) {
        return false;
    }
    int slot = ((((by >> 4) * BOX_Z) + (bz >> 4)) * BOX_X) + (bx >> 4);
    int idx = (((by & 15) << 8) | ((bz & 15) << 4) | (bx & 15));
    uint w = words[slot * ORG_SLOT_WORDS + (idx >> 5)];
    return (w & (1u << (idx & 31))) != 0u;
}

/**
 * March de oclusion de A a B, TODO EN ENTEROS.
 *
 * <p>POR QUE ENTERO Y NO EL MARCH EN FLOATS DEL terrain.fsh: la sonda compara este horneado contra una
 * referencia de CPU y con floats la comparacion seria una TOLERANCIA. La leccion #3 de L1 fue exactamente
 * esa: aritmetica distinta en los dos lados => la verificacion miente con el transporte perfecto.
 *
 * <p>POR QUE NO SE MUESTREAN LOS EXTREMOS: arranca a 1 bloque del origen y termina a 1 del destino =>
 * un bloque solido no se sombrea a si mismo (mismo criterio que el DDA del terreno).
 *
 * <p>QUE NO GARANTIZA: es un walk por ejes (avanza el eje cuyo acumulador cruzo), no un supercover
 * exacto => puede pasar por una esquina diagonal. Es DETERMINISTA (no parpadea: se hornea una vez), y
 * ese es el intercambio que se acepta a proposito.
 */
bool occluded(ivec3 a, ivec3 b) {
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
        accx += adx;
        accy += ady;
        accz += adz;
        if (accx >= steps) {
            px += sx;
            accx -= steps;
        }
        if (accy >= steps) {
            py += sy;
            accy -= steps;
        }
        if (accz >= steps) {
            pz += sz;
            accz -= steps;
        }
        if (solidRel(px, py, pz)) {
            return true;
        }
    }
    return false;
}

void main() {
    uint slot = pc.slot;
    if (slot >= SLOTS) {
        return;
    }
    int range = int(pc.range);
    if (range < 4) {
        range = 4;
    }
    if (range > 64) {
        range = 64;
    }

    // Cuantos anillos de secciones hay que mirar para que NINGUN emisor dentro del alcance quede afuera.
    // Un sample del borde de la seccion + `range` bloques => (range + 15) / 16 secciones de distancia.
    int nb = (range + 15) / 16;
    if (nb < 1) {
        nb = 1;
    }
    if (nb > 4) {
        nb = 4;
    }

    // Denominador del falloff, en enteros: `(nivel * (R-d)^2 * 255) / (15 * R^2)` => 0..255.
    uint den = uint(15 * range * range);

    // slot -> seccion: la MISMA formula que VoxelOccupancyBuffer.writeSlot en Java y que orgSolid del
    // terrain.fsh. Si divergen, la luz cae en la seccion equivocada y el sintoma es "la luz esta
    // corrida", que se diagnostica mal.
    int sx = int(slot) % BOX_X;
    int rest = int(slot) / BOX_X;
    int sz = rest % BOX_Z;
    int sy = rest / BOX_Z;

    // Las 512 muestras de ESTA seccion, repartidas entre los 64 hilos del grupo.
    for (uint s = gl_LocalInvocationID.x; s < SAMPLES_PER_SECTION; s += 64u) {
        int lx = int(s & 7u);
        int lz = int((s >> 3) & 7u);
        int ly = int((s >> 6) & 7u);

        // La muestra cubre 2x2x2 bloques: se usa la esquina (el bloque de menor coordenada). El espacio es
        // RELATIVO AL ORIGEN DE LA CAJA, que es el mismo en el que vienen los emisores.
        ivec3 blk = ivec3(sx * 16 + lx * 2, sy * 16 + ly * 2, sz * 16 + lz * 2);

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
                    int nsx = sx + dx;
                    int nsy = sy + dy;
                    int nsz = sz + dz;
                    if (nsx < 0 || nsx >= BOX_X || nsy < 0 || nsy >= BOX_Y || nsz < 0 || nsz >= BOX_Z) {
                        continue;
                    }
                    uint nslot = uint(((nsy * BOX_Z) + nsz) * BOX_X + nsx);
                    uint count = min(emitters[nslot * EMITTER_UINTS], MAX_EMITTERS);
                    for (uint e = 0u; e < count; e++) {
                        uint u0 = emitters[nslot * EMITTER_UINTS + 1u + e * 2u];
                        uint u1 = emitters[nslot * EMITTER_UINTS + 2u + e * 2u];
                        ivec3 ep = ivec3(nsx * 16 + int(u0 & 15u),
                                         nsy * 16 + int((u0 >> 4) & 15u),
                                         nsz * 16 + int((u0 >> 8) & 15u));
                        int level = int((u0 >> 12) & 15u);
                        // [DELTA] C3: FALLOFF LARGO. Manhattan (que es la forma de la luz de MC, un
                        // diamante y no una esfera) pero con fade cuadrado hasta `range` en vez del corte
                        // de vanilla en 15 bloques.
                        int dist = abs(blk.x - ep.x) + abs(blk.y - ep.y) + abs(blk.z - ep.z);
                        if (dist >= range) {
                            continue;
                        }
                        uint w = uint(range - dist);
                        uint i255 = uint(level) * w * w * 255u / den;
                        if (i255 == 0u) {
                            continue;
                        }
                        // [DELTA] C1b: OCLUSION. Se prueba DESPUES del falloff: si el aporte ya es 0, el
                        // march seria trabajo tirado. Es lo que hace que una antorcha NO ilumine a traves
                        // de la pared.
                        if (occluded(blk, ep)) {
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
