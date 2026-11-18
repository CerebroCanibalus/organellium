#version 450

// [DELTA] LUMINA 2.0 P6-bis (2026-11-18): **LA GI QUE VIAJA (el ping-pong sobre el compuesto).**
//
// QUE HACE: una iteracion de la difusion de §4.5 por frame. Para cada muestra:
//
//     gi(p) = (K/6) * SUMA sobre los 6 vecinos SOLIDOS de ( compuesto_ANTERIOR(n) * reflectancia(n) )
//             * permiso(p)
//
// POR QUE LEE EL COMPUESTO Y NO EL HORNEADO (esto es P6-bis): el rebote de F15 leia `fieldA` (la luz
// DIRECTA), asi que no podia viajar mas de UN bloque: la GI aparecia como un borde de 1 bloque pegado
// a la superficie iluminada. Leyendo el COMPUESTO del frame anterior -que ya lleva la GI de antes- la
// luz indirecta AVANZA UN BLOQUE POR FRAME hasta llenar el pasillo. Es la difusion de Jacobi del plan.
//
// POR QUE CONVERGE (y no se autoalimenta): es una MEDIA sobre 6 vecinos (no una suma) con
// `K = 0,25` y la reflectancia <= 1 => el radio espectral del operador es <= K < 1, asi que la serie
// geometrica esta acotada por `directa * (1 + K/(1-K))` = +33 % como MAXIMO en una sala cerrada. La
// puerta `ReboteFinoTest.laGiPropagaYConverge` lo mide (G5 y G6).
//
// DONDE SE RECIBE (el PERMISO) Y POR QUE ES `baked.a != 0`: la GI es el rebote de NUESTRA luz, asi que
// vive dentro de NUESTRA autoridad. La cobertura dice "hay un emisor al alcance de esta muestra" y se
// marca ANTES de la oclusion, o sea que incluye las esquinas EN SOMBRA: ahi esta el valor (la pared
// iluminada rebota a la esquina que la luz no alcanza).
//
// MEDIDO (18-11, y es un defecto que costo una corrida): con el permiso INVERTIDO (`baked.a == 0`) la
// GI escribia el ALFA de la muestra -la autoridad de la composicion- en sitios donde antes mandaba la
// LUZ DE BLOQUE DE VANILLA, y como la GI vale un 7 % de un nivel, el pasillo se OSCURECIO un 20 % con
// el rebote encendido. La GI no puede reclamar autoridad: se suma a lo que ya es nuestro.
//
// LA REFLECTANCIA ES ESCALAR (P6): luma del `MapColor`. El material decide CUANTO devuelve; el TONO
// lo pone la luz. Un vecino de AIRE tiene albedo 0 => no aporta (no hace falta preguntar por la
// ocupacion: la seccion de aire tiene reflectancia 0 por construccion).

layout (local_size_x = 64) in;

// 0 = el COMPUESTO del frame anterior (lo que lee el vertex: directa + far + GI de antes).
layout (binding = 0, rgba8ui) readonly uniform uimage2D compuesto;
// 1 = el HORNEADO (solo su ALFA: la cobertura del near tier => el permiso).
layout (binding = 1, rgba8ui) readonly uniform uimage2D campoA;
// 2 = el ALBEDO por bloque (la reflectancia escalar; ver `SectionAlbedo`).
layout (binding = 2, rgba8ui) readonly uniform uimage2D albedo;
// 3 = LA GI de este frame (la lee el splat y la vuelve a leer este kernel en el frame siguiente).
layout (binding = 3, rgba8ui) writeonly uniform uimage2D giOut;

// La mascara de tiles validos, en el binding que diga el include.
#define ORG_MASK_BINDING 4

#include "organellium_atlas.glsl"
#include "organellium_mask.glsl"

layout (push_constant) uniform GiPush {
    uint orgX;
    uint orgY;
    uint orgZ;
    // El peso en punto fijo 0..255 (ESPEJO de `PaseLuz.REBOTE_FINO_K`, 64 = 0,25). 0 = apagado.
    uint k255;
} pc;

// Los 6 vecinos de CARA, en el MISMO orden que el splat y que `PaseLuz.reboteFino`.
const ivec3 VECINO[6] = ivec3[6](
        ivec3(1, 0, 0), ivec3(-1, 0, 0), ivec3(0, 1, 0),
        ivec3(0, -1, 0), ivec3(0, 0, 1), ivec3(0, 0, -1));

/** La luma del albedo: la reflectancia escalar (MISMOS pesos que `PaseLuz.reflectancia`). */
const vec3 LUMA = vec3(0.299, 0.587, 0.114);

void main() {
    ivec3 boxPos = ivec3(gl_WorkGroupID.xyz);
    if (boxPos.x >= BOX_X || boxPos.y >= BOX_Y || boxPos.z >= BOX_Z) {
        return;
    }
    ivec3 org = ivec3(int(pc.orgX), int(pc.orgY), int(pc.orgZ));
    ivec3 sec = org + boxPos;                 // la seccion de MUNDO de esta celda
    int slot = orgRingSlot(sec);
    if (slot >= int(SLOTS)) {
        return;
    }
    int tileX = slot % TILES_PER_ROW;
    int tileY = slot / TILES_PER_ROW;

    for (uint s = gl_LocalInvocationID.x; s < SAMPLES_PER_SECTION; s += 64u) {
        // El decode sigue la MISMA constante que el horneado (`organellium_atlas.glsl`).
        int lx = int(s & uint(LATTICE_MASK));
        int lz = int((s >> uint(LATTICE_LOG)) & uint(LATTICE_MASK));
        int ly = int((s >> uint(2 * LATTICE_LOG)) & uint(LATTICE_MASK));
        ivec3 blk = sec * 16 + ivec3(lx, ly, lz) * SAMPLE_STEP;
        ivec2 texel = ivec2(tileX * TILE_W + ly * LATTICE + lx, tileY * TILE_H + lz);

        // EL PERMISO: la GI se RECIBE donde nuestro campo tiene la autoridad (cobertura), incluidas
        // las muestras EN SOMBRA (la cobertura se marca antes de la oclusion). Fuera de la cobertura
        // manda vanilla y la GI no debe reclamar nada.
        uvec4 baked = tileValido(slot) ? imageLoad(campoA, texel) : uvec4(0u);
        float permiso = (baked.a != 0u) ? 1.0 : 0.0;
        if (permiso <= 0.0) {
            imageStore(giOut, texel, uvec4(0u));
            continue;
        }

        vec3 suma = vec3(0.0);
        for (int n = 0; n < 6; n++) {
            ivec3 nv = blk + VECINO[n];
            ivec3 nsec = ivec3(orgSectionOf(nv.x), orgSectionOf(nv.y), orgSectionOf(nv.z));
            ivec3 nrel = nsec - org;
            if (nrel.x < 0 || nrel.x >= BOX_X || nrel.y < 0 || nrel.y >= BOX_Y
                    || nrel.z < 0 || nrel.z >= BOX_Z) {
                continue;                     // el vecino cae fuera de la caja: sin dato
            }
            int nslot = orgRingSlot(nsec);
            if (!tileValido(nslot)) {
                continue;                     // luz del vecino sin hornear: nada que reflejar
            }
            ivec2 ntx = orgTileTexel(nslot, nv.x - nsec.x * LATTICE, nv.y - nsec.y * LATTICE,
                    nv.z - nsec.z * LATTICE);
            vec4 alb = imageLoad(albedo, ntx);
            float refl = dot(alb.rgb, LUMA) / 255.0;
            if (refl <= 0.0) {
                continue;                     // vecino de AIRE (albedo 0): no refleja
            }
            uvec4 luz = imageLoad(compuesto, ntx);     // el compuesto del frame ANTERIOR
            suma += vec3(luz.rgb) * refl;
        }
        // La media sobre 6 y el K en punto fijo, igual que `PaseLuz.reboteFino`.
        vec3 valor = suma * float(pc.k255) / (6.0 * 255.0);
        imageStore(giOut, texel,
                uvec4(uvec3(clamp(valor, vec3(0.0), vec3(1.0)) * 255.0 + 0.5), 255u));
    }
}
