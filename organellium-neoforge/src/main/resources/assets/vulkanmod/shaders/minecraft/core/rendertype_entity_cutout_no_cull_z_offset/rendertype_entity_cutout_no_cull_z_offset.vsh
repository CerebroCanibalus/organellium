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
   // [DELTA] R3b (2026-11-24): LAS CUATRO PERILLAS DE OSCURIDAD (D0), como `float` AL FINAL del
   // bloque (std140 las apila en 128, 132, 136 y 140 => el bloque pasa de 128 a 144 bytes), el MISMO
   // idioma que el VERTICE del terreno. Entran POR NOMBRE desde `Uniforms.vec1f_uniformMap` (las
   // claves ya existian: las monto D0 para el terreno), asi que aqui no hay nada que registrar.
   // El espejo Java es el `VertexUbo` de su `rendergraph/core/pipeline/*Pipeline.java`.
   // LOS DOS LADOS O NINGUNO: si el GLSL declara 144 B y el descriptor se sube con 128, el rango
   // queda indefinido y el MVP sale basura. Gate: `OscuridadTest.elUboDeEntidadLlevaLaOscuridadAlFinal`.
   // (o_-)
   float u_OrgNoche;
   float u_OrgCuevas;
   float u_OrgGamma;
   float u_OrgOscuridad;
   // [DELTA] VITRINA (2026-12-20): ORIGEN DE LA SECCION CACHEADA, relativo a la camara (xyz); w = 0.
   // La malla del cache vive en coordenadas de SECCION y la traslacion va en ModelViewMat; el shader
   // necesita la posicion relativa a la camara para el campo, la niebla y la luz dinamica. En el
   // camino vivo vale 0 y `orgPos == Position` bit a bit. std140: offset 144, bloque 160 B. (o_-)
   vec4 u_OrgEntityOffset;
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
    // [DELTA] VITRINA (2026-12-20): posicion relativa a la camara para campo, niebla y luz dinamica;
    // la geometria sigue en `Position` (ModelViewMat ya la traslada). En vivo el offset es 0. (o_-)
    vec3 orgPos = Position + u_OrgEntityOffset.xyz;

    vertexDistance = fog_distance(orgPos, 0);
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
    bool orgPlena = orgPlenaLuzEntidad(orgFull, orgSky, UV2);
    vec4 orgFld = orgPlena ? vec4(0.0) : orgFieldMaskCerca(orgPos);
    // [DELTA] R3 (2026-11-24) LA BANDA DEL DUENO: el MISMO contrato que `terrain.vsh`
    // desde R2. Donde la cobertura manda (`orgPesoDueno(fld.a)`; el corte seco de nivel 7,5 paso a una banda convexa de 3 bloques el 2026-12-01) la entidad entrega NUESTRO campo (color,
    // alcance, oclusion y SU sombra); donde no, la luz de bloque de vanilla TAL CUAL: sin `tono` y sin
    // sumar nada encima. Antes era `mix(vanilla*tono, nuestro, cobertura)` y en el borde de la caja las
    // dos leyes se sumaban, que es el "la luz se ve sobrepuesta" del reporte, con dos leyes que hay que
    // hacer coincidir en unidades y acabado (landmines 193/194/199/200). El CIELO no cambia de dueno.
    // (o_-)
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
    vec3 orgOwn = orgPropio(orgFld.rgb) * orgDifusoEntidad(orgPos, Normal);
    // [DELTA] (2026-11-14) EL FADE va a su propio varying: el alfa de este vec4 vuelve a
    // 1.0 (es el del modelo). Lo usa el fragment para el GATE del sombreado por cara.
    v_OrgFade = orgFld.a;
    vec3 orgAporte = mix(orgBlock, orgOwn, orgPesoDueno(orgFld.a));
    lightMapColor = vec4(orgSky + orgAporte, 1.0);
    // [DELTA] R3b (2026-11-24) **LOS NIVELES DE OSCURIDAD (D0) TAMBIEN MANDAN EN LA ENTIDAD.**
    //
    // QUE HACE: re-parametriza la luz que esta entidad YA tiene (cielo + aporte); no suma nada. Es el
    // MISMO bloque que `terrain.vsh`/`terrain_fade.vsh` y el espejo `Oscuridad.luzDe`, con las cuatro
    // perillas al final del UBO del vertice. Sin esto un mob en una cueva con `extrema` se veia con la
    // luz de siempre mientras el suelo estaba a negro: el desacuerdo que declaraba `Oscuridad.java`.
    //
    // LAS TRES SE APAGAN CON EL SOL (`dia = max(fuente, sol)`), no solo `noche`: con la aritmetica
    // vieja, a mediodia `cuevas` mataba el anillo de un charco (-20,4/255) y `gamma` curvaba el cielo
    // compuesto (-14,6/255). Gate: `OscuridadTest` (la misma ley en Java) y
    // `elBloqueDeOscuridadEsElMismoEnLasEntidadesQueEnElTerreno` (las dos formas de este fichero).
    //
    // `orgPlena` (la GUI y lo full-bright) SALTA el bloque: esa luz no es del mundo.
    // El exponente va sobre la LUMA y el vector se escala por el cociente: el MATIZ no se mueve
    // (landmine 142). Con `u_OrgOscuridad = 0` (preset `vanilla`) el bloque NI SE EJECUTA. (o_-)
    if (!orgPlena && u_OrgOscuridad > 0.5) {
        float sol = smoothstep(0.55, 0.95, dot(orgSky, ORG_LUM));
        float fuente = smoothstep(0.0, 0.35, dot(orgAporte, ORG_LUM));
        float dia = max(fuente, sol);
        vec3 orgOsc = orgSky * mix(u_OrgNoche, 1.0, sol)
                + orgAporte * mix(u_OrgCuevas, 1.0, dia);
        float lum = dot(orgOsc, ORG_LUM);
        float lumOsc = mix(pow(max(lum, 0.0), u_OrgGamma), lum,
                           max(smoothstep(0.35, 1.0, lum), sol));
        lightMapColor = vec4((lum > 1.0e-5) ? orgOsc * (lumOsc / lum) : orgOsc, 1.0);
    }
    overlayColor = texelFetch(Sampler1, UV1, 0);
    texCoord0 = UV0;
    v_FragViewPos = orgPos;
}
