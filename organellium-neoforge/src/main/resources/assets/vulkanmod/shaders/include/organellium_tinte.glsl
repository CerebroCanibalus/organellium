// [DELTA] LUMINA 2.0 P10b-1 (2026-11-18): EL CRISTAL TINE LA LUZ QUE LO CRUZA.
//
// Hasta hoy la transmitancia era UN ESCALAR (0..255): el cristal solo atenuaba, como una losa gris.
// Vanilla tampoco tine (su lightmap es 2D: un nivel de luz no puede llevar color), asi que esto es de
// las pocas cosas que son "mejor que vanilla" por construccion, y no por un numero mas alto.
//
// LA MATERIA PRIMA YA ESTABA EN LA GPU: `SectionAlbedo` sube el color de CADA BLOQUE (1 muestra por
// bloque) y el rebote fino ya lo lee. Lo que faltaba era el COLOR DE TINTE del cristal de color, y no
// se puede sacar del `MapColor`: `StainedGlassBlock` NO sobreescribe `getMapColor` y el default de
// `BlockBehaviour.Properties` es `MapColor.NONE` => `state.getMapColor(...)` devuelve 0. Esa fue la
// razon de que el tinte no hiciera NADA durante tres corridas (medido: con el flag a on y a off las
// dos capturas salian identicas al 0,00002). El color real sale de `BeaconBeamBlock.getColor()` y viaja
// en el ALFA como INDICE (224 + ordinal, ver `ORG_TINTES`). (x_x)
//
// POR QUE EL TONO SE NORMALIZA POR EL CANAL MAXIMO: el `MapColor` del azul es (0,29, 0,43, 1,00). Si
// se multiplicara tal cual, la luz que cruza un cristal azul perderia la mayor parte de su energia (un
// cristal de color no es una losa oscura: es un filtro). Dividiendo por el maximo, el canal dominante
// vale 1 (no se pierde brillo) y los otros quedan filtrados. Es la MISMA normalizacion del TONO del
// campo lejano (`orgTonoDe`). (o_-)
//
// EL BINDING: lo define quien incluye esto (cada pipeline tiene su numero, igual que `organellium_mask`
//    #define ORG_ALBEDO_BINDING 4   (el horneado: es el 5o descriptor)
//    #define ORG_ALBEDO_BINDING 7   (el splat: el albedo que ya tenia enlazado)
#ifndef ORG_ALBEDO_BINDING
#define ORG_ALBEDO_BINDING 4
#endif

#include "organellium_atlas.glsl"

/**
 * La MARCA del albedo por bloque (la imagen R8: 1 B por muestra). La llena la CPU
 * (`SectionAlbedo`). El COLOR de superficie vive en OTRA imagen RGBA8 que solo existe cuando la
 * GI/rebote esta encendido (la lee `field_gi` y el rebote fino del splat): separarlas es lo que deja
 * el caso comun en 31 MB en vez de 125.
 *
 * <p>[DELTA] MEMORIA (2026-12-10): el calificador es `r8ui` FIJO porque esta imagen es siempre R8;
 * una storage image `readonly` sin formato fijo no compila en Vulkan (SPIR-V lo exige). (o_-)</p>
 */
layout (binding = ORG_ALBEDO_BINDING, r8ui) readonly uniform uimage2D orgAlbedo;

/**
 * EL ALFA QUE DICE "ESTA CELDA TINE, Y DE QUE COLOR" (ESPEJO de `SectionAlbedo.ALFA_TINTE_BASE`).
 *
 * Rangos: 0 = sin subir, 255 = subido y neutro, 224 + ordinal (0..15) = tine con ese `DyeColor`.
 */
const uint ORG_ALFA_TINTE_BASE = 224u;

/**
 * LOS 16 COLORES, EN EL ORDEN DE `DyeColor` (ESPEJO de `DyeColor.getMapColor().col`).
 *
 * <p><b>POR QUE UNA TABLA Y NO EL COLOR EN EL `rgb` DEL ALBEDO</b>: para la GI, `albedo rgb == 0`
 * significa AIRE (`field_gi.csh` exige que los bloques intermedios de la difusion esten vacios), asi
 * que darle color al vidrio lo volveria OPACO para el rebote. El alfa ya era la marca de "subido" y
 * solo habia que partirla en dos rangos.</p>
 *
 * <p><b>Y POR QUE NO SE LEE EL `MapColor` DEL BLOQUE EN LA CPU</b>: `StainedGlassBlock` NO
 * sobreescribe `getMapColor` y el default de `BlockBehaviour.Properties` es `MapColor.NONE`, asi que
 * `state.getMapColor(...)` devuelve 0 para el cristal de color. Esa fue la razon de que el tinte no
 * hiciera NADA durante tres corridas: la condicion `color != 0` era siempre falsa. El color real sale
 * de `BeaconBeamBlock.getColor()`. La puerta `TinteCristalTest` compara esta tabla, valor a valor, con
 * `DyeColor.getMapColor().col` leyendo ESTE fichero: si vanilla cambia un color, el test lo dice.</p>
 */
const uint ORG_TINTES[16] = uint[16](
        0xFFFFFFu, 0xD87F33u, 0xB24CD8u, 0x6699D8u, 0xE5E533u, 0x7FCC19u, 0xF27FA5u, 0x4C4C4Cu,
        0x999999u, 0x4C7F99u, 0x7F3FB2u, 0x334CB2u, 0x664C33u, 0x667F33u, 0x993333u, 0x191919u);

/**
 * [DELTA] (2026-12-17) **CUANTO SATURA EL FILTRO.** El tono normalizado (`v/m`, el canal dominante a
 * 1) se eleva a este exponente. POR QUE: el General reporto el tinte "demasiado tenue" - con el tono
 * crudo un azul deja pasar 0,29 de rojo y 0,43 de verde, que sobre una antorcha naranja casi se lee
 * como blanco. Con 1,6 el azul queda en 0,14 / 0,25 / 1: mismo brillo en el canal dominante, el resto
 * filtrado de verdad. 1,0 = identidad (el tono crudo, el comportamiento anterior). (o_-)
 */
const float ORG_TINTE_SATURACION = 1.6;

/**
 * El TINTE de UN bloque (1,1,1 = neutro). Lee el alfa de su texel en el MISMO atlas que el campo.
 *
 * <p>Sin preguntar por `tileValido`: si el tile no esta subido el alfa es 0 y no tine. Un dato que
 * falta NO inventa color (la misma regla que el vecino del rebote fino).</p>
 *
 * <p>El tono se NORMALIZA por el canal maximo: un cristal de color es un FILTRO, no una losa oscura.
 * El canal dominante vale 1 (no se pierde brillo) y los otros quedan filtrados. Es la MISMA
 * normalizacion del tono del campo lejano (`orgTonoDe`). (o_-)</p>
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
    // [DELTA] MEMORIA (2026-12-10): la MARCA va en el canal r (siempre), no en el alfa: en R8 no
    // hay alfa y en RGBA8 el alfa es el azul del color. Un solo canal, los dos formatos. (o_-)
    if (a.r < ORG_ALFA_TINTE_BASE || a.r > ORG_ALFA_TINTE_BASE + 15u) {
        return vec3(1.0);                 // 0 = sin subir ; 240..255 = subido y neutro
    }
    uint c = ORG_TINTES[a.r - ORG_ALFA_TINTE_BASE];
    vec3 v = vec3(float((c >> 16u) & 255u), float((c >> 8u) & 255u), float(c & 255u));
    float m = max(v.r, max(v.g, v.b));
    // [DELTA] (2026-12-17) el exponente de saturacion (ver `ORG_TINTE_SATURACION`). (o_-)
    return (m > 0.0) ? pow(v / m, vec3(ORG_TINTE_SATURACION)) : vec3(1.0);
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
        // [DELTA] (2026-11-19, T2) **EL TINTE YA NO DEPENDE DEL CODIGO DE OPACIDAD.**
        //
        // Aqui estaba `if (c != 0) { tinte *= ... }`, y con eso el tinte solo se aplicaba a las celdas
        // que ATENUAN. El vidrio es un caso fronterizo: el horneado lo ve (por eso la luz no pasa como
        // si fuera aire) pero el codigo de ocupacion puede valer 0, y entonces la celda de cristal se
        // cruzaba SIN consultar su color. MEDIDO el 19-11 con el instrumento `w = 7` en la misma
        // sesion: el croma del campo era 0,549 con el tinte OFF y 0,541 con el tinte ON -o sea,
        // practicamente identico-, teniendo el nivel (0,59), la autoridad y el aporte propio correctos.
        //
        // El dato que SI es fiable es el ALFA DEL ALBEDO: 255 = celda subida y neutra (aire incluido),
        // 224..239 = tine con ese color, 0 = sin dato (no tine). Leerlo en cada celda que el rayo cruza
        // es seguro y acotado: esto solo se paga para la fuente que PASA A SER LA QUE MANDA, no para
        // todas. (x_x)
        tinte *= orgTinteDeBloque(ivec3(px, py, pz), org);
    }
    return tinte;
}
