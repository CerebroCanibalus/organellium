// [DELTA] LUMINA 2.0 P10b-1 (2026-11-18): EL CRISTAL TINE LA LUZ QUE LO CRUZA.
//
// Hasta hoy la transmitancia era UN ESCALAR (0..255): el cristal solo atenuaba, como una losa gris.
// Vanilla tampoco tine (su lightmap es 2D: un nivel de luz no puede llevar color), asi que esto es de
// las pocas cosas que son "mejor que vanilla" por construccion, y no por un numero mas alto.
//
// LA MATERIA PRIMA YA ESTABA EN LA GPU: `SectionAlbedo` sube el `MapColor` de CADA BLOQUE (1 muestra
// por bloque) y el rebote fino ya lo lee. El cristal de color tiene su color de tinte en ese mismo
// dato (`Blocks.stainedGlass` se registra con `.mapColor(DyeColor)`), asi que no hace falta un buffer
// nuevo: hace falta que el ALFA de ese albedo DIGA "esta celda tine". Eso es
// `SectionAlbedo.ALFA_TINTE` (254); el alfa ya era la marca de "subido" (0 = no, 255 = si y neutro).
//
// POR QUE EL TONO SE NORMALIZA POR EL CANAL MAXIMO: el `MapColor` del rojo es (0,67, 0,11, 0,11). Si
// se multiplicara tal cual, la luz que cruza un cristal rojo perderia DOS TERCIOS de su energia (un
// cristal rojo no es una losa oscura: es un filtro). Dividiendo por el maximo, el canal dominante vale
// 1 (no se pierde brillo) y los otros quedan filtrados. Es la MISMA normalizacion del TONO del campo
// lejano (`orgTonoDe`). (o_-)
//
// EL BINDING: lo define quien incluye esto (cada pipeline tiene su numero, igual que `organellium_mask`
//    #define ORG_ALBEDO_BINDING 4   (el horneado: es el 5o descriptor)
//    #define ORG_ALBEDO_BINDING 7   (el splat: el albedo que ya tenia enlazado)
#ifndef ORG_ALBEDO_BINDING
#define ORG_ALBEDO_BINDING 4
#endif

#include "organellium_atlas.glsl"

/** El albedo por bloque. Lo llena la CPU (`SectionAlbedo`) y su ALFA lleva la marca de tinte. */
layout (binding = ORG_ALBEDO_BINDING, rgba8ui) readonly uniform uimage2D orgAlbedo;

/** El alfa que marca "esta muestra TINE" (ESPEJO de `SectionAlbedo.ALFA_TINTE`). */
const uint ORG_ALFA_TINTE = 254u;

/**
 * El TINTE de UN bloque (1,1,1 = neutro). Lee el albedo de su texel en el MISMO atlas que el campo.
 *
 * <p>Sin preguntar por `tileValido`: si el tile no esta subido el alfa es 0 y no tine. Un dato que
 * falta NO inventa color (la misma regla que el vecino del rebote fino).</p>
 */
vec3 orgTinteDeBloque(ivec3 blk, ivec3 org) {
    ivec3 sec = ivec3(orgSectionOf(blk.x), orgSectionOf(blk.y), orgSectionOf(blk.z));
    ivec3 rel = sec - org;
    if (rel.x < 0 || rel.x >= BOX_X || rel.y < 0 || rel.y >= BOX_Y
            || rel.z < 0 || rel.z >= BOX_Z) {
        return vec3(1.0);
    }
    ivec2 tx = orgTileTexel(orgRingSlot(sec), blk.x - sec.x * LATTICE,
            blk.y - sec.y * LATTICE, blk.z - sec.z * LATTICE);
    uvec4 a = imageLoad(orgAlbedo, tx);
    if (a.a != ORG_ALFA_TINTE) {
        return vec3(1.0);                 // 0 = sin subir ; 255 = subido y neutro
    }
    // [DELTA] LUMINA 2.0 P10b-1 (2026-11-18): **EL ALBEDO VIAJA BGR, NO RGB.**
    //
    // `SectionAlbedo.pon` empaqueta un int `0x00RRGGBB` y `field_upload.csh` lo escribe canal a canal
    // de MENOR a mayor byte (`v & 255`, `(v >> 8) & 255`, ...) en una imagen `rgba8ui` => el canal 0
    // (la R de la textura) recibe el AZUL del bloque. Medido con el instrumento `w = 2`: el cristal
    // rojo teñia de AZUL. Se lee `bgr` y el tono sale con su color.
    //
    // (El `luma` del rebote fino lee `rgb` del mismo albedo: tiene el MISMO cambio pendiente, y esta
    // anotado en `docs/plans/lumina-2.0.md` 36.2. No se toca aqui porque cambiaria el rebote.)
    vec3 c = vec3(a.bgr);
    float m = max(c.r, max(c.g, c.b));
    return (m > 0.0) ? (c / m) : vec3(1.0);
}

/**
 * EL TINTE DE UN RAYO: el producto de los tintes de las celdas que cruza.
 *
 * <p><b>ESPEJO DELIBERADO DEL DDA DE `orgTransmitencia255`</b>: mismo arranque (1 bloque del origen),
 * mismo final (1 del destino), mismos acumuladores y misma eleccion de ejes. Lo unico que cambia es lo
 * que se acumula (un color en vez de un escalar).</p>
 *
 * <p>No decide "pasa o no": la MAGNITUD la decide `orgTransmitencia255` (que es la que tiene espejo de
 * CPU y la que comparan las sondas). Aqui un cubo lleno solo CORTA el tinte: si la luz muere, el
 * llamador ya la descarto por `tr == 0`.</p>
 */
vec3 orgTinteRayo(ivec3 a, ivec3 b, ivec3 org) {
    int dx = b.x - a.x;
    int dy = b.y - a.y;
    int dz = b.z - a.z;
    int adx = abs(dx);
    int ady = abs(dy);
    int adz = abs(dz);
    int steps = max(adx, max(ady, adz));
    if (steps <= 1) {
        return vec3(1.0);
    }
    vec3 tinte = vec3(1.0);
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
        int c = opacidadRel(ivec3(px, py, pz), org);
        if (c >= 3) {
            return tinte;                 // cubo lleno: la luz muere aqui (lo dice el escalar)
        }
        if (c != 0) {
            tinte *= orgTinteDeBloque(ivec3(px, py, pz), org);
        }
    }
    return tinte;
}
