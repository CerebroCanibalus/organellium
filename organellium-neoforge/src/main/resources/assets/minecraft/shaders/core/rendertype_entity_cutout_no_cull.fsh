#version 150

#moj_import <fog.glsl>

uniform sampler2D Sampler0;

uniform vec4 ColorModulator;
uniform float FogStart;
uniform float FogEnd;
uniform vec4 FogColor;

// [DELTA] L2c: luz dinamica/coloreada. ESTE es el shader que usan la MAYORIA de las entidades
// vivas (mobs) y los BLOCK ENTITIES (cofres, carteles, camas, banderas): `EntityModel.renderType`
// devuelve `RenderType.entityCutoutNoCull`. El jugador es el caso raro (su modelo usa
// `entityTranslucent`), y por eso overridear solo el solid no alcanzaba para iluminar entidades.
uniform vec4 u_DynLight;        // xyz = fuente en ESPACIO DE VISTA, w = intensidad
uniform float u_DynLightRadius;
uniform vec4 u_DynLightColor;   // rgb = color promedio de la textura del emisor

in float vertexDistance;
in vec4 vertexColor;
in vec4 lightMapColor;
in vec4 overlayColor;
in vec2 texCoord0;
in vec3 v_FragViewPos;

out vec4 fragColor;

void main() {
    vec4 color = texture(Sampler0, texCoord0);
    if (color.a < 0.1) {
        discard;
    }
    color *= vertexColor * ColorModulator;
    color.rgb = mix(overlayColor.rgb, color.rgb, overlayColor.a);
    color *= lightMapColor;

    // [DELTA] L2c: mismo blending que terreno/entidad/particula/sombra (tinte suave + brillo
    // aditivo con el color de la luz). Despues del discard, para no iluminar pixeles que no se ven.
    if (u_DynLight.w > 0.0) {
        float d = length(v_FragViewPos - u_DynLight.xyz);
        float att = max(0.0, 1.0 - d / u_DynLightRadius);
        att *= att;
        float k = att * u_DynLight.w;
        float lum = max(dot(u_DynLightColor.rgb, vec3(0.2126, 0.7152, 0.0722)), 0.35);
        vec3 tint = u_DynLightColor.rgb / lum;
        color.rgb *= mix(vec3(1.0), tint, clamp(k * 0.35, 0.0, 1.0));
        color.rgb += k * tint;
    }

    fragColor = linear_fog(color, vertexDistance, FogStart, FogEnd, FogColor);
}
