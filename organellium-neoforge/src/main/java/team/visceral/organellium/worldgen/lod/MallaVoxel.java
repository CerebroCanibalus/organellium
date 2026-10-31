// [DELTA] (2026-10-30) - Module: neoforge
//
// LA MALLA DE VOXELS: de una `LodSeccion` a quads. Es el corazon del mesher de A3.
//
// POR QUE NO SE REUSA `LodMalla`: aquella construye desde `SnapshotChunks` (un mapa de ALTURA por
// columna), o sea que solo sabe dibujar la tapa del terreno. El almacen tiene VOXELS: cuevas, agua,
// arboles y paredes. Un mesher de altura no puede dibujar eso. (o_O)
//
// LA REGLA DE CULLING, que es todo el contrato: una cara se emite si el vecino es AIRE. Y el vecino
// FUERA de la seccion cuenta como aire: suponerlo solido ahorra quads pero ABRE AGUJEROS en la
// costura entre secciones, y un agujero se ve; el sobre-dibujo de una cara tapada, no. (⌒‿⌒)
//
// EL FORMATO DE SALIDA: `STRIDE` ints por quad, en este orden:
//   [x0,y0,z0, x1,y1,z1, x2,y2,z2, x3,y3,z3, cara, bloque]
// Las esquinas van en BLOQUES LOCALES a la seccion (0..32*bloquesPorVoxel) y en sentido
// antihorario visto desde FUERA. `cara` es el indice de la normal (ver CARA_*). (o_-)
//
// EL WINDING ES LO QUE MAS SE FALLA (landmine 31): un quad con los vertices al reves tiene la normal
// invertida, la GPU lo descarta por culling, y el terreno se ve HUECO POR DENTRO. Las tablas de
// abajo estan calculadas con la regla de la mano derecha: normal = (B-A) x (C-A). (x_x)
package team.visceral.organellium.worldgen.lod;

/**
 * Cuenta y emite los quads visibles de una seccion. Ver la cabecera del fichero.
 */
public final class MallaVoxel {

    /** Indices de cara = normal. (o_-) */
    public static final int CARA_MAS_X = 0;
    public static final int CARA_MENOS_X = 1;
    public static final int CARA_MAS_Y = 2;
    public static final int CARA_MENOS_Y = 3;
    public static final int CARA_MAS_Z = 4;
    public static final int CARA_MENOS_Z = 5;

    /** Ints por quad: 12 de esquinas + la cara + el bloque. (o_-) */
    public static final int STRIDE = 14;

    /** El vecino de cada cara. (o_-) */
    private static final int[] DX = {1, -1, 0, 0, 0, 0};
    private static final int[] DY = {0, 0, 1, -1, 0, 0};
    private static final int[] DZ = {0, 0, 0, 0, 1, -1};

    /**
     * Las 4 esquinas de cada cara, como desplazamientos 0/1 del voxel, en orden ANTIHORARIO visto
     * desde fuera. (x_x)
     */
    private static final int[][] ESQUINAS = {
        {1, 0, 0, 1, 1, 0, 1, 1, 1, 1, 0, 1},   // +X
        {0, 0, 1, 0, 1, 1, 0, 1, 0, 0, 0, 0},   // -X
        {0, 1, 0, 0, 1, 1, 1, 1, 1, 1, 1, 0},   // +Y
        {0, 0, 0, 1, 0, 0, 1, 0, 1, 0, 0, 1},   // -Y
        {0, 0, 1, 1, 0, 1, 1, 1, 1, 0, 1, 1},   // +Z
        {1, 0, 0, 0, 0, 0, 0, 1, 0, 1, 1, 0},   // -Z
    };

    private MallaVoxel() {
    }

    /**
     * Cuantas caras visibles tiene la seccion: por cada voxel no-aire, cada una de sus 6 caras cuenta
     * si el vecino es aire (y fuera de la seccion cuenta como aire). (o_-)
     */
    public static int caras(LodSeccion seccion) {
        int n = 0;
        for (int y = 0; y < LodSeccion.LADO; y++) {
            for (int z = 0; z < LodSeccion.LADO; z++) {
                for (int x = 0; x < LodSeccion.LADO; x++) {
                    if (Voxel.aire(seccion.obtener(x, y, z))) {
                        continue;
                    }
                    for (int c = 0; c < 6; c++) {
                        if (aire(seccion, x + DX[c], y + DY[c], z + DZ[c])) {
                            n++;
                        }
                    }
                }
            }
        }
        return n;
    }

    /**
     * Escribe los quads en {@code out} a partir del indice {@code desde}, con el formato de
     * {@link #STRIDE}.
     *
     * @return cuantos quads escribio (el mismo numero que {@link #caras})
     */
    public static int emitir(LodSeccion seccion, int[] out, int desde) {
        int escala = seccion.bloquesPorVoxel();
        int i = desde;
        int quads = 0;

        for (int y = 0; y < LodSeccion.LADO; y++) {
            for (int z = 0; z < LodSeccion.LADO; z++) {
                for (int x = 0; x < LodSeccion.LADO; x++) {
                    long v = seccion.obtener(x, y, z);
                    if (Voxel.aire(v)) {
                        continue;
                    }
                    int bx = x * escala;
                    int by = y * escala;
                    int bz = z * escala;

                    for (int c = 0; c < 6; c++) {
                        if (!aire(seccion, x + DX[c], y + DY[c], z + DZ[c])) {
                            continue;
                        }
                        int[] e = ESQUINAS[c];
                        for (int k = 0; k < 4; k++) {
                            out[i + k * 3] = bx + e[k * 3] * escala;
                            out[i + k * 3 + 1] = by + e[k * 3 + 1] * escala;
                            out[i + k * 3 + 2] = bz + e[k * 3 + 2] * escala;
                        }
                        out[i + 12] = c;
                        out[i + 13] = Voxel.bloque(v);
                        i += STRIDE;
                        quads++;
                    }
                }
            }
        }
        return quads;
    }

    /** El vecino esta fuera de la seccion (=> aire) o es aire. (o_-) */
    private static boolean aire(LodSeccion s, int x, int y, int z) {
        if (x < 0 || x >= LodSeccion.LADO
                || y < 0 || y >= LodSeccion.LADO
                || z < 0 || z >= LodSeccion.LADO) {
            return true;
        }
        return Voxel.aire(s.obtener(x, y, z));
    }
}
