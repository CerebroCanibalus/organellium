#version 460

#include "wave.glsl"

layout (binding = 0) uniform UniformBufferObject {
    mat4 MVP;
    float WindTime;
    float WindStrength;
    vec3 CameraWorldPos;
};

layout (push_constant) uniform pushConstant {
    vec3 ChunkOffset;
};

layout (location = 0) out vec4 vertexColor;
layout (location = 1) out vec2 texCoord0;
// [DELTA] L2-Vulkan: posicion del fragmento relativa a la camara (el shader Vulkan no tiene
// ModelViewMat; `pos` ya viene relativo a la camara, igual que el fog). Ver nota del UBO en
// shadow_terrain_tint.fsh sobre el espacio de u_DynLight.
layout (location = 2) out vec3 v_FragViewPos;
// [DELTA] FASE A TAMIZ (2026-12-24): rect del sprite y repeticion de los quads greedy
// (misma codificacion en UV2 que terrain.vsh: bit 25 flag, 26..28 repU-1, 29..31 repV-1).
layout (location = 3) flat out vec4 tileAM;
layout (location = 4) flat out vec2 vTileRepeat;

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
    vec3 worldPos = pos.xyz + CameraWorldPos;
    pos.xyz = volcanic_wave(worldPos, pos.xyz, waveCode, heightWeight, WindTime, WindStrength);

    gl_Position = MVP * pos;

    vertexColor = Color;
    texCoord0 = UV0 * UV_INV;
    uint packed = (uint(UV2.y) << 16) | (uint(UV2.x) & 0xFFFFu);
    vTileRepeat = ((packed & 0x02000000u) != 0u)
            ? vec2(float((packed >> 26u) & 7u) + 1.0, float((packed >> 29u) & 7u) + 1.0)
            : vec2(1.0);
    vec2 midCoord = vec2(float(packed & 0xFFFu), float((packed >> 12u) & 0xFFFu)) / 4095.0;
    vec2 texMinMid = texCoord0 - midCoord;
    tileAM.zw = abs(texMinMid) * 2.0;
    tileAM.xy = min(texCoord0, midCoord - texMinMid);
    v_FragViewPos = pos.xyz;
}
