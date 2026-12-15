#ifndef ORG_LAYOUT_GLSL
#define ORG_LAYOUT_GLSL

// [DELTA] S1-bis del atlas disperso (2026-12-15): EL LAYOUT DEL ATLAS, EN UNA SOLA FUNCION.
//
// QUE ES: la posicion del TILE de un slot dentro del atlas del campo. No es un detalle de
// estilo: la pagina fisica del driver (128x128, medida) cubre 8 filas de tile de 16 texeles,
// asi que los OCHO slots que comparten pagina son los que caen en la misma COLUMNA de tile
// con 8 filas de distancia. Quien comparte pagina comparte destino: si un tile se escribe,
// la pagina entera se vuelve privada.
//
// EL LAYOUT VIEJO era `tileX = slot % 16; tileY = slot / 16`: los 8 companeros de pagina
// quedaban a 16 de distancia en el indice del anillo, o sea repartidos por una diagonal del
// plano (x,z) (con secX = 20 el paso de 16 es un zigzag). Con solo el 35 % de slots validos,
// casi cualquier pagina acababa tocada y el residente tendia al atlas entero.
//
// EL LAYOUT NUEVO AGRUPA: los 8 slots CONSECUTIVOS comparten pagina. El anillo empaqueta
// `x + secX*(z + secZ*y)`, asi que 8 consecutivos son 8 secciones vecinas en x de la misma
// fila: una racha valida ocupa paginas ENTERAS y una seccion suelta arrastra UNA pagina, no
// siete filas de tiles lejanas.
//
// OJO: esta funcion la usan TODOS los que derivan un tile de un slot (horneado, splat, subida,
// gi, blur, readback, reduce, el vertex y la sonda de Java). Si una copia se queda atras, la
// luz se escribe y se lee de otro tile: no hay error de compilacion y hace falta GPU. (x_x)

/** Filas de tile que caben en una fila de pagina (128 / TILE_H = 8). */
const int ORG_TILES_POR_PAGINA = 8;

/** Columna de tile del slot. (o_-) */
int orgTileX(int slot, int tilesPerRow) {
    return (slot / ORG_TILES_POR_PAGINA) % tilesPerRow;
}

/** Fila de tile del slot: manda la fila de pagina, el resto es la posicion dentro del grupo. (o_-) */
int orgTileY(int slot, int tilesPerRow) {
    return ((slot / ORG_TILES_POR_PAGINA) / tilesPerRow) * ORG_TILES_POR_PAGINA
            + (slot % ORG_TILES_POR_PAGINA);
}

#endif
