#version 450
#include "organellium_layout.glsl"

// [DELTA] P4 (2026-10-20): LA SUBIDA DE UNA SECCION DESDE EL CACHE.
//
// QUE HACE: escribe en el atlas del campo el tile de UNA seccion (16x16x16) que venia del cache de
// disco (o de la memoria). Es lo que permite que la luz aparezca AL INSTANTE, sin hornear.
//
// POR QUE HACE FALTA UN COMPUTE: el atlas es una IMAGEN de la GPU; la CPU no puede escribir en ella
// (la via seria un vkCmdCopyBufferToImage, que el vendor no expone para este caso) => la CPU sube los
// 512 valores a un SSBO y este compute los coloca en su tile.
//
// EL TILE: el atlas es de 1024x128 con 256 tiles de 64x8 (uno por seccion de la caja, en el ANILLO de
// la seccion de mundo). El tile de una seccion son sus 512 muestras en el orden (lx, ly, lz) => el
// compute coloca cada valor en su texel con la MISMA formula que el horneado.

layout (local_size_x = 64) in;

// El atlas del campo (se ESCRIBE aqui).
// [DELTA] MEMORIA (2026-12-10): SIN calificador de formato: este compute escribe tanto el campo
// (RGBA8) como el albedo (R8_UINT por defecto). El shader solo hace imageStore de los 4 bytes del
// entero empaquetado y el formato de la vista decide cuantos guarda: un calificador fijo seria un
// error de validacion con la otra imagen. (o_-)
layout (binding = 0) uniform writeonly uimage2D fieldA;

// Los 512 valores de la seccion, en el orden (lx, ly, lz) (los empaqueta el CPU).
layout (std430, binding = 1) readonly buffer UploadData {
    uint data[];
};

// La seccion de MUNDO que se sube + la origen de la caja (para el anillo).
layout (push_constant) uniform UploadPush {
    int secX;
    int secY;
    int secZ;
    int orgX;
    int orgY;
    int orgZ;
    uint pad0;
    uint pad1;
    uint pad2;
    uint pad3;
} pc;

#include "organellium_atlas.glsl"

void main() {
    // [DELTA] (2026-11-19, T3-t) **`GlobalInvocationID`, NO `LocalInvocationID`.**
    //
    // Este compute se despacha con 64 workgroups de 64 hilos (`dispatch(SAMPLES/64, 1, 1)`) y NO
    // tiene el bucle `for (s = gl_LocalInvocationID.x; s < SAMPLES; s += 64u)` que usan el horneado,
    // el splat y la GI. Con `LocalInvocationID` las 64 invocaciones de cada uno de los 64 grupos
    // valian lo mismo (0..63), asi que se escribian SOLO las 64 primeras muestras de la seccion -64
    // veces, sobrescribiendose- y las otras 4032 se quedaban con LO QUE HUBIERA: la imagen nace sin
    // limpiar, asi que basura de VRAM.
    //
    // MEDIDO el 19-11 en la escena del cristal: el array de host tenia el dato correcto
    // (`hostCelda=eb334cb2`, alfa 235, en la muestra 2048) y la sonda del readback de la GPU veia 0
    // en esa celda y 129 "tintes" en (3..8, 0, 10) -celdas al azar que caian en el rango 224..239 por
    // casualidad, y sin luz, por eso el campo salia identico con el tinte ON y OFF-. Es la landmine
    // 164: un id de invocacion que no cubre el rango despachado falla EN SILENCIO. (x_x)
    int s = int(gl_GlobalInvocationID.x);
    if (s >= int(SAMPLES_PER_SECTION)) {
        return;
    }
    ivec3 sec = ivec3(pc.secX, pc.secY, pc.secZ);
    // [DELTA] P4: la seccion tiene que seguir SIENDO de la caja: si la caja se movio entre que se
    // marco sucia y la subida, el slot del anillo es de OTRA seccion => escribiria ahi y CORRUPTRIA
    // el atlas (el sintoma: "la luz aparece corrida").
    ivec3 org = ivec3(pc.orgX, pc.orgY, pc.orgZ);
    ivec3 rel = sec - org;
    if (rel.x < 0 || rel.x >= BOX_X || rel.y < 0 || rel.y >= BOX_Y || rel.z < 0 || rel.z >= BOX_Z) {
        return;
    }
    int slot = orgRingSlot(sec);
    if (slot >= SLOTS) {
        return;
    }
    int tileX = orgTileX(int(slot), TILES_PER_ROW);
    int tileY = orgTileY(int(slot), TILES_PER_ROW);
    // [DELTA] (2026-11-14) el decode y el texel siguen las constantes del alta resolucion.
    int lx = s & LATTICE_MASK;
    int lz = (s >> LATTICE_LOG) & LATTICE_MASK;
    int ly = (s >> (2 * LATTICE_LOG)) & LATTICE_MASK;
    ivec2 texel = ivec2(tileX * TILE_W + ly * LATTICE + lx, tileY * TILE_H + lz);
    uint v = data[s];
    imageStore(fieldA, texel, uvec4(v & 255u, (v >> 8) & 255u, (v >> 16) & 255u, (v >> 24) & 255u));
}
