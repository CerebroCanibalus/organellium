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
    // [DELTA] D0 (2026-11-24): LAS CUATRO PERILLAS DE OSCURIDAD, como `float` AL FINAL del bloque
    // (std140 las apila en 128, 132, 136 y 140 => el bloque pasa de 128 a 144 bytes). Ver
    // `Oscuridad.java` y `TerrainPipelineBase.VertexUbo`: los TRES lugares o ninguno. (o_-)
    float u_OrgNoche;      // escala de la luz de cielo nocturna (0..1.5)
    float u_OrgCuevas;     // fondo del ambiente donde no hay fuente (0..1)
    float u_OrgGamma;      // curva del extremo oscuro (0.7..1.6)
    float u_OrgOscuridad;  // 0 = identidad (ni se entra), 1 = aplicar
    // [DELTA] LUMINA (2026-11-30): CUANTOS TAPS LEE EL VERTICE (x = 8/4/1; yzw libres). Ver
    // terrain.vsh: AL FINAL del bloque como `vec4` (144) y mismo espejo Java
    // `TerrainPipelineBase.VertexUbo`. Los CUATRO shaders del terreno o ninguno, o la luz cambiaria
    // segun el camino que se dibuja. (o_-)
    vec4 u_OrgTaps;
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
// [DELTA] LUMINA PERF (2026-12-21): EL ATLAS DE ESQUINAS (el promedio 2x2x2 del composito ya
// precalculado en 1 texel por esquina de bloque). Se lee SOLO por `orgCampoTerreno` y SOLO si el
// tira `z` de `u_OrgTaps` vale 1 (atlas fresco); si no, camino de siempre. (o_-)
layout (binding = 12) uniform usampler2D Sampler12;

// [DELTA] LUMINA (2026-11-30): los taps del vertice. Ver terrain.vsh: los CUATRO shaders del terreno o
// ninguno (el fragment no lo activa porque su UBO de binding 1 no declara `u_OrgTaps`).
#define ORG_ESQUINAS
#define ORG_TAPS_VERTICE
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
// [DELTA] FASE A TAMIZ (2026-12-24): repeticion (U,V) de los quads greedy (ver terrain.vsh). (o_-)
layout (location = 7) flat out vec2 vTileRepeat;
// [DELTA] LUMINA 2.0 (2026-11-19, T7): la cola lejana como vector de irradiancia + su color (ver
// terrain.vsh). El 7 y el 8 estan libres aqui (el 5 es `fadeAlpha`).

#ifdef ORG_TERRAIN16
#include "vertice16.glsl"
#else
layout (location = 0) in ivec4 Position;
layout (location = 1) in vec4 Color;
layout (location = 2) in uvec2 UV0;
layout (location = 3) in ivec2 UV2;
#endif

const float UV_INV = 1.0 / 32768.0;
const vec3 POSITION_INV = vec3(1.0 / 2048.0);

void main() {

#ifdef ORG_TERRAIN16
    ivec4 Position;
    vec4 Color;
    uvec2 UV0;
    ivec2 UV2;
    org16Decodificar(V16, Position, Color, UV0, UV2);
#endif
    // [DELTA] TAMIZ T3 (2026-12-21): EL VERTEX BUFFER ES UNO SOLO. `baseInstance` ya no es la
    // posicion dentro del area sino el INDICE DE SECCION ABSOLUTO modulo 256 (8 bits/eje = 4096
    // bloques); la seccion relativa a la camara se reconstruye con modulo 4096 a partir de
    // ChunkOffset (camara modulo 4096: un push para todo el pase). El +4 es el POS_OFFSET del
    // formato comprimido (el vertex guarda `pos - 4`). Misma cuenta que el kernel de tabla. (o_-)
    const vec3 baseOffset = bitfieldExtract(ivec3(gl_InstanceIndex) >> ivec3(0, 16, 8), 0, 8);
    vec3 relSec = mod(baseOffset * 16.0 - ChunkOffset + 2048.0, 4096.0) - 2048.0;
    vec4 pos = vec4(fma(Position.xyz, POSITION_INV, relSec + 4.0), 1.0);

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
        // [DELTA] LUMINA PERF (2026-12-21): 1 texel del atlas de ESQUINAS cuando esta fresco (el
        // camino de 8 taps queda como respaldo, identico a ayer). (o_-)
        vec4 fld = orgCampoTerreno(preWavePos);
        // El termino de BLOQUE de vanilla (ver `terrain.vsh`: alli esta el porque de cada pieza y de
        // las unidades). [DELTA] R2 (2026-11-24): **LA LUZ DE BLOQUE TIENE UN DUENO.** `fld.a` es la
        // cobertura del horneado por el `fade` del borde; desde el 2026-12-01 el traspaso es una BANDA
        // de 3 bloques (`orgPesoDueno`): con nivel 3 o mas manda LUMINA (sin sumar nada de vanilla
        // encima) y con cobertura 0 manda VANILLA con su termino de bloque EXACTO. Se van
        // `autoridad`, `fade` como segunda mezcla, `compuesto` y el `tono` de la pata de vanilla: eran
        // dos leyes que habia que hacer coincidir en cada borde. (o_-)
        vec3 full = sample_lightmap2(Sampler2, Position.a).rgb;
        vec3 blockTerm = max(vec3(0.0), full - skyTerm);
        // [DELTA] R0 (2026-11-24): el instrumento del reemplazo (`u_OrgField.w = 0.5`) tambien aqui:
        // son DOS shaders de terreno y un flag que solo llega a uno miente en la mitad de la
        // pantalla (el borde/LOD). Ver `terrain.vsh`. (o_-)
        if (u_OrgField.w > 0.25 && u_OrgField.w < 0.75) {
            blockTerm = vec3(0.0);
        }
        vec3 cielo = Color.rgb * skyTerm;
        // [DELTA] LUMINA (2026-12-01): la BANDA del dueno, igual que en `terrain.vsh` (alli esta el
        // porque y la medida). Un cambio que llega a uno solo de los dos miente en la mitad de la
        // pantalla: este shader pinta el borde/LOD. (o_-)
        vec3 suyo = Color.rgb * blockTerm;
        vec3 aporte = suyo;
        if (fld.a > 0.0) {
            vec3 propio = orgPropio(fld.rgb) * orgEntityShadow(preWavePos);
            aporte = mix(suyo, propio * mix(vec3(1.0), Color.rgb, 0.5), orgPesoDueno(fld.a));
        }
        vec3 total = cielo + aporte;
        // [DELTA] D0 (2026-11-24) LOS NIVELES DE OSCURIDAD (la ley esta en `Oscuridad.java`).
        //
        // QUE HACE: re-parametriza LA LEY QUE YA MANDA; no suma otra luz. Tres perillas:
        //   noche  -> la parte de CIELO se multiplica por `noche` donde NO hay sol;
        //   cuevas -> el fondo del ambiente (donde ningun emisor llega) se lleva a `cuevas`;
        //   gamma  -> curva del extremo OSCURO, con el extremo brillante INTACTO.
        // LAS TRES SE APAGAN CON EL SOL, no solo `noche` (ver `terrain.vsh`: con la aritmetica vieja y
        // `extrema`, a mediodia el anillo de un charco perdia 20,4/255 y `gamma` curvaba los medios
        // tonos del cielo 14,6/255). La compuerta es UNA y va en los DOS shaders: `dia = max(fuente, sol)`.
        // EL DETECTOR DE SOL ES LA PROPIA LUZ DE CIELO (`skyTerm` crudo): con el sol arriba vale ~1
        // => factor 1,0 EXACTO y el dia no se toca ni con `extrema`. OJO: se usa `skyTerm` y NO
        // `cielo`, porque `cielo` ya lleva el color del vertice (AO y tinte) y con AO alto un dia
        // soleado se leeria como noche.
        // CON `u_OrgOscuridad = 0` (preset `vanilla`) este bloque NO se ejecuta: identidad bit a bit,
        // que es la puerta "vanilla => identico al lightCol de hoy".
        // El exponente NO se aplica al vector: se calcula sobre la LUMA y se escala el vector por el
        // cociente, asi el MATIZ no se mueve (landmine 142: un termino que se suma sobre luz
        // saturada desatura por tono; y una potencia POR CANAL cambia la cromaticidad). (o_-)
        if (u_OrgOscuridad > 0.5) {
            float sol = smoothstep(0.55, 0.95, dot(skyTerm, ORG_LUM));
            float fuente = smoothstep(0.0, 0.35, dot(aporte, ORG_LUM));
            float dia = max(fuente, sol);
            vec3 tOsc = cielo * mix(u_OrgNoche, 1.0, sol)
                    + aporte * mix(u_OrgCuevas, 1.0, dia);
            float lum = dot(tOsc, ORG_LUM);
            float lumOsc = mix(pow(max(lum, 0.0), u_OrgGamma), lum,
                               max(smoothstep(0.35, 1.0, lum), sol));
            total = (lum > 1.0e-5) ? tOsc * (lumOsc / lum) : tOsc;
        }
        // [DELTA] LUMINA 2.0 P1-fix (2026-11-18): el recorte de vanilla, aqui y no en el framebuffer
        // (ver `terrain.vsh`: medido 1,44x en la escena de 49 antorchas). (o_-)
        lightCol = min(total, vec3(1.0));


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
    // [DELTA] FASE A TAMIZ (2026-12-24): repeticion del quad greedy (ver terrain.vsh). (o_-)
    vTileRepeat = ((packed & 0x02000000u) != 0u)
            ? vec2(float((packed >> 26u) & 7u) + 1.0, float((packed >> 29u) & 7u) + 1.0)
            : vec2(1.0);
    vec2 midCoord = vec2(float(packed & 0xFFFu), float((packed >> 12u) & 0xFFFu)) / 4095.0;
    vec2 texMinMid = texCoord0 - midCoord;
    tileAM.zw = abs(texMinMid) * 2.0;
    tileAM.xy = min(texCoord0, midCoord - texMinMid);
}
