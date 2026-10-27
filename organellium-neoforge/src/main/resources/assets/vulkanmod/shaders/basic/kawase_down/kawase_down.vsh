#version 450

// [DELTA] L3-Vulkan: vertex del pase de DOWNSAMPLE de Dual-Kawase. Triangulo fullscreen
// (mismo patron que radiance_aa/smaa_*: la uv cubre [0,1] en el viewport visible).

const vec4 pos[] = { vec4(-1, -1, 0, 1),  vec4(3, -1, 0, 1),  vec4(-1, 3, 0, 1) };
const vec2 uv[] = { vec2(0, 1),  vec2(2, 1),  vec2(0, -1) };

layout(location = 0) out vec2 texCoord;

void main() {
    texCoord = uv[gl_VertexIndex];
    gl_Position = pos[gl_VertexIndex];
}
