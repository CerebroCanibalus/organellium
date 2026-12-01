#version 450

// [DELTA] S4-decies-septies (2026-11-22) **EL PASE ADITIVO DEL BLOOM DE LUMINA.**
//
// Suma el atlas del bloom (`Sampler0`) sobre la escena. El blend del pase es ONE/ONE en rgb (lo fija
// `OrganelliumBloom` al dibujar): una luz SE SUMA, no se mezcla, y el alfa del destino no se toca
// (lo usa el historial del TAA). (^o^)
//
// LOS TRES MODOS (`BloomParams.y`), pensados para que UN flag diga si el fallo es del draw o de la
// fuente:
//   0 = normal: el bloom x ganancia
//   1 = SONDA: gradiente rojo puro. No depende del atlas ni de la ganancia => si esto se ve y el
//       modo 0 no, el draw esta bien y lo que falta es la fuente.
//   2 = ATLAS: el atlas del bloom en crudo, ampliado. Senala si la piramide/splat tiene datos.
// La sonda existe por la landmine 202: un efecto "implementado de punta a punta" que no hace nada
// no avisa, y sin separar "el pase llega" de "la fuente tiene datos" se pierden corridas. (x_x)

layout(binding = 0) uniform UBO {
    // x = ganancia, y = modo, z/w = reservados.
    vec4 BloomParams;
};

// binding 1 = slot 0 de VTextureSelector = el atlas del bloom.
layout(binding = 1) uniform sampler2D Sampler0;

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

void main() {
    if (BloomParams.y > 0.5 && BloomParams.y < 1.5) {
        fragColor = vec4(texCoord.x * 0.35, 0.0, 0.0, 1.0);
        return;
    }
    vec3 b = texture(Sampler0, texCoord).rgb;
    if (BloomParams.y > 1.5) {
        fragColor = vec4(clamp(b * 8.0, 0.0, 1.0), 1.0);
        return;
    }
    fragColor = vec4(b * BloomParams.x, 1.0);
}
