#version 450

#include "fog.glsl"

layout(location = 0) in vec3 Position;
layout(location = 1) in vec2 UV0;
layout(location = 2) in vec4 Color;
layout(location = 3) in ivec2 UV2;

layout(binding = 0) uniform UniformBufferObject {
   mat4 MVP;
   // [DELTA] R3-particulas (2026-11-30): EL CAMPO DE LUZ EN LA PARTICULA. El origen de la caja
   // relativo a la CAMARA (xyz) y su flag (w), y la misma origen en SECCIONES DE MUNDO: los dos
   // entran POR NOMBRE desde `Uniforms.vec4f_uniformMap`, igual que en el terreno y en las
   // entidades. std140: MVP ocupa 0..64, `u_OrgField` cae en 64 y `u_OrgFieldSec` en 80. (o_-)
   vec4 u_OrgField;
   vec4 u_OrgFieldSec;
   // [DELTA] R3-particulas (2026-11-30): LAS CUATRO PERILLAS DE OSCURIDAD (D0) AL FINAL, como CUATRO
   // `float` (96, 100, 104 y 108 => el bloque pasa de 64 a 112 B). Es el idioma de
   // `TerrainPipelineBase.VertexUbo` y de los 11 pipelines de entidad, y entran por NOMBRE desde
   // `Uniforms.vec1f_uniformMap` (las claves ya existian: las monto D0).
   // El espejo Java es el `VertexUbo` de `rendergraph/core/pipeline/ParticlePipeline.java`: LOS DOS
   // LADOS O NINGUNO (un rango corto no da error, da uniform basura). Gate:
   // `EspejoUboTest.elUboDeParticulaLlevaElCampoYLaOscuridad`. (x_x)
   float u_OrgNoche;
   float u_OrgCuevas;
   float u_OrgGamma;
   float u_OrgOscuridad;
};

layout(binding = 3) uniform sampler2D Sampler2;
// [DELTA] R3-particulas (2026-11-30): EL ATLAS DEL CAMPO (el COMPOSITO) al binding 6, el MISMO que
// leen el terreno y las entidades. Es `usampler2D` porque el atlas viaja en 8 bits sin signo
// (`R8G8B8A8_UINT`) y `fieldSample` lo divide por 255. (o_-)
layout(binding = 6) uniform usampler2D Sampler6;
// [DELTA] R3-particulas (2026-11-30): el include del campo usa `u_OrgField`, `u_OrgFieldSec` y
// `Sampler6`, que ya estan declarados arriba. (o_-)
#include "organellium_field.glsl"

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
    texCoord0 = UV0;
    // [DELTA] R3-particulas (2026-11-30) **LA PARTICULA ENTREGA LA MISMA LEY QUE EL SUELO Y EL MOB.**
    //
    // ANTES: `vertexColor = Color * texelFetch(Sampler2, UV2 / 16, 0)`, o sea SOLO el lightmap de
    // vanilla. En una cueva con `extrema` el suelo y los mobs ya se apagaban (R2/R3b) y la particula
    // seguia con la luz de siempre: el ultimo desacuerdo de R3, declarado en `Oscuridad.java`.
    //
    // AHORA: la composicion del terreno (`terrain.vsh`) recortada a lo que una particula puede
    // aportar. El lightmap se parte en CIELO (la columna del cielo) y BLOQUE (lo que le sobra), y el
    // termino de bloque lo manda NUESTRO campo donde su cobertura manda (`orgPesoDueno(fld.a)`) y
    // vanilla TAL CUAL donde no: la banda convexa de R2/R3a (2026-12-01: el corte seco de nivel 7,5
    // paso a una rampa de 3 bloques), sin `tono` y sin sumar dos leyes.
    // SIN DIFUSO: una particula es un billboard y no tiene normal util (`orgDifusoEntidad` devolveria
    // 1,0 igualmente, pero no pedimos el gradiente). (o_-)
    vec4 orgFull4 = texelFetch(Sampler2, UV2 / 16, 0);
    vec3 sky = texelFetch(Sampler2, ivec2(0, UV2.y / 16), 0).rgb;
    vec3 bloque = max(vec3(0.0), orgFull4.rgb - sky);
    // [DELTA] R3-particulas (2026-11-30) PLENA LUZ (lo full-bright): el campo se APAGA y manda el
    // lightmap de vanilla tal cual, igual que en las entidades. (o_-)
    bool plena = orgPlenaLuzEntidad(orgFull4.rgb, sky, UV2);
    vec4 fld = plena ? vec4(0.0) : orgFieldMaskCerca(Position.xyz);
    vec3 propio = orgPropio(fld.rgb);
    vec3 aporte = mix(bloque, propio, orgPesoDueno(fld.a));
    vec3 luz = sky + aporte;
    // [DELTA] R3-particulas (2026-11-30): LOS NIVELES DE OSCURIDAD (D0) TAMBIEN MANDAN AQUI.
    // Es el MISMO bloque que `terrain.vsh` y los 11 `.vsh` de entidad (`Oscuridad.luzDe` en Java), con
    // las cuatro perillas al final del UBO del vertice. Re-parametriza la luz que la particula YA
    // tiene; no suma nada. Las TRES perillas se apagan con el sol (`dia = max(fuente, sol)`), la GUI y
    // lo full-bright SALTA el bloque, y el exponente va sobre la LUMA con el vector escalado por el
    // cociente (el matiz no se mueve). Con `u_OrgOscuridad = 0` (preset `vanilla`) NI SE EJECUTA.
    // Gates: `OscuridadTest.laParticulaObedeceLaLeyDelTerreno` (esta misma ley) y
    // `LeyTest.laParticulaEntregaUnaSolaLeyConElCorteDelTerreno`. (o_-)
    if (!plena && u_OrgOscuridad > 0.5) {
        float sol = smoothstep(0.55, 0.95, dot(sky, ORG_LUM));
        float fuente = smoothstep(0.0, 0.35, dot(aporte, ORG_LUM));
        float dia = max(fuente, sol);
        vec3 osc = sky * mix(u_OrgNoche, 1.0, sol)
                + aporte * mix(u_OrgCuevas, 1.0, dia);
        float lum = dot(osc, ORG_LUM);
        float lumOsc = mix(pow(max(lum, 0.0), u_OrgGamma), lum,
                           max(smoothstep(0.35, 1.0, lum), sol));
        luz = (lum > 1.0e-5) ? osc * (lumOsc / lum) : osc;
    }
    // [DELTA] R3-particulas (2026-11-30): el ALFA del lightmap se conserva (vanilla lo deja en 1,0);
    // lo que cambia es el RGB, que ahora lleva el campo. El fragment multiplica este color por la
    // textura y por `ColorModulator`, como siempre. (o_-)
    vertexColor = Color * vec4(luz, orgFull4.a);
    v_FragViewPos = Position.xyz;
}
