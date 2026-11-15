#version 450

// [DELTA] (2026-11-14, noche): EL DIFUMINADO DEL COMPOSITO (la sombra suave que NO se filtra).
//
// QUE HACE: una pasada de caja 3x3x3 sobre las 256 tiles del campo, en DOS PASADAS separables
// (horizontal y vertical). Lo que se difumina es el COMPOSITO (B) = el campo horneado + la luz
// dinamica, o sea exactamente lo que lee el vertex del terreno.
//
// POR QUE ESTA ES LA VIA (y no las dos que se retiraron, ver landmine 113):
//   - La cobertura analitica hacia SEMITRANSPARENTE al oclusor => la luz se filtraba por los muros.
//   - Los taps de 1 bloque no llegaban a desviarse en el oclusor => no ablandaban nada.
//   Un BLUR es un filtro: la intensidad del interior de la sombra NO cambia (sigue a 0), solo se
//   reparte el BORDE. Es imposible que "se filtre" mas alla del radio del kernel (1 muestra = 1
//   bloque), y ablanda a la vez el borde de la SOMBRA y el del CHARCO de luz, que era el otro
//   "entrecortado" del reporte.
//
// POR QUE DOS PASADAS: una caja 3x3x3 completa serian 27 lecturas por texel. Separada en ejes son
// 3 + 3 = 6 (y la de Z no hace falta: la tercera dimension del atlas esta DENTRO del tile, en las
// filas, asi que la pasada "vertical" cubre lz).
//
// EL LAYOUT DEL ATLAS MANDA (aqui esta el detalle que hay que hacer bien): un tile es
// TILE_W x TILE_H = 256 x 16, y las muestras se empaquetan como (ly*LATTICE + lx, lz). O sea que
// avanzar UN texel en X en el borde de una fila (lx = 15 -> 0, ly+1) cae en una muestra que esta a
// 16 bloques en X y 1 en Y: NO es un vecino. Por eso los dos vecinos se recortan al rango
// [0, LATTICE-1] de SU fila (y en Y al [0, TILE_H-1] del tile). Sin ese recorte, el blur sangraria
// 16 bloques y se veria como una barra de luz cruzando el mundo (landmine 111 de nuevo: la rejilla
// con dos consumidores).
//
// EL ALFA NO SE TOCA: el `.a` es la COBERTURA del near tier (una marca 0/255 que decide quien manda,
// el near o el far). Difuminarla la volveria fraccionaria y el composito empezaria a mezclar capas
// en el borde. Se copia la del centro, sin filtrar. (o_O)

layout (local_size_x = 64) in;

// La fuente y el destino. En la pasada 1 (B -> T) y en la 2 (T -> B): el mismo par de imagenes,
// alternando (por eso el push constant dice el eje, no la direccion).
layout (binding = 0, rgba8ui) uniform readonly uimage2D srcField;
layout (binding = 1, rgba8ui) uniform writeonly uimage2D dstField;

layout (push_constant) uniform BlurPush {
    uint axis;            // 0 = horizontal (lx dentro de la fila), 1 = vertical (lz dentro del tile)
    uint primerasFilas;   // cuantas filas del atlas son CAMPO (las de abajo son la ESCALERA: no se tocan)
    // [DELTA] (2026-11-15) LA MISMA MASCARA QUE EL SPLAT (256 bits = un tile por bit). Sin ella, el
    // blur difuminaria tiles que el splat NO recompuso y el suavizado se ACUMULARIA frame a frame.
    uint mask[8];
} pc;

#include "organellium_atlas.glsl"

void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.y >= int(pc.primerasFilas)) {
        return;                       // la escalera por profundidad no se difumina (es otra rejilla)
    }
    int ancho = TILES_PER_ROW * TILE_W;
    if (p.x >= ancho || p.x < 0) {
        return;
    }

    uvec4 centro = imageLoad(srcField, p);

    // El tile y la muestra dentro de el (el decode espejo del horneado).
    int tileX = p.x / TILE_W;
    int remX = p.x - tileX * TILE_W;
    int tileY = p.y / TILE_H;
    int remY = p.y - tileY * TILE_H;
    int lx = remX % LATTICE;
    int ly = remX / LATTICE;

    // [DELTA] (2026-11-15) SOLO SE DIFUMINAN LOS TILES QUE EL SPLAT RECOMPUSO.
    // El blur es B -> T -> B: si tocara un tile que no se recompuso, lo difuminaria SOBRE SU PROPIO
    // resultado y el suavizado se acumularia frame a frame (la luz se desparrama sola). El tile sale de
    // la MISMA cuenta que usa el splat para el bit: slot = tileY * TILES_PER_ROW + tileX.
    int slot = tileY * TILES_PER_ROW + tileX;
    if ((pc.mask[slot >> 5] & (1u << (slot & 31u))) == 0u) {
        return;
    }

    ivec2 a = p;
    ivec2 b = p;
    if (pc.axis == 0u) {
        // HORIZONTAL: los vecinos son lx +- 1 DENTRO DE LA MISMA FILA (ly fijo).
        int l0 = (lx > 0) ? (lx - 1) : 0;
        int l1 = (lx < LATTICE - 1) ? (lx + 1) : (LATTICE - 1);
        a.x = tileX * TILE_W + ly * LATTICE + l0;
        b.x = tileX * TILE_W + ly * LATTICE + l1;
    } else {
        // VERTICAL: los vecinos son lz +- 1 DENTRO DEL MISMO TILE.
        int l0 = (remY > 0) ? (remY - 1) : 0;
        int l1 = (remY < TILE_H - 1) ? (remY + 1) : (TILE_H - 1);
        a.y = tileY * TILE_H + l0;
        b.y = tileY * TILE_H + l1;
    }

    uvec4 va = imageLoad(srcField, a);
    uvec4 vb = imageLoad(srcField, b);
    // [DELTA] (2026-11-14) PESOS 4/1/1, NO UNA MEDIA PLANA. MEDIDO: con (1/3,1/3,1/3) el pico de una luz
    // COMPACTA (la antorcha en la mano, alcance de 4-6 bloques) perdia un tercio => "la luz se ve mucho
    // menos potente" (reportado). Con 4/1/1 el centro se queda con dos tercios y el borde se sigue
    // ablandando (que es lo unico que se busca). Division entera: el campo es de bytes.
    uint r = (centro.r * 4u + va.r + vb.r) / 6u;
    uint g = (centro.g * 4u + va.g + vb.g) / 6u;
    uint bch = (centro.b * 4u + va.b + vb.b) / 6u;
    // El ALFA (la cobertura) NO se filtra: se copia el del centro.
    imageStore(dstField, p, uvec4(r, g, bch, centro.a));
}