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
};

// [DELTA] L2 (2026-10-19): GRILLA DE OCUPACION + MARCH DE VOXELES => SOMBRA REAL de bloques.
//
// POR QUE HACE FALTA: es la UNICA via para la luz EN LA MANO. La antorcha que el jugador lleva esta EN
// LA CAMARA, asi que su proyeccion screen-space es DEGENERADA y un screen-space shadow no puede
// funcionar. El march sobre una grilla de ocupacion si.
//
// POR QUE NO UN DDA EXACTO (Amanatides-Woo): el DDA tiene casos de borde en cada eje (celdas que se
// cruzan justo por una esquina) y un error ahi se ve como sombras que aparecen y desaparecen. Un paso
// FIJO de 1 bloque no puede saltear una celda entera, y los extremos NO se muestrean (arranca a 1
// bloque del fragmento y termina a 1 de la fuente) => un bloque solido no se sombrea a si mismo.
//
// COSTO: 1 texelFetch por bloque de distancia, solo para las fuentes con k > 0. Se apaga solo: con
// u_OrgGrid.w = 0 (grilla no disponible / sombra apagada) el termino no corre.
layout(binding = 5) uniform usampler2D Sampler5;
// [DELTA] C2 (2026-10-19): EL CAMPO DE IRRADIACIA como textura. La escribe un COMPUTE (field_bake.csh) y
// el fragment solo la LEE -- el camino grafico del vendor no declara storage buffers, asi que el SSBO del
// horneado no sirve aca.
layout(binding = 6) uniform usampler2D Sampler6;

const int ORG_BOX_X = 8;
const int ORG_BOX_Y = 4;
const int ORG_BOX_Z = 8;
const int ORG_SLOT_WORDS = 128;

// Una palabra de 32 bits de la grilla. Un texel = un uint32 (4 bytes) => se rearma desde uvec4.
uint orgWord(int slot, int word) {
    int index = slot * ORG_SLOT_WORDS + word;
    ivec2 uv = ivec2(index % 512, index / 512);
    uvec4 t = texelFetch(Sampler5, uv, 0);
    return t.r | (t.g << 8) | (t.b << 16) | (t.a << 24);
}

// Solidez de un bloque, en el MISMO espacio que worldPos (mundo relativo a la camara).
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
    int slot = ((s.y * ORG_BOX_Z) + s.z) * ORG_BOX_X + s.x;
    uint w = orgWord(slot, idx >> 5);
    return (w & (1u << (idx & 31))) != 0u;
}

// March de voxeles con paso fijo. Devuelve true si algo OCLUYE entre `from` y `to`.
bool orgOccluded(vec3 from, vec3 to, float step) {
    vec3 dir = to - from;
    float len = length(dir);
    if (len <= step * 2.0) {
        return false;                       // demasiado cerca para que algo se interponga
    }
    dir /= len;
    for (float t = step; t < len - step; t += step) {
        if (orgSolid(from + dir * t)) {
            return true;
        }
    }
    return false;
}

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
// Las constantes del atlas van a nivel de archivo y ANTES de las funciones: GLSL exige declaracion antes
// de uso y el error apunta a la constante, no a la funcion (landmine medida, 1 corrida).
const int TILE_W = 64;
const int TILE_H = 8;
const int TILES_PER_ROW = 16;
const int FIELD_LATTICE = 8;         // muestras por eje de seccion (1 cada 2 bloques)

/** Una muestra del campo, por INDICE DE MUESTRA en el espacio de la caja (no del tile).
 *  OJO: el parametro NO se puede llamar `sample` -- es palabra RESERVADA en GLSL y el error que da es
 *  `unexpected SAMPLE, expecting RIGHT_PAREN` (medido, costo 1 corrida: yo mismo escribi la lista de
 *  reservadas en el plan y despues use una). */
vec3 fieldSample(ivec3 smp) {
    ivec3 maxSample = ivec3(ORG_BOX_X * FIELD_LATTICE - 1, ORG_BOX_Y * FIELD_LATTICE - 1,
                            ORG_BOX_Z * FIELD_LATTICE - 1);
    smp = clamp(smp, ivec3(0), maxSample);
    ivec3 sec = smp >> 3;                          // 8 muestras por eje de seccion
    ivec3 ls = smp & 7;
    int slot = ((sec.y * ORG_BOX_Z) + sec.z) * ORG_BOX_X + sec.x;
    int tileX = slot % TILES_PER_ROW;
    int tileY = slot / TILES_PER_ROW;
    ivec2 texel = ivec2(tileX * TILE_W + ls.y * 8 + ls.x, tileY * TILE_H + ls.z);
    uvec4 t = texelFetch(Sampler6, texel, 0);
    return vec3(t.rgb) / 255.0;
}

vec3 orgField(vec3 blockWorld) {
    if (u_OrgField.w <= 0.0) {
        return vec3(0.0);
    }
    vec3 local = floor(blockWorld) - u_OrgField.xyz;
    if (local.x < 0.0 || local.y < 0.0 || local.z < 0.0) {
        return vec3(0.0);
    }
    if (local.x >= float(ORG_BOX_X * 16) || local.y >= float(ORG_BOX_Y * 16)
            || local.z >= float(ORG_BOX_Z * 16)) {
        return vec3(0.0);              // fuera de la caja: sin dato => sin aporte (mejor que inventar luz)
    }
    ivec3 l = ivec3(local);
    ivec3 s0 = l >> 1;                             // indice de la muestra (2 bloques cada una)
    vec3 fr = vec3(l - (s0 << 1)) * 0.5;           // fraccion dentro de la celda: 0 o 0.5
    vec3 light = vec3(0.0);
    for (int dz = 0; dz <= 1; dz++) {
        for (int dy = 0; dy <= 1; dy++) {
            for (int dx = 0; dx <= 1; dx++) {
                float w = (dx == 0 ? 1.0 - fr.x : fr.x)
                        * (dy == 0 ? 1.0 - fr.y : fr.y)
                        * (dz == 0 ? 1.0 - fr.z : fr.z);
                light += w * fieldSample(s0 + ivec3(dx, dy, dz));
            }
        }
    }
    return light;
}

layout(binding = 2) uniform sampler2D Sampler0;
layout(binding = 4) uniform sampler2D Sampler4;


layout(location = 0) in float vertexDistance;
layout(location = 1) in vec4 vertexColor;
layout(location = 2) in vec2 texCoord0;
layout(location = 3) in vec3 worldPos;
layout(location = 4) flat in vec4 tileAM;

layout(location = 0) out vec4 fragColor;
layout(location = 1) out vec4 outNormal;

const float POM_DEPTH = 0.14;
const float POM_MAX_OFFSET = 0.6;
const float SHADOW_DEPTH = 0.6;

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
    // [DELTA] C2-fix (2026-10-19): MODO DEBUG del campo (u_OrgField.w = 2, lo pone
    // `-Dorganellium.light.field.debug=true`). Pinta la luz del campo CRUDA: separa "el campo NO LLEGA
    // al shader" de "llega y la composicion lo tapa". Los dos se ven IDENTICO (pantalla negra) y mandan
    // a buscar el bug al lugar equivocado -- costo 1 corrida aprenderlo.
    if (u_OrgField.w > 1.5) {
        // El tinte AZUL constante es el marcador de "este shader SI se esta dibujando": sin el, una
        // pantalla negra es indistinguible de "el terreno no se dibuja" (y manda a buscar el bug al
        // lugar equivocado). Si se ve azul oscuro => el terreno dibuja y `orgField` devuelve 0.
        fragColor = vec4(orgField(worldPos) * 3.0 + vec3(0.0, 0.0, 0.2), 1.0);
        return;
    }
    if (CamilleActive < 0.5) {
        vec4 texelColor = texture(Sampler0, texCoord0);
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
                // [DELTA] L2: SOMBRA REAL. Si hay algo solido entre el fragmento y la fuente, esa
                // fuente no aporta a este fragmento. Los extremos NO se muestrean (ver orgOccluded).
                if (k > 0.0 && u_OrgGrid.w > 0.5 && orgOccluded(worldPos, src.xyz, 1.0)) {
                    k = 0.0;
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
    vec3 fieldLight = orgField(worldPos);
    vec3 ownLight = fieldLight;
    vec3 room = max(vec3(0.0), vec3(1.0) - vertexColor.rgb);
    vanillaColor.rgb += texelColor.rgb * min(ownLight, room);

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
    vec3 fieldRoom = max(vec3(0.0), vec3(1.0) - vertexColor.rgb);
    color.rgb += texel.rgb * min(orgField(worldPos), fieldRoom);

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
                // [DELTA] L2: SOMBRA REAL. Si hay algo solido entre el fragmento y la fuente, esa
                // fuente no aporta a este fragmento. Los extremos NO se muestrean (ver orgOccluded).
                if (k > 0.0 && u_OrgGrid.w > 0.5 && orgOccluded(worldPos, src.xyz, 1.0)) {
                    k = 0.0;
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
