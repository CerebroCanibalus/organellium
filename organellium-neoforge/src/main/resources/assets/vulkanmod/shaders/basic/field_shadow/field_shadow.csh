#version 450

// [DELTA] P8 (2026-10-21): LA SOMBRA DE LAS ENTIDADES (la silueta proyectada).
//
// QUE HACE: cada entidad proyecta su SILUETA sobre la luz que la ilumina. La silueta es la union de
// las cajas de su MODELO (la cabeza, el pelo, el cuerpo, los brazos, las piernas) => lo que se ve en
// el suelo es la silueta del mob, no un rectángulo.
//
// LA INVERSION (lo que lo hace barato): no es "cada muestra busca un mob" (131.072 rayos por frame)
// sino "cada mob proyecta su sombra" (~30.000 escrituras).
//
// EL SDF (la idea del General, 2026-10-21): la distancia con signo a la union de las cajas. Y aqui
// sale GRATIS: el SDF de una caja es ANALITICO (no hay que tabular nada) y el de la union es el
// minimo => la silueta entera del mob cabe en 7 cajas de 6 numeros, sin CPU, sin tablas, sin memoria.
//
// EL BARRIDO DE LA SILUETA: desde el centro de la entidad se lanzan K rayos en un disco alrededor de
// la DIRECCION DE LA LUZ (la silueta que se ve desde la luz) y cada uno se marcha con el SDF hasta
// tocar la superficie => el punto exacto del borde. Ese punto, seguido en la direccion de la luz,
// es su sombra => se marcan las muestras que atraviesa (hasta el alcance del emisor).
//
// OJO: las cajas llegan YA EN EL MUNDO (la CPU las rota por el yaw del cuerpo), asi que aqui no hay
// que rotar nada.

layout (local_size_x = 64) in;

// El atlas de sombra: 1 byte por MUESTRA (la misma grilla que el campo).
// OJO: es UNORM y no UINT porque el `VulkanImage.Builder.formatSize()` del vendor solo conoce
// R8_UNORM (1 byte): con R8_UINT la imagen se creaba con tamano 0 => DEVICE LOST (medido 2 veces).
layout (binding = 0, r8) writeonly uniform image2D shadowAtlas;

// Las entidades de este frame. DOS ZONAS del mismo SSBO:
//   - las CABECERAS (8 uints por entidad, los primeros MAX*8):
//     [0..2] = la posicion en bloques de MUNDO (enteros)
//     [3]    = flags
//     [4]    = cuantas cajas tiene
//     [5]    = (reservado)
//     [6..7] = (reservado)
//   - las CAJAS (6 uints por caja): centro x,y,z en 1/16 de bloque (con signo) + semi x,y,z en 1/16.
//     La caja `c` de la entidad `n` esta en MAX*8 + n*MAX_CAJAS*6 + c*6.
layout (std430, binding = 1) readonly buffer EntityData {
    uint ent[];
};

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
    uint pad0;
} pc;

// [DELTA] P8 (2026-10-21): los limites del SSBO de entidades (el espejo de `EntityShadowSources`).
const int ENT_MAX = 128;
const int ENT_HEADER_UINTS = 8;
const int ENT_MAX_CUBES = 12;
const int ENT_CUBE_UINTS = 6;
const int ENT_CUBE_BASE = ENT_MAX * ENT_HEADER_UINTS;

// EL ATLAS: 1024 x 128 texeles (1 byte por muestra, la misma grilla que el campo).
const uint ATLAS_W = 1024u;
const uint ATLAS_H = 128u;
const uint ATLAS_TEXELS = ATLAS_W * ATLAS_H;

// Los rayos por entidad para muestrear la silueta (un disco de Fibonacci).
const int SILUETTE_RAYS = 16;

// El tope de emisores por seccion (TIENE QUE SER IGUAL que en Java y en el horneado).
const uint EMITTER_UINTS = 65u;
const uint MAX_EMITTERS = 32u;

// La oclusion, el anillo y el layout del atlas (compartidos con el horneado y el far tier).
#include "organellium_occlusion.glsl"

/**
 * EL SDF DE LA SILUETA: la distancia con signo a la UNION de las cajas del modelo.
 *   - el SDF de una caja es analitico (sin tablas);
 *   - la union es el minimo de las distancias (con su signo) => la silueta entera del mob.
 * OJO: las cajas llegan YA EN EL MUNDO (la CPU las rota por el yaw del cuerpo) => aqui no hay que
 * rotar nada.
 */
float siluetaSDF(vec3 p, int cubeBase, int n) {
    float d = 1e9;
    for (int i = 0; i < n; i++) {
        int cb = cubeBase + i * ENT_CUBE_UINTS;
        vec3 c = vec3(float(int(ent[cb])), float(int(ent[cb + 1])), float(int(ent[cb + 2]))) / 16.0;
        vec3 h = vec3(float(int(ent[cb + 3])), float(int(ent[cb + 4])), float(int(ent[cb + 5]))) / 16.0;
        vec3 q = abs(p - c) - h;
        // La distancia con signo a una caja: negativa DENTRO.
        float sd = length(max(q, vec3(0.0))) + min(max(q.x, max(q.y, q.z)), 0.0);
        d = min(d, sd);
    }
    return d;
}

/** El CENTRO de la silueta (el centro de la caja que la envuelve). */
vec3 siluetaCentro(int cubeBase, int n) {
    vec3 lo = vec3(1e9);
    vec3 hi = vec3(-1e9);
    for (int i = 0; i < n; i++) {
        int cb = cubeBase + i * ENT_CUBE_UINTS;
        vec3 c = vec3(float(int(ent[cb])), float(int(ent[cb + 1])), float(int(ent[cb + 2]))) / 16.0;
        vec3 h = vec3(float(int(ent[cb + 3])), float(int(ent[cb + 4])), float(int(ent[cb + 5]))) / 16.0;
        lo = min(lo, c - h);
        hi = max(hi, c + h);
    }
    return (lo + hi) * 0.5;
}

/** Marca la MUESTRA del campo que contiene el punto `p` (la sombra vive en la grilla del campo). */
void marcarMuestra(vec3 p) {
    ivec3 b = ivec3(floor(p));
    ivec3 sec = ivec3(orgSectionOf(b.x), orgSectionOf(b.y), orgSectionOf(b.z));
    ivec3 org = ivec3(int(pc.orgSecX), int(pc.orgSecY), int(pc.orgSecZ));
    ivec3 rel = sec - org;
    if (rel.x < 0 || rel.x >= BOX_X || rel.y < 0 || rel.y >= BOX_Y
            || rel.z < 0 || rel.z >= BOX_Z) {
        return;                           // fuera de la caja de luz: sin dato
    }
    // El indice de la MUESTRA dentro de la seccion (cada muestra son 2x2x2 bloques).
    int mx = (b.x - sec.x * 16) / 2;
    int my = (b.y - sec.y * 16) / 2;
    int mz = (b.z - sec.z * 16) / 2;
    if (mx < 0 || mx > 7 || my < 0 || my > 7 || mz < 0 || mz > 7) {
        return;
    }
    int slot = orgRingSlot(sec);
    int tileX = slot % TILES_PER_ROW;
    int tileY = slot / TILES_PER_ROW;
    ivec2 texel = ivec2(tileX * TILE_W + my * 8 + mx, tileY * TILE_H + mz);
    imageStore(shadowAtlas, texel, vec4(1.0));
}

void main() {
    int id = int(gl_GlobalInvocationID.x);

    // [DELTA] P8 (2026-10-21): EL MODO "LIMPIAR". El atlas es de ESTE frame (los mobs se mueven)
    // => hay que vaciarlo cada frame. Se hace AQUI (un dispatch trivial) y NO con
    // `vkCmdClearColorImage`: el clear nativo + sus transiciones de layout mataban la GPU
    // (VK_ERROR_DEVICE_LOST en el primer frame, medido el 2026-10-21).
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
    int nCajas = int(ent[base + 4]);
    if (nCajas <= 0) {
        return;
    }
    int cubeBase = ENT_CUBE_BASE + id * ENT_MAX_CUBES * ENT_CUBE_UINTS;

    // ---------------------------------------------------------------------------------------
    // 1) EL EMISOR DOMINANTE (el que ilumina a la entidad). Se busca por brillo (la ley de
    //    vanilla) y solo se hace el march de oclusion del MEJOR: antes se hacia un march por
    //    emisor (4000 pasos por entidad) => ahora 1.
    // ---------------------------------------------------------------------------------------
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
    ivec3 sec = ivec3(orgSectionOf(blk.x), orgSectionOf(blk.y), orgSectionOf(blk.z));
    int best = 0;
    int bestReach = 0;
    ivec3 bestPos = blk;
    for (int dy = -nb; dy <= nb; dy++) {
        for (int dz = -nb; dz <= nb; dz++) {
            for (int dx = -nb; dx <= nb; dx++) {
                ivec3 nsec = sec + ivec3(dx, dy, dz);
                ivec3 nrel = nsec - org;
                if (nrel.x < 0 || nrel.x >= BOX_X || nrel.y < 0 || nrel.y >= BOX_Y
                        || nrel.z < 0 || nrel.z >= BOX_Z) {
                    continue;               // fuera de la caja: no hay dato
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
                    int dist = max(abs(blk.x - ep.x), max(abs(blk.y - ep.y), abs(abs(blk.z - ep.z))));
                    if (dist >= reach) {
                        continue;
                    }
                    int i255 = (reach - dist) * 255 / reach;
                    if (i255 > best) {
                        best = i255;
                        bestReach = reach;
                        bestPos = ep;
                    }
                }
            }
        }
    }
    if (best <= 0) {
        return;                           // la entidad esta a oscuras: su sombra no se ve
    }
    // La oclusion del emisor (UN solo march): si un muro lo tapa, esa luz no llega a la entidad.
    if (occluded(bestPos, blk, org, pc.strict != 0u)) {
        return;
    }

    // ---------------------------------------------------------------------------------------
    // 2) LA DIRECCION DE LA LUZ (del emisor hacia la entidad) y el centro de la silueta.
    // ---------------------------------------------------------------------------------------
    vec3 dir = normalize(vec3(bestPos) - vec3(blk));
    vec3 centro = siluetaCentro(cubeBase, nCajas);
    // La base del disco: perpendicular a la luz.
    vec3 up = abs(dir.y) > 0.9 ? vec3(1.0, 0.0, 0.0) : vec3(0.0, 1.0, 0.0);
    vec3 u = normalize(cross(dir, up));
    vec3 v = cross(dir, u);

    // ---------------------------------------------------------------------------------------
    // 3) LA SILUETA: K rayos en un disco alrededor de la luz, marchados con el SDF hasta la
    //    superficie. Cada punto del borde es un punto de la sombra.
    // ---------------------------------------------------------------------------------------
    for (int k = 0; k < SILUETTE_RAYS; k++) {
        float fi = float(k) + 0.5;
        float r = sqrt(fi / float(SILUETTE_RAYS));       // 0 (hacia la luz) .. 1 (perpendicular)
        float sinT = sqrt(max(0.0, 1.0 - r * r));
        float ph = 2.39996323 * fi;                      // la espiral de Fibonacci reparte el disco
        vec3 dRay = normalize(dir * (1.0 - r) + (u * cos(ph) + v * sin(ph)) * sinT);
        // El march: desde el centro (dentro) hacia afuera, con paso proporcional a la distancia.
        float t = 0.0;
        vec3 q = centro;
        bool ok = false;
        for (int i = 0; i < 24; i++) {
            q = centro + dRay * t;
            float sd = siluetaSDF(q, cubeBase, nCajas);
            if (sd > -0.002) {
                ok = true;
                break;                      // en (o fuera de) la superficie
            }
            t += max(-sd * 0.9 + 0.02, 0.02);   // dentro => avanzar hacia la superficie
            if (t > 4.0) {
                break;                      // la entidad es mas alta que eso
            }
        }
        if (!ok) {
            continue;
        }
        // 4) LA PROYECCION: desde el punto de la silueta, siguiendo la LUZ (dir) hasta el alcance
        //    del emisor => las muestras que quedan en sombra.
        for (float s = 0.0; s <= float(bestReach); s += 0.5) {
            marcarMuestra(q + dir * s);
        }
    }
}
