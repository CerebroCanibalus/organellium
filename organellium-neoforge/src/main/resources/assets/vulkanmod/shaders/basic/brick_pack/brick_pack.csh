#version 450

// [DELTA] (2026-11-15) - LUMINA DISPERSA C2: MATERIALIZAR LOS 8 BRICKS DE UNA SECCION.
//
// QUE HACE: lee el TILE que el horneado ya escribio en `fieldA` (la luz del mundo de esa seccion, 16^3
// muestras) y lo reparte en los 8 bricks de 8^3 que le tocan en el atlas de bricks.
//
// POR QUE SE COPIA Y NO SE HORNEA DIRECTO EN LOS BRICKS: el horneado, el splat y el blur escriben HOY el
// atlas de secciones, y el vertice lee ese atlas. Pasar los cuatro a la vez es la obra grande; esto da el
// primer paso SIN tocar lo que funciona: los bricks reciben luz REAL del mundo y el atlas viejo sigue
// sirviendo la escena. Cuando el vertice consulte los bricks (paso siguiente), esto ya lleva datos.
//
// POR QUE NO ES UN VOLCADO POR FRAME (que seria caro): se despacha UNA VEZ por seccion HORNEADA (~28/s),
// no por frame. 4096 texeles por seccion contra las 1,05 M muestras que paga el splat cada frame: es
// ruido. Lo que se evita es copiar el atlas entero 60 veces por segundo.
//
// LO QUE NO TRAE: la luz DINAMICA (la del splat). Los bricks llevan la luz del MUNDO. El splat tendria
// que escribir tambien en ellos, y eso es el paso siguiente, con el vertice ya leyendo bricks.
//
// EL REPARTO (tiene que coincidir con `BrickAtlas`, y la puerta `BrickAtlasTest` lo exige):
//   muestra de seccion s (0..4095) = brick b (s / 512) + indice local l (s % 512)
//   l = lx + 8*lz + 64*ly   =>  lx = l & 7,  lz = (l >> 3) & 7,  ly = l >> 6
//   octante b => i = b & 1, j = (b >> 1) & 1, k = (b >> 2) & 1
//   del tile: columna = (j*8 + ly) * LATTICE + (i*8 + lx),  fila = k*8 + lz
//
// ASCII puro. (o_-)

layout (local_size_x = 64) in;

// binding 0: el atlas de SECCIONES que escribe el horneado (`fieldA`), solo lectura.
// El calificador de formato (`rgba8ui`) es OBLIGATORIO con `readonly` en GLSL 450: sin el, shaderc
// responde "'image variables not declared writeonly and without a format layout qualifier' : not
// supported for this version" y el kernel no compila. Mismo estilo que `field_blur.csh`.
layout (binding = 0, rgba8ui) uniform readonly uimage2D campo;
// binding 1: el atlas de BRICKS, solo escritura.
layout (binding = 1, rgba8ui) uniform writeonly uimage2D bricks;

// 10 uints: la posicion del TILE de esta seccion en el atlas de secciones y los 8 slots de sus bricks.
// La posicion la calcula JAVA (el anillo depende de la caja y del layout, que ya viven alli): el kernel
// no la deduce, para no tener dos copias de `orgRingSlot`.
// OJO: el tamano del push constant de Java tiene que ser EXACTAMENTE este (landmine 98: un uint de mas
// o de menos y el kernel lee basura o el pipeline no se crea).
layout (push_constant) uniform PackPush {
    uint tileX;
    uint tileY;
    uint slots[8];      // 0xFFFFFFFF = sin brick (se descarta)
    uint tags[8];       // la etiqueta de CADA brick (20 bits): cada uno tiene su clave, no es una por seccion
} pc;

#include "organellium_brick_atlas.glsl"

// El lado del tile de una SECCION (no de un brick): la rejilla del campo, 16 muestras por eje.
const uint LATTICE = 16u;

void main() {
    uint s = gl_GlobalInvocationID.x;
    if (s >= 8u * BRICK_ATLAS_MUESTRAS) {
        return;
    }
    uint b = s / BRICK_ATLAS_MUESTRAS;
    uint l = s % BRICK_ATLAS_MUESTRAS;
    uint slot = pc.slots[b];
    if (slot == 0xFFFFFFFFu) {
        return;                          // esa seccion no tiene brick en la tabla
    }

    // local -> lx, lz, ly (el orden de `BrickAtlas.local`)
    uint lx = l & 7u;
    uint lz = (l >> BRICK_ATLAS_LOG_LADO) & 7u;
    uint ly = l >> (2u * BRICK_ATLAS_LOG_LADO);

    // octante -> i, j, k
    uint i = b & 1u;
    uint j = (b >> 1u) & 1u;
    uint k = (b >> 2u) & 1u;

    // la muestra dentro del tile de la seccion: `ly * LATTICE + lx` por columna (landmine 111)
    uint col = ((j * 8u + ly) * LATTICE) + (i * 8u + lx);
    uint fila = k * 8u + lz;
    uvec4 v = imageLoad(campo, ivec2(int(pc.tileX * (LATTICE * LATTICE) + col),
                                     int(pc.tileY * LATTICE + fila)));

    imageStore(bricks, orgBrickAtlasTexel(slot, l), v);

    // [DELTA] (2026-11-15) LA ETIQUETA: los 8 primeros hilos de la seccion escriben el tag de su brick.
    // Sin esto el vertice no puede saber de quien es cada slot, y un atlas sin tag no distingue "brick al
    // dia" de "brick de otra seccion que el hash dejo aqui" => luz ajena. El tag tiene que escribirse
    // DESPUES del brick (o en el mismo dispatch, que es lo que pasa): si se escribiera antes, el vertice
    // podria ver "brick bueno" con las muestras viejas.
    if (s < 8u) {
        imageStore(bricks, orgBrickTagTexel(pc.slots[s]), orgBrickTagVec(pc.tags[s]));
    }
}
