#version 450

// [DELTA] P8 (2026-10-21): LA SOMBRA DE LAS ENTIDADES (la que proyecta un mob sobre el terreno).
//
// QUE HACE: cada entidad proyecta su propia silueta a lo largo de la luz que la ilumina, y el
// resultado es un factor por MUESTRA (0..255) que el composito (`field_splat.csh`) le resta a la luz.
//
// POR QUE "CADA ENTIDAD PROYECTA" Y NO "CADA MUESTRA BUSCA" (la inversion que lo hace barato):
//   - La version obvia seria "cada muestra traza un rayo hacia la luz y pregunta si choca con un
//     mob" => 131.072 rayos por frame (el atlas entero) x N entidades => carisimo.
//   - Aqui es al reves: por cada entidad se traza el TRAMO entre la entidad y su emisor dominante, y
//     en cada paso del tramo se marca la CAJA de la entidad (trasladada) => la sombra es exactamente
//     el PARALELEPIPEDO que barre la caja a lo largo de la luz => ~30.000 escrituras por frame.
//
// LA LUZ: el emisor DOMINANTE de la posicion de la entidad (el de mayor brillo segun la ley de
// vanilla, CON oclusion: si un muro lo tapa, no cuenta). Se busca EN LA GPU con el mismo codigo del
// horneado (el SSBO de emisores y el de ocupacion ya estan ahi) => no hace falta ningun atlas nuevo
// ni tocar el near tier.
//
// LA FORMA: la caja de la entidad (su hitbox) mas un cubo "cabeza" arriba (los mobs tienen cabeza;
// sin ella la sombra seria un simple prisma vertical y no se leeria como un mob). Las dos cajas se
// barren juntas a lo largo de la luz.
//
// EL RESULTADO se escribe en un atlas de 1 byte por MUESTRA (la misma grilla que el campo), que el
// composito lee: `luz *= (1 - sombra * k)`. Es un RECORTE de la luz que ya hay (no una luz nueva)
// => no aparece doble luz ni cambia el tono => combina con la luz de bloque por construccion.

layout (local_size_x = 64) in;

// El atlas de sombra: 1 byte por muestra (R8_UNORM), la misma grilla que el campo.
// OJO: es UNORM y no UINT porque el `VulkanImage.Builder.formatSize()` del vendor solo conoce
// R8_UNORM (1 byte): con R8_UINT la imagen se creaba con tamano 0 => DEVICE LOST (medido 2 veces).
layout (binding = 0, r8) writeonly uniform image2D shadowAtlas;

// Las entidades de este frame. DOS ZONAS del mismo SSBO:
//   - las CABECERAS (8 uints por entidad, los primeros MAX*8):
//     [0..2] = la posicion en bloques de MUNDO (enteros)
//     [3]    = flags (bit 0 = tiene cajas)
//     [4]    = cuantas cajas tiene
//     [5]    = el yaw del CUERPO en centesimas de grado (con signo)
//     [6..7] = relleno
//   - las CAJAS (6 uints por caja): centro x,y,z en 1/16 de bloque (con signo) + semi x,y,z en 1/16.
//     La caja `c` de la entidad `n` esta en MAX*8 + n*MAX_CAJAS*6 + c*6.
layout (std430, binding = 1) readonly buffer EntityData {
    uint ent[];
};

// [DELTA] P8 (2026-10-21): los limites del SSBO de entidades (el espejo de `EntityShadowSources`).
const int ENT_MAX = 128;
const int ENT_HEADER_UINTS = 8;
const int ENT_MAX_CUBES = 12;
const int ENT_CUBE_UINTS = 6;
const int ENT_CUBE_BASE = ENT_MAX * ENT_HEADER_UINTS;

// Los emisores por seccion (el mismo formato que el horneado).
layout (std430, binding = 2) readonly buffer EmitterData {
    uint emitter[];
};

// La grilla de ocupacion (la oclusion).
layout (std430, binding = 3) readonly buffer OccupancyData {
    uint words[];
};

layout (push_constant) uniform ShadowPush {
    uint orgSecX;
    uint orgSecY;
    uint orgSecZ;
    uint range;       // el alcance del near tier (en bloques)
    uint count;       // cuantas entidades hay en el buffer
    float k;          // la atenuacion de la sombra (0 = sin sombra)
    uint strict;      // la oclusion ESTRICTA (el mismo flag que el horneado)
    uint mode;        // 0 = limpiar el atlas; 1 = proyectar las sombras
    uint pad0;        // el bloque de push constant tiene que coincidir EXACTAMENTE con el espejo Java
} pc;

// EL ATLAS: 1024 x 128 texeles (1 byte por muestra).
const uint ATLAS_W = 1024u;
const uint ATLAS_H = 128u;
const uint ATLAS_TEXELS = ATLAS_W * ATLAS_H;

// La oclusion, el anillo y el layout del atlas (compartidos con el horneado y el far tier).
#include "organellium_occlusion.glsl"

// El tope de emisores por seccion (TIENE QUE SER IGUAL que en Java y en el horneado).
const uint EMITTER_UINTS = 65u;
const uint MAX_EMITTERS = 32u;

/**
 * Marca en el atlas de sombra todas las muestras dentro de la caja centrada en `c`.
 * OJO: la muestra es de 2x2x2 bloques y su indice dentro de la seccion es (lx, ly, lz).
 */
void marcarCaja(vec3 c, vec3 semi) {
    ivec3 lo = ivec3(floor(c - semi));
    ivec3 hi = ivec3(ceil(c + semi));
    ivec3 org = ivec3(int(pc.orgSecX), int(pc.orgSecY), int(pc.orgSecZ));
    for (int y = lo.y; y <= hi.y; y++) {
        for (int z = lo.z; z <= hi.z; z++) {
            for (int x = lo.x; x <= hi.x; x++) {
                ivec3 sec = ivec3(orgSectionOf(x), orgSectionOf(y), orgSectionOf(z));
                ivec3 rel = sec - org;
                if (rel.x < 0 || rel.x >= BOX_X || rel.y < 0 || rel.y >= BOX_Y
                        || rel.z < 0 || rel.z >= BOX_Z) {
                    continue;                   // fuera de la caja: sin dato
                }
                // El indice local dentro de la seccion (0..15) y el de la muestra (0..7).
                int lx = (x - sec.x * 16) >> 1;
                int ly = (y - sec.y * 16) >> 1;
                int lz = (z - sec.z * 16) >> 1;
                if (lx < 0 || lx > 7 || ly < 0 || ly > 7 || lz < 0 || lz > 7) {
                    continue;
                }
                int slot = orgRingSlot(sec);
                int tileX = slot % TILES_PER_ROW;
                int tileY = slot / TILES_PER_ROW;
                ivec2 texel = ivec2(tileX * TILE_W + ly * 8 + lx, tileY * TILE_H + lz);
                imageStore(shadowAtlas, texel, vec4(1.0));
            }
        }
    }
}

void main() {
    int id = int(gl_GlobalInvocationID.x);

    // [DELTA] P8 (2026-10-21): EL MODO "LIMPIAR". El atlas es de ESTE frame (los mobs se mueven)
    // => hay que vaciarlo cada frame. Se hace AQUI (un dispatch trivial) y NO con
    // `vkCmdClearColorImage`: el clear nativo + sus transiciones de layout mataban la GPU
    // (VK_ERROR_DEVICE_LOST en el primer frame, medido el 2026-10-21 => el aislaje fue: con el
    // compute apagado (pero el clear vivo) => SIGUE crasheando => el culpable es el clear, no el
    // compute). Con el clear dentro del compute no hay transiciones ni API nativa de por medio.
    if (pc.mode == 0u) {
        if (id >= int(ATLAS_TEXELS)) {
            return;
        }
        ivec2 texel = ivec2(int(id % int(ATLAS_W)), int(id / int(ATLAS_W)));
        imageStore(shadowAtlas, texel, vec4(0.0));
        return;
    }

    if (id >= int(pc.count)) {
        return;
    }
    int base = id * ENT_HEADER_UINTS;
    ivec3 blk = ivec3(int(ent[base + 0]), int(ent[base + 1]), int(ent[base + 2]));
    uint flags = ent[base + 3];
    int nCajas = int(ent[base + 4]);
    // El yaw del cuerpo (centesimas de grado) => las cajas (en espacio local) se rotan aqui.
    float yaw = float(int(ent[base + 5])) * 0.01 * 0.017453292;   // grados -> radianes
    float cy = cos(yaw);
    float sy = sin(yaw);

    ivec3 org = ivec3(int(pc.orgSecX), int(pc.orgSecY), int(pc.orgSecZ));
    int range = int(pc.range);
    if (range < 4) {
        range = 4;
    }
    int nb = (range + 15) / 16;
    if (nb < 1) {
        nb = 1;
    }
    if (nb > 4) {
        nb = 4;
    }

    // EL EMISOR DOMINANTE (en la posicion de la entidad), con la MISMA ley que el horneado.
    ivec3 sec = ivec3(orgSectionOf(blk.x), orgSectionOf(blk.y), orgSectionOf(blk.z));
    int best = 0;
    ivec3 bestPos = blk;
    for (int dy = -nb; dy <= nb; dy++) {
        for (int dz = -nb; dz <= nb; dz++) {
            for (int dx = -nb; dx <= nb; dx++) {
                ivec3 nsec = sec + ivec3(dx, dy, dz);
                ivec3 nrel = nsec - org;
                if (nrel.x < 0 || nrel.x >= BOX_X || nrel.y < 0 || nrel.y >= BOX_Y
                        || nrel.z < 0 || nrel.z >= BOX_Z) {
                    continue;                   // fuera de la caja: no hay dato
                }
                int nslot = orgRingSlot(nsec);
                uint n = min(emitter[nslot * EMITTER_UINTS], MAX_EMITTERS);
                for (uint e = 0u; e < n; e++) {
                    uint u0 = emitter[nslot * EMITTER_UINTS + 1u + e * 2u];
                    int level = int((u0 >> 12) & 15u);
                    if (level <= 0) {
                        continue;
                    }
                    ivec3 ep = nsec * 16 + ivec3(int(u0 & 15u), int((u0 >> 4) & 15u),
                            int((u0 >> 8) & 15u));
                    int reach = level;
                    if (reach > range) {
                        reach = range;
                    }
                    int dist = max(abs(blk.x - ep.x), max(abs(blk.y - ep.y), abs(blk.z - ep.z)));
                    if (dist >= reach) {
                        continue;
                    }
                    int i255 = (reach - dist) * 255 / reach;
                    if (i255 <= best) {
                        continue;               // no es mejor que el que ya hay
                    }
                    // La oclusion: el emisor tiene que ILUMINAR a la entidad (si hay un muro en medio,
                    // esa luz no llega => la entidad esta en la oscuridad => su sombra no importa y
                    // la direccion seria la equivocada).
                    if (occluded(ep, blk, org, pc.strict != 0u)) {
                        continue;
                    }
                    best = i255;
                    bestPos = ep;
                }
            }
        }
    }
    if (best <= 0) {
        return;                               // la entidad esta a oscuras: su sombra no se ve
    }

    // EL BARRIDO: la caja de la entidad (y su cabeza) barre el tramo hasta el emisor.
    vec3 p = vec3(blk);
    vec3 lp = vec3(bestPos);
    vec3 dir = lp - p;
    float len = length(dir);
    if (len < 0.001) {
        return;                               // la entidad esta EN el emisor: no hay sombra que hacer
    }
    dir /= len;
    int steps = int(ceil(len * 2.0));          // un paso cada medio bloque
    bool tieneCajas = (flags & 1u) != 0u;
    if (!tieneCajas || nCajas <= 0) {
        return;
    }
    int cubeBase = ENT_CUBE_BASE + id * ENT_MAX_CUBES * ENT_CUBE_UINTS;
    for (int c = 0; c < nCajas && c < ENT_MAX_CUBES; c++) {
        int cb = cubeBase + c * ENT_CUBE_UINTS;
        // La caja del modelo (1/16 de bloque), rotada por el yaw del cuerpo.
        vec3 local = vec3(float(int(ent[cb])), float(int(ent[cb + 1])), float(int(ent[cb + 2]))) / 16.0;
        vec3 semi = vec3(float(int(ent[cb + 3])), float(int(ent[cb + 4])), float(int(ent[cb + 5]))) / 16.0;
        // La rotacion del yaw de Minecraft (antihoraria vista desde arriba): x' = x*cos + z*sin.
        vec3 centro = vec3(local.x * cy + local.z * sy, local.y, -local.x * sy + local.z * cy);
        // La semi-extension no rota (la silueta se acepta en el marco rotado: es una aproximacion
        // de un bloque, y la diferencia es sub-bloque).
        for (int s = 0; s <= steps; s++) {
            vec3 p = vec3(blk) + centro;
            vec3 d = lp - p;
            float l = length(d);
            if (l < 0.001) {
                continue;
            }
            vec3 dir = d / l;
            for (int t = 0; t <= int(ceil(l * 2.0)); t++) {
                marcarCaja(p + dir * (float(t) * 0.5), semi);
            }
        }
    }
}
