#version 450

// [DELTA] MEMORIA (2026-12-10): EL READBACK DE LA MARCA DEL ALBEDO.
//
// Es `field_readback` con el formato de la imagen fijo en `r8ui`: el atlas del albedo es R8 desde
// que el color tiene su propia imagen. POR QUE UNA COPIA Y NO UN SOLO SHADER: una storage image
// `readonly` EXIGE calificador de formato en Vulkan, y la sonda tambien lee el CAMPO (RGBA8): un
// unico shader no puede declarar los dos. El empaquetado de salida es el mismo (r|g<<8|b<<16|a<<24),
// asi que con R8 cada texel llega como `marca | 0x01000000` y el que importa es el byte bajo.
//
// ASCII puro. (o_-)

layout (local_size_x = 64) in;

// El atlas del albedo (se LEE): 1 byte por muestra, la MARCA.
layout (binding = 0, r8ui) readonly uniform uimage2D fieldA;

// La salida: un uint por texel.
layout (std430, binding = 1) writeonly buffer ReadbackData {
    uint outData[];
};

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
