#version 450

// [DELTA] (2026-10-31) EL COMPUTE MIDE LA COBERTURA, NO SOLO DESCARTE.
//
// QUE CAMBIA: hasta hoy este kernel calculaba el TAMANO EN PIXELES de cada celda
// (`sizePx = (uvMax - uvMin) * pyramid.xy`) y lo tiraba: solo servia para elegir el mip de la
// piramide Hi-Z. Ese numero es justo el dato que el ARBOL del LOD necesita para decidir el nivel
// (la densidad de pixeles), y medido AQUI tiene dos cosas que la formula del CPU no tiene:
//  - el escorzo REAL (una celda vista de canto cubre menos pixeles), y
//  - la PROYECCION REAL del frame (FOV, viewport, cualquier matriz rara de shaders).
// El CPU hacia `focal / distancia` con un `cos` a mano; esto es lo que la GPU dibuja de verdad.
//
// SE ESCRIBE SIEMPRE QUE LA CELDA ESTE EN EL FRUSTUM, ANTES del test de oclusion: una celda
// tapada por otra SIGUE ocupando pantalla (y por tanto merece su nivel); la que no esta en el
// frustum escribe 0 = "sin medida" y el CPU cae a su formula geometrica (nada de pop al girar la
// camara: una celda fuera de vista no se degrada por no verse). (o_O)
//
// EL SLOT: `pyramid.w` lleva el indice base en el buffer de cobertura (lo pone `LodCulling`); con
// `pyramid.w < 0` el kernel NO escribe (es el camino `prepareCompact`, que no pide cobertura). Se
// reusa el `w` que estaba sin usar en vez de agrandar los push constants a 128 B. (o_-)

layout (local_size_x = 64) in;

struct AabbRecord {
    vec4 minBound;
    vec4 maxBound;
};

layout (std430, binding = 0) readonly buffer AabbData {
    AabbRecord aabbs[];
};

layout (std430, binding = 1) buffer CommandData {
    uint cmds[];
};

layout (std430, binding = 2) buffer CompactedCommandData {
    uint outCmds[];
};

layout (std430, binding = 3) buffer CompactedCountData {
    uint outCounts[];
};

layout (binding = 4) uniform sampler2D depthPyramid;

// [DELTA] (2026-10-31) LA COBERTURA MEDIDA: dos floats por celda (el ancho y el alto de su caja
// proyectada, en pixeles). El CPU se queda con el mayor de los dos. (o_-)
layout (std430, binding = 5) writeonly buffer CoverageData {
    vec2 coverage[];
};

layout (push_constant) uniform CullData {
    mat4 viewProj;
    uvec4 counts;
    uvec4 bases;
    vec4 pyramid;   // x,y = tamano de pantalla; z = sesgo de profundidad; w = base de cobertura
};

const uint FLAG_OCCLUSION = 1u;
const uint FLAG_COMPACT = 2u;
const uint CMD_STRIDE = 5u;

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

// [DELTA] (2026-10-31) LA PROYECCION DE LA CAJA, UNA SOLA VEZ.
//
// Antes esto vivia DENTRO de `occluded()` y por eso el tamano en pixeles solo existia cuando la
// oclusion estaba encendida. Ahora lo usan los dos consumidores (la cobertura y la oclusion) y el
// dato es el mismo: el rectangulo en pantalla que ocupa la caja y su profundidad mas cercana.
//
// Devuelve false si algun vertice cae detras de la camara (`clip.w <= 0`): en ese caso la
// proyeccion no vale (los `uv` se van al infinito) y no se mide nada.
bool projectBox(vec3 mn, vec3 mx, out vec2 uvMin, out vec2 uvMax, out float nearestDepth) {
    uvMin = vec2(1.0);
    uvMax = vec2(0.0);
    nearestDepth = 1.0;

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
    return true;
}

bool occluded(vec2 uvMin, vec2 uvMax, float nearestDepth) {
    uvMin = clamp(uvMin, vec2(0.0), vec2(1.0));
    uvMax = clamp(uvMax, vec2(0.0), vec2(1.0));
    nearestDepth = clamp(nearestDepth - pyramid.z, 0.0, 1.0);

    vec2 sizePx = (uvMax - uvMin) * pyramid.xy;
    float maxDim = max(max(sizePx.x, sizePx.y), 1.0);
    int lod = clamp(int(ceil(log2(maxDim))), 0, int(counts.z) - 1);

    ivec2 lodSize = textureSize(depthPyramid, lod);
    ivec2 maxTexel = lodSize - 1;
    ivec2 t0 = clamp(ivec2(uvMin * vec2(lodSize)), ivec2(0), maxTexel);
    ivec2 t1 = clamp(ivec2(uvMax * vec2(lodSize)), ivec2(0), maxTexel);

    float farthest = texelFetch(depthPyramid, t0, lod).r;
    farthest = max(farthest, texelFetch(depthPyramid, ivec2(t1.x, t0.y), lod).r);
    farthest = max(farthest, texelFetch(depthPyramid, ivec2(t0.x, t1.y), lod).r);
    farthest = max(farthest, texelFetch(depthPyramid, t1, lod).r);

    return nearestDepth > farthest;
}

void main() {
    uint idx = gl_GlobalInvocationID.x;
    if (idx >= counts.x) {
        return;
    }

    AabbRecord box = aabbs[bases.x + idx];
    vec3 mn = box.minBound.xyz;
    vec3 mx = box.maxBound.xyz;

    bool visible = frustumVisible(mn, mx);

    // La proyeccion se pide UNA vez y sirve para las dos cosas (cobertura y oclusion). (o_-)
    vec2 uvMin;
    vec2 uvMax;
    float nearestDepth;
    bool projected = visible && projectBox(mn, mx, uvMin, uvMax, nearestDepth);

    // 1. LA COBERTURA MEDIDA (pixeles). 0 = "sin medida" (fuera de vista o detras de la camara).
    if (pyramid.w >= 0.0) {
        vec2 medido = vec2(0.0);

        if (projected) {
            vec2 u0 = clamp(uvMin, vec2(0.0), vec2(1.0));
            vec2 u1 = clamp(uvMax, vec2(0.0), vec2(1.0));
            medido = max((u1 - u0) * pyramid.xy, vec2(0.0));
        }

        coverage[uint(pyramid.w) + idx] = medido;
    }

    // 2. EL DESCARTE POR OCLUSION (con la Hi-Z). No toca la cobertura: una celda tapada sigue
    // ocupando pantalla, y por eso se mide antes de decidir si se dibuja. (o_-)
    if (visible && (counts.y & FLAG_OCCLUSION) != 0u && counts.z > 0u) {
        if (projected) {
            visible = !occluded(uvMin, uvMax, nearestDepth);
        }
    }

    uint srcBase = counts.w + idx * CMD_STRIDE;
    if ((counts.y & FLAG_COMPACT) != 0u) {
        if (visible) {
            uint slot = atomicAdd(outCounts[bases.z], 1u);
            uint dstBase = bases.y + slot * CMD_STRIDE;
            outCmds[dstBase] = cmds[srcBase];
            outCmds[dstBase + 1u] = cmds[srcBase + 1u];
            outCmds[dstBase + 2u] = cmds[srcBase + 2u];
            outCmds[dstBase + 3u] = cmds[srcBase + 3u];
            outCmds[dstBase + 4u] = cmds[srcBase + 4u];
        }
    } else if (!visible) {
        cmds[srcBase] = 0u;
    }
}
