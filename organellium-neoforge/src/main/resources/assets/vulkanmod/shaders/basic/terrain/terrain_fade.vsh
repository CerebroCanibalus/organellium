#version 460

#include "light.glsl"
#include "fog.glsl"
#include "wave.glsl"

layout (binding = 0) uniform UniformBufferObject {
    mat4 MVP;
    float WindTime;
    float WindStrength;
    vec3 CameraWorldPos;
    // [DELTA] C2-fix (2026-10-19): ver terrain.vsh -- 1 = el CAMPO es dueno del nivel de bloque (se
    // muestrea la COLUMNA DE CIELO), 0 = lectura de vanilla. Mismo layout y mismo espejo Java.
    float u_FieldSky;
    // [DELTA] C2c (2026-10-19): ORIGEN de la caja del CAMPO (xyz, relativo a la camara) + flag (w).
    // AL FINAL del bloque: std140 lo deja en 96 (el bloque pasa de 96 a 112). Mismo espejo Java.
    vec4 u_OrgField;
    // [DELTA] F0 (2026-10-19): la MISMA origen de la caja, en SECCIONES DE MUNDO (xyz) + 0 (w). AL
    // FINAL del bloque (112 -> 128 bytes). Mismo espejo Java (`TerrainPipelineBase.VertexUbo`).
    // Ver terrain.vsh: el muestreo del campo usa el ANILLO del atlas y la seccion de MUNDO tiene que
    // ser EXACTA (sin camara) para que la luz no se corra un bloque en el borde de seccion.
    vec4 u_OrgFieldSec;
};

layout (push_constant) uniform pushConstant {
    vec3 ChunkOffset;
};

layout (binding = 3) uniform sampler2D Sampler2;
// [DELTA] C2c (2026-10-19): el CAMPO, en la etapa VERTEX (mismo binding 6: el descriptor es visible
// en todas las etapas graficas).
layout (binding = 6) uniform usampler2D Sampler6;
// [DELTA] P8-bis (2026-10-21): LA SOMBRA DE LAS ENTIDADES a resolucion de bloque (mismo sampler y
// mismo motivo que en terrain.vsh: el binding es el hueco del descriptor set y el indice de textura
// lo resuelve el NOMBRE `Sampler10`).
layout (binding = 10) uniform sampler2D Sampler10;

// [DELTA] C2c (2026-10-19): muestreo del campo (despues del UBO: usa `u_OrgField` y `Sampler6`).
#include "organellium_field.glsl"
#include "organellium_ley.glsl"
// [DELTA] P8-bis (2026-10-21): la sombra de las entidades (1 byte por bloque). Despues del UBO
// (usa `u_OrgField`/`u_OrgFieldSec`) y de `Sampler10`.
#include "organellium_shadow.glsl"


layout (location = 0) out float vertexDistance;
layout (location = 1) out vec4 vertexColor;
layout (location = 2) out vec2 texCoord0;
layout (location = 3) out vec3 worldPos;
layout (location = 4) flat out vec4 tileAM;
layout (location = 5) flat out float fadeAlpha;
// [DELTA] F-SUN (2026-10-19): la parte de CIELO de la luz, para que el FRAGMENT pueda multiplicarla
// por la sombra del sol (POR PIXEL). OJO: aqui va en el location 6 (el 5 ya es `fadeAlpha`) => tiene
// que coincidir EXACTAMENTE con el `in` del fragment (terrain_fade.fsh).
layout (location = 6) out vec3 vSkyPart;
// [DELTA] LUMINA 2.0 (2026-11-19, T7): la cola lejana como vector de irradiancia + su color (ver
// terrain.vsh). El 7 y el 8 estan libres aqui (el 5 es `fadeAlpha`).

layout (location = 0) in ivec4 Position;
layout (location = 1) in vec4 Color;
layout (location = 2) in uvec2 UV0;
layout (location = 3) in ivec2 UV2;

const float UV_INV = 1.0 / 32768.0;
const vec3 POSITION_INV = vec3(1.0 / 2048.0);

void main() {
    const vec3 baseOffset = bitfieldExtract(ivec3(gl_InstanceIndex) >> ivec3(0, 16, 8), 0, 8);
    vec4 pos = vec4(fma(Position.xyz, POSITION_INV, ChunkOffset + baseOffset), 1.0);

    int waveCode = int(Position.a) & 0xF;
    float heightWeight = float((int(Position.a) >> 8) & 0xF) / 15.0;
    vec3 wavePos = pos.xyz + CameraWorldPos;
    vec3 preWavePos = pos.xyz;   // [DELTA] P8 (2026-10-21): la posicion SIN desplazar por el viento.
    pos.xyz = volcanic_wave(wavePos, pos.xyz, waveCode, heightWeight, WindTime, WindStrength);

    gl_Position = MVP * pos;

    vertexDistance = fog_distance(pos.xyz, 0);
    // [DELTA] C2c (2026-10-19): la luz se compone en el VERTICE (ver terrain.vsh: el reporte del
    // General "la luz se ve cuadrada como en bloques" venia de muestrear el campo por fragmento y de
    // recortar su presupuesto con el AO por vertice).
    vec3 lightCol;
    vSkyPart = vec3(0.0);
    if (u_FieldSky > 0.5) {
        vec3 skyTerm = sample_lightmap_sky(Sampler2, orgLuzUV2(uint(UV2.x), uint(UV2.y))).rgb;
        vec4 fld = orgFieldMaskTerreno(preWavePos);
        vec3 full = sample_lightmap2(Sampler2, orgLuzUV2(uint(UV2.x), uint(UV2.y))).rgb;
        vec3 blockTerm = max(vec3(0.0), full - skyTerm);
        // [DELTA] R0 (2026-11-24): el instrumento del reemplazo (`u_OrgField.w = 0.5`) tambien aqui:
        // son DOS shaders de terreno y un flag que solo llega a uno miente en la mitad de la
        // pantalla (el borde/LOD). Ver `terrain.vsh`. (o_-)
        if (u_OrgField.w > 0.25 && u_OrgField.w < 0.75) {
            blockTerm = vec3(0.0);
        }
        // [DELTA] (2026-11-16) LA LEY EN DOS PIEZAS (nucleo + cola). Ver `PaseLuz` y `terrain.vsh`.
        // La cola se SUMA (baja frecuencia, acotada por el kernel); el nucleo es la caja o, fuera de
        // ella, el lightmap de vanilla. El `max` del final garantiza no quedar por debajo de vanilla.
        // [DELTA] (2026-11-16, tarde) EL TONO mantiene el COLOR a la distancia (ver `terrain.vsh`).
    vec4 colaLuz = vec4(1.0, 1.0, 1.0, 0.0);   // [DELTA] S3: sin cola
    vec3 tono = orgTinte(orgTonoLuz(fld), ORG_TONO_FUERZA);
        // [DELTA] P0 (2026-10-20): ESCALAR, NO RECORTAR (mismo cambio que terrain.vsh: el recorte por
        // canal corria el HUE). Ver `orgScaleToBudget` en organellium_field.glsl.
        // [DELTA] LUMINA 2.0 P1 (2026-11-18): LA MISMA composicion que `terrain.vsh` (alli esta el
        // porque de cada linea y de las UNIDADES: `fld.a` YA es nivel/15, jamas se divide por 255).
        float nivelN = clamp(fld.a, 0.0, 1.0);
        float autoridad = smoothstep(0.0, 0.10, nivelN);
        // LA MISMA composicion que `terrain.vsh` (alli esta el porque de cada pieza): `orgPropio` trae
        // el acabado y `blockTerm` es la pata de vanilla LEIDA del vertice, no reconstruida.
        vec3 propio = orgPropio(fld.rgb);
        propio *= orgEntityShadow(preWavePos);
        vec3 leyVanilla = blockTerm;
        vec3 brillo = mix(leyVanilla * tono, propio, autoridad);
        // [DELTA] S5-P1a/P1b (2026-11-22) **LA COMPOSICION CONTINUA: NUESTRA LUZ SIEMPRE, VANILLA
        // SOLO DONDE NO MANDAMOS, Y EL BORDE DE LA CAJA ENTREGA A VANILLA.**
        //
        // EL DEFECTO QUE CIERRA (medido en `halos` y en `lejos-*`): la cola del far tier tenia que
        // GANAR el maximo Y RECLAMAR autoridad para verse, porque esta composicion SUSTITUYE la luz de
        // vanilla. Con ese contrato una cola de 2/255 no se ve; subir la ganancia para que se vea
        // vuelve a pintar el anillo alrededor del pozo (landmine 200); y bajar el umbral de autoridad
        // (3/255) hace que la fuga del gather a traves de un muro reclame autoridad ENTERA y el REBOTE
        // se pinte como luz directa: la sombra desaparece (landmine 195).
        //
        // LA FORMA (y el anillo que evita): la version anterior sumaba `propio` SOLO donde el alfa era
        // exactamente 0. MEDIDO (A/B del charco cenital): eso dejaba un **anillo oscuro** en la
        // transicion del alfa (donde `autoridad` pasa de 1 a 0 el `mix` recorta nuestro aporte y el
        // sumando todavia no entra). Ahora el aporte propio NO se recorta en la transicion:
        //
        //     compuesto = suyo * (1 - autoridad) + propio
        //     brillo    = mix(suyo, compuesto, fade)      // fade: 1 dentro de la caja, 0 en el borde
        //
        //   * donde mandamos (autoridad 1): `propio` (igual que antes, el pozo no se mueve);
        //   * donde no hay emisor que alcance: `suyo + propio` (la cola se SUMA, sin umbral);
        //   * en la transicion: el termino propio es el MISMO a los dos lados => no hay anillo;
        //   * en el borde de la caja: `fade` entrega TODO a vanilla, asi que no hay doble cuenta ni
        //     corte (el `fade` es `orgFieldFade`, la misma formula que el alfa del campo).
        // El contenido de este RGB sin alfa es SOLO la luz directa del far tier (`field_splat.csh`),
        // no el rebote ni la GI. (⌒‿⌒)
        vec3 suyo = leyVanilla * tono;
        vec3 compuesto = suyo * (1.0 - autoridad) + propio;
        brillo = mix(suyo, compuesto, orgFieldFade(preWavePos));
        vec3 tinte = mix(vec3(1.0), Color.rgb, mix(1.0, 0.5, autoridad));
        // [DELTA] LUMINA 2.0 P1-fix (2026-11-18): **EL RECORTE VA AQUI, NO EN EL FRAMEBUFFER.**
        //
        // Vanilla recorta el LIGHTMAP a 1 (`clampColor` en `LightTexture.updateLightTexture`) y
        // despues el fragment multiplica por la textura. Nosotros devolviamos `lightCol` sin recortar,
        // asi que la textura multiplicaba un 1,4 y el resultado salia un 40 % mas claro. MEDIDO en la
        // escena de 49 antorchas: luma media 0,717 contra 0,499 de vanilla (1,44x), y 24 % de la
        // plataforma saturada. El factor es exactamente el exceso, y por eso el defecto solo aparecia
        // con MUCHAS luces: con una, `lightCol` pasa de 1 en un charco pequeno.
        vec3 total = Color.rgb * skyTerm + brillo * tinte;
        // [DELTA] T7: la cola viaja al FRAGMENT con su direccion (ver terrain.vsh / terrain.fsh).
        // `min` canal a canal es el MISMO `clampColor` de vanilla (que tambien recorta por canal y
        // despues pasa a gris al 4 %, cosa que `orgAcabado` haria y aqui no hace falta: `leyVanilla`
        // YA viene del lightmap con su acabado hecho).
        lightCol = min(total, vec3(1.0));

        // [DELTA] F-SUN (2026-10-19): la parte de CIELO, suelta, para el fragment (ver terrain.vsh).
        vSkyPart = Color.rgb * skyTerm;
    } else {
        lightCol = Color.rgb * sample_lightmap2(Sampler2, orgLuzUV2(uint(UV2.x), uint(UV2.y))).rgb;
    }
    vertexColor = vec4(lightCol, Color.a);
    texCoord0 = UV0 * UV_INV;
    worldPos = pos.xyz;
    fadeAlpha = float((gl_InstanceIndex >> 24) & 127) / 127.0;

    uint packed = (uint(UV2.y) << 16) | (uint(UV2.x) & 0xFFFFu);
    vec2 midCoord = vec2(float(packed & 0xFFFu), float((packed >> 12u) & 0xFFFu)) / 4095.0;
    vec2 texMinMid = texCoord0 - midCoord;
    tileAM.zw = abs(texMinMid) * 2.0;
    tileAM.xy = min(texCoord0, midCoord - texMinMid);
}
