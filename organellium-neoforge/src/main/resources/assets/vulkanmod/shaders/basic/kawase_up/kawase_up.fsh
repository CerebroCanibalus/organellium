#version 450

// [DELTA] L3-Vulkan: pase de UPSAMPLE de Dual-Kawase (variante ADITIVA). Filtra el nivel
// MENOR (Sampler0, ya difuminado) con el filtro dual de 5 taps y le SUMA el nivel actual
// (Sampler1): es la cadena clasica de dual-kawase para bloom.
//
// La media texel se deriva de textureSize del nivel MENOR (Sampler0): no hace falta pasar
// el tamano por uniforme (este pase no tiene UBO).
//
// Sampler0 (binding 0 / slot 0) = nivel menor (la salida del paso previo de upsample, o el
//                                nivel mas pequeno de la cadena de downsample).
// Sampler1 (binding 1 / slot 1) = nivel ACTUAL de la cadena de downsample (mismo tamano que
//                                la salida de este pase).
//
// OJO: los bindings son DENSOS desde 0 (este pase no tiene UBO): ver KawaseUpPipeline.

layout(binding = 0) uniform sampler2D Sampler0;
layout(binding = 1) uniform sampler2D Sampler1;

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

vec4 dual5(vec2 uv, vec2 halfTexel) {
    vec4 sum = texture(Sampler0, uv) * 0.5;
    sum += texture(Sampler0, uv + vec2(-halfTexel.x, -halfTexel.y)) * 0.125;
    sum += texture(Sampler0, uv + vec2( halfTexel.x, -halfTexel.y)) * 0.125;
    sum += texture(Sampler0, uv + vec2(-halfTexel.x,  halfTexel.y)) * 0.125;
    sum += texture(Sampler0, uv + vec2( halfTexel.x,  halfTexel.y)) * 0.125;
    return sum;
}

void main() {
    vec2 halfTexel = 0.5 / vec2(textureSize(Sampler0, 0));
    vec3 blurred = dual5(texCoord, halfTexel).rgb;
    vec3 current = texture(Sampler1, texCoord).rgb;
    fragColor = vec4(blurred + current, 1.0);
}
