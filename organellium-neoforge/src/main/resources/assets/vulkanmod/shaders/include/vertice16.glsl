// [DELTA] TAMIZ T3 VERTICE16 (2026-12-25): DECODIFICADOR GLSL DEL VERTICE DE 16 B (4 uints).
//
// Mismo contrato de bits que `team.visceral.organellium.render.chunk.Vertice16`:
//   0..11 x, 12..23 y, 24..35 z (rejilla 1/128 de bloque)
//   36..39 lightBlock, 40..43 lightSky, 44..47 waveCode, 48..51 heightWeight
//   52..56 R5, 57..62 G6, 63..67 B5
//   68..79 U12, 80..91 V12, 92..101 midU10, 102..111 midV10
//   112..113 materialId, 114 greedy, 115..117 repU-1, 118..120 repV-1
//
// `org16Decodificar` reconstruye las MISMAS variables que el formato de 20 B
// (`Position` fija 1/2048 con sesgo -4, `Color`, `UV0` 1/32768, `UV2` empaquetado
// midU12|midV12|material|greedy|rep), para que el cuerpo de los vertex shaders no cambie.
// Solo se compila cuando `ORG_TERRAIN16` esta definido. (o_-)

#ifdef ORG_TERRAIN16

layout (location = 0) in uvec4 V16;

uint org16Leer(uvec4 v, uint offset, uint width) {
    uint idx = offset >> 5u;
    uint bit = offset & 31u;
    uint w = idx == 0u ? v.x : (idx == 1u ? v.y : (idx == 2u ? v.z : v.w));
    uint r = w >> bit;

    if (bit + width > 32u) {
        uint w2 = idx == 0u ? v.y : (idx == 1u ? v.z : (idx == 2u ? v.w : 0u));
        r |= w2 << (32u - bit);
    }

    return r & ((1u << width) - 1u);
}

void org16Decodificar(uvec4 v, out ivec4 Position, out vec4 Color, out uvec2 UV0, out ivec2 UV2) {
    uint qx = org16Leer(v, 0u, 12u);
    uint qy = org16Leer(v, 12u, 12u);
    uint qz = org16Leer(v, 24u, 12u);
    uint block = org16Leer(v, 36u, 4u);
    uint sky = org16Leer(v, 40u, 4u);
    uint wave = org16Leer(v, 44u, 4u);
    uint height = org16Leer(v, 48u, 4u);
    uint r5 = org16Leer(v, 52u, 5u);
    uint g6 = org16Leer(v, 57u, 6u);
    uint b5 = org16Leer(v, 63u, 5u);
    uint qu = org16Leer(v, 68u, 12u);
    uint qv = org16Leer(v, 80u, 12u);
    uint qmu = org16Leer(v, 92u, 10u);
    uint qmv = org16Leer(v, 102u, 10u);
    uint mat = org16Leer(v, 112u, 2u);
    uint greedy = org16Leer(v, 114u, 1u);
    uint repU = org16Leer(v, 115u, 3u);
    uint repV = org16Leer(v, 118u, 3u);

    // pos*128 -> pos*2048 - 4*2048 (el shader hace Position/2048 + relSec + 4.0).
    Position = ivec4(int(qx * 16u) - 8192, int(qy * 16u) - 8192, int(qz * 16u) - 8192,
            int(wave | (block << 4u) | (height << 8u) | (sky << 12u)));
    Color = vec4(float(r5) / 31.0, float(g6) / 63.0, float(b5) / 31.0, 1.0);
    // 12 bits -> 15 bits con redondeo (qu/4095 * 32768 ~ qu*8 + qu/512).
    UV0 = uvec2(qu * 8u + (qu >> 9u), qv * 8u + (qv >> 9u));

    uint mu12 = (qmu * 4095u + 511u) / 1023u;
    uint mv12 = (qmv * 4095u + 511u) / 1023u;
    uint packed2 = mu12 | (mv12 << 12u) | (mat << 24u) | (greedy << 25u)
            | ((repU & 7u) << 26u) | ((repV & 7u) << 29u);
    UV2 = ivec2(int(packed2 & 0xFFFFu), int(packed2 >> 16u)); // (o_-)
}

#endif
