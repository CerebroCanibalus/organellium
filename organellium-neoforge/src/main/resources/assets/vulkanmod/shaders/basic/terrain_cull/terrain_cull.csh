#version 450

// [DELTA] (2026-10-29) F4-B: LA TABLA ES LA FUENTE. (o_o)
//
// POR QUE EXISTE: en F4-A la CPU seguia recorriendo la cola y escribiendo un comando por seccion
// visible, y la GPU solo comprobaba el frustum. Aqui la CPU desaparece del camino: este kernel LEE
// el registro de la tabla (que ya es un VkDrawIndexedIndirectCommand en sus primeros 20 bytes),
// deriva la caja del PROPIO slot (un cubo de 16^3 en el origen del area) y escribe el comando en la
// lista de salida con un contador atomico. El draw lee ese contador como numero de comandos.
//
// POR QUE EL AABB SALE DEL SLOT Y NO DE UN BUFFER DE CAJAS: las secciones del terreno son cubos de
// 16 bloques en una reticula regular. Guardar 32 B por seccion para decir algo que ya dice su indice
// es pagar memoria y ancho de banda por nada, y encima obliga a la CPU a rellenarlo cada frame -
// justo el trabajo que se quita. Un cubo de 16^3 es CONSERVADOR: la geometria nunca sale de su
// seccion, asi que esto no puede tirar nada visible. (o_o)
//
// ORDEN: la lista de salida queda en orden de SLOT, no en orden de distancia. Da igual para SOLID y
// CUTOUT (opacos: se dibujan con z-buffer). NO da igual para TRANSLUCENT, que necesita atras->delante
// y hoy lo ordena la cola de CPU: ese tipo no pasa por este kernel hasta que exista el sort en GPU.

// [DELTA] (2026-10-29) F5: DE "SOLO FRUSTUM" A CULL DE VERDAD. F4-B comprobaba UN plano y ya esta.
// Aqui entran las tres decisiones que el dibujo del terreno necesita para sostener vistas largas, y
// ninguna cuesta un byte de CPU por frame porque las tres se derivan de cosas que el kernel ya tiene
// (el slot, que da la caja, y la camara, que es el ORIGEN del espacio en que se dibuja el terreno):
//
//   (1) FRUSTUM  - igual que antes. Siempre.
//   (2) DISTANCIA / LOD - el registro GRUESO no se dibuja dentro del radio fino (lo cubre la seccion
//       de cerca) y el FINO no se dibuja fuera (lo cubre la malla gruesa). Es el traspaso entre los
//       dos caminos, decidido en la GPU y sin un solo comando de CPU.
//   (3) OCLUSION Hi-Z - la piramide de profundidad del frame anterior. Es lo que deja de pagar
//       geometria que ya esta tapada, y es la unica de las tres que puede QUITAR pixeles si se
//       equivoca, asi que va con margen, con sesgo y con bandera propia.
//
// REGLA QUE NO SE ROMPE: con `cull.x == 0` (las tres banderas apagadas, que es el DEFAULT) este
// kernel hace EXACTAMENTE lo que hacia F4-B. Ni una comparacion de mas, ni un texel leido, ni un
// atomico de sonda. Eso es lo que permite que este cambio aterrice sin haberlo podido medir: el
// brazo apagado es el codigo de ayer, no una reescritura parecida. (x_x)

layout (local_size_x = 64) in;

layout (std430, binding = 0) readonly buffer TableData {
    uint records[];
};

layout (std430, binding = 1) buffer OutCommandData {
    uint outCmds[];
};

layout (std430, binding = 2) buffer CountData {
    uint counts[];
};

// [DELTA] (2026-10-29) F5: LOS CONTADORES LOS ESCRIBE LA GPU. Una sonda que cuenta en la CPU lo que
// la GPU decidio es una opinion, no una medida. Aqui el kernel apunta cuantas secciones tiro cada
// puerta y el host las lee UNA vez por segundo. Es lo que convierte "el cull funciona" en un numero.
layout (std430, binding = 3) buffer StatsData {
    uint stats[];
};

// [DELTA] (2026-10-29) F5: la piramide de profundidad del frame ANTERIOR (HiZPyramid). Se lee solo
// con la bandera de oclusion encendida; con ella apagada el descriptor sigue atado (una imagen de
// reserva) pero no se toca ni un texel. (o_o)
layout (binding = 4) uniform sampler2D depthPyramid;

// [DELTA] LUMINA PERF (2026-12-21): LISTA GLOBAL DE VISIBLES (binding 5). Cada entrada empaqueta
// (area << 16) | slot: los slots de la cola visible de cada area (BFS direccional de SectionGraph),
// que es la culling que este kernel no sabe reproducir (MEDIDO en vista 16: sin esto emitia ~1400
// secciones contra ~1080 de la CPU). UN dispatch recorre todas las areas: invocacion i = entrada i.
layout (std430, binding = 5) readonly buffer VisData {
    uint vis[];
};

// [DELTA] LUMINA PERF (2026-12-21): METADATA DE AREA (binding 6), 8 uints por area (G1-bis global):
//   +0..2 origenRel xyz (bits de float), +3..7 libre.
// [DELTA] TAMIZ T3 (2026-12-21): la salida y los contadores son GLOBALES del pase (push bases), asi
// que la metadata ya no lleva out/count/visibles por area. (o_-)
layout (std430, binding = 6) readonly buffer AreaMeta {
    uint meta[];
};

layout (push_constant) uniform CullData {
    mat4 viewProj;   // 0..64
    vec4 lod;        // 64..80: x = nearSq, y = farSq, z = ancho de la piramide, w = alto
    // [DELTA] (2026-10-29) F5 / LUMINA PERF 21-12: banderas del cull, mips, reloj de fade y sesgo.
    uvec4 cull;      // 80..96: x = banderas, y = mips, z = fadeNowMs, w = sesgo (bits)
    // [DELTA] LUMINA PERF (2026-12-21): datos del lote global: totalVisible, base de la lista de
    // visibles (uints), base de la metadata (uints) y uints por area en la TABLA GLOBAL. (o_-)
    uvec4 lote;      // 96..112: x = totalVisible, y = visBase, z = metaBase, w = areaStrideUints
    // [DELTA] TAMIZ T3 (2026-12-21): y = base de salida (uints), z = mainCount | fadeCount<<16,
    // w = tipo (renderType ordinal). Un draw por pase lee la lista global y su contador. (o_-)
    uvec4 bases;     // 112..128: x = tipos, y = outBaseUint, z = counts empaquetados, w = tipo
};

const uint RECORD_UINTS = 8u;   // 32 B por registro
const uint CMD_UINTS = 5u;      // 20 B por comando
const uint FLAG_HAS_GEOMETRY = 1u;
const uint FLAG_LOD_COARSE = 2u;
const float INFLATE = 1.0;      // margen en bloques: el borde del frustum no decide el dibujo. (o_o)

// Banderas del CULL (no confundir con las del REGISTRO, que son las de arriba). (x_x)
const uint CULL_OCCLUSION = 1u;
const uint CULL_DISTANCE = 2u;
const uint CULL_STATS = 4u;
// [DELTA] LUMINA PERF (2026-12-21): fade en la tabla (G1-bis). Con CULL_FADE el kernel calcula el
// alfa de la seccion con `fadeNowMs - records[recBase + 6]` (inicio del fade en ms, uint; la resta
// va en unsigned y aguanta la vuelta del reloj) y REPARTE en el mismo dispatch: las asentadas a la
// lista principal (contador mainCount) y las que se desvanecen a la lista de fade contigua
// (base outBase + totalVisible, contador fadeCount, alfa en el byte alto de firstInstance). Antes
// eran dos dispatches por area y MEDIDO el compute fijo costaba ~8 us por dispatch. FADE_MS cuadra
// con `RenderSection.FADE_DURATION_MS` (gate `FadeEnTablaTest`). (o_-)
const uint CULL_FADE = 8u;
const uint FADE_MS = 400u;

// Indices de los contadores. El host los lee en este mismo orden al volcar la sonda.
const uint STAT_FRUSTUM = 0u;
const uint STAT_OCLUIDAS = 1u;
const uint STAT_FINO_LEJOS = 2u;
const uint STAT_GRUESO_CERCA = 3u;
const uint STAT_EMITIDAS = 4u;
const uint STAT_TOTAL = 5u;

// Mismo test que lod_cull.csh (Gribb-Hartmann sobre las filas). Se copia a proposito: tener DOS
// versiones distintas de esta cuenta fue lo que hizo imposible comparar sus numeros. (x_x)
bool frustumVisible(vec3 mn, vec3 mx) {
    vec4 r0 = vec4(viewProj[0][0], viewProj[1][0], viewProj[2][0], viewProj[3][0]);
    vec4 r1 = vec4(viewProj[0][1], viewProj[1][1], viewProj[2][1], viewProj[3][1]);
    vec4 r2 = vec4(viewProj[0][2], viewProj[1][2], viewProj[2][2], viewProj[3][2]);
    vec4 r3 = vec4(viewProj[0][3], viewProj[1][3], viewProj[2][3], viewProj[3][3]);

    vec4 planes[6] = vec4[](r3 + r0, r3 - r0, r3 + r1, r3 - r1, r2, r3 - r2);

    for (int i = 0; i < 6; ++i) {
        vec4 plane = planes[i];
        vec3 support = mix(mn, mx, greaterThan(plane.xyz, vec3(0.0)));

        if (dot(plane.xyz, support) + plane.w < 0.0) {
            return false;
        }
    }

    return true;
}

// [DELTA] (2026-10-29) F5: OCLUSION Hi-Z, copiada TAL CUAL de lod_cull.csh. Copiada y no "mejorada"
// por la misma razon que el frustum: dos implementaciones de la misma cuenta hacen que sus numeros no
// se puedan comparar, y el dia que una falle nadie sabra cual. Los parametros que en lod_cull vienen
// en `pyramid` aqui vienen en `lod.zw` + `cull.w`; el calculo es identico.
//
// CONSERVADORA POR CONSTRUCCION: si alguna esquina cae detras del plano cercano, el recorte en
// pantalla no acota nada y se dice "no ocluida". Se pierde una oportunidad de cull, nunca un bloque.
bool occluded(vec3 mn, vec3 mx) {
    vec2 uvMin = vec2(1.0);
    vec2 uvMax = vec2(0.0);
    float nearestDepth = 1.0;

    for (int i = 0; i < 8; ++i) {
        vec3 corner = mix(mn, mx, bvec3((i & 1) != 0, (i & 2) != 0, (i & 4) != 0));
        vec4 clip = viewProj * vec4(corner, 1.0);

        if (clip.w <= 1.0e-4) {
            return false;
        }

        vec3 ndc = clip.xyz / clip.w;
        vec2 uv = vec2(ndc.x * 0.5 + 0.5, 0.5 - ndc.y * 0.5);

        uvMin = min(uvMin, uv);
        uvMax = max(uvMax, uv);

        nearestDepth = min(nearestDepth, ndc.z);
    }

    uvMin = clamp(uvMin, vec2(0.0), vec2(1.0));
    uvMax = clamp(uvMax, vec2(0.0), vec2(1.0));

    // El sesgo empuja el plano cercano de la caja un pelo hacia el ojo, para que una cara que
    // coincide EXACTAMENTE con lo ya dibujado no se tome por tapada. (o_o)
    nearestDepth = clamp(nearestDepth - uintBitsToFloat(cull.w), 0.0, 1.0);

    vec2 sizePx = (uvMax - uvMin) * lod.zw;
    float maxDim = max(max(sizePx.x, sizePx.y), 1.0);
    int mip = clamp(int(ceil(log2(maxDim))), 0, int(cull.y) - 1);

    ivec2 mipSize = textureSize(depthPyramid, mip);
    ivec2 maxTexel = mipSize - 1;
    ivec2 t0 = clamp(ivec2(uvMin * vec2(mipSize)), ivec2(0), maxTexel);
    ivec2 t1 = clamp(ivec2(uvMax * vec2(mipSize)), ivec2(0), maxTexel);

    float farthest = texelFetch(depthPyramid, t0, mip).r;
    farthest = max(farthest, texelFetch(depthPyramid, ivec2(t1.x, t0.y), mip).r);
    farthest = max(farthest, texelFetch(depthPyramid, ivec2(t0.x, t1.y), mip).r);
    farthest = max(farthest, texelFetch(depthPyramid, t1, mip).r);

    return nearestDepth > farthest;
}

void main() {
    // [DELTA] LUMINA PERF (2026-12-21): UNA invocacion por seccion visible, de TODAS las areas.
    // `vis[lote.y + inv]` = (area << 16) | slot; la metadata de esa area trae su origen relativo,
    // su base de salida y su contador. La tabla es global: recBase = area * areaStrideUints +
    // (slot * tipos + tipo) * 8. (o_-)
    uint inv = gl_GlobalInvocationID.x;

    if (inv >= lote.x) {
        return;
    }

    uint entry = vis[lote.y + inv];
    uint area = entry >> 16u;
    uint slot = entry & 0xFFFFu;
    uint mb = lote.z + area * 8u;

    vec3 originRel = vec3(uintBitsToFloat(meta[mb]), uintBitsToFloat(meta[mb + 1u]),
            uintBitsToFloat(meta[mb + 2u]));

    // [DELTA] TAMIZ T3 (2026-12-21): salida y contadores GLOBALES del pase (push bases). (o_-)
    uint outBaseUint = bases.y;
    uint mainCountIndex = bases.z & 0xFFFFu;
    uint fadeCountIndex = bases.z >> 16u;

    // Registro: area * stride + (slot * tipos + tipo) * 8 uints. Mismo indexado que SectionTable. (x_x)
    uint recBase = area * lote.w + (slot * bases.x + bases.w) * RECORD_UINTS;
    uint indexCount = records[recBase];

    if (indexCount == 0u) {
        return;
    }

    uint recFlags = records[recBase + 5u];

    if ((recFlags & FLAG_HAS_GEOMETRY) == 0u) {
        return;
    }

    // [DELTA] LUMINA PERF (2026-12-21): FADE POR TIEMPO EN LA GPU (G1-bis). El alfa se deriva del
    // reloj (cull.z) y del inicio guardado en el registro (word 6); el emit elige lista: principal
    // (asentada) o fade (con `fadeAlpha << 24` en firstInstance). (o_-)
    uint fadeAlpha = 127u;

    if ((cull.x & CULL_FADE) != 0u) {
        uint edad = cull.z - records[recBase + 6u];

        fadeAlpha = edad >= FADE_MS ? 127u : (edad * 127u) / FADE_MS;
    }

    // El slot PACKA la posicion relativa: relX | (relZ << 3) | (relY << 6). (o_o)
    uint relX = slot & 7u;
    uint relZ = (slot >> 3u) & 7u;
    uint relY = slot >> 6u;

    vec3 mn = originRel.xyz + vec3(float(relX) * 16.0, float(relY) * 16.0, float(relZ) * 16.0) - INFLATE;
    vec3 mx = mn + 16.0 + 2.0 * INFLATE;

    bool conStats = (cull.x & CULL_STATS) != 0u;

    if (!frustumVisible(mn, mx)) {
        if (conStats) {
            atomicAdd(stats[STAT_FRUSTUM], 1u);
        }

        return;
    }

    // [DELTA] (2026-10-29) F5: DISTANCIA, gratis. Las cajas viven RELATIVAS A LA CAMARA. (o_o)
    if ((cull.x & CULL_DISTANCE) != 0u) {
        vec3 centro = 0.5 * (mn + mx);
        float d2 = dot(centro, centro);
        bool grueso = (recFlags & FLAG_LOD_COARSE) != 0u;

        if (grueso) {
            if (d2 < lod.x) {
                if (conStats) {
                    atomicAdd(stats[STAT_GRUESO_CERCA], 1u);
                }

                return;
            }
        } else if (d2 > lod.y) {
            if (conStats) {
                atomicAdd(stats[STAT_FINO_LEJOS], 1u);
            }

            return;
        }
    }

    if ((cull.x & CULL_OCCLUSION) != 0u && cull.y > 0u) {
        if (occluded(mn, mx)) {
            if (conStats) {
                atomicAdd(stats[STAT_OCLUIDAS], 1u);
            }

            return;
        }
    }

    uint dst;
    uint outBase;
    uint firstInstance = records[recBase + 4u];

    if ((cull.x & CULL_FADE) != 0u && fadeAlpha < 127u) {
        // Lista de fade GLOBAL: contigua despues de la principal del pase (totalVisible comandos). (o_-)
        dst = atomicAdd(counts[fadeCountIndex], 1u);
        outBase = outBaseUint + lote.x * CMD_UINTS + dst * CMD_UINTS;
        firstInstance |= fadeAlpha << 24;
    } else {
        dst = atomicAdd(counts[mainCountIndex], 1u);
        outBase = outBaseUint + dst * CMD_UINTS;
    }

    outCmds[outBase] = records[recBase];
    outCmds[outBase + 1u] = records[recBase + 1u];
    outCmds[outBase + 2u] = records[recBase + 2u];
    outCmds[outBase + 3u] = records[recBase + 3u];
    outCmds[outBase + 4u] = firstInstance;

    if (conStats) {
        atomicAdd(stats[STAT_EMITIDAS], 1u);
    }
}
