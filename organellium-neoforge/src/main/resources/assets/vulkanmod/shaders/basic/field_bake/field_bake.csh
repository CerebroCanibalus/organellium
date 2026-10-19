#version 450

// [DELTA] C1c (2026-10-19): EL HORNEADO DEL CAMPO DE IRRADIANCIA, con los EMISORES REALES.
// Ver docs/plans/luz-vigente.md (Batch 1, C1c; y C1, seccion 3).
//
// QUE HACE: escribe, para cada muestra del campo, la luz que llega de los bloques que emiten. Es el
// reemplazo del lightmap: en vez de una tabla 2D (nivelBloque, nivelCielo) que NO PUEDE llevar color (es
// 2D: aplica el mismo color a todas las posiciones con ese nivel), un volumen espacial con RGB.
//
// POR QUE ESTE SHADER EXISTE Y NO SE HACE EN EL FRAGMENT: el costo. Hoy el fragment paga, POR PIXEL Y
// POR FRAME, un fetch del lightmap + un march DDA + un loop de K fuentes. Aca el trabajo se paga POR
// MUESTRA Y POR CAMBIO (y la luz cambia poco) => el fragment queda con UN fetch.
//
// ARITMETICA ENTERA A PROPOSITO: la sonda compara el contenido de esta textura contra una referencia de
// CPU. Con enteros la comparacion es EXACTA (no por tolerancia) -- y la leccion #3 de L1 fue justo esa:
// "aritmetica distinta en los dos lados" hizo que la verificacion MIENTIERA con el transporte perfecto.
//
// COMO SE COMBINAN VARIOS EMISORES (y por que asi): la INTENSIDAD es el MAXIMO de los niveles (que es lo
// que hace vanilla: un bloque de luz tiene UN nivel, el mayor que le llega) y el COLOR es el promedio
// PESADO POR NIVEL. Con dos antorchas iguales da una antorcha; con una antorcha y una lampara de mar da
// la mezcla, con la intensidad de la mas fuerte. Sumar intensidades daria un blanco saturado en cuanto
// hubiera dos luces cerca, que es justo lo que no queremos.
//
// QUE NO HACE TODAVIA (declarado, para que nadie crea que esta):
//   - NO OCLUYE: el march sobre la grilla de L1 entra en C1b. Hoy la luz ATRAVIESA las paredes.
//   - NO REBOTA (GI = C4) y NO ESCRIBE EL CANAL DE CIELO (C2). El canal A va en 0.

layout (local_size_x = 64) in;

// El campo. R8G8B8A8_UINT: bytes EXACTOS de ida y vuelta. Un `rgba8` (unorm) metia floats en el camino
// de verificacion, y ahi no queremos redondeos de ningun tipo.
layout (binding = 0, rgba8ui) uniform writeonly uimage2D fieldImage;

// Los emisores por seccion (SectionEmitters): [count, u0, u1, u0, u1, ...] con UINTS_PER_SECTION = 17.
layout (std430, binding = 1) readonly buffer EmitterData {
    uint emitters[];
};

const uint SLOTS = 256u;
const uint SAMPLES_PER_SECTION = 512u;
const uint TOTAL_SAMPLES = SLOTS * SAMPLES_PER_SECTION;
const uint EMITTER_UINTS = 17u;
const uint MAX_EMITTERS = 8u;

const int BOX_X = 8;
const int BOX_Y = 4;
const int BOX_Z = 8;

// Media resolucion: 8 muestras por eje de seccion => 1 muestra cada 2 bloques. No es un compromiso: es
// la resolucion EFECTIVA del smooth lighting de vanilla, que promedia 4 voxeles por vertice.
const int LATTICE = 8;

// Atlas 2D (1024 x 128 texeles). El vendor no tiene texturas 3D y no hacen falta: la grilla de L1 ya es
// un atlas 2D y el shader ya sabe calcular el tile desde la posicion. Un tile = los 8 cortes de 8x8 de
// la seccion, puestos en fila (por eso TILE_W = 64 y TILE_H = 8).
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

    // La muestra cubre 2x2x2 bloques: se usa la esquina (el bloque de menor coordenada). El espacio es
    // RELATIVO AL ORIGEN DE LA CAJA, que es el mismo en el que vienen los emisores.
    ivec3 blk = ivec3(sx * 16 + lx * 2, sy * 16 + ly * 2, sz * 16 + lz * 2);

    // La luz CRUZA los bordes de seccion: una antorcha a un bloque del borde ilumina la seccion vecina.
    // Por eso se recorren las 27 vecinas (3x3x3). Sin esto quedaria un corte recto de luz en cada borde.
    uint sumLvl = 0u;
    uint sumR = 0u;
    uint sumG = 0u;
    uint sumB = 0u;
    uint maxLvl = 0u;

    for (int dy = -1; dy <= 1; dy++) {
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                int nsx = sx + dx;
                int nsy = sy + dy;
                int nsz = sz + dz;
                if (nsx < 0 || nsx >= BOX_X || nsy < 0 || nsy >= BOX_Y || nsz < 0 || nsz >= BOX_Z) {
                    continue;
                }
                uint nslot = uint(((nsy * BOX_Z) + nsz) * BOX_X + nsx);
                uint count = min(emitters[nslot * EMITTER_UINTS], MAX_EMITTERS);
                for (uint e = 0u; e < count; e++) {
                    uint u0 = emitters[nslot * EMITTER_UINTS + 1u + e * 2u];
                    uint u1 = emitters[nslot * EMITTER_UINTS + 2u + e * 2u];
                    ivec3 ep = ivec3(nsx * 16 + int(u0 & 15u),
                                     nsy * 16 + int((u0 >> 4) & 15u),
                                     nsz * 16 + int((u0 >> 8) & 15u));
                    int level = int((u0 >> 12) & 15u);
                    // Falloff tipo vanilla: 1 nivel por bloque de distancia MANHATTAN. Es lo que hace
                    // que la luz de MC sea "blocky" (diamante, no esfera) y el plan lo pide explicito.
                    int dist = abs(blk.x - ep.x) + abs(blk.y - ep.y) + abs(blk.z - ep.z);
                    int lvl = max(0, level - dist);
                    if (lvl == 0) {
                        continue;
                    }
                    sumLvl += uint(lvl);
                    sumR += uint(lvl) * (u1 & 255u);
                    sumG += uint(lvl) * ((u1 >> 8) & 255u);
                    sumB += uint(lvl) * ((u1 >> 16) & 255u);
                    maxLvl = max(maxLvl, uint(lvl));
                }
            }
        }
    }

    uint r = 0u;
    uint g = 0u;
    uint b = 0u;
    if (sumLvl > 0u) {
        // 0..15 -> 0..255 (x17) y multiplicado por el color PROMEDIO PESADO POR NIVEL.
        uint v17 = maxLvl * 17u;
        r = (v17 * (sumR / sumLvl)) / 255u;
        g = (v17 * (sumG / sumLvl)) / 255u;
        b = (v17 * (sumB / sumLvl)) / 255u;
    }

    int tileX = int(slot) % TILES_PER_ROW;
    int tileY = int(slot) / TILES_PER_ROW;
    ivec2 texel = ivec2(tileX * TILE_W + ly * 8 + lx, tileY * TILE_H + lz);

    // A = 0: la visibilidad de cielo todavia no se hornea (C2).
    imageStore(fieldImage, texel, uvec4(r, g, b, 0u));
}
