#version 450

// [DELTA] L1 (2026-10-19): LA VERIFICACION de L1 -- lee la grilla de ocupacion y devuelve un
// checksum. Ver docs/plans/luz-fases.md.
//
// POR QUE ESTE SHADER EXISTE: una grilla que nunca se leyo no vale nada (leccion del proyecto: el
// fallo no es "no compila", es "llego a la GPU y nadie lo miro"). Este compute lee TODO el buffer y
// escribe sumas; si el checksum de la GPU coincide con el de la CPU, los bytes llegaron INTACTOS.
// Sin esa comparacion, "el buffer existe" y "el buffer tiene los datos correctos" se ven igual.
//
// Es ademas la PLANTILLA de L5 (propagacion coloreada): mismo camino de descriptores, mismos buffers.

layout (local_size_x = 64) in;

// [DELTA] LUMINA PERF (2026-12-02): EL SLOTS VIENE DEL MISMO DEFINE QUE EL RESTO DEL CAMPO.
// Antes estaba cableado a 8000 y `VoxelOccupancyProbe` lanzaba si la caja cambiaba ("fallar fuerte y
// temprano"): el precio era que la sonda NO se podia usar con cajas de 16 o 24. Ahora deriva del
// define que inyecta Java (`VoxelOccupancyBuffer.definesDeCaja`), igual que el atlas.
#ifndef ORG_CAJA_X
#define ORG_CAJA_X 20
#endif
#ifndef ORG_CAJA_Y
#define ORG_CAJA_Y 20
#endif
#ifndef ORG_CAJA_Z
#define ORG_CAJA_Z 20
#endif
const uint SLOTS = uint(ORG_CAJA_X * ORG_CAJA_Y * ORG_CAJA_Z);
// [DELTA] (2026-11-14) 256 palabras por slot (2 bits por voxel), no 128. El probe sigue siendo
// generico (suma, popcount y palabras no cero), asi que el checksum de la CPU solo tiene que
// recorrer el MISMO numero de palabras: `VoxelOccupancyBuffer.checksum`.
const uint WORDS_PER_SLOT = 256u;

layout (std430, binding = 0) readonly buffer OccupancyData {
    uint words[];
};

// [slot*3 + 0] = suma de las 128 palabras
// [slot*3 + 1] = bits solidos (popcount)
// [slot*3 + 2] = palabras distintas de cero
layout (std430, binding = 1) buffer ResultData {
    uint result[];
};

void main() {
    uint slot = gl_GlobalInvocationID.x;
    if (slot >= SLOTS) {
        return;
    }
    uint base = slot * WORDS_PER_SLOT;
    uint sum = 0u;
    uint bits = 0u;
    uint nonZero = 0u;
    for (uint i = 0u; i < WORDS_PER_SLOT; i++) {
        uint w = words[base + i];
        sum += w;
        bits += bitCount(w);
        if (w != 0u) {
            nonZero++;
        }
    }
    result[slot * 3u + 0u] = sum;
    result[slot * 3u + 1u] = bits;
    result[slot * 3u + 2u] = nonZero;
}
