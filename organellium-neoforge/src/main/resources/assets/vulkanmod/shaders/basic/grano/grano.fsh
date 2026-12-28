#version 450

// [DELTA] GRANO (2026-12-19): el dither de cuantizacion del present.
//
// Lee la ESCENA (Sampler0, slot 0) y escribe el MISMO color con un ruido de gradiente entrelazado
// (IGN, Jimenez) de +-0.5 LSB * fuerza ANTES de que el formato UNORM de 8 bits redondee. El ojo
// promedia el ruido y las bandas de color de los gradientes lentos (cielo, niebla, luz) desaparecen.
//
// GranoParams: x = 1/ancho, y = 1/alto, z = fuerza en LSB (0 = identidad exacta), w = reservado.
// La formula de `organelliumGrano` es ESPEJO de `Grano.ruido` (JUnit): dos formulas = dos sitios
// donde equivocarse. (o_-)

layout(binding = 0) uniform UBO {
    vec4 GranoParams;
};

layout(binding = 1) uniform sampler2D Sampler0;

layout(location = 0) in vec2 texCoord;

layout(location = 0) out vec4 fragColor;

float organelliumGrano(vec2 p) {
    float f = fract(0.06711056 * p.x + 0.00583715 * p.y);
    return fract(52.9829189 * f);
}

void main() {
    vec4 color = texture(Sampler0, texCoord);
    float fuerza = GranoParams.z;
    if (fuerza > 0.0) {
        float n = organelliumGrano(gl_FragCoord.xy);
        color.rgb = clamp(color.rgb + (n - 0.5) * (fuerza / 255.0), 0.0, 1.0);
    }
    fragColor = color;
}
