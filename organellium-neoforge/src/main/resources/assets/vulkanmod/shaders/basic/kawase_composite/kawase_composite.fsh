#version 450

// [DELTA] L3-Vulkan: composite final de glow/bloom sobre la escena. Suma ADITIVA con
// ganancia SEPARADA por efecto (los parametros se calibran por flag de sesion, sin recompilar).
//
// Sampler0 (binding 1 / slot 0) = escena (color del mundo ya resuelto).
// Sampler1 (binding 2 / slot 1) = glow  (Dual-Kawase radio chico, umbral de brillo alto).
// Sampler2 (binding 3 / slot 2) = bloom (Dual-Kawase radio grande, umbral bajo, intensidad baja).
//
// UBO (binding 0): KawaseComposite = (glow.gain, bloom.gain, glow ON, bloom ON).

layout(binding = 0) uniform UBO {
    vec4 KawaseComposite;
};

layout(binding = 1) uniform sampler2D Sampler0;
layout(binding = 2) uniform sampler2D Sampler1;
layout(binding = 3) uniform sampler2D Sampler2;

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

void main() {
    vec3 color = texture(Sampler0, texCoord).rgb;

    if (KawaseComposite.z > 0.5) {
        color += texture(Sampler1, texCoord).rgb * KawaseComposite.x;
    }
    if (KawaseComposite.w > 0.5) {
        vec3 bloomTexel = texture(Sampler2, texCoord).rgb;
        // [DELTA] S4-decies-quinquies (2026-11-21) **EL INSTRUMENTO DEL ATLAS: GANANCIA NEGATIVA.**
        //
        // POR QUE: con `umbral=0` la cadena LAVA la imagen, y con CUALQUIER umbral > 0 (0,70 / 0,45 /
        // 0,18) el resultado es negro AL BIT. Eso deja dos causas y una foto no las separa: (a) el
        // bright pass no deja pasar ni un texel, o (b) deja pasar un valor tan pequeno que se pierde.
        // Con la ganancia NEGATIVA se pinta el ATLAS del bloom ampliado |ganancia|x y sin escena: o se
        // ve el halo (b, el umbral entra y hace falta mas ganancia) o se ve NEGRO (a, el bright pass
        // esta muerto). Es el mismo alfabeto que el `gain<0` del gather de la luz. (o_-)
        if (KawaseComposite.y < 0.0) {
            fragColor = vec4(clamp(bloomTexel * (-KawaseComposite.y), 0.0, 1.0), 1.0);
            return;
        }
        color += bloomTexel * KawaseComposite.y;
    }

    fragColor = vec4(color, 1.0);
}
