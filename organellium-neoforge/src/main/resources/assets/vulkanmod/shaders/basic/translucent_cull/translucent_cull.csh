#version 450

// [DELTA] TAMIZ TRANSLUCIDO (2026-12-25): EMITE LOS COMANDOS DEL TRANSLUCIDO EN EL ORDEN RECIBIDO.
//
// POR QUE EXISTE: el translucido necesita orden atras->delante ENTRE secciones, y el kernel de
// opacos (`terrain_cull.csh`) escribe con `atomicAdd` (orden arbitrario). Aqui NO hay atomico ni
// cull: la lista `vis[]` YA viene ordenada como la recorria la CPU (areas y secciones en orden
// inverso), y cada invocacion escribe el comando de su entrada en `outCmds[outBase + inv]`. El
// comando es el registro de la tabla global copiado tal cual (sus primeros 20 B ya son un
// VkDrawIndexedIndirectCommand); si la seccion no tiene geometria para este tipo se escribe un
// comando con indexCount=0 (draw legal que no pinta nada => el orden de las demas no se mueve).
//
// Con el vertex y el indice del translucido en buffers COMPARTIDOS (uno global de cada), el pase
// entero es UN `vkCmdDrawIndexedIndirect` con drawCount = entradas, sin contador GPU y sin bucle
// de CPU por area. (o_-)

layout (local_size_x = 64) in;

layout (std430, binding = 0) readonly buffer TableData {
    uint records[];
};

layout (std430, binding = 1) buffer OutCommandData {
    uint outCmds[];
};

layout (std430, binding = 2) readonly buffer VisData {
    uint vis[];
};

layout (push_constant) uniform TranslucidoData {
    // x = totalVisible (entradas), y = visBase (uints), z = outBase (uints), w = uints por area
    uvec4 lote;
    // x = tipos por slot, y = ordinal de renderType, z/w = reservados
    uvec4 bases;
};

const uint RECORD_UINTS = 8u;
const uint CMD_UINTS = 5u;
const uint FLAG_HAS_GEOMETRY = 1u;

void main() {
    uint inv = gl_GlobalInvocationID.x;

    if (inv >= lote.x) {
        return;
    }

    uint entry = vis[lote.y + inv];
    uint area = entry >> 16u;
    uint slot = entry & 0xFFFFu;

    uint recBase = area * lote.w + (slot * bases.x + bases.y) * RECORD_UINTS;
    uint outBase = lote.z + inv * CMD_UINTS;
    uint indexCount = records[recBase];
    uint flags = records[recBase + 5u];

    if (indexCount == 0u || (flags & FLAG_HAS_GEOMETRY) == 0u) {
        outCmds[outBase] = 0u;
        outCmds[outBase + 1u] = 0u;
        outCmds[outBase + 2u] = 0u;
        outCmds[outBase + 3u] = 0u;
        outCmds[outBase + 4u] = 0u;
        return; // (o_-)
    }

    outCmds[outBase] = records[recBase];
    outCmds[outBase + 1u] = records[recBase + 1u];
    outCmds[outBase + 2u] = records[recBase + 2u];
    outCmds[outBase + 3u] = records[recBase + 3u];
    outCmds[outBase + 4u] = records[recBase + 4u]; // (o_-)
}
