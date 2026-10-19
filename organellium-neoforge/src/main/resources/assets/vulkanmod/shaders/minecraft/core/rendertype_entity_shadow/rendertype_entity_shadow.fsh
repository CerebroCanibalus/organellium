#version 450

layout(binding = 2) uniform sampler2D Sampler0;

layout(binding = 1) uniform UBO{
    vec4 ColorModulator;
    // [DELTA] L2-Vulkan: luz dinamica/coloreada para el sprite de SOMBRA 2D de las entidades.
    // Esta textura es "negro con alpha": multiplicarla por un tinte NO cambia nada (negro por lo
    // que sea sigue siendo negro), asi que el termino ADITIVO es lo UNICO que hace que la sombra
    // reciba luz. Con w = 0 la salida es identica a vanilla (el if es inerte).
    vec4 u_DynLight;        // xyz = posicion de la fuente, w = intensidad
    vec4 u_DynLightParams;  // x = radio en bloques, yzw = color rgb de la luz
};

layout(location = 0) in vec4 vertexColor;
layout(location = 1) in vec2 texCoord0;
layout(location = 2) in vec3 v_FragViewPos;

layout(location = 0) out vec4 fragColor;

void main() {
    vec4 color = texture(Sampler0, clamp(texCoord0, 0.0, 1.0));
    color *= vertexColor * ColorModulator;

    // [DELTA] L2-Vulkan: mismo blending que el resto (tinte suave + brillo aditivo con el color de
    // la luz), DESPUES del color y ANTES de la salida. INERTE con u_DynLight.w = 0.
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

    fragColor = color;
}
