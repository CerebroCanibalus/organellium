#version 450

// [DELTA] C1 (2026-10-19): LA VERIFICACION del campo de irradiancia. Ver docs/plans/luz-vigente.md (C1).
//
// POR QUE EXISTE: "la textura se creo" y "la textura tiene los valores correctos" se ven IDENTICO en
// el log (silencio, o una linea de exito identica en los dos casos). Este compute LEE la textura entera
// con imageLoad y devuelve un checksum; si coincide con el de la CPU, los bytes llegaron intactos. Es
// el mismo patron que occupancy_probe.csh, que ya probo ser la unica forma de saberlo.
//
// LEE LA TEXTURA Y NO UN ACUMULADOR DEL HORNEADO, a proposito: si el horneado acumulara su propio
// checksum, un imageStore que no llego (layout equivocado, barrera faltante) daria el checksum
// correcto con la textura vacia => la verificacion mentiria justo en el caso que tiene que detectar.
// El que LEE es un shader DISTINTO del que escribe.

layout (local_size_x = 64) in;

layout (binding = 0, rgba8ui) uniform readonly uimage2D fieldImage;

layout (std430, binding = 1) writeonly buffer ChecksumData {
    uint values[];
};

const uint TEXELS = 1048576u;   // 4096 x 256 (lattice 16: 1 muestra por bloque)
const uint PER_GROUP = 64u;
const uint ROW = 4096u;

void main() {
    uint group = gl_GlobalInvocationID.x;
    uint base = group * PER_GROUP;

    uint sum = 0u;
    uint bits = 0u;
    uint nonZero = 0u;
    for (uint i = 0u; i < PER_GROUP; i++) {
        uint idx = base + i;
        if (idx >= TEXELS) {
            break;
        }
        ivec2 uv = ivec2(int(idx % ROW), int(idx / ROW));
        uvec4 t = imageLoad(fieldImage, uv);
        // Mismo empaquetado que orgWord del terrain.fsh (little-endian): los dos lados tienen que
        // interpretar los 4 bytes igual, o la comparacion no compara lo mismo.
        uint packed = t.r | (t.g << 8) | (t.b << 16) | (t.a << 24);
        sum += packed;                 // uint: CON VUELTA, igual que la CPU (leccion #3 de L1)
        bits += uint(bitCount(packed));
        if (packed != 0u) {
            nonZero++;
        }
    }

    // OJO: la variable NO se puede llamar `out` -- es palabra RESERVADA en GLSL (calificador de salida)
    // y el error que da es `syntax error, unexpected OUT, expecting COMMA or SEMICOLON` en esta linea.
    uint dst = group * 3u;
    values[dst + 0u] = sum;
    values[dst + 1u] = bits;
    values[dst + 2u] = nonZero;
}
