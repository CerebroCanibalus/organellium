#version 450

// [DELTA] P3 (2026-10-20): EL FAR TIER - LA FUENTE, LA APERTURA Y LA PROPAGACION.
//
// QUE HACE (tres modos, el mismo pipeline y el mismo compute):
//   modo 0 = LA FUENTE: promedia las 64 muestras del near tier que caen en cada celda => E[c].
//            De paso calcula la APERTURA de la celda (la fraccion abierta de sus caras +X, +Y, +Z).
//   modo 1 = LA ITERACION: L'[c] = clamp( E[c] + SUM_6( w(c,n) * att * L[n] ), 0, 1 ).
//            Es el "solve" del paper: la luz viaja de celda a celda, y el peso de cada salto es la
//            apertura de la cara (un muro = 0, un pasillo = poco, una sala = 1).
//
// POR QUE UN PING-PONG DE DOS ATLAS: la iteracion de Jacobi escribe en una y lee de la otra (si
// escribiera y leyera de la misma, seria Gauss-Seidel y el orden de los hilos mandaria).
//
// EL COSTO: 2048 celdas x ~13 lecturas por iteracion. Con K = 8 iteraciones por frame son ~210.000
// lecturas: del orden de 0,05 ms. Es BARATO comparado con el horneado del near tier (que ademas hay
// que rehacer cada vez que cambia algo).
//
// EL COMPONIDO (la suma de esta luz al near tier) lo hace `field_splat.csh` (el mismo que mete la luz
// dinamica): asi el vertex no necesita un sampler nuevo y las dos luces comparten el presupuesto.

layout (local_size_x = 64) in;

// La fuente (E) y la apertura: se escriben en el modo 0 y se LEEN en el modo 1 (la iteracion) =>
// por eso NO pueden ser `writeonly` (GLSL: un argumento `writeonly` no puede perder el calificador
// al pasarlo a un parametro `in`).
layout (binding = 0, rgba8) uniform image2D farE;
layout (binding = 1, rgba8) uniform image2D farOpen;
// La luz: la que se lee (la iteracion anterior) y la que se escribe.
layout (binding = 2, rgba8) readonly uniform image2D farLightIn;
layout (binding = 3, rgba8) writeonly uniform image2D farLightOut;
// [DELTA] P5: la fuente SUAVIZADA (la gaussiana de 9 taps). La simulacion usa esta (no la cruda):
// asi la luz lejana no se ve en cuadrantes de 8 bloques.
layout (binding = 6, rgba8) uniform image2D farEBlur;   // sin `writeonly`: la simulacion la LEE
// [DELTA] P5: la PRESENTACION (la luz ya blurada, que es la que se ve). El composito lee esta.
// POR QUE UN ATLAS APARTE: el blur NO puede aplicarse al estado (se difuminaria sin parar, frame a
// frame) => se calcula una COPIA blurada para ver, y la simulacion sigue con el estado crudo.
layout (binding = 7, rgba8) writeonly uniform image2D farDisplay;
// El near tier (R8G8B8A8_UINT), para la fuente.
layout (binding = 4, rgba8ui) readonly uniform uimage2D nearField;
// La grilla de ocupacion, para la apertura.
layout (std430, binding = 5) readonly buffer OccupancyData {
    uint words[];
};
// [DELTA] P3-fix (2026-10-20): LA MASCARA DE TILES VALIDOS (un bit por slot del anillo del near tier).
// POR QUE: sin ella el far tier repartia por todo el volumen la basura de los tiles sin hornear (el
// "velo gris fluctuante" en la noche y las cuevas que no estaban oscuras). Ver
// `organellium_mask.glsl` (el include compartido con el composito).
#define ORG_MASK_BINDING 8
#include "organellium_mask.glsl"

// La caja en SECCIONES de mundo + el modo + la atenuacion por celda (el knob de DISTANCIA) + el
// flag de reset (la caja se movio => las celdas del mundo cambiaron de slot => la luz se reinicia).
layout (push_constant) uniform FarPush {
    uint orgSecX;
    uint orgSecY;
    uint orgSecZ;
    uint mode;
    float att;
    uint extra;   // modo 0 = reset (1/0); modo 2 = el eje del blur (0 = X, 2 = Z)
    uint pad0;
    uint pad1;
} pc;

// La celda gruesa, el anillo y el atlas (compartidos con el composito).
#include "organellium_far.glsl"

// La oclusion, el anillo de las SECCIONES y el layout del atlas del near (compartidos con el
// horneado: si divergen, la luz del near y la del far no hablan el mismo idioma).
#include "organellium_occlusion.glsl"

// LA GAUSSIANA DE 9 TAPS (el binomio de orden 8): el centro pesa 70/256 y los bordes 1/256.
// Se aplica POR EJE (separable): el compute la corre dos veces (X y luego Z) => 9+9 taps, no 9^3.
// POR QUE 9 TAPS: el General lo fijo asi (2026-10-20) para que la luz lejana se vea "bien dispersa"
// en vez de en cuadrantes de 8 bloques. El radio son 4 CELDAS = 32 bloques.
const int BLUR_RADIUS = 4;
const float BLUR_WEIGHTS[9] = float[9](
        1.0 / 256.0, 8.0 / 256.0, 28.0 / 256.0, 56.0 / 256.0, 70.0 / 256.0,
        56.0 / 256.0, 28.0 / 256.0, 8.0 / 256.0, 1.0 / 256.0);

void main() {
    int id = int(gl_GlobalInvocationID.x);
    if (id >= FAR_CELLS) {
        return;
    }
    ivec3 cellPos = farCellOf(id);
    ivec3 orgSec = ivec3(int(pc.orgSecX), int(pc.orgSecY), int(pc.orgSecZ));
    ivec3 orgCell = orgSec * 2;                  // la caja en celdas (2 celdas por seccion)
    ivec3 worldCell = orgCell + cellPos;
    int slot = farRingSlot(worldCell);
    ivec2 texel = farTexel(slot);

    if (pc.mode == 0u) {
        // ------------------------------------------------------------------ LA FUENTE (E)
        // El promedio de las 64 muestras del near tier que caen en la celda (4x4x4: una celda de 8
        // bloques = 4 muestras del near, que son cada 2 bloques).
        ivec3 worldSec = ivec3(farHalf(worldCell.x), farHalf(worldCell.y), farHalf(worldCell.z));
        int secSlot = orgRingSlot(worldSec);
        int tileX = secSlot % TILES_PER_ROW;
        int tileY = secSlot / TILES_PER_ROW;
        ivec3 base = (worldCell - worldSec * 2) * 4;      // el origen de la celda en la grilla de la seccion
        // [DELTA] P3-fix (2026-10-20): si el tile de esta seccion NO esta horneado, la celda no aporta
        // nada (ni luz, ni caras abiertas). Sin esto el far tier repartia la basura del atlas por todo
        // el volumen.
        bool valido = tileValido(secSlot);
        vec3 sum = vec3(0.0);
        if (valido) {
            for (int dz = 0; dz < 4; dz++) {
                for (int dy = 0; dy < 4; dy++) {
                    for (int dx = 0; dx < 4; dx++) {
                        ivec3 ls = base + ivec3(dx, dy, dz);
                        uvec4 t = imageLoad(nearField,
                                ivec2(tileX * TILE_W + ls.y * 8 + ls.x, tileY * TILE_H + ls.z));
                        sum += vec3(t.r, t.g, t.b) / 255.0;
                    }
                }
            }
        }
        imageStore(farE, texel, vec4(sum / 64.0, 1.0));

        // EL RESET (la caja se movio): la luz arranca en E (la directa) y las iteraciones la van
        // transportando. Sin el reset, la luz de las celdas VIEjas (que estan en los mismos slots)
        // se mezclaria con la de las nuevas => un fogonazo en el sitio equivocado.


        // ------------------------------------------------------------------ LA APERTURA
        // La fraccion ABIERTA de las caras +X, +Y, +Z de la celda (8x8 bloques cada una). Es el peso
        // del salto: un muro = 0 (la luz no pasa), un pasillo de 1 bloque = 16/64, una sala = 1.
        // El lado NEGATIVO de cada eje usa la cara +X/+Y/+Z del vecino (que es la MISMA cara).
        ivec3 b0 = worldCell * 8;
        // [DELTA] P3-fix (2026-10-20): LA APERTURA DE UNA CARA NECESITA DATO DE LOS DOS LADOS.
        // Si la seccion vecina (la de al otro lado de la cara) no esta horneada, no se sabe si hay muro
        // => la cara se toma CERRADA (es lo seguro: sin dato no se abre la luz).
        bool validoX = valido && tileValido(orgRingSlot(
                ivec3(orgSectionOf(b0.x + 8), orgSectionOf(b0.y), orgSectionOf(b0.z))));
        bool validoY = valido && tileValido(orgRingSlot(
                ivec3(orgSectionOf(b0.x), orgSectionOf(b0.y + 8), orgSectionOf(b0.z))));
        bool validoZ = valido && tileValido(orgRingSlot(
                ivec3(orgSectionOf(b0.x), orgSectionOf(b0.y), orgSectionOf(b0.z + 8))));
        float openX = 0.0;
        float openY = 0.0;
        float openZ = 0.0;
        for (int dz = 0; dz < 8; dz++) {
            for (int dy = 0; dy < 8; dy++) {
                // +X: la primera columna de la celda siguiente.
                if (validoX && !solidRel(ivec3(b0.x + 8, b0.y + dy, b0.z + dz), orgSec)) {
                    openX += 1.0;
                }
                // +Y
                if (validoY && !solidRel(ivec3(b0.x + dz, b0.y + 8, b0.z + dy), orgSec)) {
                    openY += 1.0;
                }
                // +Z
                if (validoZ && !solidRel(ivec3(b0.x + dy, b0.y + dz, b0.z + 8), orgSec)) {
                    openZ += 1.0;
                }
            }
        }
        imageStore(farOpen, texel, vec4(openX / 64.0, openY / 64.0, openZ / 64.0, 1.0));
        return;
    }

    // ------------------------------------------------------------------ EL BLUR DE LA LUZ (P5)
    // (La presentacion: la luz blurada que es la que se ve. El estado de la simulacion NO se toca =>
    // si se blureara el estado, se difuminaria sin parar, frame a frame.)
    if (pc.mode == 2u) {
        int axis = int(pc.extra);             // 0 = X, 2 = Z
        // [DELTA] P4-fix (2026-10-20): LA MASCARA TAMBIEN EN EL BLUR. El blur promedia los
        // VECINOS => sin esto, la luz de las celdas con dato se derrama en las celdas sin dato
        // (que son un "agujero" del mundo) => el far tier transporta luz por ahi => el velo gris y
        // las cuevas iluminadas. Las celdas sin dato son un SUMIDERO: ni generan ni reciben.
        int secSlotB = orgRingSlot(ivec3(farHalf(worldCell.x), farHalf(worldCell.y),
                farHalf(worldCell.z)));
        vec3 sum = vec3(0.0);
        float wsum = 0.0;
        for (int t = -BLUR_RADIUS; t <= BLUR_RADIUS; t++) {
            ivec3 nc = cellPos;
            if (axis == 0) {
                nc.x += t;
            } else {
                nc.z += t;
            }
            if (nc.x < 0 || nc.x >= FAR_CELL_X || nc.y < 0 || nc.y >= FAR_CELL_Y
                    || nc.z < 0 || nc.z >= FAR_CELL_Z) {
                continue;                   // fuera de la rejilla: no hay dato
            }
            float w = BLUR_WEIGHTS[t + BLUR_RADIUS];
            sum += w * imageLoad(farLightIn, farTexel(farRingSlot(worldCell + (nc - cellPos)))).rgb;
            wsum += w;
        }
        vec3 blurred = sum / max(wsum, 1.0e-4);
        if (!tileValido(secSlotB)) {
            blurred = vec3(0.0);
        }
        imageStore(farDisplay, texel, vec4(blurred, 1.0));
        return;
    }

    // ------------------------------------------------------------------ EL BLUR DE LA FUENTE
    // (P5) La fuente (E) sale de promediar 64 muestras del near tier en celdas de 8 bloques => se ve
    // "cuadrada". La gaussiana de 9 taps POR EJE la dispersa. Se aplica UNA VEZ, cuando la fuente se
    // recalcula (no en cada iteracion: si no, el estado se iria difuminando sin parar).
    if (pc.mode == 3u) {
        int axis = int(pc.extra);             // 0 = X, 2 = Z
        vec3 sum = vec3(0.0);
        float wsum = 0.0;
        for (int t = -BLUR_RADIUS; t <= BLUR_RADIUS; t++) {
            ivec3 nc = cellPos;
            if (axis == 0) {
                nc.x += t;
            } else {
                nc.z += t;
            }
            if (nc.x < 0 || nc.x >= FAR_CELL_X || nc.y < 0 || nc.y >= FAR_CELL_Y
                    || nc.z < 0 || nc.z >= FAR_CELL_Z) {
                continue;                   // fuera de la rejilla: no hay dato
            }
            float w = BLUR_WEIGHTS[t + BLUR_RADIUS];
            sum += w * imageLoad(farE, farTexel(farRingSlot(worldCell + (nc - cellPos)))).rgb;
            wsum += w;
        }
        // [DELTA] P4-fix: la mascara tambien en el blur de la FUENTE (si no, el blur derrama la
        // luz de las celdas con dato en las que no lo tienen => el velo gris y las cuevas).
        int secSlotE = orgRingSlot(ivec3(farHalf(worldCell.x), farHalf(worldCell.y),
                farHalf(worldCell.z)));
        vec3 blurredE = sum / max(wsum, 1.0e-4);
        if (!tileValido(secSlotE)) {
            blurredE = vec3(0.0);
        }
        imageStore(farEBlur, texel, vec4(blurredE, 1.0));
        return;
    }

    // ------------------------------------------------------------------ EL RESET
    // (La caja se movio => las celdas del mundo cambiaron de slot => la luz se reinicia en la fuente,
    // ya suavizada; si no, la luz de las celdas VIEJAS se mezclaria con la de las nuevas.)
    if (pc.mode == 4u) {
        imageStore(farLightOut, texel, imageLoad(farEBlur, texel));
        return;
    }

    // ------------------------------------------------------------------ LA ITERACION (Jacobi)
    //
    // [DELTA] P4-fix (2026-10-20): LA ITERACION DIVIDE POR LA SUMA DE LOS PESOS (un promedio
    // ponderado) => la suma de la fila del operador es <= att < 1 => CONVERGE.
    //
    // POR QUE HACIA FALTA: antes la suma de los 6 vecinos iba CRUDA (multiplicada por att=0.94) =>
    // el factor por paso era 6*0.94 = 5.6 (>> 1) => LA ITERACION DIVERGIA => en pocos frames TODAS
    // las celdas del volumen se saturaban a 1 => el "transportado" (total - fuente) valia ~0.45 en
    // todas partes => el VELO GRIS que seguia al jugador (el volumen del far tier va con el) y las
    // cuevas iluminadas. Con el promedio ponderado el maximo de L es E/(1-att): con att=0.55 => 2.2
    // veces la fuente => la luz transportada es comparable a la directa, sin velo.
    vec3 L = imageLoad(farEBlur, texel).rgb;
    vec4 myOpen = imageLoad(farOpen, texel);
    float att = pc.att;
    vec3 acc = vec3(0.0);        // la suma ponderada de los vecinos
    float wsum = 0.0;             // la suma de los pesos (para normalizar)

    // +X (mi cara +X)
    if (cellPos.x + 1 < FAR_CELL_X) {
        ivec3 nc = worldCell + ivec3(1, 0, 0);
        int ns = farRingSlot(nc);
        acc += myOpen.r * imageLoad(farLightIn, farTexel(ns)).rgb;
        wsum += myOpen.r;
    }
    // -X (la cara +X del vecino)
    if (cellPos.x > 0) {
        ivec3 nc = worldCell - ivec3(1, 0, 0);
        int ns = farRingSlot(nc);
        vec4 no = imageLoad(farOpen, farTexel(ns));
        acc += no.r * imageLoad(farLightIn, farTexel(ns)).rgb;
        wsum += no.r;
    }
    // +Y
    if (cellPos.y + 1 < FAR_CELL_Y) {
        ivec3 nc = worldCell + ivec3(0, 1, 0);
        int ns = farRingSlot(nc);
        acc += myOpen.g * imageLoad(farLightIn, farTexel(ns)).rgb;
        wsum += myOpen.g;
    }
    // -Y
    if (cellPos.y > 0) {
        ivec3 nc = worldCell - ivec3(0, 1, 0);
        int ns = farRingSlot(nc);
        vec4 no = imageLoad(farOpen, farTexel(ns));
        acc += no.g * imageLoad(farLightIn, farTexel(ns)).rgb;
        wsum += no.g;
    }
    // +Z
    if (cellPos.z + 1 < FAR_CELL_Z) {
        ivec3 nc = worldCell + ivec3(0, 0, 1);
        int ns = farRingSlot(nc);
        acc += myOpen.b * imageLoad(farLightIn, farTexel(ns)).rgb;
        wsum += myOpen.b;
    }
    // -Z
    if (cellPos.z > 0) {
        ivec3 nc = worldCell - ivec3(0, 0, 1);
        int ns = farRingSlot(nc);
        vec4 no = imageLoad(farOpen, farTexel(ns));
        acc += no.b * imageLoad(farLightIn, farTexel(ns)).rgb;
        wsum += no.b;
    }

    // El promedio ponderado de los vecinos (con la perdida por celda) => CONVERGE.
    L += att * acc / max(wsum, 1.0e-4);

    imageStore(farLightOut, texel, vec4(clamp(L, 0.0, 1.0), 1.0));
}