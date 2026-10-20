#version 450

// [DELTA] P2 (2026-10-20): EL SPLAT DE LA LUZ DINAMICA AL MISMO VOLUMEN QUE LA DEL MUNDO.
//
// QUE HACE: escribe, para cada muestra del campo, la luz que llega de las fuentes DINAMICAS (la
// antorcha EN LA MANO, los mobs con antorcha, los items tirados, los mobs ardiendo). El resultado se
// suma al campo horneado (A) y se escribe en el composito (B), que es lo que lee el vertex.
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
// EL COSTO: un dispatch sobre la CAJA entera (256 secciones x 512 muestras = 131.072) por frame, pero
// el march de oclusion solo corre para las muestras que estan DENTRO del alcance de una fuente (unos
// 3.400 por fuente) => ~400.000 pasos de march por frame con 8 fuentes. El resto es una copia.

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

// La caja (en secciones de MUNDO) + cuantas fuentes hay.
layout (push_constant) uniform SplatPush {
    uint orgX;
    uint orgY;
    uint orgZ;
    uint count;
    uint pad0;
    uint pad1;
    uint pad2;
    uint pad3;
} pc;

// [DELTA] P2: la oclusion, el anillo y el layout del atlas, en un include COMPARTIDO con el
// horneado (las dos copias tienen que decir EXACTAMENTE lo mismo, o la luz de la mano se ve distinta
// de la del mundo).
#include "organellium_occlusion.glsl"

void main() {
    // El workgroup ES una seccion de la caja: dispatch(BOX_X, BOX_Y, BOX_Z).
    ivec3 boxPos = ivec3(gl_WorkGroupID.xyz);
    if (boxPos.x >= BOX_X || boxPos.y >= BOX_Y || boxPos.z >= BOX_Z) {
        return;
    }
    ivec3 org = ivec3(int(pc.orgX), int(pc.orgY), int(pc.orgZ));
    ivec3 sec = org + boxPos;                 // la seccion de MUNDO de esta celda
    uint slot = uint(orgRingSlot(sec));
    if (slot >= SLOTS) {
        return;
    }
    int tileX = int(slot) % TILES_PER_ROW;
    int tileY = int(slot) / TILES_PER_ROW;

    int count = int(pc.count);
    for (uint s = gl_LocalInvocationID.x; s < SAMPLES_PER_SECTION; s += 64u) {
        int lx = int(s & 7u);
        int lz = int((s >> 3) & 7u);
        int ly = int((s >> 6) & 7u);
        ivec3 blk = sec * 16 + ivec3(lx * 2, ly * 2, lz * 2);
        ivec2 texel = ivec2(tileX * TILE_W + ly * 8 + lx, tileY * TILE_H + lz);

        uvec4 baked = texelFetch(fieldA, texel, 0);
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
            int dist = abs(blk.x - ep.x) + abs(blk.y - ep.y) + abs(blk.z - ep.z);
            if (dist >= level) {
                continue;
            }
            uint w = uint(level - dist);
            uint i255 = w * 255u / uint(level);
            i255 = i255 * uint(factor) / 255u;
            if (i255 == 0u) {
                continue;
            }
            // La MISMA oclusion que el horneado (el include compartido): la fuente no ilumina a
            // traves de la pared, y la luz llega desde la superficie (no desde dentro del bloque).
            if (occluded(ep, blk, org)) {
                continue;
            }
            if (i255 > best) {
                best = i255;
                uint col = dyn[base + 4];
                bestR = col & 255u;
                bestG = (col >> 8) & 255u;
                bestB = (col >> 16) & 255u;
            }
        }

        uvec4 outv = baked;
        if (best > bakedMax) {
            outv = uvec4(best * bestR / 255u, best * bestG / 255u, best * bestB / 255u, 0u);
        }
        imageStore(fieldB, texel, outv);
    }
}
