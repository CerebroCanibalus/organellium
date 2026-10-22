#version 450
#include "fog.glsl"
// [DELTA] LUMINA (2026-10-21): el modelo de luz PROPIO (el mismo include que las entidades).
#include "organellium_light.glsl"

layout(binding = 2) uniform sampler2D Sampler0;

layout(binding = 1) uniform UBO{
    vec4 ColorModulator;
    vec4 FogColor;
    float FogStart;
    float FogEnd;
    // [DELTA] LUMINA (2026-10-21): la luz DINAMICA (la que lleva el jugador en la mano). Los DOS
    // vec4 van AL FINAL y en este orden (el bloque pasa de 40 a 80 bytes; IGUAL que el de las
    // entidades). El espejo Java es `TextPipeline.FragmentUbo`: los dos o ninguno.
    vec4 u_DynLight;        // xyz = posicion de la fuente, w = intensidad
    vec4 u_DynLightParams;  // x = radio en bloques, yzw = color rgb de la luz
};

layout(location = 0) in vec4 vertexColor;
layout(location = 1) in vec2 texCoord0;
layout(location = 2) in float vertexDistance;
// [DELTA] LUMINA (2026-10-21): el lightmap (la luz de bloque, 2D) APARTE del color del vertice.
layout(location = 3) in vec4 lightMapColor;

layout(location = 0) out vec4 fragColor;

void main() {
    vec4 color = texture(Sampler0, texCoord0) * vertexColor * ColorModulator;
    if (color.a < 0.1) {
        discard;
    }

    // [DELTA] LUMINA (2026-10-21): LA LUZ DINAMICA PARA EL ITEM EN LA MANO.
    //
    // EL BUG (reportado por el General): "la cubeta de lava se pone gris en la oscuridad". Este
    // shader dibuja el item en la mano (y las etiquetas), y su unica luz era el LIGHTMAP 2D, que no
    // sabe de la antorcha que llevas en la mano => el pixel llega al modelo HSV casi negro => sin
    // tono que mover ni saturacion que empujar => GRIS. (Es la misma causa que el gris de las
    // entidades, y el mismo arreglo: aplicar el modelo a la TEXTURA CON TONO.)
    //
    // EL GATE (`hand`): este shader tambien dibuja las ETIQUETAS de los mobs, que estan en el mundo
    // (a 30 bloques) => no deben recibir la luz de la antorcha de la mano. El item en la mano esta a
    // menos de 2 de la camara (el `vertexDistance` lo dice) y las etiquetas a mucho mas => el gate
    // separa las dos cosas sin tocar ningun otro shader.
    vec3 baseRgb = color.rgb;                  // la textura CON su tono (sin la luz de bloque)
    vec3 blockLit = baseRgb * lightMapColor.rgb;
    color.rgb = blockLit;
    float hand = 1.0 - smoothstep(1.5, 3.0, vertexDistance);
    if (hand > 0.0 && u_DynLight.w > 0.0) {
        // El modelo se aplica a la base (con tono) y se MEZCLA con la luz de bloque.
        vec3 dynLit = organellium_apply_light(baseRgb, u_DynLightParams.yzw,
                min(u_DynLight.w, 1.0), false);
        color.rgb = mix(blockLit, dynLit, hand);
    }

    fragColor = linear_fog(color, vertexDistance, FogStart, FogEnd, FogColor);
}
