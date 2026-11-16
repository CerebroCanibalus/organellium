// [DELTA] (2026-11-15) - LUMINA DISPERSA: EL ATLAS DE BRICKS, EN GLSL.
//
// ESPEJO de `BrickAtlas` (Java). Una formula de aqui y otra alli para la misma muestra = la luz de una
// seccion escrita en el brick de otra (landmine 111) y el sintoma es "la luz aparece desplazada", que se
// diagnostica como bug de muestreo. La puerta `BrickAtlasTest` compara constantes y formula.
//
// LAYOUT: brick = 8^3 = 512 muestras en un tile de 64 x 8. Indice local `l = lx + 8*lz + 64*ly`:
//   - columnas (0..63) = lx + 8*lz   => `l & 63`
//   - filas    (0..7)  = ly          => `l >> 6`
// Asi el decode son dos mascaras y un desplazamiento, sin divisiones.
//
// ASCII puro. (o_-)

const uint BRICK_ATLAS_LADO = 8u;
const uint BRICK_ATLAS_MUESTRAS = 512u;          // 8^3
const uint BRICK_ATLAS_TILE_W = 64u;
const uint BRICK_ATLAS_TILE_H = 8u;
const uint BRICK_ATLAS_POR_FILA = 64u;           // bricks por fila de tiles
const uint BRICK_ATLAS_ANCHO = 4096u;
const uint BRICK_ATLAS_ALTO = 512u;
const uint BRICK_ATLAS_LOG_LADO = 3u;
const uint BRICK_ATLAS_MASC_COL = 63u;           // TILE_W - 1

/** El indice local de una muestra dentro del brick: `lx + 8*lz + 64*ly`. ESPEJO de `BrickAtlas.local`. */
uint orgBrickLocal(uvec3 m) {
    return (m.x & 7u) | ((m.z & 7u) << BRICK_ATLAS_LOG_LADO) | ((m.y & 7u) << (2u * BRICK_ATLAS_LOG_LADO));
}

/** El texel del atlas de un brick y un indice local. ESPEJO de `BrickAtlas.texelX` / `texelY`. (o_-) */
ivec2 orgBrickAtlasTexel(uint slot, uint local) {
    uint x = (slot % BRICK_ATLAS_POR_FILA) * BRICK_ATLAS_TILE_W + (local & BRICK_ATLAS_MASC_COL);
    uint y = (slot / BRICK_ATLAS_POR_FILA) * BRICK_ATLAS_TILE_H + (local >> (2u * BRICK_ATLAS_LOG_LADO));
    return ivec2(int(x), int(y));
}
