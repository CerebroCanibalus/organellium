#version 450

// [DELTA] (2026-10-30) - Module: neoforge
//
// EL VERTEX DEL PASE DE NIEBLA: el triangulo de pantalla completa (el mismo que el present
// guiado por profundidad, `depth_edge_present.vsh`): sin vertex format, la uv cubre el viewport
// visible.

const vec4 pos[] = { vec4(-1, -1, 0, 1),  vec4(3, -1, 0, 1),  vec4(-1, 3, 0, 1) };
const vec2 uv[] = { vec2(0, 1),  vec2(2, 1),  vec2(0, -1) };

layout(location = 0) out vec2 texCoord;

void main() {
    texCoord = uv[gl_VertexIndex];
    gl_Position = pos[gl_VertexIndex];
}
