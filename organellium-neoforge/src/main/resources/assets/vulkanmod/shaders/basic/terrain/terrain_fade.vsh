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
        vec3 skyTerm = sample_lightmap_sky(Sampler2, Position.a).rgb;
        vec4 fld = orgFieldMaskTerreno(preWavePos);
        vec3 full = sample_lightmap2(Sampler2, Position.a).rgb;
        vec3 blockTerm = max(vec3(0.0), full - skyTerm);
        // [DELTA] (2026-11-16) LA LEY EN DOS PIEZAS (nucleo + cola). Ver `PaseLuz` y `terrain.vsh`.
        // La cola se SUMA (baja frecuencia, acotada por el kernel); el nucleo es la caja o, fuera de
        // ella, el lightmap de vanilla. El `max` del final garantiza no quedar por debajo de vanilla.
        // [DELTA] (2026-11-16, tarde) EL TONO mantiene el COLOR a la distancia (ver `terrain.vsh`).
        vec4 colaLuz = orgColaLuz(preWavePos);
        vec3 tono = orgTinte(orgTonoLuz(fld, colaLuz), LADDER_TONO_FUERZA);
        vec3 cola = orgColaRgb(colaLuz);
        // [DELTA] P0 (2026-10-20): ESCALAR, NO RECORTAR (mismo cambio que terrain.vsh: el recorte por
        // canal corria el HUE). Ver `orgScaleToBudget` en organellium_field.glsl.
        vec3 propio = orgPropio(fld.rgb * mix(vec3(1.0), Color.rgb, 0.5));
        // [DELTA] P8-bis (2026-10-21): la sombra de las entidades (solo a nuestro aporte, no al cielo).
        propio *= orgEntityShadow(preWavePos);
        // [DELTA] LUMINA (2026-10-21): EL TINTE DEL BLOQUE TAMBIEN SE APLICA AL CAMPO.
//
// EL BUG (reportado por el General): 'el agua, iluminada solo por nuestras luces, se pone GRIS; no
// adquiere el color de nuestras luces ni lo combina con su color azulado'.
//
// LA CAUSA (una linea): el sprite del AGUA es GRIS a proposito (en vanilla el tinte del bioma lo
// colorea: la luz de vanilla es BLANCA, asi que el agua sale azul). En nuestro camino, cuando manda
// el CAMPO, el termino de bloque de vanilla (que lleva el tinte: Color.rgb * blockTerm) se
// REEMPLAZA por own (la irradiancia del campo) SIN el tinte => el agua se queda con su sprite
// gris => GRIS. Y el mismo bug afecta a cualquier bloque con tinte (la hierba, las hojas).
//
// EL ARREGLO: la irradiancia del campo se tiñe con el color del bloque, A MEDIA FUERZA
// (mix(1, tint, 0.5)). Al 100% (el producto puro de vanilla) el agua se apagaria muchisimo (su
// tinte es 0,2/0,4/0,9) y la hierba con una antorcha quedaria verde sucio. Al 50% el agua COMBINA
// el color de nuestras luces con su azulado (que es lo que pidio el General) sin perder brillo, y
// la hierba recupera su verde. Los bloques SIN tinte (la piedra) no cambian: su tint es blanco.
        // [DELTA] (2026-11-17, noche 3) LA COMPOSICION ES UN `mix` POR COBERTURA (ver `terrain.vsh`):
        // `max` no puede oscurecer, asi que la sombra del march de oclusion era invisible. Donde la
        // cobertura vale 1 (hay un emisor que alcanza el bloque) manda `propio` CON su sombra; donde
        // vale 0 manda la luz de bloque de vanilla. La cola se suma aparte (color a la distancia,
        // acotada a 0,12 por el kernel). (⌒‿⌒)
        // [DELTA] (2026-11-17, noche 11) LA AUTORIDAD SE PARTE EN DOS, igual que en `terrain.vsh`:
        // `caja` (el alfa, binario) dice si hay emisor que alcanza; la `rampa` dice cuanto aporta. El
        // producto es el peso del `mix`; la COLA se queda con `caja` para no reabrir el anillo. (o_-)
        float caja = clamp(fld.a, 0.0, 1.0);
        vec3 cobertura = vec3(caja * orgRampaAutoridad(fld.rgb));
        vec3 bloque = mix(Color.rgb * blockTerm * tono, propio, cobertura)
                + cola * (1.0 - caja);   // la cola NO dentro de la autoridad: ver el comentario de arriba
        lightCol = Color.rgb * skyTerm + bloque;
        // [DELTA] F-SUN (2026-10-19): la parte de CIELO, suelta, para el fragment (ver terrain.vsh).
        vSkyPart = Color.rgb * skyTerm;
    } else {
        lightCol = Color.rgb * sample_lightmap2(Sampler2, Position.a).rgb;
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
