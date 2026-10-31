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
// LA GEOMETRIA, que es donde se falla: una seccion de nivel L cubre el DOBLE de bloques que una de
// nivel L-1, asi que un voxel del padre resume 2x2x2 voxels de los hijos. El padre en (x,y,z) toma
// los hijos en (2x+dx, 2y+dy, 2z+dz). Y los ocho hijos de la seccion (SX,SY,SZ) son
// (2SX+dx, 2SY+dy, 2SZ+dz). (x_x)
package team.visceral.organellium.worldgen.lod;

import team.visceral.organellium.worldgen.almacen.Almacen;

/**
 * Reduce 2x2x2 secciones de nivel {@code L-1} a una de nivel {@code L}. Ver la cabecera del fichero.
 */
public final class Mips {

    private Mips() {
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
        throw new UnsupportedOperationException("A3: reducir los 8 hijos a nivel L");
    }
}
