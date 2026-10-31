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

    private MallaVoxel() {
    }

    /**
     * Cuantas caras visibles tiene la seccion: por cada voxel no-aire, cada una de sus 6 caras cuenta
     * si el vecino es aire (y fuera de la seccion cuenta como aire). (o_-)
     */
    public static int caras(LodSeccion seccion) {
        throw new UnsupportedOperationException("A3: contar las caras visibles");
    }

    /**
     * Escribe los quads en {@code out} a partir del indice {@code desde}, con el formato de
     * {@link #STRIDE}.
     *
     * @return cuantos quads escribio (el mismo numero que {@link #caras})
     */
    public static int emitir(LodSeccion seccion, int[] out, int desde) {
        throw new UnsupportedOperationException("A3: emitir los quads");
    }
}
