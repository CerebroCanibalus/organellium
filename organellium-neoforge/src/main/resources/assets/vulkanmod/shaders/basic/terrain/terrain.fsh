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
    // [DELTA] 2026-10-19: ESCALA DEL POM (paralaje). Un float DESPUES del ultimo vec4: std140 lo deja
    // en 384 (el bloque pasa de 384 a 400) y el espejo Java es `TerrainPipelineBase.FragmentUbo`.
    // 0 = apagado (el ray-march ni corre), 1 = historico (POM_DEPTH 0.14). Kill-switch:
    // -Dorganellium.render.pom=0..2. (⌒‿⌒)
    float u_OrgPom;
    // [DELTA] F-SUN (2026-10-19): SOMBRA DEL SOL/LUNA. Los 9 miembros van AL FINAL, en el MISMO orden
    // que el espejo Java (`TerrainPipelineBase.FragmentUbo`, los DOS o ninguno): despues de
    // `u_OrgPom` (96) cae `u_OrgSunShadow` (97) y a partir de ahi los mat4 exigen alineacion de 16 B:
    //   u_OrgSunShadow 97 | FogShadowMVP0 100 | FogShadowMVP1 116 | FogShadowMVP2 132
    //   FogCameraPos 148 | FogShadowIntensity 151 | FogShadowResolution 152
    //   FogShadowCameraPos 156 | FogShadowSplits 160  => el bloque pasa de 388 a 652 bytes.
    // OJO: `FogSunDir` YA esta declarado arriba (offset 48) => NO duplicarlo (dos miembros con el mismo
    // nombre en un bloque = error de compilacion).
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
    // FINAL, despues de los 9 miembros de F-SUN (el bloque pasa de 652 a 672 bytes; el vec4 cae en la
    // ranura 164). Mismo espejo Java (`TerrainPipelineBase.FragmentUbo`): los DOS o ninguno.
    // POR QUE: `orgSolid` (el DDA de las entidades) lee la grilla de ocupacion, que con el ANILLO esta
    // indexada por la SECCION DE MUNDO => hay que saber que seccion del mundo es cada bloque.
    vec4 u_OrgFieldSec;
};

// [DELTA] P2 (2026-10-20): LA GRILLA DE OCUPACION SIGUE DECLARADA, PERO EL DDA POR PIXEL MUERE.
//
// ANTES: `Sampler5` (la grilla) + `orgSolid` alimentaban el DDA por pixel (el archivo
// `organellium_shadow.glsl`), que hacia la sombra de la luz DINAMICA (la antorcha en la mano) por
// pixel, con penumbra. Ese camino entero desaparece: la luz dinamica ahora entra al MISMO volumen
// que la del mundo (el splat `basic/field_splat/field_splat.csh`), con la MISMA sombra (la del
// horneado, a 2 bloques) => se ve igual que el resto del mundo y el fragment se abarata.
//
// POR QUE SE DEJA LA DECLARACION: `Sampler5` es un binding del pipeline del terreno (el vendor lo
// declara en `TerrainPipelineBase`): si el shader no lo declara, el descriptor set y el layout del
// shader no coinciden. La GRILLA se sigue usando, ademas, por el pipeline de COMPUTE (el horneado y
// el splat la leen del SSBO) y por la sonda. `orgSolid` queda sin usar (GLSL lo permite).
layout(binding = 5) uniform usampler2D Sampler5;
// [DELTA] C2 (2026-10-19): EL CAMPO DE IRRADIACIA como textura. La escribe un COMPUTE (field_bake.csh) y
// el fragment solo la LEE -- el camino grafico del vendor no declara storage buffers, asi que el SSBO del
// horneado no sirve aca.
// [DELTA] P2 (2026-10-20): lo que se lee es el COMPOSITO (el campo horneado + la luz dinamica); el
// codigo de muestreo es el MISMO (no cambio ni una linea del `organellium_field.glsl`).
layout(binding = 6) uniform usampler2D Sampler6;
// [DELTA] F-SUN (2026-10-19): LAS 3 CASCADAS del CSM del sol/luna. El vendor las tiene
// (`ShadowMap.getCascadeDepthImage(i)`) y son imagenes de PROFUNDIDAD por frame. No son `usampler2D`
// (aqui se lee la PROFUNDIDAD en `.r` y se compara a mano, como en el `radiance_light.fsh` del vendor:
// el sampler del vendor tiene `compareEnable(false)`).
layout(binding = 7) uniform sampler2D Sampler7;
layout(binding = 8) uniform sampler2D Sampler8;
layout(binding = 9) uniform sampler2D Sampler9;

// [DELTA] F-SUN (2026-10-19): el muestreo del CSM (compartido con `terrain_fade.fsh`). Va DESPUES del
// UBO y de los samplers porque los usa.
#include "organellium_sun.glsl"

// [DELTA] C2c (2026-10-19): el muestreo del CAMPO vive en `organellium_field.glsl` (compartido con
// el vertex: el campo se aplica POR VERTICE y aqui solo queda el modo debug). El include va DESPUES
// del UBO porque usa `u_OrgField` y `Sampler6`.
#include "organellium_field.glsl"

const int ORG_SLOT_WORDS = 256;   // [DELTA] (2026-11-14) 2 bits por voxel

// Una palabra de 32 bits de la grilla. Un texel = un uint32 (4 bytes) => se rearma desde uvec4.
uint orgWord(int slot, int word) {
    int index = slot * ORG_SLOT_WORDS + word;
    ivec2 uv = ivec2(index % 512, index / 512);
    uvec4 t = texelFetch(Sampler5, uv, 0);
    return t.r | (t.g << 8) | (t.b << 16) | (t.a << 24);
}

// Solidez de un bloque, en el MISMO espacio que worldPos (mundo relativo a la camara).
// [DELTA] F0 (2026-10-19): el slot de la grilla es el ANILLO de la SECCION DE MUNDO (no la posicion
// dentro de la caja). La seccion de mundo = la origen de la caja en secciones (`u_OrgFieldSec`, exacta)
// + la seccion dentro de la caja. `orgRingSlot` vive en `organellium_field.glsl` (el include de
// arriba) y es el MISMO que usa el compute y que `VoxelOccupancyBuffer.ringSlot` en Java.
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
    // [DELTA] (2026-11-14) 2 BITS POR VOXEL: word = idx >> 4, shift = (idx & 15) * 2.
    uint w = orgWord(slot, idx >> 4);
    return ((w >> uint((idx & 15) * 2)) & 3u) >= 3u;
}

// [DELTA] 2026-10-19: LA SOMBRA DE LA LUZ DINAMICA. Va en un include COMPARTIDO porque los DOS
// shaders del terreno (este y `terrain_fade.fsh`) tienen que hacer EXACTAMENTE la misma sombra:
// si divergen, la luz se ve distinta segun el camino que se dibuja.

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
// [DELTA] C2c (2026-10-19): `fieldSample` y `orgFieldMask` viven AHORA en `organellium_field.glsl`,
// porque el campo se muestrea en el VERTICE (smooth lighting de vanilla) y el fragment solo lo usa en
// el modo debug. Ver el include: ahi esta el codigo y el por que del fade del borde.

layout(binding = 2) uniform sampler2D Sampler0;
layout(binding = 4) uniform sampler2D Sampler4;


layout(location = 0) in float vertexDistance;
layout(location = 1) in vec4 vertexColor;
layout(location = 2) in vec2 texCoord0;
layout(location = 3) in vec3 worldPos;
layout(location = 4) flat in vec4 tileAM;
// [DELTA] F-SUN (2026-10-19): la parte de CIELO de la luz (la calcula el vertex). Es la unica parte
// que la sombra del sol puede apagar => el termino de bloque (antorchas) no se toca.
layout(location = 5) in vec3 vSkyPart;
// [DELTA] FASE A TAMIZ (2026-12-24): repeticion de los quads greedy de seccion (1,1 = normal). (o_-)
layout(location = 6) flat in vec2 vTileRepeat;
// [DELTA] LUMINA 2.0 (2026-11-19, T7): la cola lejana como VECTOR DE IRRADIANCIA (direccion x
// magnitud) y su color. `flat` porque la celda mide 16 bloques (ver terrain.vsh).

layout(location = 0) out vec4 fragColor;
layout(location = 1) out vec4 outNormal;

const float POM_DEPTH = 0.14;
const float POM_MAX_OFFSET = 0.6;
const float SHADOW_DEPTH = 0.6;

vec2 tileWrap(vec2 inTile) {
    return fract(inTile) * tileAM.zw + tileAM.xy;
}

// [DELTA] FASE A TAMIZ (2026-12-24): UV de un quad greedy. `texCoord0` sigue siendo la esquina
// de UN tile (asi `tileAM` se deriva igual que siempre) y la repeticion viene en `vTileRepeat`:
// el eje que repite envuelve su coordenada dentro del rect del sprite. Con rep (1,1) devuelve
// `uv` tal cual (cero cambio para los quads normales). (o_-)
vec2 orgUvGreedy(vec2 uv) {
    if (vTileRepeat.x + vTileRepeat.y <= 2.5) {
        return uv;
    }
    vec2 inTile = (uv - tileAM.xy) / max(tileAM.zw, vec2(1e-6));
    vec2 t = inTile * vTileRepeat;
    vec2 w = mix(inTile, t - floor(t), step(1.5, vTileRepeat));
    // sin clamp extra: en el borde del sprite el uv es EXACTAMENTE el del quad original. (o_-)
    return tileAM.xy + w * tileAM.zw;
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
    // [DELTA] C2-fix (2026-10-19): MODO DEBUG del campo (u_OrgField.w = 2, lo pone
    // `-Dorganellium.light.field.debug=true`). Pinta la luz del campo CRUDA: separa "el campo NO LLEGA
    // al shader" de "llega y la composicion lo tapa". Los dos se ven IDENTICO (pantalla negra) y mandan
    // a buscar el bug al lugar equivocado -- costo 1 corrida aprenderlo.
    // [DELTA] R0 (2026-11-24) **LOS INSTRUMENTOS DE `w` EN (0.2, 0.3) SE PINTAN CRUDOS.**
    //
    // POR QUE: el vertex los calcula (slot, rel, tres terminos...) pero el fragment los MULTIPLICA
    // por el albedo y el tinte, asi que el numero que se lee en la foto no es el que se midio. Con
    // esto se lee el valor tal cual (y se descarta el cutout, como el modo debug de siempre). (x_x)
    vec2 uvG = orgUvGreedy(texCoord0);
    if (u_OrgField.w > 0.2 && u_OrgField.w < 0.3) {
        if (texture(Sampler0, uvG).a < AlphaCutout) {
            discard;
        }
        fragColor = vec4(vertexColor.rgb, 1.0);
        return;
    }
    if (u_OrgField.w > 1.5) {
        // [DELTA] 2026-10-19 (noche): el valor del campo YA VINO DEL VERTEX (que es el camino que
        // aplica la luz) => se pinta tal cual. Antes el fragment VOLVIA a leer el campo por su cuenta
        // (`orgFieldMaskTerreno(worldPos)`) => instrumentaba otro camino y el dato mentia.
        // El tinte AZUL constante (puesto en el vertex) es el marcador de "este shader SI dibuja":
        // si se ve azul oscuro => el terreno dibuja y el campo devuelve 0.
        if (texture(Sampler0, uvG).a < AlphaCutout) {
            discard;
        }
        fragColor = vec4(vertexColor.rgb, 1.0);
        return;
    }
    if (CamilleActive < 0.5) {
        // [DELTA] FASE A TAMIZ (2026-12-24): fract() en uvG rompe las derivadas implicitas
        // en cada costura de tile; el gradiente real del muestreo es el del tile x rep.
        // MEDIDO: textura normal 4,4% px distintos vs textureGrad 0,7%. (o_-)
        vec4 texelColor = (vTileRepeat.x + vTileRepeat.y <= 2.5)
                ? texture(Sampler0, uvG)
                : textureGrad(Sampler0, uvG, dFdx(texCoord0) * vTileRepeat,
                        dFdy(texCoord0) * vTileRepeat);
        vec4 vanillaColor = texelColor * vertexColor;
        if (vanillaColor.a < AlphaCutout) {
            discard;
        }
        // [DELTA PlaneEdgeAA 2026-10-14] IDENTIDAD DE PLANO para la mascara de AA
        // (docs/architecture/aa-plane-edge.md): normal geometrica PLANA (derivadas de
        // worldPos) + constante de plano exacta = dot(worldPos, normal).
        //  - dos caras COPLANARES contiguas dan el MISMO par (eje, constante) => cero
        //    borde => la rejilla de bloques desaparece por construccion;
        //  - NO se usa el flip dot(geoN, worldPos) de la rama Camille: cambiaria el signo
        //    de la constante entre pixeles vecinos y el test de coplanaridad fallaria;
        //  - el discard de arriba (alpha cutout) es intencional: un hueco de hoja NO
        //    escribe y conserva el plano del fondo => su borde alpha se detecta.
        vec3 planeN = cross(dFdx(worldPos), dFdy(worldPos));
        float planeL = length(planeN);
        planeN = planeL > 1.0e-20 ? planeN / planeL : vec3(0.0);
        outNormal = vec4(planeN, dot(worldPos, planeN));
        // [DELTA] F-SUN (2026-10-19): LA SOMBRA DEL SOL/LUNA, SOLO SOBRE EL TERMINO DE CIELO.
        //
        // POR QUE SOLO EL CIELO: el termino de CIELO es el unico que viene del sol (el termino de
        // bloque son las antorchas, y la luz por pixel de las entidades es de otra autoridad). Si se
        // multiplicara TODO, una antorcha en una cueva sin cielo se apagaria con la sombra del sol.
        //
        // POR QUE SE APLICA ACA (en el fragment) y no en el vertex: la sombra es POR PIXEL (la silueta
        // de un mob) y la luz se compone por vertice (C2c) => el termino de cielo viaja como varying
        // (`vSkyPart`) y se re-ensambla aqui. `planeN` es la normal geometrica (el offset por normal
        // del PCF la usa para que la sombra no se pegue a la superficie).
        //
        // Va ANTES del termino de luz dinamica (el de las entidades) a proposito: la luz de una entidad
        // NO tiene que verse afectada por la sombra del sol (requisito del General: una entidad
        // "source" no proyecta sombra sobre si misma) => el bloque de abajo no cambia.
        if (u_OrgSunShadow > 0.5 && max(vSkyPart.r, max(vSkyPart.g, vSkyPart.b)) > 0.002) {
            float sunVis = orgSunVisibility(worldPos, planeN);
            vec3 skyPart = min(vSkyPart, vertexColor.rgb);
            vanillaColor.rgb = texelColor.rgb * (max(vertexColor.rgb - skyPart, vec3(0.0)) + skyPart * sunVis);
        }
        // [DELTA] LUMINA 2.0 (2026-11-19, T7) **LA LUZ LEJANA CON DIRECCION (N.L), AQUI Y NO EN EL VERTICE.**
        //
        // El vertex no tiene normal (el formato del terreno es Position/Color/UV0/UV2) y el unico sitio
        // donde existe la normal geometrica es este, con derivadas de `worldPos`. `planeN` apunta al
        // observador, o sea que es exactamente la normal de la cara VISIBLE: una pared de espaldas a la
        // fuente se queda a 0, que es lo que la fisica dice. Antes la cola entraba SUMADA al color del
        // vertice como escalar; MEDIDO en la escena `borde` (lago de lava a 100 bloques, fuera de la
        // caja): el suelo y el muro del fondo daban la misma luma. (⌒‿⌒)
        //
        // [DELTA] LUMINA 2.0 (2026-11-19, T10) **LA NORMAL SE ORIENTA AL OBSERVADOR, Y ESE ERA EL BUG.**
        //
        // MEDIDO con el instrumento `w=8` en la escena `borde`: la cola LLEGABA al vertex (el suelo y el
        // muro salian BLANCOS en los tres canales: magnitud muestreada, fuera de la caja y con direccion
        // escrita) y sin embargo la imagen no se movia NI UN PIXEL respecto de la ganancia 1x. El unico
        // candidato que quedaba era el SIGNO: `cross(dFdx(worldPos), dFdy(worldPos))` NO tiene una
        // orientacion prometida (depende del sentido de los vertices), y si sale al reves el `max(...,0)`
        // apaga TODAS las caras iluminadas, que es exactamente "la cola no hace nada".
        //
        // Y NO ES UNA CORAZONADA: la rama de Camille de `terrain_fade.fsh` YA hace este mismo flip
        // (`if (dot(geoN, worldPos) > 0.0) geoN = -geoN;`). Aqui faltaba. Se orienta contra el rayo de
        // vista -`worldPos` es relativo a la camara, asi que la cara que VEMOS cumple `dot(n, worldPos) <
        // 0`- y se hace en un LOCAL para no tocar `outNormal`: la constante de plano de la mascara de AA
        // se queda bit a bit como estaba. (⌒‿⌒)

        // [DELTA] P2 (2026-10-20): EL TERMINO DE LUZ DINAMICA DEL FRAGMENT DESAPARECE.
        //
        // POR QUE: era un SEGUNDO camino de luz (por fragment, con su propio falloff a la cuarta
        // potencia, su propio modelo de color HSV y su propia sombra por pixel con DDA) => la luz de
        // la antorcha EN LA MANO se veia PEPSIMA comparada con la del mundo (el reporte del General).
        // Ahora la luz dinamica entra al MISMO volumen que la del mundo (el splat
        // `basic/field_splat/field_splat.csh` la suma al campo horneado) => se ve igual POR
        // CONSTRUCCION, y el DDA por pixel (el termino mas caro del fragment) desaparece.
        //
        // LO QUE SE QUEDA: los miembros del UBO (`u_DynLight`, `u_DynLightArray`, ...) NO se tocan,
        // porque el bloque del UBO tiene que coincidir EXACTAMENTE con el espejo Java
        // (`TerrainPipelineBase.FragmentUbo`): los dos o ninguno. Quedan sin usar (el GLSL permite
        // miembros sin usar dentro de un bloque).
        //
        // Y la sombra del sol (el bloque de justo antes) NO cambia: solo apaga el termino de CIELO.
    // [DELTA] C2c (2026-10-19): EL CAMPO YA NO SE APLICA ACA. Entra por el VERTICE (smooth lighting
    // de vanilla): el valor del campo se interpola en la cara y no se ve a 2 bloques ni recortado por el
    // AO. Y la composicion con el CIELO y con el termino de bloque de vanilla se hace en el vertex, donde
    // estan las DOS fuentes (el lightmap y el campo) => una sola autoridad por pixel y sin doble cuenta.
    // Ver terrain.vsh y `organellium_field.glsl`.

    fragColor = linear_fog(vanillaColor, vertexDistance, FogStart, FogEnd, FogColor);
        return;
    }

    vec3 dp1 = dFdx(worldPos);
    vec3 dp2 = dFdy(worldPos);
    vec3 geoN = normalize(cross(dp1, dp2));
    if (dot(geoN, worldPos) > 0.0) {
        geoN = -geoN;
    }
    // [DELTA] FASE A TAMIZ (2026-12-24): duv1/duv2 son del tile unico que estira
    // texCoord0 sobre el quad; el gradiente real por tile lleva la repeticion. (o_-)
    vec2 duv1 = dFdx(texCoord0) * vTileRepeat;
    vec2 duv2 = dFdy(texCoord0) * vTileRepeat;
    vec3 dp2perp = cross(dp2, geoN);
    vec3 dp1perp = cross(geoN, dp1);
    vec3 T = dp2perp * duv1.x + dp1perp * duv2.x;
    vec3 B = dp2perp * duv1.y + dp1perp * duv2.y;
    vec3 Tn = T * inversesqrt(dot(T, T) + 1e-30);
    vec3 Bn = B * inversesqrt(dot(B, B) + 1e-30);

    vec3 eyeDir = normalize(-worldPos);
    vec3 tV = vec3(dot(eyeDir, Tn), dot(eyeDir, Bn), dot(eyeDir, geoN));

    vec2 uv = uvG;
    float pomDepth = 0.0;
    float traceZ = 1.0;
    bool axisAligned = max(max(abs(geoN.x), abs(geoN.y)), abs(geoN.z)) > 0.95;
    float pomActive = axisAligned ? (1.0 - smoothstep(24.0, 44.0, vertexDistance)) * u_OrgPom : 0.0;
    // [DELTA] FASE A TAMIZ (2026-12-24): mismo motor de gradientes para el mapa de altura. (o_-)
    float heightStart = (vTileRepeat.x + vTileRepeat.y <= 2.5)
            ? texture(Sampler4, uvG).a
            : textureGrad(Sampler4, uvG, dFdx(texCoord0) * vTileRepeat,
                    dFdy(texCoord0) * vTileRepeat).a;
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
        vec2 curTile = (uvG - tileAM.xy) / max(tileAM.zw, vec2(1e-6));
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
    // [DELTA] C2-fix (2026-10-19): EL CAMPO EN EL CAMINO CAMILLE.
    //
    // POR QUE ESTE BLOQUE EXISTE (landmine medida, costo 1 corrida): `terrain.fsh` tiene DOS caminos
    // (`CamilleActive`) y el campo estaba SOLO en el de `CamilleActive < 0.5`. Con Camille activo el
    // terreno que se DIBUJA es el de ESTA rama => la luz del campo no se veia, y el sintoma era "un
    // cuarto a oscuras queda NEGRO", que es indistinguible de "el campo no funciona" (el peor sintoma
    // posible: manda a buscar el bug al lugar equivocado). Es la MISMA familia de error que la luz
    // implementada en el camino GL -- se escribe en el camino que NO se dibuja.
    // => TODO shader que dibuje terreno tiene que aplicar la luz. (o_O)
    //
    // Va ANTES del sombreado de relieve/POM a proposito: esos multiplicadores son de la SUPERFICIE, no
    // de la luz, asi que la luz propia tambien tiene que recibirlos.
    //
    // [DELTA] C2c (2026-10-19): EL CAMPO NO SE APLICA ACA: entra por el VERTICE (ver terrain.vsh). El
    // termino de luz propia ya viene dentro de `vertexColor`, con el presupuesto y el fallback de
    // vanilla resueltos alla => aca solo queda la superficie (POM/relieve/normal).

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
    // [DELTA] F-SUN (2026-10-19): LA SOMBRA DEL SOL/LUNA en el camino CAMILLE (esta rama no se dibuja
    // con nuestra config, pero el vendor la dibuja con la suya => la feature va en los DOS caminos: la
    // landmine de "la luz implementada en el camino que NO se dibuja" costo una corrida entera).
    // Misma regla que en el camino sin Camille: SOLO el termino de CIELO.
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
        // [DELTA] P2 (2026-10-20): EL TERMINO DE LUZ DINAMICA DEL FRAGMENT DESAPARECE.
        //
        // Era un SEGUNDO camino de luz (por fragment, con su propio falloff a la cuarta
        // potencia, su propio modelo de color HSV y su propia sombra por pixel con DDA) => la
        // luz de la antorcha EN LA MANO se veia PEPSIMA comparada con la del mundo (el
        // reporte del General). Ahora la luz dinamica entra al MISMO volumen que la del mundo
        // (el splat `basic/field_splat/field_splat.csh` la suma al campo horneado) => se ve
        // igual POR CONSTRUCCION, y el DDA por pixel (el termino mas caro del fragment)
        // desaparece. Los miembros del UBO (`u_DynLight`, `u_DynLightArray`, ...) NO se tocan:
        // el bloque del UBO tiene que coincidir EXACTAMENTE con el espejo Java
        // (`TerrainPipelineBase.FragmentUbo`): los dos o ninguno.

    fragColor = linear_fog(color, vertexDistance, FogStart, FogEnd, FogColor);
}