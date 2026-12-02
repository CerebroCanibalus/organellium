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
    int orgSecX;
    int orgSecY;
    int orgSecZ;
    uint range;       // el alcance del near tier (en bloques)
    uint count;       // cuantas entidades hay en el buffer
    float k;          // la atenuacion de la sombra (0 = sin sombra)
    uint strict;      // la oclusion ESTRICTA (el mismo flag que el horneado)
    uint mode;        // 0 = limpiar el atlas; 1 = proyectar las sombras
    // [DELTA] P8-ter (2026-10-21): EL LATTICE (los sub-bloques por bloque: 1, 2 o 4) y el tamano del
    // atlas (para el clear). OJO: el bloque tiene que COINCIDIR con `SHADOW_PUSH` de Java (12
    // palabras). Los tres o ninguno.
    uint lattice;
    uint atlasW;
    uint atlasH;
    uint pad1;
    // [DELTA] LUMINA PERF (2026-12-02): CUANTOS TILES HAY QUE BORRAR (0 = ninguno, -1 = no cabe la
    // lista => se barre el atlas entero como antes). El bloque son 16 palabras: el mismo tamano que
    // `SHADOW_PUSH` de Java o `pushConstants` manda 4 bytes de menos y esto lee corrido. (o_-)
    uint nSlots;
    uint pad2;
    uint pad3;
    uint pad4;
} pc;

// [DELTA] P8 (2026-10-21): los limites del SSBO de entidades (el espejo de `EntityShadowSources`).
const int ENT_MAX = 128;
const int ENT_HEADER_UINTS = 8;
const int ENT_MAX_CUBES = 12;
const int ENT_CUBE_UINTS = 6;
const int ENT_CUBE_BASE = ENT_MAX * ENT_HEADER_UINTS;
// [DELTA] LUMINA PERF (2026-12-02): LA ZONA 3 = la lista de tiles a borrar (espejo de
// `EntityShadowSources.SLOT_ZONE_BASE`, que es MAX*HEADER_UINTS + MAX*MAX_CAJAS*CUBE_UINTS). (o_-)
const int ENT_SLOT_BASE = ENT_MAX * ENT_HEADER_UINTS + ENT_MAX * ENT_MAX_CUBES * ENT_CUBE_UINTS;

// [DELTA] P8-bis (2026-10-21): EL ATLAS DE SOMBRA A RESOLUCION DE BLOQUE.
//
// EL PROBLEMA que arregla (el "lo que mas duele" del General): el atlas era de 1 byte por MUESTRA
// (la grilla del campo: 2x2x2 bloques) => la silueta del mob salia QUANTIZADA a 2 bloques (la sombra
// se veía como una mancha gruesa con los bordes escalonados de 2 en 2).
//
// EL ARREGLO: el atlas pasa a 1 byte por BLOQUE. El layout: 256 tiles (el anillo) de 64x64 texeles;
// cada tile = una seccion de 16^3 bloques (16 rebanadas de z en una rejilla de 4x4 de 16x16).
// => 1024 x 1024 texeles = 1 MB (antes 128 KB). ESPEJO EXACTO del include de lectura
// (`organellium_field.glsl`, funcion `orgEntityShadow`): si divergen, la sombra sale corrida.
// [DELTA] P8-ter (2026-10-21): EL LAYOUT DEL ATLAS, PARAMETRADO POR EL LATTICE.
//
// EL LATTICE (N) = cuantos SUB-BLOQUES tiene cada bloque. El General (2026-10-21): "la sombra esta
// algo distanciada del modelo" => porque la silueta se cuantiza al BLOQUE (hasta 1 bloque de error).
//
//   - una seccion = 16^3 bloques = (16N)^3 sub-bloques;
//   - el tile = una seccion: las rebanadas de z (16N) en una rejilla de GRID x GRID, cada celda de
//     (16N) x (16N) => el tile = (GRID * 16N) de lado, con GRID = ceil(sqrt(16N));
//   - el atlas = 16 tiles por fila (el anillo) => 16 * GRID * 16N de lado.
//     N=1 => GRID=4 => tile 64  => atlas 1024  (1 MB)   [el de antes]
//     N=2 => GRID=6 => tile 192 => atlas 3072  (9,4 MB)
//     N=4 => GRID=8 => tile 512 => atlas 8192  (67 MB)
//
// ESPEJO EXACTO del include de lectura (`organellium_shadow.glsl`) y de Java
// (`OrganelliumField.SHADOW_SUB`/`SHADOW_GRID`/`SHADOW_TILE_W`): los tres o ninguno.
//
// POR QUE EL LATTICE VA EN EL PUSH CONSTANT (y no como constante del shader): el atlas se CREA al
// arrancar con el tamano que manda el flag => el shader tiene que conocer el nivel en runtime (el
// atlas del lattice 2 no tiene el mismo layout que el del 1).

/** Los sub-bloques por eje dentro de una seccion (16 bloques * N). */
int shadowSub() {
    return 16 * int(pc.lattice);
}

/** La rejilla de rebanadas de z (ceil(sqrt(sub)): 4, 6, 8). */
int shadowGrid() {
    return int(ceil(sqrt(float(shadowSub()))));
}

/** El tile = una seccion de sub-bloques (GRID * SUB de lado). */
int shadowTile() {
    return shadowGrid() * shadowSub();
}

// Los rayos por entidad para muestrear la silueta (un disco de Fibonacci).
const int SILUETTE_RAYS = 16;

// El tope de emisores por seccion (TIENE QUE SER IGUAL que en Java y en el horneado).
const uint EMITTER_UINTS = 129u;   // [DELTA] S5-P1: 1 + 2*64 (SectionEmitters: 32 puntuales + 32 extendidos)
const uint MAX_EMITTERS = 64u;      // [DELTA] S5-P1: PUNTUAL_MAX + EXTENDIDO_MAX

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

/**
 * [DELTA] P8-bis (2026-10-21): MARCA UN BLOQUE (la resolucion de la sombra).
 *
 * <p>El atlas tiene 1 byte por BLOQUE (no por muestra): el bloque se localiza en su seccion de mundo
 * y su posicion dentro de la seccion (0..15) se traduce al texel de su tile (16 rebanadas de z en una
 * rejilla de 4x4 de 16x16 dentro de un tile de 64x64).</p>
 *
 * <p>`amount` = la atenuacion YA APLICADA (0 = sin sombra; k = la fuerza de la sombra). Se escribe
 * el valor FINAL y no un 0/1 para que el lector solo tenga que hacer `1 - sh` (asi el shader del
 * terreno no necesita ningun uniforme extra).</p>
 */
void marcarBloque(vec3 p, float amount) {
    int N = int(pc.lattice);
    int SUB = shadowSub();
    int GRID = shadowGrid();
    int TILE = shadowTile();
    ivec3 b = ivec3(floor(p));
    ivec3 sec = ivec3(orgSectionOf(b.x), orgSectionOf(b.y), orgSectionOf(b.z));
    ivec3 org = ivec3(pc.orgSecX, pc.orgSecY, pc.orgSecZ);
    ivec3 rel = sec - org;
    if (rel.x < 0 || rel.x >= BOX_X || rel.y < 0 || rel.y >= BOX_Y
            || rel.z < 0 || rel.z >= BOX_Z) {
        return;                           // fuera de la caja de luz: sin dato
    }
    // [DELTA] P8-ter (2026-10-21): EL SUB-BLOQUE. Con el lattice N, cada bloque tiene N^3
    // sub-bloques => el indice de sub-bloque de mundo es `floor(p * N)` y su posicion dentro de la
    // seccion es `sb - sec * (16N)`. Con N=1 esto es EXACTAMENTE el bloque de antes.
    ivec3 sb = ivec3(floor(p * float(N)));
    ivec3 l = sb - sec * SUB;             // la posicion dentro de la seccion (0..SUB-1)
    if (l.x < 0 || l.x >= SUB || l.y < 0 || l.y >= SUB || l.z < 0 || l.z >= SUB) {
        return;
    }
    int slot = orgRingSlot(sec);
    // [DELTA] S4 (2026-11-20): SHADOW_TILES_ROW (32), no TILES_PER_ROW (16): el anillo tiene 1.024
    // secciones y cada una necesita SU tile. Espejo de `organellium_shadow.glsl`.
    int tileX = slot % SHADOW_TILES_ROW;
    int tileY = slot / SHADOW_TILES_ROW;
    int slice = l.z;
    ivec2 texel = ivec2(tileX * TILE + (slice / GRID) * SUB + l.x,
                        tileY * TILE + (slice % GRID) * SUB + l.y);
    imageStore(shadowAtlas, texel, vec4(amount));
}

void main() {
    int id = int(gl_GlobalInvocationID.x);

    // [DELTA] P8 (2026-10-21): EL MODO "LIMPIAR". El atlas es de ESTE frame (los mobs se mueven)
    // => hay que vaciarlo cada frame. Se hace AQUI (un dispatch trivial) y NO con
    // `vkCmdClearColorImage`: el clear nativo + sus transiciones de layout mataban la GPU
    // (VK_ERROR_DEVICE_LOST en el primer frame, medido el 2026-10-21).
    if (pc.mode == 0u) {
        // [DELTA] LUMINA PERF (2026-12-02) **SE BORRAN SOLO LOS TILES QUE SE ESCRIBIERON.**
        //
        // MEDIDO: esto borraba 5.760 x 5.760 = 33 MB en CADA frame para luego proyectar cinco
        // siluetas, y ese borrado es el grueso del tramo `fuentes` (2,5-3,4 ms de tarjeta). La CPU
        // manda en `ent[ENT_SLOT_BASE + i]` los slots del anillo que tocaron las entidades de ESTE
        // frame y las del anterior (una entidad que se va tiene que dejar de tener sombra). Un
        // workgroup por tile: 64 hilos barren las columnas y cada uno recorre las filas.
        //
        // Si `nSlots` viene negativo (la lista no cabe), se hace el barrido completo de antes: nunca
        // se queda una sombra sin borrar. (x_x)
        if (int(pc.nSlots) > 0) {
            uint idT = gl_WorkGroupID.x;
            if (idT >= pc.nSlots) {
                return;
            }
            int slotT = int(ent[ENT_SLOT_BASE + int(idT)]);
            if (slotT < 0) {
                return;
            }
            int TILE = shadowTile();
            int tileX = slotT % SHADOW_TILES_ROW;
            int tileY = slotT / SHADOW_TILES_ROW;
            for (int c = int(gl_LocalInvocationID.x); c < TILE; c += 64) {
                for (int r = 0; r < TILE; r++) {
                    imageStore(shadowAtlas, ivec2(tileX * TILE + c, tileY * TILE + r), vec4(0.0));
                }
            }
            return;
        }
        if (pc.nSlots == 0u) {
            return;                            // no hay nada que borrar (ni entidades ni restos)
        }
        // [DELTA] P8-ter (2026-10-21): EL CLEAR ES 2D. Con el lattice 4 el atlas tiene 67 millones de
        // texeles => en 1D serian 1.048.576 workgroups (el limite de `maxComputeWorkGroupCount[0]` es
        // 65535, el minimo que garantiza la spec) => el dispatch es (ATLAS_W/64, ATLAS_H/64, 1).
        ivec2 texel = ivec2(gl_GlobalInvocationID.xy);
        if (texel.x >= int(pc.atlasW) || texel.y >= int(pc.atlasH)) {
            return;
        }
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
    ivec3 org = ivec3(pc.orgSecX, pc.orgSecY, pc.orgSecZ);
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
        // 4) LA PROYECCION: desde el punto de la silueta, en CONTRA de la LUZ (dir apunta HACIA el
        //    emisor => la sombra va hacia `-dir`), hasta el alcance del emisor => los BLOQUES que
        //    quedan en sombra.
        //
        //    [DELTA] P8-bis (2026-10-21): EL SIGNO. `dir` = del emisor HACIA la entidad (o sea, la
        //    direccion en la que VIAJA la luz) => la sombra se proyecta en la direccion OPUESTA
        //    (`-dir`), que es donde NO hay luz. Con el signo viejo (`+dir`) la sombra se dibujaba
        //    ENCIMA del mob, hacia la antorcha (del lado iluminado) => en la practica no se veia
        //    (la tapaba el propio mob) y el test automatico no lo cazaba (medido el 2026-10-21).
        //
        //    [DELTA] P8-bis (2026-10-21): se marca a RESOLUCION DE BLOQUE (no de muestra de 2x2x2):
        //    la silueta del mob se ve con el detalle real del bloque.
        //
        //    OJO: el rayo NO se para en el primer bloque SOLIDO (medido el 2026-10-21: con el corte,
        //    un mob parado SOBRE una jaula de barriers recibia el rayo en el primer paso => la
        //    sombra quedaba en UN bloque => invisible). El rayo marca el AIRE que atraviesa (que
        //    es donde se ve la sombra: la cara superior del suelo) y sigue hasta el alcance.
        //
        //    `pc.k` = la atenuacion (se escribe YA APLICADA: el lector hace `1 - sh`).
        //
        //    [DELTA] P8-ter (2026-10-21): EL PASO DEL RAYO = la mitad de un SUB-BLOQUE (0,5 / N).
        //    Con N=1 es 0,5 (el de antes, dos marcas por bloque); con N=2 son cuatro marcas por
        //    bloque; con N=4, ocho => el coste de la proyeccion escala con el lattice (es el precio
        //    de la resolucion, y se mide).
        float step = 0.5 / float(int(pc.lattice));
        for (float s = 0.0; s <= float(bestReach); s += step) {
            marcarBloque(q - dir * s, pc.k);
        }
    }
}
