#version 450

#include "light.glsl"
#include "fog.glsl"
#include "organellium_light.glsl"
layout(binding = 1) uniform UBO {
    vec4 FogColor;
    float FogStart;
    float FogEnd;
    float AlphaCutout;
    float PbrDebug;
    float CamilleActive;
    float GameTime;
    float SunAngle;
    vec3 FogSunDir;
    // [DELTA] L2-Vulkan: luz dinamica/coloreada (interfaz fija, identica al camino GL). Los shaders
    // Vulkan NO tienen ModelViewMat en el UBO, asi que `worldPos` (relativo a la camara) es la
    // posicion de fragmento disponible => el uploader Java debe subir u_DynLight como (src - cam)
    // SIN rotar (mulDirection romperia la distancia). w = 0 => termino INERTE.
    vec4 u_DynLight;        // xyz = posicion de la fuente, w = intensidad
    vec4 u_DynLightParams;  // x = radio en bloques, yzw = color rgb de la luz
    // [DELTA] L2-Vulkan multi-fuente (2026-10-19): las K = 8 fuentes mas cercanas como DOS arrays
    // paralelos de vec4, AL FINAL y DESPUES del par. std140: cada elemento es un vec4 (16 B) =>
    // stride 16 y offset 16-alineado, que es EXACTAMENTE lo que arma `@Uniform(count = 32) float[]`
    // en el espejo Java (AlignedStruct: align 4 floats = 16 B, size 32 floats = 128 B). Las ranuras
    // no usadas van en CERO => w = 0 => INERTES (el shader las saltea por `break`) => vanilla exacto.
    vec4 u_DynLightArray[8];        // xyz = posicion de la fuente (mundo relativo a camara), w = intensidad
    vec4 u_DynLightParamsArray[8];
    vec4 u_OrgGrid;  // x = radio en bloques, yzw = color rgb de la luz
    // [DELTA] C2 (2026-10-19): ORIGEN de la caja del CAMPO DE IRRADIACIA, en BLOQUES y RELATIVO A LA
    // CAMARA (xyz) + flag de habilitado (w). AL FINAL y DESPUES de u_OrgGrid: std140 lo deja en 368 y el
    // espejo Java es `TerrainPipelineBase.FragmentUbo` (los DOS lados o ninguno).
    vec4 u_OrgField;
    // [DELTA] 2026-10-19: ESCALA DEL POM (paralaje), igual que terrain.fsh: float al FINAL del bloque.
    float u_OrgPom;
    // [DELTA] F-SUN (2026-10-19): SOMBRA DEL SOL/LUNA. Los 9 miembros van AL FINAL, en el MISMO orden
    // que el espejo Java (`TerrainPipelineBase.FragmentUbo`, los DOS o ninguno) y que en
    // `terrain.fsh`: u_OrgSunShadow 97 | FogShadowMVP0 100 | FogShadowMVP1 116 | FogShadowMVP2 132 |
    // FogCameraPos 148 | FogShadowIntensity 151 | FogShadowResolution 152 | FogShadowCameraPos 156 |
    // FogShadowSplits 160  => el bloque pasa de 388 a 652 bytes. `FogSunDir` ya esta declarado arriba.
    float u_OrgSunShadow;
    mat4 FogShadowMVP0;
    mat4 FogShadowMVP1;
    mat4 FogShadowMVP2;
    vec3 FogCameraPos;
    float FogShadowIntensity;
    float FogShadowResolution;
    vec3 FogShadowCameraPos;
    vec3 FogShadowSplits;
    // [DELTA] F0 (2026-10-19): la MISMA origen de la caja, en SECCIONES DE MUNDO (xyz) + 0 (w). AL
    // FINAL, igual que en terrain.fsh (652 -> 672 bytes). Mismo espejo Java
    // (`TerrainPipelineBase.FragmentUbo`): los DOS o ninguno.
    vec4 u_OrgFieldSec;
};

// [DELTA] L2 (2026-10-19): GRILLA DE OCUPACION + MARCH DE VOXELES => SOMBRA REAL de bloques.
//
// POR QUE HACE FALTA: es la UNICA via para la luz EN LA MANO. La antorcha que el jugador lleva esta EN
// LA CAMARA, asi que su proyeccion screen-space es DEGENERADA y un screen-space shadow no puede
// funcionar. El march sobre una grilla de ocupacion si.
//
// [DELTA] 2026-10-19: EL MARCH PASO A SER UN DDA EXACTO (Amanatides-Woo) CON PENUMBRA, y el
// comentario de antes ("POR QUE NO UN DDA EXACTO") quedo OBSOLETO. Era un MIEDO, no una medicion:
// decia que el DDA tiene casos de borde y "sombras que aparecen y desaparecen". El General lo
// reporto con capturas: "circulos cortados", "sombras radiales duras" y "proyecta una sombra hacia
// fuera muy pronunciada" (y el grisaceo). El paso FIJO de 1 bloque era la causa: las muestras caen a
// 1 bloque de distancia, la arista de la sombra caia en la REJILLA DE BLOQUES y un bloqueador podia
// sombrear un fragmento un bloque mas alla del rayo (la sombra se EXPANDE). El DDA visita
// EXACTAMENTE las celdas que el rayo atraviesa => la arista es por pixel, y con la PENUMBRA no hay
// arista dura (el borde es un gradiente) => el caso de borde deja de verse.
// El codigo esta en `organellium_shadow.glsl`, COMPARTIDO con `terrain.fsh`: los DOS shaders
// del terreno tienen que hacer EXACTAMENTE la misma sombra (la landmine de "la feature
// implementada en el camino que NO se dibuja" costo una corrida entera del General).
//
// COSTO: 1 texelFetch por celda de distancia, solo para las fuentes con k > 0. Se apaga solo: con
// u_OrgGrid.w = 0 (grilla no disponible / sombra apagada) el termino no corre.
layout(binding = 5) uniform usampler2D Sampler5;
// [DELTA] C2 (2026-10-19): EL CAMPO DE IRRADIACIA como textura. La escribe un COMPUTE (field_bake.csh) y
// el fragment solo la LEE -- el camino grafico del vendor no declara storage buffers, asi que el SSBO del
// horneado no sirve aca.
layout(binding = 6) uniform usampler2D Sampler6;
// [DELTA] F-SUN (2026-10-19): LAS 3 CASCADAS del CSM del sol/luna (profundidad en `.r`, comparada a
// mano: el sampler del vendor tiene `compareEnable(false)`).
layout(binding = 7) uniform sampler2D Sampler7;
layout(binding = 8) uniform sampler2D Sampler8;
layout(binding = 9) uniform sampler2D Sampler9;

// [DELTA] F-SUN (2026-10-19): el muestreo del CSM (compartido con `terrain.fsh`).
#include "organellium_sun.glsl"

// [DELTA] C2c (2026-10-19): el muestreo del CAMPO vive en `organellium_field.glsl` (compartido con el
// vertex). El include va DESPUES del UBO porque usa `u_OrgField` y `Sampler6`.
#include "organellium_field.glsl"

const int ORG_SLOT_WORDS = 128;

// Una palabra de 32 bits de la grilla. Un texel = un uint32 (4 bytes) => se rearma desde uvec4.
uint orgWord(int slot, int word) {
    int index = slot * ORG_SLOT_WORDS + word;
    ivec2 uv = ivec2(index % 512, index / 512);
    uvec4 t = texelFetch(Sampler5, uv, 0);
    return t.r | (t.g << 8) | (t.b << 16) | (t.a << 24);
}

// Solidez de un bloque, en el MISMO espacio que worldPos (mundo relativo a la camara).
// [DELTA] F0 (2026-10-19): el slot de la grilla es el ANILLO de la SECCION DE MUNDO. Este bloque tiene
// que quedar IDENTICO al de terrain.fsh (mismo include, misma formula): si divergen, el DDA de las
// entidades sombrea en un camino y en el otro no.
bool orgSolid(vec3 blockWorld) {
    vec3 local = floor(blockWorld) - u_OrgGrid.xyz;
    vec3 sec = floor(local / 16.0);
    if (any(lessThan(sec, vec3(0.0)))
            || any(greaterThanEqual(sec, vec3(float(ORG_BOX_X), float(ORG_BOX_Y), float(ORG_BOX_Z))))) {
        return false;                       // fuera de la caja: sin dato => NO ocluye (mejor que ocluir de mas)
    }
    ivec3 s = ivec3(sec);
    ivec3 l = ivec3(local - sec * 16.0);
    int idx = (l.y << 8) | (l.z << 4) | l.x;
    ivec3 worldSec = ivec3(u_OrgFieldSec.xyz) + s;
    int slot = orgRingSlot(worldSec);
    uint w = orgWord(slot, idx >> 5);
    return (w & (1u << (idx & 31))) != 0u;
}

// [DELTA] 2026-10-19: LA SOMBRA DE LA LUZ DINAMICA. Va en un include COMPARTIDO porque los DOS
// shaders del terreno (este y `terrain.fsh`) tienen que hacer EXACTAMENTE la misma sombra:
// si divergen, la luz se ve distinta segun el camino que se dibuja.
#include "organellium_shadow.glsl"

// [DELTA] C2 (2026-10-19): EL CAMPO DE IRRADIACIA -- el reemplazo del nivel de bloque.
//
// POR QUE UN FETCH (BUENO, OCHO) Y NO UN MARCH: el costo. El horneado (field_bake.csh) ya resolvio
// emisores, oclusion y color POR MUESTRA Y POR CAMBIO; el fragment solo lee el resultado.
//
// POR QUE TRILINEAL MANUAL Y NO EL FILTRADO DEL HARDWARE: el atlas hace que un texel del borde del tile
// tenga por vecino a OTRA zona del mundo => el filtrado del hardware SANGRA. Pero interpolar hace falta:
// con `texelFetch` a secas la luz queda en escalones de 2 bloques y se ven CORTES BRUSCOS entre dos
// fuentes de color distinto (reportado con captura). => se interpolan las 8 muestras vecinas PIDIENDOLAS
// EN ESPACIO DE MUNDO: los vecinos de una muestra son contiguos de verdad (cruzan de seccion sin
// problema) y el resultado es suave. Sigue siendo mas barato que el DDA + el loop de K fuentes.
//

layout(binding = 2) uniform sampler2D Sampler0;
layout(binding = 4) uniform sampler2D Sampler4;


layout(location = 0) in float vertexDistance;
layout(location = 1) in vec4 vertexColor;
layout(location = 2) in vec2 texCoord0;
layout(location = 3) in vec3 worldPos;
layout(location = 4) flat in vec4 tileAM;
layout(location = 5) flat in float fadeAlpha;
// [DELTA] F-SUN (2026-10-19): la parte de CIELO de la luz. OJO: aqui va en el location 6 (el 5 es
// `fadeAlpha`) => tiene que coincidir con el `out` del vertex (terrain_fade.vsh).
layout(location = 6) in vec3 vSkyPart;

layout(location = 0) out vec4 fragColor;
layout(location = 1) out vec4 outNormal;

const float POM_DEPTH = 0.14;
const float POM_MAX_OFFSET = 0.6;
const float SHADOW_DEPTH = 0.6;

float bayer4x4(vec2 st) {
    int x = int(mod(st.x, 4.0));
    int y = int(mod(st.y, 4.0));
    int index = y * 4 + x;
    float values[16] = float[16](
        0.0, 8.0, 2.0, 10.0,
        12.0, 4.0, 14.0, 6.0,
        3.0, 11.0, 1.0, 9.0,
        15.0, 7.0, 13.0, 5.0
    );
    return values[index] / 16.0;
}

vec2 tileWrap(vec2 inTile) {
    return fract(inTile) * tileAM.zw + tileAM.xy;
}

vec3 slopeNormal(vec2 inTile, float traceZ, vec3 viewDir, vec2 dcdx, vec2 dcdy) {
    vec2 atlasSize = vec2(textureSize(Sampler4, 0));
    vec2 atlasPixelSize = 1.0 / atlasSize;
    float atlasAspect = atlasSize.x / atlasSize.y;
    vec2 atlasCoord = tileWrap(inTile);
    vec2 tilePixelSize = 1.0 / (atlasSize * tileAM.zw);
    vec2 texSnapped = floor(atlasCoord * atlasSize) * atlasPixelSize;
    vec2 texOffset = atlasCoord - (texSnapped + 0.5 * atlasPixelSize);
    vec2 stepSign = sign(texOffset);
    vec2 viewSign = sign(viewDir.xy);
    bool dir = abs(texOffset.x * atlasAspect) < abs(texOffset.y);
    vec2 texX, texY;
    if (dir) {
        texX = inTile - vec2(tilePixelSize.x * viewSign.x, 0.0);
        texY = inTile + vec2(0.0, stepSign.y * tilePixelSize.y);
    } else {
        texX = inTile + vec2(tilePixelSize.x * stepSign.x, 0.0);
        texY = inTile - vec2(0.0, viewSign.y * tilePixelSize.y);
    }
    float heightX = textureGrad(Sampler4, tileWrap(texX), dcdx, dcdy).a;
    float heightY = textureGrad(Sampler4, tileWrap(texY), dcdx, dcdy).a;
    if (dir) {
        if (!(traceZ > heightY && viewSign.y != stepSign.y)) {
            if (traceZ > heightX) return vec3(-viewSign.x, 0.0, 0.0);
            if (abs(viewDir.y) > abs(viewDir.x)) return vec3(0.0, -viewSign.y, 0.0);
            return vec3(-viewSign.x, 0.0, 0.0);
        }
        return vec3(0.0, -viewSign.y, 0.0);
    }
    if (!(traceZ > heightX && viewSign.x != stepSign.x)) {
        if (traceZ > heightY) return vec3(0.0, -viewSign.y, 0.0);
        if (abs(viewDir.y) > abs(viewDir.x)) return vec3(0.0, -viewSign.y, 0.0);
        return vec3(-viewSign.x, 0.0, 0.0);
    }
    return vec3(-viewSign.x, 0.0, 0.0);
}

void main() {
    float fadeNoise = bayer4x4(gl_FragCoord.xy) + 0.001;
    if (fadeAlpha <= fadeNoise) {
        discard;
    }

    // [DELTA] C2-fix (2026-10-19): MODO DEBUG del campo -- ver el comentario largo en terrain.fsh.
    if (u_OrgField.w > 1.5) {
        // [DELTA] 2026-10-19 (noche): el valor del campo YA VINO DEL VERTEX (el camino que
        // aplica la luz) => se pinta tal cual. Antes el fragment volvia a leer el campo por su
        // cuenta y instrumentaba otro camino. Ver el comentario largo en terrain.fsh.
        if (texture(Sampler0, texCoord0).a < AlphaCutout) {
            discard;
        }
        fragColor = vec4(vertexColor.rgb, 1.0);
        return;
    }

    if (CamilleActive < 0.5) {
        vec4 texelColor = texture(Sampler0, texCoord0);
        vec4 vanillaColor = texelColor * vertexColor;
        if (vanillaColor.a < AlphaCutout) {
            discard;
        }
        // [DELTA PlaneEdgeAA 2026-10-14] identidad de PLANO para la mascara de AA
        // (docs/architecture/aa-plane-edge.md): mismo contrato que terrain.fsh. Sin esto
        // los chunks en fade dejarian el 2o attachment INDEFINIDO (basura => bordes
        // falsos en toda la zona de fade).
        vec3 planeN = cross(dFdx(worldPos), dFdy(worldPos));
        float planeL = length(planeN);
        planeN = planeL > 1.0e-20 ? planeN / planeL : vec3(0.0);
        outNormal = vec4(planeN, dot(worldPos, planeN));
    // [DELTA] F-SUN (2026-10-19): LA SOMBRA DEL SOL/LUNA, SOLO SOBRE EL TERMINO DE CIELO (el termino
    // de bloque son las antorchas y la luz por pixel de las entidades es otra autoridad). Va ANTES del
    // termino de luz dinamica: la luz de una entidad no se ve afectada por la sombra del sol.
    if (u_OrgSunShadow > 0.5 && max(vSkyPart.r, max(vSkyPart.g, vSkyPart.b)) > 0.002) {
        float sunVis = orgSunVisibility(worldPos, planeN);
        vec3 skyPart = min(vSkyPart, vertexColor.rgb);
        vanillaColor.rgb = texelColor.rgb * (max(vertexColor.rgb - skyPart, vec3(0.0)) + skyPart * sunVis);
    }
        // [DELTA] L2-Vulkan multi-fuente: ACUMULA las K fuentes mas cercanas (antes: UNA sola => el
        // emisor SALTABA de una a otra con 2+ luces). Las ranuras no usadas tienen w = 0 => `break`
        // => INERTE (vanilla exacto). El falloff sigue siendo cuadratico (`att *= att`): subir el
        // radio NO agrega trabajo por fragmento.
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
                float d = length(worldPos - src.xyz);
                float att = max(0.0, 1.0 - d / prm.x);
                att *= att;
                att *= att;   // 4a potencia: concentra el aporte CERCA de la fuente. Con solo 2a
                                // el aporte seguia siendo 0.25 a 16 bloques => "iluminaba toda la
                                // pantalla" al acercarse (reportado). El radio es el ALCANCE; esto
                                // es la CONCENTRACION.
                float k = att * src.w;
                // [DELTA] 2026-10-19: SOMBRA REAL CON PENUMBRA. Antes era BINARIA ("ocluido => k = 0"):
                // el borde de la sombra era un escalon (el "grisaceo feo" y los "radios duros"
                // reportados) y la arista caia en la rejilla de bloques (los "circulos cortados").
                // Ahora el DDA es EXACTO (la arista es por pixel) y la visibilidad es un GRADIENTE
                // (smoothstep de la distancia al bloqueador). Ver `organellium_shadow.glsl`.
                if (k > 0.0 && u_OrgGrid.w > 0.5) {
                    k *= orgShadowVisibility(worldPos, src.xyz);
                }
                kSum += k;
                // AUTORIDAD DEL COLOR: manda la fuente DOMINANTE (k maximo), NO un promedio.
                // El promedio variaba con la posicion => la luz se veia FLUCTUAR al acercarse.
                if (k > bestK) { bestK = k; bestColor = prm.yzw; }
                // el bloque EMISOR se afecta un 25% menos (se distingue y no se satura).
                if (distance(floor(worldPos), floor(src.xyz)) < 0.5) {
                    emitterHit = true;
                }
            }
            if (kSum > 0.0) {
                vec3 lightColor = bestColor;
                vanillaColor.rgb = organellium_apply_light(vanillaColor.rgb, lightColor, min(kSum, 1.0), emitterHit);
            }
        }
        // [DELTA] C2-fix (2026-10-19): EL CAMPO ENTRA COMO LUZ, CON PRESUPUESTO.
        //
        // POR QUE SUMAR Y NO MULTIPLICAR: en una CUEVA el termino de cielo es 0 => multiplicar daria CERO
        // aporte del campo justo donde mas se necesita. Sumado, el campo ilumina la cueva y en el exterior
        // se suma a la luz del sol.
        //
        // POR QUE CON PRESUPUESTO (`min(propia, 1 - vertexColor)`) Y NO A SECAS: la irradiancia SUMA, pero
        // un pixel no puede pasar de blanco. Sumar a secas LAVABA el terreno cerca de un emisor de dia
        // (donde el sol ya llena el pixel) -- y esa es la mitad del reporte del General ("no se mezcla con
        // la luz ambiental del sol o la noche"). Con el presupuesto la luz propia LLENA lo que la ambiente
        // dejo libre: de noche aporta entera, de dia no aporta (el sol ya esta ahi) y al atardecer entra de
        // a poco. Y MEZCLA COLOR por construccion: son dos terminos RGB que se suman.
        //
        // POR QUE MULTIPLICA AL COLOR CRUDO DE LA TEXTURA y no a `vanillaColor`: el tinte de bioma y el AO
        // viven DENTRO de `vertexColor` mezclados con la luz => no se pueden separar (mejora declarada: C6).
        // [DELTA] C2c (2026-10-19): EL CAMPO YA NO SE APLICA ACA (entra por el VERTICE; ver
        // terrain.vsh): el valor del campo se interpola en la cara y no se recorta con el AO por vertice.

        fragColor = linear_fog(vanillaColor, vertexDistance, FogStart, FogEnd, FogColor);
        return;
    }

    vec3 dp1 = dFdx(worldPos);
    vec3 dp2 = dFdy(worldPos);
    vec3 geoN = normalize(cross(dp1, dp2));
    if (dot(geoN, worldPos) > 0.0) {
        geoN = -geoN;
    }
    vec2 duv1 = dFdx(texCoord0);
    vec2 duv2 = dFdy(texCoord0);
    vec3 dp2perp = cross(dp2, geoN);
    vec3 dp1perp = cross(geoN, dp1);
    vec3 T = dp2perp * duv1.x + dp1perp * duv2.x;
    vec3 B = dp2perp * duv1.y + dp1perp * duv2.y;
    vec3 Tn = T * inversesqrt(dot(T, T) + 1e-30);
    vec3 Bn = B * inversesqrt(dot(B, B) + 1e-30);

    vec3 eyeDir = normalize(-worldPos);
    vec3 tV = vec3(dot(eyeDir, Tn), dot(eyeDir, Bn), dot(eyeDir, geoN));

    vec2 uv = texCoord0;
    float pomDepth = 0.0;
    float traceZ = 1.0;
    bool axisAligned = max(max(abs(geoN.x), abs(geoN.y)), abs(geoN.z)) > 0.95;
    float pomActive = axisAligned ? (1.0 - smoothstep(24.0, 44.0, vertexDistance)) * u_OrgPom : 0.0;
    float heightStart = texture(Sampler4, texCoord0).a;
    float pomStrength = pomActive * (1.0 - pow(heightStart, 32.0));

    if (pomStrength > 0.01) {
        float tvz = max(tV.z, 0.2);
        vec2 P = -(tV.xy / tvz) * POM_DEPTH * pomStrength;
        float pl = length(P);
        if (pl > POM_MAX_OFFSET) { P *= POM_MAX_OFFSET / pl; }
        const int LAYERS = 48;
        float layerDepth = 1.0 / float(LAYERS);
        vec2 deltaUV = P * layerDepth;

        float rayHeight = 1.0;
        vec2 curTile = (texCoord0 - tileAM.xy) / max(tileAM.zw, vec2(1e-6));
        float surfH = textureGrad(Sampler4, tileWrap(curTile), duv1, duv2).a;
        for (int i = 0; i < LAYERS; i++) {
            if (surfH >= rayHeight) break;
            rayHeight -= layerDepth;
            curTile -= deltaUV;
            surfH = textureGrad(Sampler4, tileWrap(curTile), duv1, duv2).a;
        }
        uv = tileWrap(curTile);
        vec2 atlasTexel = 1.0 / vec2(textureSize(Sampler0, 0));
        uv = clamp(uv, tileAM.xy + atlasTexel, tileAM.xy + tileAM.zw - atlasTexel);
        pomDepth = clamp(1.0 - rayHeight, 0.0, 1.0);
        traceZ = rayHeight;
    }

    vec4 texel = textureLod(Sampler0, uv, 0.0);
    vec4 color = texel * vertexColor;
    if (color.a < AlphaCutout) {
        discard;
    }
    // [DELTA] C2c (2026-10-19): EL CAMPO NO SE APLICA ACA: entra por el VERTICE (ver terrain.vsh). El
    // termino de luz propia ya viene dentro de `vertexColor`, con el presupuesto y el fallback de
    // vanilla resueltos alla.

    vec4 nSample = textureLod(Sampler4, uv, 0.0);
    vec2 nxy = nSample.rg * 2.0 - 1.0;
    nxy = -nxy;
    float nz = sqrt(max(1.0 - dot(nxy, nxy), 0.0));
    vec3 tN = vec3(nxy, nz);

    if (pomDepth > 0.001 && nSample.a - traceZ > 0.04) {
        vec2 inTile = (uv - tileAM.xy) / max(tileAM.zw, vec2(1e-6));
        vec3 sn = slopeNormal(inTile, traceZ, tV, duv1, duv2);
        sn.xy = -sn.xy;
        tN = normalize(mix(tN, sn, 0.65 * pomActive));
    }
    vec3 worldN = normalize(Tn * tN.x + Bn * tN.y + geoN * tN.z);
    outNormal = vec4(worldN, 1.0);
    // [DELTA] F-SUN (2026-10-19): la sombra del sol/luna en el camino CAMILLE (ver terrain.fsh: la
    // feature va en los DOS caminos). Misma regla: SOLO el termino de CIELO.
    if (u_OrgSunShadow > 0.5 && max(vSkyPart.r, max(vSkyPart.g, vSkyPart.b)) > 0.002) {
        float sunVis = orgSunVisibility(worldPos, worldN);
        vec3 skyPart = min(vSkyPart, vertexColor.rgb);
        color.rgb = texel.rgb * (max(vertexColor.rgb - skyPart, vec3(0.0)) + skyPart * sunVis);
    }

    if (PbrDebug > 0.5) {
        fragColor = vec4(worldN * 0.5 + 0.5, 1.0);
        return;
    }

    vec3 sunDir = normalize((FogSunDir.y >= 0.0 ? FogSunDir : -FogSunDir) + vec3(1e-4));
    float relief = dot(worldN, sunDir) - dot(geoN, sunDir);
    color.rgb *= clamp(1.0 + relief * 1.0, 0.6, 1.35);
    color.rgb *= mix(1.0, nSample.b, 0.35);

    if (pomActive > 0.01 && heightStart < 0.999) {
        vec3 lt = vec3(dot(sunDir, Tn), dot(sunDir, Bn), dot(sunDir, geoN));
        if (lt.z > 0.05) {
            float psh = 1.0;
            vec2 inTileS = (uv - tileAM.xy) / max(tileAM.zw, vec2(1e-6));
            for (int i = 0; i < 6 && psh > 0.05; i++) {
                float sc = 0.03 * (float(i) + 0.5);
                float rayH = nSample.a + lt.z * sc;
                float offH = textureLod(Sampler4, tileWrap(inTileS + lt.xy * SHADOW_DEPTH * sc), 0.0).a;
                psh *= clamp(1.0 - (offH - rayH) * 3.0, 0.0, 1.0);
            }
            color.rgb *= mix(0.4, 1.0, psh) * pomActive + (1.0 - pomActive);
        }
    }

    // [DELTA] L2-Vulkan multi-fuente: ACUMULA las K fuentes mas cercanas (antes: UNA sola => el
    // emisor SALTABA de una a otra con 2+ luces). w = 0 en una ranura => `break` => INERTE.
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
            float d = length(worldPos - src.xyz);
            float att = max(0.0, 1.0 - d / prm.x);
            att *= att;
            att *= att;   // 4a potencia: concentra el aporte CERCA de la fuente. Con solo 2a
                            // el aporte seguia siendo 0.25 a 16 bloques => "iluminaba toda la
                            // pantalla" al acercarse (reportado). El radio es el ALCANCE; esto
                            // es la CONCENTRACION.
            float k = att * src.w;
                // [DELTA] 2026-10-19: SOMBRA REAL CON PENUMBRA. Antes era BINARIA ("ocluido => k = 0"):
                // el borde de la sombra era un escalon (el "grisaceo feo" y los "radios duros"
                // reportados) y la arista caia en la rejilla de bloques (los "circulos cortados").
                // Ahora el DDA es EXACTO (la arista es por pixel) y la visibilidad es un GRADIENTE
                // (smoothstep de la distancia al bloqueador). Ver `organellium_shadow.glsl`.
                if (k > 0.0 && u_OrgGrid.w > 0.5) {
                    k *= orgShadowVisibility(worldPos, src.xyz);
                }
            kSum += k;
            // AUTORIDAD DEL COLOR: manda la fuente DOMINANTE (k maximo), NO un promedio.
            // El promedio variaba con la posicion => la luz se veia FLUCTUAR al acercarse.
            if (k > bestK) { bestK = k; bestColor = prm.yzw; }
            // el bloque EMISOR se afecta un 25% menos (se distingue y no se satura).
            if (distance(floor(worldPos), floor(src.xyz)) < 0.5) {
                emitterHit = true;
            }
        }
        if (kSum > 0.0) {
            vec3 lightColor = bestColor;
            color.rgb = organellium_apply_light(color.rgb, lightColor, min(kSum, 1.0), emitterHit);
        }
    }

    fragColor = linear_fog(color, vertexDistance, FogStart, FogEnd, FogColor);
}
