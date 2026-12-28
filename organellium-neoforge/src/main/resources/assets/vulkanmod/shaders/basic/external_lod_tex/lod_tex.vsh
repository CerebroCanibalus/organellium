#version 460

layout (binding = 0) uniform ExternalLodUniforms {
    mat4 ExternalLodCombinedMatrix;
    vec4 ExternalLodRenderParams;
    vec4 ExternalLodFogColor;
    vec4 ExternalLodFogParams;
    vec4 ExternalLodCellOrigins[1024];
};

layout (push_constant) uniform pushConstant {
    vec4 ExternalLodModelOffsetAndYOffset;
};

layout (binding = 1) uniform sampler2D uLightMap;

layout (location = 0) in uvec4 Position;
layout (location = 1) in vec4 Color;
layout (location = 2) in vec4 SpriteRect;
layout (location = 3) in uvec2 TileUV;

layout (location = 0) out vec4 vertexColor;
layout (location = 1) out float vViewDist;
layout (location = 2) flat out vec4 vSpriteRect;
layout (location = 3) smooth out vec2 vTileUV;
layout (location = 4) out vec3 vWorldPos;
// [DELTA] MERMA (2026-12-24) APARICION: alpha de aparicion por celda (0 = opaca sin animacion).
layout (location = 5) flat out float vFadeIn;

void main() {
    vec3 modelOffset = ExternalLodModelOffsetAndYOffset.xyz + ExternalLodCellOrigins[gl_InstanceIndex].xyz;
    float worldYOffset = ExternalLodModelOffsetAndYOffset.w;
    // Camino indirecto: w de CellOrigins; directo (sin instancias): w del push constant. (o_-)
    float orgFadePush = ExternalLodModelOffsetAndYOffset.w;
    vFadeIn = orgFadePush > 0.0 ? orgFadePush : ExternalLodCellOrigins[gl_InstanceIndex].w;
    float microOffset = ExternalLodRenderParams.x;
    bool isWhiteWorld = ExternalLodRenderParams.z != 0.0;

    vec3 worldPos = vec3(Position.xyz) + modelOffset;

    uint meta = Position.w;
    uint micro = (meta & 0xFF00u) >> 8u;

    float mx = (micro & 1u) != 0u ? microOffset : 0.0;
    mx = (micro & 2u) != 0u ? -mx : mx;
    float mz = (micro & 16u) != 0u ? microOffset : 0.0;
    mz = (micro & 32u) != 0u ? -mz : mz;

    worldPos.x += mx;
    worldPos.z += mz;

    uint lights = meta & 0xFFu;
    uint skyLight = lights & 15u;
    uint blockLight = lights >> 4u;
    vec4 lightMapColor = texelFetch(uLightMap, ivec2(int(blockLight), int(skyLight)), 0);

    vertexColor = isWhiteWorld ? lightMapColor : Color * lightMapColor;

    vSpriteRect = SpriteRect;
    vTileUV = vec2(TileUV);

    vWorldPos = worldPos;
    vViewDist = length(worldPos);
    vec4 clip = ExternalLodCombinedMatrix * vec4(worldPos, 1.0);
    // [DELTA] (2026-10-29) L2: DOBLE REMAPEO QUITADO. applyProjectionMatrix ya deja la Z en [0,1].
    gl_Position = clip;
}
