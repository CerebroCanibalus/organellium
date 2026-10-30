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
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura.Empaquetado;
import team.visceral.organellium.worldgen.lod.LodSeccion;
import team.visceral.organellium.worldgen.lod.PaletaLod;
import team.visceral.organellium.worldgen.lod.Voxel;

import net.minecraft.world.level.block.state.BlockState;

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
        int blocksX = cuadro.blocksX();
        int blocksY = cuadro.blocksY();
        int blocksZ = cuadro.blocksZ();
        int startX = cuadro.startX();
        int startY = cuadro.startY();
        int startZ = cuadro.startZ();

        OrganelliumCoralEscritura.Paleta paleta = cuadro.paleta();
        byte[] ids = cuadro.ids();
        Empaquetado empaquetado = cuadro.secciones();

        int secX = 0;
        int secY = 0;
        int secZ = 0;
        int bits = 0;
        int longsPorSeccion = 0;
        long[] longs = null;
        int[] uniforme = null;

        if (empaquetado != null) {
            secX = empaquetado.secX();
            secY = empaquetado.secY();
            secZ = empaquetado.secZ();
            bits = empaquetado.bits();
            longsPorSeccion = empaquetado.longsPorSeccion();
            longs = empaquetado.longs();
            uniforme = empaquetado.uniforme();
        }

        // Cache de la seccion en curso (ver el comentario del bucle). (o_-)
        LodSeccion actual = null;
        int ultimaSx = Integer.MIN_VALUE;
        int ultimaSy = Integer.MIN_VALUE;
        int ultimaSz = Integer.MIN_VALUE;

        for (int lz = 0; lz < blocksZ; lz++) {
            for (int ly = 0; ly < blocksY; ly++) {
                for (int lx = 0; lx < blocksX; lx++) {
                    BlockState estado;
                    if (ids != null) {
                        int id = ids[lx + blocksX * (ly + blocksY * lz)] & 0xFF;
                        estado = paleta.estado(id);
                    } else {
                        int cx = lx >> 4;
                        int cz = lz >> 4;
                        int sy = ly >> 4;
                        int sec = ((cz * secX + cx) * secY + sy);
                        int uni = uniforme[sec];
                        if (uni >= 0) {
                            estado = paleta.estado(uni);
                        } else {
                            int vpl = 64 / bits;
                            int bi = (ly & 15) << 8 | (lz & 15) << 4 | (lx & 15);
                            long id = (longs[sec * longsPorSeccion + bi / vpl]
                                    >>> ((bi % vpl) * bits)) & ((1L << bits) - 1);
                            estado = paleta.estado((int) id);
                        }
                    }

                    // Las secciones enteras de aire no se crean: ausente = aire. (o_-)
                    if (estado.isAir()) {
                        continue;
                    }

                    int wx = startX + lx;
                    int wy = startY + ly;
                    int wz = startZ + lz;

                    int idLod = PaletaLod.id(estado);
                    long voxel = Voxel.de(idLod, 0, 0);

                    int sx = wx >> 5;
                    int sy2 = wy >> 5;
                    int sz = wz >> 5;
                    int vx = wx & 31;
                    int vy = wy & 31;
                    int vz = wz & 31;

                    // [DELTA] (2026-10-30) LA SECCION SE CACHEA. `Almacen.seccion()` es
                    // `synchronized` y una celda tiene 1,57 M de bloques: pedirla por bloque son
                    // 1,57 M de llamadas con el lock tomado, que ademas BLOQUEAN AL MESHER. Con la
                    // cache son ~48 por celda (una por seccion), y como el bucle va con X adentro
                    // la seccion cambia una vez cada 32 bloques. (o_O)
                    if (actual == null || sx != ultimaSx || sy2 != ultimaSy || sz != ultimaSz) {
                        actual = almacen.seccion(0, sx, sy2, sz);
                        ultimaSx = sx;
                        ultimaSy = sy2;
                        ultimaSz = sz;
                    }
                    actual.poner(vx, vy, vz, voxel);
                }
            }
        }
    }
}