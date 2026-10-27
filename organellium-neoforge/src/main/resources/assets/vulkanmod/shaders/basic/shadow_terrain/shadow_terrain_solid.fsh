#version 450

// Depth-only shadow pass, solid terrain: no texture fetch, no colour output.

// [DELTA] L2-Vulkan: bloque UBO de la interfaz de luz dinamica (mismos miembros que el resto del
// arbol y que ShadowTerrainPipelineBase.FragmentUbo en Java). Este pase es SOLO PROFUNDIDAD (no hay
// salida de color) => el TERMINO no se puede aplicar todavia; lo consumira el trabajo de la SOMBRA
// 2D (roadmap-vulkan-y-memoria.md 1.2). Sin uso, el compilador puede eliminarlo (inocuo).
layout(binding = 1) uniform UBO {
    vec4 FogColor;
    float FogStart;
    float FogEnd;
    float AlphaCutout;
    vec4 u_DynLight;        // xyz = posicion de la fuente, w = intensidad
    vec4 u_DynLightParams;  // x = radio en bloques, yzw = color rgb de la luz
    // [DELTA] L2-Vulkan multi-fuente (2026-10-19): mismos DOS arrays que el resto del arbol y que
    // `ShadowTerrainPipelineBase.FragmentUbo` (align 16 B / 128 B = `vec4[8]` std140). Este pase es
    // SOLO PROFUNDIDAD => no hay color que tintar todavia; sin uso, el compilador puede eliminarlos.
    vec4 u_DynLightArray[8];        // xyz = posicion de la fuente, w = intensidad
    vec4 u_DynLightParamsArray[8];  // x = radio en bloques, yzw = color rgb de la luz
};

void main() {
}
