#version 450

// [DELTA] C1 (2026-10-19): EL HORNEADO DEL CAMPO DE IRRADIANCIA. Ver docs/plans/luz-vigente.md (C1, 3.3).
//
// QUE HACE: escribe, para cada muestra del campo, la luz que llega de un emisor. Es el reemplazo del
// lightmap: en vez de una tabla 2D (nivelBloque, nivelCielo) que NO PUEDE llevar color (la tabla es
// 2D => aplica el mismo color a todas las posiciones con ese nivel), un volumen espacial con RGB.
//
// POR QUE ESTE SHADER EXISTE Y NO SE HACE EN EL FRAGMENT: el costo. Hoy el fragment paga, POR PIXEL Y
// POR FRAME, un fetch del lightmap + un march DDA + un loop de K fuentes. Aca el trabajo se paga POR
// MUESTRA Y POR CAMBIO (y la luz cambia poco) => el fragment queda con UN fetch.
//
// ARITMETICA ENTERA A PROPOSITO: la sonda de C1 compara el contenido de esta textura contra una
// referencia de CPU. Con enteros la comparacion es EXACTA (no por tolerancia) -- y la leccion #3 de L1
// fue justo esa: "aritmetica distinta en los dos lados" (el shader sumaba en uint con vuelta y la CPU
// en 64 bits) hizo que la verificacion MIENTIERA con el transporte perfecto. (o_O)
//
// QUE NO HACE TODAVIA (declarado, para que nadie crea que esta):
//   - NO OCLUYE. La visibilidad entra en C1b con el march sobre la MISMA grilla de L1. Por eso este
//     shader todavia no lee la grilla: declarar un binding que no se usa es peor que no declararlo
//     (glslang lo elimina del SPIR-V y el descriptor set layout de Java queda con una entrada de mas).
//   - NO REBOTA (GI = C4) y NO ESCRIBE EL CANAL DE CIELO (C2). El canal A va en 0.

layout (local_size_x = 64) in;

// El campo. R8G8B8A8_UINT: bytes EXACTOS de ida y vuelta. Un `rgba8` (unorm) metia floats en el camino
// de verificacion, y ahi no queremos redondeos de ningun tipo.
layout (binding = 0, rgba8ui) uniform writeonly uimage2D fieldImage;

layout (push_constant) uniform BakeData {
    // xyz = posicion del emisor en BLOQUES relativo al ORIGEN DE LA CAJA; w = nivel (0..15).
    ivec4 emitter;
    // rgb = color del emisor (0..255); a = reservado.
    ivec4 color;
} bake;

const uint SLOTS = 256u;
const uint SAMPLES_PER_SECTION = 512u;
const uint TOTAL_SAMPLES = SLOTS * SAMPLES_PER_SECTION;

const int BOX_X = 8;
const int BOX_Z = 8;

// Media resolucion: 8 muestras por eje de seccion => 1 muestra cada 2 bloques. No es un compromiso:
// es la resolucion EFECTIVA del smooth lighting de vanilla, que promedia 4 voxeles por vertice.
const int LATTICE = 8;

// Atlas 2D (1024 x 128 texeles). El vendor no tiene texturas 3D y no hacen falta: la grilla de L1 ya
// es un atlas 2D y el shader ya sabe calcular el tile desde la posicion. Un tile = los 8 cortes de 8x8
// de la seccion, puestos en fila (por eso TILE_W = 64 y TILE_H = 8).
const int TILE_W = 64;
const int TILE_H = 8;
const int TILES_PER_ROW = 16;

void main() {
    uint gid = gl_GlobalInvocationID.x;
    if (gid >= TOTAL_SAMPLES) {
        return;
    }

    uint slot = gid / SAMPLES_PER_SECTION;
    uint s = gid % SAMPLES_PER_SECTION;
    int lx = int(s & 7u);
    int lz = int((s >> 3) & 7u);
    int ly = int((s >> 6) & 7u);

    // slot -> seccion: la MISMA formula que VoxelOccupancyBuffer.writeSlot en Java y que orgSolid del
    // terrain.fsh. Si divergen, la luz cae en la seccion equivocada y el sintoma es "la luz esta
    // corrida", que se diagnostica mal.
    int sx = int(slot) % BOX_X;
    int rest = int(slot) / BOX_X;
    int sz = rest % BOX_Z;
    int sy = rest / BOX_Z;

    // La muestra cubre 2x2x2 bloques: se usa la esquina (el bloque de menor coordenada).
    ivec3 blk = ivec3(sx * 16 + lx * 2, sy * 16 + ly * 2, sz * 16 + lz * 2);

    // Falloff tipo vanilla: 1 nivel por bloque de distancia MANHATTAN. Es lo que hace que la luz de MC
    // sea "blocky" (diamante, no esfera) y el plan lo pide explicito: la esencia minimalista se respeta.
    ivec3 d = blk - bake.emitter.xyz;
    int dist = abs(d.x) + abs(d.y) + abs(d.z);
    int lvl = max(0, bake.emitter.w - dist);

    // 0..15 -> 0..255 y multiplicado por el color del emisor, todo en ENTEROS (nada de floats: la
    // comparacion contra la CPU tiene que ser exacta).
    uint lvl17 = uint(lvl) * 17u;
    uint r = (lvl17 * uint(bake.color.r)) / 255u;
    uint g = (lvl17 * uint(bake.color.g)) / 255u;
    uint b = (lvl17 * uint(bake.color.b)) / 255u;

    int tileX = int(slot) % TILES_PER_ROW;
    int tileY = int(slot) / TILES_PER_ROW;
    ivec2 texel = ivec2(tileX * TILE_W + ly * 8 + lx, tileY * TILE_H + lz);

    imageStore(fieldImage, texel, uvec4(r, g, b, 0u));
}
