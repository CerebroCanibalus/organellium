#version 450

#include "light.glsl"
#include "fog.glsl"

layout(location = 0) in vec3 Position;
layout(location = 1) in vec4 Color;
layout(location = 2) in vec2 UV0;
layout(location = 3) in ivec2 UV1;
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

layout(binding = 3) uniform sampler2D Sampler1;
layout(binding = 4) uniform sampler2D Sampler2;
// [DELTA] (2026-11-14) el CAMPO (el COMPOSITO, el mismo Sampler6 que lee el terreno).
layout(binding = 6) uniform usampler2D Sampler6;
#include "organellium_field.glsl"
// [DELTA] (2026-11-14) EL FADE DEL CAMPO, EN SU PROPIO VARYING.
// POR QUE NO EN EL ALFA de `lightMapColor`/`vertexColor`: ese alfa ES el del modelo
// (vanilla lo deja en 1) => usarlo de portador ponia alfa 0 en la GUI y en las
// entidades fuera de la caja => el alpha test las BORRABA (los items 2D del
// inventario desaparecian). (x_x)
layout(location = 5) out float v_OrgFade;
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
    // [DELTA] LUMINA 2.0 P5 (2026-11-18): **EL DIFUSO POR CARA CONTRA EL EMISOR DOMINANTE.**
    //
    // El campo es la IRRADIANCIA de la entidad, y la irradiancia es plana: la cara que mira a la
    // antorcha y la que le da la espalda recibian el mismo numero, y por eso un mob parecia de
    // plastico. La direccion sale del GRADIENTE del campo (`orgDireccionEmisor`, exacto y sin un
    // fetch de mas) y el `Normal` YA llega a este backend (el formato de entidad tiene 6 elementos =>
    // location 5 = NORMAL), asi que el `N.L` es un dot.
    //
    // Solo se toca NUESTRO termino: el cielo y la luz de bloque de vanilla no se multiplican (su
    // sombreado ya lo hace `minecraft_mix_light`, y multiplicarlo dos veces fue el bug de "las
    // entidades estan bugeadas de luz"). Y solo puede REDUCIR: el sesgo es 0,55 de ambiente, asi que
    // la cara que no ve la fuente se queda al 10 % y ninguna cara supera el 100 % (G8 intacta).
    vec3 propio = orgPropio(fld.rgb) * orgDifusoEntidad(camRelPos, Normal);
    float cobertura = clamp(fld.a, 0.0, 1.0);
    vec3 bloque = mix(block * tono, propio, cobertura) + orgColaRgb(colaLuz) * (1.0 - cobertura);
    return vec4(sky + bloque, 1.0);
}

layout(location = 0) out vec4 vertexColor;
layout(location = 1) out vec4 overlayColor;
layout(location = 2) out vec2 texCoord0;
layout(location = 3) out float vertexDistance;
// [DELTA] L2-Vulkan: posicion del fragmento relativa a la camara. En este backend `Position` ya
// viene relativa a la camara (igual que el fog) y NO hay ModelViewMat en el UBO => no se puede
// rotar a espacio de vista. El uploader Java debe subir u_DynLight como (src - cam) SIN rotar.
layout(location = 4) out vec3 v_FragViewPos;

void main() {
    gl_Position = MVP * vec4(Position, 1.0);

    vertexDistance = fog_distance(Position.xyz, 0);
    vertexColor = minecraft_mix_light(Light0_Direction, Light1_Direction, Normal, Color) * orgLuzEntidad(Position.xyz, UV2);
    overlayColor = texelFetch(Sampler1, UV1, 0);
    texCoord0 = UV0;
    v_FragViewPos = Position;
}
