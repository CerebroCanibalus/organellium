#version 450
layout(early_fragment_tests) in;
#include "light.glsl"
#include "fog.glsl"

layout(binding = 2) uniform sampler2D Sampler0;

layout(binding = 1) uniform UBO {
    vec4 FogColor;
    float FogStart;
    float FogEnd;
};


layout(location = 0) in float vertexDistance;
layout(location = 1) in vec4 vertexColor;
layout(location = 2) in vec2 texCoord0;
// [DELTA] FASE A TAMIZ (2026-12-24): repeticion greedy + rect del sprite (terrain.vsh). (o_-)
layout(location = 4) flat in vec4 tileAM;
layout(location = 6) flat in vec2 vTileRepeat;

layout(location = 0) out vec4 fragColor;

// [DELTA] FASE A TAMIZ (2026-12-24): UV repetido del quad greedy (ver terrain.fsh). (o_-)
vec2 orgUvGreedyZ(vec2 uv) {
    if (vTileRepeat.x + vTileRepeat.y <= 2.5) {
        return uv;
    }
    vec2 inTile = (uv - tileAM.xy) / max(tileAM.zw, vec2(1e-6));
    vec2 t = inTile * vTileRepeat;
    vec2 w = mix(inTile, t - floor(t), step(1.5, vTileRepeat));
    return clamp(tileAM.xy + w * tileAM.zw, tileAM.xy, tileAM.xy + tileAM.zw);
}

void main() {
    vec4 color = texture(Sampler0, orgUvGreedyZ(texCoord0)) * vertexColor;
    fragColor = linear_fog(color, vertexDistance, FogStart, FogEnd, FogColor);
}
