// [DELTA] (2026-10-30) - Module: neoforge
//
// LA CADENA DE MIPS: del nivel L-1 al nivel L del almacen.
//
// POR QUE EXISTE Y POR QUE ES OBLIGATORIA: MEDIDO 30-10, una celda del nivel 0 (1 bloque por voxel)
// son 12,58 MB, asi que 256 MB solo dan 21 celdas. A vista 32 hacen falta 64 celdas = 800 MB. El
// nivel 0 NO cabe: el LOD tiene que leer niveles gruesos, y esos niveles hay que construirlos. Cada
// nivel divide la memoria por 8. (o_O)
//
// LA REGLA (Voxel.preferido, la de Mipper.java de Voxy): al bajar resolucion gana el OPACO; si
// empatan, el que no es aire; si empatan, el id mayor. Por eso un arbol no desaparece al pasar de 1
// bloque a 4: la hoja es mas opaca que el aire de al lado aunque este en medio de la celda. (⌒‿⌒)
//
// LA GEOMETRIA, que es donde se falla Y DONDE SE FALLO (30-10, corregido):
//   La seccion de nivel L cubre el DOBLE de bloques que la de L-1 => sus 32 voxels necesitan 64
//   voxels de hijo por eje => 2x2x2 = 8 secciones hijas. PERO cada voxel del padre NO lee de los
//   ocho: lee sus 8 esquinas de UN SOLO hijo.
//     - el hijo se elige por los bits ALTOS: (x>>4, y>>4, z>>4)  [16 voxels de padre por hijo]
//     - dentro de ese hijo, la esquina es 2*(x&15)+dx
//   El primer contrato decia "de los ocho hijos" con `2x+dx`, que da 63 para x=31: fuera del hijo.
//   Un implementador lo tapo con `(x < 16) ? 2x+dx : 0` y el resultado se ve "casi bien" (el
//   cuadrante de arriba es una copia del de abajo) => el fallo clasico de esta pieza. (x_x)
package team.visceral.organellium.worldgen.lod;

import net.minecraft.world.level.block.Block;

import team.visceral.organellium.worldgen.almacen.Almacen;

/**
 * Reduce 2x2x2 secciones de nivel {@code L-1} a una de nivel {@code L}. Ver la cabecera del fichero.
 */
public final class Mips {

    /** [DELTA] id del LOD -> oculto. Se construye una vez: es un lookup al registro por voxel. (o_-) */
    private static volatile boolean[] opacoCache;

    private Mips() {
    }

    private static boolean[] opacoCache() {
        boolean[] c = opacoCache;
        if (c != null) {
            return c;
        }
        synchronized (Mips.class) {
            if (opacoCache != null) {
                return opacoCache;
            }
            // Los ids del LOD son el id del registro + 1, y el 0 es el aire: el id valido mas alto
            // es `size` (byId(size-1)). El array lleva uno de mas para que un voxel con basura no
            // reviente en el bucle caliente. (x_x)
            int size = Block.BLOCK_STATE_REGISTRY.size();
            boolean[] nuevo = new boolean[size + 2];
            for (int id = 1; id <= size; id++) {
                nuevo[id] = PaletaLod.estado(id).canOcclude();
            }
            opacoCache = nuevo;
            return nuevo;
        }
    }

    /**
     * Construye {@code destino} (nivel L &gt;= 1) a partir de sus OCHO hijos de nivel L-1 que estan
     * en el almacen. Un hijo que no esta cuenta como aire (ausente = aire, la misma convencion que
     * el resto del almacen).
     *
     * @return cuantos de los ocho hijos existian (0..8), para que el que llama sepa si la seccion
     *         esta completa o a medias
     * @throws IllegalArgumentException si {@code destino} es de nivel 0 (no tiene hijos)
     */
    public static int reducir(Almacen almacen, LodSeccion destino) {
        if (destino.lvl() < 1) {
            throw new IllegalArgumentException("nivel sin hijos: " + destino.lvl());
        }

        int nivel = destino.lvl();
        int sx = destino.sx();
        int sy = destino.sy();
        int sz = destino.sz();

        // Los ocho hijos se piden UNA vez cada uno (siExiste es synchronized), no por voxel. (o_-)
        // El indice es dx*4 + dy*2 + dz: el MISMO orden que usa el bucle de abajo.
        LodSeccion[] hijos = new LodSeccion[8];
        int existen = 0;
        for (int dx = 0; dx < 2; dx++) {
            for (int dy = 0; dy < 2; dy++) {
                for (int dz = 0; dz < 2; dz++) {
                    LodSeccion h = almacen.siExiste(nivel - 1,
                            2 * sx + dx, 2 * sy + dy, 2 * sz + dz);
                    hijos[dx * 4 + dy * 2 + dz] = h;
                    if (h != null) {
                        existen++;
                    }
                }
            }
        }

        boolean[] opaco = opacoCache();
        int lado = LodSeccion.LADO;

        for (int x = 0; x < lado; x++) {
            for (int y = 0; y < lado; y++) {
                for (int z = 0; z < lado; z++) {
                    // El hijo lo eligen los bits ALTOS; la esquina, los bajos. (x_x)
                    LodSeccion h = hijos[(x >> 4) * 4 + (y >> 4) * 2 + (z >> 4)];
                    if (h == null) {
                        continue;   // ausente = aire: la seccion nueva ya es cero (o_-)
                    }

                    int bx = (x & 15) << 1;
                    int by = (y & 15) << 1;
                    int bz = (z & 15) << 1;

                    long ganador = Voxel.AIRE;
                    boolean opacoGanador = false;
                    for (int dx = 0; dx < 2; dx++) {
                        for (int dy = 0; dy < 2; dy++) {
                            for (int dz = 0; dz < 2; dz++) {
                                long v = h.obtener(bx + dx, by + dy, bz + dz);
                                boolean op = opaco[Voxel.bloque(v)];
                                ganador = Voxel.preferido(ganador, opacoGanador, v, op);
                                // La opacidad del que va ganando se ARRASTRA: preferido
                                // devuelve el voxel, no el porque. (o_O)
                                opacoGanador = opaco[Voxel.bloque(ganador)];
                            }
                        }
                    }
                    destino.poner(x, y, z, ganador);
                }
            }
        }

        return existen;
    }
}
