#version 450

// [DELTA] S4-decies-septies (2026-11-22) - vertex del pase ADITIVO del bloom de LUMINA.
//
// Triangulo de pantalla completa SIN vertex buffer (gl_VertexIndex), igual que el vertex del
// compuesto del vendor (kawase_composite.vsh): es el unico patron de "pase de pantalla completa"
// que este motor tiene probado y no necesita formato de vertice. (^o^)
//
// La uv cubre [0,1] una sola vez: con pos = (-1,-1),(3,-1),(-1,3) los vertices caen fuera del
// viewport y el triangulo lo cubre entero. (o_-)

const vec4 pos[] = { vec4(-1, -1, 0, 1), vec4(3, -1, 0, 1), vec4(-1, 3, 0, 1) };
const vec2 uv[] = { vec2(0, 1), vec2(2, 1), vec2(0, -1) };

layout(location = 0) out vec2 texCoord;

void main() {
    texCoord = uv[gl_VertexIndex];
    gl_Position = pos[gl_VertexIndex];
}
