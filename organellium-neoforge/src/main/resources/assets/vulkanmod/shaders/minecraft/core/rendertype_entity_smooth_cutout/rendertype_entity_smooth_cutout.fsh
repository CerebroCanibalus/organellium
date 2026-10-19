#version 450
#include "fog.glsl"
#include "organellium_light.glsl"

layout(binding = 2) uniform sampler2D Sampler0;

layout(binding = 1) uniform UBO{
    vec4 ColorModulator;
    vec4 FogColor;
    float FogStart;
    float FogEnd;
    // [DELTA] L2-Vulkan: luz dinamica/coloreada (interfaz fija, identica al camino GL).
    // `v_FragViewPos` = posicion del fragmento relativa a la camara (sin rotar): este backend no
    // tiene ModelViewMat en el UBO => el uploader Java debe subir u_DynLight como (src - cam) SIN
    // rotar. w = 0 => termino INERTE (shader bit-identico al de antes).
    vec4 u_DynLight;        // xyz = posicion de la fuente, w = intensidad
    vec4 u_DynLightParams;  // x = radio en bloques, yzw = color rgb de la luz
    // [DELTA] L2-Vulkan multi-fuente (2026-10-19): las K = 8 fuentes mas cercanas como DOS arrays
    // paralelos de vec4, AL FINAL y DESPUES del par. std140: cada elemento es un vec4 (16 B) =>
    // stride 16 y offset 16-alineado, que es EXACTAMENTE lo que arma `@Uniform(count = 32) float[]`
    // en el espejo Java (AlignedStruct: align 4 floats = 16 B, size 32 floats = 128 B). Las ranuras
    // no usadas van en CERO => w = 0 => INERTES (el shader las saltea por `break`) => vanilla exacto.
    vec4 u_DynLightArray[8];        // xyz = posicion de la fuente (mundo relativo a camara), w = intensidad
    vec4 u_DynLightParamsArray[8];  // x = radio en bloques, yzw = color rgb de la luz
};

layout(location = 0) in vec4 vertexColor;
layout(location = 1) in vec4 lightMapColor;
layout(location = 2) in vec4 overlayColor;
layout(location = 3) in vec2 texCoord0;
layout(location = 4) in float vertexDistance;
layout(location = 5) in vec3 v_FragViewPos;

layout(location = 0) out vec4 fragColor;

void main() {
    vec4 color = texture(Sampler0, texCoord0);
    if (color.a < 0.1) {
        discard;
    }
    color *= vertexColor * ColorModulator;
    color.rgb = mix(overlayColor.rgb, color.rgb, overlayColor.a);
    color *= lightMapColor;

    // [DELTA] L2-Vulkan multi-fuente (2026-10-19): ACUMULA las K fuentes mas cercanas (antes: UNA
    // sola => el emisor SALTABA de una a otra con 2+ luces). Las ranuras no usadas tienen w = 0 =>
    // `break` => INERTE (identico a vanilla). El falloff sigue cuadratico (`att *= att`).
    // [DELTA] L2-Vulkan LIGHTMAP PROPIO (2026-10-19): la luz MODELA el color de la
    // textura (hue shift + brillo con TECHO) en vez de SUMARSE encima. Antes habia DOS
    // luces superpuestas (la blanca de vanilla + la coloreada nuestra) que nunca
    // coincidian en borde, intensidad ni desvanecido; ahora es UN solo termino.
    // kSum = aporte total (topado a 1 => no se sobre-ilumina); color = promedio ponderado
    // por aporte. El modelo se aplica UNA vez, NO por fuente (si no, el hue shift se
    // compondria y el brillo se multiplicaria).
    if (u_DynLight.w > 0.0) {
        float kSum = 0.0;
        float bestK = 0.0;
        vec3 bestColor = vec3(0.0);
        vec3 colSum = vec3(0.0);
        bool emitterHit = false;
        for (int i = 0; i < 8; i++) {
            vec4 src = u_DynLightArray[i];
            if (src.w <= 0.0) break;
            vec4 prm = u_DynLightParamsArray[i];
            float d = length(v_FragViewPos - src.xyz);
            float att = max(0.0, 1.0 - d / prm.x);
            att *= att;
            att *= att;   // 4a potencia: concentra el aporte CERCA de la fuente. Con solo 2a
                            // el aporte seguia siendo 0.25 a 16 bloques => "iluminaba toda la
                            // pantalla" al acercarse (reportado). El radio es el ALCANCE; esto
                            // es la CONCENTRACION.
            float k = att * src.w;
            // [DELTA] L2-Vulkan: OCLUSION RETIRADA (nivel 0 descartado). El proxy salia del
            // LIGHTMAP, y el lightmap INCLUYE LA HORA DEL DIA => de noche apagaba nuestra luz
            // (reportado: se corta cuando pasa la luz de la noche o el dia, y se corta muy
            // rapido). Confundia hay-un-muro con es-de-noche. La oclusion REAL necesita el
            // nivel 1 (march de voxeles), NO un proxy.

            kSum += k;
            // AUTORIDAD DEL COLOR: manda la fuente DOMINANTE (k maximo), NO un promedio.
            // El promedio variaba con la posicion => la luz se veia FLUCTUAR al acercarse.
            if (k > bestK) { bestK = k; bestColor = prm.yzw; }
            // el bloque EMISOR se afecta un 25% menos (se distingue y no se satura).
            if (distance(floor(v_FragViewPos), floor(src.xyz)) < 0.5) {
                emitterHit = true;
            }
        }
        if (kSum > 0.0) {
            vec3 lightColor = bestColor;
            color.rgb = organellium_crossfade(texture(Sampler0, texCoord0).rgb, color.rgb, lightColor, min(kSum, 1.0), emitterHit);
        }
    }

    fragColor = linear_fog(color, vertexDistance, FogStart, FogEnd, FogColor);
}
