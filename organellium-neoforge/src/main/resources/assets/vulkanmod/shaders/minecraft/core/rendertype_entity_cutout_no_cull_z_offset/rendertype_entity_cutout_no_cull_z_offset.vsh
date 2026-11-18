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
   // [DELTA] (2026-11-14) EL CAMPO DE LUZ: el origen de la caja (relativo a la camara) y la seccion
   // de mundo de la caja. Los dos ENTRAN POR NOMBRE desde `Uniforms.vec4f_uniformMap` (mismo camino
   // que el terreno). std140: al final del bloque, 16-alineados.
   vec4 u_OrgField;
   vec4 u_OrgFieldSec;
};

layout(binding = 3) uniform sampler2D Sampler1;
layout(binding = 4) uniform sampler2D Sampler2;
layout(binding = 6) uniform usampler2D Sampler6;
// [DELTA] (2026-11-14) el CAMPO (el COMPOSITO, el mismo Sampler6 que lee el terreno).
#include "organellium_field.glsl"
// [DELTA] (2026-11-14) EL FADE DEL CAMPO, EN SU PROPIO VARYING.
// POR QUE NO EN EL ALFA de `lightMapColor`/`vertexColor`: ese alfa ES el del modelo
// (vanilla lo deja en 1) => usarlo de portador ponia alfa 0 en la GUI y en las
// entidades fuera de la caja => el alpha test las BORRABA (los items 2D del
// inventario desaparecian). (x_x)
layout(location = 6) out float v_OrgFade;

layout(location = 0) out vec4 vertexColor;
layout(location = 1) out vec4 lightMapColor;
layout(location = 2) out vec4 overlayColor;
layout(location = 3) out vec2 texCoord0;
layout(location = 4) out float vertexDistance;
// [DELTA] L2-Vulkan: posicion del fragmento relativa a la camara. En este backend `Position` ya
// viene relativa a la camara (igual que el fog) y NO hay ModelViewMat en el UBO => no se puede
// rotar a espacio de vista. El uploader Java debe subir u_DynLight como (src - cam) SIN rotar.
layout(location = 5) out vec3 v_FragViewPos;

void main() {
    gl_Position = MVP * vec4(Position, 1.0);

    vertexDistance = fog_distance(Position.xyz, 0);
    vertexColor = minecraft_mix_light(Light0_Direction, Light1_Direction, Normal, Color);
    // [DELTA] (2026-11-14) LA LUZ DE LAS ENTIDADES, POR EL MISMO CAMINO QUE EL TERRENO.
    //
    // ANTES: `texelFetch(Sampler2, UV2/16)` (el lightmap 2D de vanilla) => las entidades recibian
    // CUANTA luz hay pero NO su color, y el suelo que pisaban (que va por el campo) se veia distinto.
    // MEDIDO con captura: dos ovejas blancas entre un bloque de redstone y un sea lantern salian
    // grises, con el suelo ya teÃ±ido.
    //
    // AHORA: el mismo termino que `terrain.vsh`: el CIELO del lightmap + el termino de BLOQUE del
    // lightmap (que es el fallback fuera de la caja) y, DENTRO de la caja, NUESTRO CAMPO (color,
    // alcance, oclusion y la luz dinamica que el splat ya metio ahi). `fld.a` es el fade del borde.
    //
    // `lightMapColor` sigue siendo el varying que el fragment multiplica => el resto del shader no
    // cambia (y el kill-switch es el de siempre: con el campo apagado, `u_OrgField.w <= 0` =>
    // `orgFieldMaskCerca` devuelve 0 y queda el lightmap de vanilla, bit a bit).
    vec3 orgSky = texelFetch(Sampler2, ivec2(0, UV2.y / 16), 0).rgb;
    vec3 orgFull = texelFetch(Sampler2, UV2 / 16, 0).rgb;
    vec3 orgBlock = max(vec3(0.0), orgFull - orgSky);
    // [DELTA] (2026-11-17) PLENA LUZ (la GUI y lo que se dibuja full-bright): el campo se APAGA
    // aqui; manda el lightmap de vanilla tal cual (ver `orgPlenaLuz`). (o_-)
    bool orgPlena = orgPlenaLuz(orgFull, orgSky);
    vec4 orgFld = orgPlena ? vec4(0.0) : orgFieldMaskCerca(Position.xyz);
    // [DELTA] (2026-11-17, noche 3) **LA COBERTURA ES LA AUTORIDAD** (ver `terrain.vsh`): donde hay un
    // emisor que alcanza esta muestra manda nuestro campo (color + SU sombra de oclusion) y donde no,
    // la luz de bloque de vanilla. Antes era `max`, que no puede oscurecer => la entidad se quedaba sin
    // la sombra que el suelo si tenia. La cola se suma aparte (el color a la distancia, acotado a 0,12).
    // (⌒‿⌒)
    vec4 orgColaLuz = orgPlena ? vec4(1.0, 1.0, 1.0, 0.0) : orgColaLuz(Position.xyz);
    vec3 orgTono = orgTinte(orgTonoLuz(orgFld, orgColaLuz), LADDER_TONO_FUERZA);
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
    vec3 orgOwn = orgPropio(orgFld.rgb) * orgDifusoEntidad(Position.xyz, Normal);
    // [DELTA] (2026-11-14) EL FADE va a su propio varying: el alfa de este vec4 vuelve a
    // 1.0 (es el del modelo). Lo usa el fragment para el GATE del sombreado por cara.
    v_OrgFade = orgFld.a;
    lightMapColor = vec4(orgSky + mix(orgBlock * orgTono, orgOwn, clamp(orgFld.a, 0.0, 1.0))
            + orgColaRgb(orgColaLuz) * (1.0 - clamp(orgFld.a, 0.0, 1.0)), 1.0);
    overlayColor = texelFetch(Sampler1, UV1, 0);
    texCoord0 = UV0;
    v_FragViewPos = Position;
}
