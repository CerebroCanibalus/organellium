// [DELTA] (2026-10-30) - Module: neoforge
//
// EL VOXELIZADOR: del `Cuadro` del kombinat al almacen.
//
// ESQUELETO. La semantica esta en VoxelizadorTest; el cuerpo lo pone B3.
//
// POR QUE EXISTE: hoy el kombinat calcula la celda en la GPU, la escribe en el chunk y la TIRA. Este
// es el paso que hace que el dato sobreviva: lo que el kombinat produce se queda en el almacen y ya
// no hay que volver a calcularlo para el LOD (A3) ni para el chunk (A7). (o_-)
//
// LAS DOS REPRESENTACIONES, Y ESA ES LA TRAMPA: el `Cuadro` llega con `ids` (un byte por bloque) o
// con `secciones` (el `Empaquetado` en formato `SimpleBitStorage`). **El pipeline residente manda la
// segunda**: un voxelizador que solo lea `ids` pasa todos los tests sinteticos y NO funciona en el
// juego (`ids` es `null` y revienta o deja el almacen vacio). El test corre LAS DOS y compara. (o_O)
//
// LA ARITMETICA (tres indexados distintos en el mismo bucle, cada uno con su orden):
//   ids:        lx + blocksX * (ly + blocksY * lz)            X contiguo, luego Y, luego Z
//   empaquetado: seccion ((cz*secX + cx)*secY + sy), bloque (y<<8)|(z<<4)|x
//   almacen:     x | (z<<5) | (y<<10)                          lado 32
package team.visceral.organellium.worldgen.almacen;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura;

/**
 * Escribe un {@code Cuadro} del kombinat en el almacen, a nivel 0 (1 bloque por voxel).
 */
public final class Voxelizador {

    private Voxelizador() {
    }

    /**
     * Vuelca todos los bloques del cuadro al almacen. Las secciones que quedan enteras de aire NO
     * se crean (ausente = aire, y una seccion vacia ocupa 256 KB para nada). (o_-)
     */
    public static void volcar(Almacen almacen, OrganelliumCoralEscritura.Cuadro cuadro) {
        throw new UnsupportedOperationException("A2: implementar volcar()");
    }
}
