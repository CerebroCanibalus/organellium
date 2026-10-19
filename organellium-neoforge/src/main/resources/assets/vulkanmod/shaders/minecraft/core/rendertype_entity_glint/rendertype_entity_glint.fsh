#version 450
#include "fog.glsl"

layout(binding = 2) uniform sampler2D Sampler0;

layout(binding = 1) uniform UBO{
    vec4 ColorModulator;
    float FogStart;
    float FogEnd;
    float GlintAlpha;
    // [DELTA] L2-Vulkan (2026-10-19): interfaz de la luz dinamica, IGUAL al resto de la familia de
    // entidades y al espejo Java `EntityGlintPipeline.FragmentUbo`. El GLINT es un OVERLAY: no se
    // ilumina, asi que estos miembros quedan DECLARADOS pero sin uso (el compilador puede eliminarlos;
    // lo que importa es que el `range` del descriptor no quede MENOR que el bloque del shader).
    // std140: el par cae en los offsets 32/48 y los DOS arrays en 64..192 y 192..320.
    vec4 u_DynLight;        // xyz = posicion de la fuente, w = intensidad
    vec4 u_DynLightParams;  // x = radio en bloques, yzw = color rgb de la luz
    vec4 u_DynLightArray[8];        // xyz = posicion de la fuente (mundo relativo a camara), w = intensidad
    vec4 u_DynLightParamsArray[8];  // x = radio en bloques, yzw = color rgb de la luz
};

layout(location = 0) in float vertexDistance;
layout(location = 1) in vec2 texCoord0;

layout(location = 0) out vec4 fragColor;

void main() {
    vec4 color = texture(Sampler0, texCoord0) * ColorModulator;
    if (color.a < 0.1) {
        discard;
    }
    float fade = linear_fog_fade(vertexDistance, FogStart, FogEnd) * GlintAlpha;
    fragColor = vec4(color.rgb * fade, color.a);
}