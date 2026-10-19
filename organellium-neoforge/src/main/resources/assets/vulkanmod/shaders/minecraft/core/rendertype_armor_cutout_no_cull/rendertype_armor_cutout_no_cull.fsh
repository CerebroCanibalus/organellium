#version 450
#include "fog.glsl"

layout(binding = 2) uniform sampler2D Sampler0;

layout(binding = 1) uniform UBO{
    vec4 ColorModulator;
    vec4 FogColor;
    float FogStart;
    float FogEnd;
    // [DELTA] L2-Vulkan: luz dinamica/coloreada. La ARMADURA es de las piezas mas visibles de una
    // entidad: sin esto, un jugador o un mob con armadura queda sin iluminar aunque el resto del
    // modelo si la reciba (la familia de shaders de entidad se cubre COMPLETA a proposito).
    // OJO std140: `vec4` exige alineacion de 16 => el par cae en los offsets 48/64 (no en 40).
    vec4 u_DynLight;        // xyz = posicion de la fuente, w = intensidad
    vec4 u_DynLightParams;  // x = radio en bloques, yzw = color rgb de la luz
};

layout(location = 0) in vec4 vertexColor;
layout(location = 1) in vec2 texCoord0;
layout(location = 2) in float vertexDistance;
layout(location = 3) in vec3 v_FragViewPos;

layout(location = 0) out vec4 fragColor;

void main() {
    vec4 color = texture(Sampler0, texCoord0) * vertexColor * ColorModulator;
    if (color.a < 0.1) {
        discard;
    }

    // [DELTA] L2-Vulkan: mismo blending que el resto (tinte suave + brillo aditivo con el color de
    // la luz), DESPUES del discard y ANTES del fog. INERTE con u_DynLight.w = 0.
    if (u_DynLight.w > 0.0) {
        float d = length(v_FragViewPos - u_DynLight.xyz);
        float att = max(0.0, 1.0 - d / u_DynLightParams.x);
        att *= att;
        float k = att * u_DynLight.w;
        vec3 lightColor = u_DynLightParams.yzw;
        float lum = max(dot(lightColor, vec3(0.2126, 0.7152, 0.0722)), 0.35);
        vec3 tint = lightColor / lum;
        color.rgb *= mix(vec3(1.0), tint, clamp(k * 0.35, 0.0, 1.0));
        color.rgb += k * tint;
    }

    fragColor = linear_fog(color, vertexDistance, FogStart, FogEnd, FogColor);
}
