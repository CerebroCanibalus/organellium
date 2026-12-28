#version 460
#include "lod_common.glsl"

layout (binding = 0) uniform ExternalLodUniforms {
    mat4 ExternalLodCombinedMatrix;
    vec4 ExternalLodRenderParams;
    vec4 ExternalLodFogColor;
    vec4 ExternalLodFogParams;
    vec4 ExternalLodCellOrigins[1024];
};

layout (binding = 2) uniform sampler2D uBlockAtlas;
// [DELTA] MERMA (2026-12-23): atlas 1x1 promedio por sprite (F4). (o_-)
layout (binding = 3) uniform sampler2D uBlockAtlasProm;

layout (location = 0) in vec4 vertexColor;
layout (location = 1) in float vViewDist;
layout (location = 2) flat in vec4 vSpriteRect;
layout (location = 3) smooth in vec2 vTileUV;
layout (location = 4) in vec3 vWorldPos;
// [DELTA] MERMA (2026-12-24) APARICION: alpha de aparicion por celda (0 = opaca).
layout (location = 5) flat in float vFadeIn;

layout (location = 0) out vec4 fragColor;
layout (location = 1) out vec4 outNormal;

void main() {
    float clipDistance = ExternalLodRenderParams.y;
    bool dither = ExternalLodRenderParams.w != 0.0;
    float viewDistance = vViewDist;

    // [DELTA] MERMA (2026-12-24) APARICION: la tesela nueva entra con el MISMO dither Bayer 4x4
    // (sin fase) y 400 ms que una seccion de chunk vanilla (`terrain_fade.fsh`). (o_-)
    if (vFadeIn > 0.0) {
        float fadeNoise = lod_bayer4_fijo(gl_FragCoord.xy) + 0.001;
        if (vFadeIn <= fadeNoise) {
            discard;
        }
    }

    if (clipDistance > 0.0) {
        if (dither) {
            float bandStart = ExternalLodFogParams.z > 0.0 ? ExternalLodFogParams.z : clipDistance * 0.85;
            float bandRawEnd = ExternalLodFogParams.w;
            // [DELTA] MERMA (2026-12-24): dither ordenado 4x4 con fase temporal (lod_common.glsl)
            // en vez del ruido IGN de 1 bit: trama estable y disuelta en el tiempo. (o_-)
            float orgUmbral = lod_dither(gl_FragCoord.xy, ExternalLodFogColor.w);
            if (bandRawEnd > 0.0 && bandRawEnd < bandStart) {
                // [DELTA] MERMA (2026-12-22): banda INVERTIDA = fade-out dither por distancia
                // (malla fina de transicion: se ve de cerca y se desvanece al alejarse). (o_-)
                float orgFadeOut = smoothstep(bandRawEnd, bandStart, viewDistance);
                if (orgFadeOut >= orgUmbral) {
                    discard;
                }
            } else {
                // [DELTA] MERMA (2026-12-23): fade-in dither: tambien lo usa el fundido del
                // anillo cercano sobre terreno real. A fadeStep=1 conserva el 100 % y a 0
                // descarta todo. (o_-)
                float bandEnd = bandRawEnd > bandStart ? bandRawEnd : clipDistance * 1.7;
                float fadeStep = smoothstep(bandStart, bandEnd, viewDistance);
                if (orgUmbral >= fadeStep) {
                    discard;
                }
            }
        } else if (viewDistance < clipDistance) {
            discard;
        }
    }

    vec2 duv = vSpriteRect.zw - vSpriteRect.xy;
    vec2 dX = dFdx(vTileUV) * duv;
    vec2 dY = dFdy(vTileUV) * duv;
    // [DELTA] MERMA (2026-12-22): F4 sesgo de mip a distancia (menos ruido/aliasing lejano). (o_-)
    float orgLod = clamp((viewDistance - 192.0) / 1100.0, 0.0, 1.0);
    float orgMip = mix(1.0, 0.30, orgLod);
    float orgLejos = smoothstep(160.0, 900.0, viewDistance);
    if (duv.x <= 0.0) {
        fragColor = vertexColor;
    } else {
        vec2 atlasUV = vSpriteRect.xy + fract(vTileUV) * duv;
        vec4 texel = textureGrad(uBlockAtlas, atlasUV, dX * orgMip, dY * orgMip);
        // [DELTA] MERMA (2026-12-23): F4 color promedio REAL del sprite a distancia: 1 texel del
        // atlas 1x1 por sprite (ExternalLodRenderParams.x = 1). Si no esta, cae a las 4 tomas. (o_-)
        if (orgLejos > 0.01) {
            vec3 orgProm;
            if (ExternalLodRenderParams.x > 0.5) {
                vec2 orgCen = vSpriteRect.xy + duv * 0.5;
                orgProm = textureLod(uBlockAtlasProm, orgCen, 0.0).rgb;
            } else {
                vec4 prom = textureGrad(uBlockAtlas, vSpriteRect.xy + duv * vec2(0.25, 0.25),
                        dX * orgMip, dY * orgMip);
                prom += textureGrad(uBlockAtlas, vSpriteRect.xy + duv * vec2(0.75, 0.25),
                        dX * orgMip, dY * orgMip);
                prom += textureGrad(uBlockAtlas, vSpriteRect.xy + duv * vec2(0.25, 0.75),
                        dX * orgMip, dY * orgMip);
                prom += textureGrad(uBlockAtlas, vSpriteRect.xy + duv * vec2(0.75, 0.75),
                        dX * orgMip, dY * orgMip);
                orgProm = prom.rgb * 0.25;
            }
            texel.rgb = mix(texel.rgb, orgProm, orgLejos);
        }
        // [DELTA] MERMA (2026-12-22): cutout de hoja (tronco/copas de arbol). Los bloques de
        // terreno tienen alpha 1 y no se tocan. Con mip a distancia el umbral baja para que la
        // copa siga tupida. (o_-)
        float orgCut = mix(0.35, 0.25, orgLejos);
        if (texel.a < orgCut) {
            discard;
        }
        fragColor = texel * vertexColor;
    }

    fragColor.rgb = lod_atmosphere(fragColor.rgb, viewDistance, ExternalLodFogColor.rgb, ExternalLodFogParams.x, ExternalLodFogParams.y);

    outNormal = vec4(lod_geo_normal(vWorldPos), 1.0);
}
