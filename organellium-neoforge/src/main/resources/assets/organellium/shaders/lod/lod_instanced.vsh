#version 430 core

// [DELTA] (2026-10-29)
//
// L4: VERTEX SHADER INSTANCIADO DEL LOD. Una celda = una instancia; la geometria es UN quad.
//
// POR QUE ASI: la arena de malla de CalderaBridge no da (4 MB / 20 B por vertice interno = 209.715
// vertices para todo el pase, y el plan de 256 chunks pide 76.800 celdas). Instanciado son 16 B por
// celda en el SSBO y el quad es compartido.
//
// CONVENCIONES copiadas del motor, no inventadas:
//   - matrices: `u_ProjectionMatrix` y `u_ModelViewMatrix` vienen de chunk_matrices.glsl;
//   - el quad se genera desde `gl_VertexIndex` (0..3) => no hace falta buffer de vertices;
//   - la instancia se indexa con `gl_InstanceIndex`.
//
// FORMATO DE LA INSTANCIA (espejo exacto de LodInstancias, 16 B = uvec4):
//   d.x = x RELATIVA a la base del anillo (0..65535)
//   d.y = z RELATIVA a la base del anillo
//   d.z = (techo + 2048) en los 16 bajos | (suelo + 2048) en los 16 altos
//   d.w = color ARGB (r en 16..23, g en 8..15, b en 0..7)
//
// EL BIAS DE 2048 ES OBLIGATORIO: el overworld empieza en Y=-64 y los 16 bits son sin signo. Sin
// bias, una celda a -64 se lee como 65472 y el LOD aparece 2000 bloques por encima del mundo.

#import <organellium:include/chunk_matrices.glsl>

layout(std430, binding = 10) readonly buffer LodCeldas {
    uvec4 celdas[];
};

// Bloques por celda del anillo (16, 32 o 64).
uniform int u_Paso;

out vec4 v_Color;

void main() {
    uvec4 d = celdas[gl_InstanceIndex];

    // Esquina del quad desde el indice de vertice: 0=(0,0) 1=(1,0) 2=(1,1) 3=(0,1)
    int i = gl_VertexIndex & 3;
    float dx = (i == 1 || i == 2) ? 1.0 : 0.0;
    float dz = (i >= 2) ? 1.0 : 0.0;

    float x = float(d.x) + dx * float(u_Paso);
    float z = float(d.y) + dz * float(u_Paso);

    // Techo en Y de MUNDO. El +1 es la cara SUPERIOR del bloque: el techo es el bloque solido mas
    // alto, asi que su superficie esta un bloque por encima de su Y. (o_-)
    float techo = float(int(d.z & 0xFFFFu) - 2048) + 1.0;

    uint c = d.w;
    v_Color = vec4(
        float((c >> 16) & 0xFFu) / 255.0,
        float((c >> 8) & 0xFFu) / 255.0,
        float(c & 0xFFu) / 255.0,
        1.0);

    gl_Position = u_ProjectionMatrix * u_ModelViewMatrix * vec4(x, techo, z, 1.0);
}
