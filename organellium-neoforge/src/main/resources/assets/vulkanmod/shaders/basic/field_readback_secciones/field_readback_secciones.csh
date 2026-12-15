#version 450
#include "organellium_layout.glsl"

// [DELTA] S5-L128 (2026-11-23): EL READBACK POR SECCION (para que el volumen +-128 sea barato).
//
// QUE HACE: copia SOLO los tiles de las secciones que se van a guardar, a un buffer COMPACTO (un tile
// detras de otro). Reemplaza, para el CACHE, el `field_readback` que copiaba el ATLAS ENTERO.
//
// POR QUE: el atlas con BOX_Y=16 (volumen de calidad +-128 en X,Y,Z) es 67 MB; el readback de siempre
// lo copia entero y x anillo (3-4) => 268 MB de memoria host-visible. Con esto, el buffer es
// `count * TILE_TEXELS` (count = secciones sucias de la tanda, acotado) => ~8 MB. Es lo que el General
// intuyo: "el cache existe para eso".
//
// POR QUE UN SHADER NUEVO Y NO TOCAR `field_readback`: ese otro shader lo COMPARTE la sonda de albedo
// (`probeAlbedo`), que copia el atlas ENTERO a proposito. Meterle la lista de slots romperia la sonda.
// Aqui se recibe la lista de SLOTS del anillo (uno por seccion) y se mapea cada uno a su tile.
//
// LAYOUT DEL TILE (identico a `OrganelliumField.extractTile`): el tile de un slot esta en el atlas en
// (tileX*TILE_W, tileY*TILE_H) con tileX = orgTileX(slot, tilesPerRow), tileY = orgTileY(slot, tilesPerRow); dentro del
// tile, el texel (x en 0..TILE_W, y en 0..TILE_H). El buffer compacto guarda, para el tile k, sus
// TILE_W*TILE_H texeles en [k*TILE_TEXELS, (k+1)*TILE_TEXELS), en el MISMO orden (y*TILE_W + x). (⌒‿⌒)

layout (local_size_x = 64) in;

// El atlas del campo (se LEE).
layout (binding = 0, rgba8ui) readonly uniform uimage2D fieldA;

// La salida compacta: count * tileTexels uints.
layout (std430, binding = 1) writeonly buffer ReadbackData {
    uint outData[];
};

// La lista de SLOTS (del anillo) a copiar, en el ORDEN en que la CPU espera los tiles.
layout (std430, binding = 2) readonly buffer SlotList {
    uint slots[];
};

layout (push_constant) uniform ReadbackPush {
    uint count;        // numero de tiles a copiar
    uint tileW;        // TILE_W (256)
    uint tileH;        // TILE_H (16)
    uint tilesPerRow;  // TILES_PER_ROW (16)
    uint tileTexels;   // tileW * tileH
    uint pad0;
    uint pad1;
} pc;

void main() {
    int id = int(gl_GlobalInvocationID.x);
    int total = int(pc.count) * int(pc.tileTexels);
    if (id >= total) {
        return;
    }
    int k = id / int(pc.tileTexels);
    int local = id - k * int(pc.tileTexels);
    int x = local % int(pc.tileW);
    int y = local / int(pc.tileW);
    uint slot = slots[k];
    int tileX = orgTileX(int(slot), int(pc.tilesPerRow));
    int tileY = orgTileY(int(slot), int(pc.tilesPerRow));
    ivec2 texel = ivec2(tileX * int(pc.tileW) + x, tileY * int(pc.tileH) + y);
    uvec4 t = imageLoad(fieldA, texel);
    outData[id] = t.r | (t.g << 8) | (t.b << 16) | (t.a << 24);
}
