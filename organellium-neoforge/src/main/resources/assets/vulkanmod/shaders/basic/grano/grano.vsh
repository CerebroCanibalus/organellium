#version 450

// [DELTA] GRANO (2026-12-19): triangulo de pantalla completa (sin vertex buffer).
// Mismo contrato que render_scale_blit.vsh: gl_VertexIndex 0..2 cubre todo el viewport.

const vec4 pos[] = { vec4(-1, -1, 0, 1),  vec4(3, -1, 0, 1), vec4(-1, 3, 0, 1) };
const vec2 uv[] = { vec2(0, 1),  vec2(2, 1), vec2(0, -1) };

layout(location = 0) out vec2 outUV;

void main() {
    outUV = uv[gl_VertexIndex];
    gl_Position = pos[gl_VertexIndex];
}
