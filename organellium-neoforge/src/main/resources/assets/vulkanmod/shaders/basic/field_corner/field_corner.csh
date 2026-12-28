#version 450
#include "organellium_layout.glsl"

// [DELTA] LUMINA PERF (2026-12-21): EL ATLAS DE ESQUINAS (EL PROMEDIO 2x2x2 DEL COMPOSITO).
//
// QUE HACE: para cada ESQUINA de bloque (coordenada entera c) del tile, escribe en `cornerField` el
// promedio 2x2x2 de las muestras del composito en c-1 y c (recortado al borde de la caja). Es
// EXACTAMENTE lo que el vertex del terreno calculaba con 8 `texelFetch` y pesos 0,125 -medido: el
// muestreo por vertice costaba ~0,93 ms de GPU en vista 24-, pero UNA vez por esquina y por tile:
// cada esquina la comparten ~24-48 caras, asi que el vertex pasa a leer UN texel. (o_-)
//
// POR QUE NO SE FILTRA SIEMPRE: solo se despacha para los tiles de la LISTA (`tiles[]`), que la CPU
// llena con los afectados por un cambio del composito (horneado/splat/blur/suelta de pagina). En
// regimen no hay cambios => no se despacha nada. (^_^)
//
// OJO CON EL BORDE: el promedio clampa al rango de la caja (0..BOX*16-1) en los DOS extremos, igual
// que hacia `orgCampoGrad` con `smp0 = clamp(s0, 0, tope)`. Si aqui se leyera la seccion vecina del
// anillo, el borde de la caja tomaria luz de otra zona del mundo. (x_x)

layout (local_size_x = 64) in;

// binding 0 = el composito (B, el que lee el vertex); binding 1 = el atlas de esquinas (salida).
layout (binding = 0, rgba8ui) readonly uniform uimage2D fieldB;
layout (binding = 1, rgba8ui) uniform writeonly uimage2D cornerField;

layout (push_constant) uniform CornerPush {
    int orgX;
    int orgY;
    int orgZ;
    int pad;
} pc;

layout (std430, binding = 2) readonly buffer TilesEsquina {
    uint tiles[];         // el slot del atlas de cada tile a recalcular (en orden)
};

#include "organellium_atlas.glsl"

void main() {
    uint slot = tiles[gl_WorkGroupID.y];
    int tileX = orgTileX(int(slot), TILES_PER_ROW);
    int tileY = orgTileY(int(slot), TILES_PER_ROW);
    // El slot es el del ANILLO; sus coords de CAJA salen del modulo con la origen de la caja. (o_-)
    int sx = int(slot) % BOX_X;
    int t = int(slot) / BOX_X;
    int sz = t % BOX_Z;
    int sy = t / BOX_Z;
    int bx = orgModCaja(sx - pc.orgX, BOX_X);
    int by = orgModCaja(sy - pc.orgY, BOX_Y);
    int bz = orgModCaja(sz - pc.orgZ, BOX_Z);
    ivec3 base = ivec3(bx, by, bz) * LATTICE;

    int porFila = TILE_W / int(gl_WorkGroupSize.x);
    uint trozo = gl_WorkGroupID.x;
    ivec2 p = ivec2(tileX * TILE_W + int(trozo % uint(porFila)) * int(gl_WorkGroupSize.x)
                            + int(gl_LocalInvocationID.x),
                    tileY * TILE_H + int(trozo / uint(porFila)));
    int remX = p.x - tileX * TILE_W;
    int remY = p.y - tileY * TILE_H;
    int lx = remX % LATTICE;
    int ly = remX / LATTICE;
    int lz = remY;

    ivec3 c = base + ivec3(lx, ly, lz);
    ivec3 tope = ivec3(BOX_X, BOX_Y, BOX_Z) * LATTICE - 1;
    ivec3 s0 = clamp(c - ivec3(1), ivec3(0), tope);
    ivec3 s1 = clamp(c, ivec3(0), tope);
    ivec3 org = ivec3(pc.orgX, pc.orgY, pc.orgZ);
    uvec4 sum = uvec4(0u);
    for (int dz = 0; dz <= 1; dz++) {
        for (int dy = 0; dy <= 1; dy++) {
            for (int dx = 0; dx <= 1; dx++) {
                ivec3 sc = ivec3(dx == 0 ? s0.x : s1.x,
                        dy == 0 ? s0.y : s1.y, dz == 0 ? s0.z : s1.z);
                ivec3 boxSec = sc >> LATTICE_LOG;
                ivec3 ls = sc & LATTICE_MASK;
                int sSlot = orgRingSlot(org + boxSec);
                sum += imageLoad(fieldB, orgTileTexel(sSlot, ls.x, ls.y, ls.z));
            }
        }
    }
    imageStore(cornerField, p, (sum + uvec4(4u)) / 8u);
}
