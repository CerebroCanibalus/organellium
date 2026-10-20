#version 450

// [DELTA] P4 (2026-10-20): EL READBACK DEL ATLAS (para llenar el cache de disco).
//
// QUE HACE: copia el atlas del campo (el que escribio el horneado) a un buffer que la CPU puede leer.
// Es el camino inverso del horneado: sin esto, el cache no tendria de donde sacar el dato.
//
// EL COSTO: 131.072 texeles (512 KB) leidos por la GPU y copiados a la CPU => un **STALL** (la CPU
// espera a la GPU). Por eso SOLO se hace con la cola de horneado VACIA (el juego quieto): mientras
// se camina, el cache se llena despues, no durante.

layout (local_size_x = 64) in;

// El atlas del campo (se LEE).
layout (binding = 0, rgba8ui) readonly uniform uimage2D fieldA;

// La salida: un uint por texel (los 4 canales empaquetados).
layout (std430, binding = 1) writeonly buffer ReadbackData {
    uint outData[];
};

// El tamano del atlas (lo pasa el push constant: el shader no lo lleva hardcodeado).
layout (push_constant) uniform ReadbackPush {
    uint atlasW;
    uint atlasH;
    uint pad0;
    uint pad1;
    uint pad2;
    uint pad3;
    uint pad4;
} pc;

void main() {
    int id = int(gl_GlobalInvocationID.x);
    int total = int(pc.atlasW) * int(pc.atlasH);
    if (id >= total) {
        return;
    }
    ivec2 texel = ivec2(id % int(pc.atlasW), id / int(pc.atlasW));
    uvec4 t = imageLoad(fieldA, texel);
    outData[id] = t.r | (t.g << 8) | (t.b << 16) | (t.a << 24);
}
