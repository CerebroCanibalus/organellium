#version 450

#include "light.glsl"
#include "fog.glsl"

layout(location = 0) in vec3 Position;
layout(location = 1) in vec4 Color;
layout(location = 2) in vec2 UV0;
layout(location = 4) in ivec2 UV2;
layout(location = 5) in vec3 Normal;

layout(binding = 0) uniform UniformBufferObject {
   mat4 MVP;
   vec3 Light0_Direction;
   vec3 Light1_Direction;
   // [DELTA] (2026-11-14) EL CAMPO DE LUZ: origen de la caja (relativo a la camara) y su seccion
   // de mundo. Entran POR NOMBRE desde `Uniforms.vec4f_uniformMap`, como en el terreno.
   vec4 u_OrgField;
   vec4 u_OrgFieldSec;
};

layout(binding = 3) uniform sampler2D Sampler2;
// [DELTA] (2026-11-14) el CAMPO (el COMPOSITO, el mismo Sampler6 que lee el terreno).
layout(binding = 6) uniform usampler2D Sampler6;
#include "organellium_field.glsl"
// [DELTA] (2026-11-14) EL FADE DEL CAMPO, EN SU PROPIO VARYING.
// POR QUE NO EN EL ALFA de `lightMapColor`/`vertexColor`: ese alfa ES el del modelo
// (vanilla lo deja en 1) => usarlo de portador ponia alfa 0 en la GUI y en las
// entidades fuera de la caja => el alpha test las BORRABA (los items 2D del
// inventario desaparecian). (x_x)
layout(location = 4) out float v_OrgFade;
// [DELTA] (2026-11-14) LA LUZ DE LA ENTIDAD: el MISMO termino que `terrain.vsh`.
// CIELO del lightmap + el de BLOQUE de vanilla (el fallback fuera de la caja) y, dentro de la caja,
// NUESTRO CAMPO (`Sampler6` = el composito: color, alcance, oclusion y la luz dinamica ya splateada).
// `fld.a` es el fade del borde. Con el campo apagado devuelve el lightmap de vanilla, bit a bit.
vec4 orgLuzEntidad(vec3 camRelPos, ivec2 lightUV) {
    vec3 sky = texelFetch(Sampler2, ivec2(0, lightUV.y / 16), 0).rgb;
    vec3 full = texelFetch(Sampler2, lightUV / 16, 0).rgb;
    vec3 block = max(vec3(0.0), full - sky);
    // [DELTA] (2026-11-17) PLENA LUZ (la GUI y lo que se dibuja full-bright): el campo se APAGA
    // aqui; manda el lightmap de vanilla tal cual (ver `orgPlenaLuz`). (o_-)
    bool plena = orgPlenaLuz(full, sky);
    vec4 fld = plena ? vec4(0.0) : orgFieldMaskCerca(camRelPos);
    // [DELTA] (2026-11-14) EL FADE va a su propio varying (el alfa vuelve a 1.0, que es
    // el del modelo): lo usa el fragment para el GATE del sombreado por cara.
    v_OrgFade = fld.a;
    // [DELTA] (2026-11-17, noche 3) **LA COBERTURA ES LA AUTORIDAD** (ver `terrain.vsh` y
    // `organellium_field.glsl`): donde hay un emisor que alcanza esta muestra manda nuestro campo -con
    // su color y SU SOMBRA, que el march de oclusion ya calculaba y el `max` tapaba-, y donde no, manda
    // la luz de bloque de vanilla. La cola se sigue sumando aparte: es la que mantiene el color a la
    // distancia y esta acotada por el kernel (0,12). Sin `orgHueco`: la rampa sobre la luz de vanilla
    // era la que dejaba el anillo mas brillante que la fuente. (⌒‿⌒)
    vec4 colaLuz = plena ? vec4(1.0, 1.0, 1.0, 0.0) : orgColaLuz(camRelPos);
    vec3 tono = orgTinte(orgTonoLuz(fld, colaLuz), LADDER_TONO_FUERZA);
    // [DELTA] LUMINA 2.0 P5 (2026-11-18): **AQUI NO VA EL DIFUSO, Y ESTA MEDIDO.**
    //
    // Esta shader dibuja el OBJETO EN LA MANO (y los items del suelo). Con el difuso del emisor
    // dominante el item de la mano se apagaba un **39,6 %** (medido en el A/B de P5: 0,4964 -> 0,2998
    // de luma en la region del item). El motivo es estructural: el objeto de la mano no esta "en el
    // mundo" -su `Normal` vive en el marco de la camara y su luz es la del jugador-, asi que el
    // gradiente del campo en el cuerpo del jugador no es la direccion de SU luz. Sombreado por un
    // dato que no le corresponde = un defecto de 40 % en el centro de la pantalla.
    //
    // Los items del suelo pierden el efecto; se acepta: un item es un objeto pequeno y su lectura no
    // mejora como la de un mob. (o_-)
    vec3 propio = orgPropio(fld.rgb);
    float cobertura = clamp(fld.a, 0.0, 1.0);
    vec3 bloque = mix(block * tono, propio, cobertura) + orgColaRgb(colaLuz) * (1.0 - cobertura);
    return vec4(sky + bloque, 1.0);
}

layout(location = 0) out vec4 vertexColor;
layout(location = 1) out vec2 texCoord0;
layout(location = 2) out float vertexDistance;
// [DELTA] L2-Vulkan: posicion del fragmento relativa a la camara. En este backend `Position` ya
// viene relativa a la camara (igual que el fog) y NO hay ModelViewMat en el UBO => no se puede
// rotar a espacio de vista. El uploader Java debe subir u_DynLight como (src - cam) SIN rotar.
layout(location = 3) out vec3 v_FragViewPos;

void main() {
    gl_Position = MVP * vec4(Position, 1.0);

    vertexDistance = fog_distance(Position.xyz, 0);
    vertexColor = minecraft_mix_light(Light0_Direction, Light1_Direction, Normal, Color) * orgLuzEntidad(Position.xyz, UV2);
    texCoord0 = UV0;
    v_FragViewPos = Position;
}
