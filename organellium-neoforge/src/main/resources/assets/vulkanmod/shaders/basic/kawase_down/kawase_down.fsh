#version 450

// [DELTA] L3-Vulkan: pase de DOWNSAMPLE de Dual-Kawase (filtro dual de 5 taps:
// 4 esquinas a MEDIA texel del origen + centro; pesos 0.125 y 0.5 => suma 1.0).
//
// Algoritmo: Dual-Kawase (Marius Bjorge / Arm; ref. frost.kiwi/dual-kawase). Costo
// INDEPENDIENTE del radio => es el blur mas barato para radios grandes (nacio para bloom).
//
// La PRIMERA pasada de la cadena aplica ademas el UMBRAL de brillo (bright pass): el umbral
// llega por KawaseParams.z y en las pasadas siguientes vale 0 (=> no-op). El umbral se aplica
// POR TAP (antes de promediar): asi una fuente brillante de pocos texeles no se diluye.
//
// La media texel se deriva de textureSize del ORIGEN: no hace falta pasar el tamano.
//
// UBO (binding 0): KawaseParams.z = umbral de brillo (0 => downsample puro). x/y/w reservados.

layout(binding = 0) uniform UBO {
    vec4 KawaseParams;
};

// binding 1 = slot 0 de VTextureSelector = origen (nivel mayor o la escena).
layout(binding = 1) uniform sampler2D Sampler0;

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

// Muestrea + aplica el bright pass (threshold 0 => identidad). Escala el color por cuanto
// supera el umbral => preserva el TONO (no pinta de blanco).
vec3 tap(vec2 uv, float threshold) {
    vec3 c = texture(Sampler0, uv).rgb;
    if (threshold > 0.0) {
        float bright = max(max(c.r, c.g), c.b);
        c *= max(bright - threshold, 0.0) / max(bright, 1e-4);
    }
    return c;
}

void main() {
    vec2 h = 0.5 / vec2(textureSize(Sampler0, 0));
    float t = KawaseParams.z;

    // Filtro dual de 5 taps: centro 0.5 + 4 esquinas a media texel 0.125 c/u (= 1.0).
    vec3 color = tap(texCoord, t) * 0.5;
    color += tap(texCoord + vec2(-h.x, -h.y), t) * 0.125;
    color += tap(texCoord + vec2( h.x, -h.y), t) * 0.125;
    color += tap(texCoord + vec2(-h.x,  h.y), t) * 0.125;
    color += tap(texCoord + vec2( h.x,  h.y), t) * 0.125;

    fragColor = vec4(color, 1.0);
}
