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
    if (KawaseComposite.w > 2.5) {
        // INSTRUMENTO "atlas": el atlas del bloom, CRUDO (x1). Con x64 clipaba todo lo que pasara de
        // 0,0156 y solo se veian los puntos mas brillantes; a x1 se ve la FORMA de lo que hay.
        fragColor = vec4(clamp(texture(Sampler2, texCoord).rgb, 0.0, 1.0), 1.0);
        return;
    }
    if (KawaseComposite.w > 1.5) {
        // INSTRUMENTO "escena": la escena TAL COMO LA LEE ESTE PASE, en IDENTIDAD (sin x4: a x4
        // clipea todo lo que pase de 0,25 y la llama, que es lo que se quiere ver, desaparece). Se
        // compara pixel a pixel con la foto del brazo apagado: si son iguales, la escena llega
        // completa; si faltan las llamas, la imagen que lee el post no es la que se presenta. (x_x)
        fragColor = vec4(texture(Sampler0, texCoord).rgb, 1.0);
        return;
    }
    if (KawaseComposite.w > 0.5) {
        color += texture(Sampler2, texCoord).rgb * KawaseComposite.y;
    }

    fragColor = vec4(color, 1.0);
}
