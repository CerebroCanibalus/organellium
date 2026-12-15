// [DELTA] P1 LUMINA-P (2026-11-17, noche 12): LA REDUCCION DE LA PIRAMIDE.
//
// QUE ES: el nivel N+1 de la piramide de luz, calculado desde el nivel N. El nivel 0 es el atlas
// del campo (1 muestra por bloque, 16^3 por seccion); este kernel lo baja a 8^3, y con los mismos
// push constants sirve para 8->4, 4->2 y 2->1. NO hay un kernel por nivel: hay uno.
//
// LA REGLA DE LA REDUCCION (no es un promedio de todo, y esto importa):
//   - RGB  = MEDIA de los 8 hijos. Es la irradiancia, y promediar es correcto: un nivel grueso
//            describe la luz de 2^N bloques, que es la media de lo que hay dentro.
//   - ALFA = MAXIMO de los 8 hijos. El alfa es la COBERTURA ("hay emisor que alcanza"). Si UN solo
//            hijo esta cubierto, el padre lo esta: la cobertura se hereda hacia arriba. Promediarla
//            dejaria al padre a 128 y el candado del far tier (a == 0) se abriria donde no debe.
//
// POR QUE ESTE FICHERO EXISTE EN P1 SIN QUE NADIE LEA EL RESULTADO: la fase P1 mide UNA cosa, que
// construir la piramide no cuesta mas del 5 % del horneado. Para eso tiene que ejecutarse de verdad
// (con su barrier y su dispatch), no estimarse. La imagen no se bindea a ningun sampler todavia:
// si el coste sale, P2 la usa; si no sale, el diseno se revisa ANTES de tocar nada mas. (o_-)
//
// OJO CON EL LAYOUT DEL ATLAS: cada nivel es un atlas PROPIO, con su ancho de tile y su alto de
// fila. El tile de una seccion (slot) empieza en (tx * anchoDeTile, ty * dim), con tx = slot % 16,
// ty = slot / 16. Los tiles son de dstDim*dstDim de ancho por dstDim de alto (la misma forma que el
// atlas grande, que es LATTICE*LATTICE por LATTICE). Si esto diverge de `orgTileTexel`, la piramide
// lee otra seccion y el sintoma sera "la luz gruesa esta corrida".

#version 460
#include "organellium_layout.glsl"

layout (local_size_x = 64) in;

// Nivel N (se lee) y nivel N+1 (se escribe).
layout (binding = 0, rgba8ui) readonly uniform uimage2D src;
layout (binding = 1, rgba8ui) writeonly uniform uimage2D dst;

layout (push_constant) uniform ReducePush {
    uint srcDim;        // 16, 8, 4, 2
    uint dstDim;        //  8, 4, 2, 1
    uint tilesPerRow;   // 16 (el anillo, igual que el atlas del campo)
    uint _pad;
} pc;

void main() {
    // Un workgroup por SECCION del anillo (el dispatch es 256 x 1 x 1): el slot del atlas es el
    // anillo de la seccion de mundo, no su posicion en la caja.
    uint slot = gl_WorkGroupID.x;
    uint dim = pc.dstDim;
    uint total = dim * dim * dim;

    int tx = orgTileX(int(slot), int(pc.tilesPerRow));
    int ty = orgTileY(int(slot), int(pc.tilesPerRow));
    int srcW = int(pc.srcDim * pc.srcDim);
    int dstW = int(dim * dim);

    for (uint s = gl_LocalInvocationID.x; s < total; s += 64u) {
        // El decode del indice local, en el MISMO orden que el atlas del campo
        // (`x + dim*(z + dim*y)`): x el mas rapido, despues z, despues y.
        int dx = int(s % dim);
        int dz = int((s / dim) % dim);
        int dy = int(s / (dim * dim));

        uvec3 acc = uvec3(0u);
        uint amax = 0u;
        for (int k = 0; k < 8; k++) {
            ivec3 o = ivec3(k & 1, (k >> 1) & 1, (k >> 2) & 1);
            ivec2 t = ivec2(tx * srcW + (dy * 2 + o.y) * int(pc.srcDim) + (dx * 2 + o.x),
                            ty * int(pc.srcDim) + (dz * 2 + o.z));
            uvec4 v = imageLoad(src, t);
            acc += v.rgb;
            amax = max(amax, v.a);
        }
        // Media con redondeo (el +4 de 8/2): sin el, la piramide se apaga un 0,5 % por nivel y en
        // cuatro niveles son dos puntos de diferencia en la luma.
        uvec3 avg = (acc + uvec3(4u)) / uvec3(8u);
        imageStore(dst, ivec2(tx * dstW + dy * int(dim) + dx, ty * int(dim) + dz),
                uvec4(avg, amax));
    }
}
