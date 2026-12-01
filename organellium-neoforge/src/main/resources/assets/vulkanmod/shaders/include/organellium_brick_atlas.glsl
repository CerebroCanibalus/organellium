// [DELTA] (2026-11-15) - LUMINA DISPERSA: EL ATLAS DE BRICKS, EN GLSL.
//
// ESPEJO de `BrickAtlas` (Java). Una formula de aqui y otra alli para la misma muestra = la luz de una
// seccion escrita en el brick de otra (landmine 111), y el sintoma es "la luz aparece desplazada", que se
// diagnostica como bug de muestreo. La puerta `BrickAtlasTest` compara constantes y formula.
//
// LAYOUT: brick = 8^3 = 512 muestras en un tile de 64 x 8. Indice local `l = lx + 8*lz + 64*ly`:
//   - columnas (0..63) = lx + 8*lz   => `l & 63`
//   - filas    (0..7)  = ly          => `l >> 6`
// Y DEBAJO de las 512 filas de bricks, 64 filas de ETIQUETAS (una por slot): 4096 x 576.
//
// ASCII puro. (o_-)

const uint BRICK_ATLAS_LADO = 8u;
const uint BRICK_ATLAS_MUESTRAS = 512u;          // 8^3
const uint BRICK_ATLAS_TILE_W = 64u;
const uint BRICK_ATLAS_TILE_H = 8u;
const uint BRICK_ATLAS_POR_FILA = 64u;
const uint BRICK_ATLAS_ANCHO = 4096u;
const uint BRICK_ATLAS_ALTO = 576u;
const uint BRICK_ATLAS_LOG_LADO = 3u;
const uint BRICK_ATLAS_MASC_COL = 63u;           // TILE_W - 1
const uint BRICK_ATLAS_TAG_FILA0 = 512u;         // FILAS * TILE_H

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

/** El texel de la ETIQUETA de un slot (la franja de debajo). ESPEJO de `BrickAtlas.tagX` / `tagY`. (o_-) */
ivec2 orgBrickTagTexel(uint slot) {
    return ivec2(int(slot % BRICK_ATLAS_POR_FILA),
                 int(BRICK_ATLAS_TAG_FILA0 + slot / BRICK_ATLAS_POR_FILA));
}

/** Empaqueta una etiqueta de 20 bits en R,G,B (8+8+4). (o_-) */
uvec4 orgBrickTagVec(uint etiqueta) {
    return uvec4(etiqueta & 255u, (etiqueta >> 8u) & 255u, (etiqueta >> 16u) & 15u, 0u);
}

/** Desempaqueta la etiqueta de un texel. ESPEJO de `orgBrickTagVec`. (o_-) */
uint orgBrickTagDe(uvec4 t) {
    return (t.r & 255u) | ((t.g & 255u) << 8u) | ((t.b & 15u) << 16u);
}
