// [DELTA] P3 (2026-10-20): EL FAR TIER - EL GRAFO DE CELDAS (el "cluster" del paper).
//
// QUE ES: una segunda volumen de luz, COARSO (una celda de 8x8x8 bloques), que transporta la luz
// por el mundo. El near tier (2 bloques) dice "cuanta luz DIRECTA hay aqui"; el far tier dice "cuanta
// luz LLEGA aqui despues de rebotar" (la luz que dobla una esquina, que atraviesa un pasillo, que
// tiñe de color).
//
// POR QUE UN GRAFO Y NO UN "FLOOD" DE VANILLA: el flood de vanilla (el motor de luz del CPU) es un
// nivel entero por bloque con 15 de alcance. Nosotros hacemos un transporte CON COLOR, con la
// geometria como visibilidad (la "apertura" de cada cara) y con un presupuesto de energia (la
// atenuacion por celda). Es el "cluster graph" del paper "Clustered voxel real-time global
// illumination" (Ayerbe & Patow, CAG 2022).
//
// LA REJILLA: la MISMA caja que el near tier (128x64x128 bloques), pero en celdas de 8 bloques =>
// 16 x 8 x 16 = 2048 celdas. La celda gruesa es lo que hace el transporte barato: una celda lejana
// representa a 512 bloques del near tier.
//
// EL ANILLO: el slot de una celda es su posicion de MUNDO modulo la rejilla (como el del near tier)
// => al mover la caja no se invalida lo calculado: cada celda del mundo cae siempre en el mismo slot.
//
// OJO: este include lo usan el compute del far tier (`field_far.csh`) y el del composito
// (`field_splat.csh`): si divergen, la luz transportada aparece en el sitio equivocado.

// [DELTA] S4 (2026-11-20) **LA REJILLA DEL FAR TIER ES LA CAJA EN CELDAS: 32x8x32.**
//
// Antes eran 16x8x16 (la caja de 8x4x8 secciones = +-64). Con la caja del near tier a 16x4x16
// (S4, +-128) el far tier TIENE que cubrir las mismas secciones: si no, `orgCell + cell` cae fuera
// del anillo y `farRingSlot` devuelve el slot de OTRA celda del mundo (luz de otro sitio, sin error).
// 32 celdas x 8 bloques = 256 bloques de lado = +-128. (⌒‿⌒)
const int FAR_CELL_X = 32;
const int FAR_CELL_Y = 8;
const int FAR_CELL_Z = 32;
const int FAR_CELLS = FAR_CELL_X * FAR_CELL_Y * FAR_CELL_Z;   // 8192

// El atlas del far tier: 8192 texeles (128 x 64). Cada texel = una celda.
const int FAR_ATLAS_W = 128;
const int FAR_ATLAS_H = 64;

/**
 * La celda (en la rejilla) que le toca a un hilo. El dispatch es de 8192 hilos (128 workgroups de
 * 64) y el mapeo es: x = los 5 bits bajos, y = los 3 siguientes, z = los 5 de arriba.
 */
ivec3 farCellOf(int id) {
    // OJO con la Z: sin la mascara, `id >> 8` solo daba 0..15 y la mitad Z de la rejilla NUNCA se
    // computaba (y las celdas de la otra mitad leian el dato de su gemela). Con la mascara, el
    // mapa id <-> celda es una biyeccion sobre las 8192 celdas.
    return ivec3(id & (FAR_CELL_X - 1), (id >> 5) & (FAR_CELL_Y - 1), (id >> 8) & (FAR_CELL_Z - 1));
}

/**
 * EL ANILLO de las celdas: la posicion de MUNDO modulo la rejilla.
 *
 * POR QUE EL MODULO CON SIGNO Y NO EL `&`: el `&` sobre un entero NEGATIVO esta indefinido en GLSL
 * (y el mundo tiene coordenadas negativas). El near tier usa `&` (funciona en la practica y es el
 * codigo que ya esta verificado), pero aca se usa el modulo con signo, que es correcto por
 * definicion. Son rejillas DISTINTAS (celdas vs secciones) => no hay que coincidir.
 */
int farRingSlot(ivec3 worldCell) {
    int cx = worldCell.x % FAR_CELL_X;
    int cy = worldCell.y % FAR_CELL_Y;
    int cz = worldCell.z % FAR_CELL_Z;
    if (cx < 0) {
        cx += FAR_CELL_X;
    }
    if (cy < 0) {
        cy += FAR_CELL_Y;
    }
    if (cz < 0) {
        cz += FAR_CELL_Z;
    }
    return ((cy * FAR_CELL_Z) + cz) * FAR_CELL_X + cx;
}

/** El texel del atlas de una celda (por su slot). */
ivec2 farTexel(int slot) {
    return ivec2(slot % FAR_ATLAS_W, slot / FAR_ATLAS_W);
}

/**
 * La division por 2 con redondeo hacia -inf (la seccion de una celda).
 *
 * POR QUE NO UN `>>` A SECAS: en GLSL el desplazamiento de un entero con signo depende de la
 * implementacion, y el mundo tiene coordenadas negativas => la seccion puede salir mal (y la luz
 * leida seria de OTRO sitio, que se diagnostica mal).
 */
int farHalf(int v) {
    return (v >= 0) ? (v >> 1) : -(((-v) + 1) >> 1);
}

/**
 * La division por 8 con redondeo hacia -inf (la celda de un bloque dentro de la caja).
 * La celda es de 8x8x8 bloques.
 */
int farEighth(int v) {
    return (v >= 0) ? (v >> 3) : -(((-v) + 7) >> 3);
}